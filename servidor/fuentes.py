"""Fuentes de precios: Mercado Libre, eBay y SoloTodo.

Cada fuente entrega resultados con el mismo formato:
  fuente, ref, nombre, precio (CLP), precio_normal (CLP o None),
  precio_original, moneda, tienda, url, foto, condicion, envio
"""
import asyncio
import base64
import contextvars
import os
import re
import time
from urllib.parse import urlencode

import httpx

import db

UA = "SrPlexOfertas/1.0 (uso personal)"
TIEMPO = httpx.Timeout(20.0)
_cliente = None


def cliente():
    global _cliente
    if _cliente is None:
        _cliente = httpx.AsyncClient(timeout=TIEMPO, headers={"User-Agent": UA}, follow_redirects=True)
    return _cliente


def env(nombre, defecto=""):
    return (os.environ.get(nombre) or defecto).strip()


class ErrorFuente(Exception):
    pass


# Usuario que hace la búsqueda (para el tope de Google por usuario)
usuario_actual = contextvars.ContextVar("usuario_actual", default=None)


# ───────────────────────── Dólar ─────────────────────────
_dolar = {"valor": None, "hasta": 0}


async def dolar():
    """Valor del dólar en pesos (mindicador.cl), con respaldo en USD_CLP."""
    if _dolar["valor"] and time.time() < _dolar["hasta"]:
        return _dolar["valor"]
    try:
        r = await cliente().get("https://mindicador.cl/api/dolar")
        r.raise_for_status()
        valor = float(r.json()["serie"][0]["valor"])
        _dolar.update(valor=valor, hasta=time.time() + 6 * 3600)
        return valor
    except Exception:
        respaldo = float(env("USD_CLP", "950") or 950)
        return _dolar["valor"] or respaldo


def entero(x):
    try:
        return int(round(float(x)))
    except (TypeError, ValueError):
        return None


# ───────────────────────── Mercado Libre ─────────────────────────
ML_API = "https://api.mercadolibre.com"
ML_REDIRECT = "https://www.google.com"
_ml_app = {"token": None, "hasta": 0}


def ml_configurado():
    return bool(env("ML_CLIENT_ID") and env("ML_CLIENT_SECRET"))


def ml_url_login():
    return "https://auth.mercadolibre.cl/authorization?" + urlencode(
        {"response_type": "code", "client_id": env("ML_CLIENT_ID"), "redirect_uri": ML_REDIRECT}
    )


async def ml_canjear_codigo(codigo):
    """Canjea el código que aparece en la URL de google.com tras iniciar sesión."""
    codigo = codigo.strip()
    m = re.search(r"code=([^&\s]+)", codigo)
    if m:
        codigo = m.group(1)
    r = await cliente().post(
        f"{ML_API}/oauth/token",
        data={
            "grant_type": "authorization_code",
            "client_id": env("ML_CLIENT_ID"),
            "client_secret": env("ML_CLIENT_SECRET"),
            "code": codigo,
            "redirect_uri": ML_REDIRECT,
        },
        headers={"Accept": "application/json"},
    )
    if r.status_code != 200:
        raise ErrorFuente(f"Mercado Libre rechazó el código ({r.status_code}): {r.text[:200]}")
    _ml_guardar(r.json())


def _ml_guardar(d):
    db.guardar_ajuste(
        "ml_usuario",
        {
            "access_token": d["access_token"],
            "refresh_token": d.get("refresh_token") or (db.ajuste("ml_usuario") or {}).get("refresh_token"),
            "hasta": time.time() + int(d.get("expires_in", 21600)) - 300,
        },
    )


async def _ml_token_usuario():
    u = db.ajuste("ml_usuario")
    if not u:
        return None
    if time.time() < u.get("hasta", 0):
        return u["access_token"]
    if not u.get("refresh_token"):
        return None
    r = await cliente().post(
        f"{ML_API}/oauth/token",
        data={
            "grant_type": "refresh_token",
            "client_id": env("ML_CLIENT_ID"),
            "client_secret": env("ML_CLIENT_SECRET"),
            "refresh_token": u["refresh_token"],
        },
        headers={"Accept": "application/json"},
    )
    if r.status_code != 200:
        db.guardar_ajuste("ml_usuario", None)
        return None
    _ml_guardar(r.json())
    return db.ajuste("ml_usuario")["access_token"]


