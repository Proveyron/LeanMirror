package com.leanhome.mirror;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.leanhome.mirror.tv.MirrorOverlayView;
import com.leanhome.mirror.tv.MirrorServer;

import java.io.File;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * LeanMirror — one universal APK for TV and phone.
 *
 * Two tabs share the same binary: the TV tab runs the receiver (GL video, audio, remote control
 * forwarding) and the phone tab runs the sender controls. The tab matching the device this app is
 * running on is active by default (TV box -> TV tab, phone -> Celular tab); the other tab explains
 * how to use the same app on the other device.
 */
public class MainActivity extends Activity {
    private static final int REQ_PROJECTION = 1001;
    private static final int REQ_PERMS = 1002;
    /** Intent extra used by ReceiverService to bring the receiving view to the front. */
    public static final String EXTRA_SHOW_RECEIVER = "show_receiver";

    private static final int TAB_TV = 0;
    private static final int TAB_PHONE = 1;

    /** Fixed, meaningful bitrate steps for the slider (Mbps). */
    private static final int[] BITRATE_MBPS = {8, 12, 16, 20, 24, 30, 40, 50};
    private static final int DEFAULT_BITRATE_INDEX = 4; // 24 Mbps

    private static final int SCALE_FILL = 0;    // Fill 16:9, crop side bars of landscape sources
    private static final int SCALE_FIT = 1;     // Whole phone visible with bars
    private static final int SCALE_STRETCH = 2; // Full width + full height (stretch)

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;

    // ---- shared / tabs ----
    private boolean isTv = false;
    private boolean started = false;
    private boolean resumed = false;
    private int currentTab = TAB_PHONE;
    private FrameLayout rootFrame;
    private LinearLayout tabsRow;
    private TextView tabTv, tabPhone;

    // ---- phone (sender) side ----
    private HandlerThread discoveryThread;
    private Handler discoveryHandler;
    private ScrollView phoneScroll;
    private View tvInfoPhonePane;
    private TextView statusView;
    private View statusDot;
    private Spinner deviceSpinner;
    private EditText ipEdit;
    private SeekBar bitrateSeek;
    private TextView bitrateValue;
    private TextView bitrateHint;
    private Switch gameModeSwitch;
    private Button startButton;
    private TextView discoveryNote;
    private Switch appModeSwitch;
    private Spinner appSpinner;
    private TextView appPickerLabel;
    private final List<String> appLabels = new ArrayList<>();
    private final List<String> appPackages = new ArrayList<>();
    private ArrayAdapter<String> appAdapter;
    private String pendingAppPackage = null;

    private final List<String> deviceLabels = new ArrayList<>();
    private final Map<String, String> deviceHosts = new LinkedHashMap<>(); // label -> host
    private final Map<String, Long> deviceLastSeen = new HashMap<>();
    private Switch hotspotSwitch;
    private TextView hotspotStatusView;
    private boolean updatingHotspotSwitch = false;
    private boolean hotspotBusy = false;
    private boolean hotspotKeepAliveActive = false;
    private ArrayAdapter<String> deviceAdapter;
    private String selectedHost = null;

    private int bitrateIdx = DEFAULT_BITRATE_INDEX;
    private boolean pendingStart = false;
    private String pendingHost = null;
    private int pendingBitrateMbps = 24;
    private boolean pendingHighLatency = false;
    private boolean pendingAudio = true;
    private boolean discovering = false;
    private String localStatus = "";
    private boolean wasRunning = false;

    // ---- TV (receiver) side: the engine lives in ReceiverService; the Activity only shows it ----
    private FrameLayout tvPane;
    private View tvCastPane;
    private SurfaceView surfaceView;
    private MirrorOverlayView overlay;
    private TextView toastView;
    private Surface outputSurface;
    private int outputW = 0, outputH = 0;
    private TextView[] tvScaleChips;
    private TextView[] phoneScaleChips;
    private ReceiverService boundReceiver;
    // Remote cursor in normalized phone-screen coordinates (0..1). Nothing is drawn by the app:
    // the TV box's own mouse pointer shows the air-mouse position, and the phone has no overlay.
    private float cursorU = 0.5f, cursorV = 0.5f;
    private float curScaleX = 1f, curScaleY = 1f;
    private long lastHoverHandledTime = -1L, lastClickHandledTime = -1L;
    // Click-and-drag state for the air mouse (left button held while moving).
    private boolean mouseButtonDown = false, mouseDragging = false, mouseDownInVideo = false;
    private float mouseDownX, mouseDownY, mouseDownU = 0.5f, mouseDownV = 0.5f;
    // OK button held: press + move also drags (this remote's OK/Enter is a key, not a mouse button).
    private boolean okHeld = false, okDragging = false;
    private float okDownX, okDownY, okDownU = 0.5f, okDownV = 0.5f;
    // Remote Volume Up/Down held: after a short initial delay the adjustment repeats until release.
    private static final long VOLUME_HOLD_DELAY_MS = 350L;
    private static final long VOLUME_HOLD_REPEAT_MS = 110L;
    private int volumeHoldKey = 0;
    private int volumeHoldDir = 0;
    private final Runnable volumeRepeater = new Runnable() {
        @Override
        public void run() {
            if (volumeHoldKey == 0 || volumeHoldDir == 0) return;
            if (!isTv || !streaming) {
                stopVolumeHold();
                return;
            }
            adjustTvVolume(volumeHoldDir);
            mainHandler.postDelayed(this, VOLUME_HOLD_REPEAT_MS);
        }
    };

    private MirrorServer server;
    private WifiManager wifiManager;
    private AudioManager audioManager;
    private String receiverName = "H96 Max TV";
    private String localIp = null;
    private int scaleMode = SCALE_FILL;
    private int videoW = 0, videoH = 0;
    private int viewW = 0, viewH = 0;
    private boolean streaming = false;
    private boolean rotateHintShown = false;
    private boolean updateChecking = false;
    private boolean autoUpdateChecked = false;
    private AlertDialog updateDialog;

