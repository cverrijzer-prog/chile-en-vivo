"""Sr. Plex Fotos · Revisar que no se pierda ninguna foto.

Revisa con una «huella visual» (misma imagen aunque cambie la calidad, el tamaño o venga de WhatsApp):
  · las fotos que los scripts movieron a J:\\_Duplicados (sin contar _Eliminadas, que se borraron a propósito);
  · las fotos y videos de las carpetas sobrantes de Google (incluido lo que hay dentro de los .zip).
Las compara con TODAS las fotos que Immich tiene hoy (no en la papelera). Guarda solo las que NO tienen una
pareja visualmente igual, para que Cristian las revise y las devuelva / rescate con un clic.

No borra nada. «Devolver» mueve el archivo de _Duplicados a su carpeta original y lo saca de la papelera de
Immich; «Rescatar» COPIA el archivo de Google a J:\\Biblioteca\\Rescatadas Google (el original queda donde está).
"""
import base64
import hashlib
import io
import json
import os
import shutil
import threading
import time
import zipfile

import httpx
import numpy as np
from PIL import Image, ImageOps

import db
import girar

try:
    from pillow_heif import register_heif_opener
    register_heif_opener()
except Exception:  # noqa: BLE001
    pass

FOTOS = girar.FOTOS                                   # /fotos = J:\
DUPLICADOS = os.path.join(FOTOS, "_Duplicados")
RESCATADAS = os.path.join(FOTOS, "Biblioteca", "Rescatadas Google")
GOOGLE = ["Albumes_Google", "Fotos Google 10-06-2026", "Takeout_unido"]
IMAGEN = (".jpg", ".jpeg", ".png", ".heic", ".heif", ".gif", ".webp", ".tif", ".tiff", ".bmp", ".dng")
VIDEO = (".mov", ".mp4", ".m4v", ".avi", ".3gp", ".mkv", ".mts")
PAREJA = 10      # bits distintos (de 64) para decir «es la misma foto»
PARECIDA = 20    # hasta aquí se muestra como «parecida: revisa»

estado = {"fase": "", "hechos": 0, "total": 0, "corriendo": False, "error": "", "inicio": 0, "fin": 0,
          "con_pareja": 0, "sin_pareja": 0}
_hilo = None


def iniciar():
    db.con().executescript(
        """
        CREATE TABLE IF NOT EXISTS rev_items (
            id TEXT PRIMARY KEY,
            tipo TEXT,            -- 'dup' (de _Duplicados) | 'google'
            ruta TEXT,            -- archivo (o «zip::entrada»)
            destino TEXT,         -- dónde se devuelve / rescata
            nombre TEXT,
            asset TEXT,           -- la «sombra» en la papelera de Immich (si existe)
            pareja TEXT,          -- la foto más parecida que hay hoy en Immich
            dist INTEGER,         -- bits distintos con esa pareja (-1 = no se pudo comparar)
            mini TEXT,            -- miniatura JPEG en base64 (si no hay sombra en Immich)
            bytes INTEGER,
            estado TEXT DEFAULT 'pendiente',   -- pendiente | devuelta | dejar
            nota TEXT
        );
        """
    )
    db.con().commit()


# ───────────────────────── huella visual
def _dhash(im):
    g = im.convert("L").resize((9, 8), Image.LANCZOS)
    a = np.asarray(g, dtype=np.int16)
    bits = (a[:, 1:] > a[:, :-1]).flatten()
    return int(np.packbits(bits).view(">u8")[0])


def huellas(im):
    """Huella de la imagen en sus 4 posiciones (por si una está girada y la otra no)."""
    im = ImageOps.exif_transpose(im)
    im.thumbnail((256, 256))
    return [_dhash(im.rotate(90 * k, expand=True)) for k in range(4)]


def _mini(im):
    im = ImageOps.exif_transpose(im).convert("RGB")
    im.thumbnail((240, 240))
    b = io.BytesIO()
    im.save(b, "JPEG", quality=70)
    return base64.b64encode(b.getvalue()).decode()


_POP = np.array([bin(i).count("1") for i in range(256)], dtype=np.uint8)


def _cercana(refs, ids, hs):
    """La foto de Immich más parecida (distancia mínima entre las 4 posiciones)."""
    mejor, quien = 99, None
    if not len(refs):
        return mejor, quien
    for h in hs:
        x = np.bitwise_xor(refs, np.uint64(h)).view(np.uint8).reshape(-1, 8)
        d = _POP[x].sum(axis=1)
        i = int(d.argmin())
        if d[i] < mejor:
            mejor, quien = int(d[i]), ids[i]
    return mejor, quien


