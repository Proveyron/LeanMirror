package com.leanhome.mirror.tv;

import com.leanhome.mirror.R;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.View;

/**
 * Full-screen waiting UI drawn above the LeanMirror video surface while no phone is connected:
 * brand + IP pill on top and a minimal "waiting for the phone" state. All receiver options live
 * in the Transmitir tab, so nothing else is shown here.
 */
public final class MirrorOverlayView extends View {
    private static final float VW = 960f;
    private static final float MARGIN = 52f;
    private static final float RIGHT = 908f;

    private static final int BG = 0xFF061222;
    private static final int TEXT_MUTED = 0xFF8FA6C2;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private Typeface tfRegular, tfMedium, tfSemiBold;

    private boolean streaming = false;
    private String receiverName = "H96 Max TV";
    private String ip = null;

    public MirrorOverlayView(Context context) {
        super(context);
        setWillNotDraw(false);
        fill.setStyle(Paint.Style.FILL);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        initFonts();
    }

    private String str(int resId, Object... args) {
        return args.length == 0 ? getContext().getString(resId) : getContext().getString(resId, args);
    }

    private void initFonts() {
        tfRegular = buildFont(400, Typeface.NORMAL);
        tfMedium = buildFont(500, Typeface.NORMAL);
        tfSemiBold = buildFont(600, Typeface.BOLD);
    }

    private Typeface buildFont(int weight, int fallbackStyle) {
        try {
            Typeface tf = new Typeface.Builder(getContext().getAssets(), "fonts/Figtree.ttf")
                    .setFontVariationSettings("'wght' " + weight).build();
            if (tf != null) return tf;
        } catch (Throwable ignored) {
        }
        try {
            Typeface base = Typeface.createFromAsset(getContext().getAssets(), "fonts/Figtree.ttf");
            return Typeface.create(base, fallbackStyle);
        } catch (Throwable ignored) {
        }
        return Typeface.create(Typeface.SANS_SERIF, fallbackStyle);
    }

    /** Updates the IP shown in the top bar (null = no Wi-Fi). */
    public void setInfo(String ip) {
        this.ip = ip;
        invalidate();
    }

    public void setReceiverName(String name) {
        this.receiverName = name != null ? name : "H96 Max TV";
        invalidate();
    }

    public void setStreaming(boolean streaming) {
        this.streaming = streaming;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float scale = getWidth() / VW;
        if (scale <= 0f) return;
        canvas.save();
        canvas.scale(scale, scale);
        float vh = getHeight() / scale;
        if (!streaming) {
            drawBackground(canvas, vh);
            drawTopBar(canvas);
            drawWaiting(canvas, vh);
        }
        canvas.restore();
        if (!streaming) postInvalidateOnAnimation(); // pulsing dot
    }

    private void drawBackground(Canvas c, float h) {
        c.drawColor(BG);
        fill.setStyle(Paint.Style.FILL);
        fill.setAlpha(255);
        fill.setShader(new RadialGradient(VW * 0.9f, -30f, 560f,
                new int[]{0x442A6FB8, 0x181A4A80, 0x00061222}, new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(0f, 0f, VW, h, fill);
        fill.setShader(new RadialGradient(VW * 0.04f, h + 10f, 470f,
                new int[]{0x2C3A2A9A, 0x00061222}, new float[]{0f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(0f, 0f, VW, h, fill);
        fill.setShader(null);
    }

    private void setText(Typeface tf, float size, int color, Paint.Align align, float spacing) {
        textPaint.setTypeface(tf);
        textPaint.setTextSize(size);
        textPaint.setColor(color);
        textPaint.setTextAlign(align);
        textPaint.setLetterSpacing(spacing);
        textPaint.setShader(null);
        textPaint.setStyle(Paint.Style.FILL);
    }

    private float measure(String s, Typeface tf, float size, float spacing) {
        setText(tf, size, 0xFFFFFFFF, Paint.Align.LEFT, spacing);
        return textPaint.measureText(s);
    }

    private void text(Canvas c, String s, float x, float baseline, Typeface tf, float size, int color,
                      Paint.Align align, float spacing) {
        if (s == null || s.isEmpty() || Color.alpha(color) == 0) return;
        setText(tf, size, color, align, spacing);
        c.drawText(s, x, baseline, textPaint);
    }

    private void drawTopBar(Canvas c) {
        CastGlyphs.drawBrandTile(c, MARGIN, 23f, 29f, fill);
        text(c, str(R.string.app_brand), MARGIN + 39f, 38.5f, tfSemiBold, 17.4f, Color.WHITE, Paint.Align.LEFT, 0f);
        text(c, str(R.string.mirror_topbar_sub), MARGIN + 39.5f, 52.5f, tfSemiBold, 8.8f, TEXT_MUTED, Paint.Align.LEFT, 0.08f);

        String pill = str(R.string.mirror_topbar_pill_format, ip != null ? ip : str(R.string.mirror_topbar_no_wifi));
        float tw = measure(pill, tfMedium, 10.8f, 0f);
        float pillW = tw + 40f;
        float pr = RIGHT, pl = pr - pillW, pt = 24.5f, pb = 52.5f;
        Gfx.fillRR(c, pl, pt, pr, pb, 14f, 0x12FFFFFF, fill);
        Gfx.strokeRR(c, pl + 0.5f, pt + 0.5f, pr - 0.5f, pb - 0.5f, 13.5f, 0x1FFFFFFF, 1f, stroke);
        Gfx.fillCircle(c, pl + 14f, (pt + pb) / 2f, 3.1f, ip != null ? 0xFF4ADE80 : 0xFFF87171, fill);
        text(c, pill, pl + 23f, (pt + pb) / 2f + 0.35f * 10.8f, tfMedium, 10.8f, 0xFFC8D6E8, Paint.Align.LEFT, 0f);
    }

    private void drawWaiting(Canvas c, float vh) {
        final float cx = VW / 2f;
        final float cy = vh * 0.5f;
        float pulse = 0.5f + 0.5f * (float) Math.sin((System.nanoTime() % 1_400_000_000L) / 1_400_000_000f * 2f * Math.PI);
        // Soft halo + pulsing dot above the title.
        Gfx.fillCircle(c, cx, cy - 54f, 13f, Gfx.alpha(0xFF60A5FA, 0.15f + 0.10f * pulse), fill);
        Gfx.fillCircle(c, cx, cy - 54f, 4.2f, Gfx.alpha(0xFF7FB5FF, 0.65f + 0.35f * pulse), fill);
        text(c, str(R.string.mirror_waiting_title), cx, cy + 4f, tfSemiBold, 27f, Color.WHITE, Paint.Align.CENTER, 0f);
        text(c, str(R.string.mirror_waiting_hint), cx, cy + 34f, tfRegular, 13.2f, 0xFF9FB6D2, Paint.Align.CENTER, 0f);

        float fy = vh - 18f;
        text(c, str(R.string.mirror_footer_left_format, receiverName), MARGIN, fy, tfMedium, 10.5f, 0xFF7F93AD, Paint.Align.LEFT, 0f);
        text(c, str(R.string.mirror_footer_right), RIGHT, fy, tfMedium, 10.5f, 0xFF5F7694, Paint.Align.RIGHT, 0f);
    }
}
