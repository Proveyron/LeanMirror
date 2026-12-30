package com.leanhome.mirror;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;

/**
 * Round device badge used by the device grid. Every peer gets the same visual treatment; the
 * white glyph inside hints at the form factor reported by the peer (TV, phone, tablet, desktop)
 * without changing how devices are discovered, selected or cast to.
 */
public final class DeviceGlyphView extends View {
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shine = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint icon = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private String type;

    public DeviceGlyphView(Context context, String type) {
        super(context);
        this.type = type == null ? "" : type;
        setWillNotDraw(false);
        icon.setColor(0xFFFFFFFF);
        icon.setStyle(Paint.Style.STROKE);
        icon.setStrokeCap(Paint.Cap.ROUND);
        icon.setStrokeJoin(Paint.Join.ROUND);
        shine.setStyle(Paint.Style.STROKE);
        shine.setColor(0x40FFFFFF);
    }

    public void setType(String type) {
        this.type = type == null ? "" : type;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) return;
        float cx = w / 2f, cy = h / 2f;
        float r = Math.min(w, h) / 2f;

        fill.setShader(new LinearGradient(0, 0, w, h,
                0xFF3B82F6, 0xFF22B8E6, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, r * 0.92f, fill);
        shine.setStrokeWidth(Math.max(1f, r * 0.045f));
        canvas.drawCircle(cx, cy, r * 0.88f, shine);

        float s = r * 0.44f;
        icon.setStrokeWidth(Math.max(2f, r * 0.10f));
        String t = type == null ? "" : type.toLowerCase();
        if ("phone".equals(t)) {
            rect.set(cx - s * 0.56f, cy - s * 1.02f, cx + s * 0.56f, cy + s * 1.02f);
            canvas.drawRoundRect(rect, s * 0.30f, s * 0.30f, icon);
            canvas.drawLine(cx - s * 0.16f, cy + s * 0.72f, cx + s * 0.16f, cy + s * 0.72f, icon);
        } else if ("tablet".equals(t)) {
            rect.set(cx - s * 0.82f, cy - s * 0.98f, cx + s * 0.82f, cy + s * 0.98f);
            canvas.drawRoundRect(rect, s * 0.24f, s * 0.24f, icon);
            canvas.drawLine(cx - s * 0.12f, cy + s * 0.72f, cx + s * 0.12f, cy + s * 0.72f, icon);
        } else if ("desktop".equals(t)) {
            rect.set(cx - s * 1.05f, cy - s * 1.00f, cx + s * 1.05f, cy + s * 0.38f);
            canvas.drawRoundRect(rect, s * 0.20f, s * 0.20f, icon);
            canvas.drawLine(cx, cy + s * 0.38f, cx, cy + s * 0.86f, icon);
            canvas.drawLine(cx - s * 0.52f, cy + s * 0.88f, cx + s * 0.52f, cy + s * 0.88f, icon);
        } else if ("tv".equals(t)) {
            rect.set(cx - s * 1.10f, cy - s * 0.86f, cx + s * 1.10f, cy + s * 0.42f);
            canvas.drawRoundRect(rect, s * 0.20f, s * 0.20f, icon);
            canvas.drawLine(cx, cy + s * 0.42f, cx, cy + s * 0.88f, icon);
            canvas.drawLine(cx - s * 0.48f, cy + s * 0.90f, cx + s * 0.48f, cy + s * 0.90f, icon);
        } else {
            // Generic LeanMirror screen with a cast wave.
            rect.set(cx - s * 1.02f, cy - s * 0.82f, cx + s * 0.42f, cy + s * 0.16f);
            canvas.drawRoundRect(rect, s * 0.18f, s * 0.18f, icon);
            canvas.drawLine(cx - s * 0.30f, cy + s * 0.64f, cx + s * 0.72f, cy + s * 0.64f, icon);
            canvas.drawLine(cx + s * 0.22f, cy + s * 0.40f, cx + s * 0.22f, cy + s * 0.64f, icon);
            canvas.drawLine(cx + s * 0.50f, cy + s * 0.40f, cx + s * 0.50f, cy + s * 0.64f, icon);
        }
    }
}
