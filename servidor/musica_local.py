"""Sr. Plex Music · «Mi música»: los archivos guardados en el PC de Plex (I:\\Musica → /musica).

Se revisa la carpeta cada 30 minutos (y al tocar «Revisar ahora»): lee título, artista, álbum,
año, pista, duración y carátula de cada archivo. Ahí mismo quedan las descargas de
Internet Archive y Audius (carpeta «Descargas»).
"""
import asyncio
import hashlib
import logging
import os
import re
import time
from pathlib import Path
from urllib.parse import quote

import db
import musica

RAIZ = Path(os.environ.get("MUSICA_LOCAL", "/musica"))
EXT = {".mp3", ".flac", ".m4a", ".aac", ".ogg", ".opus", ".wav"}
TIPOS = {".mp3": "audio/mpeg", ".flac": "audio/flac", ".m4a": "audio/mp4", ".aac": "audio/aac",
         ".ogg": "audio/ogg", ".opus": "audio/ogg", ".wav": "audio/wav"}
PORTADAS = ("cover.jpg", "folder.jpg", "front.jpg", "cover.png", "folder.png", "album.jpg")
estado_revision = {"revisando": False, "ultima": None, "archivos": 0, "nuevos": 0, "error": None}


def iniciar():
    db.con().executescript(
        """
        CREATE TABLE IF NOT EXISTS mus_local (
            ruta TEXT PRIMARY KEY,          -- relativa a la carpeta de música
            titulo TEXT, artista TEXT, album TEXT, anio TEXT, pista INTEGER, disco INTEGER,
            duracion INTEGER, kbps INTEGER, formato TEXT, tam INTEGER, mtime REAL, caratula INTEGER
        );
        CREATE INDEX IF NOT EXISTS mus_local_art ON mus_local(artista, album);
        """
    )
    db.con().commit()


def disponible():
    return RAIZ.is_dir()


def _ruta_segura(rel):
    p = (RAIZ / rel).resolve()
    if RAIZ.resolve() not in p.parents and p != RAIZ.resolve():
        raise ValueError("Ruta fuera de la carpeta de música")
    return p


def _primero(tags, *claves):
    for k in claves:
        v = tags.get(k) if tags else None
        if v:
            v = v[0] if isinstance(v, list) else v
            v = str(v).strip()
            if v:
                return v
    return None


def _numero(v):
    m = re.match(r"\d+", str(v or ""))
    return int(m.group()) if m else None


def _leer(p: Path):
    """Etiquetas del archivo (si no tiene, se deducen de las carpetas: Artista/Álbum/Canción)."""
    from mutagen import File as MFile
    info = {"titulo": None, "artista": None, "album": None, "anio": None, "pista": None, "disco": None,
            "duracion": None, "kbps": None, "caratula": 0}
    try:
        f = MFile(p, easy=True)
        if f is not None:
            t = f.tags or {}
            info.update(titulo=_primero(t, "title"), artista=_primero(t, "artist", "albumartist"),
                        album=_primero(t, "album"), anio=(_primero(t, "date", "year") or "")[:4] or None,
                        pista=_numero(_primero(t, "tracknumber")), disco=_numero(_primero(t, "discnumber")))
            if f.info:
                info["duracion"] = int(getattr(f.info, "length", 0) or 0) or None
                br = getattr(f.info, "bitrate", 0) or 0
                info["kbps"] = int(br / 1000) if br else None
        g = MFile(p)   # sin «easy» para ver si trae la carátula adentro
        if g is not None and g.tags is not None:
            if any(k.startswith("APIC") for k in getattr(g.tags, "keys", lambda: [])()) or "covr" in g.tags:
                info["caratula"] = 1
        if getattr(g, "pictures", None):
            info["caratula"] = 1
    except Exception as e:  # noqa: BLE001
        logging.info("Mi música: no pude leer %s (%s)", p.name, e)
    partes = p.relative_to(RAIZ).parts
    if not info["titulo"]:
        info["titulo"] = re.sub(r"^\d+[\s.\-_]+", "", p.stem).replace("_", " ").strip() or p.stem
    if not info["artista"] and len(partes) >= 3:
        info["artista"] = partes[-3]
    if not info["album"] and len(partes) >= 2:
        info["album"] = partes[-2]
    if not info["pista"]:
        info["pista"] = _numero(p.stem)
    if not info["caratula"] and any((p.parent / n).exists() for n in PORTADAS):
        info["caratula"] = 2
    return info


