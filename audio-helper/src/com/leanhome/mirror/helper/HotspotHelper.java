package com.leanhome.mirror.helper;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * Hotspot control for the LeanMirror helper. The helper runs as uid 2000 (com.android.shell),
 * which holds TETHER_PRIVILEGED + NETWORK_SETTINGS, so it can start/stop the phone's real Wi-Fi
 * hotspot (internet sharing from 5G) through the hidden TetheringManager API.
 *
 * Control port: 127.0.0.1:47991, one line per command, one line reply:
 *   PING                        -> PONG
 *   HOTSPOT STATUS              -> OK ON|OFF [iface=..] [ip=..] [ssid=..] [pass=..]
 *   HOTSPOT ON [timeoutSec]     -> OK ...   (timeoutSec > 0 auto-disables unless keepalive)
 *   HOTSPOT KEEPALIVE [timeout] -> OK ...
 *   HOTSPOT OFF                 -> OK ...
 */
final class HotspotHelper {
    static final int CTRL_PORT = 47991;
    private static final int TETHER_WIFI = 0;

    private static Context ctx;
    private static volatile long deadlineMs = 0L;
    private static boolean watchdogStarted = false;

    private HotspotHelper() {
    }

    static void init(Context c) {
        ctx = c;
    }

    // ---------------------------------------------------------------------------------------------
    // Control server (daemon mode)
    // ---------------------------------------------------------------------------------------------
    static void startControlServer() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                serveLoop();
            }
        }, "LeanMirrorHotspotCtl");
        t.setDaemon(true);
        t.start();
        ensureWatchdog();
    }

    private static void serveLoop() {
        ServerSocket ss = null;
        while (ss == null) {
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), CTRL_PORT));
            } catch (Throwable e) {
                try {
                    if (ss != null) ss.close();
                } catch (Throwable ignored) {
                }
                ss = null;
                sleep(1000);
            }
        }
        while (true) {
            Socket c = null;
            try {
                c = ss.accept();
                c.setTcpNoDelay(true);
                c.setSoTimeout(5000);
                BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
                String line = r.readLine();
                String resp = line == null ? "ERR empty" : handle(line.trim());
                OutputStream out = c.getOutputStream();
                out.write((resp + "\n").getBytes("UTF-8"));
                out.flush();
            } catch (Throwable ignored) {
            } finally {
                if (c != null) {
                    try {
                        c.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    static String handle(String cmd) {
        try {
            if (cmd == null || cmd.isEmpty()) return "ERR empty";
            String up = cmd.toUpperCase();
            if (up.equals("PING")) return "PONG";
            if (up.equals("HOTSPOT STATUS")) return status();
            if (up.equals("HOTSPOT OFF")) return stop();
            if (up.startsWith("HOTSPOT ON")) {
                int timeout = parseIntArg(cmd, 2, 0);
                return start(timeout);
            }
            if (up.startsWith("HOTSPOT KEEPALIVE")) {
                int timeout = parseIntArg(cmd, 2, 300);
                if (timeout > 0) deadlineMs = SystemClock.elapsedRealtime() + timeout * 1000L;
                return status();
            }
            return "ERR unknown";
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    private static int parseIntArg(String cmd, int idx, int def) {
        try {
            String[] parts = cmd.trim().split("\\s+");
            if (parts.length > idx) return Integer.parseInt(parts[idx]);
        } catch (Throwable ignored) {
        }
        return def;
    }

    // ---------------------------------------------------------------------------------------------
    // Hotspot on/off/status
    // ---------------------------------------------------------------------------------------------
    private static Object tetheringManager() throws Exception {
        if (ctx == null) throw new IllegalStateException("no context");
        // The cached service from the system context reports package "android" (uid 2000), which
        // TetheringService rejects with TETHER_ERROR_NO_CHANGE_TETHERING_PERMISSION. Build our own
        // TetheringManager bound to ctx (AttributionSource com.android.shell / uid 2000) and hand
        // it the real ITetheringConnector binder from ServiceManager.
        try {
            Class<?> tmCls = Class.forName("android.net.TetheringManager");
            java.lang.reflect.Constructor<?> ctor = tmCls.getConstructor(Context.class, java.util.function.Supplier.class);
            Class<?> smCls = Class.forName("android.os.ServiceManager");
            final Method getService = smCls.getMethod("getService", String.class);
            java.util.function.Supplier<android.os.IBinder> supplier = new java.util.function.Supplier<android.os.IBinder>() {
                @Override
                public android.os.IBinder get() {
                    try {
                        return (android.os.IBinder) getService.invoke(null, "tethering");
                    } catch (Throwable t) {
                        return null;
                    }
                }
            };
            return ctor.newInstance(ctx, supplier);
        } catch (Throwable ignored) {
        }
        Object tm = ctx.getSystemService("tethering");
        if (tm == null) throw new IllegalStateException("no tethering service");
        return tm;
    }

    static String status() {
        try {
            Object tm = tetheringManager();
            Class<?> c = tm.getClass();
            String[] ifaces = null;
            try {
                Method m = c.getMethod("getTetheredIfaces");
                ifaces = (String[]) m.invoke(tm);
            } catch (Throwable ignored) {
            }
            List<String> ifaceList = new ArrayList<>();
            if (ifaces != null) {
                for (String s : ifaces) {
                    if (s != null && !s.isEmpty()) ifaceList.add(s);
                }
            }
            boolean on = !ifaceList.isEmpty();
            String ssid = null, pass = null;
            try {
                WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    Object cfg = null;
                    try {
                        Method g = wm.getClass().getMethod("getSoftApConfiguration");
                        cfg = g.invoke(wm);
                    } catch (Throwable ignored) {
                    }
                    if (cfg != null) {
                        try {
                            Method gs = cfg.getClass().getMethod("getSsid");
                            Object o = gs.invoke(cfg);
                            if (o instanceof String) ssid = (String) o;
                        } catch (Throwable ignored) {
                        }
                        try {
                            Method gp = cfg.getClass().getMethod("getPassphrase");
                            Object o = gp.invoke(cfg);
                            if (o instanceof String) pass = (String) o;
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            StringBuilder sb = new StringBuilder();
            sb.append("OK ").append(on ? "ON" : "OFF");
            for (String s : ifaceList) sb.append(" iface=").append(s);
            // IP addresses of the tethered interfaces (else any site-local candidate).
            List<String> ips = new ArrayList<>();
            for (String name : ifaceList) {
                NetworkInterface nif = null;
                try {
                    nif = NetworkInterface.getByName(name);
                } catch (Throwable ignored) {
                }
                if (nif == null) continue;
                for (InetAddress a : Collections.list(nif.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) ips.add(a.getHostAddress());
                }
            }
            for (String ip : ips) sb.append(" ip=").append(ip);
            if (ssid != null) sb.append(" ssid=").append(sanitize(ssid));
            if (pass != null) sb.append(" pass=").append(sanitize(pass));
            return sb.toString();
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    private static String sanitize(String s) {
        return s.replace('\n', ' ').replace('\r', ' ').trim();
    }

    static String start(int timeoutSec) {
        try {
            final Object tm = tetheringManager();
            Class<?> tmCls = tm.getClass();
            Method start = null;
            for (Method m : tmCls.getMethods()) {
                if ("startTethering".equals(m.getName()) && m.getParameterTypes().length == 3
                        && m.getParameterTypes()[0] == int.class) {
                    start = m;
                    break;
                }
            }
            if (start == null) return "ERR no-startTethering";
            Class<?> cbCls = Class.forName("android.net.TetheringManager$StartTetheringCallback");
            final CountDownLatch latch = new CountDownLatch(1);
            final int[] result = {-999};
            Object proxy = Proxy.newProxyInstance(cbCls.getClassLoader(), new Class<?>[]{cbCls},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object p, Method m, Object[] a) {
                            String name = m.getName();
                            if ("onTetheringStarted".equals(name)) {
                                result[0] = 0;
                                latch.countDown();
                            } else if ("onTetheringFailed".equals(name)) {
                                int code = -1;
                                if (a != null && a.length > 0 && a[0] instanceof Integer) code = (Integer) a[0];
                                result[0] = code == 0 ? -1 : code;
                                latch.countDown();
                            } else if ("toString".equals(name)) {
                                return "LeanMirrorStartTetheringCallback";
                            } else if ("hashCode".equals(name)) {
                                return System.identityHashCode(p);
                            } else if ("equals".equals(name)) {
                                return a != null && a.length > 0 && p == a[0];
                            }
                            return null;
                        }
                    });
            Executor direct = new Executor() {
                @Override
                public void execute(Runnable r) {
                    r.run();
                }
            };
            start.invoke(tm, TETHER_WIFI, direct, proxy);
            boolean done = latch.await(10, TimeUnit.SECONDS);
            if (!done) return "ERR timeout";
            if (result[0] != 0) return "ERR failed-" + result[0];
            if (timeoutSec > 0) {
                deadlineMs = SystemClock.elapsedRealtime() + timeoutSec * 1000L;
                ensureWatchdog();
            } else {
                deadlineMs = 0L;
            }
            sleep(700);
            return status();
        } catch (Throwable t) {
            Throwable cause = t;
            if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) cause = t.getCause();
            return "ERR " + cause;
        }
    }

    static String stop() {
        try {
            deadlineMs = 0L;
            Object tm = tetheringManager();
            Throwable last = null;
            try {
                Method stop = tm.getClass().getMethod("stopTethering", int.class);
                stop.invoke(tm, TETHER_WIFI);
            } catch (Throwable t) {
                last = t;
            }
            if (last != null) {
                try {
                    Method all = tm.getClass().getMethod("stopAllTethering");
                    all.invoke(tm);
                    last = null;
                } catch (Throwable ignored) {
                }
            }
            sleep(900);
            if (last != null) return "ERR " + last;
            return status();
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    private static void ensureWatchdog() {
        synchronized (HotspotHelper.class) {
            if (watchdogStarted) return;
            watchdogStarted = true;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (true) {
                    sleep(1000);
                    long d = deadlineMs;
                    if (d > 0 && SystemClock.elapsedRealtime() > d) {
                        deadlineMs = 0L;
                        try {
                            stop();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        }, "LeanMirrorHotspotWatchdog");
        t.setDaemon(true);
        t.start();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
