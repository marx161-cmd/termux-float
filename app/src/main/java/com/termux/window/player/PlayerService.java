package com.termux.window.player;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;

import com.termux.window.R;
import com.termux.window.mpv.MpvBridge;

/**
 * Owns the single mpv instance and the foreground notification. PlayerActivity only lends its Surface;
 * closing the screen or its PiP never stops playback. Only ACTION_STOP does.
 */
public class PlayerService extends Service implements MpvBridge.EventListener {
    static final String TAG = MpvBridge.TAG;
    private static final String A = "com.termux.window.action.";
    public static final String ACTION_PLAY = A + "PLAY", ACTION_PROBE = A + "PROBE", ACTION_STOP = A + "STOP",
            ACTION_SHOW = A + "SHOW", ACTION_HIDE = A + "HIDE", ACTION_TOGGLE_PAUSE = A + "TOGGLE_PAUSE";
    public static final String IPC_PATH = "/data/data/com.termux/files/usr/tmp/float-mpv.sock";
    public static final String LOG_PATH = "/data/data/com.termux/files/usr/tmp/float-mpv.log";
    // defaults from scope.md 2026-11-07 (Task 1 probe): zero-copy into GL; HDR auto-switch pending user OK
    // 2026-11-12 (user): the bare path for ALL video - the hardware decoder writes straight into the window's surface,
    // mpv draws nothing (no mpv subtitles/OSD; user: fine). Software-decoded files fall back to gpu (see hwdecCheck).
    static final String DEFAULT_VO = "mediacodec_embed", DEFAULT_HWDEC = "mediacodec";
    private static final String CHANNEL = "player";
    private static final int NOTIF_ID = 1, ERR_ID = 2;

    /** UI callbacks (main thread). */
    interface Listener { void onVideoAspect(double aspect); }

