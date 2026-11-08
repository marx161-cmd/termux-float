package com.termux.window;

import static org.junit.Assert.assertEquals;

import com.termux.window.MediaKeys.Owner;

import org.junit.Before;
import org.junit.Test;

public class MediaKeysTest {
    @Before public void reset() {
        MediaKeys.local(false, false);
        MediaKeys.comrade(false, false);
    }

    @Test public void localPlayingOwns() {
        MediaKeys.local(true, true);
        assertEquals(Owner.LOCAL, MediaKeys.owner());
    }

    @Test public void comradeTickNeverStealsFromPlayingLocal() {
        MediaKeys.comrade(true, true);
        MediaKeys.local(true, true);
        for (int i = 0; i < 5; i++) MediaKeys.comrade(true, true);
        assertEquals(Owner.LOCAL, MediaKeys.owner());
    }

    @Test public void comradeStartingWhileLocalPausedTakesOver() {
        MediaKeys.comrade(true, false);
        MediaKeys.local(true, true);
        MediaKeys.local(true, false);           // user paused local
        assertEquals(Owner.LOCAL, MediaKeys.owner());
        MediaKeys.comrade(true, true);          // then started comrade
        assertEquals(Owner.COMRADE, MediaKeys.owner());
        MediaKeys.local(true, true);            // local again
        assertEquals(Owner.LOCAL, MediaKeys.owner());
    }

    @Test public void localEndedHandsToComrade() {
        MediaKeys.comrade(true, false);
        MediaKeys.local(true, true);
        MediaKeys.local(false, false);          // eof / stop
        assertEquals(Owner.COMRADE, MediaKeys.owner());
    }

    @Test public void comradeGoneHandsBackToLoadedLocal() {
        MediaKeys.local(true, true);
        MediaKeys.local(true, false);
        MediaKeys.comrade(true, true);
        MediaKeys.comrade(false, false);
        assertEquals(Owner.LOCAL, MediaKeys.owner());
    }

    @Test public void nothingLeftIsNone() {
        MediaKeys.local(true, true);
        MediaKeys.local(false, false);
        assertEquals(Owner.NONE, MediaKeys.owner());
    }

    @Test public void pausedComradeAloneStillOwns() {
        MediaKeys.comrade(true, false);
        assertEquals(Owner.COMRADE, MediaKeys.owner());
    }
}
