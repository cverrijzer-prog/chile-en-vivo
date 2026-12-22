# Sr. Plex Fotos - borrar las fotos y videos marcados en Immich.
#
# 1. En Immich (iPhone, PC o web) agregas lo que quieras borrar al album "Para borrar".
# 2. Ejecutas este script en el PC de Plex:
#      irm https://raw.githubusercontent.com/cverrijzer-prog/chile-en-vivo/refs/heads/fotos/borrar-marcadas.ps1 | iex
# 3. Muestra la lista, pide SI, y:
#    - las de tus carpetas de J:\ las MUEVE a J:\_Para_borrar (misma estructura de carpetas) y las saca de Immich;
#    - las subidas desde un iPhone (J:\Immich, las administra Immich) las manda a la PAPELERA de Immich:
#      quedan 30 dias y se pueden recuperar desde la Papelera.
#    Tambien incluye el video de las Live Photos.
# 4. Revisas J:\_Para_borrar y la borras tu cuando estes seguro.
#
# Nunca borra nada de J:\ por su cuenta. Las fotos de otro usuario no se tocan: que las borre esa persona.

$ErrorActionPreference = 'Stop'
trap { Write-Host "Error en la linea $($_.InvocationInfo.ScriptLineNumber): $($_.Exception.Message)" -ForegroundColor Red; Write-Host "   $($_.InvocationInfo.Line.Trim())"; break }
$base = 'http://localhost:2283/api'
$disco = 'J:\'
$destino = 'J:\_Para_borrar'
$nombreAlbum = 'Para borrar'
function Paso($t) { Write-Host "`n== $t" -ForegroundColor Cyan }

