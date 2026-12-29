package com.leanhome.mirror;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.accessibilityservice.GestureDescription.StrokeDescription;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

/**
 * Optional helper service that lets the TV remote / air mouse / keyboard control the phone:
 *  - dispatchGesture() taps at the cursor position and live click-and-drag strokes
 *  - performGlobalAction() for Back / Home / Recents
 *  - ACTION_SET_TEXT / ACTION_IME_ENTER for text keys sent from the TV (QWERTY keyboard)
 * Enabled by the user in Android Settings > Accessibility > LeanMirror (no ADB needed);
 * mirroring itself works without it, only remote control requires it.
 */
public class ControlAccessibilityService extends AccessibilityService {
    /** Duration of one continued stroke segment while dragging (ms). */
    private static final long DRAG_SEGMENT_MS = 24L;

    private static volatile ControlAccessibilityService instance;

    /** True when the user enabled LeanMirror in Settings > Accessibility (normal user flow). */
    public static boolean isEnabled(Context context) {
        if (instance != null) return true;
        try {
            ComponentName cn = new ComponentName(context, ControlAccessibilityService.class);
            String enabled = Settings.Secure.getString(context.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null) return false;
            String full = cn.flattenToString();
            String shortName = cn.flattenToShortString();
            for (String part : enabled.split(":")) {
                String s = part.trim();
                if (s.equalsIgnoreCase(full) || s.equalsIgnoreCase(shortName)) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }
    private volatile Handler mainHandler;

    // ---- drag state: main thread only ----
    private boolean dragActive = false;     // true from start until the release stroke completes
    private boolean dragFinishing = false;  // release requested; final stroke not dispatched yet
    private boolean finalInFlight = false;  // final (willContinue=false) stroke is being dispatched
    private StrokeDescription lastStroke;   // stroke that the next segment continues
    private float dragX, dragY;             // end of the last dispatched stroke (px)
    private float dragTargetX, dragTargetY; // latest pointer position requested by the TV

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        mainHandler = new Handler(Looper.getMainLooper());
        instance = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
        cancelDrag();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        cancelDrag();
        if (instance == this) instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        cancelDrag();
        if (instance == this) instance = null;
        super.onDestroy();
    }

    private void runOnMain(Runnable r) {
        Handler h = mainHandler;
        if (h == null) {
            h = new Handler(Looper.getMainLooper());
            mainHandler = h;
        }
        h.post(r);
    }

    // ---------------------------------------------------------------------------------------------
    // Tap / confirm
    // ---------------------------------------------------------------------------------------------

    /** Taps at the given physical screen coordinates (pixels, current rotation) via touch injection. */
    public static void tap(final float x, final float y) {
        final ControlAccessibilityService s = instance;
        if (s == null) {
            return;
        }
        s.runOnMain(new Runnable() {
            @Override
            public void run() {
                s.tapWhenFree(x, y, 0);
            }
        });
    }

    /** Waits for a running drag chain to finish so a tap cannot cancel its release stroke. */
    private void tapWhenFree(final float x, final float y, final int wait) {
        if (dragActive) {
            if (wait < 20) {
                mainHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        tapWhenFree(x, y, wait + 1);
                    }
                }, 15);
            }
            return;
        }
        dispatchTapNow(x, y);
    }

    private void dispatchTapNow(float x, float y) {
        boolean ok = false;
        try {
            Path p = new Path();
            p.moveTo(x, y);
            GestureDescription g = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(p, 0, 55))
                    .build();
            ok = dispatchGesture(g, null, null);
        } catch (Throwable t) {
        }
        if (ok) {
            return;
        }
        // Compatibility fallback when gesture injection is unavailable: click the accessibility
        // node under the cursor (touch simulation is still tried first).
        clickNodeAt(this, x, y);
    }

    /**
     * Smart OK / Enter: when an editable text field is focused, trigger the IME action
     * (search / send / newline); otherwise behave like a normal tap at the cursor.
     */
    public static void confirm(final float x, final float y) {
        final ControlAccessibilityService s = instance;
        if (s == null) {
            return;
        }
        s.runOnMain(new Runnable() {
            @Override
            public void run() {
                s.confirmWhenFree(x, y, 0);
            }
        });
    }

    private void confirmWhenFree(final float x, final float y, final int wait) {
        if (dragActive) {
            if (wait < 20) {
                mainHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        confirmWhenFree(x, y, wait + 1);
                    }
                }, 15);
            }
            return;
        }
        boolean entered = false;
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            AccessibilityNodeInfo node = root != null ? root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) : null;
            if (node != null && node.isEditable()) {
                entered = imeEnter(node);
            }
        } catch (Throwable t) {
        }
        if (!entered) {
            dispatchTapNow(x, y);
        }
    }

    private static boolean imeEnter(AccessibilityNodeInfo node) {
        try {
            AccessibilityNodeInfo.AccessibilityAction enter =
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER;
            if (node.getActionList().contains(enter) && node.performAction(enter.getId())) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        } catch (Throwable t) {
            return false;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Click and drag: chained continued strokes keep the touch down between segments
    // ---------------------------------------------------------------------------------------------

    public static void dragStart(final float x, final float y) {
        final ControlAccessibilityService s = instance;
        if (s == null) {
            return;
        }
        s.runOnMain(new Runnable() {
            @Override
            public void run() {
                s.startDrag(x, y);
            }
        });
    }

    public static void dragMove(final float x, final float y) {
        final ControlAccessibilityService s = instance;
        if (s == null) return;
        s.runOnMain(new Runnable() {
            @Override
            public void run() {
                if (s.dragActive && !s.dragFinishing) {
                    s.dragTargetX = x;
                    s.dragTargetY = y;
                }
            }
        });
    }

    public static void dragEnd(final float x, final float y) {
        final ControlAccessibilityService s = instance;
        if (s == null) return;
        s.runOnMain(new Runnable() {
            @Override
            public void run() {
                if (!s.dragActive) return;
                s.dragTargetX = x;
                s.dragTargetY = y;
                s.dragFinishing = true;
            }
        });
    }

    /** Releases any drag in progress at its current position (service stop / stream lost). */
    public static void cancelDrag() {
        final ControlAccessibilityService s = instance;
        if (s == null) return;
        s.runOnMain(new Runnable() {
            @Override
            public void run() {
                if (!s.dragActive || s.dragFinishing) return;
                s.dragTargetX = s.dragX;
                s.dragTargetY = s.dragY;
                s.dragFinishing = true;
            }
        });
    }

    private void startDrag(float x, float y) {
        if (dragActive) {
            resetDrag(); // the new gesture below cancels the old continuous gesture
        }
        dragActive = true;
        dragFinishing = false;
        finalInFlight = false;
        dragX = dragTargetX = x;
        dragY = dragTargetY = y;
        Path p = new Path();
        p.moveTo(x, y);
        StrokeDescription first;
        try {
            first = new StrokeDescription(p, 0, DRAG_SEGMENT_MS, true);
        } catch (Throwable t) {
            resetDrag();
            return;
        }
        lastStroke = first;
        if (!dispatchDragStroke(first)) {
            resetDrag();
            return;
        }
    }

    private boolean dispatchDragStroke(StrokeDescription stroke) {
        try {
            GestureDescription g = new GestureDescription.Builder().addStroke(stroke).build();
            return dispatchGesture(g, new GestureResultCallback() {
                @Override
                public void onCompleted(GestureDescription gestureDescription) {
                    onDragSegmentCompleted();
                }

                @Override
                public void onCancelled(GestureDescription gestureDescription) {
                    if (dragActive) {
                        resetDrag();
                    }
                }
            }, mainHandler);
        } catch (Throwable t) {
            return false;
        }
    }

    private void onDragSegmentCompleted() {
        if (!dragActive) return;
        if (finalInFlight) {
            // Release stroke finished: the touch is up.
            resetDrag();
            return;
        }
        StrokeDescription prev = lastStroke;
        if (prev == null) {
            resetDrag();
            return;
        }
        boolean willContinue = !dragFinishing;
        float nx = dragTargetX, ny = dragTargetY;
        boolean moves = Math.abs(nx - dragX) > 0.01f || Math.abs(ny - dragY) > 0.01f;
        Path p = new Path();
        p.moveTo(dragX, dragY);
        if (moves) p.lineTo(nx, ny);
        StrokeDescription next;
        try {
            next = prev.continueStroke(p, 0, DRAG_SEGMENT_MS, willContinue);
        } catch (Throwable t) {
            resetDrag();
            return;
        }
        dragX = nx;
        dragY = ny;
        lastStroke = next;
        if (!willContinue) finalInFlight = true;
        if (!dispatchDragStroke(next)) {
            resetDrag();
        }
    }

    private void resetDrag() {
        dragActive = false;
        dragFinishing = false;
        finalInFlight = false;
        lastStroke = null;
    }

    // ---------------------------------------------------------------------------------------------
    // Node helpers / text / global actions
    // ---------------------------------------------------------------------------------------------

    private static boolean clickNodeAt(AccessibilityService s, float x, float y) {
        try {
            AccessibilityNodeInfo root = s.getRootInActiveWindow();
            if (root == null) return false;
            AccessibilityNodeInfo best = findClickableAt(root, (int) x, (int) y, 0);
            if (best == null) return false;
            return best.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Deepest clickable node whose screen bounds contain (x, y). */
    private static AccessibilityNodeInfo findClickableAt(AccessibilityNodeInfo n, int x, int y, int depth) {
        if (n == null || depth > 24) return null;
        try {
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            if (r.width() <= 0 || r.height() <= 0 || !r.contains(x, y)) return null;
            AccessibilityNodeInfo best = null;
            int count = n.getChildCount();
            for (int i = 0; i < count; i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                AccessibilityNodeInfo sub = findClickableAt(c, x, y, depth + 1);
                if (sub != null) best = sub;
            }
            if (best != null) return best;
            return n.isClickable() ? n : null;
        } catch (Throwable t) {
            return null;
        }
    }

    public static void globalAction(int action) {
        ControlAccessibilityService s = instance;
        if (s == null) {
            return;
        }
        try {
            s.performGlobalAction(action);
        } catch (Throwable t) {
        }
    }

    /** Appends text to the focused editable field; uses "\b" for backspace and "\n" for enter. */
    public static boolean typeText(String input) {
        ControlAccessibilityService s = instance;
        if (s == null || input == null || input.isEmpty()) return false;
        try {
            AccessibilityNodeInfo root = s.getRootInActiveWindow();
            if (root == null) return false;
            AccessibilityNodeInfo node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (node == null || !node.isEditable()) {
                node = findEditable(root, 0);
            }
            if (node == null) return false;
            if ("\n".equals(input)) {
                imeEnter(node);
                return true;
            }
            CharSequence curCs = node.getText();
            String cur = curCs == null ? "" : curCs.toString();
            if ("\b".equals(input)) {
                if (cur.length() == 0) return false;
                cur = cur.substring(0, cur.length() - 1);
            } else {
                cur = cur + input;
            }
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, cur);
            args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cur.length());
            args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cur.length());
            boolean ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            if (!ok) {
                // Some editable nodes reject the selection arguments: retry with just the text.
                Bundle plain = new Bundle();
                plain.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, cur);
                ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, plain);
            }
            return ok;
        } catch (Throwable t) {
            return false;
        }
    }

    private static AccessibilityNodeInfo findEditable(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > 12) return null;
        if (n.isEditable()) return n;
        int count = n.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c == null) continue;
            AccessibilityNodeInfo r = findEditable(c, depth + 1);
            if (r != null) return r;
        }
        return null;
    }
}
