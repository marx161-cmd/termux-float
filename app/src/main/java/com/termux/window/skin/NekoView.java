package com.termux.window.skin;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.util.Log;
import android.view.View;

import org.json.JSONObject;

import java.io.File;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;

/**
 * The Termux pet neko in the player (scope 2026-11-08): same sheets as Termux's pets
 * (`~/.termux/pets/<slug>_atlas.png` + `_index.txt` + `_map.json`, made by shaderfx/tools/aneko_atlas.py), drawn
 * pixel-sharp. Modes map to the sheet's slots (RUN_R1/2, SLEEP1/2, ...). Invisible if the sheet is missing.
 */
public final class NekoView extends View {
    public enum Mode { SIT, SLEEP, RUN_R, RUN_L, YAWN, SCRATCH }

    static final File PETS = new File("/data/data/com.termux/files/home/.termux/pets");
    private static final Map<String, Sheet> SHEETS = new HashMap<>();

    private final Sheet sheet;
    private final Paint paint = new Paint();
    private final Rect src = new Rect(), dst = new Rect();
    private Mode mode = Mode.SIT;
    private int tick;
    private boolean animating;

    public NekoView(Context c, String slug, int sizeDp) {
        super(c);
        sheet = sheet(slug);
        paint.setFilterBitmap(false);                     // pixel art
        int px = Math.round(sizeDp * c.getResources().getDisplayMetrics().density);
        setMinimumWidth(px); setMinimumHeight(px);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    public boolean available() { return sheet != null; }

    public void setMode(Mode m) { if (m != mode) { mode = m; tick = 0; invalidate(); } }

    @Override protected void onMeasure(int w, int h) {
        setMeasuredDimension(resolveSize(getSuggestedMinimumWidth(), w), resolveSize(getSuggestedMinimumHeight(), h));
    }

    @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); animating = true; postInvalidateDelayed(frameMs()); }
    @Override protected void onDetachedFromWindow() { animating = false; super.onDetachedFromWindow(); }

    private long frameMs() {
        switch (mode) { case RUN_R: case RUN_L: return 120; case SCRATCH: return 160; default: return 600; }
    }

    private String slot() {
        boolean b = (tick & 1) == 1;
        switch (mode) {
            case RUN_R: return b ? "RUN_R2" : "RUN_R1";
            case RUN_L: return b ? "RUN_L2" : "RUN_L1";
            case SLEEP: return b ? "SLEEP2" : "SLEEP1";
            case YAWN: return b ? "YAWN2" : "YAWN1";
            case SCRATCH: return b ? "SCRATCH2" : "SCRATCH1";
            default: return (tick % 8 == 7) ? "SIT2" : "SIT1";
        }
    }

    @Override protected void onDraw(Canvas c) {
        if (sheet == null) return;
        Integer idx = sheet.slots.get(slot());
        if (idx == null) idx = sheet.slots.getOrDefault("SIT1", 0);
        int col = idx % sheet.cols, row = idx / sheet.cols;
        src.set(col * sheet.cell, row * sheet.cell, (col + 1) * sheet.cell, (row + 1) * sheet.cell);
        int s = Math.min(getWidth(), getHeight());
        dst.set((getWidth() - s) / 2, getHeight() - s, (getWidth() + s) / 2, getHeight());
        c.drawBitmap(sheet.atlas, src, dst, paint);
        if (animating && isShown()) { tick++; postInvalidateDelayed(frameMs()); }
        else if (animating) postInvalidateDelayed(1000);
    }

    private static final class Sheet {
        Bitmap atlas;
        int cols, cell;
        final Map<String, Integer> slots = new HashMap<>();
    }

    /** Loaded once per process; null if the files are missing. */
    private static synchronized Sheet sheet(String slug) {
        if (SHEETS.containsKey(slug)) return SHEETS.get(slug);
        Sheet s = null;
        try {
            Sheet t = new Sheet();
            t.atlas = BitmapFactory.decodeFile(new File(PETS, slug + "_atlas.png").getPath());
            Map<String, Integer> frames = new HashMap<>();
            for (String l : new String(Files.readAllBytes(new File(PETS, slug + "_index.txt").toPath())).split("\n")) {
                if (l.startsWith("#")) {
                    for (String kv : l.substring(1).trim().split(" ")) {
                        if (kv.startsWith("cols=")) t.cols = Integer.parseInt(kv.substring(5));
                        else if (kv.startsWith("cell=")) t.cell = Integer.parseInt(kv.substring(5).split("x")[0]);
                    }
                } else if (!l.trim().isEmpty()) {
                    String[] p = l.trim().split(" ");
                    frames.put(p[0], Integer.parseInt(p[1]));
                }
            }
            JSONObject slots = new JSONObject(new String(Files.readAllBytes(new File(PETS, slug + "_map.json").toPath())))
                    .getJSONObject("slots");
            for (java.util.Iterator<String> it = slots.keys(); it.hasNext(); ) {
                String k = it.next();
                Integer i = frames.get(slots.getJSONObject(k).getString("frame"));
                if (i != null) t.slots.put(k, i);
            }
            if (t.atlas != null && t.cols > 0 && t.cell > 0) s = t;
        } catch (Exception e) {
            Log.w("FloatPlayer", "neko sheet " + slug + ": " + e);
        }
        SHEETS.put(slug, s);
        return s;
    }
}
