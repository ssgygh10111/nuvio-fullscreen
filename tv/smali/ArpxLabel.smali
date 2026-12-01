.class public final Lcom/nuvio/tv/ArpxLabel;
.super Ljava/lang/Object;
.source "ArpxLabel.java"

# ARPX patch: name for subtitles that come from the Plex server (ARPX).
# Arabic -> "ARPX عربي", English -> "ARPX English", other languages -> null (keep the app's own title).

.method public static forLang(Ljava/lang/String;)Ljava/lang/String;
    .registers 3

    if-nez p0, :check

    const/4 v0, 0x0
    return-object v0

    :check
    const-string v0, "ara"
    invoke-virtual {p0, v0}, Ljava/lang/String;->equalsIgnoreCase(Ljava/lang/String;)Z
    move-result v1
    if-nez v1, :arabic

    const-string v0, "ar"
    invoke-virtual {p0, v0}, Ljava/lang/String;->equalsIgnoreCase(Ljava/lang/String;)Z
    move-result v1
    if-nez v1, :arabic

    const-string v0, "eng"
    invoke-virtual {p0, v0}, Ljava/lang/String;->equalsIgnoreCase(Ljava/lang/String;)Z
    move-result v1
    if-nez v1, :english

    const-string v0, "en"
    invoke-virtual {p0, v0}, Ljava/lang/String;->equalsIgnoreCase(Ljava/lang/String;)Z
    move-result v1
    if-nez v1, :english

    const/4 v0, 0x0
    return-object v0

    :arabic
    const-string v0, "ARPX عربي"
    return-object v0

    :english
    const-string v0, "ARPX English"
    return-object v0
.end method
