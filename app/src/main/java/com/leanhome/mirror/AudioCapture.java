package com.leanhome.mirror;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.os.Build;

import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;

/**
 * Captures the device's media audio with MediaProjection AudioPlaybackCapture (standard Android
 * consent, no helper/ADB), encodes it to Opus at 192 kbps (48 kHz stereo) and streams it to the
 * receiver. Audio packets travel over UDP with a 3+2 erasure code (FEC); if the receiver's UDP
 * acknowledgement does not arrive quickly the stream automatically falls back to the same packets
 * over the audio TCP socket.
 *
 * AudioPlaybackCapture captures before stream volume is applied, so the app mutes the phone's
 * media stream (ADJUST_MUTE: a separate mute flag, never a volume write) for the whole session
 * and restores the previous mute state on stop. The user's volume steps are never changed, and
 * changing phone volume while casting does not affect TV loudness.
 */
public final class AudioCapture {
    private static final int SAMPLE_RATE = MirrorProto.SAMPLE_RATE;
    private static final int FRAME_FRAMES = MirrorProto.AUDIO_PACKET_FRAMES; // 20 ms = 960 frames
    private static final int FRAME_BYTES = FRAME_FRAMES * 4;
    private static final int BITRATE = MirrorProto.AUDIO_BITRATE;
    private static final long UDP_ACK_TIMEOUT_NS = 700_000_000L;

    public interface Listener {
        void onAudioStatus(String message);
        void onAudioError(String message);
    }

    private final Context ctx;
    private final MediaProjection projection;
    private final OutputStream out;
    private final InetAddress localAddr;
    private final InetAddress targetAddr;
    private final int sessionId;
    private final Listener listener;
    private final Object sendLock = new Object();

    private static final String PREFS = "leanmirror";
    private static final String KEY_PHONE_MUTE = "audio_phone_muted_by_app";

    private volatile boolean running = false;
    private volatile boolean failed = false;
    private AudioRecord record;
    private Thread thread;

    private static AudioManager sAudioManager;
    private static boolean sPhoneMuteActive = false;
    private static boolean sWeMutedStream = false;
    private static boolean sVolumeReceiverRegistered = false;
    private static BroadcastReceiver sVolumeReceiver;

    private long framesCaptured = 0;
    private volatile String mode = "";

    // Network state (owned by the capture thread except udpAcked, written by the ack reader).
    private DatagramSocket udpSocket;
    private Thread udpAckThread;
    private volatile boolean udpAcked = false;
    private volatile boolean useTcpFallback = false;
    private long firstUdpSendNs = 0L;
    private int seqCounter = 0;

    // FEC block assembly (3 data packets, then 2 parity packets).
    private final byte[][] blockData = new byte[AudioFec.DATA_SHARDS][];
    private final int[] blockLen = new int[AudioFec.DATA_SHARDS];
    private final long[] blockPts = new long[AudioFec.DATA_SHARDS];
    private int blockCount = 0;

    public AudioCapture(Context ctx, MediaProjection projection, OutputStream out,
                        InetAddress localAddr, InetAddress targetAddr, int sessionId,
                        Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.projection = projection;
        this.out = out;
        this.localAddr = localAddr;
        this.targetAddr = targetAddr;
        this.sessionId = sessionId;
        this.listener = listener;
    }

