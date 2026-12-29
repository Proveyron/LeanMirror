package com.leanhome.mirror;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.projection.MediaProjection;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Captures the phone's internal media audio and streams raw 48 kHz stereo PCM16 to the TV.
 *
 * Preferred path: the LeanMirror audio helper running on the phone as the ADB shell user
 * (daemon on 127.0.0.1:47990). It registers a loopback-only AudioPolicy, so the
 * matched media audio is routed to the capture and NOT to the phone speaker: sound only comes out
 * of the TV. The loopback mix taps the players' PCM before the stream volume is applied, so the
 * captured level is always full regardless of the phone's media volume: the app NEVER modifies
 * the phone volume (it stays exactly as the user left it, and changing it while casting has no
 * effect on the TV audio).
 *
 * Fallback path (helper not running): MediaProjection AudioPlaybackCapture, which keeps the audio
 * playing on the phone speaker too.
 */
public final class AudioCapture {
    private static final int SAMPLE_RATE = MirrorProto.SAMPLE_RATE;
    private static final int CHUNK_FRAMES = SAMPLE_RATE / 200; // 5 ms = 240 frames (lower capture latency)
    public static final int HELPER_PORT = 47990;

    public interface Listener {
        void onAudioStatus(String message);
        void onAudioError(String message);
    }

    private final Context ctx;
    private final MediaProjection projection;
    private final OutputStream out;
    private final Listener listener;
    private final Object sendLock = new Object();

    private volatile boolean running = false;
    private volatile boolean failed = false;
    private AudioRecord record;
    private volatile Socket helperSocket;
    private Thread thread;

    private long framesCaptured = 0;
    private volatile String mode = "";

    public AudioCapture(Context ctx, MediaProjection projection, OutputStream out, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.projection = projection;
        this.out = out;
        this.listener = listener;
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
        Socket hs = helperSocket;
        if (hs != null) {
            try {
                hs.close(); // unblocks the helper read immediately and ends the loopback session
            } catch (Throwable ignored) {
            }
        }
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
    }

    // ---------------------------------------------------------------------------------------------
    // Helper (loopback, phone muted) first; fall back to MediaProjection capture when absent.
    // ---------------------------------------------------------------------------------------------
    private void captureLoop() {
        try {
            Socket helper = connectHelper();
            if (helper != null) {
                boolean fallback = runHelperMode(helper);
                if (!fallback) {
                    running = false;
                    return;
                }
                if (!running || failed) return;
            }
            runProjectionMode();
        } catch (Throwable t) {
            if (running && !failed) {
                failed = true;
                if (listener != null) listener.onAudioError(String.valueOf(t.getMessage()));
            }
        } finally {
            running = false;
        }
    }

    private Socket connectHelper() {
        Socket s = null;
        try {
            s = new Socket();
            s.connect(new InetSocketAddress("127.0.0.1", HELPER_PORT), 300);
            s.setTcpNoDelay(true);
            s.setReceiveBufferSize(32 * 1024);
            s.getOutputStream().write(1); // hello: start loopback capture session
            s.getOutputStream().flush();
            helperSocket = s;
            return s;
        } catch (Throwable t) {
            if (s != null) {
                try {
                    s.close();
                } catch (Throwable ignored) {
                }
            }
            return null;
        }
    }

