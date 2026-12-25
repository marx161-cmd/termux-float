package com.termux.window.remote;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Comrade mode data (scope 2026-11-13): the desktop queue + library as published by comrade's music-queue-bridge
 * (`cybersyn/comrade/music/{queue,library}`, gzip-compressed JSON). Pure, JVM-testable.
 */
public final class MusicData {
    private MusicData() {}

    /** One song. Queue items have an id (mpv playlist entry id); library items have id = -1. */
    public static final class Song {
        public long id = -1;
        public String src, title, artist, album = "";
        /** Library only (bridge 2026-11-22): browse artist ("" = unknown), year (0 = unknown), track number as printed
         *  ("3", "A1", ""), cover id ("" = none). */
        public String albumArtist = "", trackNo = "", cover = "";
        public int year;
        public double dur, bpm;
        public int stage;
        public boolean fav, ignored;
        /** Library only (bridge 2026-11-25): this song's artist is excluded (hidden from browse / search / shuffle). */
        public boolean hidden;
        /** Library only (bridge 2026-11-26): this song's artist is a favourite artist (2026-12-25: ANY of its artists). */
        public boolean favArtist;
        /** Library only (bridge 2026-12-25, 0.31.0): EVERY artist of the song, primary first ("ars"; an older bridge
         *  sends only "ar" = the primary). The browser lists the song under each of them. */
        public List<String> artists = new ArrayList<>();
        String hay;                                   // lowercase search text

        public String subtitle() {
            StringBuilder b = new StringBuilder(artist == null ? "" : artist);
            if (album != null && !album.isEmpty()) b.append(b.length() > 0 ? " · " : "").append(album);
            if (dur > 0) b.append(b.length() > 0 ? " · " : "").append(fmt(dur));
            if (bpm > 0) b.append(" · ").append(Math.round(bpm)).append(" bpm");
            return b.toString();
        }

        /** "length · bpm" only (the browser's track rows: artist + album are the levels above). */
        public String lengthBpm() {
            StringBuilder b = new StringBuilder();
            if (dur > 0) b.append(fmt(dur));
            if (bpm > 0) b.append(b.length() > 0 ? " · " : "").append(Math.round(bpm)).append(" bpm");
            return b.toString();
        }
    }

    public static final class Queue {
        public boolean running;
        public long rev, currentId = -1;
        public boolean paused;
        public final List<Song> items = new ArrayList<>();

        public int currentIndex() {
            for (int i = 0; i < items.size(); i++) if (items.get(i).id == currentId) return i;
            return -1;
        }

        public int indexOf(long id) {
            for (int i = 0; i < items.size(); i++) if (items.get(i).id == id) return i;
            return -1;
        }
    }

    public static final class Library {
        public long rev;
        public final Map<String, String> smbMap = new LinkedHashMap<>();
        public final List<Song> items = new ArrayList<>();
        /** Bridge 2026-11-25: artist names in display order (comrade's library.json decides); null = not sent. */
        public List<String> artistOrder;
        /** Bridge 2026-12-25: names (lowercase) of the favourite / excluded ARTISTS; null = an older bridge (then a
         *  song's own "fa" / "xa" flag decides, as before). */
        public java.util.Set<String> favArtists, exclArtists;
    }

