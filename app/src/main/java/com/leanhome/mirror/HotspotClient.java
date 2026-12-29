package com.leanhome.mirror;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * Client for the LeanMirror helper's hotspot control port (127.0.0.1:47991, line protocol).
 * The helper runs as the ADB shell user, which holds TETHER_PRIVILEGED, so it can start/stop the
 * phone's real Wi-Fi hotspot (5G internet sharing) and report its SSID/passphrase/IP.
 */
final class HotspotClient {
    static final int PORT = 47991;

    static final class Status {
        boolean on = false;
        String iface = null;
        String ip = null;
        String ssid = null;
        String pass = null;
        boolean helper = false;
        String error = null;

        boolean usable() {
            return helper && ssid != null && !ssid.isEmpty();
        }
    }

    private HotspotClient() {
    }

    static Status status(int timeoutMs) {
        return parse(send("HOTSPOT STATUS", timeoutMs));
    }

    /** Starts tethering; waits up to timeoutSec on the helper side for the system callback. */
    static Status enable(int timeoutSec, int waitMs) {
        return parse(send("HOTSPOT ON " + Math.max(0, timeoutSec), waitMs));
    }

    static Status disable(int waitMs) {
        return parse(send("HOTSPOT OFF", waitMs));
    }

    static Status keepAlive(int timeoutSec) {
        return parse(send("HOTSPOT KEEPALIVE " + Math.max(0, timeoutSec), 4000));
    }

    private static String send(String cmd, int timeoutMs) {
        Socket s = null;
        try {
            s = new Socket();
            s.connect(new InetSocketAddress("127.0.0.1", PORT), Math.min(Math.max(300, timeoutMs), 1000));
            s.setSoTimeout(Math.max(500, timeoutMs));
            OutputStream out = s.getOutputStream();
            out.write((cmd + "\n").getBytes("UTF-8"));
            out.flush();
            BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
            String line = r.readLine();
            return line == null ? null : line.trim();
        } catch (Throwable t) {
            return null;
        } finally {
            if (s != null) {
                try {
                    s.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static Status parse(String resp) {
        Status st = new Status();
        if (resp == null) {
            st.error = "no response";
            return st;
        }
        if (resp.equals("PONG")) {
            st.helper = true;
            return st;
        }
        if (!resp.startsWith("OK")) {
            st.error = resp;
            return st;
        }
        st.helper = true;
        String[] parts = resp.split("\\s+");
        for (int i = 1; i < parts.length; i++) {
            String p = parts[i];
            if (p.equals("ON")) st.on = true;
            else if (p.equals("OFF")) st.on = false;
            else if (p.startsWith("iface=")) st.iface = p.substring(6);
            else if (p.startsWith("ip=")) st.ip = p.substring(3);
            else if (p.startsWith("ssid=")) st.ssid = p.substring(5);
            else if (p.startsWith("pass=")) st.pass = p.substring(5);
        }
        return st;
    }
}
