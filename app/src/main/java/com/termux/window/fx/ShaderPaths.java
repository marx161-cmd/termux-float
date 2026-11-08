// SPDX-License-Identifier: GPL-3.0-only
// Copied from termux-app (com.termux.app.shader.ShaderPaths) for the Float player, scope.md 2026-11-08.

package com.termux.window.fx;

import android.content.Context;

import java.io.File;

/** Where the player's AGSL files live: Termux home, edited and hot-reloaded from a terminal (like ~/shaders/termux). */
public final class ShaderPaths {
    public static final File PLAYER_DIR = new File("/data/data/com.termux/files/home/shaders/player");
    /** Beat maps synced by beatmaps-sync-pixel for qs-shader-live; read-only here. */
    public static final File QS_DIR = new File("/data/local/tmp/qs_shader");

    public static final String MENU_FILE = "menu.agsl";

    private ShaderPaths() {}

    public static File dir(Context ctx) {
        if (PLAYER_DIR.isDirectory() && PLAYER_DIR.canRead()) return PLAYER_DIR;
        File f = new File(ctx.getApplicationContext().getFilesDir(), "shaders");
        //noinspection ResultOfMethodCallIgnored
        f.mkdirs();
        return f;
    }

    public static File status(Context ctx, String name) { return new File(dir(ctx), name); }
}
