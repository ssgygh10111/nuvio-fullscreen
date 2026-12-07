#!/usr/bin/env python3
"""TV 4 hooks on top of tv/patch_tv.py (run after it, on the same apktool -r decode dir):
 - NuvioApplication.onCreate(): first call com.arpx.tv4.Arpx.onAppCreate(this) (recommended player settings, once)
 - androidx.media3 ExoPlayerImpl.release(): call com.arpx.tv4.Arpx.afterPlayerRelease() before returning (free memory)
 - androidx.media3 ExoPlayerImpl constructor (the one that calls BasePlayer.<init>): call Arpx.onPlayerCreated()
   before returning, so the memory watch knows a video is open
The Arpx class itself is added to the APK as an extra classesN.dex by the workflow."""
import os, re, sys

root = sys.argv[1]

def find(rel):
    hits = [os.path.join(root, d, rel) for d in sorted(os.listdir(root))
            if d.startswith("smali") and os.path.isfile(os.path.join(root, d, rel))]
    if len(hits) != 1:
        sys.exit("expected one %s, found %d" % (rel, len(hits)))
    return hits[0]

# 1) Application.onCreate
app = find("com/nuvio/tv/NuvioApplication.smali")
t = open(app, encoding="utf-8").read()
m = re.search(r"(\.method public (?:final )?onCreate\(\)V\n\s*\.locals \d+\n)", t)
if not m:
    sys.exit("NuvioApplication.onCreate not found")
if "Lcom/arpx/tv4/Arpx;->onAppCreate" not in t:
    t = t[:m.end()] + "\n    invoke-static {p0}, Lcom/arpx/tv4/Arpx;->onAppCreate(Landroid/content/Context;)V\n" + t[m.end():]
    open(app, "w", encoding="utf-8").write(t)
print("hooked", app)

# 2) ExoPlayerImpl.release()
exo = find("androidx/media3/exoplayer/ExoPlayerImpl.smali")
t = open(exo, encoding="utf-8").read()
a = t.index(".method public release()V")
b = t.index(".end method", a)
body = t[a:b]
n = body.count("return-void")
if n == 0:
    sys.exit("ExoPlayerImpl.release has no return-void")
if "afterPlayerRelease" not in body:
    body = body.replace("return-void", "invoke-static {}, Lcom/arpx/tv4/Arpx;->afterPlayerRelease()V\n\n    return-void")
    t = t[:a] + body + t[b:]
    open(exo, "w", encoding="utf-8").write(t)
print("hooked", exo, "returns:", n)

# 3) ExoPlayerImpl constructor -> onPlayerCreated()
t = open(exo, encoding="utf-8").read()
if "onPlayerCreated" not in t:
    done = 0
    pos = 0
    while True:
        a = t.find(".method public constructor <init>(", pos)
        if a < 0:
            break
        b = t.index(".end method", a)
        body = t[a:b]
        if "Landroidx/media3/common/BasePlayer;-><init>()V" in body and "return-void" in body:
            body = body.replace("return-void", "invoke-static {}, Lcom/arpx/tv4/Arpx;->onPlayerCreated()V\n\n    return-void")
            t = t[:a] + body + t[b:]
            done += 1
            b = a + len(body)
        pos = b
    if done != 1:
        sys.exit("expected one ExoPlayerImpl constructor calling BasePlayer.<init>, hooked %d" % done)
    open(exo, "w", encoding="utf-8").write(t)
print("hooked ExoPlayerImpl constructor")
