package com.leanhome.mirror.tv;

import com.leanhome.mirror.AudioFec;
import com.leanhome.mirror.MirrorProto;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Receiver audio engine for LeanMirror v2.
 *
 * The sender encodes media audio to Opus (192 kbps, 48 kHz stereo) and sends 20 ms packets over
 * UDP, protected by a 3+2 FEC block (any two missing packets in a block are rebuilt). If UDP is
 * unavailable, the same packets arrive framed over the audio TCP socket.
 *
 * Audio is the master clock in Movie mode: each decoded Opus packet carries the phone capture
 * timestamp (us), and AudioTrack.getTimestamp() maps that timeline onto this device's
 * CLOCK_MONOTONIC so the movie renderer can show each frame when its matching audio is audible.
 *
 *  - Movie: stability + 1:1 audio sync. Deeper jitter target (110 ms), 200 ms track buffer and
 *    150 ms prefill absorb network/TV hiccups.
 *  - Game: minimum latency. 45 ms jitter target, 100 ms track buffer and 85 ms prefill, paired
 *    with immediate video rendering.
 *
 * Missing/late packets are concealed with a short fade of the last decoded frame instead of
 * letting AudioTrack run dry, so packet loss becomes a small, bounded audio artifact while the
 * track never underruns. A track-fill feedback resampler compensates phone/TV clock drift.
 */
public final class MirrorAudioPlayer {

    public static final int SAMPLE_RATE = MirrorProto.SAMPLE_RATE;
    public static final int CHANNELS = 2;
    private static final int FRAME_BYTES = CHANNELS * 2; // PCM16

    // MOVIE = stability + 1:1 audio-clock A/V sync.
    private static final int MOVIE_TRACK_BUFFER_MS = 200;
    private static final int MOVIE_PREBUFFER_MS = 150;
    private static final int MOVIE_JITTER_MS = 110;
    private static final int MOVIE_RECOVER_GRACE_MS = 60;

    // GAME = minimum latency.
    private static final int GAME_TRACK_BUFFER_MS = 100;
    private static final int GAME_PREBUFFER_MS = 85;
    private static final int GAME_JITTER_MS = 45;
    private static final int GAME_RECOVER_GRACE_MS = 35;

    /** Extra wait beyond the prebuffer target before starting with whatever arrived. */
    private static final int PREBUFFER_WAIT_GRACE_MS = 120;
    private static final int MAP_RING = 64;
    private static final int UDP_BUFFER_BYTES = 2048;
    private static final int MAX_OPUS_PACKET = 4000;

    public interface Listener {
        void onAudioDisconnected();
        void onAudioError(String message);
    }

    private static final class Frame {
        final int seq;
        final long ptsUs;
        final int samples;
        final byte[] payload;
        final long arrivalNs;

        Frame(int seq, long ptsUs, int samples, byte[] payload, long arrivalNs) {
            this.seq = seq;
            this.ptsUs = ptsUs;
            this.samples = samples;
            this.payload = payload;
            this.arrivalNs = arrivalNs;
        }
    }

    private static final class FecBlock {
        final int base;
        final byte[][] data = new byte[AudioFec.DATA_SHARDS][];
        final byte[][] parity = new byte[AudioFec.PARITY_SHARDS][];

        FecBlock(int base) {
            this.base = base;
        }
    }

    private static final class PcmChunk {
        final byte[] data;
        final int frames;
        final long ptsUs;

        PcmChunk(byte[] data, int frames, long ptsUs) {
            this.data = data;
            this.frames = frames;
            this.ptsUs = ptsUs;
        }
    }

    private static final class Decoded {
        final byte[] pcm;
        final int frames;
        final long ptsUs;

        Decoded(byte[] pcm, int frames, long ptsUs) {
            this.pcm = pcm;
            this.frames = frames;
            this.ptsUs = ptsUs;
        }
    }

    private static final class Mapping {
        long frameStart;
        long ptsUs;
        int frames;
    }

    private final Listener listener;
    private final Object lock = new Object(); // frames, FEC blocks, scheduler
    private final Object pcmLock = new Object(); // decoded PCM queue
    private final Object mapLock = new Object();

    private final TreeMap<Integer, Frame> frames = new TreeMap<>();
    private final TreeMap<Integer, FecBlock> blocks = new TreeMap<>();
    private final ArrayDeque<PcmChunk> pcmQueue = new ArrayDeque<>();
    private long pcmQueuedFrames = 0;

    private long nextSeq = -1;
    private long nextReleaseNs = 0;
    private long targetDelayNs = 0;
    private long recoverGraceNs = 0;
    private long nextConcealPtsUs = 0;

    private final Mapping[] mapRing = new Mapping[MAP_RING];
    private int mapHead = 0;
    private int mapCount = 0;

