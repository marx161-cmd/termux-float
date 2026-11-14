package com.termux.window.remote;

import org.json.JSONArray;
import org.json.JSONObject;

/** cybersyn-relay's `cybersyn/comrade/media/status` JSON -> what the comrade card shows. Pure, JVM-testable. */
public final class RelayStatus {
    public static final class Snapshot {
        public String title, artist, album, artHash;
        public String name;                    // MPRIS player name on comrade ("mpv", "firefox.instance_...")
        public int volume = -1;                // that player's own volume 0..100, -1 = not reported
        public long lengthMs, posMs;
        public boolean playing, canPlay, canPause, canSeek, canNext, canPrev;
        public Boolean thumbUp, thumbDown;     // null = not offered (only local file:// tracks on comrade)

        /** Equal as far as the card is concerned (position excluded: PlaybackState extrapolates it). */
        public boolean sameShownAs(Snapshot o) {
            return o != null && eq(title, o.title) && eq(artist, o.artist) && eq(album, o.album) && eq(artHash, o.artHash)
                    && lengthMs == o.lengthMs && playing == o.playing && canPlay == o.canPlay && canPause == o.canPause
                    && canSeek == o.canSeek && canNext == o.canNext && canPrev == o.canPrev
                    && eq(thumbUp, o.thumbUp) && eq(thumbDown, o.thumbDown);
        }
    }

    private RelayStatus() {}

    /** The playing player, else the first; null when there is none or the payload is broken. */
    public static Snapshot parse(String json) {
        try {
            JSONArray players = new JSONObject(json).optJSONArray("players");
            if (players == null || players.length() == 0) return null;
            JSONObject p = players.getJSONObject(0);
            for (int i = 0; i < players.length(); i++)
                if (players.getJSONObject(i).optBoolean("is_playing", false)) { p = players.getJSONObject(i); break; }
            Snapshot s = new Snapshot();
            s.name = str(p, "name");
            s.volume = p.has("volume") ? p.optInt("volume", -1) : -1;
            s.title = str(p, "title");
            s.artist = str(p, "artist");
            s.album = str(p, "album");
            s.lengthMs = p.optLong("length_ms", 0);
            s.posMs = p.optLong("position_ms", 0);
            s.playing = p.optBoolean("is_playing", false);
            s.canPlay = p.optBoolean("can_play", true);
            s.canPause = p.optBoolean("can_pause", true);
            s.canNext = p.optBoolean("can_go_next", true);
            s.canPrev = p.optBoolean("can_go_previous", true);
            s.canSeek = p.optBoolean("can_seek", s.lengthMs > 0);
            s.thumbUp = p.has("thumb_up") ? p.optBoolean("thumb_up") : null;
            s.thumbDown = p.has("thumb_down") ? p.optBoolean("thumb_down") : null;
            s.artHash = p.optBoolean("album_art_ready", false) ? str(p, "album_art_hash") : null;
            return s;
        } catch (Exception e) {
            return null;
        }
    }

    private static String str(JSONObject o, String k) { return o.has(k) && !o.isNull(k) ? o.optString(k) : null; }

    private static boolean eq(Object a, Object b) { return a == null ? b == null : a.equals(b); }
}
