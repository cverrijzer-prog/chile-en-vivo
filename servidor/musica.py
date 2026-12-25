"""Sr. Plex Music · fuentes de música legales y lo que cada usuario guarda en el PC de Plex.

Fuentes (todas oficiales, solo audio):
  · radio   → Radio Browser (directorio abierto de radios en internet) + las radios de Sr. Plex En Vivo
  · ia      → Internet Archive, solo colecciones con permiso (Live Music Archive, 78 rpm,
              netlabels, radioteatros) o con licencia libre / dominio público
  · audius  → Audius (artistas independientes que suben su música para escucharla gratis)
  · spotify → más adelante (paso 2), con la cuenta Premium de cada usuario

Lo que se guarda en el PC (SQLite + carpeta /data/musica): favoritos, listas, historial,
«seguir donde quedé», ajustes por usuario y caché de carátulas.
"""
import asyncio
import hashlib
import ipaddress
import json
import logging
import os
import random
import re
import socket
import time
from pathlib import Path
from urllib.parse import quote, urlparse

import httpx

import db

UA = {"User-Agent": "SrPlexMusic/1.0 (+https://github.com/cverrijzer-prog/chile-en-vivo)"}
APP = "SrPlexMusic"
CARPETA = Path(os.environ.get("MUSICA_RUTA", "/data/musica"))
LISTAS_ENVIVO = "https://raw.githubusercontent.com/cverrijzer-prog/chile-en-vivo/main/lista/camaras.json"

# Internet Archive: solo colecciones con permiso de los artistas o licencia libre
IA_PERMITIDAS = (
    "collection:etree OR collection:georgeblood OR collection:78rpm OR collection:netlabels "
    "OR collection:oldtimeradio OR licenseurl:*creativecommons* OR licenseurl:*publicdomain*"
)


# ───────────────────────── Base de datos ─────────────────────────
def iniciar():
    db.con().executescript(
        """
        CREATE TABLE IF NOT EXISTS mus_items (
            clave TEXT PRIMARY KEY,          -- fuente:ref  (ej. ia:identificador/archivo.mp3)
            fuente TEXT NOT NULL,            -- radio / ia / audius / spotify / local
            tipo TEXT NOT NULL,              -- pista / radio / album
            titulo TEXT NOT NULL,
            artista TEXT,
            imagen TEXT,
            duracion INTEGER,
            datos TEXT                       -- json con lo que necesita el reproductor
        );
        CREATE TABLE IF NOT EXISTS mus_favoritos (
            usuario_id INTEGER NOT NULL,
            clave TEXT NOT NULL,
            creado TEXT NOT NULL,
            PRIMARY KEY (usuario_id, clave)
        );
        CREATE TABLE IF NOT EXISTS mus_listas (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            usuario_id INTEGER NOT NULL,
            nombre TEXT NOT NULL,
            compartida INTEGER NOT NULL DEFAULT 0,
            creado TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS mus_lista_items (
            lista_id INTEGER NOT NULL,
            pos INTEGER NOT NULL,
            clave TEXT NOT NULL
        );
        CREATE INDEX IF NOT EXISTS mus_li ON mus_lista_items(lista_id, pos);
        CREATE TABLE IF NOT EXISTS mus_historial (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            usuario_id INTEGER NOT NULL,
            clave TEXT NOT NULL,
            fecha TEXT NOT NULL
        );
        CREATE INDEX IF NOT EXISTS mus_hist ON mus_historial(usuario_id, fecha);
        CREATE TABLE IF NOT EXISTS mus_estado (
            usuario_id INTEGER PRIMARY KEY,
            cola TEXT NOT NULL DEFAULT '[]',  -- claves en orden
            pos INTEGER NOT NULL DEFAULT 0,
            segundos REAL NOT NULL DEFAULT 0,
            equipo TEXT,
            ajustes TEXT NOT NULL DEFAULT '{}',
            actualizado TEXT
        );
        """
    )
    # de qué lista o álbum venía cada canción escuchada (para «Escuchado hace poco»)
    try:
        db.con().execute("ALTER TABLE mus_historial ADD COLUMN origen TEXT")
    except Exception:  # noqa: BLE001  (ya existe)
        pass
    db.con().commit()
    (CARPETA / "caratulas").mkdir(parents=True, exist_ok=True)


