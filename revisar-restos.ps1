# Sr. Plex Fotos - revisa si las fotos y videos de las carpetas sobrantes de J:\ ya estan en J:\Biblioteca
#
# Uso (PowerShell en el PC de Plex):
#   irm https://raw.githubusercontent.com/cverrijzer-prog/chile-en-vivo/refs/heads/fotos/revisar-restos.ps1 | iex
#
# NO BORRA NI MUEVE NADA. Compara cada foto/video (y lo que hay dentro de los .zip de Google Takeout) con
# Biblioteca: primero por tamano y, si hay coincidencia, por contenido (huella SHA256). Al final dice, por
# carpeta, cuantos archivos ya estan en Biblioteca y cuales NO, y deja la lista de los que faltan en el Escritorio.

$ErrorActionPreference = 'Stop'
$biblioteca = 'J:\Biblioteca'
$carpetas = @('J:\Albumes_Google', 'J:\Fotos Google 10-06-2026', 'J:\Takeout_unido', 'J:\_Para_borrar')
$medios = '\.(jpe?g|png|heic|heif|dng|gif|webp|tiff?|mov|mp4|m4v|avi|3gp|mkv|mts)$'
Add-Type -AssemblyName System.IO.Compression.FileSystem

Write-Host 'Leyendo Biblioteca...' -ForegroundColor Cyan
$porTam = @{}
Get-ChildItem $biblioteca -Recurse -File -Force -ErrorAction SilentlyContinue | Where-Object { $_.Name -match $medios } | ForEach-Object {
    $k = $_.Length
    if (-not $porTam.ContainsKey($k)) { $porTam[$k] = New-Object System.Collections.Generic.List[string] }
    $porTam[$k].Add($_.FullName)
}
Write-Host ("  {0} tamanos distintos en Biblioteca" -f $porTam.Count)

$huellas = @{}
function Huella($ruta) {
    if (-not $huellas.ContainsKey($ruta)) { $huellas[$ruta] = (Get-FileHash -LiteralPath $ruta -Algorithm SHA256).Hash }
    return $huellas[$ruta]
}
function HuellaStream($s) {
    $sha = [Security.Cryptography.SHA256]::Create()
    try { return ([BitConverter]::ToString($sha.ComputeHash($s)) -replace '-', '') } finally { $sha.Dispose() }
}
# esta en Biblioteca? (mismo tamano y mismo contenido)
function EnBiblioteca($tam, $obtenerHuella) {
    if (-not $porTam.ContainsKey($tam)) { return $false }
    $h = & $obtenerHuella
    foreach ($b in $porTam[$tam]) { if ((Huella $b) -eq $h) { return $true } }
    return $false
}

$faltan = New-Object System.Collections.Generic.List[object]
$resumen = @()
foreach ($c in $carpetas) {
    if (-not (Test-Path -LiteralPath $c)) { continue }
    Write-Host "Revisando $c ..." -ForegroundColor Cyan
    $si = 0; $no = 0; $gbNo = 0.0
    foreach ($f in Get-ChildItem -LiteralPath $c -Recurse -File -Force -ErrorAction SilentlyContinue) {
        if ($f.Extension -eq '.zip') {
            try {
                $z = [IO.Compression.ZipFile]::OpenRead($f.FullName)
                foreach ($e in $z.Entries) {
                    if ($e.Name -notmatch $medios -or $e.Length -eq 0) { continue }
                    $ok = EnBiblioteca $e.Length { $s = $e.Open(); try { HuellaStream $s } finally { $s.Dispose() } }
                    if ($ok) { $si++ } else { $no++; $gbNo += $e.Length / 1GB; $faltan.Add([pscustomobject]@{ Carpeta = $c; Archivo = "$($f.Name) > $($e.FullName)"; MB = [math]::Round($e.Length / 1MB, 1) }) }
                }
                $z.Dispose()
            } catch { $faltan.Add([pscustomobject]@{ Carpeta = $c; Archivo = "$($f.Name) (no se pudo abrir el zip)"; MB = [math]::Round($f.Length / 1MB, 1) }) }
            continue
        }
        if ($f.Name -notmatch $medios) { continue }
        $ruta = $f.FullName
        if (EnBiblioteca $f.Length { Huella $ruta }) { $si++ } else { $no++; $gbNo += $f.Length / 1GB; $faltan.Add([pscustomobject]@{ Carpeta = $c; Archivo = $f.FullName.Substring($c.Length + 1); MB = [math]::Round($f.Length / 1MB, 1) }) }
    }
    $resumen += [pscustomobject]@{ Carpeta = Split-Path $c -Leaf; 'Ya en Biblioteca' = $si; 'NO estan' = $no; 'GB que faltan' = [math]::Round($gbNo, 1) }
}

$csv = Join-Path ([Environment]::GetFolderPath('Desktop')) ("restos_que_faltan_{0}.csv" -f (Get-Date -Format 'yyyyMMdd_HHmm'))
$faltan | Export-Csv -Path $csv -NoTypeInformation -Encoding UTF8 -Delimiter ';'
Write-Host ''
Write-Host ('{0,-28} {1,17} {2,9} {3,14}' -f 'Carpeta', 'Ya en Biblioteca', 'NO estan', 'GB que faltan')
foreach ($r in $resumen) { Write-Host ('{0,-28} {1,17} {2,9} {3,14}' -f $r.Carpeta, $r.'Ya en Biblioteca', $r.'NO estan', $r.'GB que faltan') }
Write-Host "Lista de los que NO estan en Biblioteca: $csv" -ForegroundColor Yellow
Write-Host 'No se borro ni se movio nada.'