async def _ml_token_app():
    if _ml_app["token"] and time.time() < _ml_app["hasta"]:
        return _ml_app["token"]
    r = await cliente().post(
        f"{ML_API}/oauth/token",
        data={
            "grant_type": "client_credentials",
            "client_id": env("ML_CLIENT_ID"),
            "client_secret": env("ML_CLIENT_SECRET"),
        },
        headers={"Accept": "application/json"},
    )
    if r.status_code != 200:
        return None
    d = r.json()
    _ml_app.update(token=d["access_token"], hasta=time.time() + int(d.get("expires_in", 21600)) - 300)
    return _ml_app["token"]


async def _ml_get(ruta, params=None):
    if not ml_configurado():
        raise ErrorFuente("Mercado Libre: faltan ML_CLIENT_ID y ML_CLIENT_SECRET en el archivo .env")
    ultimo = None
    for obtener in (_ml_token_usuario, _ml_token_app):
        token = await obtener()
        if not token:
            continue
        r = await cliente().get(f"{ML_API}{ruta}", params=params, headers={"Authorization": f"Bearer {token}"})
        if r.status_code == 200:
            return r.json()
        ultimo = r
    if ultimo is None:
        raise ErrorFuente("Mercado Libre: falta iniciar sesión (abre la página del servidor → Ajustes → Mercado Libre)")
    raise ErrorFuente(f"Mercado Libre respondió {ultimo.status_code}: {ultimo.text[:200]}")


def _ml_foto(item):
    fotos = item.get("pictures") or []
    url = (fotos[0].get("secure_url") or fotos[0].get("url")) if fotos else (item.get("secure_thumbnail") or item.get("thumbnail"))
    if not url:
        return None
    url = url.replace("http://", "https://")
    return re.sub(r"-[A-Z]\.(jpg|webp)$", r"-O.\1", url)


def _ml_resultado(item):
    precio = entero(item.get("price"))
    normal = entero(item.get("original_price"))
    envio = item.get("shipping") or {}
    return {
        "fuente": "ml",
        "ref": item["id"],
        "nombre": item.get("title", ""),
        "precio": precio,
        "precio_normal": normal if normal and precio and normal > precio else None,
        "precio_original": item.get("price"),
        "moneda": item.get("currency_id", "CLP"),
        "tienda": "Mercado Libre",
        "url": item.get("permalink"),
        "foto": _ml_foto(item),
        "condicion": {"new": "nuevo", "used": "usado"}.get(item.get("condition")),
        "envio": "Envío gratis" if envio.get("free_shipping") else None,
        "disponible": item.get("status", "active") == "active",
    }


def ml_bloqueado():
    """Mercado Libre bloquea su buscador a apps no certificadas (403 de «PolicyAgent»). Se recuerda un día
    para no mostrar el error en cada búsqueda; al día siguiente se vuelve a probar (por si la certifican)."""
    b = db.ajuste("ml_bloqueado") or {}
    return bool(b) and time.time() < b.get("hasta", 0)


def _es_bloqueo(e):
    # 403 de cualquier tipo: «PolicyAgent» en el buscador y «forbidden» en el catálogo
    t = str(e)
    return "PolicyAgent" in t or "PA_UNAUTHORIZED" in t or "respondió 403" in t


async def _ml_catalogo(consulta, limite):
    """Segunda puerta: el buscador del catálogo de productos y, por cada producto, la publicación ganadora."""
    d = await _ml_get("/products/search", {"site_id": "MLC", "status": "active", "q": consulta, "limit": min(limite, 10)})
    productos = d.get("results", [])[:10]

    async def uno(p):
        try:
            it = await _ml_get(f"/products/{p['id']}/items", {"limit": 1})
            item = (it.get("results") or [None])[0]
        except ErrorFuente:
            return None
        if not item:
            return None
        foto = ((p.get("pictures") or [{}])[0]).get("url")
        return {
            "fuente": "ml", "ref": item.get("item_id") or p["id"], "nombre": p.get("name", ""),
            "precio": entero(item.get("price")), "precio_normal": None, "precio_original": item.get("price"),
            "moneda": item.get("currency_id", "CLP"), "tienda": "Mercado Libre",
            "url": p.get("permalink") or f"https://www.mercadolibre.cl/p/{p['id']}",
            "foto": foto, "condicion": {"new": "nuevo", "used": "usado"}.get(item.get("condition")),
            "envio": "Envío gratis" if (item.get("shipping") or {}).get("free_shipping") else None, "disponible": True,
        }
    return [r for r in await asyncio.gather(*[uno(p) for p in productos]) if r and r.get("precio")]


