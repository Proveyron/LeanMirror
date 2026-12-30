package com.leanhome.mirror.tv;

import com.leanhome.mirror.MirrorProto;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.os.Build;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.net.Socket;
import java.util.ArrayDeque;

/**
 * Plays the raw PCM16 stream sent by the LeanMirror phone app.
 *
 * Audio is the master clock for A/V sync in Movie mode: every chunk carries the phone capture
 * timestamp (us) and is written to a low-latency AudioTrack. A periodic query of
 * AudioTrack.getTimestamp() maps the phone timestamp timeline directly onto this TV's
 * CLOCK_MONOTONIC, so the movie renderer can display each frame exactly when its matching audio
 * is audible.
 *
 * Both modes use the HAL low-latency performance path (the TV's AudioTrack minimum is 2052 frames /
 * ~42.75 ms) with a full startup prefill written BEFORE AudioTrack.play() so the track never starts
 * dry (no startup underruns):
 *  - Movie: STABILITY + 1:1 audio sync. Generous 200 ms track buffer and 150 ms prebuffer absorb
 *    network jitter and TV CPU hiccups; latency is secondary to zero underruns and stable sync.
 *  - Game: MINIMUM LATENCY. 100 ms track buffer and 60 ms prebuffer, paired with immediate video
 *    rendering (MirrorVideoRenderer does not wait for the audio clock/anchor in game mode; slight
 *    audio desync is acceptable).
 *
 * Network jitter and capture bursts are absorbed by an app-side queue so chunks are not constantly
 * dropped; backlog above 40 ms is shed silently whenever the oldest queued chunk is digital silence,
 * and stale pre-roll is trimmed at playback start. Clock anchor corrections are rate-limited so
 * the movie video glides instead of jumping.
 */
public final class MirrorAudioPlayer {

    public static final int SAMPLE_RATE = 48000;
    public static final int CHANNELS = 2;
    public static final int FRAME_BYTES = CHANNELS * 2; // PCM16

    // MOVIE = stability + 1:1 audio-clock A/V sync. A 200 ms AudioTrack buffer with a 150 ms
    // prefill (written before play()) gave zero underruns at 60 fps / 30 Mbps in earlier 60 fps
    // measurements and tolerates TV/network stalls; latency up to ~500 ms is acceptable here.
    private static final int MOVIE_AUDIO_BUFFER_MS = 200;
    private static final int MOVIE_PREBUFFER_MS = 150;
    // GAME = minimum latency. 100 ms buffer with a 60 ms prefill is the lowest measured setting
    // that stayed underrun-free at 60 fps; the video path renders immediately without waiting for
    // the audio clock/anchor (slight audio desync acceptable).
    private static final int GAME_AUDIO_BUFFER_MS = 100;
    private static final int GAME_PREBUFFER_MS = 60;
    /** Extra wait beyond the prebuffer target before starting with whatever chunks arrived. */
    private static final int PREBUFFER_WAIT_GRACE_MS = 120;
    /** Burst absorption cap for the app-side queue (no drops below this). */
    private static final int MAX_QUEUED_MS = 300;
    /** Backlog above this is shed one chunk at a time while the oldest chunk is silent. */
    private static final int SILENCE_TRIM_MS = 40;
    /** Peak amplitude (abs, out of 32768) considered digital silence for trimming. */
    private static final int SILENCE_PEAK = 24;
    /**
     * Slow drain after a hiccup left a latency backlog: above HIGH start shedding one 5 ms chunk
     * every 1.5 s (0.33 % splice, inaudible) until the backlog is back below LOW.
     */
    private static final int DRAIN_HIGH_MS = 120;
    private static final int DRAIN_LOW_MS = 70;
    private static final long DRAIN_INTERVAL_NS = 1_500_000_000L;

    private static final int MAP_RING = 64;

    public interface Listener {
        void onAudioDisconnected();
        void onAudioError(String message);
    }

    private static final class Chunk {
        long ptsUs;
        int frames;
        int peak;
        byte[] data;
    }

    private static final class Mapping {
        long frameStart;
        long ptsUs;
        int frames;
    }

