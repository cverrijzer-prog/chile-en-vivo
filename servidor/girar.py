"""Sr. Plex Fotos · Girar fotos: revisar las fotos «dudosas» del script de enderezar y girarlas en Immich con un clic.

Usa la edición propia de Immich (no toca el archivo original; se puede deshacer).
Lee el plan que dejó enderezar-fotos.ps1 (carpeta «enderezar» del Escritorio, montada en /enderezar).
"""
import json
import os
import re
import time

import httpx

import db

IMMICH = os.environ.get("IMMICH_URL", "http://host.docker.internal:2283/api").rstrip("/")
PLAN = os.environ.get("ENDEREZAR_PLAN", "/enderezar/plan.json")
UUID = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")


def iniciar():
    db.con().executescript(
        """
        CREATE TABLE IF NOT EXISTS fot_girar (
            asset_id TEXT PRIMARY KEY,
            accion TEXT,          -- 'girado' | 'ok'
            angulo INTEGER,       -- giro total aplicado (en sentido horario)
            previas TEXT,         -- ediciones que tenía antes (para deshacer)
            usuario_id INTEGER,
            t REAL
        );
        """
    )
    db.con().commit()


def clave():
    return (os.environ.get("IMMICH_API_KEY") or "").strip()


def _cli():
    return httpx.AsyncClient(timeout=30, headers={"x-api-key": clave(), "Accept": "application/json"})


def valido(asset_id):
    return bool(UUID.match(asset_id or ""))


def lista():
    """Las fotos para revisar: dudosas + las del iPhone que el script no podía corregir."""
    if not os.path.exists(PLAN):
        return None
    with open(PLAN, encoding="utf-8") as f:
        p = json.load(f)
    estado = {r["asset_id"]: dict(r) for r in db.q("SELECT * FROM fot_girar")}
    out = []
    for grupo, items in (("segura", p.get("seguras", [])), ("dudosa", p.get("dudosas", []))):
        for x in items:
            if grupo == "segura" and not x.get("subida"):
                continue   # esas ya las corrigió el script en J:\
            e = estado.get(x["id"], {})
            out.append({
                "id": x["id"], "nombre": x.get("nombre", ""), "fecha": x.get("fecha", ""),
                "sugerido": (360 - 90 * int(x.get("k") or 0)) % 360,   # giro horario que propone el script
                "grupo": grupo, "motivo": x.get("motivo", ""), "subida": bool(x.get("subida")),
                "accion": e.get("accion"), "angulo": e.get("angulo"),
            })
    return out


async def miniatura(asset_id, tam="thumbnail"):
    async with _cli() as c:
        r = await c.get(f"{IMMICH}/assets/{asset_id}/thumbnail", params={"size": tam})
        r.raise_for_status()
        return r.content, r.headers.get("content-type", "image/jpeg")


async def _ediciones(c, asset_id):
    r = await c.get(f"{IMMICH}/assets/{asset_id}/edits")
    if r.status_code == 404:
        raise RuntimeError("Tu versión de Immich no permite editar fotos")
    r.raise_for_status()
    return [{"action": e["action"], "parameters": e["parameters"]} for e in r.json().get("edits", [])]


def _error(r):
    try:
        m = r.json().get("message")
        m = m if isinstance(m, str) else json.dumps(m, ensure_ascii=False)
    except Exception:  # noqa: BLE001
        m = r.text[:200]
    if "live photo" in (m or "").lower():
        return "Immich no permite girar Live Photos: hay que girarla desde el iPhone"
    return f"Immich no aceptó el giro: {m}"


async def girar(asset_id, angulo, uid):
    """Suma «angulo» (90, 180, 270; sentido horario) al giro que ya tenga la foto en Immich."""
    async with _cli() as c:
        actuales = await _ediciones(c, asset_id)
        fila = db.q("SELECT previas FROM fot_girar WHERE asset_id=?", (asset_id,), uno=True)
        previas = fila["previas"] if fila and fila["previas"] is not None else json.dumps(actuales)
        rot = next((e["parameters"].get("angle", 0) for e in actuales if e["action"] == "rotate"), 0)
        total = (rot + angulo) % 360
        otras = [e for e in actuales if e["action"] != "rotate"]
        nuevas = otras + ([{"action": "rotate", "parameters": {"angle": total}}] if total else [])
        if nuevas:
            r = await c.put(f"{IMMICH}/assets/{asset_id}/edits", json={"edits": nuevas})
        else:
            r = await c.delete(f"{IMMICH}/assets/{asset_id}/edits")
        if r.status_code >= 400:
            raise RuntimeError(_error(r))
    db.con().execute(
        "INSERT INTO fot_girar(asset_id, accion, angulo, previas, usuario_id, t) VALUES(?,?,?,?,?,?) "
        "ON CONFLICT(asset_id) DO UPDATE SET accion=excluded.accion, angulo=excluded.angulo, usuario_id=excluded.usuario_id, t=excluded.t",
        (asset_id, "girado", total, previas, uid, time.time()))
    db.con().commit()
    return total


def marcar_ok(asset_id, uid):
    db.con().execute(
        "INSERT INTO fot_girar(asset_id, accion, angulo, usuario_id, t) VALUES(?,?,0,?,?) "
        "ON CONFLICT(asset_id) DO UPDATE SET accion='ok', usuario_id=excluded.usuario_id, t=excluded.t",
        (asset_id, "ok", uid, time.time()))
    db.con().commit()


async def deshacer(asset_id):
    """Deja la foto como estaba antes de girarla desde aquí."""
    fila = db.q("SELECT previas FROM fot_girar WHERE asset_id=?", (asset_id,), uno=True)
    previas = json.loads(fila["previas"]) if fila and fila["previas"] else []
    async with _cli() as c:
        if previas:
            r = await c.put(f"{IMMICH}/assets/{asset_id}/edits", json={"edits": previas})
        else:
            r = await c.delete(f"{IMMICH}/assets/{asset_id}/edits")
        if r.status_code >= 400 and r.status_code != 404:
            raise RuntimeError(_error(r))
    db.con().execute("DELETE FROM fot_girar WHERE asset_id=?", (asset_id,))
    db.con().commit()
