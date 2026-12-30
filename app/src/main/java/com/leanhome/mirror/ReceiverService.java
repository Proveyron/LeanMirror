package com.leanhome.mirror;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Point;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.Looper;
import android.os.Handler;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;

import com.leanhome.mirror.tv.MirrorGlRenderer;
import com.leanhome.mirror.tv.MirrorServer;

/**
 * Always-on receiver. Runs in the background as a foreground service on every device (started at
 * boot and whenever the app is opened) so every LeanMirror host is discoverable and ready to
 * receive: discovery responder, HTTP download server, network acceptors and the GL/decoder engine
 * live here.
 *
 * When another device connects, the receiver engine starts immediately (headless) and the
 * mirror Activity is brought to the front automatically to show the stream and take input.
 */
public final class ReceiverService extends Service {
    private static final String CHANNEL_ID = "leanmirror_receiver";
    private static final int NOTIF_ID = 2010;
    private static final String CHANNEL_CAST_ID = "leanmirror_cast";
    private static final int NOTIF_CAST_ID = 2011;

    public static final int SCALE_FILL = 0;
    public static final int SCALE_FIT = 1;
    public static final int SCALE_STRETCH = 2;

    /** UI callbacks (main thread): the Activity listens while it is in the foreground. */
    public interface UiListener {
        void onReceiverState(boolean streaming, String message);
        void onReceiverVideoSize(int width, int height);
        void onReceiverScaleChanged(int mode, float sx, float sy);
    }

    private static volatile ReceiverService instance;
    private static volatile UiListener uiListener;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private volatile MirrorGlRenderer glRenderer;
    private MirrorServer server;
    private volatile boolean streaming = false;
    private volatile int videoW = 0, videoH = 0;
    private volatile int scaleMode = SCALE_FILL;
    private volatile float scaleX = 1f, scaleY = 1f;
    private int viewW = 1920, viewH = 1080;
    private String lastScaleKey = "";
    private Surface lastOutputSurface;
    private int lastOutW = -1, lastOutH = -1;
    private boolean foregroundStarted = false;
    private WifiManager.WifiLock wifiLock;

    public static ReceiverService getInstance() {
        return instance;
    }

    public static void setUiListener(UiListener l) {
        uiListener = l;
    }

    /** Starts (or leaves running) the always-on receiver on every device. */
    public static void ensureStarted(Context ctx) {
        try {
            if (ctx == null) return;
            Intent i = new Intent(ctx, ReceiverService.class);
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (Throwable t) {
        }
    }

    /** Form-factor hint advertised to peers: tv, desktop, tablet, phone or device. */
    public static String deviceType(Context ctx) {
        try {
            PackageManager pm = ctx.getPackageManager();
            if (pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
                    || pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION)) return "tv";
            Configuration cfg = ctx.getResources().getConfiguration();
            int uiMode = cfg.uiMode & Configuration.UI_MODE_TYPE_MASK;
            if (uiMode == Configuration.UI_MODE_TYPE_TELEVISION) return "tv";
            if (uiMode == Configuration.UI_MODE_TYPE_DESK) return "desktop";
            if (cfg.smallestScreenWidthDp >= 600) return "tablet";
            return "phone";
        } catch (Throwable t) {
            return "device";
        }
    }

