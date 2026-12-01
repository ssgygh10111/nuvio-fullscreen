"""Patch the decoded NuvioTV APK (apktool output dir) for ARPX / big remux files.

libmpv player (Settings > Playback > Internal Engine > Libmpv):
  * read-ahead cache 64 MiB -> 512 MiB (demuxer-max-bytes), back cache 64 -> 32 MiB
  * network: retry on 5xx / drops, and fetch the file in fresh 32 MiB ranged requests
    (stream-lavf-o), like the desktop/iPhone patches.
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

# const-string vA, "demuxer-max-bytes" ... const-string vB, "67108864" ... invoke-virtual {vX, vA, vB}, ...setOptionString
pat = re.compile(
    r'(const-string(?:/jumbo)? (?P<ka>[vp]\d+), "demuxer-max-bytes"\n(?:(?!invoke).*\n)*?'
    r'\s*const-string(?:/jumbo)? (?P<va>[vp]\d+), )"67108864"(\n(?:(?!invoke).*\n)*?'
    r'\s*(?P<inv>invoke-virtual \{(?P<obj>[vp]\d+), (?P=ka), (?P=va)\}, (?P<m>L[^;]+;->setOptionString\(Ljava/lang/String;Ljava/lang/String;\)V))\n)')
m = pat.search(s)
if not m:
    i = s.find('"demuxer-max-bytes"')
    print(s[i-400:i+600])
    sys.exit("demuxer-max-bytes pattern not found")
ka, va, obj, meth = m.group("ka"), m.group("va"), m.group("obj"), m.group("m")
extra = (f'\n    const-string {ka}, "stream-lavf-o"\n\n'
         f'    const-string {va}, "{LAVF}"\n\n'
         f'    invoke-virtual {{{obj}, {ka}, {va}}}, {meth}\n')
s = s[:m.start()] + m.group(1) + f'"{READ_AHEAD}"' + m.group(4) + extra + s[m.end():]

pat2 = re.compile(r'(const-string(?:/jumbo)? (?P<ka>[vp]\d+), "demuxer-max-back-bytes"\n(?:(?!invoke).*\n)*?'
                  r'\s*const-string(?:/jumbo)? [vp]\d+, )"67108864"')
s, n2 = pat2.subn(lambda mm: mm.group(1) + f'"{BACK}"', s, count=1)
if n2 != 1:
    sys.exit("demuxer-max-back-bytes pattern not found")
open(p, "w", encoding="utf-8").write(s)
print("patched: read-ahead", READ_AHEAD, "back", BACK, "+ stream-lavf-o")
