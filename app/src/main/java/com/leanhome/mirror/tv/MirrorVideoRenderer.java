package com.leanhome.mirror.tv;

import com.leanhome.mirror.MirrorProto;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Message;
import android.view.Surface;

import java.io.EOFException;
import java.io.DataInputStream;
import java.io.BufferedInputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.PriorityQueue;

/**
 * H.264 decoder + renderer for LeanMirror.
 *
 * Two scheduling modes:
 *  - Movie (stability + 1:1 A/V sync): frames are fed to the decoder ahead of their audio-clock due
 *    time and decoded buffers are released 16 ms before their matching audio is audible, after the
 *    audio playout anchor exists.
 *  - Game (minimum latency): frames are queued to the Amlogic hardware decoder and released to the
 *    SurfaceView immediately as they decode; the game path never waits for the audio clock/anchor
 *    (slight audio desync is accepted in exchange for the lowest glass-to-glass latency).
 */
public final class MirrorVideoRenderer {
    /** Movie: how early a frame is released before its audio time to cover vsync + scanout. */
    private static final long VIDEO_LEAD_NS = 16_000_000L;
    /** Movie: never hold unfinished video longer than this because of a stale audio anchor. */
    private static final long MAX_VIDEO_DELAY_HIGH_LATENCY_NS = 900_000_000L;
    /** Movie: feed the decoder this long before the frame's scheduled audio-clock due time. */
    private static final long FEED_LEAD_NS = 30_000_000L;
    /** Minimum spacing between two surface releases; prevents same-vsync double releases. */
    private static final long MIN_RELEASE_GAP_NS = 12_000_000L;
    /** Max queued encoded frames waiting for decoder input buffers (low-latency session).
     *  600 ms of slack covers the Amlogic decoder warm-up (~0.4 s before its first input buffer)
     *  so the opening key-frame is never dropped; steady state keeps 0-2 frames queued. */
    private static final int MAX_PENDING_FRAMES = 36;
    /** High-latency (movie) session: absorb bursts instead of dropping. */
    private static final int MAX_PENDING_FRAMES_HIGH_LATENCY = 48;

    public interface Listener {
        void onVideoSize(int width, int height);
        /** Called on the codec thread before a new decoder is created; returns a fresh input Surface. */
        Surface onVideoConfig(int width, int height);
        void onVideoDisconnected();
        void onVideoError(String message);
    }

    private static final int MSG_CONFIG = 1;
    private static final int MSG_FRAME = 2;

    private static final class ConfigMsg {
        final byte[] cfg;
        final int w, h;

        ConfigMsg(byte[] cfg, int w, int h) {
            this.cfg = cfg;
            this.w = w;
            this.h = h;
        }
    }

    private static final class FrameMsg {
        byte[] data;
        final int len;
        final long ptsUs;
        final boolean keyframe;
        long recvNs;
        long queueNs;

        FrameMsg(byte[] data, int len, long ptsUs, boolean keyframe, long recvNs) {
            this.data = data;
            this.len = len;
            this.ptsUs = ptsUs;
            this.keyframe = keyframe;
            this.recvNs = recvNs;
        }
    }

    private static final class Release {
        final long dueNs;
        final long seq;
        final int bufferIndex;
        final MediaCodec codec;
        final long ptsUs;

        Release(long dueNs, long seq, int bufferIndex, MediaCodec codec, long ptsUs) {
            this.dueNs = dueNs;
            this.seq = seq;
            this.bufferIndex = bufferIndex;
            this.codec = codec;
            this.ptsUs = ptsUs;
        }
    }

    private final Listener listener;
    private final MirrorAudioPlayer audioClock;

    private final HandlerThread codecThread;
    private final Handler codecHandler;

    // Encoded-frame payload buffers are pooled between the reader and codec threads so a 60 fps
    // stream does not allocate ~3 MB/s of byte[] garbage (GC pauses on the TV show up as stutter).
    private final Object bufPoolLock = new Object();
    private final ArrayList<byte[]> bufPool = new ArrayList<>();
    private static final int BUF_POOL_MAX = 16;

