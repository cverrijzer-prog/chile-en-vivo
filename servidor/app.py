"""Sr. Plex Ofertas · servidor ("cerebro") que corre en el PC de Plex."""
import asyncio
import ipaddress
import logging
import os
import re
import time
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Optional

import httpx
from fastapi import Depends, FastAPI, HTTPException, Query, Request, Response, WebSocket
from fastapi.responses import FileResponse, HTMLResponse, RedirectResponse, StreamingResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

import db
import fuentes
import girar
import repetidas
import live
import familia
import revisar
import musica
import musica_local
import letras
import spotify
import tareas
import usuarios

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
VERSION = "1.18.0"
WEB = Path(__file__).parent / "web"


@asynccontextmanager
async def vida(app):
    db.con()
    musica.iniciar()
    girar.iniciar()
    revisar.iniciar()
    repetidas.iniciar()
    live.iniciar()
    spotify.iniciar()
    musica_local.iniciar()
    letras.iniciar()
    tarea_musica = asyncio.create_task(musica_local.programador())
    if not usuarios.asegurar_admin():
        logging.warning("Falta ADMIN_PIN (4 números) en el archivo .env: nadie puede entrar todavía.")
    tarea = asyncio.create_task(tareas.programador())
    tarea_tv = asyncio.create_task(vigilar_spotify_tv())
    yield
    tarea_tv.cancel()
    tarea.cancel()
    tarea_musica.cancel()


app = FastAPI(title="Sr. Plex Ofertas", version=VERSION, lifespan=vida, docs_url=None, redoc_url=None, openapi_url=None)


# ───────────────────────── Sesión ─────────────────────────
async def yo(request: Request):
    u = usuarios.por_token(request.cookies.get(usuarios.COOKIE))
    if not u:
        raise HTTPException(401, "Ingresa con tu usuario y PIN")
    fuentes.usuario_actual.set(u)
    return u


async def admin(u=Depends(yo)):
    if not u["admin"]:
        raise HTTPException(403, "Solo el administrador puede hacer esto")
    return u


class Ingreso(BaseModel):
    usuario_id: int
    pin: str


@app.get("/api/usuarios/nombres")
async def nombres():
    """Lista para la pantalla de ingreso (solo nombres)."""
    listo = usuarios.asegurar_admin()
    return {
        "usuarios": [{"id": u["id"], "nombre": u["nombre"]} for u in db.q("SELECT id, nombre FROM usuarios ORDER BY admin DESC, nombre")],
        "configurado": listo,
    }


@app.post("/api/ingresar")
async def ingresar(i: Ingreso, request: Request, response: Response):
    token, error, aviso_admin = usuarios.ingresar(i.usuario_id, i.pin)
    if aviso_admin:
        for a in db.q("SELECT * FROM usuarios WHERE admin=1"):
            await tareas.avisar("⚠️ Intentos de PIN", aviso_admin, tema=tareas.tema_de(a), etiquetas="warning")
    if error:
        raise HTTPException(401, error)
    https = request.headers.get("x-forwarded-proto") == "https" or request.url.scheme == "https"
    response.set_cookie(
        usuarios.COOKIE, token, max_age=usuarios.SESION_DIAS * 86400, httponly=True, samesite="lax", secure=https
    )
    return {"ok": True}


@app.post("/api/salir")
async def salir(request: Request, response: Response):
    usuarios.salir(request.cookies.get(usuarios.COOKIE))
    response.delete_cookie(usuarios.COOKIE)
    return {"ok": True}


@app.get("/api/yo")
async def quien_soy(u=Depends(yo)):
    d = usuarios.publico(u)
    d["google_uso"] = fuentes.google_uso_usuario(u["id"])
    return d


# ───────────────────────── Administración de usuarios ─────────────────────────
class NuevoUsuario(BaseModel):
    nombre: str
    pin: str
    google_tope: Optional[int] = None


class CambioUsuario(BaseModel):
    pin: Optional[str] = None
    google_tope: Optional[int] = None
    quitar_tope: bool = False
    desbloquear: bool = False


@app.get("/api/usuarios")
async def lista_usuarios(_=Depends(admin)):
    salida = []
    for u in db.q("SELECT * FROM usuarios ORDER BY admin DESC, nombre"):
        d = usuarios.publico(u)
        d["google_uso"] = fuentes.google_uso_usuario(u["id"])
        d["seguimientos"] = db.q("SELECT COUNT(*) n FROM seguimientos WHERE usuario_id=?", (u["id"],), uno=True)["n"]
        salida.append(d)
    return salida


@app.post("/api/usuarios")
async def crear_usuario(n: NuevoUsuario, _=Depends(admin)):
    try:
        uid = usuarios.crear(n.nombre, n.pin, google_tope=n.google_tope)
    except ValueError as e:
        raise HTTPException(400, str(e))
    return usuarios.publico(db.q("SELECT * FROM usuarios WHERE id=?", (uid,), uno=True))


@app.patch("/api/usuarios/{uid}")
async def cambiar_usuario(uid: int, c: CambioUsuario, _=Depends(admin)):
    if not db.q("SELECT id FROM usuarios WHERE id=?", (uid,), uno=True):
        raise HTTPException(404, "No existe")
    try:
        if c.pin:
            usuarios.cambiar_pin(uid, c.pin)
    except ValueError as e:
        raise HTTPException(400, str(e))
    if c.quitar_tope:
        db.insertar("UPDATE usuarios SET google_tope=NULL WHERE id=?", (uid,))
    elif c.google_tope is not None:
        db.insertar("UPDATE usuarios SET google_tope=? WHERE id=?", (max(0, c.google_tope), uid))
    if c.desbloquear:
        db.insertar("UPDATE usuarios SET fallos=0, bloqueado_hasta=NULL WHERE id=?", (uid,))
    return usuarios.publico(db.q("SELECT * FROM usuarios WHERE id=?", (uid,), uno=True))


@app.delete("/api/usuarios/{uid}")
async def borrar_usuario(uid: int, u=Depends(admin)):
    if uid == u["id"]:
        raise HTTPException(400, "No puedes borrar tu propio usuario")
    usuarios.borrar(uid)
    return {"ok": True}


class MiTema(BaseModel):
    nuevo: bool = True


@app.post("/api/yo/tema")
async def nuevo_tema(_: MiTema, u=Depends(yo)):
    """Genera un tema de ntfy nuevo (por si el anterior se compartió sin querer)."""
    db.insertar("UPDATE usuarios SET ntfy_tema=? WHERE id=?", (usuarios.tema_nuevo(), u["id"]))
    return usuarios.publico(db.q("SELECT * FROM usuarios WHERE id=?", (u["id"],), uno=True))


