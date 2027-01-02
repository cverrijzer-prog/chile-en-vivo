"""Sr. Plex Fotos · Subidas de la familia.

Muestra lo que subió a Immich cada persona de la familia (quienes le comparten sus fotos a Cristian con
«Miembros» / pareja), agrupado por día, y permite mandar fotos de esa subida a la papelera de Immich.

· Para ver: basta con que la persona le comparta sus fotos (Miembros). Se lee su línea de tiempo (por fecha de la foto).
· Para ver por fecha de SUBIDA y poder borrar: hace falta la clave API de esa persona en el .env del PC de Plex,
  en IMMICH_CLAVES_FAMILIA (varias separadas por coma). Immich solo deja borrar al dueño de la foto.
  Lo borrado va a la papelera de SU cuenta (30 días para recuperarlo).
"""
import datetime as dt
import os
import time

import httpx

import girar

_claves_cache = {"t": 0, "por_dueno": {}}


def _cli(clave=None):
    return httpx.Client(timeout=60, headers={"x-api-key": clave or girar.clave(), "Accept": "application/json"})


def _claves_familia():
    """{id de Immich del dueño: su clave}, leyendo IMMICH_CLAVES_FAMILIA (se revisa cada 10 min)."""
    if time.time() - _claves_cache["t"] < 600:
        return _claves_cache["por_dueno"]
    por = {}
    for clave in [c.strip() for c in (os.environ.get("IMMICH_CLAVES_FAMILIA") or "").split(",") if c.strip()]:
        try:
            with _cli(clave) as c:
                r = c.get(f"{girar.IMMICH}/users/me")
                if r.status_code == 200:
                    por[r.json()["id"]] = clave
        except Exception:  # noqa: BLE001
            pass
    _claves_cache.update(t=time.time(), por_dueno=por)
    return por


def familia():
    """Yo + quienes me comparten sus fotos. Cada uno: id, nombre, correo, si se puede borrar y si está en la línea de tiempo."""
    with _cli() as c:
        yo = c.get(f"{girar.IMMICH}/users/me").json()
        r = c.get(f"{girar.IMMICH}/partners", params={"direction": "shared-with"})
        socios = r.json() if r.status_code == 200 else []
    claves = _claves_familia()
    gente = [{"id": yo["id"], "nombre": yo.get("name") or "Yo", "correo": yo.get("email", ""), "yo": True, "borrar": True, "linea": True}]
    for p in socios:
        gente.append({"id": p["id"], "nombre": p.get("name") or p.get("email", ""), "correo": p.get("email", ""), "yo": False,
                      "borrar": p["id"] in claves, "linea": bool(p.get("inTimeline"))})
    return gente


def _clave_de(dueno):
    with _cli() as c:
        if c.get(f"{girar.IMMICH}/users/me").json()["id"] == dueno:
            return girar.clave()
    return _claves_familia().get(dueno)


def _dia_local(iso):
    try:
        t = dt.datetime.fromisoformat(iso.replace("Z", "+00:00")).astimezone(dt.timezone(dt.timedelta(hours=-3)))
        return t.strftime("%Y-%m-%d")
    except Exception:  # noqa: BLE001
        return (iso or "")[:10]


def subidas(dueno, dias=30):
    """Lo que subió `dueno`, por día. Con su clave: por fecha de subida (últimos `dias` días); sin clave: por fecha de la foto."""
    clave = _clave_de(dueno)
    fotos = []
    if clave:
        desde = (dt.datetime.now(dt.timezone.utc) - dt.timedelta(days=dias)).isoformat()
        with _cli(clave) as c:
            pagina = 1
            while pagina and len(fotos) < 5000:
                r = c.post(f"{girar.IMMICH}/search/metadata",
                           json={"size": 500, "page": pagina, "createdAfter": desde, "withExif": True})
                r.raise_for_status()
                d = r.json()["assets"]
                for a in d["items"]:
                    fotos.append({"id": a["id"], "video": a.get("type") == "VIDEO", "nombre": a.get("originalFileName", ""),
                                  "subida": a.get("createdAt", ""), "tomada": a.get("localDateTime") or a.get("fileCreatedAt", "")})
                pagina = int(d["nextPage"]) if d.get("nextPage") else None
        fotos.sort(key=lambda f: f["subida"], reverse=True)
        clave_dia, modo = "subida", "subida"
    else:
        with _cli() as c:
            r = c.get(f"{girar.IMMICH}/timeline/buckets", params={"userId": dueno, "visibility": "timeline", "order": "desc"})
            r.raise_for_status()
            meses = sorted(r.json(), key=lambda b: b["timeBucket"], reverse=True)[:3]
            for b in meses:
                r = c.get(f"{girar.IMMICH}/timeline/bucket",
                          params={"userId": dueno, "visibility": "timeline", "order": "desc", "timeBucket": b["timeBucket"]})
                r.raise_for_status()
                d = r.json()
                if isinstance(d, list):
                    for a in d:
                        fotos.append({"id": a["id"], "video": a.get("type") == "VIDEO", "nombre": a.get("originalFileName", ""),
                                      "subida": "", "tomada": a.get("localDateTime") or a.get("fileCreatedAt", "")})
                else:
                    ids, img, fch = d.get("id", []), d.get("isImage", []), d.get("fileCreatedAt", [])
                    for i, aid in enumerate(ids):
                        fotos.append({"id": aid, "video": not (img[i] if i < len(img) else True), "nombre": "",
                                      "subida": "", "tomada": fch[i] if i < len(fch) else ""})
        fotos.sort(key=lambda f: f["tomada"], reverse=True)
        clave_dia, modo = "tomada", "tomada"
    grupos = {}
    for f in fotos:
        grupos.setdefault(_dia_local(f[clave_dia]), []).append(f)
    return {"modo": modo, "borrar": bool(clave), "dias": [{"dia": k, "fotos": v} for k, v in grupos.items()]}


def borrar(dueno, ids):
    """Manda a la papelera de Immich (del dueño) las fotos elegidas. Solo con la clave del dueño."""
    clave = _clave_de(dueno)
    if not clave:
        raise PermissionError("Para borrar fotos de esta persona falta su clave API en IMMICH_CLAVES_FAMILIA (.env del PC de Plex).")
    ids = [i for i in ids if girar.valido(i)][:2000]
    with _cli(clave) as c:
        r = c.request("DELETE", f"{girar.IMMICH}/assets", json={"ids": ids, "force": False})
        if r.status_code >= 300:
            raise RuntimeError(f"Immich respondió {r.status_code}: {r.text[:200]}")
    return {"borradas": len(ids)}
