package com.termux.window.player;

import static org.junit.Assert.assertEquals;

import android.media.session.PlaybackState;

import org.junit.Test;

/** The Levyra tab's session picking + position maths (pure; scope 2026-12-25, 0.33.0). */
public class LevyraRemoteTest {
    private static final String L = LevyraRemote.PKG;

    @Test public void noLevyraSession() {
        assertEquals(-1, LevyraRemote.pickIndex(new String[]{"com.termux.window", "com.spotify.music"},
                new int[]{PlaybackState.STATE_PLAYING, PlaybackState.STATE_PLAYING}, L));
        assertEquals(-1, LevyraRemote.pickIndex(new String[0], new int[0], L));
    }

    @Test public void otherAppsPlayingNeverPicked() {
        assertEquals(1, LevyraRemote.pickIndex(new String[]{"com.termux.window", L},
                new int[]{PlaybackState.STATE_PLAYING, PlaybackState.STATE_NONE}, L));
    }

    @Test public void playingLevyraSessionWins() {
        assertEquals(2, LevyraRemote.pickIndex(new String[]{L, "x", L},
                new int[]{PlaybackState.STATE_PAUSED, PlaybackState.STATE_PLAYING, PlaybackState.STATE_PLAYING}, L));
    }

    @Test public void pausedBeatsIdle() {
        assertEquals(1, LevyraRemote.pickIndex(new String[]{L, L},
                new int[]{PlaybackState.STATE_NONE, PlaybackState.STATE_PAUSED}, L));
        assertEquals(0, LevyraRemote.pickIndex(new String[]{L, L},
                new int[]{PlaybackState.STATE_STOPPED, PlaybackState.STATE_NONE}, L));   // equal rank: first
    }

    @Test public void positionRunsOnlyWhilePlaying() {
        assertEquals(12_000, LevyraRemote.positionNow(10_000, 1_000, 1f, true, 200_000, 3_000));
        assertEquals(10_000, LevyraRemote.positionNow(10_000, 1_000, 1f, false, 200_000, 3_000));
        assertEquals(14_000, LevyraRemote.positionNow(10_000, 1_000, 2f, true, 200_000, 3_000));
    }

    @Test public void positionClampedToDuration() {
        assertEquals(11_000, LevyraRemote.positionNow(10_000, 1_000, 1f, true, 11_000, 9_000));
        assertEquals(0, LevyraRemote.positionNow(-5, 0, 1f, false, 0, 9_000));
    }
}