Write-Host 'Sr. Plex Fotos - borrar lo marcado en el album "Para borrar"' -ForegroundColor Green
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
function EsSubida($ruta) { return $ruta -match '^/(data|usr/src/app/upload)/' }
function RutaWindows($ruta) {
    if ($ruta -notmatch '^/mnt/fotos/') { return $null }
    return Join-Path $disco ((($ruta -replace '^/mnt/fotos/?', '') -replace '/', '\'))
}

try { $yo = Pedir 'GET' '/users/me' $null; Write-Host "Conectado como $($yo.name)" }
catch { Write-Host 'No pude entrar a Immich con esa clave (o Immich no esta funcionando).' -ForegroundColor Red; return }

# ------------------------------------------------------------------ 1. el album
$album = @(Pedir 'GET' '/albums' $null | ForEach-Object { $_ }) | Where-Object { $_.albumName -eq $nombreAlbum } | Select-Object -First 1
if (-not $album) {
    Pedir 'POST' '/albums' @{ albumName = $nombreAlbum; description = 'Lo que se agregue aqui se mueve a J:\_Para_borrar con el script borrar-marcadas.ps1' } | Out-Null
    Write-Host "`nCree el album `"$nombreAlbum`" en Immich. Agrega ahi lo que quieras borrar y vuelve a ejecutar este script." -ForegroundColor Yellow
    return
}
$encontrados = New-Object System.Collections.Generic.List[object]
try {
    $pagina = 1
    while ($pagina) {
        $r = Pedir 'POST' '/search/metadata' @{ albumIds = @($album.id); page = [int]$pagina; size = 1000 }
        $r.assets.items | ForEach-Object { [void]$encontrados.Add($_) }
        $pagina = $r.assets.nextPage
    }
} catch {
    $detalle = Pedir 'GET' "/albums/$($album.id)" $null
    $detalle.assets | ForEach-Object { [void]$encontrados.Add($_) }
}
$assets = $encontrados.ToArray()
if (-not $assets.Count) { Write-Host "`nEl album `"$nombreAlbum`" esta vacio. No hay nada que borrar." -ForegroundColor Yellow; return }

# ------------------------------------------------------------------ 2. la lista (con el video de las Live Photos)
$lista = New-Object System.Collections.Generic.List[object]
function Fila($x, $nota) {
    $o = New-Object PSObject
    $o | Add-Member NoteProperty Id ([string]$x.id)
    $o | Add-Member NoteProperty Archivo ([string]$x.originalFileName + $nota)
    $o | Add-Member NoteProperty Tipo ([string]$x.type)
    $o | Add-Member NoteProperty Ruta ([string]$x.originalPath)
    $o | Add-Member NoteProperty Origen (RutaWindows ([string]$x.originalPath))
    $o | Add-Member NoteProperty Subida (EsSubida ([string]$x.originalPath))
    $o | Add-Member NoteProperty Mia ([string]$x.ownerId -eq [string]$yo.id -or -not $x.ownerId)
    return $o
}
foreach ($a in $assets) {
    $f = Fila $a ''
    $lista.Add($f)
    if ($a.livePhotoVideoId) {
        try {
            $v = Pedir 'GET' "/assets/$($a.livePhotoVideoId)" $null
            $f = Fila $v ' (video de Live Photo)'
            $lista.Add($f)
        } catch {}
    }
}
$mover = @($lista | Where-Object { $_.Origen })
$papelera = @($lista | Where-Object { -not $_.Origen -and $_.Subida -and $_.Mia })
$fuera = @($lista | Where-Object { -not $_.Origen -and -not ($_.Subida -and $_.Mia) })
$bytes = 0
foreach ($x in $mover) { if (Test-Path -LiteralPath $x.Origen) { $bytes += (Get-Item -LiteralPath $x.Origen).Length } }

Paso "En el album hay $($assets.Count) (con Live Photos: $($lista.Count) archivos)"
if ($mover.Count) {
    Write-Host "De tus carpetas de J:\ ($($mover.Count), $([Math]::Round($bytes / 1MB)) MB) -> se mueven a $destino" -ForegroundColor Cyan
    $mover | Select-Object -First 25 | ForEach-Object { Write-Host "   $($_.Origen)" }
    if ($mover.Count -gt 25) { Write-Host "   ... y $($mover.Count - 25) mas" }
}
if ($papelera.Count) {
    Write-Host "Subidas desde tu iPhone ($($papelera.Count)) -> van a la Papelera de Immich (30 dias para recuperarlas)" -ForegroundColor Cyan
    $papelera | Select-Object -First 25 | ForEach-Object { Write-Host "   $($_.Archivo)" }
    if ($papelera.Count -gt 25) { Write-Host "   ... y $($papelera.Count - 25) mas" }
}
if ($fuera.Count) { Write-Host "Ojo: $($fuera.Count) son de otro usuario (o no se donde estan); a esos no los toco. Que los borre esa persona desde su app." -ForegroundColor Yellow }

$sello = Get-Date -Format 'yyyyMMdd_HHmm'
$csv = Join-Path ([Environment]::GetFolderPath('Desktop')) "para_borrar_$sello.csv"
$lista | Export-Csv $csv -NoTypeInformation -Encoding UTF8 -Delimiter ';'
Write-Host "Lista completa: $csv"

if (-not $mover.Count -and -not $papelera.Count) { return }
Write-Host "`nEscribe SI para hacerlo (cualquier otra cosa cancela)."
if ((Read-Host 'Respuesta') -ne 'SI') { Write-Host 'Cancelado. No se movio nada.'; return }

# ------------------------------------------------------------------ 3. que Immich ignore J:\_Para_borrar
$libs = @(Pedir 'GET' '/libraries' $null | ForEach-Object { $_ })
foreach ($l in $libs) {
    $pat = @($l.exclusionPatterns | ForEach-Object { $_ })
    if ($pat -notcontains '**/_Para_borrar/**') {
        Pedir 'PUT' "/libraries/$($l.id)" @{ exclusionPatterns = @($pat + '**/_Para_borrar/**') } | Out-Null
    }
}

# ------------------------------------------------------------------ 4. mover
Paso 'Moviendo'
$movidos = New-Object System.Collections.Generic.List[object]
$problemas = 0
foreach ($x in $mover) {
    $src = $x.Origen
    $dst = Join-Path $destino ($src.Substring($disco.Length))
    try {
        if (-not (Test-Path -LiteralPath $src)) {
            if (Test-Path -LiteralPath $dst) { $movidos.Add($x); continue }   # ya movido en una pasada anterior
            throw 'no existe'
        }
        New-Item -ItemType Directory -Force (Split-Path $dst) | Out-Null
        if (Test-Path -LiteralPath $dst) { $dst = [IO.Path]::Combine((Split-Path $dst), "$([IO.Path]::GetFileNameWithoutExtension($dst))_$sello$([IO.Path]::GetExtension($dst))") }
        Move-Item -LiteralPath $src -Destination $dst
        foreach ($side in @("$src.xmp", ([IO.Path]::ChangeExtension($src, '.xmp')))) {
            if (Test-Path -LiteralPath $side) { Move-Item -LiteralPath $side -Destination (Join-Path (Split-Path $dst) (Split-Path $side -Leaf)) -ErrorAction SilentlyContinue }
        }
        $movidos.Add($x)
    } catch {
        $problemas++
        Write-Host "  No pude mover $src : $($_.Exception.Message)" -ForegroundColor Yellow
    }
}

# ------------------------------------------------------------------ 4b. las subidas desde iPhone: a la Papelera de Immich
if ($papelera.Count) {
    Paso 'Mandando a la Papelera de Immich las subidas desde iPhone'
    $idsP = @($papelera | ForEach-Object { $_.Id })
    for ($j = 0; $j -lt $idsP.Count; $j += 200) {
        $parte = @($idsP[$j..([Math]::Min($j + 199, $idsP.Count - 1))])
        try { Pedir 'DELETE' '/assets' @{ ids = $parte; force = $false } | Out-Null }
        catch { $problemas += $parte.Count; Write-Host "  Immich no las acepto: $($_.Exception.Message)" -ForegroundColor Yellow }
    }
}

# ------------------------------------------------------------------ 5. sacarlos de Immich
Paso 'Sacandolos de Immich'
$ids = @($movidos | ForEach-Object { $_.Id })
for ($j = 0; $j -lt $ids.Count; $j += 200) {
    $parte = @($ids[$j..([Math]::Min($j + 199, $ids.Count - 1))])
    try { Pedir 'DELETE' '/assets' @{ ids = $parte; force = $true } | Out-Null }
    catch { Write-Host "  Immich no los quito todavia ($($_.Exception.Message)); el reescaneo lo hara." -ForegroundColor Yellow }
}
foreach ($l in $libs) { try { Pedir 'POST' "/libraries/$($l.id)/scan" $null | Out-Null } catch {} }

$log = Join-Path ([Environment]::GetFolderPath('Desktop')) "_movidos_para_borrar_$sello.csv"
$movidos | Export-Csv $log -NoTypeInformation -Encoding UTF8 -Delimiter ';'
Write-Host "`nListo: $($movidos.Count) movidos a $destino, $($papelera.Count) a la Papelera de Immich, $problemas con problemas." -ForegroundColor Green
Write-Host "Registro: $log"
Write-Host "Cuando estes seguro, borra la carpeta $destino (o devuelve a su lugar lo que quieras recuperar y reescanea en Immich)."