async def ml_buscar(consulta, limite=20):
    if ml_bloqueado():
        return []
    try:
        d = await _ml_get("/sites/MLC/search", {"q": consulta, "limit": limite})
        return [_ml_resultado(i) for i in d.get("results", []) if i.get("currency_id", "CLP") == "CLP"]
    except ErrorFuente as e:
        if not _es_bloqueo(e):
            raise
    try:
        r = await _ml_catalogo(consulta, limite)
        db.guardar_ajuste("ml_bloqueado", None)
        return r
    except ErrorFuente as e:
        if not _es_bloqueo(e):
            raise
        db.guardar_ajuste("ml_bloqueado", {"hasta": time.time() + 24 * 3600, "desde": time.time()})
        return []   # sin mensaje rojo: se avisa en Ajustes → Fuentes


async def ml_producto(ref):
    return _ml_resultado(await _ml_get(f"/items/{ref}"))


# ───────────────────────── eBay ─────────────────────────
EBAY_API = "https://api.ebay.com"
_ebay = {"token": None, "hasta": 0}


def ebay_configurado():
    return bool(env("EBAY_CLIENT_ID") and env("EBAY_CLIENT_SECRET"))


async def _ebay_token():
    if _ebay["token"] and time.time() < _ebay["hasta"]:
        return _ebay["token"]
    if not ebay_configurado():
        raise ErrorFuente("eBay: faltan EBAY_CLIENT_ID y EBAY_CLIENT_SECRET en el archivo .env")
    basico = base64.b64encode(f"{env('EBAY_CLIENT_ID')}:{env('EBAY_CLIENT_SECRET')}".encode()).decode()
    r = await cliente().post(
        f"{EBAY_API}/identity/v1/oauth2/token",
        data={"grant_type": "client_credentials", "scope": "https://api.ebay.com/oauth/api_scope"},
        headers={"Authorization": f"Basic {basico}", "Content-Type": "application/x-www-form-urlencoded"},
    )
    if r.status_code != 200:
        raise ErrorFuente(f"eBay rechazó las claves ({r.status_code}): {r.text[:200]}")
    d = r.json()
    _ebay.update(token=d["access_token"], hasta=time.time() + int(d.get("expires_in", 7200)) - 300)
    return _ebay["token"]


async def _ebay_get(ruta, params=None):
    token = await _ebay_token()
    r = await cliente().get(
        f"{EBAY_API}{ruta}",
        params=params,
        headers={
            "Authorization": f"Bearer {token}",
            "X-EBAY-C-MARKETPLACE-ID": env("EBAY_MARKETPLACE", "EBAY_US"),
            "X-EBAY-C-ENDUSERCTX": "contextualLocation=country=CL",
        },
    )
    if r.status_code != 200:
        raise ErrorFuente(f"eBay respondió {r.status_code}: {r.text[:200]}")
    return r.json()


async def _ebay_resultado(i):
    usd = await dolar()
    precio = i.get("price") or {}
    valor = float(precio.get("value") or 0)
    moneda = precio.get("currency", "USD")
    clp = entero(valor * usd) if moneda == "USD" else entero(valor)
    envio, envio_clp = None, None
    opciones = i.get("shippingOptions") or []
    if opciones:
        costo = opciones[0].get("shippingCost") or {}
        if costo.get("value") is not None:
            monto = float(costo["value"])
            # eBay puede informar el envío en otra moneda que el precio (con ubicación Chile, a veces en CLP)
            pesos = monto if costo.get("currency") == "CLP" else monto * usd
            envio_clp = entero(pesos)
            envio = "Envío gratis" if monto == 0 else "Envío " + "$" + f"{envio_clp:,}".replace(",", ".")
    foto = (i.get("image") or {}).get("imageUrl")
    cond = (i.get("condition") or "").lower()
    return {
        "fuente": "ebay",
        "ref": i["itemId"],
        "nombre": i.get("title", ""),
        "precio": clp,
        "precio_normal": None,
        "precio_original": valor,
        "moneda": moneda,
        "tienda": "eBay",  # sin el usuario del vendedor: la app no guarda datos de usuarios de eBay
        "url": i.get("itemWebUrl"),
        "foto": foto,
        "condicion": "nuevo" if cond.startswith("new") or cond == "nuevo" else ("usado" if cond else None),
        "envio": envio,
        "envio_clp": envio_clp,
        "disponible": True,
    }


