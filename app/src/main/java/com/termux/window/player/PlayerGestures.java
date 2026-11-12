package com.termux.window.player;

import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

/**
 * Player touch gestures (scope 2026-11-08, user design):
 * tap on empty space = menu; tap top right (below the status bar) = play/pause; horizontal drag = scrub (slow = fine,
 * fast = whole file); vertical drag on the left half = zoom, on the right half = slide the video up/down (2026-11-12);
 * pinch in = shrink into PiP; pinch + twist past 45° = landscape/portrait. Music (no video): taps only. Main thread.
 */
final class PlayerGestures implements View.OnTouchListener {
    interface Host {
        boolean hasVideo();
        void toggleMenu();
        void togglePause();
        /** Scrub: start (returns start position s, or -1 if not seekable), move to t, end (exact seek). */
        double scrubStart();
        void scrubTo(double t, boolean exact);
        double duration();
        float zoom();
        /** Video size factor relative to "fit": zoom (>= 1, left drag) x pinch (live, can go below 1). */
        void setVideoScale(float zoom, float pinch, float rotationDeg);
        /** Gesture over: apply the size for real (during the gesture it is only a view transform). */
        void commitScale();
        void enterPip();
        /** Swipe right starting at the left edge = pull the controls shelf out (missed the thin tab). */
        void openShelf();
        /** Right-half vertical drag: move the video by dy px from where the drag started (live); commit on release. */
        void slideBy(float dy);
        void commitSlide();
        void toggleOrientation();
        void hint(String text);              // null = hide
        int topRightZoneBottom();            // px: status bar + a thumb
    }

    private static final int NONE = 0, SCRUB = 1, ZOOM = 2, PINCH = 3, IDLE_RIGHT = 4, SLIDE = 5;
    private static final float PIP_BELOW = 0.6f, TURN_DEG = 45f, EDGE_DP = 32f;

    private final Host h;
    private final int slop;
    private final float density;
    private int mode = NONE;
    private float downX, downY, lastX, lastT;
    private float downRawY;                  // slide moves the WINDOW under the finger: measure on the screen
    private long downTime;
    private double scrubPos, dur;
    private float zoom0, vel;                 // px/s, smoothed
    private float d0, a0, pinch = 1f, rot;

    PlayerGestures(View v, Host host) {
        h = host;
        slop = ViewConfiguration.get(v.getContext()).getScaledTouchSlop();
        density = v.getResources().getDisplayMetrics().density;
    }

    @Override public boolean onTouch(View v, MotionEvent e) {
        int W = v.getWidth();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mode = NONE; downX = lastX = e.getX(); downY = e.getY(); downRawY = e.getRawY(); downTime = e.getEventTime(); lastT = downTime;
                vel = 0; pinch = 1f; rot = 0;
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                if (e.getPointerCount() == 2 && h.hasVideo() && mode != SCRUB && mode != ZOOM) {
                    if (mode == SLIDE) h.commitSlide();
                    mode = PINCH; d0 = dist(e); a0 = angle(e); zoom0 = h.zoom();
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                if (mode == PINCH && e.getPointerCount() >= 2) {
                    pinch = d0 > 0 ? dist(e) / d0 : 1f;
                    rot = norm(angle(e) - a0);
                    h.setVideoScale(zoom0, pinch, rot);
                    return true;
                }
                if (!h.hasVideo()) return true;                     // music: taps only
                float dx = e.getX() - downX, dy = e.getY() - downY;
                if (mode == NONE && Math.hypot(dx, dy) > slop) {
                    // scrub only when CLEARLY sideways (> ~27° off vertical counts as vertical): a slightly diagonal
                    // pull-down of the video was read as a scrub and stormed the decoder (2026-11-12)
                    boolean sideways = Math.abs(dx) > 2 * Math.abs(dy);
                    if (sideways && downX < EDGE_DP * density) {
                        // reaching for the shelf tab and missing it scrubbed the video by accident (2026-11-12)
                        mode = IDLE_RIGHT;
                        if (dx > 0) h.openShelf();
                    } else if (sideways) {
                        scrubPos = h.scrubStart(); dur = h.duration();
                        mode = scrubPos >= 0 && dur > 0 ? SCRUB : IDLE_RIGHT;
                    } else mode = downX < W / 2f ? ZOOM : SLIDE;        // right half vertical: slide up/down
                    if (mode == ZOOM) zoom0 = h.zoom();
                }
                if (mode == SCRUB) {
                    float t = e.getEventTime(), step = e.getX() - lastX, dt = Math.max(1, t - lastT) / 1000f;
                    vel = 0.7f * vel + 0.3f * Math.abs(step) / dt;
                    // one screen width = 30 s when slow (fine), the whole file when fast
                    double slow = Math.min(dur, 30), k = Math.max(0, Math.min(1, (vel / density - 100) / 900.0));
                    double span = slow + (dur - slow) * k;
                    scrubPos = Math.max(0, Math.min(dur - 0.1, scrubPos + step / W * span));
                    h.scrubTo(scrubPos, false);
                    h.hint(PlayerControls.fmt(scrubPos) + " / " + PlayerControls.fmt(dur));
                    lastX = e.getX(); lastT = t;
                } else if (mode == SLIDE) {
                    h.slideBy(e.getRawY() - downRawY);   // window-relative y shifts as the window moves = stutter
                } else if (mode == ZOOM) {
                    float z = (float) Math.max(1, Math.min(4, zoom0 * Math.exp(-dy / (300 * density))));
                    h.setVideoScale(z, 1f, 0);
                    h.hint(z <= 1.001f ? "Fit" : String.format("Zoom %.1f×", z));
                }
                return true;
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_UP:
                if (mode == PINCH) {
                    if (e.getActionMasked() == MotionEvent.ACTION_POINTER_UP && e.getPointerCount() > 2) return true;
                    if (Math.abs(rot) > TURN_DEG) { h.setVideoScale(zoom0, 1f, 0); h.commitScale(); h.toggleOrientation(); }
                    else if (zoom0 * pinch < PIP_BELOW) h.enterPip();          // from the shrunk rect
                    else { h.setVideoScale(zoom0, 1f, 0); h.commitScale(); }     // spring back
                    mode = -1;                                                   // ignore the last finger's up
                    return true;
                }
                if (e.getActionMasked() == MotionEvent.ACTION_POINTER_UP) return true;
                if (mode == SCRUB) { h.scrubTo(scrubPos, true); h.hint(null); }
                else if (mode == ZOOM) { h.hint(null); h.commitScale(); }
                else if (mode == SLIDE) h.commitSlide();
                else if (mode == NONE && e.getEventTime() - downTime < 400) {
                    if (downX > W - 160 * density && downY < h.topRightZoneBottom()) h.togglePause();
                    else if (h.hasVideo()) h.toggleMenu();
                }
                mode = NONE;
                return true;
            case MotionEvent.ACTION_CANCEL:
                if (mode == SLIDE) h.commitSlide();
                if (mode == PINCH || mode == ZOOM) { h.setVideoScale(mode == PINCH ? zoom0 : h.zoom(), 1f, 0); h.commitScale(); }
                h.hint(null);
                mode = NONE;
                return true;
        }
        return false;
    }

    private static float dist(MotionEvent e) {
        return (float) Math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1));
    }

    private static float angle(MotionEvent e) {
        return (float) Math.toDegrees(Math.atan2(e.getY(1) - e.getY(0), e.getX(1) - e.getX(0)));
    }

    private static float norm(float a) { while (a > 180) a -= 360; while (a < -180) a += 360; return a; }
}
