package com.termux.window.player;

import android.app.Activity;
import android.os.Bundle;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowManager;

/** Shows video: lends its Surface to PlayerService (which owns mpv). Task 1: bare full-screen surface. */
public class PlayerActivity extends Activity implements SurfaceHolder.Callback {
    private static PlayerActivity shown;

    static void finishIfShown() { if (shown != null) shown.finish(); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        SurfaceView sv = new SurfaceView(this);
        sv.getHolder().addCallback(this);
        setContentView(sv);
        shown = this;
    }

    @Override protected void onDestroy() { if (shown == this) shown = null; super.onDestroy(); }

    @Override public void surfaceCreated(SurfaceHolder h) {
        PlayerService s = PlayerService.get();
        if (s != null) s.onSurfaceReady(h.getSurface());
    }

    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {}

    @Override public void surfaceDestroyed(SurfaceHolder h) {
        PlayerService s = PlayerService.get();
        if (s != null) s.onSurfaceGone();
    }
}
