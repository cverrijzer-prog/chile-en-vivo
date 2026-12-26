"""Sr. Plex Fotos · Girar fotos: revisar las fotos «dudosas» del script de enderezar y girarlas en Immich con un clic.

Usa la edición propia de Immich (no toca el archivo original; se puede deshacer).
Lee el plan que dejó enderezar-fotos.ps1 (carpeta «enderezar» del Escritorio, montada en /enderezar).
"""
import json
import os
import re
import shutil
import time

import httpx

import db

IMMICH = os.environ.get("IMMICH_URL", "http://host.docker.internal:2283/api").rstrip("/")
PLAN = os.environ.get("ENDEREZAR_PLAN", "/enderezar/plan.json")
FOTOS = os.environ.get("FOTOS_RAIZ", "/fotos")                 # J:\ montado en el contenedor
PAPELERA_J = os.path.join(FOTOS, "_Duplicados", "_Eliminadas")  # dentro de _Duplicados: Immich y el respaldo ya la excluyen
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
    for col in ("origen", "destino"):   # para las eliminadas de J:\ (archivo movido)
        try:
            db.con().execute(f"ALTER TABLE fot_girar ADD COLUMN {col} TEXT")
        except Exception:  # noqa: BLE001  (ya existe)
            pass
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


def _ruta_local(ruta_immich):
    """/mnt/fotos/… (dentro de Immich) → /fotos/… (aquí). Solo fotos de J:\\, nunca fuera de esa carpeta."""
    if not (ruta_immich or "").startswith("/mnt/fotos/"):
        return None
    rel = ruta_immich[len("/mnt/fotos/"):]
    local = os.path.realpath(os.path.join(FOTOS, rel))
    if not local.startswith(os.path.realpath(FOTOS) + os.sep) or "/_Duplicados/" in local + "/":
        return None
    return local


async def eliminar(asset_id, uid):
    """A la papelera de Immich (30 días). Si es de J:\\, además mueve el archivo a J:\\_Duplicados\\_Eliminadas
    para que Immich no la vuelva a importar."""
    async with _cli() as c:
        r = await c.get(f"{IMMICH}/assets/{asset_id}")
        r.raise_for_status()
        a = r.json()
        origen = destino = None
        if a.get("libraryId"):   # biblioteca externa (J:\)
            origen = _ruta_local(a.get("originalPath"))
            if not origen or not os.path.exists(origen):
                raise RuntimeError("No encuentro el archivo en J:\\ (¿falta montar J:\\ en el servidor?)")
            destino = os.path.join(PAPELERA_J, os.path.relpath(origen, FOTOS))
            if os.path.exists(destino):
                b, e = os.path.splitext(destino)
                destino = f"{b}_{int(time.time())}{e}"
            os.makedirs(os.path.dirname(destino), exist_ok=True)
            shutil.move(origen, destino)
        r = await c.request("DELETE", f"{IMMICH}/assets", json={"ids": [asset_id], "force": False})
        if r.status_code >= 400:
            if destino:   # no quedó a medias: devolver el archivo
                shutil.move(destino, origen)
            raise RuntimeError(_error(r))
    db.con().execute(
        "INSERT INTO fot_girar(asset_id, accion, angulo, usuario_id, t, origen, destino) VALUES(?,?,0,?,?,?,?) "
        "ON CONFLICT(asset_id) DO UPDATE SET accion='eliminado', usuario_id=excluded.usuario_id, t=excluded.t, "
        "origen=excluded.origen, destino=excluded.destino",
        (asset_id, "eliminado", uid, time.time(), origen, destino))
    db.con().commit()


async def _recuperar(asset_id, fila):
    if fila["destino"] and os.path.exists(fila["destino"]):
        if os.path.exists(fila["origen"]):
            raise RuntimeError("Ya hay otro archivo con ese nombre en la carpeta original")
        os.makedirs(os.path.dirname(fila["origen"]), exist_ok=True)
        shutil.move(fila["destino"], fila["origen"])
    async with _cli() as c:
        r = await c.post(f"{IMMICH}/trash/restore/assets", json={"ids": [asset_id]})
        if r.status_code >= 400:
            raise RuntimeError(_error(r))
    db.con().execute("DELETE FROM fot_girar WHERE asset_id=?", (asset_id,))
    db.con().commit()


async def deshacer(asset_id):
    """Deja la foto como estaba: la saca de la papelera o le quita el giro hecho desde aquí."""
    fila = db.q("SELECT * FROM fot_girar WHERE asset_id=?", (asset_id,), uno=True)
    if fila and fila["accion"] == "eliminado":
        await _recuperar(asset_id, fila)
        return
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