    public static boolean isTvDevice(Context ctx) {
        try {
            PackageManager pm = ctx.getPackageManager();
            if (pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
                    || pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION)) return true;
            int uiMode = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_TYPE_MASK;
            return uiMode == Configuration.UI_MODE_TYPE_TELEVISION;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        prefs = getSharedPreferences("leanmirror", MODE_PRIVATE);
        scaleMode = prefs.getInt("mirror_scale_v3", SCALE_FILL);
        if (scaleMode < 0 || scaleMode > 2) scaleMode = SCALE_FILL;
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (wm != null) {
                Display d = wm.getDefaultDisplay();
                Point p = new Point();
                d.getRealSize(p);
                if (p.x > 0 && p.y > 0) {
                    viewW = p.x;
                    viewH = p.y;
                }
            }
        } catch (Throwable ignored) {
        }
        startForegroundCompat();
        glRenderer = new MirrorGlRenderer(new MirrorGlRenderer.Listener() {
            @Override
            public void onInputSurface(Surface decoderSurface) {
                MirrorServer s = server;
                if (s != null) s.setSurface(decoderSurface);
            }
        });
        server = new MirrorServer(this, new MirrorServer.Listener() {
            @Override
            public void onMirrorState(boolean nowStreaming, String message) {
                streaming = nowStreaming;
                updateNotification();
                if (nowStreaming) acquireWifiLock();
                else releaseWifiLock();
                if (!nowStreaming) {
                    videoW = 0;
                    videoH = 0;
                }
                UiListener l = uiListener;
                if (l != null) l.onReceiverState(nowStreaming, message);
                if (nowStreaming) {
                    MirrorGlRenderer r = glRenderer;
                    if (r != null) r.clear();
                    bringReceiverToFront();
                }
            }

            @Override
            public void onMirrorVideoSize(int width, int height) {
                videoW = width;
                videoH = height;
                MirrorGlRenderer r = glRenderer;
                if (r != null) r.setVideoSize(width, height);
                applyScale();
                UiListener l = uiListener;
                if (l != null) l.onReceiverVideoSize(width, height);
            }

            @Override
            public void onMirrorScaleMode(int mode) {
                setScaleMode(mode);
            }

            @Override
            public void onMirrorCastRequested(String host) {
                handleRemoteCastRequest(host);
            }

            @Override
            public Surface onMirrorVideoConfig(int width, int height) {
                MirrorGlRenderer r = glRenderer;
                return r != null ? r.recreateInputSurface(width, height) : null;
            }

        });
        server.start();
        applyScale();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        releaseWifiLock();
        if (instance == this) instance = null;
        MirrorGlRenderer r = glRenderer;
        glRenderer = null;
        MirrorServer s = server;
        server = null;
        if (r != null) {
            try {
                r.release();
            } catch (Throwable ignored) {
            }
        }
        if (s != null) {
            try {
                s.shutdown();
            } catch (Throwable ignored) {
            }
        }
        streaming = false;
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---------------------------------------------------------------------------------------------
    // Accessors / commands used by MainActivity
    // ---------------------------------------------------------------------------------------------

    public MirrorServer getServer() {
        return server;
    }

    public boolean isStreaming() {
        return streaming;
    }

    public int getVideoW() {
        return videoW;
    }

    public int getVideoH() {
        return videoH;
    }

    public int getScaleMode() {
        return scaleMode;
    }

    public float getScaleX() {
        return scaleX;
    }

    public float getScaleY() {
        return scaleY;
    }

    /** Attach / detach the Activity's SurfaceView as the GL output (null = keep decoding headless). */
    public void setOutputSurface(Surface surface, int width, int height) {
        if (surface == lastOutputSurface && width == lastOutW && height == lastOutH) return;
        lastOutputSurface = surface;
        lastOutW = width;
        lastOutH = height;
        if (surface != null && width > 0 && height > 0) {
            viewW = width;
            viewH = height;
            applyScale();
        }
        MirrorGlRenderer r = glRenderer;
        if (r != null) r.setOutputSurface(surface, width, height);
    }

    /** Ends the current phone session (e.g. TV went home) but keeps listening for the next one. */
    public void disconnectClient() {
        MirrorServer s = server;
        if (s != null && s.isStreaming()) s.disconnectClient();
    }

    /** Changes the receiver scaling (0 = Fill 16:9, 1 = Fit, 2 = Stretch), persists and applies it. */
    public void setScaleMode(int mode) {
        if (mode < 0 || mode > 2) return;
        scaleMode = mode;
        if (prefs != null) prefs.edit().putInt("mirror_scale_v3", mode).apply();
        applyScale();
    }