async def ebay_buscar(consulta, limite=20):
    params = {"q": consulta, "limit": limite}
    filtro = env("EBAY_FILTRO", "deliveryCountry:CL")
    if filtro:
        params["filter"] = filtro
    d = await _ebay_get("/buy/browse/v1/item_summary/search", params)
    return [await _ebay_resultado(i) for i in d.get("itemSummaries", [])]


async def ebay_producto(ref):
    return await _ebay_resultado(await _ebay_get(f"/buy/browse/v1/item/{ref}"))


# ───────────────────────── SoloTodo ─────────────────────────
ST_API = "https://api.solotodo.com"
ST_PUB = "https://publicapi.solotodo.com"
_st_tiendas = {"mapa": None, "hasta": 0}


async def _st_get(url, params=None):
    r = await cliente().get(url, params=params, headers={"Accept": "application/json"})
    if r.status_code != 200:
        raise ErrorFuente(f"SoloTodo respondió {r.status_code}: {r.text[:200]}")
    return r.json()


async def _st_nombres_tiendas():
    if _st_tiendas["mapa"] and time.time() < _st_tiendas["hasta"]:
        return _st_tiendas["mapa"]
    mapa = {}
    try:
        d = await _st_get(f"{ST_PUB}/stores/")
        filas = d.get("results", d) if isinstance(d, dict) else d
        for t in filas:
            mapa[str(t.get("id"))] = t.get("name")
            if t.get("url"):
                mapa[t["url"].rstrip("/")] = t.get("name")
    except Exception:
        pass
    _st_tiendas.update(mapa=mapa, hasta=time.time() + 24 * 3600)
    return mapa


def _st_precio_clp(meta):
    for p in meta.get("prices_per_currency") or []:
        moneda = str(p.get("currency_id") or p.get("currency") or "").rstrip("/")
        if moneda == "1" or moneda.endswith("/1"):  # 1 = peso chileno
            return entero(p.get("offer_price")), entero(p.get("normal_price"))
    return None, None


async def st_buscar(consulta, limite=20):
    d = await _st_get(
        f"{ST_API}/products/browse/",
        {"search": consulta, "page_size": limite, "exclude_refurbished": "True"},
    )
    salida = []
    for grupo in d.get("results", []):
        for e in grupo.get("product_entries", [])[:1]:
            p, meta = e.get("product", {}), e.get("metadata", {})
            oferta, normal = _st_precio_clp(meta)
            if not oferta:
                continue
            salida.append(
                {
                    "fuente": "solotodo",
                    "ref": str(p.get("id")),
                    "nombre": p.get("name", ""),
                    "precio": oferta,
                    "precio_normal": normal if normal and normal > oferta else None,
                    "precio_original": oferta,
                    "moneda": "CLP",
                    "tienda": "SoloTodo (varias tiendas)",
                    "url": f"https://www.solotodo.cl/products/{p.get('id')}",
                    "foto": p.get("picture_url"),
                    "condicion": "nuevo",
                    "envio": None,
                    "disponible": True,
                }
            )
    return salida


async def st_tiendas(ref):
    """Ofertas disponibles por tienda para un producto de SoloTodo, de menor a mayor."""
    d = await _st_get(f"{ST_PUB}/entities/", {"products": ref, "is_available": 1, "page_size": 50})
    filas = d.get("results", d) if isinstance(d, dict) else d
    nombres = await _st_nombres_tiendas()
    salida = []
    for e in filas:
        reg = e.get("active_registry") or {}
        if not reg.get("is_available") or e.get("cell_plan") or reg.get("cell_monthly_payment"):
            continue
        if e.get("condition") and "NewCondition" not in e["condition"]:
            continue
        precio = entero(reg.get("offer_price"))
        if not precio:
            continue
        tienda = e.get("store")
        nombre = nombres.get(str(tienda).rstrip("/")) or nombres.get(str(e.get("store_id"))) or "Tienda"
        salida.append(
            {
                "tienda": nombre,
                "precio": precio,
                "precio_normal": entero(reg.get("normal_price")),
                "url": e.get("external_url"),
                "nombre": e.get("name"),
                "foto": e.get("picture_urls", [None])[0] if e.get("picture_urls") else None,
            }
        )
    salida.sort(key=lambda x: x["precio"])
    return salida


