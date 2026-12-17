"""Revisión manual: para cada video de lista/mundo.json guarda si existe (oEmbed) y la miniatura en vivo pública."""
import json, os, time, urllib.request, urllib.error
os.makedirs("salida/img", exist_ok=True)
def pedir(url):
    try:
        with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"}), timeout=20) as r:
            return r.status, r.read(), r.headers.get("Last-Modified", "")
    except urllib.error.HTTPError as e:
        return e.code, b"", ""
    except Exception:
        return 0, b"", ""
out = []
def camaras(lista):
    if lista == "lista/candidatos.json":
        # candidatos por revisar (los deja la búsqueda diaria de cámaras)
        return [{"nombre": "candidato", "youtube": [v]} for v in json.load(open(lista)).get("ids", [])]
    return json.load(open(lista))["camaras"]
for lista in ("lista/camaras.json", "lista/mundo.json", "lista/candidatos.json"):
  if not os.path.exists(lista): continue
  for c in camaras(lista):
      for v in c.get("youtube", []) or []:
          r = {"lista": lista, "nombre": c["nombre"], "id": v}
          cod, txt, _ = pedir(f"https://www.youtube.com/oembed?format=json&url=https://www.youtube.com/watch?v={v}")
          r["oembed"] = cod
          if cod == 200: r["titulo"] = json.loads(txt).get("title", "")
          for n in ("maxresdefault_live.jpg", "hqdefault_live.jpg"):
              cod, img, lm = pedir(f"https://i.ytimg.com/vi/{v}/{n}")
              if cod == 200 and img:
                  open(f"salida/img/{v}.jpg", "wb").write(img); r["img"] = n; r["modificada"] = lm; break
          out.append(r); print(r, flush=True); time.sleep(0.5)
json.dump(out, open("salida/revision.json", "w"), ensure_ascii=False, indent=1)