def guardar_item(it):
    """Guarda (o actualiza) la ficha de una canción / radio / álbum y devuelve su clave."""
    fuente = str(it.get("fuente") or "").strip()
    ref = str(it.get("ref") or "").strip()
    if fuente not in ("radio", "ia", "audius", "spotify", "local") or not ref:
        raise ValueError("Ficha incompleta")
    clave = f"{fuente}:{ref}"
    db.insertar(
        "INSERT INTO mus_items(clave, fuente, tipo, titulo, artista, imagen, duracion, datos) VALUES(?,?,?,?,?,?,?,?) "
        "ON CONFLICT(clave) DO UPDATE SET tipo=excluded.tipo, titulo=excluded.titulo, artista=excluded.artista, "
        "imagen=excluded.imagen, duracion=excluded.duracion, datos=excluded.datos",
        (
            clave, fuente, str(it.get("tipo") or "pista")[:10],
            str(it.get("titulo") or "Sin título")[:200], (str(it.get("artista") or "")[:200]) or None,
            (str(it.get("imagen") or "")[:500]) or None,
            int(it["duracion"]) if str(it.get("duracion") or "").replace(".", "", 1).isdigit() else None,
            json.dumps(it.get("datos") or {}, ensure_ascii=False)[:4000],
        ),
    )
    return clave


def ficha(f):
    if not f:
        return None
    d = dict(f)
    d["ref"] = d["clave"].split(":", 1)[1]
    try:
        d["datos"] = json.loads(d.get("datos") or "{}")
    except ValueError:
        d["datos"] = {}
    return d


def fichas(claves):
    if not claves:
        return []
    filas = db.q(f"SELECT * FROM mus_items WHERE clave IN ({','.join('?' * len(claves))})", tuple(claves))
    por = {f["clave"]: ficha(f) for f in filas}
    return [por[c] for c in claves if c in por]


# ───────────────────────── Lo que guarda cada usuario ─────────────────────────
def favoritos(uid):
    claves = [f["clave"] for f in db.q("SELECT clave FROM mus_favoritos WHERE usuario_id=? ORDER BY creado DESC", (uid,))]
    return fichas(claves)


def favorito(uid, it, si=True):
    clave = guardar_item(it) if isinstance(it, dict) else it
    if si:
        db.insertar("INSERT OR IGNORE INTO mus_favoritos(usuario_id, clave, creado) VALUES(?,?,?)", (uid, clave, db.ahora()))
    else:
        db.insertar("DELETE FROM mus_favoritos WHERE usuario_id=? AND clave=?", (uid, clave))
    return clave


def escuchado(uid, it, origen=None):
    clave = guardar_item(it)
    ori = None
    if isinstance(origen, dict) and origen.get("tipo") == "album":
        try:
            ori = guardar_item({k: origen.get(k) for k in ("fuente", "ref", "tipo", "titulo", "artista", "imagen", "datos")})
        except ValueError:
            ori = None
    ultimo = db.q("SELECT clave FROM mus_historial WHERE usuario_id=? ORDER BY id DESC LIMIT 1", (uid,), uno=True)
    if not ultimo or ultimo["clave"] != clave:
        db.insertar("INSERT INTO mus_historial(usuario_id, clave, fecha, origen) VALUES(?,?,?,?)", (uid, clave, db.ahora(), ori))
    # el historial guarda los últimos 2000 de cada usuario
    db.insertar(
        "DELETE FROM mus_historial WHERE usuario_id=? AND id NOT IN "
        "(SELECT id FROM mus_historial WHERE usuario_id=? ORDER BY id DESC LIMIT 2000)", (uid, uid))
    return clave


