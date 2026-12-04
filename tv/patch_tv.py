"""Patch the decoded NuvioTV APK (apktool output dir) for ARPX / big remux files.

libmpv player (Settings > Playback > Internal Engine > Libmpv):
  * read-ahead cache 64 MiB -> 512 MiB (demuxer-max-bytes), back cache 64 -> 32 MiB
  * network: retry on 5xx / drops, and fetch the file in fresh 32 MiB ranged requests
    (stream-lavf-o), like the desktop/iPhone patches; 10 s network timeout
  * after a stall, resume only with 5 s buffered (cache-pause-wait), not 1 s
Fails loudly when the code it expects is not there.
"""
import os, re, sys

root = sys.argv[1]
READ_AHEAD = str(512 * 1024 * 1024)
BACK = str(32 * 1024 * 1024)
LAVF = ("reconnect=1,reconnect_streamed=1,reconnect_on_network_error=1,reconnect_on_http_error=5xx,"
        "reconnect_delay_max=600,reconnect_delay_total_max=1500,request_size=33554432,multiple_requests=0")

hits = []
for dp, dn, fn in os.walk(root):
    for f in fn:
        if f.endswith(".smali"):
            p = os.path.join(dp, f)
            s = open(p, encoding="utf-8").read()
            if '"demuxer-max-bytes"' in s and '"cache-on-disk"' in s:
                hits.append(p)
if len(hits) != 1:
    sys.exit(f"expected 1 smali with the mpv options, found {len(hits)}: {hits}")
p = hits[0]
s = open(p, encoding="utf-8").read()
print("file:", p)

lines = s.split("\n")
def find(pred, start=0):
    for i in range(start, len(lines)):
        if pred(lines[i]):
            return i
    return -1
INV = re.compile(r'\s*invoke-virtual \{(?P<obj>[vp]\d+), (?P<k>[vp]\d+), (?P<v>[vp]\d+)\}, (?P<m>L[^;]+;->setOptionString\(Ljava/lang/String;Ljava/lang/String;\)[IV])')

# 1) demuxer-max-bytes: 64 MiB -> READ_AHEAD, then add stream-lavf-o right after it
k = find(lambda l: '"demuxer-max-bytes"' in l)
if k < 0: sys.exit("demuxer-max-bytes not found")
inv = find(lambda l: INV.match(l) is not None, k)
m = INV.match(lines[inv])
obj, kr, vr, meth = m.group("obj"), m.group("k"), m.group("v"), m.group("m")
c = find(lambda l: re.match(r'\s*const-string(/jumbo)? %s, "67108864"' % vr, l) is not None, k)
if c < 0 or c > inv: sys.exit("value register for demuxer-max-bytes not found")
lines[c] = lines[c].replace('"67108864"', '"%s"' % READ_AHEAD)
EXTRA = [("stream-lavf-o", LAVF),
         # after a stall, wait for 5 s of video instead of 1 s: no more "play 1 s, stop" loops
         ("cache-pause-wait", "5"),
         # give up on a dead connection after 10 s (default 60) so the retry starts sooner
         ("network-timeout", "10")]
add = []
for key, val in EXTRA:
    add += ['', '    const-string %s, "%s"' % (kr, key), '', '    const-string %s, "%s"' % (vr, val), '',
            '    invoke-virtual {%s, %s, %s}, %s' % (obj, kr, vr, meth)]
add += ['', '    const-string %s, "%s"' % (vr, READ_AHEAD)]
lines[inv+1:inv+1] = add

# 2) demuxer-max-back-bytes: set BACK right before its call
k2 = find(lambda l: '"demuxer-max-back-bytes"' in l)
if k2 < 0: sys.exit("demuxer-max-back-bytes not found")
inv2 = find(lambda l: INV.match(l) is not None, k2)
m2 = INV.match(lines[inv2])
lines[inv2:inv2] = ['    const-string %s, "%s"' % (m2.group("v"), BACK), '']
s = "\n".join(lines)
open(p, "w", encoding="utf-8").write(s)
print("patched: read-ahead", READ_AHEAD, "back", BACK, "+ stream-lavf-o via", meth)

