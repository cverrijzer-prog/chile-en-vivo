"""Sr. Plex Fotos · Quitar el «Live» de las fotos.

Una foto Live es la foto + un video corto (.MOV/.MP4) que Immich esconde. Aquí se saca solo el video:
  · el archivo del video se MUEVE de J:\\ a J:\\_Duplicados\\_Live\\<misma ruta> (no se borra, se puede devolver);
  · su ficha escondida se quita de Immich, así la foto queda como foto normal.
La foto no se toca. «Devolver» vuelve a poner los videos en su carpeta y pide a Immich que escanee
(Immich los vuelve a unir con su foto solo).
Los videos que no están en J:\\ (subidos desde el celular a Immich) no se tocan: solo se cuentan.
"""
import os
import shutil
import threading
import time

import db
import girar
import revisar

LIVE = os.path.join(revisar.DUPLICADOS, "_Live")

estado = {"corriendo": False, "aplicando": False, "fase": "", "hechos": 0, "total": 0, "fotos": 0, "bytes": 0,
          "fuera_de_j": 0, "movidos": 0, "devueltos": 0, "errores": [], "fin": 0, "muestra": []}
_plan = []


def iniciar():
    db.ejecutar("""CREATE TABLE IF NOT EXISTS live_quitados (video TEXT PRIMARY KEY, foto TEXT, ruta TEXT,
                   destino TEXT, bytes INTEGER, t REAL, devuelto INTEGER DEFAULT 0)""")


def _escondidos(c):
    """Las fichas escondidas (los videos de las Live). Según la versión de Immich se piden de una u otra forma."""
    for extra in ({"visibility": "hidden"}, {"isVisible": False}):
        try:
            return {a["id"]: a for a in revisar._assets(c, extra)}
        except Exception:  # noqa: BLE001
            continue
    return {}


def analizar():
    if estado["corriendo"] or estado["aplicando"]:
        return
    estado.update(corriendo=True, fase="Buscando fotos Live", hechos=0, total=0, fotos=0, bytes=0, fuera_de_j=0,
                  movidos=0, devueltos=0, errores=[], fin=0, muestra=[])
    threading.Thread(target=_analizar, daemon=True).start()


def _analizar():
    global _plan
    try:
        plan = []
        with revisar._cli() as c:
            fotos = [a for a in revisar._assets(c, {}) if a.get("livePhotoVideoId")]
            estado["total"] = len(fotos)
            ocultos = _escondidos(c)
            for f in fotos:
                estado["hechos"] += 1
                vid = f["livePhotoVideoId"]
                v = ocultos.get(vid)
                if v is None:
                    try:
                        r = c.get(f"{girar.IMMICH}/assets/{vid}")
                        v = r.json() if r.status_code == 200 else None
                    except Exception:  # noqa: BLE001
                        v = None
                if not v:
                    continue
                local = revisar._local(v.get("originalPath"))
                if not local or not os.path.isfile(local):
                    estado["fuera_de_j"] += 1
                    continue
                tam = os.path.getsize(local)
                rel = os.path.relpath(local, revisar.FOTOS)
                plan.append({"foto": f["id"], "video": vid, "ruta": local, "destino": os.path.join(LIVE, rel),
                             "bytes": tam, "nombre": f.get("originalFileName") or ""})
                estado["fotos"] = len(plan)
                estado["bytes"] += tam
        _plan = plan
        estado["muestra"] = [{"foto": p["foto"], "nombre": p["nombre"]} for p in plan[:24]]
        estado["fase"] = "Listo para confirmar"
    except Exception as ex:  # noqa: BLE001
        estado["errores"].append(str(ex)); estado["fase"] = "Error"
    finally:
        estado["corriendo"] = False; estado["fin"] = time.time()


def aplicar():
    if estado["corriendo"] or estado["aplicando"] or not _plan:
        return
    estado.update(aplicando=True, fase="Quitando el Live", movidos=0, errores=[])
    threading.Thread(target=_aplicar, daemon=True).start()


def _aplicar():
    global _plan
    try:
        listos = []
        for p in list(_plan):
            try:
                if not os.path.isfile(p["ruta"]):
                    continue
                destino = revisar._libre(p["destino"])
                os.makedirs(os.path.dirname(destino), exist_ok=True)
                shutil.move(p["ruta"], destino)
                db.ejecutar("""INSERT INTO live_quitados(video, foto, ruta, destino, bytes, t, devuelto)
                               VALUES(?,?,?,?,?,?,0) ON CONFLICT(video) DO UPDATE SET ruta=excluded.ruta,
                               destino=excluded.destino, bytes=excluded.bytes, t=excluded.t, devuelto=0""",
                            (p["video"], p["foto"], p["ruta"], destino, p["bytes"], time.time()))
                listos.append(p["video"])
                estado["movidos"] += 1
            except Exception as ex:  # noqa: BLE001
                if len(estado["errores"]) < 20:
                    estado["errores"].append(f"{p['nombre']}: {ex}")
        estado["fase"] = "Quitando los videos de Immich"
        with revisar._cli() as c:
            for i in range(0, len(listos), 500):
                r = c.request("DELETE", f"{girar.IMMICH}/assets", json={"ids": listos[i:i + 500], "force": True})
                if r.status_code >= 300:
                    estado["errores"].append(f"Immich {r.status_code}: {r.text[:200]}")
        _plan = []
        estado["fase"] = "Listo"
    except Exception as ex:  # noqa: BLE001
        estado["errores"].append(str(ex)); estado["fase"] = "Error"
    finally:
        estado["aplicando"] = False; estado["fin"] = time.time()


def devolver():
    """Vuelve a poner todos los videos quitados en su carpeta y pide a Immich que escanee."""
    filas = db.q("SELECT video, ruta, destino FROM live_quitados WHERE devuelto=0")
    n, errores = 0, []
    for f in filas:
        try:
            if os.path.isfile(f["destino"]):
                os.makedirs(os.path.dirname(f["ruta"]), exist_ok=True)
                shutil.move(f["destino"], revisar._libre(f["ruta"]))
                n += 1
            db.ejecutar("UPDATE live_quitados SET devuelto=1 WHERE video=?", (f["video"],))
        except Exception as ex:  # noqa: BLE001
            errores.append(str(ex))
    if n:
        try:
            with revisar._cli() as c:
                for lib in c.get(f"{girar.IMMICH}/libraries").json():
                    c.post(f"{girar.IMMICH}/libraries/{lib['id']}/scan")
        except Exception as ex:  # noqa: BLE001
            errores.append(f"Escaneo: {ex}")
    return {"devueltos": n, "errores": errores[:5]}


def ver():
    q = db.q("SELECT COUNT(*) n, COALESCE(SUM(bytes),0) b FROM live_quitados WHERE devuelto=0", uno=True)
    return {k: v for k, v in estado.items()} | {"errores": estado["errores"][:5], "quitados": q["n"], "quitados_bytes": q["b"]}
