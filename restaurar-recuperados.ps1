# Sr. Plex Fotos - devolver a la Biblioteca los archivos "_recuperado" que el deduplicador movio por error.
#
# Los archivos "..._recuperado" son fotos DISTINTAS que comparten nombre con otra (ej. fotos de dron).
# El deduplicador del 22-12 las trato como "mismo nombre" y movio una de cada par a J:\_Duplicados.
# Este script usa los planes del Escritorio (duplicados_plan_*.csv) y los registros de J:\_Duplicados
# para devolver a su lugar exacto cada archivo movido de un par donde uno es "_recuperado".
# Muestra la lista y solo mueve si escribes SI. Nunca borra nada.
#
#   irm https://raw.githubusercontent.com/cverrijzer-prog/chile-en-vivo/refs/heads/fotos/restaurar-recuperados.ps1 | iex

$ErrorActionPreference = 'Stop'
function Win($p) { return ('J:\' + ($p -replace '^/mnt/fotos/', '')) -replace '/', '\' }

Write-Host 'Sr. Plex Fotos - devolver los "_recuperado" movidos por error' -ForegroundColor Green
$escritorio = [Environment]::GetFolderPath('Desktop')
$planes = @(Get-ChildItem "$escritorio\duplicados_plan_*.csv" -ErrorAction SilentlyContinue)
$logs = @(Get-ChildItem 'J:\_Duplicados\_movidos_*.csv' -ErrorAction SilentlyContinue)
if (-not $planes.Count -or -not $logs.Count) { Write-Host 'No encuentro los planes en el Escritorio o los registros en J:\_Duplicados.' -ForegroundColor Red; return }

# donde quedo cada archivo movido
$destinoDe = @{}
foreach ($l in $logs) { foreach ($f in (Import-Csv $l.FullName -Delimiter ';')) { $destinoDe[[string]$f.Origen] = [string]$f.Destino } }

# pares donde uno de los dos es "_recuperado" (son fotos distintas)
$volver = @{}
foreach ($p in $planes) {
    foreach ($f in (Import-Csv $p.FullName -Delimiter ';')) {
        if ([string]$f.Destino -ne 'J:\_Duplicados') { continue }
        if (([string]$f.Conserva -match '_recuperado') -or ([string]$f.Descarta -match '_recuperado')) {
            $origen = Win ([string]$f.Descarta)
            if ($destinoDe.ContainsKey($origen)) { $volver[$origen] = $destinoDe[$origen] }
        }
    }
}
$lista = @($volver.GetEnumerator() | Where-Object { Test-Path -LiteralPath $_.Value })
Write-Host "`nArchivos a devolver: $($lista.Count)"
$lista | Select-Object -First 15 | ForEach-Object { Write-Host "   $($_.Key)" }
if ($lista.Count -gt 15) { Write-Host "   ... y $($lista.Count - 15) mas" }
if (-not $lista.Count) { Write-Host 'Nada que devolver.'; return }

Write-Host "`nEscribe SI para devolverlos a su carpeta (cualquier otra cosa cancela)."
if ((Read-Host 'Respuesta') -ne 'SI') { Write-Host 'Cancelado. No se movio nada.'; return }

$ok = 0; $mal = 0
foreach ($x in $lista) {
    try {
        if (Test-Path -LiteralPath $x.Key) { throw 'ya hay un archivo en ese lugar' }
        New-Item -ItemType Directory -Force (Split-Path $x.Key) | Out-Null
        Move-Item -LiteralPath $x.Value -Destination $x.Key
        $ok++
    } catch { $mal++; Write-Host "  No pude devolver $($x.Key): $($_.Exception.Message)" -ForegroundColor Yellow }
}
Write-Host "`nListo: $ok devueltos, $mal con problemas." -ForegroundColor Green
Write-Host 'Ahora en Immich: Administracion > Bibliotecas externas > tu biblioteca > Escanear.'
