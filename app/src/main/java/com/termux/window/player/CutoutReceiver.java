package com.termux.window.player;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Camera-cutout swipe RIGHT (shaderfx CutoutHook, SystemUI, 2026-11-12): drop the video down / stash it (warm).
 * Nothing loaded or music only: pull the controls shelf out (browser = start something). Swipe LEFT = Guake Termux.
 */
public class CutoutReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        PlayerService s = PlayerService.get();
        if (s != null && s.hasFile()) { if (s.videoAspect() > 0) s.toggleVideo(); }   // video: only pop it in/out
        else PlayerControls.get(c).openFromEdge();                                     // nothing loaded: the shelf
    }
}
