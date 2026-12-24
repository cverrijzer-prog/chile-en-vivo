"""Sr. Plex Music · letras de canciones.

1. Tu música (I:\\Musica): la letra guardada dentro del archivo o en un .lrc al lado.
2. LRCLIB (lrclib.net): base abierta y gratuita, con letras sincronizadas. La subió su comunidad,
   sin licencia de los sellos: el usuario eligió usarla para uso personal en la casa.
Se guardan en el PC (también cuando no hay) para no preguntar de nuevo.
"""
import json
import re
import time
from pathlib import Path

import db
import musica
import musica_local

LRCLIB = "https://lrclib.net/api"


def iniciar():
    db.con().executescript(
        """
        CREATE TABLE IF NOT EXISTS mus_letras (
            clave TEXT PRIMARY KEY,
            fuente TEXT, texto TEXT, sincronizada TEXT, instrumental INTEGER, fecha REAL
        );
        """
    )
    db.con().commit()


def leer_lrc(texto):
    """Formato LRC: [mm:ss.xx] línea → lista de {t, l}."""
    lineas = []
    for fila in (texto or "").splitlines():
        marcas = re.findall(r"\[(\d+):(\d+(?:[.:]\d+)?)\]", fila)
        letra = re.sub(r"\[[^\]]*\]", "", fila).strip()
        for m, sg in marcas:
            lineas.append({"t": round(int(m) * 60 + float(sg.replace(":", ".")), 2), "l": letra})
    lineas.sort(key=lambda x: x["t"])
    return lineas or None


def limpiar_titulo(t):
    t = re.sub(r"\s*[-–]\s*(\d{4}\s*)?(remaster(ed)?|remasterizado|live|en vivo|mono|stereo|single version|radio edit)[^-]*$", "", t or "", flags=re.I)
    t = re.sub(r"\s*[\(\[][^\)\]]*(remaster|live|version|edit|feat\.?|ft\.)[^\)\]]*[\)\]]", "", t, flags=re.I)
    return re.sub(r"\s+feat\..*$", "", t, flags=re.I).strip()


def _de_archivo(rel):
    """Letra dentro del archivo (ID3 USLT/SYLT, Vorbis LYRICS, MP4 ©lyr) o en un .lrc al lado."""
    p = musica_local._ruta_segura(rel)
    lrc = p.with_suffix(".lrc")
    if lrc.exists():
        t = lrc.read_text(encoding="utf-8", errors="ignore")
        return {"texto": re.sub(r"\[[^\]]*\]", "", t).strip(), "sincronizada": leer_lrc(t)}
    try:
        from mutagen import File as MFile
        f = MFile(p)
        if f is None or f.tags is None:
            return None
        texto = None
        for k in list(getattr(f.tags, "keys", lambda: [])()):
            v = f.tags[k]
            if k.startswith("USLT"):
                texto = str(v.text)
            elif k.upper() in ("LYRICS", "UNSYNCEDLYRICS", "©LYR"):
                texto = str(v[0] if isinstance(v, list) else v)
        if texto and texto.strip():
            return {"texto": re.sub(r"\[[^\]]*\]", "", texto).strip(), "sincronizada": leer_lrc(texto)}
    except Exception:  # noqa: BLE001
        pass
    return None


async def _de_lrclib(titulo, artista, album, duracion):
    params = {"track_name": titulo, "artist_name": artista or ""}
    if album:
        params["album_name"] = album
    if duracion:
        params["duration"] = int(duracion)
    d = None
    try:
        r = await musica.cliente().get(f"{LRCLIB}/get", params=params, timeout=10)
        if r.status_code == 200:
            d = r.json()
    except Exception:  # noqa: BLE001
        d = None
    if not d:   # sin coincidencia exacta: se busca y se elige la de duración más parecida
        try:
            r = await musica.cliente().get(f"{LRCLIB}/search", params={"track_name": titulo, "artist_name": artista or ""}, timeout=10)
            lista = r.json() if r.status_code == 200 else []
            if lista:
                lista.sort(key=lambda x: (not x.get("syncedLyrics"), abs((x.get("duration") or 0) - (duracion or 0))))
                d = lista[0]
        except Exception:  # noqa: BLE001
            d = None
    if not d:
        return None
    return {"texto": (d.get("plainLyrics") or "").strip() or None, "sincronizada": leer_lrc(d.get("syncedLyrics")),
            "instrumental": bool(d.get("instrumental"))}


async def buscar(it):
    titulo = limpiar_titulo(it.get("titulo"))
    artista = (it.get("artista") or "").split(",")[0].split(" · ")[0].strip()
    datos = it.get("datos") or {}
    clave = f"{it.get('fuente')}:{it.get('ref')}"
    guardada = db.q("SELECT * FROM mus_letras WHERE clave=?", (clave,), uno=True)
    if guardada and (guardada["texto"] or guardada["instrumental"] or guardada["fecha"] > time.time() - 7 * 86400):
        return {"fuente": guardada["fuente"], "texto": guardada["texto"], "instrumental": bool(guardada["instrumental"]),
                "sincronizada": json.loads(guardada["sincronizada"]) if guardada["sincronizada"] else None}
    res, fuente = None, None
    if it.get("fuente") == "local":
        res, fuente = _de_archivo(it.get("ref")), "archivo"
    if not res or not res.get("texto"):
        res, fuente = await _de_lrclib(titulo, artista, datos.get("album_titulo") or datos.get("album"), it.get("duracion")), "lrclib"
    res = res or {}
    db.insertar(
        "INSERT OR REPLACE INTO mus_letras(clave, fuente, texto, sincronizada, instrumental, fecha) VALUES(?,?,?,?,?,?)",
        (clave, fuente if res.get("texto") else None, res.get("texto"),
         json.dumps(res["sincronizada"]) if res.get("sincronizada") else None, int(bool(res.get("instrumental"))), time.time()),
    )
    return {"fuente": fuente if res.get("texto") else None, "texto": res.get("texto"),
            "sincronizada": res.get("sincronizada"), "instrumental": bool(res.get("instrumental"))}
