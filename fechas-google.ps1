# Sr. Plex Fotos - devolver la fecha real a las fotos y videos de Google sin fecha ("date-unknown").
#
# Google guarda la fecha real de cada foto en un archivo "foto.jpg.supplemental-metadata.json" del Takeout.
# Este script:
#  1. lee todos los .json de J:\Takeout_unido y J:\Takeout_temp (nombre de la foto -> fecha real);
#  2. busca las fotos y videos de las carpetas "date-unknown" de J:\Biblioteca;
#  3. les busca la fecha: primero en los .json (por nombre, tambien "foto(1).jpg"); si no hay .json,
#     por el nombre del archivo (20160820_230003, IMG-20180504-WA0004, 2016-08-20 23.35.03, ...).
#     Si un nombre aparece en los .json con fechas distintas, NO la toca (queda en la lista);
#  4. muestra el plan, lo deja en el Escritorio y solo si escribes SI cambia la FECHA DEL ARCHIVO
#     (creacion y modificacion en Windows). No modifica la foto por dentro. Nunca borra nada.
# Despues: en Immich, Escanear la biblioteca.
#
#   irm https://raw.githubusercontent.com/cverrijzer-prog/chile-en-vivo/refs/heads/fotos/fechas-google.ps1 | iex

$ErrorActionPreference = 'Stop'
$takeouts = @('J:\Takeout_unido', 'J:\Takeout_temp') | Where-Object { Test-Path -LiteralPath $_ }
$biblio = 'J:\Biblioteca'
function Paso($t) { Write-Host "`n== $t" -ForegroundColor Cyan }
Write-Host 'Sr. Plex Fotos - fecha real para las fotos de Google sin fecha' -ForegroundColor Green

# ------------------------------------------------------------------ 1. leer los .json
Paso "Leyendo los .json de Google en: $($takeouts -join ', ') (puede tardar unos minutos)"
$fechas = @{}   # nombre en minusculas -> lista de fechas (DateTime local)
function Anotar($nombre, $f) {
    if (-not $nombre) { return }
    $k = $nombre.ToLowerInvariant()
    if (-not $fechas.ContainsKey($k)) { $fechas[$k] = New-Object System.Collections.Generic.List[datetime] }
    if (-not $fechas[$k].Contains($f)) { $fechas[$k].Add($f) }
}
$n = 0
foreach ($t in $takeouts) {
    Get-ChildItem -LiteralPath $t -Recurse -File -Filter '*.json' -ErrorAction SilentlyContinue | ForEach-Object {
        try {
            $j = Get-Content -LiteralPath $_.FullName -Raw -Encoding UTF8 | ConvertFrom-Json
            $ts = $j.photoTakenTime.timestamp
            if ($ts -and [long]$ts -gt 0) {
                $f = [DateTimeOffset]::FromUnixTimeSeconds([long]$ts).LocalDateTime
                Anotar ([string]$j.title) $f
                # tambien por el nombre del .json: "foto.jpg.supplemental-metadata.json" (a veces cortado)
                $base = $_.Name -replace '(?i)\.(supplemental-metadata|supplemental-metadat|supplemental-metada|supplemental-metad|supplemental-meta|supplemental-met|supplemental-me|supplemental-m|supplemental-|supplemental|supplementa|supplement|supplemen|suppleme|supplem|supple|suppl|supp|sup|su|s)?(\(\d+\))?\.json$', ''
                if ($base -ne $_.Name) { Anotar $base $f }
                $n++
                if ($n % 5000 -eq 0) { Write-Host "  $n .json leidos..." }
            }
        } catch {}
    }
}
Write-Host "  .json con fecha: $n"

# ------------------------------------------------------------------ 2. fecha por el nombre del archivo
function FechaDelNombre($nombre) {
    $s = [IO.Path]::GetFileNameWithoutExtension($nombre)
    $m = [regex]::Match($s, '(?<!\d)(19[89]\d|20[0-3]\d)(0[1-9]|1[0-2])(0[1-9]|[12]\d|3[01])[_\- ]?([01]\d|2[0-3])([0-5]\d)([0-5]\d)(?!\d)')
    if ($m.Success) { return [datetime]::new([int]$m.Groups[1].Value, [int]$m.Groups[2].Value, [int]$m.Groups[3].Value, [int]$m.Groups[4].Value, [int]$m.Groups[5].Value, [int]$m.Groups[6].Value) }
    $m = [regex]::Match($s, '(?<!\d)(19[89]\d|20[0-3]\d)-(0[1-9]|1[0-2])-(0[1-9]|[12]\d|3[01])[ _]([01]\d|2[0-3])\.([0-5]\d)\.([0-5]\d)')
    if ($m.Success) { return [datetime]::new([int]$m.Groups[1].Value, [int]$m.Groups[2].Value, [int]$m.Groups[3].Value, [int]$m.Groups[4].Value, [int]$m.Groups[5].Value, [int]$m.Groups[6].Value) }
    $m = [regex]::Match($s, '(?i)(?:IMG|VID|AUD|PTT)-(19[89]\d|20[0-3]\d)(0[1-9]|1[0-2])(0[1-9]|[12]\d|3[01])-WA')
    if ($m.Success) { return [datetime]::new([int]$m.Groups[1].Value, [int]$m.Groups[2].Value, [int]$m.Groups[3].Value, 12, 0, 0) }
    $m = [regex]::Match($s, '(?<!\d)(1[2-7]\d{11})(?!\d)')   # milisegundos desde 1970 (2008-2026)
    if ($m.Success) { return [DateTimeOffset]::FromUnixTimeMilliseconds([long]$m.Groups[1].Value).LocalDateTime }
    return $null
}

