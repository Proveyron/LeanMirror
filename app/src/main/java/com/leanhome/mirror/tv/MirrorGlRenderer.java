package com.leanhome.mirror.tv;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Message;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * GPU video renderer for the TV receiver.
 *
 * The Amlogic hardware video plane ignores the SurfaceView source crop, so scaling/cropping via an
 * oversized SurfaceView stretched the whole frame instead of cropping it. This renderer decodes
 * into a SurfaceTexture (1:1 pixels) and draws the frame to a full-screen SurfaceView through a
 * GLES external-OES shader, where the source crop / fit / stretch is exact on every source aspect.
 */
public final class MirrorGlRenderer {
    public interface Listener {
        /** Called (from the GL thread) with the Surface the H.264 decoder must render into. */
        void onInputSurface(Surface decoderSurface);
    }

    private static final int MSG_INIT = 1;
    private static final int MSG_SET_WINDOW = 2;
    private static final int MSG_FRAME = 3;
    private static final int MSG_REDRAW = 4;
    private static final int MSG_RELEASE = 5;
    private static final int MSG_CLEAR = 6;

    private static final String VS =
            "attribute vec4 aPos;\n" +
            "attribute vec4 aTex;\n" +
            "uniform vec2 uScale;\n" +
            "uniform mat4 uTexMatrix;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "  gl_Position = vec4(aPos.x * uScale.x, aPos.y * uScale.y, 0.0, 1.0);\n" +
            "  vTex = (uTexMatrix * vec4(aTex.xy, 0.0, 1.0)).xy;\n" +
            "}\n";

    private static final String FS =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "uniform samplerExternalOES sTex;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "  gl_FragColor = texture2D(sTex, vTex);\n" +
            "}\n";

    private static final float[] QUAD = {
            // x, y, u, v
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f,
    };

    private final Listener listener;
    private final HandlerThread thread;
    private final Handler handler;
    private final FloatBuffer quadBuf;

    // Written by any thread, read on GL thread.
    private volatile float scaleX = 1f;
    private volatile float scaleY = 1f;
    private volatile boolean released = false;

    private volatile int viewW = 0, viewH = 0;

    // GL thread only.
    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLConfig eglConfig;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface pbuffer = EGL14.EGL_NO_SURFACE;
    private EGLSurface windowSurface = EGL14.EGL_NO_SURFACE;
    private SurfaceTexture surfaceTexture;
    private volatile Surface inputSurface;
    private int texId = 0;
    private int program = 0;
    private int aPosLoc, aTexLoc, uScaleLoc, uTexMatrixLoc, uTexLoc;
    private final float[] texMatrix = new float[16];
    private boolean texMatrixValid = false;
    private boolean initialized = false;

    // Temporary latency telemetry (debug builds).
    private static final boolean LATENCY_LOG = android.util.Log.isLoggable("LMLatency", android.util.Log.DEBUG);
    private volatile long glAvailNs = 0L;
    private long glFrames = 0, glAvailToDraw = 0, glDrawSwap = 0, glReleaseToSwap = 0, glLastLogNs = 0;

