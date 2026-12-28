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
    return (not wa, not captura, bool(ex.get("dateTimeOriginal")), pix, ex.get("fileSizeInByte") or 0)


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