# ───────────────────────── Estado y búsqueda ─────────────────────────
@app.get("/api/estado")
async def estado(u=Depends(yo)):
    return {
        "version": VERSION,
        "fuentes": {k: {"nombre": v["nombre"], "lista": v["listo"]()} for k, v in fuentes.FUENTES.items()},
        "ml_sesion": bool(db.ajuste("ml_usuario")),
        "ml_bloqueado": fuentes.ml_bloqueado(),
        "avisos": bool(tareas.tema_de(u)),
        "revisar_horas": tareas.env_int("REVISAR_HORAS", 6),
        "resumen_hora": tareas.env_int("RESUMEN_HORA", 9),
        "ultima_revision": db.ajuste("ultima_revision"),
        "dolar": await fuentes.dolar(),
        "alerta_pct": tareas.env_int("ALERTA_BAJA_PCT", 10),
        "google_uso": fuentes.google_uso(),
        "google_limite": fuentes.google_limite(),
        "yo": {**usuarios.publico(u), "google_uso": fuentes.google_uso_usuario(u["id"])},
    }


@app.get("/api/buscar")
async def buscar(q: str, fuentes_: Optional[str] = Query(None, alias="fuentes"), limite: int = 20, u=Depends(yo)):
    q = q.strip()
    if len(q) < 2:
        raise HTTPException(400, "Escribe al menos 2 letras")
    elegidas = [f for f in (fuentes_ or "").split(",") if f] or None
    resultados, errores = await fuentes.buscar(q, elegidas, max(1, min(limite, 50)))
    return {"consulta": q, "resultados": resultados, "errores": errores}


@app.get("/api/solotodo/{ref}/tiendas")
async def solotodo_tiendas(ref: str, u=Depends(yo)):
    try:
        return {"ofertas": await fuentes.st_tiendas(ref)}
    except fuentes.ErrorFuente as e:
        raise HTTPException(502, str(e))


# ───────────────────────── Seguimientos (de cada usuario) ─────────────────────────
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


def mio(sid, u):
    s = db.q("SELECT * FROM seguimientos WHERE id=? AND usuario_id=?", (sid, u["id"]), uno=True)
    if not s:
        raise HTTPException(404, "No existe")
    return s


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
async def seguimientos(u=Depends(yo)):
    return [
        con_resumen(s)
        for s in db.q("SELECT * FROM seguimientos WHERE usuario_id=? ORDER BY activo DESC, creado DESC", (u["id"],))
    ]


@app.post("/api/seguimientos")
async def seguir(n: NuevoSeguimiento, u=Depends(yo)):
    if n.tipo == "producto":
        if n.fuente not in fuentes.FUENTES or not n.ref:
            raise HTTPException(400, "Falta la fuente o el producto")
        existe = db.q(
            "SELECT id FROM seguimientos WHERE tipo='producto' AND fuente=? AND ref=? AND usuario_id=?",
            (n.fuente, n.ref, u["id"]),
            uno=True,
        )
        if existe:
            raise HTTPException(409, "Ya lo estás siguiendo")
    elif n.tipo == "busqueda":
        if not (n.consulta or "").strip():
            raise HTTPException(400, "Falta el texto de la búsqueda")
    else:
        raise HTTPException(400, "Tipo inválido")
    sid = db.insertar(
        "INSERT INTO seguimientos(tipo, fuente, ref, consulta, fuentes, nombre, foto, url, precio_objetivo, creado, usuario_id)"
        " VALUES(?,?,?,?,?,?,?,?,?,?,?)",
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
            u["id"],
        ),
    )
    await tareas.revisar_uno(mio(sid, u))
    return con_resumen(mio(sid, u))


@app.patch("/api/seguimientos/{sid}")
async def cambiar(sid: int, c: CambioSeguimiento, u=Depends(yo)):
    mio(sid, u)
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
    return con_resumen(mio(sid, u))


@app.delete("/api/seguimientos/{sid}")
async def dejar_de_seguir(sid: int, u=Depends(yo)):
    mio(sid, u)
    db.insertar("DELETE FROM precios WHERE seguimiento_id=?", (sid,))
    db.insertar("DELETE FROM seguimientos WHERE id=?", (sid,))
    return {"ok": True}


@app.get("/api/seguimientos/{sid}/historial")
async def historial(sid: int, dias: int = 90, u=Depends(yo)):
    mio(sid, u)
    return db.q(
        "SELECT fecha, precio, tienda, url FROM precios WHERE seguimiento_id=? "
        "AND fecha >= datetime('now', ?) ORDER BY fecha",
        (sid, f"-{max(1, dias)} days"),
    )


@app.post("/api/seguimientos/{sid}/revisar")
async def revisar_uno(sid: int, u=Depends(yo)):
    await tareas.revisar_uno(mio(sid, u))
    return con_resumen(mio(sid, u))


@app.post("/api/revisar")
async def revisar_mios(u=Depends(yo)):
    """Revisa ahora los seguimientos de quien lo pide."""
    activos = db.q("SELECT * FROM seguimientos WHERE activo=1 AND usuario_id=?", (u["id"],))
    for s in activos:
        await tareas.revisar_uno(s)
    return {"revisados": len(activos)}


@app.post("/api/resumen")
async def resumen(u=Depends(yo)):
    texto = tareas.texto_resumen(u["id"])
    enviado = await tareas.enviar_resumen(u) if texto else False
    return {"texto": texto, "enviado": enviado}


@app.post("/api/probar-aviso")
async def probar_aviso(u=Depends(yo)):
    ok = await tareas.avisar(
        "✅ Sr. Plex Ofertas", f"Hola {u['nombre']}: los avisos funcionan.", tema=tareas.tema_de(u)
    )
    if not ok:
        raise HTTPException(400, "No se pudo enviar el aviso")
    return {"ok": True}


# ───────────────────────── Mercado Libre: iniciar sesión (admin) ─────────────────────────
class Codigo(BaseModel):
    codigo: str


@app.get("/ml/login")
async def ml_login(_=Depends(admin)):
    if not fuentes.ml_configurado():
        raise HTTPException(400, "Faltan ML_CLIENT_ID y ML_CLIENT_SECRET en el archivo .env")
    return RedirectResponse(fuentes.ml_url_login())


@app.post("/api/ml/codigo")
async def ml_codigo(c: Codigo, _=Depends(admin)):
    try:
        await fuentes.ml_canjear_codigo(c.codigo)
    except fuentes.ErrorFuente as e:
        raise HTTPException(400, str(e))
    return {"ok": True}