    public MirrorGlRenderer(Listener listener) {
        this.listener = listener;
        quadBuf = ByteBuffer.allocateDirect(QUAD.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quadBuf.put(QUAD).position(0);
        thread = new HandlerThread("LeanMirrorGL", android.os.Process.THREAD_PRIORITY_DISPLAY);
        thread.start();
        handler = new Handler(thread.getLooper()) {
            @Override
            public void handleMessage(Message msg) {
                switch (msg.what) {
                    case MSG_INIT:
                        doInit();
                        break;
                    case MSG_SET_WINDOW:
                        doSetWindow((Surface) msg.obj, msg.arg1, msg.arg2);
                        break;
                    case MSG_FRAME:
                        doFrame();
                        break;
                    case MSG_REDRAW:
                        doRedraw();
                        break;
                    case MSG_RELEASE:
                        doRelease();
                        break;
                    case MSG_CLEAR:
                        doClear();
                        break;
                    default:
                        break;
                }
            }
        };
        handler.sendEmptyMessage(MSG_INIT);
    }

    /** Quad half-extent in normalized device coords: 1 = fills the TV, &gt;1 covers/crops, &lt;1 leaves bars. */
    public void setScale(float sx, float sy) {
        if (sx <= 0f || sy <= 0f || Float.isNaN(sx) || Float.isNaN(sy)) return;
        if (Math.abs(sx - scaleX) < 0.0005f && Math.abs(sy - scaleY) < 0.0005f) return;
        scaleX = sx;
        scaleY = sy;
        handler.sendEmptyMessage(MSG_REDRAW);
    }

    /** Tells the SurfaceTexture the expected frame size (helps buffer allocation on some decoders). */
    public void setVideoSize(final int w, final int h) {
        if (w <= 0 || h <= 0) return;
        handler.post(new Runnable() {
            @Override
            public void run() {
                SurfaceTexture st = surfaceTexture;
                if (st != null) {
                    try {
                        st.setDefaultBufferSize(w, h);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    /** Attaches the SurfaceView's output surface, or null when it is destroyed. */
    public void setOutputSurface(Surface surface, int width, int height) {
        Message m = handler.obtainMessage(MSG_SET_WINDOW, width, height, surface);
        handler.sendMessage(m);
    }

    private static final class SurfaceHolderResult {
        Surface surface;
    }

    /**
     * Recreates the decoder input SurfaceTexture + Surface sized to the new video dimensions and
     * returns the new Surface (synchronously, on the GL thread). A fresh SurfaceTexture/BufferQueue
     * per video config avoids stale crop/transform/buffer geometry from the previous orientation
     * on hardware decoders (Amlogic OMX) after a rotation. Called from the codec thread before the
     * new decoder is configured; safe because the GL thread never blocks on the codec thread.
     */
    public Surface recreateInputSurface(final int width, final int height) {
        if (width <= 0 || height <= 0) return inputSurface;
        final SurfaceHolderResult res = new SurfaceHolderResult();
        final CountDownLatch latch = new CountDownLatch(1);
        Runnable task = new Runnable() {
            @Override
            public void run() {
                try {
                    res.surface = doRecreateInputSurface(width, height);
                } catch (Throwable t) {
                } finally {
                    latch.countDown();
                }
            }
        };
        Looper looper = thread.getLooper();
        if (looper != null && Looper.myLooper() == looper) {
            task.run();
        } else {
            handler.post(task);
            try {
                latch.await(1000, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        Surface s = res.surface;
        return s != null ? s : inputSurface;
    }

    /** GL thread: new SurfaceTexture (same GL texture) with the new default buffer size. */
    private Surface doRecreateInputSurface(int width, int height) {
        if (!initialized) return null;
        handler.removeMessages(MSG_FRAME);
        SurfaceTexture oldSt = surfaceTexture;
        Surface oldSurface = inputSurface;
        SurfaceTexture st = new SurfaceTexture(texId);
        st.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
            @Override
            public void onFrameAvailable(SurfaceTexture surfaceTexture) {
                // Coalesce: one pending draw is enough; doFrame() latches the newest frame.
                glAvailNs = System.nanoTime();
                handler.removeMessages(MSG_FRAME);
                handler.sendEmptyMessage(MSG_FRAME);
            }
        });
        try {
            st.setDefaultBufferSize(width, height);
        } catch (Throwable ignored) {
        }
        Surface surf = new Surface(st);
        surfaceTexture = st;
        inputSurface = surf;
        texMatrixValid = false; // wait for the first frame from the new stream
        try {
            if (oldSurface != null) oldSurface.release();
        } catch (Throwable ignored) {
        }
        try {
            if (oldSt != null) oldSt.release();
        } catch (Throwable ignored) {
        }
        return surf;
    }

    public void release() {
        if (released) return;
        released = true;
        handler.sendEmptyMessage(MSG_RELEASE);
        try {
            thread.join(800);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // GL thread
    // ---------------------------------------------------------------------------------------------
    private void doInit() {
        try {
            initEgl();
            initGl();
            SurfaceTexture st = new SurfaceTexture(texId);
            st.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
                @Override
                public void onFrameAvailable(SurfaceTexture surfaceTexture) {
                    glAvailNs = System.nanoTime();
                    handler.removeMessages(MSG_FRAME);
                    handler.sendEmptyMessage(MSG_FRAME);
                }
            });
            surfaceTexture = st;
            inputSurface = new Surface(st);
            initialized = true;
            if (listener != null) listener.onInputSurface(inputSurface);
        } catch (Throwable t) {
        }
    }

    private void initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw new RuntimeException("no EGL display");
        int[] ver = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) throw new RuntimeException("eglInitialize failed");
        int[] cfgAttr = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] num = new int[1];
        if (!EGL14.eglChooseConfig(eglDisplay, cfgAttr, 0, configs, 0, 1, num, 0) || num[0] < 1) {
            // Retry without pbuffer support: some drivers only expose window configs.
            int[] cfgAttr2 = {
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_NONE
            };
            if (!EGL14.eglChooseConfig(eglDisplay, cfgAttr2, 0, configs, 0, 1, num, 0) || num[0] < 1) {
                throw new RuntimeException("eglChooseConfig failed");
            }
            eglConfig = configs[0];
            int[] ctxAttr = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttr, 0);
            if (eglContext == null || eglContext == EGL14.EGL_NO_CONTEXT) throw new RuntimeException("eglCreateContext failed");
            // No pbuffer; GL calls before a window surface exists are skipped.
            return;
        }
        eglConfig = configs[0];
        int[] ctxAttr = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttr, 0);
        if (eglContext == null || eglContext == EGL14.EGL_NO_CONTEXT) throw new RuntimeException("eglCreateContext failed");
        int[] pbAttr = {EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE};
        pbuffer = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbAttr, 0);
        if (pbuffer != null && pbuffer != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext);
        }
    }

    private void initGl() {
        int vs = compile(GLES20.GL_VERTEX_SHADER, VS);
        int fs = compile(GLES20.GL_FRAGMENT_SHADER, FS);
        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vs);
        GLES20.glAttachShader(program, fs);
        GLES20.glLinkProgram(program);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        if (linked[0] == 0) throw new RuntimeException("program link failed: " + GLES20.glGetProgramInfoLog(program));
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        aPosLoc = GLES20.glGetAttribLocation(program, "aPos");
        aTexLoc = GLES20.glGetAttribLocation(program, "aTex");
        uScaleLoc = GLES20.glGetUniformLocation(program, "uScale");
        uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix");
        uTexLoc = GLES20.glGetUniformLocation(program, "sTex");
        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        texId = tex[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }

    private static int compile(int type, String src) {
        int sh = GLES20.glCreateShader(type);
        GLES20.glShaderSource(sh, src);
        GLES20.glCompileShader(sh);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException("shader compile failed: " + GLES20.glGetShaderInfoLog(sh));
        return sh;
    }

    private void makePbufferCurrent() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglContext != EGL14.EGL_NO_CONTEXT
                && pbuffer != null && pbuffer != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext);
        }
    }

    private void doSetWindow(Surface surface, int width, int height) {
        if (!initialized) return;
        if (windowSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            EGL14.eglDestroySurface(eglDisplay, windowSurface);
            windowSurface = EGL14.EGL_NO_SURFACE;
        }
        viewW = 0;
        viewH = 0;
        if (surface == null || !surface.isValid()) {
            makePbufferCurrent();
            return;
        }
        try {
            int[] attr = {EGL14.EGL_NONE};
            EGLSurface ws = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attr, 0);
            if (ws == null || ws == EGL14.EGL_NO_SURFACE) {
                throw new RuntimeException("eglCreateWindowSurface failed err=" + EGL14.eglGetError());
            }
            if (!EGL14.eglMakeCurrent(eglDisplay, ws, ws, eglContext)) {
                EGL14.eglDestroySurface(eglDisplay, ws);
                throw new RuntimeException("eglMakeCurrent(window) failed err=" + EGL14.eglGetError());
            }
            windowSurface = ws;
            viewW = width;
            viewH = height;
            // Swap interval 0: never block the GL thread on vsync. Each decoded frame is drawn
            // and queued immediately; SurfaceFlinger still composites at vsync, so this removes up
            // to one frame of blocking latency without tearing.
            try {
                EGL14.eglSwapInterval(eglDisplay, 0);
            } catch (Throwable ignored) {
            }
            drawLocked();
        } catch (Throwable t) {
            makePbufferCurrent();
        }
    }

    /** Clears the window to black so a new (or stalled) session never shows a stale frame. */
    public void clear() {
        handler.sendEmptyMessage(MSG_CLEAR);
    }

    private void doClear() {
        if (!initialized || windowSurface == EGL14.EGL_NO_SURFACE) return;
        texMatrixValid = false;
        handler.removeMessages(MSG_FRAME);
        try {
            if (!EGL14.eglMakeCurrent(eglDisplay, windowSurface, windowSurface, eglContext)) return;
            GLES20.glViewport(0, 0, viewW > 0 ? viewW : 1920, viewH > 0 ? viewH : 1080);
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            EGL14.eglSwapBuffers(eglDisplay, windowSurface);
        } catch (Throwable ignored) {
        }
    }

    private void doFrame() {
        if (!initialized) return;
        SurfaceTexture st = surfaceTexture;
        if (st == null) return;
        long tStart = System.nanoTime();
        long avail = glAvailNs;
        try {
            st.updateTexImage();
            st.getTransformMatrix(texMatrix);
            texMatrixValid = true;
        } catch (Throwable t) {
            return;
        }
        if (windowSurface != EGL14.EGL_NO_SURFACE) {
            drawLocked();
        }
        if (LATENCY_LOG) {
            long tEnd = System.nanoTime();
            long rel = MirrorVideoRenderer.lastDecodeReleaseNs;
            if (avail > 0 && tStart >= avail) {
                glAvailToDraw += tStart - avail;
                glDrawSwap += tEnd - tStart;
                if (rel > 0 && tEnd >= rel) glReleaseToSwap += tEnd - rel;
                glFrames++;
            }
            if (glLastLogNs == 0) glLastLogNs = tEnd;
            if (tEnd - glLastLogNs >= 1_000_000_000L && glFrames > 0) {
                android.util.Log.d("LMLatencyGL", String.format(java.util.Locale.US,
                        "gl n=%d fps=%.1f avail->draw=%.1fms draw+swap=%.1fms decodeRelease->swap=%.1fms",
                        glFrames, glFrames * 1e9f / (tEnd - glLastLogNs),
                        glAvailToDraw / 1e6f / glFrames, glDrawSwap / 1e6f / glFrames,
                        glReleaseToSwap / 1e6f / glFrames));
                glFrames = 0; glAvailToDraw = 0; glDrawSwap = 0; glReleaseToSwap = 0;
                glLastLogNs = tEnd;
            }
        }
    }

    private void doRedraw() {
        if (!initialized || !texMatrixValid) return;
        if (windowSurface != EGL14.EGL_NO_SURFACE) {
            drawLocked();
        }
    }

    /** Draws the currently bound SurfaceTexture frame; called with the GL context current. */
    private void drawLocked() {
        if (program == 0 || viewW <= 0 || viewH <= 0) return;
        GLES20.glViewport(0, 0, viewW, viewH);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(program);
        quadBuf.position(0);
        GLES20.glEnableVertexAttribArray(aPosLoc);
        GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuf);
        quadBuf.position(2);
        GLES20.glEnableVertexAttribArray(aTexLoc);
        GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuf);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glUniform1i(uTexLoc, 0);
        GLES20.glUniform2f(uScaleLoc, scaleX, scaleY);
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPosLoc);
        GLES20.glDisableVertexAttribArray(aTexLoc);
        EGL14.eglSwapBuffers(eglDisplay, windowSurface);
    }

    private void doRelease() {
        try {
            if (listener != null) listener.onInputSurface(null);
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
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (windowSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, windowSurface);
            if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, pbuffer);
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext);
            EGL14.eglTerminate(eglDisplay);
            windowSurface = EGL14.EGL_NO_SURFACE;
            pbuffer = EGL14.EGL_NO_SURFACE;
            eglContext = EGL14.EGL_NO_CONTEXT;
            eglDisplay = EGL14.EGL_NO_DISPLAY;
        }
        thread.quitSafely();
    }
}
