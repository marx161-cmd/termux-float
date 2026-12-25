package com.termux.window.player;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.util.List;

/**
 * The shelf's Levyra tab (scope 2026-12-25, 0.33.0): a small REMOTE for the Levyra app's playback
 * ({@code com.luc4n3x.levyra}, media3 MediaLibraryService). Float only CONTROLS Levyra's session through a framework
 * {@link MediaController}; it never creates a session for it, never takes audio focus, never becomes the media app.
 * Float is UID 1000, so {@code getActiveSessions(null)} / the change listener are allowed without
 * MEDIA_CONTENT_CONTROL (MediaSessionService lets SYSTEM_UID through; BeatSource uses the same call).
 * No session (Levyra's service not running): play binds Levyra's MediaBrowserService (that creates its session) and
 * sends play; Levyra's onPlaybackResumption then restores its last queue + position.
 * Volume: the session's own playback volume = system media volume while Levyra plays on the phone, the cast device's
 * volume while it casts (PLAYBACK_TYPE_REMOTE). Not Levyra's player volume: Levyra drives that itself (crossfade,
 * loudness baseline, gentle-wake fades). Main thread only.
 */
final class LevyraRemote {
    static final String PKG = "com.luc4n3x.levyra";
    private static final String TAG = "FloatPlayer";
    private static final long WAKE_TIMEOUT_MS = 15000, WAKE_LINGER_MS = 5000;

    interface Listener { void onLevyraChanged(); }

    private final Context ctx;
    private final Listener listener;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final MediaSessionManager msm;
    private final AudioManager am;
    private MediaController ctl;
    private boolean listening;
    private android.media.browse.MediaBrowser waker;
    private final Runnable wakeEnd = this::endWake;

    private final MediaSessionManager.OnActiveSessionsChangedListener sessions = list -> { pick(list); changed(); };
    private final MediaController.Callback cb = new MediaController.Callback() {
        @Override public void onPlaybackStateChanged(PlaybackState s) {
            if (waker != null && s != null && s.getState() == PlaybackState.STATE_PLAYING) {
                h.removeCallbacks(wakeEnd); h.postDelayed(wakeEnd, WAKE_LINGER_MS);   // it plays: let go soon
            }
            changed();
        }
        @Override public void onMetadataChanged(MediaMetadata m) { changed(); }
        @Override public void onAudioInfoChanged(MediaController.PlaybackInfo i) { changed(); }
        @Override public void onSessionDestroyed() { setCtl(null); changed(); }
    };

    LevyraRemote(Context c, Listener l) {
        ctx = c.getApplicationContext();
        listener = l;
        msm = ctx.getSystemService(MediaSessionManager.class);
        am = ctx.getSystemService(AudioManager.class);
    }

    static boolean installed(Context c) { return c.getPackageManager().getLaunchIntentForPackage(PKG) != null; }

    /** Shelf out: follow Levyra's sessions (start / stop / changes). */
    void start() {
        if (!listening) {
            try { msm.addOnActiveSessionsChangedListener(sessions, null, h); listening = true; }
            catch (RuntimeException e) { Log.w(TAG, "levyra: no session listener: " + e); }
        }
        refresh();
    }

    /** Shelf in: stop following (a running wake stays until it ends by itself). */
    void stop() {
        if (listening) { try { msm.removeOnActiveSessionsChangedListener(sessions); } catch (RuntimeException ignored) {} listening = false; }
        setCtl(null);
    }

    void refresh() {
        try { pick(msm.getActiveSessions(null)); }
        catch (RuntimeException e) { Log.w(TAG, "levyra: getActiveSessions refused: " + e); setCtl(null); }
    }

    private void pick(List<MediaController> list) {
        int n = list == null ? 0 : list.size();
        String[] pkgs = new String[n];
        int[] states = new int[n];
        for (int i = 0; i < n; i++) {
            MediaController c = list.get(i);
            pkgs[i] = c.getPackageName();
            PlaybackState s = c.getPlaybackState();
            states[i] = s == null ? PlaybackState.STATE_NONE : s.getState();
        }
        int i = pickIndex(pkgs, states, PKG);
        MediaController next = i < 0 ? null : list.get(i);
        if (ctl != null && next != null && ctl.getSessionToken().equals(next.getSessionToken())) return;
        setCtl(next);
    }

