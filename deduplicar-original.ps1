# Sr. Plex Fotos - descarta duplicados conservando la ORIGINAL de cada grupo.
# Criterio: 1) no WhatsApp  2) la de tus carpetas de J:\ antes que la subida desde un iPhone
#           3) fecha de captura mas antigua  4) mayor resolucion  5) archivo mas grande
# Primero muestra el plan y guarda un informe en el Escritorio; solo mueve si confirmas.
# Los descartados de J:\ se MUEVEN a J:\_Duplicados (misma estructura de carpetas), no se borran.
# Los descartados subidos desde un iPhone (J:\Immich, los administra Immich) van a la PAPELERA de Immich
# (30 dias para recuperarlos). Immich deja de mostrarlos y no los vuelve a importar.

$ErrorActionPreference = 'Stop'
$base = 'http://127.0.0.1:2283/api'
$disco = 'J:\'
$destino = 'J:\_Duplicados'
Write-Host "Crea una clave en Immich: tu circulo de usuario > Ajustes de cuenta > Claves API > Nueva clave" -ForegroundColor Cyan
$clave = Read-Host 'Pega aqui la clave API'
$h = @{ 'x-api-key' = $clave.Trim(); 'Accept' = 'application/json' }

Write-Host "Leyendo grupos de duplicados..."
# (PowerShell 5 devuelve la lista JSON como un solo objeto: se "desenrolla" con ForEach-Object)
$grupos = @(Invoke-RestMethod "$base/duplicates" -Headers $h | ForEach-Object { $_ })
Write-Host ("Grupos encontrados: {0}" -f $grupos.Count)

function EsSubida($a) { return ([string]$a.originalPath) -match '^/(data|usr/src/app/upload)/' }
# "_recuperado" marca una foto DISTINTA que comparte nombre con otra: no se quita, para que no cuente como "mismo nombre"
function Base($a) { return ([IO.Path]::GetFileNameWithoutExtension([string]$a.originalFileName)).ToLower() }
function BaseSinRec($a) { return (Base $a) -replace '_recuperado\d*$', '' }
function EsWhatsApp($a) { return ($a.originalFileName -match '(?i)(-WA\d+|whatsapp)') -or ($a.originalPath -match '(?i)whatsapp') }
function Fecha($a) {
    $t = $null
    if ($a.exifInfo -and $a.exifInfo.dateTimeOriginal) { $t = $a.exifInfo.dateTimeOriginal }
    elseif ($a.fileCreatedAt) { $t = $a.fileCreatedAt }
    elseif ($a.localDateTime) { $t = $a.localDateTime }
    try { return [datetime]::Parse([string]$t, [Globalization.CultureInfo]::InvariantCulture) } catch { return [datetime]::MaxValue }
}
function Pixeles($a) { if ($a.exifInfo) { return [double]($a.exifInfo.exifImageWidth) * [double]($a.exifInfo.exifImageHeight) } else { return 0 } }
function Tamano($a) { if ($a.exifInfo -and $a.exifInfo.fileSizeInByte) { return [double]$a.exifInfo.fileSizeInByte } else { return 0 } }

