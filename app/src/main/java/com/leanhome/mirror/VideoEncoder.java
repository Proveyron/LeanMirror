package com.leanhome.mirror;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.Display;
import android.view.Surface;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Captures the phone display through MediaProjection and streams an H.264 60 fps Annex-B
 * access-unit stream to the TV.
 *
 * Encoded frames go through a bounded queue drained by a dedicated writer thread, so a big
 * key-frame burst never blocks the encoder callback thread. Low-latency sessions keep the queue
 * short; high-latency (movie) sessions allow a large queue, bigger VBR peaks and a longer GOP to
 * absorb complex scenes smoothly while the TV keeps A/V sync with deep audio/video buffers.
 *
 * Rotation handling swaps the encoder behind a single VirtualDisplay (resize + setSurface) so it
 * works with Android 14+ single-virtual-display restrictions.
 */
public final class VideoEncoder {
    private static final String MIME = MediaFormat.MIMETYPE_VIDEO_AVC;

    public interface Listener {
        void onVideoStatus(String message);
        void onVideoError(String message);
    }

    private final Context ctx;
    private final android.media.projection.MediaProjection projection;
    private final OutputStream out;
    private final Listener listener;
    private final int bitrateMbps;
    private final boolean highLatency;
    private final boolean lowLatency;

    // Encoded-frame queue + writer thread (network I/O never runs on the encoder callback thread).
    private static final class OutFrame {
        final byte[] data;
        final int len;
        final long ptsUs;
        final int flags;
        final int w, h;

        OutFrame(byte[] data, int len, long ptsUs, int flags, int w, int h) {
            this.data = data;
            this.len = len;
            this.ptsUs = ptsUs;
            this.flags = flags;
            this.w = w;
            this.h = h;
        }
    }

    // Encoded payload buffers are pooled between the codec callback and the writer thread so the
    // phone does not allocate ~3 MB/s of byte[] garbage during a 60 fps session.
    private final Object poolLock = new Object();
    private final ArrayDeque<byte[]> dataPool = new ArrayDeque<>();
    private static final int DATA_POOL_MAX = 24;

    private byte[] acquireData(int size) {
        synchronized (poolLock) {
            for (java.util.Iterator<byte[]> it = dataPool.iterator(); it.hasNext(); ) {
                byte[] b = it.next();
                if (b.length >= size && b.length <= size * 3 + 8192) {
                    it.remove();
                    return b;
                }
            }
        }
        return new byte[size];
    }

    private void recycleData(byte[] b) {
        if (b == null) return;
        synchronized (poolLock) {
            if (dataPool.size() < DATA_POOL_MAX) dataPool.addLast(b);
        }
    }

    private final Object queueLock = new Object();
    private final ArrayDeque<OutFrame> sendQueue = new ArrayDeque<>();
    private final long maxQueueBytes;
    private long queuedBytes = 0;
    private Thread writerThread;
    private volatile boolean writerRunning = false;
    private boolean writerStarted = false;

    private HandlerThread encThread;
    private volatile Handler encHandler;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private DisplayManager displayManager;
    private MediaCodec encoder;
    private Surface inputSurface;
    private GlPacer pacer;
    private VirtualDisplay virtualDisplay;
    private boolean running = false;
    private volatile boolean sendFailed = false;

    private int rotation = -1;
    private int encW, encH, encDpi;   // encoder input surface size + scaled density
    private volatile int encoderFps = 60; // 60 on capable encoders, 30 on 1080p30-limited ones
    private int vdW, vdH, vdDpi;      // VirtualDisplay size = exact captured content size
    private long generation = 0;
    private boolean configSentForGen = false;
    private boolean restartPending = false;

