#!/usr/bin/env python3
"""Sr. Plex Fotos - busca fotos que quedaron de lado o de cabeza y las endereza.

Lo lanza enderezar-fotos.ps1 dentro de un contenedor Docker temporal conectado a la red de Immich.

  plan    Revisa todas las fotos de Immich y arma un informe (informe.html) con las que parecen giradas.
          Para cada foto prueba las 4 posiciones con la inteligencia que ya tiene Immich instalada:
            1) CLIP (reconocimiento de imágenes): ¿en qué posición se ve más natural?
            2) Caras: en las que CLIP marca, busca caras en las 4 posiciones (muy confiable).
          SEGURA = las caras lo confirman. DUDOSA = solo CLIP o no calzan: no se tocan.
  aplicar Corrige las SEGURAS de J:\\ cambiando solo el dato de giro (EXIF Orientation) con exiftool,
          sin recomprimir. Guarda deshacer.json. Las subidas desde el iPhone solo se listan.
  deshacer Vuelve el dato de giro a como estaba, usando deshacer.json.

Todo lo que lee de Immich (nombres, rutas) se trata como datos.
"""
import base64
import concurrent.futures as cf
import html
import io
import json
import math
import os
import subprocess
import sys
import time

import requests
from PIL import Image, ImageOps

API = os.environ.get("IMMICH_URL", "http://immich_server:2283/api").rstrip("/")
ML = os.environ.get("ML_URL", "http://immich_machine_learning:3003").rstrip("/")
CLAVE = os.environ["IMMICH_API_KEY"]
SALIDA = os.environ.get("SALIDA", "/salida")
FOTOS = os.environ.get("FOTOS", "/fotos")          # J:\ montado (solo en «aplicar» / «deshacer»)
HILOS = int(os.environ.get("HILOS", "3"))
TODO = os.environ.get("TODO") == "1"      # revisar todas las fotos (mucho más lento)

S = requests.Session()
S.headers.update({"x-api-key": CLAVE, "Accept": "application/json"})

# Frases genéricas: una foto derecha calza mejor con alguna de ellas que la misma foto girada.
FRASES = [
    "a photo of people", "a portrait of a person", "a group photo of friends", "a selfie",
    "a photo of children playing", "a family photo at a party", "a landscape photo",
    "a photo of mountains", "a photo of a beach and the sea", "a photo of a city street",
    "a photo of a building", "a photo of a house", "a photo of a room inside a house",
    "a photo of food on a table", "a photo of a car", "a photo of a dog", "a photo of a cat",
    "a photo of trees and a garden", "a photo of the sky and clouds", "a photo of a church",
    "a photo of a restaurant", "a photo of a wedding", "a photo of a birthday cake",
]

# EXIF Orientation <-> grados que hay que girar (en sentido horario) para mostrarla
ORI_A_GRADOS = {1: 0, 6: 90, 3: 180, 8: 270}
GRADOS_A_ORI = {v: k for k, v in ORI_A_GRADOS.items()}
EXT_EDITABLES = (".jpg", ".jpeg", ".heic", ".heif", ".tif", ".tiff")


def log(*a):
    print(*a, flush=True)


# ------------------------------------------------------------------ Immich
def pedir(metodo, ruta, **kw):
    for intento in range(4):
        try:
            r = S.request(metodo, API + ruta, timeout=60, **kw)
            r.raise_for_status()
            return r
        except requests.RequestException:
            if intento == 3:
                raise
            time.sleep(2 * (intento + 1))


def modelos():
    clip, caras = "ViT-B-32__openai", "buffalo_l"
    try:
        c = pedir("GET", "/system-config").json()["machineLearning"]
        clip = c.get("clip", {}).get("modelName") or clip
        caras = c.get("facialRecognition", {}).get("modelName") or caras
    except Exception:
        log("  (no pude leer la configuración de Immich; uso los modelos por defecto)")
    return clip, caras


