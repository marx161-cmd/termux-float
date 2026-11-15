package com.termux.window.player;

import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Float's own mpv config folder in Termux's home (user 2026-11-14), editable from Termux:
 * ~/.config/float-mpv/{mpv.conf, scripts/, script-opts/, yt-dlp}. mpv.conf is seeded once (never overwritten); the yt-dlp
 * wrapper is rewritten on every start (it is Float's, not the user's).
 * The wrapper exists because mpv runs inside Float's process, not a Termux shell: yt-dlp needs Termux's PATH (deno/node
 * for YouTube's JS challenges, ffmpeg), HOME (cache) and TMPDIR.
 */
final class FloatMpvConfig {
    static final String HOME = "/data/data/com.termux/files/home", PREFIX = "/data/data/com.termux/files/usr";
    static final String DIR = HOME + "/.config/float-mpv", YTDL = "yt-dlp";   // mpv's ytdl hook looks for "yt-dlp" in the config folder first

    private FloatMpvConfig() {}

    /** The folder (created + seeded), or null when it can't be made (then mpv runs without a config, as before). */
    static String ensure(android.content.Context ctx) {
        try {
            File d = new File(DIR);
            new File(d, "scripts").mkdirs();
            new File(d, "script-opts").mkdirs();
            if (!d.isDirectory()) return null;
            File conf = new File(d, "mpv.conf");
            if (!conf.exists()) write(conf, MPV_CONF);
            // YouTube Music helper (2026-11-14), shipped in the APK, refreshed every start
            try (java.io.InputStream in = ctx.getAssets().open("ytm.py"); FileOutputStream o = new FileOutputStream(new File(d, "ytm.py"))) {
                byte[] buf = new byte[16384];
                for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
            }
            File w = new File(d, YTDL);
            write(w, WRAPPER);
            w.setExecutable(true, true);
            return DIR;
        } catch (Exception e) {
            Log.w(PlayerService.TAG, "mpv config folder: " + e);
            return null;
        }
    }

    private static void write(File f, String s) throws java.io.IOException {
        try (FileOutputStream o = new FileOutputStream(f)) { o.write(s.getBytes(StandardCharsets.UTF_8)); }
    }

    private static final String WRAPPER = "#!" + PREFIX + "/bin/sh\n"
            + "# Float's yt-dlp launcher (rewritten by Float on every player start - edit mpv.conf instead)\n"
            + "export HOME=" + HOME + " PREFIX=" + PREFIX + " TMPDIR=" + PREFIX + "/tmp\n"
            + "export PATH=" + PREFIX + "/bin:$PATH LANG=en_US.UTF-8\n"
            // the user's YouTube login (LibreWolf cookies pushed daily from comrade, 2026-11-14): Premium streams
            + "C=" + DIR + "/youtube-cookies.txt\n"
            + "[ -f \"$C\" ] && set -- --cookies \"$C\" \"$@\"\n"
            + "exec " + PREFIX + "/bin/yt-dlp \"$@\"\n";

    private static final String MPV_CONF = ""
            + "# Float player's own mpv config (not the terminal mpv's ~/.config/mpv).\n"
            + "# Read at every player start: after editing, close the player (shelf X) and open something again.\n"
            + "# Lua scripts go in scripts/, their settings in script-opts/<script>.conf.\n"
            + "#\n"
            + "# Float sets these itself - overriding them here can break the picture:\n"
            + "#   vo, gpu-context, opengl-es, hwdec, ao, idle, keep-open, input-ipc-server, log-file, vid\n"
            + "#\n"
            + "# Web links (shared from YouTube & co) go through yt-dlp. Quality is picked per link:\n"
            + "#   Wi-Fi = best available, mobile data = 1080p (short side). Examples to change it:\n"
            + "# ytdl-format=bv*[vcodec^=av01]+ba/bv*+ba/b      # prefer AV1\n";
}