def historial(uid, n=50):
    filas = db.q("SELECT clave, MAX(id) m FROM mus_historial WHERE usuario_id=? GROUP BY clave ORDER BY m DESC LIMIT ?", (uid, n))
    return fichas([f["clave"] for f in filas])


def escuchado_hace_poco(uid, n=20):
    """Las listas, álbumes y radios escuchados hace poco (no canción por canción).
    Si una canción no venía de una lista o álbum abierto, se muestra su álbum cuando se conoce."""
    filas = db.q("SELECT clave, origen FROM mus_historial WHERE usuario_id=? ORDER BY id DESC LIMIT 500", (uid,))
    pistas = {f["clave"]: f for f in fichas(list({x["clave"] for x in filas if not x["origen"]}))}
    origenes = {f["clave"]: f for f in fichas(list({x["origen"] for x in filas if x["origen"]}))}
    out, vistos = [], set()
    for x in filas:
        if len(out) >= n:
            break
        it = origenes.get(x["origen"]) if x["origen"] else None
        if not it:
            p = pistas.get(x["clave"])
            if not p:
                continue
            d = p.get("datos") or {}
            if p["fuente"] == "spotify" and d.get("album"):
                it = {"fuente": "spotify", "tipo": "album", "ref": "album/" + d["album"], "titulo": d.get("album_titulo") or p["titulo"],
                      "artista": p.get("artista"), "imagen": p.get("imagen"), "datos": {}}
            elif p["fuente"] == "local" and d.get("album"):
                art = (p.get("artista") or "").split(" · ")[0]
                it = {"fuente": "local", "tipo": "album", "ref": f"album/{art}/{d['album']}", "titulo": d.get("album_titulo") or d["album"],
                      "artista": art, "imagen": p.get("imagen"), "datos": {"artista": art, "album": d["album"]}}
            else:
                it = p   # radios y canciones sueltas sin álbum conocido
        k = f"{it['fuente']}:{it['ref']}"
        if k in vistos:
            continue
        vistos.add(k)
        out.append(it)
    return out


def mas_escuchado(uid, n=20, dias=90):
    filas = db.q(
        "SELECT clave, COUNT(*) veces FROM mus_historial WHERE usuario_id=? AND fecha >= datetime('now', ?) "
        "GROUP BY clave ORDER BY veces DESC LIMIT ?", (uid, f"-{dias} days", n))
    out = fichas([f["clave"] for f in filas])
    veces = {f["clave"]: f["veces"] for f in filas}
    for x in out:
        x["veces"] = veces.get(x["clave"], 0)
    return out


def estado(uid):
    e = db.q("SELECT * FROM mus_estado WHERE usuario_id=?", (uid,), uno=True)
    if not e:
        return {"cola": [], "pos": 0, "segundos": 0, "ajustes": {}, "equipo": None, "actualizado": None}
    claves = json.loads(e["cola"] or "[]")
    return {
        "cola": fichas(claves), "pos": e["pos"], "segundos": e["segundos"], "equipo": e["equipo"],
        "ajustes": json.loads(e["ajustes"] or "{}"), "actualizado": e["actualizado"],
    }


def guardar_estado(uid, cola=None, pos=None, segundos=None, equipo=None, ajustes=None):
    db.insertar("INSERT OR IGNORE INTO mus_estado(usuario_id) VALUES(?)", (uid,))
    if cola is not None:
        claves = [guardar_item(it) if isinstance(it, dict) else str(it) for it in cola[:500]]
        db.insertar("UPDATE mus_estado SET cola=? WHERE usuario_id=?", (json.dumps(claves), uid))
    if pos is not None:
        db.insertar("UPDATE mus_estado SET pos=? WHERE usuario_id=?", (max(0, int(pos)), uid))
    if segundos is not None:
        db.insertar("UPDATE mus_estado SET segundos=? WHERE usuario_id=?", (max(0.0, float(segundos)), uid))
    if equipo is not None:
        db.insertar("UPDATE mus_estado SET equipo=? WHERE usuario_id=?", (str(equipo)[:40], uid))
    if ajustes is not None:
        db.insertar("UPDATE mus_estado SET ajustes=? WHERE usuario_id=?", (json.dumps(ajustes)[:4000], uid))
    db.insertar("UPDATE mus_estado SET actualizado=? WHERE usuario_id=?", (db.ahora(), uid))


