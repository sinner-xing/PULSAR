package dev.pulsar.home;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.graphics.Path;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;

/**
 * Zero-root AccessibilityService for controlling projected phone apps (Douyin, Bilibili, WeChat)
 * directly from VR Home laser rays and controller swipes.
 */
public final class VrAccessibilityService extends AccessibilityService {
    private static volatile VrAccessibilityService instance;
    private static volatile long lastSyntheticGestureUntilUptimeMs = 0L;

    public static boolean isSyntheticGestureActive() {
        return SystemClock.uptimeMillis() <= lastSyntheticGestureUntilUptimeMs;
    }

    private static void markSyntheticGesture(long durationMs) {
        long until = SystemClock.uptimeMillis() + Math.max(450L, durationMs + 350L);
        if (until > lastSyntheticGestureUntilUptimeMs) {
            lastSyntheticGestureUntilUptimeMs = until;
        }
    }

    public static final class TapResult {
        public final boolean dispatched;
        public final int screenW;
        public final int screenH;
        public final float px;
        public final float py;

        public TapResult(boolean dispatched, int screenW, int screenH, float px, float py) {
            this.dispatched = dispatched;
            this.screenW = screenW;
            this.screenH = screenH;
            this.px = px;
            this.py = py;
        }
    }

    public static VrAccessibilityService getInstance() { return instance; }
    public static boolean isConnected() { return instance != null; }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {}

    @Override
    public void onInterrupt() {}

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    /**
     * Queries live rotated physical pixel dimensions of Display 0 via DisplayManager (exact match
     * to VrHostService MediaProjection capture dimensions across portrait/landscape rotations).
     */
    public int[] getRealScreenSize() {
        DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        if (dm != null) {
            Display defDisp = dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (defDisp != null) {
                Point pt = new Point();
                defDisp.getRealSize(pt);
                if (pt.x > 0 && pt.y > 0) {
                    return new int[]{pt.x, pt.y};
                }
            }
        }
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (wm != null) {
            if (Build.VERSION.SDK_INT >= 30) {
                Rect bounds = wm.getMaximumWindowMetrics().getBounds();
                if (bounds.width() > 0 && bounds.height() > 0) {
                    return new int[]{bounds.width(), bounds.height()};
                }
            } else {
                Display d = wm.getDefaultDisplay();
                if (d != null) {
                    Point pt = new Point();
                    d.getRealSize(pt);
                    if (pt.x > 0 && pt.y > 0) {
                        return new int[]{pt.x, pt.y};
                    }
                }
            }
        }
        DisplayMetrics resDm = getResources().getDisplayMetrics();
        return new int[]{resDm.widthPixels, resDm.heightPixels};
    }

    public TapResult tapNormalizedDetailed(float u, float v) {
        int[] sz = getRealScreenSize();
        float cu = Math.max(0f, Math.min(1f, u));
        float cv = Math.max(0f, Math.min(1f, v));
        float x = Math.max(1f, Math.min(sz[0] - 2f, cu * sz[0]));
        float y = Math.max(1f, Math.min(sz[1] - 2f, cv * sz[1]));
        Path p = new Path();
        p.moveTo(x, y);
        GestureDescription g = new GestureDescription.Builder()
            .addStroke(new GestureDescription.StrokeDescription(p, 0, 45))
            .build();
        markSyntheticGesture(45L);
        boolean ok = dispatchGesture(g, null, null);
        return new TapResult(ok, sz[0], sz[1], x, y);
    }

    public boolean tapNormalized(float u, float v) {
        return tapNormalizedDetailed(u, v).dispatched;
    }

    public boolean swipeNormalized(float u0, float v0, float u1, float v1, long durationMs) {
        int[] sz = getRealScreenSize();
        float x0 = Math.max(1f, Math.min(sz[0] - 2f, Math.max(0f, Math.min(1f, u0)) * sz[0]));
        float y0 = Math.max(1f, Math.min(sz[1] - 2f, Math.max(0f, Math.min(1f, v0)) * sz[1]));
        float x1 = Math.max(1f, Math.min(sz[0] - 2f, Math.max(0f, Math.min(1f, u1)) * sz[0]));
        float y1 = Math.max(1f, Math.min(sz[1] - 2f, Math.max(0f, Math.min(1f, v1)) * sz[1]));
        Path p = new Path();
        p.moveTo(x0, y0);
        p.lineTo(x1, y1);
        long dur = Math.max(60L, durationMs);
        GestureDescription g = new GestureDescription.Builder()
            .addStroke(new GestureDescription.StrokeDescription(p, 0, dur))
            .build();
        markSyntheticGesture(dur);
        return dispatchGesture(g, null, null);
    }

    /** One-tap vertical swipe tailored for Douyin / short-video feeds. */
    public boolean swipeFeedNext(boolean next) {
        return next
            ? swipeNormalized(0.5f, 0.78f, 0.5f, 0.22f, 220)
            : swipeNormalized(0.5f, 0.22f, 0.5f, 0.78f, 220);
    }

    /** Center-screen short horizontal scrub (~5s step) for seeking video in projected apps (safe from edge-back gestures). */
    public boolean swipeSeekHorizontal(boolean forward) {
        return forward
            ? swipeNormalized(0.46f, 0.50f, 0.54f, 0.50f, 200)
            : swipeNormalized(0.54f, 0.50f, 0.46f, 0.50f, 200);
    }

    public boolean actionBack()    { return performGlobalAction(GLOBAL_ACTION_BACK); }
    public boolean actionHome()    { return performGlobalAction(GLOBAL_ACTION_HOME); }
    public boolean actionRecents() { return performGlobalAction(GLOBAL_ACTION_RECENTS); }
}