    private volatile boolean running = false;
    private volatile boolean lowLatencyMode = false;
    private volatile boolean playbackStarted = false;
    private volatile int desiredBufferMs = MOVIE_TRACK_BUFFER_MS;
    private volatile int desiredPrebufferMs = MOVIE_PREBUFFER_MS;
    private volatile Socket socket;
    private DatagramSocket udpSocket;
    private int sessionId = 0;

    private volatile InetAddress udpPeerAddr;
    private volatile int udpPeerPort = 0;
    private long firstUdpPacketNs = 0;
    private long lastUdpAckNs = 0;
    private int udpAcksSent = 0;

    private AudioTrack track;
    private volatile MediaCodec decoder;
    private int pcmOutputEncoding = AudioFormat.ENCODING_PCM_16BIT;
    private int audioBufFrames = 0;

    // Adaptive clock compensation: the sender capture clock and this TV's 48 kHz audio clock are
    // independent crystals (a phone's playback-capture path can be off by several tenths of a
    // percent). A proportional resampler keeps the total queued audio near the target cushion, so
    // a slow sender cannot drain the track (underruns) and a fast sender cannot grow latency.
    private volatile long writtenFramesForCushion = 0;
    private volatile double trackFillSmoothed = 0;
    private double targetTrackFrames = 0;
    private static final double MAX_CLOCK_RESAMPLE = 0.02;
    private static final double MAX_JITTER_CADENCE_ADJ = 0.015;

    private Thread tcpThread;
    private Thread udpThread;
    private Thread schedulerThread;
    private Thread writerThread;
    private Thread clockThread;

    // Audio -> TV-monotonic clock anchor, published by clockThread.
    // Smoothed mapping: TV_time_ns = anchorOffsetNs + phonePts_us * 1000.
    private volatile boolean anchorValid = false;
    private volatile long anchorOffsetNs = 0;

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
     * Returns the TV CLOCK_MONOTONIC time (ns) at which audio carrying the given phone timestamp
     * (us) should be audible, or Long.MIN_VALUE when no anchor is available yet.
     */
    public long tvTimeForPtsUs(long ptsUs) {
        if (!anchorValid) return Long.MIN_VALUE;
        long t = anchorOffsetNs + ptsUs * 1000L;
        long now = System.nanoTime();
        if (t - now > 2_000_000_000L || now - t > 5_000_000_000L) return Long.MIN_VALUE;
        return t;
    }

