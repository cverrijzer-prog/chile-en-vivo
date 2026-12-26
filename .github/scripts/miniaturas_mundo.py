"""Revisión de cámaras: para cada video de las listas guarda si existe (oEmbed), la miniatura
pública de YouTube y, si se puede, un CUADRO REAL de la transmisión sacado con yt-dlp + ffmpeg.

Salida (rama "revision"):
  revision.json  una entrada por video: lista, nombre, id, oembed, titulo, img, cuadro,
                 cuadro_hora (UTC), live_status (según yt-dlp) y cuadro_error si falló.
  img/<ID>.jpg   el cuadro real si se pudo sacar; si no, la miniatura de YouTube.
  mini/<ID>.jpg  la miniatura de YouTube (siempre que exista).
"""
import json, os, subprocess, datetime, urllib.request, urllib.error
from concurrent.futures import ThreadPoolExecutor

os.makedirs("salida/img", exist_ok=True)
os.makedirs("salida/mini", exist_ok=True)


def pedir(url):
    try:
        with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"}), timeout=20) as r:
            return r.status, r.read(), r.headers.get("Last-Modified", "")
    except urllib.error.HTTPError as e:
        return e.code, b"", ""
    except Exception:
        return 0, b"", ""


def camaras(lista):
    if lista == "lista/candidatos.json":
        # candidatos por revisar (los deja la búsqueda diaria de cámaras)
        return [{"nombre": "candidato", "youtube": [v]} for v in json.load(open(lista)).get("ids", [])]
    return json.load(open(lista))["camaras"]


def cuadro(v, r):
    """Saca un cuadro real de la transmisión. Devuelve True si quedó en salida/img/<v>.jpg."""
    try:
        p = subprocess.run(
            ["yt-dlp", "--no-warnings", "--js-runtimes", "node",
             "--extractor-args", "youtube:player_client=android_vr,tv_embedded,web_embedded,mweb,default",
             "-f", "best[height<=720]/best",
             "-O", "%(live_status)s", "-O", "%(url)s", f"https://www.youtube.com/watch?v={v}"],
            capture_output=True, text=True, timeout=90)
    except Exception as e:
        r["cuadro_error"] = f"yt-dlp: {e}"[:200]
        return False
    lineas = [x for x in p.stdout.splitlines() if x.strip()]
    if p.returncode != 0 or len(lineas) < 2:
        r["cuadro_error"] = (p.stderr.strip().splitlines() or ["yt-dlp sin salida"])[-1][:200]
        return False
    r["live_status"] = lineas[0]
    destino = f"salida/img/{v}.jpg"
    args = ["ffmpeg", "-y", "-loglevel", "error"]
    if lineas[0] == "is_live":
        args += ["-live_start_index", "-1"]
    try:
        q = subprocess.run(args + ["-i", lineas[1], "-frames:v", "1", "-q:v", "3", destino],
                           capture_output=True, text=True, timeout=60)
    except Exception as e:
        r["cuadro_error"] = f"ffmpeg: {e}"[:200]
        return False
    if q.returncode != 0 or not os.path.exists(destino) or os.path.getsize(destino) == 0:
        r["cuadro_error"] = ("ffmpeg: " + (q.stderr.strip().splitlines() or ["sin imagen"])[-1])[:200]
        return False
    r["cuadro_hora"] = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%d %H:%M")
    return True


def revisar(t):
    lista, nombre, v = t
    r = {"lista": lista, "nombre": nombre, "id": v}
    cod, txt, _ = pedir(f"https://www.youtube.com/oembed?format=json&url=https://www.youtube.com/watch?v={v}")
    r["oembed"] = cod
    if cod == 200:
        r["titulo"] = json.loads(txt).get("title", "")
    for n in ("maxresdefault_live.jpg", "hqdefault_live.jpg"):
        cod, img, lm = pedir(f"https://i.ytimg.com/vi/{v}/{n}")
        if cod == 200 and img:
            open(f"salida/mini/{v}.jpg", "wb").write(img)
            r["img"] = n
            r["modificada"] = lm
            break
    r["cuadro"] = cuadro(v, r)
    if r["cuadro"]:
        r["img"] = "cuadro"
    elif "img" in r:
        open(f"salida/img/{v}.jpg", "wb").write(open(f"salida/mini/{v}.jpg", "rb").read())
    print(r, flush=True)
    return r


tareas, vistos = [], set()
for lista in ("lista/camaras.json", "lista/mundo.json", "lista/candidatos.json"):
    if not os.path.exists(lista):
        continue
    for c in camaras(lista):
        ids = c.get("youtube", []) or []
        if isinstance(ids, str):
            ids = [ids]
        for v in ids:
            if v not in vistos:
                vistos.add(v)
                tareas.append((lista, c["nombre"], v))
# videos que verificar_camaras.py encontró por canal ("youtube_canal") y no están escritos en las listas
try:
    estado = json.load(open("lista/estado.json"))
    for col, lista in (("chile", "lista/camaras.json"), ("mundo", "lista/mundo.json")):
        for c in estado.get("listas", {}).get(col, []):
            for f in c.get("fuentes", []):
                v = f.get("id")
                if v and v not in vistos:
                    vistos.add(v)
                    tareas.append((lista, c["nombre"], v))
except Exception:
    pass

with ThreadPoolExecutor(6) as ex:
    out = list(ex.map(revisar, tareas))
json.dump(out, open("salida/revision.json", "w"), ensure_ascii=False, indent=1)
ok = sum(1 for r in out if r.get("cuadro"))
print(f"Cuadros reales: {ok} de {len(out)}")
