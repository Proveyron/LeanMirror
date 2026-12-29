package com.leanhome.mirror.tv;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;

/** Small drawing helpers shared by the launcher view. All coordinates are in 960-wide design units. */
final class Gfx {
    private Gfx() {}

    static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    static int alpha(int color, float a) {
        int aa = clamp(Math.round(Color.alpha(color) * clamp(a, 0f, 1f)), 0, 255);
        return (color & 0x00FFFFFF) | (aa << 24);
    }

    static int mix(int c1, int c2, float t) {
        t = clamp(t, 0f, 1f);
        int a = Math.round(Color.alpha(c1) * (1 - t) + Color.alpha(c2) * t);
        int r = Math.round(Color.red(c1) * (1 - t) + Color.red(c2) * t);
        int g = Math.round(Color.green(c1) * (1 - t) + Color.green(c2) * t);
        int b = Math.round(Color.blue(c1) * (1 - t) + Color.blue(c2) * t);
        return Color.argb(a, r, g, b);
    }

    static void fillRR(Canvas c, float l, float t, float r, float b, float rad, int color, Paint p) {
        p.setShader(null);
        p.setStyle(Paint.Style.FILL);
        p.setColor(color);
        c.drawRoundRect(l, t, r, b, rad, rad, p);
    }

    static void fillRR(Canvas c, RectF rect, float rad, int color, Paint p) {
        fillRR(c, rect.left, rect.top, rect.right, rect.bottom, rad, color, p);
    }

    static void strokeRR(Canvas c, float l, float t, float r, float b, float rad, int color, float width, Paint p) {
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(width);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setColor(color);
        c.drawRoundRect(l, t, r, b, rad, rad, p);
    }

    static void gradRR(Canvas c, RectF r, float rad, int start, int end, boolean diagonal, Paint p) {
        p.setStyle(Paint.Style.FILL);
        p.setAlpha(255); // shader colours carry their own alpha; paint alpha would modulate them
        p.setShader(new LinearGradient(
                r.left, r.top,
                diagonal ? r.right : r.left, diagonal ? r.bottom : r.bottom,
                start, end, Shader.TileMode.CLAMP));
        c.drawRoundRect(r, rad, rad, p);
        p.setShader(null);
    }

    static void fillCircle(Canvas c, float cx, float cy, float radius, int color, Paint p) {
        p.setShader(null);
        p.setStyle(Paint.Style.FILL);
        p.setColor(color);
        c.drawCircle(cx, cy, radius, p);
    }
}
