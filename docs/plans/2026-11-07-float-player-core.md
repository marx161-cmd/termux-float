# Float player core (build steps 2–4) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Termux:Float (`com.termux.window`) becomes a working mpv player: a foreground service owns libmpv; a transparent full-screen player Activity shows video + controls over whatever is on screen and shrinks into native PiP (docked by the crDroid STASH_TYPE_TOP patch); playback survives closing it and screen off, opens files from MiXplorer (always replacing the current one), and switches to an audio-only mode with video decoding OFF.

**Architecture:** A small JNI bridge (C, built in the app with CMake) `dlopen`s Termux's live `libmpv.so` (mpv 0.41.0-8, links termux-binder-pool) by absolute path, so the app always uses the phone's monster ffmpeg. `PlayerService` (Java, foreground) owns the single mpv instance and mpv's JSON IPC socket; `PlayerActivity` (translucent, full screen, excluded from recents, PiP-capable) only lends its `SurfaceView` to mpv (used by the tests now, and by Termux scripts/comrade later). `OpenActivity` is an invisible trampoline for `ACTION_VIEW`. The floating terminal is removed; the DreamService class stays as an empty hook.

**Tech Stack:** Java 11 (matches the existing app), Android NDK r29 + CMake (JNI bridge only), libmpv C API (`mpv_create`, `mpv_set_option_string`, `mpv_command`, `mpv_observe_property`, `mpv_wait_event`), mpv JSON IPC, Python 3 on the phone for tests.

**Spec:** `~/builds/android/termux_build/termux-float/scope.md` (decisions 3, 4, 5, build order steps 2–4; 2026-11-07 entries incl. "final review fixes").

## Global Constraints