# Listas
def listas(uid):
    filas = db.q(
        "SELECT l.*, (SELECT COUNT(*) FROM mus_lista_items i WHERE i.lista_id=l.id) n, u.nombre dueno "
        "FROM mus_listas l LEFT JOIN usuarios u ON u.id=l.usuario_id "
        "WHERE l.usuario_id=? OR l.compartida=1 ORDER BY (l.usuario_id=?) DESC, l.nombre", (uid, uid))
    for f in filas:
        f["mia"] = f["usuario_id"] == uid
        f["compartida"] = bool(f["compartida"])
        primera = db.q("SELECT clave FROM mus_lista_items WHERE lista_id=? ORDER BY pos LIMIT 4", (f["id"],))
        f["imagenes"] = [x["imagen"] for x in fichas([p["clave"] for p in primera]) if x.get("imagen")]
    return filas


def lista(uid, lid, para_editar=False):
    l = db.q("SELECT * FROM mus_listas WHERE id=?", (lid,), uno=True)
    if not l or (l["usuario_id"] != uid and (para_editar or not l["compartida"])):
        return None
    return l


def lista_items(lid):
    return fichas([f["clave"] for f in db.q("SELECT clave FROM mus_lista_items WHERE lista_id=? ORDER BY pos", (lid,))])


def lista_poner(lid, claves):
    db.insertar("DELETE FROM mus_lista_items WHERE lista_id=?", (lid,))
    for i, c in enumerate(claves[:2000]):
        db.insertar("INSERT INTO mus_lista_items(lista_id, pos, clave) VALUES(?,?,?)", (lid, i, c))


# ───────────────────────── Conexiones ─────────────────────────
_cliente = None


def cliente():
    global _cliente
    if _cliente is None:
        _cliente = httpx.AsyncClient(timeout=15, headers=UA, follow_redirects=True)
    return _cliente


_cache = {}


async def pedir_json(url, params=None, headers=None, guardar=300):
    k = url + json.dumps(params or {}, sort_keys=True)
    hit = _cache.get(k)
    if hit and hit[0] > time.time():
        return hit[1]
    r = await cliente().get(url, params=params, headers=headers)
    r.raise_for_status()
    d = r.json()
    if guardar:
        _cache[k] = (time.time() + guardar, d)
        if len(_cache) > 500:
            for kk in sorted(_cache, key=lambda x: _cache[x][0])[:100]:
                _cache.pop(kk, None)
    return d


# ───────────────────────── Radios ─────────────────────────
_rb_servidor = None


async def rb(ruta, params):
    """Radio Browser: usa un servidor espejo y cambia a otro si falla."""
    global _rb_servidor
    servidores = [_rb_servidor] if _rb_servidor else []
    servidores += [s for s in ("de1", "de2", "nl1", "at1", "fi1") if s != _rb_servidor]
    ultimo = None
    for s in servidores:
        try:
            d = await pedir_json(f"https://{s}.api.radio-browser.info/json/{ruta}", params=params, guardar=900)
            _rb_servidor = s
            return d
        except Exception as e:  # noqa: BLE001
            ultimo = e
    raise ultimo or RuntimeError("Radio Browser no responde")


