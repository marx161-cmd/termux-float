package com.termux.window.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * The video as a Guake-style overlay window (user 2026-11-12): docked under the status bar, exactly the size of the
 * picture, on top of whatever app is in use; touches outside it go to that app. Owned by PlayerService, no activity,
 * no activity while full size. Gestures as in the old player screen (PlayerGestures); pinch-in / PiP button = native
 * PiP via PlayerActivity (unchanged), expanding the PiP comes back here.
 * Main thread only.
 */
final class VideoOverlay implements SurfaceHolder.Callback, PlayerService.Listener {
    private static final String PREFS = "player", KEY_SLIDE = "video_slide_px";
    private final PlayerService svc;
    private final WindowManager wm;
    private final FrameLayout root;
    private final SurfaceView surface;
    private final TextView hint;
    private final GlitchView glitch;
    private final WindowManager.LayoutParams lp;
    private final float density;
    private boolean added, stashed;
    private static final long WARM_MS = 2 * 60 * 1000;     // stashed this long -> decoder off (hide)
    private final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable coolDown = () -> { L("stashed " + WARM_MS / 1000 + " s -> decoder off"); hide(); };
    private double aspect;
    private float zoom = 1f, laidOut = 1f;      // zoom (left drag) as laid out
    private int slide;                           // px below the status-bar dock (right drag; < 0 = up off screen), remembered
    private static final int PEEK_DP = 48;       // slid up out of the way: this much stays visible
    private boolean landscape;                   // twist: forced landscape

