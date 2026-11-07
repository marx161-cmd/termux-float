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
            ACTION_SHOW = A + "SHOW", ACTION_HIDE = A + "HIDE";
    public static final String IPC_PATH = "/data/data/com.termux/files/usr/tmp/float-mpv.sock";
    public static final String LOG_PATH = "/data/data/com.termux/files/usr/tmp/float-mpv.log";
    // defaults from scope.md 2026-11-07 (Task 1 probe): zero-copy into GL; HDR auto-switch pending user OK
    static final String DEFAULT_VO = "gpu", DEFAULT_HWDEC = "mediacodec";
    private static final String CHANNEL = "player";
    private static final int NOTIF_ID = 1;

    /** UI callbacks (main thread). */
    interface Listener { void onVideoAspect(double aspect); }

    private static PlayerService instance;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean mpvReady;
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
                if (surfaceAttached) { MpvBridge.setPropertyString("vid", "no"); Log.i(TAG, "screen off -> audio"); }
            } else if (Intent.ACTION_SCREEN_ON.equals(i.getAction())) {
                screenOff = false;
                if (surfaceAttached) { videoOn(); Log.i(TAG, "screen on -> video"); }
            }
        }
    };
    private String title = "Float player";
    private Listener ui;

    static PlayerService get() { return instance; }

    @Override public void onCreate() { super.onCreate(); instance = this; }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        Log.i(TAG, "start #" + startId + " action=" + action);
        if (ACTION_STOP.equals(action)) { shutdown(); return START_NOT_STICKY; }
        if (ACTION_PLAY.equals(action) || ACTION_PROBE.equals(action)) {
            goForeground();
            if (ensureMpv(intent)) {
                String uri = intent.getStringExtra("uri");
                if (uri == null && intent.getData() != null) uri = intent.getData().toString();
                if (uri != null) play(uri);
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
        if (!MpvBridge.load(lib)) { Log.e(TAG, "libmpv not loadable: " + MpvBridge.lastError()); return false; }
        if (!MpvBridge.create()) { Log.e(TAG, "mpv_create failed"); return false; }
        MpvBridge.setVo(orDefault(i.getStringExtra("vo"), DEFAULT_VO));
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
        int r = MpvBridge.initialize();
        if (r < 0) { Log.e(TAG, "mpv_initialize: " + MpvBridge.errorString(r)); return false; }
        MpvBridge.setEventListener(this);
        MpvBridge.hookAdd("on_preloaded");   // tracks known, streams not yet selected
        android.content.IntentFilter f = new android.content.IntentFilter(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        registerReceiver(screenReceiver, f);
        MpvBridge.observe("video-params/aspect", MpvBridge.FORMAT_DOUBLE);
        // Video decoding only runs while a surface is attached (vid=auto); otherwise vid=no. So the decoder always
        // starts with the GPU context present (hwdec works) and audio-only never decodes video.
        opt("vid", "no");
        MpvBridge.observe("media-title", MpvBridge.FORMAT_STRING);
        mpvReady = true;
        return true;
    }

    private void play(String uri) {
        Log.i(TAG, "loadfile " + uri);
        MpvBridge.command(new String[]{"loadfile", uri, "replace"});
        MpvBridge.setPropertyString("pause", "no");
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
        surfaceAttached = true;
        releaseHook("surface ready");
        if (!screenOff) videoOn();
    }

    /** Decoder on (GPU context present). Re-enabling video otherwise waits for the next keyframe (seconds of blank
     *  picture): an exact seek to the current position restarts at the previous keyframe and catches up at once. */
    private void videoOn() {
        MpvBridge.setPropertyString("vid", "auto");
        if (fileLoaded) MpvBridge.command(new String[]{"seek", "0", "relative+exact"});
        Log.i(TAG, "video on");
    }
    void onSurfaceGone() {
        if (!mpvReady) return;
        surfaceAttached = false;
        MpvBridge.setPropertyString("vid", "no");     // release the decoder while the surface is still valid
        MpvBridge.detachSurface();
        Log.i(TAG, "video off");
    }
    void onScreenShown() { Log.i(TAG, "screen shown"); }
    void onScreenGone() { Log.i(TAG, "screen gone"); }

    /**
     * mpv teardown must NOT run on the main thread (hwdec/vo release needs the main looper -> deadlock/ANR,
     * seen 2026-11-07). Tear down on a worker, then stop.
     */
    private void shutdown() {
        PlayerActivity.finishIfShown();
        if (!mpvReady) { stopForeground(true); stopSelf(); return; }
        mpvReady = false;
        try { unregisterReceiver(screenReceiver); } catch (IllegalArgumentException ignored) {}
        MpvBridge.setEventListener(null);
        new Thread(() -> {
            MpvBridge.detachSurface();
            MpvBridge.destroy();
            Log.i(TAG, "mpv destroyed");
            main.post(() -> { stopForeground(true); stopSelf(); });
        }, "mpv-shutdown").start();
    }

    @Override public void onDestroy() { if (instance == this) instance = null; super.onDestroy(); }

    /**
     * on_preloaded (event thread): with vid=no a file WITHOUT audio would end at once ("No video or audio streams
     * selected"). If it has video but no audio and no surface yet, hold loading until the surface exists (or 3 s).
     */
    @Override public void onHook(String name, long id) {
        if (!"on_preloaded".equals(name)) { MpvBridge.hookContinue(id); return; }
        readVideoTrack();
        if (aspect > 0) main.post(this::showScreen);
        boolean hasAudio = false;
        int n = (int) num(MpvBridge.getPropertyString("track-list/count"));
        for (int t = 0; t < n; t++) if ("audio".equals(MpvBridge.getPropertyString("track-list/" + t + "/type"))) hasAudio = true;
        synchronized (this) {
            if (aspect > 0 && !hasAudio && !surfaceAttached) {
                pendingHook = id;
                Log.i(TAG, "video-only file: waiting for the surface");
                main.postDelayed(() -> releaseHook("timeout"), 3000);
                return;
            }
        }
        if (aspect > 0 && !hasAudio) MpvBridge.setPropertyString("vid", "auto");
        MpvBridge.hookContinue(id);
    }

    private synchronized void releaseHook(String why) {
        if (pendingHook < 0) return;
        long id = pendingHook; pendingHook = -1;
        MpvBridge.setPropertyString("vid", "auto");
        MpvBridge.hookContinue(id);
        Log.i(TAG, "load continued (" + why + ")");
    }

    // ---- mpv events (native event thread) ----
    @Override public void onEvent(int id) {
        if (id == MpvBridge.EVENT_FILE_LOADED) { fileLoaded = true; Log.i(TAG, "file-loaded"); readVideoTrack(); }
        else if (id == MpvBridge.EVENT_START_FILE) { fileLoaded = false; demuxW = demuxH = paramsAspect = 0; publishAspect(); }
        else if (id == MpvBridge.EVENT_END_FILE) Log.i(TAG, "end-file");
    }

    @Override public void onProperty(String name, String value) {
        if ("video-params/aspect".equals(name)) { paramsAspect = num(value); publishAspect(); }
        else if ("media-title".equals(name) && value != null) {
            title = value;
            main.post(() -> { if (mpvReady) getSystemService(NotificationManager.class).notify(NOTIF_ID, notification()); });
        }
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
        return b.setSmallIcon(R.drawable.ic_foreground).setContentTitle(title).setOngoing(true).setContentIntent(show).build();
    }

    private static void opt(String k, String v) {
        int r = MpvBridge.setOptionString(k, v);
        if (r < 0) Log.e(TAG, "option " + k + "=" + v + ": " + MpvBridge.errorString(r));
    }

    private static String orDefault(String s, String d) { return s == null || s.isEmpty() ? d : s; }
}
