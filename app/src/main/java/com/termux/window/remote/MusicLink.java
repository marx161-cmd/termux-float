package com.termux.window.remote;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;

import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.json.JSONObject;

/**
 * Comrade mode link (scope 2026-11-13): its own MQTT connection to comrade's music-queue-bridge, alive only while the
 * comrade screen is open (retained queue/library arrive right on subscribe, so nothing needs to run in the
 * background). Network + parsing on a worker thread, listener calls on the main thread.
 * Play/pause/next/prev go to cybersyn-relay's MPRIS action topic like the comrade card does.
 */
public final class MusicLink {
    static final String TAG = "FloatPlayer";
    private static final String PRE = "/comrade/music/";

    public interface Listener {
        void onQueue(MusicData.Queue q);
        void onLibrary(MusicData.Library l);
        void onAck(String op, boolean ok, String err);
        /** "connecting", "connected", "offline" (no broker), "bridge-offline" (comrade's bridge is down). */
        void onState(String state);
        /** A cover thumbnail (JPEG bytes) the bridge sent for cmdCovers. Called on the network thread. */
        default void onCover(String id, byte[] jpeg) {}
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final HandlerThread thread = new HandlerThread("comrade-music");
    private final Handler net;
    private final Listener listener;
    private final String prefix = RemoteService.DEFAULT_PREFIX;
    private MqttClient client;
    private volatile boolean closed;
    private long backoff = 2000;

    public MusicLink(Listener l) {
        listener = l;
        thread.start();
        net = new Handler(thread.getLooper());
        net.post(this::connect);
    }

    private void state(String s) { main.post(() -> { if (!closed) listener.onState(s); }); }

    private void connect() {
        if (closed) return;
        state("connecting");
        try {
            MqttClient c = new MqttClient("tcp://" + RemoteService.DEFAULT_BROKER + ":" + RemoteService.DEFAULT_PORT,
                    "float-music-" + System.currentTimeMillis() % 100000, new MemoryPersistence());
            MqttConnectOptions o = new MqttConnectOptions();
            o.setCleanSession(true);
            o.setAutomaticReconnect(false);
            o.setConnectionTimeout(6);
            o.setKeepAliveInterval(30);
            o.setMaxInflight(20);
            c.setCallback(new MqttCallback() {
                @Override public void connectionLost(Throwable t) {
                    Log.w(TAG, "music: connection lost: " + t);
                    state("offline");
                    net.postDelayed(MusicLink.this::reconnect, backoff);
                }
                @Override public void messageArrived(String topic, MqttMessage m) { handle(topic, m.getPayload()); }
                @Override public void deliveryComplete(IMqttDeliveryToken t) {}
            });
            c.connect(o);
            client = c;
            backoff = 2000;
            c.subscribe(new String[]{prefix + PRE + "queue", prefix + PRE + "library", prefix + PRE + "ack",
                    prefix + PRE + "bridge", prefix + PRE + "cover/+"}, new int[]{1, 1, 1, 1, 0});
            state("connected");
            Log.i(TAG, "music: connected");
        } catch (Exception e) {
            Log.w(TAG, "music: connect failed: " + e);
            state("offline");
            net.postDelayed(this::reconnect, backoff);
        }
    }

    private void reconnect() {
        if (closed) return;
        drop();
        backoff = Math.min(backoff * 2, 30_000);
        connect();
    }

    private void handle(String topic, byte[] payload) {
        String t = topic.substring(topic.lastIndexOf('/') + 1);
        if (topic.endsWith(PRE + "cover/" + t)) {           // raw JPEG, never JSON
            if (!closed) listener.onCover(t, payload);
            return;
        }
        try {
            switch (t) {
                case "queue": {
                    MusicData.Queue q = MusicData.parseQueue(payload);
                    main.post(() -> { if (!closed) listener.onQueue(q); });
                    break;
                }
                case "library": {
                    MusicData.Library l = MusicData.parseLibrary(payload);
                    main.post(() -> { if (!closed) listener.onLibrary(l); });
                    break;
                }
                case "ack": {
                    JSONObject a = new JSONObject(MusicData.text(payload));
                    String op = a.optString("op"), err = a.optString("err", "");
                    boolean ok = a.optBoolean("ok");
                    main.post(() -> { if (!closed) listener.onAck(op, ok, err); });
                    break;
                }
                case "bridge": {
                    boolean on = new JSONObject(MusicData.text(payload)).optBoolean("online");
                    state(on ? "connected" : "bridge-offline");
                    break;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "music: bad " + t + ": " + e);
        }
    }

    /** A bridge command (MusicData.cmd*). Dropped with a log line while offline. */
    public void send(String json) { publish(prefix + PRE + "cmd", json, 1); }

    /** A cybersyn-relay MPRIS action ("mpris.next", "mpris.play", ...). */
    public void relay(String action) { publish(prefix + "/comrade/action", action, 0); }

    private void publish(String topic, String payload, int qos) {
        net.post(() -> {
            MqttClient c = client;
            if (c == null || !c.isConnected()) {
                Log.w(TAG, "music: offline, dropped " + payload);
                main.post(() -> { if (!closed) listener.onAck("send", false, "not connected to comrade"); });
                return;
            }
            try { c.publish(topic, payload.getBytes(java.nio.charset.StandardCharsets.UTF_8), qos, false); }
            catch (Exception e) { Log.w(TAG, "music: publish failed: " + e); }
        });
    }

    private void drop() {
        MqttClient c = client;
        client = null;
        if (c == null) return;
        try { if (c.isConnected()) c.disconnect(500); } catch (Exception ignored) {}
        try { c.close(); } catch (Exception ignored) {}
    }

    public void close() {
        closed = true;
        net.removeCallbacksAndMessages(null);
        net.post(() -> { drop(); thread.quitSafely(); });
    }
}
