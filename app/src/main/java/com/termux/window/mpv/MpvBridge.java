package com.termux.window.mpv;

import android.util.Log;
import android.view.Surface;

/**
 * Thin JNI bridge to Termux's libmpv (dlopen()ed at runtime from the Termux prefix).
 * One mpv instance per process. All methods are static. Native calls hold a read lock on the handle (mpvbridge.c);
 * destroy() takes the write lock, so no call can reach a freed handle.
 */
public final class MpvBridge {
    public static final String TAG = "FloatPlayer";
    public static final String DEFAULT_LIB = "/data/data/com.termux/files/usr/lib/libmpv.so";

    // mpv_format values used with observe()
    public static final int FORMAT_STRING = 1, FORMAT_FLAG = 3, FORMAT_DOUBLE = 5;
    // mpv_event_id values the app cares about
    public static final int EVENT_SHUTDOWN = 1, EVENT_START_FILE = 6, EVENT_END_FILE = 7,
            EVENT_FILE_LOADED = 8, EVENT_VIDEO_RECONFIG = 17, EVENT_PLAYBACK_RESTART = 21, EVENT_PROPERTY_CHANGE = 22, EVENT_HOOK = 25;

    public interface EventListener {
        void onEvent(int id);
        void onProperty(String name, String value);
        /** mpv is blocked until hookContinue(id). */
        void onHook(String name, long id);
    }

    private static volatile EventListener listener;
    private static boolean nativeLoaded;
    // volatile + no lock for the main-thread accessors: attach/detach (synchronized, mpv-surface worker) can block
    // on a wedged decoder; vo()/hasSurface()/switchVo() must still answer (hang 2026-11-12)
    private static volatile String configuredVo = "gpu";
    private static volatile boolean surfaceAttached;

    static {
        System.loadLibrary("mpvbridge");
        nativeLoaded = true;
    }

    private MpvBridge() {}

    public static native String lastError();
    public static native boolean load(String libPath);
    public static native boolean create();
    public static native int initialize();
    public static native void destroy();
    public static native int setOptionString(String name, String value);
    public static native int setPropertyString(String name, String value);
    public static native String getPropertyString(String name);
    public static native int command(String[] args);
    /** UI thread: queue and return at once (never waits on a busy mpv core). */
    public static native int commandAsync(String[] args);
    public static native int setPropertyAsync(String name, String value);
    public static native int observe(String name, int format);
    public static native String errorString(int code);
    public static native int hookAdd(String name);
    public static native int hookContinue(long id);
    private static native int setSurface(Surface surface);

    public static void setEventListener(EventListener l) { listener = l; }

    /** The vo to use whenever a surface is attached (e.g. "gpu", "mediacodec_embed"). */
    public static void setVo(String vo) { configuredVo = vo; }
    public static String vo() { return configuredVo; }

    /** Change the vo now (if a surface is attached) and for later attaches. */
    public static void switchVo(String vo) {
        if (vo.equals(configuredVo)) return;
        configuredVo = vo;
        if (surfaceAttached) setPropertyAsync("vo", vo);         // called from the UI thread
        Log.i(TAG, "vo -> " + vo + (surfaceAttached ? " (live)" : ""));
    }

    /** Attach a surface: wid first, then the real vo (it may have been "null" after a detach). */
    public static synchronized void attachSurface(Surface s) {
        setSurface(s);
        setOptionString("force-window", "yes");
        setPropertyString("vo", configuredVo);
        surfaceAttached = true;
        Log.i(TAG, "surface attached, vo=" + configuredVo);
    }

    /** Detach: switch to the no-op vo first, then drop the surface reference. */
    public static synchronized void detachSurface() {
        if (!surfaceAttached) return;
        setPropertyString("vo", "null");
        setOptionString("force-window", "no");
        setSurface(null);
        surfaceAttached = false;
        Log.i(TAG, "surface detached");
    }

    public static boolean hasSurface() { return surfaceAttached; }

    // called from the native event thread
    @SuppressWarnings("unused")
    private static void onEventNative(int id, String name, String value) {
        EventListener l = listener;
        if (l == null) return;
        if (id == EVENT_HOOK && name != null) l.onHook(name, Long.parseLong(value));
        else if (id == EVENT_PROPERTY_CHANGE && name != null) l.onProperty(name, value);
        else l.onEvent(id);
    }
}