    /** Which session is Levyra's: among those of {@code pkg} the playing one, else a paused / buffering one, else
     *  the first; -1 = none. Pure (unit test). */
    static int pickIndex(String[] pkgs, int[] states, String pkg) {
        int best = -1, bestRank = -1;
        for (int i = 0; i < pkgs.length; i++) {
            if (!pkg.equals(pkgs[i])) continue;
            int s = states[i];
            int rank = s == PlaybackState.STATE_PLAYING ? 3
                    : s == PlaybackState.STATE_PAUSED || s == PlaybackState.STATE_BUFFERING ? 2 : 1;
            if (rank > bestRank) { best = i; bestRank = rank; }
        }
        return best;
    }

    /** Position now: the state's position + the time since it was set (while playing), clamped to the duration. Pure. */
    static long positionNow(long posMs, long updatedAt, float speed, boolean playing, long durMs, long now) {
        long p = posMs;
        if (playing && updatedAt > 0 && now > updatedAt) p += (long) ((now - updatedAt) * (speed > 0 ? speed : 1f));
        if (durMs > 0) p = Math.min(p, durMs);
        return Math.max(0, p);
    }

    private void setCtl(MediaController c) {
        if (ctl != null) try { ctl.unregisterCallback(cb); } catch (RuntimeException ignored) {}
        ctl = c;
        if (c != null) c.registerCallback(cb, h);
    }

    private void changed() { if (listener != null) listener.onLevyraChanged(); }

    // ---- state ----
    boolean has() { return ctl != null; }
    private PlaybackState state() { return ctl == null ? null : ctl.getPlaybackState(); }
    private MediaMetadata meta() { return ctl == null ? null : ctl.getMetadata(); }

    boolean playing() {
        PlaybackState s = state();
        return s != null && (s.getState() == PlaybackState.STATE_PLAYING || s.getState() == PlaybackState.STATE_BUFFERING);
    }

    /** "title · artist", null = nothing loaded. */
    String line() {
        MediaMetadata m = meta();
        if (m == null) return null;
        String t = m.getString(MediaMetadata.METADATA_KEY_TITLE);
        if (t == null || t.isEmpty()) t = m.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
        if (t == null || t.isEmpty()) return null;
        String a = m.getString(MediaMetadata.METADATA_KEY_ARTIST);
        return a == null || a.isEmpty() ? t : t + " · " + a;
    }

    long durationMs() { MediaMetadata m = meta(); return m == null ? 0 : Math.max(0, m.getLong(MediaMetadata.METADATA_KEY_DURATION)); }

    /** -1 = the session reports no position. */
    long positionMs() {
        PlaybackState s = state();
        if (s == null || s.getPosition() == PlaybackState.PLAYBACK_POSITION_UNKNOWN) return -1;
        return positionNow(s.getPosition(), s.getLastPositionUpdateTime(), s.getPlaybackSpeed(),
                s.getState() == PlaybackState.STATE_PLAYING, durationMs(), SystemClock.elapsedRealtime());
    }

    boolean canSeek() { PlaybackState s = state(); return s != null && (s.getActions() & PlaybackState.ACTION_SEEK_TO) != 0; }

    android.graphics.Bitmap art() {
        MediaMetadata m = meta();
        if (m == null) return null;
        android.graphics.Bitmap b = m.getBitmap(MediaMetadata.METADATA_KEY_ART);
        return b != null ? b : m.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
    }

    // ---- commands ----
    void prev() { if (ctl != null) ctl.getTransportControls().skipToPrevious(); }
    void next() { if (ctl != null) ctl.getTransportControls().skipToNext(); }
    void seekTo(long ms) { if (ctl != null && canSeek()) ctl.getTransportControls().seekTo(ms); }

    /** Play / pause; no session = wake Levyra's service and resume its last queue. Returns false = Levyra missing. */
    boolean playPause() {
        if (ctl != null) {
            if (playing()) ctl.getTransportControls().pause(); else ctl.getTransportControls().play();
            return true;
        }
        return wake();
    }