def todas_las_fotos():
    fotos, pagina = [], 1
    while pagina:
        r = pedir("POST", "/search/metadata", json={"type": "IMAGE", "withExif": True, "withPeople": True, "size": 1000, "page": pagina}).json()
        for a in r["assets"]["items"]:
            if a.get("isTrashed"):
                continue
            fotos.append(a)
        pagina = r["assets"].get("nextPage")
        pagina = int(pagina) if pagina else None
        if len(fotos) % 5000 < 1000:
            log(f"  {len(fotos)} fotos...")
    return fotos


# Búsqueda inteligente de Immich: usa lo que Immich ya calculó de cada foto, así que es instantánea.
BUSQUEDAS = ["foto girada de lado", "a photo rotated 90 degrees, sideways", "an upside down photo",
             "imagen de costado, personas acostadas de lado", "sideways picture of people"]


def candidatas_rapidas():
    """Las fotos que la búsqueda inteligente de Immich encuentra más «giradas» (las primeras 3.000 de cada búsqueda)."""
    ids = set()
    for q in BUSQUEDAS:
        for pagina in (1, 2, 3):
            try:
                r = pedir("POST", "/search/smart", json={"query": q, "type": "IMAGE", "size": 1000, "page": pagina}).json()
            except Exception as e:
                log(f"  (la búsqueda «{q}» falló: {e})")
                break
            items = r["assets"]["items"]
            ids.update(a["id"] for a in items)
            if not r["assets"].get("nextPage"):
                break
    return ids


def imagen(asset_id, tam):
    r = pedir("GET", f"/assets/{asset_id}/thumbnail", params={"size": tam})
    im = Image.open(io.BytesIO(r.content))
    return ImageOps.exif_transpose(im).convert("RGB")


# ------------------------------------------------------------------ máquina de Immich
def ml(entradas, imagen_bytes=None, texto=None):
    datos = {"entries": json.dumps(entradas)}
    archivos = None
    if imagen_bytes is not None:
        archivos = {"image": ("i.jpg", imagen_bytes, "image/jpeg")}
    else:
        datos["text"] = texto
    for intento in range(4):
        try:
            r = requests.post(ML + "/predict", data=datos, files=archivos, timeout=120)
            r.raise_for_status()
            return r.json()
        except requests.RequestException:
            if intento == 3:
                raise
            time.sleep(3 * (intento + 1))


def vector(v):
    if isinstance(v, str):
        v = json.loads(v)
    n = math.sqrt(sum(x * x for x in v)) or 1.0
    return [x / n for x in v]


def jpg(im, calidad=90):
    b = io.BytesIO()
    im.save(b, "JPEG", quality=calidad)
    return b.getvalue()


def girar(im, k):
    """k vueltas de 90° en sentido antihorario."""
    return im.rotate(90 * k, expand=True) if k else im


def puntaje_clip(im, modelo, textos):
    """Para cada posición (0, 90, 180, 270 antihorario): parecido promedio con las 3 frases que mejor calzan."""
    p = []
    for k in range(4):
        if k == 2 and not TODO:
            p.append(-10.0)   # de cabeza es muy raro: se omite para ir más rápido
            continue
        e = vector(ml({"clip": {"visual": {"modelName": modelo}}}, jpg(girar(im, k)))["clip"])
        sims = sorted((sum(a * b for a, b in zip(e, t)) for t in textos), reverse=True)
        p.append(sum(sims[:3]) / 3)
    m = max(p)
    ex = [math.exp(100 * (x - m)) if x > -9 else 0.0 for x in p]
    s = sum(ex)
    return [x / s for x in ex]


def puntaje_caras(im, modelo):
    """Suma de la seguridad de las caras encontradas en cada posición."""
    res = []
    for k in range(4):
        g = girar(im, k)
        r = ml({"facial-recognition": {"detection": {"modelName": modelo, "options": {"minScore": 0.6}},
                                       "recognition": {"modelName": modelo}}}, jpg(g))
        area = g.width * g.height
        total = 0.0
        for c in r.get("facial-recognition", []):
            b = c.get("boundingBox", {})
            a = max(0, b.get("x2", 0) - b.get("x1", 0)) * max(0, b.get("y2", 0) - b.get("y1", 0))
            if c.get("score", 0) >= 0.75 and a >= 0.004 * area:
                total += c["score"]
        res.append(round(total, 3))
    return res