# ───────────────────────── Immich
def _cli():
    return httpx.Client(timeout=60, headers={"x-api-key": girar.clave(), "Accept": "application/json"})


def _assets(c, extra):
    out, pagina = [], 1
    while pagina:
        r = c.post(f"{girar.IMMICH}/search/metadata", json={"size": 1000, "page": pagina, "withExif": True, **extra})
        r.raise_for_status()
        d = r.json()["assets"]
        out += d["items"]
        pagina = int(d["nextPage"]) if d.get("nextPage") else None
    return out


def _thumb(c, aid):
    r = c.get(f"{girar.IMMICH}/assets/{aid}/thumbnail", params={"size": "thumbnail"})
    r.raise_for_status()
    return Image.open(io.BytesIO(r.content))


def _local(ruta_immich):
    if not (ruta_immich or "").startswith("/mnt/fotos/"):
        return None
    return os.path.join(FOTOS, ruta_immich[len("/mnt/fotos/"):])


# ───────────────────────── revisión (en un hilo aparte)
def _guardar(item):
    db.q("""INSERT INTO rev_items(id, tipo, ruta, destino, nombre, asset, pareja, dist, mini, bytes, estado, nota)
            VALUES(:id,:tipo,:ruta,:destino,:nombre,:asset,:pareja,:dist,:mini,:bytes,'pendiente',:nota)
            ON CONFLICT(id) DO UPDATE SET pareja=excluded.pareja, dist=excluded.dist, asset=excluded.asset,
              mini=COALESCE(excluded.mini, rev_items.mini), nota=excluded.nota""", item)


def _id(ruta):
    return hashlib.sha1(ruta.encode()).hexdigest()[:20]


def _revisar():
    e = estado
    with _cli() as c:
        e.update(fase="Leyendo las fotos de Immich", hechos=0, total=0)
        vivas = [a for a in _assets(c, {}) if not a.get("isTrashed")]
        papelera = _assets(c, {"withDeleted": True, "trashedAfter": "1970-01-01T00:00:00.000Z"})
        sombra = {a.get("originalPath"): a["id"] for a in papelera if a.get("isTrashed")}
        nombres = {(a.get("originalFileName") or "").lower() for a in vivas}
        tamanos = {(a.get("exifInfo") or {}).get("fileSizeInByte") for a in vivas}

        e.update(fase="Calculando la huella de las fotos de Immich", hechos=0, total=len(vivas))
        refs, ids = [], []
        for a in vivas:
            e["hechos"] += 1
            try:
                refs.append(_dhash(ImageOps.exif_transpose(_thumb(c, a["id"]))))
                ids.append(a["id"])
            except Exception:  # noqa: BLE001
                pass
        refs = np.array(refs, dtype=np.uint64)

        # qué revisar
        tareas = []
        for raiz, _, archivos in os.walk(DUPLICADOS):
            if os.sep + "_Eliminadas" in raiz + os.sep:
                continue
            for n in archivos:
                if n.lower().endswith(IMAGEN + VIDEO):
                    p = os.path.join(raiz, n)
                    rel = os.path.relpath(p, DUPLICADOS)
                    tareas.append(("dup", p, os.path.join(FOTOS, rel), n, None))
        for g in GOOGLE:
            base = os.path.join(FOTOS, g)
            for raiz, _, archivos in os.walk(base):
                for n in archivos:
                    p = os.path.join(raiz, n)
                    rel = os.path.relpath(p, base)
                    if n.lower().endswith(".zip"):
                        try:
                            with zipfile.ZipFile(p) as z:
                                for zi in z.infolist():
                                    if zi.filename.lower().endswith(IMAGEN + VIDEO) and zi.file_size:
                                        tareas.append(("google", f"{p}::{zi.filename}",
                                                       os.path.join(RESCATADAS, g, os.path.splitext(rel)[0], zi.filename),
                                                       os.path.basename(zi.filename), zi.file_size))
                        except zipfile.BadZipFile:
                            tareas.append(("google", p, os.path.join(RESCATADAS, g, rel), n, os.path.getsize(p)))
                    elif n.lower().endswith(IMAGEN + VIDEO):
                        tareas.append(("google", p, os.path.join(RESCATADAS, g, rel), n, os.path.getsize(p)))

        e.update(fase="Comparando con Immich", hechos=0, total=len(tareas), con_pareja=0, sin_pareja=0)
        zips = {}
        for tipo, ruta, destino, nombre, tam in tareas:
            e["hechos"] += 1
            item = {"id": _id(ruta), "tipo": tipo, "ruta": ruta, "destino": destino, "nombre": nombre,
                    "asset": None, "pareja": None, "dist": -1, "mini": None, "bytes": tam, "nota": ""}
            try:
                es_video = nombre.lower().endswith(VIDEO)
                if tipo == "dup":
                    item["asset"] = sombra.get("/mnt/fotos/" + os.path.relpath(destino, FOTOS).replace(os.sep, "/"))
                    item["bytes"] = os.path.getsize(ruta)
                if es_video:
                    # videos: hay pareja si Immich tiene uno con el mismo nombre o el mismo tamaño
                    if nombre.lower() in nombres or item["bytes"] in tamanos:
                        e["con_pareja"] += 1
                        continue
                    item["nota"] = "video sin un video igual en Immich"
                else:
                    im = None
                    if item["asset"]:
                        try:
                            im = _thumb(c, item["asset"])
                        except Exception:  # noqa: BLE001
                            im = None
                    if im is None:
                        if "::" in ruta:
                            zp, entrada = ruta.split("::", 1)
                            if zp not in zips:
                                for z in zips.values():
                                    z.close()
                                zips.clear()
                                zips[zp] = zipfile.ZipFile(zp)
                            im = Image.open(io.BytesIO(zips[zp].read(entrada)))
                        else:
                            im = Image.open(ruta)
                        im.load()
                        item["mini"] = _mini(im)
                    d, quien = _cercana(refs, ids, huellas(im))
                    item["dist"], item["pareja"] = d, quien
                    if d <= PAREJA:
                        e["con_pareja"] += 1
                        continue
            except Exception as ex:  # noqa: BLE001
                item["nota"] = f"no se pudo comparar ({type(ex).__name__})"
            e["sin_pareja"] += 1
            _guardar(item)
        for z in zips.values():
            z.close()


