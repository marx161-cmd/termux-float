package com.termux.window.skin;

import android.graphics.Typeface;
import android.util.Log;

import java.io.File;

/** Player look (scope 2026-11-08): Storopia (the user's font, read from the system font dirs) + teal/red. */
public final class Skin {
    public static final String[] FONT_DIRS = {"/product/fonts", "/system/fonts"};
    public static final String FONT = "Storopia.ttf";
    private static Typeface font;

    private Skin() {}

    /** Storopia, or the system default if the file is gone. Only the player uses it; nothing system-wide. */
    public static Typeface font() {
        if (font == null) {
            for (String d : FONT_DIRS) {
                File f = new File(d, FONT);
                if (f.canRead()) {
                    try { font = Typeface.createFromFile(f); break; }
                    catch (RuntimeException e) { Log.w("FloatPlayer", "font " + f + ": " + e); }
                }
            }
            if (font == null) font = Typeface.DEFAULT;
        }
        return font;
    }

    /** Folder holding Storopia.ttf (for mpv's own text), or null. */
    public static String fontDir() {
        for (String d : FONT_DIRS) if (new File(d, FONT).canRead()) return d;
        return null;
    }
}