def mini(im, k=0, lado=200):
    g = girar(im, k).copy()
    g.thumbnail((lado, lado))
    return base64.b64encode(jpg(g, 70)).decode()


# ------------------------------------------------------------------ plan
def es_subida(a):
    return str(a.get("originalPath", "")).startswith(("/data/", "/usr/src/app/upload/"))


def orientacion(a):
    try:
        return int(str((a.get("exifInfo") or {}).get("orientation") or "1").strip())
    except ValueError:
        return 0


def analizar(a, clip_modelo, caras_modelo, textos):
    im = imagen(a["id"], "thumbnail")
    pc = puntaje_clip(im, clip_modelo, textos)
    kc = max(range(4), key=lambda k: pc[k])
    r = {"id": a["id"], "clip": [round(x, 3) for x in pc], "k": 0}
    if kc == 0 or pc[kc] < 0.6:
        return r                                   # se ve derecha
    grande = imagen(a["id"], "preview")
    pf = puntaje_caras(grande, caras_modelo)
    kf = max(range(4), key=lambda k: pf[k])
    r.update(caras=pf, k=kc)
    if pf[kf] >= 0.8 and pf[0] < 0.3 * pf[kf]:
        if kf == 0:
            r["k"] = 0                             # las caras dicen que está derecha
            return r
        r["k"] = kf
        r["seguro"] = (kf == kc) or pc[kf] >= 0.25
        r["motivo"] = "" if r["seguro"] else "las caras y CLIP no coinciden"
    elif pf[0] >= 0.8:
        r["k"] = 0                                 # hay caras derechas: está bien
        return r
    else:
        r["seguro"] = False
        r["motivo"] = "sin caras: solo lo dice CLIP"
    r["antes"] = mini(grande)
    r["despues"] = mini(grande, r["k"])
    return r