    private static PlayerService instance;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean mpvReady;
    private boolean tearingDown;             // mpv being destroyed on the worker; PLAYs arriving now are queued
    private Intent queuedPlay;
    private Surface attachedSurface;         // only this surface's destroy may detach (relaunch overlap)
    private volatile boolean paused;
    private volatile double aspect;          // 0 = no video
    private volatile double demuxW, demuxH, paramsAspect;
    private volatile boolean fileLoaded;
    private long pendingHook = -1;           // on_preloaded hook held until a surface exists (video-only files)
    private boolean surfaceAttached;
    private boolean screenOff;
    /** Screen off -> audio at once (Android stops the activity only seconds later); on -> video if still shown. */
    private final android.content.BroadcastReceiver screenReceiver = new android.content.BroadcastReceiver() {
        @Override public void onReceive(android.content.Context c, Intent i) {
            if (!mpvReady) return;
            if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) {
                screenOff = true;
                if (surfaceAttached) { MpvBridge.setPropertyAsync("vid", "no"); Log.i(TAG, "screen off -> audio"); }
            } else if (Intent.ACTION_SCREEN_ON.equals(i.getAction())) {
                screenOff = false;
                if (surfaceAttached) { videoOn(); Log.i(TAG, "screen on -> video"); }
            }
        }
    };
    private String title = "Float player";
    private volatile String artist;
    private volatile double duration;
    private volatile boolean eof, idle;          // file finished (keep-open) / nothing loaded
    private volatile String path;                // current file (shelf cover lookup)
    private volatile double volume = 100;        // mpv's own volume (the shelf slider), not Android's media volume
    private volatile double timePos;             // observed: the UI never reads mpv synchronously (ANR 2026-11-08)
    // HDR auto-switch (user 2026-11-08: OK without mpv subtitles/OSD): PQ/HLG video -> mediacodec_embed = 10-bit
    // straight to the display; every new file starts on baseVo again
    private volatile String baseVo = DEFAULT_VO;
    private volatile boolean hdrAuto = true;
    private LocalSession session;            // main thread; exists while mpv does
    private Listener ui;

    static PlayerService get() { return instance; }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        // the comrade remote must not depend on boot/update broadcasts alone: a shared-UID install or force-stop
        // kills it with no restart (seen 2026-11-08); every player start revives it (no-op when it runs)
        startService(new Intent(this, com.termux.window.remote.RemoteService.class)
                .setAction(com.termux.window.remote.RemoteService.ACTION_REMOTE_ENSURE));
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        Log.i(TAG, "start #" + startId + " action=" + action);
        if (ACTION_STOP.equals(action)) { queuedPlay = null; shutdown(); return START_NOT_STICKY; }
        if (tearingDown) {                       // never touch a dying mpv: run the PLAY once teardown finished
            if (ACTION_PLAY.equals(action) || ACTION_PROBE.equals(action)) { queuedPlay = intent; Log.i(TAG, "PLAY queued (teardown)"); }
            return START_NOT_STICKY;
        }
        if (ACTION_TOGGLE_PAUSE.equals(action) && mpvReady) {
            MpvBridge.commandAsync(new String[]{"cycle", "pause"});
            return START_NOT_STICKY;
        }
        if (ACTION_PLAY.equals(action) || ACTION_PROBE.equals(action)) {
            goForeground();
            if (ensureMpv(intent)) {
                String uri = intent.getStringExtra("uri");
                if (uri == null && intent.getData() != null) uri = intent.getData().toString();
                if (uri != null) {
                    // audio_only (Termux floatctl's YouTube stubs): per file, so the playlist never fetches/decodes video
                    String opts = intent.getBooleanExtra("audio_only", false) ? "ytdl-format=bestaudio/best" : null;
                    play(uri, opts);
                    java.util.ArrayList<String> q = intent.getStringArrayListExtra("queue");   // browser: rest of folder
                    if (q != null) for (String p : q) enqueue(p, opts);
                }
                else showScreen();
                // with a file: the screen is shown from the on_preloaded hook, and only if it has video
                // (audio-only = no screen until there are controls to show; an empty see-through screen blocks touches)
            }
        } else if (ACTION_SHOW.equals(action) && mpvReady) {
            showScreen();
        } else if (ACTION_HIDE.equals(action)) {
            PlayerActivity.finishIfShown();
            stashVideo();
        }
        if (!mpvReady) {                 // nothing to play (unknown action, or load failed): never linger
            stopForeground(true);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private boolean ensureMpv(Intent i) {
        if (mpvReady) return true;
        String lib = orDefault(i.getStringExtra("libpath"), MpvBridge.DEFAULT_LIB);
        if (!MpvBridge.load(lib)) { Log.e(TAG, "libmpv not loadable: " + MpvBridge.lastError()); errorNotice(MpvBridge.lastError()); return false; }
        if (!MpvBridge.create()) { Log.e(TAG, "mpv_create failed"); errorNotice("mpv_create failed"); return false; }
        baseVo = orDefault(i.getStringExtra("vo"), DEFAULT_VO);
        hdrAuto = !"off".equals(i.getStringExtra("hdr"));
        MpvBridge.setVo(baseVo);
        // the user's own mpv config folder (2026-11-14): mpv.conf, scripts/ (Lua), script-opts/ - Float's own, not
        // the terminal mpv's, so terminal settings (vo ...) can't break the player
        String cfg = FloatMpvConfig.ensure(this);
        if (cfg != null) {
            opt("config", "yes");
            opt("config-dir", cfg);
        }
        // web links: an explicit format, else the ytdl hook sees vid=no (set below until a surface exists) and fetches
        // AUDIO ONLY. mpv.conf (read at initialize) may override it.
        opt("ytdl-format", "bv*+ba/b");
        opt("vo", "null");                 // the real vo is set when a surface attaches
        opt("hwdec", orDefault(i.getStringExtra("hwdec"), DEFAULT_HWDEC));
        opt("gpu-context", "android");
        opt("opengl-es", "yes");
        opt("input-ipc-server", IPC_PATH);
        opt("log-file", LOG_PATH);
        opt("msg-level", "all=v");
        opt("idle", "yes");
        opt("keep-open", "yes");
        opt("ao", "aaudio,opensles");
        // mpv's own text (OSD, subtitles) in the player's font, Storopia (scope 2026-11-08)
        String fd = com.termux.window.skin.Skin.fontDir();
        if (fd != null) {
            opt("osd-fonts-dir", fd); opt("sub-fonts-dir", fd);
            opt("osd-font", "Storopia"); opt("sub-font", "Storopia");
        }
        int r = MpvBridge.initialize();
        if (r < 0) { Log.e(TAG, "mpv_initialize: " + MpvBridge.errorString(r)); errorNotice("mpv_initialize: " + MpvBridge.errorString(r)); return false; }
        MpvBridge.setEventListener(this);
        MpvBridge.hookAdd("on_preloaded");   // tracks known, streams not yet selected
        android.content.IntentFilter f = new android.content.IntentFilter(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        registerReceiver(screenReceiver, f);
        // the receiver only reports changes: start from the real state (screen may already be off, e.g. a PLAY
        // from comrade/IPC while the phone lies locked)
        screenOff = !getSystemService(android.os.PowerManager.class).isInteractive();
        MpvBridge.observe("video-params/aspect", MpvBridge.FORMAT_DOUBLE);
        // Video decoding only runs while a surface is attached (vid=auto); otherwise vid=no. So the decoder always
        // starts with the GPU context present (hwdec works) and audio-only never decodes video.
        opt("vid", "no");
        MpvBridge.observe("media-title", MpvBridge.FORMAT_STRING);
        MpvBridge.observe("pause", MpvBridge.FORMAT_FLAG);
        MpvBridge.observe("duration", MpvBridge.FORMAT_DOUBLE);
        MpvBridge.observe("metadata/by-key/artist", MpvBridge.FORMAT_STRING);
        MpvBridge.observe("eof-reached", MpvBridge.FORMAT_FLAG);
        MpvBridge.observe("video-params/gamma", MpvBridge.FORMAT_STRING);
        MpvBridge.observe("idle-active", MpvBridge.FORMAT_FLAG);
        MpvBridge.observe("volume", MpvBridge.FORMAT_DOUBLE);
        MpvBridge.observe("path", MpvBridge.FORMAT_STRING);
        com.termux.window.MediaKeys.setLocalListener(new com.termux.window.MediaKeys.Listener() {
            @Override public void onOwnerChanged(com.termux.window.MediaKeys.Owner o) {
                if (session != null) session.setActive(o != com.termux.window.MediaKeys.Owner.COMRADE);
            }
            @Override public void onReassert() {
                // after the comrade session's change has reached system_server
                main.postDelayed(() -> { if (live() && session != null && !paused) session.bump(posMs()); }, 300);
            }
        });
        mpvReady = true;
        getSystemService(NotificationManager.class).cancel(ERR_ID);   // an earlier "mpv missing" notice is stale now

        session = new LocalSession(this, new LocalSession.Callbacks() {
            // media keys / card: ignored unless a live mpv exists (never resurrect a stopped player)
            @Override public void play() { if (live()) MpvBridge.setPropertyAsync("pause", "no"); }
            @Override public void pause() { if (live()) MpvBridge.setPropertyAsync("pause", "yes"); }
            @Override public void seekTo(long ms) { if (live()) MpvBridge.commandAsync(new String[]{"seek", String.valueOf(ms / 1000.0), "absolute+exact"}); }
            @Override public void stop() { if (live()) shutdown(); }
        });
        session.setActive(com.termux.window.MediaKeys.owner() != com.termux.window.MediaKeys.Owner.COMRADE);
        return true;
    }

    private volatile boolean screenForNextLoad;   // a user-opened file: show the screen once its tracks are known

    private void play(String uri) { play(uri, null); }

    /** opts = mpv per-file options ("k=v,k2=v2") or null. */
    private void play(String uri, String opts) {
        Log.i(TAG, "loadfile " + uri + (opts == null ? "" : " [" + opts + "]"));
        if (uri.startsWith("http://") || uri.startsWith("https://")) webQuality();
        screenForNextLoad = true;
        MpvBridge.commandAsync(opts == null ? new String[]{"loadfile", uri, "replace"}
                : new String[]{"loadfile", uri, "replace", "-1", opts});
        MpvBridge.setPropertyAsync("pause", "no");
    }

    // ---- video = Guake-style overlay (2026-11-12); native PiP kept via PlayerActivity ----
    private VideoOverlay overlay;
    private VideoOverlay overlay() { if (overlay == null) overlay = new VideoOverlay(this); return overlay; }

    /** Video: drop it down as the top overlay (a PiP, if any, folds back into it). Music: pull the shelf out. */
    /**
     * The mode the user left the video in (2026-11-12): a new file / the next track starts in the SAME mode instead of
     * popping up full size. OVERLAY = top drop-down, PIP = native PiP, STASH = stashed / PiP dismissed (audio, warm
     * while the stash window lives). Back to OVERLAY after a full stop.
     */
    enum VMode { OVERLAY, PIP, STASH }
    private VMode vmode = VMode.OVERLAY;

    /** Explicit show (shelf, notification, cutout): the top overlay. Music: pull the shelf out. */
    private void showScreen() {
        if (aspect > 0) { vmode = VMode.OVERLAY; PlayerActivity.finishIfShown(); overlay().show(); }
        else PlayerControls.get(this).openFromEdge();
    }

    /** A new file with video is ready: present it in the current mode. */
    private void presentNewVideo() {
        Log.i(TAG, "new video -> " + vmode);
        switch (vmode) {
            case OVERLAY: if (!videoUp()) { PlayerActivity.finishIfShown(); overlay().show(); } break;
            case PIP: if (!PlayerActivity.isUp()) videoToPip(null); break;
            case STASH: break;                    // stays stashed (warm window keeps rendering) / audio only
        }
    }

    /** The PiP was swiped away (not handed back to the overlay): audio only = stashed. */
    void onPipGone() { if (vmode == VMode.PIP) { vmode = VMode.STASH; Log.i(TAG, "PiP dismissed -> STASH"); } }

    boolean videoUp() { return overlay != null && overlay.isShown(); }
    /** Remove the video window (PiP hand-over, stop): the decoder goes off. */
    void hideVideo() { if (overlay != null) overlay.hide(); }
    /** User hides the video: WARM stash - decoder keeps running into a 1 px off-screen surface, comes back with no cut. */
    void stashVideo() { vmode = VMode.STASH; if (overlay != null) overlay.stash(); }
    /** Cutout swipe right: video up <-> warm stash (a PiP folds back into the overlay). */
    void toggleVideo() { if (videoUp()) stashVideo(); else showVideo(); }
    void showVideo() { if (aspect > 0) showScreen(); }

    /** Pinch-in / PiP button: overlay -> native PiP, launched straight into PiP from the overlay's rect. */
    void videoToPip(android.graphics.Rect from) {
        if (aspect <= 0 || android.os.Build.VERSION.SDK_INT < 33) return;
        double a = Math.max(1 / 2.39, Math.min(2.39, aspect));
        android.app.PictureInPictureParams.Builder b = new android.app.PictureInPictureParams.Builder()
                .setAspectRatio(new android.util.Rational((int) Math.round(a * 1000), 1000))
                .setAutoEnterEnabled(true).setSeamlessResizeEnabled(true);
        if (from != null && !from.isEmpty()) b.setSourceRectHint(from);
        Log.i(TAG, "overlay -> PiP");
        vmode = VMode.PIP;
        hideVideo();
        relaunchIntoPip(b.build());
    }

    /** The PiP was expanded: back into the top overlay. */
    void pipToOverlay() { Log.i(TAG, "PiP expanded -> overlay"); vmode = VMode.OVERLAY; if (aspect > 0 && mpvReady) overlay().show(); }

    @Override public void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        if (overlay != null) overlay.relayout();
    }

    /** Android 13+: start the player directly as a PiP (after the old instance has finished). */
    void relaunchIntoPip(android.app.PictureInPictureParams params) {
        main.postDelayed(() -> {
            if (!mpvReady) return;
            Intent i = new Intent(this, PlayerActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(PlayerActivity.EXTRA_ENTER_PIP, true);   // fallback if the launch lands full screen
            android.app.ActivityOptions o = android.app.ActivityOptions.makeLaunchIntoPip(params);
            startActivity(i, o.toBundle());
        }, 150);
    }

    // ---- called by PlayerActivity (main thread) ----
    void setUi(Listener l) { ui = l; if (l != null && aspect > 0) l.onVideoAspect(aspect); }
    /** Only the activity that registered may unregister (a relaunched one registers before the old one stops). */
    void clearUi(Listener l) { if (ui == l) ui = null; }
    double videoAspect() { return aspect; }
    /** A file is loaded (playing or paused): the shelf shows it; otherwise the shelf is a launcher. */
    boolean hasFile() { return fileLoaded; }
    /**
     * Surface attach/detach run on ONE ordered worker, never on the main thread: they are synchronous mpv calls, and a
     * wedged hardware decoder (MediaCodec stuck in dequeueOutputBuffer after a fast scrub, 2026-11-12) blocked them
     * forever -> the whole app froze in surfaceDestroyed.
     */
    private final java.util.concurrent.ExecutorService surfaceWorker =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, "mpv-surface"));

    void onSurfaceReady(Surface s) {
        if (!mpvReady) return;
        attachedSurface = s;
        surfaceAttached = true;
        surfaceWorker.execute(() -> {
            MpvBridge.attachSurface(s);
            main.post(() -> {
                if (attachedSurface != s || !mpvReady) return;
                if (!screenOff) videoOn();       // before releasing a held load: a video-only file needs vid on
                releaseHook(-1, "surface ready");
            });
        });
    }

    /**
     * Change the vo with a clean decoder restart: video off -> vo -> video on (+ exact seek), queued in order. A bare
     * vo change while the decoder was starting/seeking stalled the hardware decoder (HDR test 2026-11-08).
     */
    private void switchVoClean(String vo) {
        if (vo.equals(MpvBridge.vo())) return;
        if (!surfaceAttached || screenOff) { MpvBridge.setVo(vo); return; }   // applied at the next attach
        MpvBridge.setPropertyAsync("vid", "no");
        MpvBridge.switchVo(vo);
        videoOn();
    }

    /** Decoder on (GPU context present). Re-enabling video otherwise waits for the next keyframe (seconds of blank
     *  picture): an exact seek to the current position restarts at the previous keyframe and catches up at once. */
    private void videoOn() {
        MpvBridge.setPropertyAsync("vid", "auto");
        if (fileLoaded) MpvBridge.commandAsync(new String[]{"seek", "0", "relative+exact"});
        Log.i(TAG, "video on");
    }
    void onSurfaceGone(Surface s) {
        if (!mpvReady) return;
        if (s != attachedSurface) { Log.i(TAG, "stale surfaceDestroyed ignored"); return; }
        attachedSurface = null;
        surfaceAttached = false;
        // release the decoder while the surface is still valid -- but wait at most 500 ms: a wedged decoder never
        // answers, and then it isn't drawing into the surface anyway
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        surfaceWorker.execute(() -> {
            MpvBridge.setPropertyString("vid", "no");
            MpvBridge.detachSurface();
            done.countDown();
        });
        boolean ok;
        try { ok = done.await(500, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (InterruptedException e) { ok = false; }
        Log.i(TAG, ok ? "video off" : "video off: mpv did not answer in 500 ms (decoder wedged?) - not waiting");
    }
    void onScreenShown() { Log.i(TAG, "screen shown"); }

    /**
     * 0.24.0 (user, 2026-11-19): whatever was playing, when the LAST entry of the queue has played to its end
     * (keep-open: eof-reached only fires there; never with a loop mode on), carry on with a shuffle of all "computed"
     * songs on the phone = the list ~/.config/float-mpv/computed.m3u (absolute paths, one per line; written from
     * comrade: local files that have a song-cache pack). Shuffled HERE into a fresh list per run, so the first song
     * differs each time and the shuffle starts over by itself when it runs out. No list / empty list, or the marker
     * file ~/.config/float-mpv/no-auto-shuffle: the queue just ends, as before.
     */
    private void autoShuffle() {
        if (!live() || !eof) return;
        java.io.File dir = new java.io.File(FloatMpvConfig.DIR);
        java.io.File src = new java.io.File(dir, "computed.m3u");
        if (new java.io.File(dir, "no-auto-shuffle").exists() || !src.isFile()) { Log.i(TAG, "queue ended (no auto shuffle)"); return; }
        try {
            java.util.ArrayList<String> songs = new java.util.ArrayList<>();
            try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(src))) {
                for (String l; (l = r.readLine()) != null; ) { l = l.trim(); if (!l.isEmpty() && !l.startsWith("#")) songs.add(l); }
            }
            if (songs.isEmpty()) { Log.i(TAG, "queue ended (computed.m3u is empty)"); return; }
            java.util.Collections.shuffle(songs);
            java.io.File out = new java.io.File(getCacheDir(), "auto-shuffle.m3u");
            try (java.io.PrintWriter w = new java.io.PrintWriter(out)) { for (String l : songs) w.println(l); }
            Log.i(TAG, "queue ended -> shuffle of " + songs.size() + " computed songs");
            screenForNextLoad = false;                       // carries on quietly: no screen popping up
            MpvBridge.commandAsync(new String[]{"loadlist", out.getPath(), "replace"});
            MpvBridge.setPropertyAsync("pause", "no");
        } catch (java.io.IOException e) {
            Log.w(TAG, "auto shuffle failed: " + e);
        }
    }

    /** Append to mpv's playlist (browser: rest of folder, long-press). */
    void enqueue(String path) { enqueue(path, null); }
    void enqueue(String path, String opts) {
        if (live()) MpvBridge.commandAsync(opts == null ? new String[]{"loadfile", path, "append"}
                : new String[]{"loadfile", path, "append", "-1", opts});
    }
    boolean isLoaded() { return live() && !(eof || idle); }

    // ---- player-screen controls (main thread) ----
    boolean isPaused() { return paused; }
    String title() { return title; }
    double duration() { return duration; }
    double position() { return live() ? timePos : 0; }
    /** mpv's own volume 0..100 (user 2026-11-14: the shelf shows the player's volume, not the global one). */
    int volume() { return (int) Math.round(volume); }
    String path() { return path; }
    void setVolume(int v) { if (live()) { volume = v; MpvBridge.setPropertyAsync("volume", String.valueOf(v)); } }
    void togglePause() { if (live()) MpvBridge.commandAsync(new String[]{"cycle", "pause"}); }
    void seekRelative(double s) { if (live()) MpvBridge.commandAsync(new String[]{"seek", String.valueOf(s), "relative"}); }
    /** Scrub gesture: fast keyframe seeks while dragging, one exact seek on release. */
    // throttle: at most ONE keyframe seek in flight (next one after playback-restart). Unthrottled, a fast scrub sent
    // ~100 seeks in 2 s (one MediaCodec flush each) and the hardware decoder wedged on the last one (2026-11-12).
    private boolean seekInFlight;
    private long seekSentAt;
    private double pendingScrub = -1;
    void scrubTo(double s, boolean exact) {
        if (!live()) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (!exact && seekInFlight && now - seekSentAt < 1000) { pendingScrub = s; return; }
        pendingScrub = -1;
        seekInFlight = true; seekSentAt = now; timePos = s;
        MpvBridge.commandAsync(new String[]{"seek", String.valueOf(s), exact ? "absolute+exact" : "absolute+keyframes"});
    }
    private void onSeekDone() {
        seekInFlight = false;
        if (pendingScrub >= 0) { double t = pendingScrub; scrubTo(t, false); }
    }

    // ---- transport (shelf) ----
    /** Previous: back to the start if more than 3 s in, else the previous playlist entry. */
    void prev() {
        if (!live()) return;
        if (timePos > 3) MpvBridge.commandAsync(new String[]{"seek", "0", "absolute+exact"});
        else MpvBridge.commandAsync(new String[]{"playlist-prev", "weak"});
    }
    void next() { if (live()) MpvBridge.commandAsync(new String[]{"playlist-next", "weak"}); }
    /** 0 = off, 1 = whole playlist, 2 = this file. */
    void setLoop(int mode) {
        if (!live()) return;
        MpvBridge.setPropertyAsync("loop-playlist", mode == 1 ? "inf" : "no");
        MpvBridge.setPropertyAsync("loop-file", mode == 2 ? "inf" : "no");
    }
    void setShuffle(boolean on) { if (live()) MpvBridge.commandAsync(new String[]{on ? "playlist-shuffle" : "playlist-unshuffle"}); }
    void seekAbsolute(double s) { if (live()) { timePos = s; MpvBridge.commandAsync(new String[]{"seek", String.valueOf(s), "absolute"}); } }
    void onScreenGone() { Log.i(TAG, "screen gone"); }

    /**
     * Teardown on a worker: destroy() joins the event thread, and while that ran on the main thread STOP deadlocked
     * (ANR 2026-11-07). Pending main-thread work (hook timeout, PiP relaunch, title refresh) is dropped first so
     * nothing touches mpv while it dies; a PLAY that arrives meanwhile is queued and run afterwards.
     */
    private void shutdown() {
        vmode = VMode.OVERLAY;                   // next session starts as the overlay
        PlayerActivity.finishIfShown();
        hideVideo();
        if (!mpvReady) { if (!tearingDown) { stopForeground(true); stopSelf(); } return; }
        mpvReady = false;
        tearingDown = true;
        main.removeCallbacksAndMessages(null);
        if (session != null) { session.release(); session = null; }
        com.termux.window.MediaKeys.setLocalListener(null);
        com.termux.window.MediaKeys.local(false, false);
        synchronized (this) { pendingHook = -1; }
        attachedSurface = null; surfaceAttached = false;
        try { unregisterReceiver(screenReceiver); } catch (IllegalArgumentException ignored) {}
        MpvBridge.setEventListener(null);
        new Thread(() -> {
            MpvBridge.detachSurface();
            MpvBridge.destroy();
            Log.i(TAG, "mpv destroyed");
            main.post(() -> {
                tearingDown = false;
                Intent q = queuedPlay; queuedPlay = null;
                if (q != null) { Log.i(TAG, "running queued PLAY"); onStartCommand(q, 0, 0); }
                else { stopForeground(true); stopSelf(); }
            });
        }, "mpv-shutdown").start();
    }

    /**
     * Destroyed without our STOP (system kill path, `am stopservice`): mpv and the receiver must not outlive the
     * service. Same teardown as shutdown(), but waited for here (bounded: 2 s) since nothing runs after us.
     */
    @Override public void onDestroy() {
        if (mpvReady) {
            Log.i(TAG, "destroyed while playing -> teardown");
            PlayerActivity.finishIfShown();
            hideVideo();
            mpvReady = false; tearingDown = true; queuedPlay = null;
            main.removeCallbacksAndMessages(null);
            if (session != null) { session.release(); session = null; }
            com.termux.window.MediaKeys.setLocalListener(null);
            com.termux.window.MediaKeys.local(false, false);
            try { unregisterReceiver(screenReceiver); } catch (IllegalArgumentException ignored) {}
            MpvBridge.setEventListener(null);
            Thread t = new Thread(() -> { MpvBridge.detachSurface(); MpvBridge.destroy(); Log.i(TAG, "mpv destroyed"); }, "mpv-destroy");
            t.start();
            try { t.join(2000); } catch (InterruptedException ignored) {}
        }
        if (instance == this) instance = null;
        super.onDestroy();
    }

    /** Visible "can't play" notice (missing / incompatible Termux mpv); tap-free, dismissable. */
    private void errorNotice(String why) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel("errors", "Player errors", NotificationManager.IMPORTANCE_DEFAULT));
            b = new Notification.Builder(this, "errors");
        } else b = new Notification.Builder(this);
        nm.notify(ERR_ID, b.setSmallIcon(R.drawable.ic_foreground).setContentTitle("Termux mpv missing or incompatible")
                .setContentText("Run: pkg install mpv  (" + why + ")")
                .setStyle(new Notification.BigTextStyle().bigText("Run in Termux: pkg install mpv\n" + why)).build());
    }

    /**
     * on_preloaded (event thread): with vid=no a file WITHOUT audio would end at once ("No video or audio streams
     * selected"). If it has video but no audio and no surface yet, hold loading until the surface exists (or 3 s).
     */
    @Override public void onHook(String name, long id) {
        boolean held = false;
        try {                                    // every path continues the hook exactly once (else mpv blocks forever)
            if (!"on_preloaded".equals(name)) return;
            readVideoTrack();
            // video: screen (as before); music: the controls screen, but only for a file the user opened
            // (a playlist moving on must not pop the screen up again) and not into a locked/off screen
            boolean userOpened = screenForNextLoad; screenForNextLoad = false;
            if (aspect > 0) main.post(() -> { if (mpvReady) presentNewVideo(); });
            else if (userOpened) main.post(() -> { if (mpvReady && !screenOff) showScreen(); });
            boolean hasAudio = false;
            int n = (int) num(MpvBridge.getPropertyString("track-list/count"));
            for (int t = 0; t < n; t++) if ("audio".equals(MpvBridge.getPropertyString("track-list/" + t + "/type"))) hasAudio = true;
            synchronized (this) {
                if (aspect > 0 && !hasAudio && !surfaceAttached && mpvReady) {
                    pendingHook = id; held = true;
                    Log.i(TAG, "video-only file: waiting for the surface");
                    main.postDelayed(() -> releaseHook(id, "timeout"), 3000);
                    return;
                }
            }
            // event thread, and it must be applied before the hook continues: synchronous on purpose
            if (aspect > 0 && !hasAudio && surfaceAttached && !screenOff) MpvBridge.setPropertyString("vid", "auto");
        } finally {
            if (!held) MpvBridge.hookContinue(id);
        }
    }

    /** Continue a held load (expectId -1 = whichever is held). Never turns video on by itself: without a surface
     *  (timeout, e.g. phone locked) a video-only file then just ends instead of software-decoding into nothing. */
    private synchronized void releaseHook(long expectId, String why) {
        if (!mpvReady || pendingHook < 0 || (expectId >= 0 && pendingHook != expectId)) return;
        long id = pendingHook; pendingHook = -1;
        MpvBridge.hookContinue(id);
        Log.i(TAG, "load continued (" + why + ")");
    }

    // ---- mpv events (native event thread) ----
    @Override public void onEvent(int id) {
        if (id == MpvBridge.EVENT_FILE_LOADED) { fileLoaded = true; Log.i(TAG, "file-loaded"); readVideoTrack(); startPolling(); }
        else if (id == MpvBridge.EVENT_START_FILE) {
            fileLoaded = false; demuxW = demuxH = paramsAspect = 0; publishAspect();
            if (!baseVo.equals(MpvBridge.vo())) main.post(() -> { if (live()) switchVoClean(baseVo); });
        }
        else if (id == MpvBridge.EVENT_END_FILE) Log.i(TAG, "end-file");
        else if (id == MpvBridge.EVENT_PLAYBACK_RESTART) main.post(() -> { onSeekDone(); if (live() && session != null) session.position(posMs()); });
        else if (id == MpvBridge.EVENT_SHUTDOWN && mpvReady) {   // mpv quit by itself (e.g. "quit" over IPC)
            Log.i(TAG, "mpv quit -> stopping service");
            main.post(this::shutdown);
        }
    }

    @Override public void onProperty(String name, String value) {
        if ("video-params/aspect".equals(name)) { paramsAspect = num(value); publishAspect(); if (paramsAspect > 0) hwdecCheck(); }
        else if ("pause".equals(name)) { paused = "yes".equals(value); main.post(this::refresh); }
        else if ("media-title".equals(name) && value != null) { title = value; main.post(this::refresh); }
        else if ("duration".equals(name)) { duration = num(value); main.post(this::refresh); }
        else if ("metadata/by-key/artist".equals(name)) { artist = value; main.post(this::refresh); }
        else if ("eof-reached".equals(name)) { eof = "yes".equals(value); main.post(this::refresh); if (eof) main.post(this::autoShuffle); }
        else if ("volume".equals(name)) volume = num(value);
        else if ("path".equals(name)) path = value;
        else if ("idle-active".equals(name)) { idle = "yes".equals(value); main.post(this::refresh); }
        else if ("video-params/gamma".equals(name) && hdrAuto && ("pq".equals(value) || "hlg".equals(value)))
            main.post(() -> { if (live()) { Log.i(TAG, "HDR (" + value + ") -> mediacodec_embed"); switchVoClean("mediacodec_embed"); } });
    }

    /**
     * Event thread, once the video decoder produced frames: mediacodec_embed can only show HARDWARE-decoded frames;
     * a file the hardware can't decode (10-bit H.264, VVC ...) is decoded in software -> switch this file to gpu.
     */
    private void hwdecCheck() {
        if (!"mediacodec_embed".equals(MpvBridge.vo())) return;
        String hw = MpvBridge.getPropertyString("hwdec-current");
        if (hw == null || hw.isEmpty() || "no".equals(hw)) {
            Log.i(TAG, "software decoding (hwdec-current=" + hw + ") -> gpu for this file");
            main.post(() -> { if (live()) switchVoClean("gpu"); });
        }
    }

    // position: READ once a second (shelf, notification) instead of mpv reporting it every frame (2026-11-12)
    private final java.util.concurrent.ScheduledExecutorService poller =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "mpv-poll"));
    private java.util.concurrent.ScheduledFuture<?> pollTask;
    private void startPolling() {
        if (pollTask != null) return;
        pollTask = poller.scheduleWithFixedDelay(() -> {
            if (live() && fileLoaded) timePos = num(MpvBridge.getPropertyString("time-pos"));
        }, 0, 1, java.util.concurrent.TimeUnit.SECONDS);
    }

    /** First real video track's container size (vid=no means no current video track). Event thread. */
    private void readVideoTrack() {
        int n = (int) num(MpvBridge.getPropertyString("track-list/count"));
        for (int t = 0; t < n; t++) {
            if (!"video".equals(MpvBridge.getPropertyString("track-list/" + t + "/type"))) continue;
            if ("yes".equals(MpvBridge.getPropertyString("track-list/" + t + "/albumart"))) continue;  // cover art != video
            double w = num(MpvBridge.getPropertyString("track-list/" + t + "/demux-w"));
            double h = num(MpvBridge.getPropertyString("track-list/" + t + "/demux-h"));
            double par = num(MpvBridge.getPropertyString("track-list/" + t + "/demux-par"));
            demuxW = par > 0 ? w * par : w; demuxH = h;
            break;
        }
        publishAspect();
    }

    /** Decoded aspect (has pixel aspect) wins; container size until then; 0 = no video. */
    private void publishAspect() {
        double a = paramsAspect > 0 ? paramsAspect : (demuxW > 0 && demuxH > 0 ? demuxW / demuxH : 0);
        if (a == aspect) return;
        aspect = a;
        Log.i(TAG, "aspect " + a);
        main.post(() -> { if (ui != null) ui.onVideoAspect(a); });
    }

    private boolean live() { return mpvReady && !tearingDown; }

    private long posMs() { return (long) (timePos * 1000); }

    /** Main thread: push mpv state into the session; rebuild the notification only when something changed. */
    private void refresh() {
        if (!live() || session == null) return;
        boolean ended = eof || idle;
        com.termux.window.MediaKeys.local(!ended, !ended && !paused);
        if (session.update(title, artist, (long) (duration * 1000), paused, ended, posMs(), false))
            getSystemService(NotificationManager.class).notify(NOTIF_ID, notification());
    }

    private static double num(String v) {
        try { return v == null ? 0 : Double.parseDouble(v); } catch (NumberFormatException e) { return 0; }
    }

    // ---- notification ----
    private void goForeground() {
        // Android 14+ enforces a type even for targetSdk 28 (crash seen 2026-11-07 on Android 16).
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(NOTIF_ID, notification(), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        else
            startForeground(NOTIF_ID, notification());
    }

    private Notification notification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Player", NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        PendingIntent show = PendingIntent.getService(this, 0, new Intent(this, PlayerService.class).setAction(ACTION_SHOW),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent toggle = PendingIntent.getService(this, 1, new Intent(this, PlayerService.class).setAction(ACTION_TOGGLE_PAUSE),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 2, new Intent(this, PlayerService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        b.addAction(new Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this,
                paused ? android.R.drawable.ic_media_play : android.R.drawable.ic_media_pause), paused ? "Play" : "Pause", toggle).build());
        b.addAction(new Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this,
                android.R.drawable.ic_menu_close_clear_cancel), "Stop", stop).build());
        Notification.MediaStyle style = new Notification.MediaStyle().setShowActionsInCompactView(0, 1);
        if (session != null) style.setMediaSession(session.token());
        return b.setSmallIcon(R.drawable.ic_foreground).setContentTitle(title).setContentText(artist)
                .setOngoing(true).setContentIntent(show).setStyle(style).setVisibility(Notification.VISIBILITY_PUBLIC).build();
    }

    /**
     * Web video quality (user 2026-11-14): yt-dlp picks ONE stream at load (no adaptive switching). Wi-Fi = the best
     * there is (4K downscaled looks crisper: more bitrate, full chroma); metered (mobile data) = 1080p by the SHORT
     * side (so portrait shorts get 1080x1920 too). Decided per link from the network at that moment.
     */
    private void webQuality() {
        boolean metered = true;
        try { metered = getSystemService(android.net.ConnectivityManager.class).isActiveNetworkMetered(); }
        catch (RuntimeException e) { Log.w(TAG, "metered? " + e); }
        if (metered) MpvBridge.commandAsync(new String[]{"change-list", "ytdl-raw-options", "append", "format-sort=res:1080"});
        else MpvBridge.commandAsync(new String[]{"change-list", "ytdl-raw-options", "remove", "format-sort"});
        Log.i(TAG, "web video: " + (metered ? "metered -> <= 1080p" : "unmetered -> best"));
    }

    private static void opt(String k, String v) {
        int r = MpvBridge.setOptionString(k, v);
        if (r < 0) Log.e(TAG, "option " + k + "=" + v + ": " + MpvBridge.errorString(r));
    }

    private static String orDefault(String s, String d) { return s == null || s.isEmpty() ? d : s; }
}