@app.delete("/api/ml/sesion")
async def ml_cerrar(_=Depends(admin)):
    db.guardar_ajuste("ml_usuario", None)
    return {"ok": True}


# ───────────────────────── Sr. Plex Music ─────────────────────────
class Ficha(BaseModel):
    fuente: str
    ref: str
    tipo: str = "pista"
    titulo: str = ""
    artista: Optional[str] = None
    imagen: Optional[str] = None
    duracion: Optional[float] = None
    datos: dict = {}
    origen: Optional[dict] = None   # solo en «escuchado»: la lista o álbum desde donde se tocó


def _ficha(f: Ficha):
    return f.model_dump(exclude={"origen"})


async def _o_error(coro):
    try:
        return await coro
    except Exception as e:  # noqa: BLE001
        logging.warning("Música: %s", e)
        raise HTTPException(502, "La fuente no respondió. Intenta de nuevo.")


# ───────────────────────── Sr. Plex Cámaras (web) ─────────────────────────
# El video lo entrega go2rtc (contenedor «camaras», sin puertos abiertos) y pasa por aquí con la sesión de Sr. Plex.
# Solo se abre por la red de la casa o Tailscale (dirección IP); por el enlace de internet (Funnel) queda bloqueado.
GO2RTC = os.environ.get("GO2RTC_URL", "ws://camaras:1984")


def _solo_red_privada(host: str):
    h = (host or "").split(":")[0].strip("[]").lower()
    if h in ("localhost", "127.0.0.1"):
        return True
    try:
        ip = ipaddress.ip_address(h)
        return ip.is_private or ip in ipaddress.ip_network("100.64.0.0/10")
    except ValueError:
        return False   # nombres como plex.…ts.net (Funnel): no


def _camaras():
    n = max(1, min(16, int(os.environ.get("NVR_CAMARAS", "7") or 7)))
    nombres = [x.strip() for x in (os.environ.get("NVR_NOMBRES") or "").split(",")]
    return [{"n": i, "nombre": (nombres[i - 1] if i - 1 < len(nombres) and nombres[i - 1] else f"Cámara {i}")} for i in range(1, n + 1)]


# ───────── Sr. Plex Fotos · Girar fotos (revisión de las «dudosas» del script de enderezar) ─────────
def _privada(request: Request):
    if not _solo_red_privada(request.headers.get("host")):
        raise HTTPException(403, "Solo desde la red de la casa o con Tailscale")


class Giro(BaseModel):
    id: str
    angulo: int = 0


@app.get("/fotos/girar")
async def girar_pagina(request: Request):
    if not _solo_red_privada(request.headers.get("host")):
        return HTMLResponse("<h2 style='font-family:sans-serif;color:#ddd;background:#111;padding:30px'>🔒 Girar fotos solo funciona "
                            "desde la red de la casa o con Tailscale: http://192.168.1.150:8090/fotos/girar</h2>", status_code=403)
    return FileResponse(WEB / "girar.html", headers={"Cache-Control": "no-cache"})


@app.get("/fotos/girar/api/lista")
async def girar_lista(request: Request, u=Depends(admin)):
    _privada(request)
    fotos = girar.lista()
    return {"fotos": fotos or [], "plan": fotos is not None, "clave": bool(girar.clave())}


@app.get("/fotos/girar/api/video/{asset_id}")
async def girar_video(asset_id: str, request: Request, u=Depends(admin)):
    """El video para verlo en la página: se pasa desde Immich por partes (se puede adelantar sin bajarlo entero)."""
    _privada(request)
    if not girar.valido(asset_id):
        raise HTTPException(400, "Video no válido")
    cli = httpx.AsyncClient(timeout=httpx.Timeout(30, read=None), headers={"x-api-key": girar.clave()})
    pedido = {"range": request.headers["range"]} if request.headers.get("range") else {}
    try:
        r = await cli.send(cli.build_request("GET", f"{girar.IMMICH}/assets/{asset_id}/video/playback", headers=pedido), stream=True)
    except httpx.HTTPError:
        await cli.aclose()
        raise HTTPException(502, "Immich no respondió")
    if r.status_code >= 400:
        await r.aclose(); await cli.aclose()
        raise HTTPException(r.status_code, "Immich no entregó el video")
    cabeceras = {h: r.headers[h] for h in ("content-type", "content-length", "content-range", "accept-ranges") if h in r.headers}

    async def cuerpo():
        try:
            async for trozo in r.aiter_bytes(256 * 1024):
                yield trozo
        finally:
            await r.aclose(); await cli.aclose()
    return StreamingResponse(cuerpo(), status_code=r.status_code, headers=cabeceras)


@app.get("/fotos/girar/api/mini/{asset_id}")
async def girar_mini(asset_id: str, request: Request, grande: int = 0, u=Depends(admin)):
    _privada(request)
    if not girar.valido(asset_id):
        raise HTTPException(400, "Foto no válida")
    try:
        datos, tipo = await girar.miniatura(asset_id, "preview" if grande else "thumbnail")
    except httpx.HTTPError:
        raise HTTPException(502, "Immich no respondió")
    return Response(datos, media_type=tipo, headers={"Cache-Control": "no-store"})


@app.post("/fotos/girar/api/girar")
async def girar_foto(g: Giro, request: Request, u=Depends(admin)):
    _privada(request)
    if not girar.valido(g.id) or g.angulo not in (90, 180, 270):
        raise HTTPException(400, "Giro no válido")
    try:
        return {"angulo": await girar.girar(g.id, g.angulo, u["id"])}
    except RuntimeError as e:
        raise HTTPException(409, str(e))
    except httpx.HTTPError:
        raise HTTPException(502, "Immich no respondió")


@app.post("/fotos/girar/api/ok")
async def girar_ok(g: Giro, request: Request, u=Depends(admin)):
    _privada(request)
    if not girar.valido(g.id):
        raise HTTPException(400, "Foto no válida")
    girar.marcar_ok(g.id, u["id"])
    return {"ok": True}


@app.post("/fotos/girar/api/eliminar")
async def girar_eliminar(g: Giro, request: Request, u=Depends(admin)):
    _privada(request)
    if not girar.valido(g.id):
        raise HTTPException(400, "Foto no válida")
    try:
        await girar.eliminar(g.id, u["id"])
    except (RuntimeError, OSError) as e:
        raise HTTPException(409, str(e))
    except httpx.HTTPError:
        raise HTTPException(502, "Immich no respondió")
    return {"ok": True}