def _correr():
    estado.update(corriendo=True, error="", inicio=time.time(), fin=0)
    try:
        # se recalcula todo lo pendiente; lo ya devuelto o marcado se conserva
        db.q("DELETE FROM rev_items WHERE estado='pendiente'")
        _revisar()
        estado["fase"] = "Listo"
    except Exception as ex:  # noqa: BLE001
        estado.update(error=f"{type(ex).__name__}: {ex}", fase="Se detuvo por un error")
    finally:
        estado.update(corriendo=False, fin=time.time())


def lanzar():
    global _hilo
    if estado["corriendo"]:
        return False
    _hilo = threading.Thread(target=_correr, daemon=True)
    _hilo.start()
    return True


def lista():
    filas = db.q("SELECT id, tipo, nombre, ruta, destino, asset, pareja, dist, bytes, estado, nota, "
                 "mini IS NOT NULL AS tiene_mini FROM rev_items ORDER BY tipo, dist DESC, nombre")
    for f in filas:
        f["carpeta"] = os.path.relpath(f["destino"], FOTOS).replace(os.sep, "\\")
        f.pop("ruta", None)
        f.pop("destino", None)
    return filas


def mini(item_id):
    f = db.q("SELECT mini FROM rev_items WHERE id=?", (item_id,), uno=True)
    return base64.b64decode(f["mini"]) if f and f["mini"] else None


def marcar(item_id, valor):
    db.q("UPDATE rev_items SET estado=? WHERE id=?", (valor, item_id))


def _libre(destino):
    if not os.path.exists(destino):
        return destino
    b, e = os.path.splitext(destino)
    i = 1
    while os.path.exists(f"{b}_recuperada{i}{e}"):
        i += 1
    return f"{b}_recuperada{i}{e}"


