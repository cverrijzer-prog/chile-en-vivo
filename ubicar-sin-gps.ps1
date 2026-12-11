# Sr. Plex Fotos - completar la ubicacion de fotos y videos que no traen GPS.
#
# A cada foto sin GPS le busca la foto CON GPS mas cercana en el tiempo (por defecto, hasta 2 horas de diferencia)
# y le asigna esa ubicacion. Si antes y despues hay fotos con GPS en lugares muy distintos (viaje en camino),
# no adivina y la deja sin ubicar.
#
# - Solo cambia la base de datos de Immich: los archivos originales de J:\ no se tocan.
# - Primero muestra el plan en un CSV en el Escritorio y pide confirmacion.
# - Antes de aplicar a todas, prueba con una sola para confirmar que Immich calcula el lugar.
#
# Uso (PowerShell en el PC de Plex):
#   irm https://raw.githubusercontent.com/cverrijzer-prog/chile-en-vivo/refs/heads/fotos/ubicar-sin-gps.ps1 | iex
# Para cambiar la ventana de tiempo, antes del comando escribe por ejemplo:  $Horas = 3; $KmMaximo = 30

if (-not $Horas) { $Horas = 2 }
if (-not $KmMaximo) { $KmMaximo = 25 }

$ErrorActionPreference = 'Stop'
trap { Write-Host "Error en la linea $($_.InvocationInfo.ScriptLineNumber): $($_.Exception.Message)" -ForegroundColor Red; Write-Host "   $($_.InvocationInfo.Line.Trim())"; break }
$base = 'http://localhost:2283/api'
function Paso($t) { Write-Host "`n== $t" -ForegroundColor Cyan }

Write-Host 'Sr. Plex Fotos - ubicar fotos sin GPS' -ForegroundColor Green
Write-Host "Ventana: $Horas horas. Si antes y despues hay lugares a mas de $KmMaximo km, no se ubica."
$clave = (Read-Host 'Pega la clave API de Immich (Ajustes de cuenta -> Claves API)').Trim()
$cab = @{ 'x-api-key' = $clave }

function Pedir($metodo, $ruta, $cuerpo) {
    $p = @{ Method = $metodo; Uri = "$base$ruta"; Headers = $cab }
    if ($cuerpo -ne $null) {
        $json = $cuerpo | ConvertTo-Json -Depth 6 -Compress
        $p.ContentType = 'application/json; charset=utf-8'
        $p.Body = [Text.Encoding]::UTF8.GetBytes($json)
    }
    Invoke-RestMethod @p
}

function AUtc($v) {
    if ($v -is [datetime]) { return $v.ToUniversalTime() }
    return [DateTimeOffset]::Parse([string]$v, [Globalization.CultureInfo]::InvariantCulture).UtcDateTime
}

function Km($lat1, $lon1, $lat2, $lon2) {
    $r = [Math]::PI / 180
    $dLat = ($lat2 - $lat1) * $r; $dLon = ($lon2 - $lon1) * $r
    $a = [Math]::Sin($dLat / 2) * [Math]::Sin($dLat / 2) +
         [Math]::Cos($lat1 * $r) * [Math]::Cos($lat2 * $r) * [Math]::Sin($dLon / 2) * [Math]::Sin($dLon / 2)
    return 6371 * 2 * [Math]::Atan2([Math]::Sqrt($a), [Math]::Sqrt(1 - $a))
}

try { $yo = Pedir 'GET' '/users/me' $null; Write-Host "Conectado como $($yo.name)" }
catch { Write-Host 'No pude entrar a Immich con esa clave (o Immich no esta funcionando).' -ForegroundColor Red; return }

# ------------------------------------------------------------------ 1. leer toda la biblioteca
Paso 'Leyendo la biblioteca (tarda un par de minutos)'
$todos = New-Object System.Collections.Generic.List[object]
$pagina = 1
while ($pagina) {
    $r = Pedir 'POST' '/search/metadata' @{ page = [int]$pagina; size = 1000; withExif = $true }
    $r.assets.items | ForEach-Object { $todos.Add($_) }
    Write-Progress -Activity 'Leyendo Immich' -Status "$($todos.Count) fotos y videos"
    $pagina = $r.assets.nextPage
}
Write-Progress -Activity 'Leyendo Immich' -Completed

