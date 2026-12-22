# Sr. Plex Fotos - revisar la carpeta J:\Biblioteca\_Duplicados antes de liberar su espacio.
#
# Uso (PowerShell en el PC de Plex):
#   irm https://raw.githubusercontent.com/cverrijzer-prog/chile-en-vivo/refs/heads/fotos/revisar-duplicados-viejos.ps1 | iex
#
# 1. Por cada archivo de _Duplicados busca en el resto de J:\Biblioteca un archivo IDENTICO
#    (primero mismo tamano, despues mismo contenido con hash). Asi no confunde dos fotos parecidas.
# 2. Muestra un resumen y guarda en el Escritorio la lista completa (con copia / sin copia).
# 3. Solo si escribes SI, MUEVE los que tienen copia identica a J:\_Para_borrar\Duplicados_viejos
#    (misma estructura de carpetas). Los que no tienen copia se quedan donde estan.
# 4. Revisas J:\_Para_borrar\Duplicados_viejos y la borras tu cuando estes seguro.
#
# Nunca borra nada por su cuenta. Mientras revisa, solo lee.

$ErrorActionPreference = 'Stop'
$biblio = 'J:\Biblioteca'
$origen = 'J:\Biblioteca\_Duplicados'
$destino = 'J:\_Para_borrar\Duplicados_viejos'
function Paso($t) { Write-Host "`n== $t" -ForegroundColor Cyan }
function GB($b) { return [Math]::Round($b / 1GB, 1) }

Write-Host 'Sr. Plex Fotos - revisar J:\Biblioteca\_Duplicados' -ForegroundColor Green
if (-not (Test-Path -LiteralPath $origen)) { Write-Host "No encuentro $origen" -ForegroundColor Red; return }

# ------------------------------------------------------------------ 1. lo que hay en la biblioteca (sin _Duplicados)
Paso 'Leyendo J:\Biblioteca (sin _Duplicados) para saber los tamanos'
$porTamano = @{}
$n = 0
Get-ChildItem -LiteralPath $biblio -Directory | Where-Object { $_.Name -ne '_Duplicados' } | ForEach-Object {
    Get-ChildItem -LiteralPath $_.FullName -Recurse -File -Force -ErrorAction SilentlyContinue | ForEach-Object {
        $k = [string]$_.Length
        if (-not $porTamano.ContainsKey($k)) { $porTamano[$k] = New-Object System.Collections.Generic.List[string] }
        $porTamano[$k].Add($_.FullName)
        $n++
        if ($n % 5000 -eq 0) { Write-Host "  $n archivos leidos..." }
    }
}
Get-ChildItem -LiteralPath $biblio -File -Force -ErrorAction SilentlyContinue | ForEach-Object {
    $k = [string]$_.Length
    if (-not $porTamano.ContainsKey($k)) { $porTamano[$k] = New-Object System.Collections.Generic.List[string] }
    $porTamano[$k].Add($_.FullName)
}
Write-Host "  Biblioteca: $n archivos"

# ------------------------------------------------------------------ 2. comparar cada archivo de _Duplicados
$dups = @(Get-ChildItem -LiteralPath $origen -Recurse -File -Force -ErrorAction SilentlyContinue)
$totalBytes = ($dups | Measure-Object Length -Sum).Sum
Paso "Comparando $($dups.Count) archivos de _Duplicados ($(GB $totalBytes) GB). Esto puede tardar."
$hashes = @{}
function Hash($ruta) {
    if (-not $hashes.ContainsKey($ruta)) {
        $hashes[$ruta] = (Get-FileHash -LiteralPath $ruta -Algorithm MD5).Hash
    }
    return $hashes[$ruta]
}
$conCopia = New-Object System.Collections.Generic.List[object]
$sinCopia = New-Object System.Collections.Generic.List[object]
$i = 0
$inicio = Get-Date
foreach ($d in $dups) {
    $i++
    $copia = $null
    $candidatos = $porTamano[[string]$d.Length]
    if ($candidatos -and $d.Length -gt 0) {
        try {
            $h = Hash $d.FullName
            foreach ($c in $candidatos) {
                try { if ((Hash $c) -eq $h) { $copia = $c; break } } catch {}
            }
        } catch { }
    }
    $fila = [pscustomobject]@{ Archivo = $d.FullName; MB = [Math]::Round($d.Length / 1MB, 2); CopiaIdentica = $copia }
    if ($copia) { $conCopia.Add($fila) } else { $sinCopia.Add($fila) }
    if ($i % 200 -eq 0) {
        $seg = ((Get-Date) - $inicio).TotalSeconds
        $resta = [Math]::Round(($seg / $i) * ($dups.Count - $i) / 60)
        Write-Host ("  {0} de {1} revisados (con copia: {2}, sin copia: {3}) - faltan unos {4} min" -f $i, $dups.Count, $conCopia.Count, $sinCopia.Count, $resta)
    }
}