@app.post("/fotos/girar/api/deshacer")
async def girar_deshacer(g: Giro, request: Request, u=Depends(admin)):
    _privada(request)
    if not girar.valido(g.id):
        raise HTTPException(400, "Foto no válida")
    try:
        await girar.deshacer(g.id)
    except (RuntimeError, OSError) as e:
        raise HTTPException(409, str(e))
    except httpx.HTTPError:
        raise HTTPException(502, "Immich no respondió")
    return {"ok": True}


# ───────── Sr. Plex Fotos · Revisar que no se pierda ninguna foto (_Duplicados y restos de Google) ─────────
class Ids(BaseModel):
    ids: list[str] = []


@app.get("/fotos/revisar")
async def revisar_pagina(request: Request):
    if not _solo_red_privada(request.headers.get("host")):
        return HTMLResponse("<h2 style='font-family:sans-serif;color:#ddd;background:#111;padding:30px'>🔒 Solo desde la red de la casa o con Tailscale</h2>", status_code=403)
    return FileResponse(WEB / "revisar.html", headers={"Cache-Control": "no-cache"})


@app.post("/fotos/revisar/api/iniciar")
async def revisar_iniciar(request: Request, u=Depends(admin)):
    _privada(request)
    if not girar.clave():
        raise HTTPException(409, "Falta IMMICH_API_KEY en el .env")
    return {"ok": revisar.lanzar()}


@app.get("/fotos/revisar/api/estado")
async def revisar_estado(request: Request, u=Depends(admin)):
    _privada(request)
    return revisar.estado


@app.get("/fotos/revisar/api/lista")
async def revisar_lista(request: Request, u=Depends(admin)):
    _privada(request)
    return {"items": revisar.lista()}


@app.get("/fotos/revisar/api/mini/{item_id}")
async def revisar_mini(item_id: str, request: Request, u=Depends(admin)):
    _privada(request)
    if not re.fullmatch(r"[0-9a-f]{20}", item_id):
        raise HTTPException(400, "No válido")
    datos = revisar.mini(item_id)
    if not datos:
        raise HTTPException(404, "Sin miniatura")
    return Response(datos, media_type="image/jpeg", headers={"Cache-Control": "max-age=86400"})


@app.post("/fotos/revisar/api/devolver")
async def revisar_devolver(d: Ids, request: Request, u=Depends(admin)):
    _privada(request)
    ids = [i for i in d.ids if re.fullmatch(r"[0-9a-f]{20}", i)]
    return await asyncio.to_thread(revisar.devolver, ids)


@app.post("/fotos/revisar/api/papelera")
def revisar_papelera(request: Request, u=Depends(admin)):
    _privada(request)
    return revisar.papelera_devolver()


@app.post("/fotos/revisar/api/todo")
def revisar_todo(request: Request, u=Depends(admin)):
    _privada(request)
    return revisar.devolver_todo()


@app.get("/fotos/revisar/api/papelera-comprobar")
def revisar_papelera_comprobar(request: Request, u=Depends(admin)):
    _privada(request)
    return revisar.papelera_comprobar()


@app.post("/fotos/revisar/api/google")
def revisar_google(request: Request, u=Depends(admin)):
    _privada(request)
    revisar.google_estricto()
    return {"ok": True}


@app.get("/fotos/revisar/api/google")
def revisar_google_estado(request: Request, u=Depends(admin)):
    _privada(request)
    e = dict(revisar.estado_g); e["errores"] = e["errores"][:10]; e["n_errores"] = len(revisar.estado_g["errores"])
    return e


@app.post("/fotos/revisar/api/papelera-vaciar")
def revisar_papelera_vaciar(request: Request, u=Depends(admin)):
    _privada(request)
    return revisar.papelera_vaciar()


@app.post("/fotos/revisar/api/dejar")
async def revisar_dejar(d: Ids, request: Request, u=Depends(admin)):
    _privada(request)
    for i in d.ids:
        if re.fullmatch(r"[0-9a-f]{20}", i):
            revisar.marcar(i, "dejar")
    return {"ok": True}


@app.post("/fotos/revisar/api/pendiente")
async def revisar_pendiente(d: Ids, request: Request, u=Depends(admin)):
    _privada(request)
    for i in d.ids:
        if re.fullmatch(r"[0-9a-f]{20}", i):
            db.q("UPDATE rev_items SET estado='pendiente' WHERE id=? AND estado='dejar'", (i,))
    return {"ok": True}


# ───────── Sr. Plex Fotos · Fotos repetidas (grupos visualmente iguales; recuerda lo revisado) ─────────
class Grupo(BaseModel):
    id: str
    quedan: list[str] = []
    todas: bool = False


@app.get("/fotos/familia")
async def familia_pagina(request: Request):
    if not _solo_red_privada(request.headers.get("host")):
        return HTMLResponse("<h2 style='font-family:sans-serif;color:#ddd;background:#111;padding:30px'>🔒 Solo desde la red de la casa o con Tailscale</h2>", status_code=403)
    return FileResponse(WEB / "familia.html", headers={"Cache-Control": "no-cache"})


@app.get("/fotos/familia/api/gente")
def familia_gente(request: Request, u=Depends(admin)):
    _privada(request)
    try:
        return {"gente": familia.familia(), "claves": bool(os.environ.get("IMMICH_CLAVES_FAMILIA"))}
    except Exception as ex:  # noqa: BLE001
        raise HTTPException(502, f"No pude hablar con Immich: {ex}")


@app.get("/fotos/familia/api/subidas")
def familia_subidas(request: Request, dueno: str, dias: int = 30, u=Depends(admin)):
    _privada(request)
    if not girar.valido(dueno):
        raise HTTPException(400, "Persona no válida")
    try:
        return familia.subidas(dueno, max(1, min(dias, 365)))
    except Exception as ex:  # noqa: BLE001
        raise HTTPException(502, f"No pude leer sus fotos: {ex}")


class FamiliaBorrar(BaseModel):
    dueno: str
    ids: list[str]


@app.post("/fotos/familia/api/borrar")
def familia_borrar(request: Request, b: FamiliaBorrar, u=Depends(admin)):
    _privada(request)
    try:
        return familia.borrar(b.dueno, b.ids)
    except PermissionError as ex:
        raise HTTPException(403, str(ex))
    except Exception as ex:  # noqa: BLE001
        raise HTTPException(502, str(ex))


@app.get("/fotos/repetidas")
async def repetidas_pagina(request: Request):
    if not _solo_red_privada(request.headers.get("host")):
        return HTMLResponse("<h2 style='font-family:sans-serif;color:#ddd;background:#111;padding:30px'>🔒 Solo desde la red de la casa o con Tailscale</h2>", status_code=403)
    return FileResponse(WEB / "repetidas.html", headers={"Cache-Control": "no-cache"})


