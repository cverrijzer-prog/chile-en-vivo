# Sr. Plex Fotos - devolver a su carpeta los archivos que quedaron en J:\Biblioteca\_Duplicados
# porque NO tienen copia identica (por ejemplo fotos de dron con nombres repetidos, que son fotos distintas).
#
# Uso (PowerShell en el PC de Plex), despues de revisar-duplicados-viejos.ps1:
#   irm https://raw.githubusercontent.com/cverrijzer-prog/chile-en-vivo/refs/heads/fotos/devolver-duplicados-viejos.ps1 | iex
#
# _Duplicados guarda la misma estructura de carpetas que tenian (ej. _Duplicados\Dron\DJI_0005.MP4 venia de Dron\).
# Cada archivo vuelve a J:\Biblioteca\<su carpeta>. Si ahi ya hay un archivo con el mismo nombre
# (que es otra foto, porque no era identico), el devuelto queda con "_recuperado" en el nombre. Nunca pisa nada.
# Muestra el plan y solo mueve si escribes SI. Nunca borra nada.

$ErrorActionPreference = 'Stop'
$biblio = 'J:\Biblioteca'
$origen = 'J:\Biblioteca\_Duplicados'
function Paso($t) { Write-Host "`n== $t" -ForegroundColor Cyan }

Write-Host 'Sr. Plex Fotos - devolver los archivos sin copia de _Duplicados' -ForegroundColor Green
if (-not (Test-Path -LiteralPath $origen)) { Write-Host "No encuentro $origen" -ForegroundColor Red; return }

# todo lo que queda en _Duplicados, menos los registros (.csv) de limpiezas anteriores
$quedan = @(Get-ChildItem -LiteralPath $origen -Recurse -File -Force -ErrorAction SilentlyContinue |
    Where-Object { -not ($_.Name -like '_movidos_*.csv') })
if (-not $quedan.Count) { Write-Host 'No queda nada que devolver.' -ForegroundColor Yellow; return }

$plan = New-Object System.Collections.Generic.List[object]
foreach ($f in $quedan) {
    $rel = $f.FullName.Substring($origen.Length).TrimStart('\')
    if ($rel -like 'Biblioteca\*') { $rel = $rel.Substring('Biblioteca\'.Length) }   # por si venia de J:\Biblioteca
    $dst = Join-Path $biblio $rel
    $nota = ''
    if (Test-Path -LiteralPath $dst) {
        $dst = [IO.Path]::Combine((Split-Path $dst), "$([IO.Path]::GetFileNameWithoutExtension($dst))_recuperado$([IO.Path]::GetExtension($dst))")
        $nota = 'ya habia otro con ese nombre'
        $k = 2
        while (Test-Path -LiteralPath $dst) {
            $dst = [IO.Path]::Combine((Split-Path $dst), "$([IO.Path]::GetFileNameWithoutExtension($f.Name))_recuperado$k$([IO.Path]::GetExtension($f.Name))")
            $k++
        }
    }
    $plan.Add([pscustomobject]@{ Desde = $f.FullName; Hacia = $dst; MB = [Math]::Round($f.Length / 1MB, 2); Nota = $nota })
}

$gb = [Math]::Round((($plan | Measure-Object MB -Sum).Sum) / 1024, 1)
$renombrados = @($plan | Where-Object { $_.Nota }).Count
Paso "Se devolverian $($plan.Count) archivos ($gb GB) a J:\Biblioteca"
$plan | Group-Object { Split-Path (Split-Path $_.Hacia) -Leaf } | Sort-Object Count -Descending | Select-Object -First 15 |
    ForEach-Object { Write-Host ("   {0,5}  a  ...\{1}" -f $_.Count, $_.Name) }
if ($renombrados) { Write-Host "   $renombrados quedarian con '_recuperado' en el nombre (ya habia otra foto con ese nombre)." -ForegroundColor Yellow }

$sello = Get-Date -Format 'yyyyMMdd_HHmm'
$csv = Join-Path ([Environment]::GetFolderPath('Desktop')) "devolver_plan_$sello.csv"
$plan | Export-Csv $csv -NoTypeInformation -Encoding UTF8 -Delimiter ';'
Write-Host "   Plan completo: $csv"

Write-Host "`nEscribe SI para devolverlos (cualquier otra cosa cancela)."
if ((Read-Host 'Respuesta') -ne 'SI') { Write-Host 'Cancelado. No se movio nada.'; return }

Paso 'Devolviendo'
$ok = 0; $mal = 0
$registro = Join-Path ([Environment]::GetFolderPath('Desktop')) "devueltos_$sello.csv"
"Desde;Hacia" | Set-Content -Path $registro -Encoding UTF8
foreach ($x in $plan) {
    try {
        New-Item -ItemType Directory -Force (Split-Path $x.Hacia) | Out-Null
        if (Test-Path -LiteralPath $x.Hacia) { throw 'ya existe un archivo ahi' }
        Move-Item -LiteralPath $x.Desde -Destination $x.Hacia
        Add-Content -Path $registro -Value ("{0};{1}" -f $x.Desde, $x.Hacia) -Encoding UTF8
        $ok++
    } catch {
        $mal++
        Write-Host "  No pude devolver $($x.Desde): $($_.Exception.Message)" -ForegroundColor Yellow
    }
}
Write-Host "`nListo: $ok devueltos, $mal con problemas." -ForegroundColor Green
Write-Host "Registro: $registro"
Write-Host "Ahora en Immich: Administracion > Bibliotecas externas > tu biblioteca > Escanear, para que aparezcan."
