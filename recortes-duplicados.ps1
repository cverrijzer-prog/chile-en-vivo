# Sr. Plex Fotos - detecta fotos repetidas con distinto RECORTE (una mas ancha y otra mas angosta).
#
# Uso (PowerShell en el PC de Plex):
#   irm https://raw.githubusercontent.com/cverrijzer-prog/chile-en-vivo/refs/heads/fotos/recortes-duplicados.ps1 | iex
#
# 1. Lee todas las fotos de Immich (tus carpetas de J:\ y lo subido desde los iPhone).
# 2. Busca parejas tomadas con pocos segundos de diferencia y con distinta forma (ancha / angosta).
# 3. Confirma que una es un recorte de la otra comparando las imagenes (busca la parte de la grande
#    que calza con la chica). Asi no confunde dos fotos distintas sacadas seguidas.
# 4. Se queda con la que muestra MAS (la que contiene a la otra). Guarda un informe con miniaturas
#    en el Escritorio y lo abre. Las parejas dudosas solo se muestran: no se tocan.
# 5. Solo si escribes SI: las de J:\ se MUEVEN a J:\_Duplicados (misma estructura de carpetas) y las
#    subidas desde un iPhone van a la PAPELERA de Immich (30 dias para recuperarlas).

$ErrorActionPreference = 'Stop'
$base = 'http://127.0.0.1:2283/api'
$disco = 'J:\'
$destino = 'J:\_Duplicados'
$ventanaSeg = 10          # segundos de diferencia maxima entre las dos fotos
$umbralSeguro = 0.97      # parecido minimo para moverla (1 = identicas)
$umbralDudoso = 0.90      # entre este y el anterior: se muestra como dudosa, no se toca