async def st_producto(ref):
    ofertas = await st_tiendas(ref)
    if not ofertas:
        raise ErrorFuente("SoloTodo: ninguna tienda lo tiene disponible ahora")
    mejor = ofertas[0]
    return {
        "fuente": "solotodo",
        "ref": str(ref),
        "nombre": mejor.get("nombre") or "",
        "precio": mejor["precio"],
        "precio_normal": mejor.get("precio_normal"),
        "precio_original": mejor["precio"],
        "moneda": "CLP",
        "tienda": mejor["tienda"],
        "url": mejor.get("url") or f"https://www.solotodo.cl/products/{ref}",
        "foto": None,
        "condicion": "nuevo",
        "envio": None,
        "disponible": True,
        "ofertas": ofertas[:5],
    }


# ───────────────────────── Google Shopping (vía SerpApi) ─────────────────────────
SERPAPI = "https://serpapi.com/search.json"
_g_cache = {}


def google_configurado():
    return bool(env("SERPAPI_KEY"))


def google_limite():
    try:
        return int(env("GOOGLE_LIMITE_MES", "240"))
    except ValueError:
        return 240


def google_uso():
    """Búsquedas de Google usadas este mes (el plan gratis de SerpApi da 250)."""
    mes = time.strftime("%Y-%m")
    u = db.ajuste("google_uso") or {}
    return u.get("n", 0) if u.get("mes") == mes else 0


def google_uso_usuario(uid):
    mes = time.strftime("%Y-%m")
    u = db.ajuste(f"google_uso_{uid}") or {}
    return u.get("n", 0) if u.get("mes") == mes else 0


def _google_contar():
    mes = time.strftime("%Y-%m")
    db.guardar_ajuste("google_uso", {"mes": mes, "n": google_uso() + 1})
    u = usuario_actual.get()
    if u:
        db.guardar_ajuste(f"google_uso_{u['id']}", {"mes": mes, "n": google_uso_usuario(u["id"]) + 1})


async def _google_shopping(consulta):
    clave = consulta.strip().lower()
    guardado = _g_cache.get(clave)
    if guardado and time.time() - guardado[0] < 6 * 3600:
        return guardado[1]
    if not google_configurado():
        raise ErrorFuente("Google: falta SERPAPI_KEY en el archivo .env")
    if google_uso() >= google_limite():
        raise ErrorFuente(f"Google: se usaron las {google_limite()} búsquedas del mes; vuelve el día 1")
    u = usuario_actual.get()
    if u and u.get("google_tope") is not None and google_uso_usuario(u["id"]) >= u["google_tope"]:
        raise ErrorFuente(f"Google: usaste tus {u['google_tope']} búsquedas del mes; vuelve el día 1")
    r = await cliente().get(
        SERPAPI,
        params={
            "engine": "google_shopping",
            "q": consulta,
            "gl": "cl",
            "hl": "es",
            "google_domain": "google.cl",
            "api_key": env("SERPAPI_KEY"),
        },
    )
    _google_contar()
    if r.status_code != 200:
        try:
            detalle = r.json().get("error", r.text[:200])
        except ValueError:
            detalle = r.text[:200]
        raise ErrorFuente(f"Google (SerpApi) respondió {r.status_code}: {detalle}")
    d = r.json()
    filas = (d.get("shopping_results") or []) + (d.get("inline_shopping_results") or [])
    _g_cache[clave] = (time.time(), filas)
    return filas


def _google_envio(texto):
    """'Envío gratis' → 0 · 'Envío: $3.990' / '+$3.990 de envío' → 3990 · otra cosa → None."""
    t = (texto or "").lower()
    if not t:
        return None
    if "gratis" in t or "free" in t:
        return 0
    m = re.search(r"\$\s?([\d.]+)", t)
    if m and ("env" in t or "deliver" in t or "ship" in t):
        return entero(m.group(1).replace(".", ""))
    return None


