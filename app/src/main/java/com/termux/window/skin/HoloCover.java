package com.termux.window.skin;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;

/**
 * Album cover as a teal hologram behind a CutPanel's content (user 2026-11-14: "teal overlay, red text"): the cover,
 * centre-cropped, turned into teal monochrome at ~45 %, faint scanlines, fading out toward the bottom so the controls
 * stay crisp. Clipped to the panel's cut-corner shape, just inside its red border. No bitmap = draws nothing.
 */
public final class HoloCover extends Drawable {
    private static final float STRENGTH = 0.45f, CONTRAST = 1.25f;
    private final Paint img = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint fade = new Paint(), scan = new Paint();
    private final Path clip = new Path();
    private final float cut, inset, line;
    private final Rect src = new Rect();
    private final RectF dst = new RectF();
    private Bitmap bmp;
    private int alpha = 255;

    public HoloCover(float density) {
        cut = 14 * density;
        inset = Math.max(1f, density) + density;           // just inside CutPanel's border
        line = Math.max(2f, 3 * density);
        float k = CONTRAST;                                 // luminance -> teal (0x66FFE8 = 0.40, 1.00, 0.91)
        img.setColorFilter(new ColorMatrixColorFilter(new ColorMatrix(new float[]{
                0.299f * 0.40f * k, 0.587f * 0.40f * k, 0.114f * 0.40f * k, 0, 0,
                0.299f * k, 0.587f * k, 0.114f * k, 0, 0,
                0.299f * 0.91f * k, 0.587f * 0.91f * k, 0.114f * 0.91f * k, 0, 0,
                0, 0, 0, STRENGTH, 0})));
        fade.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
        scan.setColor(0x59000000);
        scan.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));
    }

    /** New cover (null = none). Main thread. */
    public void setBitmap(Bitmap b) {
        if (b == bmp) return;
        bmp = b;
        invalidateSelf();
    }

    public boolean hasBitmap() { return bmp != null; }

    @Override protected void onBoundsChange(Rect b) {
        float l = b.left + inset, t = b.top + inset, r = b.right - inset, bt = b.bottom - inset, c = cut - inset * 0.6f;
        clip.reset();
        clip.moveTo(l + c, t);
        clip.lineTo(r, t);
        clip.lineTo(r, bt - c);
        clip.lineTo(r - c, bt);
        clip.lineTo(l, bt);
        clip.lineTo(l, t + c);
        clip.close();
        // strong behind the title, gone by the bottom row of buttons
        fade.setShader(new LinearGradient(0, b.top, 0, b.bottom,
                new int[]{0xFFFFFFFF, 0xB3FFFFFF, 0x00FFFFFF}, new float[]{0f, 0.45f, 0.95f}, Shader.TileMode.CLAMP));
    }

    @Override public void draw(Canvas c) {
        Bitmap b = bmp;
        if (b == null || b.isRecycled() || alpha == 0) return;
        Rect bd = getBounds();
        if (bd.isEmpty()) return;
        int save = c.saveLayer(bd.left, bd.top, bd.right, bd.bottom, null);
        c.clipPath(clip);
        // centre-crop the (square) cover to the panel
        float pw = bd.width(), ph = bd.height(), bw = b.getWidth(), bh = b.getHeight();
        float s = Math.max(pw / bw, ph / bh);
        int cw = Math.round(pw / s), ch = Math.round(ph / s);
        int sx = (int) ((bw - cw) / 2), sy = (int) ((bh - ch) / 2);
        src.set(sx, sy, sx + cw, sy + ch);
        dst.set(bd);
        img.setAlpha(alpha);
        c.drawBitmap(b, src, dst, img);
        for (float y = bd.top; y < bd.bottom; y += line) c.drawRect(bd.left, y, bd.right, y + line / 3f, scan);
        c.drawRect(bd, fade);
        c.restoreToCount(save);
    }

    @Override public void setAlpha(int a) { alpha = a; invalidateSelf(); }
    @Override public void setColorFilter(ColorFilter cf) {}
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
