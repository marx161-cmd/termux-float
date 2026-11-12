package com.termux.window.player;

import android.content.Context;

/** Public handle for the permanent controls shelf tab (PlayerControls), put up by RemoteService at boot. */
public final class Shelf {
    private Shelf() {}
    public static void up(Context c) { PlayerControls.up(c); }
    public static void down() { PlayerControls.down(); }
}