@app.post("/fotos/repetidas/api/buscar")
async def repetidas_buscar(request: Request, u=Depends(admin)):
    _privada(request)
    if not girar.clave():
        raise HTTPException(409, "Falta IMMICH_API_KEY en el .env")
    return {"ok": repetidas.lanzar()}


@app.get("/fotos/repetidas/api/estado")
async def repetidas_estado(request: Request, u=Depends(admin)):
    _privada(request)
    return repetidas.estado


@app.get("/fotos/repetidas/api/lista")
async def repetidas_lista(request: Request, u=Depends(admin)):
    _privada(request)
    return {"grupos": repetidas.lista()}


def _gid(g):
    if not re.fullmatch(r"[0-9a-f]{20}", g.id) or not all(girar.valido(x) for x in g.quedan):
        raise HTTPException(400, "No válido")


@app.post("/fotos/repetidas/api/auto")
def repetidas_auto(request: Request, modo: str = "iguales", u=Depends(admin)):
    _privada(request)
    repetidas.auto_analizar("recortes" if modo == "recortes" else "iguales")
    return repetidas.auto_estado()


@app.get("/fotos/repetidas/api/auto")
def repetidas_auto_estado(request: Request, u=Depends(admin)):
    _privada(request)
    return repetidas.auto_estado()


@app.post("/fotos/repetidas/api/auto/confirmar")
def repetidas_auto_confirmar(request: Request, u=Depends(admin)):
    _privada(request)
    repetidas.auto_aplicar(u["id"])
    return repetidas.auto_estado()


@app.post("/fotos/repetidas/api/fechas")
def repetidas_fechas(request: Request, u=Depends(admin)):
    _privada(request)
    repetidas.corregir_fechas()
    return {k: v for k, v in repetidas.fechas.items() if k != "errores"} | {"errores": repetidas.fechas["errores"][:5]}


@app.get("/fotos/repetidas/api/fechas")
def repetidas_fechas_estado(request: Request, u=Depends(admin)):
    _privada(request)
    return {k: v for k, v in repetidas.fechas.items() if k != "errores"} | {"errores": repetidas.fechas["errores"][:5]}


@app.get("/fotos/repetidas/api/live")
def repetidas_live(request: Request, u=Depends(admin)):
    _privada(request)
    return live.ver()


@app.post("/fotos/repetidas/api/live")
def repetidas_live_accion(request: Request, accion: str = "buscar", u=Depends(admin)):
    _privada(request)
    if accion == "quitar":
        live.aplicar()
    elif accion == "devolver":
        return live.ver() | live.devolver()
    else:
        live.analizar()
    return live.ver()


@app.post("/fotos/repetidas/api/resolver")
async def repetidas_resolver(g: Grupo, request: Request, u=Depends(admin)):
    _privada(request); _gid(g)
    try:
        return await repetidas.resolver(g.id, g.quedan, u["id"], g.todas)
    except RuntimeError as e:
        raise HTTPException(409, str(e))


@app.post("/fotos/repetidas/api/distintas")
async def repetidas_distintas(g: Grupo, request: Request, u=Depends(admin)):
    _privada(request); _gid(g)
    repetidas.distintas(g.id)
    return {"ok": True}


@app.post("/fotos/repetidas/api/deshacer")
async def repetidas_deshacer(g: Grupo, request: Request, u=Depends(admin)):
    _privada(request); _gid(g)
    try:
        await repetidas.deshacer(g.id)
    except (RuntimeError, OSError) as e:
        raise HTTPException(409, str(e))
    return {"ok": True}


@app.get("/camaras")
async def camaras_pagina(request: Request):
    if not _solo_red_privada(request.headers.get("host")):
        return HTMLResponse("<h2 style='font-family:sans-serif;color:#ddd;background:#111;padding:30px'>🔒 Las cámaras de la casa solo se ven "
                            "desde la red de la casa o con Tailscale: http://100.102.185.14:8090/camaras</h2>", status_code=403)
    return FileResponse(WEB / "camaras.html", headers={"Cache-Control": "no-cache"})


@app.get("/camaras/api/lista")
async def camaras_lista(request: Request, u=Depends(yo)):
    if not _solo_red_privada(request.headers.get("host")):
        raise HTTPException(403, "Solo desde la casa o Tailscale")
    return {"camaras": _camaras(), "configurado": bool(os.environ.get("NVR_USUARIO") and os.environ.get("NVR_IP"))}


@app.get("/camaras/api/diagnostico")
async def camaras_diag(request: Request, n: int = 1, u=Depends(yo)):
    """Pregunta a go2rtc qué entrega la cámara (formato, resolución o el error del NVR), sin mostrar la clave."""
    if not _solo_red_privada(request.headers.get("host")):
        raise HTTPException(403, "Solo desde la casa o Tailscale")
    base = GO2RTC.replace("ws://", "http://").replace("wss://", "https://")
    out = {}
    for src in (f"cam{n}_sub", f"cam{n}"):
        try:
            async with httpx.AsyncClient(timeout=15) as c:
                r = await c.get(f"{base}/api/streams", params={"src": src, "video": "all", "audio": "all"})
            texto = r.text
            clave = os.environ.get("NVR_CLAVE") or ""
            if clave:
                texto = texto.replace(clave, "****")
            texto = re.sub(r"(rtsp://[^:/@]+:)[^@]+@", r"\1****@", texto)
            out[src] = {"estado": r.status_code, "respuesta": texto[:3000]}
        except Exception as e:  # noqa: BLE001
            out[src] = {"error": str(e)}
    return out


@app.websocket("/camaras/ws")
async def camaras_ws(ws: WebSocket, src: str):
    import websockets
    if not _solo_red_privada(ws.headers.get("host")) or not usuarios.por_token(ws.cookies.get(usuarios.COOKIE)):
        await ws.close(code=4403)
        return
    if not re.fullmatch(r"cam([1-9]|1[0-6])(_sub)?", src):
        await ws.close(code=4400)
        return
    await ws.accept()
    try:
        async with websockets.connect(f"{GO2RTC}/api/ws?src={src}", max_size=None, open_timeout=10) as g:
            async def hacia_go2rtc():
                while True:
                    m = await ws.receive()
                    if m.get("type") == "websocket.disconnect":
                        break
                    if m.get("text") is not None:
                        await g.send(m["text"])
                    elif m.get("bytes") is not None:
                        await g.send(m["bytes"])

            async def hacia_navegador():
                async for m in g:
                    if isinstance(m, bytes):
                        await ws.send_bytes(m)
                    else:
                        await ws.send_text(m)

            tareas = [asyncio.create_task(hacia_go2rtc()), asyncio.create_task(hacia_navegador())]
            _, pendientes = await asyncio.wait(tareas, return_when=asyncio.FIRST_COMPLETED)
            for t in pendientes:
                t.cancel()
    except Exception as e:  # noqa: BLE001
        logging.info("Cámaras %s: %s", src, e)
    finally:
        try:
            await ws.close()
        except Exception:  # noqa: BLE001
            pass


