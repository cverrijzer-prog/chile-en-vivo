"""Revisión programada de precios, avisos por ntfy y resumen diario."""
import asyncio
import logging
import os
import unicodedata
from datetime import datetime, timedelta, timezone
from zoneinfo import ZoneInfo

import db
import fuentes

log = logging.getLogger("ofertas")
ZONA = ZoneInfo(os.environ.get("TZ", "America/Santiago"))


def env_int(nombre, defecto):
    try:
        return int(os.environ.get(nombre) or defecto)
    except ValueError:
        return defecto


def pesos(n):
    return "$" + f"{int(n):,}".replace(",", ".") if n is not None else "—"


def normal(texto):
    t = unicodedata.normalize("NFD", (texto or "").lower())
    return "".join(c for c in t if unicodedata.category(c) != "Mn")


def coincide(nombre, consulta):
    """Todas las palabras de la consulta aparecen en el nombre (sin tildes ni mayúsculas)."""
    n = normal(nombre)
    return all(p in n for p in normal(consulta).split())


# ───────────────────────── Avisos ─────────────────────────
def dueno(s):
    return db.q("SELECT * FROM usuarios WHERE id=?", (s.get("usuario_id"),), uno=True) if s.get("usuario_id") else None


def tema_de(u):
    return ((u or {}).get("ntfy_tema") or os.environ.get("NTFY_TEMA") or "").strip()


async def avisar(titulo, mensaje, url=None, foto=None, prioridad="default", etiquetas="shopping_cart", tema=None):
    tema = (tema if tema is not None else os.environ.get("NTFY_TEMA") or "").strip()
    if not tema:
        log.info("Aviso sin NTFY_TEMA: %s · %s", titulo, mensaje)
        return False
    servidor = (os.environ.get("NTFY_SERVIDOR") or "https://ntfy.sh").rstrip("/")
    cab = {"Title": titulo.encode("utf-8"), "Priority": prioridad, "Tags": etiquetas}
    if url:
        cab["Click"] = url
    if foto:
        cab["Attach"] = foto
    try:
        r = await fuentes.cliente().post(f"{servidor}/{tema}", content=mensaje.encode("utf-8"), headers=cab)
        return r.status_code < 300
    except Exception as e:  # noqa: BLE001
        log.warning("No se pudo enviar el aviso: %s", e)
        return False


# ───────────────────────── Revisión ─────────────────────────
async def precio_actual(s):
    """Precio de hoy de un seguimiento: dict con precio, tienda, url, foto."""
    if s["tipo"] == "producto":
        p = await fuentes.producto(s["fuente"], s["ref"])
        if not p.get("disponible", True):
            raise fuentes.ErrorFuente("La publicación ya no está activa")
        return p
    # Las búsquedas seguidas no usan Google: gastarían el cupo mensual de SerpApi.
    elegidas = [f for f in (s.get("fuentes") or "").split(",") if f and f != "google"]
    elegidas = elegidas or [f for f in fuentes.FUENTES if f != "google"]
    resultados, errores = await fuentes.buscar(s["consulta"], elegidas, limite=30)
    buenos = [r for r in resultados if coincide(r["nombre"], s["consulta"])]
    if not buenos:
        raise fuentes.ErrorFuente("Sin resultados que calcen con la búsqueda" + (f" ({errores})" if errores else ""))
    return buenos[0]


def ultimo_precio(sid):
    return db.q("SELECT * FROM precios WHERE seguimiento_id=? ORDER BY fecha DESC LIMIT 1", (sid,), uno=True)


async def revisar_uno(s):
    fuentes.usuario_actual.set(dueno(s))
    try:
        p = await precio_actual(s)
    except Exception as e:  # noqa: BLE001
        db.insertar("UPDATE seguimientos SET ultimo_error=? WHERE id=?", (str(e)[:300], s["id"]))
        return None
    anterior = ultimo_precio(s["id"])
    db.insertar(
        "INSERT INTO precios(seguimiento_id, fecha, precio, tienda, url) VALUES(?,?,?,?,?)",
        (s["id"], db.ahora(), p["precio"], p.get("tienda"), p.get("url")),
    )
    db.insertar("UPDATE seguimientos SET ultimo_error=NULL WHERE id=?", (s["id"],))
    if not s.get("foto") and p.get("foto"):
        db.insertar("UPDATE seguimientos SET foto=? WHERE id=?", (p["foto"], s["id"]))
    await revisar_aviso(s, p, anterior)
    return p