- Build on comrade only: `./gradlew assembleRelease` in `~/builds/android/termux_build/termux-float` (signing = Termux key from `~/.gradle/gradle.properties`, never print passwords). Deploy: `~/bin/blazer-sysapp-update install com.termux.window <apk>`.
- App stays `sharedUserId="android.uid.system"`, package `com.termux.window`, targetSdk 28, minSdk 24.
- libmpv is loaded from `/data/data/com.termux/files/usr/lib/libmpv.so` at runtime (never bundled in the APK).
- One mpv instance per process, owned by `PlayerService`. `PlayerActivity` never owns playback: finishing it, closing its PiP, or a swipe only removes the picture.
- Player UI = translucent full-screen `PlayerActivity` (transparent background: the app/wallpaper beneath shows through; the video `SurfaceView` is sized to the video's aspect, the letterbox area stays transparent). Small mode = native PiP only (no custom floating window).
- A new file ALWAYS replaces the current one (`loadfile <uri> replace`).
- Audio mode = mpv `vid=no` (video decoder shut down), not a hidden window with decoding running.
- Player screen gone (finished / PiP closed) → Audio mode; shown (full or PiP) → Video mode. Screen off → Audio; screen on → Video only if the screen was visible before. Pure audio files open the screen without a video surface (controls only, transparent).
- IPC socket path: `/data/data/com.termux/files/usr/tmp/float-mpv.sock` (Termux can reach it, same UID).
- Phone tests run from Termux (`~/tests/termux/float-player-test.py`), over SSH and in `tmux -L lab`; fixtures `/sdcard/Movies/hwdec-fixtures/` (plan 1). After every test: no leftover test processes; the user's own playback is never touched.
- scope.md is append-only. Commit explicit paths only. Repo `marx161-cmd/termux-float`: no push without checking logs for Wi-Fi identifiers.

## Review Focus

1. **Termux not installed / libmpv missing or older than 0.41.0-8** → service shows an error notification and stops; no crash loop. Pinned in Task 1 (`missing_libmpv` case via a debug override path).
2. **content:// URIs from MiXplorer (no file path)** → played through an fd (`fdclose://N`), not failing with "file not found". Pinned in Task 3 (`content_uri` case).
3. **Second open while the first is still loading** → second file wins, exactly one mpv instance, no stuck "last video". Pinned in Task 3 (`rapid_replace` case).
4. **Player shown again after long Audio mode** → video resumes at the current position (not from 0, not frozen). Pinned in Task 4 (`video_resume` case).
5. **Screen off while in Video mode and then back on with the player closed in between** → stays Audio. Pinned in Task 4 (`screen_cycle_hidden` case).

---

### Task 1: JNI bridge + libmpv in the app process + zero-copy 10-bit proof (feasibility gate)

Open questions this task answers before anything else is built: can an app process `dlopen` Termux's libmpv (linker namespace permitted paths), does `gpu-context=android` / `vo=mediacodec_embed` render to our Surface, and does zero-copy keep 10-bit HDR (spec 2026-11-07 "expected, untested").

**Files:**
- Create: `app/src/main/cpp/CMakeLists.txt`, `app/src/main/cpp/mpvbridge.c`
- Create: `app/src/main/java/com/termux/window/mpv/MpvBridge.java`
- Create: `app/src/main/java/com/termux/window/player/PlayerService.java` (minimal: probe mode only in this task)
- Modify: `app/build.gradle` (externalNativeBuild cmake, ndkVersion `29.0.14206865`, abiFilters `arm64-v8a`; drop `termux-shared`/`terminal-view` deps in Task 2, not here)
- Create: `tests/pixel/float-player-test.py`

**Interfaces:**
- Produces `MpvBridge` (all static, thread-safe, one instance):
  - `static boolean load(String libPath)` → false + `lastError()` if dlopen/dlsym fails
  - `static String lastError()`
  - `static long create()` / `static int initialize()` / `static void destroy()`
  - `static int setOptionString(String name, String value)`, `static int command(String[] args)`
  - `static int setPropertyString(String name, String value)`, `static String getPropertyString(String name)`
  - `static void attachSurface(android.view.Surface s)` (sets `wid` to a global ref, then `vo` back to the configured vo if it was `null`), `static void detachSurface()` (sets `vo=null`, then releases the ref)
  - `static void setEventListener(EventListener l)`; `interface EventListener { void onEvent(int id); void onProperty(String name, String value); }` — fed by a native thread looping `mpv_wait_event`.
  - `JNI_OnLoad` calls `av_jni_set_java_vm` (dlsym from the already-loaded `libavcodec.so.63`) so MediaCodec-with-Surface works.
- Produces `PlayerService` intent actions (exported=false; tests drive them with `am startservice` as UID 1000): `com.termux.window.action.PROBE` (extras `uri`, `vo`, `hwdec`) — plays the file in a bare probe `PlayerActivity` (full screen, opaque is fine here), logs result lines with tag `FloatPlayer`.

- [ ] **Step 1: Write the test** — `float-player-test.py` with case `probe <vo> <hwdec>`: `am startservice -n com.termux.window/.player.PlayerService -a com.termux.window.action.PROBE --es uri file:///sdcard/Movies/hwdec-fixtures/av1_hdr10_2160p.mkv --es vo <vo> --es hwdec <hwdec>`; wait 8 s; assert logcat `FloatPlayer` has `loaded libmpv` and `playback-time` > 3 s; read `dumpsys SurfaceFlinger --list`/`dumpsys SurfaceFlinger` for the FloatPlayer layer and print its pixel format + dataspace; PASS conditions per combo below. Also case `missing_libmpv`: PROBE with extra `libpath=/nonexistent/libmpv.so` → log `libmpv not loadable`, service stops itself, process alive, no crash in `logcat -b crash`.
- [ ] **Step 2: Run it** → FAIL (service doesn't exist).
- [ ] **Step 3: Implement** bridge (`dlopen` with `RTLD_NOW|RTLD_GLOBAL`, dlsym every `mpv_*` used — no link-time libmpv dependency), CMake, and the PROBE path in `PlayerService` (foreground notification, a minimal `PlayerActivity` with one full-screen `SurfaceView` handed to the service; options: `vo`, `hwdec`, `gpu-context=android`, `opengl-es=yes`, `input-ipc-server=<IPC path>`, `idle=yes`, `keep-open=yes`).
- [ ] **Step 4: Run the 3 probe combos + missing case** on the phone:
  - `gpu` + `mediacodec-copy` → plays (baseline).
  - `mediacodec_embed` + `mediacodec` (zero-copy) → plays; record SurfaceFlinger layer format/dataspace. 10-bit kept = format `P010`/`YCBCR_P010` or `RGBA_1010102` with a BT2020 PQ dataspace.
  - `gpu-next` + `mediacodec` → plays or fails cleanly (record which).
  - `missing_libmpv` → PASS.
  Decision rule: if the app process cannot `dlopen` libmpv at all → **STOP**, report the linker error to the user (fallbacks need a decision: `android_dlopen_ext` with a custom namespace, or copying libs). If zero-copy plays but is 8-bit → record it, continue (not a blocker; report it).
- [ ] **Step 5: Commit** `app/src/main/cpp/ app/src/main/java/com/termux/window/mpv/ app/src/main/java/com/termux/window/player/PlayerService.java app/build.gradle tests/pixel/float-player-test.py`; append a scope.md entry with the probe results (which vo/hwdec is the default from now on).

### Task 2: PlayerService owns playback; transparent PlayerActivity with native PiP; terminal removed

**Files:**
- Modify: `PlayerService.java` (real lifecycle), `AndroidManifest.xml`
- Create: `app/src/main/java/com/termux/window/player/PlayerActivity.java`, `res/layout/activity_player.xml`, `res/values/styles.xml` theme `Theme.FloatPlayer` (translucent, no title, transparent window background, draws under status/nav bars)
- Delete: `TermuxFloatActivity.java`, `TermuxFloatService.java`, `TermuxFloatSessionClient.java`, `TermuxFloatView.java`, `TermuxFloatViewClient.java`, `FloatingBubbleManager.java`, `settings/properties/TermuxFloatAppSharedProperties.java`, `res/layout/activity_main.xml`; remove `termux-shared` + `terminal-view` deps
- Modify: `TermuxFloatDreamService.java` → empty hook (no terminal; `onAttachedToWindow` just `finish()`es), manifest entry kept; delete `dream_terminal.xml`
- Test: `tests/pixel/float-player-test.py`

**Interfaces:**
- Consumes: `MpvBridge` (Task 1), default vo/hwdec from the Task 1 scope entry.
- Produces `PlayerService` actions: `PLAY` (extra `uri`), `STOP`, `SHOW` (starts `PlayerActivity`), `HIDE` (finishes it); state readable via IPC: `path`, `pause`, `time-pos`, `vid`, `video-params/aspect`.
- Produces `PlayerActivity`: manifest `supportsPictureInPicture=true`, `resizeableActivity=true`, `excludeFromRecents=true`, `launchMode=singleTask`, own `taskAffinity`, `configChanges` incl. screenSize|smallestScreenSize|screenLayout|orientation. Binds to `PlayerService`; `SurfaceView` callbacks → `MpvBridge.attachSurface/detachSurface` (attach only from `surfaceCreated`; on reattach restore `vo`). SurfaceView layout = largest rect with the video's aspect (`video-params/aspect`) inside the screen, centred; rest transparent. `onUserLeaveHint` while video plays → `enterPictureInPictureMode` with that aspect (`Rational`, clamped to Android's 1:2.39..2.39:1). Tells the service `onShown()` in `onStart`, `onGone()` in `onStop` when finishing or not in PiP.
- Foreground service notification: title = media title; `START_NOT_STICKY`; stops only on `STOP`.

- [ ] **Step 1: Tests** (IPC JSON helper in the test script):
  - `play`: PLAY h264 → after 3 s `pause=false`, `time-pos` > 2; `dumpsys activity activities` shows `PlayerActivity` resumed, window has `FLAG_TRANSLUCENT`/transparent background (`dumpsys window` `isTranslucent=true` or format `TRANSLUCENT`).
  - `aspect`: PLAY vp9 (16:9) → FloatPlayer SurfaceView layer in `dumpsys SurfaceFlinger` is full width, height = width·9/16 (±2 px).
  - `pip`: `input keyevent KEYCODE_HOME` while playing → activity in PiP (`dumpsys activity` `mInPictureInPictureMode=true` / windowing mode pinned), `time-pos` still advancing, video still decoded (`vid` ≠ `no`).
  - `close_screen`: `am stack`-free: send HIDE (finishes the activity) → 3 s later `time-pos` advancing (audio continues); no `com.termux.window` task in `dumpsys activity recents`.
  - `kill_ui`: `am kill com.termux.window`-style background kill must not stop the foreground service → `time-pos` advancing 3 s later.
  - `screen_off`: `input keyevent KEYCODE_POWER` → 5 s later still advancing; restore screen + unlock (`input keyevent 82`). Print SKIP instead if the screen state can't be restored (never leave the user's screen off).
  - `stop`: STOP → no mpv threads in the process, notification gone, activity finished.
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implement** service lifecycle, `PlayerActivity`, theme, PiP entry, surface attach/detach. Checklist = the mpvEx Phase-2 trap list (memory `project_mpv_rebuild`): never skip surface-callback registration, never leave `vo=null` after reattach, never send `quit` while an `idle` shutdown is in flight.
- [ ] **Step 4: Run** → all PASS over SSH and in lab tmux.
- [ ] **Step 5: Look check by the user** — play a video, open it full screen, go Home (PiP docks via the status-bar patch), reopen; ask the user to confirm transparency + PiP behaviour. Wait for the answer.
- [ ] **Step 6: Commit**; scope.md entry: "terminal removed, DreamService kept as hook".