@app.get("/music")
async def music():
    return FileResponse(WEB / "music.html", headers={"Cache-Control": "no-cache"})


@app.get("/music/api/inicio")
async def mus_inicio(u=Depends(yo)):
    e = musica.estado(u["id"])
    return {
        "usuario": u["nombre"],
        "version": VERSION,
        "seguir": e if e["cola"] else None,
        "favoritos": musica.favoritos(u["id"])[:30],
        "recientes": musica.escuchado_hace_poco(u["id"], 20),
        "mas": musica.mas_escuchado(u["id"], 12),
        "listas": musica.listas(u["id"]),
        "sugerencias": musica.SUGERENCIAS,
    }


def _calidad(c):
    return c if c in ("ahorro", "normal", "alta") else "normal"


@app.get("/music/api/buscar")
async def mus_buscar(q: str, fuentes_: Optional[str] = Query(None, alias="fuentes"), calidad: str = "normal", u=Depends(yo)):
    f = tuple((fuentes_ or "local,spotify,radio,ia,audius").split(","))
    q = q.strip()[:100]
    tarea_sp = None
    if "spotify" in f and spotify.estado(u["id"])["conectado"]:
        tarea_sp = asyncio.create_task(spotify.buscar(u["id"], q))
    d = await musica.buscar(q, f, _calidad(calidad))
    if "local" in f:
        d["local"] = musica_local.buscar(q)
    if tarea_sp:
        try:
            d["spotify"] = await tarea_sp
        except Exception as e:  # noqa: BLE001
            logging.warning("Spotify buscar: %s", e)
            d["spotify"] = None
            d["errores"]["spotify"] = str(e)
    return d


@app.get("/music/api/radios")
async def mus_radios(q: str = "", etiqueta: str = "", pais: str = "", calidad: str = "normal", u=Depends(yo)):
    if not (q or etiqueta or pais):
        pais = "CL"
    return await _o_error(musica.radios(q=q[:60], etiqueta=etiqueta[:40], pais=pais[:2], n=80, calidad=_calidad(calidad)))


@app.get("/music/api/radios/srplex")
async def mus_radios_srplex(u=Depends(yo)):
    return await musica.radios_srplex()


@app.get("/music/api/ia/buscar")
async def mus_ia_buscar(q: str, u=Depends(yo)):
    return await _o_error(musica.ia_buscar(q.strip()[:100]))


@app.get("/music/api/ia/album/{ident}")
async def mus_ia_album(ident: str, u=Depends(yo)):
    return await _o_error(musica.ia_album(ident))


@app.get("/music/api/audius/destacados")
async def mus_audius_destacados(genero: str = "", u=Depends(yo)):
    return await _o_error(musica.audius_destacados(genero[:30]))


@app.get("/music/api/audius/{tid}/audio")
async def mus_audius_audio(tid: str, u=Depends(yo)):
    return RedirectResponse(await musica.audius_audio(tid), status_code=302)


@app.get("/music/api/flujo")
async def mus_flujo(request: Request, u: str, _=Depends(yo)):
    """Pasa el audio por el PC: así las radios http suenan en páginas https y el ecualizador puede procesarlas."""
    r = await musica.flujo(u, request.headers.get("range"))
    if not r:
        raise HTTPException(502, "La radio no respondió")
    estado, cabeceras, cuerpo = r
    return StreamingResponse(cuerpo, status_code=estado, headers=cabeceras)


@app.get("/music/api/img")
async def mus_img(u: str, _=Depends(yo)):
    r = await musica.caratula(u)
    if not r:
        raise HTTPException(404, "Sin carátula")
    return FileResponse(r[0], media_type=r[1], headers={"Cache-Control": "public, max-age=2592000"})


# Favoritos
@app.get("/music/api/favoritos")
async def mus_favoritos(u=Depends(yo)):
    return musica.favoritos(u["id"])


async def _sync_spotify(uid, clave, si):
    if not clave.startswith("spotify:") or "/" in clave.split(":", 1)[1]:
        return None
    try:
        await spotify.me_gusta(uid, clave.split(":", 1)[1], si)
        return True
    except Exception as e:  # noqa: BLE001
        logging.warning("Spotify ♡: %s", e)
        return False


@app.post("/music/api/favoritos")
async def mus_fav_poner(f: Ficha, u=Depends(yo)):
    try:
        clave = musica.favorito(u["id"], _ficha(f), True)
    except ValueError as e:
        raise HTTPException(400, str(e))
    return {"clave": clave, "spotify": await _sync_spotify(u["id"], clave, True)}


@app.delete("/music/api/favoritos")
async def mus_fav_quitar(clave: str, u=Depends(yo)):
    musica.favorito(u["id"], clave, False)
    return {"ok": True, "spotify": await _sync_spotify(u["id"], clave, False)}


# Historial y «seguir donde quedé»
@app.post("/music/api/escuchado")
async def mus_escuchado(f: Ficha, u=Depends(yo)):
    try:
        return {"clave": musica.escuchado(u["id"], _ficha(f), f.origen)}
    except ValueError as e:
        raise HTTPException(400, str(e))


@app.get("/music/api/historial")
async def mus_historial(u=Depends(yo)):
    return {"recientes": musica.historial(u["id"], 100), "mas": musica.mas_escuchado(u["id"], 50)}


class Estado(BaseModel):
    cola: Optional[list] = None
    pos: Optional[int] = None
    segundos: Optional[float] = None
    equipo: Optional[str] = None
    ajustes: Optional[dict] = None


@app.get("/music/api/estado")
async def mus_estado(u=Depends(yo)):
    return musica.estado(u["id"])


@app.put("/music/api/estado")
async def mus_estado_guardar(e: Estado, u=Depends(yo)):
    try:
        musica.guardar_estado(u["id"], e.cola, e.pos, e.segundos, e.equipo, e.ajustes)
    except ValueError as x:
        raise HTTPException(400, str(x))
    return {"ok": True}


# Listas
class NuevaLista(BaseModel):
    nombre: str
    compartida: bool = False


class CambioLista(BaseModel):
    nombre: Optional[str] = None
    compartida: Optional[bool] = None
    claves: Optional[list[str]] = None