if (-not ('SrPlexRecorte' -as [type])) {
    Add-Type -ReferencedAssemblies System.Drawing -TypeDefinition @'
using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.IO;
using System.Runtime.InteropServices;

// Sr. Plex Fotos: compara dos fotos para saber si una es un recorte de la otra.
public static class SrPlexRecorte
{
    public class Img
    {
        public int W, H;
        public double Aspecto;
        public float[] G;      // gris reducido (max. 192 px por lado)
        public double[] I;     // suma acumulada de G (para promediar areas rapido)
        public string Mini;    // miniatura JPEG en base64 para el informe
    }

    const int N = 24;          // se compara una grilla de 24 x 24 puntos

    public static Img Cargar(byte[] datos)
    {
        using (var ms = new MemoryStream(datos))
        using (var bmp = new Bitmap(ms))
        {
            int w = bmp.Width, h = bmp.Height;
            var img = new Img();
            img.Aspecto = (double)w / h;
            double esc = Math.Min(1.0, 192.0 / Math.Max(w, h));
            img.W = Math.Max(8, (int)Math.Round(w * esc));
            img.H = Math.Max(8, (int)Math.Round(h * esc));
            img.G = new float[img.W * img.H];
            using (var p = Reducir(bmp, img.W, img.H))
            {
                var r = p.LockBits(new Rectangle(0, 0, img.W, img.H), ImageLockMode.ReadOnly, PixelFormat.Format32bppArgb);
                var px = new byte[r.Stride * img.H];
                Marshal.Copy(r.Scan0, px, 0, px.Length);
                p.UnlockBits(r);
                for (int y = 0; y < img.H; y++)
                    for (int x = 0; x < img.W; x++)
                    {
                        int i = y * r.Stride + x * 4;
                        img.G[y * img.W + x] = 0.114f * px[i] + 0.587f * px[i + 1] + 0.299f * px[i + 2];
                    }
            }
            img.I = new double[(img.W + 1) * (img.H + 1)];
            for (int y = 1; y <= img.H; y++)
                for (int x = 1; x <= img.W; x++)
                    img.I[y * (img.W + 1) + x] = img.G[(y - 1) * img.W + x - 1] + img.I[(y - 1) * (img.W + 1) + x]
                                               + img.I[y * (img.W + 1) + x - 1] - img.I[(y - 1) * (img.W + 1) + x - 1];
            double em = Math.Min(1.0, 220.0 / Math.Max(w, h));
            using (var m = Reducir(bmp, Math.Max(1, (int)(w * em)), Math.Max(1, (int)(h * em))))
            using (var salida = new MemoryStream())
            {
                var enc = Array.Find(ImageCodecInfo.GetImageEncoders(), c => c.MimeType == "image/jpeg");
                var par = new EncoderParameters(1);
                par.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, 70L);
                m.Save(salida, enc, par);
                img.Mini = Convert.ToBase64String(salida.ToArray());
            }
            return img;
        }
    }

    static Bitmap Reducir(Image src, int w, int h)
    {
        var p = new Bitmap(w, h, PixelFormat.Format32bppArgb);
        using (var g = Graphics.FromImage(p))
        {
            g.InterpolationMode = InterpolationMode.HighQualityBilinear;
            g.DrawImage(src, 0, 0, w, h);
        }
        return p;
    }

    // suma acumulada en un punto con decimales (interpolada)
    static double Suma(Img a, double x, double y)
    {
        if (x < 0) x = 0; if (y < 0) y = 0;
        if (x > a.W) x = a.W; if (y > a.H) y = a.H;
        int x0 = (int)x, y0 = (int)y, x1 = Math.Min(x0 + 1, a.W), y1 = Math.Min(y0 + 1, a.H);
        double fx = x - x0, fy = y - y0; int an = a.W + 1;
        return a.I[y0 * an + x0] * (1 - fx) * (1 - fy) + a.I[y0 * an + x1] * fx * (1 - fy)
             + a.I[y1 * an + x0] * (1 - fx) * fy + a.I[y1 * an + x1] * fx * fy;
    }

    // promedio de gris de cada celda de una grilla N x N sobre el rectangulo (x, y, ancho, alto)
    static double[] Muestra(Img a, double x, double y, double ancho, double alto)
    {
        var m = new double[N * N];
        double cw = ancho / N, ch = alto / N;
        for (int j = 0; j < N; j++)
            for (int i = 0; i < N; i++)
            {
                double x0 = x + i * cw, y0 = y + j * ch, x1 = x0 + cw, y1 = y0 + ch;
                m[j * N + i] = (Suma(a, x1, y1) - Suma(a, x0, y1) - Suma(a, x1, y0) + Suma(a, x0, y0)) / (cw * ch);
            }
        return m;
    }

    static double Correlacion(double[] a, double[] b)
    {
        double ma = 0, mb = 0;
        for (int i = 0; i < a.Length; i++) { ma += a[i]; mb += b[i]; }
        ma /= a.Length; mb /= b.Length;
        double sab = 0, saa = 0, sbb = 0;
        for (int i = 0; i < a.Length; i++)
        {
            double da = a[i] - ma, db = b[i] - mb;
            sab += da * db; saa += da * da; sbb += db * db;
        }
        if (saa < 1e-6 || sbb < 1e-6) return 0;
        return sab / Math.Sqrt(saa * sbb);
    }

    // sub es un recorte de cont? Busca la mejor ventana dentro de cont (tamano y posicion)
    // con la misma forma que sub. Devuelve la correlacion (1 = identicas).
    static double Ventana(Img cont, Img sub, double[] s, double e, double fx, double fy)
    {
        double ww, wh;
        if (sub.Aspecto < cont.Aspecto) { wh = cont.H * e; ww = wh * sub.Aspecto; }
        else { ww = cont.W * e; wh = ww / sub.Aspecto; }
        if (ww > cont.W + 0.5 || wh > cont.H + 0.5 || ww < 8 || wh < 8) return -1;
        double x = Math.Max(0, cont.W - ww) * fx, y = Math.Max(0, cont.H - wh) * fy;
        return Correlacion(Muestra(cont, x, y, ww, wh), s);
    }

    // sub es un recorte de cont? Busca la mejor ventana dentro de cont (tamano y posicion)
    // con la misma forma que sub: primero una busqueda gruesa y despues la afina.
    // Devuelve la correlacion (1 = identicas).
    public static double Contiene(Img cont, Img sub)
    {
        var s = Muestra(sub, 0, 0, sub.W, sub.H);
        double mejor = -1, be = 1, bx = 0.5, by = 0.5;
        for (double e = 1.0; e >= 0.499; e -= 0.05)
            for (int j = 0; j <= 8; j++)
                for (int i = 0; i <= 8; i++)
                {
                    double c = Ventana(cont, sub, s, e, i / 8.0, j / 8.0);
                    if (c > mejor) { mejor = c; be = e; bx = i / 8.0; by = j / 8.0; }
                }
        double pe = 0.025, pp = 0.0625;
        for (int r = 0; r < 6; r++)
        {
            bool mejoro = true;
            while (mejoro)
            {
                mejoro = false;
                for (int k = 0; k < 6; k++)
                {
                    double e = be + (k == 0 ? pe : k == 1 ? -pe : 0);
                    double x = Math.Min(1, Math.Max(0, bx + (k == 2 ? pp : k == 3 ? -pp : 0)));
                    double y = Math.Min(1, Math.Max(0, by + (k == 4 ? pp : k == 5 ? -pp : 0)));
                    if (e > 1.0) continue;
                    double c = Ventana(cont, sub, s, e, x, y);
                    if (c > mejor + 1e-6) { mejor = c; be = e; bx = x; by = y; mejoro = true; }
                }
            }
            pe /= 2; pp /= 2;
        }
        return mejor;
    }
}
'@
}