def devolver(ids):
    """Devuelve (de _Duplicados) o rescata (de Google) las elegidas. Al final pide a Immich que escanee."""
    hechas, errores, restaurar = 0, [], []
    for item_id in ids:
        f = db.q("SELECT * FROM rev_items WHERE id=?", (item_id,), uno=True)
        if not f or f["estado"] == "devuelta":
            continue
        try:
            destino = _libre(f["destino"])
            os.makedirs(os.path.dirname(destino), exist_ok=True)
            if f["tipo"] == "dup":
                shutil.move(f["ruta"], destino)
                if f["asset"] and destino == f["destino"]:
                    restaurar.append(f["asset"])
            elif "::" in f["ruta"]:
                zp, entrada = f["ruta"].split("::", 1)
                with zipfile.ZipFile(zp) as z, z.open(entrada) as src, open(destino, "wb") as dst:
                    shutil.copyfileobj(src, dst, 1024 * 1024)
            else:
                shutil.copy2(f["ruta"], destino)
            db.q("UPDATE rev_items SET estado='devuelta', nota=? WHERE id=?", (os.path.relpath(destino, FOTOS), item_id))
            hechas += 1
        except Exception as ex:  # noqa: BLE001
            errores.append(f"{f['nombre']}: {ex}")
    with _cli() as c:
        if restaurar:
            for i in range(0, len(restaurar), 200):
                c.post(f"{girar.IMMICH}/trash/restore/assets", json={"ids": restaurar[i:i + 200]})
        try:
            for lib in c.get(f"{girar.IMMICH}/libraries").json():
                c.post(f"{girar.IMMICH}/libraries/{lib['id']}/scan")
        except Exception:  # noqa: BLE001
            pass
    return {"hechas": hechas, "errores": errores[:20]}


# ───────── Devolver toda la papelera de Immich ─────────
def papelera_devolver():
    """Saca de la papelera de Immich TODO lo que hay. Si la foto es de J:\\ y su archivo está en _Duplicados,
    primero lo vuelve a su carpeta original (si no, Immich la volvería a esconder al escanear)."""
    with _cli() as c:
        todas = _assets(c, {"withDeleted": True, "trashedAfter": "1970-01-01T00:00:00.000Z"})
    papelera = [a for a in todas if a.get("isTrashed")]
    indice = None   # nombre -> rutas en _Duplicados (solo si hace falta)
    movidas, ya_estaban, no_halladas, errores = 0, 0, [], []
    for a in papelera:
        ruta = a.get("originalPath") or ""
        if not ruta.startswith("/mnt/fotos/"):
            continue   # subida desde el teléfono: basta con restaurarla
        rel = ruta[len("/mnt/fotos/"):]
        orig = os.path.join(FOTOS, rel)
        if os.path.exists(orig):
            ya_estaban += 1
            continue
        cand = []
        g = db.q("SELECT destino FROM fot_girar WHERE asset_id=?", (a["id"],), uno=True)
        if g and g["destino"]:
            cand.append(g["destino"])
        cand += [os.path.join(DUPLICADOS, rel), os.path.join(girar.PAPELERA_J, rel)]
        fuente = next((p for p in cand if os.path.isfile(p)), None)
        if not fuente:
            if indice is None:
                indice = {}
                for raiz, _, archivos in os.walk(DUPLICADOS):
                    for n in archivos:
                        indice.setdefault(n.lower(), []).append(os.path.join(raiz, n))
            tam = (a.get("exifInfo") or {}).get("fileSizeInByte")
            for p in indice.get(os.path.basename(rel).lower(), []):
                if os.path.isfile(p) and (not tam or os.path.getsize(p) == tam):
                    fuente = p
                    break
        if not fuente:
            no_halladas.append(a.get("originalFileName") or rel)
            continue
        try:
            os.makedirs(os.path.dirname(orig), exist_ok=True)
            shutil.move(fuente, orig)
            movidas += 1
        except Exception as ex:  # noqa: BLE001
            errores.append(f"{os.path.basename(rel)}: {ex}")
    with _cli() as c:
        ids = [a["id"] for a in papelera]
        for i in range(0, len(ids), 200):
            c.post(f"{girar.IMMICH}/trash/restore/assets", json={"ids": ids[i:i + 200]})
        try:
            for lib in c.get(f"{girar.IMMICH}/libraries").json():
                c.post(f"{girar.IMMICH}/libraries/{lib['id']}/scan")
        except Exception:  # noqa: BLE001
            pass
    db.q("UPDATE fot_girar SET accion='ok' WHERE accion='eliminado'")
    return {"en_papelera": len(papelera), "archivos_devueltos": movidas, "ya_estaban": ya_estaban,
            "no_hallados": no_halladas[:50], "n_no_hallados": len(no_halladas), "errores": errores[:20]}


