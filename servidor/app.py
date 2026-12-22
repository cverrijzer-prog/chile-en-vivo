"""Sr. Plex Ofertas · servidor ("cerebro") que corre en el PC de Plex."""
import asyncio
import logging
import os
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Optional

from fastapi import FastAPI, HTTPException, Query
from fastapi.responses import FileResponse, RedirectResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

import db
import fuentes
import tareas

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
VERSION = "1.2.1"
WEB = Path(__file__).parent / "web"


@asynccontextmanager
async def vida(app):
    db.con()
    tarea = asyncio.create_task(tareas.programador())
    yield
    tarea.cancel()


app = FastAPI(title="Sr. Plex Ofertas", version=VERSION, lifespan=vida)


# ───────────────────────── Estado y búsqueda ─────────────────────────
@app.get("/api/estado")
async def estado():
    return {
        "version": VERSION,
        "fuentes": {
            k: {"nombre": v["nombre"], "lista": v["listo"]()} for k, v in fuentes.FUENTES.items()
        },
        "ml_sesion": bool(db.ajuste("ml_usuario")),
        "avisos": bool((os.environ.get("NTFY_TEMA") or "").strip()),
        "revisar_horas": tareas.env_int("REVISAR_HORAS", 6),
        "resumen_hora": tareas.env_int("RESUMEN_HORA", 9),
        "ultima_revision": db.ajuste("ultima_revision"),
        "dolar": await fuentes.dolar(),
        "alerta_pct": tareas.env_int("ALERTA_BAJA_PCT", 10),
        "google_uso": fuentes.google_uso(),
        "google_limite": fuentes.google_limite(),
    }


@app.get("/api/buscar")
async def buscar(q: str, fuentes_: Optional[str] = Query(None, alias="fuentes"), limite: int = 20):
    q = q.strip()
    if len(q) < 2:
        raise HTTPException(400, "Escribe al menos 2 letras")
    elegidas = [f for f in (fuentes_ or "").split(",") if f] or None
    resultados, errores = await fuentes.buscar(q, elegidas, max(1, min(limite, 50)))
    return {"consulta": q, "resultados": resultados, "errores": errores}


# Alias más corto para las apps: /api/buscar?q=...&f=ml,ebay
@app.get("/api/b")
async def buscar_corto(q: str, f: Optional[str] = None, limite: int = 20):
    return await buscar(q, f, limite)


@app.get("/api/solotodo/{ref}/tiendas")
async def solotodo_tiendas(ref: str):
    try:
        return {"ofertas": await fuentes.st_tiendas(ref)}
    except fuentes.ErrorFuente as e:
        raise HTTPException(502, str(e))


# ───────────────────────── Seguimientos ─────────────────────────
class NuevoSeguimiento(BaseModel):
    tipo: str = "producto"          # producto | busqueda
    fuente: Optional[str] = None
    ref: Optional[str] = None
    consulta: Optional[str] = None
    fuentes: Optional[str] = None
    nombre: Optional[str] = None
    foto: Optional[str] = None
    url: Optional[str] = None
    precio_objetivo: Optional[int] = None


class CambioSeguimiento(BaseModel):
    precio_objetivo: Optional[int] = None
    quitar_objetivo: bool = False
    activo: Optional[bool] = None
    nombre: Optional[str] = None


def con_resumen(s):
    hoy = tareas.ultimo_precio(s["id"])
    stats = db.q(
        "SELECT MIN(precio) minimo, MAX(precio) maximo, COUNT(*) n FROM precios WHERE seguimiento_id=?",
        (s["id"],),
        uno=True,
    )
    s["precio"] = hoy["precio"] if hoy else None
    s["tienda"] = hoy["tienda"] if hoy else None
    s["url_oferta"] = hoy["url"] if hoy else None
    s["fecha"] = hoy["fecha"] if hoy else None
    s.update(stats)
    return s


@app.get("/api/seguimientos")
async def seguimientos():
    return [con_resumen(s) for s in db.q("SELECT * FROM seguimientos ORDER BY activo DESC, creado DESC")]


