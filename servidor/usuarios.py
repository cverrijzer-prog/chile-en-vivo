"""Usuarios con PIN, sesiones y bloqueo por intentos fallidos.

El primer administrador se crea con ADMIN_NOMBRE y ADMIN_PIN del archivo .env.
Los demás usuarios los crea el administrador desde la página.
"""
import hashlib
import hmac
import os
import re
import secrets
import time
from datetime import datetime, timedelta, timezone

import db

SESION_DIAS = 90
COOKIE = "sesion_ofertas"


def _hash(pin, sal):
    return hashlib.pbkdf2_hmac("sha256", pin.encode(), bytes.fromhex(sal), 200_000).hex()


def pin_valido(pin):
    return bool(re.fullmatch(r"\d{4}", pin or ""))


def tema_nuevo():
    return "srplex-ofertas-" + secrets.token_hex(5)


def crear(nombre, pin, admin=False, google_tope=None, ntfy_tema=None):
    nombre = (nombre or "").strip()[:30]
    if not nombre:
        raise ValueError("Falta el nombre")
    if not pin_valido(pin):
        raise ValueError("El PIN debe tener 4 números")
    if db.q("SELECT id FROM usuarios WHERE lower(nombre)=lower(?)", (nombre,), uno=True):
        raise ValueError("Ya existe un usuario con ese nombre")
    sal = secrets.token_hex(16)
    return db.insertar(
        "INSERT INTO usuarios(nombre, pin_hash, pin_sal, admin, google_tope, ntfy_tema, creado) VALUES(?,?,?,?,?,?,?)",
        (nombre, _hash(pin, sal), sal, 1 if admin else 0, google_tope, ntfy_tema or tema_nuevo(), db.ahora()),
    )


def cambiar_pin(uid, pin):
    if not pin_valido(pin):
        raise ValueError("El PIN debe tener 4 números")
    sal = secrets.token_hex(16)
    db.insertar(
        "UPDATE usuarios SET pin_hash=?, pin_sal=?, fallos=0, bloqueado_hasta=NULL WHERE id=?",
        (_hash(pin, sal), sal, uid),
    )
    db.insertar("DELETE FROM sesiones WHERE usuario_id=?", (uid,))


def asegurar_admin():
    """Si todavía no hay administrador, lo crea con ADMIN_NOMBRE / ADMIN_PIN del .env."""
    if db.q("SELECT id FROM usuarios WHERE admin=1", uno=True):
        return True
    pin = (os.environ.get("ADMIN_PIN") or "").strip()
    if not pin_valido(pin):
        return False
    nombre = (os.environ.get("ADMIN_NOMBRE") or "Cristian").strip()
    tema = (os.environ.get("NTFY_TEMA") or "").strip() or None
    uid = crear(nombre, pin, admin=True, ntfy_tema=tema)
    # Lo que se seguía antes de existir usuarios pasa a ser del administrador
    db.insertar("UPDATE seguimientos SET usuario_id=? WHERE usuario_id IS NULL", (uid,))
    return True


def publico(u):
    return {
        "id": u["id"],
        "nombre": u["nombre"],
        "admin": bool(u["admin"]),
        "google_tope": u["google_tope"],
        "ntfy_tema": u["ntfy_tema"],
        "bloqueado": bool(u.get("bloqueado_hasta") and u["bloqueado_hasta"] > time.time()),
    }


def _espera(fallos):
    """Bloqueo progresivo: cada 5 fallos seguidos, 15 min, 30 min, 1 h… hasta 24 h."""
    if fallos < 5 or fallos % 5:
        return 0
    return min(15 * 60 * 2 ** (fallos // 5 - 1), 24 * 3600)


def ingresar(uid, pin):
    """Devuelve (token, error, aviso_para_admin). Con PIN correcto: (token, None, None)."""
    u = db.q("SELECT * FROM usuarios WHERE id=?", (uid,), uno=True)
    if not u:
        return None, "Usuario desconocido", None
    ahora = time.time()
    if u["bloqueado_hasta"] and u["bloqueado_hasta"] > ahora:
        minutos = int((u["bloqueado_hasta"] - ahora) // 60) + 1
        return None, f"Demasiados intentos. Espera {minutos} min.", None
    if not hmac.compare_digest(_hash(pin or "", u["pin_sal"]), u["pin_hash"]):
        fallos = (u["fallos"] or 0) + 1
        espera = _espera(fallos)
        db.insertar(
            "UPDATE usuarios SET fallos=?, bloqueado_hasta=? WHERE id=?",
            (fallos, ahora + espera if espera else None, uid),
        )
        aviso = None
        if espera:
            aviso = f"{u['nombre']}: {fallos} intentos de PIN fallidos. Bloqueado {int(espera // 60)} min."
            return None, f"PIN incorrecto. Bloqueado {int(espera // 60)} min.", aviso
        return None, f"PIN incorrecto ({5 - fallos % 5} intentos antes del bloqueo)", None
    db.insertar("UPDATE usuarios SET fallos=0, bloqueado_hasta=NULL WHERE id=?", (uid,))
    token = secrets.token_urlsafe(32)
    expira = (datetime.now(timezone.utc) + timedelta(days=SESION_DIAS)).isoformat(timespec="seconds")
    db.insertar(
        "INSERT INTO sesiones(token, usuario_id, creado, expira) VALUES(?,?,?,?)",
        (hashlib.sha256(token.encode()).hexdigest(), uid, db.ahora(), expira),
    )
    return token, None, None


def por_token(token):
    if not token:
        return None
    h = hashlib.sha256(token.encode()).hexdigest()
    s = db.q("SELECT * FROM sesiones WHERE token=?", (h,), uno=True)
    if not s or s["expira"] < db.ahora():
        return None
    return db.q("SELECT * FROM usuarios WHERE id=?", (s["usuario_id"],), uno=True)


def salir(token):
    if token:
        db.insertar("DELETE FROM sesiones WHERE token=?", (hashlib.sha256(token.encode()).hexdigest(),))


def borrar(uid):
    for sid in [s["id"] for s in db.q("SELECT id FROM seguimientos WHERE usuario_id=?", (uid,))]:
        db.insertar("DELETE FROM precios WHERE seguimiento_id=?", (sid,))
    db.insertar("DELETE FROM seguimientos WHERE usuario_id=?", (uid,))
    # Sr. Plex Music (sus listas, favoritos, historial y estado)
    for lid in [l["id"] for l in db.q("SELECT id FROM mus_listas WHERE usuario_id=?", (uid,))]:
        db.insertar("DELETE FROM mus_lista_items WHERE lista_id=?", (lid,))
    for t in ("mus_listas", "mus_favoritos", "mus_historial", "mus_estado", "mus_spotify"):
        db.insertar(f"DELETE FROM {t} WHERE usuario_id=?", (uid,))
    db.insertar("DELETE FROM sesiones WHERE usuario_id=?", (uid,))
    db.insertar("DELETE FROM usuarios WHERE id=?", (uid,))
