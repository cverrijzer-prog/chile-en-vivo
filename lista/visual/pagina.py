"""Revisión visual de las cámaras y datos para la página de estado.

Uso:
  python3 lista/visual/pagina.py hojas  REV SALIDA
      REV: carpeta con revision.json e img/ (rama "revision", del workflow miniaturas.yml).
      Arma en SALIDA/hojas/ hojas de contacto (12 cámaras por hoja, numeradas) para
      mirarlas, y SALIDA/huellas.json con la huella de cada imagen y si es igual a la
      del día anterior (posible imagen congelada).
  python3 lista/visual/pagina.py pagina REV SALIDA
      Arma SALIDA/pagina/ con data.json e img/<ID>.jpg (reducidas) para publicar la
      página de estado, usando lista/visual/veredictos.json.

lista/visual/veredictos.json (lo escribe la revisión diaria):
  {"fecha": "AAAA-MM-DD HH:MM",
   "camaras": {"<ID>": {"veredicto": "ok|otro_lugar|congelada|pantalla|grabacion|oscura|sin_imagen",
                        "nota": "texto corto", "hash": "...", "dias_mal": 0}}}
"""
import json, os, sys, datetime
from zoneinfo import ZoneInfo
from PIL import Image, ImageDraw, ImageFont

LISTAS = (("chile", "lista/camaras.json"), ("mundo", "lista/mundo.json"))
VER = "lista/visual/veredictos.json"
MAL = {"otro_lugar", "congelada", "pantalla", "grabacion", "sin_imagen"}


def cargar(p, defecto):
    try:
        return json.load(open(p))
    except Exception:
        return defecto


def dhash(ruta):
    im = Image.open(ruta).convert("L").resize((17, 16))
    px = list(im.tobytes())
    bits = "".join("1" if px[r * 17 + c] > px[r * 17 + c + 1] else "0" for r in range(16) for c in range(16))
    return "%064x" % int(bits, 2)


def distancia(a, b):
    return bin(int(a, 16) ^ int(b, 16)).count("1")


def camaras(rev):
    """Una entrada por cámara, con la fuente que se muestra (la primera en vivo)."""
    estado = cargar("lista/estado.json", {})
    revision = {x["id"]: x for x in cargar(os.path.join(rev, "revision.json"), [])}
    out = []
    for col, ruta in LISTAS:
        est = {c["nombre"]: c for c in estado.get("listas", {}).get(col, [])}
        for c in cargar(ruta, {}).get("camaras", []):
            ids = c.get("youtube") or []
            if isinstance(ids, str):
                ids = [ids]
            e = est.get(c["nombre"], {})
            todas = e.get("fuentes") or [{"id": i, "estado": "desconocido"} for i in ids]
            fuentes = [x for x in todas if x.get("id")]
            externa = next((x.get("web") or x.get("hls") for x in todas if x.get("web") or x.get("hls")), None)
            vivo = next((f for f in fuentes if f.get("estado") == "en_vivo"), None)
            f = vivo or (fuentes[0] if fuentes else None)
            vid = f["id"] if f else None
            r = revision.get(vid, {}) if vid else {}
            img = os.path.join(rev, "img", f"{vid}.jpg") if vid else None
            out.append({
                "col": col, "nombre": c["nombre"],
                "lugar": ", ".join(x for x in (c.get("ciudad"), c.get("pais"), c.get("region")) if x),
                "id": vid, "web": c.get("web") or externa, "canal": c.get("youtube_canal"),
                "estado": f.get("estado") if f else ("externa" if (c.get("web") or externa) else ("canal" if c.get("youtube_canal") else "sin_enlace")),
                "titulo": (f or {}).get("titulo") or r.get("titulo", ""),
                "dias_caida": e.get("dias_caida", 0) if e.get("caida") else 0,
                "fuentes": [{"id": x["id"], "estado": x.get("estado")} for x in fuentes],
                "img": img if img and os.path.exists(img) else None,
                "sin_enlace": bool(c.get("sin_enlace")),
            })
    return out


def hojas(rev, sal):
    cams = camaras(rev)
    ver = cargar(VER, {}).get("camaras", {})
    os.makedirs(os.path.join(sal, "hojas"), exist_ok=True)
    try:
        fuente = ImageFont.truetype("/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf", 15)
    except Exception:
        fuente = ImageFont.load_default()
    huellas, W, H, COLS, FILAS = {}, 400, 225, 4, 3
    for n in range(0, len(cams), COLS * FILAS):
        grupo = cams[n:n + COLS * FILAS]
        hoja = Image.new("RGB", (COLS * W, FILAS * (H + 24)), "black")
        d = ImageDraw.Draw(hoja)
        for k, c in enumerate(grupo):
            i = n + k + 1
            x, y = (k % COLS) * W, (k // COLS) * (H + 24)
            marca = ""
            if c["img"]:
                h = dhash(c["img"])
                prev = ver.get(c["id"], {}).get("hash")
                igual = bool(prev) and distancia(h, prev) <= 3
                huellas[c["id"]] = {"hash": h, "igual_ayer": igual}
                marca = " [IGUAL AYER]" if igual else ""
                hoja.paste(Image.open(c["img"]).convert("RGB").resize((W, H)), (x, y + 24))
            else:
                d.text((x + 10, y + 100), "SIN IMAGEN", fill="red", font=fuente)
            d.text((x + 4, y + 3), f"{i}. {c['nombre']} ({c['estado']}){marca}"[:52], fill="yellow", font=fuente)
        hoja.save(os.path.join(sal, "hojas", f"hoja_{n // (COLS * FILAS) + 1:02d}.jpg"), quality=80)
    lista = [{"n": i + 1, "id": c["id"], "nombre": c["nombre"], "lugar": c["lugar"], "estado": c["estado"],
              "titulo": c["titulo"], **huellas.get(c["id"], {})} for i, c in enumerate(cams)]
    json.dump(lista, open(os.path.join(sal, "huellas.json"), "w"), ensure_ascii=False, indent=1)
    print(f"{len(cams)} cámaras en {len(os.listdir(os.path.join(sal, 'hojas')))} hojas; "
          f"iguales a ayer: {[x['n'] for x in lista if x.get('igual_ayer')]}")


def pagina(rev, sal):
    cams = camaras(rev)
    vers = cargar(VER, {})
    ver = vers.get("camaras", {})
    os.makedirs(os.path.join(sal, "img"), exist_ok=True)
    for c in cams:
        v = ver.get(c["id"], {}) if c["id"] else {}
        c["veredicto"], c["nota"], c["dias_mal"] = v.get("veredicto", ""), v.get("nota", ""), v.get("dias_mal", 0)
        if c["img"]:
            im = Image.open(c["img"]).convert("RGB")
            im.thumbnail((480, 270))
            im.save(os.path.join(sal, "img", f"{c['id']}.jpg"), quality=72)
            c["img"] = f"img/{c['id']}.jpg"
    estado = cargar("lista/estado.json", {})
    data = {"generada": datetime.datetime.now(ZoneInfo("America/Santiago")).strftime("%Y-%m-%d %H:%M"),
            "informe": estado.get("fecha", ""), "revision_visual": vers.get("fecha", ""), "camaras": cams}
    json.dump(data, open(os.path.join(sal, "data.json"), "w"), ensure_ascii=False)
    print(f"{len(cams)} cámaras; imágenes en {sal}/img")


if __name__ == "__main__":
    {"hojas": hojas, "pagina": pagina}[sys.argv[1]](sys.argv[2], sys.argv[3])
