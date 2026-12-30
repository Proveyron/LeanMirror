package com.leanhome.mirror;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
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
import android.graphics.drawable.StateListDrawable;
import android.media.AudioManager;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputFilter;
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
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.leanhome.mirror.tv.MirrorServer;

import java.io.File;
import java.net.DatagramPacket;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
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
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * LeanMirror - one universal host UI for every device.
 *
 * Every device runs the always-on receiver (discoverable and able to receive), discovers the
 * other online hosts and can cast to any of them. There are no tabs and no TV/phone layouts:
 * the main page is the same device grid everywhere, the fixed gear opens all settings, and a
 * fullscreen surface is shown only while this device is receiving a cast.
 */
public class MainActivity extends Activity {
    private static final int REQ_PROJECTION = 1001;
    private static final int REQ_PERMS = 1002;
    /** Intent extra used by ReceiverService to bring the receiving view to the front. */
    public static final String EXTRA_SHOW_RECEIVER = "show_receiver";

    /** Fixed, meaningful bitrate steps for the slider (Mbps). */
    private static final int[] BITRATE_MBPS = {8, 12, 16, 18, 20, 24, 30, 40, 50};
    /** Movie (default) targets 30 Mbps; the slider floor is 24 Mbps for stability. */
    private static final int MOVIE_BITRATE_DEFAULT_MBPS = 30;
    private static final int MOVIE_BITRATE_FLOOR_MBPS = 24;
    /** Game targets 24 Mbps for latency; 18 Mbps is the lowest allowed step. */
    private static final int GAME_BITRATE_DEFAULT_MBPS = 24;
    private static final int GAME_BITRATE_FLOOR_MBPS = 18;
    private static final int DEFAULT_BITRATE_INDEX = 6; // 30 Mbps

    private static final int SCALE_FILL = 0;    // Fill 16:9, crop side bars of landscape sources
    private static final int SCALE_FIT = 1;     // Whole screen visible with bars
    private static final int SCALE_STRETCH = 2; // Full width + full height (stretch)

    private static final int COL_BG = 0xFF061222;
    private static final int COL_CARD = 0xFF0D1B2E;
    private static final int COL_CARD_PRESSED = 0xFF142B4A;
    private static final int COL_TEXT = 0xFFEAF1FA;
    private static final int COL_MUTED = 0xFF8FA6C2;
    private static final int COL_DIM = 0xFF6F86A4;
    private static final int COL_ACCENT = 0xFF6FA8FF;
    private static final int COL_STROKE = 0x22FFFFFF;
    /** Green corner dot marking this device's own card in the grid. */
    private static final int COL_LOCAL_DOT = 0xFF22C55E;

    /**
     * Single global corner radius (dp) shared by every rounded surface in the app: cards, text
     * and icon buttons, inputs, status card, stop button, scale chips, count badge, toast,
     * update modal and settings controls. Circles (status dot, device glyphs) stay circular.
     * Half of the original 18dp main-card radius.
     */
    private static final float RADIUS_DP = 9f;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private Typeface tfRegular, tfBold;

    /** Hardware form factor only: fullscreen/immersive + remote-key forwarding. Never used by layout. */
    private boolean isTv = false;
    private boolean started = false;
    private boolean resumed = false;

    // ---- root / panes ----
    private FrameLayout rootFrame;
    private LinearLayout homePane;
    private FrameLayout settingsPane;
    private ScrollView settingsScroll;
    private LinearLayout settingsBody;
    private ImageView gearButton;
    private ImageView closeSettingsButton;
    private boolean settingsOpen = false;

    // ---- home ----
    private TextView localDeviceView;
    private LinearLayout statusCard;
    private TextView statusView;
    private View statusDot;
    private TextView stopButton;
    private LinearLayout deviceRows;
    private LinearLayout emptyState;
    private TextView deviceCountBadge;
    private TextView discoveryNote;

    // ---- settings ----
    private EditText nameEdit;
    private EditText ipEdit;
    private TextView localIpValue;
    private TextView localModelValue;
    private SeekBar bitrateSeek;
    private TextView bitrateValue;
    private TextView bitrateHint;
    private Switch gameModeSwitch;
    private Switch appModeSwitch;
    private Spinner appSpinner;
    private TextView[] scaleChips;
    private TextView a11yStatusView;

    // ---- discovered hosts ----
    private static final class Device {
        String name;
        String host;
        String model;
        String type;
        long lastSeen;
        boolean local;
    }

    private final Map<String, Device> devices = new LinkedHashMap<>();
    private HandlerThread discoveryThread;
    private Handler discoveryHandler;
    private volatile boolean discovering = false;

    // Drag-and-drop orchestration: drag a device card onto another card to make the dragged
    // device cast to the target device (works for local and remote devices).
    private final Map<View, Device> deviceCards = new LinkedHashMap<>();
    private View draggingCard;
    private Device draggingDevice;
    private TextView dragGhost;
    private Device dragTargetDevice;
    private View dragTargetCard;
    private Device remoteDragSource;
    private View remoteDragCard;
    private boolean pendingGridRebuild;
    private int touchSlop = 24;

    // ---- sender / preferences ----
    private final List<String> appLabels = new ArrayList<>();
    private final List<String> appPackages = new ArrayList<>();
    private ArrayAdapter<String> appAdapter;
    private int bitrateIdx = DEFAULT_BITRATE_INDEX;
    private boolean suppressQualityEvents = false;
    private TextView bitrateMinLabel;
    private boolean pendingStart = false;
    private String pendingHost = null;
    private String pendingHostName = null;
    private String pendingAppPackage = null;
    private int pendingBitrateMbps = 24;
    private boolean pendingHighLatency = false;
    private boolean pendingAudio = true;
    private String localStatus = "";
    private boolean wasRunning = false;

    // ---- receiver / session ----
    private FrameLayout tvPane;
    private SurfaceView surfaceView;
    private TextView toastView;
    private Surface outputSurface;
    private int outputW = 0, outputH = 0;
    private ReceiverService boundReceiver;
    private MirrorServer server;
    private WifiManager wifiManager;
    private AudioManager audioManager;
    private String receiverName = "LeanMirror";
    private String localIp = null;
    private int scaleMode = SCALE_FILL;
    private int videoW = 0, videoH = 0;
    private int viewW = 0, viewH = 0;
    private boolean streaming = false;
    private boolean rotateHintShown = false;
    private boolean updateChecking = false;
    private boolean autoUpdateChecked = false;
    /** Root of the in-app update modal currently attached to rootFrame, or null when none is open. */
    private View updateDialog;
    /** Back/scrim dismisses the current update modal only when true (false while downloading). */
    private boolean updateDialogCancelable = false;

    // Remote cursor in normalized source-screen coordinates (0..1).
    private float cursorU = 0.5f, cursorV = 0.5f;
    private float curScaleX = 1f, curScaleY = 1f;
    private long lastHoverHandledTime = -1L, lastClickHandledTime = -1L;
    private boolean mouseButtonDown = false, mouseDragging = false, mouseDownInVideo = false;
    private float mouseDownX, mouseDownY, mouseDownU = 0.5f, mouseDownV = 0.5f;
    private boolean okHeld = false, okDragging = false;
    private float okDownX, okDownY, okDownU = 0.5f, okDownV = 0.5f;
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

