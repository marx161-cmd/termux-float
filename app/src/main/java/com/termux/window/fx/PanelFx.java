// SPDX-License-Identifier: GPL-3.0-only
// Adapted from termux-app's ExtraKeysShaderFx (scope.md 2026-10-30) for the Float player menu, scope.md 2026-11-08.

package com.termux.window.fx;

import android.graphics.RenderEffect;
import android.graphics.RuntimeShader;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Choreographer;
import android.view.View;

/**
 * Beat bursts on a player panel, exactly the extra-keys / status-bar effect: `~/shaders/player/menu.agsl`
 * (`uniform shader iContent`, iEventTime, iEventSeed), hot-reloaded on save. Every beat of the shared beat clock fires a
 * 220 ms burst; {@link #trigger} fires one by hand (menu opens, scrub). Between bursts: no effect = exactly stock.
 * No-op below API 33 or without the shader file.
 */
public final class PanelFx implements Choreographer.FrameCallback {
    private static final long BURST_BEAT_MS = 220, BEAT_POLL_MS = 100;

    private final View fx;
    private final ShaderFile shader;
    private final BeatSource beat;
    private final String who;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean attached, beatWatch, running;
    private long burstUntil, eventAt = -1;
    private float eventSeed;
    private double lastBeatCount = -1;

    public PanelFx(View fx, String who) {
        this.fx = fx;
        this.who = who;
        this.shader = new ShaderFile(ShaderPaths.dir(fx.getContext()), ShaderPaths.MENU_FILE, "menu_error.txt");
        this.beat = BeatSource.get(fx.getContext());
    }

    public void attach() {
        if (attached || Build.VERSION.SDK_INT < 33) return;
        attached = true;
        handler.post(watch);
    }

    public void detach() {
        attached = false;
        handler.removeCallbacks(watch);
        stopBurst();
        setBeatWatch(false);
    }

    /** One burst now (menu open, scrub step); ms = how long. */
    public void trigger(long ms) {
        if (!attached || shader.get() == null) return;
        event(ms);
    }

    private void setBeatWatch(boolean on) {
        if (on != beatWatch) { beat.setActive(who, on); beatWatch = on; }
    }

    private final Runnable watch = new Runnable() {
        @Override public void run() {
            if (!attached) return;
            boolean want = fx.isAttachedToWindow() && fx.isShown() && shader.get() != null && shader.has("iContent");
            setBeatWatch(want);
            if (want) {
                BeatSource.Frame f = beat.frame();
                if (f.on) {
                    double c = Math.floor(f.count);
                    if (lastBeatCount >= 0 && c != lastBeatCount) event(BURST_BEAT_MS);
                    lastBeatCount = c;
                } else lastBeatCount = -1;
            } else { lastBeatCount = -1; stopBurst(); }
            handler.postDelayed(this, want ? BEAT_POLL_MS : 1000);
        }
    };

    private void event(long ms) {
        long now = SystemClock.elapsedRealtime();
        eventAt = now;
        eventSeed = (float) Math.random();
        burstUntil = Math.max(burstUntil, now + ms);
        if (!running) { running = true; Choreographer.getInstance().postFrameCallback(this); }
    }

    private void stopBurst() {
        if (!running) return;
        running = false;
        Choreographer.getInstance().removeFrameCallback(this);
        try { fx.setRenderEffect(null); } catch (Throwable ignored) {}
    }

    @Override public void doFrame(long frameTimeNanos) {
        if (!running) return;
        long now = SystemClock.elapsedRealtime();
        if (now >= burstUntil || !fx.isAttachedToWindow() || !fx.isShown()) { stopBurst(); return; }
        RuntimeShader s = shader.get();
        if (s == null || !shader.has("iContent")) { stopBurst(); return; }
        BeatSource.Frame f = beat.frame();
        shader.set("iResolution", fx.getWidth(), fx.getHeight());
        shader.set("iTime", ((now - ShaderFile.T0) % 3_600_000L) / 1000f);
        shader.set("iEventTime", eventAt < 0 ? 99f : (now - eventAt) / 1000f);
        shader.set("iEventSeed", eventSeed);
        shader.set("iBeatOn", f.on ? 1f : 0f);
        shader.set("iBeatPhase", (float) f.phase);
        try {
            fx.setRenderEffect(RenderEffect.createRuntimeShaderEffect(s, "iContent"));
        } catch (Throwable t) {
            Log.w("FloatPlayer", "menu effect failed", t);
            stopBurst();
            return;
        }
        Choreographer.getInstance().postFrameCallback(this);
    }
}
