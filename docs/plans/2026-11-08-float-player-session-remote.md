# Float player plan 3 — MediaSession, hardening, comrade remote, controls

> **For agentic workers:** REQUIRED SUB-SKILL: superpowers:executing-plans (inline, as plans 1–2). Steps use `- [ ]`.

**Goal:** build order steps 5–7 of `scope.md`: the player gets a real MediaSession (media card, lockscreen,
crDroid island, BT/headset keys); the deferred plan-2 minors that a user can actually hit get fixed; comrade's
MPRIS playback moves from Cybersyn into Float as a remote-control session; then the player-screen buttons.

**Architecture:** `PlayerService` owns one `android.media.session.MediaSession` ("Float") fed from mpv
properties; its `Notification.MediaStyle` notification replaces the interim one. A separate `ComradeRemote`
class (own Paho MQTT connection, own MediaSession "comrade" + notification) lives in the same service process
but only while comrade reports a player. Controls (Task 4) are plain Views in `PlayerActivity`.

**Tech stack:** Java, framework `android.media.session` (no androidx-media), Paho MQTT v3 1.2.5 (only new
dependency), JNI bridge unchanged except new observed properties.

**Spec:** `scope.md` (decisions 5, 6; build order 5–7; 2026-11-07 CHANGE entry; 2026-11-08 entries).

## Global Constraints
- Builds on comrade only: `./gradlew assembleRelease`; deploy `~/bin/blazer-sysapp-update install com.termux.window <apk>` (temp tier, no promotion until OTA).
- Phone tests: `ssh -p 8022 system@100.69.13.12`, inside `tmux -L lab`; `~/tests/termux/float-player-test.py <case>`; `/system/bin/am force-stop` between cases.
- Never `git commit -a`; stage explicit paths. scope.md append-only. No push before a Wi-Fi-ID scan of the repo's logs.
- MQTT broker `100.108.8.60:1883`; topics `cybersyn/comrade/media/status` (JSON, relay cadence) and `cybersyn/comrade/action` (payloads `mpris.play|pause|next|prev|stop`, `mpris.position:<s>`, `script:shader-music thumb-up|thumb-down`). Topic prefix overridable by a debug extra for tests.
- Comrade remote = control only, no handoff (decision 6). No Cybersyn code copied.
- Colours: teal `#66FFE8`, red `#FF0062`; icons Material Symbols. Button look waits for the user's references (Task 4 is blocked until then).

## Review Focus
1. Two media sessions in one app: BT/headset keys must reach the one the user is actually listening to (Android routes to the last *playing* session) — local playback must never be paused by a comrade status tick.
2. Relay offline / broker unreachable: no crash, no reconnect busy-loop (back-off ≥ 5 s), comrade session removed after 30 s without status.
3. Stop/shutdown while the remote is connected: local STOP must not kill the remote and vice versa; service stays foreground while either is alive.
4. Metadata churn: mpv `time-pos` must not be pushed into the session (PlaybackState extrapolates); only real changes rebuild the notification (island pill must not flicker).
5. Media keys while no file is loaded / during teardown must not resurrect mpv.

---

### Task 1: Local MediaSession + MediaStyle notification (step 5)

**Files:** Create `player/LocalSession.java`; modify `player/PlayerService.java` (notification(), onProperty, observe list); test `tests/pixel/float-player-test.py`.

**Interfaces — Produces:** `LocalSession(Context, Callbacks)`, `update(String title, String artist, long durationMs, boolean paused, long posMs)`, `token()`, `release()`; `Callbacks{play(), pause(), seekTo(long ms), stop()}`.

