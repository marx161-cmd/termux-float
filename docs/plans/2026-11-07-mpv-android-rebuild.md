# mpv Android rebuild (Float player, build step 1) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Termux mpv/libmpv with working MediaCodec hardware decode and Android GPU contexts, installed on the Pixel as a homelab-repo `.deb`.

**Architecture:** Two recipe changes in the ffmpeg-master termux-packages worktree: (1) ffmpeg gets the MediaCodec hang fix at the shared layer (so ffmpeg CLI and libmpv both benefit), (2) mpv stops masking Android and enables GL/EGL-Android, Vulkan and `android-media-ndk`. Each is proven on the phone by a fixture-driven shell test before the next.

**Tech Stack:** termux-packages build system (docker `ghcr.io/termux/package-builder`), FFmpeg master b6d737a4, mpv 0.41.0, NDK, bash test script on the Pixel.

**Spec:** `~/builds/android/termux_build/termux-float/scope.md` (2026-11-07 entries, decision 2 + build order step 1). Recipe history: `~/builds/android/termux_ffmpeg_master/termux-packages/packages/ffmpeg/scope.md`.

## Global Constraints

- Builds on comrade only, never on the Pixel. Tree: `~/builds/android/termux_ffmpeg_master/termux-packages` (branch `marx/ffmpeg-master-monster`).
- Build command: `CONTAINER_NAME=termux-ffmpeg-master TERMUX_DOCKER_USE_SUDO=1 ./scripts/run-docker.sh ./build-package.sh -i -a aarch64 <pkg>`; logs in `../logs/`.
- Publish: deb + SHA256SUMS + recipe copy to `~/local-repo/termux-custom/<name>-<date>/`, regenerate `~/local-repo/Packages(.gz)` with the docker `dpkg-scanpackages` command in `docs-consolidated/50-android-builds.md`.
- Pixel pin file (`$PREFIX/etc/apt/preferences.d/homelab`) — 1001 only for named packages; **mpv must be added**, nothing widened to `*`.
- Keep FFmpeg pinned at master `b6d737a49c3422ea81381851fa49ef750c9fd367`; keep every existing enable (96), bundle/RUNPATH scheme, python/vapoursynth locks.
- Nonfree build: never publish debs publicly.
- Phone tests run in `tmux -L lab` (app context) AND over SSH (`ssh -p 8022 system@100.69.13.12`); both must pass.
- After any decode test: no orphan `mpv`/`ffmpeg` process left (`pgrep -af '^(mpv|ffmpeg)'` empty).
- Both scope.md files are append-only: add dated entries, never edit old ones.
- Stage explicit paths only; never `git commit -a`.

## Review Focus

1. **Hardware decoder unavailable for a codec** (VVC/H.266 fixture) → mpv must fall back to software and finish, never hang. Pinned in Task 1 test (`vvc` case).
2. **10-bit HDR10 AV1** through `mediacodec-copy` (P010 surfaces) → decodes with correct frame count, not green/garbage or fallback. Pinned in Task 1 test (`av1_hdr10` case, frame-count + `p010` check).
3. **Seeking while hardware decoding** (`--start=50%`) → finishes, no hang. Pinned in Task 1 test (`seek` case).
4. **Killed mid-decode** (timeout/SIGTERM) → no orphan process holding the codec. Pinned in Task 1 test (`kill` case).
5. **`pkg upgrade` on the phone** → custom mpv/ffmpeg not replaced by Termux main. Pinned in Task 4 Step 4 (`apt-cache policy mpv` check).

---

### Task 1: Fixtures, test script, and root cause of the MediaCodec hang

Known: `mpv --hwdec=mediacodec-copy --vo=null` hangs on H.264 (2026-11-07); ffmpeg MediaCodec *encoders* hang from the CLI too (8.0 identical). Hypothesis: in a process with no JVM, ffmpeg uses the NDK `AMediaCodec` path, and a native executable has no binder thread pool, so codec callbacks from the media server are never delivered. App processes always have one.

**Files:**
- Create: `termux-float/tests/pixel/make-fixtures.sh` (runs on comrade)
- Create: `termux-float/tests/pixel/mpv-hwdec-test.sh` (runs on the Pixel, deployed to `~/tests/termux/`)
- Create: `termux-float/tests/pixel/binderpool-shim.c` (probe only, throwaway)

**Interfaces:**
- Produces: `mpv-hwdec-test.sh [--ffmpeg]` → exit 0 only if every case passes; prints one `PASS|FAIL <case> <reason>` line per case. Fixtures in `/sdcard/Movies/hwdec-fixtures/`. Later tasks rerun it unchanged.

