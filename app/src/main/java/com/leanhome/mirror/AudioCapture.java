package com.leanhome.mirror;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.projection.MediaProjection;
import android.os.Build;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Captures the phone's internal media audio with Android's standard MediaProjection
 * AudioPlaybackCapture (the user just accepts the normal screen-capture + audio permission
 * prompts) and streams raw 48 kHz stereo PCM16 to the TV. No ADB helper, shell daemon or
 * developer-options permission is needed.
 *
 * AudioPlaybackCapture captures before stream volume is applied, so the app mutes the phone's
 * media stream (ADJUST_MUTE: a separate mute flag, never a volume write) for the whole session
 * and restores the previous mute state on stop. The user's volume steps are never changed, and
 * changing phone volume while casting does not affect TV loudness.
 */
public final class AudioCapture {
    private static final int SAMPLE_RATE = MirrorProto.SAMPLE_RATE;
    private static final int CHUNK_FRAMES = SAMPLE_RATE / 200; // 5 ms = 240 frames (lower capture latency)

    public interface Listener {
        void onAudioStatus(String message);
        void onAudioError(String message);
    }

    private final Context ctx;
    private final MediaProjection projection;
    private final OutputStream out;
    private final Listener listener;
    private final Object sendLock = new Object();

    private static final String PREFS = "leanmirror";
    private static final String KEY_PHONE_MUTE = "audio_phone_muted_by_app";

    private volatile boolean running = false;
    private volatile boolean failed = false;
    private AudioRecord record;
    private Thread thread;

    private AudioManager audioManager;
    private boolean phoneMuteActive = false;
    private boolean weMutedStream = false;
    private boolean volumeReceiverRegistered = false;
    private BroadcastReceiver volumeReceiver;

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
        restorePhoneMedia();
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
     * Mutes only the STREAM_MUSIC mute flag while casting. The volume index is never modified
     * (ADJUST_MUTE keeps the user's volume steps intact), and AudioPlaybackCapture taps audio
     * before stream volume/mute, so TV loudness is unaffected. A receiver re-mutes if the
     * user unmutes/changes the phone volume during the cast; the original mute state is restored
     * when the cast ends.
     */
    private synchronized void mutePhoneMedia() {
        if (phoneMuteActive) return;
        try {
            if (audioManager == null) {
                audioManager = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            }
            if (audioManager == null || audioManager.isVolumeFixed()) return;
            phoneMuteActive = true;
            try {
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putBoolean(KEY_PHONE_MUTE, true).apply();
            } catch (Throwable ignored) {
            }
            registerVolumeGuard();
            if (!audioManager.isStreamMute(AudioManager.STREAM_MUSIC)) {
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0);
                weMutedStream = true;
            }
        } catch (Throwable ignored) {
        }
    }

    private void registerVolumeGuard() {
        if (volumeReceiverRegistered) return;
        try {
            volumeReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (!phoneMuteActive || audioManager == null) return;
                    if (intent != null && intent.getAction() != null
                            && "android.media.VOLUME_CHANGED_ACTION".equals(intent.getAction())) {
                        int stream = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1);
                        if (stream != -1 && stream != AudioManager.STREAM_MUSIC) return;
                    }
                    try {
                        if (!audioManager.isStreamMute(AudioManager.STREAM_MUSIC)) {
                            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC,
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
                ctx.registerReceiver(volumeReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                ctx.registerReceiver(volumeReceiver, filter);
            }
            volumeReceiverRegistered = true;
        } catch (Throwable ignored) {
        }
    }

    private synchronized void restorePhoneMedia() {
        phoneMuteActive = false;
        if (volumeReceiverRegistered) {
            try {
                ctx.unregisterReceiver(volumeReceiver);
            } catch (Throwable ignored) {
            }
            volumeReceiverRegistered = false;
        }
        volumeReceiver = null;
        try {
            if (audioManager != null) {
                if (weMutedStream && audioManager.isStreamMute(AudioManager.STREAM_MUSIC)) {
                    // ADJUST_UNMUTE restores the audible state without writing the volume index.
                    audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
                }
            }
        } catch (Throwable ignored) {
        }
        weMutedStream = false;
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putBoolean(KEY_PHONE_MUTE, false).apply();
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------------------------------------
    // MediaProjection AudioPlaybackCapture (pre-volume; phone speaker stays muted by mutePhoneMedia)
    // ---------------------------------------------------------------------------------------------
    private void captureLoop() {
        mutePhoneMedia();
        try {
            runProjectionMode();
        } catch (Throwable t) {
            if (running && !failed) {
                failed = true;
                if (listener != null) listener.onAudioError(String.valueOf(t.getMessage()));
            }
        } finally {
            restorePhoneMedia();
            running = false;
        }
    }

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