    /** Attaches a freshly accepted audio handshake. Any previous session is torn down first. */
    public void start(Socket s, boolean lowLatency, int sessionId) {
        stop();
        lowLatencyMode = lowLatency;
        this.sessionId = sessionId;
        playbackStarted = false;
        desiredBufferMs = lowLatency ? GAME_TRACK_BUFFER_MS : MOVIE_TRACK_BUFFER_MS;
        desiredPrebufferMs = lowLatency ? GAME_PREBUFFER_MS : MOVIE_PREBUFFER_MS;
        targetDelayNs = (lowLatency ? GAME_JITTER_MS : MOVIE_JITTER_MS) * 1_000_000L;
        recoverGraceNs = (lowLatency ? GAME_RECOVER_GRACE_MS : MOVIE_RECOVER_GRACE_MS) * 1_000_000L;
        targetTrackFrames = desiredPrebufferMs * SAMPLE_RATE / 1000.0;
        trackFillSmoothed = targetTrackFrames;
        writtenFramesForCushion = 0;
        socket = s;
        running = true;
        synchronized (lock) {
            frames.clear();
            blocks.clear();
            nextSeq = -1;
            nextReleaseNs = 0;
            nextConcealPtsUs = 0;
        }
        synchronized (pcmLock) {
            pcmQueue.clear();
            pcmQueuedFrames = 0;
        }
        synchronized (mapLock) {
            mapHead = 0;
            mapCount = 0;
        }
        anchorValid = false;
        udpPeerAddr = null;
        udpPeerPort = 0;
        firstUdpPacketNs = 0;
        lastUdpAckNs = 0;
        udpAcksSent = 0;
        bindUdp();

        tcpThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
                } catch (Throwable ignored) {
                }
                tcpLoop();
            }
        }, "LeanMirrorAudioRx");
        tcpThread.start();

        if (udpSocket != null) {
            udpThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
                    } catch (Throwable ignored) {
                    }
                    udpLoop();
                }
            }, "LeanMirrorAudioUdp");
            udpThread.start();
        }

        schedulerThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
                } catch (Throwable ignored) {
                }
                schedulerLoop();
            }
        }, "LeanMirrorAudioDecode");
        schedulerThread.start();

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

    private void bindUdp() {
        try {
            DatagramSocket ds = new DatagramSocket(null);
            ds.setReuseAddress(true);
            ds.setReceiveBufferSize(128 * 1024);
            ds.bind(new InetSocketAddress(MirrorProto.AUDIO_UDP_PORT));
            udpSocket = ds;
        } catch (Throwable t) {
            udpSocket = null; // sender will fall back to TCP framing
        }
    }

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
        DatagramSocket ds = udpSocket;
        udpSocket = null;
        if (ds != null) {
            try {
                ds.close();
            } catch (Throwable ignored) {
            }
        }
        synchronized (lock) {
            lock.notifyAll();
        }
        synchronized (pcmLock) {
            pcmQueue.clear();
            pcmQueuedFrames = 0;
            pcmLock.notifyAll();
        }
        joinQuietly(tcpThread);
        joinQuietly(udpThread);
        joinQuietly(schedulerThread);
        joinQuietly(writerThread);
        joinQuietly(clockThread);
        tcpThread = udpThread = schedulerThread = writerThread = clockThread = null;
        MediaCodec dec = decoder;
        decoder = null;
        if (dec != null) closeDecoder(dec);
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
        playbackStarted = false;
        synchronized (lock) {
            frames.clear();
            blocks.clear();
        }
    }

    private static void joinQuietly(Thread t) {
        if (t == null || t == Thread.currentThread()) return;
        try {
            t.join(800);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeDecoder(MediaCodec dec) {
        if (dec == null) return;
        try {
            dec.stop();
        } catch (Throwable ignored) {
        }
        try {
            dec.release();
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Network ingress: UDP (primary) and TCP (fallback)
    // ---------------------------------------------------------------------------------------------
    private void udpLoop() {
        DatagramSocket ds = udpSocket;
        if (ds == null) return;
        byte[] buf = new byte[UDP_BUFFER_BYTES];
        while (running) {
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                ds.receive(p);
                if (!running) break;
                handlePacket(buf, p.getOffset(), p.getLength(), true, p.getAddress(), p.getPort());
            } catch (SocketException se) {
                break;
            } catch (Throwable t) {
                if (!running) break;
            }
        }
    }

    private void tcpLoop() {
        Socket s = socket;
        if (s == null) return;
        try {
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 16 * 1024));
            byte[] hdr = new byte[MirrorProto.AUDIO_PACKET_HEADER_SIZE];
            while (running) {
                int payloadLen = in.readUnsignedShort();
                if (payloadLen <= 0 || payloadLen > MAX_OPUS_PACKET) throw new IOException("bad audio frame " + payloadLen);
                in.readFully(hdr);
                byte[] all = new byte[MirrorProto.AUDIO_PACKET_HEADER_SIZE + payloadLen];
                System.arraycopy(hdr, 0, all, 0, hdr.length);
                in.readFully(all, hdr.length, payloadLen);
                handlePacket(all, 0, all.length, false, null, 0);
            }
        } catch (EOFException eof) {
        } catch (Throwable t) {
            if (running && !(t instanceof SocketException)) {
                // fall through to disconnect notification
            }
        } finally {
            if (running && socket == s && listener != null) listener.onAudioDisconnected();
        }
    }

    private void handlePacket(byte[] buf, int off, int len, boolean fromUdp, InetAddress addr, int port) {
        if (len < MirrorProto.AUDIO_PACKET_HEADER_SIZE) return;
        ByteBuffer bb = ByteBuffer.wrap(buf, off, len).order(ByteOrder.BIG_ENDIAN);
        if (bb.getInt(0) != sessionId) return;
        int seq = bb.getInt(4);
        long ptsUs = bb.getLong(8);
        int samples = bb.getShort(16) & 0xFFFF;
        int flags = bb.getShort(18) & 0xFFFF;
        int payloadOff = off + MirrorProto.AUDIO_PACKET_HEADER_SIZE;
        int payloadLen = len - MirrorProto.AUDIO_PACKET_HEADER_SIZE;
        if (payloadLen <= 0 || payloadLen > MAX_OPUS_PACKET || samples > SAMPLE_RATE) return;
        long now = System.nanoTime();
        boolean ackPending = false;
        synchronized (lock) {
            if (!running) return;
            if (fromUdp) {
                if (udpPeerAddr == null || !udpPeerAddr.equals(addr) || udpPeerPort != port) {
                    udpPeerAddr = addr;
                    udpPeerPort = port;
                    udpAcksSent = 0;
                    firstUdpPacketNs = now;
                }
                if (udpAcksSent < 4 || (now - firstUdpPacketNs < 1_500_000_000L
                        && now - lastUdpAckNs > 300_000_000L)) {
                    ackPending = true;
                    udpAcksSent++;
                    lastUdpAckNs = now;
                }
            }
            if ((flags & MirrorProto.AUDIO_PACKET_FLAG_FEC) != 0) {
                int parity = (flags >> MirrorProto.AUDIO_PACKET_PARITY_SHIFT) & 3;
                if (parity >= AudioFec.PARITY_SHARDS) return;
                FecBlock b = blocks.get(seq);
                if (b == null) {
                    b = new FecBlock(seq);
                    blocks.put(seq, b);
                }
                if (b.parity[parity] == null) {
                    b.parity[parity] = Arrays.copyOfRange(buf, payloadOff, payloadOff + payloadLen);
                    tryRecoverLocked(b, now);
                }
            } else {
                if (nextSeq >= 0 && seq < nextSeq) {
                    return;
                }
                if (!frames.containsKey(seq)) {
                    int s = samples > 0 ? samples : MirrorProto.opusPacketSamples(buf, payloadOff, payloadLen);
                    frames.put(seq, new Frame(seq, ptsUs, s,
                            Arrays.copyOfRange(buf, payloadOff, payloadOff + payloadLen), now));
                }
                int base = seq - Math.floorMod(seq, AudioFec.DATA_SHARDS);
                int slot = Math.floorMod(seq, AudioFec.DATA_SHARDS);
                FecBlock b = blocks.get(base);
                if (b == null) {
                    b = new FecBlock(base);
                    blocks.put(base, b);
                }
                if (b.data[slot] == null) {
                    b.data[slot] = Arrays.copyOfRange(buf, payloadOff, payloadOff + payloadLen);
                    tryRecoverLocked(b, now);
                }
                pruneBlocksLocked();
                lock.notifyAll();
            }
        }
        if (ackPending) sendUdpAck(addr, port);
    }

    /** Called with lock held. Rebuilds any missing data shards of a block once enough arrived. */
    private void tryRecoverLocked(FecBlock b, long now) {
        byte[] ref = b.parity[0] != null ? b.parity[0] : b.parity[1];
        if (ref == null || ref.length < AudioFec.PREFIX_BYTES) return;
        int[] lens = new int[AudioFec.DATA_SHARDS];
        long[] pts = new long[AudioFec.DATA_SHARDS];
        for (int i = 0; i < AudioFec.DATA_SHARDS; i++) {
            int l = ((ref[i * 2] & 0xFF) << 8) | (ref[i * 2 + 1] & 0xFF);
            if (l <= 0 || l > MAX_OPUS_PACKET) return;
            lens[i] = l;
            int po = AudioFec.LENGTHS_BYTES + i * 8;
            pts[i] = ((long) (ref[po] & 0xFF) << 56) | ((long) (ref[po + 1] & 0xFF) << 48)
                    | ((long) (ref[po + 2] & 0xFF) << 40) | ((long) (ref[po + 3] & 0xFF) << 32)
                    | ((long) (ref[po + 4] & 0xFF) << 24) | ((long) (ref[po + 5] & 0xFF) << 16)
                    | ((long) (ref[po + 6] & 0xFF) << 8) | (long) (ref[po + 7] & 0xFF);
        }
        int missing = 0;
        int maxLen = 0;
        for (int i = 0; i < AudioFec.DATA_SHARDS; i++) {
            if (b.data[i] == null) missing++;
            else if (b.data[i].length != lens[i]) return; // inconsistent parity
            if (lens[i] > maxLen) maxLen = lens[i];
        }
        if (missing == 0) {
            blocks.remove(b.base);
            return;
        }
        byte[][] data = new byte[AudioFec.DATA_SHARDS][];
        for (int i = 0; i < AudioFec.DATA_SHARDS; i++) data[i] = b.data[i];
        byte[] p0 = paritySlice(b.parity[0], maxLen);
        byte[] p1 = paritySlice(b.parity[1], maxLen);
        if (p0 == null && p1 == null) return;
        int recovered = AudioFec.recover(data, lens, p0, p1);
        if (recovered <= 0) return;
        boolean allPresent = true;
        for (int i = 0; i < AudioFec.DATA_SHARDS; i++) {
            if (b.data[i] == null && data[i] != null) {
                b.data[i] = data[i];
            }
            if (b.data[i] == null) {
                allPresent = false;
                continue;
            }
            int seq = b.base + i;
            if ((nextSeq < 0 || seq >= nextSeq) && !frames.containsKey(seq)) {
                int samples = MirrorProto.opusPacketSamples(b.data[i], 0, b.data[i].length);
                frames.put(seq, new Frame(seq, pts[i], samples, b.data[i], now - targetDelayNs));
            }
        }
        if (allPresent) blocks.remove(b.base);
        lock.notifyAll();
    }

    private static byte[] paritySlice(byte[] parityPayload, int expectedLen) {
        if (parityPayload == null) return null;
        if (parityPayload.length - AudioFec.PREFIX_BYTES < expectedLen) return null;
        return Arrays.copyOfRange(parityPayload, AudioFec.PREFIX_BYTES,
                AudioFec.PREFIX_BYTES + expectedLen);
    }

    private void pruneBlocksLocked() {
        while (blocks.size() > 64) {
            Map.Entry<Integer, FecBlock> first = blocks.firstEntry();
            if (first == null) break;
            blocks.remove(first.getKey());
        }
        if (nextSeq >= 0) {
            int limit = (int) nextSeq;
            while (!blocks.isEmpty()) {
                Map.Entry<Integer, FecBlock> first = blocks.firstEntry();
                FecBlock b = first.getValue();
                if (b.base + AudioFec.DATA_SHARDS <= limit) blocks.remove(first.getKey());
                else break;
            }
        }
    }

    private void sendUdpAck(InetAddress addr, int port) {
        DatagramSocket ds = udpSocket;
        if (ds == null || addr == null) return;
        byte[] ack = new byte[8];
        ack[0] = 'L';
        ack[1] = 'M';
        ack[2] = 'U';
        ack[3] = '2';
        ack[4] = (byte) (sessionId >>> 24);
        ack[5] = (byte) (sessionId >>> 16);
        ack[6] = (byte) (sessionId >>> 8);
        ack[7] = (byte) sessionId;
        try {
            ds.send(new DatagramPacket(ack, ack.length, addr, port));
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Opus decoder + jitter/reorder/concealment scheduler
    // ---------------------------------------------------------------------------------------------
    private static final byte[] OPUS_HEAD = {0x4F, 0x70, 0x75, 0x73, 0x48, 0x65, 0x61, 0x64, 0x01, 0x02,
            0x00, 0x00, (byte) 0x80, (byte) 0xBB, 0x00, 0x00, 0x00, 0x00, 0x00};

    private static byte[] sampleZeroLE() {
        byte[] b = new byte[8];
        return b; // 64-bit little-endian codec delay / seek pre-roll (0 ns)
    }

    private MediaCodec buildDecoder() {
        try {
            MediaFormat fmt = MediaFormat.createAudioFormat("audio/opus", SAMPLE_RATE, CHANNELS);
            try {
                fmt.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
            } catch (Throwable ignored) {
            }
            // MediaCodec Opus CSD: csd-0 identification header, csd-1 codec delay (ns, LE64),
            // csd-2 seek pre-roll (ns, LE64).
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(OPUS_HEAD));
            fmt.setByteBuffer("csd-1", ByteBuffer.wrap(sampleZeroLE()));
            fmt.setByteBuffer("csd-2", ByteBuffer.wrap(sampleZeroLE()));
            MediaCodec d = MediaCodec.createDecoderByType("audio/opus");
            d.configure(fmt, null, null, 0);
            d.start();
            return d;
        } catch (Throwable t) {
            return null;
        }
    }

    private void schedulerLoop() {
        MediaCodec dec = buildDecoder();
        if (dec == null) {
            if (running && listener != null) listener.onAudioError("Opus decoder init failed");
            running = false;
            synchronized (pcmLock) {
                pcmLock.notifyAll();
            }
            return;
        }
        decoder = dec;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] lastPcm = null;
        double concealGain = 0.7;
        boolean inGap = false;
        try {
            while (running) {
                Frame f = null;
                boolean conceal = false;
                synchronized (lock) {
                    while (running) {
                        long now = System.nanoTime();
                        if (nextSeq < 0) {
                            if (frames.isEmpty()) {
                                lock.wait(20);
                                continue;
                            }
                            nextSeq = frames.firstKey();
                        }
                        Frame cand = frames.get((int) nextSeq);
                        if (cand != null) {
                            long due = cand.arrivalNs + targetDelayNs;
                            long releaseAt = nextReleaseNs == 0 ? due : Math.max(nextReleaseNs, due);
                            if (releaseAt > now) {
                                long waitNs = Math.min(releaseAt - now, 10_000_000L);
                                lock.wait(waitNs / 1_000_000L, (int) (waitNs % 1_000_000L));
                                continue;
                            }
                            f = frames.remove((int) nextSeq);
                            nextSeq++;
                            long durNs = (long) Math.max(f.samples, 1) * 1_000_000_000L / SAMPLE_RATE;
                            // Keep the packet jitter buffer near its target depth: more queued
                            // packets -> release slightly faster, fewer -> release slightly slower.
                            int targetJq = lowLatencyMode ? 2 : 5;
                            int jq = frames.size();
                            double jAdj = -(jq - targetJq) * 0.01;
                            if (jAdj > MAX_JITTER_CADENCE_ADJ) jAdj = MAX_JITTER_CADENCE_ADJ;
                            else if (jAdj < -MAX_JITTER_CADENCE_ADJ) jAdj = -MAX_JITTER_CADENCE_ADJ;
                            nextReleaseNs = releaseAt + (long) (durNs * (1.0 + jAdj));
                            inGap = false;
                            break;
                        }
                        if (nextReleaseNs == 0) {
                            lock.wait(20);
                            continue;
                        }
                        long slot = nextReleaseNs;
                        // Wait for FEC/late arrival only on the first missing slot of a gap;
                        // consecutive missing slots are concealed at the exact frame cadence so
                        // AudioTrack keeps receiving 20 ms of PCM and never runs dry.
                        long deadline = slot + (inGap ? 0 : recoverGraceNs);
                        if (now < deadline) {
                            long waitNs = Math.min(deadline - now, 10_000_000L);
                            lock.wait(waitNs / 1_000_000L, (int) (waitNs % 1_000_000L));
                            continue;
                        }
                        nextSeq++;
                        nextReleaseNs = slot + (long) MirrorProto.AUDIO_PACKET_FRAMES * 1_000_000_000L / SAMPLE_RATE;
                        conceal = true;
                        inGap = true;
                        break;
                    }
                }
                if (!running) break;
                if (conceal) {
                    int framesOut = MirrorProto.AUDIO_PACKET_FRAMES;
                    byte[] pcm;
                    if (lastPcm != null && lastPcm.length == framesOut * FRAME_BYTES) {
                        pcm = fadePcm(lastPcm, concealGain);
                        concealGain *= 0.5;
                        if (concealGain < 0.02) concealGain = 0.02;
                    } else {
                        pcm = new byte[framesOut * FRAME_BYTES];
                    }
                    long pts = nextConcealPtsUs;
                    if (nextConcealPtsUs > 0) {
                        nextConcealPtsUs += (long) framesOut * 1_000_000L / SAMPLE_RATE;
                    }
                    pushPcm(pcm, framesOut, pts);
                    continue;
                }
                List<Decoded> decoded = decodePacket(dec, f, info);
                if (decoded != null && !decoded.isEmpty()) {
                    for (Decoded d : decoded) {
                        if (d.pcm == null || d.frames <= 0) continue;
                        lastPcm = d.pcm;
                        concealGain = 0.7;
                        nextConcealPtsUs = d.ptsUs + (long) d.frames * 1_000_000L / SAMPLE_RATE;
                        double ratio = trackResampleRatio();
                        byte[] outPcm = d.pcm;
                        int outFrames = d.frames;
                        if (ratio != 1.0) {
                            int target = (int) Math.round(d.frames * ratio);
                            if (target >= 1 && target <= d.frames * 1.1 && target >= d.frames * 0.9) {
                                outPcm = resamplePcm(d.pcm, d.frames, target);
                                outFrames = target;
                            }
                        }
                        pushPcm(outPcm, outFrames, d.ptsUs);
                    }
                } else {
                    // Should not happen on a working decoder; conceal this slot to keep the track fed.
                    int framesOut = Math.max(f.samples, 1);
                    byte[] pcm = lastPcm != null && lastPcm.length == framesOut * FRAME_BYTES
                            ? fadePcm(lastPcm, concealGain) : new byte[framesOut * FRAME_BYTES];
                    long pts = nextConcealPtsUs > 0 ? nextConcealPtsUs : f.ptsUs;
                    nextConcealPtsUs = pts + (long) framesOut * 1_000_000L / SAMPLE_RATE;
                    pushPcm(pcm, framesOut, pts);
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            if (running && listener != null) listener.onAudioError(String.valueOf(t.getMessage()));
        } finally {
            decoder = null;
            closeDecoder(dec);
        }
    }

    private List<Decoded> decodePacket(MediaCodec dec, Frame f, MediaCodec.BufferInfo info) {
        List<Decoded> out = null;
        int inIdx = -1;
        long inDeadline = System.nanoTime() + 50_000_000L;
        while (running) {
            try {
                inIdx = dec.dequeueInputBuffer(5000);
            } catch (Throwable t) {
                return null;
            }
            if (inIdx >= 0) break;
            if (System.nanoTime() >= inDeadline) break;
        }
        if (inIdx < 0) return null;
        try {
            ByteBuffer ib = dec.getInputBuffer(inIdx);
            if (ib == null) return null;
            ib.clear();
            ib.put(f.payload);
            dec.queueInputBuffer(inIdx, 0, f.payload.length, f.ptsUs, 0);
            long deadline = System.nanoTime() + 100_000_000L;
            while (running) {
                int outIdx;
                try {
                    outIdx = dec.dequeueOutputBuffer(info, out == null ? 5000 : 0);
                } catch (Throwable t) {
                    break;
                }
                if (outIdx >= 0) {
                    try {
                        if (info.size > 0) {
                            ByteBuffer ob = dec.getOutputBuffer(outIdx);
                            if (ob != null) {
                                ob.position(info.offset);
                                ob.limit(info.offset + info.size);
                                byte[] pcm;
                                int frames;
                                if (pcmOutputEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                                    int n = info.size / 4;
                                    float[] fl = new float[n];
                                    ob.asFloatBuffer().get(fl, 0, n);
                                    pcm = new byte[n * 2];
                                    for (int i = 0; i < n; i++) {
                                        int s = Math.round(fl[i] * 32767f);
                                        if (s > 32767) s = 32767;
                                        else if (s < -32768) s = -32768;
                                        pcm[i * 2] = (byte) s;
                                        pcm[i * 2 + 1] = (byte) (s >> 8);
                                    }
                                    frames = n / CHANNELS;
                                } else {
                                    pcm = new byte[info.size];
                                    ob.get(pcm);
                                    frames = info.size / FRAME_BYTES;
                                }
                                if (frames > 0) {
                                    if (out == null) out = new ArrayList<>(1);
                                    long pts = info.presentationTimeUs > 0 ? info.presentationTimeUs : f.ptsUs;
                                    out.add(new Decoded(pcm, frames, pts));
                                }
                            }
                        }
                    } finally {
                        try {
                            dec.releaseOutputBuffer(outIdx, false);
                        } catch (Throwable ignored) {
                        }
                    }
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    try {
                        MediaFormat of = dec.getOutputFormat();
                        pcmOutputEncoding = of.containsKey(MediaFormat.KEY_PCM_ENCODING)
                                ? of.getInteger(MediaFormat.KEY_PCM_ENCODING) : AudioFormat.ENCODING_PCM_16BIT;
                    } catch (Throwable ignored) {
                    }
                } else if (outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                    continue;
                } else { // INFO_TRY_AGAIN_LATER
                    if (out != null) break;
                    if (System.nanoTime() >= deadline) break;
                }
            }
        } catch (Throwable t) {
            // treated as no output; caller conceals the slot
        }
        return out;
    }

    private static byte[] fadePcm(byte[] src, double gain) {
        byte[] out = new byte[src.length];
        for (int i = 0; i + 1 < src.length; i += 2) {
            int v = (short) ((src[i] & 0xFF) | (src[i + 1] << 8));
            int s = (int) Math.round(v * gain);
            if (s > 32767) s = 32767;
            else if (s < -32768) s = -32768;
            out[i] = (byte) s;
            out[i + 1] = (byte) (s >> 8);
        }
        return out;
    }

    /**
     * Clock compensation ratio driven by the AudioTrack fill: >1 stretches decoded PCM when the
     * track is low (slow sender / fast TV clock), <1 shrinks it when the track is too full.
     */
    private double trackResampleRatio() {
        double target = targetTrackFrames;
        if (target <= 0) return 1.0;
        double err = (target - trackFillSmoothed) / target;
        if (Math.abs(err) < 0.002) return 1.0;
        if (err > MAX_CLOCK_RESAMPLE) err = MAX_CLOCK_RESAMPLE;
        else if (err < -MAX_CLOCK_RESAMPLE) err = -MAX_CLOCK_RESAMPLE;
        return 1.0 + err;
    }

    /** Linear-interpolation resample (stereo PCM16 LE) from inFrames to outFrames. */
    private static byte[] resamplePcm(byte[] src, int inFrames, int outFrames) {
        if (src == null || inFrames <= 0 || outFrames <= 0) return src;
        if (outFrames == inFrames) return src;
        byte[] out = new byte[outFrames * FRAME_BYTES];
        double step = (double) inFrames / outFrames;
        for (int i = 0; i < outFrames; i++) {
            double pos = i * step;
            int i0 = (int) pos;
            if (i0 >= inFrames) i0 = inFrames - 1;
            int i1 = i0 + 1 < inFrames ? i0 + 1 : i0;
            double f = pos - i0;
            int l0 = (short) ((src[i0 * 4] & 0xFF) | (src[i0 * 4 + 1] << 8));
            int l1 = (short) ((src[i1 * 4] & 0xFF) | (src[i1 * 4 + 1] << 8));
            int r0 = (short) ((src[i0 * 4 + 2] & 0xFF) | (src[i0 * 4 + 3] << 8));
            int r1 = (short) ((src[i1 * 4 + 2] & 0xFF) | (src[i1 * 4 + 3] << 8));
            int l = (int) Math.round(l0 + (l1 - l0) * f);
            int r = (int) Math.round(r0 + (r1 - r0) * f);
            out[i * 4] = (byte) l;
            out[i * 4 + 1] = (byte) (l >> 8);
            out[i * 4 + 2] = (byte) r;
            out[i * 4 + 3] = (byte) (r >> 8);
        }
        return out;
    }

    private void pushPcm(byte[] pcm, int frames, long ptsUs) {
        synchronized (pcmLock) {
            if (!running) return;
            pcmQueue.addLast(new PcmChunk(pcm, frames, ptsUs));
            pcmQueuedFrames += frames;
            pcmLock.notifyAll();
        }
    }

    private PcmChunk pollPcm() {
        synchronized (pcmLock) {
            PcmChunk c = pcmQueue.pollFirst();
            if (c != null) pcmQueuedFrames -= c.frames;
            return c;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Writer: PCM queue -> AudioTrack
    // ---------------------------------------------------------------------------------------------
    private void writerLoop() {
        AudioTrack t = buildTrack();
        if (t == null) {
            if (running && listener != null) listener.onAudioError("AudioTrack init failed");
            running = false;
            return;
        }
        track = t;
        try {
            audioBufFrames = t.getBufferSizeInFrames();
        } catch (Throwable ignored) {
        }
        long writtenFrames = 0;
        boolean started = false;
        long firstPcmNs = 0;
        final int prebufferFrames = SAMPLE_RATE * desiredPrebufferMs / 1000;
        final int prebufferWaitMs = desiredPrebufferMs + PREBUFFER_WAIT_GRACE_MS;
        // Extra cushion present when playback starts so the first seconds (sender warm-up,
        // Wi-Fi association bursts) cannot drain the track before clock compensation settles.
        final int startupExtraFrames = SAMPLE_RATE * 60 / 1000;
        try {
            while (running) {
                boolean shouldStart = false;
                synchronized (pcmLock) {
                    while (running && pcmQueue.isEmpty()) {
                        if (!started && firstPcmNs != 0) break;
                        pcmLock.wait(100);
                    }
                    if (!running) break;
                    if (!started && !pcmQueue.isEmpty()) {
                        if (firstPcmNs == 0) firstPcmNs = System.nanoTime();
                        long waitedMs = (System.nanoTime() - firstPcmNs) / 1_000_000L;
                        if (pcmQueuedFrames >= prebufferFrames + startupExtraFrames
                                || waitedMs >= prebufferWaitMs + 60) {
                            shouldStart = true;
                        } else {
                            pcmLock.wait(10);
                            continue;
                        }
                    }
                }
                if (!started && shouldStart) {
                    // Prefill the AudioTrack BEFORE play() so it never starts dry.
                    int prefillCap = audioBufFrames > 0
                            ? Math.max(0, audioBufFrames - SAMPLE_RATE * 10 / 1000)
                            : prebufferFrames;
                    int prefillTarget = Math.min(prebufferFrames, prefillCap);
                    int prefill = 0;
                    long deadline = System.nanoTime()
                            + (prebufferWaitMs + desiredPrebufferMs + 300L) * 1_000_000L;
                    while (running && prefill < prefillTarget) {
                        PcmChunk c2 = pollPcm();
                        if (c2 == null) {
                            if (System.nanoTime() >= deadline) break;
                            synchronized (pcmLock) {
                                if (pcmQueue.isEmpty() && running) pcmLock.wait(15);
                            }
                            c2 = pollPcm();
                            if (c2 == null) continue;
                        }
                        int n = writeFully(t, c2.data, 0, c2.data.length);
                        if (n > 0) {
                            if (c2.ptsUs > 0) addMapping(writtenFrames, c2.ptsUs, c2.frames);
                            writtenFrames += c2.frames;
                            writtenFramesForCushion = writtenFrames;
                            prefill += c2.frames;
                        }
                        if (t.getState() == AudioTrack.STATE_UNINITIALIZED) break;
                    }
                    if (!running) break;
                    t.play();
                    started = true;
                    playbackStarted = true;
                    continue;
                }
                PcmChunk c = pollPcm();
                if (c == null) {
                    synchronized (pcmLock) {
                        if (running && pcmQueue.isEmpty()) pcmLock.wait(100);
                    }
                    c = pollPcm();
                }
                if (c == null) {
                    if (!running) break;
                    // Safety net only: the scheduler normally conceals before the queue runs dry.
                    byte[] silence = new byte[MirrorProto.AUDIO_PACKET_FRAMES * FRAME_BYTES];
                    writeFully(t, silence, 0, silence.length);
                    continue;
                }
                int n = writeFully(t, c.data, 0, c.data.length);
                if (n == c.data.length) {
                    if (c.ptsUs > 0) addMapping(writtenFrames, c.ptsUs, c.frames);
                    writtenFrames += c.frames;
                    writtenFramesForCushion = writtenFrames;
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable th) {
            if (running && listener != null) listener.onAudioError(String.valueOf(th.getMessage()));
        }
    }

    private AudioTrack buildTrack() {
        try {
            int minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) minBuf = SAMPLE_RATE * FRAME_BYTES / 20;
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
                if (t.getPlayState() == AudioTrack.PLAYSTATE_PLAYING && t.getTimestamp(ts)) {
                    framePos = ts.framePosition;
                    tvNs = ts.nanoTime;
                    ok = true;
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
                            anchorOffsetNs = measuredOffset;
                        } else if (diff != 0) {
                            long corr = (long) (diff * 0.06);
                            long limit = 1_500_000L;
                            if (corr > limit) corr = limit;
                            else if (corr < -limit) corr = -limit;
                            anchorOffsetNs += corr;
                        }
                    }
                }
                // Track fill drives the clock-compensation resampler.
                long head;
                try {
                    head = t.getPlaybackHeadPosition() & 0xFFFFFFFFL;
                } catch (Throwable ignored) {
                    head = framePos;
                }
                long inTrack = writtenFramesForCushion - head;
                if (inTrack < 0) inTrack = 0;
                double target = targetTrackFrames;
                if (target > 0) {
                    double measured = Math.min(inTrack, target * 2.5);
                    trackFillSmoothed += (measured - trackFillSmoothed) * 0.2;
                }
            }
        }
    }
}
