package com.leanhome.mirror;

import android.accessibilityservice.AccessibilityService;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Point;
import android.media.AudioManager;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Display;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.widget.Toast;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.Collections;
import java.util.List;

/** Foreground service that owns the MediaProjection capture, encoder and network connections. */
public final class MirrorService extends Service {
    public static final String ACTION_START = "com.leanhome.mirror.action.START";
    public static final String ACTION_STOP = "com.leanhome.mirror.action.STOP";
    public static final String EXTRA_RESULT_CODE = "resultCode";
    public static final String EXTRA_RESULT_DATA = "resultData";
    public static final String EXTRA_HOST = "host";
    public static final String EXTRA_BITRATE_MBPS = "bitrate_mbps";
    public static final String EXTRA_HIGH_LATENCY = "high_latency";
    public static final String EXTRA_AUDIO = "audio";
    public static final String EXTRA_SCALE_MODE = "scale_mode";

    private static final String CHANNEL_ID = "leanmirror_session";
    private static final int NOTIF_ID = 2001;

    public static volatile boolean running = false;
    public static volatile String statusText = "";
    public static volatile String targetHost = "";
    public static volatile boolean lastError = false;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private MediaProjection projection;
    private MediaProjection.Callback projectionCallback;
    private Socket videoSocket;
    private Socket audioSocket;
    private OutputStream videoOut;
    private OutputStream audioOut;
    private VideoEncoder videoEncoder;
    private AudioCapture audioCapture;
    private Thread startThread;
    private volatile boolean stopRequested = false;
    private volatile boolean errorReported = false;
    private PowerManager.WakeLock screenWakeLock;
    private WifiManager.WifiLock wifiLock;
    // Invisible remote cursor, normalized [0..1] on the phone display. The TV draws the
    // cursor locally; nothing is drawn over the phone screen. Taps are injected here.
    private volatile float cursorU = 0.5f, cursorV = 0.5f;
    private Thread controlThread;
    private volatile boolean controlRunning = false;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        // If a previous cast was killed by the system/install while the phone mute guard was
        // active, clear the mute flag before starting a fresh session (volume steps untouched).
        AudioCapture.restoreStaleMute(this);
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, getString(R.string.notif_channel_name),
                    NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            ch.setSound(null, null);
            if (nm != null) nm.createNotificationChannel(ch);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (running) {
            return START_NOT_STICKY;
        }
        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        Intent resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA);
        String host = intent.getStringExtra(EXTRA_HOST);
        int bitrateMbps = Math.max(1, intent.getIntExtra(EXTRA_BITRATE_MBPS, 24));
        boolean highLatency = intent.getBooleanExtra(EXTRA_HIGH_LATENCY, false);
        boolean audioEnabled = intent.getBooleanExtra(EXTRA_AUDIO, true);
        int scaleMode = intent.getIntExtra(EXTRA_SCALE_MODE, 0);
        if (scaleMode < 0 || scaleMode > 2) scaleMode = 0;
        if (resultData == null || host == null || host.trim().isEmpty()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        host = host.trim();
        targetHost = host;
        stopRequested = false;
        errorReported = false;
        lastError = false;
        running = true;
        CastTileService.requestUpdate(this);
        statusText = getString(R.string.status_starting);
        try {
            Notification n = buildNotification(getString(R.string.notif_starting, host), false);
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable t) {
            running = false;
            stopSelf();
            return START_NOT_STICKY;
        }
        final int rc = resultCode;
        final Intent data = resultData;
        final String target = host;
        final int bm = bitrateMbps;
        final boolean hl = highLatency;
        final boolean audioOn = audioEnabled;
        final int sm = scaleMode;
        startThread = new Thread(new Runnable() {
            @Override
            public void run() {
                startMirroring(rc, data, target, bm, hl, audioOn, sm);
            }
        }, "LeanMirrorStart");
        startThread.start();
        return START_NOT_STICKY;
    }

    private void startMirroring(int resultCode, Intent data, String host, int bitrateMbps,
                                boolean highLatency, boolean audioEnabled, int scaleMode) {
        InetAddress localAddr = null;
        InetAddress targetAddr = null;
        int audioSessionId = 0;
        boolean audioUsable = audioEnabled && AudioCapture.isSupported();
        try {
            if (stopRequested) return;
            keepScreenAwake();
            acquireWifiLock();
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            MediaProjection mp = mpm.getMediaProjection(resultCode, data);
            if (mp == null) throw new IllegalStateException("MediaProjection not granted");
            projection = mp;
            projectionCallback = new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (running) {
                                statusText = getString(R.string.status_screen_capture_stopped);
                                stopSelf();
                            }
                        }
                    });
                }

                @Override
                public void onCapturedContentResize(int width, int height) {
                    // API 34+: accurate captured-content size; fires on rotation / content change.
                    VideoEncoder ve = videoEncoder;
                    if (ve != null) ve.onCapturedContentResize(width, height);
                }
            };
            mp.registerCallback(projectionCallback, mainHandler);

            targetAddr = InetAddress.getByName(host);
            // Bind the stream sockets to the local interface that owns the TV's subnet (home Wi-Fi
            // wlan0, or the phone hotspot ap0 in 5G router mode), so traffic does not try to leave
            // through the default 5G/cellular network.
            localAddr = localAddressFor(targetAddr);
            videoSocket = new Socket();
            if (localAddr != null) videoSocket.bind(new InetSocketAddress(localAddr, 0));
            videoSocket.connect(new InetSocketAddress(targetAddr, MirrorProto.VIDEO_PORT), 6000);
            videoSocket.setTcpNoDelay(true);
            // Game (low-latency): large kernel send buffer so key-frame bursts are queued without
            // blocking the writer thread on the socket; movie keeps an even larger window.
            videoSocket.setSendBufferSize(highLatency ? 512 * 1024 : 256 * 1024);
            if (audioUsable) {
                audioSocket = new Socket();
                if (localAddr != null) audioSocket.bind(new InetSocketAddress(localAddr, 0));
                audioSocket.connect(new InetSocketAddress(targetAddr, MirrorProto.AUDIO_PORT), 6000);
                audioSocket.setTcpNoDelay(true);
                // Fallback framing only; the primary audio path is UDP.
                audioSocket.setSendBufferSize(64 * 1024);
            }
            videoOut = new BufferedOutputStream(videoSocket.getOutputStream(), 128 * 1024);
            if (audioSocket != null) {
                audioOut = new BufferedOutputStream(audioSocket.getOutputStream(), 32 * 1024);
            }

            // Stream headers. Video dimensions in the header are just informational; every
            // CODEC_CONFIG frame carries the real dimensions (they change on rotation).
            java.nio.ByteBuffer vh = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.BIG_ENDIAN);
            // Reserved short: tell the TV which scaling mode the phone selected in Transmitir.
            int scaleFlags = MirrorProto.VIDEO_FLAG_SET_SCALE | (scaleMode & 3);
            vh.put(MirrorProto.VIDEO_MAGIC).put((byte) 1).put((byte) MirrorProto.CODEC_H264)
                    .putShort((short) scaleFlags).putInt(1920).putInt(1080);
            videoOut.write(vh.array());
            videoOut.flush();
            if (audioOut != null) {
                audioSessionId = (int) (System.nanoTime() ^ (long) (Math.random() * 0xFFFFFFFFL));
                if (audioSessionId == 0) audioSessionId = 1;
                java.nio.ByteBuffer ah = java.nio.ByteBuffer.allocate(MirrorProto.AUDIO_HEADER_SIZE)
                        .order(java.nio.ByteOrder.BIG_ENDIAN);
                // Byte 5 of the audio header carries the mode: bit 0 = low latency (games).
                ah.put(MirrorProto.AUDIO_MAGIC).put((byte) MirrorProto.AUDIO_VERSION)
                        .put((byte) (highLatency ? 0 : MirrorProto.AUDIO_FLAG_LOW_LATENCY)).putShort((short) 0)
                        .putInt(MirrorProto.SAMPLE_RATE).putShort((short) MirrorProto.CHANNELS)
                        .putShort((short) 16).putInt(MirrorProto.AUDIO_BITRATE).putInt(audioSessionId);
                audioOut.write(ah.array());
                audioOut.flush();
                // The receiver binds its UDP audio socket before answering 'K'. Only then does the
                // capture pipeline start, so no initial Opus frames are lost.
                audioSocket.setSoTimeout(4000);
                int ack = audioSocket.getInputStream().read();
                audioSocket.setSoTimeout(0);
                if (ack != 'K') throw new IllegalStateException("audio handshake rejected");
            }
        } catch (Throwable t) {
            reportError(getString(R.string.err_connect, host, String.valueOf(t.getMessage())));
            return;
        }
        try {
            // Header already sent once. Start media pipelines.
            if (stopRequested) {
                // Service was stopped while connecting: release the fresh sockets too.
                closeQuietly(videoOut);
                closeQuietly(audioOut);
                closeQuietly(videoSocket);
                closeQuietly(audioSocket);
                videoOut = null;
                audioOut = null;
                videoSocket = null;
                audioSocket = null;
                return;
            }
            startControlChannel();
            updateNotification(getString(R.string.notif_streaming_60, host));
            statusText = getString(R.string.status_streaming_to, host);
            // Mute the sending device's media stream for the whole cast (also when the session
            // is video-only, e.g. Android 9 TV boxes): sound must come from the receiver, never
            // stay on the device being mirrored. Volume steps are untouched; the previous mute
            // state is restored in onDestroy (and by AudioCapture.stop when audio is active).
            AudioCapture.muteForCast(this);
            videoEncoder = new VideoEncoder(this, projection, videoOut, bitrateMbps, highLatency,
                    new VideoEncoder.Listener() {
                @Override
                public void onVideoStatus(final String message) {
                    statusText = getString(R.string.status_streaming_fmt, message, targetHost);
                    updateNotification(getString(R.string.notif_streaming_status, targetHost, message));
                }

                @Override
                public void onVideoError(final String message) {
                    reportError(getString(R.string.err_video_stopped, String.valueOf(message)));
                }
            });
            videoEncoder.start();
            if (audioOut != null) {
                audioCapture = new AudioCapture(this, projection, audioOut, localAddr, targetAddr,
                        audioSessionId, new AudioCapture.Listener() {
                    @Override
                    public void onAudioStatus(String message) {
                    }

                    @Override
                    public void onAudioError(final String message) {
                        // Audio is optional: never abort a video session because the sender
                        // cannot capture/encode audio (e.g. Android 9 TV boxes). Drop only the
                        // audio socket so the receiver ends its audio player cleanly.
                        statusText = getString(R.string.toast_audio_denied);
                        updateNotification(statusText);
                        closeQuietly(audioOut);
                        closeQuietly(audioSocket);
                        audioOut = null;
                        audioSocket = null;
                    }
                });
                audioCapture.start();
            }
        } catch (Throwable t) {
            reportError(getString(R.string.err_start_failed, String.valueOf(t.getMessage())));
        }
    }

    /** Starts the TV-remote -> phone control reader (taps, drags, keyboard text + cursor state). */
    private void startControlChannel() {
        cursorU = 0.5f;
        cursorV = 0.5f;
        controlRunning = true;
        controlThread = new Thread(new Runnable() {
            @Override
            public void run() {
                controlLoop();
            }
        }, "LeanMirrorControl");
        controlThread.start();
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private final Point displayPoint = new Point();
    private final float[] cursorPx = new float[2];

    /** Converts normalized (u, v) to current-rotation display pixels; false if size unknown. */
    private boolean toPx(float u, float v, float[] out) {
        int w = 0, h = 0;
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (wm != null) {
                Display d = wm.getDefaultDisplay();
                d.getRealSize(displayPoint);
                w = displayPoint.x;
                h = displayPoint.y;
            }
        } catch (Throwable ignored) {
        }
        if (w <= 0 || h <= 0) return false;
        out[0] = Math.max(1f, Math.min(w - 1f, clamp01(u) * w));
        out[1] = Math.max(1f, Math.min(h - 1f, clamp01(v) * h));
        return true;
    }

    /** Taps the phone at normalized (u, v) of the current display (orientation-aware). */
    private void tapAt(float u, float v) {
        cursorU = clamp01(u);
        cursorV = clamp01(v);
        if (!toPx(cursorU, cursorV, cursorPx)) {
            return;
        }
        ControlAccessibilityService.tap(cursorPx[0], cursorPx[1]);
    }

    /** Smart OK/Enter: IME Enter over the focused text field, plain tap otherwise. */
    private void confirmAt(float u, float v) {
        cursorU = clamp01(u);
        cursorV = clamp01(v);
        if (!toPx(cursorU, cursorV, cursorPx)) {
            return;
        }
        ControlAccessibilityService.confirm(cursorPx[0], cursorPx[1]);
    }

    /** phase: 0 = drag start, 1 = drag move, 2 = drag end. */
    private void dragEvent(int phase, float u, float v) {
        cursorU = clamp01(u);
        cursorV = clamp01(v);
        if (!toPx(cursorU, cursorV, cursorPx)) return;
        if (phase == 0) ControlAccessibilityService.dragStart(cursorPx[0], cursorPx[1]);
        else if (phase == 1) ControlAccessibilityService.dragMove(cursorPx[0], cursorPx[1]);
        else ControlAccessibilityService.dragEnd(cursorPx[0], cursorPx[1]);
    }

    private void controlLoop() {
        Socket s = videoSocket;
        if (s == null) return;
        try {
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 4096));
            while (controlRunning) {
                int cmd = in.read();
                if (cmd < 0) break;
                switch (cmd) {
                    case 1: {
                        // D-pad step: 1/16 of the screen width, 1/12 of the height.
                        int dx = in.readByte();
                        int dy = in.readByte();
                        cursorU = clamp01(cursorU + dx / 16f);
                        cursorV = clamp01(cursorV + dy / 12f);
                        break;
                    }
                    case 2: {
                        // Tap at absolute normalized position (0..65535 on both axes).
                        int u = in.readUnsignedShort();
                        int v = in.readUnsignedShort();
                        tapAt(u / 65535f, v / 65535f);
                        break;
                    }
                    case 9: {
                        // Air-mouse pointer delta in 1/10000 of the screen (fixed point).
                        short dx = in.readShort();
                        short dy = in.readShort();
                        cursorU = clamp01(cursorU + dx / 10000f);
                        cursorV = clamp01(cursorV + dy / 10000f);
                        break;
                    }
                    case 10: {
                        int u = in.readUnsignedShort();
                        int v = in.readUnsignedShort();
                        dragEvent(0, u / 65535f, v / 65535f);
                        break;
                    }
                    case 11: {
                        int u = in.readUnsignedShort();
                        int v = in.readUnsignedShort();
                        dragEvent(1, u / 65535f, v / 65535f);
                        break;
                    }
                    case 12: {
                        int u = in.readUnsignedShort();
                        int v = in.readUnsignedShort();
                        dragEvent(2, u / 65535f, v / 65535f);
                        break;
                    }
                    case 13: {
                        int u = in.readUnsignedShort();
                        int v = in.readUnsignedShort();
                        confirmAt(u / 65535f, v / 65535f);
                        break;
                    }
                    case 3:
                        ControlAccessibilityService.globalAction(AccessibilityService.GLOBAL_ACTION_BACK);
                        break;
                    case 4:
                        ControlAccessibilityService.globalAction(AccessibilityService.GLOBAL_ACTION_HOME);
                        break;
                    case 5:
                        ControlAccessibilityService.globalAction(AccessibilityService.GLOBAL_ACTION_RECENTS);
                        break;
                    case 6: {
                        int keyCode = in.readInt();
                        dispatchMediaKey(keyCode);
                        break;
                    }
                    case 7: {
                        int dir = in.readByte();
                        adjustPhoneVolume(dir);
                        break;
                    }
                    case 8: {
                        int len = in.readInt();
                        if (len > 0 && len <= 4096) {
                            byte[] b = new byte[len];
                            in.readFully(b);
                            ControlAccessibilityService.typeText(new String(b, "UTF-8"));
                        } else if (len > 4096) {
                            in.skipBytes(len);
                        }
                        break;
                    }
                    default:
                        break;
                }
            }
        } catch (EOFException eof) {
            // socket closed
        } catch (Throwable t) {
        } finally {
            // Never leave a drag touch stuck down if the stream ends mid-drag.
            ControlAccessibilityService.cancelDrag();
        }
    }


    /** Local IPv4 address on the interface whose subnet contains target (hotspot/LAN aware). */
    private static InetAddress localAddressFor(InetAddress target) {
        try {
            if (!(target instanceof Inet4Address)) return null;
            int ta = toInt(target.getAddress());
            List<NetworkInterface> ifs = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface nif : ifs) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                    if (!(ia.getAddress() instanceof Inet4Address)) continue;
                    Inet4Address local = (Inet4Address) ia.getAddress();
                    if (local.isLoopbackAddress() || local.isLinkLocalAddress()) continue;
                    int prefix = ia.getNetworkPrefixLength();
                    if (prefix <= 0 || prefix > 32) continue;
                    int mask = prefix == 32 ? -1 : (0xFFFFFFFF << (32 - prefix));
                    if ((toInt(local.getAddress()) & mask) == (ta & mask)) return local;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static int toInt(byte[] b) {
        return ((b[0] & 0xFF) << 24) | ((b[1] & 0xFF) << 16) | ((b[2] & 0xFF) << 8) | (b[3] & 0xFF);
    }

    private void dispatchMediaKey(int keyCode) {
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am == null) return;
            long now = SystemClock.uptimeMillis();
            am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
            am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
        } catch (Throwable t) {
        }
    }

    private void adjustPhoneVolume(int dir) {
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am == null) return;
            int adj = dir > 0 ? AudioManager.ADJUST_RAISE
                    : dir < 0 ? AudioManager.ADJUST_LOWER : AudioManager.ADJUST_TOGGLE_MUTE;
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, adj, 0);
        } catch (Throwable t) {
        }
    }

    /**
     * Keeps Wi-Fi in its low-latency / high-performance power mode while casting so the radio
     * never naps between frames (Wi-Fi power-save adds 20-100 ms bursts of latency/jitter).
     */
    private void acquireWifiLock() {
        try {
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                if (wm != null) {
                    int mode = Build.VERSION.SDK_INT >= 29
                            ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                            : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                    wifiLock = wm.createWifiLock(mode, "LeanMirror:cast");
                    wifiLock.setReferenceCounted(false);
                }
            }
            if (wifiLock != null && !wifiLock.isHeld()) {
                wifiLock.acquire();
            }
        } catch (Throwable t) {
        }
    }

    private void releaseWifiLock() {
        WifiManager.WifiLock wl = wifiLock;
        if (wl != null) {
            try {
                if (wl.isHeld()) wl.release();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Keeps the phone screen awake while mirroring (normal WAKE_LOCK permission only). */
    private void keepScreenAwake() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && screenWakeLock == null) {
                screenWakeLock = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                        | PowerManager.ACQUIRE_CAUSES_WAKEUP, "LeanMirror:cast");
                screenWakeLock.setReferenceCounted(false);
                screenWakeLock.acquire();
            }
        } catch (Throwable t) {
        }
    }

    private void releaseScreenAwake() {
        PowerManager.WakeLock wl = screenWakeLock;
        screenWakeLock = null;
        if (wl != null) {
            try {
                if (wl.isHeld()) wl.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private void reportError(final String message) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (errorReported || stopRequested) return;
                errorReported = true;
                lastError = true;
                statusText = message;
                try {
                    Toast.makeText(getApplicationContext(), message, Toast.LENGTH_LONG).show();
                } catch (Throwable ignored) {
                }
                updateNotification(message);
                mainHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        stopSelf();
                    }
                }, 600L);
            }
        });
    }

    private Notification buildNotification(String text, boolean withStop) {
        Intent stop = new Intent(this, MirrorService.class).setAction(ACTION_STOP);
        PendingIntent pi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_mirror)
                .setContentTitle(getString(R.string.notif_title))
                .setContentText(text)
                .setOngoing(true)
                .setShowWhen(false)
                .addAction(new Notification.Action.Builder(R.drawable.ic_stat_mirror, getString(R.string.notif_stop), pi).build());
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        b.setContentIntent(PendingIntent.getActivity(this, 2, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        return b.build();
    }

    private void updateNotification(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(text, true));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onDestroy() {
        stopRequested = true;
        running = false;
        CastTileService.requestUpdate(this);
        controlRunning = false;
        if (!errorReported) {
            statusText = getString(R.string.status_idle);
        }
        VideoEncoder ve = videoEncoder;
        videoEncoder = null;
        if (ve != null) {
            try {
                ve.stop();
            } catch (Throwable ignored) {
            }
        }
        AudioCapture ac = audioCapture;
        audioCapture = null;
        if (ac != null) {
            try {
                ac.stop();
            } catch (Throwable ignored) {
            }
        }
        // Restores the media mute for video-only casts too (AudioCapture.stop already restored
        // it when audio was active; this is idempotent).
        AudioCapture.restoreCastMute(this);
        closeQuietly(videoOut);
        closeQuietly(audioOut);
        closeQuietly(videoSocket);
        closeQuietly(audioSocket);
        videoOut = null;
        audioOut = null;
        videoSocket = null;
        audioSocket = null;
        Thread ct = controlThread;
        controlThread = null;
        if (ct != null && ct != Thread.currentThread()) {
            try {
                ct.join(400);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        MediaProjection mp = projection;
        projection = null;
        if (mp != null) {
            try {
                if (projectionCallback != null) mp.unregisterCallback(projectionCallback);
            } catch (Throwable ignored) {
            }
            try {
                mp.stop();
            } catch (Throwable ignored) {
            }
        }
        projectionCallback = null;
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        releaseWifiLock();
        releaseScreenAwake();
        super.onDestroy();
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
