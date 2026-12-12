# Sr. Plex Fotos - revisar y regenerar las miniaturas que faltan (sobre todo de videos).
#
# 1. Pide a Immich la miniatura de cada video (o de todo, si eliges) y cuenta cuales no existen.
# 2. Le pide a Immich que vuelva a generar SOLO esas.
# 3. Espera un poco, vuelve a revisar y, si siguen fallando, muestra el error de Immich.
#
# Uso (PowerShell en el PC de Plex):
#   irm https://raw.githubusercontent.com/cverrijzer-prog/chile-en-vivo/refs/heads/fotos/revisar-miniaturas.ps1 | iex

$ErrorActionPreference = 'Stop'
trap { Write-Host "Error en la linea $($_.InvocationInfo.ScriptLineNumber): $($_.Exception.Message)" -ForegroundColor Red; Write-Host "   $($_.InvocationInfo.Line.Trim())"; break }
$base = 'http://localhost:2283/api'
function Paso($t) { Write-Host "`n== $t" -ForegroundColor Cyan }

Write-Host 'Sr. Plex Fotos - revisar miniaturas' -ForegroundColor Green
$clave = (Read-Host 'Pega la clave API de Immich (Ajustes de cuenta -> Claves API)').Trim()
$cab = @{ 'x-api-key' = $clave }
$soloVideos = (Read-Host 'Revisar solo VIDEOS (Enter) o TODO (escribe T)').Trim().ToUpper() -ne 'T'

function Pedir($metodo, $ruta, $cuerpo) {
    $p = @{ Method = $metodo; Uri = "$base$ruta"; Headers = $cab }
    if ($cuerpo -ne $null) {
        $json = $cuerpo | ConvertTo-Json -Depth 6 -Compress
        $p.ContentType = 'application/json; charset=utf-8'
        $p.Body = [Text.Encoding]::UTF8.GetBytes($json)
    }
    Invoke-RestMethod @p
}
function TieneMiniatura($id) {
    try {
        $r = Invoke-WebRequest -Uri "$base/assets/$id/thumbnail?size=thumbnail" -Headers $cab -UseBasicParsing -TimeoutSec 30
        return ($r.StatusCode -eq 200 -and $r.RawContentLength -gt 100)
    } catch { return $false }
}

try { $yo = Pedir 'GET' '/users/me' $null; Write-Host "Conectado como $($yo.name)" }
catch { Write-Host 'No pude entrar a Immich con esa clave (o Immich no esta funcionando).' -ForegroundColor Red; return }

# ------------------------------------------------------------------ 1. lista
Paso 'Leyendo la biblioteca'
$ids = New-Object System.Collections.Generic.List[string]
$nombres = @{}
$pagina = 1
while ($pagina) {
    $cuerpo = @{ page = [int]$pagina; size = 1000 }
    if ($soloVideos) { $cuerpo.type = 'VIDEO' }
    $r = Pedir 'POST' '/search/metadata' $cuerpo
    foreach ($a in $r.assets.items) { [void]$ids.Add([string]$a.id); $nombres[[string]$a.id] = [string]$a.originalPath }
    Write-Progress -Activity 'Leyendo Immich' -Status "$($ids.Count)"
    $pagina = $r.assets.nextPage
}
Write-Progress -Activity 'Leyendo Immich' -Completed
Write-Host "A revisar: $($ids.Count)"

# ------------------------------------------------------------------ 2. revisar
Paso 'Revisando miniaturas (unos minutos)'
$faltan = New-Object System.Collections.Generic.List[string]
$n = 0
foreach ($id in $ids) {
    $n++
    if ($n % 25 -eq 0) { Write-Progress -Activity 'Revisando' -Status "$n de $($ids.Count) - faltan $($faltan.Count)" -PercentComplete ([int](100 * $n / $ids.Count)) }
    if (-not (TieneMiniatura $id)) { [void]$faltan.Add($id) }
}
Write-Progress -Activity 'Revisando' -Completed
Write-Host "Sin miniatura: $($faltan.Count) de $($ids.Count)" -ForegroundColor $(if ($faltan.Count) { 'Yellow' } else { 'Green' })
if (-not $faltan.Count) { Write-Host 'Immich tiene todas las miniaturas. Si en la app se ven grises, avisale a Claude.'; return }

$sello = Get-Date -Format 'yyyyMMdd_HHmm'
$csv = Join-Path ([Environment]::GetFolderPath('Desktop')) "sin_miniatura_$sello.csv"
($faltan | ForEach-Object { "$_;$($nombres[$_])" }) | Set-Content -Path $csv -Encoding UTF8
Write-Host "Lista: $csv"

# ------------------------------------------------------------------ 3. regenerar
Paso 'Pidiendo a Immich que las genere de nuevo'
$lista = $faltan.ToArray()
for ($j = 0; $j -lt $lista.Count; $j += 200) {
    [string[]]$parte = @($lista[$j..([Math]::Min($j + 199, $lista.Count - 1))])
    try { Pedir 'POST' '/assets/jobs' @{ assetIds = $parte; name = 'regenerate-thumbnail' } | Out-Null }
    catch { Write-Host "  Immich no acepto el pedido: $($_.Exception.Message)" -ForegroundColor Yellow }
}
$espera = [Math]::Min(600, [Math]::Max(60, $lista.Count * 2))
Write-Host "Esperando $espera segundos a que Immich trabaje..."
Start-Sleep $espera

# ------------------------------------------------------------------ 4. revisar de nuevo
Paso 'Revisando otra vez'
$siguen = New-Object System.Collections.Generic.List[string]
foreach ($id in $lista) { if (-not (TieneMiniatura $id)) { [void]$siguen.Add($id) } }
Write-Host "Arregladas: $($lista.Count - $siguen.Count)   Siguen sin miniatura: $($siguen.Count)" -ForegroundColor Green
if ($siguen.Count) {
    Write-Host "`nEjemplos de las que siguen fallando:"
    $siguen | Select-Object -First 5 | ForEach-Object { Write-Host "   $($nombres[$_])" }
    Write-Host "`nUltimos errores de Immich sobre miniaturas:" -ForegroundColor Yellow
    try {
        docker logs immich_server --since 15m 2>&1 | Select-String -Pattern 'thumbnail|ffmpeg|ffprobe' |
            Where-Object { $_ -match 'error|fail|Error' } | Select-Object -Last 12 | ForEach-Object { Write-Host "   $_" }
    } catch { Write-Host '   (no pude leer los registros de Docker)' }
    Write-Host "`nSi Immich todavia estaba trabajando, vuelve a correr el script en un rato. Si no, mandale esta pantalla a Claude."
}
