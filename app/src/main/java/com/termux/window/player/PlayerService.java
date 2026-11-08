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
    static final String DEFAULT_VO = "gpu", DEFAULT_HWDEC = "mediacodec";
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
                    play(uri);
                    java.util.ArrayList<String> q = intent.getStringArrayListExtra("queue");   // browser: rest of folder
                    if (q != null) for (String p : q) enqueue(p);
                }
                else showScreen();
                // with a file: the screen is shown from the on_preloaded hook, and only if it has video
                // (audio-only = no screen until there are controls to show; an empty see-through screen blocks touches)
            }
        } else if (ACTION_SHOW.equals(action) && mpvReady) {
            showScreen();
        } else if (ACTION_HIDE.equals(action)) {
            PlayerActivity.finishIfShown();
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
        MpvBridge.observe("time-pos", MpvBridge.FORMAT_DOUBLE);
        MpvBridge.observe("idle-active", MpvBridge.FORMAT_FLAG);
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

    private void play(String uri) {
        Log.i(TAG, "loadfile " + uri);
        screenForNextLoad = true;
        MpvBridge.commandAsync(new String[]{"loadfile", uri, "replace"});
        MpvBridge.setPropertyAsync("pause", "no");
    }

    private void showScreen() {
        startActivity(new Intent(this, PlayerActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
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
    double videoAspect() { return aspect; }
    void onSurfaceReady(Surface s) {
        if (!mpvReady) return;
        MpvBridge.attachSurface(s);
        attachedSurface = s;
        surfaceAttached = true;
        if (!screenOff) videoOn();               // before releasing a held load: a video-only file needs vid on
        releaseHook(-1, "surface ready");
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
        MpvBridge.setPropertyString("vid", "no");     // release the decoder while the surface is still valid
        MpvBridge.detachSurface();
        Log.i(TAG, "video off");
    }
    void onScreenShown() { Log.i(TAG, "screen shown"); }

    /** Append to mpv's playlist (browser: rest of folder, long-press). */
    void enqueue(String path) { if (live()) MpvBridge.commandAsync(new String[]{"loadfile", path, "append"}); }
    boolean isLoaded() { return live() && !(eof || idle); }

    // ---- player-screen controls (main thread) ----
    boolean isPaused() { return paused; }
    String title() { return title; }
    double duration() { return duration; }
    double position() { return live() ? timePos : 0; }
    void togglePause() { if (live()) MpvBridge.commandAsync(new String[]{"cycle", "pause"}); }
    void seekRelative(double s) { if (live()) MpvBridge.commandAsync(new String[]{"seek", String.valueOf(s), "relative"}); }
    /** Scrub gesture: fast keyframe seeks while dragging, one exact seek on release. */
    void scrubTo(double s, boolean exact) {
        if (live()) MpvBridge.commandAsync(new String[]{"seek", String.valueOf(s), exact ? "absolute+exact" : "absolute+keyframes"});
    }
    void seekAbsolute(double s) { if (live()) MpvBridge.commandAsync(new String[]{"seek", String.valueOf(s), "absolute"}); }
    void onScreenGone() { Log.i(TAG, "screen gone"); }

    /**
     * Teardown on a worker: destroy() joins the event thread, and while that ran on the main thread STOP deadlocked
     * (ANR 2026-11-07). Pending main-thread work (hook timeout, PiP relaunch, title refresh) is dropped first so
     * nothing touches mpv while it dies; a PLAY that arrives meanwhile is queued and run afterwards.
     */
    private void shutdown() {
        PlayerActivity.finishIfShown();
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
            if (aspect > 0) main.post(() -> { if (mpvReady) showScreen(); });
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
        if (id == MpvBridge.EVENT_FILE_LOADED) { fileLoaded = true; Log.i(TAG, "file-loaded"); readVideoTrack(); }
        else if (id == MpvBridge.EVENT_START_FILE) {
            fileLoaded = false; demuxW = demuxH = paramsAspect = 0; publishAspect();
            if (!baseVo.equals(MpvBridge.vo())) main.post(() -> { if (live()) switchVoClean(baseVo); });
        }
        else if (id == MpvBridge.EVENT_END_FILE) Log.i(TAG, "end-file");
        else if (id == MpvBridge.EVENT_PLAYBACK_RESTART) main.post(() -> { if (live() && session != null) session.position(posMs()); });
        else if (id == MpvBridge.EVENT_SHUTDOWN && mpvReady) {   // mpv quit by itself (e.g. "quit" over IPC)
            Log.i(TAG, "mpv quit -> stopping service");
            main.post(this::shutdown);
        }
    }

    @Override public void onProperty(String name, String value) {
        if ("time-pos".equals(name)) { timePos = num(value); return; }      // every frame: cache only
        if ("video-params/aspect".equals(name)) { paramsAspect = num(value); publishAspect(); }
        else if ("pause".equals(name)) { paused = "yes".equals(value); main.post(this::refresh); }
        else if ("media-title".equals(name) && value != null) { title = value; main.post(this::refresh); }
        else if ("duration".equals(name)) { duration = num(value); main.post(this::refresh); }
        else if ("metadata/by-key/artist".equals(name)) { artist = value; main.post(this::refresh); }
        else if ("eof-reached".equals(name)) { eof = "yes".equals(value); main.post(this::refresh); }
        else if ("idle-active".equals(name)) { idle = "yes".equals(value); main.post(this::refresh); }
        else if ("video-params/gamma".equals(name) && hdrAuto && ("pq".equals(value) || "hlg".equals(value)))
            main.post(() -> { if (live()) { Log.i(TAG, "HDR (" + value + ") -> mediacodec_embed"); switchVoClean("mediacodec_embed"); } });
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

    private static void opt(String k, String v) {
        int r = MpvBridge.setOptionString(k, v);
        if (r < 0) Log.e(TAG, "option " + k + "=" + v + ": " + MpvBridge.errorString(r));
    }

    private static String orDefault(String s, String d) { return s == null || s.isEmpty() ? d : s; }
}