    private void applyScale() {
        int rw = viewW > 0 ? viewW : 1920;
        int rh = viewH > 0 ? viewH : 1080;
        int vw = videoW > 0 ? videoW : 16;
        int vh = videoH > 0 ? videoH : 9;
        float vAspect = (float) vw / vh;
        float rAspect = (float) rw / rh;
        float sx, sy;
        int mode = scaleMode;
        boolean portrait = vh > vw;
        if (portrait) {
            // Portrait sources: always Fit (whole phone, side bars). Fill 16:9 and Stretch height
            // are landscape-only modes and do nothing for portrait video.
            if (vAspect > rAspect) {
                sx = 1f;
                sy = rAspect / vAspect;
            } else {
                sx = vAspect / rAspect;
                sy = 1f;
            }
        } else if (mode == SCALE_STRETCH) {
            sx = 1f;
            sy = 1f;
        } else if (mode == SCALE_FILL) {
            if (vAspect > rAspect) {
                sx = vAspect / rAspect;
                sy = 1f;
            } else {
                sx = 1f;
                sy = rAspect / vAspect;
            }
        } else {
            if (vAspect > rAspect) {
                sx = 1f;
                sy = rAspect / vAspect;
            } else {
                sx = vAspect / rAspect;
                sy = 1f;
            }
        }
        scaleX = sx;
        scaleY = sy;
        MirrorGlRenderer r = glRenderer;
        if (r != null) r.setScale(sx, sy);
        float qw = rw * sx;
        float qh = rh * sy;
        String key = mode + "|" + vw + "x" + vh + "|" + rw + "x" + rh;
        if (!key.equals(lastScaleKey)) {
            lastScaleKey = key;
        }
        UiListener l = uiListener;
        if (l != null) l.onReceiverScaleChanged(mode, sx, sy);
    }

    /** High-performance Wi-Fi while a phone is streaming (avoids Wi-Fi power-save latency spikes). */
    private void acquireWifiLock() {
        try {
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                if (wm != null) {
                    int mode = Build.VERSION.SDK_INT >= 29
                            ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                            : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                    wifiLock = wm.createWifiLock(mode, "LeanMirror:receiver");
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

    private void bringReceiverToFront() {
        try {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            i.putExtra(MainActivity.EXTRA_SHOW_RECEIVER, true);
            startActivity(i);
        } catch (Throwable t) {
        }
    }

    /**
     * Another LeanMirror instance asked this device to cast to {@code host} (drag-and-drop
     * orchestration). Brings the app forward so the normal screen-capture consent prompt can be
     * accepted, and posts a tappable notification as fallback when background activity starts
     * are blocked by the OS.
     */
    private void handleRemoteCastRequest(final String host) {
        if (host == null || host.trim().isEmpty()) return;
        final String target = host.trim();
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26 && nm != null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_CAST_ID,
                        getString(R.string.notif_cast_channel), NotificationManager.IMPORTANCE_HIGH);
                ch.setShowBadge(true);
                nm.createNotificationChannel(ch);
            }
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            i.putExtra(MirrorProto.EXTRA_CAST_TO, target);
            PendingIntent pi = PendingIntent.getActivity(this, 20, i,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = new Notification.Builder(this, CHANNEL_CAST_ID)
                    .setSmallIcon(R.drawable.ic_stat_mirror)
                    .setContentTitle(getString(R.string.notif_cast_title))
                    .setContentText(getString(R.string.notif_cast_text, target))
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .setPriority(Notification.PRIORITY_HIGH);
            if (nm != null) nm.notify(NOTIF_CAST_ID, b.build());
            try {
                startActivity(i);
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Foreground notification
    // ---------------------------------------------------------------------------------------------

    private void startForegroundCompat() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26 && nm != null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                        getString(R.string.notif_receiver_channel), NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
            }
            Notification n = buildNotification(false);
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, n);
            }
            foregroundStarted = true;
        } catch (Throwable t) {
        }
    }

    private Notification buildNotification(boolean nowStreaming) {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 3, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_mirror)
                .setContentTitle(getString(R.string.notif_title))
                .setContentText(getString(nowStreaming ? R.string.notif_receiver_streaming : R.string.notif_receiver_ready))
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(pi);
        return b.build();
    }

    private void updateNotification() {
        if (!foregroundStarted) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(streaming));
        } catch (Throwable ignored) {
        }
    }
}