def radio_ficha(x):
    url = x.get("url_resolved") or x.get("url") or ""
    etiquetas = [t for t in (x.get("tags") or "").split(",") if t][:4]
    return {
        "fuente": "radio", "tipo": "radio", "ref": x.get("stationuuid") or hashlib.sha1(url.encode()).hexdigest()[:16],
        "titulo": (x.get("name") or "Radio").strip(), "artista": " · ".join(filter(None, [x.get("countrycode"), ", ".join(etiquetas)])),
        "imagen": x.get("favicon") or None,
        "datos": {"url": url, "https": url.startswith("https://"), "codec": x.get("codec"), "kbps": x.get("bitrate"), "web": x.get("homepage")},
    }


async def radios(q="", etiqueta="", pais="", n=40, calidad="normal"):
    params = {"limit": n, "hidebroken": "true", "order": "clickcount", "reverse": "true"}
    if q:
        params["name"] = q
    if etiqueta:
        params["tag"] = etiqueta
    if pais:
        params["countrycode"] = pais.upper()
    d = await rb("stations/search", params)
    # Una misma radio suele tener varias señales (64, 128, 320 kbps): se deja la que pide la calidad
    grupos, orden_ = {}, []
    for x in d:
        f = radio_ficha(x)
        if not f["datos"]["url"]:
            continue
        k = re.sub(r"\W+", "", f["titulo"].lower())
        if k not in grupos:
            grupos[k] = []
            orden_.append(k)
        grupos[k].append(f)

    def puntaje(f):
        kb = f["datos"].get("kbps") or 0
        https = 0 if f["datos"]["https"] else 1000   # primero las que suenan en el navegador
        if calidad == "alta":
            return https - kb
        if calidad == "ahorro":
            return https + (kb if kb else 999)
        return https + abs((kb or 128) - 128)

    out = []
    for k in orden_:
        f = sorted(grupos[k], key=puntaje)[0]
        kb = f["datos"].get("kbps")
        f["datos"]["calidad"] = f"{kb} kbps" if kb else None
        f["datos"]["senales"] = len(grupos[k])
        out.append(f)
    return out


async def radios_srplex():
    """Las radios que ya usa Sr. Plex En Vivo (lista del repo)."""
    try:
        d = await pedir_json(LISTAS_ENVIVO, guardar=1800)
    except Exception:  # noqa: BLE001
        return []
    out = []
    for x in d.get("radios") or []:
        url = x.get("url") or ""
        if not url:
            continue
        out.append({
            "fuente": "radio", "tipo": "radio", "ref": "srplex-" + hashlib.sha1(url.encode()).hexdigest()[:12],
            "titulo": x.get("nombre") or "Radio", "artista": "Sr. Plex En Vivo", "imagen": x.get("logo"),
            "datos": {"url": url, "https": url.startswith("https://")},
        })
    return out


# ───────────────────────── Internet Archive ─────────────────────────
def ia_imagen(ident):
    return f"https://archive.org/services/img/{quote(ident)}"


async def ia_buscar(q, n=30):
    consulta = f"({q}) AND mediatype:audio AND ({IA_PERMITIDAS})"
    d = await pedir_json(
        "https://archive.org/advancedsearch.php",
        params=[("q", consulta), ("fl[]", "identifier"), ("fl[]", "title"), ("fl[]", "creator"),
                ("fl[]", "year"), ("fl[]", "collection"), ("rows", str(n)), ("output", "json"),
                ("sort[]", "downloads desc")],
        guardar=1800,
    )
    out = []
    for x in (d.get("response") or {}).get("docs") or []:
        creador = x.get("creator")
        if isinstance(creador, list):
            creador = ", ".join(creador[:2])
        col = x.get("collection") or []
        col = col if isinstance(col, list) else [col]
        out.append({
            "fuente": "ia", "tipo": "album", "ref": x["identifier"], "titulo": x.get("title") or x["identifier"],
            "artista": " · ".join(filter(None, [creador, str(x.get("year") or "")])) or None,
            "imagen": ia_imagen(x["identifier"]),
            "datos": {"coleccion": "Concierto en vivo" if "etree" in col else ("Disco 78 rpm" if {"georgeblood", "78rpm"} & set(col) else None)},
        })
    return out