def _google_resultado(i):
    precio = entero(i.get("extracted_price"))
    normal = entero(i.get("extracted_old_price"))
    tienda = i.get("source") or "Google Shopping"
    titulo = i.get("title", "")
    return {
        "fuente": "google",
        "ref": f"{tienda}::{titulo}"[:300],
        "nombre": titulo,
        "precio": precio,
        "precio_normal": normal if normal and precio and normal > precio else None,
        "precio_original": precio,
        "moneda": "CLP",
        "tienda": tienda,
        "url": i.get("product_link") or i.get("link"),
        "foto": i.get("thumbnail"),
        "condicion": "usado" if i.get("second_hand_condition") else "nuevo",
        "envio": i.get("delivery"),
        "envio_clp": _google_envio(i.get("delivery")),
        "disponible": True,
    }


async def google_buscar(consulta, limite=20):
    filas = await _google_shopping(consulta)
    return [_google_resultado(i) for i in filas[:limite] if i.get("extracted_price")]


async def google_producto(ref):
    """Vuelve a buscar el título y toma la misma tienda (o la más barata si ya no está)."""
    tienda, _, titulo = ref.partition("::")
    resultados = [_google_resultado(i) for i in await _google_shopping(titulo) if i.get("extracted_price")]
    if not resultados:
        raise ErrorFuente("Google: ya no aparece en Google Shopping")
    misma = [r for r in resultados if r["tienda"] == tienda and r["nombre"] == titulo]
    misma = misma or [r for r in resultados if r["tienda"] == tienda]
    return misma[0] if misma else min(resultados, key=lambda r: r["precio"])


# ───────────────────────── AliExpress (API de afiliados) ─────────────────────────
ALI_API = "https://api-sg.aliexpress.com/sync"


def ali_configurado():
    return bool(env("ALI_APP_KEY") and env("ALI_APP_SECRET"))


def _ali_firmar(params, metodo_firma):
    """Firma de la plataforma abierta de AliExpress.
    sha256: HMAC-SHA256(secret, k1v1k2v2…) · md5: MD5(secret + k1v1k2v2… + secret). En mayúsculas."""
    import hashlib
    import hmac
    texto = "".join(f"{k}{params[k]}" for k in sorted(params))
    secreto = env("ALI_APP_SECRET")
    if metodo_firma == "sha256":
        return hmac.new(secreto.encode(), texto.encode(), hashlib.sha256).hexdigest().upper()
    return hashlib.md5((secreto + texto + secreto).encode()).hexdigest().upper()


_ali_firma = {"metodo": None}  # se recuerda la firma que funcionó


async def _ali_llamar(metodo, extra):
    if not ali_configurado():
        raise ErrorFuente("AliExpress: faltan ALI_APP_KEY y ALI_APP_SECRET en el archivo .env")
    ultimo = None
    for firma in ([_ali_firma["metodo"]] if _ali_firma["metodo"] else ["sha256", "md5"]):
        if firma == "sha256":
            marca = str(int(time.time() * 1000))
        else:  # la firma antigua usa la hora de China en texto
            marca = time.strftime("%Y-%m-%d %H:%M:%S", time.gmtime(time.time() + 8 * 3600))
        params = {
            "app_key": env("ALI_APP_KEY"),
            "method": metodo,
            "timestamp": marca,
            "sign_method": firma,
            "format": "json",
            "v": "2.0",
            **{k: str(v) for k, v in extra.items() if v not in (None, "")},
        }
        params["sign"] = _ali_firmar(params, firma)
        r = await cliente().post(ALI_API, data=params)
        try:
            d = r.json()
        except ValueError:
            raise ErrorFuente(f"AliExpress respondió {r.status_code}: {r.text[:200]}")
        if "error_response" in d:
            err = d["error_response"]
            ultimo = f"{err.get('code')}: {err.get('msg') or err.get('sub_msg')}"
            if "sign" in str(err).lower():
                continue  # probar con la otra firma
            raise ErrorFuente(f"AliExpress: {ultimo}")
        _ali_firma["metodo"] = firma
        clave = metodo.replace(".", "_") + "_response"
        res = (d.get(clave) or {}).get("resp_result") or {}
        if str(res.get("resp_code", "200")) != "200":
            raise ErrorFuente(f"AliExpress: {res.get('resp_msg') or res}")
        return res.get("result") or {}
    raise ErrorFuente(f"AliExpress rechazó la firma ({ultimo}). Revisa ALI_APP_KEY y ALI_APP_SECRET")


