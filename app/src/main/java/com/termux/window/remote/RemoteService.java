package com.termux.window.remote;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import com.termux.window.R;

import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * Comrade remote (scope decision 6): shows and controls comrade's MPRIS playback through cybersyn-relay's MQTT
 * topics. Control only, no handoff. Own connection, own MediaSession "comrade" + notification, independent of the
 * local player (stopping one never touches the other). Started at boot; foreground only while comrade has a player.
 * The network runs on its own thread; session/notification on the main thread.
 */
public class RemoteService extends Service {
    static final String TAG = "FloatPlayer";
    private static final String A = "com.termux.window.action.";
    public static final String ACTION_REMOTE_ON = A + "REMOTE_ON", ACTION_REMOTE_CMD = A + "REMOTE_CMD",
            ACTION_REMOTE_ENSURE = A + "REMOTE_ENSURE";      // start if not running; never reconfigures
    static final String DEFAULT_BROKER = "100.108.8.60", DEFAULT_PREFIX = "cybersyn";
    static final int DEFAULT_PORT = 1883;
    private static final String CHANNEL = "remote";
    private static final int NOTIF_ID = 10;
    private static final long STALE_MS = 30_000;
    private static final String C_THUMB_UP = "thumb_up", C_THUMB_DOWN = "thumb_down";
    static final String SSH = "/data/data/com.termux/files/usr/bin/ssh", COMRADE = "comrade@100.108.8.60";

    private final Handler main = new Handler(Looper.getMainLooper());
    private HandlerThread netThread;
    private Handler net;
    private MqttClient client;
    private String broker = DEFAULT_BROKER, prefix = DEFAULT_PREFIX;
    private int port = DEFAULT_PORT;
    private int generation;                    // bumps on every reconfigure: stale callbacks drop out
    private long backoff = 5000;
    private int attempts;                      // connect attempts since the last reconfigure (status file)
    private String conn = "off", card = "none";
    static final String STATUS = "/data/data/com.termux/files/usr/tmp/float-remote.status";

    // main thread
    private MediaSession session;
    private RelayStatus.Snapshot shown;
    private Bitmap art;
    private String artFor, artFailed;
    private long artFailedAt;
    private boolean artBusy;
    private volatile Process proc;
    private final Runnable killArt = () -> { Process p = proc; if (p != null) { Log.w(TAG, "remote: art fetch timed out"); p.destroyForcibly(); } };
    private boolean foreground;
    private final Runnable staleCheck = () -> { Log.i(TAG, "remote: no status for 30 s -> card gone"); show(null); };

    private static RemoteService instance;
    // the latest comrade status for the controls shelf (main thread): every status, position included
    private static RelayStatus.Snapshot latest;
    private static long latestAt;

    /** What comrade plays right now (null = no card), as the comrade card shows it. Main thread. */
    public static RelayStatus.Snapshot comradeNow() { return instance == null ? null : latest; }
    /** elapsedRealtime when {@link #comradeNow()} arrived (position extrapolation). */
    public static long comradeNowAt() { return latestAt; }
    /** comrade's album art for what comradeNow() shows (null = none / not fetched yet). Main thread. */
    public static Bitmap comradeArt() {
        RemoteService r = instance; RelayStatus.Snapshot s = latest;
        if (r == null || s == null || s.artHash == null || !s.artHash.equals(r.artFor)) return null;
        return r.art;
    }
    /** One relay action from the shelf ("mpris.next", "mpris.volume:mpv 40", ...). Any thread. */
    public static void comradeSend(String cmd) { RemoteService r = instance; if (r != null) r.send(cmd); }