def plan():
    clip_modelo, caras_modelo = modelos()
    log(f"Modelos de Immich: CLIP {clip_modelo} · caras {caras_modelo}")
    log("Leyendo las fotos de Immich...")
    fotos = todas_las_fotos()
    log(f"Fotos: {len(fotos)}")
    textos = [vector(ml({"clip": {"textual": {"modelName": clip_modelo}}}, texto=t)["clip"]) for t in FRASES]

    avance_ruta = os.path.join(SALIDA, "avance.jsonl")
    hechos = {}
    if os.path.exists(avance_ruta):
        with open(avance_ruta, encoding="utf-8") as f:
            for linea in f:
                try:
                    d = json.loads(linea)
                    hechos[d["id"]] = d
                except Exception:
                    pass
        log(f"Retomando: {len(hechos)} ya revisadas")
    if TODO:
        revisar = fotos
    else:
        con_caras = {a["id"] for a in fotos if a.get("people")}
        rapidas = candidatas_rapidas()
        revisar = [a for a in fotos if a["id"] in rapidas and a["id"] not in con_caras]
        log(f"Immich ya encontró caras derechas en {len(con_caras)} fotos: esas están bien.")
        log(f"La búsqueda inteligente marcó {len(rapidas)} posibles; quedan {len(revisar)} para revisar a fondo.")
    pendientes = [a for a in revisar if a["id"] not in hechos]
    t0, n = time.time(), 0
    with open(avance_ruta, "a", encoding="utf-8") as out, cf.ThreadPoolExecutor(HILOS) as ex:
        futuros = {ex.submit(analizar, a, clip_modelo, caras_modelo, textos): a for a in pendientes}
        for fu in cf.as_completed(futuros):
            n += 1
            try:
                d = fu.result()
            except Exception as e:
                d = {"id": futuros[fu]["id"], "k": 0, "error": str(e)[:200]}
            hechos[d["id"]] = d
            out.write(json.dumps(d) + "\n")
            if n % 100 == 0:
                out.flush()
                vel = n / max(1, time.time() - t0)
                falta = (len(pendientes) - n) / max(vel, 0.01) / 60
                giradas = sum(1 for x in hechos.values() if x.get("k"))
                log(f"  {n} de {len(pendientes)} revisadas · {giradas} giradas · faltan ~{falta:.0f} min")

    por_id = {a["id"]: a for a in fotos}
    seguras, dudosas, errores = [], [], 0
    for d in hechos.values():
        if d.get("error"):
            errores += 1
        if not d.get("k") or d["id"] not in por_id:
            continue
        a = por_id[d["id"]]
        o = orientacion(a)
        item = {
            "id": d["id"], "k": d["k"], "nombre": a.get("originalFileName", ""), "ruta": a.get("originalPath", ""),
            "fecha": str(a.get("localDateTime", ""))[:19].replace("T", " "), "ori": o,
            "clip": d.get("clip"), "caras": d.get("caras"), "antes": d.get("antes"), "despues": d.get("despues"),
            "subida": es_subida(a), "motivo": d.get("motivo", ""),
        }
        cw_actual = ORI_A_GRADOS.get(o if o else 1)
        if cw_actual is None:
            item["motivo"] = "la foto está espejada"; item["seguro"] = False
        else:
            item["ori_nueva"] = GRADOS_A_ORI[(cw_actual + (360 - 90 * d["k"])) % 360]
            item["seguro"] = bool(d.get("seguro"))
        if item["seguro"] and not item["subida"] and not item["ruta"].lower().endswith(EXT_EDITABLES):
            item["seguro"] = False; item["motivo"] = "formato al que no conviene cambiarle el giro"
        if item["seguro"] and item["subida"]:
            item["motivo"] = "subida desde iPhone: girar en Immich"
        (seguras if item["seguro"] else dudosas).append(item)
    seguras.sort(key=lambda x: x["fecha"]); dudosas.sort(key=lambda x: x["fecha"])
    with open(os.path.join(SALIDA, "plan.json"), "w", encoding="utf-8") as f:
        json.dump({"seguras": seguras, "dudosas": dudosas}, f)
    informe(seguras, dudosas, len(fotos), errores, len(revisar))
    auto = sum(1 for x in seguras if not x["subida"])
    log("")
    log(f"RESULTADO: {len(seguras)} seguras ({auto} de J:\\ se pueden corregir solas, {len(seguras) - auto} del iPhone a mano) · {len(dudosas)} dudosas · {errores} con error")


def informe(seguras, dudosas, total, errores, a_fondo=0):
    giro = {1: "girar 90° a la izquierda", 2: "dar vuelta (180°)", 3: "girar 90° a la derecha"}

    def filas(lista):
        out = []
        for x in lista:
            destino = ("Se corrige sola (J:\\)" if x["seguro"] and not x["subida"]
                       else ("Girar a mano en Immich" if x["subida"] else "No se toca: " + x["motivo"]))
            caras = f" · caras {x['caras']}" if x.get("caras") else ""
            out.append(
                f"<div class='f'><figure><img src='data:image/jpeg;base64,{x['antes']}'><figcaption>HOY</figcaption></figure>"
                f"<span class='flecha'>→</span><figure class='ok'><img src='data:image/jpeg;base64,{x['despues']}'>"
                f"<figcaption>QUEDARÍA</figcaption></figure><div class='i'><b>{html.escape(x['nombre'])}</b><br>"
                f"{html.escape(x['fecha'])} · {giro.get(x['k'], '')}<br>{html.escape(destino)}<br>"
                f"<small>CLIP {x['clip']}{caras}<br><a href='http://127.0.0.1:2283/photos/{x['id']}' target='_blank'>Abrir en Immich</a>"
                f" · {html.escape(x['ruta'])}</small></div></div>")
        return "".join(out)

    auto = sum(1 for x in seguras if not x["subida"])
    pagina = f"""<!DOCTYPE html><html lang='es'><head><meta charset='utf-8'><title>Sr. Plex Fotos - Fotos de lado</title>
<style>body{{font-family:Segoe UI,Arial,sans-serif;background:#111;color:#eee;margin:20px}}h2{{margin-top:30px}}
.f{{display:flex;gap:12px;align-items:center;background:#1c1c1c;border-radius:10px;padding:10px;margin:8px 0}}
figure{{margin:0;text-align:center;font-size:11px;color:#aaa}}img{{max-width:200px;max-height:200px;display:block;border-radius:6px;margin-bottom:3px}}
.ok img{{outline:3px solid #2e9e5b}}.flecha{{font-size:28px;color:#888}}.i{{font-size:13px}}small{{color:#777;word-break:break-all}}a{{color:#6ab0ff}}</style></head><body>
<h1>Fotos de lado o de cabeza</h1>
<p>Fotos: <b>{total}</b> (revisadas a fondo: {a_fondo or total}). Seguras: <b>{len(seguras)}</b> ({auto} se corrigen solas con tu SI; las del iPhone se giran a mano en Immich).
Dudosas (no se tocan): <b>{len(dudosas)}</b>. Con error: {errores}.</p>
<h2>Seguras</h2>{filas(seguras)}<h2>Dudosas: revísalas y gíralas a mano en Immich si corresponde</h2>{filas(dudosas)}</body></html>"""
    with open(os.path.join(SALIDA, "informe.html"), "w", encoding="utf-8") as f:
        f.write(pagina)


