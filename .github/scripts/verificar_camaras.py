"""
Revisa si cada cámara de YouTube de las listas sigue funcionando y deja el resultado en lista/estado.json.

Estados por video:
  en_vivo        transmitiendo ahora
  no_en_vivo     el video existe pero no está transmitiendo (terminó o es una grabación)
  no_existe      borrado, privado o ID inválido
  desconocido    YouTube no dejó revisar (por ejemplo, pidió verificar que no es un robot)
Además, "embebible": false indica que el dueño no permite verla fuera de YouTube
(en la Shield igual se ve con el plan B; en la web no).

También revisa los IDs de lista/candidatos.json (si existe), para probar reemplazos antes de usarlos.
"""
import json, os, re, time, urllib.request, urllib.error, datetime

UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"
HEAD = {"User-Agent": UA, "Accept-Language": "es-CL,es;q=0.9", "Cookie": "CONSENT=YES+1; SOCS=CAI"}


def reparar(t):
    t = t.replace("“", '"').replace("”", '"')
    t = re.sub(r'([\[,]\s*)"nombre"', r'\1{ "nombre"', t)
    t = re.sub(r"\}(\s*)\{", r"},\1{", t)
    return re.sub(r",(\s*)([\]}])", r"\1\2", t)


def leer(ruta):
    try:
        t = open(ruta, encoding="utf-8").read()
    except FileNotFoundError:
        return None
    try:
        return json.loads(t)
    except json.JSONDecodeError:
        return json.loads(reparar(t))


def id_video(t):
    t = str(t or "").strip()
    if re.fullmatch(r"[A-Za-z0-9_-]{11}", t):
        return t
    m = re.search(r"(?:v=|youtu\.be/|/live/|/embed/|/shorts/)([A-Za-z0-9_-]{11})", t)
    return m.group(1) if m else None


def pedir(url):
    req = urllib.request.Request(url, headers=HEAD)
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return r.status, r.read().decode("utf-8", "replace"), r.geturl()
    except urllib.error.HTTPError as e:
        return e.code, "", url
    except Exception:
        return 0, "", url


def revisar_video(vid):
    cod, _, _ = pedir(f"https://www.youtube.com/oembed?format=json&url=https://www.youtube.com/watch?v={vid}")
    embebible = None
    if cod == 200:
        embebible = True
    elif cod == 401:
        embebible = False
    elif cod in (400, 404):
        return {"id": vid, "estado": "no_existe", "embebible": None}

    cod, html, _ = pedir(f"https://www.youtube.com/watch?v={vid}&hl=es")
    if cod != 200 or not html:
        return {"id": vid, "estado": "desconocido", "embebible": embebible}
    titulo = ""
    m = re.search(r'<meta name="title" content="([^"]*)"', html)
    if m:
        titulo = m.group(1)
    if '"isLiveNow":true' in html:
        estado = "en_vivo"
    elif '"status":"ERROR"' in html or ('"status":"UNPLAYABLE"' in html and "isLiveContent" not in html):
        estado = "no_existe"
    elif '"status":"LOGIN_REQUIRED"' in html or "confirm you" in html.lower() or "no eres un bot" in html.lower():
        estado = "desconocido"
    elif '"isLiveNow":false' in html or '"isLiveContent":' in html:
        estado = "no_en_vivo"
    else:
        estado = "desconocido"
    if '"playableInEmbed":false' in html:
        embebible = False
    r = {"id": vid, "estado": estado, "embebible": embebible, "titulo": titulo}
    if estado == "en_vivo":
        alto = altura_maxima(html)
        if alto:
            r["alto"] = alto
        m = re.search(r'"startTimestamp":"([^"]+)"', html)
        if m:
            r["inicio"] = m.group(1)
        if os.environ.get("MINIATURAS"):
            os.makedirs("miniaturas", exist_ok=True)
            for nombre in ("maxresdefault_live.jpg", "hqdefault_live.jpg"):
                req = urllib.request.Request(f"https://i.ytimg.com/vi/{vid}/{nombre}", headers={"User-Agent": UA})
                try:
                    with urllib.request.urlopen(req, timeout=20) as f:
                        open(f"miniaturas/{vid}.jpg", "wb").write(f.read())
                    break
                except Exception:
                    pass
    return r


