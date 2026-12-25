"""Sr. Plex Music · conexión oficial con Spotify (cuenta Premium de cada usuario).

Se usa la Web API (buscar, álbumes, listas) y el Web Playback SDK (reproductor oficial en el
navegador del PC). En el celular y la TV, Sr. Plex Music controla la app oficial de Spotify
(Spotify Connect). Nada se descarga: Spotify solo se escucha en línea.

El .env del PC tiene SPOTIFY_CLIENT_ID y SPOTIFY_CLIENT_SECRET (nunca van al repositorio).
Los permisos de cada usuario se guardan cifrados en la base de datos del PC.
"""
import base64
import hashlib
import os
import secrets
import time
from urllib.parse import urlencode

import httpx
from cryptography.fernet import Fernet, InvalidToken

import db

API = "https://api.spotify.com/v1"
CUENTAS = "https://accounts.spotify.com"
PERMISOS = " ".join([
    "streaming", "user-read-private", "user-read-email",
    "user-read-playback-state", "user-modify-playback-state", "user-read-currently-playing",
    "user-library-read", "user-library-modify", "playlist-read-private", "playlist-read-collaborative",
    "user-read-recently-played", "user-top-read",
])


def _id():
    return (os.environ.get("SPOTIFY_CLIENT_ID") or "").strip()


def _secreto():
    return (os.environ.get("SPOTIFY_CLIENT_SECRET") or "").strip()


def configurado():
    return bool(_id() and _secreto())


def redireccion():
    return (os.environ.get("SPOTIFY_REDIRECT") or "https://plex.tail203bf.ts.net/music/spotify/callback").strip()


def _caja():
    clave = hashlib.sha256(("srplex-music|" + _secreto()).encode()).digest()
    return Fernet(base64.urlsafe_b64encode(clave))


def _cifrar(t):
    return _caja().encrypt(t.encode()).decode()


def _descifrar(t):
    try:
        return _caja().decrypt(t.encode()).decode()
    except (InvalidToken, ValueError):
        return None


def iniciar():
    db.con().executescript(
        """
        CREATE TABLE IF NOT EXISTS mus_spotify (
            usuario_id INTEGER PRIMARY KEY,
            acceso TEXT,                 -- cifrado
            renovar TEXT,                -- cifrado
            expira REAL,
            nombre TEXT,
            conectado TEXT
        );
        -- listas y álbumes de Spotify que se tocaron desde Sr. Plex (para ordenar los accesos rápidos)
        CREATE TABLE IF NOT EXISTS mus_sp_tocado (
            usuario_id INTEGER,
            uri TEXT,
            t REAL
        );
        CREATE INDEX IF NOT EXISTS mus_sp_tocado_u ON mus_sp_tocado(usuario_id, t);
        """
    )
    db.con().commit()


# ───────────────────────── Conectar la cuenta ─────────────────────────
_estados = {}   # state → (usuario_id, vence)


def url_conectar(uid):
    for k in [k for k, v in _estados.items() if v[1] < time.time()]:
        _estados.pop(k, None)
    st = secrets.token_urlsafe(24)
    _estados[st] = (uid, time.time() + 600)
    return f"{CUENTAS}/authorize?" + urlencode({
        "response_type": "code", "client_id": _id(), "scope": PERMISOS,
        "redirect_uri": redireccion(), "state": st, "show_dialog": "true",
    })


async def _token(datos):
    async with httpx.AsyncClient(timeout=15) as c:
        r = await c.post(f"{CUENTAS}/api/token", data=datos, auth=(_id(), _secreto()))
    if r.status_code != 200:
        raise RuntimeError(f"Spotify no aceptó la conexión ({r.status_code}): {r.text[:200]}")
    return r.json()


def _guardar(uid, t, nombre=None):
    actual = db.q("SELECT * FROM mus_spotify WHERE usuario_id=?", (uid,), uno=True)
    renovar = t.get("refresh_token")
    renovar_c = _cifrar(renovar) if renovar else (actual or {}).get("renovar")
    db.insertar(
        "INSERT INTO mus_spotify(usuario_id, acceso, renovar, expira, nombre, conectado) VALUES(?,?,?,?,?,?) "
        "ON CONFLICT(usuario_id) DO UPDATE SET acceso=excluded.acceso, renovar=excluded.renovar, expira=excluded.expira, "
        "nombre=COALESCE(excluded.nombre, mus_spotify.nombre)",
        (uid, _cifrar(t["access_token"]), renovar_c, time.time() + int(t.get("expires_in", 3600)) - 60, nombre, db.ahora()),
    )


