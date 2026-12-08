# Sr. Plex Fotos - instalador de Immich para el PC de Plex (Windows 11)
# Uso (PowerShell):  irm https://raw.githubusercontent.com/cverrijzer-prog/chile-en-vivo/fotos/instalar-immich.ps1 | iex
# - Fotos: disco J:\ en SOLO LECTURA (Immich no puede borrar ni mover nada).
# - Base de datos y miniaturas: C:\immich-app (SSD).
# - Limita la memoria de Docker a 8 GB para no afectar a Plex.

$ErrorActionPreference = 'Stop'
$carpeta = 'C:\immich-app'
$disco   = 'J:\'

function Paso($t) { Write-Host ""; Write-Host "==> $t" -ForegroundColor Cyan }

# 1. Limite de memoria para Docker (WSL2)
$wsl = Join-Path $env:USERPROFILE '.wslconfig'
if (-not (Test-Path $wsl)) {
    Paso "Creando $wsl (Docker usara como maximo 8 GB de RAM y 6 hilos)"
    "[wsl2]`r`nmemory=8GB`r`nprocessors=6`r`n" | Set-Content -Path $wsl -Encoding ascii
    $nuevoWsl = $true
}

# 2. Docker instalado y funcionando?
$docker = Get-Command docker -ErrorAction SilentlyContinue
if (-not $docker) {
    Paso "Docker Desktop no esta instalado."
    Write-Host "Instalalo con este comando y luego REINICIA el PC:" -ForegroundColor Yellow
    Write-Host "   winget install -e --id Docker.DockerDesktop" -ForegroundColor White
    Write-Host "Despues abre Docker Desktop una vez (acepta las condiciones, puedes omitir el inicio de sesion)"
    Write-Host "y vuelve a ejecutar este mismo comando."
    return
}
if ($nuevoWsl) {
    Paso "Se cambio el limite de memoria: reinicia el PC (o ejecuta 'wsl --shutdown' y vuelve a abrir Docker Desktop) y ejecuta este comando otra vez."
    return
}
try { docker info *> $null; if ($LASTEXITCODE -ne 0) { throw 'x' } }
catch {
    Paso "Docker Desktop esta instalado pero no esta corriendo. Abrelo, espera a que diga 'Engine running' y vuelve a ejecutar este comando."
    return
}
if (-not (Test-Path $disco)) { Paso "No encuentro el disco $disco"; return }

# 3. Archivos de Immich (version oficial actual)
Paso "Descargando Immich en $carpeta"
New-Item -ItemType Directory -Force -Path $carpeta | Out-Null
Set-Location $carpeta
$base = 'https://github.com/immich-app/immich/releases/latest/download'
Invoke-WebRequest "$base/docker-compose.yml" -OutFile docker-compose.yml -UseBasicParsing
if (-not (Test-Path .env)) {
    Invoke-WebRequest "$base/example.env" -OutFile .env -UseBasicParsing
    $clave = -join ((48..57) + (65..90) + (97..122) | Get-Random -Count 24 | ForEach-Object { [char]$_ })
    (Get-Content .env) `
        -replace '^DB_PASSWORD=.*', "DB_PASSWORD=$clave" `
        -replace '^# TZ=.*', 'TZ=America/Santiago' | Set-Content .env -Encoding ascii
}

# 4. Ajustes para Windows: base de datos en volumen de Docker y disco J: en solo lectura
$c = Get-Content docker-compose.yml -Raw
$c = $c -replace '- \$\{DB_DATA_LOCATION\}:/var/lib/postgresql/data', '- pgdata:/var/lib/postgresql/data'
$fotos = "      - type: bind`n        source: 'J:\'`n        target: /mnt/fotos`n        read_only: true`n"
$c = $c -replace '(      - /etc/localtime:/etc/localtime:ro\r?\n)', ('$1' + $fotos)
$c = $c -replace '(?m)^volumes:\r?\n  model-cache:', "volumes:`n  model-cache:`n  pgdata:"
$c | Set-Content docker-compose.yml -Encoding ascii

# 5. Arrancar
Paso "Descargando e iniciando Immich (la primera vez tarda varios minutos)"
docker compose pull
docker compose up -d
Start-Sleep -Seconds 60

# 6. Revision rapida
Paso "Estado de los servicios"
docker compose ps
$ml = docker inspect -f '{{.State.Status}} {{.RestartCount}}' immich_machine_learning
Write-Host "Inteligencia (caras y duplicados): $ml"
if ($ml -match 'restarting' -or ($ml -split ' ')[1] -gt 2) {
    Write-Host "OJO: el servicio de caras se esta reiniciando. Mandale a Claude el resultado de:" -ForegroundColor Yellow
    Write-Host "   docker logs --tail 30 immich_machine_learning"
}
$ip = (Get-NetIPAddress -AddressFamily IPv4 | Where-Object { $_.IPAddress -like '192.168.*' } | Select-Object -First 1).IPAddress
Paso "Listo. Abre en el navegador:  http://localhost:2283   (desde otro equipo de la casa: http://$($ip):2283)"