$informe = New-Object System.Collections.Generic.List[object]
$descartar = New-Object System.Collections.Generic.List[string]
$aPapelera = New-Object System.Collections.Generic.List[string]
$dudosos = New-Object System.Collections.Generic.List[object]
foreach ($g in $grupos) {
    $activos = @($g.assets | Where-Object { -not $_.isTrashed })
    if ($activos.Count -lt 2) { continue }
    if ($activos.Count -gt 20) { Write-Host ("  Grupo raro con {0} archivos: se omite por seguridad" -f $activos.Count) -ForegroundColor DarkYellow; continue }
    $orden = $activos | Sort-Object `
        @{ Expression = { if (EsWhatsApp $_) { 1 } else { 0 } } }, `
        @{ Expression = { if (EsSubida $_) { 1 } else { 0 } } }, `
        @{ Expression = { Fecha $_ } }, `
        @{ Expression = { Pixeles $_ }; Descending = $true }, `
        @{ Expression = { Tamano $_ }; Descending = $true }
    $queda = $orden[0]
    foreach ($a in $orden | Select-Object -Skip 1) {
        # Seguro: mismo nombre, misma fecha y hora, copia de WhatsApp, copia de Google sin fecha,
        # o copia RemoteMediaFile de la app del dron cuando se conserva la original DJI_.
        # Dudoso (no se toca, queda en una lista para revisar a mano): capturas PNG con otro nombre,
        # o nombre y fecha distintos (pueden ser fotos parecidas pero diferentes).
        $fq = (Fecha $queda).ToString('yyyy-MM-dd HH:mm'); $fa = (Fecha $a).ToString('yyyy-MM-dd HH:mm')
        $mismoNombre = (Base $queda) -eq (Base $a)
        $png = ([string]$a.originalFileName) -match '(?i)\.png$'
        # copia que genera la app del dron en el celular (RemoteMediaFile_...) de una foto original DJI_...
        $copiaDron = ([string]$queda.originalFileName -match '^(?i)DJI_') -and ([string]$a.originalFileName -match '^(?i)RemoteMediaFile_')
        # foto.jpg y foto_recuperado.jpg: es copia comprimida solo si la descartada pesa menos del 60 % de la que queda
        # (si pesan parecido son fotos distintas con el mismo nombre, como las del dron: dudoso)
        $copiaComprimida = (-not $mismoNombre) -and ((BaseSinRec $queda) -eq (BaseSinRec $a)) -and
            ((Tamano $a) -gt 0) -and ((Tamano $a) -lt 0.6 * (Tamano $queda))
        $parRecuperado = (-not $mismoNombre) -and ((BaseSinRec $queda) -eq (BaseSinRec $a))
        # (en PowerShell -and y -or tienen la misma prioridad: todo va con parentesis)
        $generico = (-not $png) -and (($fq -eq $fa) -or (EsWhatsApp $a) -or ([string]$a.originalPath -match 'date-unknown'))
        $seguro = $mismoNombre -or $copiaDron -or $copiaComprimida -or ((-not $parRecuperado) -and $generico)
        if ($seguro) {
            if (EsSubida $a) { $aPapelera.Add([string]$a.id) } else { $descartar.Add([string]$a.originalPath) }
        }
        $fila = [pscustomobject]@{
            Conserva = $queda.originalPath; FechaConserva = $fq
            Descarta = $a.originalPath;     FechaDescarta = $fa
            Destino = $(if (-not $seguro) { 'NO SE TOCA (dudoso)' } elseif (EsSubida $a) { 'Papelera de Immich' } else { 'J:\_Duplicados' })
        }
        if ($seguro) { $informe.Add($fila) } else { $dudosos.Add($fila) }
    }
}
$csv = Join-Path ([Environment]::GetFolderPath('Desktop')) ("duplicados_plan_{0}.csv" -f (Get-Date -Format 'yyyyMMdd_HHmm'))
$informe | Export-Csv -Path $csv -NoTypeInformation -Encoding UTF8 -Delimiter ';'
$csvDudosos = $csv -replace 'duplicados_plan_', 'duplicados_DUDOSOS_'
$dudosos | Export-Csv -Path $csvDudosos -NoTypeInformation -Encoding UTF8 -Delimiter ';'
Write-Host ""
Write-Host ("Dudosos que NO se tocan (revisalos a mano en Immich): {0}  -> $csvDudosos" -f $dudosos.Count) -ForegroundColor Cyan
Write-Host ("Se conservaria 1 por grupo: {0} archivos de J:\ se moverian a $destino y {1} subidos desde iPhone irian a la Papelera de Immich" -f $descartar.Count, $aPapelera.Count) -ForegroundColor Yellow
Write-Host "Informe con el detalle (abrelo en Excel): $csv"
$informe | Select-Object -First 8 | Format-Table -AutoSize | Out-String -Width 220 | Write-Host
$r = Read-Host 'Escribe SI para hacerlo (cualquier otra cosa cancela)'
if ($r -ne 'SI') { Write-Host 'Cancelado. No se toco nada.'; return }

# 1) Que Immich no vuelva a importar la carpeta _Duplicados
$libs = @(Invoke-RestMethod "$base/libraries" -Headers $h | ForEach-Object { $_ })
foreach ($l in $libs) {
    $pat = @($l.exclusionPatterns)
    if ($pat -notcontains '**/_Duplicados/**') {
        $cuerpo = @{ exclusionPatterns = @($pat + '**/_Duplicados/**') } | ConvertTo-Json -Compress
        Invoke-RestMethod "$base/libraries/$($l.id)" -Method Put -Headers $h -Body $cuerpo -ContentType 'application/json' | Out-Null
    }
}

# 2) Mover los archivos (se conserva la estructura de carpetas)
$movidos = 0; $fallos = New-Object System.Collections.Generic.List[string]
$registro = Join-Path $destino ("_movidos_{0}.csv" -f (Get-Date -Format 'yyyyMMdd_HHmm'))
New-Item -ItemType Directory -Force -Path $destino | Out-Null
"Origen;Destino" | Set-Content -Path $registro -Encoding UTF8
foreach ($ruta in $descartar) {
    $rel = ($ruta -replace '^/mnt/fotos/?', '') -replace '/', '\'
    $src = Join-Path $disco $rel
    $dst = Join-Path $destino $rel
    try {
        if (-not (Test-Path -LiteralPath $src)) { throw 'no existe' }
        New-Item -ItemType Directory -Force -Path (Split-Path $dst -Parent) | Out-Null
        if (Test-Path -LiteralPath $dst) { $dst = $dst -replace '(\.[^.\\]+)$', ("_" + [guid]::NewGuid().ToString('N').Substring(0,6) + '$1') }
        Move-Item -LiteralPath $src -Destination $dst
        Add-Content -Path $registro -Value ("{0};{1}" -f $src, $dst) -Encoding UTF8
        $movidos++
        if ($movidos % 500 -eq 0) { Write-Host ("  Movidos: {0} de {1}" -f $movidos, $descartar.Count) }
    } catch { $fallos.Add("$src ($($_.Exception.Message))") }
}
Write-Host ("Movidos: {0}. Con problema: {1}" -f $movidos, $fallos.Count) -ForegroundColor Green
if ($fallos.Count -gt 0) { $fallos | Select-Object -First 10 | ForEach-Object { Write-Host "  $_" } }
Write-Host "Registro de lo movido (sirve para devolverlos): $registro"

# 2b) Los subidos desde iPhone: a la Papelera de Immich (se recuperan durante 30 dias)
for ($j = 0; $j -lt $aPapelera.Count; $j += 200) {
    $parte = @($aPapelera[$j..([Math]::Min($j + 199, $aPapelera.Count - 1))])
    $cuerpo = [Text.Encoding]::UTF8.GetBytes((@{ ids = $parte; force = $false } | ConvertTo-Json -Compress))
    try { Invoke-RestMethod "$base/assets" -Method Delete -Headers $h -Body $cuerpo -ContentType 'application/json; charset=utf-8' | Out-Null }
    catch { Write-Host "  Immich no acepto mandar a la Papelera: $($_.Exception.Message)" -ForegroundColor Yellow }
}
if ($aPapelera.Count) { Write-Host ("A la Papelera de Immich: {0} (se recuperan durante 30 dias)" -f $aPapelera.Count) -ForegroundColor Green }

# 3) Reescanear para que Immich quite los que ya no estan
foreach ($l in $libs) { try { Invoke-RestMethod "$base/libraries/$($l.id)/scan" -Method Post -Headers $h | Out-Null } catch {} }
Write-Host "Immich esta reescaneando: en unos minutos dejaran de aparecer (si quedan en la Papelera como 'sin conexion', puedes vaciarla sin miedo: los archivos ya estan en J:\_Duplicados)." -ForegroundColor Cyan
