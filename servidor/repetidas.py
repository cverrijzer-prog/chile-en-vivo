"""Sr. Plex Fotos · Fotos repetidas: grupos de fotos visualmente iguales (aunque cambie el nombre, la fecha,
la calidad, el tamaño o estén giradas), con la «original» sugerida. Recuerda lo ya revisado.

Eliminar usa girar.eliminar (papelera de Immich; si es de J:\\ el archivo va a J:\\_Duplicados\\_Eliminadas)
y se puede deshacer con girar.deshacer.
"""
import hashlib
import math
import json
import re
import threading
import time

import numpy as np
from PIL import Image, ImageChops

import db
import girar
import revisar

IGUAL = 8   # bits distintos (de 64) para considerar que son la misma foto

estado = {"fase": "", "hechos": 0, "total": 0, "corriendo": False, "error": "", "fin": 0, "grupos": 0}


def iniciar():
    db.con().executescript(
        """
        CREATE TABLE IF NOT EXISTS rep_grupos (
            id TEXT PRIMARY KEY,      -- huella de los integrantes
            fotos TEXT,               -- JSON: lista de fotos (id, nombre, fecha, ancho, alto, bytes, original)
            estado TEXT DEFAULT 'pendiente',   -- pendiente | resuelto | distintas
            elegida TEXT,             -- la que quedó
            eliminadas TEXT,          -- JSON: las que se mandaron a la papelera (para deshacer)
            t REAL
        );
        CREATE TABLE IF NOT EXISTS rep_huellas (asset TEXT PRIMARY KEY, h INTEGER);
        CREATE TABLE IF NOT EXISTS rep_finas (asset TEXT PRIMARY KEY, h TEXT, g TEXT);
        CREATE TABLE IF NOT EXISTS rep_fechas (asset TEXT PRIMARY KEY, antes TEXT, despues TEXT, t REAL);
        CREATE TABLE IF NOT EXISTS rep_centro (asset TEXT PRIMARY KEY, h INTEGER);
        CREATE TABLE IF NOT EXISTS rep_duracion (asset TEXT PRIMARY KEY, s REAL);
        """
    )
    try:
        db.con().execute("ALTER TABLE rep_grupos ADD COLUMN tipo TEXT DEFAULT 'foto'")
    except Exception:  # noqa: BLE001
        pass
    db.con().commit()


def _puntaje(a):
    """Cuál conviene como original: no de WhatsApp, con fecha real de cámara, más resolución y más peso."""
    ex = a.get("exifInfo") or {}
    nombre = (a.get("originalFileName") or "").lower()
    wa = bool(re.search(r"-wa\d+|whatsapp", nombre))
    captura = nombre.endswith(".png")
    pix = (ex.get("exifImageWidth") or 0) * (ex.get("exifImageHeight") or 0)
    f = _fecha_de(ex.get("dateTimeOriginal") or a.get("localDateTime") or "")
    antig = -(f.timestamp()) if f else -9e12
    return (not wa, not captura, bool(ex.get("dateTimeOriginal")), pix, antig, ex.get("fileSizeInByte") or 0)


def _ficha(a, original):
    ex = a.get("exifInfo") or {}
    return {"id": a["id"], "nombre": a.get("originalFileName") or "", "fecha": str(ex.get("dateTimeOriginal") or a.get("localDateTime") or "")[:16].replace("T", " "),
            "ancho": ex.get("exifImageWidth") or 0, "alto": ex.get("exifImageHeight") or 0, "bytes": ex.get("fileSizeInByte") or 0,
            "subida": not str(a.get("originalPath", "")).startswith("/mnt/fotos/"), "original": original,
            "dur": _dur_txt(a) if a.get("type") == "VIDEO" else ""}


def _dur(a):
    """Duración del video en segundos (Immich la da como «0:01:23.456000»)."""
    try:
        h, m, sg = str(a.get("duration") or "0:0:0").split(":")
        return int(h) * 3600 + int(m) * 60 + float(sg)
    except ValueError:
        return 0.0


