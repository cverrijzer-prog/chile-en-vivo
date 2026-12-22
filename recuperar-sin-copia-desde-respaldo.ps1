# Sr. Plex Fotos - recuperar desde el respaldo D: los archivos de _Duplicados que NO tenian copia identica.
# Usa la lista "duplicados_viejos_SIN_copia_*.csv" del Escritorio (la dejo revisar-duplicados-viejos.ps1)
# y COPIA (no mueve) cada archivo desde D:\Respaldo-J\Biblioteca\_Duplicados a J:\Biblioteca\<su carpeta>.
# Si ya hay un archivo con ese nombre, el recuperado queda con "_recuperado". Nunca pisa ni borra nada.
#
#   irm https://raw.githubusercontent.com/cverrijzer-prog/chile-en-vivo/refs/heads/fotos/recuperar-sin-copia-desde-respaldo.ps1 | iex

$ErrorActionPreference = 'Stop'
$respaldo = 'D:\Respaldo-J\Biblioteca\_Duplicados'
$viejo = 'J:\Biblioteca\_Duplicados\'
$biblio = 'J:\Biblioteca'
function Paso($t) { Write-Host "`n== $t" -ForegroundColor Cyan }

Write-Host 'Sr. Plex Fotos - recuperar desde D: los archivos sin copia' -ForegroundColor Green
$lista = Get-ChildItem "$([Environment]::GetFolderPath('Desktop'))\duplicados_viejos_SIN_copia_*.csv" -ErrorAction SilentlyContinue |
    Sort-Object LastWriteTime | Select-Object -Last 1
if (-not $lista) { Write-Host 'No encuentro la lista duplicados_viejos_SIN_copia_*.csv en el Escritorio.' -ForegroundColor Red; return }
Write-Host "Lista: $($lista.FullName)"

$plan = New-Object System.Collections.Generic.List[object]
$faltan = New-Object System.Collections.Generic.List[string]
foreach ($f in (Import-Csv $lista.FullName -Delimiter ';')) {
    $a = [string]$f.Archivo
    if (-not $a.StartsWith($viejo, [StringComparison]::OrdinalIgnoreCase)) { continue }
    $rel = $a.Substring($viejo.Length)
    if ((Split-Path $rel -Leaf) -like '_movidos_*.csv') { continue }
    $src = Join-Path $respaldo $rel
    if (-not (Test-Path -LiteralPath $src)) { $faltan.Add($rel); continue }
    if ($rel -like 'Biblioteca\*') { $rel = $rel.Substring('Biblioteca\'.Length) }
    $dst = Join-Path $biblio $rel
    $k = 1
    while (Test-Path -LiteralPath $dst) {
        $suf = if ($k -eq 1) { '_recuperado' } else { "_recuperado$k" }
        $dst = Join-Path (Split-Path (Join-Path $biblio $rel)) ([IO.Path]::GetFileNameWithoutExtension($rel) + $suf + [IO.Path]::GetExtension($rel))
        $k++
    }
    $plan.Add([pscustomobject]@{ Desde = $src; Hacia = $dst; MB = [Math]::Round((Get-Item -LiteralPath $src).Length / 1MB, 2) })
}

$gb = [Math]::Round((($plan | Measure-Object MB -Sum).Sum) / 1024, 1)
Paso "Se copiarian $($plan.Count) archivos ($gb GB) desde D: a J:\Biblioteca"
$plan | Group-Object { Split-Path (Split-Path $_.Hacia) -Leaf } | Sort-Object Count -Descending |
    ForEach-Object { Write-Host ("   {0,5}  a  ...\{1}" -f $_.Count, $_.Name) }
if ($faltan.Count) {
    Write-Host "   $($faltan.Count) no estan en el respaldo D: (primeros 5):" -ForegroundColor Yellow
    $faltan | Select-Object -First 5 | ForEach-Object { Write-Host "     $_" }
}
if (-not $plan.Count) { return }

Write-Host "`nEscribe SI para copiarlos (cualquier otra cosa cancela)."
if ((Read-Host 'Respuesta') -ne 'SI') { Write-Host 'Cancelado. No se copio nada.'; return }

Paso 'Copiando'
$ok = 0; $mal = 0
foreach ($x in $plan) {
    try {
        New-Item -ItemType Directory -Force (Split-Path $x.Hacia) | Out-Null
        Copy-Item -LiteralPath $x.Desde -Destination $x.Hacia
        $ok++
        if ($ok % 100 -eq 0) { Write-Host "  Copiados: $ok de $($plan.Count)" }
    } catch {
        $mal++
        Write-Host "  No pude copiar $($x.Desde): $($_.Exception.Message)" -ForegroundColor Yellow
    }
}
Write-Host "`nListo: $ok copiados a J:\Biblioteca, $mal con problemas." -ForegroundColor Green
Write-Host "Ahora en Immich: Administracion > Bibliotecas externas > tu biblioteca > Escanear."
Write-Host "No borres D:\Respaldo-J\Biblioteca\_Duplicados hasta confirmar que aparecen en Immich."
