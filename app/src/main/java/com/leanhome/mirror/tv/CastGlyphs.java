package com.leanhome.mirror.tv;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;

/** Hand-drawn cast/wifi glyphs. */
final class CastGlyphs {
    private CastGlyphs() {}

    private static final RectF ARC = new RectF();

    static void drawCastGlyph(Canvas c, float cx, float cy, float size, int color, Paint stroke, Paint fill) {
        float halfW = size * 0.5f;
        float halfH = size * 0.4167f;
        float sw = Math.max(1.7f, size * 0.085f);
        stroke.setShader(null);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(sw);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setColor(color);
        float rad = size * 0.125f;
        c.drawRoundRect(cx - halfW, cy - halfH, cx + halfW, cy + halfH, rad, rad, stroke);

        float ox = cx - halfW + size * 0.1875f;
        float oy = cy + size * 0.2292f;
        float[] radii = {size * 0.167f, size * 0.292f, size * 0.417f};
        for (float r : radii) {
            ARC.set(ox - r, oy - r, ox + r, oy + r);
            c.drawArc(ARC, 268f, 94f, false, stroke);
        }
        fill.setShader(null);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(color);
        c.drawCircle(ox, oy, Math.max(1.6f, size * 0.058f), fill);
    }

    static void drawBrandTile(Canvas c, float l, float t, float size, Paint fill) {
        RectF r = new RectF(l, t, l + size, t + size);
        Gfx.gradRR(c, r, size * 0.28f, 0xFF3E63E8, 0xFF7C3AED, true, fill);
        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        drawCastGlyph(c, l + size / 2f, t + size / 2f, size * 0.68f, Color.WHITE, stroke, fill);
    }
}