    /** Returns true if the helper session ended and we should fall back to projection capture. */
    private boolean runHelperMode(Socket helper) {
        mode = "helper";
        boolean fallback = false;
        try {
            helper.setSoTimeout(1500);
            DataInputStream in = new DataInputStream(new BufferedInputStream(helper.getInputStream(), 64 * 1024));
            int ack = in.read();
            if (ack != 6) throw new IOException("helper handshake failed ack=" + ack);
            helper.setSoTimeout(0);
            // The helper has registered the loopback policy: the phone speaker is silent now.
            // The phone's media volume is left untouched (loopback capture is pre-volume).
            if (listener != null) listener.onAudioStatus("audio helper (phone muted)");
            byte[] hdr = new byte[12];
            byte[] pcm = new byte[CHUNK_FRAMES * 4];
            while (running) {
                in.readFully(hdr);
                long ptsUs = ((long) (hdr[0] & 0xFF) << 56) | ((long) (hdr[1] & 0xFF) << 48)
                        | ((long) (hdr[2] & 0xFF) << 40) | ((long) (hdr[3] & 0xFF) << 32)
                        | ((long) (hdr[4] & 0xFF) << 24) | ((long) (hdr[5] & 0xFF) << 16)
                        | ((long) (hdr[6] & 0xFF) << 8) | (long) (hdr[7] & 0xFF);
                int frames = ((hdr[8] & 0xFF) << 24) | ((hdr[9] & 0xFF) << 16) | ((hdr[10] & 0xFF) << 8) | (hdr[11] & 0xFF);
                if (frames <= 0 || frames > SAMPLE_RATE * 2) {
                    throw new IOException("bad helper chunk frames=" + frames);
                }
                int bytes = frames * 4;
                if (pcm.length != bytes) pcm = new byte[bytes];
                in.readFully(pcm);
                framesCaptured += frames;
                synchronized (sendLock) {
                    try {
                        out.write(hdr);
                        out.write(pcm);
                        out.flush();
                    } catch (IOException e) {
                        if (!failed) {
                            failed = true;
                            if (listener != null) listener.onAudioError(ctx.getString(R.string.err_connection_lost));
                        }
                        break;
                    }
                }
            }
        } catch (IOException e) {
            if (running && !failed) {
                fallback = true;
            }
        } catch (Throwable t) {
            if (running && !failed) {
                fallback = true;
            }
        } finally {
            if (helperSocket == helper) helperSocket = null;
            try {
                helper.close();
            } catch (Throwable ignored) {
            }
        }
        return fallback;
    }

    // ---------------------------------------------------------------------------------------------
    // Fallback: AudioPlaybackCapture (plays on the phone too)
    // ---------------------------------------------------------------------------------------------
    @SuppressLint("MissingPermission")
    private void runProjectionMode() {
        AudioRecord rec = null;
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
                throw new IllegalStateException("AudioRecord not recording, state=" + rec.getRecordingState());
            }
            if (listener != null) listener.onAudioStatus("audio " + mode);

            byte[] inBuf = new byte[CHUNK_FRAMES * (stereo ? 4 : 2)];
            byte[] pcm = new byte[CHUNK_FRAMES * 4];
            byte[] hdr = new byte[12];
            AudioTimestamp ts = new AudioTimestamp();
            long tsFrame = -1;
            long tsNs = 0;
            boolean hasTs = false;
            long lastTsCall = 0;
            int chunks = 0;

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
                framesCaptured += CHUNK_FRAMES;

                // Refresh the capture timestamp mapping every ~80 ms (or until we get one).
                long now = System.nanoTime();
                if (!hasTs || chunks % 8 == 0 || now - lastTsCall > 180_000_000L) {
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
                    // Conservative fallback: chunk was captured shortly before read() returned.
                    ptsNs = System.nanoTime() - 25_000_000L;
                }
                long ptsUs = ptsNs / 1000L;

                if (stereo) {
                    System.arraycopy(inBuf, 0, pcm, 0, pcm.length);
                } else {
                    // Duplicate mono samples to both channels.
                    for (int i = 0, o = 0; i < CHUNK_FRAMES * 2 && o + 3 < pcm.length; i += 2, o += 4) {
                        pcm[o] = inBuf[i];
                        pcm[o + 1] = inBuf[i + 1];
                        pcm[o + 2] = inBuf[i];
                        pcm[o + 3] = inBuf[i + 1];
                    }
                }
                ByteBuffer hb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN);
                hb.putLong(ptsUs);
                hb.putInt(CHUNK_FRAMES);
                synchronized (sendLock) {
                    try {
                        out.write(hdr);
                        out.write(pcm);
                        out.flush();
                    } catch (IOException e) {
                        if (!failed) {
                            failed = true;
                            if (listener != null) listener.onAudioError(ctx.getString(R.string.err_connection_lost));
                        }
                        break;
                    }
                }
                chunks++;
            }
        } catch (Throwable t) {
            if (running && !failed) {
                failed = true;
                if (listener != null) listener.onAudioError(String.valueOf(t.getMessage()));
            }
        } finally {
            running = false;
            if (rec != null) {
                try {
                    rec.stop();
                } catch (Throwable ignored) {
                }
            }
        }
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
            if (minBuf <= 0) minBuf = 960 * 4;
            // Use the smallest buffer the device supports (instead of 40 ms) to cut capture latency.
            int bufBytes = Math.max(minBuf, CHUNK_FRAMES * 4 * 2);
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
