# Sr. Plex Ofertas · servidor

El «cerebro» que corre en el PC de Plex: busca precios en **Mercado Libre**, **eBay** y **SoloTodo**, guarda el historial de lo que sigues, avisa al celular cuando un precio baja (app **ntfy**) y manda un resumen diario.

## Instalar en el PC de Plex

1. Descarga esta carpeta en `C:\srplex-ofertas` (o donde prefieras).
2. Copia `.env.ejemplo` como `.env` y complétalo. **El `.env` no se sube a GitHub ni se manda por chat.**
3. En esa carpeta, abre una terminal y ejecuta:

   ```
   docker compose up -d --build
   ```

4. Abre `http://localhost:8090` en el PC. Desde el iPhone o la Shield, usa la IP de Tailscale del PC: `http://100.x.y.z:8090`.

## Actualizar

```
docker compose up -d --build
```

Los datos (seguimientos e historial) quedan en la carpeta `datos/` y no se borran al actualizar.

## Avisos en el celular

1. Instala **ntfy** (gratis) en el iPhone.
2. Suscríbete al mismo tema que pusiste en `NTFY_TEMA`.
3. En la página → Ajustes → «Probar aviso».

## Para las apps (Shield)

- `GET /api/buscar?q=texto&fuentes=ml,ebay,solotodo`
- `GET/POST /api/seguimientos`, `PATCH/DELETE /api/seguimientos/{id}`
- `GET /api/seguimientos/{id}/historial`
- `GET /api/solotodo/{id}/tiendas`
- `GET /api/estado`

## Sr. Plex Music (`/music`)

Música desde el navegador del PC o del celular, con los mismos usuarios y PIN de Ofertas:

- **Radios** (directorio Radio Browser + las radios de Sr. Plex En Vivo)
- **Internet Archive** (solo conciertos con permiso, discos 78 rpm, sellos libres y dominio público)
- **Audius** (artistas independientes)
- **Spotify** con la cuenta Premium de cada usuario (Ajustes → Conectar Spotify). Requiere `SPOTIFY_CLIENT_ID` y `SPOTIFY_CLIENT_SECRET` en el `.env`.

Pestaña ⚙️ Ajustes (por equipo): calidad (automática, ahorro, normal, alta con FLAC), ecualizador de 10 bandas con perfiles, volumen con refuerzo, volumen parejo, fundido entre canciones, temporizador para dormir e idioma del micrófono.

«💾 Mi música»: los archivos de `I:\Musica` (Artista\Álbum\canciones; MP3, FLAC, M4A, OGG). Se revisa sola cada 30 minutos. Ahí mismo quedan las descargas de Internet Archive y Audius (`I:\Musica\Descargas`). Otra carpeta: `MUSICA_CARPETA=D:/Otra` en el `.env`.

📝 Letras: primero la guardada en tu archivo (o un `.lrc` al lado de la canción); si no hay, LRCLIB (lrclib.net, base abierta de la comunidad). Se guardan en el PC.

Las radios pasan por el PC (`/music/api/flujo`): así suenan también las http y se pueden ecualizar.

Todo lo de cada usuario queda en el PC (carpeta `datos/`): favoritos, listas (se pueden compartir), historial, «seguir escuchando» y caché de carátulas (`datos/musica`).

Desde fuera de la casa: `https://plex.tail203bf.ts.net/music`


## Sr. Plex Cámaras (`/camaras`)

Las cámaras del NVR de la casa en el navegador (PC de la oficina, celular, Hisense), con los mismos usuarios y PIN.
Solo por la red de la casa o Tailscale: `http://100.102.185.14:8090/camaras` (por el enlace de internet queda bloqueado).

En el `.env`: `NVR_IP`, `NVR_USUARIO`, `NVR_CLAVE`, `NVR_CAMARAS` y, si quieres, `NVR_NOMBRES` (separados por coma).
El video lo reenvía el contenedor `srplex-camaras` (go2rtc), sin convertirlo y sin abrir puertos.

## Sr. Plex Fotos · Girar fotos

Página para revisar las fotos «dudosas» del script de enderezar y girarlas en Immich con un clic:
`http://192.168.1.150:8090/fotos/girar` (solo desde la casa o Tailscale, y con un usuario administrador).

- Usa la edición propia de Immich: el archivo original no se toca y cada giro se puede deshacer.
- 🗑 Eliminar: la foto va a la papelera de Immich (30 días). Si es de J:\, el archivo se mueve a `J:\_Duplicados\_Eliminadas` (Immich y el respaldo ya excluyen `_Duplicados`). Deshacer la devuelve.
- Necesita en el `.env`: `IMMICH_API_KEY=` (clave de Immich; nunca la compartas).
- Lee `plan.json` de la carpeta `enderezar` del Escritorio. Si tu Escritorio está en otra ruta: `ENDEREZAR_CARPETA=...`.

## Sr. Plex Fotos · Que no se pierda ninguna

`http://192.168.1.150:8090/fotos/revisar` (casa o Tailscale, usuario administrador). Revisa con huella visual las fotos
de `J:\_Duplicados` (sin `_Eliminadas`) y de las carpetas sobrantes de Google (incluidos los .zip) contra todo lo que hay
hoy en Immich, y muestra solo las que no tienen pareja. «Devolver» mueve la de `_Duplicados` a su carpeta original y
la saca de la papelera; «Rescatar» copia la de Google a `J:\Biblioteca\Rescatadas Google`. No borra nada.

## Sr. Plex Fotos · Fotos repetidas

`http://192.168.1.150:8090/fotos/repetidas`: agrupa las fotos de Immich que son la misma imagen (huella visual, sin
importar nombre ni fecha), sugiere la original (no de WhatsApp, con fecha de cámara, más resolución) y manda las otras a
la papelera con un clic (se puede deshacer). Lo ya revisado no vuelve a aparecer.
