package com.termux.window.player;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;
import android.view.Surface;

import com.termux.window.R;
import com.termux.window.mpv.MpvBridge;

/** Owns the single mpv instance. Activities only lend their Surface. */
public class PlayerService extends Service implements MpvBridge.EventListener {
    static final String TAG = MpvBridge.TAG;
    public static final String ACTION_PROBE = "com.termux.window.action.PROBE";
    public static final String ACTION_STOP = "com.termux.window.action.STOP";
    public static final String IPC_PATH = "/data/data/com.termux/files/usr/tmp/float-mpv.sock";
    public static final String LOG_PATH = "/data/data/com.termux/files/usr/tmp/float-mpv.log";
    private static final String CHANNEL = "player";
    private static final int NOTIF_ID = 1;

    private static PlayerService instance;
    private boolean mpvReady;
    private String pendingUri;

    static PlayerService get() { return instance; }

    @Override public void onCreate() { super.onCreate(); instance = this; }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        Log.i(TAG, "start #" + startId + " action=" + action);
        if (ACTION_STOP.equals(action)) { shutdown(); return START_NOT_STICKY; }
        if (ACTION_PROBE.equals(action)) probe(intent);
        if (!mpvReady) {                 // nothing to play (unknown action, or load failed): never linger
            stopForeground(true);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void probe(Intent i) {
        goForeground("Float player");
        String lib = i.getStringExtra("libpath");
        if (lib == null) lib = MpvBridge.DEFAULT_LIB;
        if (!MpvBridge.load(lib)) {
            Log.e(TAG, "libmpv not loadable: " + MpvBridge.lastError());
            shutdown();
            return;
        }
        if (!mpvReady) {
            if (!MpvBridge.create()) { Log.e(TAG, "mpv_create failed"); shutdown(); return; }
            String vo = orDefault(i.getStringExtra("vo"), "gpu");
            MpvBridge.setVo(vo);
            opt("vo", "null");                 // real vo is set when a surface attaches
            opt("hwdec", orDefault(i.getStringExtra("hwdec"), "mediacodec-copy"));
            opt("gpu-context", "android");
            opt("opengl-es", "yes");
            opt("input-ipc-server", IPC_PATH);
            opt("log-file", LOG_PATH);
            opt("msg-level", "all=v");
            opt("idle", "yes");
            opt("keep-open", "yes");
            opt("ao", "aaudio,opensles");
            int r = MpvBridge.initialize();
            if (r < 0) { Log.e(TAG, "mpv_initialize: " + MpvBridge.errorString(r)); shutdown(); return; }
            MpvBridge.setEventListener(this);
            mpvReady = true;
        }
        pendingUri = i.getStringExtra("uri");
        Intent a = new Intent(this, PlayerActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(a);
    }

    void onSurfaceReady(Surface s) {
        if (!mpvReady) return;
        MpvBridge.attachSurface(s);
        if (pendingUri != null) {
            Log.i(TAG, "loadfile " + pendingUri);
            MpvBridge.command(new String[]{"loadfile", pendingUri, "replace"});
            pendingUri = null;
        }
    }

    void onSurfaceGone() { if (mpvReady) MpvBridge.detachSurface(); }

    /**
     * mpv_terminate_destroy() must NOT run on the main thread: mpv's hwdec/vo teardown (MediaCodec/AImageReader
     * release) needs the main looper -> deadlock -> ANR (seen 2026-11-07). Tear down on a worker, then stop.
     */
    private void shutdown() {
        PlayerActivity.finishIfShown();
        if (!mpvReady) { stopForeground(true); stopSelf(); return; }
        mpvReady = false;
        MpvBridge.setEventListener(null);
        android.os.Handler main = new android.os.Handler(getMainLooper());
        new Thread(() -> {
            MpvBridge.detachSurface();
            MpvBridge.destroy();
            Log.i(TAG, "mpv destroyed");
            main.post(() -> { stopForeground(true); stopSelf(); });
        }, "mpv-shutdown").start();
    }

    @Override public void onDestroy() { if (instance == this) instance = null; super.onDestroy(); }

    @Override public void onEvent(int id) {
        if (id == MpvBridge.EVENT_FILE_LOADED) Log.i(TAG, "file-loaded");
        else if (id == MpvBridge.EVENT_END_FILE) Log.i(TAG, "end-file");
    }

    @Override public void onProperty(String name, String value) {}

    private void goForeground(String title) {
        // Android 14+ enforces a type even for targetSdk 28 (crash seen 2026-11-07 on Android 16).
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(NOTIF_ID, notification(title), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        else
            startForeground(NOTIF_ID, notification(title));
    }

    private static void opt(String k, String v) {
        int r = MpvBridge.setOptionString(k, v);
        if (r < 0) Log.e(TAG, "option " + k + "=" + v + ": " + MpvBridge.errorString(r));
    }

    private static String orDefault(String s, String d) { return s == null || s.isEmpty() ? d : s; }

    private Notification notification(String title) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Player", NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        return b.setSmallIcon(R.drawable.ic_foreground).setContentTitle(title).setOngoing(true).build();
    }
}