Write-Host "Crea una clave en Immich: tu circulo de usuario > Ajustes de cuenta > Claves API > Nueva clave" -ForegroundColor Cyan
$clave = (Read-Host 'Pega aqui la clave API').Trim()
$h = @{ 'x-api-key' = $clave; 'Accept' = 'application/json' }
$wc = New-Object System.Net.WebClient
$wc.Headers.Add('x-api-key', $clave)

function EsSubida($a) { return ([string]$a.originalPath) -match '^/(data|usr/src/app/upload)/' }
function EsWhatsApp($a) { return ($a.originalFileName -match '(?i)(-WA\d+|whatsapp)') -or ($a.originalPath -match '(?i)whatsapp') }
function Momento($a) {
    $t = $a.localDateTime
    if (-not $t -and $a.exifInfo) { $t = $a.exifInfo.dateTimeOriginal }
    if (-not $t) { $t = $a.fileCreatedAt }
    if ($t -is [datetime]) { return $t.ToUniversalTime() }   # (PowerShell 7 ya convierte las fechas)
    try { return ([datetimeoffset]::Parse([string]$t, [Globalization.CultureInfo]::InvariantCulture)).UtcDateTime } catch { return $null }
}
function Medidas($a) {
    $w = 0; $hh = 0
    if ($a.exifInfo) { $w = [double]$a.exifInfo.exifImageWidth; $hh = [double]$a.exifInfo.exifImageHeight
        if ([string]$a.exifInfo.orientation -match '^(5|6|7|8)$|90|270') { $t = $w; $w = $hh; $hh = $t } }
    return @($w, $hh)
}
function Fmt($d) { if ($d) { return $d.ToString('yyyy-MM-dd HH:mm:ss') } else { return '' } }
function Html($s) { return [Net.WebUtility]::HtmlEncode([string]$s) }