# ───────── Devolver TODO lo que queda en _Duplicados y _Para_borrar ─────────
def _igual(a, b):
    if os.path.getsize(a) != os.path.getsize(b):
        return False
    h = []
    for p in (a, b):
        s = hashlib.sha1()
        with open(p, "rb") as f:
            for blk in iter(lambda: f.read(1 << 20), b""):
                s.update(blk)
        h.append(s.digest())
    return h[0] == h[1]


def devolver_todo():
    """Todo archivo de foto/video en _Duplicados vuelve a su carpeta original, y lo de _Para_borrar va a
    Biblioteca/Recuperadas Para_borrar. Solo se queda atrás lo que es byte a byte idéntico a lo que ya está
    en su lugar (copia exacta). Después decide él en «Fotos repetidas»."""
    para_borrar = os.path.join(FOTOS, "_Para_borrar")
    destino_pb = os.path.join(FOTOS, "Biblioteca", "Recuperadas Para_borrar")
    hechas, identicas, errores = 0, 0, []
    for base, dest_base in ((DUPLICADOS, FOTOS), (para_borrar, destino_pb)):
        for raiz, _, archivos in os.walk(base):
            for n in archivos:
                if not n.lower().endswith(IMAGEN + VIDEO):
                    continue
                p = os.path.join(raiz, n)
                rel = os.path.relpath(p, base)
                if base == DUPLICADOS and rel.split(os.sep)[0] == "_Eliminadas":
                    rel = os.path.relpath(rel, "_Eliminadas")
                dest = os.path.join(dest_base, rel)
                try:
                    if os.path.exists(dest) and _igual(p, dest):
                        identicas += 1
                        continue
                    dest = _libre(dest)
                    os.makedirs(os.path.dirname(dest), exist_ok=True)
                    shutil.move(p, dest)
                    hechas += 1
                except Exception as ex:  # noqa: BLE001
                    errores.append(f"{n}: {ex}")
    with _cli() as c:
        try:
            for lib in c.get(f"{girar.IMMICH}/libraries").json():
                c.post(f"{girar.IMMICH}/libraries/{lib['id']}/scan")
        except Exception:  # noqa: BLE001
            pass
    return {"devueltas": hechas, "identicas": identicas, "errores": errores[:20], "n_errores": len(errores)}


# ───────── Comprobar la papelera de Immich antes de vaciarla ─────────
def papelera_comprobar():
    """Para cada foto en la papelera, busca si hay una viva igual: mismo contenido (checksum) o mismo nombre y tamaño.
    Devuelve las que NO tienen copia, para no vaciar la papelera a ciegas."""
    with _cli() as c:
        todas = _assets(c, {"withDeleted": True, "trashedAfter": "1970-01-01T00:00:00.000Z"})
        vivas = _assets(c, {})
    papelera = [a for a in todas if a.get("isTrashed")]
    sumas = {a.get("checksum") for a in vivas if a.get("checksum")}
    nom_tam = {((a.get("originalFileName") or "").lower(), (a.get("exifInfo") or {}).get("fileSizeInByte")) for a in vivas}
    igual, nombre, sin = 0, 0, []
    for a in papelera:
        if a.get("checksum") in sumas:
            igual += 1
        elif ((a.get("originalFileName") or "").lower(), (a.get("exifInfo") or {}).get("fileSizeInByte")) in nom_tam:
            nombre += 1
        else:
            r = a.get("originalPath") or ""
            sin.append({"id": a["id"], "nombre": a.get("originalFileName"), "ruta": r.replace("/mnt/fotos/", "J:\\").replace("/", "\\"),
                        "existe": bool(_ruta_j(r)), "tipo": a.get("type")})
    return {"en_papelera": len(papelera), "copia_identica": igual, "mismo_nombre_tamano": nombre,
            "sin_copia": len(sin), "lista": sin[:300]}


def _ruta_j(r):
    if not r.startswith("/mnt/fotos/"):
        return False
    return os.path.exists(os.path.join(FOTOS, r[len("/mnt/fotos/"):]))


# ───────── Revisión estricta de las carpetas de Google (nombre + tamaño) ─────────
estado_g = {"corriendo": False, "fase": "", "hechos": 0, "total": 0, "ya_estan": 0, "rescatadas": 0, "errores": [], "fin": None}


def google_estricto():
    if estado_g["corriendo"]:
        return
    estado_g.update(corriendo=True, fase="Leyendo Immich", hechos=0, total=0, ya_estan=0, rescatadas=0, errores=[], fin=None)
    threading.Thread(target=_google_estricto, daemon=True).start()


