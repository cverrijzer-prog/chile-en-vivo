"""Sr. Plex Fotos · Fotos repetidas: grupos de fotos visualmente iguales (aunque cambie el nombre, la fecha,
la calidad, el tamaño o estén giradas), con la «original» sugerida. Recuerda lo ya revisado.

Eliminar usa girar.eliminar (papelera de Immich; si es de J:\\ el archivo va a J:\\_Duplicados\\_Eliminadas)
y se puede deshacer con girar.deshacer.
"""
import hashlib
import json
import re
import threading
import time

import numpy as np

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
        """
    )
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
            "subida": not str(a.get("originalPath", "")).startswith("/mnt/fotos/"), "original": original}


def _buscar():
    e = estado
    with revisar._cli() as c:
        e.update(fase="Leyendo las fotos de Immich", hechos=0, total=0)
        fotos = [a for a in revisar._assets(c, {"type": "IMAGE"}) if not a.get("isTrashed")]
        guardadas = {r["asset"]: r["h"] for r in db.q("SELECT asset, h FROM rep_huellas")}
        e.update(fase="Calculando la huella de cada foto", hechos=0, total=len(fotos))
        ids, hs, por_id = [], [], {}
        for a in fotos:
            e["hechos"] += 1
            h = guardadas.get(a["id"])
            if h is None:
                try:
                    im = revisar.ImageOps.exif_transpose(revisar._thumb(c, a["id"]))
                    im.thumbnail((256, 256))
                    h = revisar._dhash(im)
                    # SQLite guarda enteros con signo: se guarda «corrido» y se recupera con & 0xFFFF…
                    db.q("INSERT OR REPLACE INTO rep_huellas(asset, h) VALUES(?,?)", (a["id"], h - (1 << 64) if h >= (1 << 63) else h))
                except Exception:  # noqa: BLE001
                    continue
            ids.append(a["id"])
            hs.append(h & 0xFFFFFFFFFFFFFFFF)
            por_id[a["id"]] = a
    refs = np.array(hs, dtype=np.uint64)

    # se compara la huella de la miniatura tal cual (las fotos giradas en Immich ya tienen la miniatura derecha)
    e.update(fase="Buscando fotos iguales", hechos=0, total=len(ids))
    # Sin encadenar: cada grupo tiene una foto central y solo entran las que se parecen DIRECTAMENTE a ella
    # (antes A~B~C~D… juntaba miles de fotos distintas). Las huellas casi lisas (fotos oscuras o de un color) se omiten.
    pop = np.array([bin(int(h)).count("1") for h in hs]) if hs else np.array([])
    libre = np.ones(len(ids), dtype=bool)
    libre[(pop <= 6) | (pop >= 58)] = False
    grupos = {}
    for i in range(len(ids)):
        e["hechos"] += 1
        if not libre[i]:
            continue
        cand = np.nonzero(libre)[0]
        cand = cand[cand > i]
        if len(cand):
            x = np.bitwise_xor(refs[cand], refs[i]).view(np.uint8).reshape(-1, 8)
            cerca = cand[revisar._POP[x].sum(axis=1) <= IGUAL]
        else:
            cerca = cand
        libre[i] = False
        if len(cerca):
            libre[cerca] = False
            grupos[i] = [ids[i]] + [ids[int(j)] for j in cerca]

    # lo ya revisado no vuelve: se salta un grupo si sus fotos ya estaban todas en uno resuelto o «distintas»
    vistos = []
    for r in db.q("SELECT fotos FROM rep_grupos WHERE estado != 'pendiente'"):
        vistos.append({f["id"] for f in json.loads(r["fotos"])})
    db.q("DELETE FROM rep_grupos WHERE estado='pendiente'")
    n = 0
    for miembros in grupos.values():
        if len(miembros) < 2:
            continue
        s = set(miembros)
        if any(s <= v for v in vistos):
            continue
        orden = sorted(miembros, key=lambda m: _puntaje(por_id[m]), reverse=True)
        fichas = [_ficha(por_id[m], k == 0) for k, m in enumerate(orden)]
        gid = hashlib.sha1(",".join(sorted(miembros)).encode()).hexdigest()[:20]
        db.q("INSERT OR IGNORE INTO rep_grupos(id, fotos, estado, t) VALUES(?,?, 'pendiente', ?)", (gid, json.dumps(fichas), time.time()))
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
                    "eliminadas": json.loads(r["eliminadas"] or "[]")})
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


def auto_analizar():
    if auto["corriendo"] or auto["aplicando"]:
        return
    auto.update(corriendo=True, fase="Revisando grupos", hechos=0, total=0, plan=[], aplicados=0, errores=[], fin=0)
    threading.Thread(target=_auto_analizar, daemon=True).start()


def _auto_analizar():
    try:
        db.ejecutar("CREATE TABLE IF NOT EXISTS rep_finas (asset TEXT PRIMARY KEY, h TEXT, g TEXT)")
        try:
            db.ejecutar("ALTER TABLE rep_finas ADD COLUMN g TEXT")
        except Exception:  # noqa: BLE001
            pass
        gruesas = {r["asset"]: r["h"] & 0xFFFFFFFFFFFFFFFF for r in db.q("SELECT asset, h FROM rep_huellas")}
        grupos = db.q("SELECT id, fotos FROM rep_grupos WHERE estado='pendiente'")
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
