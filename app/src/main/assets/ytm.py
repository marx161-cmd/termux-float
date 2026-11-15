"""Float's YouTube Music helper (termux-float scope 2026-11-14). Float copies it to ~/.config/float-mpv/ytm.py on
every player start and runs it with Termux's python; it prints ONE JSON object.
Login = ~/.config/float-mpv/youtube-cookies.txt (LibreWolf's cookies, pushed daily from comrade by ytm-cookies-push).
Every list is {"items": [...]} of normalised items:
  {"type": "header"|"song"|"album"|"single"|"playlist"|"artist", "id", "title", "sub", "thumb", "dur"}
  song id = videoId, album/single/artist id = browseId, playlist id = playlistId.
Commands: home | new | library | search <q> | album <id> | artist <id> | playlist <id> [n]"""
import json, os, sys, time
from concurrent.futures import ThreadPoolExecutor

COOKIES = os.path.expanduser("~/.config/float-mpv/youtube-cookies.txt")

def out(o):
    sys.stdout.write(json.dumps(o, ensure_ascii=False)); sys.stdout.flush()

def ytm():
    from ytmusicapi import YTMusic
    pairs = []
    for line in open(COOKIES, encoding="utf-8"):
        f = line.rstrip("\n").split("\t")
        if len(f) == 7 and not line.startswith("#"): pairs.append(f"{f[5]}={f[6]}")
    # "authorization: SAPISIDHASH" marks a browser login for ytmusicapi; it recomputes the real hash per request
    return YTMusic(auth={"cookie": "; ".join(pairs), "authorization": "SAPISIDHASH 0_0", "x-goog-authuser": "0",
                         "origin": "https://music.youtube.com",
                         "user-agent": "Mozilla/5.0 (X11; Linux x86_64; rv:140.0) Gecko/20100101 Firefox/140.0"})

def thumb(o):
    t = o.get("thumbnails") or (o.get("thumbnail") or {}).get("thumbnails") or []
    if isinstance(t, dict): t = t.get("thumbnails") or []
    return t[-1]["url"] if t else None

def names(o):
    a = o.get("artists") or []
    if isinstance(a, list): return ", ".join(x["name"] for x in a if isinstance(x, dict) and x.get("name"))
    return o.get("artist") or ""

def item(o, kind=None):
    """Any ytmusicapi result -> normalised item (None when it cannot be opened/played)."""
    if not isinstance(o, dict): return None
    k = kind or (o.get("resultType") or "").lower()
    if o.get("videoId") and k not in ("album", "artist", "playlist"):
        al = (o.get("album") or {}).get("name") if isinstance(o.get("album"), dict) else None
        sub = " · ".join(x for x in (names(o), al) if x)
        return {"type": "song", "id": o["videoId"], "title": o.get("title"), "sub": sub, "thumb": thumb(o),
                "dur": o.get("duration_seconds")}
    if o.get("playlistId") and not o.get("browseId", "").startswith("MPRE") and k != "album":
        return {"type": "playlist", "id": o["playlistId"], "title": o.get("title"),
                "sub": o.get("description") or o.get("author") or names(o) or "playlist", "thumb": thumb(o)}
    b = o.get("browseId") or ""
    if b.startswith("MPRE") or k in ("album", "single", "ep"):
        typ = (o.get("type") or k or "album").lower()
        sub = " · ".join(str(x) for x in (o.get("type"), names(o), o.get("year")) if x)
        return {"type": "single" if typ in ("single", "ep") else "album", "id": b, "title": o.get("title"),
                "sub": sub, "thumb": thumb(o)}
    if b.startswith("UC") or k == "artist":
        return {"type": "artist", "id": b, "title": o.get("artist") or o.get("title"),
                "sub": o.get("subscribers") and f"{o['subscribers']} subscribers" or "artist", "thumb": thumb(o)}
    return None

def items(seq, kind=None):
    return [x for x in (item(o, kind) for o in seq or []) if x]

def header(t): return {"type": "header", "title": t}

def cmd_home(y):
    res = []
    for sec in y.get_home(limit=8):
        got = items(sec.get("contents"))
        if got: res += [header(sec.get("title") or "")] + got
    return res