# ------------------------------------------------------------------ 3. resumen
$sello = Get-Date -Format 'yyyyMMdd_HHmm'
$escritorio = [Environment]::GetFolderPath('Desktop')
$csvCon = Join-Path $escritorio "duplicados_viejos_CON_copia_$sello.csv"
$csvSin = Join-Path $escritorio "duplicados_viejos_SIN_copia_$sello.csv"
$conCopia | Export-Csv $csvCon -NoTypeInformation -Encoding UTF8 -Delimiter ';'
$sinCopia | Export-Csv $csvSin -NoTypeInformation -Encoding UTF8 -Delimiter ';'
$bytesCon = 0; foreach ($x in $conCopia) { $bytesCon += $x.MB * 1MB }
$bytesSin = 0; foreach ($x in $sinCopia) { $bytesSin += $x.MB * 1MB }

Paso 'Resultado'
Write-Host ("  Con copia identica en la Biblioteca: {0} archivos, {1} GB  -> se pueden liberar" -f $conCopia.Count, (GB $bytesCon)) -ForegroundColor Green
Write-Host ("  SIN copia identica:                  {0} archivos, {1} GB  -> se quedan donde estan" -f $sinCopia.Count, (GB $bytesSin)) -ForegroundColor Yellow
Write-Host "  Lista con copia: $csvCon"
Write-Host "  Lista sin copia: $csvSin"
if ($sinCopia.Count) {
    Write-Host "`n  Algunos SIN copia (primeros 10):"
    $sinCopia | Select-Object -First 10 | ForEach-Object { Write-Host "   $($_.Archivo)" }
}
if (-not $conCopia.Count) { Write-Host "`nNo hay nada que mover." ; return }

Write-Host "`nEscribe SI para MOVER los $($conCopia.Count) que tienen copia identica a $destino (cualquier otra cosa cancela)."
if ((Read-Host 'Respuesta') -ne 'SI') { Write-Host 'Cancelado. No se movio nada.'; return }

# ------------------------------------------------------------------ 4. mover (no borrar)
Paso 'Moviendo'
$movidos = 0; $problemas = 0
$registro = Join-Path $escritorio "duplicados_viejos_movidos_$sello.csv"
"Origen;Destino" | Set-Content -Path $registro -Encoding UTF8
foreach ($x in $conCopia) {
    $src = $x.Archivo
    $dst = Join-Path $destino ($src.Substring($origen.Length).TrimStart('\'))
    try {
        New-Item -ItemType Directory -Force (Split-Path $dst) | Out-Null
        if (Test-Path -LiteralPath $dst) { $dst = [IO.Path]::Combine((Split-Path $dst), "$([IO.Path]::GetFileNameWithoutExtension($dst))_$sello$([IO.Path]::GetExtension($dst))") }
        Move-Item -LiteralPath $src -Destination $dst
        Add-Content -Path $registro -Value ("{0};{1}" -f $src, $dst) -Encoding UTF8
        $movidos++
        if ($movidos % 500 -eq 0) { Write-Host "  Movidos: $movidos de $($conCopia.Count)" }
    } catch {
        $problemas++
        Write-Host "  No pude mover $src : $($_.Exception.Message)" -ForegroundColor Yellow
    }
}
# carpetas que quedaron vacias dentro de _Duplicados
Get-ChildItem -LiteralPath $origen -Recurse -Directory -Force -ErrorAction SilentlyContinue |
    Sort-Object { $_.FullName.Length } -Descending |
    Where-Object { -not (Get-ChildItem -LiteralPath $_.FullName -Force -ErrorAction SilentlyContinue) } |
    ForEach-Object { Remove-Item -LiteralPath $_.FullName -Force -ErrorAction SilentlyContinue }

Write-Host "`nListo: $movidos movidos a $destino, $problemas con problemas." -ForegroundColor Green
Write-Host "Registro (sirve para devolverlos): $registro"
Write-Host "Revisa $destino y, cuando estes seguro, borra esa carpeta para liberar el espacio."