def altura_maxima(html):
    """Resolución máxima (alto en píxeles) que ofrece la transmisión."""
    altos = [int(x) for x in re.findall(r'"qualityLabel":"(\d{3,4})p', html)]
    m = re.search(r'"hlsManifestUrl":"([^"]+)"', html)
    if m:
        cod, txt, _ = pedir(m.group(1).replace("\\u0026", "&"))
        if cod == 200:
            altos += [int(h) for h in re.findall(r"RESOLUTION=\d+x(\d+)", txt)]
    return max(altos) if altos else None


def revisar_canal(canal):
    ruta = f"channel/{canal}" if canal.startswith("UC") else (canal if canal.startswith("@") else "@" + canal)
    cod, html, final = pedir(f"https://www.youtube.com/{ruta}/live")
    m = re.search(r'<link rel="canonical" href="https://www\.youtube\.com/watch\?v=([A-Za-z0-9_-]{11})"', html)
    if not m:
        return {"canal": canal, "estado": "no_en_vivo" if cod == 200 else "desconocido"}
    r = revisar_video(m.group(1))
    r["canal"] = canal
    return r


cache = {}
def video(vid):
    if vid not in cache:
        cache[vid] = revisar_video(vid)
        time.sleep(1.5)
    return cache[vid]


previo = leer("lista/estado.json") or {}
dias_previos = {}
for nl, filas in (previo.get("listas") or {}).items():
    for f in filas:
        dias_previos[(nl, f.get("nombre"))] = f.get("dias_caida", 1 if f.get("caida") else 0)
hoy = datetime.datetime.now(datetime.timezone(datetime.timedelta(hours=-3))).strftime("%Y-%m-%d")
mismo_dia = str(previo.get("fecha", "")).startswith(hoy)

resultado = {"fecha": datetime.datetime.now(datetime.timezone(datetime.timedelta(hours=-3))).strftime("%Y-%m-%d %H:%M"),
             "listas": {}, "candidatos": []}
for nombre_lista, ruta in (("chile", "lista/camaras.json"), ("mundo", "lista/mundo.json")):
    datos = leer(ruta)
    if not datos:
        continue
    filas = []
    for c in datos.get("camaras", []):
        if not c or c.get("desactivada"):
            continue
        fila = {"nombre": c.get("nombre", "?"), "fuentes": []}
        yt = c.get("youtube")
        for v in (yt if isinstance(yt, list) else [yt] if yt else []):
            vid = id_video(v)
            fila["fuentes"].append(video(vid) if vid else {"id": str(v), "estado": "no_existe"})
        canal = str(c.get("youtube_canal", "")).strip()
        if canal:
            vid = id_video(canal) if not (canal.startswith("UC") or canal.startswith("@")) else None
            fila["fuentes"].append(video(vid) if vid else revisar_canal(canal))
        if c.get("web"):
            fila["fuentes"].append({"web": c["web"], "estado": "desconocido"})
        if c.get("hls"):
            fila["fuentes"].append({"hls": c["hls"], "estado": "desconocido"})
        estados = [f.get("estado") for f in fila["fuentes"]]
        fila["ok"] = "en_vivo" in estados
        fila["caida"] = bool(estados) and all(e in ("no_en_vivo", "no_existe") for e in estados)
        antes = dias_previos.get((nombre_lista, fila["nombre"]), 0)
        # Días seguidos caída: en una misma fecha no se suma de nuevo.
        fila["dias_caida"] = (antes if mismo_dia and antes else antes + 1) if fila["caida"] else 0
        if c.get("buscar"):
            fila["buscar"] = c["buscar"]
        filas.append(fila)
    resultado["listas"][nombre_lista] = filas

cand = leer("lista/candidatos.json") or {}
for v in cand.get("ids", []):
    vid = id_video(v)
    if vid:
        resultado["candidatos"].append(video(vid))
for c in cand.get("canales", []):
    resultado["candidatos"].append(revisar_canal(str(c).strip()))

json.dump(resultado, open("lista/estado.json", "w", encoding="utf-8"), ensure_ascii=False, indent=1)

for nl, filas in resultado["listas"].items():
    caidas = [f["nombre"] for f in filas if f["caida"]]
    desc = sum(1 for f in filas if not f["ok"] and not f["caida"])
    print(f"{nl}: {len(filas)} cámaras · {len(caidas)} caídas · {desc} sin poder revisar")
    for n in caidas:
        print("   caída:", n)
if resultado["candidatos"]:
    for c in resultado["candidatos"]:
        print("candidato:", c.get("canal", ""), c.get("id", ""), c["estado"], c.get("alto", ""), "embebible" if c.get("embebible") else "", c.get("titulo", ""))