async def revisar_aviso(s, p, anterior):
    precio = p["precio"]
    objetivo = s.get("precio_objetivo")
    ya_avisado = s.get("ultimo_aviso_precio")
    motivo = None
    if objetivo and precio <= objetivo and (ya_avisado is None or precio < ya_avisado):
        motivo = f"Bajó de tu precio objetivo ({pesos(objetivo)})"
    elif anterior and not objetivo:
        pct = env_int("ALERTA_BAJA_PCT", 10)
        if pct and precio <= anterior["precio"] * (1 - pct / 100):
            motivo = f"Bajó {round((1 - precio / anterior['precio']) * 100)}% desde {pesos(anterior['precio'])}"
    if objetivo and precio > objetivo and ya_avisado is not None:
        # Volvió a subir: el próximo cruce del objetivo vuelve a avisar.
        db.insertar("UPDATE seguimientos SET ultimo_aviso_precio=NULL WHERE id=?", (s["id"],))
    if not motivo:
        return
    texto = f"{s['nombre']}\n{pesos(precio)} en {p.get('tienda') or 'la tienda'}\n{motivo}"
    if await avisar("📉 Bajó de precio", texto, url=p.get("url"), foto=p.get("foto") or s.get("foto"), prioridad="high", tema=tema_de(dueno(s))):
        db.insertar("UPDATE seguimientos SET ultimo_aviso_precio=? WHERE id=?", (precio, s["id"]))


def toca_google(s):
    """Los productos de Google se revisan una vez al día para cuidar el cupo de SerpApi."""
    if s.get("fuente") != "google":
        return True
    u = ultimo_precio(s["id"])
    horas = env_int("GOOGLE_REVISAR_HORAS", 24)
    return not u or datetime.fromisoformat(u["fecha"]) < datetime.now(timezone.utc) - timedelta(hours=horas - 1)


async def revisar_todo():
    activos = [s for s in db.q("SELECT * FROM seguimientos WHERE activo=1") if toca_google(s)]
    for s in activos:
        await revisar_uno(s)
        await asyncio.sleep(2)  # sin apuro: no cargar a las tiendas
    db.guardar_ajuste("ultima_revision", db.ahora())
    return len(activos)


# ───────────────────────── Resumen diario ─────────────────────────
def texto_resumen(uid):
    activos = db.q("SELECT * FROM seguimientos WHERE activo=1 AND usuario_id=? ORDER BY nombre", (uid,))
    if not activos:
        return None
    hace_un_dia = (datetime.now(timezone.utc) - timedelta(hours=24)).isoformat(timespec="seconds")
    lineas = []
    for s in activos:
        hoy = ultimo_precio(s["id"])
        if not hoy:
            lineas.append(f"• {s['nombre']}: sin precio todavía")
            continue
        ayer = db.q(
            "SELECT precio FROM precios WHERE seguimiento_id=? AND fecha<=? ORDER BY fecha DESC LIMIT 1",
            (s["id"], hace_un_dia),
            uno=True,
        )
        minimo = db.q("SELECT MIN(precio) m FROM precios WHERE seguimiento_id=?", (s["id"],), uno=True)["m"]
        cambio = ""
        if ayer and ayer["precio"] != hoy["precio"]:
            dif = hoy["precio"] - ayer["precio"]
            cambio = f" ({'▼' if dif < 0 else '▲'} {pesos(abs(dif))})"
        marca = " ⭐ mínimo" if hoy["precio"] <= minimo else ""
        obj = f" · objetivo {pesos(s['precio_objetivo'])}" if s.get("precio_objetivo") else ""
        lineas.append(f"• {s['nombre']}: {pesos(hoy['precio'])}{cambio}{marca}{obj}")
    return "\n".join(lineas)


async def enviar_resumen(u):
    db.guardar_ajuste(f"ultimo_resumen_{u['id']}", datetime.now(ZONA).date().isoformat())
    texto = texto_resumen(u["id"])
    if not texto:
        return False
    url = (os.environ.get("URL_PUBLICA") or "").strip() or None
    return await avisar("🛒 Resumen de precios", texto, url=url, etiquetas="spiral_notepad", prioridad="low", tema=tema_de(u))


# ───────────────────────── Programador ─────────────────────────
async def programador():
    """Revisa cada REVISAR_HORAS y manda el resumen a la hora RESUMEN_HORA (hora de Chile)."""
    await asyncio.sleep(20)
    while True:
        try:
            cada = max(1, env_int("REVISAR_HORAS", 6))
            ultima = db.ajuste("ultima_revision")
            vencida = not ultima or datetime.fromisoformat(ultima) < datetime.now(timezone.utc) - timedelta(hours=cada)
            if vencida:
                n = await revisar_todo()
                log.info("Revisión lista: %d seguimientos", n)
            hora = env_int("RESUMEN_HORA", 9)
            local = datetime.now(ZONA)
            if hora >= 0 and local.hour >= hora:
                for u in db.q("SELECT * FROM usuarios"):
                    if db.ajuste(f"ultimo_resumen_{u['id']}") != local.date().isoformat():
                        await enviar_resumen(u)
        except Exception:  # noqa: BLE001
            log.exception("Error en el programador")
        await asyncio.sleep(60)
