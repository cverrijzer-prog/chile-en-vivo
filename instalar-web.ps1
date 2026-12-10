# Sr. Plex Fotos (web) - la versión para iPhone y computador.
# Instala (o actualiza) un pequeño servidor nginx junto a Immich en el PC de Plex, en el puerto 2284.
# Se abre en Safari con http://<IP del PC de Plex>:2284  (fuera de casa, con la IP de Tailscale).
# Ejecutar en PowerShell como administrador. Volver a ejecutarlo actualiza la página.

$carpeta = 'C:\immich-app\web'
$base = 'https://raw.githubusercontent.com/cverrijzer-prog/chile-en-vivo/refs/heads/fotos/web'
function Paso($t) { Write-Host "`n== $t" -ForegroundColor Cyan }

Paso 'Revisando que Immich esté funcionando'
$red = (docker inspect immich_server -f '{{range $k, $v := .NetworkSettings.Networks}}{{$k}} {{end}}' 2>$null)
if (-not $red) { Write-Host 'No encuentro el contenedor immich_server. ¿Está abierto Docker Desktop?' -ForegroundColor Red; return }
$red = ($red.Trim() -split ' ')[0]
Write-Host "Red de Immich: $red"

Paso "Descargando la página en $carpeta"
New-Item -ItemType Directory -Force "$carpeta\sitio" | Out-Null
$v = Get-Date -Format yyyyMMddHHmmss
Invoke-WebRequest "$base/index.html?v=$v" -OutFile "$carpeta\sitio\index.html" -UseBasicParsing
Invoke-WebRequest "$base/icono.png?v=$v" -OutFile "$carpeta\sitio\icono.png" -UseBasicParsing
Invoke-WebRequest "$base/nginx.conf?v=$v" -OutFile "$carpeta\nginx.conf" -UseBasicParsing

Paso 'Iniciando el servidor web (puerto 2284)'
docker rm -f srplex_fotos_web 2>$null | Out-Null
docker run -d --name srplex_fotos_web --restart always --network $red -p 2284:80 `
  -v "${carpeta}\sitio:/usr/share/nginx/html:ro" `
  -v "${carpeta}\nginx.conf:/etc/nginx/conf.d/default.conf:ro" nginx:alpine | Out-Null
Start-Sleep 3
$estado = docker inspect -f '{{.State.Status}}' srplex_fotos_web 2>$null
if ($estado -ne 'running') { Write-Host "No partió ($estado):" -ForegroundColor Red; docker logs --tail 20 srplex_fotos_web; return }

Paso 'Abriendo el puerto 2284 en el firewall de Windows'
try {
  if (-not (Get-NetFirewallRule -DisplayName 'Sr. Plex Fotos web' -ErrorAction SilentlyContinue)) {
    New-NetFirewallRule -DisplayName 'Sr. Plex Fotos web' -Direction Inbound -Protocol TCP -LocalPort 2284 -Action Allow | Out-Null
  }
  Write-Host 'Listo.'
} catch { Write-Host 'No pude (¿PowerShell como administrador?). Si desde el iPhone no abre, ejecútalo de nuevo como administrador.' -ForegroundColor Yellow }

try { $r = Invoke-WebRequest 'http://localhost:2284/api/server/ping' -UseBasicParsing -TimeoutSec 10; $ok = $r.Content -match 'pong' } catch { $ok = $false }
Paso ($(if ($ok) { 'Todo bien: la página ya conversa con Immich' } else { 'La página quedó, pero todavía no responde Immich (si recién partió, espera un minuto)' }))

$ips = Get-NetIPAddress -AddressFamily IPv4 | Where-Object { $_.IPAddress -like '192.168.*' -or $_.IPAddress -like '100.*' } | Select-Object -ExpandProperty IPAddress
Write-Host "`nAbre en Safari (iPhone) o en el navegador:" -ForegroundColor Green
foreach ($ip in $ips) {
  $donde = if ($ip -like '100.*') { 'fuera de casa, con Tailscale' } else { 'en la casa' }
  Write-Host "   http://${ip}:2284    ($donde)"
}
Write-Host "En este PC: http://localhost:2284"