    /** Volume 0..100 = the session's playback volume (local: media stream; casting: the cast device). */
    int volume() {
        MediaController.PlaybackInfo pi = ctl == null ? null : ctl.getPlaybackInfo();
        int cur, max;
        if (pi != null && pi.getMaxVolume() > 0) { cur = pi.getCurrentVolume(); max = pi.getMaxVolume(); }
        else { cur = am.getStreamVolume(AudioManager.STREAM_MUSIC); max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC); }
        return max <= 0 ? 0 : Math.round(cur * 100f / max);
    }

    boolean volumeFixed() {
        MediaController.PlaybackInfo pi = ctl == null ? null : ctl.getPlaybackInfo();
        return pi != null && pi.getVolumeControl() == android.media.VolumeProvider.VOLUME_CONTROL_FIXED;
    }

    void setVolume(int p) {
        MediaController.PlaybackInfo pi = ctl == null ? null : ctl.getPlaybackInfo();
        if (pi != null && pi.getMaxVolume() > 0 && pi.getPlaybackType() == MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE) {
            ctl.setVolumeTo(Math.round(p * pi.getMaxVolume() / 100f), 0);
            return;
        }
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        try { am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(p * max / 100f), 0); }
        catch (RuntimeException e) { Log.w(TAG, "levyra: volume: " + e); }
    }

    /** Bind Levyra's MediaBrowserService (creates its media3 session) and send play. Kept bound until it plays
     *  (+5 s, so its foreground service is up) or 15 s. */
    private boolean wake() {
        if (!installed(ctx)) return false;
        if (waker != null) return true;                         // already on its way
        ComponentName svc = browserService();
        try {
            final android.media.browse.MediaBrowser[] b = new android.media.browse.MediaBrowser[1];
            b[0] = new android.media.browse.MediaBrowser(ctx, svc, new android.media.browse.MediaBrowser.ConnectionCallback() {
                @Override public void onConnected() {
                    if (waker != b[0]) return;
                    try {
                        MediaController c = new MediaController(ctx, b[0].getSessionToken());
                        c.getTransportControls().play();
                        Log.i(TAG, "levyra: woken, play sent");
                    } catch (RuntimeException e) { Log.w(TAG, "levyra: play after wake: " + e); }
                    refresh(); changed();
                }
                @Override public void onConnectionFailed() { Log.w(TAG, "levyra: browser connect failed"); endWake(); }
                @Override public void onConnectionSuspended() { endWake(); }
            }, null);
            waker = b[0];
            waker.connect();
            h.postDelayed(wakeEnd, WAKE_TIMEOUT_MS);
        } catch (RuntimeException e) {
            Log.w(TAG, "levyra: wake: " + e);
            waker = null;
        }
        return true;
    }

    private void endWake() {
        h.removeCallbacks(wakeEnd);
        if (waker == null) return;
        try { waker.disconnect(); } catch (RuntimeException ignored) {}
        waker = null;
    }

    /** Levyra's MediaBrowserService (PlaybackService), looked up so a class rename on its side does not break us. */
    private ComponentName browserService() {
        try {
            List<android.content.pm.ResolveInfo> r = ctx.getPackageManager().queryIntentServices(
                    new Intent(android.service.media.MediaBrowserService.SERVICE_INTERFACE).setPackage(PKG), 0);
            if (r != null && !r.isEmpty() && r.get(0).serviceInfo != null)
                return new ComponentName(PKG, r.get(0).serviceInfo.name);
        } catch (RuntimeException ignored) {}
        return new ComponentName(PKG, PKG + ".player.PlaybackService");
    }

    /** "Make big" on this tab: Levyra's normal launch. False = not installed. */
    static boolean launch(Context c) {
        Intent i = c.getPackageManager().getLaunchIntentForPackage(PKG);
        if (i == null) return false;
        try { c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
        catch (RuntimeException e) { android.widget.Toast.makeText(c, "Levyra did not start", android.widget.Toast.LENGTH_SHORT).show(); }
        return true;
    }
}
