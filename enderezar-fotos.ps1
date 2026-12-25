# Sr. Plex Fotos - endereza las fotos que quedaron de lado o de cabeza.
#
# Uso (PowerShell en el PC de Plex):
#   irm https://raw.githubusercontent.com/cverrijzer-prog/chile-en-vivo/refs/heads/fotos/enderezar-fotos.ps1 | iex
#
# 1. Revisa todas las fotos de Immich con la inteligencia que ya tiene Immich instalada (reconocimiento de
#    imagenes y de caras), probando cada foto en las 4 posiciones. Corre en un contenedor Docker temporal:
#    no instala nada en Windows. Si se corta, al volver a correrlo sigue donde quedo.
# 2. Abre un informe con miniaturas (como queda hoy -> como quedaria). SEGURAS = las caras lo confirman;
#    DUDOSAS = no se tocan.
# 3. Solo si escribes SI: a las SEGURAS de J:\ les corrige solo el dato de giro (sin recomprimir) y le pide
#    a Immich que las vuelva a leer. Las subidas desde el iPhone se listan para girarlas a mano en Immich.
#    Queda un archivo deshacer_*.json para volver atras.

$ErrorActionPreference = 'Stop'
$carpeta = Join-Path ([Environment]::GetFolderPath('Desktop')) 'enderezar'
New-Item -ItemType Directory -Force -Path $carpeta | Out-Null
Invoke-WebRequest -UseBasicParsing 'https://raw.githubusercontent.com/cverrijzer-prog/chile-en-vivo/refs/heads/fotos/enderezar.py' -OutFile (Join-Path $carpeta 'enderezar.py')

$red = (docker inspect immich_machine_learning --format '{{range $k, $v := .NetworkSettings.Networks}}{{$k}} {{end}}').Trim().Split(' ')[0]
if (-not $red) { Write-Host 'No encuentro el contenedor immich_machine_learning. Esta Immich funcionando?' -ForegroundColor Red; return }
$srv = docker inspect immich_server --format '{{.State.Status}}' 2>$null
if ($srv -ne 'running') { Write-Host 'Immich (immich_server) no esta corriendo.' -ForegroundColor Red; return }

Write-Host "Crea una clave en Immich: tu circulo de usuario > Ajustes de cuenta > Claves API > Nueva clave" -ForegroundColor Cyan
Write-Host "(No la compartas ni la muestres en capturas; borrala cuando termines.)" -ForegroundColor DarkGray
$clave = (Read-Host 'Pega aqui la clave API').Trim()
$env:IMMICH_API_KEY = $clave

$montaje = "${carpeta}:/salida"
Write-Host "Revisando las fotos (puede tardar 1 a 2 horas; si se corta, vuelve a correrlo y sigue donde quedo)..." -ForegroundColor Yellow
docker run --rm --network $red -e IMMICH_API_KEY -e PYTHONUNBUFFERED=1 -v $montaje python:3.12-slim `
    sh -c "pip install -q --root-user-action=ignore --disable-pip-version-check pillow requests && python /salida/enderezar.py plan"
if ($LASTEXITCODE -ne 0) { Write-Host 'La revision se corto. Vuelve a correr el comando y seguira donde quedo.' -ForegroundColor Red; return }

$informe = Join-Path $carpeta 'informe.html'
try { Start-Process $informe } catch { Write-Host "Abre a mano: $informe" }
Write-Host ""
Write-Host "Informe con las miniaturas (se abrio en el navegador): $informe"
$r = Read-Host 'Revisa el informe. Escribe SI para enderezar las SEGURAS de J:\ (cualquier otra cosa cancela)'
if ($r -ne 'SI') { Write-Host 'Cancelado. No se toco nada.'; Remove-Item Env:IMMICH_API_KEY; return }

docker run --rm --network $red -e IMMICH_API_KEY -e PYTHONUNBUFFERED=1 -v $montaje -v 'J:/:/fotos' python:3.12-slim `
    sh -c "apt-get update -qq >/dev/null && apt-get install -y -qq libimage-exiftool-perl >/dev/null && pip install -q --root-user-action=ignore --disable-pip-version-check pillow requests && python /salida/enderezar.py aplicar"
Remove-Item Env:IMMICH_API_KEY
Write-Host "Listo. Immich esta releyendo las fotos corregidas: en unos minutos se veran derechas." -ForegroundColor Cyan
Write-Host "Las del iPhone y las dudosas quedan en el informe con su enlace para girarlas a mano en Immich."