# 3) Plex server subtitles: label "ARPX عربي" / "ARPX English" (Subtitle.label), via com/nuvio/tv/ArpxLabel
import shutil
plex = None
for dp, dn, fn in os.walk(root):
    for f in fn:
        if f.endswith(".smali"):
            q = os.path.join(dp, f)
            t = open(q, encoding="utf-8").read()
            if 'const-string v7, "plex:"' in t or ('"plex:"' in t and "Lcom/nuvio/tv/domain/model/Subtitle;-><init>" in t):
                plex = q
if not plex:
    sys.exit("Plex subtitle builder not found")
t = open(plex, encoding="utf-8").read()
i = t.index('"plex:"')
j = t.index("Lcom/nuvio/tv/domain/model/Subtitle;-><init>", i)
blk = t[i:j]
#mlang = re.search(r'move-object (v\d+), v\d+\n(?:\s*\n|\s*\.line \d+\n)*\s*goto :goto_\d+\n(?:.*\n)*?\s*const-string v\d+, "und"', blk)
# lang register = the register that holds the language before the Subtitle constructor: find "const-string vX, \"und\"" then the move-object into the final lang reg
rng = re.search(r'invoke-direct/range \{v(\d+) \.\. v(\d+)\}, Lcom/nuvio/tv/domain/model/Subtitle;', t[j-80:j+60])
if not rng:
    sys.exit("Plex subtitle constructor not found")
this = int(rng.group(1))
# registers: this, id, url, lang, addonName, addonLogo, isStreamProvided, headers, label, mask, marker
lang_reg, label_reg, mask_reg = "v%d" % (this + 3), "v%d" % (this + 8), "v%d" % (this + 9)
lab = re.search(r'const(?:/4|/16) %s, 0x0\n' % label_reg, blk)
mask = re.search(r'const/16 %s, 0x80\n' % mask_reg, blk)
if not (lab and mask):
    sys.exit("Plex subtitle constructor pattern changed")
newlab = '    invoke-static {%s}, Lcom/nuvio/tv/ArpxLabel;->forLang(Ljava/lang/String;)Ljava/lang/String;\n\n    move-result-object %s\n' % (lang_reg, label_reg)
blk2 = blk[:lab.start()] + newlab + blk[lab.end():]
blk2 = blk2.replace(mask.group(0), "const/16 %s, 0x0\n" % mask_reg, 1)
t = t[:i] + blk2 + t[j:]
open(plex, "w", encoding="utf-8").write(t)
dst = os.path.join(root, "smali_classes4", "com", "nuvio", "tv")
os.makedirs(dst, exist_ok=True)
shutil.copy(os.path.join(os.path.dirname(os.path.abspath(__file__)), "smali", "ArpxLabel.smali"), dst)
print("patched Plex subtitle label in", plex, "lang", lang_reg, "label", label_reg)

# 4) Server episode match: allow the Plex air date to be up to 6 days off the catalog date (app default: 2).
#    ARPX often has a different (local / Arabic) air date, so "Plex · ARPX" did not show on some episodes.
DRIFT_RE = re.compile(
    r'(->\w+\(Ljava/lang/String;\)Ljava/lang/Long;(?:\n[^\n]*){1,60}?'
    r'invoke-static(?:/range)? \{[vp]\d+(?: \.\.|,) [vp]\d+\}, Ljava/lang/Math;->abs\(J\)J\n(?:\s*\n|\s*\.line \d+\n)*'
    r'\s*move-result-wide [vp]\d+\n(?:\s*\n|\s*\.line \d+\n)*\s*const-wide/16 [vp]\d+, )0x2(\n(?:\s*\n|\s*\.line \d+\n)*\s*cmp-long)')
hits = []
for dp, dn, fn in os.walk(root):
    for f in fn:
        if f.endswith(".smali"):
            q = os.path.join(dp, f)
            t = open(q, encoding="utf-8").read()
            if "Ljava/lang/Math;->abs(J)J" in t and "(Ljava/lang/String;)Ljava/lang/Long;" in t:
                for m in DRIFT_RE.finditer(t):
                    hits.append((q, m))
if len(hits) != 1:
    sys.exit("air-date drift pattern: %d matches" % len(hits))
q, m = hits[0]
t = open(q, encoding="utf-8").read()
t = t[:m.start()] + m.group(1) + "0x6" + m.group(2) + t[m.end():]
open(q, "w", encoding="utf-8").write(t)
print("patched air-date drift 2 -> 6 days in", q)
