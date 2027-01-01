package com.by2314.tailremote;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

public class TouchService extends AccessibilityService {
    private static final String TAG = "TouchService";
    private static final long SEGMENT_MS = 35;
    public static volatile TouchService instance;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Object gestureLock = new Object();
    private boolean down;
    private boolean strokeActive;
    private float startX;
    private float startY;
    private float targetX;
    private float targetY;
    private GestureDescription.StrokeDescription lastStroke;

    @Override public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override public boolean onUnbind(android.content.Intent intent) {
        resetGestureState();
        instance = null;
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        resetGestureState();
        instance = null;
        super.onDestroy();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {}
    @Override public void onInterrupt() { resetGestureState(); }

    private void resetGestureState() {
        synchronized (gestureLock) {
            down = false;
            strokeActive = false;
            lastStroke = null;
        }
    }

    private void pointerDown(float x, float y) {
        synchronized (gestureLock) {
            down = true;
            lastStroke = null;
            startX = x; startY = y;
            targetX = x; targetY = y;
            pumpGestureLocked();
        }
    }

    private void pointerMove(float x, float y) {
        synchronized (gestureLock) {
            if (!down) return;
            targetX = x; targetY = y;
            pumpGestureLocked();
        }
    }

    private void pointerUp(float x, float y) {
        synchronized (gestureLock) {
            targetX = x; targetY = y;
            down = false;
            pumpGestureLocked();
        }
    }

    private void pumpGestureLocked() {
        if (strokeActive) return;
        if (down) {
            Path path = new Path();
            path.moveTo(startX, startY);
            if (Math.hypot(targetX - startX, targetY - startY) > 0.5f) path.lineTo(targetX, targetY);
            else path.lineTo(startX, startY);
            GestureDescription.StrokeDescription stroke;
            if (lastStroke == null) stroke = new GestureDescription.StrokeDescription(path, 0, SEGMENT_MS, true);
            else stroke = lastStroke.continueStroke(path, 0, SEGMENT_MS, true);
            lastStroke = stroke;
            startX = targetX; startY = targetY;
            strokeActive = true;
            dispatch(stroke, true);
        } else if (lastStroke != null) {
            Path path = new Path();
            path.moveTo(startX, startY);
            path.lineTo(targetX, targetY);
            GestureDescription.StrokeDescription stroke = lastStroke.continueStroke(path, 0, 50, false);
            lastStroke = null;
            strokeActive = true;
            dispatch(stroke, false);
        } else {
            tap(targetX, targetY);
        }
    }

    private void tap(float x, float y) {
        Path p = new Path();
        p.moveTo(x, y);
        p.lineTo(x, y);
        dispatchSingle(new GestureDescription.StrokeDescription(p, 0, 45, false));
    }

    private void dispatch(GestureDescription.StrokeDescription stroke, boolean continuing) {
        try {
            GestureDescription gd = new GestureDescription.Builder().addStroke(stroke).build();
            dispatchGesture(gd, new GestureResultCallback() {
                @Override public void onCompleted(GestureDescription gestureDescription) {
                    synchronized (gestureLock) {
                        strokeActive = false;
                        pumpGestureLocked();
                    }
                }
                @Override public void onCancelled(GestureDescription gestureDescription) {
                    synchronized (gestureLock) {
                        strokeActive = false;
                        down = false;
                        lastStroke = null;
                    }
                }
            }, mainHandler);
        } catch (Exception e) {
            Log.w(TAG, "dispatchGesture failed", e);
            synchronized (gestureLock) {
                strokeActive = false;
                down = false;
                lastStroke = null;
            }
        }
    }

    private void dispatchSingle(GestureDescription.StrokeDescription stroke) {
        try {
            GestureDescription gd = new GestureDescription.Builder().addStroke(stroke).build();
            dispatchGesture(gd, null, null);
        } catch (Exception e) {
            Log.w(TAG, "tap dispatch failed", e);
        }
    }

    private void swipe(float x1, float y1, float x2, float y2, long durationMs) {
        Path path = new Path();
        path.moveTo(x1, y1);
        if (Math.hypot(x2 - x1, y2 - y1) > 6) path.lineTo(x2, y2);
        dispatchSingle(new GestureDescription.StrokeDescription(path, 0, Math.max(40, durationMs), false));
    }

    public void globalAction(int action) {
        performGlobalAction(action);
    }

    private void insertText(String text) {
        if (text == null || text.isEmpty()) return;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        AccessibilityNodeInfo node = null;
        try {
            if (root != null) node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (node == null && root != null) node = findEditable(root);
            if (node == null) return;
            CharSequence oldSeq = node.getText();
            String old = oldSeq == null ? "" : oldSeq.toString();
            int selStart = clamp(node.getTextSelectionStart(), 0, old.length());
            int selEnd = clamp(node.getTextSelectionEnd(), 0, old.length());
            if (selStart < 0 || selEnd < 0) { selStart = old.length(); selEnd = old.length(); }
            int a = Math.min(selStart, selEnd);
            int b = Math.max(selStart, selEnd);
            String updated = old.substring(0, a) + text + old.substring(b);
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated);
            if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                int newPos = a + text.length();
                Bundle sel = new Bundle();
                sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, newPos);
                sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, newPos);
                node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel);
            }
        } catch (Exception e) {
            Log.w(TAG, "insertText failed", e);
        } finally {
            try { if (node != null) node.recycle(); } catch (Exception ignored) {}
            try { if (root != null) root.recycle(); } catch (Exception ignored) {}
        }
    }

    private void backspace() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        AccessibilityNodeInfo node = null;
        try {
            if (root != null) node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (node == null && root != null) node = findEditable(root);
            if (node == null) return;
            CharSequence oldSeq = node.getText();
            String old = oldSeq == null ? "" : oldSeq.toString();
            int selStart = clamp(node.getTextSelectionStart(), 0, old.length());
            int selEnd = clamp(node.getTextSelectionEnd(), 0, old.length());
            if (selStart < 0 || selEnd < 0) { selStart = old.length(); selEnd = old.length(); }
            int a = Math.min(selStart, selEnd);
            int b = Math.max(selStart, selEnd);
            if (a == b) {
                if (a <= 0) return;
                a = old.offsetByCodePoints(a, -1);
            }
            String updated = old.substring(0, a) + old.substring(b);
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated);
            if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                Bundle sel = new Bundle();
                sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, a);
                sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, a);
                node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel);
            }
        } catch (Exception e) {
            Log.w(TAG, "backspace failed", e);
        } finally {
            try { if (node != null) node.recycle(); } catch (Exception ignored) {}
            try { if (root != null) root.recycle(); } catch (Exception ignored) {}
        }
    }

    private static AccessibilityNodeInfo findEditable(AccessibilityNodeInfo root) {
        if (root == null) return null;
        try {
            if (root.isEditable() && root.isVisibleToUser()) return root;
            for (int i = 0; i < root.getChildCount(); i++) {
                AccessibilityNodeInfo child = root.getChild(i);
                AccessibilityNodeInfo found = findEditable(child);
                if (found != null) {
                    if (child != null && found != child) child.recycle();
                    return found;
                }
                if (child != null) child.recycle();
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static int clamp(int v, int lo, int hi) { return v < lo ? lo : Math.min(v, hi); }

    private void handleKey(String code, int mods) {
        if (code == null) return;
        switch (code) {
            case "Backspace": backspace(); break;
            case "Escape": globalAction(GLOBAL_ACTION_BACK); break;
            case "Home": globalAction(GLOBAL_ACTION_HOME); break;
            case "Enter":
            case "NumpadEnter":
                insertText("\n");
                break;
            default: break;
        }
    }

    public void handleBinary(byte[] data) {
        if (data == null || data.length < 3) return;
        int type = data[0] & 0xff;
        float sx = HostService.displayWidth() > 0 ? HostService.displayWidth()
                : getResources().getDisplayMetrics().widthPixels;
        float sy = HostService.displayHeight() > 0 ? HostService.displayHeight()
                : getResources().getDisplayMetrics().heightPixels;
        if (type == 1 && data.length >= 6) {
            float x = u16(data, 2) / 65535f * sx;
            float y = u16(data, 4) / 65535f * sy;
            pointerMove(x, y);
        } else if ((type == 2 || type == 3) && data.length >= 7) {
            float x = u16(data, 3) / 65535f * sx;
            float y = u16(data, 5) / 65535f * sy;
            if (type == 2) pointerDown(x, y); else pointerUp(x, y);
        } else if (type == 4 && data.length >= 15 && (data[2] & 0x02) != 0) {
            float cx = u16(data, 3) / 65535f * sx;
            float cy = u16(data, 5) / 65535f * sy;
            float dy = ByteBuffer.wrap(data, 11, 4).order(ByteOrder.LITTLE_ENDIAN).getFloat();
            if (Math.abs(dy) > 0.01f) {
                float dist = Math.min(180f, Math.max(40f, Math.abs(dy) * 40f));
                float fromY = dy > 0 ? cy + dist / 2f : cy - dist / 2f;
                float toY = dy > 0 ? cy - dist / 2f : cy + dist / 2f;
                swipe(cx, fromY, cx, toY, 100);
            }
        } else if ((type == 5 || type == 6) && data.length >= 4) {
            if (type == 5) {
                int mods = data[1] & 0xff;
                int len = data[3] & 0xff;
                if (len > 0 && 4 + len <= data.length) {
                    String code = new String(data, 4, len, StandardCharsets.UTF_8);
                    handleKey(code, mods);
                }
            }
        } else if (type == 7 && data.length >= 3) {
            int len = u16(data, 1);
            if (len > 0 && 3 + len <= data.length) {
                insertText(new String(data, 3, len, StandardCharsets.UTF_8));
            }
        }
    }

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }
}