# scope.md — Float player (Termux:Float → mpv player)

Append-only. Decisions are never edited or deleted; changes get a new dated
entry below saying what changed and why.

---

## 2026-11-07 — Initial scope (agreed with user in chat, before implementation)

**Why.** The VLC fork (`com.termux.vlc`, `~/builds/android/vlc-android`) is
"more broken than not" after several fix rounds: Browse tab loops and never
finishes, swiping the app away stops playback, opening from MiXplorer often
gets stuck on the previous video. All three come from VLC's architecture
(native medialibrary, playback tied to the Activity, single reused
VideoPlayerActivity). Decision: stop patching VLC and build a new player.

**What.** Hijack the unused Termux:Float (`com.termux.window`, UID 1000 system
app) as the player host. No separate player app. Engine = libmpv from the Termux
prefix, linked against the monster ffmpeg build (ffmpeg master, sonames 63).

### Decisions

1. **Engine: libmpv, not raw ffmpeg, not Media3.** Hand-writing A/V sync,
   rendering and subtitles on top of ffmpeg was rejected as months of work; Media3
   was rejected because it cannot run arbitrary lavfi graphs (whisper, VapourSynth,
   …) and has weaker subtitles. mpv is the UI-less player layer over our ffmpeg.
2. **Rebuild mpv properly** in our `termux-packages` tree (the one under
   `~/builds/android/termux_ffmpeg_master/termux-packages/`), shipped as a
   local-repo `.deb` like ffmpeg:
   - Android GPU context(s) (EGL and/or Vulkan on an Android `wid` surface) so mpv
     renders directly into Float's window. The libmpv render-API workaround was
     considered and rejected by the user ("do it properly").
   - **Hardware decode must work.** Live check 2026-11-07: Termux mpv
     `--hwdec=mediacodec-copy` HANGS on a plain H.264 file (process had to be
     killed). ffmpeg docs already list "MediaCodec hangs from the CLI" (8.0 too).
     Unconfirmed hypothesis: ffmpeg's JNI MediaCodec path hangs without a JVM;
     fix candidates = ffmpeg NDK MediaCodec path, and/or loading libmpv inside
     the JVM process. Zero-copy MediaCodec is the target (also the clean HDR path).
   - Terminal `mpv` gets the same fixes.
3. **Float becomes the player** (its floating terminal is replaced):
   - A **service** owns mpv, one overlay window and the MediaSession. No player
     Activity exists → nothing to swipe away; playback stops only on explicit stop.
   - Overlay window can drop down over any app, shrink, or go invisible.
   - **MiXplorer / ACTION_VIEW:** an invisible trampoline Activity hands the URI to
     the service and finishes. A new file ALWAYS replaces the current one.
4. **Playback modes** (user requirement: no battery burn like last mpv attempt):
   - **Video:** window visible, video decoded (hardware).
   - **Audio:** no window, controls only via notification/island. **Video decoding
     is OFF** (`vid=no`), not merely hidden — also when playing the audio of a
     video file.
   - Hiding the window → Audio mode; showing it → Video mode (decoder re-inits at
     the current position, short hitch accepted). Screen off → Audio; screen on →
     Video only if the window was visible before. Pure audio files open in Audio.
   - Done-check: video file in Audio mode for minutes ≈ plain music CPU/GPU, and no
     leftover decoder threads/processes afterwards.
5. **External control:** MediaSession (notification, crDroid island, lockscreen,
   BT/headset keys) + mpv IPC socket in the Termux prefix (Termux scripts,
   Cybersyn, comrade over SSH).
6. **Cybersyn desktop relay → into the player, REMOTE CONTROL ONLY.** The player's
   session can show/control comrade's MPRIS playback (status over MQTT, `mpris.*`
   commands, 👍/👎 thumbs via `shader-music`), replacing Cybersyn's media card
   (`MediaContextSource.kt`). Own plain MQTT connection, no Cybersyn code. **No
   handoff** between devices (user: files differ between phone and comrade, not
   needed).
7. **VLC and mpvEx stay installed** until the new player has proven itself; then
   decide about dropping them.

### Build order (each step proven before the next)
1. mpv `.deb` rebuild with Android GPU context + working MediaCodec — proven by
   terminal mpv hardware-decoding H.264 and AV1 HDR10 test files without hanging.
2. Bare Float player service: plays a file in the overlay; survives swipe-away and
   screen off.
3. MiXplorer open, new file replaces current.
4. Audio mode (decoder off) + battery measurement.
5. MediaSession, then IPC socket.
6. Window controls: drag, resize, drop down, hide, seek bar.
7. Cybersyn relay remote control (decision 6).

### Out of scope for v1 (own entry later)
- System-wide media hub: controlling other apps' sessions, taking over media
  buttons as a priv-app (`MEDIA_CONTENT_CONTROL`).
- True HDR output in the overlay window (v1 may tone-map).

### Open
- Float's existing `TermuxFloatDreamService` (commit bd80bee) — keep or drop when
  the terminal is replaced. Ask the user.

---

## 2026-11-07 — Open item resolved: DreamService

`TermuxFloatDreamService` (bd80bee) never worked (user). **Keep the hook** (service
class + manifest entry) when the terminal is replaced; later goal = screensaver
video playback through the same mpv service. Not part of v1 build order; own entry
when picked up.

---

## 2026-11-07 — MediaCodec hang: root fix = termux-binder-pool (user: "solve this at the root")

Cause (to be proven by plan 1, Task 1): programs started from Termux are separate
native processes with 0 binder threads (verified: Termux app 15, its bash child 0),
so MediaCodec callbacks never arrive. Fix for ALL Termux programs, not per program:
new preload package `termux-binder-pool` (LD_PRELOAD via profile.d, after
termux-exec) that starts the binder thread pool lazily, only when a process first
calls a callback-receiving NDK API (MediaCodec/ImageReader/Camera). Not eager:
shells fork constantly and binder is not fork-safe. Replaces the earlier idea of
patching ffmpeg (no ffmpeg rebuild). Execution: inline, this session.

---

## 2026-11-07 — build step 1 DONE (plan 1)

MediaCodec hang solved at the root by `termux-binder-pool` (cause: no binder pool in CLI processes + Termux
libandroid-stub loads system libs in a 2nd linker namespace → two libbinder copies). mpv 0.41.0-7 with Android
GPU contexts, `mediacodec_embed`, Vulkan, AImageReader zero-copy; both pinned 1001 from the homelab repo.
`mpv-hwdec-test.sh --ffmpeg`: 13/13 PASS over SSH and in-app (H.264, HEVC10, VP9, AV1 HDR10, VVC fallback, seek,
kill, lazy, fork, ffmpeg dec+enc). Known: copy mode is 8-bit for 10-bit content → the player must use zero-copy.
Next: Float player plan (build order step 2).

---

## 2026-11-07 — final review fixes (plan 1)

- Correction to the entry above: "the player must use zero-copy" stands, but that zero-copy keeps 10-bit is EXPECTED,
  not proven — make it the first test of the Float plan.