    private byte[] acquireBuffer(int size) {
        synchronized (bufPoolLock) {
            for (int i = 0; i < bufPool.size(); i++) {
                byte[] b = bufPool.get(i);
                if (b.length >= size && b.length <= size * 3 + 8192) {
                    bufPool.remove(i);
                    return b;
                }
            }
        }
        return new byte[size];
    }

    private void recycleBuffer(byte[] b) {
        if (b == null) return;
        synchronized (bufPoolLock) {
            if (bufPool.size() < BUF_POOL_MAX) bufPool.add(b);
        }
    }

    private void releaseFrame(FrameMsg fm) {
        if (fm != null && fm.data != null) {
            recycleBuffer(fm.data);
            fm.data = null;
        }
    }

    private void clearPendingInput() {
        FrameMsg f;
        while ((f = pendingInput.pollFirst()) != null) releaseFrame(f);
    }

    // Only touched on codecThread:
    private MediaCodec decoder;
    private Surface surface;
    private byte[] configData;
    private int configWidth, configHeight;
    private boolean awaitingKeyframe = true;
    private final ArrayDeque<FrameMsg> pendingInput = new ArrayDeque<>();
    private final ArrayDeque<Integer> freeInputs = new ArrayDeque<>();

    private volatile boolean running = false;
    private volatile Socket socket;
    private Thread readerThread;

    // Render scheduler thread.
    private boolean feedWakeScheduled = false;
    private final Runnable feedWake = new Runnable() {
        @Override
        public void run() {
            feedWakeScheduled = false;
            drainFeed();
        }
    };
    private final Object schedLock = new Object();
    private final PriorityQueue<Release> schedule = new PriorityQueue<>(64, (a, b) -> {
        int c = Long.compare(a.dueNs, b.dueNs);
        return c != 0 ? c : Long.compare(a.seq, b.seq);
    });
    private Thread schedulerThread;
    private long releaseSeq = 0;
    private long lastDueNs = 0;
    private long lastReleaseNs = 0;

    private volatile boolean lowLatencyMode = false;

    // Temporary latency telemetry (debug builds): logs pipeline averages once per second.
    public static volatile long lastDecodeReleaseNs = 0L;
    // Pipeline telemetry is compiled in but only emitted when log.tag.LMLatency=DEBUG is set
    // (adb shell setprop log.tag.LMLatency DEBUG). Release devices stay silent with zero overhead.
    private static final boolean LATENCY_LOG = android.util.Log.isLoggable("LMLatency", android.util.Log.DEBUG);
    private final ArrayDeque<FrameMsg> latInflight = new ArrayDeque<>();
    private long latFrames = 0, latRecvQueue = 0, latQueueOut = 0, latRecvOut = 0;
    private long latLastLogNs = 0;
    private long movieAvCount = 0, movieAvLeadNs = 0, movieLastLogNs = 0;