def _revisar():
    if not disponible():
        estado_revision.update(error="No encuentro la carpeta de música (I:\\Musica)")
        return
    antes = {f["ruta"]: f["mtime"] for f in db.q("SELECT ruta, mtime FROM mus_local")}
    vistos, nuevos = set(), 0
    for p in RAIZ.rglob("*"):
        if p.suffix.lower() not in EXT or not p.is_file() or any(x.startswith(".") for x in p.parts):
            continue
        rel = p.relative_to(RAIZ).as_posix()
        vistos.add(rel)
        st = p.stat()
        if antes.get(rel) == st.st_mtime:
            continue
        i = _leer(p)
        db.insertar(
            "INSERT OR REPLACE INTO mus_local(ruta, titulo, artista, album, anio, pista, disco, duracion, kbps, formato, tam, mtime, caratula) "
            "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
            (rel, i["titulo"], i["artista"], i["album"], i["anio"], i["pista"], i["disco"], i["duracion"], i["kbps"],
             p.suffix.lower().lstrip(".").upper(), st.st_size, st.st_mtime, i["caratula"]),
        )
        nuevos += rel not in antes
    for rel in set(antes) - vistos:
        db.insertar("DELETE FROM mus_local WHERE ruta=?", (rel,))
    estado_revision.update(archivos=len(vistos), nuevos=nuevos, error=None)


async def revisar():
    if estado_revision["revisando"]:
        return estado_revision
    estado_revision["revisando"] = True
    try:
        await asyncio.to_thread(_revisar)
    except Exception as e:  # noqa: BLE001
        logging.warning("Mi música: %s", e)
        estado_revision["error"] = str(e)
    finally:
        estado_revision.update(revisando=False, ultima=db.ahora())
    return estado_revision


async def programador():
    while True:
        await revisar()
        await asyncio.sleep(1800)


# ───────────────────────── Fichas ─────────────────────────
def ficha(f):
    kb = min((64, 96, 128, 160, 192, 224, 256, 320), key=lambda x: abs(x - (f["kbps"] or 0))) if f["kbps"] else None
    etiqueta = f["formato"] + (f" {kb}" if f["formato"] in ("MP3", "M4A", "AAC", "OGG") and kb else "")
    return {
        "fuente": "local", "tipo": "pista", "ref": f["ruta"], "titulo": f["titulo"] or Path(f["ruta"]).stem,
        "artista": f["artista"], "duracion": f["duracion"],
        "imagen": f"/music/api/local/caratula?r={quote(f['ruta'])}" if f["caratula"] else None,
        "datos": {"url": f"/music/api/local/audio?r={quote(f['ruta'])}", "album": f["album"], "album_titulo": f["album"],
                  "anio": f["anio"], "calidad": etiqueta, "local": True},
    }


def album_ficha(artista, album, f):
    return {
        "fuente": "local", "tipo": "album", "ref": f"album/{artista or ''}/{album or ''}", "titulo": album or "Sin álbum",
        "artista": " · ".join(filter(None, [artista, f.get("anio")])),
        "imagen": f"/music/api/local/caratula?r={quote(f['ruta'])}" if f.get("caratula") else None,
        "datos": {"artista": artista, "album": album, "n": f.get("n")},
    }


def buscar(q, n=30):
    palabras = [w for w in re.split(r"\s+", q.lower()) if w]
    if not palabras:
        return []
    cond = " AND ".join(["lower(COALESCE(titulo,'') || ' ' || COALESCE(artista,'') || ' ' || COALESCE(album,'') || ' ' || ruta) LIKE ?"] * len(palabras))
    filas = db.q(f"SELECT * FROM mus_local WHERE {cond} ORDER BY artista, album, disco, pista LIMIT ?",
                 tuple(f"%{w}%" for w in palabras) + (n,))
    return [ficha(f) for f in filas]


def albumes(artista=None):
    sql = ("SELECT artista, album, MAX(anio) anio, COUNT(*) n, MIN(ruta) ruta, MAX(caratula) caratula FROM mus_local "
           + ("WHERE artista IS ? " if artista is not None else "") + "GROUP BY artista, album ORDER BY artista, anio, album")
    filas = db.q(sql, (artista,) if artista is not None else ())
    out = []
    for f in filas:
        # la carátula de un archivo del álbum que sí la tenga
        if f["caratula"]:
            c = db.q("SELECT ruta FROM mus_local WHERE artista IS ? AND album IS ? AND caratula>0 LIMIT 1", (f["artista"], f["album"]), uno=True)
            f["ruta"] = c["ruta"] if c else f["ruta"]
        out.append(album_ficha(f["artista"], f["album"], f))
    return out


def artistas():
    return db.q("SELECT artista, COUNT(DISTINCT album) albumes, COUNT(*) canciones FROM mus_local GROUP BY artista ORDER BY artista COLLATE NOCASE")


