package com.leanhome.mirror.helper;

import android.app.Application;
import android.app.Instrumentation;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTimestamp;

import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * LeanMirror audio helper. Runs as the ADB shell user (uid 2000) via app_process so it can
 * register a loopback-only AudioPolicy: matched playback (media/game/unknown) is routed to the
 * capture stream and NOT to the phone speaker, so the TV is the only place the sound comes out.
 *
 * The helper stays alive as a daemon and listens on 127.0.0.1:47990. It only registers the
 * loopback policy while a LeanMirror client is connected; when the client disconnects the policy
 * is unregistered and the phone's normal speaker output is restored.
 *
 * Wire protocol (localhost only): a stream of audio chunks, each
 *   [8 bytes BE ptsUs][4 bytes BE frames][frames * 4 bytes stereo PCM16 LE]
 */
public final class AudioHelper {
    private static final int PORT = 47990;
    private static final int SAMPLE_RATE = 48000;
    private static final int CHUNK_FRAMES = SAMPLE_RATE / 200; // 5 ms = 240 frames
    private static final String PKG = "com.android.shell";

    private static Context ctx;
    private static Class<?> policyClass;

    public static void main(String[] args) {
        // ActivityThread creates a Handler in its constructor; it needs a Looper on this thread.
        try {
            android.os.Looper.prepareMainLooper();
        } catch (Throwable ignored) {
        }
        try {
            initContext();
        } catch (Throwable ignored) {
        }
        try {
            HotspotHelper.init(ctx);
            HotspotHelper.startControlServer();
        } catch (Throwable ignored) {
        }
        ServerSocket ss = null;
        while (true) {
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT));
                break;
            } catch (Throwable t) {
                try {
                    if (ss != null) ss.close();
                } catch (Throwable ignored) {
                }
                sleep(1000);
            }
        }
        while (true) {
            Socket client = null;
            try {
                client = ss.accept();
                client.setTcpNoDelay(true);
                client.setSoTimeout(2000);
                int hello = client.getInputStream().read();
                client.setSoTimeout(0);
                if (hello != 1) continue;
                serve(client);
            } catch (Throwable ignored) {
            } finally {
                if (client != null) {
                    try {
                        client.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Fake system context (same technique as scrcpy's shell server)
    // ---------------------------------------------------------------------------------------------
    private static void initContext() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Constructor<?> ctor = at.getDeclaredConstructor();
        ctor.setAccessible(true);
        final Object thread = ctor.newInstance();
        Field f = at.getDeclaredField("sCurrentActivityThread");
        f.setAccessible(true);
        f.set(null, thread);
        Field sys = at.getDeclaredField("mSystemThread");
        sys.setAccessible(true);
        sys.setBoolean(thread, true);
        // Android 12+: ConfigurationController is needed by getSystemContext().
        try {
            Class<?> cc = Class.forName("android.app.ConfigurationController");
            Class<?> ati = Class.forName("android.app.ActivityThreadInternal");
            Constructor<?> c = cc.getDeclaredConstructor(ati);
            c.setAccessible(true);
            Object cco = c.newInstance(thread);
            Field fld = at.getDeclaredField("mConfigurationController");
            fld.setAccessible(true);
            fld.set(thread, cco);
        } catch (Throwable ignored) {
        }
        try {
            Class<?> abd = Class.forName("android.app.ActivityThread$AppBindData");
            Constructor<?> c = abd.getDeclaredConstructor();
            c.setAccessible(true);
            Object data = c.newInstance();
            ApplicationInfo ai = new ApplicationInfo();
            ai.packageName = PKG;
            Field fld = abd.getDeclaredField("appInfo");
            fld.setAccessible(true);
            fld.set(data, ai);
            Field mb = at.getDeclaredField("mBoundApplication");
            mb.setAccessible(true);
            mb.set(thread, data);
        } catch (Throwable ignored) {
        }
        Method gsc = at.getDeclaredMethod("getSystemContext");
        gsc.setAccessible(true);
        final Context system = (Context) gsc.invoke(thread);
        if (system == null) throw new IllegalStateException("system context is null");
        ctx = new ContextWrapper(system) {
            @Override
            public String getPackageName() {
                return PKG;
            }

            @Override
            public String getOpPackageName() {
                return PKG;
            }

            @Override
            public AttributionSource getAttributionSource() {
                AttributionSource.Builder b = new AttributionSource.Builder(2000);
                b.setPackageName(PKG);
                return b.build();
            }

            @Override
            public Context getApplicationContext() {
                return this;
            }

            @Override
            public Object getSystemService(String name) {
                Object s = super.getSystemService(name);
                if (s != null && Context.ACTIVITY_SERVICE.equals(name)) {
                    try {
                        Field mf = s.getClass().getDeclaredField("mContext");
                        mf.setAccessible(true);
                        mf.set(s, this);
                    } catch (Throwable ignored) {
                    }
                }
                return s;
            }
        };
        try {
            Application app = Instrumentation.newApplication(Application.class, ctx);
            Field fld = at.getDeclaredField("mInitialApplication");
            fld.setAccessible(true);
            fld.set(thread, app);
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Loopback capture session
    // ---------------------------------------------------------------------------------------------
    private static void serve(final Socket client) throws Exception {
        final Object[] capture = createLoopbackCapture();
        final Object policy = capture[0];
        final AudioRecord rec = (AudioRecord) capture[1];
        final boolean[] stop = {false};
        // Watch for client disconnect so a blocked read() gets interrupted.
        final Thread watcher = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    InputStream in = client.getInputStream();
                    while (in.read() >= 0) {
                        // protocol is one-way; ignore anything the client sends
                    }
                } catch (Throwable ignored) {
                }
                stop[0] = true;
                try {
                    rec.stop();
                } catch (Throwable ignored) {
                }
            }
        }, "helper-watch");
        watcher.setDaemon(true);
        watcher.start();
        try {
            rec.startRecording();
            if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IllegalStateException("record state " + rec.getRecordingState());
            }
            OutputStream out = client.getOutputStream();
            // Ack: the loopback policy is registered and recording started, so the phone speaker
            // is already silent. Loopback capture is pre-volume: the app leaves phone volume alone.
            out.write(6);
            out.flush();
            byte[] pcm = new byte[CHUNK_FRAMES * 4];
            byte[] hdr = new byte[12];
            AudioTimestamp ts = new AudioTimestamp();
            long framesCaptured = 0;
            long tsFrame = -1;
            long tsNs = 0;
            boolean hasTs = false;
            long lastTsCall = 0;
            int chunks = 0;
            while (!stop[0]) {
                int got = 0;
                while (got < pcm.length && !stop[0]) {
                    int n = rec.read(pcm, got, pcm.length - got, AudioRecord.READ_BLOCKING);
                    if (n < 0) {
                        stop[0] = true;
                        break;
                    }
                    got += n;
                }
                if (stop[0]) break;
                long chunkStartFrame = framesCaptured;
                framesCaptured += CHUNK_FRAMES;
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
                    ptsNs = System.nanoTime() - 25_000_000L;
                }
                ByteBuffer hb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN);
                hb.putLong(ptsNs / 1000L);
                hb.putInt(CHUNK_FRAMES);
                try {
                    out.write(hdr);
                    out.write(pcm);
                } catch (Throwable t) {
                    stop[0] = true;
                    break;
                }
                chunks++;
            }
        } finally {
            stop[0] = true;
            try {
                rec.stop();
            } catch (Throwable ignored) {
            }
            try {
                rec.release();
            } catch (Throwable ignored) {
            }
            try {
                Method unreg = AudioManager.class.getDeclaredMethod("unregisterAudioPolicyAsyncStatic", policyClass);
                unreg.setAccessible(true);
                unreg.invoke(null, policy);
            } catch (Throwable ignored) {
            }
        }
    }

    /** Registers a LOOP_BACK-only AudioPolicy (no RENDER) and returns {policy, AudioRecord}. */
    private static Object[] createLoopbackCapture() throws Exception {
        Class<?> mixingRuleClass = Class.forName("android.media.audiopolicy.AudioMixingRule");
        Class<?> mixingRuleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
        Object ruleBuilder = mixingRuleBuilderClass.getConstructor().newInstance();
        int mixRolePlayers = mixingRuleClass.getField("MIX_ROLE_PLAYERS").getInt(null);
        mixingRuleBuilderClass.getMethod("setTargetMixRole", int.class).invoke(ruleBuilder, mixRolePlayers);
        int ruleUsage = mixingRuleClass.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null);
        Method addMixRule = mixingRuleBuilderClass.getMethod("addMixRule", int.class, Object.class);
        int[] usages = {AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN};
        for (int u : usages) {
            AudioAttributes a = new AudioAttributes.Builder().setUsage(u).build();
            addMixRule.invoke(ruleBuilder, ruleUsage, a);
        }
        Object rule = mixingRuleBuilderClass.getMethod("build").invoke(ruleBuilder);

        Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
        Class<?> mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix$Builder");
        Object mixBuilder = mixBuilderClass.getConstructor(mixingRuleClass).newInstance(rule);
        AudioFormat fmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
        mixBuilderClass.getMethod("setFormat", AudioFormat.class).invoke(mixBuilder, fmt);
        int routeLoopback = mixClass.getField("ROUTE_FLAG_LOOP_BACK").getInt(null);
        mixBuilderClass.getMethod("setRouteFlags", int.class).invoke(mixBuilder, routeLoopback);
        Object mix = mixBuilderClass.getMethod("build").invoke(mixBuilder);

        policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
        Class<?> policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
        Object policyBuilder = policyBuilderClass.getConstructor(Context.class).newInstance(ctx);
        policyBuilderClass.getMethod("addMix", mixClass).invoke(policyBuilder, mix);
        Object policy = policyBuilderClass.getMethod("build").invoke(policyBuilder);

        Method reg = AudioManager.class.getDeclaredMethod("registerAudioPolicyStatic", policyClass);
        reg.setAccessible(true);
        int result = (int) reg.invoke(null, policy);
        if (result != 0) throw new IllegalStateException("registerAudioPolicy returned " + result);
        AudioRecord rec = (AudioRecord) policyClass.getMethod("createAudioRecordSink", mixClass).invoke(policy, mix);
        if (rec == null || rec.getState() != AudioRecord.STATE_INITIALIZED) {
            throw new IllegalStateException("AudioRecord not initialized");
        }
        return new Object[]{policy, rec};
    }
}
