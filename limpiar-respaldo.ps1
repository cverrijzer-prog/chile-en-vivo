# Sr. Plex Fotos - limpieza automatica del respaldo D:\Respaldo-J
#
# El respaldo nocturno (robocopy J:\ -> D:\Respaldo-J) nunca borra: lo que sacas de J:\ queda en D:\.
# Este script (pensado para correr solo una vez al mes) borra de D:\ los archivos que llevan
# MAS DE 30 DIAS sin estar en J:\. La primera vez que ve que falta un archivo lo anota con la fecha;
# solo lo borra en una pasada posterior, cuando ya pasaron 30 dias. Asi siempre tienes un mes de margen.
#
# Seguridad: si J:\Biblioteca no esta o parece vacia, o si faltaria mas de la mitad de D:\, NO borra nada.
# Registro: D:\limpieza-respaldo.log    Anotaciones: D:\limpieza-respaldo-pendientes.csv
#
# Instalar (PowerShell como administrador):
#   irm https://raw.githubusercontent.com/cverrijzer-prog/chile-en-vivo/refs/heads/fotos/limpiar-respaldo.ps1 -OutFile C:\scripts\limpiar-respaldo.ps1
#   schtasks /create /tn "Limpieza Respaldo D" /tr "powershell -NoProfile -ExecutionPolicy Bypass -File C:\scripts\limpiar-respaldo.ps1" /sc monthly /d 1 /st 04:30 /ru SYSTEM /rl highest

$ErrorActionPreference = 'Stop'
$origen = 'J:\'
$respaldo = 'D:\Respaldo-J'
$log = 'D:\limpieza-respaldo.log'
$anotaciones = 'D:\limpieza-respaldo-pendientes.csv'
$dias = 30
$hoy = Get-Date

# recorre carpetas sin caerse si alguna no se puede leer (System Volume Information, papelera...)
function Archivos($raiz) {
    $pila = New-Object System.Collections.Generic.Stack[string]; $pila.Push($raiz)
    while ($pila.Count) {
        $d = $pila.Pop()
        try { foreach ($f in [IO.Directory]::GetFiles($d)) { $f } } catch {}
        try {
            foreach ($s in [IO.Directory]::GetDirectories($d)) {
                $n = [IO.Path]::GetFileName($s)
                if ($n -ne 'System Volume Information' -and $n -ne '$RECYCLE.BIN') { $pila.Push($s) }
            }
        } catch {}
    }
}
function Log($t) { $l = "{0:yyyy-MM-dd HH:mm}  {1}" -f (Get-Date), $t; Add-Content -Path $log -Value $l -Encoding UTF8; Write-Host $l }

Log '--- Limpieza del respaldo ---'
if (-not (Test-Path -LiteralPath $respaldo)) { Log "No existe $respaldo. No hago nada."; return }
if (-not (Test-Path -LiteralPath 'J:\Biblioteca')) { Log 'No encuentro J:\Biblioteca (disco desconectado?). No borro nada.'; return }

# todo lo que hay en J:\ (ruta relativa, en minusculas)
$enJ = New-Object 'System.Collections.Generic.HashSet[string]'
foreach ($f in (Archivos $origen)) {
    [void]$enJ.Add($f.Substring($origen.Length).ToLowerInvariant())
}
if ($enJ.Count -lt 10000) { Log "J:\ tiene solo $($enJ.Count) archivos: parece vacio o incompleto. No borro nada."; return }

# lo que esta en D:\ pero ya no en J:\
$enD = 0
$faltan = New-Object System.Collections.Generic.List[string]
foreach ($f in (Archivos $respaldo)) {
    $enD++
    $rel = $f.Substring($respaldo.Length).TrimStart('\')
    if (-not $enJ.Contains($rel.ToLowerInvariant())) { $faltan.Add($rel) }
}
Log ("En D: {0} archivos. En J: {1}. En D: pero ya no en J: {2}" -f $enD, $enJ.Count, $faltan.Count)
if ($enD -gt 0 -and $faltan.Count -gt ($enD / 2)) { Log 'Faltaria mas de la mitad del respaldo en J:\. Algo raro: no borro nada.'; return }

# anotaciones anteriores: ruta -> fecha en que se vio que faltaba
$desde = @{}
if (Test-Path -LiteralPath $anotaciones) {
    foreach ($x in (Import-Csv $anotaciones -Delimiter ';')) { $desde[[string]$x.Ruta] = [datetime]::ParseExact([string]$x.Desde, 'yyyy-MM-dd', $null) }
}

$borrar = New-Object System.Collections.Generic.List[string]
$nuevas = New-Object System.Collections.Generic.List[object]
foreach ($rel in $faltan) {
    if ($desde.ContainsKey($rel)) {
        if (($hoy - $desde[$rel]).TotalDays -ge $dias) { $borrar.Add($rel) }
        else { $nuevas.Add([pscustomobject]@{ Ruta = $rel; Desde = $desde[$rel].ToString('yyyy-MM-dd') }) }
    } else {
        $nuevas.Add([pscustomobject]@{ Ruta = $rel; Desde = $hoy.ToString('yyyy-MM-dd') })
    }
}

# borrar los que ya cumplieron el plazo
$bytes = 0; $ok = 0; $mal = 0
foreach ($rel in $borrar) {
    $p = Join-Path $respaldo $rel
    try { $bytes += (Get-Item -LiteralPath $p -Force).Length; Remove-Item -LiteralPath $p -Force; $ok++ }
    catch { $mal++; $nuevas.Add([pscustomobject]@{ Ruta = $rel; Desde = $desde[$rel].ToString('yyyy-MM-dd') }) }
}
# carpetas que quedaron vacias
Get-ChildItem -LiteralPath $respaldo -Recurse -Directory -Force -ErrorAction SilentlyContinue |
    Sort-Object { $_.FullName.Length } -Descending |
    Where-Object { -not (Get-ChildItem -LiteralPath $_.FullName -Force -ErrorAction SilentlyContinue) } |
    ForEach-Object { Remove-Item -LiteralPath $_.FullName -Force -ErrorAction SilentlyContinue }

$nuevas | Export-Csv -Path $anotaciones -NoTypeInformation -Encoding UTF8 -Delimiter ';'
Log ("Borrados de D: {0} archivos ({1:N1} GB), con problema: {2}. En espera (menos de {3} dias): {4}" -f $ok, ($bytes / 1GB), $mal, $dias, $nuevas.Count)
