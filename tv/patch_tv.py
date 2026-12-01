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