async def recibir(code, state):
    """Vuelta desde Spotify después de que el usuario aceptó. Devuelve el usuario_id."""
    v = _estados.pop(state or "", None)
    if not v or v[1] < time.time():
        raise RuntimeError("El enlace venció. Vuelve a tocar «Conectar Spotify».")
    uid = v[0]
    t = await _token({"grant_type": "authorization_code", "code": code, "redirect_uri": redireccion()})
    nombre = None
    try:
        async with httpx.AsyncClient(timeout=15) as c:
            r = await c.get(f"{API}/me", headers={"Authorization": "Bearer " + t["access_token"]})
        if r.status_code == 200:
            nombre = r.json().get("display_name") or r.json().get("id")
    except httpx.HTTPError:
        pass
    _guardar(uid, t, nombre)
    return uid


def desconectar(uid):
    db.insertar("DELETE FROM mus_spotify WHERE usuario_id=?", (uid,))


def estado(uid):
    f = db.q("SELECT nombre, conectado FROM mus_spotify WHERE usuario_id=?", (uid,), uno=True)
    return {"configurado": configurado(), "conectado": bool(f), "nombre": (f or {}).get("nombre")}


async def acceso(uid):
    """Token vigente del usuario (lo renueva si venció). None si no está conectado."""
    f = db.q("SELECT * FROM mus_spotify WHERE usuario_id=?", (uid,), uno=True)
    if not f:
        return None
    if f["expira"] and f["expira"] > time.time():
        a = _descifrar(f["acceso"] or "")
        if a:
            return a
    renovar = _descifrar(f["renovar"] or "")
    if not renovar:
        desconectar(uid)
        return None
    try:
        t = await _token({"grant_type": "refresh_token", "refresh_token": renovar})
    except RuntimeError:
        desconectar(uid)   # el usuario quitó el permiso en Spotify
        return None
    _guardar(uid, t)
    return t["access_token"]


# ───────────────────────── Web API ─────────────────────────
_cache = {}


class SinConexion(Exception):
    pass


async def pedir(uid, metodo, ruta, params=None, cuerpo=None, guardar=0):
    tok = await acceso(uid)
    if not tok:
        raise SinConexion("Conecta tu cuenta de Spotify en Ajustes")
    k = f"{uid}|{ruta}|{sorted((params or {}).items())}"
    if metodo == "GET" and guardar and k in _cache and _cache[k][0] > time.time():
        return _cache[k][1]
    async with httpx.AsyncClient(timeout=15) as c:
        r = await c.request(metodo, API + ruta, params=params, json=cuerpo, headers={"Authorization": "Bearer " + tok})
    if r.status_code == 429:
        raise RuntimeError(f"Spotify pide esperar {r.headers.get('retry-after', 'unos')} segundos")
    if r.status_code == 401:
        raise SinConexion("Spotify cerró la sesión: vuelve a conectarla en Ajustes")
    if r.status_code >= 400:
        raise RuntimeError(f"Spotify respondió {r.status_code}")
    d = r.json() if r.content and "json" in r.headers.get("content-type", "") else {}
    if metodo == "GET" and guardar:
        _cache[k] = (time.time() + guardar, d)
        if len(_cache) > 300:
            for kk in sorted(_cache, key=lambda x: _cache[x][0])[:60]:
                _cache.pop(kk, None)
    return d


def _imagen(imgs):
    imgs = imgs or []
    medio = [i for i in imgs if (i.get("width") or 0) >= 250]
    return (medio[-1] if medio else (imgs[0] if imgs else {})).get("url")