### Task 3: Open from MiXplorer (ACTION_VIEW), always replace

**Files:**
- Create: `app/src/main/java/com/termux/window/player/OpenActivity.java` (theme `@android:style/Theme.Translucent.NoTitleBar`, `excludeFromRecents`, `noHistory`, finishes in `onCreate`)
- Modify: `AndroidManifest.xml` (VIEW filters: `video/*`, `audio/*`, schemes `file` and `content`; `android:exported="true"`)
- Modify: `PlayerService.java` (`PLAY` accepts content URIs)
- Test: `tests/pixel/float-player-test.py`

**Interfaces:**
- Consumes: `PlayerService` `PLAY` (Task 2).
- Produces: `OpenActivity` forwards `intent.getData()` + `FLAG_GRANT_READ_URI_PERMISSION` to `PlayerService` `PLAY`. For `content://`, the service opens a `ParcelFileDescriptor` and plays `fdclose://<detached fd>` (mpv closes it); `file://` plays the path.

- [ ] **Step 1: Tests** — `view_file`: `am start -a android.intent.action.VIEW -d file:///sdcard/Movies/hwdec-fixtures/h264_1080p.mp4 -t video/mp4 -n com.termux.window/.player.OpenActivity` → IPC `path` ends with `h264_1080p.mp4`, playing. `content_uri`: same with the MediaStore URI of `vp9_1080p.webm` (looked up with `content query --uri content://media/external/video/media --projection _id:_data`) → playing, `path` starts with `fdclose://`. `replace`: VIEW h264 then VIEW vp9 2 s later → `path` = vp9, one `PlayerService` process, `time-pos` < 3. `rapid_replace`: VIEW hevc10 then VIEW h264 100 ms later → h264 wins. `no_task`: after VIEW, `dumpsys activity recents` has no `com.termux.window` task.
- [ ] **Step 2: Run** → FAIL. **Step 3: Implement.** **Step 4: Run** → PASS (SSH + lab).
- [ ] **Step 5: Manual check by the user** — open a video from MiXplorer twice in a row with different files; ask the user to confirm it switched. Wait for the answer.
- [ ] **Step 6: Commit.**

