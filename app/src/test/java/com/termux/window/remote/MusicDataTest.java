package com.termux.window.remote;

import static org.junit.Assert.*;

import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

public class MusicDataTest {
    // shape of comrade's music-queue-bridge payloads (2026-11-13)
    static final String QUEUE = "{\"running\":true,\"rev\":7,\"current_id\":559,\"paused\":false,\"items\":["
            + "{\"id\":193,\"src\":\"/mnt/DDRXT4/Videos/Music/Chinch 33/Chinch 33, Morlockk Dilemma - Chelsea-Grinsen.mp4\",\"t\":\"Chelsea-Grinsen\",\"a\":\"Chinch 33, Morlockk Dilemma\",\"d\":164.5,\"b\":85.7,\"fav\":false},"
            + "{\"id\":559,\"src\":\"/mnt/DDRXT4/Videos/Music/x.mp4\",\"t\":\"Audienz\",\"a\":\"Morlockk Dilemma\",\"d\":200,\"b\":0,\"fav\":true}]}";
    static final String LIB = "{\"rev\":3,\"smb_map\":{\"/mnt/DDRXT4/\":\"smb://100.108.8.60/DDRXT4/\",\"/home/comrade/\":\"smb://100.108.8.60/comrade/\"},\"items\":["
            + "{\"src\":\"/mnt/DDRXT4/Videos/Music/misc/PSP/Korn/Greatest Hits Vol. 1/05 Somebody Someone.mp3\",\"t\":\"Somebody Someone\",\"a\":\"Korn\",\"al\":\"Greatest Hits Vol. 1\",\"d\":226.0,\"b\":101.3,\"stage\":2,\"fav\":false,\"ign\":false},"
            + "{\"src\":\"/mnt/DDRXT4/Videos/Music/Georg Kreisler/Meine Frau.mp3\",\"t\":\"Meine Frau\",\"a\":\"Georg Kreisler\",\"al\":\"Hurra, wir sterben!\",\"d\":0,\"b\":0,\"stage\":1,\"fav\":true,\"ign\":false}]}";

    static byte[] gz(String s) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        try (GZIPOutputStream z = new GZIPOutputStream(o)) { z.write(s.getBytes(StandardCharsets.UTF_8)); }
        return o.toByteArray();
    }

    @Test public void queueParsesFromGzip() throws Exception {
        MusicData.Queue q = MusicData.parseQueue(gz(QUEUE));
        assertTrue(q.running);
        assertEquals(7, q.rev);
        assertEquals(559, q.currentId);
        assertEquals(1, q.currentIndex());
        assertEquals(2, q.items.size());
        assertEquals("Chelsea-Grinsen", q.items.get(0).title);
        assertEquals(193, q.items.get(0).id);
        assertTrue(q.items.get(1).fav);
        assertEquals(0, q.indexOf(193));
        assertEquals(-1, q.indexOf(1));
    }

    @Test public void stoppedQueue() throws Exception {
        MusicData.Queue q = MusicData.parseQueue(gz("{\"running\":false,\"rev\":2,\"items\":[]}"));
        assertFalse(q.running);
        assertEquals(-1, q.currentId);
        assertEquals(-1, q.currentIndex());
    }

    @Test public void plainJsonAlsoAccepted() throws Exception {
        assertEquals(2, MusicData.parseQueue(QUEUE.getBytes(StandardCharsets.UTF_8)).items.size());
    }

    @Test public void libraryAndSearch() throws Exception {
        MusicData.Library l = MusicData.parseLibrary(gz(LIB));
        assertEquals(2, l.items.size());
        assertEquals("smb://100.108.8.60/DDRXT4/", l.smbMap.get("/mnt/DDRXT4/"));
        assertEquals(1, MusicData.filter(l.items, "korn").size());
        assertEquals(1, MusicData.filter(l.items, "  SOMEONE korn ").size());     // words in any order, any case
        assertEquals(1, MusicData.filter(l.items, "sterben").size());              // album matches
        assertEquals(0, MusicData.filter(l.items, "korn frau").size());
        assertEquals(2, MusicData.filter(l.items, "").size());
        assertEquals("Korn · Greatest Hits Vol. 1 · 3:46 · 101 bpm", l.items.get(0).subtitle());
        assertEquals("Georg Kreisler · Hurra, wir sterben!", l.items.get(1).subtitle());
    }

    @Test public void smbUrlEncodesSegments() throws Exception {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("/mnt/DDRXT4/", "smb://100.108.8.60/DDRXT4/");
        m.put("/home/comrade/", "smb://100.108.8.60/comrade/");
        assertEquals("smb://100.108.8.60/DDRXT4/Videos/Music/Absolute%20Beginner/Absolute%20Beginner%20-%20Fahr%27n.m4a",
                MusicData.smbUrl("/mnt/DDRXT4/Videos/Music/Absolute Beginner/Absolute Beginner - Fahr'n.m4a", m));
        assertEquals("smb://100.108.8.60/comrade/Music/100%25%20%23hits%20%C3%A4.mp3",
                MusicData.smbUrl("/home/comrade/Music/100% #hits ä.mp3", m));
        assertNull(MusicData.smbUrl("/etc/passwd", m));
    }

    @Test public void longestPrefixWins() throws Exception {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("/mnt/", "smb://h/root/");
        m.put("/mnt/DDRXT4/", "smb://h/DDRXT4/");
        assertEquals("smb://h/DDRXT4/a.mp3", MusicData.smbUrl("/mnt/DDRXT4/a.mp3", m));
    }

    @Test public void commands() throws Exception {
        assertEquals("move", new JSONObject(MusicData.cmdMove(5, 9)).getString("op"));
        assertEquals(9, new JSONObject(MusicData.cmdMove(5, 9)).getLong("before_id"));
        assertTrue(new JSONObject(MusicData.cmdMove(5, -1)).isNull("before_id"));
        JSONObject a = new JSONObject(MusicData.cmdAdd("/x.mp3", "next"));
        assertEquals("add", a.getString("op"));
        assertEquals("next", a.getString("where"));
        assertEquals("favs", new JSONObject(MusicData.cmdStart(true)).getString("list"));
    }

    @Test public void titleFallsBackToFileName() throws Exception {
        MusicData.Queue q = MusicData.parseQueue(gz("{\"running\":true,\"items\":[{\"id\":1,\"src\":\"/a/b/Some Song.opus\"}]}"));
        List<MusicData.Song> s = q.items;
        assertEquals("Some Song", s.get(0).title);
    }
}