# 1) Todas las fotos
Write-Host "Leyendo las fotos de Immich..."
$fotos = New-Object System.Collections.Generic.List[object]
$pagina = 1
while ($pagina) {
    $cuerpo = @{ type = 'IMAGE'; withExif = $true; size = 1000; page = $pagina } | ConvertTo-Json -Compress
    $r = Invoke-RestMethod "$base/search/metadata" -Method Post -Headers $h -Body $cuerpo -ContentType 'application/json'
    foreach ($a in @($r.assets.items)) {
        if ($a.isTrashed) { continue }
        $m = Momento $a; if (-not $m) { continue }
        $md = Medidas $a
        $fotos.Add([pscustomobject]@{ A = $a; T = $m; W = $md[0]; H = $md[1] })
    }
    if ($r.assets.nextPage) { $pagina = [int]$r.assets.nextPage } else { $pagina = $null }
    if ($fotos.Count % 10000 -lt 1000) { Write-Host ("  {0} fotos..." -f $fotos.Count) }
}
Write-Host ("Fotos leidas: {0}" -f $fotos.Count)
$orden = @($fotos | Sort-Object T)

# 2) Parejas candidatas: pocos segundos de diferencia y distinta forma
$candidatas = New-Object System.Collections.Generic.List[object]
for ($i = 0; $i -lt $orden.Count; $i++) {
    $x = $orden[$i]
    for ($j = $i + 1; $j -lt $orden.Count -and $j -le $i + 15; $j++) {
        $y = $orden[$j]
        if (($y.T - $x.T).TotalSeconds -gt $ventanaSeg) { break }
        if ($x.W -gt 0 -and $x.H -gt 0 -and $y.W -gt 0 -and $y.H -gt 0) {
            $ax = $x.W / $x.H; $ay = $y.W / $y.H
            if ([Math]::Abs($ax - $ay) / [Math]::Min($ax, $ay) -lt 0.02) { continue }   # misma forma: no es un recorte
        }
        $candidatas.Add(@($x, $y))
    }
}
Write-Host ("Parejas cercanas con distinta forma: {0}. Comparando las imagenes..." -f $candidatas.Count)

# 3) Comparar las imagenes (vista previa JPEG de Immich)
$cache = @{}
function Imagen($a) {
    $id = [string]$a.id
    if (-not $cache.ContainsKey($id)) {
        try { $cache[$id] = [SrPlexRecorte]::Cargar($wc.DownloadData("$base/assets/$id/thumbnail?size=preview")) }
        catch { $cache[$id] = $null }
    }
    return $cache[$id]
}
$parejas = New-Object System.Collections.Generic.List[object]
$n = 0
foreach ($c in $candidatas) {
    $n++
    if ($n % 200 -eq 0) { Write-Host ("  {0} de {1} comparadas ({2} recortes)" -f $n, $candidatas.Count, $parejas.Count) }
    $x = $c[0]; $y = $c[1]
    # se libera la memoria de las fotos que ya quedaron atras
    if ($cache.Count -gt 200) { $cache.Clear() }
    $ix = Imagen $x.A; $iy = Imagen $y.A
    if (-not $ix -or -not $iy) { continue }
    if ([Math]::Abs($ix.Aspecto - $iy.Aspecto) / [Math]::Min($ix.Aspecto, $iy.Aspecto) -lt 0.02) { continue }
    $sxy = [SrPlexRecorte]::Contiene($ix, $iy)    # y es recorte de x
    $syx = [SrPlexRecorte]::Contiene($iy, $ix)    # x es recorte de y
    $mejor = [Math]::Max($sxy, $syx)
    if ($mejor -lt $umbralDudoso) { continue }
    if ($sxy -ge $syx) { $queda = $x; $sale = $y; $iq = $ix; $is = $iy } else { $queda = $y; $sale = $x; $iq = $iy; $is = $ix }
    $pq = $queda.W * $queda.H; $ps = $sale.W * $sale.H
    $motivo = ''
    if ([Math]::Abs($sxy - $syx) -lt 0.03) { $motivo = 'no se distingue cual contiene a cual' }
    elseif ($mejor -lt $umbralSeguro) { $motivo = 'parecido, pero no identico' }
    elseif ((EsWhatsApp $queda.A) -and -not (EsWhatsApp $sale.A)) { $motivo = 'la mas completa es de WhatsApp' }
    elseif ($pq -gt 0 -and $ps -gt 0 -and $pq -lt 0.5 * $ps) { $motivo = 'la mas completa tiene mucho menos resolucion' }
    $parejas.Add([pscustomobject]@{ Queda = $queda; Sale = $sale; MiniQ = $iq.Mini; MiniS = $is.Mini
        Parecido = $mejor; Seguro = ($motivo -eq ''); Motivo = $motivo })
}