    /** gzip (as published) or plain JSON bytes -> text. */
    public static String text(byte[] payload) throws IOException {
        if (payload.length > 1 && (payload[0] & 0xff) == 0x1f && (payload[1] & 0xff) == 0x8b) {
            try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(payload))) {
                ByteArrayOutputStream o = new ByteArrayOutputStream(payload.length * 6);
                byte[] buf = new byte[16384];
                for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
                return o.toString("UTF-8");
            }
        }
        return new String(payload, StandardCharsets.UTF_8);
    }

    static Song song(JSONObject o) {
        Song s = new Song();
        s.id = o.optLong("id", -1);
        s.src = o.optString("src", "");
        s.title = o.optString("t", "");
        s.artist = o.optString("a", "");
        s.album = o.optString("al", "");
        s.dur = o.optDouble("d", 0);
        s.bpm = o.optDouble("b", 0);
        s.stage = o.optInt("stage", 0);
        s.fav = o.optBoolean("fav", false);
        s.ignored = o.optBoolean("ign", false);
        s.hidden = o.optBoolean("xa", false);
        s.favArtist = o.optBoolean("fa", false);
        s.albumArtist = o.optString("ar", "");
        JSONArray ars = o.optJSONArray("ars");
        if (ars != null && ars.length() > 0) for (int i = 0; i < ars.length(); i++) s.artists.add(ars.optString(i, ""));
        else s.artists.add(s.albumArtist);
        s.year = o.optInt("y", 0);
        s.trackNo = o.optString("n", "");
        s.cover = o.optString("c", "");
        if (s.title.isEmpty()) {
            String n = s.src.substring(s.src.lastIndexOf('/') + 1);
            s.title = n.contains(".") ? n.substring(0, n.lastIndexOf('.')) : n;
        }
        s.hay = (s.title + " " + s.artist + " " + s.album).toLowerCase(Locale.ROOT);
        return s;
    }

    public static Queue parseQueue(byte[] payload) throws IOException {
        try { return parseQueue(new JSONObject(text(payload))); }
        catch (JSONException e) { throw new IOException("bad queue: " + e.getMessage(), e); }
    }

    private static Queue parseQueue(JSONObject j) throws JSONException {
        Queue q = new Queue();
        q.running = j.optBoolean("running", false);
        q.rev = j.optLong("rev", 0);
        q.currentId = j.isNull("current_id") ? -1 : j.optLong("current_id", -1);
        q.paused = j.optBoolean("paused", false);
        JSONArray a = j.optJSONArray("items");
        if (a != null) for (int i = 0; i < a.length(); i++) q.items.add(song(a.getJSONObject(i)));
        return q;
    }

    public static Library parseLibrary(byte[] payload) throws IOException {
        try { return parseLibrary(new JSONObject(text(payload))); }
        catch (JSONException e) { throw new IOException("bad library: " + e.getMessage(), e); }
    }

    private static Library parseLibrary(JSONObject j) throws JSONException {
        Library l = new Library();
        l.rev = j.optLong("rev", 0);
        JSONObject m = j.optJSONObject("smb_map");
        if (m != null) for (Iterator<String> it = m.keys(); it.hasNext(); ) { String k = it.next(); l.smbMap.put(k, m.getString(k)); }
        JSONArray a = j.optJSONArray("items");
        if (a != null) for (int i = 0; i < a.length(); i++) l.items.add(song(a.getJSONObject(i)));
        JSONArray o = j.optJSONArray("artist_order");
        if (o != null) { l.artistOrder = new ArrayList<>(); for (int i = 0; i < o.length(); i++) l.artistOrder.add(o.getString(i)); }
        l.favArtists = names(j.optJSONArray("fav_artists"));
        l.exclArtists = names(j.optJSONArray("x_artists"));
        return l;
    }

    private static java.util.Set<String> names(JSONArray a) {
        if (a == null) return null;
        java.util.Set<String> out = new java.util.HashSet<>();
        for (int i = 0; i < a.length(); i++) out.add(a.optString(i, "").toLowerCase(Locale.ROOT));
        return out;
    }

    // ---- Artist -> Album -> Track browser (2026-11-22, like the phone's own Music browser) ----
    public static final String UNKNOWN = "Unknown", SINGLES = "Singles / other";

    public static final class Album {
        public String name = "";             // "" = the artist's songs without an album ("Singles / other")
        public int year;                     // earliest year of its songs, 0 = unknown
        public String cover = "";
        public final List<Song> tracks = new ArrayList<>();
        public Artist artist;                // set by browse()
        public boolean singles() { return name.isEmpty(); }
        public String title() { return singles() ? SINGLES : name; }
    }

    public static final class Artist {
        public String name = "";             // "" = unknown
        public String cover = "";            // = the first album's cover (like the local browser's artist folders)
        public final List<Album> albums = new ArrayList<>();
        public int songs;
        /** A favourite artist (0.27.0): the bridge lists these first; all its songs are in the favourites shuffle. */
        public boolean fav;
        public String title() { return name.isEmpty() ? UNKNOWN : name; }

        /** Everything in browse order: albums by year, then the singles. */
        public List<Song> allTracks() {
            List<Song> out = new ArrayList<>();
            for (Album a : albums) out.addAll(a.tracks);
            return out;
        }
    }

    /**
     * Group the library: artist (case-insensitive, "Unknown" last) -> albums by year (unknown year after dated ones,
     * then by name; "Singles / other" last) -> tracks by track number (A1 < A2 < B1; no number after numbered,
     * then by title).
     */
    public static List<Artist> browse(List<Song> items) { return browse(items, false); }

    public static List<Artist> browse(List<Song> items, boolean hidden) { return browse(items, hidden, null, null); }

    /**
     * The same grouping over only the songs of excluded artists (hidden = true) or only the others (false). A song is
     * listed under EVERY artist it has (0.31.0, {@link Song#artists}). {@code favs} / {@code excl}: the library's
     * favourite / excluded artist names (lowercase); null = an older bridge (song flags decide). With {@code excl},
     * the hidden view lists only the excluded artists themselves (not their partners on a shared song).
     */
    public static List<Artist> browse(List<Song> items, boolean hidden, java.util.Set<String> favs, java.util.Set<String> excl) {
        Map<String, Artist> artists = new LinkedHashMap<>();
        Map<String, Map<String, Album>> albums = new LinkedHashMap<>();
        for (Song s : items) {
            if (hidden ? !s.hidden : (s.hidden || s.ignored)) continue;   // main view: no excluded artist, no thumbs-down song
            List<String> names = s.artists.isEmpty() ? java.util.Collections.singletonList(s.albumArtist) : s.artists;
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (String name : names) {
                String ak = name.toLowerCase(Locale.ROOT);
                if (!seen.add(ak) || hidden && excl != null && !excl.contains(ak)) continue;
                Artist a = artists.get(ak);
                if (a == null) { a = new Artist(); a.name = name; artists.put(ak, a); albums.put(ak, new LinkedHashMap<>()); }
                a.songs++;
                if (favs != null ? favs.contains(ak) : s.favArtist) a.fav = true;
                String alk = s.album == null ? "" : s.album.toLowerCase(Locale.ROOT);
                Album al = albums.get(ak).get(alk);
                if (al == null) { al = new Album(); al.name = s.album == null ? "" : s.album; albums.get(ak).put(alk, al); }
                al.tracks.add(s);
                if (s.year > 0 && (al.year == 0 || s.year < al.year)) al.year = s.year;
            }
        }
        List<Artist> out = new ArrayList<>(artists.values());
        for (Artist a : out) {
            a.albums.addAll(albums.get(a.name.toLowerCase(Locale.ROOT)).values());
            a.albums.sort((x, y) -> {
                if (x.singles() != y.singles()) return x.singles() ? 1 : -1;
                if (x.year != y.year) return x.year == 0 ? 1 : y.year == 0 ? -1 : Integer.compare(x.year, y.year);
                return x.name.compareToIgnoreCase(y.name);
            });
            for (Album al : a.albums) {
                al.artist = a;
                al.tracks.sort((x, y) -> {
                    int c = compareTrackNo(x.trackNo, y.trackNo);
                    return c != 0 ? c : x.title.compareToIgnoreCase(y.title);
                });
                for (Song s : al.tracks) if (!s.cover.isEmpty()) { al.cover = s.cover; break; }
                if (a.cover.isEmpty()) a.cover = al.cover;
            }
        }
        out.sort((x, y) -> {
            if (x.name.isEmpty() != y.name.isEmpty()) return x.name.isEmpty() ? 1 : -1;
            if ((x.songs == 1) != (y.songs == 1)) return x.songs == 1 ? 1 : -1;      // one-song artists after the rest (0.26.1)
            return x.name.compareToIgnoreCase(y.name);
        });
        return out;
    }

    /**
     * The artist list as comrade wants it shown (0.26.2): follow {@code order} (names, case-insensitive); an artist
     * not in it is left out of the list (search still finds it). order == null -> the list as browse() sorted it.
     */
    public static List<Artist> ordered(List<Artist> artists, List<String> order) {
        if (order == null) return new ArrayList<>(artists);
        Map<String, Artist> by = new LinkedHashMap<>();
        for (Artist a : artists) by.put(a.name.toLowerCase(Locale.ROOT), a);
        List<Artist> out = new ArrayList<>();
        for (String n : order) { Artist a = by.remove(n.toLowerCase(Locale.ROOT)); if (a != null) out.add(a); }
        return out;
    }

    /** Thumbs-down songs (the desktop's per-song exclude) whose artist is not excluded as a whole, by artist, title. */
    public static List<Song> thumbsDown(List<Song> items) {
        List<Song> out = new ArrayList<>();
        for (Song s : items) if (s.ignored && !s.hidden) out.add(s);
        out.sort((x, y) -> {
            int c = x.artist.compareToIgnoreCase(y.artist);
            return c != 0 ? c : x.title.compareToIgnoreCase(y.title);
        });
        return out;
    }

    /** "2" < "10"; "A1" < "A2" < "B1"; "" after any number. */
    static int compareTrackNo(String a, String b) {
        long ka = trackKey(a), kb = trackKey(b);
        return Long.compare(ka, kb);
    }

    static long trackKey(String n) {
        if (n == null) return Long.MAX_VALUE;
        n = n.trim();
        int i = 0;
        long side = 0;
        while (i < n.length() && Character.isLetter(n.charAt(i))) { side = side * 32 + (Character.toUpperCase(n.charAt(i)) - 'A' + 1); i++; }
        int j = i;
        while (j < n.length() && Character.isDigit(n.charAt(j))) j++;
        if (j == i) return Long.MAX_VALUE;
        long num;
        try { num = Long.parseLong(n.substring(i, j)); } catch (NumberFormatException e) { return Long.MAX_VALUE; }
        return side * 100_000L + Math.min(num, 99_999L);
    }

    /** A track tap: that track, then the rest of its album (singles: just the track). */
    public static List<Song> fromTrack(Album al, Song s) {
        List<Song> out = new ArrayList<>();
        int i = al == null || al.singles() ? -1 : al.tracks.indexOf(s);
        if (i < 0) { out.add(s); return out; }
        out.addAll(al.tracks.subList(i, al.tracks.size()));
        return out;
    }

    /** Every word of the query in title/artist/album (any order, case-insensitive). Empty query = all. */
    public static List<Song> filter(List<Song> all, String query) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return new ArrayList<>(all);
        String[] words = q.split("\\s+");
        List<Song> out = new ArrayList<>();
        outer:
        for (Song s : all) {
            if (s.hidden || s.ignored) continue;
            for (String w : words) if (!s.hay.contains(w)) continue outer;
            out.add(s);
        }
        return out;
    }

    /**
     * Search results in browse form (2026-11-25): matching ARTISTS (every word in the name), then ALBUMS (every word in
     * "artist album"; so an artist query lists all of that artist's albums), then the matching songs. Artists and
     * albums keep their play buttons. {@code counts} (length 3, may be null) receives artists / albums / songs.
     */
    public static List<Object> search(List<Artist> artists, List<Song> all, String query, int[] counts) {
        List<Object> out = new ArrayList<>();
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return out;
        String[] words = q.split("\\s+");
        List<Album> albums = new ArrayList<>();
        for (Artist a : artists) {
            String an = a.title().toLowerCase(Locale.ROOT);
            if (hasAll(an, words)) out.add(a);
            for (Album al : a.albums) if (!al.singles() && hasAll(an + " " + al.name.toLowerCase(Locale.ROOT), words)) albums.add(al);
        }
        int na = out.size();
        out.addAll(albums);
        List<Song> songs = filter(all, query);
        out.addAll(songs);
        if (counts != null && counts.length >= 3) { counts[0] = na; counts[1] = albums.size(); counts[2] = songs.size(); }
        return out;
    }

    private static boolean hasAll(String hay, String[] words) {
        for (String w : words) if (!hay.contains(w)) return false;
        return true;
    }

    /**
     * Desktop path -> what the phone plays ("play here"): the longest matching smb_map prefix, the rest
     * percent-encoded per path segment (spaces, quotes, '%' and '#' in file names). null = not on a share.
     */
    public static String smbUrl(String src, Map<String, String> map) {
        String best = null;
        for (String k : map.keySet()) if (src.startsWith(k) && (best == null || k.length() > best.length())) best = k;
        if (best == null) return null;
        String rest = src.substring(best.length());
        StringBuilder b = new StringBuilder(map.get(best));
        String[] segs = rest.split("/", -1);
        for (int i = 0; i < segs.length; i++) {
            if (i > 0) b.append('/');
            b.append(enc(segs[i]));
        }
        return b.toString();
    }

    static String enc(String seg) {
        try {
            return URLEncoder.encode(seg, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new AssertionError(e);
        }
    }

    public static String fmt(double s) {
        if (!(s > 0)) s = 0;
        long t = (long) s, hh = t / 3600, mm = t / 60 % 60, ss = t % 60;
        return hh > 0 ? String.format(Locale.ROOT, "%d:%02d:%02d", hh, mm, ss) : String.format(Locale.ROOT, "%d:%02d", mm, ss);
    }

    // ---- commands (cybersyn/comrade/music/cmd) ----
    public static String cmdJump(long id) { return cmd("jump", "id", id); }
    public static String cmdRemove(long id) { return cmd("remove", "id", id); }
    /** Move entry {@code id} to just before {@code beforeId}; beforeId < 0 = to the end. */
    public static String cmdMove(long id, long beforeId) {
        return cmd("move", "id", id, "before_id", beforeId < 0 ? JSONObject.NULL : (Object) beforeId);
    }
    public static String cmdAdd(String src, String where) { return cmd("add", "src", src, "where", where); }
    /** Stack songs into the desktop queue in this order (after what was stacked before, then the shuffle goes on). */
    public static String cmdStack(List<Song> songs) {
        JSONArray a = new JSONArray();
        for (Song s : songs) a.put(s.src);
        return cmd("stack", "srcs", a);
    }
    /** Ask the bridge for cover thumbnails; they arrive on cover/<id>. */
    public static String cmdCovers(List<String> ids) { return cmd("covers", "ids", new JSONArray(ids)); }
    public static String cmdFav(String src) { return cmd("fav", "src", src); }
    /** Toggle the desktop's thumbs-down on a song (never shuffled; same marker as shader-music thumb-down). */
    public static String cmdIgnore(String src) { return cmd("ignore", "src", src); }
    /** Hide (on) / bring back an artist: out of the library view, the running queue and every new desktop shuffle. */
    public static String cmdArtistExclude(String name, boolean on) { return cmd("artist_exclude", "name", name, "on", on); }
    /** Show artist {@code name} as {@code to}; an existing artist's name merges the two; "" = automatic name again. */
    /** Favourite (on) / un-favourite a whole artist: first in the list, all its songs in the favourites shuffle. */
    public static String cmdArtistFav(String name, boolean on) { return cmd("artist_fav", "name", name, "on", on); }
    public static String cmdArtistRename(String name, String to) { return cmd("artist_rename", "name", name, "to", to); }
    public static String cmdStart(boolean favs) { return cmd("start", "list", favs ? "favs" : "all"); }

    /** {"op": op, k1: v1, ...}. */
    public static String cmd(String op, Object... kv) {
        try {
            JSONObject o = new JSONObject().put("op", op);
            for (int i = 0; i + 1 < kv.length; i += 2) o.put((String) kv[i], kv[i + 1]);
            return o.toString();
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
    }
}