    /**
     * Audio v2 needs Android 10+ (AudioPlaybackCapture, API 29) and an Opus encoder. Devices
     * without both (e.g. Android 9 TV boxes) cast video only instead of failing the session.
     */
    static boolean isSupported() {
        if (Build.VERSION.SDK_INT < 29) return false;
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo ci : list.getCodecInfos()) {
                if (!ci.isEncoder()) continue;
                for (String type : ci.getSupportedTypes()) {
                    if ("audio/opus".equalsIgnoreCase(type)) return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public void start() {
        if (running) return;
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                captureLoop();
            }
        }, "LeanMirrorAudioCap");
        thread.start();
    }

    public void stop() {
        running = false;
        AudioRecord r = record;
        if (r != null) {
            try {
                r.stop();
            } catch (Throwable ignored) {
            }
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
        if (r != null) {
            try {
                r.release();
            } catch (Throwable ignored) {
            }
        }
        record = null;
        restoreCastMute(ctx);
    }

    /**
     * Clears a media mute left behind if the app process was killed mid-cast. Safe to call at
     * service/app startup: it only acts when the persisted "muted by app" marker is set.
     */
    static void restoreStaleMute(Context context) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (!prefs.getBoolean(KEY_PHONE_MUTE, false)) return;
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am != null && !am.isVolumeFixed() && am.isStreamMute(AudioManager.STREAM_MUSIC)) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
            }
            prefs.edit().putBoolean(KEY_PHONE_MUTE, false).apply();
        } catch (Throwable ignored) {
        }
    }

    /**
     * Mutes only the STREAM_MUSIC mute flag while casting (audio or video-only). The volume
     * index is never modified (ADJUST_MUTE keeps the user's volume steps intact), and
     * AudioPlaybackCapture taps audio before stream volume/mute, so receiver loudness is
     * unaffected. A receiver re-mutes if the user unmutes/changes the media volume during the
     * cast; the original mute state is restored when the cast ends. Works for video-only cast
     * sessions too (e.g. Android 9 TV boxes that cannot capture audio), so the sending device
     * does not keep playing sound locally while it mirrors.
     */
    static synchronized void muteForCast(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        if (sPhoneMuteActive) return;
        try {
            if (sAudioManager == null) {
                sAudioManager = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            }
            if (sAudioManager == null || sAudioManager.isVolumeFixed()) return;
            sPhoneMuteActive = true;
            try {
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putBoolean(KEY_PHONE_MUTE, true).apply();
            } catch (Throwable ignored) {
            }
            registerVolumeGuard(app);
            if (!sAudioManager.isStreamMute(AudioManager.STREAM_MUSIC)) {
                sAudioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0);
                sWeMutedStream = true;
            }
        } catch (Throwable ignored) {
        }
    }

    private static void registerVolumeGuard(final Context app) {
        if (sVolumeReceiverRegistered) return;
        try {
            sVolumeReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (!sPhoneMuteActive || sAudioManager == null) return;
                    if (intent != null && intent.getAction() != null
                            && "android.media.VOLUME_CHANGED_ACTION".equals(intent.getAction())) {
                        int stream = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1);
                        if (stream != -1 && stream != AudioManager.STREAM_MUSIC) return;
                    }
                    try {
                        if (!sAudioManager.isStreamMute(AudioManager.STREAM_MUSIC)) {
                            sAudioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                                    AudioManager.ADJUST_MUTE, 0);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            };
            IntentFilter filter = new IntentFilter();
            filter.addAction("android.media.VOLUME_CHANGED_ACTION");
            filter.addAction("android.media.STREAM_MUTE_CHANGED_ACTION");
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(sVolumeReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                app.registerReceiver(sVolumeReceiver, filter);
            }
            sVolumeReceiverRegistered = true;
        } catch (Throwable ignored) {
        }
    }

    static synchronized void restoreCastMute(Context context) {
        sPhoneMuteActive = false;
        Context app = context != null ? context.getApplicationContext() : null;
        if (sVolumeReceiverRegistered && app != null) {
            try {
                app.unregisterReceiver(sVolumeReceiver);
            } catch (Throwable ignored) {
            }
        }
        sVolumeReceiverRegistered = false;
        sVolumeReceiver = null;
        try {
            if (sAudioManager != null) {
                if (sWeMutedStream && sAudioManager.isStreamMute(AudioManager.STREAM_MUSIC)) {
                    // ADJUST_UNMUTE restores the audible state without writing the volume index.
                    sAudioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
                }
            }
        } catch (Throwable ignored) {
        }
        sWeMutedStream = false;
        if (app != null) {
            try {
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putBoolean(KEY_PHONE_MUTE, false).apply();
            } catch (Throwable ignored) {
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // MediaProjection AudioPlaybackCapture -> Opus -> UDP/FEC (TCP fallback)
    // ---------------------------------------------------------------------------------------------
    private void captureLoop() {
        muteForCast(ctx);
        try {
            runProjectionMode();
        } catch (Throwable t) {
            if (running && !failed) {
                failed = true;
                if (listener != null) listener.onAudioError(String.valueOf(t.getMessage()));
            }
        } finally {
            running = false;
            closeUdp();
            restoreCastMute(ctx);
        }
    }

    @SuppressLint("MissingPermission")
    private void runProjectionMode() {
        AudioRecord rec = null;
        MediaCodec encoder = null;
        boolean stereo = true;
        try {
            AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build();
            rec = buildRecord(cfg, true);
            if (rec == null) {
                stereo = false;
                rec = buildRecord(cfg, false);
            }
            if (rec == null) {
                throw new IllegalStateException("AudioRecord init failed");
            }
            mode = stereo ? "stereo" : "mono->stereo";
            record = rec;
            rec.startRecording();
            if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IllegalStateException("AudioRecord not recording");
            }

            try {
                openUdp();
            } catch (Throwable t) {
                // UDP unavailable: the TCP fallback still carries the same Opus packets.
                closeUdp();
                useTcpFallback = true;
            }

            MediaFormat fmt = MediaFormat.createAudioFormat("audio/opus", SAMPLE_RATE, 2);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE);
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME_BYTES * 2);
            encoder = MediaCodec.createEncoderByType("audio/opus");
            encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();

            if (listener != null) listener.onAudioStatus("audio opus " + mode);

            byte[] inBuf = new byte[FRAME_FRAMES * (stereo ? 4 : 2)];
            byte[] pcm = new byte[FRAME_BYTES];
            AudioTimestamp ts = new AudioTimestamp();
            long tsFrame = -1;
            long tsNs = 0;
            boolean hasTs = false;
            long lastTsCall = 0;
            int chunks = 0;
            ArrayDeque<Long> pendingPts = new ArrayDeque<>();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

            while (running) {
                int need = inBuf.length;
                int got = 0;
                while (got < need && running) {
                    int n = rec.read(inBuf, got, need - got, AudioRecord.READ_BLOCKING);
                    if (n < 0) throw new IllegalStateException("AudioRecord.read error " + n);
                    got += n;
                }
                if (!running) break;
                long chunkStartFrame = framesCaptured;
                framesCaptured += FRAME_FRAMES;

                // Refresh the capture timestamp mapping every ~80 ms (or until we get one).
                long now = System.nanoTime();
                if (!hasTs || chunks % 4 == 0 || now - lastTsCall > 180_000_000L) {
                    lastTsCall = now;
                    try {
                        int r = rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC);
                        if (r == AudioRecord.SUCCESS && ts.framePosition >= 0 && ts.nanoTime > 0) {
                            tsFrame = ts.framePosition;
                            tsNs = ts.nanoTime;
                            hasTs = true;
                        }
                    } catch (Throwable ignored) {
                    }
                }
                long ptsNs;
                if (hasTs) {
                    ptsNs = tsNs + (chunkStartFrame - tsFrame) * 1_000_000_000L / SAMPLE_RATE;
                } else {
                    ptsNs = System.nanoTime() - 25_000_000L;
                }
                long ptsUs = ptsNs / 1000L;

                if (stereo) {
                    System.arraycopy(inBuf, 0, pcm, 0, pcm.length);
                } else {
                    // Duplicate mono samples to both channels.
                    for (int i = 0, o = 0; i < FRAME_FRAMES * 2 && o + 3 < pcm.length; i += 2, o += 4) {
                        pcm[o] = inBuf[i];
                        pcm[o + 1] = inBuf[i + 1];
                        pcm[o + 2] = inBuf[i];
                        pcm[o + 3] = inBuf[i + 1];
                    }
                }

                int inIdx = encoder.dequeueInputBuffer(20_000L);
                if (inIdx >= 0) {
                    ByteBuffer ib = encoder.getInputBuffer(inIdx);
                    if (ib != null) {
                        ib.clear();
                        ib.put(pcm, 0, FRAME_BYTES);
                        encoder.queueInputBuffer(inIdx, 0, FRAME_BYTES, ptsUs, 0);
                        pendingPts.addLast(ptsUs);
                    }
                }
                drainEncoder(encoder, pendingPts, info);
                chunks++;
                checkUdpFallback();
            }
        } catch (Throwable t) {
            if (running && !failed) {
                failed = true;
                if (listener != null) listener.onAudioError(String.valueOf(t.getMessage()));
            }
        } finally {
            running = false;
            if (encoder != null) {
                try {
                    encoder.stop();
                } catch (Throwable ignored) {
                }
                try {
                    encoder.release();
                } catch (Throwable ignored) {
                }
            }
            if (rec != null) {
                try {
                    rec.stop();
                } catch (Throwable ignored) {
                }
            }
            closeUdp();
        }
    }

    private void drainEncoder(MediaCodec encoder, ArrayDeque<Long> pendingPts, MediaCodec.BufferInfo info) {
        while (true) {
            int outIdx;
            try {
                outIdx = encoder.dequeueOutputBuffer(info, 0);
            } catch (Throwable t) {
                return;
            }
            if (outIdx >= 0) {
                try {
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        continue;
                    }
                    if (info.size > 0) {
                        ByteBuffer ob = encoder.getOutputBuffer(outIdx);
                        if (ob != null) {
                            byte[] payload = new byte[info.size];
                            ob.position(info.offset);
                            ob.limit(info.offset + info.size);
                            ob.get(payload);
                            Long queuedPts = pendingPts.pollFirst();
                            long ptsUs = queuedPts != null ? queuedPts : info.presentationTimeUs;
                            int samples = MirrorProto.opusPacketSamples(payload, 0, payload.length);
                            sendDataPacket(ptsUs, payload, payload.length, samples);
                        }
                    }
                } finally {
                    try {
                        encoder.releaseOutputBuffer(outIdx, false);
                    } catch (Throwable ignored) {
                    }
                }
            } else {
                break;
            }
        }
    }

    private void openUdp() throws IOException {
        DatagramSocket ds = new DatagramSocket(null);
        ds.setReuseAddress(true);
        ds.setReceiveBufferSize(16 * 1024);
        if (localAddr != null) ds.bind(new InetSocketAddress(localAddr, 0));
        else ds.bind(new InetSocketAddress(0));
        ds.connect(targetAddr, MirrorProto.AUDIO_UDP_PORT);
        ds.setSoTimeout(100);
        udpSocket = ds;
        udpAckThread = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] buf = new byte[32];
                DatagramSocket s = udpSocket;
                while (running && !useTcpFallback && s != null) {
                    try {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        s.receive(p);
                        if (p.getLength() >= 8
                                && buf[0] == 'L' && buf[1] == 'M' && buf[2] == 'U' && buf[3] == '2'
                                && readIntBE(buf, 4) == sessionId) {
                            udpAcked = true;
                        }
                    } catch (SocketTimeoutException ignored) {
                    } catch (Throwable t) {
                        break;
                    }
                }
            }
        }, "LeanMirrorAudioAck");
        udpAckThread.start();
    }

    private void closeUdp() {
        DatagramSocket s = udpSocket;
        udpSocket = null;
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private void checkUdpFallback() {
        if (useTcpFallback || udpAcked) return;
        long first = firstUdpSendNs;
        if (first != 0L && System.nanoTime() - first > UDP_ACK_TIMEOUT_NS) {
            useTcpFallback = true;
            closeUdp();
        }
    }

    private void sendDataPacket(long ptsUs, byte[] payload, int len, int samples) {
        int seq = seqCounter++;
        if (useTcpFallback) {
            sendTcpPacket(payload, len, ptsUs, seq, samples, 0);
            resetBlock();
            return;
        }
        boolean sentUdp = sendUdpPacket(payload, len, ptsUs, seq, samples, 0);
        if (!sentUdp) {
            resetBlock();
            return;
        }
        // Collect data packets for FEC; parity follows the third data packet.
        if (blockCount < AudioFec.DATA_SHARDS) {
            blockData[blockCount] = payload;
            blockLen[blockCount] = len;
            blockPts[blockCount] = ptsUs;
            blockCount++;
        }
        if (blockCount == AudioFec.DATA_SHARDS) {
            sendFecBlock(seq - AudioFec.DATA_SHARDS + 1);
            resetBlock();
        }
        checkUdpFallback();
    }

    private void sendFecBlock(int baseSeq) {
        if (useTcpFallback) return;
        int maxLen = 0;
        for (int i = 0; i < AudioFec.DATA_SHARDS; i++) {
            if (blockLen[i] > maxLen) maxLen = blockLen[i];
        }
        byte[] p0 = new byte[maxLen];
        byte[] p1 = new byte[maxLen];
        AudioFec.encode(blockData[0], blockLen[0], blockData[1], blockLen[1],
                blockData[2], blockLen[2], p0, p1, maxLen);
        for (int parity = 0; parity < AudioFec.PARITY_SHARDS; parity++) {
            byte[] payload = new byte[AudioFec.PREFIX_BYTES + maxLen];
            putShortBE(payload, 0, blockLen[0]);
            putShortBE(payload, 2, blockLen[1]);
            putShortBE(payload, 4, blockLen[2]);
            putLongBE(payload, 6, blockPts[0]);
            putLongBE(payload, 14, blockPts[1]);
            putLongBE(payload, 22, blockPts[2]);
            System.arraycopy(parity == 0 ? p0 : p1, 0, payload, AudioFec.PREFIX_BYTES, maxLen);
            int flags = MirrorProto.AUDIO_PACKET_FLAG_FEC
                    | (parity << MirrorProto.AUDIO_PACKET_PARITY_SHIFT);
            sendUdpPacket(payload, payload.length, 0L, baseSeq, 0, flags);
        }
    }

    private void resetBlock() {
        blockCount = 0;
        for (int i = 0; i < AudioFec.DATA_SHARDS; i++) {
            blockData[i] = null;
            blockLen[i] = 0;
            blockPts[i] = 0L;
        }
    }

    private byte[] buildHeader(long ptsUs, int seq, int samples, int flags) {
        byte[] hdr = new byte[MirrorProto.AUDIO_PACKET_HEADER_SIZE];
        putIntBE(hdr, 0, sessionId);
        putIntBE(hdr, 4, seq);
        putLongBE(hdr, 8, ptsUs);
        putShortBE(hdr, 16, samples);
        putShortBE(hdr, 18, flags);
        return hdr;
    }

    /** Sends one datagram over UDP; switches to TCP fallback on socket failure. */
    private boolean sendUdpPacket(byte[] payload, int len, long ptsUs, int seq, int samples, int flags) {
        DatagramSocket s = udpSocket;
        if (s == null) {
            useTcpFallback = true;
            sendTcpPacket(payload, len, ptsUs, seq, samples, flags);
            return false;
        }
        byte[] hdr = buildHeader(ptsUs, seq, samples, flags);
        byte[] dg = new byte[hdr.length + len];
        System.arraycopy(hdr, 0, dg, 0, hdr.length);
        System.arraycopy(payload, 0, dg, hdr.length, len);
        try {
            if (firstUdpSendNs == 0L) firstUdpSendNs = System.nanoTime();
            s.send(new DatagramPacket(dg, dg.length));
            return true;
        } catch (Throwable t) {
            useTcpFallback = true;
            closeUdp();
            if ((flags & MirrorProto.AUDIO_PACKET_FLAG_FEC) == 0) {
                sendTcpPacket(payload, len, ptsUs, seq, samples, flags);
            }
            return false;
        }
    }

    private void sendTcpPacket(byte[] payload, int len, long ptsUs, int seq, int samples, int flags) {
        byte[] hdr = buildHeader(ptsUs, seq, samples, flags);
        synchronized (sendLock) {
            try {
                out.write((len >> 8) & 0xFF);
                out.write(len & 0xFF);
                out.write(hdr);
                out.write(payload, 0, len);
                out.flush();
            } catch (IOException e) {
                if (!failed) {
                    failed = true;
                    if (listener != null) listener.onAudioError(ctx.getString(R.string.err_connection_lost));
                }
                running = false;
            }
        }
    }

    private static void putIntBE(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static void putShortBE(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 8);
        b[off + 1] = (byte) v;
    }

    private static void putLongBE(byte[] b, int off, long v) {
        b[off] = (byte) (v >>> 56);
        b[off + 1] = (byte) (v >>> 48);
        b[off + 2] = (byte) (v >>> 40);
        b[off + 3] = (byte) (v >>> 32);
        b[off + 4] = (byte) (v >>> 24);
        b[off + 5] = (byte) (v >>> 16);
        b[off + 6] = (byte) (v >>> 8);
        b[off + 7] = (byte) v;
    }

    private static int readIntBE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    @SuppressLint("MissingPermission")
    private AudioRecord buildRecord(AudioPlaybackCaptureConfiguration cfg, boolean stereo) {
        try {
            int channelMask = stereo ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
            AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(channelMask)
                    .build();
            int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, channelMask, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) minBuf = 3840;
            // Two Opus frames of capture buffer: enough for a 20 ms read without starving.
            int bufBytes = Math.max(minBuf, FRAME_BYTES * 2);
            AudioRecord rec = new AudioRecord.Builder()
                    .setAudioPlaybackCaptureConfig(cfg)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(bufBytes)
                    .build();
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                try {
                    rec.release();
                } catch (Throwable ignored) {
                }
                return null;
            }
            return rec;
        } catch (Throwable t) {
            return null;
        }
    }
}
