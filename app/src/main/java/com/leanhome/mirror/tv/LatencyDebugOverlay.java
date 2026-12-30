package com.leanhome.mirror.tv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.Choreographer;
import android.view.View;

/**
 * Debug-only timing overlay (debuggable builds only): shows this device's local millisecond clock
 * as text plus a 32-cell binary bar at fixed screen coordinates. Used by the latency test rig to
 * compare the PC-sent clock (decoded from the video pixels) with this device's clock in the same
 * screencap, so adb capture latency cancels out. Never shown in release builds.
 */
public final class LatencyDebugOverlay extends View {
    private static final int CELL = 16;
    private static final int GAP = 4;
    private static final int BAR_X = 430;
    private static final int BAR_Y = 46;

    private final Paint bg = new Paint();
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint on = new Paint();
    private final Paint off = new Paint();
    private boolean running = false;
    private long lastMs = 0;

    private final Choreographer.FrameCallback frameCb = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            if (!running || getVisibility() != VISIBLE) return;
            long now = System.currentTimeMillis();
            // Only invalidate when the displayed millisecond (or an even/odd bit) changes; the text
            // includes milliseconds, so every frame of the 60 Hz display is a new value.
            lastMs = now;
            invalidate();
            Choreographer.getInstance().postFrameCallback(this);
        }
    };

    public LatencyDebugOverlay(Context context) {
        super(context);
        setWillNotDraw(false);
        setClickable(false);
        setFocusable(false);
        bg.setColor(0xD9000000);
        text.setColor(Color.WHITE);
        text.setTextSize(30f);
        text.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        on.setColor(Color.WHITE);
        off.setColor(0xFF202020);
    }

    public void setRunning(boolean run) {
        if (running == run) return;
        running = run;
        if (run) {
            Choreographer.getInstance().postFrameCallback(frameCb);
        } else {
            Choreographer.getInstance().removeFrameCallback(frameCb);
        }
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility != VISIBLE) setRunning(false);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        long ms = System.currentTimeMillis();
        canvas.drawRect(24, 20, 1160, 96, bg);
        java.util.Date d = new java.util.Date(ms);
        String s = String.format(java.util.Locale.US, "TV %02d:%02d:%02d.%03d",
                d.getHours(), d.getMinutes(), d.getSeconds(), ms % 1000);
        canvas.drawText(s, 40, 74, text);
        long low = ms & 0xFFFFFFFFL;
        for (int i = 0; i < 32; i++) {
            boolean bit = ((low >>> (31 - i)) & 1L) != 0L;
            int x = BAR_X + i * (CELL + GAP);
            canvas.drawRect(x, BAR_Y, x + CELL, BAR_Y + CELL, bit ? on : off);
        }
    }
}