def pista(t, album=None):
    if not t or not t.get("id"):
        return None
    al = t.get("album") or album or {}
    return {
        "fuente": "spotify", "tipo": "pista", "ref": t["id"], "titulo": t.get("name") or "Sin título",
        "artista": ", ".join(a.get("name", "") for a in (t.get("artists") or [])[:3]),
        "imagen": _imagen(al.get("images")), "duracion": round((t.get("duration_ms") or 0) / 1000) or None,
        "datos": {"uri": t.get("uri") or f"spotify:track:{t['id']}", "album": al.get("id"), "album_titulo": al.get("name"),
                  "web": (t.get("external_urls") or {}).get("spotify"), "calidad": "Spotify"},
    }


def album(a):
    return {
        "fuente": "spotify", "tipo": "album", "ref": "album/" + a["id"], "titulo": a.get("name"),
        "artista": " · ".join(filter(None, [", ".join(x.get("name", "") for x in (a.get("artists") or [])[:2]),
                                            (a.get("release_date") or "")[:4]])),
        "imagen": _imagen(a.get("images")), "datos": {"web": (a.get("external_urls") or {}).get("spotify")},
    }


def lista_sp(p):
    return {
        "fuente": "spotify", "tipo": "album", "ref": "playlist/" + p["id"], "titulo": p.get("name"),
        "artista": "Lista de " + ((p.get("owner") or {}).get("display_name") or "Spotify"),
        "imagen": _imagen(p.get("images")), "datos": {"web": (p.get("external_urls") or {}).get("spotify")},
    }


def artista(a):
    return {
        "fuente": "spotify", "tipo": "album", "ref": "artist/" + a["id"], "titulo": a.get("name"), "artista": "Artista",
        "imagen": _imagen(a.get("images")), "datos": {"web": (a.get("external_urls") or {}).get("spotify")},
    }


async def buscar(uid, q):
    # desde febrero 2026 Spotify entrega como máximo 10 resultados por tipo
    d = await pedir(uid, "GET", "/search", {"q": q, "type": "track,album,artist,playlist", "limit": 10}, guardar=600)
    return {
        "pistas": [x for x in (pista(t) for t in (d.get("tracks") or {}).get("items") or []) if x],
        "albumes": [album(a) for a in (d.get("albums") or {}).get("items") or [] if a],
        "artistas": [artista(a) for a in (d.get("artists") or {}).get("items") or [] if a],
        "listas": [lista_sp(p) for p in (d.get("playlists") or {}).get("items") or [] if p],
    }


def _items_lista(d):
    bloque = d.get("items") if isinstance(d.get("items"), dict) else (d.get("tracks") or d)
    out = []
    for x in (bloque.get("items") or []):
        t = x.get("item") or x.get("track")
        if t and t.get("type", "track") == "track":
            p = pista(t)
            if p:
                out.append(p)
    return out


async def abrir(uid, ref):
    """Álbum, lista o artista de Spotify, con sus canciones."""
    tipo, _, sid = ref.partition("/")
    if tipo == "album":
        a = await pedir(uid, "GET", f"/albums/{sid}", guardar=3600)
        base = album(a)
        base["pistas"] = [x for x in (pista(t, a) for t in (a.get("tracks") or {}).get("items") or []) if x]
        for x in base["pistas"]:
            x["datos"]["contexto"] = f"spotify:album:{sid}"
        return base
    if tipo == "playlist":
        p = await pedir(uid, "GET", f"/playlists/{sid}", guardar=600)
        base = lista_sp(p)
        pistas = _items_lista(p)
        if not pistas:
            try:
                pistas = _items_lista(await pedir(uid, "GET", f"/playlists/{sid}/items", {"limit": 100}, guardar=600))
            except RuntimeError:
                pass
        for x in pistas:
            x["datos"]["contexto"] = f"spotify:playlist:{sid}"
        base["pistas"] = pistas
        return base
    if tipo == "artist":
        a = await pedir(uid, "GET", f"/artists/{sid}", guardar=3600)
        base = artista(a)
        # Spotify quitó «canciones más populares del artista»: se buscan sus canciones
        d = await pedir(uid, "GET", "/search", {"q": f'artist:"{a.get("name")}"', "type": "track", "limit": 10}, guardar=3600)
        base["pistas"] = [x for x in (pista(t) for t in (d.get("tracks") or {}).get("items") or []) if x]
        try:
            al = await pedir(uid, "GET", f"/artists/{sid}/albums", {"include_groups": "album,single", "limit": 20}, guardar=3600)
            base["albumes"] = [album(x) for x in al.get("items") or [] if x]
        except RuntimeError:
            base["albumes"] = []
        return base
    raise RuntimeError("No sé abrir eso")