@app.post("/api/seguimientos")
async def seguir(n: NuevoSeguimiento):
    if n.tipo == "producto":
        if n.fuente not in fuentes.FUENTES or not n.ref:
            raise HTTPException(400, "Falta la fuente o el producto")
        existe = db.q(
            "SELECT id FROM seguimientos WHERE tipo='producto' AND fuente=? AND ref=?", (n.fuente, n.ref), uno=True
        )
        if existe:
            raise HTTPException(409, "Ya lo estás siguiendo")
    elif n.tipo == "busqueda":
        if not (n.consulta or "").strip():
            raise HTTPException(400, "Falta el texto de la búsqueda")
    else:
        raise HTTPException(400, "Tipo inválido")
    sid = db.insertar(
        "INSERT INTO seguimientos(tipo, fuente, ref, consulta, fuentes, nombre, foto, url, precio_objetivo, creado)"
        " VALUES(?,?,?,?,?,?,?,?,?,?)",
        (
            n.tipo,
            n.fuente,
            n.ref,
            (n.consulta or "").strip() or None,
            n.fuentes,
            (n.nombre or n.consulta or "Producto").strip()[:150],
            n.foto,
            n.url,
            n.precio_objetivo,
            db.ahora(),
        ),
    )
    s = db.q("SELECT * FROM seguimientos WHERE id=?", (sid,), uno=True)
    await tareas.revisar_uno(s)
    return con_resumen(db.q("SELECT * FROM seguimientos WHERE id=?", (sid,), uno=True))


@app.patch("/api/seguimientos/{sid}")
async def cambiar(sid: int, c: CambioSeguimiento):
    if not db.q("SELECT id FROM seguimientos WHERE id=?", (sid,), uno=True):
        raise HTTPException(404, "No existe")
    if c.quitar_objetivo:
        db.insertar("UPDATE seguimientos SET precio_objetivo=NULL, ultimo_aviso_precio=NULL WHERE id=?", (sid,))
    elif c.precio_objetivo is not None:
        db.insertar(
            "UPDATE seguimientos SET precio_objetivo=?, ultimo_aviso_precio=NULL WHERE id=?", (c.precio_objetivo, sid)
        )
    if c.activo is not None:
        db.insertar("UPDATE seguimientos SET activo=? WHERE id=?", (1 if c.activo else 0, sid))
    if c.nombre:
        db.insertar("UPDATE seguimientos SET nombre=? WHERE id=?", (c.nombre.strip()[:150], sid))
    return con_resumen(db.q("SELECT * FROM seguimientos WHERE id=?", (sid,), uno=True))


@app.delete("/api/seguimientos/{sid}")
async def dejar_de_seguir(sid: int):
    db.insertar("DELETE FROM precios WHERE seguimiento_id=?", (sid,))
    db.insertar("DELETE FROM seguimientos WHERE id=?", (sid,))
    return {"ok": True}


@app.get("/api/seguimientos/{sid}/historial")
async def historial(sid: int, dias: int = 90):
    return db.q(
        "SELECT fecha, precio, tienda, url FROM precios WHERE seguimiento_id=? "
        "AND fecha >= datetime('now', ?) ORDER BY fecha",
        (sid, f"-{max(1, dias)} days"),
    )


@app.post("/api/seguimientos/{sid}/revisar")
async def revisar_uno(sid: int):
    s = db.q("SELECT * FROM seguimientos WHERE id=?", (sid,), uno=True)
    if not s:
        raise HTTPException(404, "No existe")
    await tareas.revisar_uno(s)
    return con_resumen(db.q("SELECT * FROM seguimientos WHERE id=?", (sid,), uno=True))


@app.post("/api/revisar")
async def revisar_todo():
    return {"revisados": await tareas.revisar_todo()}


@app.post("/api/resumen")
async def resumen():
    texto = tareas.texto_resumen()
    enviado = await tareas.enviar_resumen() if texto else False
    return {"texto": texto, "enviado": enviado}


@app.post("/api/probar-aviso")
async def probar_aviso():
    ok = await tareas.avisar("✅ Sr. Plex Ofertas", "Los avisos funcionan. Te llegarán aquí cuando baje un precio.")
    if not ok:
        raise HTTPException(400, "No se pudo enviar. Revisa NTFY_TEMA en el archivo .env")
    return {"ok": True}


# ───────────────────────── Mercado Libre: iniciar sesión ─────────────────────────
class Codigo(BaseModel):
    codigo: str


@app.get("/ml/login")
async def ml_login():
    if not fuentes.ml_configurado():
        raise HTTPException(400, "Faltan ML_CLIENT_ID y ML_CLIENT_SECRET en el archivo .env")
    return RedirectResponse(fuentes.ml_url_login())


@app.post("/api/ml/codigo")
async def ml_codigo(c: Codigo):
    try:
        await fuentes.ml_canjear_codigo(c.codigo)
    except fuentes.ErrorFuente as e:
        raise HTTPException(400, str(e))
    return {"ok": True}


@app.delete("/api/ml/sesion")
async def ml_cerrar():
    db.guardar_ajuste("ml_usuario", None)
    return {"ok": True}


# ───────────────────────── Página web ─────────────────────────
@app.get("/")
async def inicio():
    return FileResponse(WEB / "index.html")


app.mount("/web", StaticFiles(directory=WEB), name="web")