    // Stalled-sender watchdog: if the socket is open but no frame header/data arrives for 6 s,
    // drop the session so the receiver returns to the home page instead of showing a frozen frame.
    private volatile long lastFrameRecvNs = 0L;
    private volatile long sessionStartNs = 0L;
    private final Runnable stallWatchdog = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            long now = System.nanoTime();
            long last = lastFrameRecvNs;
            if (last > 0 && now - last > 6_000_000_000L) {
                Socket s = socket;
                if (s != null) {
                    try {
                        s.close();
                    } catch (Throwable ignored) {
                    }
                }
                return;
            }
            codecHandler.postDelayed(this, 1500L);
        }
    };

    public MirrorVideoRenderer(Listener listener, MirrorAudioPlayer audioClock) {
        this.listener = listener;
        this.audioClock = audioClock;
        codecThread = new HandlerThread("LeanMirrorCodec", android.os.Process.THREAD_PRIORITY_DISPLAY);
        codecThread.start();
        codecHandler = new Handler(codecThread.getLooper()) {
            @Override
            public void handleMessage(Message msg) {
                if (msg.what == MSG_CONFIG) {
                    ConfigMsg cm = (ConfigMsg) msg.obj;
                    handleConfig(cm.cfg, cm.w, cm.h);
                } else if (msg.what == MSG_FRAME) {
                    handleFrame((FrameMsg) msg.obj);
                }
            }
        };
    }

    public void setSurface(final Surface s) {
        codecHandler.post(new Runnable() {
            @Override
            public void run() {
                if (surface == s) return;
                surface = s;
                releaseDecoder();
                if (surface != null && configData != null) {
                    createDecoder();
                }
            }
        });
    }

    /** Attaches a freshly accepted video socket (stream header already consumed). */
    public void start(Socket s) {
        running = false;
        stopReaderOnly();
        socket = s;
        running = true;
        lastFrameRecvNs = System.nanoTime();
        sessionStartNs = lastFrameRecvNs;
        codecHandler.removeCallbacks(stallWatchdog);
        codecHandler.postDelayed(stallWatchdog, 2000L);
        startScheduler();
        readerThread = new Thread(new Runnable() {
            @Override
            public void run() {
                readerLoop();
            }
        }, "LeanMirrorVideoRx");
        readerThread.start();
    }

    private void stopReaderOnly() {
        Socket s = socket;
        socket = null;
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
        Thread t = readerThread;
        readerThread = null;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Stops the current stream but keeps decoder + surface for the next connection. */
    public void stop() {
        running = false;
        codecHandler.removeCallbacks(stallWatchdog);
        stopReaderOnly();
        synchronized (schedLock) {
            schedule.clear();
            schedLock.notifyAll();
        }
        Thread st = schedulerThread;
        schedulerThread = null;
        if (st != null && st != Thread.currentThread()) {
            try {
                st.join(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        // Always drop the decoder at session end: output buffers still waiting in the render
        // schedule were never returned to the codec, which would stall a reused decoder.
        codecHandler.post(new Runnable() {
            @Override
            public void run() {
                releaseDecoder();
            }
        });
    }

    public void release() {
        running = false;
        codecHandler.removeCallbacks(stallWatchdog);
        stopReaderOnly();
        synchronized (schedLock) {
            schedule.clear();
            schedLock.notifyAll();
        }
        codecHandler.post(new Runnable() {
            @Override
            public void run() {
                releaseDecoder();
                surface = null;
                configData = null;
            }
        });
        codecThread.quitSafely();
    }

    // ---------------------------------------------------------------------------------------------
    // Reader thread: parse frames and hand them to codecThread
    // ---------------------------------------------------------------------------------------------
    private void readerLoop() {
        Socket s = socket;
        try {
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 256 * 1024));
            byte[] header = new byte[MirrorProto.VIDEO_HEADER_SIZE];
            while (running) {
                in.readFully(header);
                long size = readIntBE(header, 0) & 0xFFFFFFFFL;
                long ptsUs = readLongBE(header, 4);
                int flags = readIntBE(header, 12);
                final int w = readIntBE(header, 16);
                final int h = readIntBE(header, 20);
                if (size <= 0 || size > MirrorProto.MAX_VIDEO_FRAME) {
                    throw new IllegalStateException("bad video frame size " + size);
                }
                boolean isConfig = (flags & MirrorProto.FLAG_CODEC_CONFIG) != 0;
                if (isConfig) {
                    byte[] cfg = new byte[(int) size];
                    in.readFully(cfg);
                    lowLatencyMode = (flags & MirrorProto.FLAG_LOW_LATENCY) != 0;
                    codecHandler.obtainMessage(MSG_CONFIG, new ConfigMsg(cfg, w, h)).sendToTarget();
                } else {
                    byte[] payload = acquireBuffer((int) size);
                    in.readFully(payload, 0, (int) size);
                    long recvNs = System.nanoTime();
                    lastFrameRecvNs = recvNs;
                    lowLatencyMode = (flags & MirrorProto.FLAG_LOW_LATENCY) != 0;
                    FrameMsg fm = new FrameMsg(payload, (int) size, ptsUs,
                            (flags & MirrorProto.FLAG_KEYFRAME) != 0, recvNs);
                    codecHandler.obtainMessage(MSG_FRAME, fm).sendToTarget();
                }
            }
        } catch (EOFException eof) {
        } catch (Throwable t) {
            if (running) {
                if (listener != null) listener.onVideoError(String.valueOf(t.getMessage()));
            }
        } finally {
            boolean wasRunning = running && socket == s;
            if (socket == s) running = false;
            if (wasRunning && listener != null) listener.onVideoDisconnected();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // codecThread methods
    // ---------------------------------------------------------------------------------------------
    private void handleConfig(byte[] cfg, int w, int h) {
        if (w <= 0 || h <= 0 || w > 4096 || h > 4096) {
            return;
        }
        if (decoder != null && w == configWidth && h == configHeight && sameBytes(cfg, configData)) {
            return; // duplicate config for the same encoder generation
        }
        configData = cfg;
        configWidth = w;
        configHeight = h;
        releaseDecoder();
        // Give the new decoder a fresh SurfaceTexture/Surface sized to the new orientation
        // (avoids stale crop/transform/buffer geometry on hardware decoders after rotation).
        try {
            Surface fresh = listener != null ? listener.onVideoConfig(w, h) : null;
            if (fresh != null) surface = fresh;
        } catch (Throwable t) {
        }
        if (surface != null) {
            createDecoder();
        }
    }

    private void handleFrame(FrameMsg fm) {
        if (decoder == null) {
            releaseFrame(fm);
            return;
        }
        if (awaitingKeyframe) {
            if (!fm.keyframe) {
                releaseFrame(fm);
                return;
            }
            awaitingKeyframe = false;
        }
        // Movie sessions queue more encoded frames so Wi-Fi bursts and complex scenes never force a
        // drop; game sessions keep the queue short so frames are decoded immediately.
        int maxPending = lowLatencyMode ? MAX_PENDING_FRAMES : MAX_PENDING_FRAMES_HIGH_LATENCY;
        if (pendingInput.size() >= maxPending) {
            // Never drop an isolated P-frame (that corrupts prediction and shows blocks until the
            // next key-frame): discard the queued tail and resynchronize on the next key-frame.
            clearPendingInput();
            awaitingKeyframe = true;
        }
        if (awaitingKeyframe) {
            if (!fm.keyframe) {
                releaseFrame(fm);
                return;
            }
            awaitingKeyframe = false;
        }
        pendingInput.addLast(fm);
        drainFeed();
    }

    private void drainFeed() {
        MediaCodec codec = decoder;
        if (codec == null) return;
        while (!freeInputs.isEmpty() && !pendingInput.isEmpty()) {
            FrameMsg head = pendingInput.peekFirst();
            if (!lowLatencyMode) {
                // Movie sessions: wait briefly for the audio playout anchor before decoding/releasing
                // video so the session starts A/V-synced. If audio never anchors (or there is no
                // audio), fall through after 900 ms and play video without it.
                if (head != null && audioClock != null && audioClock.isActive() && !audioClock.hasAnchor()) {
                    if (System.nanoTime() - sessionStartNs < 900_000_000L) {
                        if (!feedWakeScheduled) {
                            feedWakeScheduled = true;
                            codecHandler.postDelayed(feedWake, 5L);
                        }
                        break;
                    }
                }
                // Movie sessions keep encoded frames queued and only feed the decoder shortly before
                // their audio-clock due time. The decoder's output buffer pool is small (it would
                // stall if we decoded 200+ ms early), while encoded frames are tiny.
                if (head != null && head.ptsUs > 0 && audioClock != null) {
                    long audioTv = audioClock.tvTimeForPtsUs(head.ptsUs);
                    if (audioTv != Long.MIN_VALUE) {
                        long due = audioTv - VIDEO_LEAD_NS;
                        // Big frames (key-frames ~250 KB, scene changes) decode slower: feed them
                        // proportionally earlier (~12 ms per 50 KB, up to +60 ms) so they are always
                        // decoded before their due time and never miss a vsync.
                        long sizeAdd = Math.min(60_000_000L, (long) head.len * 240L);
                        long lead = FEED_LEAD_NS + sizeAdd;
                        long waitNs = due - lead - System.nanoTime();
                        if (waitNs > 2_000_000L) {
                            if (!feedWakeScheduled) {
                                feedWakeScheduled = true;
                                long delayMs = Math.max(2L, Math.min(50L, waitNs / 1_000_000L - 2L));
                                codecHandler.postDelayed(feedWake, delayMs);
                            }
                            break;
                        }
                    }
                }
            }
            // Game sessions skip every audio-clock gate above: frames are fed to the decoder and
            // released immediately as they arrive/decode (minimum latency; slight A/V desync OK).
            Integer idxObj = freeInputs.pollFirst();
            if (idxObj == null) break;
            int idx = idxObj;
            FrameMsg fm = pendingInput.pollFirst();
            try {
                ByteBuffer buf = codec.getInputBuffer(idx);
                if (buf == null) {
                    continue;
                }
                buf.clear();
                if (fm.len > buf.capacity()) {
                    freeInputs.addLast(idx);
                    continue;
                }
                buf.put(fm.data, 0, fm.len);
                fm.queueNs = System.nanoTime();
                codec.queueInputBuffer(idx, 0, fm.len, fm.ptsUs,
                        fm.keyframe ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                if (LATENCY_LOG) latInflight.addLast(fm);
            } catch (Throwable t) {
                if (listener != null) listener.onVideoError(String.valueOf(t.getMessage()));
            } finally {
                releaseFrame(fm);
            }
        }
    }

    private void createDecoder() {
        releaseDecoder();
        try {
            byte[][] csd = splitParameterSets(configData);
            MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, configWidth, configHeight);
            if (csd[0] != null) fmt.setByteBuffer("csd-0", ByteBuffer.wrap(csd[0]));
            if (csd[1] != null) fmt.setByteBuffer("csd-1", ByteBuffer.wrap(csd[1]));
            try {
                // Prefer real-time decoding: higher priority and an explicit operating rate help
                // vendor decoders (Amlogic OMX) keep fewer frames buffered. KEY_LOW_LATENCY is
                // available on API 30+; older devices ignore the hint.
                fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
                fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, 60);
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                }
            } catch (Throwable ignored) {
            }
            // Small decoder input buffers so frames get in quickly.
            MediaCodec codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            codec.setCallback(new MediaCodec.Callback() {
                @Override
                public void onInputBufferAvailable(MediaCodec mc, int index) {
                    if (mc != decoder) return;
                    freeInputs.addLast(index);
                    drainFeed();
                }

                @Override
                public void onOutputBufferAvailable(MediaCodec mc, int index, MediaCodec.BufferInfo info) {
                    if (mc != decoder) return;
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        try {
                            mc.releaseOutputBuffer(index, false);
                        } catch (Throwable ignored) {
                        }
                        return;
                    }
                    if (LATENCY_LOG) {
                        long nowNs = System.nanoTime();
                        FrameMsg fm = latInflight.pollFirst();
                        if (fm != null) {
                            latRecvQueue += fm.queueNs - fm.recvNs;
                            latQueueOut += nowNs - fm.queueNs;
                            latRecvOut += nowNs - fm.recvNs;
                            latFrames++;
                        }
                        if (latLastLogNs == 0) latLastLogNs = nowNs;
                        if (nowNs - latLastLogNs >= 1_000_000_000L && latFrames > 0) {
                            float fps = latFrames * 1e9f / (nowNs - latLastLogNs);
                            android.util.Log.d("LMLatency",
                                    String.format(java.util.Locale.US,
                                            "video n=%d fps=%.1f recv->queue=%.1fms queue->out=%.1fms recv->out=%.1fms pending=%d lowLat=%s",
                                            latFrames, fps,
                                            latRecvQueue / 1e6f / latFrames,
                                            latQueueOut / 1e6f / latFrames,
                                            latRecvOut / 1e6f / latFrames,
                                            pendingInput.size(), lowLatencyMode));
                            latFrames = 0; latRecvQueue = 0; latQueueOut = 0; latRecvOut = 0;
                            latLastLogNs = nowNs;
                        }
                    }
                    // Movie mode is audio-clocked (scheduleRender holds frames until 16 ms before
                    // their audio time); game mode renders immediately without consulting audio.
                    scheduleRender(mc, index, info);
                }

                @Override
                public void onError(MediaCodec mc, MediaCodec.CodecException e) {
                    if (listener != null) listener.onVideoError("decoder: " + e);
                }

                @Override
                public void onOutputFormatChanged(MediaCodec mc, MediaFormat format) {
                    int w = configWidth;
                    int h = configHeight;
                    try {
                        if (format.containsKey("crop-right") && format.containsKey("crop-left")) {
                            w = format.getInteger("crop-right") - format.getInteger("crop-left") + 1;
                        } else if (format.containsKey(MediaFormat.KEY_WIDTH)) {
                            w = format.getInteger(MediaFormat.KEY_WIDTH);
                        }
                        if (format.containsKey("crop-bottom") && format.containsKey("crop-top")) {
                            h = format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1;
                        } else if (format.containsKey(MediaFormat.KEY_HEIGHT)) {
                            h = format.getInteger(MediaFormat.KEY_HEIGHT);
                        }
                    } catch (Throwable ignored) {
                    }
                    if (listener != null) listener.onVideoSize(w, h);
                }
            }, codecHandler);
            codec.configure(fmt, surface, null, 0);
            codec.start();
            decoder = codec;
            freeInputs.clear();
            clearPendingInput();
            awaitingKeyframe = true;
        } catch (Throwable t) {
            decoder = null;
            if (listener != null) listener.onVideoError("decoder init: " + t.getMessage());
        }
    }

    private void releaseDecoder() {
        MediaCodec codec = decoder;
        decoder = null;
        freeInputs.clear();
        clearPendingInput();
        feedWakeScheduled = false;
        codecHandler.removeCallbacks(feedWake);
        awaitingKeyframe = true;
        if (codec != null) {
            // We are on codecThread when called from config/setSurface/release; release directly.
            try {
                codec.stop();
            } catch (Throwable ignored) {
            }
            try {
                codec.release();
            } catch (Throwable ignored) {
            }
        }
        synchronized (schedLock) {
            schedule.clear();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Timed render
    // ---------------------------------------------------------------------------------------------
    private void scheduleRender(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
        long now = System.nanoTime();
        long dueNs = now;
        if (!lowLatencyMode) {
            // Movie mode is paced by the audio playout clock with a 16 ms lead, so each frame
            // reaches the display together with its matching audio (1:1 A/V sync + stability).
            // Game mode leaves dueNs = now: every decoded frame is shown as soon as possible.
            if (audioClock != null && info.presentationTimeUs > 0) {
                long audioTv = audioClock.tvTimeForPtsUs(info.presentationTimeUs);
                if (audioTv != Long.MIN_VALUE) {
                    dueNs = audioTv - VIDEO_LEAD_NS;
                    long delay = dueNs - now;
                    if (delay > MAX_VIDEO_DELAY_HIGH_LATENCY_NS) {
                        // Audio anchor is too far ahead/stale; never freeze video for long.
                        dueNs = now + MAX_VIDEO_DELAY_HIGH_LATENCY_NS;
                    } else if (delay < -100_000_000L) {
                        dueNs = now; // way overdue (e.g. catch-up after stall): show immediately
                    }
                }
            }
        }
        if (dueNs < lastDueNs) dueNs = lastDueNs;
        lastDueNs = dueNs;
        Release r = new Release(dueNs, releaseSeq++, index, codec, info.presentationTimeUs);
        synchronized (schedLock) {
            schedule.add(r);
            schedLock.notifyAll();
        }
    }

    private void startScheduler() {
        synchronized (schedLock) {
            if (schedulerThread != null && schedulerThread.isAlive()) return;
        }
        schedulerThread = new Thread(new Runnable() {
            @Override
            public void run() {
                schedulerLoop();
            }
        }, "LeanMirrorRender");
        schedulerThread.start();
    }

    private void schedulerLoop() {
        while (true) {
            Release r;
            long waitNs;
            synchronized (schedLock) {
                while (schedule.isEmpty()) {
                    if (schedulerThread != Thread.currentThread()) return;
                    try {
                        schedLock.wait(200);
                    } catch (InterruptedException ie) {
                        return;
                    }
                    if (schedulerThread != Thread.currentThread()) return;
                }
                r = schedule.peek();
                long now = System.nanoTime();
                long due = r.dueNs;
                if (lastReleaseNs != 0 && due < lastReleaseNs + MIN_RELEASE_GAP_NS) {
                    due = lastReleaseNs + MIN_RELEASE_GAP_NS;
                }
                if (due > now) {
                    waitNs = due - now;
                } else {
                    schedule.poll();
                    waitNs = 0;
                    r = new Release(0, 0, r.bufferIndex, r.codec, r.ptsUs);
                }
            }
            if (waitNs > 0) {
                if (waitNs > 4_000_000L) {
                    try {
                        Thread.sleep(waitNs / 1_000_000L - 2);
                    } catch (InterruptedException ie) {
                        return;
                    }
                } else {
                    // short spin for precise release
                    long target = System.nanoTime() + waitNs;
                    while (System.nanoTime() < target && schedulerThread == Thread.currentThread()) {
                        Thread.yield();
                    }
                }
                continue;
            }
            try {
                long relNow = System.nanoTime();
                if (LATENCY_LOG && audioClock != null && r.ptsUs > 0) {
                    long audioTv = audioClock.tvTimeForPtsUs(r.ptsUs);
                    if (audioTv != Long.MIN_VALUE) {
                        movieAvLeadNs += audioTv - relNow;
                        movieAvCount++;
                    }
                }
                lastDecodeReleaseNs = relNow;
                r.codec.releaseOutputBuffer(r.bufferIndex, true);
                lastReleaseNs = System.nanoTime();
                if (LATENCY_LOG && movieAvCount > 0) {
                    if (movieLastLogNs == 0) movieLastLogNs = lastReleaseNs;
                    if (lastReleaseNs - movieLastLogNs >= 1_000_000_000L) {
                        android.util.Log.d("LMLatencyAV", String.format(java.util.Locale.US,
                                "av lowLat=%s n=%d videoLeadVsAudio=%.1fms",
                                lowLatencyMode, movieAvCount, movieAvLeadNs / 1e6f / movieAvCount));
                        movieAvCount = 0; movieAvLeadNs = 0; movieLastLogNs = lastReleaseNs;
                    }
                }
            } catch (Throwable t) {
                // Decoder was recreated while this buffer was waiting; ignore.
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Annex-B helpers
    // ---------------------------------------------------------------------------------------------
    /** Splits a combined SPS+PPS Annex-B buffer into x[0]=SPS, x[1]=PPS (either may be null). */
    static byte[][] splitParameterSets(byte[] data) {
        byte[][] out = new byte[2][];
        if (data == null || data.length < 4) return out;
        java.util.List<int[]> nals = new java.util.ArrayList<>(); // {start, end}
        int i = 0;
        int n = data.length;
        int curStart = -1;
        while (i + 2 < n) {
            int scLen = 0;
            if (data[i] == 0 && data[i + 1] == 0) {
                if (data[i + 2] == 1) scLen = 3;
                else if (i + 3 < n && data[i + 2] == 0 && data[i + 3] == 1) scLen = 4;
            }
            if (scLen > 0) {
                if (curStart >= 0) nals.add(new int[]{curStart, i});
                curStart = i;
                i += scLen;
            } else {
                i++;
            }
        }
        if (curStart >= 0) nals.add(new int[]{curStart, n});
        for (int[] nal : nals) {
            byte[] buf = data;
            int s = nal[0];
            int sc = (data[s + 2] == 1) ? 3 : 4;
            if (s + sc >= nal[1]) continue;
            int type = data[s + sc] & 0x1F;
            byte[] bytes = new byte[nal[1] - s];
            System.arraycopy(buf, s, bytes, 0, bytes.length);
            if (type == 7 && out[0] == null) out[0] = bytes;
            else if (type == 8 && out[1] == null) out[1] = bytes;
        }
        if (out[0] == null && out[1] == null) {
            // Unknown format: pass as-is to the decoder.
            out[0] = data;
        }
        return out;
    }

    private static boolean sameBytes(byte[] a, byte[] b) {
        if (a == b) return true;
        if (a == null || b == null || a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) if (a[i] != b[i]) return false;
        return true;
    }

    private static long readLongBE(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 56) | ((long) (b[off + 1] & 0xFF) << 48)
                | ((long) (b[off + 2] & 0xFF) << 40) | ((long) (b[off + 3] & 0xFF) << 32)
                | ((long) (b[off + 4] & 0xFF) << 24) | ((long) (b[off + 5] & 0xFF) << 16)
                | ((long) (b[off + 6] & 0xFF) << 8) | (long) (b[off + 7] & 0xFF);
    }

    private static int readIntBE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }
}