    private final Listener listener;
    private final Object queueLock = new Object();
    private final Object mapLock = new Object();
    private final ArrayDeque<Chunk> queue = new ArrayDeque<>();
    private final ArrayDeque<Chunk> chunkPool = new ArrayDeque<>(); // recyclable Chunk objects
    private static final int CHUNK_POOL_MAX = 96;
    private final Mapping[] mapRing = new Mapping[MAP_RING];
    private int mapHead = 0;
    private int mapCount = 0;

    private volatile boolean running;
    private volatile boolean lowLatencyMode = false;
    private volatile boolean playbackStarted = false;
    private volatile int desiredBufferMs = MOVIE_AUDIO_BUFFER_MS;
    private volatile int desiredPrebufferMs = MOVIE_PREBUFFER_MS;
    private volatile Socket socket;
    private volatile long queuedFrames = 0;
    private volatile long firstChunkQueuedAtNs = 0;

    private AudioTrack track;
    private Thread readerThread;
    private Thread writerThread;
    private Thread clockThread;


    // Audio -> TV-monotonic clock anchor, published by clockThread.
    // Smoothed mapping: TV_time_ns = anchorOffsetNs + phonePts_us * 1000.
    private volatile boolean anchorValid = false;
    private volatile long anchorOffsetNs = 0;
    private volatile long anchorHeadFrame = 0;
    private volatile long anchorHeadPtsUs = 0;
    private volatile long anchorHeadTvNs = 0;
    private volatile boolean anchorFromTimestamp = false;
    private long audioLogLastNs = 0;
    private long audioUnderruns = 0;
    private long audioWrittenFrames = 0;
    private volatile int audioBufFrames = 0;
    private volatile int audioMinBufFrames = 0;
    private volatile long audioTsDeltaNs = 0;

    public MirrorAudioPlayer(Listener listener) {
        this.listener = listener;
    }

    /** True once the audio socket is attached and playing (an anchor may still be pending). */
    public boolean isActive() {
        return running && socket != null && track != null;
    }

    /** True once the playout clock anchor is valid. */
    public boolean hasAnchor() {
        return anchorValid;
    }

    /**
     * Returns the TV CLOCK_MONOTONIC time (ns) at which audio carrying the given phone timestamp (us)
     * should be audible, or Long.MIN_VALUE when no anchor is available yet.
     */
    public long tvTimeForPtsUs(long ptsUs) {
        if (!anchorValid) return Long.MIN_VALUE;
        long t = anchorOffsetNs + ptsUs * 1000L;
        long now = System.nanoTime();
        // Guard against wild timestamps (e.g. after reconnect with a different phone clock base).
        if (t - now > 2_000_000_000L || now - t > 5_000_000_000L) return Long.MIN_VALUE;
        return t;
    }

    /** Attaches a freshly accepted audio socket. Any previous session is torn down first. */
    public void start(Socket s) {
        start(s, false);
    }