- [ ] **Step 1: Make the fixtures on comrade** — `make-fixtures.sh` writes to `~/builds/android/termux_build/termux-float/tests/pixel/fixtures/` (gitignored), each 10 s, from `testsrc2`, with an audio tone:
  - `h264_1080p.mp4` (libx264, yuv420p, 1920x1080@30)
  - `hevc10_2160p.mkv` (libx265 main10, 3840x2160@30)
  - `av1_hdr10_2160p.mkv` (libsvtav1, yuv420p10le, 3840x2160@60, `-color_primaries bt2020 -color_trc smpte2084 -colorspace bt2020nc`)
  - `vp9_1080p.webm` (libvpx-vp9)
  - `vvc_1080p.mkv` (libvvenc — no MediaCodec decoder exists, fallback case)
  Then `adb push` (or scp) to `/sdcard/Movies/hwdec-fixtures/`. Check: `ffprobe` on the phone shows the expected codec/pix_fmt for each.

- [ ] **Step 2: Write `mpv-hwdec-test.sh`** with these cases, each under `timeout 40`, `mpv --no-config --vo=null --ao=null -v`:
  - `h264`, `hevc10`, `vp9`: `--hwdec=mediacodec-copy --frames=200` → exit 0, log contains `Using hardware decoding (mediacodec-copy)`.
  - `av1_hdr10`: same, plus log shows a `p010` hw format and exactly 200 frames decoded.
  - `vvc`: `--hwdec=mediacodec-copy --frames=200` → exit 0, log has NO `Using hardware decoding`.
  - `seek`: `h264` with `--start=50% --frames=60` → exit 0, hardware decoding used.
  - `kill`: start `av1_hdr10` with no frame limit, `kill -TERM` after 3 s → process gone within 5 s.
  - After all cases: `pgrep -af '^(mpv|ffmpeg)'` empty, else FAIL `orphans`.
  - `--ffmpeg` flag adds: `ffmpeg -hwaccel mediacodec -i h264_1080p.mp4 -f null -` and `ffmpeg -i h264_1080p.mp4 -c:v h264_mediacodec -f null -` both exit 0 within 40 s.
  Timeout counts as FAIL `hang`.

- [ ] **Step 3: Run it to confirm today's failure** — in `tmux -L lab` on the Pixel: `~/tests/termux/mpv-hwdec-test.sh --ffmpeg`. Expected: `FAIL h264 hang` (and the other hardware cases), `vvc` PASS.

- [ ] **Step 4: Capture where it hangs** — while a hung `mpv --hwdec=mediacodec-copy` runs: `su -c "debuggerd -b <pid>"` → save to `termux-float/tests/pixel/logs/hang-stack-20261107.txt`. Expected (if hypothesis holds): main/decoder thread blocked in `AMediaCodec_*` / binder transact, and no `binder:` pool threads in the process.

- [ ] **Step 5: Probe the hypothesis** — `binderpool-shim.c`: a `__attribute__((constructor))` that `dlopen("libbinder_ndk.so")` and calls `ABinderProcess_startThreadPool()`. Build with NDK clang (`--target=aarch64-linux-android29 -shared -fPIC`), push, rerun Step 3 with `LD_PRELOAD=<shim>`.
  - Hardware cases PASS → hypothesis confirmed, go to Task 2.
  - Still hanging → **STOP**, report the stack from Step 4 to the user. The Task 2 fix is wrong; re-plan with them before continuing.

- [ ] **Step 6: Commit** (termux-float repo) `tests/pixel/make-fixtures.sh tests/pixel/mpv-hwdec-test.sh tests/pixel/binderpool-shim.c tests/pixel/logs/hang-stack-20261107.txt .gitignore`, message `tests: mpv/ffmpeg MediaCodec hwdec test + hang root cause`.

### Task 2: ffmpeg rev 4 — binder thread pool for the NDK MediaCodec path

**Files:**
- Create: `termux-packages/packages/ffmpeg/libavcodec-mediacodec_wrapper.c-binder-threadpool.patch`
- Modify: `termux-packages/packages/ffmpeg/build.sh` (`TERMUX_PKG_REVISION` 3 → 4)
- Modify: `termux-packages/packages/ffmpeg/scope.md` (append dated entry)

**Interfaces:**
- Consumes: Task 1 result (confirmed hypothesis), `mpv-hwdec-test.sh --ffmpeg`.
- Produces: `ffmpeg 9.1~git20261029-4` installed on the Pixel; every NDK `AMediaCodec` create in libavcodec first ensures a binder thread pool.

- [ ] **Step 1: Write the patch** — in `libavcodec/mediacodec_wrapper.c`, in the NDK codec create path (`mediacodec_ndk_create*` / `ff_AMediaCodec_create*` when the NDK backend is selected), call a `static void ensure_binder_threadpool(void)` guarded by `pthread_once`: `dlopen("libbinder_ndk.so", RTLD_NOW)` → `dlsym("ABinderProcess_startThreadPool")` → call if found. `dlopen` (not a link-time dependency) so nothing changes for API < 29 or in JVM processes where the pool already exists (the call is idempotent there).
- [ ] **Step 2: Build** with the Global Constraints command for `ffmpeg`. Expected: `output/ffmpeg_9.1~git20261029-4_aarch64.deb`; `strings` of the deb's `libavcodec.so.63*` contains `ABinderProcess_startThreadPool`.
- [ ] **Step 3: Publish + install** — copy to `~/local-repo/termux-custom/ffmpeg-master-monster-20261030/` (+ SHA256SUMS), regenerate the index, on the Pixel `apt update && apt install ffmpeg` (pin 1001 already covers it). Check `ffmpeg -version` reports rev 4.
- [ ] **Step 4: Run the test without the shim** — `mpv-hwdec-test.sh --ffmpeg` in `tmux -L lab` and over SSH. Expected: all PASS (repo mpv already links our ffmpeg). Also rerun `~/tests/termux/ffmpeg-stage2-test.sh` → all OK (no regression).
- [ ] **Step 5: Commit** (termux-packages, branch `marx/ffmpeg-master-monster`) the patch, `build.sh`, and a `scope.md` entry: "2026-11-07 — rev 4: MediaCodec CLI hang fixed (binder thread pool); open item closed". Message `ffmpeg: rev 4 - start binder thread pool for NDK MediaCodec`.