def cmd_new(y):
    """New albums/singles of the artists the user follows, newest year first (artist pages list newest first)."""
    subs = y.get_library_subscriptions(limit=None)
    this = int(time.strftime("%Y"))
    def releases(a):
        try: art = y.get_artist(a["browseId"])
        except Exception: return []
        got = []
        for key in ("albums", "singles"):
            for i, r in enumerate((art.get(key) or {}).get("results") or []):
                yr = int(r.get("year") or 0) if str(r.get("year") or "").isdigit() else 0
                if yr >= this - 1:
                    it = item(dict(r, artists=[{"name": a.get("artist")}]), "single" if key == "singles" else "album")
                    if it: got.append((yr, i, it))
        return got
    with ThreadPoolExecutor(4) as ex: allr = [r for rs in ex.map(releases, subs) for r in rs]
    allr.sort(key=lambda t: (-t[0], t[1]))
    res, cur = [], None
    for yr, _, it in allr:
        if yr != cur: res.append(header(f"{yr}")); cur = yr
        res.append(it)
    return res, len(subs)

def cmd_library(y):
    pls = y.get_library_playlists(limit=None)
    pls.sort(key=lambda p: p.get("playlistId") != "LM")
    return [{"type": "playlist", "id": p["playlistId"], "title": p.get("title"),
             "sub": f"{p['count']} songs" if p.get("count") else "playlist", "thumb": thumb(p)}
            for p in pls if p.get("playlistId")]

def cmd_search(y, q):
    res, seen = [], set()
    for kind, filt in (("Songs", "songs"), ("Albums", "albums"), ("Artists", "artists"), ("Playlists", "playlists")):
        got = items(y.search(q, filter=filt, limit=12), filt.rstrip("s"))
        got = [g for g in got if (g["type"], g["id"]) not in seen]
        seen |= {(g["type"], g["id"]) for g in got}
        if got: res += [header(kind)] + got
    return res

def cmd_album(y, bid):
    a = y.get_album(bid)
    art = a.get("thumbnails") and a["thumbnails"][-1]["url"]
    tracks = []
    for t in a.get("tracks") or []:
        if not t.get("videoId"): continue
        it = item(t); it["thumb"] = it["thumb"] or art; tracks.append(it)
    title = f"{a.get('title')} · {names(a)} · {a.get('year') or ''}".strip(" ·")
    return [header(title)] + tracks, a.get("title")

def cmd_artist(y, cid):
    a = y.get_artist(cid)
    res = []
    for key, name, kind in (("songs", "Top songs", None), ("albums", "Albums", "album"), ("singles", "Singles & EPs", "single"),
                            ("videos", "Videos", None), ("related", "Fans also like", "artist")):
        sec = a.get(key) or {}
        got = items([dict(r, artists=r.get("artists") or [{"name": a.get("name")}]) for r in sec.get("results") or []], kind)
        if got: res += [header(name)] + got
    return res, a.get("name")

def cmd_playlist(y, pid, n=None):
    p = y.get_playlist(pid, limit=n)
    return [x for x in items(p.get("tracks")) if x["type"] == "song"], p.get("title")

def main(a):
    if not os.path.exists(COOKIES): return out({"error": "not logged in: no youtube-cookies.txt (comrade pushes it)"})
    y, c = ytm(), a[0]
    if c == "home": return out({"items": cmd_home(y)})
    if c == "new":
        r, n = cmd_new(y); return out({"items": r, "following": n})
    if c == "library": return out({"items": cmd_library(y)})
    if c == "search": return out({"items": cmd_search(y, " ".join(a[1:]))})
    if c == "album":
        r, t = cmd_album(y, a[1]); return out({"items": r, "title": t})
    if c == "artist":
        r, t = cmd_artist(y, a[1]); return out({"items": r, "title": t})
    if c == "playlist":
        r, t = cmd_playlist(y, a[1], int(a[2]) if len(a) > 2 else None); return out({"items": r, "title": t})
    out({"error": "unknown command " + c})

try:
    main(sys.argv[1:] or ["home"])
except Exception as e:
    out({"error": f"{type(e).__name__}: {e}"[:400]})
