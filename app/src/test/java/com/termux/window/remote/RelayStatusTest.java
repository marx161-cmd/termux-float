package com.termux.window.remote;

import static org.junit.Assert.*;

import org.junit.Test;

public class RelayStatusTest {
    // real payload captured from comrade 2026-11-08 (Firefox, no length, no seek)
    static final String REAL = "{\"players\":[{\"name\":\"firefox.instance_1_39507540\",\"title\":\"Man Discovers His Husband's Sickening Secret\",\"artist\":\"EWU Crime Storytime\",\"album_art_hash\":\"05ee4d2df10e3ffcc46d7bcea240c37ec6ba9d1ece5d6699bc03738bc116e6f9\",\"album_art_ready\":true,\"is_playing\":true,\"position_ms\":0,\"length_ms\":0,\"volume\":100,\"loop_status\":\"None\",\"shuffle\":false,\"can_play\":true,\"can_pause\":true,\"can_go_next\":true,\"can_go_previous\":true,\"can_seek\":false}],\"active\":\"firefox.instance_1_39507540\"}";

    @Test public void realPayloadParses() {
        RelayStatus.Snapshot s = RelayStatus.parse(REAL);
        assertNotNull(s);
        assertEquals("Man Discovers His Husband's Sickening Secret", s.title);
        assertEquals("EWU Crime Storytime", s.artist);
        assertTrue(s.playing);
        assertFalse(s.canSeek);
        assertEquals(0, s.lengthMs);
        assertTrue(s.canNext && s.canPrev);
        assertEquals("05ee4d2df10e3ffcc46d7bcea240c37ec6ba9d1ece5d6699bc03738bc116e6f9", s.artHash);
        assertNull(s.thumbUp);
        assertNull(s.thumbDown);
    }

    @Test public void picksThePlayingPlayer() {
        String j = "{\"players\":[{\"title\":\"a\",\"is_playing\":false},{\"title\":\"b\",\"is_playing\":true}]}";
        assertEquals("b", RelayStatus.parse(j).title);
    }

    @Test public void firstPlayerWhenNoneIsPlaying() {
        String j = "{\"players\":[{\"title\":\"a\",\"is_playing\":false},{\"title\":\"b\",\"is_playing\":false}]}";
        RelayStatus.Snapshot s = RelayStatus.parse(j);
        assertEquals("a", s.title);
        assertFalse(s.playing);
    }

    @Test public void noPlayersIsNull() {
        assertNull(RelayStatus.parse("{\"players\":[]}"));
        assertNull(RelayStatus.parse("{}"));
        assertNull(RelayStatus.parse("not json"));
    }

    @Test public void thumbsAndSeek() {
        String j = "{\"players\":[{\"title\":\"t\",\"is_playing\":true,\"length_ms\":200000,\"position_ms\":5000,\"can_seek\":true,\"thumb_up\":true,\"thumb_down\":false}]}";
        RelayStatus.Snapshot s = RelayStatus.parse(j);
        assertTrue(s.canSeek);
        assertEquals(200000, s.lengthMs);
        assertEquals(5000, s.posMs);
        assertEquals(Boolean.TRUE, s.thumbUp);
        assertEquals(Boolean.FALSE, s.thumbDown);
    }

    @Test public void artOnlyWhenReady() {
        String j = "{\"players\":[{\"title\":\"t\",\"album_art_hash\":\"abc\",\"album_art_ready\":false}]}";
        assertNull(RelayStatus.parse(j).artHash);
    }

    @Test public void sameContentIsEqualIgnoringPosition() {
        String a = "{\"players\":[{\"title\":\"t\",\"is_playing\":true,\"position_ms\":1000}]}";
        String b = "{\"players\":[{\"title\":\"t\",\"is_playing\":true,\"position_ms\":2000}]}";
        assertTrue(RelayStatus.parse(a).sameShownAs(RelayStatus.parse(b)));
        String c = "{\"players\":[{\"title\":\"t\",\"is_playing\":false,\"position_ms\":2000}]}";
        assertFalse(RelayStatus.parse(a).sameShownAs(RelayStatus.parse(c)));
    }

    @Test public void playerNameAndOwnVolume() {
        String j = "{\"players\":[{\"name\":\"firefox.instance_1\",\"title\":\"f\",\"volume\":100},{\"name\":\"mpv\",\"title\":\"m\",\"is_playing\":true,\"volume\":42}]}";
        RelayStatus.Snapshot s = RelayStatus.parse(j);
        assertEquals("mpv", s.name);
        assertEquals(42, s.volume);
        assertEquals(-1, RelayStatus.parse("{\"players\":[{\"title\":\"t\"}]}").volume);
    }
}
