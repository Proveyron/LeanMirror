package com.leanhome.mirror.tv;

import com.leanhome.mirror.MirrorProto;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * Tiny LAN HTTP server hosted by the TV so the phone can download the LeanMirror APK (the same
 * universal APK that is installed on the TV) without a PC: http://<tv-ip>:8080/
 */
public final class SenderHttpServer {

    /** Control requests from the phone/other devices (HTTP thread): scale changes, remote cast. */
    public interface ControlCallback {
        void onScaleRequested(int mode);
        void onCastRequested(String host);
    }

    private final Context ctx;
    private final ControlCallback callback;
    private volatile boolean running = false;
    private ServerSocket serverSocket;
    private Thread thread;

    public SenderHttpServer(Context ctx, ControlCallback callback) {
        this.ctx = ctx.getApplicationContext();
        this.callback = callback;
    }

    public void start() {
        if (running) return;
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                serveLoop();
            }
        }, "LeanMirrorHttp");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        ServerSocket ss = serverSocket;
        serverSocket = null;
        if (ss != null) {
            try {
                ss.close();
            } catch (Throwable ignored) {
            }
        }
        Thread t = thread;
        thread = null;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void serveLoop() {
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new java.net.InetSocketAddress(MirrorProto.HTTP_PORT));
            serverSocket = ss;
            while (running) {
                Socket s = ss.accept();
                try {
                    handle(s);
                } catch (Throwable t) {
                } finally {
                    try {
                        s.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable t) {
        }
    }

    private void handle(Socket s) throws IOException {
        s.setSoTimeout(4000);
        BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), "ISO-8859-1"));
        String request = r.readLine();
        if (request == null) return;
        String line;
        while ((line = r.readLine()) != null && line.length() > 0) {
            // drain headers
        }
        String[] parts = request.split(" ");
        String target = parts.length >= 2 ? parts[1] : "/";
        String query = "";
        int q = target.indexOf('?');
        if (q >= 0) {
            query = target.substring(q + 1);
            target = target.substring(0, q);
        }
        String path = target;
        OutputStream out = s.getOutputStream();
        if (path.equals("/scale")) {
            int mode = -1;
            for (String kv : query.split("&")) {
                if (kv.startsWith("m=")) {
                    try {
                        mode = Integer.parseInt(kv.substring(2));
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (mode >= 0 && mode <= 2) {
                if (callback != null) callback.onScaleRequested(mode);
                sendText(out, "200 OK", "text/plain", "OK");
            } else {
                sendText(out, "400 Bad Request", "text/plain", "bad mode");
            }
        } else if (path.equals("/cast")) {
            // Remote orchestration (drag-and-drop in another LeanMirror instance):
            // /cast?host=<target-ip> asks THIS device to start casting to <target-ip>.
            String host = null;
            for (String kv : query.split("&")) {
                if (kv.startsWith("host=")) {
                    try {
                        host = java.net.URLDecoder.decode(kv.substring(5), "UTF-8");
                    } catch (Throwable ignored) {
                        host = kv.substring(5);
                    }
                }
            }
            if (host != null) host = host.trim();
            if (host != null && !host.isEmpty() && host.length() <= 64
                    && host.matches("[A-Za-z0-9\\.\\-:]+")) {
                if (callback != null) callback.onCastRequested(host);
                sendText(out, "200 OK", "text/plain", "OK");
            } else {
                sendText(out, "400 Bad Request", "text/plain", "bad host");
            }
        } else if (path.equals("/LeanMirror.apk") || path.equals("/leancast.apk")) {
            InputStream in = null;
            long apkLen = 0;
            try {
                File apk = new File(ctx.getApplicationInfo().sourceDir);
                apkLen = apk.length();
                in = new FileInputStream(apk);
            } catch (Throwable missing) {
                sendText(out, "404 Not Found", "text/plain", "LeanMirror.apk is not available on this device.");
                return;
            }
            write(out, "HTTP/1.0 200 OK\r\nContent-Type: application/vnd.android.package-archive\r\n"
                    + "Content-Length: " + apkLen + "\r\n"
                    + "Content-Disposition: attachment; filename=\"LeanMirror.apk\"\r\nConnection: close\r\n\r\n");
            byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
            in.close();
        } else if (path.equals("/") || path.equals("/index.html")) {
            String html = "<!doctype html><html><head><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>"
                    + "<title>LeanMirror</title>"
                    + "<style>body{font-family:system-ui,sans-serif;background:#061222;color:#eaf1fa;margin:0;padding:32px 22px;line-height:1.5}"
                    + "a.btn{display:block;background:#2563eb;color:#fff;text-align:center;padding:16px;border-radius:14px;text-decoration:none;font-weight:700;font-size:18px;margin:22px 0}"
                    + "h1{font-size:26px;margin:0 0 6px}p{color:#a9b8cc}ol{color:#c8d6e8}code{background:#13294a;padding:2px 6px;border-radius:6px}</style></head><body>"
                    + "<h1>LeanMirror</h1><p>O mesmo APK para TV e celular: espelhamento 1080p60 de baixa latencia na sua rede local.</p>"
                    + "<a class=btn href='/LeanMirror.apk'>Baixar LeanMirror.apk</a>"
                    + "<ol><li>Instale o APK no celular (o mesmo app instalado na TV).</li>"
                    + "<li>Mantenha o celular no mesmo Wi-Fi da TV.</li>"
                    + "<li>Abra <b>LeanMirror</b> no celular e toque no dispositivo na p&aacute;gina principal.</li>"
                    + "<li>A TV ja esta sempre recebendo em segundo plano: o v&iacute;deo abre sozinho quando voc&ecirc; inicia.</li></ol>"
                    + "<p>Escala da tela, taxa e modo ficam todos na engrenagem.</p>"
                    + "<p>Transmissao direta na LAN - sem Miracast e sem internet.</p></body></html>";
            sendText(out, "200 OK", "text/html; charset=utf-8", html);
        } else {
            sendText(out, "404 Not Found", "text/plain", "not found");
        }
    }

    private static void sendText(OutputStream out, String status, String type, String body) throws IOException {
        byte[] b = body.getBytes("UTF-8");
        write(out, "HTTP/1.0 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + b.length
                + "\r\nConnection: close\r\n\r\n");
        out.write(b);
        out.flush();
    }

    private static void write(OutputStream out, String s) throws IOException {
        out.write(s.getBytes("ISO-8859-1"));
    }

}
