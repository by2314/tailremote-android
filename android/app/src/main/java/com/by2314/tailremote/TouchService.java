package com.by2314.tailremote;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.view.accessibility.AccessibilityEvent;

public class TouchService extends AccessibilityService {
    public static volatile TouchService instance;
    private float downX;
    private float downY;
    private long downTime;
    private boolean pressed;

    @Override public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override public boolean onUnbind(android.content.Intent intent) {
        instance = null;
        return super.onUnbind(intent);
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {}
    @Override public void onInterrupt() {}

    public void pointerDown(float x, float y) {
        downX = x; downY = y; downTime = System.currentTimeMillis(); pressed = true;
    }

    public void pointerMove(float x, float y) {
        /* Gesture paths are committed on release to keep dispatch latency minimal. */
        downX = x; downY = y;
    }

    public void pointerUp(float x, float y) {
        if (!pressed) { tap(x, y); return; }
        pressed = false;
        float dx = x - downX, dy = y - downY;
        long duration = Math.max(40, System.currentTimeMillis() - downTime);
        Path path = new Path();
        path.moveTo(downX, downY);
        if (Math.hypot(dx, dy) > 12) path.lineTo(x, y);
        dispatch(path, Math.min(600, duration));
    }

    public void tap(float x, float y) {
        Path p = new Path();
        p.moveTo(x, y);
        dispatch(p, 45);
    }

    private void dispatch(Path path, long durationMs) {
        GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(path, 0, durationMs);
        dispatchGesture(new GestureDescription.Builder().addStroke(stroke).build(), null, null);
    }

    public void globalAction(int action) {
        performGlobalAction(action);
    }

    public void handleBinary(byte[] data) {
        if (data == null || data.length < 6) return;
        int type = data[0] & 0xff;
        float sx = getResources().getDisplayMetrics().widthPixels;
        float sy = getResources().getDisplayMetrics().heightPixels;
        if (type == 1 && data.length >= 6) {
            float x = u16(data, 2) / 65535f * sx;
            float y = u16(data, 4) / 65535f * sy;
            pointerMove(x, y);
        } else if ((type == 2 || type == 3) && data.length >= 7) {
            float x = u16(data, 3) / 65535f * sx;
            float y = u16(data, 5) / 65535f * sy;
            if (type == 2) pointerDown(x, y); else pointerUp(x, y);
        } else if (type == 5 && data.length >= 4) {
            int len = data[3] & 0xff;
            String code = new String(data, 4, Math.min(len, data.length - 4));
            if (code.equals("Backspace") || code.equals("Escape")) globalAction(GLOBAL_ACTION_BACK);
            else if (code.equals("Home")) globalAction(GLOBAL_ACTION_HOME);
        }
    }

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }
}