@app.get("/music/api/listas")
async def mus_listas(u=Depends(yo)):
    return musica.listas(u["id"])


@app.post("/music/api/listas")
async def mus_lista_nueva(n: NuevaLista, u=Depends(yo)):
    nombre = n.nombre.strip()[:60]
    if not nombre:
        raise HTTPException(400, "Falta el nombre")
    lid = db.insertar("INSERT INTO mus_listas(usuario_id, nombre, compartida, creado) VALUES(?,?,?,?)",
                      (u["id"], nombre, int(n.compartida), db.ahora()))
    return {"id": lid}


@app.get("/music/api/listas/{lid}")
async def mus_lista(lid: int, u=Depends(yo)):
    l = musica.lista(u["id"], lid)
    if not l:
        raise HTTPException(404, "No existe")
    l["mia"] = l["usuario_id"] == u["id"]
    l["items"] = musica.lista_items(lid)
    return l


@app.patch("/music/api/listas/{lid}")
async def mus_lista_cambiar(lid: int, c: CambioLista, u=Depends(yo)):
    if not musica.lista(u["id"], lid, para_editar=True):
        raise HTTPException(404, "No existe o no es tuya")
    if c.nombre and c.nombre.strip():
        db.insertar("UPDATE mus_listas SET nombre=? WHERE id=?", (c.nombre.strip()[:60], lid))
    if c.compartida is not None:
        db.insertar("UPDATE mus_listas SET compartida=? WHERE id=?", (int(c.compartida), lid))
    if c.claves is not None:
        musica.lista_poner(lid, [k for k in c.claves if isinstance(k, str)])
    return {"ok": True}


@app.post("/music/api/listas/{lid}/agregar")
async def mus_lista_agregar(lid: int, f: Ficha, u=Depends(yo)):
    if not musica.lista(u["id"], lid, para_editar=True):
        raise HTTPException(404, "No existe o no es tuya")
    try:
        clave = musica.guardar_item(_ficha(f))
    except ValueError as e:
        raise HTTPException(400, str(e))
    n = db.q("SELECT COALESCE(MAX(pos), -1) + 1 n FROM mus_lista_items WHERE lista_id=?", (lid,), uno=True)["n"]
    db.insertar("INSERT INTO mus_lista_items(lista_id, pos, clave) VALUES(?,?,?)", (lid, n, clave))
    return {"ok": True, "clave": clave}


@app.delete("/music/api/listas/{lid}")
async def mus_lista_borrar(lid: int, u=Depends(yo)):
    if not musica.lista(u["id"], lid, para_editar=True):
        raise HTTPException(404, "No existe o no es tuya")
    db.insertar("DELETE FROM mus_lista_items WHERE lista_id=?", (lid,))
    db.insertar("DELETE FROM mus_listas WHERE id=?", (lid,))
    return {"ok": True}


# Spotify (cuenta Premium de cada usuario)
@app.get("/music/spotify/conectar")
async def sp_conectar(u=Depends(yo)):
    if not spotify.configurado():
        raise HTTPException(400, "Falta SPOTIFY_CLIENT_ID y SPOTIFY_CLIENT_SECRET en el .env del PC")
    return RedirectResponse(spotify.url_conectar(u["id"]), status_code=302)


@app.get("/music/spotify/callback")
async def sp_callback(code: str = "", state: str = "", error: str = ""):
    if error or not code:
        return RedirectResponse("/music?spotify=cancelado", status_code=302)
    try:
        await spotify.recibir(code, state)
    except Exception as e:  # noqa: BLE001
        logging.warning("Spotify conectar: %s", e)
        return RedirectResponse("/music?spotify=error", status_code=302)
    return RedirectResponse("/music?spotify=ok", status_code=302)


@app.get("/music/api/spotify")
async def sp_estado(u=Depends(yo)):
    return spotify.estado(u["id"])


@app.delete("/music/api/spotify")
async def sp_desconectar(u=Depends(yo)):
    spotify.desconectar(u["id"])
    return {"ok": True}


@app.get("/music/api/spotify/token")
async def sp_token(u=Depends(yo)):
    """Para el reproductor oficial de Spotify en el navegador de este mismo usuario."""
    t = await spotify.acceso(u["id"])
    if not t:
        raise HTTPException(409, "Conecta tu cuenta de Spotify en Ajustes")
    return {"token": t}


async def _sp(coro):
    try:
        return await coro
    except spotify.SinConexion as e:
        raise HTTPException(409, str(e))
    except Exception as e:  # noqa: BLE001
        logging.warning("Spotify: %s", e)
        raise HTTPException(502, str(e))


@app.get("/music/api/spotify/abrir")
async def sp_abrir(ref: str, u=Depends(yo)):
    return await _sp(spotify.abrir(u["id"], ref))


@app.get("/music/api/spotify/mis-listas")
async def sp_mis_listas(u=Depends(yo)):
    return await _sp(spotify.mis_listas(u["id"]))


@app.get("/music/api/spotify/me-gusta")
async def sp_me_gusta(u=Depends(yo)):
    return await _sp(spotify.mis_canciones(u["id"], tope=1000))


@app.get("/music/api/spotify/biblioteca")
async def sp_biblioteca(u=Depends(yo)):
    return await _sp(spotify.biblioteca(u["id"]))


@app.get("/music/api/spotify/accesos")
async def sp_accesos(u=Depends(yo)):
    return await _sp(spotify.accesos(u["id"]))


@app.get("/music/api/spotify/artistas")
async def sp_artistas(u=Depends(yo)):
    return await _sp(spotify.mis_artistas(u["id"]))


@app.get("/music/api/spotify/albumes")
async def sp_albumes(u=Depends(yo)):
    return await _sp(spotify.mis_albumes(u["id"]))


@app.get("/music/api/spotify/dispositivos")
async def sp_dispositivos(u=Depends(yo)):
    return await _sp(spotify.dispositivos(u["id"]))


class TocarSp(BaseModel):
    dispositivo: str
    uris: list[str]
    posicion: int = 0
    ms: int = 0
    contexto: Optional[str] = None   # lista o álbum de donde viene: así Spotify lo registra como «escuchado»
    tv: bool = False                 # lo pidió la app de la TV (si la app se cierra, se pausa Spotify)


# Spotify que la app de la TV hizo sonar: mientras la app está abierta pregunta «¿qué suena?» cada 3 s.
# Si deja de preguntar (la cerraron, aunque sea desde las apps recientes), el servidor pausa Spotify.
_sp_tv: dict = {}