    VideoOverlay(PlayerService s) {
        svc = s;
        Context c = s;
        wm = c.getSystemService(WindowManager.class);
        density = c.getResources().getDisplayMetrics().density;
        slide = prefs().getInt(KEY_SLIDE, 0);
        root = new FrameLayout(c);
        // transparent: a black background showed as a black box before the first video frame (2026-11-12)
        surface = new SurfaceView(c);
        surface.getHolder().addCallback(this);
        surface.setId(com.termux.window.R.id.player_surface);
        root.addView(surface, new FrameLayout.LayoutParams(1, 1, Gravity.CENTER));
        hint = new TextView(c);
        hint.setTextColor(com.termux.window.skin.CutPanel.TEAL);
        hint.setTypeface(com.termux.window.skin.Skin.font());
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        hint.setShadowLayer(8, 0, 0, 0xCC000000);
        hint.setVisibility(View.GONE);
        FrameLayout.LayoutParams hl = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        root.addView(hint, hl);
        glitch = new GlitchView(c);                  // Guake-style beam on drop-down / pull-up
        root.addView(glitch, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.setOnTouchListener(new PlayerGestures(root, gestures()));
        lp = new WindowManager.LayoutParams(1, 1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                        // may sit mostly ABOVE the screen (slid up out of the way, a strip stays to pull it back)
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.setTitle("FloatVideo");
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
    }

    private static void L(String m) { Log.i(PlayerService.TAG, "overlay: " + m); }
    private SharedPreferences prefs() { return svc.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    /** Visible (a warm stash counts as hidden). */
    boolean isShown() { return added && !stashed && !closing; }

    /** Drop the video down (needs a known video aspect). */
    void show() {
        aspect = svc.videoAspect();
        if (added && closing) { glitch.cancel(); closing = false; surface.setClipBounds(null); }   // re-opened mid-vanish
        if (added && stashed) { unstash(); return; }
        if (added || aspect <= 0) return;
        layout();
        surface.setClipBounds(new Rect(0, 0, 0, 0));         // hidden until the static peaks
        try { wm.addView(root, lp); added = true; L("shown"); }
        catch (RuntimeException e) { L("refused: " + e); surface.setClipBounds(null); return; }
        PlayerControls.raise();                      // the shelf tab stays reachable above the video (0.24.0)
        appear();

        svc.setUi(this);
        svc.onScreenShown();
    }

    /** Take the video away: the surface goes, mpv drops to audio only. */
    void hide() {
        glitch.cancel();
        h.removeCallbacks(coolDown);
        stashed = false;
        lp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        lp.flags |= WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
        if (!added) return;
        svc.clearUi(this);
        if (landscape) { landscape = false; lp.screenOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED; }
        try { wm.removeViewImmediate(root); } catch (RuntimeException ignored) {}
        added = false;
        svc.onScreenGone();
        L("hidden");
    }

    void toggle() { if (isShown() && !closing) stash(); else show(); }

    /**
     * Warm stash: keep the window + surface, shrink it to 1 px above the screen. The hardware decoder keeps writing
     * into it (cheap, nothing drawn by mpv with mediacodec_embed), so coming back is instant - no decoder restart,
     * no seek. After WARM_MS the decoder is switched off after all (hide()).
     */
    void stash() {
        if (!added || stashed || closing) return;
        closing = true;
        surface.setClipBounds(new Rect(0, 0, 0, 0));         // gone at once (surface + decoder stay alive)
        glitch.dissolve(() -> { closing = false; stashNow(); });   // then the afterglow dissolves
    }

    private boolean closing;

    /** Static builds up where the video goes, then the video snaps in (the reverse of the vanish). */
    private void appear() { root.post(() -> glitch.materialize(() -> surface.setClipBounds(null))); }

    private void stashNow() {
        if (!added || stashed) return;
        stashed = true;
        surface.setClipBounds(null);
        FrameLayout.LayoutParams sl = (FrameLayout.LayoutParams) surface.getLayoutParams();
        sl.width = 1; sl.height = 1; surface.setLayoutParams(sl);
        lp.width = 1; lp.height = 1; lp.y = -100;
        lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        lp.flags &= ~WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;      // the screen may sleep again
        try { wm.updateViewLayout(root, lp); } catch (RuntimeException ignored) {}
        h.postDelayed(coolDown, WARM_MS);
        L("stashed (warm)");
    }

    private void unstash() {
        h.removeCallbacks(coolDown);
        stashed = false;
        lp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        lp.flags |= WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
        surface.setClipBounds(new Rect(0, 0, 0, 0));         // hidden until the static peaks
        layout();
        try { wm.updateViewLayout(root, lp); } catch (RuntimeException ignored) {}
        appear();

        L("unstashed");
    }

    @Override public void onVideoAspect(double a) {
        aspect = a;
        if (a <= 0) { hide(); return; }          // music: no video window
        relayout();                              // (no-op while stashed; unstash lays out)
    }

    /** Rotation / size change. */
    void relayout() { if (added && !stashed) { layout(); try { wm.updateViewLayout(root, lp); } catch (RuntimeException ignored) {} } }

    private Rect screen() { return wm.getCurrentWindowMetrics().getBounds(); }
    private int statusTop() {
        return wm.getCurrentWindowMetrics().getWindowInsets().getInsets(WindowInsets.Type.statusBars()).top;
    }

    /** Window = the picture's rect (fit the width, else the height), x zoom; docked under the status bar + slide. */
    private void layout() {
        Rect b = screen();
        int W = b.width(), H = b.height(), top = landscape ? 0 : statusTop(), avail = H - top;
        if (aspect <= 0 || W == 0) return;
        int w = W, h = (int) Math.round(W / aspect);
        if (h > avail) { h = avail; w = (int) Math.round(avail * aspect); }
        w = Math.max(1, Math.round(w * laidOut)); h = Math.max(1, Math.round(h * laidOut));
        FrameLayout.LayoutParams sl = (FrameLayout.LayoutParams) surface.getLayoutParams();
        if (sl.width != w || sl.height != h) { sl.width = w; sl.height = h; surface.setLayoutParams(sl); }
        lp.width = Math.min(W, w);
        lp.height = Math.min(avail, h);
        lp.y = clampY(top + slide, H);
    }

    /** From "all but a strip above the screen" down to the bottom edge. */
    private int clampY(int y, int H) {
        int peek = Math.min(lp.height, Math.round(PEEK_DP * density));
        return Math.max(peek - lp.height, Math.min(H - lp.height, y));
    }

    private void moveTo(int y) {
        Rect b = screen();
        lp.y = clampY(y, b.height());
        try { wm.updateViewLayout(root, lp); } catch (RuntimeException ignored) {}
    }

    // ---- surface -> mpv ----
    @Override public void surfaceCreated(SurfaceHolder h) { L("surfaceCreated " + h.getSurfaceFrame()); svc.onSurfaceReady(h.getSurface()); }
    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {}
    @Override public void surfaceDestroyed(SurfaceHolder h) { L("surfaceDestroyed"); svc.onSurfaceGone(h.getSurface()); }

    // ---- gestures ----
    private PlayerGestures.Host gestures() {
        return new PlayerGestures.Host() {
            private int slideStartY = -1;
            @Override public boolean hasVideo() { return aspect > 0; }
            @Override public void toggleMenu() { PlayerControls.get(svc).toggle(); }
            @Override public void togglePause() { svc.togglePause(); }
            @Override public double scrubStart() { return svc.duration() > 0 ? svc.position() : -1; }
            @Override public void scrubTo(double t, boolean exact) { svc.scrubTo(t, exact); }
            @Override public double duration() { return svc.duration(); }
            @Override public float zoom() { return zoom; }
            @Override public void setVideoScale(float z, float p, float r) {
                zoom = z;
                float v = z * p / laidOut;
                surface.setScaleX(v); surface.setScaleY(v); surface.setRotation(r);
            }
            @Override public void commitScale() {
                laidOut = zoom;
                surface.setScaleX(1); surface.setScaleY(1); surface.setRotation(0);
                relayout();
            }
            @Override public void enterPip() {            // pinch in = native PiP from where the video is (as before)
                surface.setScaleX(1); surface.setScaleY(1); surface.setRotation(0);
                Rect b = screen();
                int x = (b.width() - lp.width) / 2;
                L("pinch -> PiP");
                svc.videoToPip(new Rect(x, lp.y, x + lp.width, lp.y + lp.height));
            }
            @Override public void openShelf() { PlayerControls.get(svc).openFromEdge(); }
            @Override public void slideBy(float dy) {
                if (slideStartY < 0) slideStartY = lp.y;
                moveTo(Math.round(slideStartY + dy));
            }
            @Override public void commitSlide() {
                slideStartY = -1;
                slide = lp.y - (landscape ? 0 : statusTop());
                prefs().edit().putInt(KEY_SLIDE, slide).apply();
            }
            @Override public void toggleOrientation() {
                landscape = !landscape;
                lp.screenOrientation = landscape ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
                zoom = 1f; laidOut = 1f;
                relayout();
                L("twist -> " + (landscape ? "landscape" : "portrait"));
            }
            @Override public void hint(String t) {
                if (t == null) hint.setVisibility(View.GONE);
                else {
                    if (hint.getVisibility() != View.VISIBLE) PlayerControls.get(svc).burst(180);
                    hint.setText(t); hint.setVisibility(View.VISIBLE);
                }
            }
            @Override public int topRightZoneBottom() { return Math.round(120 * density); }
        };
    }
}
