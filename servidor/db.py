"""Base de datos SQLite: seguimientos, historial de precios y datos internos."""
import json
import os
import sqlite3
import threading
from datetime import datetime, timezone

RUTA = os.environ.get("DB_RUTA", "/data/ofertas.db")
_lock = threading.Lock()


def ahora():
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def conectar():
    os.makedirs(os.path.dirname(RUTA) or ".", exist_ok=True)
    c = sqlite3.connect(RUTA, check_same_thread=False)
    c.row_factory = sqlite3.Row
    return c


_con = None


def con():
    global _con
    if _con is None:
        _con = conectar()
        iniciar(_con)
    return _con


def iniciar(c):
    c.executescript(
        """
        CREATE TABLE IF NOT EXISTS seguimientos (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            tipo TEXT NOT NULL,              -- 'producto' o 'busqueda'
            fuente TEXT,                     -- ml / ebay / solotodo (producto)
            ref TEXT,                        -- id en la fuente (producto)
            consulta TEXT,                   -- texto (busqueda)
            fuentes TEXT,                    -- fuentes de la búsqueda, separadas por coma
            nombre TEXT NOT NULL,
            foto TEXT,
            url TEXT,
            precio_objetivo INTEGER,
            activo INTEGER NOT NULL DEFAULT 1,
            creado TEXT NOT NULL,
            ultimo_aviso_precio INTEGER,
            ultimo_error TEXT
        );
        CREATE TABLE IF NOT EXISTS precios (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            seguimiento_id INTEGER NOT NULL REFERENCES seguimientos(id) ON DELETE CASCADE,
            fecha TEXT NOT NULL,
            precio INTEGER NOT NULL,         -- en pesos chilenos
            tienda TEXT,
            url TEXT,
            detalle TEXT
        );
        CREATE INDEX IF NOT EXISTS precios_seg ON precios(seguimiento_id, fecha);
        CREATE TABLE IF NOT EXISTS ajustes (
            clave TEXT PRIMARY KEY,
            valor TEXT
        );
        CREATE TABLE IF NOT EXISTS usuarios (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            nombre TEXT NOT NULL UNIQUE COLLATE NOCASE,
            pin_hash TEXT NOT NULL,
            pin_sal TEXT NOT NULL,
            admin INTEGER NOT NULL DEFAULT 0,
            google_tope INTEGER,           -- búsquedas de Google al mes (vacío = sin tope propio)
            ntfy_tema TEXT,                -- tema de ntfy para sus avisos
            fallos INTEGER NOT NULL DEFAULT 0,
            bloqueado_hasta REAL,
            creado TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS sesiones (
            token TEXT PRIMARY KEY,        -- se guarda el hash, nunca el token
            usuario_id INTEGER NOT NULL,
            creado TEXT NOT NULL,
            expira TEXT NOT NULL
        );
        """
    )
    # Historial antiguo: quitar el usuario del vendedor de eBay que se guardaba antes de la 1.4.1
    c.execute("UPDATE precios SET tienda='eBay' WHERE tienda LIKE 'eBay · %'")
    columnas = {f[1] for f in c.execute("PRAGMA table_info(seguimientos)")}
    if "usuario_id" not in columnas:
        c.execute("ALTER TABLE seguimientos ADD COLUMN usuario_id INTEGER")
    c.execute("PRAGMA foreign_keys = ON")
    c.commit()


def q(sql, args=(), uno=False):
    with _lock:
        cur = con().execute(sql, args)
        filas = cur.fetchall()
        con().commit()
    filas = [dict(f) for f in filas]
    return (filas[0] if filas else None) if uno else filas


def ejecutar(sql, args=()):
    """Escribe con el candado puesto (la conexión se comparte entre hilos)."""
    with _lock:
        con().execute(sql, args)
        con().commit()


def insertar(sql, args=()):
    with _lock:
        cur = con().execute(sql, args)
        con().commit()
        return cur.lastrowid


def ajuste(clave, defecto=None):
    f = q("SELECT valor FROM ajustes WHERE clave=?", (clave,), uno=True)
    if not f:
        return defecto
    try:
        return json.loads(f["valor"])
    except ValueError:
        return f["valor"]


def guardar_ajuste(clave, valor):
    insertar(
        "INSERT INTO ajustes(clave, valor) VALUES(?, ?) "
        "ON CONFLICT(clave) DO UPDATE SET valor=excluded.valor",
        (clave, json.dumps(valor)),
    )
