package com.termux.window.player;

import android.app.Activity;
import android.app.PictureInPictureParams;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.util.Rational;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.util.Log;
import android.widget.FrameLayout;

/**
 * Transparent full-screen player. Lends its SurfaceView to PlayerService (which owns mpv) and never owns
 * playback: finishing it or closing its PiP only removes the picture. The surface is sized to the video's
 * aspect inside the screen; everything else stays see-through. Small mode = native PiP (docked by the crDroid
 * STASH_TYPE_TOP patch).
 */
public class PlayerActivity extends Activity implements SurfaceHolder.Callback, PlayerService.Listener {
    static final String EXTRA_ENTER_PIP = "enter_pip";
    private static long lastRelaunch;
    private static PlayerActivity shown;
    private SurfaceView surfaceView;
    private FrameLayout root;
    private double aspect;
    private PlayerControls controls;
    private float zoom = 1f, pinch = 1f, rot;    // gestures: zoom (left drag) x live pinch, live twist
    private float laidOut = 1f;                  // size factor the surface is actually laid out at
    private android.widget.TextView hint;
    private static final String PREFS = "player", KEY_SLIDE = "video_slide_px";
    private int slide;                           // px below the top dock (right-half vertical drag), remembered
    private final PlayerControls.Host controlsHost = new PlayerControls.Host() {
        @Override public void onClose() { L("close button"); finish(); }      // audio continues
        @Override public void onPip() { if (aspect > 0 && Build.VERSION.SDK_INT >= 26) L("pip button -> " + enterPictureInPictureMode(pipParams())); }
    };