def _segundos(v):
    try:
        if isinstance(v, str) and ":" in v:
            s = 0
            for p in v.split(":"):
                s = s * 60 + float(p)
            return int(s)
        return int(float(v))
    except (TypeError, ValueError):
        return None


IA_ALTA = ("Flac", "24bit Flac")
IA_NORMAL = ("VBR MP3", "MP3", "256Kbps MP3", "320Kbps MP3", "128Kbps MP3", "Ogg Vorbis")
IA_AHORRO = ("64Kbps MP3",)
ETIQUETA = {"Flac": "FLAC", "24bit Flac": "FLAC 24 bit", "VBR MP3": "MP3", "MP3": "MP3", "256Kbps MP3": "MP3 256",
            "320Kbps MP3": "MP3 320", "128Kbps MP3": "MP3 128", "Ogg Vorbis": "OGG", "64Kbps MP3": "MP3 64"}


async def ia_album(ident):
    d = await pedir_json(f"https://archive.org/metadata/{quote(ident)}", guardar=3600)
    meta = d.get("metadata") or {}
    # Cada canción puede venir en varias calidades (FLAC original + MP3 + MP3 64 kbps): se agrupan
    grupos = {}
    for f in d.get("files") or []:
        if f.get("format") not in IA_ALTA + IA_NORMAL + IA_AHORRO:
            continue
        base = re.sub(r"_(64kb|vbr|128kb)$", "", f["name"].rsplit(".", 1)[0])
        grupos.setdefault(base, []).append(f)

    def elegir(fs, formatos):
        for fmt in formatos:
            for f in fs:
                if f.get("format") == fmt:
                    return f
        return None

    def url(f):
        return f"https://archive.org/download/{quote(ident)}/{quote(f['name'])}"

    def orden(item):
        fs = item[1]
        for f in fs:
            t = str(f.get("track") or "").split("/")[0]
            if t.isdigit():
                return (int(t), item[0])
        return (9999, item[0])

    creador = meta.get("creator")
    if isinstance(creador, list):
        creador = ", ".join(creador[:2])
    album = {
        "fuente": "ia", "tipo": "album", "ref": ident, "titulo": meta.get("title") or ident,
        "artista": creador, "imagen": ia_imagen(ident),
        "datos": {"fecha": meta.get("date") or meta.get("year"), "licencia": meta.get("licenseurl"),
                  "web": f"https://archive.org/details/{ident}"},
    }
    pistas_, hay_flac = [], False
    for base, fs in sorted(grupos.items(), key=orden):
        normal = elegir(fs, IA_NORMAL)
        alta = elegir(fs, IA_ALTA) or normal
        ahorro = elegir(fs, IA_AHORRO) or normal
        principal = normal or alta
        if not principal:
            continue
        hay_flac = hay_flac or alta.get("format") in IA_ALTA
        info = next((f for f in fs if f.get("title")), principal)
        calidades = {k: {"url": url(f), "etiqueta": ETIQUETA.get(f.get("format"), f.get("format"))}
                     for k, f in (("ahorro", ahorro), ("normal", principal), ("alta", alta)) if f}
        pistas_.append({
            "fuente": "ia", "tipo": "pista", "ref": f"{ident}/{principal['name']}",
            "titulo": info.get("title") or base.rsplit("/", 1)[-1],
            "artista": info.get("creator") or info.get("artist") or creador, "imagen": album["imagen"],
            "duracion": _segundos(info.get("length") or principal.get("length")),
            "datos": {"url": url(principal), "calidades": calidades, "album": ident, "album_titulo": album["titulo"]},
        })
    album["pistas"] = pistas_
    album["datos"]["flac"] = hay_flac
    return album


# ───────────────────────── Audius ─────────────────────────
AUDIUS = "https://api.audius.co/v1"


