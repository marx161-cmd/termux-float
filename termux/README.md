# Termux side of Float's music UI (2026-11-14)

Installed on the Pixel by copying (not packaged):
- `music` -> `~/bin/music`: yazi on `~/music-hub` = Local (-> /sdcard/Music) + YouTube Music (-> ~/ytm).
- `floatctl` -> `~/bin/floatctl`: drives Float's mpv over `$PREFIX/tmp/float-mpv.sock`
  (play / album / playdir / ytm / toggle / next / prev / stop); starts PlayerService when the player is not running.
- `ytm-sync` -> `~/bin/ytm-sync`: YouTube Music as folders in ~/ytm: Suggestions (YT Music home sections) + New
  releases (albums/singles of followed artists, this + last year, rescanned after 6 h). Songs = `*.ytm` stubs (one JSON
  line), openable folders carry `.ytm-src` + `.thumb`; `ytm-sync fill DIR` fills an album/playlist/artist on first
  visit (yazi init.lua cd hook). NO user playlists here on purpose (user: Float's overlay has them).
- `yazi/` -> `~/.config/yazi/`: tap = highlight (cover preview), tap again = open (folder: enter; song: Float plays
  it + the rest of its folder; .ytm = audio only). music-cover plugin: local .cover.jpg / first album's, YT covers
  downloaded on first preview (bigger googleusercontent size).

Push: `scp -P 8022 music floatctl ytm-sync system@100.69.13.12:bin/ && scp -P 8022 -r yazi/* system@100.69.13.12:.config/yazi/`
