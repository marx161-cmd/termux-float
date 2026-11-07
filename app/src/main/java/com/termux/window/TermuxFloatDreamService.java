package com.termux.window;

import android.service.dreams.DreamService;

/**
 * Screensaver hook, kept on purpose (scope.md 2026-11-07): the old terminal screensaver never worked; later goal is
 * screensaver video playback through the same mpv service. Until then it ends immediately.
 */
public class TermuxFloatDreamService extends DreamService {
    @Override
    public void onAttachedToWindow() {
        super.onAttachedToWindow();
        finish();
    }
}
