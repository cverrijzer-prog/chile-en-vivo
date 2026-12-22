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


async def ml_buscar(consulta, limite=20):
    d = await _ml_get("/sites/MLC/search", {"q": consulta, "limit": limite})
    return [_ml_resultado(i) for i in d.get("results", []) if i.get("currency_id", "CLP") == "CLP"]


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
    envio = None
    opciones = i.get("shippingOptions") or []
    if opciones:
        costo = (opciones[0].get("shippingCost") or {}).get("value")
        if costo is not None:
            envio = "Envío gratis" if float(costo) == 0 else f"Envío US${float(costo):,.2f}"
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
        "tienda": "eBay" + (f" · {i['seller']['username']}" if i.get("seller", {}).get("username") else ""),
        "url": i.get("itemWebUrl"),
        "foto": foto,
        "condicion": "nuevo" if cond.startswith("new") or cond == "nuevo" else ("usado" if cond else None),
        "envio": envio,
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


# ───────────────────────── Registro ─────────────────────────
FUENTES = {
    "ml": {"nombre": "Mercado Libre", "buscar": ml_buscar, "producto": ml_producto, "listo": ml_configurado},
    "ebay": {"nombre": "eBay", "buscar": ebay_buscar, "producto": ebay_producto, "listo": ebay_configurado},
    "solotodo": {"nombre": "SoloTodo", "buscar": st_buscar, "producto": st_producto, "listo": lambda: True},
    "google": {"nombre": "Google", "buscar": google_buscar, "producto": google_producto, "listo": google_configurado},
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
    resultados.sort(key=lambda x: x["precio"])
    return resultados, errores


async def producto(fuente, ref):
    if fuente not in FUENTES:
        raise ErrorFuente(f"Fuente desconocida: {fuente}")
    return await FUENTES[fuente]["producto"](ref)