    /** Finished by the service (new mode / stop): not a user dismissing the PiP. */
    static void finishIfShown() { if (shown != null) { shown.handedBack = true; shown.finish(); } }
    static boolean isUp() { return shown != null && !shown.isFinishing(); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        root = new FrameLayout(this);
        root.setBackgroundColor(0x99000000);         // see-through + dim (music); cleared once a video aspect is known
        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().addCallback(this);
        surfaceView.setVisibility(View.GONE);        // shown once the video's aspect is known
        surfaceView.setId(com.termux.window.R.id.player_surface);
        // docked at the top (user 2026-11-12); layoutSurface() sets the top margin
        root.addView(surfaceView, new FrameLayout.LayoutParams(1, 1, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        slide = getSharedPreferences(PREFS, MODE_PRIVATE).getInt(KEY_SLIDE, 0);
        root.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) -> layoutSurface());
        controls = PlayerControls.get(this);         // permanent shelf overlay; we only bind while resumed full-size
        hint = new android.widget.TextView(this);
        hint.setTextColor(com.termux.window.skin.CutPanel.TEAL);
        hint.setTypeface(com.termux.window.skin.Skin.font());
        hint.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 22);
        hint.setShadowLayer(8, 0, 0, 0xCC000000);
        hint.setVisibility(View.GONE);
        FrameLayout.LayoutParams hl = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL | Gravity.TOP);
        hl.topMargin = Math.round(160 * getResources().getDisplayMetrics().density);
        root.addView(hint, hl);
        root.setOnTouchListener(new PlayerGestures(root, gestureHost()));
        controls.setVideo(false);                    // music layout until a video aspect arrives
        setContentView(root);
        shown = this;
        // the window is full-screen but see-through around the video: only the VIDEO takes touches, everything
        // else (e.g. the home screen's dock below a top-docked video) goes to the app behind (user 2026-11-12)
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL);
        // Android 15+: every activity gets an invisible "input sink" layer that swallows touches passing through a
        // translucent window (measured live 2026-11-12: sink touchable over the whole screen). Opt out (API 35).
        try {
            Activity.class.getMethod("setAllowPassThroughOnTouchOutside", boolean.class).invoke(this, true);
            L("input sink: pass-through allowed");
        } catch (Throwable t) { L("input sink: pass-through unavailable: " + t); }
        installTouchRegion();
    }

    private static void L(String m) { Log.i(PlayerService.TAG, "activity: " + m); }

    @Override protected void onResume() {
        super.onResume();
        L("resume");

        // Relaunched to be a PiP, but the launcher's home animation made it land full screen (real swipe,
        // 2026-11-07): enter PiP now that nothing is animating.
        if (getIntent().getBooleanExtra(EXTRA_ENTER_PIP, false)) {
            getIntent().removeExtra(EXTRA_ENTER_PIP);
            if (!isInPipCompat() && Build.VERSION.SDK_INT >= 26) {
                boolean ok = aspect > 0 && enterPictureInPictureMode(pipParams());
                L("resume -> enterPiP " + ok);
                if (!ok) backToOverlay();
            }
        } else if (!isInPipCompat()) backToOverlay();     // expanded from PiP (or opened full size): overlay
    }

    @Override protected void onNewIntent(android.content.Intent i) { super.onNewIntent(i); setIntent(i); }

    /**
     * Since 2026-11-12 the full-size video is PlayerService's overlay; this screen only exists as the native PiP.
     * Full size here (PiP expanded, or a launch that didn't land in PiP) = hand back to the overlay and go.
     */
    private boolean handedBack;
    private void backToOverlay() {
        if (handedBack || isFinishing()) return;
        handedBack = true;
        L("full size -> back to the overlay");
        finish();
        PlayerService s = PlayerService.get();
        if (s != null) new android.os.Handler(android.os.Looper.getMainLooper()).post(s::pipToOverlay);
    }
    private boolean pipRetry;

    @Override protected void onPause() {
        super.onPause();
        L("pause pip=" + isInPipCompat());
        controls.unbind(this);                       // PiP, home, browser: the tab stays, routing goes
        if (pipRetry && !isInPipCompat() && !isFinishing() && aspect > 0) {   // still allowed while pausing
            pipRetry = false;
            L("pause -> enterPiP retry " + enterPictureInPictureMode(pipParams()));
        }
    }

    @Override protected void onStart() {
        super.onStart();
        L("start pip=" + isInPipCompat());
        PlayerService s = PlayerService.get();
        if (s != null) { s.setUi(this); s.onScreenShown(); }
    }

    @Override protected void onStop() {
        super.onStop();
        controls.unbind(this);
        L("stop pip=" + isInPipCompat() + " finishing=" + isFinishing());
        // Pushed to the background WITHOUT PiP (gesture home via the launcher's FallbackSwipeHandler refuses PiP
        // requests, 2026-11-07): re-open straight into PiP. Not when the screen just turned off.
        // Guards (relaunch LOOP seen 2026-11-08 when the screen came on under the lock screen): never while locked,
        // at most once per 5 s; a relaunched player that is pushed back again without PiP stays audio-only.
        android.os.PowerManager pm = getSystemService(android.os.PowerManager.class);
        android.app.KeyguardManager km = getSystemService(android.app.KeyguardManager.class);
        long now = android.os.SystemClock.elapsedRealtime();
        if (false && !isFinishing() && !isInPipCompat() && aspect > 0 && pm.isInteractive() && !km.isKeyguardLocked()
                && now - lastRelaunch > 5000 && Build.VERSION.SDK_INT >= 33) {   // off: full size = overlay now
            lastRelaunch = now;
            PlayerService s0 = PlayerService.get();
            if (s0 != null) {
                L("left without PiP -> relaunch into PiP");
                s0.relaunchIntoPip(pipParams());
                finish();
            }
        }
        PlayerService s = PlayerService.get();
        if (s != null && (isFinishing() || !isInPipCompat())) { s.clearUi(this); s.onScreenGone(); }
    }

    @Override protected void onDestroy() {
        if (!handedBack && aspect > 0) { PlayerService ps = PlayerService.get(); if (ps != null) ps.onPipGone(); }
        // PiP swiped away: onStop ran while still "in PiP", so the service kept pointing here (crash 2026-11-12:
        // setPictureInPictureParams on a dead token from the next aspect update)
        PlayerService s = PlayerService.get();
        if (s != null) s.clearUi(this);
        controls.unbind(this);
        if (shown == this) shown = null;
        super.onDestroy();
    }

    // ---- video geometry ----
    @Override public void onVideoAspect(double a) {
        aspect = a;
        controls.setVideo(a > 0);
        // music: see-through with a dark dim (like Termux over the wallpaper); video: letterbox fully see-through
        root.setBackgroundColor(a > 0 ? 0 : 0x99000000);
        surfaceView.setVisibility(a > 0 ? View.VISIBLE : View.GONE);
        layoutSurface();
        root.requestLayout();                        // recompute the touch region (video rect) too
        updatePipParams();
    }

    /** Video top dock: below the status bar. */
    private int dockTop() {
        if (isInPipCompat() || Build.VERSION.SDK_INT < 30 || root.getRootWindowInsets() == null) return 0;
        return root.getRootWindowInsets().getInsets(android.view.WindowInsets.Type.statusBars()).top;
    }

    /** Top edge for a video of height h: docked below the status bar + slide, clamped; taller than the window = centred. */
    private int surfaceTop(int h) {
        int H = root.getHeight();
        if (isInPipCompat() || h >= H) return (H - h) / 2;
        return Math.max(0, Math.min(H - h, dockTop() + slide));
    }

    /** Largest rect with the video's aspect inside the window, docked at the top; x zoom (left drag) x pinch (live). */
    private void layoutSurface() {
        int W = root.getWidth(), H = root.getHeight();
        if (aspect <= 0 || W == 0 || H == 0) return;
        int w = W, h = (int) Math.round(W / aspect);
        if (h > H) { h = H; w = (int) Math.round(H * aspect); }
        // the surface is only resized here (gesture end / config change); live gestures are a view transform:
        // resizing on every finger move rebuilt mpv's output each time and stalled the decoder (ANR 2026-11-08)
        float f = isInPipCompat() ? 1f : laidOut;
        w = Math.max(1, Math.round(w * f)); h = Math.max(1, Math.round(h * f));
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) surfaceView.getLayoutParams();
        int top = surfaceTop(h);
        if (lp.width != w || lp.height != h || lp.topMargin != top) {
            lp.width = w; lp.height = h; lp.topMargin = top; surfaceView.setLayoutParams(lp);
        }
    }

    /**
     * Touchable region = the video rect (music screen / PiP: the whole window). Uses the hidden
     * ViewTreeObserver.OnComputeInternalInsetsListener (fine for this platform-signed system app) via reflection;
     * if that is unavailable the whole window stays touchable, as before.
     */
    private Rect lastTouchRect;

    private void installTouchRegion() {
        try {
            Class<?> lc = Class.forName("android.view.ViewTreeObserver$OnComputeInternalInsetsListener");
            Class<?> ic = Class.forName("android.view.ViewTreeObserver$InternalInsetsInfo");
            java.lang.reflect.Method setInsets = ic.getMethod("setTouchableInsets", int.class);
            java.lang.reflect.Field regionF = ic.getField("touchableRegion");
            int regionMode = ic.getField("TOUCHABLE_INSETS_REGION").getInt(null);
            Object listener = java.lang.reflect.Proxy.newProxyInstance(lc.getClassLoader(), new Class<?>[]{lc}, (p, m, a) -> {
                switch (m.getName()) {
                    case "onComputeInternalInsets": {
                        if (aspect > 0 && !isInPipCompat() && surfaceView.getWidth() > 0) {
                            int[] at = new int[2];
                            surfaceView.getLocationInWindow(at);
                            Rect r = new Rect(at[0], at[1], at[0] + surfaceView.getWidth(), at[1] + surfaceView.getHeight());
                            if (!r.intersect(0, 0, root.getWidth(), root.getHeight())) r.setEmpty();
                            ((android.graphics.Region) regionF.get(a[0])).set(r);
                            setInsets.invoke(a[0], regionMode);
                            if (!r.equals(lastTouchRect)) { lastTouchRect = r; L("touch region " + r.toShortString()); }
                        }
                        return null;
                    }
                    case "hashCode": return System.identityHashCode(p);
                    case "equals": return p == a[0];
                    case "toString": return "PlayerTouchRegion";
                }
                return null;
            });
            android.view.ViewTreeObserver vto = root.getViewTreeObserver();
            vto.getClass().getMethod("addOnComputeInternalInsetsListener", lc).invoke(vto, listener);
            L("touch region = video rect");
        } catch (Throwable t) {
            L("touch region unavailable, whole window touchable: " + t);
        }
    }

    // ---- PiP ----
    private PictureInPictureParams pipParams() {
        PictureInPictureParams.Builder b = new PictureInPictureParams.Builder();
        if (aspect > 0) {
            double a = Math.max(1 / 2.39, Math.min(2.39, aspect));     // Android's allowed PiP range
            b.setAspectRatio(new Rational((int) Math.round(a * 1000), 1000));
            if (surfaceView.getWidth() > 0) {
                Rect r = new Rect(); surfaceView.getGlobalVisibleRect(r); b.setSourceRectHint(r);
            }
        }
        // autoEnter is the path that works with gesture navigation (explicit requests are refused during the
        // launcher's swipe animation, 0/5 in tests 2026-11-07); explicit request + retry below are fallbacks.
        if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(aspect > 0).setSeamlessResizeEnabled(true);
        return b.build();
    }

    private void updatePipParams() {
        if (Build.VERSION.SDK_INT < 26 || isFinishing() || isDestroyed()) return;
        try { setPictureInPictureParams(pipParams()); }
        catch (IllegalStateException e) { L("pip params refused: " + e.getMessage()); }   // token already gone
    }

    @Override protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        // Explicit request on every version: autoEnter (12+) needs launcher support, and Lawnchair's swipe-home doesn't
        // trigger it (2026-11-07). onUserLeaveHint fires for the Home key AND the gesture.
        if (aspect > 0 && Build.VERSION.SDK_INT >= 26) {
            if (!isInPipCompat()) {
                boolean ok = enterPictureInPictureMode(pipParams());
                pipRetry = !ok;
                L("leave hint -> enterPiP " + ok);
            }
        } else if (aspect <= 0) finish();              // music: leaving = audio-only, nothing to show in PiP
    }

    /** Back with a video = PiP too ("always PiP"); without video it just closes (audio continues). */
    @Override public void onBackPressed() {
        if (aspect > 0 && Build.VERSION.SDK_INT >= 26 && !isInPipCompat() && enterPictureInPictureMode(pipParams())) {
            L("back -> PiP");
            return;
        }
        super.onBackPressed();
    }

    @Override public void onPictureInPictureModeChanged(boolean inPip, Configuration c) {
        super.onPictureInPictureModeChanged(inPip, c);
        L("pip changed -> " + inPip);
        if (!inPip && !isFinishing()) { backToOverlay(); return; }
        if (inPip) {
            zoom = 1f; pinch = 1f; rot = 0; laidOut = 1f;
            surfaceView.setScaleX(1); surfaceView.setScaleY(1); surfaceView.setRotation(0);
        }
        if (inPip) controls.unbind(this);
        // back to full size: onResume follows and attaches
        layoutSurface();
    }

    private PlayerGestures.Host gestureHost() {
        return new PlayerGestures.Host() {
            @Override public boolean hasVideo() { return aspect > 0; }
            @Override public void toggleMenu() { controls.toggle(); }
            @Override public void togglePause() { PlayerService s = PlayerService.get(); if (s != null) s.togglePause(); }
            @Override public double scrubStart() {
                PlayerService s = PlayerService.get();
                return s != null && s.duration() > 0 ? s.position() : -1;
            }
            @Override public void scrubTo(double t, boolean exact) { PlayerService s = PlayerService.get(); if (s != null) s.scrubTo(t, exact); }
            @Override public double duration() { PlayerService s = PlayerService.get(); return s == null ? 0 : s.duration(); }
            @Override public float zoom() { return zoom; }
            @Override public void setVideoScale(float z, float p, float r) {
                zoom = z; pinch = p; rot = r;
                float v = zoom * pinch / laidOut;
                surfaceView.setScaleX(v); surfaceView.setScaleY(v); surfaceView.setRotation(r);
            }
            @Override public void commitScale() {
                laidOut = zoom * pinch;
                surfaceView.setScaleX(1); surfaceView.setScaleY(1); surfaceView.setRotation(0);
                layoutSurface();
            }
            @Override public void slideBy(float dy) {        // live: a view translation, no surface relayout
                int h = surfaceView.getHeight(), H = root.getHeight();
                if (h <= 0 || h >= H) return;
                int top = ((FrameLayout.LayoutParams) surfaceView.getLayoutParams()).topMargin;
                float to = Math.max(0, Math.min(H - h, top + dy));
                surfaceView.setTranslationY(to - top);
            }
            @Override public void commitSlide() {
                int top = ((FrameLayout.LayoutParams) surfaceView.getLayoutParams()).topMargin;
                int y = Math.round(top + surfaceView.getTranslationY());
                surfaceView.setTranslationY(0);
                slide = Math.max(0, y - dockTop());
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt(KEY_SLIDE, slide).apply();
                layoutSurface();
            }
            @Override public void openShelf() { controls.openFromEdge(); }
            @Override public void enterPip() {
                if (Build.VERSION.SDK_INT >= 26) L("pinch -> enterPiP " + enterPictureInPictureMode(pipParams()));
            }
            @Override public void toggleOrientation() {
                boolean land = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
                setRequestedOrientation(land ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
                        : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
                L("twist -> " + (land ? "portrait" : "landscape"));
            }
            @Override public void hint(String t) {
                if (t == null) hint.setVisibility(View.GONE);
                else {
                    if (hint.getVisibility() != View.VISIBLE) controls.burst(180);   // scrub/zoom starts: glitch
                    hint.setText(t); hint.setVisibility(View.VISIBLE);
                }
            }
            @Override public int topRightZoneBottom() {
                int top = 0;
                if (Build.VERSION.SDK_INT >= 30 && root.getRootWindowInsets() != null)
                    top = root.getRootWindowInsets().getInsets(android.view.WindowInsets.Type.statusBars()).top;
                return top + Math.round(120 * getResources().getDisplayMetrics().density);
            }
        };
    }

    private boolean isInPipCompat() { return Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode(); }

    // ---- surface ----
    @Override public void onWindowFocusChanged(boolean f) { super.onWindowFocusChanged(f); L("focus " + f); }

    @Override public void surfaceCreated(SurfaceHolder h) {
        L("surfaceCreated " + h.getSurfaceFrame());
        PlayerService s = PlayerService.get();
        if (s != null) s.onSurfaceReady(h.getSurface());
    }

    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {}

    @Override public void surfaceDestroyed(SurfaceHolder h) {
        L("surfaceDestroyed vis=" + surfaceView.getVisibility() + " winVis=" + getWindow().getDecorView().getVisibility());
        PlayerService s = PlayerService.get();
        if (s != null) s.onSurfaceGone(h.getSurface());
    }
}
