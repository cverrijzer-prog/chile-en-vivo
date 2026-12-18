"""Revisa lista/camaras.json (o la lista que se indique, por ejemplo lista/mundo.json) y explica en español cualquier error, con el número de línea."""
import json, re, sys

import sys as _s
RUTA = _s.argv[1] if len(_s.argv) > 1 else "lista/camaras.json"
texto = open(RUTA, encoding="utf-8").read()
errores, avisos = [], []

def linea_de(fragmento):
    i = texto.find(fragmento)
    return texto.count("\n", 0, i) + 1 if i >= 0 else 1

for n, l in enumerate(texto.splitlines(), 1):
    if any(c in l for c in "“”„«»"):
        errores.append((n, "Hay comillas curvas (“ ”). Cámbialas por comillas rectas \"."))

try:
    datos = json.loads(texto)
except json.JSONDecodeError as e:
    pista = "Revisa que la cámara anterior termine en }, (con la llave y la coma)."
    if "Expecting ',' delimiter" in e.msg:
        pista = "Falta una coma: la cámara anterior debe terminar en },"
    elif "Expecting property name" in e.msg:
        pista = "A la cámara de la línea anterior le falta cerrar con }, o sobra una coma al final de la lista."
    errores.append((e.lineno, f"La lista no se puede leer. {pista}"))
    datos = None

if datos is not None:
    camaras = datos.get("camaras", [])
    if not camaras:
        errores.append((1, "No hay cámaras en la lista."))
    vistos = {}
    for c in camaras:
        nombre = c.get("nombre", "(sin nombre)")
        ln = linea_de(f'"{nombre}"')
        if "rotulo" in c and c["rotulo"] not in ("arriba-izquierda", "arriba-derecha", "abajo-izquierda", "abajo-derecha"):
            avisos.append((ln, f"«{nombre}»: \"rotulo\" debe ser arriba-izquierda, arriba-derecha, abajo-izquierda o abajo-derecha."))
        fuentes = [k for k in ("youtube", "youtube_canal", "web", "hls") if c.get(k)]
        if not fuentes and not c.get("sin_enlace"):
            errores.append((ln, f"«{nombre}» no tiene fuente: falta \"youtube\", \"youtube_canal\", \"web\" o \"hls\"."))
        yt = c.get("youtube", [])
        for v in (yt if isinstance(yt, list) else [yt]):
            m = re.search(r"(?:v=|youtu\.be/|/live/|/embed/)([A-Za-z0-9_-]{11})", v) or re.fullmatch(r"([A-Za-z0-9_-]{11})", v.strip())
            if not m:
                errores.append((ln, f"«{nombre}»: \"{v}\" no parece un código o enlace de video de YouTube."))
                continue
            vid = m.group(1)
            if vid in vistos:
                avisos.append((ln, f"«{nombre}» usa el mismo video ({vid}) que «{vistos[vid]}»."))
            vistos[vid] = nombre
        canal = c.get("youtube_canal", "")
        if canal and not (canal.startswith("UC") or canal.startswith("@")) and not c.get("titulo"):
            avisos.append((ln, f"«{nombre}»: \"{canal}\" no es un canal (los canales empiezan con UC o @). Se usará como video."))

for ln, msg in avisos:
    print(f"::warning file={RUTA},line={ln}::{msg}")
for ln, msg in errores:
    print(f"::error file={RUTA},line={ln}::{msg}")

if errores:
    print(f"\n✗ La lista tiene {len(errores)} error(es). La app seguirá usando la última lista buena hasta que se corrija.")
    sys.exit(1)
print(f"✓ Lista correcta: {len(datos['camaras'])} cámaras" + (f" ({len(avisos)} aviso(s))" if avisos else ""))