# ------------------------------------------------------------------ aplicar / deshacer
def ruta_local(ruta_immich):
    if not ruta_immich.startswith("/mnt/fotos/"):
        return None
    return os.path.join(FOTOS, ruta_immich[len("/mnt/fotos/"):])


def exif_orientacion(ruta, valor):
    r = subprocess.run(["exiftool", "-q", "-n", "-overwrite_original", f"-Orientation={valor}", ruta],
                       capture_output=True, text=True)
    return r.returncode == 0, (r.stderr or r.stdout).strip()[:200]


def refrescar(ids):
    for i in range(0, len(ids), 200):
        parte = ids[i:i + 200]
        for trabajo in ("refresh-metadata", "regenerate-thumbnail", "refresh-faces"):
            try:
                pedir("POST", "/assets/jobs", json={"assetIds": parte, "name": trabajo})
            except Exception as e:
                log(f"  Immich no aceptó «{trabajo}»: {e}")


def aplicar():
    with open(os.path.join(SALIDA, "plan.json"), encoding="utf-8") as f:
        p = json.load(f)
    hechas, fallos, deshacer = [], [], []
    for x in p["seguras"]:
        if x["subida"]:
            continue
        ruta = ruta_local(x["ruta"])
        if not ruta or not os.path.exists(ruta):
            fallos.append(f"{x['ruta']} (no la encuentro en J:\\)"); continue
        ok, msg = exif_orientacion(ruta, x["ori_nueva"])
        if ok:
            hechas.append(x["id"]); deshacer.append({"id": x["id"], "ruta": x["ruta"], "ori": x["ori"] or 1})
        else:
            fallos.append(f"{x['ruta']} ({msg})")
    nombre = f"deshacer_{time.strftime('%Y%m%d_%H%M')}.json"
    with open(os.path.join(SALIDA, nombre), "w", encoding="utf-8") as f:
        json.dump(deshacer, f)
    refrescar(hechas)
    log(f"Enderezadas: {len(hechas)}. Con problema: {len(fallos)}")
    for m in fallos[:10]:
        log("  " + m)
    log(f"Para volver atrás: {nombre} (en la carpeta enderezar del Escritorio)")


def deshacer(archivo):
    with open(os.path.join(SALIDA, archivo), encoding="utf-8") as f:
        lista = json.load(f)
    ids = []
    for x in lista:
        ruta = ruta_local(x["ruta"])
        if ruta and os.path.exists(ruta) and exif_orientacion(ruta, x["ori"])[0]:
            ids.append(x["id"])
    refrescar(ids)
    log(f"Devueltas a como estaban: {len(ids)} de {len(lista)}")


if __name__ == "__main__":
    modo = sys.argv[1] if len(sys.argv) > 1 else "plan"
    if modo == "plan":
        plan()
    elif modo == "aplicar":
        aplicar()
    elif modo == "deshacer":
        deshacer(sys.argv[2])