async def vigilar_spotify_tv():
    while True:
        await asyncio.sleep(15)
        for uid, e in list(_sp_tv.items()):
            if time.time() - e["visto"] < 45:
                continue
            _sp_tv.pop(uid, None)
            try:
                d = await spotify.pedir(uid, "GET", "/me/player")
                if not d or not d.get("is_playing") or (d.get("device") or {}).get("id") != e["dispositivo"]:
                    continue
                ctx = (d.get("context") or {}).get("uri")
                uri = (d.get("item") or {}).get("uri")
                # solo si sigue sonando lo que puso Sr. Plex (no algo que alguien puso después desde Spotify)
                if (e["contexto"] and ctx == e["contexto"]) or (not e["contexto"] and uri in e["uris"]):
                    await spotify.pedir(uid, "PUT", "/me/player/pause", {"device_id": e["dispositivo"]})
                    logging.info("Spotify pausado: la app de la TV se cerró")
            except Exception as ex:  # noqa: BLE001
                logging.warning("No pude pausar Spotify de la TV: %s", ex)


@app.post("/music/api/spotify/tocar")
async def sp_tocar(t: TocarSp, u=Depends(yo)):
    uris = [x for x in t.uris if x.startswith("spotify:track:")][:100]
    if not uris:
        raise HTTPException(400, "Nada que tocar")
    pos = max(0, min(t.posicion, len(uris) - 1))
    if t.contexto and re.fullmatch(r"spotify:(playlist|album):[A-Za-z0-9]+", t.contexto):
        cuerpo = {"context_uri": t.contexto, "offset": {"uri": uris[pos]}, "position_ms": max(0, t.ms)}
    else:
        cuerpo = {"uris": uris, "offset": {"position": pos}, "position_ms": max(0, t.ms)}
    await _sp(spotify.pedir(u["id"], "PUT", "/me/player/play", {"device_id": t.dispositivo}, cuerpo))
    if cuerpo.get("context_uri"):
        spotify.anotar_tocado(u["id"], cuerpo["context_uri"])
    if t.tv:
        _sp_tv[u["id"]] = {"dispositivo": t.dispositivo, "visto": time.time(), "uris": set(uris),
                           "contexto": cuerpo.get("context_uri")}
    else:
        _sp_tv.pop(u["id"], None)
    return {"ok": True}


class ControlSp(BaseModel):
    accion: str          # pausa / seguir / ir
    ms: int = 0


@app.post("/music/api/spotify/control")
async def sp_control(c: ControlSp, u=Depends(yo)):
    rutas = {"pausa": ("PUT", "/me/player/pause", None), "seguir": ("PUT", "/me/player/play", None),
             "ir": ("PUT", "/me/player/seek", {"position_ms": max(0, c.ms)}),
             "volumen": ("PUT", "/me/player/volume", {"volume_percent": max(0, min(100, c.ms))})}
    if c.accion not in rutas:
        raise HTTPException(400, "Acción desconocida")
    m, r, p = rutas[c.accion]
    await _sp(spotify.pedir(u["id"], m, r, p))
    return {"ok": True}


@app.get("/music/api/spotify/sonando")
async def sp_sonando(tv: bool = False, u=Depends(yo)):
    if tv and u["id"] in _sp_tv:
        _sp_tv[u["id"]]["visto"] = time.time()
    d = await _sp(spotify.pedir(u["id"], "GET", "/me/player"))
    if not d:
        return {"activo": False}
    item = d.get("item") or {}
    return {"activo": True, "tocando": d.get("is_playing"), "ms": d.get("progress_ms"), "id": item.get("id"),
            "dispositivo": (d.get("device") or {}).get("name")}


# Mi música (I:\Musica en el PC de Plex)
@app.get("/music/api/local")
async def loc_resumen(u=Depends(yo)):
    return musica_local.resumen()


@app.post("/music/api/local/revisar")
async def loc_revisar(u=Depends(yo)):
    asyncio.create_task(musica_local.revisar())
    return {"ok": True}


@app.get("/music/api/local/artistas")
async def loc_artistas(u=Depends(yo)):
    return musica_local.artistas()


@app.get("/music/api/local/albumes")
async def loc_albumes(artista: Optional[str] = None, u=Depends(yo)):
    return musica_local.albumes(artista or None)


@app.get("/music/api/local/album")
async def loc_album(artista: str = "", album: str = "", u=Depends(yo)):
    a = musica_local.album(artista or None, album or None)
    if not a:
        raise HTTPException(404, "No encontré ese álbum")
    return a


@app.get("/music/api/local/audio")
async def loc_audio(r: str, u=Depends(yo)):
    try:
        p = musica_local._ruta_segura(r)
    except ValueError:
        raise HTTPException(400, "Ruta no válida")
    if not p.is_file():
        raise HTTPException(404, "El archivo ya no está")
    return FileResponse(p, media_type=musica_local.TIPOS.get(p.suffix.lower(), "application/octet-stream"))


@app.get("/music/api/local/caratula")
async def loc_caratula(r: str, u=Depends(yo)):
    try:
        c = await asyncio.to_thread(musica_local.caratula, r)
    except ValueError:
        c = None
    if not c:
        raise HTTPException(404, "Sin carátula")
    return Response(c[0], media_type=c[1], headers={"Cache-Control": "public, max-age=604800"})


class Descarga(BaseModel):
    item: Ficha
    calidad: str = "alta"


@app.post("/music/api/descargar")
async def mus_descargar(d: Descarga, u=Depends(yo)):
    try:
        return await musica_local.descargar(_ficha(d.item), _calidad(d.calidad))
    except ValueError as e:
        raise HTTPException(400, str(e))


@app.get("/music/api/descargas")
async def mus_descargas(u=Depends(yo)):
    return musica_local.descargas


@app.post("/music/api/letra")
async def mus_letra(f: Ficha, u=Depends(yo)):
    try:
        return await letras.buscar(_ficha(f))
    except ValueError as e:
        raise HTTPException(400, str(e))


@app.get("/music/api/espacio")
async def mus_espacio(u=Depends(yo)):
    return {"caratulas": await asyncio.to_thread(musica.espacio_caratulas)}


# ───────────────────────── Página web ─────────────────────────
@app.get("/")
async def inicio():
    return FileResponse(WEB / "index.html", headers={"Cache-Control": "no-cache"})


@app.get("/envivo")
async def envivo():
    """Sr. Plex En Vivo en el navegador (público: solo muestra cámaras públicas)."""
    return FileResponse(WEB / "envivo.html", headers={"Cache-Control": "no-cache"})


app.mount("/web", StaticFiles(directory=WEB), name="web")