    public void start(Socket s, boolean lowLatency) {
        stop();
        // Movie: 200 ms buffer / 150 ms prefill for stability + 1:1 audio-clock sync.
        // Game: 100 ms buffer / 60 ms prefill for minimum latency with an underrun-free track.
        // In both cases the prefill is written into the AudioTrack BEFORE play().
        lowLatencyMode = lowLatency;
        playbackStarted = false;
        desiredBufferMs = lowLatency ? GAME_AUDIO_BUFFER_MS : MOVIE_AUDIO_BUFFER_MS;
        desiredPrebufferMs = lowLatency ? GAME_PREBUFFER_MS : MOVIE_PREBUFFER_MS;
        int prebufferFrames = SAMPLE_RATE * desiredPrebufferMs / 1000;
        socket = s;
        running = true;
        synchronized (queueLock) {
            recycleQueueLocked();
            chunkPool.clear();
            queuedFrames = 0;
            firstChunkQueuedAtNs = 0;
        }
        synchronized (mapLock) {
            mapHead = 0;
            mapCount = 0;
        }
        anchorValid = false;
        prebufferFramesCurrent = prebufferFrames;

        readerThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
                } catch (Throwable ignored) {
                }
                readerLoop();
            }
        }, "LeanMirrorAudioRx");
        readerThread.start();
        writerThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
                } catch (Throwable ignored) {
                }
                writerLoop();
            }
        }, "LeanMirrorAudioTx");
        writerThread.start();
        clockThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
                } catch (Throwable ignored) {
                }
                clockLoop();
            }
        }, "LeanMirrorAudioClock");
        clockThread.start();
    }

    private volatile int prebufferFramesCurrent = SAMPLE_RATE * MOVIE_PREBUFFER_MS / 1000;

    public void stop() {
        running = false;
        Socket s = socket;
        socket = null;
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
        synchronized (queueLock) {
            recycleQueueLocked();
            queuedFrames = 0;
            queueLock.notifyAll();
        }
        joinQuietly(readerThread);
        joinQuietly(writerThread);
        joinQuietly(clockThread);
        readerThread = writerThread = clockThread = null;
        AudioTrack t = track;
        track = null;
        if (t != null) {
            try {
                t.pause();
                t.flush();
            } catch (Throwable ignored) {
            }
            try {
                t.release();
            } catch (Throwable ignored) {
            }
        }
        anchorValid = false;
    }

    private static void joinQuietly(Thread t) {
        if (t == null || t == Thread.currentThread()) return;
        try {
            t.join(800);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- chunk pool (reader/writer/stop all touch it under queueLock) ----
    private Chunk obtainChunkLocked(int bytes) {
        Chunk c = chunkPool.pollFirst();
        if (c == null) c = new Chunk();
        if (c.data == null || c.data.length < bytes) c.data = new byte[bytes];
        c.ptsUs = 0;
        c.frames = 0;
        c.peak = 0;
        return c;
    }

    private void recycleChunkLocked(Chunk c) {
        if (c == null) return;
        if (chunkPool.size() < CHUNK_POOL_MAX) chunkPool.addLast(c);
    }

    private void recycleQueueLocked() {
        Chunk c;
        while ((c = queue.pollFirst()) != null) recycleChunkLocked(c);
    }

    // ---------------------------------------------------------------------------------------------
    // Reader: TCP -> bounded queue (no per-chunk heap churn: pooled Chunk + byte[])
    // ---------------------------------------------------------------------------------------------
    private void readerLoop() {
        Socket s = socket;
        try {
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 64 * 1024));
            // Stream header was already validated by MirrorServer's accept loop.
            byte[] hdr = new byte[MirrorProto.AUDIO_HEADER_SIZE];
            final int maxQueued = SAMPLE_RATE * MAX_QUEUED_MS / 1000;
            final int silenceTrimFrames = SAMPLE_RATE * SILENCE_TRIM_MS / 1000;
            // Game mode: cap the app-side queue at 80 ms so TV audio stays in step with the
            // low-latency video. Movie mode keeps the larger queue for jitter absorption.
            final int gameMaxQueueFrames = SAMPLE_RATE * 80 / 1000;
            final int drainHighFrames = SAMPLE_RATE * DRAIN_HIGH_MS / 1000;
            final int drainLowFrames = SAMPLE_RATE * DRAIN_LOW_MS / 1000;
            boolean draining = false;
            long drainLastDropNs = 0;
            while (running) {
                in.readFully(hdr);
                long ptsUs = readLongBE(hdr, 0);
                int frames = readIntBE(hdr, 8);
                if (frames <= 0 || frames > SAMPLE_RATE * 2) {
                    throw new IllegalStateException("bad audio chunk frames=" + frames);
                }
                int bytes = frames * FRAME_BYTES;
                Chunk c;
                synchronized (queueLock) {
                    c = obtainChunkLocked(bytes);
                }
                in.readFully(c.data, 0, bytes);
                int pk = 0;
                byte[] data = c.data;
                for (int i = 0; i + 1 < bytes; i += 2) {
                    int v = (short) ((data[i] & 0xFF) | (data[i + 1] << 8));
                    if (v < 0) v = -v;
                    if (v > pk) pk = v;
                }
                c.ptsUs = ptsUs;
                c.frames = frames;
                c.peak = pk;
                synchronized (queueLock) {
                    if (firstChunkQueuedAtNs == 0) firstChunkQueuedAtNs = System.nanoTime();
                    queue.addLast(c);
                    queuedFrames += frames;
                    // Shed latency silently while the backlog is above target and the oldest
                    // chunks carry digital silence (pauses, UI idle, track gaps): inaudible.
                    // Disabled during the startup prebuffer so the track starts with a full cushion.
                    while (playbackStarted && queuedFrames > silenceTrimFrames && queue.size() > 1) {
                        Chunk head = queue.peekFirst();
                        if (head == null || head.peak > SILENCE_PEAK) break;
                        queue.pollFirst();
                        queuedFrames -= head.frames;
                        recycleChunkLocked(head);
                    }
                    // Slow drain of leftover latency after a hiccup (one 5 ms splice per 1.5 s).
                    long nowNs = System.nanoTime();
                    if (lowLatencyMode) {
                        // Game mode: keep the app-side audio queue bounded (<= 80 ms, including
                        // the startup prebuffer) so TV audio stays in step with the low-latency
                        // video. Any sustained backlog above that is shed from the oldest chunks.
                        while (queuedFrames > gameMaxQueueFrames && queue.size() > 1) {
                            Chunk old = queue.pollFirst();
                            if (old == null) break;
                            queuedFrames -= old.frames;
                            recycleChunkLocked(old);
                        }
                    }
                    if (draining) {
                        if (queuedFrames <= drainLowFrames) draining = false;
                    } else if (queuedFrames > drainHighFrames) {
                        draining = true;
                        drainLastDropNs = nowNs;
                    }
                    if (draining && queuedFrames > drainLowFrames && queue.size() > 1
                            && nowNs - drainLastDropNs >= DRAIN_INTERVAL_NS) {
                        Chunk old = queue.pollFirst();
                        if (old != null) {
                            queuedFrames -= old.frames;
                            recycleChunkLocked(old);
                        }
                        drainLastDropNs = nowNs;
                    }
                    // Hard cap: only in extreme bursts; drop the oldest chunks.
                    while (queuedFrames > maxQueued && queue.size() > 1) {
                        Chunk old = queue.pollFirst();
                        if (old == null) break;
                        queuedFrames -= old.frames;
                        recycleChunkLocked(old);
                    }
                    queueLock.notifyAll();
                }
            }
        } catch (EOFException eof) {
        } catch (Throwable t) {
            if (running) {
                if (listener != null) listener.onAudioError(String.valueOf(t.getMessage()));
            }
        } finally {
            if (running && socket == s && listener != null) listener.onAudioDisconnected();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Writer: queue -> AudioTrack
    // ---------------------------------------------------------------------------------------------
    private void writerLoop() {
        AudioTrack t = buildTrack();
        if (t == null) {
            if (listener != null) listener.onAudioError("AudioTrack init failed");
            return;
        }
        track = t;
        try {
            audioBufFrames = t.getBufferSizeInFrames();
        } catch (Throwable ignored) {
        }
        long writtenFrames = 0;
        boolean started = false;
        final int prebufferFrames = prebufferFramesCurrent;
        final int prebufferWaitMs = desiredPrebufferMs + PREBUFFER_WAIT_GRACE_MS;
        int bytesFrames = 0;

        try {
            while (running) {
                Chunk c = null;
                boolean shouldStart = false;
                synchronized (queueLock) {
                    while (running && queue.isEmpty()) {
                        if (!started && firstChunkQueuedAtNs != 0) break;
                        queueLock.wait(100);
                    }
                    if (!running) break;
                    if (!started && !queue.isEmpty()) {
                        long waitedMs = (System.nanoTime() - firstChunkQueuedAtNs) / 1_000_000L;
                        if (queuedFrames >= prebufferFrames || waitedMs >= prebufferWaitMs) {
                            shouldStart = true;
                        } else {
                            queueLock.wait(10);
                            continue;
                        }
                    }
                }
                if (!started && shouldStart) {
                    // Trim stale pre-roll (a sender burst can deliver already-captured audio):
                    // keep the freshest prebufferFrames for the initial AudioTrack prefill.
                    synchronized (queueLock) {
                        while (queuedFrames > prebufferFrames && queue.size() > 1) {
                            Chunk old = queue.pollFirst();
                            if (old == null) break;
                            queuedFrames -= old.frames;
                            recycleChunkLocked(old);
                        }
                    }
                    // Prefill the AudioTrack BEFORE play() so the track never starts dry and no
                    // startup underrun is counted. Leave ~10 ms of track capacity as headroom.
                    int prefillCap = audioBufFrames > 0
                            ? Math.max(0, audioBufFrames - SAMPLE_RATE * 10 / 1000)
                            : prebufferFrames;
                    int prefillTarget = Math.min(prebufferFrames, prefillCap);
                    int prefill = 0;
                    long prefillDeadlineNs = System.nanoTime()
                            + (prebufferWaitMs + desiredPrebufferMs + 300L) * 1_000_000L;
                    while (running && prefill < prefillTarget) {
                        Chunk c2 = null;
                        synchronized (queueLock) {
                            if (!queue.isEmpty()) {
                                c2 = queue.pollFirst();
                                if (c2 != null) queuedFrames -= c2.frames;
                            }
                        }
                        if (c2 == null) {
                            // Wait briefly for the next chunk so the prefill reaches its target.
                            if (System.nanoTime() >= prefillDeadlineNs) break;
                            synchronized (queueLock) {
                                if (queue.isEmpty() && running) queueLock.wait(15);
                                if (!queue.isEmpty()) {
                                    c2 = queue.pollFirst();
                                    if (c2 != null) queuedFrames -= c2.frames;
                                }
                            }
                            if (c2 == null) {
                                // Stream paused before the prefill target; start with what we have
                                // once the grace deadline expires.
                                continue;
                            }
                        }
                        int n = writeFully(t, c2.data, 0, c2.frames * FRAME_BYTES);
                        if (n > 0) {
                            addMapping(writtenFrames, c2.ptsUs, c2.frames);
                            writtenFrames += c2.frames;
                            prefill += c2.frames;
                        }
                        synchronized (queueLock) {
                            recycleChunkLocked(c2);
                        }
                        if (t.getState() == AudioTrack.STATE_UNINITIALIZED) break;
                    }
                    t.play();
                    started = true;
                    playbackStarted = true;
                    continue;
                }
                synchronized (queueLock) {
                    c = queue.pollFirst();
                    if (c != null) queuedFrames -= c.frames;
                }
                if (c == null) {
                    continue;
                }
                int bytes = c.frames * FRAME_BYTES;
                int n = writeFully(t, c.data, 0, bytes);
                if (n == bytes) {
                    addMapping(writtenFrames, c.ptsUs, c.frames);
                    writtenFrames += c.frames;
                    audioWrittenFrames = writtenFrames;
                }
                synchronized (queueLock) {
                    recycleChunkLocked(c);
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable th) {
            if (running) {
                if (listener != null) listener.onAudioError(String.valueOf(th.getMessage()));
            }
        }
    }

    private AudioTrack buildTrack() {
        try {
            int minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) minBuf = SAMPLE_RATE * FRAME_BYTES / 20;
            audioMinBufFrames = minBuf / FRAME_BYTES;
            // Requested session buffer; never below the HAL minimum (Amlogic reports ~43 ms).
            int targetBytes = Math.max(minBuf, SAMPLE_RATE * FRAME_BYTES * desiredBufferMs / 1000);
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build();
            AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build();
            AudioTrack.Builder b = new AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(targetBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM);
            if (Build.VERSION.SDK_INT >= 26) {
                // Low-latency path (HAL-minimum ~43 ms buffer) for both movie and game sessions.
                b.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
            }
            AudioTrack t;
            try {
                t = b.build();
            } catch (Throwable lowLatencyFailure) {
                t = new AudioTrack.Builder()
                        .setAudioAttributes(attrs)
                        .setAudioFormat(fmt)
                        .setBufferSizeInBytes(Math.max(targetBytes, minBuf * 2))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build();
            }
            return t;
        } catch (Throwable t) {
            return null;
        }
    }

    private static int writeFully(AudioTrack t, byte[] data, int off, int len) {
        int total = 0;
        while (total < len) {
            int n = t.write(data, off + total, len - total, AudioTrack.WRITE_BLOCKING);
            if (n <= 0) return total > 0 ? total : n;
            total += n;
        }
        return total;
    }

    // ---------------------------------------------------------------------------------------------
    // PTS mapping (fixed ring, no per-chunk allocations) + clock
    // ---------------------------------------------------------------------------------------------
    private void addMapping(long frameStart, long ptsUs, int frames) {
        synchronized (mapLock) {
            Mapping m = mapRing[mapHead];
            if (m == null) {
                m = new Mapping();
                mapRing[mapHead] = m;
            }
            m.frameStart = frameStart;
            m.ptsUs = ptsUs;
            m.frames = frames;
            mapHead = (mapHead + 1) % MAP_RING;
            if (mapCount < MAP_RING) mapCount++;
        }
    }

    private long mapFrameToPts(long framePos) {
        synchronized (mapLock) {
            for (int k = 0; k < mapCount; k++) {
                int idx = (mapHead - 1 - k + MAP_RING * 2) % MAP_RING;
                Mapping m = mapRing[idx];
                if (m == null) continue;
                if (framePos >= m.frameStart && framePos < m.frameStart + m.frames) {
                    return m.ptsUs + (framePos - m.frameStart) * 1_000_000L / SAMPLE_RATE;
                }
                if (k == 0 && framePos >= m.frameStart + m.frames) {
                    // Slightly past the last written frame: extrapolate briefly.
                    long ahead = framePos - (m.frameStart + m.frames);
                    if (ahead < SAMPLE_RATE / 5) {
                        return m.ptsUs + (framePos - m.frameStart) * 1_000_000L / SAMPLE_RATE;
                    }
                }
            }
        }
        return Long.MIN_VALUE;
    }

    private void clockLoop() {
        AudioTimestamp ts = new AudioTimestamp();
        while (running) {
            try {
                Thread.sleep(12);
            } catch (InterruptedException ie) {
                break;
            }
            AudioTrack t = track;
            if (t == null) continue;
            boolean ok = false;
            long framePos = 0;
            long tvNs = 0;
            try {
                if (t.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                    if (t.getTimestamp(ts)) {
                        framePos = ts.framePosition;
                        tvNs = ts.nanoTime;
                        ok = true;
                    }
                }
            } catch (Throwable ignored) {
            }
            if (!ok) {
                try {
                    if (t.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                        framePos = t.getPlaybackHeadPosition() & 0xFFFFFFFFL;
                        tvNs = System.nanoTime();
                    }
                } catch (Throwable ignored) {
                }
            }
            if (framePos > 0) {
                long pts = mapFrameToPts(framePos);
                if (pts != Long.MIN_VALUE) {
                    long measuredOffset = tvNs - pts * 1000L;
                    if (!anchorValid) {
                        anchorOffsetNs = measuredOffset;
                        anchorValid = true;
                    } else {
                        long diff = measuredOffset - anchorOffsetNs;
                        if (Math.abs(diff) > 250_000_000L) {
                            // Real discontinuity (stream restart / big drop): re-anchor.
                            anchorOffsetNs = measuredOffset;
                        } else if (diff != 0) {
                            // Glide: proportional correction capped at 1.5 ms per 12 ms tick
                            // (~125 ms/s) so video pacing follows audio without visible jumps.
                            long corr = (long) (diff * 0.06);
                            long limit = 1_500_000L;
                            if (corr > limit) corr = limit;
                            else if (corr < -limit) corr = -limit;
                            anchorOffsetNs += corr;
                        }
                    }
                    anchorHeadFrame = framePos;
                    anchorHeadPtsUs = pts;
                    anchorHeadTvNs = tvNs;
                    anchorFromTimestamp = ok;
                    audioTsDeltaNs = ok ? (tvNs - System.nanoTime()) : 0L;
                    if (android.util.Log.isLoggable("LMLatency", android.util.Log.DEBUG)
                            && tvNs - audioLogLastNs >= 1_000_000_000L) {
                        audioLogLastNs = tvNs;
                        int under = 0;
                        long headPos = -1;
                        try {
                            under = t.getUnderrunCount();
                            headPos = t.getPlaybackHeadPosition() & 0xFFFFFFFFL;
                        } catch (Throwable ignored) {
                        }
                        android.util.Log.d("LMLatencyAudio", String.format(java.util.Locale.US,
                                "audio anchor=%s queued=%dms headFrame=%d headPos=%d headPts=%d written=%d bufFrames=%d minBuf=%d under=%d tsDelta=%.1fms",
                                anchorFromTimestamp, queuedFrames * 1000L / SAMPLE_RATE,
                                anchorHeadFrame, headPos, anchorHeadPtsUs, audioWrittenFrames,
                                audioBufFrames, audioMinBufFrames, under, audioTsDeltaNs / 1e6f));
                    }
                }
            }
        }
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
