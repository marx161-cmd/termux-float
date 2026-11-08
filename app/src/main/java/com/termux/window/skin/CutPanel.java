package com.termux.window.skin;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

/**
 * Cyberpunk panel (scope 2026-11-08): dark glass with two cut corners (top-left, bottom-right) and a thin red border,
 * the Termux extra-keys row / SpectreBoard toolbar look.
 */
public final class CutPanel extends Drawable {
    public static final int TEAL = 0xFF66FFE8, RED = 0xFFFF0062, GLASS = 0xB3060A0C;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final float cut;

    public CutPanel(float density) {
        this(density, GLASS, RED);
    }

    public CutPanel(float density, int glass, int border) {
        cut = 14 * density;
        fill.setColor(glass);
        stroke.setColor(border);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(Math.max(1f, density));
    }

    @Override protected void onBoundsChange(Rect b) {
        float h = stroke.getStrokeWidth() / 2;
        float l = b.left + h, t = b.top + h, r = b.right - h, bt = b.bottom - h;
        path.reset();
        path.moveTo(l + cut, t);
        path.lineTo(r, t);
        path.lineTo(r, bt - cut);
        path.lineTo(r - cut, bt);
        path.lineTo(l, bt);
        path.lineTo(l, t + cut);
        path.close();
    }

    @Override public void draw(Canvas c) { c.drawPath(path, fill); c.drawPath(path, stroke); }
    @Override public void setAlpha(int a) { fill.setAlpha(a); stroke.setAlpha(a); }
    @Override public void setColorFilter(ColorFilter cf) { fill.setColorFilter(cf); stroke.setColorFilter(cf); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