def _audius_cab():
    llave = (os.environ.get("AUDIUS_API_KEY") or "").strip()
    return {"Authorization": f"Bearer {llave}"} if llave else None


def audius_ficha(t):
    arte = t.get("artwork") or {}
    usuario = t.get("user") or {}
    return {
        "fuente": "audius", "tipo": "pista", "ref": str(t["id"]), "titulo": t.get("title") or "Sin título",
        "artista": usuario.get("name") or usuario.get("handle"),
        "imagen": arte.get("480x480") or arte.get("150x150") or arte.get("1000x1000"),
        "duracion": t.get("duration"),
        "datos": {"url": f"/music/api/audius/{t['id']}/audio", "genero": t.get("genre"), "calidad": "MP3",
                  "descargable": bool(t.get("downloadable") or t.get("is_downloadable")),
                  "web": ("https://audius.co" + t["permalink"]) if t.get("permalink") else None},
    }


async def audius(ruta, params=None):
    p = {"app_name": APP, **(params or {})}
    return await pedir_json(f"{AUDIUS}/{ruta}", params=p, headers=_audius_cab(), guardar=600)


def _audius_lista(d):
    datos = d.get("data") or []
    if isinstance(datos, dict):  # algunas versiones devuelven {"tracks": [...]}
        datos = datos.get("tracks") or []
    return [audius_ficha(t) for t in datos if t.get("id") and t.get("is_streamable", True) is not False]


async def audius_buscar(q, n=20):
    return _audius_lista(await audius("tracks/search", {"query": q, "limit": n}))[:n]


async def audius_destacados(genero="", n=20):
    p = {"limit": n, "time": "week"}
    if genero:
        p["genre"] = genero
    return _audius_lista(await audius("tracks/trending", p))[:n]


async def audius_audio(tid):
    """Dirección real del audio (Audius la entrega en uno de sus nodos)."""
    p = {"app_name": APP, "no_redirect": "true"}
    try:
        # sin seguir redirecciones: si Audius responde con el audio mismo, no hay que descargarlo entero
        r = await cliente().get(f"{AUDIUS}/tracks/{quote(tid)}/stream", params=p, headers=_audius_cab(),
                                follow_redirects=False, timeout=8)
        if r.status_code in (301, 302, 303, 307, 308) and r.headers.get("location", "").startswith("https://"):
            return r.headers["location"]
        if r.status_code == 200 and "json" in r.headers.get("content-type", ""):
            url = (r.json() or {}).get("data")
            if isinstance(url, str) and url.startswith("https://"):
                return url
        logging.warning("Audius %s: respuesta %s", tid, r.status_code)
    except Exception as e:  # noqa: BLE001
        logging.warning("Audius %s: %s", tid, e)
    return f"{AUDIUS}/tracks/{quote(tid)}/stream?app_name={APP}"


# ───────────────────────── Buscar en todo ─────────────────────────
async def buscar(q, fuentes=("radio", "ia", "audius"), calidad="normal"):
    tareas = {}
    if "radio" in fuentes:
        tareas["radio"] = radios(q=q, n=25, calidad=calidad)
    if "ia" in fuentes:
        tareas["ia"] = ia_buscar(q, n=20)
    if "audius" in fuentes:
        tareas["audius"] = audius_buscar(q, n=20)
    res = await asyncio.gather(*tareas.values(), return_exceptions=True)
    salida, errores = {}, {}
    for k, r in zip(tareas, res):
        if isinstance(r, Exception):
            salida[k], errores[k] = [], "No respondió"
        else:
            salida[k] = r
    salida["errores"] = errores
    return salida


# ───────────────────────── Carátulas (caché en el PC) ─────────────────────────
def _ip_publica(host):
    try:
        for fam, *_r, dir_ in socket.getaddrinfo(host, 443):
            ip = ipaddress.ip_address(dir_[0])
            if ip.is_private or ip.is_loopback or ip.is_link_local or ip.is_reserved or ip.is_multicast:
                return False
        return True
    except (OSError, ValueError):
        return False