    // ---------------------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------------------
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("leanmirror", MODE_PRIVATE);
        isTv = detectTvDevice();
        if (!MirrorService.running) {
            // Clear a media mute marked by a previous cast that was killed mid-session.
            AudioCapture.restoreStaleMute(getApplicationContext());
        }
        try {
            Typeface base = Typeface.createFromAsset(getAssets(), "fonts/Figtree.ttf");
            tfRegular = Typeface.create(base, Typeface.NORMAL);
            tfBold = Typeface.create(base, Typeface.BOLD);
        } catch (Throwable t) {
            tfRegular = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL);
            tfBold = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        localStatus = getString(R.string.status_not_mirroring);
        if (isTv) {
            getWindow().setBackgroundDrawable(new ColorDrawable(Color.BLACK));
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN);
            if (Build.VERSION.SDK_INT >= 28) {
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                getWindow().setAttributes(lp);
            }
        }
        scaleMode = prefs.getInt("mirror_scale_v3", SCALE_FILL);
        if (scaleMode < 0 || scaleMode > 2) scaleMode = SCALE_FILL;
        receiverName = loadLocalDeviceName();
        localIp = findLocalIp();
        ReceiverService.ensureStarted(this);
        buildUi();
        if (isTv) applyImmersive();
        touchSlop = Math.max(8, Math.round(getResources().getDisplayMetrics().density * 8f));
        handleCastIntent(getIntent());
        publishDevices(new ArrayList<Device>());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent != null) setIntent(intent);
        if (handleCastIntent(intent)) return;
        if (intent != null && intent.getBooleanExtra(EXTRA_SHOW_RECEIVER, false)) {
            syncReceiverState();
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
        IntentFilter f = new IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION);
        f.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        try {
            registerReceiver(wifiReceiver, f);
        } catch (Throwable ignored) {
        }
        if (isTv) suppressBackgroundHogs();
        ReceiverService.ensureStarted(this);
        ReceiverService.setUiListener(receiverUiListener);
        syncReceiverState();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        startDiscovery();
        triggerDiscoveryNow();
        mainHandler.removeCallbacks(ticker);
        mainHandler.post(ticker);
        mainHandler.removeCallbacks(statusPoller);
        mainHandler.post(statusPoller);
        if (rootFrame != null) {
            rootFrame.post(new Runnable() {
                @Override
                public void run() {
                    localIp = findLocalIp();
                    updateLocalDeviceLabels();
                    publishDevices(new ArrayList<Device>());
                    updateRunningUi();
                    refreshAccessibilityUi();
                    updateScaleChipStyles();
                    attachOutputSurface();
                }
            });
        }
        applyImmersive();
        maybeAutoCheckUpdates();
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                focusDefault();
            }
        }, 180L);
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
        try {
            unregisterReceiver(wifiReceiver);
        } catch (Throwable ignored) {
        }
        ReceiverService.setUiListener(null);
        ReceiverService rs = ReceiverService.getInstance();
        if (rs != null) {
            rs.setOutputSurface(null, 0, 0);
            // Leaving the app while receiving ends the session; the service keeps listening.
            if (rs.isStreaming()) rs.disconnectClient();
        }
        outputSurface = null;
        server = null;
        boundReceiver = null;
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (updateDialog != null) {
            try {
                ViewGroup parent = updateDialog.getParent() instanceof ViewGroup
                        ? (ViewGroup) updateDialog.getParent() : null;
                if (parent != null) parent.removeView(updateDialog);
            } catch (Throwable ignored) {
            }
            updateDialog = null;
            updateDialogCancelable = false;
        }
        if (discoveryHandler != null) discoveryHandler.removeCallbacksAndMessages(null);
        if (discoveryThread != null) {
            discoveryThread.quitSafely();
            discoveryThread = null;
            discoveryHandler = null;
        }
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        updateSettingsBodyPadding();
        if (!streaming) rebuildDeviceGrid();
        updateLocalDeviceLabels();
    }

    // ---------------------------------------------------------------------------------------------
    // Small view/theme helpers
    // ---------------------------------------------------------------------------------------------
    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private TextView tv(String text, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(bold ? tfBold : tfRegular);
        return t;
    }

    /** Every rounded background goes through here, so all surfaces share RADIUS_DP exactly. */
    private GradientDrawable rounded(int color, int strokeColor) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(RADIUS_DP));
        if (strokeColor != 0) g.setStroke(Math.max(1, dp(1)), strokeColor);
        return g;
    }

    private StateListDrawable focusableBg(int normal, int pressed, int focused,
                                          int normalStroke, int focusStroke) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, rounded(focused, focusStroke));
        s.addState(new int[]{android.R.attr.state_pressed}, rounded(pressed, focusStroke));
        s.addState(new int[]{}, rounded(normal, normalStroke));
        return s;
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(0x1EFFFFFF);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        lp.topMargin = dp(12);
        lp.bottomMargin = dp(12);
        v.setLayoutParams(lp);
        return v;
    }

    private TextView microLabel(int resId) {
        TextView t = tv(getString(resId).toUpperCase(), 11, COL_ACCENT, true);
        t.setLetterSpacing(0.1f);
        t.setPadding(dp(2), dp(14), 0, dp(8));
        return t;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        c.setBackground(rounded(COL_CARD, COL_STROKE));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(6);
        c.setLayoutParams(lp);
        return c;
    }

    private TextView bodyText(String text) {
        TextView t = tv(text, 12.5f, COL_MUTED, false);
        t.setLineSpacing(0, 1.15f);
        return t;
    }

    /** Subtle secondary button (Not now / OK / normal settings actions). */
    private TextView textButton(String label, View.OnClickListener click) {
        TextView b = tv(label, 13, COL_TEXT, true);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(14), dp(11), dp(14), dp(11));
        b.setBackground(focusableBg(0xFF18324F, 0xFF214674, 0xFF214674, 0x22FFFFFF, COL_ACCENT));
        b.setClickable(true);
        b.setFocusable(true);
        attachOkKey(b);
        b.setOnClickListener(click);
        return b;
    }

    /** Accent primary button used by the update modal (Update / Open settings). */
    private TextView primaryButton(String label, View.OnClickListener click) {
        TextView b = tv(label, 14, Color.WHITE, true);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(20), dp(12), dp(20), dp(12));
        b.setBackground(focusableBg(0xFF2A5FB8, 0xFF3470D6, 0xFF3674DE, 0x33FFFFFF, 0xFFBBD6FF));
        b.setClickable(true);
        b.setFocusable(true);
        attachOkKey(b);
        b.setOnClickListener(click);
        return b;
    }

    private ImageView makeIconButton(int resId, String contentDesc) {
        ImageView iv = new ImageView(this);
        iv.setImageResource(resId);
        iv.setColorFilter(COL_TEXT);
        iv.setScaleType(ImageView.ScaleType.CENTER);
        iv.setPadding(dp(11), dp(11), dp(11), dp(11));
        iv.setBackground(focusableBg(0xFF0E1D33, 0xFF16325A, 0xFF16325A, 0x2AFFFFFF, COL_ACCENT));
        iv.setContentDescription(contentDesc);
        iv.setFocusable(true);
        iv.setClickable(true);
        attachOkKey(iv);
        return iv;
    }

    private void attachOkKey(final View v) {
        v.setOnKeyListener(new View.OnKeyListener() {
            @Override
            public boolean onKey(View view, int keyCode, KeyEvent event) {
                if (isOkKey(keyCode)) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                        view.performClick();
                    }
                    return true;
                }
                return false;
            }
        });
    }

    private Switch styledSwitch(Switch sw) {
        int[][] states = new int[][]{
                new int[]{android.R.attr.state_checked},
                new int[]{}
        };
        sw.setThumbTintList(new android.content.res.ColorStateList(states,
                new int[]{COL_ACCENT, 0xFF7F96B3}));
        sw.setTrackTintList(new android.content.res.ColorStateList(states,
                new int[]{0x664F9DFF, 0xFF1E3554}));
        return sw;
    }

    private EditText makeInput(String hint, int inputType) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(COL_DIM);
        e.setTextColor(Color.WHITE);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        e.setTypeface(tfRegular);
        e.setSingleLine(true);
        e.setInputType(inputType);
        e.setPadding(dp(12), dp(11), dp(12), dp(11));
        e.setBackground(rounded(0xFF0A1627, 0x22FFFFFF));
        return e;
    }

    private String loadLocalDeviceName() {
        String saved = prefs.getString("receiver_name", "");
        if (saved != null && !saved.trim().isEmpty()) return saved.trim();
        String model = Build.MODEL == null ? "" : Build.MODEL.trim();
        return model.isEmpty() ? "LeanMirror" : model;
    }

    // ---------------------------------------------------------------------------------------------
    // UI construction
    // ---------------------------------------------------------------------------------------------
    private void buildUi() {
        if (isTv) rootFrame = new TvRootLayout(this);
        else rootFrame = new FrameLayout(this);
        rootFrame.setBackgroundColor(COL_BG);
        rootFrame.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int top = 0, bottom = 0, left = 0, right = 0;
                if (!isTv) {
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
                }
                if (v.getPaddingLeft() != left || v.getPaddingTop() != top
                        || v.getPaddingRight() != right || v.getPaddingBottom() != bottom) {
                    v.setPadding(left, top, right, bottom);
                }
                return insets;
            }
        });

        homePane = buildHomePane();
        rootFrame.addView(homePane, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        settingsPane = buildSettingsPane();
        settingsPane.setVisibility(View.GONE);
        rootFrame.addView(settingsPane, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        tvPane = buildReceiverPane();
        tvPane.setVisibility(View.GONE);
        rootFrame.addView(tvPane, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(rootFrame);
        rootFrame.requestApplyInsets();

        // Restore preferences. Version 2 migrates the old 24 Mbps default to the mode presets:
        // movie 30 Mbps (floor 24) and game 24 Mbps (floor 18).
        boolean gameSaved = prefs.getBoolean("pref_game_mode", false);
        int savedMbps;
        if (prefs.getInt("pref_bitrate_ver", 0) < 2) {
            savedMbps = gameSaved ? GAME_BITRATE_DEFAULT_MBPS : MOVIE_BITRATE_DEFAULT_MBPS;
            prefs.edit().putInt("pref_bitrate_ver", 2).putInt("pref_bitrate_mbps", savedMbps).apply();
        } else {
            savedMbps = prefs.getInt("pref_bitrate_mbps",
                    gameSaved ? GAME_BITRATE_DEFAULT_MBPS : MOVIE_BITRATE_DEFAULT_MBPS);
        }
        savedMbps = clampBitrateForMode(savedMbps, gameSaved);
        suppressQualityEvents = true;
        bitrateIdx = bitrateIndex(savedMbps);
        if (bitrateSeek != null) bitrateSeek.setProgress(bitrateIdx);
        if (gameModeSwitch != null) gameModeSwitch.setChecked(gameSaved);
        suppressQualityEvents = false;
        if (bitrateSeek != null) bitrateSeek.setProgress(bitrateIdx);
        updateBitrateUi();
        updateScaleChipStyles();
        loadInstalledApps();
        updateAppPickerVisibility();
        updateSettingsBodyPadding();
        updateLocalDeviceLabels();
        updateDeviceListUi();
        updateRunningUi();
    }

    private LinearLayout buildHomePane() {
        LinearLayout pane = new LinearLayout(this);
        pane.setOrientation(LinearLayout.VERTICAL);
        pane.setBackgroundColor(COL_BG);

        // Fixed header: wordmark + local device + gear (top right, never scrolls away).
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(20), dp(14), dp(12), dp(10));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setMinimumWidth(0);
        TextView brand = tv("LeanMirror", 24, Color.WHITE, true);
        brand.setLetterSpacing(0.01f);
        brand.setSingleLine(true);
        brand.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titles.addView(brand);
        localDeviceView = tv("", 12, COL_MUTED, false);
        localDeviceView.setSingleLine(true);
        localDeviceView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        localDeviceView.setPadding(0, dp(3), 0, 0);
        titles.addView(localDeviceView);
        header.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        gearButton = makeIconButton(R.drawable.ic_settings, getString(R.string.settings_cd));
        // Same box and glyph size as the "Atualizar" (refresh) icon button in the grid header.
        gearButton.setPadding(dp(7), dp(7), dp(7), dp(7));
        gearButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openSettings();
            }
        });
        LinearLayout.LayoutParams gearLp = new LinearLayout.LayoutParams(dp(38), dp(38));
        gearLp.leftMargin = dp(10);
        gearLp.gravity = Gravity.CENTER_VERTICAL;
        header.addView(gearButton, gearLp);
        pane.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View sep = new View(this);
        sep.setBackgroundColor(0x14FFFFFF);
        pane.addView(sep, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), dp(14), dp(20), dp(28));
        scroll.addView(body, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Compact session status + stop button while this device is casting.
        statusCard = new LinearLayout(this);
        statusCard.setOrientation(LinearLayout.HORIZONTAL);
        statusCard.setGravity(Gravity.CENTER_VERTICAL);
        statusCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        statusCard.setBackground(rounded(COL_CARD, COL_STROKE));
        statusDot = new View(this);
        setStatusDotColor(0xFF6FA8FF);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(9), dp(9));
        dotLp.rightMargin = dp(10);
        statusCard.addView(statusDot, dotLp);
        statusView = tv(localStatus, 13, COL_TEXT, false);
        statusView.setMaxLines(2);
        statusView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        statusCard.addView(statusView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        stopButton = tv(getString(R.string.stop_button), 12.5f, Color.WHITE, true);
        stopButton.setGravity(Gravity.CENTER);
        stopButton.setPadding(dp(14), dp(9), dp(14), dp(9));
        stopButton.setBackground(focusableBg(0xFF1E3A63, 0xFF28507F, 0xFF28507F, 0x33FFFFFF, COL_ACCENT));
        stopButton.setClickable(true);
        stopButton.setFocusable(true);
        stopButton.setVisibility(View.GONE);
        attachOkKey(stopButton);
        stopButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                stopCasting();
            }
        });
        LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stopLp.leftMargin = dp(10);
        statusCard.addView(stopButton, stopLp);
        body.addView(statusCard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Section heading: Online devices + count badge + refresh.
        LinearLayout sectionRow = new LinearLayout(this);
        sectionRow.setOrientation(LinearLayout.HORIZONTAL);
        sectionRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams secLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        secLp.topMargin = dp(18);
        secLp.bottomMargin = dp(10);
        TextView sectionTitle = tv(getString(R.string.devices_online_title), 18, Color.WHITE, true);
        sectionTitle.setSingleLine(true);
        sectionTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        sectionRow.addView(sectionTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        // Count badge is a 38dp square (same height as the 38dp refresh icon button) with the
        // number centered, so both controls line up exactly in the header.
        final int headerControlSize = dp(38);
        deviceCountBadge = tv("0", 12, COL_ACCENT, true);
        deviceCountBadge.setGravity(Gravity.CENTER);
        deviceCountBadge.setIncludeFontPadding(false);
        deviceCountBadge.setBackground(rounded(0x1F6FA8FF, 0x336FA8FF));
        deviceCountBadge.setVisibility(View.GONE);
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                headerControlSize, headerControlSize);
        badgeLp.rightMargin = dp(8);
        badgeLp.gravity = Gravity.CENTER_VERTICAL;
        sectionRow.addView(deviceCountBadge, badgeLp);
        ImageView refreshButton = makeIconButton(R.drawable.ic_refresh, getString(R.string.devices_refresh));
        refreshButton.setPadding(dp(7), dp(7), dp(7), dp(7));
        refreshButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                triggerDiscoveryNow();
            }
        });
        LinearLayout.LayoutParams refreshLp = new LinearLayout.LayoutParams(
                headerControlSize, headerControlSize);
        refreshLp.leftMargin = dp(2);
        refreshLp.gravity = Gravity.CENTER_VERTICAL;
        sectionRow.addView(refreshButton, refreshLp);
        body.addView(sectionRow, secLp);

        deviceRows = new LinearLayout(this);
        deviceRows.setOrientation(LinearLayout.VERTICAL);
        body.addView(deviceRows, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        emptyState = new LinearLayout(this);
        emptyState.setOrientation(LinearLayout.VERTICAL);
        emptyState.setGravity(Gravity.CENTER_HORIZONTAL);
        emptyState.setPadding(dp(8), dp(40), dp(8), dp(20));
        DeviceGlyphView emptyGlyph = new DeviceGlyphView(this, "cast");
        LinearLayout.LayoutParams egLp = new LinearLayout.LayoutParams(dp(76), dp(76));
        egLp.gravity = Gravity.CENTER_HORIZONTAL;
        emptyState.addView(emptyGlyph, egLp);
        TextView emptyTitle = tv(getString(R.string.devices_empty_title), 16, COL_TEXT, true);
        emptyTitle.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams etLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        etLp.topMargin = dp(16);
        emptyState.addView(emptyTitle, etLp);
        TextView emptyBody = bodyText(getString(R.string.devices_empty_body));
        emptyBody.setGravity(Gravity.CENTER);
        emptyBody.setPadding(dp(8), dp(6), dp(8), 0);
        emptyState.addView(emptyBody, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        body.addView(emptyState, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        discoveryNote = tv(getString(R.string.devices_searching_note), 12, COL_DIM, false);
        discoveryNote.setGravity(Gravity.CENTER);
        discoveryNote.setPadding(dp(8), dp(16), dp(8), 0);
        body.addView(discoveryNote, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        pane.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return pane;
    }

    private FrameLayout buildSettingsPane() {
        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(COL_BG);
        overlay.setClickable(true);
        overlay.setFocusable(true);

        LinearLayout pane = new LinearLayout(this);
        pane.setOrientation(LinearLayout.VERTICAL);
        pane.setBackgroundColor(COL_BG);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(20), dp(14), dp(12), dp(10));
        TextView title = tv(getString(R.string.settings_title), 24, Color.WHITE, true);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        closeSettingsButton = makeIconButton(R.drawable.ic_close, getString(R.string.close_cd));
        closeSettingsButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeSettings();
            }
        });
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(dp(46), dp(46));
        closeLp.leftMargin = dp(10);
        header.addView(closeSettingsButton, closeLp);
        pane.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        View sep = new View(this);
        sep.setBackgroundColor(0x14FFFFFF);
        pane.addView(sep, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));

        settingsScroll = new ScrollView(this);
        settingsScroll.setFillViewport(true);
        settingsScroll.setClipToPadding(false);
        settingsScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        settingsBody = new LinearLayout(this);
        settingsBody.setOrientation(LinearLayout.VERTICAL);
        settingsScroll.addView(settingsBody, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- This device ----
        settingsBody.addView(microLabel(R.string.this_device_section));
        LinearLayout devCard = card();
        TextView nameLabel = tv(getString(R.string.this_device_name_hint), 12, COL_MUTED, false);
        devCard.addView(nameLabel);
        LinearLayout nameRow = new LinearLayout(this);
        nameRow.setOrientation(LinearLayout.HORIZONTAL);
        nameRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams nrLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nrLp.topMargin = dp(6);
        nameEdit = makeInput(getString(R.string.this_device_name_hint), InputType.TYPE_CLASS_TEXT);
        nameEdit.setText(receiverName);
        nameEdit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(40)});
        nameEdit.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        nameRow.addView(nameEdit, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView saveName = textButton(getString(R.string.save_name_button), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveDeviceName();
            }
        });
        LinearLayout.LayoutParams snLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        snLp.leftMargin = dp(8);
        nameRow.addView(saveName, snLp);
        devCard.addView(nameRow, nrLp);
        localIpValue = tv("", 12.5f, COL_MUTED, false);
        localIpValue.setPadding(0, dp(10), 0, 0);
        devCard.addView(localIpValue);
        localModelValue = tv("", 12.5f, COL_MUTED, false);
        localModelValue.setPadding(0, dp(3), 0, 0);
        devCard.addView(localModelValue);
        settingsBody.addView(devCard);

        // ---- Manual connection ----
        settingsBody.addView(microLabel(R.string.manual_connection_section));
        LinearLayout manCard = card();
        manCard.addView(bodyText(getString(R.string.manual_connection_desc)));
        ipEdit = makeInput(getString(R.string.ip_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        String lastHost = prefs.getString("last_host", "");
        ipEdit.setText(lastHost != null ? lastHost : "");
        LinearLayout.LayoutParams ipLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ipLp.topMargin = dp(8);
        manCard.addView(ipEdit, ipLp);
        TextView manBtn = textButton(getString(R.string.manual_connect_button), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String h = ipEdit != null && ipEdit.getText() != null ? ipEdit.getText().toString().trim() : "";
                if (h.isEmpty()) {
                    Toast.makeText(MainActivity.this, R.string.toast_pick_tv, Toast.LENGTH_LONG).show();
                    return;
                }
                closeSettings();
                startCastTo(h, h);
            }
        });
        LinearLayout.LayoutParams mbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mbLp.topMargin = dp(10);
        manCard.addView(manBtn, mbLp);
        settingsBody.addView(manCard);

        // ---- Quality ----
        settingsBody.addView(microLabel(R.string.label_quality));
        LinearLayout qualityCard = card();
        LinearLayout bitrateRow = new LinearLayout(this);
        bitrateRow.setOrientation(LinearLayout.HORIZONTAL);
        bitrateRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView bitrateLabel = tv(getString(R.string.bitrate_label_short), 14, 0xFFC8D6E8, false);
        bitrateRow.addView(bitrateLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bitrateValue = tv("", 17, Color.WHITE, true);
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
        bitrateMinLabel = tv(getString(R.string.bitrate_range_min, BITRATE_MBPS[0]), 11, COL_DIM, false);
        rangeRow.addView(bitrateMinLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView maxLabel = tv(getString(R.string.bitrate_range_max, BITRATE_MBPS[BITRATE_MBPS.length - 1]),
                11, COL_DIM, false);
        rangeRow.addView(maxLabel);
        qualityCard.addView(rangeRow);
        bitrateHint = bodyText("");
        bitrateHint.setPadding(0, dp(4), 0, 0);
        qualityCard.addView(bitrateHint);
        bitrateSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (progress < 0) progress = 0;
                if (progress >= BITRATE_MBPS.length) progress = BITRATE_MBPS.length - 1;
                boolean game = gameModeSwitch != null && gameModeSwitch.isChecked();
                int floor = game ? GAME_BITRATE_FLOOR_MBPS : MOVIE_BITRATE_FLOOR_MBPS;
                if (fromUser && BITRATE_MBPS[progress] < floor) {
                    seekBar.setProgress(bitrateIndex(floor));
                    return;
                }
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
        gameText.addView(tv(getString(R.string.game_mode_title), 15, COL_TEXT, false));
        TextView gameSub = tv(getString(R.string.game_mode_sub), 12, COL_MUTED, false);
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
                if (suppressQualityEvents) return;
                // Mode presets: game = 24 Mbps (floor 18), movie = 30 Mbps (floor 24).
                bitrateIdx = bitrateIndex(isChecked ? GAME_BITRATE_DEFAULT_MBPS : MOVIE_BITRATE_DEFAULT_MBPS);
                if (bitrateSeek != null) bitrateSeek.setProgress(bitrateIdx);
                updateBitrateUi();
                saveQualityPrefs();
            }
        });
        settingsBody.addView(qualityCard);

        // ---- Transmission ----
        settingsBody.addView(microLabel(R.string.label_cast));
        LinearLayout castCard = card();
        LinearLayout appRow = new LinearLayout(this);
        appRow.setOrientation(LinearLayout.HORIZONTAL);
        appRow.setGravity(Gravity.CENTER_VERTICAL);
        appRow.addView(tv(getString(R.string.switch_app_mode), 15, COL_TEXT, false),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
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
        settingsBody.addView(castCard);

        // ---- Screen scaling ----
        settingsBody.addView(microLabel(R.string.scale_section));
        LinearLayout scaleCard = card();
        LinearLayout scaleRow = new LinearLayout(this);
        scaleRow.setOrientation(LinearLayout.HORIZONTAL);
        scaleChips = new TextView[3];
        int[] scaleLabels = {R.string.scale_fill, R.string.scale_fit, R.string.scale_stretch};
        for (int i = 0; i < 3; i++) {
            TextView chip = makeScaleChip(getString(scaleLabels[i]), i);
            scaleChips[i] = chip;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = dp(8);
            scaleRow.addView(chip, lp);
        }
        scaleCard.addView(scaleRow);
        TextView scaleHint = bodyText(getString(R.string.scale_hint));
        scaleHint.setPadding(0, dp(10), 0, 0);
        scaleCard.addView(scaleHint);
        settingsBody.addView(scaleCard);

        // ---- Remote control (accessibility) ----
        settingsBody.addView(microLabel(R.string.a11y_section));
        LinearLayout a11yCard = card();
        a11yCard.addView(bodyText(getString(R.string.a11y_desc)));
        a11yStatusView = tv("", 12, COL_MUTED, false);
        a11yStatusView.setPadding(0, dp(8), 0, 0);
        a11yCard.addView(a11yStatusView);
        TextView a11yBtn = textButton(getString(R.string.a11y_open_settings), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openAccessibilitySettings();
            }
        });
        LinearLayout.LayoutParams a11yLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        a11yLp.topMargin = dp(10);
        a11yCard.addView(a11yBtn, a11yLp);
        settingsBody.addView(a11yCard);

        // ---- Updates ----
        settingsBody.addView(microLabel(R.string.update_section));
        LinearLayout upCard = card();
        upCard.addView(tv("LeanMirror " + OtaUpdater.installedVersionName(this), 13, COL_MUTED, false));
        TextView checkUpdates = textButton(getString(R.string.update_check), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                maybeCheckUpdates(true);
            }
        });
        LinearLayout.LayoutParams upLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        upLp.topMargin = dp(10);
        upCard.addView(checkUpdates, upLp);
        settingsBody.addView(upCard);

        pane.addView(settingsScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        overlay.addView(pane, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return overlay;
    }

    private void updateSettingsBodyPadding() {
        if (settingsBody == null) return;
        int wDp = getResources().getConfiguration().screenWidthDp;
        if (wDp <= 0) {
            wDp = Math.round(getResources().getDisplayMetrics().widthPixels
                    / getResources().getDisplayMetrics().density);
        }
        int side = dp(Math.max(16f, (wDp - 680) / 2f));
        settingsBody.setPadding(side, dp(10), side, dp(32));
    }

    private FrameLayout buildReceiverPane() {
        FrameLayout pane = new FrameLayout(this);
        pane.setBackgroundColor(Color.BLACK);
        pane.setClipChildren(true);
        pane.setFocusable(true);
        pane.setFocusableInTouchMode(true);

        surfaceView = new SurfaceView(this);
        FrameLayout.LayoutParams svLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER);
        surfaceView.setLayoutParams(svLp);
        surfaceView.getHolder().setFormat(PixelFormat.OPAQUE);
        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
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
        pane.addView(surfaceView);

        toastView = tv("", 15, Color.WHITE, true);
        toastView.setGravity(Gravity.CENTER);
        toastView.setPadding(dp(20), dp(10), dp(20), dp(10));
        toastView.setBackground(rounded(0xF212294A, 0x44FFFFFF));
        toastView.setVisibility(View.GONE);
        FrameLayout.LayoutParams tl = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        tl.bottomMargin = dp(34);
        tl.leftMargin = dp(16);
        tl.rightMargin = dp(16);
        pane.addView(toastView, tl);
        return pane;
    }

    // ---------------------------------------------------------------------------------------------
    // Settings open/close/focus
    // ---------------------------------------------------------------------------------------------
    private void openSettings() {
        if (settingsOpen || streaming) return;
        settingsOpen = true;
        localIp = findLocalIp();
        updateLocalDeviceLabels();
        refreshAccessibilityUi();
        updateScaleChipStyles();
        if (settingsScroll != null) settingsScroll.scrollTo(0, 0);
        if (settingsPane != null) settingsPane.setVisibility(View.VISIBLE);
        if (homePane != null) homePane.setVisibility(View.GONE);
        if (isTv && closeSettingsButton != null) closeSettingsButton.requestFocus();
    }

    private void closeSettings() {
        if (!settingsOpen) return;
        settingsOpen = false;
        hideKeyboard();
        if (nameEdit != null) nameEdit.clearFocus();
        if (ipEdit != null) ipEdit.clearFocus();
        if (settingsPane != null) settingsPane.setVisibility(View.GONE);
        if (homePane != null && !streaming) homePane.setVisibility(View.VISIBLE);
        if (isTv) focusDefault();
    }

    private void hideKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            View f = getCurrentFocus();
            if (imm != null && f != null) imm.hideSoftInputFromWindow(f.getWindowToken(), 0);
        } catch (Throwable ignored) {
        }
    }

    private void focusDefault() {
        if (!isTv || streaming || settingsOpen) return;
        if (deviceRows != null && deviceRows.getChildCount() > 0) {
            View row = deviceRows.getChildAt(0);
            if (row instanceof ViewGroup && ((ViewGroup) row).getChildCount() > 0) {
                View first = ((ViewGroup) row).getChildAt(0);
                if (first != null && first.isFocusable()) {
                    first.requestFocus();
                    return;
                }
            }
        }
        if (gearButton != null) gearButton.requestFocus();
    }

    private void saveDeviceName() {
        if (nameEdit == null) return;
        String name = nameEdit.getText() != null ? nameEdit.getText().toString().trim().replaceAll("\\s+", " ") : "";
        if (name.isEmpty()) {
            Toast.makeText(this, R.string.toast_name_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        if (name.length() > 40) name = name.substring(0, 40);
        prefs.edit().putString("receiver_name", name).apply();
        receiverName = name;
        nameEdit.setText(name);
        hideKeyboard();
        nameEdit.clearFocus();
        updateLocalDeviceLabels();
        publishDevices(new ArrayList<Device>());
        Toast.makeText(this, R.string.name_saved_toast, Toast.LENGTH_SHORT).show();
    }

    private void updateLocalDeviceLabels() {
        String ipText = localIp != null ? localIp : getString(R.string.no_network);
        if (localDeviceView != null) {
            localDeviceView.setText(getString(R.string.device_subtitle_format, receiverName, ipText));
        }
        if (localIpValue != null) {
            localIpValue.setText(getString(R.string.local_ip_format, ipText));
        }
        if (localModelValue != null) {
            String model = Build.MODEL == null ? "" : Build.MODEL.trim();
            if (model.isEmpty()) model = getString(R.string.device_model_unknown);
            localModelValue.setText(getString(R.string.local_model_format, model));
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Device grid
    // ---------------------------------------------------------------------------------------------
    private int computeColumns() {
        int wDp = getResources().getConfiguration().screenWidthDp;
        if (wDp <= 0) {
            wDp = Math.round(getResources().getDisplayMetrics().widthPixels
                    / getResources().getDisplayMetrics().density);
        }
        if (wDp < 400) return 2;
        if (wDp < 720) return 3;
        if (wDp < 1100) return 4;
        return 5;
    }

    private void rebuildDeviceGrid() {
        if (deviceRows == null) return;
        deviceRows.removeAllViews();
        deviceCards.clear();
        List<Device> list = new ArrayList<>(devices.values());
        Collections.sort(list, new java.util.Comparator<Device>() {
            @Override
            public int compare(Device a, Device b) {
                int c = a.name.compareToIgnoreCase(b.name);
                return c != 0 ? c : a.host.compareTo(b.host);
            }
        });
        int cols = computeColumns();
        int gap = dp(10);
        for (int i = 0; i < list.size(); i += cols) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setClipChildren(false);
            row.setClipToPadding(false);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) rowLp.topMargin = gap;
            deviceRows.addView(row, rowLp);
            for (int c = 0; c < cols; c++) {
                View cell;
                if (i + c < list.size()) {
                    cell = makeDeviceCard(list.get(i + c));
                } else {
                    cell = new View(this);
                    cell.setFocusable(false);
                    cell.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                }
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (c > 0) lp.leftMargin = gap;
                row.addView(cell, lp);
            }
        }
    }

    private View makeDeviceCard(final Device d) {
        // Root is a FrameLayout so the local-device green dot can sit in the top-right corner on
        // top of the regular vertical card content.
        final FrameLayout card = new FrameLayout(this);
        card.setBackground(focusableBg(COL_CARD, COL_CARD_PRESSED, 0xFF16325A, COL_STROKE, COL_ACCENT));
        card.setClickable(true);
        card.setFocusable(true);
        card.setMinimumHeight(dp(150));
        deviceCards.put(card, d);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setPadding(dp(10), dp(14), dp(10), dp(12));
        content.setMinimumHeight(dp(150));
        card.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        String model = d.model != null && !d.model.trim().isEmpty()
                ? d.model.trim() : getString(R.string.device_model_unknown);
        if (d.local) model = model + " \u2022 " + getString(R.string.device_this_one);
        card.setContentDescription(d.name + ", " + d.host + ", " + model);
        card.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (remoteDragSource != null) {
                    Device src = remoteDragSource;
                    cancelRemoteDrag();
                    if (d.host.equals(src.host)) {
                        showToast(getString(R.string.toast_drag_same), 2000);
                        return;
                    }
                    orchestrateCast(src, d);
                    return;
                }
                if (d.local) return; // clicking this device itself does nothing
                startCastTo(d.host, d.name);
            }
        });
        attachCardKeys(card, d);
        attachCardTouch(card, d);

        DeviceGlyphView glyph = new DeviceGlyphView(this, d.type);
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(dp(58), dp(58));
        glp.gravity = Gravity.CENTER_HORIZONTAL;
        content.addView(glyph, glp);

        TextView name = tv(d.name, 14, Color.WHITE, true);
        name.setGravity(Gravity.CENTER);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nameLp.topMargin = dp(10);
        content.addView(name, nameLp);

        TextView ip = tv(d.host, 12, 0xFF9CC4FF, false);
        ip.setGravity(Gravity.CENTER);
        ip.setSingleLine(true);
        ip.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams ipLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ipLp.topMargin = dp(3);
        content.addView(ip, ipLp);

        TextView modelView = tv(model, 11, COL_DIM, false);
        modelView.setGravity(Gravity.CENTER);
        modelView.setSingleLine(true);
        modelView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = dp(3);
        content.addView(modelView, mlp);

        if (d.local) {
            // Small green dot in the corner of this device's own card.
            View dot = new View(this);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(COL_LOCAL_DOT);
            dotBg.setStroke(Math.max(1, dp(2)), COL_CARD);
            dot.setBackground(dotBg);
            dot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(dp(13), dp(13));
            dlp.gravity = Gravity.TOP | Gravity.END;
            dlp.topMargin = dp(8);
            dlp.rightMargin = dp(8);
            card.addView(dot, dlp);
        }
        return card;
    }

    // ---- drag-and-drop orchestration ----
    private void attachCardKeys(final View card, final Device d) {
        card.setOnKeyListener(new View.OnKeyListener() {
            boolean longFired = false;
            final Runnable longPress = new Runnable() {
                @Override
                public void run() {
                    longFired = true;
                    card.setPressed(false);
                    enterRemoteDrag(d);
                }
            };

            @Override
            public boolean onKey(View view, int keyCode, KeyEvent event) {
                if (!isOkKey(keyCode)) return false;
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    if (event.getRepeatCount() == 0) {
                        longFired = false;
                        card.setPressed(true);
                        card.removeCallbacks(longPress);
                        card.postDelayed(longPress, 550L);
                    }
                    return true;
                }
                if (event.getAction() == KeyEvent.ACTION_UP) {
                    card.removeCallbacks(longPress);
                    card.setPressed(false);
                    if (!longFired) card.performClick();
                    longFired = false;
                    return true;
                }
                return true;
            }
        });
    }

    private void attachCardTouch(final View card, final Device d) {
        final float[] down = new float[2];
        final boolean[] moved = new boolean[1];
        final boolean[] longFired = new boolean[1];
        final Runnable longPress = new Runnable() {
            @Override
            public void run() {
                longFired[0] = true;
                card.setPressed(false);
                enterRemoteDrag(d);
            }
        };
        card.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        down[0] = ev.getRawX();
                        down[1] = ev.getRawY();
                        moved[0] = false;
                        longFired[0] = false;
                        card.setPressed(true);
                        card.removeCallbacks(longPress);
                        card.postDelayed(longPress, 550L);
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dx = ev.getRawX() - down[0];
                        float dy = ev.getRawY() - down[1];
                        if (!moved[0] && dx * dx + dy * dy > (float) touchSlop * touchSlop) {
                            moved[0] = true;
                            card.removeCallbacks(longPress);
                            card.setPressed(false);
                            if (remoteDragSource == null) {
                                startTouchDrag(card, d, ev.getRawX(), ev.getRawY());
                            }
                        }
                        if (draggingDevice != null && draggingCard == card) {
                            updateTouchDrag(ev.getRawX(), ev.getRawY());
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        card.removeCallbacks(longPress);
                        card.setPressed(false);
                        if (draggingDevice != null && draggingCard == card) {
                            endTouchDrag(ev.getRawX(), ev.getRawY(), true);
                        } else if (!longFired[0] && !moved[0]) {
                            card.performClick();
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        card.removeCallbacks(longPress);
                        card.setPressed(false);
                        if (draggingDevice != null && draggingCard == card) {
                            endTouchDrag(0f, 0f, false);
                        }
                        return true;
                }
                return false;
            }
        });
    }

    private void startTouchDrag(View card, Device d, float rawX, float rawY) {
        if (rootFrame == null || draggingDevice != null) return;
        draggingDevice = d;
        draggingCard = card;
        dragTargetDevice = null;
        dragTargetCard = null;
        TextView ghost = tv(d.name, 14, Color.WHITE, true);
        ghost.setPadding(dp(14), dp(9), dp(14), dp(9));
        ghost.setBackground(rounded(0xEE12294A, 0xFF60A5FA));
        ghost.setElevation(dp(12));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rootFrame.addView(ghost, lp);
        dragGhost = ghost;
        moveGhost(rawX, rawY);
        highlightCard(card, true);
    }

    private void moveGhost(float rawX, float rawY) {
        TextView g = dragGhost;
        if (g == null || rootFrame == null) return;
        int[] loc = new int[2];
        rootFrame.getLocationOnScreen(loc);
        g.setX(rawX - loc[0] - dp(40));
        g.setY(rawY - loc[1] - dp(20));
        g.bringToFront();
    }

    private void updateTouchDrag(float rawX, float rawY) {
        moveGhost(rawX, rawY);
        Device target = deviceAt(rawX, rawY, draggingCard);
        if (target != dragTargetDevice) {
            if (dragTargetCard != null) highlightCard(dragTargetCard, false);
            dragTargetDevice = target;
            dragTargetCard = target != null ? cardFor(target) : null;
            if (dragTargetCard != null) highlightCard(dragTargetCard, true);
        }
    }

    private void endTouchDrag(float rawX, float rawY, boolean drop) {
        Device src = draggingDevice;
        Device target = drop ? deviceAt(rawX, rawY, draggingCard) : null;
        if (dragGhost != null && rootFrame != null) {
            rootFrame.removeView(dragGhost);
        }
        dragGhost = null;
        if (dragTargetCard != null) highlightCard(dragTargetCard, false);
        if (draggingCard != null) highlightCard(draggingCard, false);
        dragTargetCard = null;
        dragTargetDevice = null;
        draggingCard = null;
        draggingDevice = null;
        if (src != null && target != null) {
            if (target.host.equals(src.host)) {
                showToast(getString(R.string.toast_drag_same), 2000);
            } else {
                orchestrateCast(src, target);
            }
        }
        finishDragRebuild();
    }

    private Device deviceAt(float rawX, float rawY, View exclude) {
        int[] loc = new int[2];
        for (Map.Entry<View, Device> e : deviceCards.entrySet()) {
            View v = e.getKey();
            if (v == exclude || v.getVisibility() != View.VISIBLE) continue;
            v.getLocationOnScreen(loc);
            if (rawX >= loc[0] && rawX <= loc[0] + v.getWidth()
                    && rawY >= loc[1] && rawY <= loc[1] + v.getHeight()) {
                return e.getValue();
            }
        }
        return null;
    }

    private View cardFor(Device d) {
        if (d == null) return null;
        for (Map.Entry<View, Device> e : deviceCards.entrySet()) {
            Device o = e.getValue();
            if (o == d || (o.host != null && o.host.equals(d.host))) return e.getKey();
        }
        return null;
    }

    private void highlightCard(View card, boolean on) {
        if (card == null) return;
        card.setBackground(focusableBg(on ? 0xFF17335A : COL_CARD, COL_CARD_PRESSED,
                on ? 0xFF1E4E8C : 0xFF16325A, on ? COL_ACCENT : COL_STROKE, COL_ACCENT));
    }

    private void enterRemoteDrag(Device d) {
        if (d == null || remoteDragSource != null) return;
        remoteDragSource = d;
        remoteDragCard = cardFor(d);
        highlightCard(remoteDragCard, true);
        showToast(getString(R.string.toast_drag_hint, d.name), 4500);
    }

    private void cancelRemoteDrag() {
        if (remoteDragCard != null) highlightCard(remoteDragCard, false);
        remoteDragCard = null;
        remoteDragSource = null;
        finishDragRebuild();
    }

    private void cancelDrag() {
        if (draggingDevice != null) endTouchDrag(0f, 0f, false);
        if (remoteDragSource != null) cancelRemoteDrag();
    }

    private void finishDragRebuild() {
        if (pendingGridRebuild) {
            pendingGridRebuild = false;
            rebuildDeviceGrid();
        }
    }

    /** Sends a /cast request to the source device (or starts locally when source is this device). */
    private void orchestrateCast(final Device source, final Device target) {
        if (source == null || target == null) return;
        if (source.host == null || target.host == null) return;
        if (source.host.equals(target.host)) {
            showToast(getString(R.string.toast_drag_same), 2000);
            return;
        }
        if (source.local) {
            startCastTo(target.host, target.name);
            return;
        }
        showToast(getString(R.string.toast_cast_request_sent, source.name, target.name), 2500);
        new Thread(new Runnable() {
            @Override
            public void run() {
                final boolean ok = sendCastRequest(source.host, target.host);
                if (!ok) {
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            showToast(getString(R.string.toast_cast_request_failed, source.name), 3000);
                        }
                    });
                }
            }
        }, "LeanMirrorCastRequest").start();
    }

    private static boolean sendCastRequest(String sourceHost, String targetHost) {
        HttpURLConnection c = null;
        try {
            String url = "http://" + sourceHost + ":" + MirrorProto.HTTP_PORT + "/cast?host="
                    + URLEncoder.encode(targetHost, "UTF-8");
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(2500);
            c.setReadTimeout(2500);
            c.setRequestMethod("GET");
            int code = c.getResponseCode();
            return code >= 200 && code < 300;
        } catch (Throwable t) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Handles a remote /cast request delivered through MainActivity's intent. */
    private boolean handleCastIntent(Intent intent) {
        if (intent == null) return false;
        String host = intent.getStringExtra(MirrorProto.EXTRA_CAST_TO);
        if (host == null || host.trim().isEmpty()) return false;
        intent.removeExtra(MirrorProto.EXTRA_CAST_TO);
        final String target = host.trim();
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (isFinishing()) return;
                if (MirrorService.running) {
                    showToast(getString(R.string.toast_stop_first), 2500);
                } else {
                    startCastTo(target, target);
                }
            }
        }, 450L);
        return true;
    }

    private void updateDeviceListUi() {
        int n = devices.size();
        if (deviceCountBadge != null) {
            deviceCountBadge.setText(String.valueOf(n));
            deviceCountBadge.setVisibility(n > 0 ? View.VISIBLE : View.GONE);
        }
        if (emptyState != null) emptyState.setVisibility(n == 0 ? View.VISIBLE : View.GONE);
        if (deviceRows != null) deviceRows.setVisibility(n == 0 ? View.GONE : View.VISIBLE);
        if (discoveryNote != null) {
            discoveryNote.setText(n == 0 ? R.string.devices_searching_note : R.string.devices_found_note);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Screen scaling (receiver + live push to the target being cast to)
    // ---------------------------------------------------------------------------------------------
    private void styleScaleChip(TextView tv, boolean selected, boolean focused) {
        tv.setTextColor(selected ? Color.WHITE : 0xFF93A9C6);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(RADIUS_DP));
        bg.setColor(selected ? 0xFF1C3B68 : COL_CARD);
        bg.setStroke(Math.max(focused ? 2 : 1, dp(1)),
                focused ? COL_ACCENT : (selected ? 0x33FFFFFF : 0x1FFFFFFF));
        tv.setBackground(bg);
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

    private TextView makeScaleChip(String label, final int mode) {
        TextView chip = tv(label, 12.5f, 0xFF93A9C6, true);
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(6), dp(10), dp(6), dp(10));
        chip.setFocusable(true);
        chip.setClickable(true);
        chip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onScaleChipClicked(mode);
            }
        });
        chip.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                updateScaleChipStyles();
            }
        });
        attachOkKey(chip);
        return chip;
    }

    private void onScaleChipClicked(int mode) {
        if (mode < 0 || mode > 2) return;
        scaleMode = mode;
        prefs.edit().putInt("mirror_scale_v3", mode).apply();
        ReceiverService rs = ReceiverService.getInstance();
        if (rs != null) rs.setScaleMode(mode);
        if (MirrorService.running) pushScaleToTv(mode);
        updateScaleChipStyles();
        String label = getString(R.string.scale_toast_format, scaleName(scaleMode));
        if (streaming) showToast(label, 1600);
        else Toast.makeText(this, label, Toast.LENGTH_SHORT).show();
    }

    private void updateScaleChipStyles() {
        if (scaleChips == null) return;
        for (int i = 0; i < 3; i++) {
            if (scaleChips[i] != null) {
                styleScaleChip(scaleChips[i], scaleMode == i, scaleChips[i].hasFocus());
            }
        }
    }

    /** Sender changed scaling while casting: tell the receiving device's HTTP server. */
    private void pushScaleToTv(final int mode) {
        if (!MirrorService.running) return;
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

    // ---------------------------------------------------------------------------------------------
    // Discovery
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
            if (!resumed) return;
            if (!discovering) {
                discovering = true;
                List<Device> found;
                try {
                    found = discoverOnce();
                } catch (Throwable t) {
                    found = new ArrayList<>();
                }
                final List<Device> results = found;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        discovering = false;
                        publishDevices(results);
                    }
                });
            }
            Handler h = discoveryHandler;
            if (h != null) h.postDelayed(this, 2200L);
        }
    };

    private List<Device> discoverOnce() {
        List<Device> results = new ArrayList<>();
        Set<String> seenHosts = new HashSet<>();
        byte[] msg = MirrorProto.DISCOVER_MSG.getBytes(StandardCharsets.UTF_8);
        List<DatagramSocket> sockets = new ArrayList<>();
        try {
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
                        if (parts.length < 4) continue;
                        String host = p.getAddress().getHostAddress();
                        if (isLocalHost(host)) continue;
                        String payload = parts[3];
                        String name = payload, model = "", type = "";
                        String[] fields = payload.split("\t", -1);
                        if (fields.length > 0) name = fields[0].trim();
                        if (fields.length > 1) model = fields[1].trim();
                        if (fields.length > 2) type = fields[2].trim();
                        if (name.isEmpty()) name = model.isEmpty() ? "LeanMirror" : model;
                        if (seenHosts.add(host)) {
                            Device d = new Device();
                            d.name = name;
                            d.host = host;
                            d.model = model;
                            d.type = type;
                            results.add(d);
                        }
                    } catch (SocketTimeoutException te) {
                    } catch (Throwable t) {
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

    private void publishDevices(List<Device> results) {
        long now = System.currentTimeMillis();
        boolean changed = false;
        // This device is always part of the grid (so it can be dragged as a source or target).
        String selfHost = localIp != null ? localIp : findLocalIp();
        if (selfHost != null && !selfHost.isEmpty()) {
            localIp = selfHost;
            String selfName = receiverName != null && !receiverName.trim().isEmpty()
                    ? receiverName
                    : (Build.MODEL != null && !Build.MODEL.trim().isEmpty() ? Build.MODEL : "LeanMirror");
            String selfModel = Build.MODEL == null ? "" : Build.MODEL.trim();
            String selfType = ReceiverService.deviceType(this);
            Device self = devices.get(selfHost);
            if (self == null) {
                self = new Device();
                self.host = selfHost;
                devices.put(selfHost, self);
                changed = true;
            }
            if (!self.local || !equals(self.name, selfName) || !equals(self.model, selfModel)
                    || !equals(self.type, selfType)) {
                self.local = true;
                self.name = selfName;
                self.model = selfModel;
                self.type = selfType;
                changed = true;
            }
            self.lastSeen = now;
        }
        for (Device d : results) {
            if (isLocalHost(d.host)) continue; // keep the synthesized local entry
            Device old = devices.get(d.host);
            if (old == null) {
                d.lastSeen = now;
                devices.put(d.host, d);
                changed = true;
            } else {
                if (!equals(old.name, d.name) || !equals(old.model, d.model) || !equals(old.type, d.type)) {
                    old.name = d.name;
                    old.model = d.model;
                    old.type = d.type;
                    changed = true;
                }
                old.lastSeen = now;
            }
        }
        Iterator<Map.Entry<String, Device>> it = devices.entrySet().iterator();
        while (it.hasNext()) {
            Device d = it.next().getValue();
            if (!d.local && now - d.lastSeen > 9000) {
                it.remove();
                changed = true;
            }
        }
        if (changed) {
            if (draggingDevice == null && remoteDragSource == null) rebuildDeviceGrid();
            else pendingGridRebuild = true;
        }
        updateDeviceListUi();
    }

    private static boolean equals(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private boolean isLocalHost(String host) {
        if (host == null) return false;
        if (host.equals(localIp)) return true;
        try {
            List<NetworkInterface> ifs = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface nif : ifs) {
                if (!nif.isUp()) continue;
                for (InetAddress a : Collections.list(nif.getInetAddresses())) {
                    if (a instanceof Inet4Address && host.equals(a.getHostAddress())) return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // ---------------------------------------------------------------------------------------------
    // Cast flow
    // ---------------------------------------------------------------------------------------------
    private void setLocalStatus(String text) {
        localStatus = text;
        if (statusView != null && !MirrorService.running) statusView.setText(text);
    }

    private void stopCasting() {
        if (!MirrorService.running) return;
        Intent stop = new Intent(this, MirrorService.class).setAction(MirrorService.ACTION_STOP);
        startService(stop);
        setLocalStatus(getString(R.string.status_stopping));
    }

    private void startCastTo(final String host, final String displayName) {
        if (host == null || host.trim().isEmpty()) return;
        final String target = host.trim();
        if (MirrorService.running) {
            Toast.makeText(this, R.string.toast_stop_first, Toast.LENGTH_SHORT).show();
            return;
        }
        boolean appMode = appModeSwitch != null && appModeSwitch.isChecked();
        if (appMode) {
            int pos = appSpinner != null ? appSpinner.getSelectedItemPosition() : -1;
            if (pos < 0 || pos >= appPackages.size()) {
                Toast.makeText(this, R.string.toast_pick_app, Toast.LENGTH_LONG).show();
                if (!settingsOpen) openSettings();
                return;
            }
            pendingAppPackage = appPackages.get(pos);
        } else {
            pendingAppPackage = null;
        }
        pendingHost = target;
        pendingHostName = displayName != null && !displayName.trim().isEmpty()
                ? displayName.trim() : target;
        boolean gameMode = isGameMode();
        int idx = bitrateSeek != null ? bitrateSeek.getProgress() : DEFAULT_BITRATE_INDEX;
        if (idx < 0 || idx >= BITRATE_MBPS.length) idx = DEFAULT_BITRATE_INDEX;
        bitrateIdx = idx;
        pendingBitrateMbps = clampBitrateForMode(BITRATE_MBPS[idx], gameMode);
        pendingHighLatency = !gameMode;
        saveQualityPrefs();
        prefs.edit().putString("last_host", target).putString("last_host_name", pendingHostName).apply();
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
            pendingHost = null;
            setLocalStatus(getString(R.string.status_capture_denied));
            return;
        }
        try {
            ReceiverService rs = ReceiverService.getInstance();
            if (rs != null && rs.isStreaming()) rs.disconnectClient();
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
            setLocalStatus(getString(R.string.status_starting_to,
                    pendingHostName != null ? pendingHostName : pendingHost));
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
            if (!resumed) return;
            updateRunningUi();
            mainHandler.postDelayed(this, 500L);
        }
    };

    private void setStatusDotColor(int color) {
        if (statusDot == null) return;
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(color);
        statusDot.setBackground(dot);
    }

    private void updateRunningUi() {
        boolean running = MirrorService.running;
        if (statusCard != null) {
            statusCard.setBackground(running
                    ? rounded(0xFF0F233A, 0x556FA8FF)
                    : rounded(COL_CARD, COL_STROKE));
        }
        if (stopButton != null) stopButton.setVisibility(running ? View.VISIBLE : View.GONE);
        setStatusDotColor(running ? 0xFF4ADE80 : 0xFF6FA8FF);
        if (running) {
            String host = MirrorService.targetHost;
            String name = prefs.getString("last_host_name", "");
            String st = MirrorService.statusText;
            if (statusView != null) {
                if (MirrorService.lastError && st != null && !st.isEmpty()) {
                    statusView.setText(st);
                } else if (st != null && !st.isEmpty()
                        && !st.equals(getString(R.string.status_starting))) {
                    statusView.setText(st);
                } else {
                    String shown = name == null || name.isEmpty() ? host : name;
                    statusView.setText(getString(st != null && st.equals(getString(R.string.status_starting))
                            ? R.string.status_mirroring_to : R.string.status_streaming_to, shown));
                }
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

    private static int bitrateIndex(int mbps) {
        for (int i = 0; i < BITRATE_MBPS.length; i++) {
            if (BITRATE_MBPS[i] == mbps) return i;
        }
        int best = 0;
        int bestDiff = Integer.MAX_VALUE;
        for (int i = 0; i < BITRATE_MBPS.length; i++) {
            int d = Math.abs(BITRATE_MBPS[i] - mbps);
            if (d < bestDiff) {
                bestDiff = d;
                best = i;
            }
        }
        return best;
    }

    private static int clampBitrateForMode(int mbps, boolean game) {
        int floor = game ? GAME_BITRATE_FLOOR_MBPS : MOVIE_BITRATE_FLOOR_MBPS;
        return mbps < floor ? floor : mbps;
    }

    private boolean isGameMode() {
        return gameModeSwitch != null && gameModeSwitch.isChecked();
    }

    private void updateBitrateUi() {
        boolean game = isGameMode();
        if (bitrateMinLabel != null) {
            bitrateMinLabel.setText(getString(R.string.bitrate_range_min,
                    game ? GAME_BITRATE_FLOOR_MBPS : MOVIE_BITRATE_FLOOR_MBPS));
        }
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
                .putInt("pref_bitrate_ver", 2)
                .putBoolean("pref_game_mode", gameModeSwitch != null && gameModeSwitch.isChecked())
                .apply();
    }

    private void updateAppPickerVisibility() {
        boolean show = appModeSwitch != null && appModeSwitch.isChecked();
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
            HashMap<String, String> best = new HashMap<>();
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
                Collections.sort(labels, java.text.Collator.getInstance());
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

    private void refreshAccessibilityUi() {
        if (a11yStatusView == null) return;
        boolean on = ControlAccessibilityService.isEnabled(this);
        a11yStatusView.setText(on ? R.string.a11y_status_on : R.string.a11y_status_off);
        a11yStatusView.setTextColor(on ? 0xFF6EE7A8 : 0xFFF5B85B);
    }

    private void openAccessibilitySettings() {
        try {
            Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable t) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Throwable ignored) {
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Receiver integration
    // ---------------------------------------------------------------------------------------------
    private void attachOutputSurface() {
        ReceiverService rs = ReceiverService.getInstance();
        if (rs != null && outputSurface != null && outputSurface.isValid()) {
            rs.setOutputSurface(outputSurface, outputW, outputH);
        }
    }

    private void syncReceiverState() {
        ReceiverService rs = ReceiverService.getInstance();
        if (rs == null) return;
        boundReceiver = rs;
        server = rs.getServer();
        videoW = rs.getVideoW();
        videoH = rs.getVideoH();
        applyReceiverScale(rs.getScaleMode(), rs.getScaleX(), rs.getScaleY());
        boolean st = rs.isStreaming();
        if (st != streaming) onMirrorState(st, st ? "Connected" : "idle");
        else updateReceiverUi(st);
        attachOutputSurface();
    }

    private void updateReceiverUi(boolean st) {
        if (homePane != null) homePane.setVisibility(st || settingsOpen ? View.GONE : View.VISIBLE);
        if (tvPane != null) tvPane.setVisibility(st ? View.VISIBLE : View.GONE);
        if (settingsPane != null) {
            settingsPane.setVisibility(!st && settingsOpen ? View.VISIBLE : View.GONE);
        }
        if (st && tvPane != null) tvPane.requestFocus();
    }

    private void applyReceiverScale(int mode, float sx, float sy) {
        scaleMode = mode;
        curScaleX = sx;
        curScaleY = sy;
        updateScaleChipStyles();
    }

    private final ReceiverService.UiListener receiverUiListener = new ReceiverService.UiListener() {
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
            if (!resumed) return;
            ReceiverService cur = ReceiverService.getInstance();
            if (cur != null && cur != boundReceiver) {
                syncReceiverState();
            }
            String ip = findLocalIp();
            if ((ip == null) != (localIp == null) || (ip != null && !ip.equals(localIp))) {
                localIp = ip;
                updateLocalDeviceLabels();
            }
            mainHandler.postDelayed(this, 1000L);
        }
    };

    private final BroadcastReceiver wifiReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            localIp = findLocalIp();
            updateLocalDeviceLabels();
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

    // ---- receiver events (main thread, forwarded by ReceiverService.UiListener) ----
    public void onMirrorState(boolean nowStreaming, String message) {
        boolean was = streaming;
        streaming = nowStreaming;
        if (nowStreaming) {
            // A device receives from another host, so stop any outgoing session on this device.
            if (MirrorService.running) {
                try {
                    startService(new Intent(this, MirrorService.class).setAction(MirrorService.ACTION_STOP));
                } catch (Throwable ignored) {
                }
            }
            if (settingsOpen) {
                settingsOpen = false;
                hideKeyboard();
            }
            cursorU = 0.5f;
            cursorV = 0.5f;
            lastHoverHandledTime = -1L;
            lastClickHandledTime = -1L;
            mouseButtonDown = false;
            mouseDragging = false;
            okHeld = false;
            okDragging = false;
            rotateHintShown = false;
            updateReceiverUi(true);
            showToast(getString(R.string.mirror_connected_hint, scaleName(scaleMode)), 4200);
        } else {
            updateReceiverUi(false);
            if (was) {
                updateRunningUi();
                refreshAccessibilityUi();
                maybeAutoCheckUpdates();
                mainHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        focusDefault();
                    }
                }, 150L);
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

    // ---------------------------------------------------------------------------------------------
    // Back handling (gear/settings first, then receiver forwarding/disconnect, then exit)
    // ---------------------------------------------------------------------------------------------
    @Override
    public void onBackPressed() {
        if (updateDialog != null) {
            // Back closes only cancelable update modals; a running download keeps the modal up.
            if (updateDialogCancelable) dismissUpdateDialog();
            return;
        }
        if (draggingDevice != null || remoteDragSource != null) {
            cancelDrag();
            return;
        }
        if (settingsOpen) {
            closeSettings();
            return;
        }
        if (streaming) {
            if (isTv && server != null) {
                server.sendControlBack();
            } else {
                ReceiverService rs = ReceiverService.getInstance();
                if (rs != null) rs.disconnectClient();
            }
            return;
        }
        super.onBackPressed();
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


    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (isTv) {
            int kc = event.getKeyCode();
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                // Raw key trace (before focus/view handling) so any remote's keys can be mapped.
            }
            if (updateDialog != null && kc != KeyEvent.KEYCODE_HOME && kc != KeyEvent.KEYCODE_POWER) {
                // The update modal is the topmost layer: D-pad/OK/Back drive its buttons even if a
                // cast is active behind it, instead of being forwarded to the phone.
                return super.dispatchKeyEvent(event);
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
        if (!isTv || !streaming || server == null || updateDialog != null) return false;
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
        if (!isTv || !streaming || server == null || updateDialog != null) return false;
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
            case KeyEvent.KEYCODE_MENU:
                // Cycle the TV scaling live during the cast (Fill 16:9 -> Fit -> Stretch).
                if (event.getRepeatCount() == 0) {
                    onScaleChipClicked((scaleMode + 1) % 3);
                }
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

    // ---------------------------------------------------------------------------------------------
    // OTA updates (GitHub Releases, same release contract as RTA 31 / Universal EQ)
    // ---------------------------------------------------------------------------------------------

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

    /**
     * App-styled modal used by every update flow (prompt, download progress, install permission,
     * error). It is attached to rootFrame as the topmost layer (dimmed scrim + centered rounded
     * card) and replaces the native AlertDialog chrome. Only one instance is tracked by
     * updateDialog at a time so auto/manual checks never clash.
     */
    private final class UpdateModal {
        final FrameLayout overlay;
        final LinearLayout card;
        final TextView titleView;
        final TextView subtitleView;
        final TextView messageView;
        final TextView progressView;
        final ProgressBar progressBar;
        final LinearLayout progressBox;
        final LinearLayout actions;
        final boolean cancelable;
        TextView primaryAction;

        UpdateModal(boolean cancelable) {
            this.cancelable = cancelable;
            overlay = new FrameLayout(MainActivity.this);
            overlay.setBackgroundColor(0xB3000000);
            overlay.setClickable(true);
            overlay.setFocusable(true);
            overlay.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (cancelable && updateDialog == overlay) dismissUpdateDialog();
                }
            });

            card = new LinearLayout(MainActivity.this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(22), dp(20), dp(22), dp(18));
            card.setBackground(rounded(COL_CARD, 0x33FFFFFF));
            card.setClickable(true);
            card.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    // Swallow clicks on the card so only the scrim dismisses a cancelable modal.
                }
            });

            titleView = tv("", 20, Color.WHITE, true);
            titleView.setLineSpacing(0, 1.05f);
            card.addView(titleView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            subtitleView = tv("", 13, COL_ACCENT, true);
            LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            subLp.topMargin = dp(3);
            card.addView(subtitleView, subLp);

            // Notes can be long: scroll inside the card, capped to 42% of the screen height.
            ScrollView scroll = new ScrollView(MainActivity.this) {
                @Override
                protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                    int maxH = Math.max(dp(80),
                            Math.round(getResources().getDisplayMetrics().heightPixels * 0.42f));
                    super.onMeasure(widthMeasureSpec,
                            View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST));
                }
            };
            scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
            scroll.setClipToPadding(false);
            LinearLayout content = new LinearLayout(MainActivity.this);
            content.setOrientation(LinearLayout.VERTICAL);
            messageView = tv("", 14, 0xFFC8D6E8, false);
            messageView.setLineSpacing(0, 1.18f);
            content.addView(messageView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            progressBox = new LinearLayout(MainActivity.this);
            progressBox.setOrientation(LinearLayout.VERTICAL);
            progressView = tv("", 13.5f, COL_MUTED, false);
            progressBox.addView(progressView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            progressBar = new ProgressBar(MainActivity.this, null,
                    android.R.attr.progressBarStyleHorizontal);
            progressBar.setMax(100);
            progressBar.setIndeterminate(false);
            progressBar.setProgress(0);
            progressBar.setProgressTintList(android.content.res.ColorStateList.valueOf(COL_ACCENT));
            progressBar.setProgressBackgroundTintList(
                    android.content.res.ColorStateList.valueOf(0xFF1E3554));
            progressBar.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(COL_ACCENT));
            LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(8));
            pbLp.topMargin = dp(12);
            progressBox.addView(progressBar, pbLp);
            content.addView(progressBox, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            scroll.addView(content, new ScrollView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            scrollLp.topMargin = dp(12);
            card.addView(scroll, scrollLp);

            actions = new LinearLayout(MainActivity.this);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            actLp.topMargin = dp(18);
            card.addView(actions, actLp);
        }

        void setText(String title, String subtitle, String message) {
            titleView.setText(title);
            boolean hasSub = subtitle != null && !subtitle.isEmpty();
            subtitleView.setText(hasSub ? subtitle : "");
            subtitleView.setVisibility(hasSub ? View.VISIBLE : View.GONE);
            boolean hasMsg = message != null && !message.isEmpty();
            messageView.setText(hasMsg ? message : "");
            messageView.setVisibility(hasMsg ? View.VISIBLE : View.GONE);
            progressBox.setVisibility(View.GONE);
        }

        void showProgress(String status, int percent, boolean indeterminate) {
            messageView.setVisibility(View.GONE);
            subtitleView.setVisibility(View.GONE);
            progressBox.setVisibility(View.VISIBLE);
            progressView.setText(status);
            progressBar.setIndeterminate(indeterminate);
            if (!indeterminate) progressBar.setProgress(Math.max(0, Math.min(100, percent)));
        }

        /** Adds a button; the first button added receives TV focus when the modal opens. */
        TextView addAction(String label, boolean primary, View.OnClickListener click) {
            TextView b = primary ? primaryButton(label, click) : textButton(label, click);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (actions.getChildCount() > 0) lp.leftMargin = dp(10);
            actions.addView(b, lp);
            if (primaryAction == null) primaryAction = b;
            return b;
        }

        void show() {
            if (rootFrame == null || isFinishing()) return;
            // Only one update modal at a time.
            dismissUpdateDialog();
            int screenW = getResources().getDisplayMetrics().widthPixels;
            int cardW = Math.min(dp(520), screenW - dp(40));
            FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                    cardW, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
            overlay.addView(card, cardLp);
            updateDialog = overlay;
            updateDialogCancelable = cancelable;
            rootFrame.addView(overlay, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            overlay.setAlpha(0f);
            overlay.animate().alpha(1f).setDuration(150L).start();
            if (isTv) {
                final View target = primaryAction != null ? primaryAction
                        : (actions.getChildCount() > 0 ? actions.getChildAt(0) : null);
                if (target != null) {
                    target.post(new Runnable() {
                        @Override
                        public void run() {
                            if (updateDialog == overlay) target.requestFocus();
                        }
                    });
                }
            }
        }
    }

    /** Removes the current in-app update modal (if any) and restores TV focus. */
    private void dismissUpdateDialog() {
        View d = updateDialog;
        updateDialog = null;
        updateDialogCancelable = false;
        if (d != null) {
            try {
                ViewGroup parent = d.getParent() instanceof ViewGroup ? (ViewGroup) d.getParent() : null;
                if (parent != null) parent.removeView(d);
            } catch (Throwable ignored) {
            }
        }
        if (isTv && !streaming) {
            if (settingsOpen && closeSettingsButton != null) closeSettingsButton.requestFocus();
            else focusDefault();
        }
    }

    private void showUpdatePrompt(final OtaUpdater.UpdateInfo info) {
        if (isFinishing() || updateDialog != null) return;
        String notes = info.notes != null && !info.notes.trim().isEmpty()
                ? info.notes.trim() : getString(R.string.update_notes_fallback);
        final UpdateModal modal = new UpdateModal(true);
        modal.setText(getString(R.string.update_title),
                getString(R.string.update_version, info.versionName),
                notes + "\n\n" + getString(R.string.update_prompt));
        modal.addAction(getString(R.string.update_now), true, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startUpdateDownload(info);
            }
        });
        modal.addAction(getString(R.string.update_later), false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (prefs != null) {
                    prefs.edit().putLong("updateDismissedVersion", info.versionCode).apply();
                }
                dismissUpdateDialog();
            }
        });
        modal.show();
    }

    private void startUpdateDownload(final OtaUpdater.UpdateInfo info) {
        if (isFinishing()) return;
        final UpdateModal modal = new UpdateModal(false);
        modal.setText(getString(R.string.update_title),
                getString(R.string.update_version, info.versionName), "");
        modal.showProgress(getString(R.string.update_downloading, 0), 0, false);
        modal.show();
        final View progress = updateDialog; // identity token for the download callbacks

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
                                        modal.showProgress(getString(R.string.update_downloading, percent),
                                                percent, false);
                                    } else {
                                        modal.showProgress(getString(R.string.update_verifying), 0, true);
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
                            if (updateDialog == progress) dismissUpdateDialog();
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
                            if (updateDialog == progress) dismissUpdateDialog();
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
        final UpdateModal modal = new UpdateModal(true);
        modal.setText(getString(R.string.update_title), "", getString(R.string.update_permission));
        modal.addAction(getString(R.string.update_settings), true, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dismissUpdateDialog();
                try {
                    new OtaUpdater(getApplicationContext()).openInstallSettings();
                } catch (Throwable ignored) {
                }
            }
        });
        modal.addAction(getString(R.string.update_later), false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dismissUpdateDialog();
            }
        });
        modal.show();
    }

    private void showUpdateError(String message) {
        if (isFinishing() || updateDialog != null) return;
        final UpdateModal modal = new UpdateModal(true);
        modal.setText(getString(R.string.update_title), "",
                getString(R.string.update_error, message == null ? "" : message));
        modal.addAction(getString(android.R.string.ok), false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dismissUpdateDialog();
            }
        });
        modal.show();
    }
}