    // DESK VOLUME (2026-11-15, user: the AMD tab's slider = the Oppo sender's capture level, pavucontrol's Recording
    // slider; works whether or not comrade's mpv plays). comrade's music-queue-bridge owns it:
    // <prefix>/comrade/music/desk_volume (retained {"v","ok"}) and the cmd {"op":"desk_volume","v":N}.
    private static volatile int deskVol = -1;
    /** The Oppo sender's capture level 0..100 on comrade, -1 = unknown / the sender is not running. Any thread. */
    public static int deskVolume() { return instance == null ? -1 : deskVol; }
    /** Set the Oppo sender's capture level on comrade (0..100). Any thread. */
    public static void deskVolumeSet(int v) {
        RemoteService r = instance;
        if (r != null) r.publish("/comrade/music/cmd", "{\"op\":\"desk_volume\",\"v\":" + Math.max(0, Math.min(100, v)) + "}");
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        netThread = new HandlerThread("comrade-mqtt");
        netThread.start();
        net = new Handler(netThread.getLooper());
        instance = this;
        // the player's pull-out controls tab lives as long as this always-running service (user 2026-11-12:
        // there before the player opens, stays after the music is closed)
        com.termux.window.player.Shelf.up(this);
        com.termux.window.MediaKeys.setComradeListener(o -> {
            if (session == null) return;
            session.setActive(o == com.termux.window.MediaKeys.Owner.COMRADE);
        });
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_REMOTE_ENSURE.equals(action) && generation > 0) return START_STICKY;
        if (ACTION_REMOTE_CMD.equals(action)) {
            String cmd = intent.getStringExtra("cmd");
            if (cmd != null) send(cmd);
        } else {                                       // REMOTE_ON, boot, sticky restart
            String b = intent == null ? null : intent.getStringExtra("broker");
            String p = intent == null ? null : intent.getStringExtra("prefix");
            String po = intent == null ? null : intent.getStringExtra("port");
            String nb = b != null ? b : DEFAULT_BROKER, np = p != null ? p : DEFAULT_PREFIX;
            int npo = po != null ? Integer.parseInt(po) : DEFAULT_PORT;
            if (client == null || !nb.equals(broker) || !np.equals(prefix) || npo != port) {
                broker = nb; prefix = np; port = npo;
                show(null);
                int gen = ++generation;
                net.removeCallbacksAndMessages(null);
                net.post(() -> { disconnect(); backoff = 5000; attempts = 0; connect(gen); });
            }
        }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        if (instance == this) instance = null;
        com.termux.window.player.Shelf.down();
        com.termux.window.MediaKeys.setComradeListener(null);
        generation++;
        main.removeCallbacksAndMessages(null);
        show(null);
        net.removeCallbacksAndMessages(null);
        net.post(() -> { disconnect(); conn = "off"; card = "none"; writeStatus(); netThread.quitSafely(); });
        super.onDestroy();
    }

    // ---- network thread ----
    private void connect(int gen) {
        if (gen != generation) return;
        Log.i(TAG, "remote: connecting tcp://" + broker + ":" + port);
        attempts++; conn = "connecting"; writeStatus();
        try {
            MqttClient c = new MqttClient("tcp://" + broker + ":" + port, "float-" + SystemClock.elapsedRealtime(), new MemoryPersistence());
            MqttConnectOptions o = new MqttConnectOptions();
            o.setCleanSession(true);
            o.setAutomaticReconnect(false);           // own back-off below
            o.setConnectionTimeout(5);
            o.setKeepAliveInterval(30);
            c.setCallback(new MqttCallback() {
                @Override public void connectionLost(Throwable t) {
                    Log.w(TAG, "remote: connection lost: " + t);
                    net.post(() -> retry(gen));
                }
                @Override public void messageArrived(String topic, MqttMessage m) {
                    if (topic.endsWith("/comrade/music/desk_volume")) {
                        try {
                            org.json.JSONObject j = new org.json.JSONObject(new String(m.getPayload()));
                            deskVol = j.optBoolean("ok", false) ? j.optInt("v", -1) : -1;
                        } catch (Exception e) { deskVol = -1; }
                        return;
                    }
                    RelayStatus.Snapshot s = RelayStatus.parse(new String(m.getPayload()));
                    boolean retained = m.isRetained();
                    // the relay publishes retained and goes silent when comrade has no player: a retained message
                    // can be hours old -> it may update an existing card but never create one (ghost card)
                    main.post(() -> { if (gen == generation && !(retained && session == null && s != null)) show(s); });
                }
                @Override public void deliveryComplete(IMqttDeliveryToken t) {}
            });
            c.connect(o);
            c.subscribe(prefix + "/comrade/media/status", 0);
            c.subscribe(prefix + "/comrade/music/desk_volume", 0);
            client = c;
            backoff = 5000;
            Log.i(TAG, "remote: connected");
            conn = "connected"; writeStatus();
        } catch (Exception e) {
            Log.w(TAG, "remote: connect failed: " + e);
            conn = "failed"; writeStatus();
            retry(gen);
        }
    }

    private void retry(int gen) {
        if (gen != generation) return;
        disconnect();
        long d = backoff;
        backoff = Math.min(backoff * 2, 60_000);
        net.postDelayed(() -> connect(gen), d);
    }

    private void disconnect() {
        MqttClient c = client;
        client = null;
        if (c == null) return;
        try { if (c.isConnected()) c.disconnect(1000); } catch (Exception ignored) {}
        try { c.close(); } catch (Exception ignored) {}
    }

    /** Publish a payload to <prefix><sub> (any thread). */
    void publish(String sub, String payload) {
        net.post(() -> {
            MqttClient c = client;
            if (c == null || !c.isConnected()) { Log.w(TAG, "remote: not connected, dropped " + payload); return; }
            try { c.publish(prefix + sub, payload.getBytes(), 0, false); Log.i(TAG, "remote: sent " + sub + " " + payload); }
            catch (Exception e) { Log.w(TAG, "remote: publish failed: " + e); }
        });
    }

    /** Publish one relay action (any thread). */
    void send(String payload) {
        net.post(() -> {
            MqttClient c = client;
            if (c == null || !c.isConnected()) { Log.w(TAG, "remote: not connected, dropped " + payload); return; }
            try { c.publish(prefix + "/comrade/action", payload.getBytes(), 0, false); Log.i(TAG, "remote: sent " + payload); }
            catch (Exception e) { Log.w(TAG, "remote: publish failed: " + e); }
        });
    }

    /** One line for Termux scripts / tests (logcat drops UID 1000 lines when the buffer is full). Any thread. */
    private synchronized void writeStatus() {
        String line = "conn=" + conn + " attempts=" + attempts + " broker=" + broker + ":" + port + " prefix=" + prefix
                + " card=" + card + "\n";
        try (java.io.FileOutputStream o = new java.io.FileOutputStream(STATUS)) { o.write(line.getBytes()); }
        catch (Exception ignored) {}
    }

    // ---- main thread: card ----
    private void show(RelayStatus.Snapshot s) {
        main.removeCallbacks(staleCheck);
        String c = s == null ? "none" : (s.playing ? "playing" : "paused");
        if (!c.equals(card)) { card = c; net.post(this::writeStatus); }
        com.termux.window.MediaKeys.comrade(s != null, s != null && s.playing);
        latest = s; latestAt = SystemClock.elapsedRealtime();
        if (s == null) {
            shown = null;
            if (session != null) { session.setActive(false); session.release(); session = null; }
            if (foreground) { stopForeground(true); foreground = false; }
            return;
        }
        main.postDelayed(staleCheck, STALE_MS);
        if (s.artHash != null && !s.artHash.equals(artFor)) fetchArt(s.artHash);
        if (s.artHash == null && artFor != null) { art = null; artFor = null; }
        if (session != null && s.sameShownAs(shown)) return;   // relay repeats itself every ~2 s
        shown = s;
        if (session == null) {
            session = new MediaSession(this, "comrade");
            session.setCallback(new MediaSession.Callback() {
                @Override public void onPlay() { send("mpris.play"); }
                @Override public void onPause() { send("mpris.pause"); }
                @Override public void onSkipToNext() { send("mpris.next"); }
                @Override public void onSkipToPrevious() { send("mpris.prev"); }
                @Override public void onStop() { send("mpris.stop"); }
                @Override public void onSeekTo(long pos) { send("mpris.position:" + pos / 1000); }
                @Override public void onCustomAction(String a, Bundle e) {
                    if (C_THUMB_UP.equals(a)) send("script:shader-music thumb-up");
                    else if (C_THUMB_DOWN.equals(a)) send("script:shader-music thumb-down");
                }
            });
            session.setActive(com.termux.window.MediaKeys.owner() == com.termux.window.MediaKeys.Owner.COMRADE);
        }
        MediaMetadata.Builder m = new MediaMetadata.Builder();
        if (s.title != null) m.putString(MediaMetadata.METADATA_KEY_TITLE, s.title);
        if (s.artist != null) m.putString(MediaMetadata.METADATA_KEY_ARTIST, s.artist);
        if (s.album != null) m.putString(MediaMetadata.METADATA_KEY_ALBUM, s.album);
        if (s.lengthMs > 0) m.putLong(MediaMetadata.METADATA_KEY_DURATION, s.lengthMs);
        if (art != null && s.artHash != null && s.artHash.equals(artFor)) m.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art);
        session.setMetadata(m.build());
        long actions = PlaybackState.ACTION_STOP;
        if (s.canPlay) actions |= PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PLAY_PAUSE;
        if (s.canPause) actions |= PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE;
        if (s.canNext) actions |= PlaybackState.ACTION_SKIP_TO_NEXT;
        if (s.canPrev) actions |= PlaybackState.ACTION_SKIP_TO_PREVIOUS;
        if (s.canSeek) actions |= PlaybackState.ACTION_SEEK_TO;
        PlaybackState.Builder st = new PlaybackState.Builder().setActions(actions)
                .setState(s.playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED, s.posMs, s.playing ? 1f : 0f,
                        SystemClock.elapsedRealtime());
        if (s.thumbDown != null) st.addCustomAction(new PlaybackState.CustomAction.Builder(C_THUMB_DOWN, "Thumb down",
                s.thumbDown ? R.drawable.ic_thumb_down_on : R.drawable.ic_thumb_down_off).build());
        if (s.thumbUp != null) st.addCustomAction(new PlaybackState.CustomAction.Builder(C_THUMB_UP, "Thumb up",
                s.thumbUp ? R.drawable.ic_thumb_up_on : R.drawable.ic_thumb_up_off).build());
        session.setPlaybackState(st.build());
        Notification n = notification(s);
        if (!foreground) {
            if (Build.VERSION.SDK_INT >= 29)
                startForeground(NOTIF_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            else startForeground(NOTIF_ID, n);
            foreground = true;
        } else getSystemService(NotificationManager.class).notify(NOTIF_ID, n);
    }

    private Notification notification(RelayStatus.Snapshot s) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "comrade remote", NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, CHANNEL);
        } else b = new Notification.Builder(this);
        int i = 0;
        if (s.canPrev) { b.addAction(action(R.drawable.ic_skip_previous, "Previous", "mpris.prev", i++)); }
        b.addAction(action(s.playing ? R.drawable.ic_pause : R.drawable.ic_play, s.playing ? "Pause" : "Play",
                s.playing ? "mpris.pause" : "mpris.play", i++));
        if (s.canNext) { b.addAction(action(R.drawable.ic_skip_next, "Next", "mpris.next", i++)); }
        int[] compact = i == 3 ? new int[]{0, 1, 2} : i == 2 ? new int[]{0, 1} : new int[]{0};
        Notification.MediaStyle style = new Notification.MediaStyle().setMediaSession(session.getSessionToken())
                .setShowActionsInCompactView(compact);
        b.setSmallIcon(R.drawable.ic_comrade).setContentTitle(s.title).setContentText(s.artist).setSubText("comrade")
                .setStyle(style).setOngoing(s.playing).setVisibility(Notification.VISIBILITY_PUBLIC);
        if (art != null && s.artHash != null && s.artHash.equals(artFor)) b.setLargeIcon(art);
        return b.build();
    }

    private Notification.Action action(int icon, String label, String cmd, int req) {
        PendingIntent pi = PendingIntent.getService(this, 100 + req,
                new Intent(this, RemoteService.class).setAction(ACTION_REMOTE_CMD).putExtra("cmd", cmd),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Action.Builder(Icon.createWithResource(this, icon), label, pi).build();
    }

    /** Album art from comrade's relay cache over Termux's ssh (Float shares Termux's UID and keys). */
    private void fetchArt(String hash) {
        if (!hash.matches("[0-9a-f]{64}")) return;          // it goes into a remote command line
        if (hash.equals(artFailed) && SystemClock.elapsedRealtime() - artFailedAt < 60_000) return;
        if (artBusy) return;                                  // one fetch at a time; the next status retries
        artFor = hash; art = null; artBusy = true;
        new Thread(() -> {
            Bitmap bmp = null;
            try {
                ProcessBuilder pb = new ProcessBuilder(SSH, "-n", "-o", "BatchMode=yes", "-o", "ConnectTimeout=5",
                        "-o", "ServerAliveInterval=5", "-o", "ServerAliveCountMax=2", COMRADE,
                        "head -c 2000000 ~/.cache/cybersyn/albumart/" + hash + ".jpg");
                pb.environment().put("HOME", "/data/data/com.termux/files/home");
                pb.environment().put("PREFIX", "/data/data/com.termux/files/usr");
                pb.environment().put("LD_LIBRARY_PATH", "/data/data/com.termux/files/usr/lib");
                pb.redirectError(new java.io.File("/dev/null"));
                proc = pb.start();
                Process p = proc;
                main.postDelayed(killArt, 15_000);                // hard cap: a stalled transfer can't hang us
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                try (InputStream in = p.getInputStream()) {
                    byte[] buf = new byte[65536]; int n;
                    while ((n = in.read(buf)) > 0 && bo.size() < 2_000_000) bo.write(buf, 0, n);
                }
                p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
                byte[] data = bo.toByteArray();
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, o);
                o.inJustDecodeBounds = false;
                o.inSampleSize = Math.max(1, Math.max(o.outWidth, o.outHeight) / 512);
                bmp = BitmapFactory.decodeByteArray(data, 0, data.length, o);
            } catch (Exception e) {
                Log.w(TAG, "remote: art fetch failed: " + e);
            } finally {
                Process p = proc; proc = null;
                if (p != null) p.destroyForcibly();
            }
            Bitmap got = bmp;
            main.post(() -> {
                main.removeCallbacks(killArt);
                artBusy = false;
                if (got == null) { artFailed = hash; artFailedAt = SystemClock.elapsedRealtime(); if (hash.equals(artFor)) artFor = null; return; }
                if (!hash.equals(artFor)) return;                   // track changed meanwhile
                art = got;
                Log.i(TAG, "remote: art " + hash.substring(0, 12) + " " + got.getWidth() + "x" + got.getHeight());
                RelayStatus.Snapshot s = shown; shown = null;      // force a rebuild with the art
                if (s != null) show(s);
            });
        }, "comrade-art").start();
    }
}