$seguras = @($parejas | Where-Object Seguro)
$dudosas = @($parejas | Where-Object { -not $_.Seguro })
$descartar = New-Object System.Collections.Generic.List[string]
$aPapelera = New-Object System.Collections.Generic.List[string]
$vistos = @{}
foreach ($p in $seguras) {
    $id = [string]$p.Sale.A.id
    if ($vistos.ContainsKey($id)) { continue }; $vistos[$id] = $true
    if (EsSubida $p.Sale.A) { $aPapelera.Add($id) } else { $descartar.Add([string]$p.Sale.A.originalPath) }
}

# 4) Informe con miniaturas
$escritorio = [Environment]::GetFolderPath('Desktop')
$sello = Get-Date -Format 'yyyyMMdd_HHmm'
$informe = Join-Path $escritorio "recortes_plan_$sello.html"
function Filas($lista, $seguro) {
    $sb = New-Object Text.StringBuilder
    foreach ($p in $lista) {
        $dest = if (-not $seguro) { 'No se toca: ' + $p.Motivo } elseif (EsSubida $p.Sale.A) { 'Papelera de Immich' } else { 'J:\_Duplicados' }
        [void]$sb.Append("<div class='par'><figure class='q'><img src='data:image/jpeg;base64,$($p.MiniQ)'><figcaption><b>QUEDA</b><br>$(Html $p.Queda.A.originalFileName)<br>$(Fmt $p.Queda.T) &middot; $($p.Queda.W)x$($p.Queda.H)</figcaption></figure>")
        [void]$sb.Append("<figure class='s'><img src='data:image/jpeg;base64,$($p.MiniS)'><figcaption><b>SALE</b><br>$(Html $p.Sale.A.originalFileName)<br>$(Fmt $p.Sale.T) &middot; $($p.Sale.W)x$($p.Sale.H)</figcaption></figure>")
        [void]$sb.Append("<div class='info'>Parecido $([Math]::Round($p.Parecido * 100, 1))%<br>$(Html $dest)<br><small>$(Html $p.Sale.A.originalPath)</small></div></div>")
    }
    return $sb.ToString()
}
$html = @"
<!DOCTYPE html><html lang='es'><head><meta charset='utf-8'><title>Sr. Plex Fotos - Recortes repetidos</title>
<style>body{font-family:Segoe UI,Arial,sans-serif;background:#111;color:#eee;margin:20px}h1{font-size:22px}h2{margin-top:30px}
.par{display:flex;gap:14px;align-items:center;background:#1c1c1c;border-radius:10px;padding:10px;margin:8px 0}
figure{margin:0;text-align:center;font-size:12px}img{max-width:220px;max-height:220px;display:block;margin:0 auto 4px;border-radius:6px}
.q img{outline:3px solid #2e9e5b}.s img{outline:3px solid #c0392b}.info{font-size:13px;color:#bbb}small{color:#777;word-break:break-all}</style></head><body>
<h1>Recortes repetidos &middot; $(Get-Date -Format 'dd-MM-yyyy HH:mm')</h1>
<p>Se moverian <b>$($seguras.Count)</b> (verde = queda, rojo = sale). Dudosas que no se tocan: <b>$($dudosas.Count)</b>.</p>
<h2>Se mueven si escribes SI</h2>$(Filas $seguras $true)
<h2>Dudosas (no se tocan, revisalas a mano en Immich)</h2>$(Filas $dudosas $false)
</body></html>
"@
[IO.File]::WriteAllText($informe, $html, (New-Object Text.UTF8Encoding $true))
try { Start-Process $informe } catch { Write-Host 'Abre el informe a mano (doble clic).' }
Write-Host ""
Write-Host ("Recortes seguros: {0}  ->  {1} de J:\ irian a $destino y {2} subidas desde iPhone a la Papelera de Immich" -f $seguras.Count, $descartar.Count, $aPapelera.Count) -ForegroundColor Yellow
Write-Host ("Dudosas que NO se tocan: {0}" -f $dudosas.Count) -ForegroundColor Cyan
Write-Host "Informe con las miniaturas (se abrio en el navegador): $informe"
if ($seguras.Count -eq 0) { Write-Host 'No hay nada que mover.'; return }
$r = Read-Host 'Revisa el informe. Escribe SI para mover las rojas de la primera seccion (cualquier otra cosa cancela)'
if ($r -ne 'SI') { Write-Host 'Cancelado. No se toco nada.'; return }

# 5a) Que Immich no vuelva a importar la carpeta _Duplicados
$libs = @(Invoke-RestMethod "$base/libraries" -Headers $h | ForEach-Object { $_ })
foreach ($l in $libs) {
    $pat = @($l.exclusionPatterns)
    if ($pat -notcontains '**/_Duplicados/**') {
        $cuerpo = @{ exclusionPatterns = @($pat + '**/_Duplicados/**') } | ConvertTo-Json -Compress
        Invoke-RestMethod "$base/libraries/$($l.id)" -Method Put -Headers $h -Body $cuerpo -ContentType 'application/json' | Out-Null
    }
}

# 5b) Mover los de J:\ (se conserva la estructura de carpetas)
$movidos = 0; $fallos = New-Object System.Collections.Generic.List[string]
New-Item -ItemType Directory -Force -Path $destino | Out-Null
$registro = Join-Path $destino ("_movidos_recortes_{0}.csv" -f $sello)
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
    } catch { $fallos.Add("$src ($($_.Exception.Message))") }
}
Write-Host ("Movidos a ${destino}: {0}. Con problema: {1}" -f $movidos, $fallos.Count) -ForegroundColor Green
if ($fallos.Count -gt 0) { $fallos | Select-Object -First 10 | ForEach-Object { Write-Host "  $_" } }
Write-Host "Registro de lo movido (sirve para devolverlos): $registro"

# 5c) Los subidos desde iPhone: a la Papelera de Immich
for ($j = 0; $j -lt $aPapelera.Count; $j += 200) {
    $parte = @($aPapelera[$j..([Math]::Min($j + 199, $aPapelera.Count - 1))])
    $cuerpo = [Text.Encoding]::UTF8.GetBytes((@{ ids = $parte; force = $false } | ConvertTo-Json -Compress))
    try { Invoke-RestMethod "$base/assets" -Method Delete -Headers $h -Body $cuerpo -ContentType 'application/json; charset=utf-8' | Out-Null }
    catch { Write-Host "  Immich no acepto mandar a la Papelera: $($_.Exception.Message)" -ForegroundColor Yellow }
}
if ($aPapelera.Count) { Write-Host ("A la Papelera de Immich: {0} (se recuperan durante 30 dias)" -f $aPapelera.Count) -ForegroundColor Green }

# 5d) Reescanear para que Immich quite las que ya no estan
foreach ($l in $libs) { try { Invoke-RestMethod "$base/libraries/$($l.id)/scan" -Method Post -Headers $h | Out-Null } catch {} }
Write-Host "Listo. Immich esta reescaneando: en unos minutos dejaran de aparecer." -ForegroundColor Cyan
