package com.leanhome.mirror.tv;

import com.leanhome.mirror.MirrorProto;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Network entry point for LeanMirror on the TV:
 *  - UDP 47810 discovery responder
 *  - TCP 47811 H.264 video stream -> MirrorVideoRenderer
 *  - TCP 47812 Opus audio handshake + TCP-fallback packets -> MirrorAudioPlayer
 *  - UDP 47813 Opus audio + FEC packets -> MirrorAudioPlayer
 *  - HTTP 8080 sender APK download (see SenderHttpServer)
 */
public final class MirrorServer {
    public interface Listener {
        void onMirrorState(boolean streaming, String message);
        void onMirrorVideoSize(int width, int height);
        /** Phone asked for a scale mode in its handshake. */
        void onMirrorScaleMode(int mode);
        /** Another LeanMirror instance asked this device to cast to host (drag-and-drop). */
        void onMirrorCastRequested(String host);
        /** Called on the codec thread for every new video config; return a fresh decoder Surface. */
        Surface onMirrorVideoConfig(int width, int height);
    }

    private final Context ctx;
    private final Listener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final MirrorAudioPlayer audioPlayer;
    private final MirrorVideoRenderer videoRenderer;
    private final SenderHttpServer httpServer;

    private volatile boolean running = false;
    private volatile boolean streaming = false;
    private DatagramSocket discoverySocket;
    private ServerSocket videoServer;
    private ServerSocket audioServer;
    private final Object controlLock = new Object();
    private volatile OutputStream videoControlOut;
    // Remote-control writes go through this single-thread executor: the remote keys arrive on the
    // UI thread, where socket writes would throw NetworkOnMainThreadException.
    private final java.util.concurrent.ExecutorService controlExec =
            java.util.concurrent.Executors.newSingleThreadExecutor(new java.util.concurrent.ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "LeanMirrorControlTx");
                    t.setDaemon(true);
                    return t;
                }
            });
    private Thread discoveryThread;
    private Thread videoAcceptThread;
    private Thread audioAcceptThread;

    public MirrorServer(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
        this.httpServer = new SenderHttpServer(this.ctx, new SenderHttpServer.ControlCallback() {
            @Override
            public void onScaleRequested(int mode) {
                notifyScale(mode);
            }

            @Override
            public void onCastRequested(final String host) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (listener != null) listener.onMirrorCastRequested(host);
                    }
                });
            }
        });
        this.audioPlayer = new MirrorAudioPlayer(new MirrorAudioPlayer.Listener() {
            @Override
            public void onAudioDisconnected() {
                handleSessionEnded("audio disconnected");
            }

            @Override
            public void onAudioError(String message) {
                handleSessionEnded("audio error: " + message);
            }
        });
        this.videoRenderer = new MirrorVideoRenderer(new MirrorVideoRenderer.Listener() {
            @Override
            public void onVideoSize(final int width, final int height) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (MirrorServer.this.listener != null) {
                            MirrorServer.this.listener.onMirrorVideoSize(width, height);
                        }
                    }
                });
            }

            @Override
            public Surface onVideoConfig(int width, int height) {
                Listener l = MirrorServer.this.listener;
                return l != null ? l.onMirrorVideoConfig(width, height) : null;
            }

            @Override
            public void onVideoDisconnected() {
                handleSessionEnded("video disconnected");
            }

            @Override
            public void onVideoError(String message) {
                handleSessionEnded("video error: " + message);
            }
        }, audioPlayer);
    }

    public void start() {
        if (running) return;
        running = true;
        httpServer.start();
        startDiscovery();
        startVideoAccept();
        startAudioAccept();
    }

    public void setSurface(Surface surface) {
        videoRenderer.setSurface(surface);
    }

    public boolean isStreaming() {
        return streaming;
    }

    /** Stops the current phone stream but keeps the receiver listening for the next connection. */
    public void disconnectClient() {
        handleSessionEnded("stopped from TV");
    }

    public void shutdown() {
        running = false;
        closeQuietly(discoverySocket);
        closeQuietly(videoServer);
        closeQuietly(audioServer);
        try {
            controlExec.shutdownNow();
        } catch (Throwable ignored) {
        }
        discoverySocket = null;
        videoServer = null;
        audioServer = null;
        join(videoAcceptThread);
        join(audioAcceptThread);
        join(discoveryThread);
        videoAcceptThread = audioAcceptThread = discoveryThread = null;
        try {
            videoRenderer.stop();
            audioPlayer.stop();
            videoRenderer.release();
        } catch (Throwable ignored) {
        }
        httpServer.stop();
        streaming = false;
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void join(Thread t) {
        if (t == null || t == Thread.currentThread()) return;
        try {
            t.join(600);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Discovery responder
    // ---------------------------------------------------------------------------------------------
    private void startDiscovery() {
        discoveryThread = new Thread(new Runnable() {
            @Override
            public void run() {
                discoveryLoop();
            }
        }, "LeanMirrorDiscovery");
        discoveryThread.start();
    }

    private static String sanitize(String value) {
        if (value == null) return "";
        return value.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ').trim();
    }

    private void discoveryLoop() {
        byte[] buf = new byte[512];
        try {
            DatagramSocket ds = new DatagramSocket(null);
            ds.setReuseAddress(true);
            ds.setBroadcast(true);
            ds.bind(new InetSocketAddress(MirrorProto.DISCOVERY_PORT));
            discoverySocket = ds;
            while (running) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                ds.receive(p);
                String msg = new String(p.getData(), p.getOffset(), p.getLength(), StandardCharsets.UTF_8).trim();
                if (!msg.startsWith("LEANMIRROR/1 DISCOVER")) continue;
                String name = ctx.getSharedPreferences("leanmirror", Context.MODE_PRIVATE)
                        .getString("receiver_name", "");
                if (name == null || name.trim().isEmpty()) name = Build.MODEL;
                if (name == null || name.trim().isEmpty()) name = "LeanMirror";
                String model = Build.MODEL == null ? "" : Build.MODEL;
                String type = com.leanhome.mirror.ReceiverService.deviceType(ctx);
                String reply = MirrorProto.HERE_PREFIX + MirrorProto.VIDEO_PORT + " " + MirrorProto.AUDIO_PORT + " "
                        + MirrorProto.HTTP_PORT + " " + sanitize(name) + "\t" + sanitize(model)
                        + "\t" + sanitize(type) + "\n";
                byte[] out = reply.getBytes(StandardCharsets.UTF_8);
                try {
                    ds.send(new DatagramPacket(out, out.length, p.getAddress(), p.getPort()));
                } catch (IOException e) {
                }
            }
        } catch (Throwable t) {
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Video accept
    // ---------------------------------------------------------------------------------------------
    private void startVideoAccept() {
        videoAcceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                videoAcceptLoop();
            }
        }, "LeanMirrorVideoAccept");
        videoAcceptThread.start();
    }

    private void videoAcceptLoop() {
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            // Bigger TCP window so key-frame bursts are absorbed without stalling the sender.
            ss.setReceiveBufferSize(128 * 1024);
            ss.bind(new InetSocketAddress(MirrorProto.VIDEO_PORT), 2);
            videoServer = ss;
            while (running) {
                Socket s = ss.accept();
                try {
                    s.setTcpNoDelay(true);
                    DataInputStream in = new DataInputStream(s.getInputStream());
                    byte[] magic = new byte[4];
                    in.readFully(magic);
                    for (int i = 0; i < 4; i++) {
                        if (magic[i] != MirrorProto.VIDEO_MAGIC[i]) throw new IOException("bad video magic");
                    }
                    int version = in.readUnsignedByte();
                    int codec = in.readUnsignedByte();
                    int flags = in.readUnsignedShort();
                    int width = in.readInt();
                    int height = in.readInt();
                    if (version != 1 || codec != MirrorProto.CODEC_H264) {
                        throw new IOException("unsupported video header version=" + version + " codec=" + codec);
                    }
                    synchronized (controlLock) {
                        videoControlOut = s.getOutputStream();
                    }
                    if ((flags & MirrorProto.VIDEO_FLAG_SET_SCALE) != 0) {
                        notifyScale(flags & 3);
                    }
                    streaming = true;
                    videoRenderer.start(s);
                    notifyState(true, "Connected");
                } catch (Throwable t) {
                    try {
                        s.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable t) {
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Audio accept
    // ---------------------------------------------------------------------------------------------
    private void startAudioAccept() {
        audioAcceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                audioAcceptLoop();
            }
        }, "LeanMirrorAudioAccept");
        audioAcceptThread.start();
    }

    private void audioAcceptLoop() {
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            // Opus over TCP is only the fallback path; keep a real window for VBR bursts.
            ss.setReceiveBufferSize(64 * 1024);
            ss.bind(new InetSocketAddress(MirrorProto.AUDIO_PORT), 2);
            audioServer = ss;
            while (running) {
                Socket s = ss.accept();
                try {
                    s.setTcpNoDelay(true);
                    DataInputStream in = new DataInputStream(s.getInputStream());
                    byte[] hdr = new byte[MirrorProto.AUDIO_HEADER_SIZE];
                    in.readFully(hdr);
                    for (int i = 0; i < 4; i++) {
                        if (hdr[i] != MirrorProto.AUDIO_MAGIC[i]) throw new IOException("bad audio magic");
                    }
                    java.nio.ByteBuffer hb = java.nio.ByteBuffer.wrap(hdr).order(java.nio.ByteOrder.BIG_ENDIAN);
                    int version = hb.get(4) & 0xFF;
                    int flags = hb.get(5) & 0xFF;
                    int sampleRate = hb.getInt(8);
                    int channels = hb.getShort(12) & 0xFFFF;
                    int bits = hb.getShort(14) & 0xFFFF;
                    int bitrate = hb.getInt(16);
                    int sessionId = hb.getInt(20);
                    if (version != MirrorProto.AUDIO_VERSION || sampleRate != MirrorProto.SAMPLE_RATE
                            || channels != MirrorProto.CHANNELS || bits != 16
                            || bitrate <= 0 || bitrate > 510000) {
                        throw new IOException("unsupported audio header " + version + " " + sampleRate
                                + "/" + channels + "/" + bits + " " + bitrate);
                    }
                    boolean lowLatency = (flags & MirrorProto.AUDIO_FLAG_LOW_LATENCY) != 0;
                    audioPlayer.start(s, lowLatency, sessionId);
                    // Receiver is ready (UDP audio socket bound): let the sender start streaming.
                    OutputStream ack = s.getOutputStream();
                    ack.write('K');
                    ack.flush();
                } catch (Throwable t) {
                    try {
                        s.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable t) {
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Control channel (TV remote -> phone): sent on the video socket in the opposite direction.
    // Commands: 1 move(dx,dy) | 2 tap(u16 u, u16 v normalized 0..65535) | 3 back | 4 home | 5 recents
    //           6 media(keycode int) | 7 volume(dir) | 8 text(int len + utf8)
    //           9 pointer(s16 dx, s16 dy in 1/10000 screen units)
    //           10 drag start(u,v) | 11 drag move(u,v) | 12 drag end(u,v)
    //           13 confirm(u,v): IME Enter if the cursor is over the focused text field, else tap
    // ---------------------------------------------------------------------------------------------
    private void sendControl(final byte[] data) {
        if (videoControlOut == null) return;
        try {
            controlExec.execute(new Runnable() {
                @Override
                public void run() {
                    synchronized (controlLock) {
                        OutputStream out = videoControlOut;
                        if (out == null) return;
                        try {
                            out.write(data);
                            out.flush();
                        } catch (java.io.IOException e) {
                            videoControlOut = null;
                        }
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    public void sendControlMove(int dx, int dy) {
        sendControl(new byte[]{1, (byte) dx, (byte) dy});
    }

    private void sendControlAbs(int cmd, float u, float v) {
        int qu = Math.round(Math.max(0f, Math.min(1f, u)) * 65535f);
        int qv = Math.round(Math.max(0f, Math.min(1f, v)) * 65535f);
        sendControl(new byte[]{(byte) cmd, (byte) (qu >> 8), (byte) qu, (byte) (qv >> 8), (byte) qv});
    }

    /** Taps the phone at normalized (u, v) on its current display. */
    public void sendControlTapAt(float u, float v) {
        sendControlAbs(2, u, v);
    }

    /** OK/Enter: IME Enter when the cursor is over the focused text field, else a tap. */
    public void sendControlConfirm(float u, float v) {
        sendControlAbs(13, u, v);
    }

    public void sendControlDragStart(float u, float v) {
        sendControlAbs(10, u, v);
    }

    public void sendControlDragMove(float u, float v) {
        sendControlAbs(11, u, v);
    }

    public void sendControlDragEnd(float u, float v) {
        sendControlAbs(12, u, v);
    }

    /** Moves the phone cursor by a normalized screen delta (1/10000 units). */
    public void sendControlPointer(float du, float dv) {
        int qx = Math.max(-32768, Math.min(32767, Math.round(du * 10000f)));
        int qy = Math.max(-32768, Math.min(32767, Math.round(dv * 10000f)));
        if (qx == 0 && qy == 0) return;
        sendControl(new byte[]{9, (byte) (qx >> 8), (byte) qx, (byte) (qy >> 8), (byte) qy});
    }

    public void sendControlBack() {
        sendControl(new byte[]{3});
    }

    public void sendControlMedia(int keyCode) {
        sendControl(new byte[]{6, (byte) (keyCode >> 24), (byte) (keyCode >> 16), (byte) (keyCode >> 8), (byte) keyCode});
    }

    public void sendControlVolume(int dir) {
        sendControl(new byte[]{7, (byte) dir});
    }

    public void sendControlText(String text) {
        if (text == null || text.isEmpty()) return;
        try {
            byte[] utf = text.getBytes("UTF-8");
            if (utf.length > 4096) return;
            byte[] b = new byte[5 + utf.length];
            b[0] = 8;
            b[1] = (byte) (utf.length >> 24);
            b[2] = (byte) (utf.length >> 16);
            b[3] = (byte) (utf.length >> 8);
            b[4] = (byte) utf.length;
            System.arraycopy(utf, 0, b, 5, utf.length);
            sendControl(b);
        } catch (Throwable ignored) {
        }
    }

    private void handleSessionEnded(String reason) {
        boolean wasStreaming = streaming;
        streaming = false;
        synchronized (controlLock) {
            videoControlOut = null;
        }
        // Stop the companion stream as well; the sender reconnects both sockets together.
        try {
            videoRenderer.stop();
        } catch (Throwable ignored) {
        }
        try {
            audioPlayer.stop();
        } catch (Throwable ignored) {
        }
        if (wasStreaming) {
            notifyState(false, reason);
        }
    }

    private void notifyScale(final int mode) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (listener != null) listener.onMirrorScaleMode(mode);
            }
        });
    }

    private void notifyState(final boolean nowStreaming, final String message) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (listener != null) listener.onMirrorState(nowStreaming, message);
            }
        });
    }
}
