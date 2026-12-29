package com.leanhome.mirror;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.SystemClock;

import java.util.List;

/**
 * TV-side Wi-Fi switcher for the phone-hotspot mode. The phone asks the TV over LAN
 * (HTTP /wifi?ssid=..&pass=..&timeout=..) to join its LeanMirror hotspot; /wifi?home=1 or the
 * hotspot disappearing returns the TV to the previous network. Android 9 still lets an app with
 * CHANGE_WIFI_STATE add/enable networks through the legacy WifiManager API.
 */
@SuppressWarnings("deprecation")
final class TvWifi {
    private final WifiManager wm;
    private final SharedPreferences prefs;
    private volatile String hotspotSsid;
    private volatile boolean switching;
    private volatile long deadlineMs;
    private volatile boolean retryRunning;
    private volatile int lostCount;

    TvWifi(Context ctx) {
        Context app = ctx.getApplicationContext();
        this.wm = (WifiManager) app.getSystemService(Context.WIFI_SERVICE);
        this.prefs = app.getSharedPreferences("leanmirror", Context.MODE_PRIVATE);
    }

    String currentSsid() {
        try {
            WifiInfo info = wm != null ? wm.getConnectionInfo() : null;
            return clean(info != null ? info.getSSID() : null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String clean(String ssid) {
        if (ssid == null) return null;
        String s = ssid.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) s = s.substring(1, s.length() - 1);
        if (s.isEmpty() || "<unknown ssid>".equalsIgnoreCase(s)) return null;
        return s;
    }

    private static String quote(String s) {
        return "\"" + s + "\"";
    }

    /** Called on the main thread from the HTTP /wifi endpoint. */
    void requestHotspot(String ssid, String pass, int timeoutSec) {
        if (wm == null || ssid == null || ssid.isEmpty()) return;
        try {
            WifiInfo info = wm.getConnectionInfo();
            String cur = clean(info != null ? info.getSSID() : null);
            int curId = info != null ? info.getNetworkId() : -1;
            if (cur != null && !cur.equals(ssid) && curId >= 0) {
                prefs.edit().putString("wifi_home_ssid", cur).putInt("wifi_home_netid", curId).apply();
            }
            int netId = findOrAdd(ssid, pass);
            if (netId < 0) {
                return;
            }
            hotspotSsid = ssid;
            switching = true;
            lostCount = 0;
            int sec = timeoutSec > 0 ? timeoutSec : 90;
            deadlineMs = SystemClock.elapsedRealtime() + sec * 1000L;
            prefs.edit().putString("wifi_hotspot_ssid", ssid).apply();
            wm.disconnect();
            wm.enableNetwork(netId, true);
            wm.reconnect();
            startRetryLoop(ssid);
        } catch (Throwable t) {
        }
    }

    private int findOrAdd(String ssid, String pass) {
        WifiConfiguration existing = null;
        try {
            List<WifiConfiguration> list = wm.getConfiguredNetworks();
            if (list != null) {
                for (WifiConfiguration c : list) {
                    if (ssid.equals(clean(c.SSID))) {
                        existing = c;
                        break;
                    }
                }
            }
        } catch (Throwable t) {
        }
        boolean hasPass = pass != null && !pass.isEmpty();
        if (existing != null) {
            existing.preSharedKey = hasPass ? quote(pass) : null;
            existing.allowedKeyManagement.clear();
            existing.allowedKeyManagement.set(hasPass ? WifiConfiguration.KeyMgmt.WPA_PSK : WifiConfiguration.KeyMgmt.NONE);
            existing.hiddenSSID = false;
            try {
                int id = wm.updateNetwork(existing);
                if (id >= 0) return id;
            } catch (Throwable t) {
            }
            return existing.networkId;
        }
        WifiConfiguration cfg = new WifiConfiguration();
        cfg.SSID = quote(ssid);
        cfg.hiddenSSID = false;
        cfg.allowedKeyManagement.clear();
        if (hasPass) {
            cfg.preSharedKey = quote(pass);
            cfg.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
        } else {
            cfg.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
        }
        try {
            return wm.addNetwork(cfg);
        } catch (Throwable t) {
            return -1;
        }
    }

    private void startRetryLoop(final String ssid) {
        if (retryRunning) return;
        retryRunning = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                long lastKick = 0;
                try {
                    while (switching) {
                        sleep(1500);
                        String cur = currentSsid();
                        if (ssid.equals(cur)) {
                            switching = false;
                            break;
                        }
                        long now = SystemClock.elapsedRealtime();
                        if (now > deadlineMs) {
                            switching = false;
                            hotspotSsid = null;
                            revertHome();
                            break;
                        }
                        if (now - lastKick > 4000) {
                            lastKick = now;
                            try {
                                wm.reconnect();
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                } catch (Throwable e) {
                } finally {
                    retryRunning = false;
                }
            }
        }, "LeanMirrorWifiJoin");
        t.setDaemon(true);
        t.start();
    }

    /** Re-enables the previous/home network (after /wifi?home=1 or when the hotspot disappears). */
    void requestHome() {
        hotspotSsid = null;
        switching = false;
        deadlineMs = 0;
        lostCount = 0;
        revertHome();
    }

    private void revertHome() {
        if (wm == null) return;
        try {
            String homeSsid = prefs.getString("wifi_home_ssid", null);
            int homeId = prefs.getInt("wifi_home_netid", -1);
            int netId = -1;
            if (homeSsid != null) {
                try {
                    List<WifiConfiguration> list = wm.getConfiguredNetworks();
                    if (list != null) {
                        for (WifiConfiguration c : list) {
                            if (homeSsid.equals(clean(c.SSID))) {
                                netId = c.networkId;
                                break;
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            if (netId < 0) netId = homeId;
            if (netId >= 0) {
                wm.disconnect();
                wm.enableNetwork(netId, true);
                wm.reconnect();
            }
        } catch (Throwable t) {
        }
    }

    /** Called periodically: if the hotspot we joined disappears, fall back to home Wi-Fi. */
    void monitor() {
        String hs = hotspotSsid;
        if (hs == null || switching) return;
        String cur = currentSsid();
        if (hs.equals(cur)) {
            lostCount = 0;
            return;
        }
        lostCount++;
        if (lostCount >= 3) {
            requestHome();
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