- [ ] Tests first (cases `session_state`, `session_keys`, `session_seek`, `session_no_resurrect`):
  - `session_state`: play `tone.opus`; `dumpsys media_session` block for `package=com.termux.window` has `active=true` and `state=PLAYING(3)`; after IPC `set pause yes` → `PAUSED(2)` within 2 s; metadata title equals mpv `media-title`.
  - `session_keys`: `cmd media_session dispatch play-pause` → mpv `pause` true; again → false. (`pactl`-style shared-audio check first, as before.)
  - `session_seek`: (seek isn't dispatchable from the shell) PlaybackState `actions` include `ACTION_SEEK_TO` (256) and duration metadata = mpv `duration`×1000 ±1000; the scrub itself is a live user check.
  - `session_no_resurrect`: STOP, then `dispatch play` → no PlayerService running after 2 s, no mpv socket.
- [ ] Run → all four FAIL (no session).
- [ ] Implement: observe `duration` (DOUBLE), `metadata/by-key/artist` (STRING); `pause`/`media-title` already observed. `LocalSession` builds PlaybackState with `position=time-pos` read once per state change (not observed), speed 1/0. Notification = `Notification.MediaStyle().setMediaSession(token)`, actions Pause/Play + Stop, content intent SHOW (unchanged). Session released in `shutdown()` before mpv destroy; callbacks ignored when `!mpvReady || tearingDown`.
- [ ] Run → PASS; full suite (all existing cases) green.
- [ ] Live check with the user: what the island pill shows for a MediaStyle notification (stock card vs promoted pill). If not promoted, add a progress value (`setProgress`) per the crDroid island rule and re-check. Ledger the result.
- [ ] Commit; docs 80 "Float player" updated (session, keys).

### Task 2: Hardening (plan-2 minors a user can hit)

**Files:** `player/PlayerService.java`, `player/OpenActivity.java`, `mpv/MpvBridge.java`; tests.

- [ ] Tests first: `missing_libmpv` extended → a visible notification text "Termux mpv missing" (today: log only); `old_libmpv` (point bridge at a fake lib path w/o `mpv_hook_add` via debug extra `lib`) → same notification, no crash; `fd_leak` → 20 VIEW content-URIs while STOP is in flight, `/proc/<pid>/fd` count back to baseline ±3; `service_killed` → `am kill`/`stopservice` path runs `onDestroy`: receiver unregistered (no `IntentReceiverLeaked` in logcat), no `float-mpv.sock` left.
- [ ] Run → FAIL.
- [ ] Implement: error notification on load/create failure (version check = all dlsyms resolve, `mpv_client_api_version() >= 2.0`); queued PLAY closes its `fdclose://` fd when dropped; `onDestroy` = unregister receiver + `shutdown()` synchronously-bounded (2 s).
- [ ] Run → PASS; full suite green; commit.

### Task 3: Comrade remote (step 7)

**Files:** Create `remote/ComradeRemote.java`, `remote/RelayStatus.java` (JSON → snapshot, pure, unit-tested); modify `PlayerService.java` (start remote on boot of the service + a new `ACTION_REMOTE_ON`), `AndroidManifest.xml` (INTERNET already? verify), `app/build.gradle` (`org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5`); JVM test `app/src/test/.../RelayStatusTest.java`; phone tests.

**Interfaces — Produces:** `RelayStatus.parse(String json) -> Snapshot|null` (`title, artist, album, lengthMs, posMs, playing, canSeek, canNext, canPrev, thumbUp: Boolean, thumbDown: Boolean, artHash`); `ComradeRemote.start(String topicPrefix)`, `stop()`.

- [ ] Unit tests first: `RelayStatusTest` — picks the `is_playing` player, else first; `players: []` → null; thumbs absent → null; `can_seek=false` → no seek; the real payload captured 2026-11-08 (Firefox, `length_ms 0`) parses.
- [ ] Phone tests first (topic prefix `cybersyn/test`, published from comrade via `ssh comrade mosquitto_pub`): `remote_card` — fake status playing → session `package=com.termux.window` tag `comrade` PLAYING with title; `remote_action` — (shell key dispatch can't target one session) send the service `ACTION_REMOTE_CMD cmd=mpris.pause`, which runs the same method the session callback calls; `mosquitto_sub -C 1` on comrade sees `mpris.pause`; `remote_gone` — no status for 30 s → session released; `remote_offline` — broker port wrong (debug extra) → no crash, ≤ 1 connect attempt / 5 s in logcat over 30 s; `remote_vs_local` — local `tone.opus` playing + fake comrade status ticks every 1 s for 10 s → local mpv never paused, `dispatch play-pause` pauses LOCAL (it was the last one to start playing).
- [ ] Run → FAIL.
- [ ] Implement: Paho async client, clean session, auto-reconnect off (own back-off 5→60 s). Snapshot dedupe (like Cybersyn: no rebuild if equal). Custom actions 👍/👎 with on/off icons. Album art: on new `album_art_hash` with `album_art_ready`, fetch `~/.cache/cybersyn/albumart/<hash>.*` from comrade with Termux's `ssh` (Float shares Termux's UID and keys; verified phone→comrade BatchMode ssh works 2026-11-08), worker thread, ≤ 512 KB, drop if the hash changed meanwhile. Notification: MediaStyle with the comrade session token, small icon distinct from local.
- [ ] Run → PASS; full suite green.
- [ ] Retire Cybersyn's media card: disable its `media` context through `cybersynctl` (no Cybersyn rebuild; check npud first per the Cybersyn relaunch rule if a relaunch is needed). Verify `dumpsys media_session` no longer lists `com.termux.cybersyn` as PLAYING while comrade plays. Live check with the user (card, thumbs, scrub).
- [ ] Commit; docs 80 + Cybersyn scope.md entry (card moved to Float).

### Task 4: Player-screen controls (step 6) — BLOCKED on the user's reference screenshots

Scope from the spec: seek bar, play/pause, close/hide (= audio mode), drop-down (= PiP); for music the controls
over the see-through background (this is also when audio files get a screen again — 2026-11-08 ruling).
Written as its own task brief once references arrive; tests then: tap targets via `input tap`, auto-hide timer,
seek bar drag → mpv `time-pos`.

### Open decision (not a task until the user answers)
HDR auto-switch per file to `vo=mediacodec_embed` (true 10-bit PQ, but no mpv subtitles/OSD on that surface).