async def _paginas(uid, ruta, params, clave_items="items", tope=2000, guardar=300):
    """Recorre las páginas de Spotify (50 por página) hasta `tope` elementos."""
    out, offset = [], 0
    while len(out) < tope:
        d = await pedir(uid, "GET", ruta, {**params, "limit": 50, "offset": offset}, guardar=guardar)
        bloque = d.get(clave_items) if clave_items in d else d
        items = (bloque or {}).get("items") if isinstance(bloque, dict) else bloque
        items = items or []
        out += items
        if len(items) < 50 or not (d.get("next") or (isinstance(bloque, dict) and bloque.get("next"))):
            break
        offset += 50
    return out[:tope]


def de_spotify(p):
    """Listas hechas por Spotify («This Is…», «Mix…»): Spotify no deja que otras apps lean sus canciones."""
    return ((p.get("owner") or {}).get("id") or "").lower() == "spotify"


async def mis_listas(uid):
    return [lista_sp(p) for p in await _paginas(uid, "/me/playlists", {}, tope=300)
            if p and p.get("id") and not de_spotify(p)]


async def mis_canciones(uid, tope=2000):
    return [x for x in (pista(i.get("track")) for i in await _paginas(uid, "/me/tracks", {}, tope=tope)) if x]


async def mis_albumes(uid):
    return [album(i["album"]) for i in await _paginas(uid, "/me/albums", {}, tope=500) if i.get("album")]


async def mis_artistas(uid):
    out, despues = [], None
    for _ in range(10):   # esta lista va por cursor, no por número de página
        p = {"type": "artist", "limit": 50}
        if despues:
            p["after"] = despues
        d = (await pedir(uid, "GET", "/me/following", p, guardar=300)).get("artists") or {}
        out += [artista(a) for a in d.get("items") or [] if a]
        despues = (d.get("cursors") or {}).get("after")
        if not despues:
            break
    return out


async def recientes(uid):
    d = await pedir(uid, "GET", "/me/player/recently-played", {"limit": 50}, guardar=60)
    vistos, out = set(), []
    for i in d.get("items") or []:
        p = pista(i.get("track"))
        if p and p["ref"] not in vistos:
            vistos.add(p["ref"])
            out.append(p)
    return out


def anotar_tocado(uid, uri):
    """Una lista o álbum que se tocó desde Sr. Plex. Se guardan los últimos 30 días."""
    c = db.con()
    c.execute("DELETE FROM mus_sp_tocado WHERE t < ?", (time.time() - 30 * 86400,))
    c.execute("INSERT INTO mus_sp_tocado (usuario_id, uri, t) VALUES (?, ?, ?)", (uid, uri, time.time()))
    c.commit()


