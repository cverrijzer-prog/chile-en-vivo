import json, re, urllib.request, urllib.error
UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
def req(url):
    r = urllib.request.Request(url, headers={"User-Agent": UA, "Accept-Language": "es-CL,es;q=0.9", "Cookie": "CONSENT=YES+1; SOCS=CAI"})
    try:
        with urllib.request.urlopen(r, timeout=20) as f: return f.status, f.read().decode("utf-8","replace")
    except urllib.error.HTTPError as e: return e.code, ""
def items(o, out):
    if isinstance(o, dict):
        for k in ("videoRenderer","gridVideoRenderer","lockupViewModel","richItemRenderer"):
            pass
        if "lockupViewModel" in o:
            l = o["lockupViewModel"]; s = json.dumps(l, ensure_ascii=False)
            out.append(("lockup", l.get("contentId"), sorted(set(re.findall(r'"(?:badgeStyle|style|animatedText|text)": "([^"]{1,40})"', s)))[:12]))
        if "videoRenderer" in o:
            v = o["videoRenderer"]; s = json.dumps(v, ensure_ascii=False)
            out.append(("vr", v.get("videoId"), sorted(set(re.findall(r'"(?:style|text|simpleText|label)": "([^"]{1,50})"', s)))[:15]))
        for v in o.values(): items(v, out)
    elif isinstance(o, list):
        for v in o: items(v, out)
for p in ["@earthcam","@Ledrium","@NASA"]:
    c, t = req(f"https://www.youtube.com/{p}/streams?hl=es")
    m = re.search(r"var ytInitialData = (\{.*?\});</script>", t)
    print("##", p, c, bool(m))
    if not m:
        i=t.find('"videoId"'); print(t[i-300:i+300]); continue
    out=[]; items(json.loads(m.group(1)), out)
    for x in out[:12]: print("  ", x)
    if not out:
        s=m.group(1); i=s.find('"videoId"'); print(s[i-1500:i+500])
