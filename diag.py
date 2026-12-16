import json, re, urllib.request, urllib.error
UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
IDS = ["zY-ep8L9KGQ","CeFQ33_otoo","tJirT0UxhY4","sYKt3OzAAb0","ZxCeWQ3Lcig","JQ_jwk_7OVE"]
def req(url, data=None, h=None):
    hh = {"User-Agent": UA, "Accept-Language": "es-CL,es;q=0.9", "Cookie": "CONSENT=YES+1; SOCS=CAI"}
    hh.update(h or {})
    r = urllib.request.Request(url, data=json.dumps(data).encode() if data else None, headers=hh)
    try:
        with urllib.request.urlopen(r, timeout=20) as f:
            return f.status, f.read().decode("utf-8","replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8","replace")[:300]
    except Exception as e:
        return 0, str(e)
def marks(t):
    out = {}
    for k in ["isLiveNow","isLiveContent","isLive","liveBroadcastContent","playableInEmbed"]:
        m = re.search(r'"%s":\s*"?(\w+)' % k, t); out[k] = m.group(1) if m else None
    m = re.search(r'"playabilityStatus":\{"status":"(\w+)"(?:,"reason":"([^"]*)")?', t); out["play"] = m.groups() if m else None
    out["bot"] = ("confirm you" in t.lower()) or ("no eres un bot" in t.lower()) or ("not a bot" in t.lower())
    m = re.search(r'<meta name="title" content="([^"]*)"', t); out["title"] = m.group(1)[:40] if m else None
    m = re.search(r'"title":"([^"]{0,40})', t); out["t2"] = m.group(1) if m and not out["title"] else None
    return out
CLIENTS = {
 "WEB": ({"clientName":"WEB","clientVersion":"2.20241126.01.00"}, {}),
 "MWEB": ({"clientName":"MWEB","clientVersion":"2.20241126.01.00"}, {}),
 "TVHTML5_EMBED": ({"clientName":"TVHTML5_SIMPLY_EMBEDDED_PLAYER","clientVersion":"2.0"}, {}),
 "WEB_EMBEDDED": ({"clientName":"WEB_EMBEDDED_PLAYER","clientVersion":"1.20241201.00.00"}, {}),
 "ANDROID_VR": ({"clientName":"ANDROID_VR","clientVersion":"1.60.19","androidSdkVersion":32}, {"User-Agent":"com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L) gzip"}),
 "IOS": ({"clientName":"IOS","clientVersion":"19.45.4","deviceModel":"iPhone16,2"}, {"User-Agent":"com.google.ios.youtube/19.45.4 (iPhone16,2; U; CPU iOS 18_1 like Mac OS X;)"}),
}
for vid in IDS:
    print("=====", vid)
    c, t = req(f"https://www.youtube.com/watch?v={vid}&hl=es"); print("watch", c, len(t), marks(t))
    c, t = req(f"https://www.youtube.com/embed/{vid}"); print("embed", c, len(t), marks(t))
    c, t = req(f"https://www.youtube.com/oembed?format=json&url=https://www.youtube.com/watch?v={vid}"); print("oembed", c, t[:80])
    for n,(cl,h) in CLIENTS.items():
        body = {"context":{"client":dict(cl, hl="es", gl="CL")}, "videoId": vid}
        if n in ("TVHTML5_EMBED","WEB_EMBEDDED"): body["context"]["thirdParty"]={"embedUrl":"https://www.youtube.com/"}
        c, t = req("https://www.youtube.com/youtubei/v1/player?prettyPrint=false", body, dict({"Content-Type":"application/json"}, **h))
        print(n, c, len(t), marks(t))
    for th in ["hqdefault_live.jpg","maxresdefault_live.jpg"]:
        c, t = req(f"https://i.ytimg.com/vi/{vid}/{th}"); print(th, c, len(t))
print("===== canal @NASA/live")
c,t=req("https://www.youtube.com/@NASA/live"); print(c,len(t),marks(t), re.findall(r'<link rel="canonical" href="([^"]+)"',t)[:1])
c,t=req("https://www.youtube.com/@EarthCam/streams"); print("streams",c,len(t),marks(t), len(re.findall(r'"videoId":"([\w-]{11})"',t)))