### Task 4: Audio mode (video decoder off) + battery check

**Files:**
- Create: `app/src/main/java/com/termux/window/player/ModeController.java`
- Modify: `PlayerService.java`
- Test: `tests/pixel/float-player-test.py`

**Interfaces:**
- Consumes: `PlayerActivity` shown/gone callbacks, `MpvBridge`, `PlayerService` actions (Task 2).
- Produces `ModeController`: `enum Mode { VIDEO, AUDIO }`; `void onScreenShown()`, `onScreenGone()`, `onScreenOff()`, `onScreenOn()`, `onFileLoaded(boolean hasVideo)`; applies `vid=no` / `vid=auto`. Remembers `playerWasVisibleBeforeScreenOff`.

- [ ] **Step 1: Tests** — `hide_audio`: playing video, HIDE (activity finished) → IPC `vid` = `no`, `current-tracks/video` empty, process thread list has no `CodecLooper` belonging to a video codec (compare `dumpsys media.resource_manager` video-codec count before/after: drops by 1), audio `time-pos` advancing. `video_resume`: after 30 s hidden, SHOW → `vid` ≠ `no`, video `time-pos` within 1 s of audio position, frames advancing (`estimated-frame-number` increases). `screen_cycle`: player shown, screen off → AUDIO; on → VIDEO. `screen_cycle_hidden`: player gone, screen off/on → stays AUDIO. `audio_file`: PLAY an audio-only file (make `tone.opus` fixture) → mode AUDIO, no video surface attached; with SHOW the player screen shows controls only over a transparent background. `battery`: 60 s of a video in AUDIO mode vs 60 s of `tone.opus`: total CPU% of the process (from `/proc/<pid>/stat` utime+stime delta) within 1.5x of the tone run; GPU: no `FloatPlayer` SurfaceFlinger layer while in AUDIO.
- [ ] **Step 2: Run** → FAIL. **Step 3: Implement.** **Step 4: Run** → PASS (SSH + lab).
- [ ] **Step 5: Docs + commit** — `80-pixel-apps.md` Float section rewritten (player, how to open, IPC socket path); scope.md entry with the battery numbers; commit.
