# MediaCodec hangs when used from a Termux command-line process (mpv / ffmpeg)

**Question:** Why does hardware decoding via the NDK `AMediaCodec` API hang forever
when mpv or ffmpeg run as native command-line processes inside Termux, and how do we
fix it for all Termux programs (without a JVM)? Starting a binder thread pool did NOT fix it.

## Environment

| | |
|---|---|
| Device | Google Pixel 10 Pro ("blazer"), Tensor G5 |
| OS | Android 16 (SDK 36), crDroid 16.0 custom ROM, build BP4A.251205.006, security patch 2026-10-01 |
| Kernel | 6.6.98-android15-8 |
| SELinux | **Permissive** (so not an SELinux denial) |
| Media APEX | `com.android.media.swcodec@361099999` |
| Termux app | 0.118.0, installed as a **system app with sharedUserId `android.uid.system`** |
| Process identity | `uid=1000(system)`, context `u:r:system_app:s0`, groups incl. 1007(log), 3003(inet), 1077(external_storage) |
| termux-exec | 2.5.0 (`LD_PRELOAD=$PREFIX/lib/libtermux-exec-ld-preload.so` in every process) |
| ffmpeg | custom build of FFmpeg master `b6d737a4` (2026-10-29), Termux package `9.1~git20261029-3`, built with `--enable-jni --enable-mediacodec`, links `libmediandk.so` directly |
| mpv | Termux repo `0.41.0-6`, linked against that ffmpeg (sonames avcodec 63) |

How the processes run: the Termux app (a normal app process, has ~15 binder threads and a JVM)
fork+execs a shell; mpv/ffmpeg are **plain native ELF executables** started from that shell (or
over Termux sshd). They have no JVM and, by default, **0 binder threads**. Same result from a
shell inside the Termux app and over SSH.

## Reproduction

Test file: 10 s 1080p H.264 (`testsrc2`), also HEVC 10-bit 2160p, AV1 10-bit HDR10 2160p, VP9 1080p.

```sh
mpv --no-config --vo=null --ao=null -v --hwdec=mediacodec-copy --frames=200 h264_1080p.mp4
ffmpeg -c:v h264_mediacodec -i h264_1080p.mp4 -f null -          # decoder
ffmpeg -i h264_1080p.mp4 -pix_fmt nv12 -c:v h264_mediacodec -f null -   # encoder
```

**Result:** all of them hang forever (killed after 40 s). Same for HEVC, AV1, VP9. A VVC file
(no hardware decoder exists) correctly falls back to software and finishes. Plain software decode works.
The old ffmpeg 8.0 build hung identically, so it's not new to this ffmpeg build. A hung mpv does
not even exit on SIGTERM within 5 s.

## What mpv/ffmpeg log (mpv -v)

```
[vd] Using underlying hw-decoder 'h264_mediacodec'
[ffmpeg/video] h264_mediacodec: Both surface and native_window are NULL
[ffmpeg/video] h264_mediacodec: Using surface 0x0
[ffmpeg/video] h264_mediacodec: No Java virtual machine has been registered
[ffmpeg/video] h264_mediacodec: Failed to getCodecNameByType(video/avc, 8)
[ffmpeg/video] h264_mediacodec: MediaCodec started successfully: codec = c2.google.avc.decoder, ret = 0
```
So ffmpeg uses the NDK path (no JVM, no surface = ByteBuffer/copy output). Then: no frames ever come out.

## logcat while it hangs (process pid in parentheses; 991 = `google.hardware.media.c2@3.0-service`)

```
D/CCodec: allocate(c2.google.avc.decoder)
I/ApexCodecsLazy: Failed to load libcom.android.media.swcodec.apexcodecs.so: dlopen failed: library not found
I/Codec2Client: Available Codec2 services: "default" "default2" "software"
W/libbinder.BackendUnifiedServiceManager: Thread Pool max thread count is 0. Cannot cache binder as linkToDeath cannot be implemented. serviceName: android.hardware.media.c2.IComponentStore/default
I/GC2_Store(991): [createComponent] component(c2.google.avc.decoder) is created
W/libbinder.BpBinder: Linking to death on android.hardware.media.c2.IComponent but there are no threads (yet?) listening to incoming transactions. See ProcessState::startThreadPool and ProcessState::setThreadPoolMaxThreadCount ...
W/libbinder.BpBinder: Linking to death on android.media.IMediaPlayerService but there are no threads (yet?) ...
W/libbinder.BpBinder: Linking to death on android.media.IResourceManagerService but there are no threads (yet?) ...
W/libbinder.BpBinder: Linking to death on android.hardware.media.bufferpool2.IClientManager but there are no threads (yet?) ...
W/mpv: AIBinder_linkToDeath is being called with a non-null cookie and no onUnlink callback set.
I/CCodecBufferChannel: [c2.google.avc.decoder#943] Created output block pool with allocatorID 17 => poolID 206 - OK
D/CCodecBufferChannel: [c2.google.avc.decoder#943] Configured output block pool ids 206 => OK
D/CCodecBufferChannel: [c2.google.avc.decoder#943] Configured output usage [0x1]
W/GC2_Dec(991): [0] VPU reported warn 0x20000000 for stream iova 0xfe80001f
   ... then nothing more, no output buffers, no errors.
```

## Thread dump of the hung mpv (`debuggerd -b`)