    // ---------------------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------------------
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("leanmirror", MODE_PRIVATE);
        isTv = detectTvDevice();
        if (!isTv && !MirrorService.running) {
            // Clear a media mute marked by a previous cast that was killed mid-session.
            AudioCapture.restoreStaleMute(getApplicationContext());
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        localStatus = getString(R.string.status_not_mirroring);
        if (isTv) {
            requestWindowFeature(Window.FEATURE_NO_TITLE);
            getWindow().setBackgroundDrawable(new ColorDrawable(Color.BLACK));
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN);
            if (Build.VERSION.SDK_INT >= 28) {
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                getWindow().setAttributes(lp);
            }
            ReceiverService.ensureStarted(this);
        }
        buildTabs();
        if (isTv) buildTvLayout();
        else buildPhoneLayout();
        selectTab(isTv ? TAB_TV : TAB_PHONE, false);
        if (isTv) applyImmersive();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent != null) setIntent(intent);
        if (isTv && intent != null && intent.getBooleanExtra(EXTRA_SHOW_RECEIVER, false)
                && currentTab != TAB_TV) {
            selectTab(TAB_TV, false);
        }
    }

    private boolean detectTvDevice() {
        try {
            PackageManager pm = getPackageManager();
            if (pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
                    || pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION)) return true;
            int uiMode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_TYPE_MASK;
            return uiMode == Configuration.UI_MODE_TYPE_TELEVISION;
        } catch (Throwable t) {
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private void applyImmersive() {
        if (!isTv) return;
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && isTv) {
            applyImmersive();
            syncReceiverState();
            attachOutputSurface();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        if (isTv) {
            IntentFilter f = new IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION);
            f.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
            try {
                registerReceiver(wifiReceiver, f);
            } catch (Throwable ignored) {
            }
            suppressBackgroundHogs();
            ReceiverService.ensureStarted(this);
            ReceiverService.setUiListener(tvUiListener);
            syncReceiverState();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (isTv) {
            mainHandler.removeCallbacks(ticker);
            mainHandler.post(ticker);
            if (rootFrame != null) {
                rootFrame.post(new Runnable() {
                    @Override
                    public void run() {
                        refreshOverlay();
                        updateScaleChipStyles();
                        attachOutputSurface();
                    }
                });
            }
            applyImmersive();
            focusActiveContent();
        } else {
            mainHandler.removeCallbacks(statusPoller);
            mainHandler.post(statusPoller);
            triggerDiscoveryNow();
            updateRunningUi();
            refreshHotspotUi();
        }
        maybeAutoCheckUpdates();
    }

    @Override
    protected void onPause() {
        resumed = false;
        stopVolumeHold();
        mainHandler.removeCallbacks(ticker);
        mainHandler.removeCallbacks(statusPoller);
        super.onPause();
    }

    @Override
    protected void onStop() {
        started = false;
        stopVolumeHold();
        if (isTv) {
            try {
                unregisterReceiver(wifiReceiver);
            } catch (Throwable ignored) {
            }
            ReceiverService.setUiListener(null);
            ReceiverService rs = ReceiverService.getInstance();
            if (rs != null) {
                rs.setOutputSurface(null, 0, 0);
                // Going HOME/background while casting ends the phone session; the service keeps
                // listening for the next connection and brings the receiver back automatically.
                rs.disconnectClient();
            }
            outputSurface = null;
            server = null;
            boundReceiver = null;
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (updateDialog != null) {
            try {
                updateDialog.dismiss();
            } catch (Throwable ignored) {
            }
            updateDialog = null;
        }
        if (discoveryHandler != null) discoveryHandler.removeCallbacksAndMessages(null);
        if (discoveryThread != null) {
            discoveryThread.quitSafely();
            discoveryThread = null;
            discoveryHandler = null;
        }
        super.onDestroy();
    }

    // ---------------------------------------------------------------------------------------------
    // Tabs
    // ---------------------------------------------------------------------------------------------
    private void buildTabs() {
        tabsRow = new LinearLayout(this);
        tabsRow.setOrientation(LinearLayout.HORIZONTAL);
        tabsRow.setGravity(Gravity.CENTER);
        tabTv = makeTab(getString(R.string.tab_tv), TAB_TV);
        tabPhone = makeTab(getString(R.string.tab_phone), TAB_PHONE);
        tabsRow.addView(tabTv);
        tabsRow.addView(tabPhone);
    }

    private TextView makeTab(String label, final int tab) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setFocusable(true);
        tv.setClickable(true);
        tv.setFocusableInTouchMode(false);
        tv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                selectTab(tab, true);
            }
        });
        tv.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                updateTabStyles();
            }
        });
        tv.setOnKeyListener(new View.OnKeyListener() {
            @Override
            public boolean onKey(View v, int keyCode, KeyEvent event) {
                int action = event.getAction();
                if (action == KeyEvent.ACTION_DOWN) {
                    switch (keyCode) {
                        case KeyEvent.KEYCODE_DPAD_LEFT:
                        case KeyEvent.KEYCODE_DPAD_RIGHT:
                            (tab == TAB_TV ? tabPhone : tabTv).requestFocus();
                            return true;
                        case KeyEvent.KEYCODE_DPAD_DOWN:
                            focusActiveContent();
                            return true;
                        case KeyEvent.KEYCODE_DPAD_UP:
                            return true;
                        case KeyEvent.KEYCODE_DPAD_CENTER:
                        case KeyEvent.KEYCODE_ENTER:
                        case KeyEvent.KEYCODE_NUMPAD_ENTER:
                        case KeyEvent.KEYCODE_BUTTON_A:
                            if (event.getRepeatCount() == 0) v.performClick();
                            return true;
                        default:
                            break;
                    }
                } else if (action == KeyEvent.ACTION_UP && isOkKey(keyCode)) {
                    return true;
                }
                return false;
            }
        });
        return tv;
    }

    private void updateTabStyles() {
        if (tabTv == null || tabPhone == null) return;
        styleTab(tabTv, currentTab == TAB_TV);
        styleTab(tabPhone, currentTab == TAB_PHONE);
        if (tabsRow != null) tabsRow.invalidate();
    }

    private void styleTab(TextView tv, boolean selected) {
        tv.setTextColor(selected ? 0xFFFFFFFF : 0xFF93A9C6);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, isTv ? 12 : 15);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(isTv ? 19 : 10));
        if (selected) bg.setColor(isTv ? 0xE61D3A63 : 0xFF1C3B68);
        else bg.setColor(isTv ? 0x99061222 : 0x00000000);
        if (tv.hasFocus()) bg.setStroke(Math.max(2, dp(1)), 0xFF6FA8FF);
        tv.setBackground(bg);
    }

    private void selectTab(int tab, boolean fromUser) {
        if (isTv && streaming && tab != TAB_TV) return;
        currentTab = tab;
        if (isTv) {
            boolean recv = tab == TAB_TV;
            if (tvPane != null) tvPane.setVisibility(recv ? View.VISIBLE : View.GONE);
            if (tvCastPane != null) tvCastPane.setVisibility(recv ? View.GONE : View.VISIBLE);
            if (recv) refreshOverlay();
            else updateScaleChipStyles();
            focusActiveContent();
        } else {
            boolean phone = tab == TAB_PHONE;
            if (phoneScroll != null) phoneScroll.setVisibility(phone ? View.VISIBLE : View.GONE);
            if (tvInfoPhonePane != null) tvInfoPhonePane.setVisibility(phone ? View.GONE : View.VISIBLE);
            if (phone) {
                triggerDiscoveryNow();
                refreshHotspotUi();
            }
        }
        updateTabStyles();
    }

    private void focusActiveContent() {
        if (isTv) {
            if (currentTab == TAB_TV) {
                if (tvPane != null) tvPane.requestFocus();
            } else if (tvScaleChips != null) {
                int i = Math.max(0, Math.min(2, scaleMode));
                if (tvScaleChips[i] != null) tvScaleChips[i].requestFocus();
            }
        } else if (phoneScroll != null && currentTab == TAB_PHONE) {
            phoneScroll.requestFocus();
        }
    }

    /** Full-screen informational pane shown in the tab that belongs to the other device. */
    /** Centered card with a short explanation, shown in the tab that belongs to the other device. */
    private View buildInfoPane(String title, String body) {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(0xFF061222);
        sv.setFocusable(true);
        sv.setFillViewport(true);
        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER);
        int padH = isTv ? dp(160) : dp(20);
        int padV = isTv ? dp(40) : dp(20);
        center.setPadding(padH, padV, padH, padV);
        sv.addView(center, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(20), dp(22), dp(20));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF0D1B2E);
        bg.setCornerRadius(dp(18));
        bg.setStroke(Math.max(1, dp(1)), 0x22FFFFFF);
        box.setBackground(bg);
        center.addView(box, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, isTv ? 24 : 19);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(tv);

        TextView bd = new TextView(this);
        bd.setTag("body");
        bd.setText(body);
        bd.setTextColor(0xFFA9B8CC);
        bd.setTextSize(TypedValue.COMPLEX_UNIT_SP, isTv ? 15 : 14);
        bd.setLineSpacing(0, 1.25f);
        bd.setPadding(0, dp(8), 0, 0);
        box.addView(bd);
        return sv;
    }

    private GradientDrawable rounded(int color, float radiusDp, int strokeColor) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) g.setStroke(Math.max(1, dp(1)), strokeColor);
        return g;
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(0xFF1E3554);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        lp.topMargin = dp(10);
        lp.bottomMargin = dp(10);
        v.setLayoutParams(lp);
        return v;
    }

    private Switch styledSwitch(Switch sw) {
        int[][] states = new int[][]{
                new int[]{android.R.attr.state_checked},
                new int[]{}
        };
        sw.setThumbTintList(new android.content.res.ColorStateList(states,
                new int[]{0xFF6FA8FF, 0xFF7F96B3}));
        sw.setTrackTintList(new android.content.res.ColorStateList(states,
                new int[]{0x664F9DFF, 0xFF1E3554}));
        return sw;
    }

    private TextView microLabel(int resId) {
        TextView tv = new TextView(this);
        tv.setText(getString(resId).toUpperCase());
        tv.setTextColor(0xFF6FA8FF);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setLetterSpacing(0.1f);
        tv.setPadding(dp(2), dp(10), 0, dp(6));
        return tv;
    }

    // ---- screen scaling selector (used in the Transmitir tab on both TV and phone) ----
    private void styleScaleChip(TextView tv, boolean selected, boolean focused) {
        tv.setTextColor(selected ? 0xFFFFFFFF : 0xFF93A9C6);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(isTv ? 14 : 11));
        bg.setColor(selected ? (isTv ? 0xE61D3A63 : 0xFF1C3B68) : (isTv ? 0xCC0D1B2E : 0xFF0D1B2E));
        bg.setStroke(Math.max(focused ? 2 : 1, dp(1)), focused ? 0xFF6FA8FF : (selected ? 0x33FFFFFF : 0x1FFFFFFF));
        tv.setBackground(bg);
    }

    private TextView makeScaleChip(String label, final int mode) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, isTv ? 15 : 12);
        tv.setPadding(dp(isTv ? 12 : 6), dp(isTv ? 13 : 10), dp(isTv ? 12 : 6), dp(isTv ? 13 : 10));
        tv.setFocusable(true);
        tv.setClickable(true);
        tv.setFocusableInTouchMode(false);
        tv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onScaleChipClicked(mode);
            }
        });
        tv.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                updateScaleChipStyles();
            }
        });
        if (isTv) {
            tv.setOnKeyListener(new View.OnKeyListener() {
                @Override
                public boolean onKey(View v, int keyCode, KeyEvent event) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN) {
                        if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                            if (tabPhone != null) tabPhone.requestFocus();
                            return true;
                        }
                        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) return true;
                        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                            int next = mode + (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
                            if (tvScaleChips != null && next >= 0 && next < 3 && tvScaleChips[next] != null) {
                                tvScaleChips[next].requestFocus();
                            }
                            return true;
                        }
                        if (isOkKey(keyCode)) {
                            if (event.getRepeatCount() == 0) v.performClick();
                            return true;
                        }
                    } else if (event.getAction() == KeyEvent.ACTION_UP && isOkKey(keyCode)) {
                        return true;
                    }
                    return false;
                }
            });
        }
        return tv;
    }

    private void onScaleChipClicked(int mode) {
        if (mode < 0 || mode > 2) return;
        scaleMode = mode;
        if (isTv) {
            ReceiverService rs = ReceiverService.getInstance();
            if (rs != null) rs.setScaleMode(mode);
            else prefs.edit().putInt("mirror_scale_v3", mode).apply();
        } else {
            prefs.edit().putInt("mirror_scale_v3", mode).apply();
            pushScaleToTv(mode);
        }
        updateScaleChipStyles();
        if (isTv) showToast(getString(R.string.scale_toast_format, scaleName(scaleMode)), 1600);
    }

    private void updateScaleChipStyles() {
        if (tvScaleChips != null) {
            for (int i = 0; i < 3; i++) {
                if (tvScaleChips[i] != null) {
                    styleScaleChip(tvScaleChips[i], scaleMode == i, tvScaleChips[i].hasFocus());
                }
            }
        }
        if (phoneScaleChips != null) {
            for (int i = 0; i < 3; i++) {
                if (phoneScaleChips[i] != null) {
                    styleScaleChip(phoneScaleChips[i], scaleMode == i, phoneScaleChips[i].hasFocus());
                }
            }
        }
    }

    private boolean isScaleChipFocused() {
        View f = getCurrentFocus();
        if (f == null || tvScaleChips == null) return false;
        for (TextView t : tvScaleChips) {
            if (t == f) return true;
        }
        return false;
    }

    /** Phone changed scaling while casting: tell the TV's HTTP server (best effort, one shot). */
    private void pushScaleToTv(final int mode) {
        if (isTv || !MirrorService.running) return;
        final String host = MirrorService.targetHost;
        if (host == null || host.isEmpty()) return;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                java.net.HttpURLConnection c = null;
                try {
                    java.net.URL u = new java.net.URL("http://" + host + ":" + MirrorProto.HTTP_PORT + "/scale?m=" + mode);
                    c = (java.net.HttpURLConnection) u.openConnection();
                    c.setConnectTimeout(700);
                    c.setReadTimeout(700);
                    c.getResponseCode();
                } catch (Throwable ignored) {
                } finally {
                    try {
                        if (c != null) c.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }, "LeanMirrorScalePush");
        t.setDaemon(true);
        t.start();
    }

    // =============================================================================================
    // PHONE SENDER TAB
    // =============================================================================================
    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private void buildPhoneLayout() {
        LinearLayout vertical = new LinearLayout(this);
        vertical.setOrientation(LinearLayout.VERTICAL);
        vertical.setBackgroundColor(0xFF061222);
        // Android 15+ draws apps edge-to-edge: keep the app bar below the status bar / camera
        // cutout and the content above the gesture bar.
        vertical.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int top, bottom, left, right;
                if (Build.VERSION.SDK_INT >= 30) {
                    android.graphics.Insets bars = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                                    | WindowInsets.Type.ime());
                    top = bars.top;
                    bottom = bars.bottom;
                    left = bars.left;
                    right = bars.right;
                } else {
                    top = insets.getSystemWindowInsetTop();
                    bottom = insets.getSystemWindowInsetBottom();
                    left = insets.getSystemWindowInsetLeft();
                    right = insets.getSystemWindowInsetRight();
                    if (Build.VERSION.SDK_INT >= 28) {
                        android.view.DisplayCutout dc = insets.getDisplayCutout();
                        if (dc != null) {
                            top = Math.max(top, dc.getSafeInsetTop());
                            bottom = Math.max(bottom, dc.getSafeInsetBottom());
                            left = Math.max(left, dc.getSafeInsetLeft());
                            right = Math.max(right, dc.getSafeInsetRight());
                        }
                    }
                }
                if (v.getPaddingLeft() != left || v.getPaddingTop() != top
                        || v.getPaddingRight() != right || v.getPaddingBottom() != bottom) {
                    v.setPadding(left, top, right, bottom);
                }
                return insets;
            }
        });

        // App bar: wordmark
        LinearLayout appBar = new LinearLayout(this);
        appBar.setOrientation(LinearLayout.HORIZONTAL);
        appBar.setGravity(Gravity.CENTER_VERTICAL);
        appBar.setPadding(dp(20), dp(14), dp(10), dp(4));
        TextView brand = new TextView(this);
        brand.setText("LeanMirror");
        brand.setTextColor(Color.WHITE);
        brand.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        brand.setTypeface(Typeface.DEFAULT_BOLD);
        brand.setLetterSpacing(0.01f);
        appBar.addView(brand, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        vertical.addView(appBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Segmented tabs
        GradientDrawable tabBg = new GradientDrawable();
        tabBg.setColor(0xFF0D1B2E);
        tabBg.setCornerRadius(dp(14));
        tabBg.setStroke(Math.max(1, dp(1)), 0x1FFFFFFF);
        tabsRow.setBackground(tabBg);
        tabsRow.setPadding(dp(4), dp(4), dp(4), dp(4));
        for (TextView t : new TextView[]{tabTv, tabPhone}) {
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            t.setPadding(dp(8), dp(10), dp(8), dp(10));
            t.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        LinearLayout.LayoutParams tabsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tabsLp.leftMargin = dp(16);
        tabsLp.rightMargin = dp(16);
        tabsLp.topMargin = dp(2);
        tabsLp.bottomMargin = dp(4);
        vertical.addView(tabsRow, tabsLp);

        FrameLayout content = new FrameLayout(this);
        vertical.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        phoneScroll = buildPhoneScroll();
        content.addView(phoneScroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        tvInfoPhonePane = buildInfoPane(getString(R.string.tv_tab_title), getString(R.string.tv_tab_body));
        tvInfoPhonePane.setVisibility(View.GONE);
        content.addView(tvInfoPhonePane, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(vertical);
        vertical.requestApplyInsets();

        // Restore user preferences (bitrate slider + game mode switch).
        int savedMbps = prefs.getInt("pref_bitrate_mbps", BITRATE_MBPS[DEFAULT_BITRATE_INDEX]);
        bitrateIdx = DEFAULT_BITRATE_INDEX;
        for (int i = 0; i < BITRATE_MBPS.length; i++) {
            if (BITRATE_MBPS[i] == savedMbps) bitrateIdx = i;
        }
        if (bitrateSeek != null) bitrateSeek.setProgress(bitrateIdx);
        if (gameModeSwitch != null) gameModeSwitch.setChecked(prefs.getBoolean("pref_game_mode", false));
        updateBitrateUi();
        scaleMode = prefs.getInt("mirror_scale_v3", SCALE_FILL);
        if (scaleMode < 0 || scaleMode > 2) scaleMode = SCALE_FILL;
        updateScaleChipStyles();

        loadInstalledApps();
        updateAppPickerVisibility();
        startDiscovery();
    }

    private ScrollView buildPhoneScroll() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(0xFF061222);
        scroll.setClipToPadding(false);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(8), dp(16), dp(22));
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- Status banner ----
        LinearLayout statusCard = new LinearLayout(this);
        statusCard.setOrientation(LinearLayout.HORIZONTAL);
        statusCard.setGravity(Gravity.CENTER_VERTICAL);
        statusCard.setPadding(dp(14), dp(13), dp(14), dp(13));
        statusCard.setBackground(rounded(0xFF0D1B2E, 14, 0x1FFFFFFF));
        statusDot = new View(this);
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(0xFF6FA8FF);
        statusDot.setBackground(dot);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(9), dp(9));
        dotLp.rightMargin = dp(10);
        statusCard.addView(statusDot, dotLp);
        statusView = new TextView(this);
        statusView.setText(R.string.status_not_mirroring);
        statusView.setTextColor(0xFFEAF1FA);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        statusView.setMaxLines(2);
        statusCard.addView(statusView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.bottomMargin = dp(14);
        root.addView(statusCard, statusLp);

        // ---- TV ----
        root.addView(microLabel(R.string.label_tv));
        LinearLayout tvRow = new LinearLayout(this);
        tvRow.setOrientation(LinearLayout.HORIZONTAL);
        tvRow.setGravity(Gravity.CENTER_VERTICAL);
        deviceSpinner = new Spinner(this);
        deviceAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, deviceLabels);
        deviceAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        deviceSpinner.setAdapter(deviceAdapter);
        deviceSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < deviceLabels.size()) {
                    String label = deviceLabels.get(position);
                    String host = deviceHosts.get(label);
                    if (host != null) {
                        selectedHost = host;
                        if (ipEdit != null) ipEdit.setText(host);
                    }
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        LinearLayout.LayoutParams spinLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tvRow.addView(deviceSpinner, spinLp);

        TextView refreshBtn = new TextView(this);
        refreshBtn.setText(R.string.find_tv_button);
        refreshBtn.setTextColor(0xFFEAF1FA);
        refreshBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        refreshBtn.setTypeface(Typeface.DEFAULT_BOLD);
        refreshBtn.setGravity(Gravity.CENTER);
        refreshBtn.setPadding(dp(14), dp(10), dp(14), dp(10));
        refreshBtn.setBackground(rounded(0xFF18324F, 10, 0x22FFFFFF));
        refreshBtn.setClickable(true);
        refreshBtn.setFocusable(true);
        refreshBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                triggerDiscoveryNow();
            }
        });
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.leftMargin = dp(8);
        tvRow.addView(refreshBtn, rlp);
        root.addView(tvRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        discoveryNote = new TextView(this);
        discoveryNote.setText(R.string.discovery_searching);
        discoveryNote.setTextColor(0xFF7F96B3);
        discoveryNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        discoveryNote.setPadding(dp(2), dp(5), 0, dp(6));
        root.addView(discoveryNote);

        ipEdit = new EditText(this);
        ipEdit.setHint(R.string.ip_hint);
        ipEdit.setHintTextColor(0xFF5F7694);
        ipEdit.setTextColor(Color.WHITE);
        ipEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        ipEdit.setSingleLine(true);
        ipEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        ipEdit.setPadding(dp(12), dp(11), dp(12), dp(11));
        ipEdit.setBackground(rounded(0xFF0D1B2E, 12, 0x1FFFFFFF));
        String lastHost = prefs.getString("last_host", "");
        ipEdit.setText(selectedHost != null ? selectedHost : (lastHost != null ? lastHost : ""));
        if (!lastHost.isEmpty()) selectedHost = lastHost;
        LinearLayout.LayoutParams ipLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ipLp.bottomMargin = dp(4);
        root.addView(ipEdit, ipLp);

        // ---- 5G router (phone hotspot: shares 5G internet + LAN for the mirror stream) ----
        root.addView(microLabel(R.string.hotspot_section));
        LinearLayout hotspotCard = card();
        LinearLayout hsRow = new LinearLayout(this);
        hsRow.setOrientation(LinearLayout.HORIZONTAL);
        hsRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout hsText = new LinearLayout(this);
        hsText.setOrientation(LinearLayout.VERTICAL);
        TextView hsTitle = new TextView(this);
        hsTitle.setText(R.string.hotspot_title);
        hsTitle.setTextColor(0xFFEAF1FA);
        hsTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        hsText.addView(hsTitle);
        TextView hsSub = new TextView(this);
        hsSub.setText(R.string.hotspot_sub);
        hsSub.setTextColor(0xFF7F96B3);
        hsSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hsSub.setPadding(0, dp(2), 0, 0);
        hsText.addView(hsSub);
        hsRow.addView(hsText, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hotspotSwitch = styledSwitch(new Switch(this));
        hsRow.addView(hotspotSwitch);
        hotspotCard.addView(hsRow);
        hotspotStatusView = new TextView(this);
        hotspotStatusView.setText(R.string.hotspot_status_off);
        hotspotStatusView.setTextColor(0xFF9FB6D2);
        hotspotStatusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hotspotStatusView.setLineSpacing(0, 1.15f);
        hotspotStatusView.setPadding(0, dp(8), 0, 0);
        hotspotCard.addView(hotspotStatusView);
        hotspotSwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (updatingHotspotSwitch) return;
                onHotspotSwitchChanged(isChecked);
            }
        });
        root.addView(hotspotCard);

        // ---- Transmission ----
        root.addView(microLabel(R.string.label_cast));
        LinearLayout castCard = card();
        LinearLayout appRow = new LinearLayout(this);
        appRow.setOrientation(LinearLayout.HORIZONTAL);
        appRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView appModeLabel = new TextView(this);
        appModeLabel.setText(R.string.switch_app_mode);
        appModeLabel.setTextColor(0xFFEAF1FA);
        appModeLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        appRow.addView(appModeLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        appModeSwitch = styledSwitch(new Switch(this));
        appRow.addView(appModeSwitch);
        castCard.addView(appRow);
        appSpinner = new Spinner(this);
        appAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, appLabels);
        appAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        appSpinner.setAdapter(appAdapter);
        LinearLayout.LayoutParams appLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        appLp.topMargin = dp(4);
        castCard.addView(appSpinner, appLp);
        appModeSwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                updateAppPickerVisibility();
            }
        });
        root.addView(castCard);

        // ---- Quality ----
        root.addView(microLabel(R.string.label_quality));
        LinearLayout qualityCard = card();
        LinearLayout bitrateRow = new LinearLayout(this);
        bitrateRow.setOrientation(LinearLayout.HORIZONTAL);
        bitrateRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView bitrateLabel = new TextView(this);
        bitrateLabel.setText(R.string.bitrate_label_short);
        bitrateLabel.setTextColor(0xFFC8D6E8);
        bitrateLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        bitrateRow.addView(bitrateLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bitrateValue = new TextView(this);
        bitrateValue.setTextColor(Color.WHITE);
        bitrateValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        bitrateValue.setTypeface(Typeface.DEFAULT_BOLD);
        bitrateRow.addView(bitrateValue);
        qualityCard.addView(bitrateRow);

        bitrateSeek = new SeekBar(this);
        bitrateSeek.setMax(BITRATE_MBPS.length - 1);
        bitrateSeek.setProgress(bitrateIdx);
        bitrateSeek.setProgressTintList(android.content.res.ColorStateList.valueOf(0xFF4F9DFF));
        bitrateSeek.setThumbTintList(android.content.res.ColorStateList.valueOf(0xFF6FA8FF));
        bitrateSeek.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF1E3554));
        LinearLayout.LayoutParams seekLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        seekLp.topMargin = dp(4);
        qualityCard.addView(bitrateSeek, seekLp);

        LinearLayout rangeRow = new LinearLayout(this);
        rangeRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView minLabel = new TextView(this);
        minLabel.setText(getString(R.string.bitrate_range_min, BITRATE_MBPS[0]));
        minLabel.setTextColor(0xFF6F86A4);
        minLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        rangeRow.addView(minLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView maxLabel = new TextView(this);
        maxLabel.setText(getString(R.string.bitrate_range_max, BITRATE_MBPS[BITRATE_MBPS.length - 1]));
        maxLabel.setTextColor(0xFF6F86A4);
        maxLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        rangeRow.addView(maxLabel);
        qualityCard.addView(rangeRow);

        bitrateHint = new TextView(this);
        bitrateHint.setTextColor(0xFF9FB6D2);
        bitrateHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        bitrateHint.setPadding(0, dp(4), 0, 0);
        qualityCard.addView(bitrateHint);
        bitrateSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (progress < 0) progress = 0;
                if (progress >= BITRATE_MBPS.length) progress = BITRATE_MBPS.length - 1;
                bitrateIdx = progress;
                updateBitrateUi();
                if (fromUser) saveQualityPrefs();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                saveQualityPrefs();
            }
        });

        qualityCard.addView(divider());

        LinearLayout gameRow = new LinearLayout(this);
        gameRow.setOrientation(LinearLayout.HORIZONTAL);
        gameRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout gameText = new LinearLayout(this);
        gameText.setOrientation(LinearLayout.VERTICAL);
        TextView gameTitle = new TextView(this);
        gameTitle.setText(R.string.game_mode_title);
        gameTitle.setTextColor(0xFFEAF1FA);
        gameTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        gameText.addView(gameTitle);
        TextView gameSub = new TextView(this);
        gameSub.setText(R.string.game_mode_sub);
        gameSub.setTextColor(0xFF7F96B3);
        gameSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        gameSub.setPadding(0, dp(2), 0, 0);
        gameText.addView(gameSub);
        gameRow.addView(gameText, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        gameModeSwitch = styledSwitch(new Switch(this));
        gameRow.addView(gameModeSwitch);
        qualityCard.addView(gameRow);
        gameModeSwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                saveQualityPrefs();
            }
        });
        root.addView(qualityCard);

        // ---- Screen scaling (receiver side, applied when casting) ----
        root.addView(microLabel(R.string.scale_section));
        LinearLayout scaleCard = card();
        LinearLayout scaleRow = new LinearLayout(this);
        scaleRow.setOrientation(LinearLayout.HORIZONTAL);
        phoneScaleChips = new TextView[3];
        int[] scaleLabels = {R.string.scale_fill, R.string.scale_fit, R.string.scale_stretch};
        for (int i = 0; i < 3; i++) {
            TextView chip = makeScaleChip(getString(scaleLabels[i]), i);
            phoneScaleChips[i] = chip;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = dp(8);
            scaleRow.addView(chip, lp);
        }
        scaleCard.addView(scaleRow);
        TextView scaleHint = new TextView(this);
        scaleHint.setText(R.string.scale_hint);
        scaleHint.setTextColor(0xFF9FB6D2);
        scaleHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        scaleHint.setLineSpacing(0, 1.15f);
        scaleHint.setPadding(0, dp(10), 0, 0);
        scaleCard.addView(scaleHint);
        root.addView(scaleCard);

        // ---- Start / Stop ----
        startButton = new Button(this);
        startButton.setText(R.string.start_button);
        startButton.setAllCaps(false);
        startButton.setTextColor(Color.WHITE);
        startButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        startButton.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable btnBg = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0xFF4F9DFF, 0xFF2563EB});
        btnBg.setCornerRadius(dp(16));
        startButton.setBackground(btnBg);
        startButton.setPadding(dp(18), dp(15), dp(18), dp(15));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(2);
        startButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onStartStopClicked();
            }
        });
        root.addView(startButton, blp);
        root.addView(makeUpdateButton(false));

        return scroll;
    }

    private void updateBitrateUi() {
        if (bitrateValue != null) {
            int mbps = BITRATE_MBPS[Math.max(0, Math.min(BITRATE_MBPS.length - 1, bitrateIdx))];
            bitrateValue.setText(getString(R.string.bitrate_value_format, mbps));
        }
        if (bitrateHint != null) {
            try {
                String[] hints = getResources().getStringArray(R.array.bitrate_hints);
                if (bitrateIdx >= 0 && bitrateIdx < hints.length) bitrateHint.setText(hints[bitrateIdx]);
            } catch (Throwable ignored) {
            }
        }
    }

    private void saveQualityPrefs() {
        if (prefs == null) return;
        int mbps = BITRATE_MBPS[Math.max(0, Math.min(BITRATE_MBPS.length - 1, bitrateIdx))];
        prefs.edit()
                .putInt("pref_bitrate_mbps", mbps)
                .putBoolean("pref_game_mode", gameModeSwitch != null && gameModeSwitch.isChecked())
                .apply();
    }

    private void updateAppPickerVisibility() {
        boolean show = appModeSwitch != null && appModeSwitch.isChecked();
        if (appPickerLabel != null) appPickerLabel.setVisibility(show ? View.VISIBLE : View.GONE);
        if (appSpinner != null) appSpinner.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private void loadInstalledApps() {
        appLabels.clear();
        appPackages.clear();
        try {
            PackageManager pm = getPackageManager();
            Intent main = new Intent(Intent.ACTION_MAIN, null);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> ris = pm.queryIntentActivities(main, 0);
            java.util.HashMap<String, String> best = new java.util.HashMap<>();
            for (ResolveInfo ri : ris) {
                if (ri.activityInfo == null) continue;
                String pkg = ri.activityInfo.packageName;
                if (pkg == null || pkg.equals(getPackageName())) continue;
                String label = pkg;
                try {
                    CharSequence cs = ri.loadLabel(pm);
                    if (cs != null && cs.toString().trim().length() > 0) label = cs.toString().trim();
                } catch (Throwable ignored) {
                }
                if (!best.containsKey(label)) best.put(label, pkg);
            }
            List<String> labels = new ArrayList<>(best.keySet());
            try {
                java.util.Collections.sort(labels, java.text.Collator.getInstance());
            } catch (Throwable ignored) {
            }
            for (String l : labels) {
                appLabels.add(l);
                appPackages.add(best.get(l));
            }
        } catch (Throwable ignored) {
        }
        if (appAdapter != null) appAdapter.notifyDataSetChanged();
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(12), dp(16), dp(12));
        c.setBackground(rounded(0xFF0D1B2E, 16, 0x1FFFFFFF));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        c.setLayoutParams(lp);
        return c;
    }


    private void setLocalStatus(String text) {
        localStatus = text;
        if (statusView != null) statusView.setText(text);
    }

    // ---------------------------------------------------------------------------------------------
    // Phone: discovery
    // ---------------------------------------------------------------------------------------------
    private void startDiscovery() {
        if (discoveryThread != null) return;
        discoveryThread = new HandlerThread("LeanMirrorDiscovery");
        discoveryThread.start();
        discoveryHandler = new Handler(discoveryThread.getLooper());
        discoveryHandler.post(discoverRunnable);
    }

    private void triggerDiscoveryNow() {
        if (discoveryHandler != null) {
            discoveryHandler.removeCallbacks(discoverRunnable);
            discoveryHandler.post(discoverRunnable);
        }
    }

    private final Runnable discoverRunnable = new Runnable() {
        @Override
        public void run() {
            if (!resumed || isTv) return;
            if (!MirrorService.running && !discovering) {
                discovering = true;
                try {
                    List<String[]> found = discoverOnce();
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            discovering = false;
                        }
                    });
                    final List<String[]> results = found;
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            publishDevices(results);
                        }
                    });
                } catch (Throwable t) {
                    discovering = false;
                }
            }
            if (discoveryHandler != null) discoveryHandler.postDelayed(this, 2200L);
        }
    };

    private List<String[]> discoverOnce() {
        List<String[]> results = new ArrayList<>();
        Set<String> seenHosts = new HashSet<>();
        byte[] msg = MirrorProto.DISCOVER_MSG.getBytes(StandardCharsets.UTF_8);
        List<DatagramSocket> sockets = new ArrayList<>();
        try {
            // One socket per local IPv4 interface (home Wi-Fi wlan0, phone hotspot ap0, ...). Binding
            // to the interface address forces the broadcast out of that interface even when the
            // phone's default network is 5G/cellular (5G router mode).
            try {
                List<NetworkInterface> ifs = Collections.list(NetworkInterface.getNetworkInterfaces());
                for (NetworkInterface nif : ifs) {
                    if (!nif.isUp() || nif.isLoopback()) continue;
                    for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                        if (!(ia.getAddress() instanceof Inet4Address)) continue;
                        Inet4Address local = (Inet4Address) ia.getAddress();
                        InetAddress bc = ia.getBroadcast();
                        if (local.isLoopbackAddress() || local.isLinkLocalAddress() || bc == null) continue;
                        DatagramSocket ds = null;
                        try {
                            ds = new DatagramSocket(new InetSocketAddress(local, 0));
                            ds.setBroadcast(true);
                            ds.setSoTimeout(100);
                            ds.send(new DatagramPacket(msg, msg.length, bc, MirrorProto.DISCOVERY_PORT));
                            sockets.add(ds);
                        } catch (Throwable t) {
                            if (ds != null) {
                                try {
                                    ds.close();
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    }
                }
            } catch (Throwable t) {
            }
            if (sockets.isEmpty()) {
                // Fallback: plain broadcast socket (no usable per-interface socket).
                try {
                    DatagramSocket ds = new DatagramSocket();
                    ds.setBroadcast(true);
                    ds.setSoTimeout(120);
                    ds.send(new DatagramPacket(msg, msg.length, InetAddress.getByName("255.255.255.255"),
                            MirrorProto.DISCOVERY_PORT));
                    sockets.add(ds);
                } catch (Throwable t) {
                }
            }
            long deadline = System.currentTimeMillis() + 900;
            byte[] buf = new byte[512];
            while (System.currentTimeMillis() < deadline && !sockets.isEmpty()) {
                for (DatagramSocket ds : sockets) {
                    try {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        ds.receive(p);
                        String reply = new String(p.getData(), p.getOffset(), p.getLength(), StandardCharsets.UTF_8).trim();
                        if (!reply.startsWith(MirrorProto.HERE_PREFIX)) continue;
                        String rest = reply.substring(MirrorProto.HERE_PREFIX.length());
                        String[] parts = rest.split(" ", 4);
                        String host = p.getAddress().getHostAddress();
                        String name = parts.length >= 4 ? parts[3] : "LeanMirror TV";
                        if (seenHosts.add(host)) results.add(new String[]{name, host});
                    } catch (SocketTimeoutException te) {
                        // try next interface socket
                    } catch (Throwable t) {
                        // transient receive error on one interface
                    }
                }
            }
        } catch (Throwable t) {
        } finally {
            for (DatagramSocket ds : sockets) {
                try {
                    ds.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return results;
    }

    private void publishDevices(List<String[]> results) {
        if (discoveryNote == null) return;
        long now = System.currentTimeMillis();
        boolean changed = false;
        for (String[] r : results) {
            String name = r[0];
            String host = r[1];
            deviceLastSeen.put(host, now);
            String label = name + "  \u2022  " + host;
            if (!deviceHosts.containsValue(host)) {
                deviceHosts.put(label, host);
                deviceLabels.add(label);
                changed = true;
            }
        }
        // Forget TVs not seen for a while (e.g., the TV moved from home Wi-Fi to the phone hotspot).
        java.util.Iterator<Map.Entry<String, String>> it = deviceHosts.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, String> e = it.next();
            Long seen = deviceLastSeen.get(e.getValue());
            if (seen == null || now - seen > 9000) {
                String host = e.getValue();
                it.remove();
                deviceLabels.remove(e.getKey());
                deviceLastSeen.remove(host);
                if (host.equals(selectedHost)) selectedHost = null;
                changed = true;
            }
        }
        if (changed) deviceAdapter.notifyDataSetChanged();
        if (deviceLabels.isEmpty()) {
            discoveryNote.setText(R.string.discovery_searching_hint);
        } else {
            discoveryNote.setText(getString(R.string.discovery_found, deviceLabels.size()));
            if (selectedHost == null) {
                String firstHost = deviceHosts.get(deviceLabels.get(0));
                selectedHost = firstHost;
                deviceSpinner.setSelection(0);
                if (ipEdit != null) ipEdit.setText(firstHost);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Phone: start / stop flow
    // ---------------------------------------------------------------------------------------------
    private void onStartStopClicked() {
        if (MirrorService.running) {
            Intent stop = new Intent(this, MirrorService.class).setAction(MirrorService.ACTION_STOP);
            startService(stop);
            setLocalStatus(getString(R.string.status_stopping));
            return;
        }
        String host = ipEdit != null && ipEdit.getText() != null ? ipEdit.getText().toString().trim() : "";
        if (host.isEmpty() && selectedHost != null) host = selectedHost;
        if (host.isEmpty()) {
            Toast.makeText(this, R.string.toast_pick_tv, Toast.LENGTH_LONG).show();
            return;
        }
        boolean appMode = appModeSwitch != null && appModeSwitch.isChecked();
        if (appMode) {
            int pos = appSpinner != null ? appSpinner.getSelectedItemPosition() : -1;
            if (pos < 0 || pos >= appPackages.size()) {
                Toast.makeText(this, R.string.toast_pick_app, Toast.LENGTH_LONG).show();
                return;
            }
            pendingAppPackage = appPackages.get(pos);
        } else {
            pendingAppPackage = null;
        }
        pendingHost = host;
        int idx = bitrateSeek != null ? bitrateSeek.getProgress() : DEFAULT_BITRATE_INDEX;
        if (idx < 0 || idx >= BITRATE_MBPS.length) idx = DEFAULT_BITRATE_INDEX;
        bitrateIdx = idx;
        pendingBitrateMbps = BITRATE_MBPS[idx];
        // Movie mode (high latency, synced) unless the user turned on Game mode.
        pendingHighLatency = !(gameModeSwitch != null && gameModeSwitch.isChecked());
        saveQualityPrefs();
        prefs.edit().putString("last_host", host).apply();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingStart = true;
            List<String> req = new ArrayList<>();
            req.add(Manifest.permission.RECORD_AUDIO);
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                req.add(Manifest.permission.POST_NOTIFICATIONS);
            }
            requestPermissions(req.toArray(new String[0]), REQ_PERMS);
            return;
        }
        maybeRequestNotificationThenStart();
    }

    private void maybeRequestNotificationThenStart() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            pendingStart = true;
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_PERMS + 1);
            return;
        }
        pendingAudio = true;
        requestProjection();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMS) {
            boolean audio = false;
            for (int i = 0; i < permissions.length; i++) {
                if (Manifest.permission.RECORD_AUDIO.equals(permissions[i])
                        && i < grantResults.length && grantResults[i] == PackageManager.PERMISSION_GRANTED) {
                    audio = true;
                }
            }
            pendingAudio = audio;
            if (!audio) {
                Toast.makeText(this, R.string.toast_audio_denied, Toast.LENGTH_LONG).show();
            }
            maybeRequestNotificationThenStart();
        } else if (requestCode == REQ_PERMS + 1) {
            pendingAudio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
            requestProjection();
        }
    }

    private void requestProjection() {
        try {
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            Intent capture;
            if (Build.VERSION.SDK_INT >= 34) {
                capture = mpm.createScreenCaptureIntent(
                        android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay());
            } else {
                capture = mpm.createScreenCaptureIntent();
            }
            startActivityForResult(capture, REQ_PROJECTION);
            setLocalStatus(getString(R.string.status_confirm_capture));
        } catch (Throwable t) {
            setLocalStatus(getString(R.string.status_capture_request_failed, String.valueOf(t.getMessage())));
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PROJECTION) return;
        if (resultCode != RESULT_OK || data == null || pendingHost == null) {
            setLocalStatus(getString(R.string.status_capture_denied));
            return;
        }
        try {
            Intent svc = new Intent(this, MirrorService.class)
                    .setAction(MirrorService.ACTION_START)
                    .putExtra(MirrorService.EXTRA_RESULT_CODE, resultCode)
                    .putExtra(MirrorService.EXTRA_RESULT_DATA, data)
                    .putExtra(MirrorService.EXTRA_HOST, pendingHost)
                    .putExtra(MirrorService.EXTRA_BITRATE_MBPS, pendingBitrateMbps)
                    .putExtra(MirrorService.EXTRA_HIGH_LATENCY, pendingHighLatency)
                    .putExtra(MirrorService.EXTRA_AUDIO, pendingAudio)
                    .putExtra(MirrorService.EXTRA_SCALE_MODE, scaleMode);
            startForegroundService(svc);
            setLocalStatus(getString(R.string.status_starting_to, pendingHost));
            Toast.makeText(this, R.string.toast_mirroring_started, Toast.LENGTH_LONG).show();
            if (pendingAppPackage != null) {
                final String pkg = pendingAppPackage;
                pendingAppPackage = null;
                try {
                    final Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                        mainHandler.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    startActivity(launch);
                                } catch (Throwable ignored) {
                                }
                            }
                        }, 650L);
                    }
                } catch (Throwable ignored) {
                }
            }
            mainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    updateRunningUi();
                }
            }, 600L);
        } catch (Throwable t) {
            setLocalStatus(getString(R.string.status_start_failed, String.valueOf(t.getMessage())));
        }
    }

    private final Runnable statusPoller = new Runnable() {
        @Override
        public void run() {
            if (!resumed || isTv) return;
            updateRunningUi();
            mainHandler.postDelayed(this, 500L);
        }
    };

    private void updateRunningUi() {
        boolean running = MirrorService.running;
        if (startButton != null) {
            startButton.setText(running ? R.string.stop_button : R.string.start_button);
        }
        if (statusDot != null) {
            GradientDrawable dot = new GradientDrawable();
            dot.setShape(GradientDrawable.OVAL);
            dot.setColor(running ? 0xFF4ADE80 : 0xFF6FA8FF);
            statusDot.setBackground(dot);
        }
        if (running) {
            String st = MirrorService.statusText;
            if (statusView != null) {
                statusView.setText(st == null || st.isEmpty()
                        ? getString(R.string.status_mirroring_to, MirrorService.targetHost) : st);
            }
        } else {
            String s = MirrorService.statusText;
            String idle = getString(R.string.status_idle);
            if (MirrorService.lastError && s != null && !s.equals(idle)) {
                localStatus = s;
            } else if (wasRunning) {
                localStatus = getString(R.string.status_mirroring_stopped);
            }
            if (statusView != null) statusView.setText(localStatus);
        }
        wasRunning = running;
    }

    // ---------------------------------------------------------------------------------------------
    // Phone 5G router (hotspot) control
    // ---------------------------------------------------------------------------------------------
    private void setHotspotUi(boolean on, HotspotClient.Status st, boolean helperOk) {
        updatingHotspotSwitch = true;
        if (hotspotSwitch != null) hotspotSwitch.setChecked(on);
        updatingHotspotSwitch = false;
        hotspotKeepAliveActive = on;
        mainHandler.removeCallbacks(hotspotKeepAlive);
        if (on) mainHandler.postDelayed(hotspotKeepAlive, 240000L);
        if (hotspotStatusView == null) return;
        if (!helperOk) {
            hotspotStatusView.setText(R.string.hotspot_needs_helper);
            hotspotStatusView.setTextColor(0xFFF5B85B);
        } else if (on && st != null) {
            if (st.ssid != null && st.pass != null && !st.pass.isEmpty()) {
                hotspotStatusView.setText(getString(R.string.hotspot_status_on_format, st.ssid, st.pass));
            } else if (st.ssid != null) {
                hotspotStatusView.setText(getString(R.string.hotspot_status_on_nopass_format, st.ssid));
            } else {
                hotspotStatusView.setText(R.string.hotspot_status_on);
            }
            hotspotStatusView.setTextColor(0xFF6EE7A8);
        } else {
            hotspotStatusView.setText(R.string.hotspot_status_off);
            hotspotStatusView.setTextColor(0xFF9FB6D2);
        }
    }

    /** Queries the helper for the real hotspot state (also picks up hotspot toggled outside the app). */
    private void refreshHotspotUi() {
        if (isTv || hotspotStatusView == null || hotspotBusy) return;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                final HotspotClient.Status st = HotspotClient.status(4500);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isTv || hotspotBusy) return;
                        if (st.error != null) setHotspotUi(false, null, false);
                        else setHotspotUi(st.on, st, true);
                    }
                });
            }
        }, "LeanMirrorHotspotRefresh");
        t.setDaemon(true);
        t.start();
    }

    private void onHotspotSwitchChanged(boolean on) {
        if (isTv || hotspotBusy) return;
        if (!on) {
            turnHotspotOff();
            return;
        }
        hotspotBusy = true;
        if (hotspotStatusView != null) {
            hotspotStatusView.setText(R.string.hotspot_starting);
            hotspotStatusView.setTextColor(0xFF9FB6D2);
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                HotspotClient.Status pre = HotspotClient.status(4500);
                if (pre.error != null || !pre.usable()) {
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            hotspotBusy = false;
                            setHotspotUi(false, null, false);
                            Toast.makeText(MainActivity.this, R.string.hotspot_needs_helper, Toast.LENGTH_LONG).show();
                        }
                    });
                    return;
                }
                // Tell reachable TVs to join this hotspot BEFORE enabling it; the TV retries until
                // the hotspot appears (works even if enabling it drops the phone's own Wi-Fi).
                final int notified = notifyTvsWifi(pre.ssid, pre.pass == null ? "" : pre.pass, 90);
                final HotspotClient.Status st = HotspotClient.enable(900, 16000);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        hotspotBusy = false;
                        if (st.error != null || !st.on) {
                            setHotspotUi(false, null, true);
                            if (hotspotStatusView != null) {
                                hotspotStatusView.setText(R.string.hotspot_error);
                                hotspotStatusView.setTextColor(0xFFF87171);
                            }
                            Toast.makeText(MainActivity.this, R.string.hotspot_error, Toast.LENGTH_LONG).show();
                            return;
                        }
                        setHotspotUi(true, st, true);
                        if (notified > 0) {
                            Toast.makeText(MainActivity.this, R.string.hotspot_tv_switching, Toast.LENGTH_LONG).show();
                        }
                        triggerDiscoveryNow();
                        mainHandler.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                triggerDiscoveryNow();
                            }
                        }, 6000L);
                    }
                });
            }
        }, "LeanMirrorHotspotOn");
        t.setDaemon(true);
        t.start();
    }

    private void turnHotspotOff() {
        hotspotBusy = true;
        hotspotKeepAliveActive = false;
        mainHandler.removeCallbacks(hotspotKeepAlive);
        if (hotspotStatusView != null) {
            hotspotStatusView.setText(R.string.hotspot_stopping);
            hotspotStatusView.setTextColor(0xFF9FB6D2);
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                // Send TVs back to their home Wi-Fi while the hotspot is still up.
                notifyTvsWifiHome();
                final HotspotClient.Status st = HotspotClient.disable(8000);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        hotspotBusy = false;
                        setHotspotUi(false, null, st.error == null);
                        triggerDiscoveryNow();
                    }
                });
            }
        }, "LeanMirrorHotspotOff");
        t.setDaemon(true);
        t.start();
    }

    /** Keeps the hotspot alive while the switch is on; auto-off after 15 min if the app dies. */
    private final Runnable hotspotKeepAlive = new Runnable() {
        @Override
        public void run() {
            if (isTv || !hotspotKeepAliveActive) return;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    final HotspotClient.Status st = HotspotClient.keepAlive(900);
                    if (!hotspotKeepAliveActive) return;
                    if (st.error != null || !st.on) {
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!hotspotBusy) setHotspotUi(false, null, st.error == null);
                            }
                        });
                        return;
                    }
                    mainHandler.postDelayed(hotspotKeepAlive, 240000L);
                }
            }, "LeanMirrorHotspotKeepAlive");
            t.setDaemon(true);
            t.start();
        }
    };

    private List<String> tvHostsForNotify() {
        List<String> hosts = new ArrayList<>();
        try {
            if (selectedHost != null && !selectedHost.isEmpty()) hosts.add(selectedHost);
            for (String h : deviceHosts.values()) {
                if (!hosts.contains(h)) hosts.add(h);
            }
            String last = prefs.getString("last_host", "");
            if (!last.isEmpty() && !hosts.contains(last)) hosts.add(last);
        } catch (Throwable ignored) {
        }
        return hosts;
    }

    /** Asks reachable TVs to join the phone hotspot (they retry until it appears). Returns count. */
    private int notifyTvsWifi(String ssid, String pass, int timeoutSec) {
        int ok = 0;
        for (String h : tvHostsForNotify()) {
            String path = "/wifi?ssid=" + urlEnc(ssid) + "&pass=" + urlEnc(pass) + "&timeout=" + timeoutSec;
            if (httpGet(h, path, 1300)) ok++;
        }
        return ok;
    }

    private void notifyTvsWifiHome() {
        for (String h : tvHostsForNotify()) {
            httpGet(h, "/wifi?home=1", 900);
        }
    }

    private static String urlEnc(String v) {
        try {
            return java.net.URLEncoder.encode(v == null ? "" : v, "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    private static boolean httpGet(String host, String path, int timeoutMs) {
        java.net.HttpURLConnection c = null;
        try {
            java.net.URL u = new java.net.URL("http://" + host + ":" + MirrorProto.HTTP_PORT + path);
            c = (java.net.HttpURLConnection) u.openConnection();
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            int code = c.getResponseCode();
            return code >= 200 && code < 300;
        } catch (Throwable ignored) {
            return false;
        } finally {
            try {
                if (c != null) c.disconnect();
            } catch (Throwable ignored) {
            }
        }
    }

    // =============================================================================================
    // TV RECEIVER TAB
    // =============================================================================================
    private void buildTvLayout() {
        wifiManager = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        receiverName = prefs.getString("receiver_name", "H96 Max TV");
        scaleMode = prefs.getInt("mirror_scale_v3", SCALE_FILL);
        if (scaleMode < 0 || scaleMode > 2) scaleMode = SCALE_FILL;
        localIp = findLocalIp();

        rootFrame = new TvRootLayout(this);
        rootFrame.setBackgroundColor(Color.BLACK);

        // ---- Receber tab: GL video surface + waiting overlay + toast ----
        tvPane = new FrameLayout(this);
        tvPane.setBackgroundColor(Color.BLACK);
        tvPane.setClipChildren(true);
        tvPane.setFocusable(true);
        tvPane.setFocusableInTouchMode(true);

        surfaceView = new SurfaceView(this);
        FrameLayout.LayoutParams svLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER);
        surfaceView.setLayoutParams(svLp);
        surfaceView.getHolder().setFormat(PixelFormat.OPAQUE);
        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                // surfaceChanged() follows immediately with the real size.
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                viewW = width;
                viewH = height;
                outputSurface = holder.getSurface();
                outputW = width;
                outputH = height;
                attachOutputSurface();
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                outputSurface = null;
                ReceiverService rs = ReceiverService.getInstance();
                if (rs != null) rs.setOutputSurface(null, 0, 0);
            }
        });
        tvPane.addView(surfaceView);

        overlay = new MirrorOverlayView(this);
        tvPane.addView(overlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        toastView = new TextView(this);
        toastView.setTextColor(Color.WHITE);
        toastView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        toastView.setTypeface(Typeface.DEFAULT_BOLD);
        toastView.setPadding(42, 18, 42, 18);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF212294A);
        bg.setCornerRadius(48f);
        bg.setStroke(2, 0x44FFFFFF);
        toastView.setBackground(bg);
        toastView.setVisibility(View.GONE);
        FrameLayout.LayoutParams tl = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        tl.bottomMargin = 54;
        tvPane.addView(toastView, tl);
        rootFrame.addView(tvPane, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // ---- Transmitir tab on the TV: all receiver options (screen scaling) ----
        tvCastPane = buildTvCastPane();
        tvCastPane.setVisibility(View.GONE);
        rootFrame.addView(tvCastPane, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // ---- floating tab chips (top center; hidden while casting) ----
        for (TextView t : new TextView[]{tabTv, tabPhone}) {
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            t.setPadding(dp(16), dp(7), dp(16), dp(7));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(4);
            lp.rightMargin = dp(4);
            t.setLayoutParams(lp);
        }
        FrameLayout.LayoutParams tabsLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        tabsLp.topMargin = dp(10);
        rootFrame.addView(tabsRow, tabsLp);

        setContentView(rootFrame);
        refreshOverlay();
        updateScaleChipStyles();
    }

    /** Transmitir tab on the TV: screen scaling options + how receiving works. */
    private View buildTvCastPane() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(0xFF061222);
        sv.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(120), dp(62), dp(120), dp(40));
        sv.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText(R.string.tab_phone);
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText(R.string.tv_cast_sub);
        sub.setTextColor(0xFF9FB6D2);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        sub.setPadding(0, dp(4), 0, 0);
        root.addView(sub);

        root.addView(microLabel(R.string.scale_section));
        LinearLayout card = card();
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        tvScaleChips = new TextView[3];
        int[] labels = {R.string.scale_fill, R.string.scale_fit, R.string.scale_stretch};
        for (int i = 0; i < 3; i++) {
            TextView chip = makeScaleChip(getString(labels[i]), i);
            tvScaleChips[i] = chip;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = dp(10);
            row.addView(chip, lp);
        }
        card.addView(row);
        TextView hint = new TextView(this);
        hint.setText(R.string.scale_hint);
        hint.setTextColor(0xFF9FB6D2);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        hint.setLineSpacing(0, 1.2f);
        hint.setPadding(0, dp(12), 0, 0);
        card.addView(hint);
        root.addView(card);

        LinearLayout info = card();
        info.setPadding(dp(18), dp(14), dp(18), dp(14));
        TextView it = new TextView(this);
        it.setText(R.string.tv_cast_info_title);
        it.setTextColor(0xFFEAF1FA);
        it.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        it.setTypeface(Typeface.DEFAULT_BOLD);
        info.addView(it);
        TextView ib = new TextView(this);
        ib.setText(R.string.tv_cast_info_body);
        ib.setTextColor(0xFF9FB6D2);
        ib.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        ib.setLineSpacing(0, 1.2f);
        ib.setPadding(0, dp(4), 0, 0);
        info.addView(ib);
        root.addView(info);
        root.addView(makeUpdateButton(true));
        return sv;
    }

    /** Attaches the visible SurfaceView to the always-on receiver engine when both exist. */
    private void attachOutputSurface() {
        ReceiverService rs = ReceiverService.getInstance();
        if (rs != null && outputSurface != null && outputSurface.isValid()) {
            rs.setOutputSurface(outputSurface, outputW, outputH);
        }
    }

    /** Pulls the current receiver state from ReceiverService into this Activity's UI. */
    private void syncReceiverState() {
        ReceiverService rs = ReceiverService.getInstance();
        if (rs == null) return;
        boundReceiver = rs;
        server = rs.getServer();
        videoW = rs.getVideoW();
        videoH = rs.getVideoH();
        applyReceiverScale(rs.getScaleMode(), rs.getScaleX(), rs.getScaleY());
        boolean st = rs.isStreaming();
        if (overlay != null) {
            overlay.setStreaming(st);
            overlay.setVisibility(st ? View.GONE : View.VISIBLE);
        }
        if (streaming != st) {
            onMirrorState(st, st ? "Connected" : "idle");
        } else {
            if (tabsRow != null) tabsRow.setVisibility(st ? View.GONE : View.VISIBLE);
            refreshOverlay();
        }
        attachOutputSurface();
    }

    private void applyReceiverScale(int mode, float sx, float sy) {
        scaleMode = mode;
        curScaleX = sx;
        curScaleY = sy;
        updateScaleChipStyles();
    }

    private final ReceiverService.UiListener tvUiListener = new ReceiverService.UiListener() {
        @Override
        public void onReceiverState(boolean nowStreaming, String message) {
            onMirrorState(nowStreaming, message);
        }

        @Override
        public void onReceiverVideoSize(int width, int height) {
            onMirrorVideoSize(width, height);
        }

        @Override
        public void onReceiverScaleChanged(int mode, float sx, float sy) {
            applyReceiverScale(mode, sx, sy);
        }
    };

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!resumed || !isTv) return;
            ReceiverService cur = ReceiverService.getInstance();
            if (cur != null && cur != boundReceiver) {
                syncReceiverState(); // service (re)started after the Activity: attach now
            }
            if (!streaming) {
                String ip = findLocalIp();
                if ((ip == null) != (localIp == null) || (ip != null && !ip.equals(localIp))) {
                    localIp = ip;
                    refreshOverlay();
                }
            }
            mainHandler.postDelayed(this, 1000L);
        }
    };

    private final BroadcastReceiver wifiReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            localIp = findLocalIp();
            refreshOverlay();
        }
    };

    private void suppressBackgroundHogs() {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am == null) return;
            am.killBackgroundProcesses("com.estrongs.android.pop");
            am.killBackgroundProcesses("com.android.vending");
        } catch (Throwable ignored) {
        }
    }

    private String findLocalIp() {
        try {
            List<NetworkInterface> ifs = Collections.list(NetworkInterface.getNetworkInterfaces());
            String fallback = null;
            for (NetworkInterface nif : ifs) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String ip = addr.getHostAddress();
                        if (nif.getName().startsWith("wlan") || nif.getName().startsWith("eth")) return ip;
                        if (fallback == null) fallback = ip;
                    }
                }
            }
            return fallback;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void refreshOverlay() {
        if (overlay == null || streaming) return;
        overlay.setReceiverName(receiverName);
        overlay.setInfo(localIp);
    }

    // ---- receiver events (main thread, forwarded by ReceiverService.UiListener) ----
    public void onMirrorState(boolean nowStreaming, String message) {
        streaming = nowStreaming;
        if (overlay != null) {
            overlay.setStreaming(nowStreaming);
            overlay.setVisibility(nowStreaming ? View.GONE : View.VISIBLE);
        }
        if (isTv) {
            if (nowStreaming) {
                // Both sides start each session with the cursor at the screen center.
                cursorU = 0.5f;
                cursorV = 0.5f;
                lastHoverHandledTime = -1L;
                lastClickHandledTime = -1L;
            }
            mouseButtonDown = false;
            mouseDragging = false;
            okHeld = false;
            okDragging = false;
            if (tabsRow != null) tabsRow.setVisibility(nowStreaming ? View.GONE : View.VISIBLE);
            if (nowStreaming) {
                rotateHintShown = false;
                if (currentTab == TAB_TV && tvPane != null) tvPane.requestFocus();
                showToast(getString(R.string.mirror_connected_hint, scaleName(scaleMode)), 4200);
            } else {
                if (currentTab == TAB_TV && tvPane != null) tvPane.requestFocus();
                refreshOverlay();
                maybeAutoCheckUpdates();
            }
        }
    }

    public void onMirrorVideoSize(int width, int height) {
        if (width > 0 && height > 0) {
            videoW = width;
            videoH = height;
            ReceiverService rs = ReceiverService.getInstance();
            if (rs != null) {
                curScaleX = rs.getScaleX();
                curScaleY = rs.getScaleY();
            }
            if (streaming && !rotateHintShown && width < height) {
                rotateHintShown = true;
                showToast(getString(R.string.mirror_rotate_hint), 3200);
            }
        }
    }

    private String scaleName(int mode) {
        switch (mode) {
            case SCALE_FIT:
                return getString(R.string.scale_fit);
            case SCALE_STRETCH:
                return getString(R.string.scale_stretch);
            case SCALE_FILL:
            default:
                return getString(R.string.scale_fill);
        }
    }

    private void showToast(String text, long durationMs) {
        if (toastView == null) return;
        toastView.setText(text);
        toastView.setVisibility(View.VISIBLE);
        toastView.setAlpha(1f);
        mainHandler.removeCallbacks(hideToastRunnable);
        mainHandler.postDelayed(hideToastRunnable, durationMs);
    }

    private final Runnable hideToastRunnable = new Runnable() {
        @Override
        public void run() {
            if (toastView != null) toastView.setVisibility(View.GONE);
        }
    };

    /**
     * While casting, the remote volume keys control the TV box output (the phone is kept muted by
     * the audio helper). Falls back to the phone volume only if the box volume is fixed.
     */
    private void adjustTvVolume(int direction) {
        try {
            if (audioManager == null) audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (audioManager != null && !audioManager.isVolumeFixed()) {
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0);
                int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                int pct = max > 0 ? Math.round(cur * 100f / max) : 0;
                showToast(getString(R.string.tv_volume_toast, pct), 1300);
            } else if (server != null) {
                server.sendControlVolume(direction == AudioManager.ADJUST_RAISE ? 1
                        : (direction == AudioManager.ADJUST_LOWER ? -1 : 0));
            }
        } catch (Throwable t) {
        }
    }

    /** Volume key pressed: adjust once now and keep repeating while the key stays held. */
    private void startVolumeHold(int keyCode, int direction) {
        volumeHoldKey = keyCode;
        volumeHoldDir = direction;
        mainHandler.removeCallbacks(volumeRepeater);
        adjustTvVolume(direction);
        mainHandler.postDelayed(volumeRepeater, VOLUME_HOLD_DELAY_MS);
    }

    private void stopVolumeHold() {
        volumeHoldKey = 0;
        volumeHoldDir = 0;
        mainHandler.removeCallbacks(volumeRepeater);
    }

    // ---- remote keys on the TV ----
    private static boolean isOkKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER || keyCode == KeyEvent.KEYCODE_BUTTON_A;
    }

    private boolean isMediaKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_STOP:
            case KeyEvent.KEYCODE_MEDIA_NEXT:
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                return true;
            default:
                return false;
        }
    }

    private boolean isTabFocused() {
        View f = getCurrentFocus();
        return f == tabTv || f == tabPhone;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (isTv) {
            int kc = event.getKeyCode();
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                // Raw key trace (before focus/view handling) so any remote's keys can be mapped.
            }
            if (streaming && kc != KeyEvent.KEYCODE_HOME && kc != KeyEvent.KEYCODE_POWER) {
                // While casting every remote key is a phone control key, handled here before any
                // view can consume it (focus/tab state can never block the remote).
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    handleCastingKeyDown(kc, event);
                } else if (event.getAction() == KeyEvent.ACTION_UP) {
                    handleCastingKeyUp(kc, event);
                }
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent ev) {
        if (handleTvPointerMotion(ev)) return true;
        return super.dispatchGenericMotionEvent(ev);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (handleTvPointerClick(ev)) return true;
        return super.dispatchTouchEvent(ev);
    }

    /** Air-mouse / mouse pointer while casting: the pointer position drives the phone cursor. */
    private boolean handleTvPointerMotion(MotionEvent ev) {
        if (!isTv || !streaming || server == null) return false;
        if ((ev.getSource() & InputDevice.SOURCE_MOUSE) != InputDevice.SOURCE_MOUSE) return false;
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_HOVER_MOVE || action == MotionEvent.ACTION_MOVE) {
            if (ev.getEventTime() == lastHoverHandledTime) return true; // already seen via other route
            lastHoverHandledTime = ev.getEventTime();
            if (okHeld && !mouseButtonDown) {
                handleOkHoldMotion(ev.getX(), ev.getY());
            } else {
                pointerToCursor(ev.getX(), ev.getY());
            }
            return true;
        }
        if (action == MotionEvent.ACTION_SCROLL) return true; // swallow wheel while casting
        return action == MotionEvent.ACTION_HOVER_ENTER || action == MotionEvent.ACTION_HOVER_EXIT;
    }

    /**
     * Mouse while casting: left click = tap, left click + move = click-and-drag, right click =
     * phone Back. The TV box's own pointer shows where the cursor is; nothing is drawn on top.
     */
    private boolean handleTvPointerClick(MotionEvent ev) {
        if (!isTv || !streaming || server == null) return false;
        if ((ev.getSource() & InputDevice.SOURCE_MOUSE) != InputDevice.SOURCE_MOUSE) return false;
        int action = ev.getActionMasked();
        float x = ev.getX(), y = ev.getY();
        if (action == MotionEvent.ACTION_DOWN) {
            if (ev.getEventTime() == lastClickHandledTime) return true; // already seen via other route
            lastClickHandledTime = ev.getEventTime();
            int button = ev.getButtonState();
            if ((button & MotionEvent.BUTTON_SECONDARY) != 0) {
                server.sendControlBack();
                mouseButtonDown = false;
                mouseDragging = false;
            } else if ((button & MotionEvent.BUTTON_PRIMARY) != 0 || button == 0) {
                mouseButtonDown = true;
                mouseDragging = false;
                mouseDownX = x;
                mouseDownY = y;
                mouseDownU = pointerU(x);
                mouseDownV = pointerV(y);
                mouseDownInVideo = pointerInsideVideo(x, y);
            }
            return true;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            if (!mouseButtonDown) return true;
            if (!mouseDragging) {
                float slop = 10f * getResources().getDisplayMetrics().density;
                if (mouseDownInVideo && Math.hypot(x - mouseDownX, y - mouseDownY) > slop) {
                    mouseDragging = true;
                    cursorU = mouseDownU;
                    cursorV = mouseDownV;
                    server.sendControlDragStart(mouseDownU, mouseDownV);
                    float u = pointerU(x), v = pointerV(y);
                    cursorU = u;
                    cursorV = v;
                    server.sendControlDragMove(u, v);
                }
            } else {
                float u = pointerU(x), v = pointerV(y);
                cursorU = u;
                cursorV = v;
                server.sendControlDragMove(u, v);
            }
            return true;
        }
        if (action == MotionEvent.ACTION_UP) {
            if (!mouseButtonDown) return true;
            if (mouseDragging) {
                float u = pointerU(x), v = pointerV(y);
                cursorU = u;
                cursorV = v;
                server.sendControlDragEnd(u, v);
            } else if (mouseDownInVideo) {
                float u = pointerU(x), v = pointerV(y);
                cursorU = u;
                cursorV = v;
                server.sendControlTapAt(u, v);
            }
            mouseButtonDown = false;
            mouseDragging = false;
            return true;
        }
        if (action == MotionEvent.ACTION_CANCEL) {
            if (mouseDragging && server != null) {
                server.sendControlDragEnd(cursorU, cursorV);
            }
            mouseButtonDown = false;
            mouseDragging = false;
            return true;
        }
        return action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP;
    }

    /** TV pointer x -> phone screen u (0..1) through the displayed video quad. */
    private float pointerU(float x) {
        float rw = viewW > 0 ? viewW : 1920;
        float qw = rw * curScaleX;
        if (qw <= 0f) return 0.5f;
        return clamp01(0.5f + (x - rw / 2f) / qw);
    }

    /** TV pointer y -> phone screen v (0..1) through the displayed video quad. */
    private float pointerV(float y) {
        float rh = viewH > 0 ? viewH : 1080;
        float qh = rh * curScaleY;
        if (qh <= 0f) return 0.5f;
        return clamp01(0.5f + (y - rh / 2f) / qh);
    }

    /** View pixel position of the phone cursor (for measuring drag slop on the TV screen). */
    private float cursorToViewX(float u) {
        float rw = viewW > 0 ? viewW : 1920;
        return rw / 2f + (u - 0.5f) * rw * curScaleX;
    }

    private float cursorToViewY(float v) {
        float rh = viewH > 0 ? viewH : 1080;
        return rh / 2f + (v - 0.5f) * rh * curScaleY;
    }

    /** Pointer moved while OK/Enter is held: small moves hover, a drag past slop starts a drag. */
    private void handleOkHoldMotion(float x, float y) {
        if (server == null) return;
        if (okDragging) {
            float u = pointerU(x), v = pointerV(y);
            cursorU = u;
            cursorV = v;
            server.sendControlDragMove(u, v);
            return;
        }
        float slop = 10f * getResources().getDisplayMetrics().density;
        if (pointerInsideVideo(x, y) && Math.hypot(x - okDownX, y - okDownY) > slop) {
            okDragging = true;
            cursorU = okDownU;
            cursorV = okDownV;
            server.sendControlDragStart(okDownU, okDownV);
            float u = pointerU(x), v = pointerV(y);
            cursorU = u;
            cursorV = v;
            server.sendControlDragMove(u, v);
        } else {
            pointerToCursor(x, y);
        }
    }

    /** OK/Enter released: finish an OK-drag, otherwise tap / IME Enter at the cursor. */
    private void handleCastingKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (keyCode == volumeHoldKey) stopVolumeHold();
            return;
        }
        if (!isOkKey(keyCode)) return;
        if (!okHeld) return;
        okHeld = false;
        if (server == null) {
            okDragging = false;
            return;
        }
        if (okDragging) {
            okDragging = false;
            server.sendControlDragEnd(cursorU, cursorV);
        } else {
            server.sendControlConfirm(cursorU, cursorV);
        }
    }

    /** Hover: moves the phone cursor to the TV box pointer position (box pointer stays visible). */
    private void pointerToCursor(float x, float y) {
        float u = pointerU(x), v = pointerV(y);
        int qu = Math.round(u * 65535f);
        int qv = Math.round(v * 65535f);
        float nu = qu / 65535f, nv = qv / 65535f;
        int du = Math.round((nu - cursorU) * 10000f);
        int dv = Math.round((nv - cursorV) * 10000f);
        cursorU = nu;
        cursorV = nv;
        if ((du != 0 || dv != 0) && server != null) {
            server.sendControlPointer(du / 10000f, dv / 10000f);
        }
    }

    private boolean pointerInsideVideo(float x, float y) {
        float rw = viewW > 0 ? viewW : 1920;
        float rh = viewH > 0 ? viewH : 1080;
        float qw = rw * curScaleX, qh = rh * curScaleY;
        float left = Math.max(0f, rw / 2f - qw / 2f), right = Math.min(rw, rw / 2f + qw / 2f);
        float top = Math.max(0f, rh / 2f - qh / 2f), bottom = Math.min(rh, rh / 2f + qh / 2f);
        return x >= left && x <= right && y >= top && y <= bottom;
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private void moveTvCursor(int dx, int dy) {
        cursorU = clamp01(cursorU + dx / 16f);
        cursorV = clamp01(cursorV + dy / 12f);
        if (server != null) server.sendControlMove(dx, dy);
    }

    /** Remote keys while casting: cursor movement, OK/Enter, Back, volume, media keys, QWERTY. */
    private void handleCastingKeyDown(int keyCode, KeyEvent event) {
        if (server == null) return;
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_UP:
                moveTvCursor(0, -1);
                return;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                moveTvCursor(0, 1);
                return;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                moveTvCursor(-1, 0);
                return;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                moveTvCursor(1, 0);
                return;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_BUTTON_A:
                // OK / Enter: confirm on release (tap, or IME Enter over a text field). Holding it
                // while moving the pointer drags instead. On this remote the QWERTY Enter key maps
                // to DPAD_CENTER, same as the OK button.
                if (event.getRepeatCount() == 0 && !okHeld) {
                    okHeld = true;
                    okDragging = false;
                    okDownU = cursorU;
                    okDownV = cursorV;
                    okDownX = cursorToViewX(okDownU);
                    okDownY = cursorToViewY(okDownV);
                }
                return;
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_ESCAPE:
            case KeyEvent.KEYCODE_BUTTON_B:
                if (event.getRepeatCount() == 0) server.sendControlBack();
                return;
            case KeyEvent.KEYCODE_VOLUME_UP:
                if (event.getRepeatCount() == 0) startVolumeHold(keyCode, AudioManager.ADJUST_RAISE);
                return;
            case KeyEvent.KEYCODE_VOLUME_DOWN:
                if (event.getRepeatCount() == 0) startVolumeHold(keyCode, AudioManager.ADJUST_LOWER);
                return;
            case KeyEvent.KEYCODE_VOLUME_MUTE:
                if (event.getRepeatCount() == 0) adjustTvVolume(AudioManager.ADJUST_TOGGLE_MUTE);
                return;
            case KeyEvent.KEYCODE_DEL:
                // Backspace on the QWERTY side (key repeat deletes several characters).
                server.sendControlText("\b");
                return;
            default:
                break;
        }
        if (isMediaKey(keyCode)) {
            if (event.getRepeatCount() == 0) server.sendControlMedia(keyCode);
            return;
        }
        // QWERTY keyboard: forward the typed character (letters, digits, punctuation, space).
        int meta = event.getMetaState();
        if ((meta & KeyEvent.META_META_ON) != 0) return;
        boolean ctrl = (meta & KeyEvent.META_CTRL_ON) != 0;
        boolean alt = (meta & KeyEvent.META_ALT_ON) != 0;
        if (ctrl && !alt) return; // Ctrl shortcuts are not typed as text
        int unicode = event.getUnicodeChar(meta);
        if (unicode >= 32 && unicode != 127) {
            server.sendControlText(new String(Character.toChars(unicode)));
        }
    }

    /** Root container: catches air-mouse hover/click events before any child view sees them. */
    private final class TvRootLayout extends FrameLayout {
        TvRootLayout(Context c) {
            super(c);
        }

        @Override
        public boolean dispatchGenericMotionEvent(MotionEvent ev) {
            if (handleTvPointerMotion(ev)) return true;
            return super.dispatchGenericMotionEvent(ev);
        }

        @Override
        public boolean dispatchHoverEvent(MotionEvent ev) {
            if (handleTvPointerMotion(ev)) return true;
            return super.dispatchHoverEvent(ev);
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent ev) {
            if (handleTvPointerClick(ev)) return true;
            return super.dispatchTouchEvent(ev);
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (!isTv) return super.onKeyDown(keyCode, event);
        if (keyCode == KeyEvent.KEYCODE_HOME || keyCode == KeyEvent.KEYCODE_POWER) {
            // Never swallow system keys: HOME must always reach Android so it launches LeanHome.
            return super.onKeyDown(keyCode, event);
        }
        if (streaming) return super.onKeyDown(keyCode, event); // casting keys handled in dispatchKeyEvent
        if (isTabFocused()) return super.onKeyDown(keyCode, event);

        if (currentTab == TAB_PHONE) {
            // Transmitir tab: focus lives on the scaling chips; native focus navigation handles keys.
            if (isScaleChipFocused()) return super.onKeyDown(keyCode, event);
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                focusActiveContent();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                if (tabPhone != null) tabPhone.requestFocus();
                return true;
            }
            return super.onKeyDown(keyCode, event);
        }

        // Receber tab, idle (waiting for the phone). Options live in the Transmitir tab.
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            if (tabsRow != null && tabsRow.getVisibility() == View.VISIBLE && tabTv != null) tabTv.requestFocus();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (!isTv) return super.onKeyUp(keyCode, event);
        if (keyCode == KeyEvent.KEYCODE_HOME || keyCode == KeyEvent.KEYCODE_POWER) {
            return super.onKeyUp(keyCode, event);
        }
        if (isTabFocused()) return super.onKeyUp(keyCode, event);
        if (currentTab == TAB_PHONE) {
            if (isOkKey(keyCode) || keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                    || keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) return true;
            return super.onKeyUp(keyCode, event);
        }
        if (streaming) return true;
        if (isOkKey(keyCode) || keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_DPAD_UP
                || keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) return true;
        return super.onKeyUp(keyCode, event);
    }

    @Override
    public void onBackPressed() {
        if (!isTv) {
            super.onBackPressed();
            return;
        }
        if (isTabFocused() && currentTab == TAB_PHONE) {
            selectTab(TAB_TV, true);
            return;
        }
        if (currentTab == TAB_PHONE) {
            selectTab(TAB_TV, true);
            return;
        }
        if (streaming && server != null) {
            server.sendControlBack();
            return;
        }
        super.onBackPressed();
    }

    // ---------------------------------------------------------------------------------------------
    // OTA updates (GitHub Releases, same release contract as RTA 31 / Universal EQ)
    // ---------------------------------------------------------------------------------------------

    private TextView makeUpdateButton(boolean tvStyle) {
        final TextView b = new TextView(this);
        b.setText(R.string.update_check);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, tvStyle ? 14 : 13);
        b.setGravity(Gravity.CENTER);
        b.setClickable(true);
        b.setFocusable(true);
        b.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (tvStyle) {
            lp.topMargin = dp(18);
            b.setTextColor(0xFFEAF1FA);
            b.setTypeface(Typeface.DEFAULT_BOLD);
            b.setBackground(rounded(0xFF18324F, 10, 0x22FFFFFF));
            b.setOnFocusChangeListener(new View.OnFocusChangeListener() {
                @Override
                public void onFocusChange(View v, boolean hasFocus) {
                    v.setBackground(rounded(hasFocus ? 0xFF254B78 : 0xFF18324F, 10,
                            hasFocus ? 0x88FFFFFF : 0x22FFFFFF));
                }
            });
        } else {
            lp.topMargin = dp(8);
            b.setTextColor(0xFF9FB6D2);
        }
        b.setLayoutParams(lp);
        b.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                maybeCheckUpdates(true);
            }
        });
        return b;
    }

    /** Silent launch check, once per Activity session; skipped while a cast is active. */
    private void maybeAutoCheckUpdates() {
        if (autoUpdateChecked || streaming || isFinishing() || updateDialog != null) return;
        autoUpdateChecked = true;
        maybeCheckUpdates(false);
    }

    private void maybeCheckUpdates(final boolean manual) {
        if (updateChecking) return;
        if (manual) Toast.makeText(this, R.string.update_checking, Toast.LENGTH_SHORT).show();
        final long dismissed = prefs != null ? prefs.getLong("updateDismissedVersion", 0L) : 0L;
        updateChecking = true;
        final Context appCtx = getApplicationContext();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                OtaUpdater.UpdateInfo info = null;
                String failure = null;
                try {
                    info = new OtaUpdater(appCtx).findUpdate();
                } catch (Throwable e) {
                    failure = e.getMessage() != null ? e.getMessage() : e.toString();
                }
                final OtaUpdater.UpdateInfo found = info;
                final String error = failure;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        updateChecking = false;
                        if (isFinishing() || isDestroyed()) return;
                        if (found != null && (manual || found.versionCode > dismissed)) {
                            showUpdatePrompt(found);
                        } else if (manual) {
                            if (error != null) {
                                Toast.makeText(MainActivity.this,
                                        getString(R.string.update_check_failed, error), Toast.LENGTH_LONG).show();
                            } else {
                                Toast.makeText(MainActivity.this,
                                        getString(R.string.update_up_to_date, OtaUpdater.installedVersionName(appCtx)),
                                        Toast.LENGTH_SHORT).show();
                            }
                        }
                    }
                });
            }
        }, "LeanMirrorOta");
        t.setDaemon(true);
        t.start();
    }

    private void showUpdatePrompt(final OtaUpdater.UpdateInfo info) {
        if (isFinishing() || updateDialog != null) return;
        String notes = info.notes != null && !info.notes.trim().isEmpty()
                ? info.notes.trim() : getString(R.string.update_notes_fallback);
        String message = getString(R.string.update_version, info.versionName) + "\n\n" + notes
                + "\n\n" + getString(R.string.update_prompt);
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(R.string.update_title)
                .setMessage(message)
                .setPositiveButton(R.string.update_now, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        startUpdateDownload(info);
                    }
                })
                .setNegativeButton(R.string.update_later, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (prefs != null) {
                            prefs.edit().putLong("updateDismissedVersion", info.versionCode).apply();
                        }
                    }
                });
        AlertDialog d = b.create();
        d.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                if (updateDialog == dialog) updateDialog = null;
            }
        });
        updateDialog = d;
        d.show();
    }

    private void startUpdateDownload(final OtaUpdater.UpdateInfo info) {
        if (isFinishing()) return;
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(22);
        box.setPadding(pad, dp(10), pad, dp(6));
        final TextView status = new TextView(this);
        status.setText(getString(R.string.update_downloading, 0));
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        box.addView(status);
        final ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setIndeterminate(false);
        bar.setProgress(0);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(14);
        box.addView(bar, blp);

        final AlertDialog progress = new AlertDialog.Builder(this)
                .setTitle(R.string.update_title)
                .setView(box)
                .setCancelable(false)
                .create();
        progress.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                if (updateDialog == dialog) updateDialog = null;
            }
        });
        updateDialog = progress;
        progress.show();

        final Context appCtx = getApplicationContext();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                final OtaUpdater updater = new OtaUpdater(appCtx);
                try {
                    File file = updater.download(info, new OtaUpdater.ProgressListener() {
                        @Override
                        public void onProgress(final int percent) {
                            mainHandler.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (updateDialog != progress) return;
                                    if (percent >= 0) {
                                        bar.setIndeterminate(false);
                                        bar.setProgress(percent);
                                        status.setText(getString(R.string.update_downloading, percent));
                                    } else {
                                        bar.setIndeterminate(true);
                                        status.setText(R.string.update_verifying);
                                    }
                                }
                            });
                        }
                    });
                    final File apk = file;
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isFinishing() || isDestroyed()) return;
                            if (updateDialog == progress) {
                                updateDialog = null;
                                progress.dismiss();
                            }
                            try {
                                updater.install(apk);
                            } catch (OtaUpdater.InstallPermissionRequired e) {
                                showInstallPermission();
                            } catch (Throwable e) {
                                showUpdateError(String.valueOf(e.getMessage()));
                            }
                        }
                    });
                } catch (final Throwable e) {
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isFinishing() || isDestroyed()) return;
                            if (updateDialog == progress) {
                                updateDialog = null;
                                progress.dismiss();
                            }
                            showUpdateError(e.getMessage() != null ? e.getMessage() : e.toString());
                        }
                    });
                }
            }
        }, "LeanMirrorOtaDownload");
        t.setDaemon(true);
        t.start();
    }

    private void showInstallPermission() {
        if (isFinishing() || updateDialog != null) return;
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle(R.string.update_title)
                .setMessage(R.string.update_permission)
                .setPositiveButton(R.string.update_settings, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        try {
                            new OtaUpdater(getApplicationContext()).openInstallSettings();
                        } catch (Throwable ignored) {
                        }
                    }
                })
                .setNegativeButton(R.string.update_later, null)
                .create();
        d.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                if (updateDialog == dialog) updateDialog = null;
            }
        });
        updateDialog = d;
        d.show();
    }

    private void showUpdateError(String message) {
        if (isFinishing() || updateDialog != null) return;
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle(R.string.update_title)
                .setMessage(getString(R.string.update_error, message == null ? "" : message))
                .setPositiveButton(android.R.string.ok, null)
                .create();
        d.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                if (updateDialog == dialog) updateDialog = null;
            }
        });
        updateDialog = d;
        d.show();
    }
}