$con = New-Object System.Collections.Generic.List[object]
$sin = New-Object System.Collections.Generic.List[object]
foreach ($a in $todos) {
    $e = $a.exifInfo
    try { $t = AUtc $a.fileCreatedAt } catch { continue }
    $item = New-Object PSObject
    $item | Add-Member NoteProperty A $a
    $item | Add-Member NoteProperty T ([long]$t.Ticks)
    if ($e -and $e.latitude -ne $null -and $e.longitude -ne $null -and ([double]$e.latitude -ne 0 -or [double]$e.longitude -ne 0)) { $con.Add($item) }
    else { $sin.Add($item) }
}
$pct = if ($todos.Count) { [int](100 * $con.Count / $todos.Count) } else { 0 }
Write-Host "Total: $($todos.Count)   Con GPS: $($con.Count) ($pct%)   Sin GPS: $($sin.Count)"
if (-not $con.Count) { Write-Host 'No hay fotos con GPS para usar de referencia.' -ForegroundColor Red; return }

# ------------------------------------------------------------------ 2. armar el plan
Paso 'Buscando, para cada foto sin GPS, la foto con GPS mas cercana en el tiempo'
$gps = @($con | Sort-Object T)
$ticks = [long[]]@($gps | ForEach-Object { $_.T })
$ventana = [TimeSpan]::FromHours($Horas).Ticks
$plan = New-Object System.Collections.Generic.List[object]
$ambiguas = 0; $lejos = 0; $n = 0
foreach ($s in $sin) {
    $n++
    if ($n % 500 -eq 0) { Write-Progress -Activity 'Armando el plan' -PercentComplete ([int](100 * $n / $sin.Count)) }
    $i = [Array]::BinarySearch($ticks, $s.T)
    if ($i -lt 0) { $i = -bnot $i }
    $antes = if ($i -gt 0) { $gps[$i - 1] } else { $null }
    $despues = if ($i -lt $gps.Count) { $gps[$i] } else { $null }
    $dA = if ($antes) { [Math]::Abs($s.T - $antes.T) } else { [long]::MaxValue }
    $dD = if ($despues) { [Math]::Abs($despues.T - $s.T) } else { [long]::MaxValue }
    $ref = if ($dA -le $dD) { $antes } else { $despues }
    $dif = [Math]::Min($dA, $dD)
    if ($dif -gt $ventana) { $lejos++; continue }
    if ($dA -le $ventana -and $dD -le $ventana) {
        $d = Km $antes.A.exifInfo.latitude $antes.A.exifInfo.longitude $despues.A.exifInfo.latitude $despues.A.exifInfo.longitude
        if ($d -gt $KmMaximo) { $ambiguas++; continue }
    }
    $re = $ref.A.exifInfo
    $lugar = (@($re.city, $re.state, $re.country) | Where-Object { $_ }) -join ', '
    $nombre = [string]$s.A.originalFileName
    $wa = ''
    if ($nombre -match '-WA\d+' -or [string]$s.A.originalPath -match 'WhatsApp') { $wa = 'si' }
    $fecha = (New-Object DateTime $s.T, ([DateTimeKind]::Utc)).ToLocalTime().ToString('yyyy-MM-dd HH:mm')
    $minutos = [int]([TimeSpan]::FromTicks($dif).TotalMinutes)
    $fila = New-Object PSObject
    $fila | Add-Member NoteProperty Archivo $nombre
    $fila | Add-Member NoteProperty Fecha $fecha
    $fila | Add-Member NoteProperty Lugar $lugar
    $fila | Add-Member NoteProperty Minutos $minutos
    $fila | Add-Member NoteProperty Referencia ([string]$ref.A.originalFileName)
    $fila | Add-Member NoteProperty WhatsApp $wa
    $fila | Add-Member NoteProperty Ruta ([string]$s.A.originalPath)
    $fila | Add-Member NoteProperty Id ([string]$s.A.id)
    $fila | Add-Member NoteProperty Latitud ([double]$re.latitude)
    $fila | Add-Member NoteProperty Longitud ([double]$re.longitude)
    $plan.Add($fila)
}
Write-Progress -Activity 'Armando el plan' -Completed

