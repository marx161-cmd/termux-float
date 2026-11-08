package com.termux.window.player;

import android.content.Context;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.SystemClock;

/**
 * The local player's MediaSession ("Float"): media card, lockscreen, island, BT/headset keys.
 * Main thread only. Position is pushed only on state changes; PlaybackState extrapolates it from there,
 * so the notification is never rebuilt for time ticks.
 */
final class LocalSession {
    interface Callbacks { void play(); void pause(); void seekTo(long ms); void stop(); }

    private final MediaSession session;
    private String lastTitle, lastArtist;
    private long lastDuration = -1;
    private Boolean lastPaused;

    LocalSession(Context c, Callbacks cb) {
        session = new MediaSession(c, "Float");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { cb.play(); }
            @Override public void onPause() { cb.pause(); }
            @Override public void onSeekTo(long pos) { cb.seekTo(pos); }
            @Override public void onStop() { cb.stop(); }
        });
        session.setActive(true);
    }

    MediaSession.Token token() { return session.getSessionToken(); }

    /** Returns true when something visible changed (caller then refreshes the notification). */
    boolean update(String title, String artist, long durationMs, boolean paused, long posMs, boolean force) {
        boolean meta = force || !eq(title, lastTitle) || !eq(artist, lastArtist) || durationMs != lastDuration;
        boolean state = force || lastPaused == null || lastPaused != paused;
        if (meta) {
            MediaMetadata.Builder m = new MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, title);
            if (artist != null) m.putString(MediaMetadata.METADATA_KEY_ARTIST, artist);
            if (durationMs > 0) m.putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs);
            session.setMetadata(m.build());
            lastTitle = title; lastArtist = artist; lastDuration = durationMs;
        }
        if (meta || state) {
            long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                    | PlaybackState.ACTION_STOP | (durationMs > 0 ? PlaybackState.ACTION_SEEK_TO : 0);
            session.setPlaybackState(new PlaybackState.Builder().setActions(actions)
                    .setState(paused ? PlaybackState.STATE_PAUSED : PlaybackState.STATE_PLAYING, Math.max(0, posMs),
                            paused ? 0f : 1f, SystemClock.elapsedRealtime()).build());
            lastPaused = paused;
        }
        return meta || state;
    }

    /** After a seek: new position, same state. */
    void position(long posMs) { if (lastPaused != null) { boolean p = lastPaused; lastPaused = null; update(lastTitle, lastArtist, lastDuration, p, posMs, false); } }

    void release() { session.setActive(false); session.release(); }

    private static boolean eq(String a, String b) { return a == null ? b == null : a.equals(b); }
}