Threads: `CCodecWatchdog`, 3x `CodecLooper`, `NDK MediaCodec_`, `demux`, `vo`, `worker`, lua threads,
main thread. **No `binder:` threads.** Main thread (busy-polling for output):

```
#00 libc.so syscall
#01 libc.so pthread_cond_signal
#02 libstagefright_foundation.so android::ALooper::post(...)
#03 libstagefright_foundation.so android::AMessage::post(long)
#04 libmediandk.so requestActivityNotification(AMediaCodec*)
#05 libmediandk.so AMediaCodec_dequeueOutputBuffer
```
`NDK MediaCodec_` and `CodecLooper` threads idle in `ALooper::loop()`; two `CodecLooper` threads are
`bufferpool2 Accessor::invalidatorThread` / `evictorThread` waiting on condition variables.

## What we tried

1. **Hypothesis:** native process has no binder thread pool, so Codec2's callbacks
   (`IComponentListener::onWorkDone` etc.) are never delivered.
2. **Probe 1:** `LD_PRELOAD` shim whose constructor does
   `dlopen("libbinder_ndk.so")` → `ABinderProcess_startThreadPool()`.
   Result: mpv now has **3 binder threads**, but it **still hangs**, and logcat still prints the
   "no threads (yet?) listening" / "Thread Pool max thread count is 0" warnings.
3. **Probe 2:** same shim, calling `ABinderProcess_setThreadPoolMaxThreadCount(4)` **before**
   `ABinderProcess_startThreadPool()`. Result: **still hangs**, still **4** "no threads (yet?)"
   warnings in logcat.

Shim (built with NDK r29, `--target=aarch64-linux-android29 -shared -fPIC`, preloaded after termux-exec):
```c
__attribute__((constructor)) static void start_pool(void) {
    void *h = dlopen("libbinder_ndk.so", RTLD_NOW);
    void (*start)(void) = h ? dlsym(h, "ABinderProcess_startThreadPool") : NULL;
    int (*setmax)(unsigned) = h ? dlsym(h, "ABinderProcess_setThreadPoolMaxThreadCount") : NULL;
    if (setmax) setmax(4);
    if (start) start();
}
```

## Open questions for you

- Why does libbinder still report "max thread count is 0 / no threads listening" after
  `ABinderProcess_setThreadPoolMaxThreadCount(4)` + `ABinderProcess_startThreadPool()` ran in a
  constructor before `main()`? Different `ProcessState` instance? Wrong driver (`/dev/binder` vs
  `/dev/vndbinder` / `hwbinder`)? Does libmediandk/Codec2 client use something that needs a
  pool started in a different way (e.g. `android::ProcessState::self()->startThreadPool()` from
  libbinder C++, `IPCThreadState::joinThreadPool`, or `ABinderProcess_joinThreadPool` on a thread)?
- Is it the bufferpool2 / output block pool (allocator 17, usage 0x1 = CPU read, no surface)
  rather than binder callbacks? Does ByteBuffer-mode Codec2 output need something a CLI process lacks?
- Is this the known "AMediaCodec in a native executable" problem, and what do native daemons
  (e.g. `screenrecord`, `stagefright` CLI, `/system/bin/mediacodec` tests) do differently? Note
  `screenrecord` works from a shell on Android.
- Could running as `uid 1000` / `system_app` (not a regular app uid, not shell uid 2000) matter
  (resource manager client registration, `IResourceManagerService`)?

## Goal / constraints

Fix it once for every program started from Termux (preferred: a small `LD_PRELOAD` library that
does the right setup lazily on first `AMediaCodec_*` use; shells fork constantly, so no eager binder
setup in every process if avoidable). Rebuilding ffmpeg/mpv is possible but not preferred. Root is
available. The final mpv-based player will run inside an app process (JVM present), so this is
mainly about the command-line case.

---

## RESOLVED 2026-11-07 — two copies of libbinder (Termux `libandroid-stub` linker namespaces)

Gemini's HIDL/hwbinder theory did not fit: the hung process never opened `/dev/hwbinder`, and the
stuck buffer pool was the AIDL one (`libstagefright_aidl_bufferpool2.so`).

Real cause: Termux's `libandroid-stub` package ships forwarder libs `$PREFIX/lib/libmediandk.so` and
`$PREFIX/lib/libbinder_ndk.so`, which load the real system libraries through `libtermux-platform-ns.so`
in a **separate linker namespace**. The process then holds **two copies** of `libbinder.so` /
`libbinder_ndk.so` (two `/dev/binder` fds, two `r-xp` mappings of each). The probe's
`dlopen("libbinder_ndk.so")` started a thread pool on the default-namespace copy; libmediandk's
Codec2 client uses the platform-namespace copy, which still had none.

Fix: start the pool through the forwarder, `dlopen("$PREFIX/lib/libbinder_ndk.so")` →
`ABinderProcess_setThreadPoolMaxThreadCount(4)` + `ABinderProcess_startThreadPool()`. Result: mpv
hardware decode PASS for H.264, HEVC 10-bit, VP9, AV1 HDR10, plus seek and SIGTERM; ffmpeg
`h264_mediacodec` decode AND encode PASS; VVC falls back to software. Known limit: in ByteBuffer
(copy) mode Codec2 returns 8-bit (`YUV420Flexible`) for 10-bit content; HDR tags (BT.2020/PQ) survive.