def album(artista, album_):
    filas = db.q("SELECT * FROM mus_local WHERE artista IS ? AND album IS ? ORDER BY disco, pista, ruta", (artista or None, album_ or None))
    if not filas:
        return None
    base = album_ficha(artista, album_, {**filas[0], "n": len(filas), "caratula": max(f["caratula"] or 0 for f in filas)})
    con = next((f for f in filas if f["caratula"]), None)
    if con:
        base["imagen"] = f"/music/api/local/caratula?r={quote(con['ruta'])}"
    base["pistas"] = [ficha(f) for f in filas]
    return base


def resumen():
    f = db.q("SELECT COUNT(*) n, COUNT(DISTINCT artista) a, COUNT(DISTINCT COALESCE(artista,'') || '|' || COALESCE(album,'')) d, SUM(tam) t FROM mus_local", uno=True)
    return {"canciones": f["n"], "artistas": f["a"], "albumes": f["d"], "gb": round((f["t"] or 0) / 1e9, 1),
            "carpeta": disponible(), "revision": estado_revision}


def caratula(rel):
    """Bytes y tipo de la carátula: la que viene dentro del archivo o cover.jpg de la carpeta."""
    p = _ruta_segura(rel)
    try:
        from mutagen import File as MFile
        g = MFile(p)
        if g is not None:
            if getattr(g, "pictures", None):
                return g.pictures[0].data, g.pictures[0].mime or "image/jpeg"
            if g.tags is not None:
                for k in getattr(g.tags, "keys", lambda: [])():
                    if k.startswith("APIC"):
                        return g.tags[k].data, g.tags[k].mime or "image/jpeg"
                if "covr" in g.tags and g.tags["covr"]:
                    return bytes(g.tags["covr"][0]), "image/jpeg"
    except Exception:  # noqa: BLE001
        pass
    for n in PORTADAS:
        c = p.parent / n
        if c.exists():
            return c.read_bytes(), "image/png" if n.endswith(".png") else "image/jpeg"
    return None


# ───────────────────────── Descargas (solo lo que se puede guardar) ─────────────────────────
descargas = {}   # clave → {"estado": ..., "titulo": ...}


def _limpio(t, n=80):
    t = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "", str(t or "")).strip(" .")
    return (t or "Sin nombre")[:n]


async def descargar(it, calidad="alta"):
    """Guarda en «Descargas» una pista de Internet Archive (colecciones con permiso) o de Audius (si el artista lo permite)."""
    clave = f"{it['fuente']}:{it['ref']}"
    if descargas.get(clave, {}).get("estado") in ("bajando", "lista"):
        return descargas[clave]
    datos = it.get("datos") or {}
    if it["fuente"] == "ia":
        v = (datos.get("calidades") or {})
        url = (v.get(calidad) or v.get("normal") or {}).get("url") or datos.get("url")
        carpeta = RAIZ / "Descargas" / _limpio(it.get("artista") or "Internet Archive") / _limpio(datos.get("album_titulo") or "Sin álbum")
    elif it["fuente"] == "audius":
        if not datos.get("descargable"):
            raise ValueError("El artista no permite descargar esta canción en Audius")
        url = f"{musica.AUDIUS}/tracks/{quote(it['ref'])}/download?app_name={musica.APP}"
        carpeta = RAIZ / "Descargas" / "Audius" / _limpio(it.get("artista") or "Audius")
    else:
        raise ValueError("Solo se puede guardar música de Internet Archive y Audius")
    if not disponible():
        raise ValueError("No encuentro la carpeta de música (I:\\Musica)")
    descargas[clave] = {"estado": "bajando", "titulo": it.get("titulo")}

    async def bajar():
        try:
            async with musica.cliente().stream("GET", url, timeout=None, headers=musica._audius_cab() if it["fuente"] == "audius" else None) as r:
                r.raise_for_status()
                ext = Path(r.url.path).suffix.lower()
                if ext not in EXT:
                    ext = {"audio/flac": ".flac", "audio/ogg": ".ogg", "audio/mp4": ".m4a"}.get(r.headers.get("content-type", "").split(";")[0], ".mp3")
                n = f"{int(it.get('datos', {}).get('pista') or 0):02d} " if (it.get("datos") or {}).get("pista") else ""
                destino = carpeta / f"{n}{_limpio(it.get('titulo'))}{ext}"
                carpeta.mkdir(parents=True, exist_ok=True)
                tmp = destino.with_suffix(destino.suffix + ".parcial")
                with open(tmp, "wb") as fh:
                    async for trozo in r.aiter_bytes():
                        fh.write(trozo)
                tmp.replace(destino)
            descargas[clave]["estado"] = "lista"
            await revisar()
        except Exception as e:  # noqa: BLE001
            logging.warning("Descarga %s: %s", clave, e)
            descargas[clave]["estado"] = "error"
    asyncio.create_task(bajar())
    return descargas[clave]