async def accesos(uid, n=8):
    """Parecido a los «accesos rápidos» de la app de Spotify (que Spotify no comparte).
    Se ordenan por lo que MÁS escuchas, con un empujón a lo más reciente:
      · cada canción de las últimas 50 escuchadas en Spotify suma 1 a su lista, álbum o artista;
      · cada vez que tocaste esa lista o álbum desde Sr. Plex en los últimos 30 días suma 2;
      · lo escuchado más recientemente suma un poco más (8, 7, 6… según el orden).
    Si faltan, se completa con tus listas."""
    puntos, ultimo = {}, {}
    d = await pedir(uid, "GET", "/me/player/recently-played", {"limit": 50}, guardar=60)
    orden = []
    for i in d.get("items") or []:
        uri = (i.get("context") or {}).get("uri") or ""
        tipo = uri.replace("spotify:", "").partition(":")[0]
        if tipo not in ("playlist", "album", "artist"):
            continue   # canciones sueltas: no cuentan
        puntos[uri] = puntos.get(uri, 0) + 1
        if uri not in orden:
            orden.append(uri)
    filas = db.con().execute(
        "SELECT uri, COUNT(*), MAX(t) FROM mus_sp_tocado WHERE usuario_id=? AND t>? GROUP BY uri",
        (uid, time.time() - 30 * 86400)).fetchall()
    for uri, veces, t in filas:
        puntos[uri] = puntos.get(uri, 0) + 2 * veces
        ultimo[uri] = t
    # empujón por lo reciente: primero lo de Spotify, después lo tocado desde Sr. Plex
    recientes_sp = orden[:8]
    recientes_sr = [u for u, _ in sorted(ultimo.items(), key=lambda x: -x[1])][:8]
    for lista_rec in (recientes_sp, recientes_sr):
        for k, uri in enumerate(lista_rec):
            puntos[uri] = puntos.get(uri, 0) + (8 - k) * 0.5
    out = []
    for uri in sorted(puntos, key=lambda u: -puntos[u]):
        if len(out) >= n:
            break
        tipo, _, cid = uri.replace("spotify:", "").partition(":")
        try:
            if tipo == "playlist":
                pl = await pedir(uid, "GET", f"/playlists/{cid}", {"fields": "id,name,images,owner(id,display_name),external_urls"}, guardar=3600)
                if de_spotify(pl):
                    continue   # no se puede abrir: quedaría con 0 canciones
                out.append(lista_sp(pl))
            elif tipo == "album":
                out.append(album(await pedir(uid, "GET", f"/albums/{cid}", guardar=3600)))
            elif tipo == "artist":
                out.append(artista(await pedir(uid, "GET", f"/artists/{cid}", guardar=3600)))
        except RuntimeError:
            pass   # listas de Spotify («This Is…»): bloqueadas para otras apps
    if len(out) < n:
        try:
            ya = {x["ref"] for x in out}
            out += [x for x in await mis_listas(uid) if x["ref"] not in ya][: n - len(out)]
        except RuntimeError:
            pass
    return out


async def top(uid, tipo="tracks", periodo="short_term"):
    d = await pedir(uid, "GET", f"/me/top/{tipo}", {"limit": 50, "time_range": periodo}, guardar=3600)
    if tipo == "artists":
        return [artista(a) for a in d.get("items") or [] if a]
    return [x for x in (pista(t) for t in d.get("items") or []) if x]


async def biblioteca(uid):
    """Todo lo de la cuenta de Spotify del usuario. Cada parte por separado: si una falla, las otras siguen."""
    import asyncio
    partes = {
        "accesos": accesos(uid), "listas": mis_listas(uid), "gusta": mis_canciones(uid, tope=50), "albumes": mis_albumes(uid),
        "artistas": mis_artistas(uid), "recientes": recientes(uid),
        "top_mes": top(uid, "tracks", "short_term"), "top_anio": top(uid, "tracks", "long_term"),
        "top_artistas": top(uid, "artists", "medium_term"),
    }
    res = await asyncio.gather(*partes.values(), return_exceptions=True)
    salida, errores = {}, {}
    for k, r in zip(partes, res):
        if isinstance(r, SinConexion):
            raise r
        if isinstance(r, Exception):
            salida[k], errores[k] = [], str(r)
        else:
            salida[k] = r
    salida["errores"] = errores
    try:
        salida["gusta_total"] = (await pedir(uid, "GET", "/me/tracks", {"limit": 1}, guardar=300)).get("total")
    except Exception:  # noqa: BLE001
        salida["gusta_total"] = None
    return salida


async def me_gusta(uid, tid, si=True):
    """♡ en Sr. Plex = «Me gusta» en Spotify (y al revés)."""
    metodo = "PUT" if si else "DELETE"
    try:
        await pedir(uid, metodo, "/me/library", {"uris": f"spotify:track:{tid}"})
    except RuntimeError:
        await pedir(uid, metodo, "/me/tracks", {"ids": tid})   # forma antigua, por si acaso
    for k in [k for k in _cache if k.startswith(f"{uid}|/me/tracks")]:
        _cache.pop(k, None)


async def dispositivos(uid):
    d = await pedir(uid, "GET", "/me/player/devices")
    return [{"id": x.get("id"), "nombre": x.get("name"), "tipo": x.get("type"), "activo": x.get("is_active")}
            for x in d.get("devices") or [] if x.get("id") and not x.get("is_restricted")]