def _dur_txt(a):
    d = int(round(_dur(a)))
    return f"{d // 60}:{d % 60:02d}"


def _huella_centro(im):
    """Huella del centro de la foto, sin bordes negros/blancos: encuentra la misma foto recortada o con franjas."""
    g = im.convert("L")
    w, h = g.size
    esquina = g.getpixel((0, 0))
    caja = ImageChops.difference(g, Image.new("L", g.size, esquina)).point(lambda v: 255 if v > 24 else 0).getbbox()
    if caja and (caja[2] - caja[0]) > w * 0.3 and (caja[3] - caja[1]) > h * 0.3:
        g = g.crop(caja)
    w, h = g.size
    lado = min(w, h)
    g = g.crop(((w - lado) // 2, (h - lado) // 2, (w - lado) // 2 + lado, (h - lado) // 2 + lado))
    return revisar._dhash(g)


def _area_util(aid, a):
    """(píxeles de foto real redondeados, fracción sin franjas): a igual foto real, gana la que no tiene franjas."""
    ex = a.get("exifInfo") or {}
    pix = (ex.get("exifImageWidth") or 0) * (ex.get("exifImageHeight") or 0)
    frac = 1.0
    try:
        with revisar._cli() as c:
            g = revisar.ImageOps.exif_transpose(revisar._thumb(c, aid)).convert("L")
        caja = ImageChops.difference(g, Image.new("L", g.size, g.getpixel((0, 0)))).point(lambda v: 255 if v > 24 else 0).getbbox()
        if caja:
            frac = ((caja[2] - caja[0]) * (caja[3] - caja[1])) / (g.size[0] * g.size[1])
    except Exception:  # noqa: BLE001
        pass
    util = pix * frac
    return (round(math.log(util) / math.log(1.05)) if util > 1 else 0, frac)   # mismo tramo si difieren < 5 %


def _con_signo(h):
    return h - (1 << 64) if h >= (1 << 63) else h


def _lider(n, cerca_de):
    """Grupos sin encadenar: cada uno tiene un centro y solo entran las que se parecen DIRECTAMENTE a él.
    cerca_de(i, candidatos) devuelve los candidatos que van con i."""
    libre = np.ones(n, dtype=bool)
    grupos = []
    for i in range(n):
        if not libre[i]:
            continue
        cand = np.nonzero(libre)[0]
        cand = cand[cand > i]
        cerca = cerca_de(i, cand) if len(cand) else cand
        libre[i] = False
        if len(cerca):
            libre[cerca] = False
            grupos.append([i] + [int(j) for j in cerca])
    return grupos


def _dist_vec(refs, cand, i):
    return revisar._POP[np.bitwise_xor(refs[cand], refs[i]).view(np.uint8).reshape(-1, 8)].sum(axis=1)


def _buscar():
    e = estado
    with revisar._cli() as c:
        e.update(fase="Leyendo las fotos y videos de Immich", hechos=0, total=0)
        todos = [a for a in revisar._assets(c, {}) if not a.get("isTrashed") and a.get("type") in ("IMAGE", "VIDEO")]
        guardadas = {r["asset"]: r["h"] for r in db.q("SELECT asset, h FROM rep_huellas")}
        centros = {r["asset"]: r["h"] for r in db.q("SELECT asset, h FROM rep_centro")}
        e.update(fase="Calculando la huella de cada foto y video", hechos=0, total=len(todos))
        por_id, fotos, videos = {}, [], []   # fotos/videos: (id, huella, huella_centro)
        for a in todos:
            e["hechos"] += 1
            h, hc = guardadas.get(a["id"]), centros.get(a["id"])
            es_foto = a["type"] == "IMAGE"
            if h is None or (es_foto and hc is None):
                try:
                    im = revisar.ImageOps.exif_transpose(revisar._thumb(c, a["id"]))
                    im.thumbnail((256, 256))
                    if h is None:
                        h = revisar._dhash(im)
                        db.q("INSERT OR REPLACE INTO rep_huellas(asset, h) VALUES(?,?)", (a["id"], _con_signo(h)))
                    if es_foto and hc is None:
                        hc = _huella_centro(im)
                        db.q("INSERT OR REPLACE INTO rep_centro(asset, h) VALUES(?,?)", (a["id"], _con_signo(hc)))
                except Exception:  # noqa: BLE001
                    continue
            por_id[a["id"]] = a
            (fotos if es_foto else videos).append((a["id"], h & 0xFFFFFFFFFFFFFFFF, (hc or 0) & 0xFFFFFFFFFFFFFFFF))

    def lisa(h):
        b = bin(int(h)).count("1")
        return b <= 6 or b >= 58

    nuevos = []   # (tipo, [ids])
    # 1) fotos iguales (misma imagen completa)
    e.update(fase="Buscando fotos iguales", hechos=0, total=len(fotos))
    ids = [f[0] for f in fotos]
    refs = np.array([f[1] for f in fotos], dtype=np.uint64)
    ok = np.array([not lisa(f[1]) for f in fotos], dtype=bool)

    def iguales(i, cand):
        e["hechos"] += 1
        if not ok[i]:
            return cand[:0]
        cand = cand[ok[cand]]
        return cand[_dist_vec(refs, cand, i) <= IGUAL]
    juntas = set()
    for g in _lider(len(ids), iguales):
        nuevos.append(("foto", [ids[k] for k in g]))
        juntas.update(ids[k] for k in g)

    # 2) misma foto con distinto formato (recortada, cuadrada, con franjas): huella del centro + proporción distinta
    e.update(fase="Buscando la misma foto con distinto formato", hechos=0, total=len(fotos))
    crefs = np.array([f[2] for f in fotos], dtype=np.uint64)
    cok = np.array([not lisa(f[2]) for f in fotos], dtype=bool)

    def prop(aid):
        ex = por_id[aid].get("exifInfo") or {}
        w, h = ex.get("exifImageWidth") or 0, ex.get("exifImageHeight") or 0
        if ex.get("orientation") in ("5", "6", "7", "8", 5, 6, 7, 8):
            w, h = h, w
        return (w / h) if w and h else 0.0
    props = np.array([prop(i) for i in ids])

    def formato(i, cand):
        e["hechos"] += 1
        if not cok[i] or not props[i]:
            return cand[:0]
        cand = cand[cok[cand] & (props[cand] > 0)]
        dif = np.abs(props[cand] - props[i]) / np.maximum(props[cand], props[i])
        return cand[(_dist_vec(crefs, cand, i) <= 6) & (dif > 0.08)]
    for g in _lider(len(ids), formato):
        nuevos.append(("formato", [ids[k] for k in g]))

    # 3) videos iguales: misma duración (±1 s) y misma portada
    vids = [v[0] for v in videos]
    vrefs = np.array([v[1] for v in videos], dtype=np.uint64)
    guardadas_dur = {r["asset"]: r["s"] for r in db.q("SELECT asset, s FROM rep_duracion")}
    faltan = [v for v in vids if _dur(por_id[v]) <= 0 and v not in guardadas_dur]
    if faltan:   # la lista de Immich no trajo la duración: se pide la ficha de cada video (solo la primera vez)
        e.update(fase="Leyendo la duración de los videos", hechos=0, total=len(faltan))
        with revisar._cli() as c:
            for v in faltan:
                e["hechos"] += 1
                try:
                    d = _dur(c.get(f"{girar.IMMICH}/assets/{v}").json())
                except Exception:  # noqa: BLE001
                    d = 0.0
                db.q("INSERT OR REPLACE INTO rep_duracion(asset, s) VALUES(?,?)", (v, d))
                guardadas_dur[v] = d
    durs = np.array([_dur(por_id[v]) or guardadas_dur.get(v, 0.0) for v in vids])
    for v, d in zip(vids, durs):   # para mostrar «0:42» en la tarjeta
        if d > 0 and _dur(por_id[v]) <= 0:
            por_id[v]["duration"] = f"0:{int(d) // 60:02d}:{d % 60:06.3f}"
    e.update(fase="Buscando videos iguales", hechos=0, total=len(videos))
    pesos = np.array([((por_id[v].get("exifInfo") or {}).get("fileSizeInByte") or 0) for v in vids], dtype=float)
    vlisa = np.array([lisa(v[1]) for v in videos], dtype=bool)

    nombres = np.array([(por_id[v].get("originalFileName") or "").lower() for v in vids])

    def vid_iguales(i, cand):
        e["hechos"] += 1
        if durs[i] <= 0:   # sin duración: misma portada y (mismo peso ±2 % o mismo nombre)
            cand = cand[(durs[cand] <= 0) & ~vlisa[cand]]
            if vlisa[i] or not len(cand):
                return cand[:0]
            mismo = (np.abs(pesos[cand] - pesos[i]) <= 0.02 * max(pesos[i], 1)) | (nombres[cand] == nombres[i])
            cand = cand[mismo]
            return cand[_dist_vec(vrefs, cand, i) <= IGUAL] if len(cand) else cand
        cand = cand[np.abs(durs[cand] - durs[i]) <= 1.0]
        if not len(cand):
            return cand
        cerca = _dist_vec(vrefs, cand, i) <= IGUAL
        if vlisa[i]:   # portada negra o lisa: solo si es la misma duración y casi el mismo peso
            cerca &= (np.abs(durs[cand] - durs[i]) <= 0.1) & (np.abs(pesos[cand] - pesos[i]) <= 0.01 * max(pesos[i], 1))
        else:
            cerca &= ~vlisa[cand]
        return cand[cerca]
    for g in _lider(len(vids), vid_iguales):
        nuevos.append(("video", [vids[k] for k in g]))
    e["videos"] = len(vids); e["videos_con_duracion"] = int((durs > 0).sum())

    # lo ya revisado no vuelve: se salta un grupo si sus fotos ya estaban todas en uno resuelto o «distintas»
    vistos = [{f["id"] for f in json.loads(r["fotos"])} for r in db.q("SELECT fotos FROM rep_grupos WHERE estado != 'pendiente'")]
    db.q("DELETE FROM rep_grupos WHERE estado='pendiente'")
    n = 0
    for tipo, miembros in nuevos:
        if len(miembros) < 2:
            continue
        s_ = set(miembros)
        if any(s_ <= v for v in vistos):
            continue
        if tipo == "formato":   # la sugerida es la más completa: más área de foto real (sin contar franjas)
            orden = sorted(miembros, key=lambda m: (_area_util(m, por_id[m]), _puntaje(por_id[m])), reverse=True)
        else:
            orden = sorted(miembros, key=lambda m: _puntaje(por_id[m]), reverse=True)
        fichas = [_ficha(por_id[m], k == 0) for k, m in enumerate(orden)]
        gid = hashlib.sha1((tipo + ":" + ",".join(sorted(miembros))).encode()).hexdigest()[:20]
        db.q("INSERT OR IGNORE INTO rep_grupos(id, fotos, estado, tipo, t) VALUES(?,?, 'pendiente', ?, ?)",
             (gid, json.dumps(fichas), tipo, time.time()))
        n += 1
    e["grupos"] = n


def _correr():
    estado.update(corriendo=True, error="", fin=0)
    try:
        _buscar()
        estado["fase"] = "Listo"
    except Exception as ex:  # noqa: BLE001
        estado.update(error=f"{type(ex).__name__}: {ex}", fase="Se detuvo por un error")
    finally:
        estado.update(corriendo=False, fin=time.time())


def lanzar():
    if estado["corriendo"]:
        return False
    threading.Thread(target=_correr, daemon=True).start()
    return True


def lista():
    out = []
    for r in db.q("SELECT * FROM rep_grupos ORDER BY t, id"):
        out.append({"id": r["id"], "fotos": json.loads(r["fotos"]), "estado": r["estado"], "elegida": r["elegida"],
                    "eliminadas": json.loads(r["eliminadas"] or "[]"), "tipo": r["tipo"] or "foto"})
    return out


async def resolver(gid, quedan, uid, todas=False):
    """Deja las fotos de «quedan» y manda las demás del grupo a la papelera (todas=True: el grupo completo)."""
    r = db.q("SELECT * FROM rep_grupos WHERE id=?", (gid,), uno=True)
    if not r or r["estado"] != "pendiente":
        raise RuntimeError("Ese grupo ya se revisó")
    fotos = [f["id"] for f in json.loads(r["fotos"])]
    if todas:
        quedan = []
    elif not quedan or not set(quedan) <= set(fotos):
        raise RuntimeError("Elige al menos una foto que quede")
    eliminadas, errores = [], []
    for f in fotos:
        if f in quedan:
            continue
        try:
            await girar.eliminar(f, uid)
            eliminadas.append(f)
        except Exception as ex:  # noqa: BLE001
            errores.append(str(ex))
    db.q("UPDATE rep_grupos SET estado='resuelto', elegida=?, eliminadas=?, t=? WHERE id=?",
         (",".join(quedan), json.dumps(eliminadas), time.time(), gid))
    if len(quedan) == 1:
        try:
            await heredar_fecha(json.loads(r["fotos"]), quedan[0])
        except Exception as ex:  # noqa: BLE001
            errores.append(f"fecha: {ex}")
    return {"eliminadas": len(eliminadas), "errores": errores[:5]}


def distintas(gid):
    db.q("UPDATE rep_grupos SET estado='distintas', t=? WHERE id=? AND estado='pendiente'", (time.time(), gid))


async def deshacer(gid):
    r = db.q("SELECT * FROM rep_grupos WHERE id=?", (gid,), uno=True)
    if not r:
        return
    errores = []
    for f in json.loads(r["eliminadas"] or "[]"):
        try:
            await girar.deshacer(f)
        except Exception as ex:  # noqa: BLE001
            errores.append(str(ex))
    db.q("UPDATE rep_grupos SET estado='pendiente', elegida=NULL, eliminadas=NULL WHERE id=?", (gid,))
    if errores:
        raise RuntimeError(errores[0])


# ───────── Limpiar idénticas automáticamente ─────────
# Tres pruebas: huella normal (64 bits) casi igual, huella 4× más detallada (256 bits) casi igual y ninguna zona
# de la miniatura (8×8 bloques) cambiada.
# Una ráfaga (alguien se movió un poco) no pasa la segunda. Solo grupos donde TODAS son copias de la original.
GRUESA_MAX = 2     # de 64 bits
FINA_MAX = 10      # de 256 bits
ZONA_MAX = 6.0     # cambio máximo en cualquier zona de la miniatura (0-255)
auto = {"corriendo": False, "fase": "", "hechos": 0, "total": 0, "plan": [], "aplicando": False, "aplicados": 0, "errores": [], "fin": 0}


def _fina(c, aid):
    """Huella detallada (16×16 = 256 bits) y miniatura gris de 64×64, guardadas para no volver a bajarlas."""
    r = db.q("SELECT h, g FROM rep_finas WHERE asset=?", (aid,), uno=True)
    if r and r["g"]:
        return np.frombuffer(bytes.fromhex(r["h"]), dtype=np.uint8), np.frombuffer(bytes.fromhex(r["g"]), dtype=np.uint8)
    im = revisar.ImageOps.exif_transpose(revisar._thumb(c, aid)).convert("L")
    a = np.asarray(im.resize((17, 16), revisar.Image.LANCZOS), dtype=np.int16)
    bits = np.packbits((a[:, 1:] > a[:, :-1]).flatten())
    g = np.asarray(im.resize((64, 64), revisar.Image.BILINEAR), dtype=np.uint8)
    db.q("INSERT OR REPLACE INTO rep_finas(asset, h, g) VALUES(?,?,?)", (aid, bits.tobytes().hex(), g.tobytes().hex()))
    return bits, g.flatten()


def _zonas(g1, g2):
    """La zona (de 8×8) que más cambia entre las dos miniaturas, con el brillo general emparejado."""
    a = g1.astype(np.float32).reshape(64, 64); b = g2.astype(np.float32).reshape(64, 64)
    d = np.abs((a - a.mean()) - (b - b.mean())).reshape(8, 8, 8, 8).mean(axis=(1, 3))
    return float(d.max())


def _dist(a, b):
    return int(revisar._POP[np.bitwise_xor(a, b)].sum())


def _proporcion(f):
    if not f.get("ancho") or not f.get("alto"):
        return None
    r = f["ancho"] / f["alto"]
    return r if r >= 1 else 1 / r


def auto_analizar(modo="iguales"):
    if auto["corriendo"] or auto["aplicando"]:
        return
    auto.update(corriendo=True, fase="Revisando grupos", hechos=0, total=0, plan=[], aplicados=0, errores=[], fin=0, modo=modo)
    threading.Thread(target=_auto_recortes if modo == "recortes" else _auto_analizar, daemon=True).start()


# ───────── Recortes: la versión angosta/ancha que es un recorte exacto de la más completa ─────────
def _sin_bordes(im):
    """Quita solo franjas de verdad: negras o blancas y parejas (no el cielo ni una pared clara)."""
    g = im.convert("L")
    esquina = g.getpixel((0, 0))
    if 30 < esquina < 225:
        return g
    caja = ImageChops.difference(g, Image.new("L", g.size, esquina)).point(lambda v: 255 if v > 24 else 0).getbbox()
    if not caja or (caja[2] - caja[0]) < g.size[0] * 0.3 or (caja[3] - caja[1]) < g.size[1] * 0.3:
        return g
    a = np.asarray(g, dtype=np.int16)
    w, h = g.size
    franjas = [a[:caja[1], :], a[caja[3]:, :], a[:, :caja[0]], a[:, caja[2]:]]
    if any(f.size and (f.max() - f.min()) > 40 for f in franjas):
        return g
    return g.crop(caja)


def _parecidas(a, b):
    """Misma imagen: huella detallada casi igual y ninguna zona distinta (a y b ya del mismo formato)."""
    def fina(g):
        x = np.asarray(g.resize((17, 16), Image.LANCZOS), dtype=np.int16)
        return np.packbits((x[:, 1:] > x[:, :-1]).flatten())
    def gris(g):
        return np.asarray(g.resize((64, 64), Image.BILINEAR), dtype=np.uint8).flatten()
    return _dist(fina(a), fina(b)) <= 14 and _zonas(gris(a), gris(b)) <= 9.0


def _es_recorte(grande, chica):
    """¿«chica» es un recorte de «grande»? Se recorta «grande» al formato de «chica» (en 5 posiciones) y se comparan."""
    G, C = _sin_bordes(grande), _sin_bordes(chica)
    wg, hg = G.size; wc, hc = C.size
    if min(wg, hg, wc, hc) < 16:
        return False
    ar = wc / hc
    cajas = []
    if ar > wg / hg:   # la chica es más ancha: a la grande le sobra alto (se prueba cada posición, de a 1 píxel)
        alto = int(round(wg / ar))
        cajas = [(0, y, wg, y + alto) for y in range(0, max(hg - alto, 0) + 1)]
    else:              # la chica es más angosta: a la grande le sobra ancho
        ancho = int(round(hg * ar))
        cajas = [(x, 0, x + ancho, hg) for x in range(0, max(wg - ancho, 0) + 1)]
    return any(_parecidas(G.crop(cj), C) for cj in cajas)


def _auto_recortes():
    try:
        grupos = db.q("SELECT id, fotos FROM rep_grupos WHERE estado='pendiente' AND tipo='formato'")
        auto["total"] = len(grupos)
        plan = []
        with revisar._cli() as c:
            for g in grupos:
                auto["hechos"] += 1
                fotos = json.loads(g["fotos"])
                try:
                    grande = revisar.ImageOps.exif_transpose(revisar._thumb(c, fotos[0]["id"]))
                    if all(_es_recorte(grande, revisar.ImageOps.exif_transpose(revisar._thumb(c, f["id"]))) for f in fotos[1:]):
                        plan.append({"id": g["id"], "queda": fotos[0], "copias": fotos[1:]})
                except Exception:  # noqa: BLE001
                    continue
        auto["plan"] = plan
        auto["fase"] = "Listo para confirmar"
    except Exception as ex:  # noqa: BLE001
        auto["errores"].append(str(ex)); auto["fase"] = "Error"
    finally:
        auto["corriendo"] = False; auto["fin"] = time.time()


def _auto_analizar():
    try:
        db.ejecutar("CREATE TABLE IF NOT EXISTS rep_finas (asset TEXT PRIMARY KEY, h TEXT, g TEXT)")
        try:
            db.ejecutar("ALTER TABLE rep_finas ADD COLUMN g TEXT")
        except Exception:  # noqa: BLE001
            pass
        gruesas = {r["asset"]: r["h"] & 0xFFFFFFFFFFFFFFFF for r in db.q("SELECT asset, h FROM rep_huellas")}
        grupos = db.q("SELECT id, fotos FROM rep_grupos WHERE estado='pendiente' AND COALESCE(tipo,'foto') != 'formato'")
        auto["total"] = len(grupos)
        plan = []
        with revisar._cli() as c:
            for g in grupos:
                auto["hechos"] += 1
                fotos = json.loads(g["fotos"])
                orig = fotos[0]
                if orig["id"] not in gruesas:
                    continue
                try:
                    fo, go = _fina(c, orig["id"])
                    po = _proporcion(orig)
                    todas = True
                    for f in fotos[1:]:
                        pf = _proporcion(f)
                        if orig.get("dur") and f.get("dur") != orig.get("dur"):
                            todas = False
                            break
                        if (f["id"] not in gruesas or bin(gruesas[f["id"]] ^ gruesas[orig["id"]]).count("1") > GRUESA_MAX
                                or (po and pf and abs(po - pf) > 0.02 * po)):
                            todas = False
                            break
                        ff, gf = _fina(c, f["id"])
                        if _dist(fo, ff) > FINA_MAX or _zonas(go, gf) > ZONA_MAX:
                            todas = False
                            break
                except Exception:  # noqa: BLE001
                    continue
                if todas:
                    plan.append({"id": g["id"], "queda": orig, "copias": fotos[1:]})
        auto["plan"] = plan
        auto["fase"] = "Listo para confirmar"
    except Exception as ex:  # noqa: BLE001
        auto["errores"].append(str(ex)); auto["fase"] = "Error"
    finally:
        auto["corriendo"] = False; auto["fin"] = time.time()


def auto_aplicar(uid):
    if auto["corriendo"] or auto["aplicando"] or not auto["plan"]:
        return
    auto.update(aplicando=True, fase="Mandando las copias a la papelera", aplicados=0)
    threading.Thread(target=_auto_aplicar, args=(uid,), daemon=True).start()


def _auto_aplicar(uid):
    import asyncio

    async def correr():
        for p in list(auto["plan"]):
            try:
                await resolver(p["id"], [p["queda"]["id"]], uid)
            except Exception as ex:  # noqa: BLE001
                auto["errores"].append(str(ex))
            auto["aplicados"] += 1
    try:
        asyncio.run(correr())
        auto["fase"] = "Listo"; auto["plan"] = []
    finally:
        auto["aplicando"] = False; auto["fin"] = time.time()


def auto_estado():
    p = auto["plan"]
    return {k: v for k, v in auto.items() if k != "plan"} | {
        "grupos": len(p), "copias": sum(len(x["copias"]) for x in p), "muestra": p[:40], "errores": auto["errores"][:5]}


# ───────── Fechas: la que queda hereda la fecha más antigua del grupo ─────────
_RE_NOMBRE = re.compile(r"(?<!\d)((?:19|20)\d{2})(0[1-9]|1[0-2])(0[1-9]|[12]\d|3[01])(?:[_\-]?([01]\d|2[0-3])([0-5]\d)([0-5]\d))?(?!\d)")
fechas = {"corriendo": False, "hechos": 0, "total": 0, "corregidas": 0, "errores": [], "fin": 0}


def _fecha_de(txt):
    from datetime import datetime
    try:
        f = datetime.fromisoformat(str(txt)[:19].replace(" ", "T")) if txt else None
    except ValueError:
        return None
    return f if f and 1995 <= f.year <= datetime.now().year else None


def _fecha_nombre(nombre):
    from datetime import datetime
    m = _RE_NOMBRE.search(nombre or "")
    if not m:
        return None
    y, mo, d, hh, mi, ss = m.groups()
    try:
        f = datetime(int(y), int(mo), int(d), int(hh or 12), int(mi or 0), int(ss or 0))
    except ValueError:
        return None
    return f if 1995 <= f.year <= datetime.now().year else None


def mejor_fecha(fotos):
    """La fecha más antigua y creíble del grupo: de los nombres (IMG-20200223-WA…, 20191014_…) y de las fechas de cada copia."""
    cands = [x for f in fotos for x in (_fecha_nombre(f.get("nombre")), _fecha_de(f.get("fecha")))]
    cands = [c for c in cands if c]
    return min(cands) if cands else None


async def heredar_fecha(fotos, queda):
    """Si la que queda tiene una fecha más nueva que la mejor del grupo (más de un día), le pone esa fecha en Immich."""
    f_queda = next((f for f in fotos if f["id"] == queda), None)
    mejor = mejor_fecha(fotos)
    actual = _fecha_de(f_queda.get("fecha")) if f_queda else None
    if not mejor or (actual and (actual - mejor).total_seconds() < 86400):
        return False
    if db.q("SELECT 1 FROM rep_fechas WHERE asset=?", (queda,), uno=True):
        return False
    async with girar._cli() as c:
        r = await c.put(f"{girar.IMMICH}/assets/{queda}", json={"dateTimeOriginal": mejor.strftime("%Y-%m-%dT%H:%M:%S.000-03:00")})
        if r.status_code >= 300:
            raise RuntimeError(f"Immich {r.status_code}: {r.text[:150]}")
    db.q("INSERT OR REPLACE INTO rep_fechas(asset, antes, despues, t) VALUES(?,?,?,?)",
         (queda, f_queda.get("fecha") if f_queda else "", mejor.isoformat(), time.time()))
    return True


def corregir_fechas():
    if fechas["corriendo"]:
        return
    fechas.update(corriendo=True, hechos=0, total=0, corregidas=0, errores=[], fin=0)
    threading.Thread(target=_corregir_fechas, daemon=True).start()


def _corregir_fechas():
    import asyncio

    async def correr():
        grupos = db.q("SELECT fotos, elegida FROM rep_grupos WHERE estado='resuelto'")
        fechas["total"] = len(grupos)
        for g in grupos:
            fechas["hechos"] += 1
            quedan = [x for x in (g["elegida"] or "").split(",") if x]
            if len(quedan) != 1:
                continue
            try:
                if await heredar_fecha(json.loads(g["fotos"]), quedan[0]):
                    fechas["corregidas"] += 1
            except Exception as ex:  # noqa: BLE001
                fechas["errores"].append(str(ex))
    try:
        asyncio.run(correr())
    finally:
        fechas["corriendo"] = False; fechas["fin"] = time.time()