async def _ali_resultado(p):
    moneda = p.get("target_sale_price_currency") or p.get("sale_price_currency") or "USD"
    valor = float(p.get("target_sale_price") or p.get("sale_price") or 0)
    original = float(p.get("target_original_price") or p.get("original_price") or 0)
    if moneda == "CLP":
        clp, normal = entero(valor), entero(original)
    else:
        usd = await dolar()
        clp, normal = entero(valor * usd), entero(original * usd)
    return {
        "fuente": "aliexpress",
        "ref": str(p.get("product_id")),
        "nombre": p.get("product_title", ""),
        "precio": clp,
        "precio_normal": normal if normal and clp and normal > clp else None,
        "precio_original": valor,
        "moneda": moneda,
        "tienda": "AliExpress" + (f" · {p['shop_name']}" if p.get("shop_name") else ""),
        "url": p.get("promotion_link") or p.get("product_detail_url"),
        "foto": p.get("product_main_image_url"),
        "condicion": "nuevo",
        "envio": "Envío a Chile",
        "disponible": True,
    }


def _ali_comunes():
    return {
        "target_currency": env("ALI_MONEDA", "USD"),
        "target_language": "ES",
        "ship_to_country": "CL",
        "tracking_id": env("ALI_TRACKING_ID"),
    }


async def ali_buscar(consulta, limite=20):
    r = await _ali_llamar(
        "aliexpress.affiliate.product.query",
        {**_ali_comunes(), "keywords": consulta, "page_size": min(limite, 50), "page_no": 1},
    )
    productos = ((r.get("products") or {}).get("product")) or []
    return [await _ali_resultado(p) for p in productos if p.get("target_sale_price") or p.get("sale_price")]


async def ali_producto(ref):
    comunes = _ali_comunes()
    comunes["country"] = comunes.pop("ship_to_country")
    r = await _ali_llamar("aliexpress.affiliate.productdetail.get", {**comunes, "product_ids": ref})
    productos = ((r.get("products") or {}).get("product")) or []
    if not productos:
        raise ErrorFuente("AliExpress: el producto ya no está disponible")
    return await _ali_resultado(productos[0])


# ───────────────────────── Registro ─────────────────────────
FUENTES = {
    "ml": {"nombre": "Mercado Libre", "buscar": ml_buscar, "producto": ml_producto, "listo": ml_configurado},
    "ebay": {"nombre": "eBay", "buscar": ebay_buscar, "producto": ebay_producto, "listo": ebay_configurado},
    "solotodo": {"nombre": "SoloTodo", "buscar": st_buscar, "producto": st_producto, "listo": lambda: True},
    "google": {"nombre": "Google", "buscar": google_buscar, "producto": google_producto, "listo": google_configurado},
    "aliexpress": {"nombre": "AliExpress", "buscar": ali_buscar, "producto": ali_producto, "listo": ali_configurado},
}


async def buscar(consulta, fuentes=None, limite=20):
    """Busca en varias fuentes a la vez. Devuelve (resultados, errores)."""
    elegidas = [f for f in (fuentes or FUENTES) if f in FUENTES and FUENTES[f]["listo"]()]
    tareas = [FUENTES[f]["buscar"](consulta, limite) for f in elegidas]
    respuestas = await asyncio.gather(*tareas, return_exceptions=True)
    resultados, errores = [], {}
    for f, r in zip(elegidas, respuestas):
        if isinstance(r, Exception):
            errores[f] = str(r)
        else:
            resultados += [x for x in r if x.get("precio")]
    for r in resultados:  # total con envío, cuando la tienda lo informa
        r["total"] = r["precio"] + (r.get("envio_clp") or 0)
    resultados.sort(key=lambda x: x["total"])
    return resultados, errores


async def producto(fuente, ref):
    if fuente not in FUENTES:
        raise ErrorFuente(f"Fuente desconocida: {fuente}")
    return await FUENTES[fuente]["producto"](ref)