    /**
     * Fixed capture VirtualDisplay (API 32+): MediaProjection scales the captured content
     * uniformly to fit and centers it inside the VirtualDisplay/Surface. Resizing and
     * re-surfacing a mirrored VirtualDisplay on rotation is unreliable on some OEM ROMs
     * (HyperOS/MIUI): SurfaceFlinger can keep composing with the previous display size's
     * letterbox projection (~46% scale), leaving the picture shrunk into a corner (bottom-left
     * in landscape, top-right in portrait) until another rotation happens to fix it. To make
     * rotation deterministic the VirtualDisplay is created ONCE at a fixed size large enough
     * for either orientation at (almost) the encoder's target resolution and is never resized
     * or re-surfaced. The phone pacer crops the active region (see cropX/Y/W/H) and draws it
     * onto the new orientation's encoder surface; only the encoder + GL pacer binding change.
     *   portrait  1268x2756 -> fit 883x1920  (centered horizontally)
     *   landscape 2756x1268 -> fit 2352x1082 (centered vertically)
     */
    private static final int VD_FIXED_W = 2352;
    private static final int VD_FIXED_H = 1920;
    /** Inset (source px) inside the computed active rect so rounding never shows black bars. */
    private static final float VD_CROP_INSET_PX = 3f;
    private final boolean fixedVdMode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2; // API 32+
    /**
     * API < 32: the VirtualDisplay draws straight into the encoder input surface (no GL pacer
     * hop). On Android 9 TV boxes the extra SurfaceTexture round-trip capped mirroring at a few
     * frames per second; direct surface input keeps the hardware encoder fed at its full rate.
     */
    private final boolean directVdMode = !fixedVdMode;
    /**
     * API 34+ has MediaProjection.Callback.onCapturedContentResize which drives every rotation
     * restart; on older versions the DisplayListener fallback is used instead.
     */
    private final boolean useContentResizeCallback = Build.VERSION.SDK_INT >= 34;
    /** Current captured content size (phone panel in the current rotation). */
    private int contentW = 0, contentH = 0;
    /** Active picture rectangle inside the pacer input in quad-UV space (x, y from bottom, w, h). */
    private float cropX = 0f, cropY = 0f, cropW = 1f, cropH = 1f;

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int displayId) {
        }

        @Override
        public void onDisplayRemoved(int displayId) {
        }

        @Override
        public void onDisplayChanged(int displayId) {
            if (!running || displayId != Display.DEFAULT_DISPLAY) return;
            // API 34+: onCapturedContentResize drives every rotation restart.
            if (useContentResizeCallback) return;
            final Display d = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
            if (d == null) return;
            final int r = d.getRotation();
            if (r == rotation || restartPending) return;
            restartPending = true;
            encHandler.postDelayed(restartRunnable, 280);
        }
    };

    private final Runnable restartRunnable = new Runnable() {
        @Override
        public void run() {
            restartPending = false;
            if (!running) return;
            Display d = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
            if (d == null) return;
            int r = d.getRotation();
            if (r == rotation) return;
            restartEncoder(0, 0);
        }
    };

    public VideoEncoder(Context ctx, android.media.projection.MediaProjection projection,
                        OutputStream out, int bitrateMbps, boolean highLatency, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.projection = projection;
        this.out = out;
        this.bitrateMbps = bitrateMbps;
        this.highLatency = highLatency;
        this.lowLatency = !highLatency;
        // Low latency (game): 512 KB absorbs key-frame bursts and heavy-scene frames without ever
        // stalling the encoder callback thread (the old 128 KB budget was smaller than a single
        // key-frame, so every key-frame stalled the encoder and added spikes); the writer thread
        // still drains immediately, so the queue stays near zero on a fast LAN. High latency
        // (movies): ~1 MB absorbs big key-frames and scene changes without stalling the encoder.
        this.maxQueueBytes = highLatency ? 1024 * 1024 : 512 * 1024;
        this.listener = listener;
    }

    public void start() {
        if (running) return;
        running = true;
        startWriter();
        encThread = new HandlerThread("LeanMirrorEncoder", android.os.Process.THREAD_PRIORITY_DISPLAY);
        encThread.start();
        encHandler = new Handler(encThread.getLooper());
        displayManager = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        encHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!useContentResizeCallback) {
                    displayManager.registerDisplayListener(displayListener, encHandler);
                }
                startPipeline();
            }
        });
    }

    public void stop() {
        if (!running && encThread == null) return;
        running = false;
        Handler h = encHandler;
        if (h != null) {
            h.removeCallbacks(restartRunnable);
            h.post(new Runnable() {
                @Override
                public void run() {
                    releasePipeline();
                    try {
                        displayManager.unregisterDisplayListener(displayListener);
                    } catch (Throwable ignored) {
                    }
                }
            });
        }
        if (encThread != null) {
            encThread.quitSafely();
            try {
                encThread.join(900);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            encThread = null;
        }
        encHandler = null;
        stopWriter();
    }

    private void startWriter() {
        synchronized (queueLock) {
            if (writerStarted) return;
            writerStarted = true;
            writerRunning = true;
            sendQueue.clear();
            queuedBytes = 0;
            sendFailed = false;
        }
        writerThread = new Thread(new Runnable() {
            @Override
            public void run() {
                writerLoop();
            }
        }, "LeanMirrorVideoTx");
        writerThread.start();
    }

    private void stopWriter() {
        Thread t;
        synchronized (queueLock) {
            writerRunning = false;
            queueLock.notifyAll();
        }
        t = writerThread;
        writerThread = null;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(900);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (queueLock) {
            writerStarted = false;
            OutFrame f;
            while ((f = sendQueue.pollFirst()) != null) recycleData(f.data);
            queuedBytes = 0;
        }
    }

    /** Writer thread: drains the encoded-frame queue to the TCP socket in order. */
    private void writerLoop() {
        byte[] header = new byte[24];
        ByteBuffer hb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN);
        while (true) {
            OutFrame f;
            synchronized (queueLock) {
                while (sendQueue.isEmpty()) {
                    if (!writerRunning) return;
                    try {
                        queueLock.wait(200);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                f = sendQueue.pollFirst();
                queuedBytes -= f.len;
                queueLock.notifyAll();
            }
            if (sendFailed) {
                recycleData(f.data);
                continue;
            }
            hb.clear();
            hb.putInt(f.len);
            hb.putLong(f.ptsUs);
            hb.putInt(f.flags);
            hb.putInt(f.w);
            hb.putInt(f.h);
            try {
                out.write(header);
                out.write(f.data, 0, f.len);
                out.flush();
            } catch (IOException e) {
                if (!sendFailed) {
                    sendFailed = true;
                    if (listener != null && running) listener.onVideoError(ctx.getString(R.string.err_connection_lost));
                }
                recycleData(f.data);
                continue;
            }
            recycleData(f.data);
        }
    }

    private int bitrateForQuality() {
        return Math.max(1, bitrateMbps) * 1_000_000;
    }

    /**
     * Capture boxes per orientation. Landscape gets 1080 px of height (width up to 2352 so a 20:9
     * phone lands on 2344x1080): the TV's Fill 16:9 crop then shows a native 1920x1080 source.
     * Portrait fits inside 1080x1920 (880x1920) and is always shown whole (fit) on the TV.
     */
    private int[] maxBoxForOrientation(boolean landscape) {
        // TV boxes mirror through a slow SurfaceFlinger composition path: 1080p caps out around
        // 6-10 fps, while 720p roughly doubles it. Phones/tablets keep 1080p.
        boolean tvLike = false;
        try {
            PackageManager pm = ctx.getPackageManager();
            tvLike = pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
                    || pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION);
        } catch (Throwable ignored) {
        }
        if (!tvLike) {
            try {
                int uiMode = ctx.getResources().getConfiguration().uiMode
                        & android.content.res.Configuration.UI_MODE_TYPE_MASK;
                tvLike = uiMode == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION;
            } catch (Throwable ignored) {
            }
        }
        if (tvLike) {
            return landscape ? new int[]{1280, 720} : new int[]{720, 1280};
        }
        return landscape ? new int[]{2352, 1080} : new int[]{1080, 1920};
    }

    private boolean isLowLatencyMode() {
        return lowLatency;
    }

    // ---------------------------------------------------------------------------------------------
    // Everything below runs on encHandler unless noted.
    // ---------------------------------------------------------------------------------------------
    /**
     * Called from MediaProjection.Callback.onCapturedContentResize (API 34+): the system reports
     * the exact captured content size right as the display rotates. In fixed-VirtualDisplay mode
     * the VirtualDisplay is never touched again (no resize, no setSurface): we only recompute the
     * active crop rectangle and swap the encoder + pacer binding, so the rotation is deterministic
     * and fast. (Legacy API &lt; 32 devices use the DisplayListener fallback below.)
     */
    public void onCapturedContentResize(final int width, final int height) {
        if (!running || width <= 0 || height <= 0) return;
        Handler h = encHandler;
        if (h == null) return;
        h.post(new Runnable() {
            @Override
            public void run() {
                if (!running) return;
                if (width == contentW && height == contentH) {
                    // Initial callback for the current pipeline or rotated back to the current
                    // orientation: nothing to do.
                    return;
                }
                restartEncoder(width, height);
            }
        });
    }

    /**
     * Computes the active picture rectangle inside the fixed VirtualDisplay buffer for content
     * size cw x ch: MediaProjection uniformly scales the content to fit the VirtualDisplay and
     * centers it. Output is in quad-UV space (u from left, v from bottom, width, height) with a
     * small inset so rounding of the system's fit rectangle never leaks black letterbox pixels.
     */
    private void computeCrop(int cw, int ch) {
        if (!fixedVdMode || cw <= 0 || ch <= 0) {
            cropX = 0f;
            cropY = 0f;
            cropW = 1f;
            cropH = 1f;
            return;
        }
        float vw = VD_FIXED_W, vh = VD_FIXED_H;
        float s = Math.min(vw / cw, vh / ch);
        float sw = cw * s;
        float sh = ch * s;
        float offX = (vw - sw) * 0.5f;
        float offY = (vh - sh) * 0.5f;
        float left = Math.max(0f, offX + VD_CROP_INSET_PX);
        float right = Math.min(vw, offX + sw - VD_CROP_INSET_PX);
        float top = Math.max(0f, offY + VD_CROP_INSET_PX);
        float bottom = Math.min(vh, offY + sh - VD_CROP_INSET_PX);
        if (right <= left + 1f || bottom <= top + 1f) {
            cropX = 0f;
            cropY = 0f;
            cropW = 1f;
            cropH = 1f;
            return;
        }
        cropX = left / vw;
        cropY = 1f - bottom / vh;          // quad v=0 is the bottom of the picture
        cropW = (right - left) / vw;
        cropH = (bottom - top) / vh;
    }

    private void computeTargetSize(int cw, int ch) {
        Display display = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
        Point real = new Point();
        if (display != null) display.getRealSize(real);
        rotation = display != null ? display.getRotation() : Surface.ROTATION_0;
        int w, h;
        if (cw > 0 && ch > 0) {
            // Authoritative size from MediaProjection (already in the current orientation).
            w = cw;
            h = ch;
        } else {
            w = real.x;
            h = real.y;
            // Newer Android versions return getRealSize() already rotated to the current
            // orientation, older ones return natural size. On phones natural size is portrait, so
            // only ROTATION_90/270 need a swap; TVs/tablets with a landscape panel are already
            // landscape at ROTATION_0 and must not be forced to portrait.
            boolean wantLandscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270;
            if (wantLandscape && w < h) {
                int t = w; w = h; h = t;
            }
        }
        contentW = w;
        contentH = h;
        boolean landscape = w >= h;
        // Landscape: map the full phone (20:9) onto 1080 px of height (e.g. 2344x1080 on a
        // 2756x1268 phone) so the 16:9 center the TV shows in "Preencher 16:9" is native
        // 1920x1080. Portrait: fit inside 1080x1920 (880x1920), shown whole on the TV.
        int[] box = maxBoxForOrientation(landscape);
        int maxW = box[0];
        int maxH = box[1];
        float scale = Math.min(1f, Math.min(maxW / (float) w, maxH / (float) h));
        encW = align16(Math.round(w * scale));
        encH = align16(Math.round(h * scale));
        int origDpi = ctx.getResources().getDisplayMetrics().densityDpi;
        encDpi = Math.max(120, Math.round(origDpi * scale));
        if (fixedVdMode) {
            // VirtualDisplay keeps its fixed size for the whole session (never resized/rebound).
            vdW = VD_FIXED_W;
            vdH = VD_FIXED_H;
            vdDpi = origDpi;
            computeCrop(w, h);
        } else {
            // Legacy (< API 32): VirtualDisplay draws directly into the encoder input surface,
            // sized to the (16-px aligned) encoder dimensions.
            vdW = encW;
            vdH = encH;
            vdDpi = encDpi;
            cropX = 0f;
            cropY = 0f;
            cropW = 1f;
            cropH = 1f;
        }
    }

    private void startPipeline() {
        if (!running) return;
        try {
            computeTargetSize(0, 0);
            encoder = createAndConfigureEncoder();
            // createInputSurface() is only valid in the Configured state (before start()).
            inputSurface = encoder.createInputSurface();
            if (directVdMode) {
                // API < 32: hand the encoder input surface straight to the VirtualDisplay.
                encoder.start();
                generation++;
                configSentForGen = false;
                virtualDisplay = projection.createVirtualDisplay("LeanMirror", vdW, vdH, vdDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, inputSurface, null, encHandler);
            } else {
                GlPacer p = new GlPacer(vdW, vdH, encoderFps, pacerListener);
                if (!p.start()) throw new IOException("frame pacer init failed");
                if (!p.bindEncoder(inputSurface, encW, encH, cropX, cropY, cropW, cropH)) {
                    throw new IOException("frame pacer bind failed");
                }
                pacer = p;
                Surface vdSurface = p.getInputSurface();
                if (vdSurface == null) throw new IOException("frame pacer surface missing");
                encoder.start();
                p.setDrawingEnabled(true);
                generation++;
                configSentForGen = false;
                virtualDisplay = projection.createVirtualDisplay("LeanMirror", vdW, vdH, vdDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, vdSurface, null, encHandler);
            }
            if (listener != null) {
                listener.onVideoStatus(encW + "x" + encH + " @ " + encoderFps + " fps");
            }
        } catch (Throwable t) {
            releasePipeline();
            if (running && listener != null) {
                listener.onVideoError(ctx.getString(R.string.err_encoder_init, String.valueOf(t.getMessage())));
            }
        }
    }

    private final GlPacer.Listener pacerListener = new GlPacer.Listener() {
        @Override
        public void onPacerError(String message) {
            if (running && listener != null) {
                listener.onVideoError(ctx.getString(R.string.err_encoder_init, "pacer: " + message));
            }
        }
    };

    /** Legacy (< API 32 only): resize + rebind the VirtualDisplay on the main thread and wait. */
    private void applyVirtualDisplayResize(final int fw, final int fh, final int fdpi, final Surface newVdSurface) {
        Runnable apply = new Runnable() {
            @Override
            public void run() {
                VirtualDisplay vd = virtualDisplay;
                if (vd == null) return;
                try {
                    vd.resize(fw, fh, fdpi);
                    vd.setSurface(newVdSurface);
                } catch (Throwable t) {
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            apply.run();
        } else {
            final CountDownLatch done = new CountDownLatch(1);
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        apply.run();
                    } finally {
                        done.countDown();
                    }
                }
            });
            try {
                done.await(800, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Rebuilds the encoder for a new rotation. Fixed-VD mode (API 32+): keeps the VirtualDisplay
     * and the pacer's SurfaceTexture untouched and only rebinds the pacer to the new encoder
     * input surface with the new crop rectangle (the old encoder keeps streaming until the new
     * one is ready, and the old pipeline is restored if anything fails). Legacy mode (< API 32)
     * additionally resizes/rebinds the VirtualDisplay.
     */
    private void restartEncoder(int newContentW, int newContentH) {
        MediaCodec oldEncoder = encoder;
        Surface oldSurface = inputSurface;
        GlPacer oldPacer = pacer;
        final int oEncW = encW, oEncH = encH;
        final float oCropX = cropX, oCropY = cropY, oCropW = cropW, oCropH = cropH;
        final int oContentW = contentW, oContentH = contentH;
        GlPacer newPacer = null;
        boolean bound = false;
        try {
            computeTargetSize(newContentW, newContentH);
            MediaCodec newEncoder = createAndConfigureEncoder();
            Surface newSurface = newEncoder.createInputSurface();
            if (directVdMode) {
                // Legacy direct mode: start the new encoder and point the VirtualDisplay at its
                // input surface (resize + setSurface on the main thread).
                newEncoder.start();
                applyVirtualDisplayResize(vdW, vdH, vdDpi, newSurface);
            } else if (fixedVdMode) {
                GlPacer p = pacer;
                if (p == null) throw new IOException("pacer not running");
                if (!p.bindEncoder(newSurface, encW, encH, cropX, cropY, cropW, cropH)) {
                    throw new IOException("pacer bind failed");
                }
                bound = true;
                newEncoder.start();
                p.setDrawingEnabled(true);
            } else {
                newPacer = new GlPacer(vdW, vdH, encoderFps, pacerListener);
                if (!newPacer.start()) throw new IOException("frame pacer init failed");
                if (!newPacer.bindEncoder(newSurface, encW, encH, 0f, 0f, 1f, 1f)) {
                    throw new IOException("frame pacer bind failed");
                }
                Surface newVdSurface = newPacer.getInputSurface();
                if (newVdSurface == null) throw new IOException("frame pacer surface missing");
                newEncoder.start();
                newPacer.setDrawingEnabled(true);
                applyVirtualDisplayResize(vdW, vdH, vdDpi, newVdSurface);
            }
            // Callbacks of the new encoder are delivered on encHandler (this thread), so they only
            // run after this method returns - once `encoder` below points at the new codec.
            encoder = newEncoder;
            inputSurface = newSurface;
            if (newPacer != null) pacer = newPacer;
            generation++;
            configSentForGen = false;
            if (listener != null) listener.onVideoStatus(encW + "x" + encH + " @ " + encoderFps + " fps");
        } catch (Throwable t) {
            if (newPacer != null) {
                try {
                    newPacer.release();
                } catch (Throwable ignored) {
                }
            }
            // Fixed-VD mode: restore the previous encoder binding so the old stream keeps running.
            encW = oEncW;
            encH = oEncH;
            cropX = oCropX;
            cropY = oCropY;
            cropW = oCropW;
            cropH = oCropH;
            contentW = oContentW;
            contentH = oContentH;
            if (fixedVdMode && bound && oldSurface != null && oldSurface.isValid()) {
                try {
                    GlPacer p = pacer;
                    if (p != null && p.bindEncoder(oldSurface, oEncW, oEncH, oCropX, oCropY, oCropW, oCropH)) {
                        p.setDrawingEnabled(true);
                    }
                } catch (Throwable ignored) {
                }
            }
            if (!fixedVdMode) {
                // Legacy (< API 32): recreate the pipeline from scratch (allowed there).
                releasePipeline();
                startPipeline();
            }
            return;
        }
        if (oldPacer != null && oldPacer != pacer) {
            try {
                oldPacer.release();
            } catch (Throwable ignored) {
            }
        }
        if (oldEncoder != null) {
            try {
                oldEncoder.stop();
            } catch (Throwable ignored) {
            }
            try {
                oldEncoder.release();
            } catch (Throwable ignored) {
            }
        }
        if (oldSurface != null) {
            try {
                oldSurface.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private void releasePipeline() {
        generation++;
        contentW = 0;
        contentH = 0;
        cropX = 0f;
        cropY = 0f;
        cropW = 1f;
        cropH = 1f;
        VirtualDisplay vd = virtualDisplay;
        virtualDisplay = null;
        if (vd != null) {
            try {
                vd.release();
            } catch (Throwable ignored) {
            }
        }
        GlPacer gp = pacer;
        pacer = null;
        if (gp != null) {
            try {
                gp.release();
            } catch (Throwable ignored) {
            }
        }
        MediaCodec mc = encoder;
        encoder = null;
        if (mc != null) {
            try {
                mc.stop();
            } catch (Throwable ignored) {
            }
            try {
                mc.release();
            } catch (Throwable ignored) {
            }
        }
        Surface s = inputSurface;
        inputSurface = null;
        if (s != null) {
            try {
                s.release();
            } catch (Throwable ignored) {
            }
        }
        configSentForGen = false;
    }

    private static int align16(int v) {
        int a = (v / 16) * 16;
        if (a < 64) a = 64;
        return a; // hardware H.264 encoders (e.g. Amlogic OMX) require 16-pixel alignment
    }

    private MediaCodec createEncoder() throws IOException {
        MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
        MediaCodecInfo best = null;
        int bestScore = -1;
        for (MediaCodecInfo info : list.getCodecInfos()) {
            if (!info.isEncoder()) continue;
            boolean supports = false;
            for (String t : info.getSupportedTypes()) {
                if (MIME.equalsIgnoreCase(t)) {
                    supports = true;
                    break;
                }
            }
            if (!supports) continue;
            String name = info.getName();
            int score = 0;
            if (!name.startsWith("OMX.google.") && !name.startsWith("c2.android.") && !name.startsWith("OMX.SEC.")) {
                score += 10;
            }
            if (name.startsWith("c2.")) score += 3;
            if (name.contains("avc") || name.contains("h264") || name.contains("264")) score += 1;
            if (name.toLowerCase().contains("secure")) score -= 5;
            if (score > bestScore) {
                bestScore = score;
                best = info;
            }
        }
        if (best != null) {
            return MediaCodec.createByCodecName(best.getName());
        }
        return MediaCodec.createEncoderByType(MIME);
    }

    /** Picks the highest frame rate this encoder supports at the target size (60, else 30...). */
    private int pickEncoderFps(MediaCodec codec) {
        try {
            MediaCodecInfo info = codec.getCodecInfo();
            MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(MIME);
            MediaCodecInfo.VideoCapabilities vc = caps.getVideoCapabilities();
            if (vc != null) {
                int[] candidates = {60, 30, 25, 24, 20, 15};
                for (int fps : candidates) {
                    try {
                        if (vc.areSizeAndRateSupported(encW, encH, fps)) return fps;
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return 60;
    }

    private MediaCodec createAndConfigureEncoder() throws IOException {
        MediaCodec first = createEncoder();
        encoderFps = pickEncoderFps(first);
        first.setCallback(codecCallback, encHandler);
        try {
            first.configure(buildFormat(first, true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            return first;
        } catch (Throwable fullFailure) {
            try {
                first.release();
            } catch (Throwable ignored) {
            }
        }
        MediaCodec second = createEncoder();
        encoderFps = pickEncoderFps(second);
        second.setCallback(codecCallback, encHandler);
        second.configure(buildFormat(second, false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        return second;
    }

    private MediaFormat buildFormat(MediaCodec codec, boolean full) {
        int bitrate = bitrateForQuality();
        MediaFormat fmt = MediaFormat.createVideoFormat(MIME, encW, encH);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, encoderFps);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, isLowLatencyMode() ? 1 : 2); // longer GOP in movie mode = fewer huge I-frames
        boolean cbrSupported = false;
        boolean vbrSupported = false;
        try {
            MediaCodecInfo info = codec.getCodecInfo();
            MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(MIME);
            MediaCodecInfo.EncoderCapabilities encCaps = caps.getEncoderCapabilities();
            if (encCaps != null) {
                cbrSupported = encCaps.isBitrateModeSupported(
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
                vbrSupported = encCaps.isBitrateModeSupported(
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
            }
            if (full) {
                int profile = pickProfile(caps);
                if (profile != -1) {
                    fmt.setInteger(MediaFormat.KEY_PROFILE, profile);
                    int level = pickLevel(caps, profile);
                    if (level != -1) fmt.setInteger(MediaFormat.KEY_LEVEL, level);
                }
            }
        } catch (Throwable t) {
        }
        // Always VBR: constant bitrate starves big scene changes (blocks); VBR gives complex
        // frames more bits while the average stays at the chosen bitrate.
        int bitrateMode = vbrSupported ? MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                : MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR;
        fmt.setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode);
        if (full) {
            try {
                if (highLatency) {
                    // Movie mode: allow VBR peaks up to 1.75x the average (capped at 64 Mbps) so
                    // full-screen changes stay sharp; the deep TV/phone buffers absorb the burst.
                    int peak = (int) Math.min((long) bitrate * 7 / 4, 64_000_000L);
                    fmt.setInteger("max-bitrate", Math.max(peak, bitrate));
                }
                fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0); // no B-frames = no reorder latency
                if (lowLatency) fmt.setInteger(MediaFormat.KEY_LATENCY, 0);
                fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
                fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, encoderFps);
                fmt.setInteger(MediaFormat.KEY_MAX_FPS_TO_ENCODER, encoderFps);
            } catch (Throwable ignored) {
            }
        }

        return fmt;
    }

    private static int pickProfile(MediaCodecInfo.CodecCapabilities caps) {
        boolean high = false, main = false, baseline = false;
        for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
            if (pl.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh) high = true;
            if (pl.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileMain) main = true;
            if (pl.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline) baseline = true;
        }
        if (high) return MediaCodecInfo.CodecProfileLevel.AVCProfileHigh;
        if (main) return MediaCodecInfo.CodecProfileLevel.AVCProfileMain;
        if (baseline) return MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline;
        return -1;
    }

    private int pickLevel(MediaCodecInfo.CodecCapabilities caps, int profile) {
        // Required macroblocks per second and per frame for 60 fps at encW x encH.
        long mbsPerFrame = ((long) ((encW + 15) / 16)) * ((encH + 15) / 16);
        long mbsPerSec = mbsPerFrame * encoderFps;
        int required = 0;
        int[] levels = {
                MediaCodecInfo.CodecProfileLevel.AVCLevel31,
                MediaCodecInfo.CodecProfileLevel.AVCLevel32,
                MediaCodecInfo.CodecProfileLevel.AVCLevel4,
                MediaCodecInfo.CodecProfileLevel.AVCLevel41,
                MediaCodecInfo.CodecProfileLevel.AVCLevel42,
                MediaCodecInfo.CodecProfileLevel.AVCLevel5,
                MediaCodecInfo.CodecProfileLevel.AVCLevel51,
                MediaCodecInfo.CodecProfileLevel.AVCLevel52
        };
        long[] maxFs = {3600, 5120, 8192, 8704, 8704, 22080, 36864, 36864};
        long[] maxMbps = {108000, 216000, 245760, 245760, 522240, 589824, 983040, 2073600};
        boolean[] supported = new boolean[levels.length];
        for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
            if (pl.profile != profile) continue;
            for (int i = 0; i < levels.length; i++) {
                if (pl.level == levels[i]) supported[i] = true;
            }
        }
        int best = -1;
        for (int i = 0; i < levels.length; i++) {
            if (!supported[i]) continue;
            best = levels[i];
            if (mbsPerFrame <= maxFs[i] && mbsPerSec <= maxMbps[i]) {
                required = levels[i];
                break;
            }
        }
        if (required != 0) return required;
        if (best != -1) return best;
        return -1;
    }

    private final MediaCodec.Callback codecCallback = new MediaCodec.Callback() {
        @Override
        public void onInputBufferAvailable(MediaCodec codec, int index) {
            // Surface input: the virtual display feeds the encoder directly.
        }

        @Override
        public void onOutputBufferAvailable(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
            if (codec != encoder) {
                try {
                    codec.releaseOutputBuffer(index, false);
                } catch (Throwable ignored) {
                }
                return;
            }
            try {
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    if (!configSentForGen && info.size > 0) {
                        ByteBuffer buf = codec.getOutputBuffer(index);
                        if (buf != null) {
                            buf.position(info.offset);
                            buf.limit(info.offset + info.size);
                            byte[] cfg = new byte[info.size];
                            buf.get(cfg);
                            sendConfig(cfg, encW, encH);
                        }
                    }
                    return;
                }
                if (info.size > 0) {
                    ByteBuffer buf = codec.getOutputBuffer(index);
                    if (buf != null) {
                        buf.position(info.offset);
                        buf.limit(info.offset + info.size);
                        int frameSize = info.size;
                        byte[] payload = acquireData(frameSize);
                        buf.get(payload, 0, frameSize);
                        long ptsUs = info.presentationTimeUs;
                        if (ptsUs <= 0) ptsUs = System.nanoTime() / 1000L;
                        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                        int frameFlags = (key ? MirrorProto.FLAG_KEYFRAME : 0)
                                | (isLowLatencyMode() ? MirrorProto.FLAG_LOW_LATENCY : 0);
                        if (!enqueueFrame(payload, frameSize, ptsUs, frameFlags, encW, encH)) {
                            recycleData(payload);
                        }
                    }
                }
            } catch (Throwable t) {
            } finally {
                try {
                    codec.releaseOutputBuffer(index, false);
                } catch (Throwable ignored) {
                }
            }
        }

        @Override
        public void onError(MediaCodec codec, MediaCodec.CodecException e) {
            if (running && codec == encoder && listener != null) {
                listener.onVideoError(ctx.getString(R.string.err_encoder_error, String.valueOf(e.getDiagnosticInfo())));
            }
        }

        @Override
        public void onOutputFormatChanged(MediaCodec codec, MediaFormat format) {
            if (codec != encoder) return;
            try {
                byte[] csd0 = readBuffer(format.getByteBuffer("csd-0"));
                byte[] csd1 = readBuffer(format.getByteBuffer("csd-1"));
                if ((csd0 != null && csd0.length > 0) || (csd1 != null && csd1.length > 0)) {
                    int n0 = csd0 != null ? csd0.length : 0;
                    int n1 = csd1 != null ? csd1.length : 0;
                    byte[] cfg = new byte[n0 + n1];
                    if (n0 > 0) System.arraycopy(csd0, 0, cfg, 0, n0);
                    if (n1 > 0) System.arraycopy(csd1, 0, cfg, n0, n1);
                    sendConfig(cfg, encW, encH);
                }
            } catch (Throwable t) {
            }
        }
    };

    private static byte[] readBuffer(ByteBuffer b) {
        if (b == null) return null;
        ByteBuffer dup = b.duplicate();
        byte[] out = new byte[dup.remaining()];
        dup.get(out);
        return out;
    }

    private void sendConfig(byte[] cfg, int w, int h) {
        if (cfg == null || cfg.length == 0) return;
        boolean ok = enqueueFrame(cfg, cfg.length, 0L, MirrorProto.FLAG_CODEC_CONFIG
                | (isLowLatencyMode() ? MirrorProto.FLAG_LOW_LATENCY : 0), w, h);
        if (ok) {
            configSentForGen = true;
        }
    }

    /**
     * Queues one wire frame for the writer thread. When the queue budget is exceeded this waits
     * briefly for the network to drain (backpressure to the encoder) instead of corrupting the
     * stream by dropping isolated P-frames.
     */
    private boolean enqueueFrame(byte[] payload, int len, long ptsUs, int flags, int w, int h) {
        if (sendFailed) return false;
        synchronized (queueLock) {
            while (writerRunning && queuedBytes > 0 && queuedBytes + len > maxQueueBytes) {
                try {
                    queueLock.wait(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            if (!writerRunning || sendFailed) return false;
            sendQueue.addLast(new OutFrame(payload, len, ptsUs, flags, w, h));
            queuedBytes += len;
            queueLock.notifyAll();
        }
        return true;
    }
}
