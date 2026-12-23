# Sr. Plex Fotos - mover a J:\_Duplicados las fotos de tu disco J: que mandaste a la Papelera de Immich
# (por ejemplo con "Descartar" en Utilidades > Duplicados).
#
# Immich no puede borrar archivos de J:\ (lo tiene en solo lectura): las descartadas quedan en la Papelera
# pero el archivo sigue en el disco. Este script toma SOLO las de tu disco J:\ que estan en la Papelera
# (no las "sin conexion" ni las subidas desde un iPhone), muestra la lista, y si escribes SI
# MUEVE cada archivo a J:\_Duplicados (misma estructura de carpetas). Nunca borra nada.
#
#   irm https://raw.githubusercontent.com/cverrijzer-prog/chile-en-vivo/refs/heads/fotos/mover-descartadas.ps1 | iex

$ErrorActionPreference = 'Stop'
$base = 'http://127.0.0.1:2283/api'
$disco = 'J:\'
$destino = 'J:\_Duplicados'
Write-Host 'Sr. Plex Fotos - mover a J:\_Duplicados las descartadas en Immich' -ForegroundColor Green
Write-Host "Crea una clave en Immich: tu circulo de usuario > Ajustes de cuenta > Claves API > Nueva clave" -ForegroundColor Cyan
$clave = Read-Host 'Pega aqui la clave API'
$h = @{ 'x-api-key' = $clave.Trim(); 'Accept' = 'application/json' }

# ------------------------------------------------------------------ 1. lo que esta en la Papelera
Write-Host "`nLeyendo la Papelera de Immich..."
$enPapelera = New-Object System.Collections.Generic.List[object]
$pagina = 1
while ($pagina) {
    $cuerpo = @{ withDeleted = $true; trashedAfter = '2000-01-01T00:00:00.000Z'; page = $pagina; size = 1000 } | ConvertTo-Json -Compress
    $r = Invoke-RestMethod "$base/search/metadata" -Method Post -Headers $h -Body $cuerpo -ContentType 'application/json'
    foreach ($a in @($r.assets.items)) { if ($a) { $enPapelera.Add($a) } }
    $pagina = if ($r.assets.nextPage) { [int]$r.assets.nextPage } else { $null }
}
$deJ = @($enPapelera | Where-Object {
    $_.isTrashed -and -not $_.isOffline -and ([string]$_.originalPath -match '^/mnt/fotos/')
})
$otras = $enPapelera.Count - $deJ.Count
Write-Host ("En la Papelera: {0}. De tu disco J:\ (se mueven): {1}. Otras (sin conexion o del iPhone, no se tocan): {2}" -f $enPapelera.Count, $deJ.Count, $otras)
if (-not $deJ.Count) { Write-Host 'No hay nada que mover.'; return }

$lista = foreach ($a in $deJ) {
    $rel = ([string]$a.originalPath -replace '^/mnt/fotos/?', '') -replace '/', '\'
    [pscustomobject]@{ Archivo = (Join-Path $disco $rel); Hacia = (Join-Path $destino $rel) }
}
$csv = Join-Path ([Environment]::GetFolderPath('Desktop')) ("descartadas_plan_{0}.csv" -f (Get-Date -Format 'yyyyMMdd_HHmm'))
$lista | Export-Csv -Path $csv -NoTypeInformation -Encoding UTF8 -Delimiter ';'
$lista | Select-Object -First 15 | ForEach-Object { Write-Host "   $($_.Archivo)" }
if ($lista.Count -gt 15) { Write-Host "   ... y $($lista.Count - 15) mas" }
Write-Host "Lista completa: $csv"

Write-Host "`nEscribe SI para moverlos a $destino (cualquier otra cosa cancela)."
if ((Read-Host 'Respuesta') -ne 'SI') { Write-Host 'Cancelado. No se movio nada.'; return }

# ------------------------------------------------------------------ 2. mover (no borrar)
$movidos = 0; $fallos = New-Object System.Collections.Generic.List[string]
New-Item -ItemType Directory -Force -Path $destino | Out-Null
$registro = Join-Path $destino ("_movidos_{0}.csv" -f (Get-Date -Format 'yyyyMMdd_HHmm'))
"Origen;Destino" | Set-Content -Path $registro -Encoding UTF8
foreach ($x in $lista) {
    try {
        if (-not (Test-Path -LiteralPath $x.Archivo)) { throw 'no existe' }
        $dst = $x.Hacia
        New-Item -ItemType Directory -Force -Path (Split-Path $dst -Parent) | Out-Null
        if (Test-Path -LiteralPath $dst) { $dst = $dst -replace '(\.[^.\\]+)$', ("_" + [guid]::NewGuid().ToString('N').Substring(0,6) + '$1') }
        Move-Item -LiteralPath $x.Archivo -Destination $dst
        Add-Content -Path $registro -Value ("{0};{1}" -f $x.Archivo, $dst) -Encoding UTF8
        $movidos++
        if ($movidos % 200 -eq 0) { Write-Host "  Movidos: $movidos de $($lista.Count)" }
    } catch { $fallos.Add("$($x.Archivo) ($($_.Exception.Message))") }
}
Write-Host ("`nMovidos: {0}. Con problema: {1}" -f $movidos, $fallos.Count) -ForegroundColor Green
if ($fallos.Count) { $fallos | Select-Object -First 10 | ForEach-Object { Write-Host "  $_" } }
Write-Host "Registro (sirve para devolverlos): $registro"

# ------------------------------------------------------------------ 3. reescanear
$libs = @(Invoke-RestMethod "$base/libraries" -Headers $h | ForEach-Object { $_ })
foreach ($l in $libs) { try { Invoke-RestMethod "$base/libraries/$($l.id)/scan" -Method Post -Headers $h | Out-Null } catch {} }
Write-Host "Immich esta reescaneando. Las movidas quedan en la Papelera como 'sin conexion' y se van solas en 30 dias." -ForegroundColor Cyan
Write-Host "Acuerdate de borrar la clave API que usaste." -ForegroundColor Cyan