async def caratula(url):
    """Devuelve (ruta, tipo) de la carátula guardada en el PC; la descarga la primera vez."""
    u = urlparse(url or "")
    if u.scheme not in ("http", "https") or not u.hostname:
        return None
    h = hashlib.sha1(url.encode()).hexdigest()
    ruta = CARPETA / "caratulas" / h[:2] / h
    if ruta.exists():
        tipo = (ruta.with_suffix(".tipo").read_text() if ruta.with_suffix(".tipo").exists() else "image/jpeg")
        return ruta, tipo
    if not await asyncio.to_thread(_ip_publica, u.hostname):
        return None
    try:
        async with cliente().stream("GET", url, timeout=10, follow_redirects=False) as r:
            tipo = r.headers.get("content-type", "").split(";")[0]
            if r.status_code != 200 or not tipo.startswith("image/"):
                return None
            datos = b""
            async for trozo in r.aiter_bytes():
                datos += trozo
                if len(datos) > 3_000_000:
                    return None
    except Exception:  # noqa: BLE001
        return None
    ruta.parent.mkdir(parents=True, exist_ok=True)
    ruta.write_bytes(datos)
    ruta.with_suffix(".tipo").write_text(tipo)
    return ruta, tipo


async def flujo(url, rango=None):
    """Abre el audio en el PC y lo entrega por partes (radios en vivo o archivos con Range)."""
    for _ in range(5):   # sigue redirecciones revisando cada destino
        u = urlparse(url or "")
        if u.scheme not in ("http", "https") or not u.hostname or not await asyncio.to_thread(_ip_publica, u.hostname):
            return None
        cab = {"Icy-MetaData": "0", **UA}
        if rango:
            cab["Range"] = rango
        req = cliente().build_request("GET", url, headers=cab, timeout=httpx.Timeout(15, read=60))
        r = await cliente().send(req, stream=True, follow_redirects=False)
        if r.status_code in (301, 302, 303, 307, 308) and r.headers.get("location"):
            await r.aclose()
            url = str(httpx.URL(url).join(r.headers["location"]))
            continue
        tipo = r.headers.get("content-type", "audio/mpeg").split(";")[0]
        if r.status_code not in (200, 206) or not (tipo.startswith("audio/") or tipo in ("application/ogg", "application/octet-stream", "video/mp2t")):
            await r.aclose()
            return None
        cabeceras = {"Content-Type": tipo, "Cache-Control": "no-store", "Accept-Ranges": r.headers.get("accept-ranges", "none")}
        for h in ("content-length", "content-range"):
            if r.headers.get(h):
                cabeceras[h.title()] = r.headers[h]

        async def cuerpo():
            try:
                async for trozo in r.aiter_raw():
                    yield trozo
            finally:
                await r.aclose()
        return r.status_code, cabeceras, cuerpo()
    return None


def espacio_caratulas():
    total = n = 0
    for p in (CARPETA / "caratulas").rglob("*"):
        if p.is_file() and p.suffix != ".tipo":
            total += p.stat().st_size
            n += 1
    return {"archivos": n, "mb": round(total / 1e6, 1)}


# Sugerencias para el inicio (géneros que se pueden cambiar en Ajustes)
SUGERENCIAS = [
    {"nombre": "Baladas románticas", "radio": "ballad", "ia": "romantic ballad"},
    {"nombre": "Música italiana", "radio": "italian", "ia": "italian songs"},
    {"nombre": "Música brasileña", "radio": "mpb", "ia": "brazil samba bossa"},
    {"nombre": "Clásicos 70s y 80s", "radio": "80s", "ia": "1970s pop"},
    {"nombre": "Jazz", "radio": "jazz", "ia": "jazz"},
    {"nombre": "Clásica", "radio": "classical", "ia": "classical symphony"},
]


def mezclar(lista_, n):
    lista_ = list(lista_)
    random.shuffle(lista_)
    return lista_[:n]