- mpv rev 8 links termux-binder-pool directly (non-login `ssh host mpv …` hung with rev 7). libplacebo pinned
  7.387.* on the phone. Test suite now 18 cases (adds hi10 profile fallback — hardware actually accepts it, PSNR 62.9 dB
  vs software; zero-copy/auto without surface; mid-stream seek; non-login; gap-free AV1 frame count; never touches the
  user's own mpv/ffmpeg).

---

## 2026-11-07 — Float plan 2 (build steps 2–4) written; IPC socket moved earlier

Plan: `docs/plans/2026-11-07-float-player-core.md`. The mpv IPC socket
(`$PREFIX/tmp/float-mpv.sock`, decision 5) is set up in step 2 instead of step 5, because the phone tests
drive and read the player through it. MediaSession stays in step 5. Window button look (step 6) waits for
the user's reference screenshots; icons = Material Symbols tinted teal #66FFE8 / red #FF0062 (proposed).
Implementation: Java (matches the app), JNI bridge dlopens Termux's libmpv at runtime.

---

## 2026-11-07 — CHANGE to decision 3: no custom floating window; transparent player screen + native PiP

User: the player opens as ONE full-screen, **transparent** player on top of whatever is on screen (video +
controls; for music just controls over the see-through background — same transparency idea as the Termux
look/backdrop work). The small floating mode is **native Android PiP**, docked by the existing crDroid PiP
STASH_TYPE_TOP status-bar patch — no own floating/drop-down window (replaces "overlay window can drop down,
shrink" from decision 3). Consequences:
- The player screen is a translucent `PlayerActivity` (only Activities can enter PiP). It is excluded from
  recents and never owns playback: `PlayerService` keeps mpv; the Activity only lends its surface.
- Closing the screen or the PiP → Audio mode (video decoder off), playback continues (assumed from "swipe-away
  never stops"; user may still say otherwise).
- Video surface sized to the video's aspect inside the screen; letterbox area transparent.
- Plan 2 updated accordingly (Task 2 rewritten; Tasks 1, 3, 4 wording).

---

## 2026-11-07 — Plan 2 Task 1 results: libmpv runs inside Float; zero-copy HDR proven

- Float (app process) dlopens Termux's libmpv fine. Needed on the way: FGS type `mediaPlayback` (Android 16
  enforces it even at targetSdk 28 — the old TermuxFloatService crashes for the same reason, which is probably
  why the old Float never worked), and mpv rev 9 (Android EGL instead of Termux libglvnd).
- Probe on the AV1 HDR10 fixture: `gpu`+`mediacodec-copy` ✅ · `gpu`+`mediacodec` (zero-copy into GL) ✅ 8-bit
  RGB out (mpv tone-maps) · `mediacodec_embed`+`mediacodec` ✅ **10-bit P010, dataspace BT2020_ITU_PQ** (true HDR
  to the display) · `gpu-next` ❌ (vo fails on the PowerVR, not used).
- Default from now on: `vo=gpu`, `hwdec=mediacodec` (zero-copy; mpv shaders, subtitles, OSD and filters work).
  HDR files (PQ/HLG): `vo=mediacodec_embed` for real HDR — trade-off: mpv can't draw subtitles/OSD onto that
  surface (app controls are unaffected). Proposed auto-switch per file; user to confirm.

---

## 2026-11-08 — Plan 2 (build steps 2–4) done

Player works end to end; user confirmed live: transparency, PiP docking, one-swipe PiP, MiXplorer switching,
screen recordings. Decisions taken on the way (details in git log / docs 80):
- **Always PiP:** leaving a playing video (swipe home, Back, app switch) = PiP. Lawnchair's gesture path refuses
  PiP, so the player relaunches itself into PiP (guarded against loops). Closing the PiP = audio only.
- **Audio mode = video decoding follows the surface** (no separate mode controller); screen off → audio at once.
  Battery: video in audio mode 5.8 % CPU vs plain audio 5.9 %, no GPU.
- Audio-only files play **without** the player screen until window controls exist (step 6).
- HDR: `mediacodec_embed` proven 10-bit/PQ; auto-switch per file still awaits the user's OK (subtitle trade-off).
Next: plan 3 = MediaSession/island pill (step 5), window controls (step 6, user references first), comrade
remote (step 7).

## 2026-11-08 — plan 2 final review fixed (c64d402)
Fresh review: 0 critical, 6 important, all fixed with tests (shutdown races, IPC quit zombie, exported opener now
whitelists content/http(s)/shared-storage files only, no video decoding without a surface, stale surface events,
interim notification Play/Pause/Stop). 7 minors deferred (listed in the c64d402 commit's session summary / docs 80).

## 2026-11-08 — plan 3 written (steps 5–7)
`docs/plans/2026-11-08-float-player-session-remote.md`: (1) local MediaSession + MediaStyle notification replaces
the interim one, island pill behaviour checked live; (2) hardening of the plan-2 minors a user can hit (missing/old
libmpv notification, fd leak, onDestroy cleanup); (3) comrade remote = own Paho MQTT client + 2nd session
"comrade", album art via Termux ssh, Cybersyn's media card disabled via cybersynctl; (4) player buttons — blocked
until the user sends reference screenshots. HDR auto-switch still an open user decision.

## 2026-11-08 — plan 3 built; divergences from the plan (flagged by the final review)
- **Comrade remote = its own always-running `RemoteService`** (started at boot / app update / any file open; plain
  started service, foreground only while comrade has a player), not part of `PlayerService` as the plan sketched —
  the card must exist when nothing plays locally. State file `$PREFIX/tmp/float-remote.status`.
- **Cybersyn's card retired by a code change** (Cybersyn 0.2.81, 3c8c7237): it was hard-coded always-on, not a profile,
  so `cybersynctl` could not switch it off.
- **Media keys:** headset/BT keys go to the local player while a file is loaded (Android routes keys to the app
  that last played AUDIO and re-picks only when audio starts; the comrade card plays none — measured, forcing a
  re-pick left keys going nowhere). Comrade is controlled with its card buttons. Android also hands the key session to
  the comrade card (even inactive) when it appears/plays/disappears, so a playing local file re-asserts itself with a
  silent PAUSED->PLAYING session blip (no audio pause). `MediaKeys` keeps the sessions'
  active flags sensible (last to start playing; a finished/stopped local file shows STOPPED and gives up).
- **Island pill:** a MediaStyle notification already shows as the normal media card in the island (user screenshot) —
  no progress-bar trick needed.
- **Controls:** plain Material for now (user: "just wire in google's material stack, optics bit by bit"); music opened
  by the user now gets the see-through controls screen.
- HDR auto-switch: still the user's open decision.

## 2026-11-08 — HDR auto-switch approved; own file browser (user)
- **HDR:** user OK without mpv subtitles/OSD on HDR files ("maybe 1 video with usable subtitles"): PQ/HLG video ->
  `vo=mediacodec_embed` per file, every new file starts on `vo=gpu` again. No subtitle overlay.
- **Browser:** own touch browser, not the mpv-file-browser Lua script (keyboard-only, drawn with mpv's OSD = tiny on a
  phone and gone in HDR mode). Scope from the user: only the Pixel's Music and Movies folders (no media library, no
  scanning), tabs Videos / Music / Favorites, star = favorite (files and folders). Tap video = play; tap song = play
  it and queue the rest of that folder. Same see-through Material look as the controls. Opened from a folder button in
  the controls and a launcher icon (changes the 2026-11-08 "no launcher icon" ruling: now there is something to open).
- **Later:** comrade's media folder over Samba (needs smb:// support in our ffmpeg/mpv — check first).

## 2026-11-08 — HDR auto-switch + browser built; editor idea for plan 4
- Built + tested: HDR auto-switch (PQ layer confirmed, back to `gpu` on the next SDR file); browser (Videos/Music/
  Favorites, tap = play + queue rest of folder for videos AND music (user), ▶ on folders = play folder incl.
  subfolders (user: "playing folders is important"), long-press = queue, star = favorite; launcher icon "Player",
  folder button in the controls).
- **Plan 4 idea (user): lightweight editor mode.** Uses: light cutting, colour correction, sharpening, then shrinking
  the file while keeping quality. Sketch: mark in/out on the seek bar (preview as mpv A-B loop), export lossless
  (`-c copy`, keyframe-accurate) or exact (re-encode, hardware encoder via termux-binder-pool, HEVC 10-bit keeps
  HDR), filters from the monster ffmpeg (eq/curves/LUT, cas/unsharp), size = HEVC/AV1 at a quality target; export in
  the background with an island progress pill. Not started; needs its own scope round with the user.

## 2026-11-08 — touch gestures replace most buttons (user design)
User rejected the VLC-style gesture set (double-tap jumps, volume/brightness drags) and specified:
- **Tap on empty space** = menu (seek bar, browser, close, PiP …); the middle of the screen stays free otherwise.
- **Horizontal drag** = scrub (live picture; slow = fine, fast = whole file). No ±10 s jumps anywhere (buttons removed).
- **Vertical drag, left half** = zoom (fit -> fill -> beyond), centred; no pan (horizontal drag is the scrub).
- **Play/pause** = invisible tap zone top right, below the status bar's clock/battery. No visible button needed.
- **Pinch in** = the video shrinks under the fingers and goes into PiP from that spot (seamless); released early =
  springs back. **Pinch + twist** = rotate with the fingers, past ~45° -> landscape (twist back -> portrait).
- Volume/brightness = system as usual. Right half vertical drag: free for later. Music screen: taps only.
- Back gesture is only on the right edge, half height (user) -> no edge exclusion needed.
Multi-touch (pinch/twist) can't be injected by `input` -> those are checked live by the user.

## 2026-11-08 — cyberpunk skin (user)
Teal/red skin from the approved stack pieces: cut-corner panels with a thin red border (extra-keys / SpectreBoard look),
teal icons, red playhead/close; Storopia (the user's font, read from the system font dirs) for all player text and mpv's
OSD/subtitles; music screen = see-through + dark dim (like Termux over the wallpaper). Beat glitch on the menu panels =
Termux's extrakeys burst, file `~/shaders/player/menu.agsl` (hot-reload; repo copy shaders/player/), also fired when the
menu opens and when a scrub/zoom starts. Neko (Termux pet sheet `~/.termux/pets/neko_*`) on the seek bar (sleeps when
paused, runs with the playhead/scrub) and napping in the browser. Layout change: play/pause moved to the top right of the
menu (= where the invisible tap zone is), browser/PiP/close to the bottom panel. Also fixed the beat clocks in Termux,
SpectreBoard, shaderfx and ShaderEditor: they took the comrade card (now Float's) for local music.

## 2026-11-12 — video docked at the top + slidable; controls decoupled into their own overlay (user)
User: "the video spawns mid screen with unnecessary dead space everywhere, can we have it dock at the top for
fullscreen if it doesn't fill, allowing me to slide up down, and put the controls in a separate overlay?"
- **Dock:** a video that doesn't fill the screen height sits at the top (top edge = status bar bottom), not centred.
  Taller than the screen (zoomed) = centred as before. Landscape usually fills the height = unchanged.
- **Slide:** vertical drag on the RIGHT half (the slot left "free for later" on 2026-11-08) moves the video up/down,
  clamped to the screen; position remembered (prefs) for the next video. Left half vertical = zoom, unchanged.
- **Controls = separate overlay windows** (`TYPE_APPLICATION_OVERLAY`, owned by `PlayerService`, one window per panel,
  not focusable, touches outside the panels go to the video), no longer views inside `PlayerActivity`. Shown while the
  player is resumed full-size; removed on PiP / leaving / browser. Fallback if the overlay is refused: panels go back
  inside the activity (old behaviour). Needs `SYSTEM_ALERT_WINDOW` (appop allow on the Pixel).
- Same day, also fixed: crash `setPictureInPictureParams: Can't find activity` — PiP swiped away left the service
  pointing at the dead activity (onStop ran while still "in PiP"); `clearUi(this)` in onStop + onDestroy, params
  update guarded. Ships together with this (user: "wait for decouple").

## 2026-11-12 (later) — controls = pull-out SHELF at the upper-left edge, pinned in portrait (user)
User: the overlay alone "isn't really solving the space issue ... give the controls a dedicated place, like a shelf
left upper screen edge?" -> picked the **pull-out tab** layout, then: "couldn't it be there permanently?"
- Replaces the top/bottom panels (this supersedes the panel part of the entry above; still its own overlay window).
- **Tab** peeks from the left edge below the status bar; tap = toggle, swipe right = out, left = in. **Shelf**
  (236 dp): title, play/pause, browser, PiP, close, seek bar + neko, time. Tap on the video still toggles it.
- **Portrait = pinned:** the shelf stays out, no auto-hide, and the video docks BELOW the shelf (slide offset counts
  from there), so nothing covers the picture. Folding it in by hand doesn't move the video (no jumping).
  **Landscape** (video fills the height) = slides back after 3 s while playing. Music: always out.
- Top-right invisible play/pause zone unchanged.

## 2026-11-12 (later still) — NOT pinned (user correction)
User: "it shouldn't be out permanently, then it's not a pull-out tab. I meant, can it be there basically before I
open the player?" -> pinning reverted: the shelf auto-hides again (3 s while a video plays), the video docks under the
status bar. "Permanently" was about the TAB being available outside the player screen — scope of that being confirmed.

## 2026-11-12 (final) — the TAB is permanent, the shelf is a pull-out (user)
User: "when I pull it out, it's just supposed not to go away if I close the music so I can use it to start playing music".
- The tab is its own overlay window put up by the always-running `RemoteService` (boot / app update): there before
  the player opens, stays after playback is closed. Over every app (not over the lock screen).
- Shelf auto-hides 3 s after the last touch; stays out on the music screen, while scrubbing, and while the player
  screen shows a paused video. Tick + beat glitch only while it is out.
- Nothing loaded: title "Nothing playing", play/pause + seek disabled, browser button = start something.
- PiP button: in the player = shrink into PiP; elsewhere = bring the player screen up. Close: in the player = close the
  screen (audio continues, as before); elsewhere = stop playback (the tab stays).
- Overlay refused (no SYSTEM_ALERT_WINDOW appop) -> the shelf only exists inside the player screen.

## 2026-11-12 (night) — first live test round: hang fix, shelf buttons, invisible tab, neko out (user)
- **Hang** (user test): one accidental swipe (CORRECTION: user was pulling the VIDEO down = slide, read as a scrub; not the tab) = scrub = ~100 keyframe seeks in
  2 s; MediaCodec wedged on the final exact seek (dequeueOutputBuffer never returns, codec looper spinning), then
  `surfaceDestroyed` called a synchronous mpv set_property on the MAIN thread -> app frozen. Fixes: surface
  attach/detach on one ordered worker (`mpv-surface`), main waits max 500 ms; MpvBridge main-thread accessors lock-free;
  scrub throttle = one keyframe seek in flight (next after playback-restart); a horizontal swipe starting within 32 dp
  of the left edge opens the shelf instead of scrubbing. Codec wedge itself = codec-side; if it recurs, next step is a
  watchdog that restarts the player (to discuss).
- **Neko removed** from the shelf and the browser (one unified neko in shaderfx since 2026-11-11).
- **Stashed tab invisible:** 14 dp edge strip takes the touch, nothing drawn; the handle fades in only while out.
- **Shelf buttons (user: "next/previous and loudness and all that stuff"):** prev (restart if > 3 s in), play/pause,
  next, loop (off -> playlist -> this file), shuffle; seek + time; volume slider = system media volume (follows the
  hardware keys); browser, PiP, close. Shelf 268 dp.
- Correction (user): the accidental scrub came from pulling the VIDEO down. Fix: a drag is a scrub only when clearly
  sideways (|dx| > 2|dy|); everything else is vertical (left = zoom, right = slide). The left-edge-swipe-opens-shelf
  rule (built on the wrong guess) stays unless the user says otherwise.
- Tab hard to hit (user: "barely get it to pop out"): touch strip 24x120 dp (invisible), swipe acts on the first move past slop instead of on lift.
- Black bars: user's example (Hozier - Work Song, 1920x1080 with 1920x800 picture) has them BAKED into the file ->
  user: "that's a different thing and fine". No auto-crop.
- Stashed strip stole home-screen taps (user): strip 12x160 dp, and while stashed only a swipe right opens it (no tap).
  An overlay can't pass a tap through, so taps on that 12 dp still don't reach the app below.
- REVERTED the 12x160 / swipe-only strip (user: "pls revert that") -> back to 24x120 dp, tap or swipe opens.
- Real report (clarified): with a video up, the see-through rest of the full-screen player window still took all
  touches -> tapping a dock app on the home screen (visible below the top-docked video) toggled the shelf instead.
  Fix: player window FLAG_NOT_TOUCH_MODAL + touchable region = the video rect (hidden
  OnComputeInternalInsetsListener via reflection, platform-signed app); outside it touches reach the app behind.
  Music screen / PiP: whole window as before. Tapping an app behind the video = the player leaves -> PiP relaunch.
- Measured live (user asked "could the fullscreen thing not work the way we set it up?"): YES - (1) the player
  window's touchable region was still the whole screen, (2) Android 15+ ActivityRecordInputSink under the activity was
  TOUCHABLE over the whole screen (swallows pass-through touches regardless). Fix: Activity.setAllowPassThroughOnTouchOutside(true)
  (reflection, API 35) + requestLayout on aspect change so the region is recomputed; region logged ("touch region ...").

## 2026-11-12 (late) — video becomes a Guake-style OVERLAY window, no more activity/PiP for video (user)
User: "it doesn't stay full screen, can't we have it act like the guake termux" -> "I mean that it stays where it is
and lets me use my phone without it popping out of fullscreen mode the second I do anything, bc if it doesn't let me
use my phone the whole thing with having it where it doesn't take up space is kinda useless".
- Video = a SurfaceView in its own TYPE_APPLICATION_OVERLAY window owned by PlayerService (no PlayerActivity, no
  native PiP, no PiP relaunch tricks): docked under the status bar, full width, height = video; stays on top while the
  phone is used below; touches outside it go to the apps (overlay = no input sink). Not over the lock screen.
- Gestures kept: tap = shelf, top-right = play/pause, sideways = scrub, left vertical = zoom, right vertical = slide
  (moves the window), twist = landscape/portrait (overlay screenOrientation). Pinch-in now = hide the video (audio
  keeps playing) instead of PiP.
- Shelf: PiP button -> "video" show/hide toggle; close = stop playback. Music = shelf only (no dim screen).
- PiP question left open by the user ("wait"); this replaces PiP for now. Old PlayerActivity stays in the code unused
  until this is approved.
- CORRECTION same evening (user: "no one said anything about changing pip"): native PiP STAYS exactly as before.
  Pinch-in / PiP button = native PiP (the old PlayerActivity, launched straight into PiP from the overlay's rect,
  docked by the stash patch); expanding the PiP = back to the top overlay; dismissing it = audio only. Only the
  full-size video moved into the overlay. Shelf: PiP button = PiP (video hidden -> brings the video back), close =
  hide video (audio continues) when the video is up, else stop - same meaning as before.

## 2026-11-13 — comrade mode: the phone shows + edits the DESKTOP music queue (user: "go ahead")
User idea: "my phone controls the music on the desktop but it looks as if it plays on the phone - see what tracks are
coming, shuffle around in the playlist, add and remove stuff, sort through the tracks". No handoff (user: "I don't
think there is much use in having it jump over"). Library access wanted, incl. playing desktop files ON the phone.
- Desktop: `~/bin/shader-music` moves VLC -> mpv (VLC's MPRIS TrackList cannot reorder). mpv gets the Fedora
  `mpv-mpris` 1.2 plugin (extracted to `~/.local/lib/mpv/mpris.so`, only this instance loads it), `--shuffle` makes the
  shuffled order the real playlist (= a visible queue), JSON IPC at `$XDG_RUNTIME_DIR/shader-music.sock`.
  Verified: cybersyn-relay already publishes mpv on `cybersyn/comrade/media/status` (existing comrade card unchanged);
  mpv's MPRIS position is precise. Renderer + friends need "mpv" in nowplaying.py ACCEPT.
- Bridge on comrade: `~/bin/music-queue-bridge` (user unit), mpv IPC <-> MQTT (same broker), topics
  `cybersyn/comrade/music/{queue,library,cmd,bridge}`. Queue = whole playlist with stable mpv entry ids + current id.
  Library = tracks.db (+ analysis json: duration, bpm, stage) + favs; artist/title from "Artist - Title" file names.
  Commands by entry id (never by index): jump, move, remove, add (now/next/end), shuffle, start (all/favs), stop, fav.
- Float: comrade mode in the shelf -> queue list (tap = jump, drag = move, swipe = remove) + library (search;
  "desktop: next / end" or "play here" = local playback from `smb://100.108.8.60/DDRXT4/...`, ffmpeg rev 4).
- Testing while the user is away: Oppo sender muted (`oppo-silent` state + apply, no loop); phone-side playback
  tests with null audio output.
- **Built + installed same evening (0.18.0 / 1002), uncommitted; user driving -> screen test pending:**
  desktop side live (shader-music on mpv, music-queue-bridge.service enabled); bridge e2e over MQTT: move, move to
  end, remove, add next/end/now (also while stopped -> starts the shuffle), jump, stale-id error, non-library path
  rejected, fav toggle - all PASS. Fixes found on the way: mpv `insert-next-play` only plays when idle (now
  insert-next + playlist-play-index); systemd user PATH lacks ~/.local/bin (absolute mpv path); bridge waits for
  playlist-pos >= 0 after a start. JVM MusicDataTest 8/8, RelayStatusTest 7/7. smb paths with spaces work raw and
  percent-encoded; the app encodes per segment. Not yet seen on screen: ComradeActivity layout, drag/swipe, popups.

## 2026-11-14 — shelf: desktop song + per-app volume (user request)
User: "when playing stuff from the desktop, the little shelf doesn't display the song playing" and "can the volume
in that same tab be the app specific one instead of the global volume?"
- Shelf DESKTOP mode: when the phone has nothing loaded, or is paused while comrade plays, the shelf shows comrade's
  song (title · artist, position, length) from RemoteService's card status; prev/next/play-pause/seek go to
  cybersyn-relay (`mpris.*`). Loop/shuffle hide (they belong to the phone player); PiP hides.
- Volume slider = the playing app's OWN volume 0..100: phone mpv `volume` property, or the comrade player's MPRIS
  volume via `mpris.volume:<player name> <0-100>` (relay already supported it; status carries `name` + `volume`).
  Throttled to one send per 150 ms while dragging, final value always. Android's media volume stays on the keys.
- No desktop changes. Built + installed 0.18.1 / 1003; unit tests green (RelayStatusTest +1); relay volume round
  trip verified on comrade (mpv 100 -> 63 -> 100, firefox untouched). Uncommitted; on-screen check pending
  (user away, no UI popped).

## 2026-11-14 — share web links to the player + own mpv config folder (user request)
- Share sheet: OpenActivity takes ACTION_SEND text/plain, plays the first http(s) link in the text through mpv's
  built-in ytdl hook (YouTube & everything yt-dlp knows). No http VIEW filter (would hijack browser links).
- Config folder `~/.config/float-mpv/` (Termux home, editable from Termux): mpv.conf (seeded once, comments only),
  scripts/ (Lua, verified loading), script-opts/. Float's own, NOT the terminal's ~/.config/mpv (terminal vo etc.
  must not break the player). mpv.conf is read at initialize and can override Float's options.
- yt-dlp: mpv's hook looks for `yt-dlp` in the config folder first -> Float rewrites a wrapper there at every start
  (Termux PATH for deno/node JS challenges, HOME, TMPDIR). Float's process has no Termux PATH, so plain lookup fails.
- `ytdl-format=bv*+ba/b` set by Float: otherwise the hook sees vid=no (Float's surface-less start) and fetches audio only.
- Quality (user): yt-dlp picks one stream at load (no adaptive). Wi-Fi = best (user: higher-res sources look crisper
  even downscaled - true: bitrate + full chroma; screen is 2856 px wide so 4K is the first step above). Mobile data
  (ConnectivityManager metered) = `format-sort=res:1080` (short side, so portrait shorts keep 1080x1920).
- 0.19.0 / 1004 installed. Verified: shared youtu.be link -> yt-dlp 5 s -> AV1 + opus, mediacodec_embed; metered rule
  passed on mobile data. Not yet seen: a 4K source on Wi-Fi. Uncommitted.

## 2026-11-14 — browser: folder covers (user request)
Music copy on the phone (/sdcard/Music, 1,691 songs from the YouTube downloads, Artist/Album/Song) got covers: each
song embeds its YouTube thumbnail cropped square (YT Music art tracks = the album art), each album folder gets a
hidden `.cover.jpg` (dot = the gallery never indexes it). Browser (BrowseActivity.Covers): a folder shows its own
.cover.jpg, else the first subfolder's in the browser's order (case-insensitive name, no dot folders) = an artist
folder shows its first album. Decoded off the UI thread at 1/4 size, LruCache 8 MB. 0.19.1 / 1005 installed,
verified on screen (artist rows with covers). Uncommitted.

## 2026-11-14 — shelf: album cover as a teal hologram, red text (user request)
skin/HoloCover: the cover centre-cropped behind the shelf content, teal monochrome at 45 %, scanlines, fading out
toward the bottom (controls stay crisp), clipped to the CutPanel shape inside its red border. Title + time text red.
Source: desktop mode = RemoteService's comrade card art; phone = embedded picture (MediaMetadataRetriever), else the
folder's .cover.jpg; streams/fd/smb = none. 0.20.0 / 1006 installed; verified on screen in desktop mode (Firefox
thumbnail as holo). Phone-song cover path not yet seen on screen. Uncommitted (with 0.19.1 browser covers).

## 2026-11-14 — YouTube Music (step 1) + yazi music remote (user requests)
- YouTube Music: login = LibreWolf's YouTube cookies, pushed daily from comrade (`~/bin/ytm-cookies-push`,
  ytm-cookies-push.timer) to `~/.config/float-mpv/youtube-cookies.txt` (mode 600). Phone Firefox has a login too but
  the user wants LibreWolf's (used naturally). Browsing = ytmusicapi 1.12.3 in Termux python via assets/ytm.py
  (copied to the config folder each start; browser auth needs an "authorization: SAPISIDHASH" placeholder header).
  Verified: 31 library playlists + Liked Music tracks. YtmActivity (shelf ring-play button): playlists -> songs, tap =
  play + queue the rest, AUDIO ONLY (per-file mpv option ytdl-format=bestaudio/best); yt-dlp wrapper adds --cookies.
  0.21.0 installed; the screen itself not yet seen on the phone (am start from adb did not bring it up).
- yazi (already installed 2026-10-30 with the kitty work) as a touch music remote: termux/ in this repo (floatctl,
  yazi config, music-cover plugin). Verified in the lab tmux with synthetic taps: tap highlights + cover preview, tap
  again enters / plays (Float played BAWRS.opus with the album queued).
- 2026-11-14 later, user: "browse properly, suggest tracks, new releases of stuff I follow" (no yazi mirror):
  ytm.py now: home (YT Music's personal sections: Listen again, Quick picks, Albums for you ...), new (every followed
  artist's albums/singles of this + last year; 325 artists = 1,485 releases in 34 s), library, search (songs/albums/
  artists/playlists), album, artist (top songs, albums, singles, videos, fans also like), playlist; one normalised
  item list. YtmActivity rewritten: tabs Home / New / Library / Search, album/artist/playlist pages with a back stack,
  tap a song = play + queue the rest of its section (audio only); "New" cached 6 h (⟳ forces). 0.22.0 installed.
  COOKIE ROTATION: YouTube rotates the login cookies of an open LibreWolf tab every few minutes; a 26 min old copy
  was already logged out (library empty, generic home) -> ytm-cookies-push every 15 min (user had asked daily).
- 2026-11-14 late: user clarified the yazi wish = YouTube Music suggestions + new releases IN YAZI, no playlists
  (the overlay has those). Built termux/ytm-sync (~/ytm tree, 38 s incl. the 325-artist scan), floatctl ytm (audio
  only), music-cover YT covers, cd hook fills albums on first visit + hourly refresh, `music` = hub (Local + YouTube
  Music). Verified in the lab tmux with synthetic taps: hub -> New releases -> 2026 -> Dead Poet Society - Monarch
  filled 12 stubs on entry; double-tap played "Hollywood On Fire" (opus, no video track, 12 queued).

## 2026-11-15 — 0.23.0: source tabs + desk volume knob (user: "works like a charm")
- Shelf: the Local / AMD / YT buttons are TABS (selected bright, others dimmed) that switch what the shelf shows and
  drives; a new open-in-full button opens the selected one full screen (BrowseActivity / ComradeActivity / YtmActivity).
  On slide-out autoTab(): phone playing -> Local, else comrade playing -> AMD, else the last tab. Desk mode = the AMD tab
  (was: automatic when the phone was idle / paused while comrade played).
- AMD tab slider = DESK VOLUME: the Oppo sender's capture level (pavucontrol's Recording slider for oppo-usb-audio's
  ffmpeg), not mpv's volume -- EasyEffects' AutoGain undid mpv volume changes. Works with nothing playing on comrade
  ("comrade · nothing playing", knob still live). Owner on comrade: ~/bin/music-queue-bridge, retained
  cybersyn/comrade/music/desk_volume {"v","ok"} + cmd {"op":"desk_volume","v":N}; the stream is found by
  oppo-usb-audio.service's cgroup pids (a second ffmpeg 'record' stream exists). RemoteService subscribes + publishes.
- Verified: bridge set 82 -> 70 -> 82 % end to end; 0.23.0 / 1009 installed, user tested on the phone.

## 2026-11-19 — 0.24.0: auto shuffle after the queue + shelf tab above the video (installed, uncommitted, user has not tested yet)

User: "when I play anything and the given however many songs have played to the end of the playlist, it then just
automatically switches over to shuffle all computed songs on the device" + "can the pull out tab be sorted above a
fullscreen video?"

- `PlayerService.autoShuffle()`: on `eof-reached` (keep-open=yes -> only after the LAST queue entry, never with a loop
  mode on) read `~/.config/float-mpv/computed.m3u` (absolute paths), shuffle in Java into `<cache>/auto-shuffle.m3u`,
  `loadlist ... replace`, unpause. Runs again by itself when that shuffle runs out. No screen pops up.
  Off switch: marker file `~/.config/float-mpv/no-auto-shuffle`. No list / empty list = the queue just ends (as before).
- `computed.m3u` is NOT written by the app. Interim list 2026-11-19 (made on comrade, title match against
  features_v2): 3 songs, because the phone holds 16 audio files until the library push. The push step must write the
  real list from its manifest (local path <-> song id with a pack) and keep it current (daily sync).
- `PlayerControls.raise()` (called from `VideoOverlay.show()` right after `wm.addView`): removes and re-adds the shelf
  window so it is the last-added overlay = above the video. Same LayoutParams object (`overlayLp`).
- Desktop: nothing changed. The desktop queue already is the analysed shuffle with loop-playlist=inf; songs added from
  the phone are inserted into it, so it carries on with the shuffle after them. Open question to the user: which
  desktop case he means beyond that.
- Build: `./gradlew assembleRelease`; install `blazer-sysapp-update install com.termux.window <apk>`; then
  `su -c 'am startservice --user 0 -n com.termux.window/.remote.RemoteService -a com.termux.window.action.REMOTE_ENSURE'`.

## 2026-11-22 — 0.25.0: comrade Library = Artist -> Album -> Track browser with covers (installed, user has not judged yet)

Agreed with the user from screenshots (Music tab over /sdcard/Music = wanted look; flat Library list = current).
- Bridge (`~/bin/music-queue-bridge`, docs 20): library items + `ar` / `y` / `n` / `c` from album_enrich's
  cache.sqlite (read-only; fingerprint result wins; re-read when the db changes, max every 10 min); cover thumbnails
  over the same MQTT link (cmd covers -> `cover/<id>`, raw JPEG, not retained); cmd `stack{srcs}`.
- Float: `MusicData.browse()` groups artist -> albums (by year, "Singles / other" last) -> tracks (track number);
  artist picture = first album's cover; no artist = "Unknown". `ComradeCovers` = memory + disk cache + batched asks.
- Default play (user): tap a track = it + the rest of its album; ▶ album = its tracks; ▶ artist = albums in order;
  all STACKED (after earlier stacks, before the shuffle). Queue empty -> the desktop shuffle of all analysed songs
  goes on (already so: the mpv playlist IS that shuffle; nothing new built). Hold a track = the old per-song menu.
- Not changed: Queue tab, Local / YT sources.

## 2026-11-25 — 0.26.0: tidy artist names, exclude / rename an artist, search keeps artists + albums (installed, user has not judged yet)

User: artists "named strangely, sometimes with numbers in front, sometimes two different kinds to write them, which
clutters the thing massively"; "no way to exclude an artist"; "tap and hold on an artist and then get a pop-up ... one
of these bits be just exclude ... from the view there and also from the random shuffle"; "when I search ... I can only
hit play on a single song, but not on a whole album anymore".

- Bridge (`~/bin/music-queue-bridge`, backup `.bak-20261125-artists`): `tidy_artists()` gives ONE spelling per browse
  artist ("ar"): case / accents / leading "The" / spaces + punctuation ignored when comparing (`art_key`), the most
  used spelling shown; a glued-on track number goes ("07 Knorkator", "04. Sido", "02 02 Den Pleasure") but only when
  the rest is an artist here, several numbers carry the same name, there are two numbers, or the number has a dot
  ("3 Doors Down", "50 Cent", "45 Grave" stay); broken end characters from mis-read tags cut ("Sido" + one Hangul
  glyph), "_" -> space, unicode hyphen -> "-". Measured: 3,133 artist names -> 2,983 (18,204 songs).
- New files in `~/.local/share/shader-backdrop/`: `excluded_artists.txt` (key TAB name), `artist_alias.tsv`
  (key TAB shown name), `excluded_artist_srcs.txt` (written by the bridge on every library build).
- New cmds: `artist_exclude{name,on}` -> that artist's songs carry `"xa": true`, its songs still ahead in the running
  mpv queue are removed (the playing one plays out); `artist_rename{name,to}` (`to` = an existing artist merges the two,
  `to` empty = automatic name again). Songs stay analysed (this is NOT the per-song `.excluded` marker).
- `~/bin/shader-music` build_list (backup `.bak-20261125-artists`) leaves out everything in
  `excluded_artist_srcs.txt` -> excluded artists never get into a new shuffle.
- Float: hold an ARTIST row = menu "▶ Stack all on desktop / Exclude artist / Rename / merge…". Excluded artists are
  gone from the artist list and from search; the artist list's LAST row "Excluded artists" opens them, hold one there
  = "Include again". Search = matching artists (with ▶), then albums (with ▶; an artist query lists all its albums,
  the album row names its artist), then songs; opening an artist / album from the results and Back returns to the
  results (Back order: album -> artist -> results -> empty search). `MusicData.search()`, `browse(items, hidden)`.
- Verified: bridge dry run on the real library; live exclude + undo of a one-song artist through MQTT (ack ok, files
  written, shuffle list builder runs: 18,137 songs); unit tests (MusicDataTest) pass; 0.26.0 / 1012 installed.
  NOT verified: anything on the phone's screen (hold menu, rename dialog, search rows) -- the user judges.
- Not touched: the phone's own Local library and its auto shuffle (`computed.m3u`), the YT tab.
- **0.26.1 (same day, user):** "sort all artists that only have a single song to the end of the list"; "the exclude
  list, can we merge that with the exclude list I steered via the thumbs down feature". Thumbs-down songs (`ign`, the
  per-song `.excluded` markers; 66 in the library) are now hidden from browse + search like excluded artists and listed
  with them behind the last row, now called "Excluded" (artists first, then the songs; hold a song = "Include again").
  The track hold menu gains "Exclude song (thumbs down)" (cmd `ignore`, the marker shader-music's thumb-down writes).
- **0.30.0 / 1019 (2026-11-26, user: "the shuffle that basically shuffles after similar songs ... from the songs we have in
  my favorites"; installed, uncommitted):** Favs tab of the comrade face gets "≈ Similar to this song" = cmd
  `start{list:"similar"}` -> `shader-music similar` -> `~/bin/similar-shuffle` (a walk from the playing song through the
  favourites along the genre tagger's per-song fingerprint; 400 songs, played in order). Not in the local (phone) face yet.
- **0.29.0 / 1018 (2026-11-26, user: the slide-out has folder = LOCAL, computer = comrade, play = YT Music; "now it's
  strangely mixed. Couldn't we move the Samba linked files to the local folder tab so it's properly separated";
  installed, NOT seen on screen, uncommitted) -- SUPERSEDES the DESK / PHONE switch of 0.28.x (removed):** ComradeActivity
  has two faces. Comrade icon = the desktop's queue + library exactly as before (+ the "★ Favs" tab, one button
  "Shuffle all favourites" = desktop). Local browser -> Music tab (while /sdcard/Music is empty) opens the same class
  with extra `local`: tabs "‹ Files · Queue · Music · ★ Favs", everything plays on THIS phone over comrade's Samba share
  (tap song = it + rest of album, ▶ album / artist, "Shuffle all favourites", start-all / start-favs buttons), the
  Queue tab = the phone's mpv playlist, prev / pause / next / reshuffle / stop drive the phone's mpv, the now line shows
  the phone's song. Nothing in the local face is sent to the desktop player (favourite / exclude still go to comrade:
  they are library facts).
- **0.28.1 / 1017 (2026-11-26, user: "I can't see the queue on the phone"; installed, not seen on screen, uncommitted):**
  with the target on PHONE the Queue tab shows THIS phone's mpv playlist (`readPhoneQueue`: playlist-count / -pos /
  playlist/N/filename, names from the library by smb url; re-read every 2 s; tap = jump; no drag / swipe). The two Favs
  buttons also set the target. Verified from the phone's log the same night: a song streamed over smb DOES get its v2
  pack (`SongInput state cached Depeche Mode - Precious.npz`, route phone:speaker, src session com.termux.window).
- **0.28.0 / 1016 (2026-11-26, user: "a way to shuffle all on the desktop ... and a way to samba shuffle all on the
  phone ... for when I'm away"; "another tab with favorites"; installed, tests pass, NOT seen on screen, local smb list
  playback NOT heard, uncommitted):** the phone keeps no music now (he deleted /sdcard/Music). (1) Third tab "★ Favs" =
  the library tab cut down to favourite artists + single thumbed songs (`favOnly`; internally still TAB_LIBRARY), with
  two buttons on top: "▶ Shuffle on DESKTOP" (cmd start favs) and "▶ Shuffle on PHONE" (`shuffleHere(true)`). (2) A
  target switch in the transport row, "▸ DESK" / "▸ PHONE" (pref `comrade/here`): on PHONE a tapped song (+ rest of its
  album), ▶ on an album / artist and the two start buttons play HERE = `playHereList` -> PlayerService ACTION_PLAY with
  `uri` + `queue` of smb:// URLs (max 400 per list; when it ends, autoShuffle carries on with computed.m3u, which
  comrade's `~/bin/float-shuffle-sync` now fills with the favourites as smb URLs). prev / pause / next in that row still
  drive the DESKTOP.
- **0.27.0 / 1015 (2026-11-26, user: "tap and hold an artist ... a tap to favorite it entirely ... thumb up again
  favorites the band"; installed, tests pass, on-screen look not verified, uncommitted):** artist hold menu gets
  "☆ Favourite artist" (cmd `artist_fav{name,on}`); favourite artists show "★ name" in teal and come FIRST (the bridge's
  `artist_order`); songs carry `"fa"`. The thumb-up on the PLAYING song (notification -> `shader-music thumb-up` ->
  bridge op `thumb_up`): 1st = the song, again = its artist, again = the song's thumb off (the artist stays; artist off =
  hold menu). The star on a song ROW stays a plain toggle. Bridge files `fav_artists.txt`, `fav_artist_srcs.txt`;
  `shader-music favs` shuffles thumbed songs + all songs of favourite artists.
- **0.26.2 (same day, user: "how we sort stuff ... just lives in a settings file on the AMD box and the MPV just reads
  that"):** `~/.config/music-queue-bridge/library.json` on comrade (`single_song_artists` last | mixed | hide, `sort`
  name | songs, `unknown_last`). The bridge sends `artist_order` (names in display order) with the library; Float
  follows it (`MusicData.ordered`) and no longer decides the order; a name left out is not listed but still found by
  search. Edit the file -> republished within a minute, no app rebuild. Measured: 2,957 artists listed, the 969 with
  more than one song first, "Unknown" last. Installed 0.26.2 / 1014; on-screen look not verified.

## 2026-12-25 — 0.31.0: one track, several artists (owner's go 17:10; built, tests pass, NOT installed, not seen on screen)

User: "We have an ultra bad split through artists. Can we have it so for example 'Ren & Chris Webby - Track X' shows up
as Ren and as Chris Webby?" Decided with him: (1) a track belongs to EVERY artist of its credit, listed under each, and
favouriting / excluding an artist covers every track it is on; (2) combined credits stop being artists of their own;
(3) band names are not torn apart: split only into parts that exist as artists on their own in the library; wrong calls
fixed by hand (alias); (4) favourited / excluded combined credits carry over onto their artists.

- Bridge (`~/bin/music-queue-bridge`, backup `.bak-20261225-multiartist`; rule in its "one track, several artists"
  block): strong markers (feat. / ft. / featuring / mit, "(feat. ...)", "(mit ...)", "(with ...)") always split; weak
  separators (& x + / ; , vs und and with, brackets) only between known parts. List separators (", " ";" " / " and the
  closing "&" of "A, B & C") may split off an unknown part next to a known one; a list of single words with no known
  part stays whole ("Earth, Wind & Fire"); "Tyler, the Creator" and "..., Jr" stay. Names that split off elsewhere count
  as known (3 rounds); a combined credit that is itself split never counts as known. Album artist first, then the track
  credit; "VA" / "Soundtrack" album artists are listed but never the primary; an album track's unsplit combined credit
  that is no artist anywhere else is dropped (the album artist has the song).
- Payload: items keep `ar` = primary (old Floats still work) + new `ars` (all artists, only when 2+); `fa` = any artist
  favourite (none excluded), `xa` = any artist excluded; library-level `fav_artists` / `x_artists` = shown names.
  `artist_order` counts a song for every artist. Thumb-up's 2nd step favourites the PRIMARY artist.
- Alias (`artist_alias.tsv`, op `artist_rename` with the song's whole credit as `name`): `A | B` = exactly these artists;
  no `|` (also the credit itself) = keep whole as one artist; empty = automatic. The entry is now kept when `to` == `name`.
- Float: `Song.artists` (from `ars`, else `[ar]`); `browse(items, hidden, favs, excl)` lists a song under each artist;
  artist stars from `fav_artists`, the Excluded view lists only the excluded artists themselves; counts / search /
  ▶ artist / favourite / exclude follow the membership. A track tap inside an artist's album goes on with THAT album; from
  search it goes on with the primary artist's album. Track hold menu: "Artists of this song…" (edit `A | B`, "Keep whole").
- Measured (real library, 21,389 songs): browse artists 3,592 -> 4,608 (phone list 4,527; 911 new one-song names =
  guests, sorted last); 2,502 songs under 2+ artists; favourites 458 entries -> 453 (52 combined credits replaced by their
  artists, 47 new keys); excluded: nothing to carry over; fav_artist_srcs 11,317 -> 11,540, excluded_artist_srcs 456 -> 485.
  Review list for him: `~/drop/artist-split-20261225.txt` (40 most frequent split + 40 not split, 4 suggested aliases).
- Verified: dry run on the real library; bridge restarted, retained `library` carries `ars` / `fav_artists` /
  `x_artists` ("Chris Webby feat. Ren" -> [Chris Webby, Ren]; "Ren & Chris Webby" etc. not in artist_order); live alias
  round trip through MQTT ("Pete & Bas" -> "Pete | Bas" -> reset); MusicDataTest 13/13 (new `songUnderEveryArtist`).
- Install (main session): `blazer-sysapp-update install com.termux.window app/build/outputs/apk/release/termux-float-app_v0.31.0+release.apk`,
  then `su -c 'am startservice --user 0 -n com.termux.window/.remote.RemoteService -a com.termux.window.action.REMOTE_ENSURE'`.

## 2026-12-25 — 0.32.0: YouTube Music = the Levyra app; Float's own YouTube Music mode removed (owner 18:05; built, tests pass, NOT installed, not seen on screen)

User: "The YouTube Music player we wired into mpv is slightly more functional than broken. So we ditch that and we make
that button open the Levyra player and use that as the synced YouTube Music. Then I can play local files on the computer
and on my phone via mpv, and I can play YouTube Music on both via Levyra." Levyra = open-source YouTube Music app, on the
phone as `com.luc4n3x.levyra`, signed in by him. This supersedes the 2026-11-14 "YouTube Music (step 1)" entry for the
APP side, and the YT tab of the 2026-11-15 source tabs.
- Shelf: the third source button (ring + play icon, same place) is no tab any more: a tap folds the shelf in and opens
  Levyra with its normal launcher intent (`getLaunchIntentForPackage`); not installed = toast "Levyra is not installed".
  Source tabs = Local / AMD only; open-in-full opens Browse or Comrade.
- Removed fully (standing rule "dropped = deleted"): `player/YtmActivity.java` (Home / New / Library / Search, album /
  artist / playlist pages), its manifest entry, `assets/ytm.py` and Float's copy of it into `~/.config/float-mpv/` at
  every start, `res/drawable/ic_replay_10.xml` (only YtmActivity used it). No strings, settings or tests existed for it.
- Kept: local playback, the comrade mode (queue / library / artists / favs), the share-a-link path (ACTION_SEND text ->
  mpv's ytdl hook, 2026-11-14 web links entry; it is not part of the YT Music mode), the yt-dlp wrapper incl. its
  `--cookies` line (only used when `youtube-cookies.txt` exists; also serves shared YouTube links), and PlayerService's
  `audio_only` PLAY extra (still sent by the Termux-side `floatctl ytm` of the yazi music remote).
- NOT removed here (the owner decides; listed for the main session): comrade's `~/bin/ytm-cookies-push` +
  `ytm-cookies-push.timer` (every 15 min, pushes `~/.config/float-mpv/youtube-cookies.txt` to the phone); the yazi music
  remote's YouTube Music part in this repo (`termux/ytm-sync`, `floatctl ytm`, `music` hub link, yazi `*.ytm` opener +
  cd hook, music-cover YT covers) and its phone copies (`~/bin/ytm-sync`, `~/ytm/`, `~/.cache/ytm-thumbs/`). `ytm-sync`
  imports the phone's `~/.config/float-mpv/ytm.py`: that copy stays on the phone (Float never deleted it) but is no
  longer refreshed. Comrade's song jobs (`tools/ytmusic_history.py`, `music_dl.py`) read LibreWolf's cookies directly,
  not the pushed file.
- Unit tests: MediaKeysTest 7, MusicDataTest 13, RelayStatusTest 8 - all pass. APK
  `app/build/outputs/apk/release/termux-float-app_v0.32.0+release.apk` (versionCode 1021).
- Install (main session): `blazer-sysapp-update install com.termux.window app/build/outputs/apk/release/termux-float-app_v0.32.0+release.apk`,
  then `su -c 'am startservice --user 0 -n com.termux.window/.remote.RemoteService -a com.termux.window.action.REMOTE_ENSURE'`.

## 2026-12-25 — 0.33.0: the YouTube Music button is a TAB again = a small remote for Levyra (owner's go 18:40; built, tests pass, NOT installed, not seen on screen)

User: "What I'm talking about is not the full mpv player, it's just this little tiny overlay. The tab with the play
button on, that's the YouTube tab. We should kick that and have that button open just the play / pause and loudness
thing from Levyra, and when we hit the make-big button it should just open the app." Supersedes the shelf part of the
0.32.0 entry (third button = launcher); everything else of 0.32.0 stands.
- Shelf: the third button (ring + play) is a source tab again (Local / AMD / Levyra). Its page: now-playing line
  ("title · artist", like the AMD tab; "Nothing playing" without a session or song), prev / play-pause / next, seek bar
  + time only when the session reports a position + duration and allows seeking, the volume slider, Levyra's cover in
  the hologram. Loop / shuffle / PiP / close are hidden on this page (they are Float's mpv's). No browsing, library or
  search. "Make big" (open-in-full) on this tab = Levyra's normal launch intent; not installed = toast "Levyra is not
  installed". On Local / AMD it does what it did.
- Finding Levyra: new `player/LevyraRemote`. While the shelf is out it lists the active sessions
  (`MediaSessionManager.getActiveSessions(null)` + `addOnActiveSessionsChangedListener`) and takes the one of package
  `com.luc4n3x.levyra` (playing first, then paused / buffering, then any; `pickIndex`, unit-tested), with a
  MediaController.Callback for state / metadata / volume. Allowed with no new permission: MediaSessionService lets
  SYSTEM_UID through without MEDIA_CONTENT_CONTROL (Float is UID 1000; BeatSource already makes the same call).
  Nothing is declared in the manifest, no privapp allow-list entry, no appop.
- Levyra side (read from its source, media3 1.11.1): its MediaLibrarySession accepts every controller with the default
  player commands; legacy (framework) controllers get play / pause / skip / seek through the platform session.
  No session (service not running): play binds its MediaBrowserService (`PlaybackService`, looked up by intent), sends
  play on the new session = Levyra's `onPlaybackResumption` restores its last queue + position. The bind is held
  until it plays (+5 s, so its foreground service is up) or 15 s.
- Loudness: Levyra's SESSION volume = the system media volume (STREAM_MUSIC) while it plays on the phone, the cast
  device's volume while it casts (session PLAYBACK_TYPE_REMOTE). Not Levyra's own player volume: Levyra moves that
  itself (crossfade, loudness baseline, gentle-wake fades) and media3 is not in Float. This differs from the Local tab
  (mpv's own volume, the global one stays on the keys): on this tab the slider IS the media volume, so it also changes
  how loud Float's mpv is. Without a Levyra session the slider still works (media volume).
- Two players: Float holds no audio focus. Play on the Levyra tab pauses Float's mpv first when it plays, so this
  button never starts both. Starting mpv (Local tab / browser) does NOT pause Levyra (unchanged). Slide-out picks the
  tab: mpv playing -> Local; else Levyra playing -> Levyra; else comrade playing -> AMD; else the last tab.
- Float never takes or creates Levyra's session; its own LocalSession, the comrade card and MediaKeys are untouched.
- Unit tests: LevyraRemoteTest 6 (new), MediaKeysTest 7, MusicDataTest 13, RelayStatusTest 8 - all pass. APK
  `app/build/outputs/apk/release/termux-float-app_v0.33.0+release.apk` (versionCode 1022).
- NOT verified (needs the phone): that the session list really contains Levyra's session for Float, waking Levyra from
  a stopped service (its foreground-service start while bound by Float), seek / cast volume, the page on screen.
- Install (main session): `blazer-sysapp-update install com.termux.window app/build/outputs/apk/release/termux-float-app_v0.33.0+release.apk`,
  then `su -c 'am startservice --user 0 -n com.termux.window/.remote.RemoteService -a com.termux.window.action.REMOTE_ENSURE'`.
