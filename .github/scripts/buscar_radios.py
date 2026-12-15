"""Búsqueda manual de radios en radio-browser.info: prueba que cada stream responda con audio. Resultado en salida/radios.json."""
import json, os, sys, urllib.request, urllib.parse
os.makedirs("salida", exist_ok=True)
H = {"User-Agent": "ChileEnVivo/1.0"}
def get(url, n=None):
    with urllib.request.urlopen(urllib.request.Request(url, headers=H), timeout=20) as r:
        return (r.read(n) if n else r.read()), r.headers.get("Content-Type", ""), r.geturl()
res = []
for q in sys.argv[1:]:
    tipo, valor = q.split("=", 1)
    valor = urllib.parse.unquote(valor)
    url = f"https://de1.api.radio-browser.info/json/stations/{tipo}/{urllib.parse.quote(valor)}?hidebroken=true&order=votes&reverse=true&limit=15"
    try:
        est = json.loads(get(url)[0])
    except Exception as e:
        print("error", q, e); continue
    for s in est:
        r = {"busqueda": q, "nombre": s["name"], "url": s["url_resolved"], "codec": s["codec"], "kbps": s["bitrate"],
             "votos": s["votes"], "pais": s["countrycode"], "tags": s["tags"][:80]}
        try:
            datos, ct, final = get(s["url_resolved"], 20000)
            r["prueba"] = f"ok {ct} {len(datos)}B"
        except Exception as e:
            r["prueba"] = f"falla {e}"[:80]
        res.append(r); print(r, flush=True)
json.dump(res, open("salida/radios.json", "w"), ensure_ascii=False, indent=1)
