package com.termux.window.player;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;

import com.termux.window.remote.MusicData;
import com.termux.window.remote.MusicLink;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Cover thumbnails for the comrade Library browser (2026-11-22). Memory LRU -> disk (app cache, by cover id, so each
 * cover crosses the network once) -> ask comrade's music-queue-bridge (cmd covers{ids}, answers on cover/<id> over
 * the same MQTT link). Requests are batched; an unanswered id is asked again after RETRY_MS. Main thread API.
 */
final class ComradeCovers {
    interface Done { void on(Bitmap b); }

    private static final long RETRY_MS = 15_000, BATCH_MS = 80;
    private final LruCache<String, Bitmap> mem = new LruCache<String, Bitmap>(12 << 20) {
        @Override protected int sizeOf(String k, Bitmap b) { return b.getByteCount(); }
    };
    private final Map<String, List<Done>> waiting = new HashMap<>();
    private final Map<String, Long> asked = new HashMap<>();
    private final List<String> batch = new ArrayList<>();
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final File dir;
    private final MusicLink link;

    ComradeCovers(Context c, MusicLink link) {
        dir = new File(c.getCacheDir(), "comrade-covers");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        this.link = link;
    }

    /** Calls d with the bitmap now (memory hit) or later (disk / network); never with null. */
    void load(String id, Done d) {
        if (id == null || id.isEmpty() || id.contains("/")) return;
        Bitmap hit = mem.get(id);
        if (hit != null) { d.on(hit); return; }
        List<Done> w = waiting.get(id);
        if (w != null) { w.add(d); maybeAsk(id); return; }
        w = new ArrayList<>();
        w.add(d);
        waiting.put(id, w);
        File f = new File(dir, id + ".jpg");
        io.execute(() -> {
            Bitmap b = f.isFile() ? BitmapFactory.decodeFile(f.getPath()) : null;
            main.post(() -> { if (b != null) deliver(id, b); else maybeAsk(id); });
        });
    }

    private void maybeAsk(String id) {
        Long t = asked.get(id);
        long now = android.os.SystemClock.uptimeMillis();
        if (t != null && now - t < RETRY_MS) return;
        asked.put(id, now);
        if (batch.isEmpty()) main.postDelayed(this::flush, BATCH_MS);
        batch.add(id);
    }

    private void flush() {
        if (batch.isEmpty()) return;
        link.send(MusicData.cmdCovers(new ArrayList<>(batch)));
        batch.clear();
    }

    /** From MusicLink (network thread): store on disk, decode, hand out. */
    void arrived(String id, byte[] jpeg) {
        if (id.contains("/") || jpeg == null || jpeg.length == 0) return;
        io.execute(() -> {
            File f = new File(dir, id + ".jpg"), tmp = new File(dir, id + ".tmp");
            try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(jpeg); }
            catch (java.io.IOException e) { return; }
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(f);
            Bitmap b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
            if (b != null) main.post(() -> deliver(id, b));
        });
    }

    private void deliver(String id, Bitmap b) {
        mem.put(id, b);
        asked.remove(id);
        List<Done> w = waiting.remove(id);
        if (w != null) for (Done d : w) d.on(b);
    }

    void close() {
        main.removeCallbacksAndMessages(null);
        io.shutdown();
    }
}
