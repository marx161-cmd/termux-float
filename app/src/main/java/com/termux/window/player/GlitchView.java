package com.termux.window.player;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RuntimeShader;
import android.view.View;
import android.view.animation.LinearInterpolator;

/**
 * The video overlay's appear/vanish effect (2026-11-12): vanish = the video disappears at once (the direct decoder
 * surface can't be shaded), then static + tear bars dissolve where it was (~0.25 s); appear = the exact reverse,
 * static builds up and the video snaps in at the peak. Nothing runs at rest.
 */
final class GlitchView extends View {
    // afterglow: the video is already gone; static + tear bars + a fading teal edge dissolve where it was (iAmount 1 -> 0)
    private static final String SKSL =
        "uniform float2 iResolution; uniform float iAmount; uniform float iTime;\n" +
        "const half3 HOLO = half3(0.40, 1.00, 0.91);\n" +
        "const half3 RED = half3(1.0, 0.0, 0.38);\n" +
        "float h(float2 p) { return fract(sin(dot(p, float2(12.9898, 78.233))) * 43758.5453); }\n" +
        "half4 main(float2 c) {\n" +
        "  float a = clamp(iAmount, 0.0, 1.0); float t = iTime; float2 R = iResolution;\n" +
        "  float n = h(float2(floor(c.x / 3.0), floor((c.y + t * 400.0) / 2.0)));\n" +
        "  float s = step(1.0 - 0.45 * a * a, n) * 0.6 * a;\n" +
        "  float row = floor(c.y / 8.0 + floor(t * 30.0) * 5.0);\n" +
        "  float tear = step(1.0 - 0.12 * a, h(float2(row, floor(t * 30.0)))) * a;\n" +
        "  half3 tc = h(float2(row, 3.0)) > 0.5 ? HOLO : RED;\n" +
        "  float e = min(min(c.x, R.x - c.x), min(c.y, R.y - c.y));\n" +
        "  float edge = exp(-e / 2.0) * a * a;\n" +
        "  float al = clamp(s + tear + edge, 0.0, 1.0);\n" +
        "  return half4(HOLO * (s + edge) + tc * tear, al);\n" +
        "}\n";
    private static final long MS = 260;
    private final RuntimeShader shader = new RuntimeShader(SKSL);
    private final Paint paint = new Paint();
    private final long t0 = android.os.SystemClock.uptimeMillis();
    private float amount = 1f;
    private ValueAnimator anim;

    GlitchView(Context c) { super(c); paint.setShader(shader); setVisibility(GONE); }

    /** The video just vanished: dissolve the afterglow over its old area, then done. */
    void dissolve(Runnable done) { play(1f, 0f, done); }

    /** The reverse (user 2026-11-12): static builds up where the video will be, then done (the video snaps in). */
    void materialize(Runnable done) { play(0f, 1f, done); }

    private void play(float from, float to, Runnable done) {
        if (anim != null) anim.cancel();
        setVisibility(VISIBLE);
        amount = from;
        anim = ValueAnimator.ofFloat(from, to).setDuration(MS);
        anim.setInterpolator(new LinearInterpolator());
        anim.addUpdateListener(v -> { amount = (float) v.getAnimatedValue(); invalidate(); });
        anim.addListener(new android.animation.AnimatorListenerAdapter() {
            boolean cancelled;
            @Override public void onAnimationCancel(android.animation.Animator a) { cancelled = true; }
            @Override public void onAnimationEnd(android.animation.Animator a) {
                setVisibility(GONE);
                if (!cancelled && done != null) done.run();
            }
        });
        anim.start();
    }

    void cancel() { if (anim != null) anim.cancel(); setVisibility(GONE); }

    @Override protected void onDraw(Canvas c) {
        shader.setFloatUniform("iResolution", getWidth(), getHeight());
        shader.setFloatUniform("iAmount", amount);
        shader.setFloatUniform("iTime", (android.os.SystemClock.uptimeMillis() - t0) / 1000f);
        c.drawRect(0, 0, getWidth(), getHeight(), paint);
    }
}
