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

    // ---- Artist -> Album -> Track browser (bridge fields ar/y/n/c, 2026-11-22) ----
    static String it(String src, String t, String a, String al, String ar, int y, String n, String c) {
        return "{\"src\":\"" + src + "\",\"t\":\"" + t + "\",\"a\":\"" + a + "\",\"al\":\"" + al + "\",\"ar\":\"" + ar
                + "\",\"y\":" + y + ",\"n\":\"" + n + "\",\"c\":\"" + c + "\",\"d\":100,\"b\":120,\"stage\":2}";
    }

    @Test public void browseGroupsArtistsAlbumsTracks() throws Exception {
        String lib = "{\"rev\":1,\"items\":[" + String.join(",",
                it("/m/w3", "Hey You", "Pink Floyd", "The Wall", "Pink Floyd", 1979, "B1", "mb-wall"),
                it("/m/w1", "In the Flesh?", "Pink Floyd", "The Wall", "Pink Floyd", 1979, "A1", ""),
                it("/m/w2", "Mother", "Pink Floyd", "The Wall", "Pink Floyd", 1979, "A10", "mb-wall"),
                it("/m/d1", "Time", "Pink Floyd", "The Dark Side of the Moon", "pink floyd", 1973, "4", "mb-dsotm"),
                it("/m/d2", "Money", "Pink Floyd", "The Dark Side of the Moon", "Pink Floyd", 1973, "", "mb-dsotm"),
                it("/m/s1", "Single", "Pink Floyd, Someone", "", "Pink Floyd", 0, "", ""),
                it("/m/u1", "Mystery", "", "", "", 0, "", ""),
                it("/m/a1", "Ace", "ABBA", "Arrival", "ABBA", 0, "1", "")) + "]}";
        List<MusicData.Artist> as = MusicData.browse(MusicData.parseLibrary(lib.getBytes(StandardCharsets.UTF_8)).items);
        assertEquals(3, as.size());
        assertEquals("Pink Floyd", as.get(0).title());          // case-insensitive artist grouping
        assertEquals("ABBA", as.get(1).title());                // 0.26.1: one-song artists after the rest
        assertEquals("Unknown", as.get(2).title());             // no artist -> Unknown, last
        MusicData.Artist pf = as.get(0);
        assertEquals(6, pf.songs);
        assertEquals(3, pf.albums.size());
        assertEquals("The Dark Side of the Moon", pf.albums.get(0).title());   // by year
        assertEquals("The Wall", pf.albums.get(1).title());
        assertEquals("Singles / other", pf.albums.get(2).title());           // no album -> singles, last
        assertEquals("mb-dsotm", pf.cover);                      // artist picture = first album's cover
        assertEquals("", as.get(1).cover);
        MusicData.Album wall = pf.albums.get(1);
        assertEquals("mb-wall", wall.cover);
        assertEquals("In the Flesh?", wall.tracks.get(0).title);  // A1 < A10 < B1
        assertEquals("Mother", wall.tracks.get(1).title);
        assertEquals("Hey You", wall.tracks.get(2).title);
        assertEquals("Time", pf.albums.get(0).tracks.get(0).title);  // numbered before unnumbered
        // play order: track = it + rest of album; artist = albums in order, singles last
        List<MusicData.Song> t = MusicData.fromTrack(wall, wall.tracks.get(1));
        assertEquals(2, t.size());
        assertEquals("Hey You", t.get(1).title);
        assertEquals(1, MusicData.fromTrack(pf.albums.get(2), pf.albums.get(2).tracks.get(0)).size());
        List<MusicData.Song> all = pf.allTracks();
        assertEquals("Time", all.get(0).title);
        assertEquals("Single", all.get(all.size() - 1).title);
        JSONObject st = new JSONObject(MusicData.cmdStack(t));
        assertEquals("stack", st.getString("op"));
        assertEquals("/m/w2", st.getJSONArray("srcs").getString(0));
        assertEquals("covers", new JSONObject(MusicData.cmdCovers(java.util.Arrays.asList("a", "b"))).getString("op"));
    }

    // 0.27.0 (2026-11-26): "fa" on a song = its artist is a favourite artist
    @Test public void favouriteArtistFlag() throws Exception {
        String lib = "{\"rev\":1,\"items\":["
                + "{\"src\":\"/m/a1.mp3\",\"t\":\"One\",\"a\":\"Loved\",\"ar\":\"Loved\",\"al\":\"\",\"fa\":true},"
                + "{\"src\":\"/m/b1.mp3\",\"t\":\"Two\",\"a\":\"Other\",\"ar\":\"Other\",\"al\":\"\"}]}";
        MusicData.Library l = MusicData.parseLibrary(lib.getBytes(StandardCharsets.UTF_8));
        for (MusicData.Artist a : MusicData.browse(l.items)) assertEquals(a.name.equals("Loved"), a.fav);
        JSONObject c = new JSONObject(MusicData.cmdArtistFav("Loved", true));
        assertEquals("artist_fav", c.getString("op"));
        assertTrue(c.getBoolean("on"));
    }

    // 0.26.0 (2026-11-25): search keeps artists + albums; excluded artists ("xa") are out of browse and search
    @Test public void searchListsArtistsAlbumsSongsAndSkipsExcluded() throws Exception {
        String lib = "{\"rev\":1,\"items\":["
                + "{\"src\":\"/m/a1.mp3\",\"t\":\"Aerials\",\"a\":\"System of a Down\",\"ar\":\"System of a Down\",\"al\":\"Toxicity\",\"y\":2001,\"n\":\"14\"},"
                + "{\"src\":\"/m/a2.mp3\",\"t\":\"B.Y.O.B.\",\"a\":\"System of a Down\",\"ar\":\"System of a Down\",\"al\":\"Mezmerize\",\"y\":2005,\"n\":\"2\"},"
                + "{\"src\":\"/m/a3.mp3\",\"t\":\"Loose\",\"a\":\"System of a Down\",\"ar\":\"System of a Down\",\"al\":\"\"},"
                + "{\"src\":\"/m/b1.mp3\",\"t\":\"Down with it\",\"a\":\"Other\",\"ar\":\"Other\",\"al\":\"System\"},"
                + "{\"src\":\"/m/c1.mp3\",\"t\":\"System down\",\"a\":\"Gone\",\"ar\":\"Gone\",\"al\":\"X\",\"xa\":true}]}";
        MusicData.Library l = MusicData.parseLibrary(lib.getBytes(StandardCharsets.UTF_8));
        List<MusicData.Artist> as = MusicData.browse(l.items);
        assertEquals(2, as.size());                                   // "Gone" is excluded
        List<MusicData.Artist> hidden = MusicData.browse(l.items, true);
        assertEquals(1, hidden.size());
        assertEquals("Gone", hidden.get(0).name);
        int[] n = new int[3];
        List<Object> r = MusicData.search(as, l.items, "system down", n);
        assertEquals(1, n[0]);                                        // the artist
        assertEquals(2, n[1]);                                        // its two albums (no "Singles", not Other's "System")
        assertEquals(4, n[2]);                                        // 3 of its songs + "Down with it"; the excluded one is out
        assertTrue(r.get(0) instanceof MusicData.Artist);
        assertTrue(r.get(1) instanceof MusicData.Album);
        assertEquals("System of a Down", ((MusicData.Album) r.get(1)).artist.name);
        assertEquals("Other", as.get(1).name);                        // 0.26.1: a one-song artist sorts after the rest
    }

    // 0.26.2: comrade sends the artist order; the phone follows it and leaves out what is not in it
    @Test public void artistOrderFromComrade() throws Exception {
        String lib = "{\"rev\":1,\"artist_order\":[\"zed\",\"Abc\"],\"items\":["
                + "{\"src\":\"/m/1\",\"t\":\"a\",\"a\":\"Abc\",\"ar\":\"Abc\"},"
                + "{\"src\":\"/m/2\",\"t\":\"b\",\"a\":\"Zed\",\"ar\":\"Zed\"},"
                + "{\"src\":\"/m/3\",\"t\":\"c\",\"a\":\"Mid\",\"ar\":\"Mid\"}]}";
        MusicData.Library l = MusicData.parseLibrary(lib.getBytes(StandardCharsets.UTF_8));
        List<MusicData.Artist> all = MusicData.browse(l.items);
        List<MusicData.Artist> shown = MusicData.ordered(all, l.artistOrder);
        assertEquals(2, shown.size());
        assertEquals("Zed", shown.get(0).name);
        assertEquals("Abc", shown.get(1).name);
        assertEquals(3, MusicData.ordered(all, null).size());
    }

    // bridge 2026-12-25 (0.31.0): "ars" = every artist of a song; artist stars / excludes by name lists
    static final String MULTI = "{\"rev\":9,\"fav_artists\":[\"Chris Webby\"],\"x_artists\":[\"Bushido\"],\"items\":["
            + "{\"src\":\"/m/a.mp3\",\"t\":\"Baggage\",\"a\":\"Chris Webby feat. Ren\",\"al\":\"Last Wednesday\",\"ar\":\"Chris Webby\",\"ars\":[\"Chris Webby\",\"Ren\"],\"fa\":true},"
            + "{\"src\":\"/m/b.mp3\",\"t\":\"Hi Ren\",\"a\":\"Ren\",\"al\":\"\",\"ar\":\"Ren\"},"
            + "{\"src\":\"/m/c.mp3\",\"t\":\"Zusammen\",\"a\":\"Ren & Bushido\",\"al\":\"\",\"ar\":\"Ren\",\"ars\":[\"Ren\",\"Bushido\"],\"xa\":true}]}";

    @Test public void songUnderEveryArtist() throws Exception {
        MusicData.Library l = MusicData.parseLibrary(gz(MULTI));
        assertEquals(java.util.Arrays.asList("Chris Webby", "Ren"), l.items.get(0).artists);
        assertEquals(java.util.Collections.singletonList("Ren"), l.items.get(1).artists);   // no "ars" = just "ar"
        List<MusicData.Artist> all = MusicData.browse(l.items, false, l.favArtists, l.exclArtists);
        Map<String, MusicData.Artist> by = new LinkedHashMap<>();
        for (MusicData.Artist a : all) by.put(a.name, a);
        assertEquals(2, by.size());                       // the excluded artist's shared song is hidden for both
        assertEquals(1, by.get("Chris Webby").songs);
        assertEquals(2, by.get("Ren").songs);              // its own song + the one with Chris Webby
        assertTrue(by.get("Chris Webby").fav);
        assertFalse(by.get("Ren").fav);                    // a partner of a favourite artist is no favourite itself
        assertEquals("Baggage", by.get("Ren").allTracks().get(0).title);
        List<MusicData.Artist> hidden = MusicData.browse(l.items, true, l.favArtists, l.exclArtists);
        assertEquals(1, hidden.size());                    // only the excluded artist, not its partner
        assertEquals("Bushido", hidden.get(0).name);
        int[] n = new int[3];
        List<Object> r = MusicData.search(all, l.items, "ren", n);
        assertEquals(1, n[0]);                             // the artist Ren
        assertTrue(r.get(0) instanceof MusicData.Artist);
    }
}
