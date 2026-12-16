import json, re, urllib.request, urllib.error
UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
def req(url):
    r = urllib.request.Request(url, headers={"User-Agent": UA, "Accept-Language": "es-CL,es;q=0.9", "Cookie": "CONSENT=YES+1; SOCS=CAI"})
    try:
        with urllib.request.urlopen(r, timeout=20) as f: return f.status, f.read().decode("utf-8","replace")
    except urllib.error.HTTPError as e: return e.code, ""
def walk(o, out):
    if isinstance(o, dict):
        if "videoId" in o and ("thumbnailOverlays" in o or "title" in o) and ("videoRenderer" not in o):
            ov = json.dumps(o.get("thumbnailOverlays", []))
            st = re.findall(r'"style": "(\w+)"', ov)
            badges = re.findall(r'"style": "(BADGE_STYLE_TYPE_\w+)"', json.dumps(o.get("badges", [])))
            t = o.get("title", {}); t = t.get("runs",[{}])[0].get("text") if "runs" in t else t.get("simpleText")
            out.append((o["videoId"], st, badges, (t or "")[:60]))
        for v in o.values(): walk(v, out)
    elif isinstance(o, list):
        for v in o: walk(v, out)
def streams(path):
    c, t = req(f"https://www.youtube.com/{path}/streams?hl=es")
    m = re.search(r"var ytInitialData = (\{.*?\});</script>", t)
    if not m: print(path, c, "sin ytInitialData", len(t)); return
    out = []; walk(json.loads(m.group(1)), out)
    seen=set(); print("##", path, c, len(out))
    for x in out:
        if x[0] in seen: continue
        seen.add(x[0]); print("  ", x)
for vid in ["CeFQ33_otoo","ZxCeWQ3Lcig","sYKt3OzAAb0"]:
    c,t=req(f"https://www.youtube.com/oembed?format=json&url=https://www.youtube.com/watch?v={vid}")
    print(vid, c, json.loads(t).get("author_url") if c==200 else t)
for p in ["@EarthCam","@NASA","@LiveCamNatal","@TOKYOTOWER333","channel/UCfS5_X4LiZJV5vq6z7itypA"]:
    streams(p)
# author of Ledrium
c,t=req("https://www.youtube.com/oembed?format=json&url=https://www.youtube.com/watch?v=CeFQ33_otoo")
streams(json.loads(t)["author_url"].split("youtube.com/")[1])