# ------------------------------------------------------------------ 3. las fotos sin fecha
Paso 'Buscando fotos y videos en carpetas date-unknown de J:\Biblioteca'
$objetivo = @(Get-ChildItem -LiteralPath $biblio -Recurse -File -ErrorAction SilentlyContinue |
    Where-Object { $_.FullName -match '(?i)\\date-unknown\\' -and $_.Extension -notmatch '(?i)^\.json$' })
Write-Host "  Encontradas: $($objetivo.Count)"

$plan = New-Object System.Collections.Generic.List[object]
$dudosas = New-Object System.Collections.Generic.List[object]
$sinFecha = New-Object System.Collections.Generic.List[object]
foreach ($f in $objetivo) {
    $nombres = @($f.Name, ($f.Name -replace '\(\d+\)(\.[^.]+)$', '$1'), ($f.Name -replace '(?i)-(editado|edited)(\.[^.]+)$', '$2')) | Select-Object -Unique
    $encontradas = @()
    foreach ($x in $nombres) { $k = $x.ToLowerInvariant(); if ($fechas.ContainsKey($k)) { $encontradas += $fechas[$k] } }
    $encontradas = @($encontradas | Sort-Object -Unique)
    if ($encontradas.Count -eq 1) {
        $plan.Add([pscustomobject]@{ Archivo = $f.FullName; Fecha = $encontradas[0]; Fuente = 'json de Google' })
    } elseif ($encontradas.Count -gt 1) {
        $dudosas.Add([pscustomobject]@{ Archivo = $f.FullName; Fechas = ($encontradas | ForEach-Object { $_.ToString('yyyy-MM-dd HH:mm') }) -join ' / ' })
    } else {
        $d = FechaDelNombre $f.Name
        if ($d) { $plan.Add([pscustomobject]@{ Archivo = $f.FullName; Fecha = $d; Fuente = 'nombre del archivo' }) }
        else { $sinFecha.Add([pscustomobject]@{ Archivo = $f.FullName }) }
    }
}

$sello = Get-Date -Format 'yyyyMMdd_HHmm'
$esc = [Environment]::GetFolderPath('Desktop')
$plan | Select-Object Archivo, @{ n = 'Fecha'; e = { $_.Fecha.ToString('yyyy-MM-dd HH:mm:ss') } }, Fuente |
    Export-Csv (Join-Path $esc "fechas_plan_$sello.csv") -NoTypeInformation -Encoding UTF8 -Delimiter ';'
$dudosas | Export-Csv (Join-Path $esc "fechas_DUDOSAS_$sello.csv") -NoTypeInformation -Encoding UTF8 -Delimiter ';'
$sinFecha | Export-Csv (Join-Path $esc "fechas_SIN_FECHA_$sello.csv") -NoTypeInformation -Encoding UTF8 -Delimiter ';'

Paso 'Resultado'
$porJson = @($plan | Where-Object { $_.Fuente -eq 'json de Google' }).Count
Write-Host ("  Con fecha del .json de Google:   {0}" -f $porJson) -ForegroundColor Green
Write-Host ("  Con fecha del nombre del archivo: {0}" -f ($plan.Count - $porJson)) -ForegroundColor Green
Write-Host ("  Dudosas (dos fechas, no se tocan): {0}" -f $dudosas.Count) -ForegroundColor Yellow
Write-Host ("  Sin fecha posible (se quedan igual): {0}" -f $sinFecha.Count) -ForegroundColor Yellow
Write-Host "  Listas en el Escritorio: fechas_plan_$sello.csv, fechas_DUDOSAS_$sello.csv, fechas_SIN_FECHA_$sello.csv"
$plan | Select-Object -First 10 | ForEach-Object { Write-Host ("   {0}  {1}  ({2})" -f $_.Fecha.ToString('yyyy-MM-dd HH:mm'), (Split-Path $_.Archivo -Leaf), $_.Fuente) }
if (-not $plan.Count) { return }

Write-Host "`nEscribe SI para ponerles su fecha real (cualquier otra cosa cancela)."
if ((Read-Host 'Respuesta') -ne 'SI') { Write-Host 'Cancelado. No se cambio nada.'; return }

# ------------------------------------------------------------------ 4. cambiar la fecha del archivo
$registro = Join-Path $esc "fechas_cambiadas_$sello.csv"
"Archivo;FechaAnterior;FechaNueva" | Set-Content -Path $registro -Encoding UTF8
$ok = 0; $mal = 0
foreach ($x in $plan) {
    try {
        $it = Get-Item -LiteralPath $x.Archivo
        $antes = $it.LastWriteTime
        if ($it.IsReadOnly) { $it.IsReadOnly = $false; $volver = $true } else { $volver = $false }
        $it.CreationTime = $x.Fecha
        $it.LastWriteTime = $x.Fecha
        if ($volver) { $it.IsReadOnly = $true }
        Add-Content -Path $registro -Value ("{0};{1:yyyy-MM-dd HH:mm:ss};{2:yyyy-MM-dd HH:mm:ss}" -f $x.Archivo, $antes, $x.Fecha) -Encoding UTF8
        $ok++
        if ($ok % 500 -eq 0) { Write-Host "  Listas: $ok de $($plan.Count)" }
    } catch { $mal++ }
}
Write-Host "`nListo: $ok con su fecha real, $mal con problemas." -ForegroundColor Green
Write-Host "Registro (fecha anterior de cada una): $registro"
Write-Host "Ahora en Immich: Administracion > Bibliotecas externas > tu biblioteca > Escanear." -ForegroundColor Cyan
