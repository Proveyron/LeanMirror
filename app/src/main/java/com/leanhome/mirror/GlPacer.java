package com.leanhome.mirror;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Frame-rate governor placed between MediaProjection's VirtualDisplay and the H.264 encoder.
 *
 * The VirtualDisplay mirrors the physical panel, so on 90/120 Hz phones it produces 90-120 fps.
 * Feeding that into the encoder overflows the TV's decoder (which is limited to ~60 fps at
 * 1080p-class resolutions) and adds hundreds of ms of latency. This pacer receives the mirror
 * frames through a SurfaceTexture and redraws at most 60 times per second into the encoder's
 * input surface, timestamping every draw with System.nanoTime() so the receiver gets a clean,
 * evenly paced 60 fps stream on any phone.
 *
 * Fixed VirtualDisplay mode: the SurfaceTexture + Surface returned by {@link #getInputSurface()}
 * are created ONCE and stay attached to the VirtualDisplay for the whole session; the
 * VirtualDisplay is never resized or re-surfaced (resizing/rebinding a mirrored VirtualDisplay
 * can leave SurfaceFlinger's mirror composition stuck on a letterbox projection on some OEM
 * ROMs). The VirtualDisplay stays at a fixed size big enough for both orientations; on rotation
 * the system scales the new content uniformly to fit and centers it, and {@link #bindEncoder}
 * switches the pacer to the new encoder surface while telling the shader which sub-rectangle of
 * the fixed buffer holds the active phone picture (uniform crop).
 */
public final class GlPacer {
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    /** How long bindEncoder waits for the pacer thread to switch surfaces. */
    private static final long BIND_TIMEOUT_MS = 1500L;

    public interface Listener {
        void onPacerError(String message);
    }

    private static final float[] QUAD = {
            // x, y, u, v  (triangle strip)
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
    };

    private final int srcWidth;
    private final int srcHeight;
    private final int maxFps;
    private final Listener listener;

    private final Object lock = new Object();
    private boolean frameAvailable = false;
    private volatile boolean running = false;
    private volatile boolean ready = false;
    private volatile boolean failed = false;
    private volatile Surface inputSurface;
    private volatile boolean drawingEnabled = false;

    /** Encoder surface switch request, handled on the pacer thread. */
    private static final class BindRequest {
        final Surface encoderSurface;
        final int dstW, dstH;
        final float cropX, cropY, cropW, cropH;
        final CountDownLatch done = new CountDownLatch(1);
        boolean ok = false;

        BindRequest(Surface encoderSurface, int dstW, int dstH,
                    float cropX, float cropY, float cropW, float cropH) {
            this.encoderSurface = encoderSurface;
            this.dstW = dstW;
            this.dstH = dstH;
            this.cropX = cropX;
            this.cropY = cropY;
            this.cropW = cropW;
            this.cropH = cropH;
        }
    }

    private BindRequest pendingBind;

    private Thread thread;
    private HandlerThread callbackThread;
    private Handler callbackHandler;
    private CountDownLatch readyLatch;

    // GL thread only
    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLConfig eglConfig;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private int program = 0;
    private int texId = 0;
    private int aPos = -1, aTex = -1, uTexMatrix = -1, uTex = -1, uCrop = -1;
    private FloatBuffer vertexBuf;
    private SurfaceTexture surfaceTexture;
    private final float[] stMatrix = new float[16];
    private int dstW = 0, dstH = 0;
    private float cropX = 0f, cropY = 0f, cropW = 1f, cropH = 1f;

    public GlPacer(int srcWidth, int srcHeight, Listener listener) {
        this(srcWidth, srcHeight, 60, listener);
    }

    /** maxFps: encoder ceiling (60 on phones, 30 on devices whose encoder cannot do 1080p60). */
    public GlPacer(int srcWidth, int srcHeight, int maxFps, Listener listener) {
        this.srcWidth = srcWidth;
        this.srcHeight = srcHeight;
        this.maxFps = Math.max(15, Math.min(60, maxFps));
        this.listener = listener;
    }

    /** Starts the pacer thread (EGL context only; the encoder surface is attached via bindEncoder). */
    public boolean start() {
        running = true;
        readyLatch = new CountDownLatch(1);
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                renderLoop();
            }
        }, "LeanMirrorPacer");
        thread.setPriority(Thread.MAX_PRIORITY - 2); // near display priority
        thread.start();
        try {
            readyLatch.await(2000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        if (!ready || failed) {
            return false;
        }
        return true;
    }

    /**
     * Rebinds the pacer to a new encoder input surface and updates the destination size and the
     * crop rectangle (in quad UV space: x from left, y from BOTTOM, width, height) applied
     * before the SurfaceTexture transform matrix. Synchronous on the pacer thread; drawing is
     * paused until {@link #setDrawingEnabled(boolean)} is called with true. On the first bind the
     * SurfaceTexture + input Surface for the VirtualDisplay are created here; afterwards the same
     * SurfaceTexture/Surface keep receiving frames from the VirtualDisplay untouched.
     */
    public boolean bindEncoder(Surface encoderSurface, int dstW, int dstH,
                               float cropX, float cropY, float cropW, float cropH) {
        if (!running || encoderSurface == null || !encoderSurface.isValid()) return false;
        BindRequest req = new BindRequest(encoderSurface, dstW, dstH, cropX, cropY, cropW, cropH);
        drawingEnabled = false;
        synchronized (lock) {
            if (pendingBind != null) {
                // A newer bind supersedes an unprocessed one; fail the stale waiter.
                BindRequest stale = pendingBind;
                stale.ok = false;
                stale.done.countDown();
            }
            pendingBind = req;
            lock.notifyAll();
        }
        try {
            if (!req.done.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                return false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return req.ok;
    }

    /** The Surface handed to MediaProjection's createVirtualDisplay (created on first bind). */
    public Surface getInputSurface() {
        return inputSurface;
    }

    /** Re-enables drawing after the new encoder has been started. */
    public void setDrawingEnabled(boolean enabled) {
        drawingEnabled = enabled;
        synchronized (lock) {
            lock.notifyAll();
        }
    }

    public void release() {
        running = false;
        drawingEnabled = false;
        synchronized (lock) {
            lock.notifyAll();
        }
        Thread t = thread;
        thread = null;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(800);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        HandlerThread cb = callbackThread;
        callbackThread = null;
        callbackHandler = null;
        if (cb != null) cb.quitSafely();
    }

    private void renderLoop() {
        try {
            initEgl();
            ready = true;
            readyLatch.countDown();
            // Low-latency pacing: draw every incoming frame immediately (no deadline scheduling
            // delay). Frames arriving faster than the encoder ceiling (e.g. 120 Hz UI animations,
            // or 60 Hz on a 30 fps encoder like the Amlogic 1080p encoder) are skipped so the
            // encoder and receiver are never overwhelmed; frames at the ceiling pass untouched.
            final long minDrawGapNs = maxFps >= 60 ? 12_000_000L
                    : (long) ((1_000_000_000.0 / maxFps) * 0.90);
            long lastDrawNs = 0;
            while (running) {
                BindRequest cmd = null;
                synchronized (lock) {
                    while (running && !frameAvailable && pendingBind == null) {
                        try {
                            lock.wait(120);
                        } catch (InterruptedException ie) {
                            return;
                        }
                    }
                    if (!running) break;
                    if (pendingBind != null) {
                        cmd = pendingBind;
                        pendingBind = null;
                    } else {
                        frameAvailable = false;
                    }
                }
                if (cmd != null) {
                    boolean ok = false;
                    try {
                        ok = doBind(cmd);
                    } catch (Throwable t) {
                    }
                    cmd.ok = ok;
                    cmd.done.countDown();
                    if (!ok && running && listener != null) {
                        listener.onPacerError("encoder surface bind failed");
                    }
                    continue;
                }
                SurfaceTexture st = surfaceTexture;
                if (st == null) continue;
                try {
                    // Always consume incoming frames so the VirtualDisplay's BufferQueue keeps
                    // draining even while no encoder surface is active (during a rotation swap).
                    st.updateTexImage();
                } catch (Throwable t) {
                    continue;
                }
                if (!drawingEnabled || eglSurface == EGL14.EGL_NO_SURFACE || dstW <= 0 || dstH <= 0) {
                    continue;
                }
                long now = System.nanoTime();
                if (lastDrawNs != 0 && now - lastDrawNs < minDrawGapNs) {
                    continue; // another frame arrived inside the same 60 fps slot; keep the newest
                }
                st.getTransformMatrix(stMatrix);
                drawTexture(stMatrix, now);
                lastDrawNs = now;
            }
        } catch (Throwable t) {
            failed = true;
            if (listener != null) listener.onPacerError(String.valueOf(t.getMessage()));
            readyLatch.countDown();
        } finally {
            releaseEgl();
        }
    }

    private void initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw new RuntimeException("eglGetDisplay failed");
        int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) throw new RuntimeException("eglInitialize failed");
        int[] configAttribs = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            throw new RuntimeException("eglChooseConfig failed");
        }
        eglConfig = configs[0];
        int[] ctxAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
        if (eglContext == EGL14.EGL_NO_CONTEXT) throw new RuntimeException("eglCreateContext failed");

        vertexBuf = ByteBuffer.allocateDirect(QUAD.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        vertexBuf.put(QUAD).position(0);

        callbackThread = new HandlerThread("LeanMirrorPacerCb");
        callbackThread.start();
        callbackHandler = new Handler(callbackThread.getLooper());
    }

    /** Pacer GL thread: attach the encoder input surface (and on first call build the GL + ST). */
    private boolean doBind(BindRequest r) {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglContext == EGL14.EGL_NO_CONTEXT) return false;
        EGLSurface next;
        try {
            int[] surfAttribs = {EGL14.EGL_NONE};
            next = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, r.encoderSurface, surfAttribs, 0);
        } catch (Throwable t) {
            return false;
        }
        if (next == null || next == EGL14.EGL_NO_SURFACE) {
            return false;
        }
        if (!EGL14.eglMakeCurrent(eglDisplay, next, next, eglContext)) {
            try {
                EGL14.eglDestroySurface(eglDisplay, next);
            } catch (Throwable ignored) {
            }
            return false;
        }
        EGLSurface old = eglSurface;
        eglSurface = next;
        try {
            // Never wait for vsync on the encoder surface: queue frames as soon as they are drawn.
            EGL14.eglSwapInterval(eglDisplay, 0);
        } catch (Throwable ignored) {
        }
        if (old != EGL14.EGL_NO_SURFACE && old != null) {
            try {
                EGL14.eglDestroySurface(eglDisplay, old);
            } catch (Throwable ignored) {
            }
        }
        dstW = r.dstW;
        dstH = r.dstH;
        cropX = r.cropX;
        cropY = r.cropY;
        cropW = r.cropW;
        cropH = r.cropH;
        if (program == 0) ensureGl();
        return true;
    }

    /** Creates the GL program/texture and the persistent SurfaceTexture + Surface (once). */
    private void ensureGl() {
        program = buildProgram();
        aPos = GLES20.glGetAttribLocation(program, "aPos");
        aTex = GLES20.glGetAttribLocation(program, "aTex");
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix");
        uTex = GLES20.glGetUniformLocation(program, "sTex");
        uCrop = GLES20.glGetUniformLocation(program, "uCrop");

        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        texId = tex[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        surfaceTexture = new SurfaceTexture(texId);
        surfaceTexture.setDefaultBufferSize(srcWidth, srcHeight);
        surfaceTexture.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
            @Override
            public void onFrameAvailable(SurfaceTexture st) {
                synchronized (lock) {
                    frameAvailable = true;
                    lock.notifyAll();
                }
            }
        }, callbackHandler);
        inputSurface = new Surface(surfaceTexture);
    }

    private void drawTexture(float[] matrix, long ptsNs) {
        GLES20.glViewport(0, 0, dstW, dstH);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glUniform1i(uTex, 0);
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, matrix, 0);
        GLES20.glUniform4f(uCrop, cropX, cropY, cropW, cropH);
        vertexBuf.position(0);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, vertexBuf);
        GLES20.glEnableVertexAttribArray(aPos);
        vertexBuf.position(2);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, vertexBuf);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aTex);
        try {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs);
        } catch (Throwable ignored) {
        }
        EGL14.eglSwapBuffers(eglDisplay, eglSurface);
    }

    private static int buildProgram() {
        int vs = compileShader(GLES20.GL_VERTEX_SHADER,
                "attribute vec4 aPos;\n" +
                "attribute vec4 aTex;\n" +
                "uniform mat4 uTexMatrix;\n" +
                "uniform vec4 uCrop;\n" +
                "varying vec2 vTex;\n" +
                "void main() {\n" +
                "  gl_Position = aPos;\n" +
                "  vec2 tc = uCrop.xy + aTex.xy * uCrop.zw;\n" +
                "  vTex = (uTexMatrix * vec4(tc, 0.0, 1.0)).xy;\n" +
                "}\n");
        int fs = compileShader(GLES20.GL_FRAGMENT_SHADER,
                "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float;\n" +
                "varying vec2 vTex;\n" +
                "uniform samplerExternalOES sTex;\n" +
                "void main() {\n" +
                "  gl_FragColor = texture2D(sTex, vTex);\n" +
                "}\n");
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, vs);
        GLES20.glAttachShader(p, fs);
        GLES20.glLinkProgram(p);
        int[] status = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0);
        if (status[0] != GLES20.GL_TRUE) {
            throw new RuntimeException("program link failed: " + GLES20.glGetProgramInfoLog(p));
        }
        return p;
    }

    private static int compileShader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] status = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, status, 0);
        if (status[0] != GLES20.GL_TRUE) {
            throw new RuntimeException("shader compile failed: " + GLES20.glGetShaderInfoLog(s));
        }
        return s;
    }

    private void releaseEgl() {
        try {
            if (surfaceTexture != null) surfaceTexture.setOnFrameAvailableListener(null);
        } catch (Throwable ignored) {
        }
        try {
            if (inputSurface != null) inputSurface.release();
        } catch (Throwable ignored) {
        }
        try {
            if (surfaceTexture != null) surfaceTexture.release();
        } catch (Throwable ignored) {
        }
        try {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (eglSurface != EGL14.EGL_NO_SURFACE && eglSurface != null) {
                    EGL14.eglDestroySurface(eglDisplay, eglSurface);
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext);
                EGL14.eglReleaseThread();
                EGL14.eglTerminate(eglDisplay);
            }
        } catch (Throwable ignored) {
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY;
        eglContext = EGL14.EGL_NO_CONTEXT;
        eglSurface = EGL14.EGL_NO_SURFACE;
        program = 0;
        surfaceTexture = null;
        inputSurface = null;
    }
}