def _google_estricto():
    e = estado_g
    try:
        with _cli() as c:
            vivas = _assets(c, {})
        hay = {((a.get("originalFileName") or "").lower(), (a.get("exifInfo") or {}).get("fileSizeInByte")) for a in vivas}
        e["fase"] = "Buscando en las carpetas de Google"
        tareas = []   # (origen, entrada_zip|None, destino, nombre, tamaño)
        for g in GOOGLE:
            base = os.path.join(FOTOS, g)
            for raiz, _, archivos in os.walk(base):
                for n in archivos:
                    p = os.path.join(raiz, n)
                    rel = os.path.relpath(p, base)
                    if n.lower().endswith(".zip"):
                        try:
                            with zipfile.ZipFile(p) as z:
                                for zi in z.infolist():
                                    if zi.filename.lower().endswith(IMAGEN + VIDEO) and zi.file_size:
                                        tareas.append((p, zi.filename, os.path.join(RESCATADAS, g, os.path.splitext(rel)[0], zi.filename),
                                                       os.path.basename(zi.filename), zi.file_size))
                        except zipfile.BadZipFile:
                            e["errores"].append(f"zip dañado: {rel}")
                    elif n.lower().endswith(IMAGEN + VIDEO):
                        tareas.append((p, None, os.path.join(RESCATADAS, g, rel), n, os.path.getsize(p)))
        e.update(fase="Comparando y rescatando", total=len(tareas))
        for origen, entrada, destino, nombre, tam in tareas:
            e["hechos"] += 1
            if (nombre.lower(), tam) in hay:
                e["ya_estan"] += 1
                continue
            try:
                if os.path.exists(destino) and os.path.getsize(destino) == tam:
                    e["ya_estan"] += 1   # ya rescatada antes
                    continue
                destino = _libre(destino)
                os.makedirs(os.path.dirname(destino), exist_ok=True)
                if entrada:
                    with zipfile.ZipFile(origen) as z, z.open(entrada) as src, open(destino, "wb") as dst:
                        shutil.copyfileobj(src, dst, 1024 * 1024)
                else:
                    shutil.copy2(origen, destino)
                e["rescatadas"] += 1
            except Exception as ex:  # noqa: BLE001
                e["errores"].append(f"{nombre}: {ex}")
        with _cli() as c:
            try:
                for lib in c.get(f"{girar.IMMICH}/libraries").json():
                    c.post(f"{girar.IMMICH}/libraries/{lib['id']}/scan")
            except Exception:  # noqa: BLE001
                pass
        e["fase"] = "Listo"
    except Exception as ex:  # noqa: BLE001
        e["errores"].append(str(ex)); e["fase"] = "Error"
    finally:
        e["corriendo"] = False; e["fin"] = time.time()


def papelera_vaciar():
    """Borra de Immich (definitivo) solo las fichas de la papelera que NO tienen archivo en J:\\ y que tienen
    otra viva con el mismo nombre y tamaño, o son de «Pucon 2025» (borradas a propósito). Nada más."""
    with _cli() as c:
        todas = _assets(c, {"withDeleted": True, "trashedAfter": "1970-01-01T00:00:00.000Z"})
        vivas = _assets(c, {})
        papelera = [a for a in todas if a.get("isTrashed")]
        nom_tam = {((a.get("originalFileName") or "").lower(), (a.get("exifInfo") or {}).get("fileSizeInByte")) for a in vivas}
        borrar, quedan = [], 0
        for a in papelera:
            r = a.get("originalPath") or ""
            con_copia = ((a.get("originalFileName") or "").lower(), (a.get("exifInfo") or {}).get("fileSizeInByte")) in nom_tam
            if r.startswith("/mnt/fotos/") and not _ruta_j(r) and (con_copia or "/Pucon 2025/" in r):
                borrar.append(a["id"])
            else:
                quedan += 1
        errores = []
        for i in range(0, len(borrar), 500):
            rr = c.request("DELETE", f"{girar.IMMICH}/assets", json={"ids": borrar[i:i + 500], "force": True})
            if rr.status_code >= 300:
                errores.append(f"{rr.status_code}: {rr.text[:200]}")
    return {"borradas": len(borrar) if not errores else None, "intentadas": len(borrar), "quedan": quedan, "errores": errores[:5]}
