# Sr. Plex Fotos - descarta duplicados conservando la ORIGINAL de cada grupo.
# Criterio: 1) no WhatsApp  2) fecha de captura mas antigua  3) mayor resolucion  4) archivo mas grande
# Primero muestra el plan y guarda un informe en el Escritorio; solo descarta si confirmas.
# Lo descartado va a la Papelera de Immich (se puede restaurar por 30 dias).

$ErrorActionPreference = 'Stop'
$base = 'http://127.0.0.1:2283/api'
Write-Host "Crea una clave en Immich: tu circulo de usuario > Ajustes de cuenta > Claves API > Nueva clave" -ForegroundColor Cyan
$clave = Read-Host 'Pega aqui la clave API'
$h = @{ 'x-api-key' = $clave.Trim(); 'Accept' = 'application/json' }

Write-Host "Leyendo grupos de duplicados..."
$grupos = @(Invoke-RestMethod "$base/duplicates" -Headers $h)
Write-Host ("Grupos encontrados: {0}" -f $grupos.Count)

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
foreach ($g in $grupos) {
    $activos = @($g.assets | Where-Object { -not $_.isTrashed })
    if ($activos.Count -lt 2) { continue }
    $orden = $activos | Sort-Object `
        @{ Expression = { if (EsWhatsApp $_) { 1 } else { 0 } } }, `
        @{ Expression = { Fecha $_ } }, `
        @{ Expression = { Pixeles $_ }; Descending = $true }, `
        @{ Expression = { Tamano $_ }; Descending = $true }
    $queda = $orden[0]
    foreach ($a in $orden | Select-Object -Skip 1) {
        $descartar.Add($a.id)
        $informe.Add([pscustomobject]@{
            Conserva = $queda.originalPath; FechaConserva = (Fecha $queda).ToString('yyyy-MM-dd HH:mm')
            Descarta = $a.originalPath;     FechaDescarta = (Fecha $a).ToString('yyyy-MM-dd HH:mm')
        })
    }
}
$csv = Join-Path ([Environment]::GetFolderPath('Desktop')) ("duplicados_plan_{0}.csv" -f (Get-Date -Format 'yyyyMMdd_HHmm'))
$informe | Export-Csv -Path $csv -NoTypeInformation -Encoding UTF8 -Delimiter ';'
Write-Host ""
Write-Host ("Se conservaria 1 por grupo y se descartarian {0} archivos." -f $descartar.Count) -ForegroundColor Yellow
Write-Host "Informe con el detalle (abrelo en Excel): $csv"
$informe | Select-Object -First 8 | Format-Table -AutoSize | Out-String -Width 220 | Write-Host
$r = Read-Host 'Escribe SI para mandarlos a la Papelera de Immich (cualquier otra cosa cancela)'
if ($r -ne 'SI') { Write-Host 'Cancelado. No se toco nada.'; return }

$hecho = 0
for ($i = 0; $i -lt $descartar.Count; $i += 500) {
    $lote = $descartar.GetRange($i, [Math]::Min(500, $descartar.Count - $i))
    $cuerpo = @{ ids = @($lote); force = $false } | ConvertTo-Json -Compress
    Invoke-RestMethod "$base/assets" -Method Delete -Headers $h -Body $cuerpo -ContentType 'application/json' | Out-Null
    $hecho += $lote.Count
    Write-Host ("  Enviados a la papelera: {0} de {1}" -f $hecho, $descartar.Count)
}
Write-Host "Listo. Revisa la Papelera de Immich; desde ahi puedes restaurar durante 30 dias." -ForegroundColor Green