Write-Host "Se pueden ubicar: $($plan.Count)" -ForegroundColor Green
Write-Host "Sin foto con GPS a menos de $Horas horas: $lejos"
Write-Host "Dudosas (en camino entre dos lugares), no se tocan: $ambiguas"
if (-not $plan.Count) { return }

$sello = Get-Date -Format 'yyyyMMdd_HHmm'
$csv = Join-Path ([Environment]::GetFolderPath('Desktop')) "ubicaciones_plan_$sello.csv"
$plan | Export-Csv $csv -NoTypeInformation -Encoding UTF8 -Delimiter ';'
Write-Host "`nPlan guardado en: $csv (se abre con Excel)"
Write-Host "`nLugares que mas reciben fotos:"
$plan | Group-Object Lugar | Sort-Object Count -Descending | Select-Object -First 15 |
    ForEach-Object { Write-Host ('   {0,6}  {1}' -f $_.Count, $_.Name) }

# ------------------------------------------------------------------ 3. prueba con una sola
Paso 'Prueba con una foto'
$prueba = $plan[0]
Write-Host "Ubicando $($prueba.Archivo) en $($prueba.Lugar)..."
Pedir 'PUT' '/assets' @{ ids = @($prueba.Id); latitude = $prueba.Latitud; longitude = $prueba.Longitud } | Out-Null
$ciudad = $null
for ($k = 0; $k -lt 18 -and -not $ciudad; $k++) {
    Start-Sleep 5
    $a = Pedir 'GET' "/assets/$($prueba.Id)" $null
    $ciudad = $a.exifInfo.city
}
if (-not $ciudad) {
    Write-Host 'Immich guardo las coordenadas pero no calculo el lugar (ciudad) en 90 segundos.' -ForegroundColor Yellow
    Write-Host 'No sigo con el resto. Mandale una captura de esto a Claude.'
    return
}
Write-Host "Funciona: Immich la dejo en $ciudad." -ForegroundColor Green

# ------------------------------------------------------------------ 4. aplicar
$resto = @($plan | Select-Object -Skip 1)
Write-Host "`nRevisa el CSV si quieres. Para ubicar las otras $($resto.Count) escribe SI y Enter (cualquier otra cosa cancela)."
if ((Read-Host 'Respuesta') -ne 'SI') { Write-Host 'Cancelado. Solo quedo ubicada la foto de prueba.'; return }

Paso 'Ubicando'
$grupos = $resto | Group-Object { '{0};{1}' -f $_.Latitud, $_.Longitud }
$hechas = 0; $fallas = 0; $g = 0
foreach ($gr in $grupos) {
    $g++
    $ids = @($gr.Group | ForEach-Object { $_.Id })
    $lat = $gr.Group[0].Latitud; $lon = $gr.Group[0].Longitud
    for ($j = 0; $j -lt $ids.Count; $j += 200) {
        $parte = @($ids[$j..([Math]::Min($j + 199, $ids.Count - 1))])
        try { Pedir 'PUT' '/assets' @{ ids = $parte; latitude = $lat; longitude = $lon } | Out-Null; $hechas += $parte.Count }
        catch { $fallas += $parte.Count; Write-Host "  error: $($_.Exception.Message)" -ForegroundColor Yellow }
    }
    Write-Progress -Activity 'Ubicando' -Status "$hechas listas" -PercentComplete ([int](100 * $g / $grupos.Count))
}
Write-Progress -Activity 'Ubicando' -Completed
$hecho = Join-Path ([Environment]::GetFolderPath('Desktop')) "ubicaciones_aplicadas_$sello.csv"
$plan | Export-Csv $hecho -NoTypeInformation -Encoding UTF8 -Delimiter ';'
Write-Host "`nListo: $($hechas + 1) ubicadas, $fallas con problemas." -ForegroundColor Green
Write-Host "Registro: $hecho"
Write-Host 'Immich termina de calcular los lugares en segundo plano (puede tardar unos minutos). Despues revisa Lugares en la app.'