### Task 3: mpv rev 7 — Android GPU contexts + android-media-ndk

**Files:**
- Modify: `termux-packages/packages/mpv/build.sh`
- Create: `termux-packages/packages/mpv/scope.md`

**Interfaces:**
- Consumes: ffmpeg rev 4 (build dependency resolves to it in the builder: build ffmpeg rev 4 first in the same container, `-i` installs it).
- Produces for the Float plan: `libmpv.so` exporting `mpv_create`, `mpv_render_context_create`; `--gpu-context=help` lists `android`; `--vo=help` lists `mediacodec_embed`; option `wid` accepts an Android Surface (set via JNI by the host app).

- [ ] **Step 1: Write the expected-capability check into `mpv-hwdec-test.sh`** — new case `caps`: `mpv --gpu-context=help` contains `android`; `mpv --vo=help` contains `mediacodec_embed` and `gpu-next`; `nm -D $PREFIX/lib/libmpv.so` contains `mpv_render_context_create`. Run it now → FAIL `caps` (current mpv).
- [ ] **Step 2: Change the recipe** — `TERMUX_PKG_REVISION=7`; remove the `sed ... host_machine.system() == 'android' ... false` line; set `-Dgl=enabled -Degl-android=enabled -Dvulkan=enabled -Dandroid-media-ndk=enabled`; add `vulkan-loader-android` to `TERMUX_PKG_DEPENDS` and `vulkan-headers` to build deps; keep `-Daaudio=enabled`, `-Dlibmpv=true`, the opensles `mpv.conf`. If meson then demands Android-only features that need a JVM at build time (e.g. `audiotrack`), set them `disabled` explicitly and record each one in the mpv `scope.md`.
- [ ] **Step 3: Build** `mpv`. Expected: `output/mpv_0.41.0-7_aarch64.deb`. If meson fails, fix per Step 2's rule; if a fix would need patching mpv source, STOP and ask the user.
- [ ] **Step 4: Install on the Pixel** via `apt install ./mpv_0.41.0-7_aarch64.deb` (from a pushed copy, before publishing). Run `mpv-hwdec-test.sh --ffmpeg` in `tmux -L lab` and over SSH → all PASS including `caps`.
- [ ] **Step 5: CLI sanity** — `mpv --no-config --vo=tct --frames=30 h264_1080p.mp4` renders in Termux; `mpv --no-video` plays the fixture's tone audibly (check `pactl`/shared audio first, per memory rule). Both work as before the rebuild.
- [ ] **Step 6: Commit** `packages/mpv/build.sh packages/mpv/scope.md`, message `mpv: rev 7 - android gpu contexts, android-media-ndk, gl+vulkan`.

### Task 4: Publish, pin, document

**Files:**
- Create: `~/local-repo/termux-custom/mpv-android-20261107/` (deb, SHA256SUMS, recipe copy)
- Modify: Pixel `$PREFIX/etc/apt/preferences.d/homelab`
- Modify: `~/homelab/docs-consolidated/50-android-builds.md`, `~/homelab/docs-consolidated/80-pixel-apps.md`
- Modify: `termux-float/scope.md` (append)

- [ ] **Step 1: Publish** the mpv deb + SHA256SUMS + recipe copy, regenerate `Packages(.gz)`.
- [ ] **Step 2: Pin** — add `Package: mpv` / `Pin: release o=homelab`-style stanza matching the existing ffmpeg one, priority 1001.
- [ ] **Step 3: Reinstall from the repo** — `apt update && apt install --reinstall mpv` → version `0.41.0-7`.
- [ ] **Step 4: Upgrade-safety check** — `apt-cache policy mpv ffmpeg` shows the homelab versions as candidates at 1001; `apt upgrade --simulate` would not replace either.
- [ ] **Step 5: Docs** — 50: mpv recipe line + build note; 80: replace "MediaCodec encoders hang from the CLI" with the fix (rev 4) and list mpv rev 7 capabilities; float `scope.md`: dated entry "build step 1 done" with the test result line.
- [ ] **Step 6: Commit** float `scope.md` (termux-float repo). `docs-consolidated` is not a git repo → nothing to commit there.
