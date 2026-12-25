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

    // Continuous real-time finger-tracking scroll via StrokeDescription.continueStroke (API 26+).
    // Eliminates fixed ballistic flings: slow thumb movement scrolls 1:1 with zero fling on stop,
    // while brisk flicks naturally hand velocity to Android's native VelocityTracker.
    private static final long SCROLL_SEG_MS = 40L;
    private static final long SCROLL_LIFT_MS = 32L;
    private static final long SCROLL_CANCEL_MS = 16L;
    private static final long SCROLL_MAX_HOLD_MS = 12000L;

    private final Object touchScrollLock = new Object();
    private boolean touchScrollActive = false;
    private boolean touchScrollInFlight = false;
    private boolean touchScrollCancel = false;
    private GestureDescription.StrokeDescription activeScrollStroke = null;
    private float scrollCurX, scrollCurY;
    private float scrollPendingDx, scrollPendingDy;
    private float scrollMinX, scrollMaxX, scrollMinY, scrollMaxY;
    private int scrollScreenW = 1920, scrollScreenH = 1080;
    private long scrollStartUptimeMs = 0L;

    private final GestureResultCallback scrollGestureCallback = new GestureResultCallback() {
        @Override public void onCompleted(GestureDescription gestureDescription) {
            dispatchNextTouchScrollSegment();
        }
        @Override public void onCancelled(GestureDescription gestureDescription) {
            synchronized (touchScrollLock) {
                touchScrollActive = false;
                touchScrollInFlight = false;
                touchScrollCancel = false;
                activeScrollStroke = null;
                scrollPendingDx = 0f;
                scrollPendingDy = 0f;
            }
        }
    };

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    public void beginTouchScroll(float anchorU, float anchorV, float initialDu, float initialDv) {
        int[] sz = getRealScreenSize();
        GestureDescription gesture = null;
        synchronized (touchScrollLock) {
            // If a previous scroll is still finishing its lift segment, ignore overlap cleanly
            if (touchScrollInFlight) {
                touchScrollActive = true;
                touchScrollCancel = false;
                scrollPendingDx += initialDu * scrollScreenW;
                scrollPendingDy += initialDv * scrollScreenH;
                return;
            }
            scrollScreenW = Math.max(100, sz[0]);
            scrollScreenH = Math.max(100, sz[1]);
            // Keep synthetic pointer safely away from system edge-back / status bar / home gesture strips
            scrollMinX = scrollScreenW * 0.08f;
            scrollMaxX = scrollScreenW * 0.92f;
            scrollMinY = scrollScreenH * 0.10f;
            scrollMaxY = scrollScreenH * 0.90f;

            float x0 = clamp(anchorU * scrollScreenW, scrollMinX, scrollMaxX);
            float y0 = clamp(anchorV * scrollScreenH, scrollMinY, scrollMaxY);
            float x1 = clamp(x0 + initialDu * scrollScreenW, scrollMinX, scrollMaxX);
            float y1 = clamp(y0 + initialDv * scrollScreenH, scrollMinY, scrollMaxY);

            Path p = new Path();
            p.moveTo(x0, y0);
            if (Math.abs(x1 - x0) > 0.25f || Math.abs(y1 - y0) > 0.25f) {
                p.lineTo(x1, y1);
            }
            GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(p, 0L, SCROLL_SEG_MS, true);
            activeScrollStroke = stroke;
            scrollCurX = x1;
            scrollCurY = y1;
            scrollPendingDx = 0f;
            scrollPendingDy = 0f;
            touchScrollActive = true;
            touchScrollInFlight = true;
            touchScrollCancel = false;
            scrollStartUptimeMs = SystemClock.uptimeMillis();
            gesture = new GestureDescription.Builder().addStroke(stroke).build();
        }
        markSyntheticGesture(SCROLL_SEG_MS);
        boolean ok = dispatchGesture(gesture, scrollGestureCallback, null);
        if (!ok) {
            synchronized (touchScrollLock) {
                touchScrollActive = false;
                touchScrollInFlight = false;
                activeScrollStroke = null;
            }
        }
    }

    public void moveTouchScroll(float du, float dv) {
        synchronized (touchScrollLock) {
            if (!touchScrollActive) return;
            scrollPendingDx += du * scrollScreenW;
            scrollPendingDy += dv * scrollScreenH;
        }
    }

    public void endTouchScroll(boolean cancel) {
        synchronized (touchScrollLock) {
            touchScrollActive = false;
            if (cancel) {
                touchScrollCancel = true;
                scrollPendingDx = 0f;
                scrollPendingDy = 0f;
            }
        }
    }

    private void dispatchNextTouchScrollSegment() {
        GestureDescription gesture = null;
        long dur = SCROLL_SEG_MS;
        synchronized (touchScrollLock) {
            if (activeScrollStroke == null) {
                touchScrollInFlight = false;
                touchScrollActive = false;
                return;
            }
            boolean timedOut = (SystemClock.uptimeMillis() - scrollStartUptimeMs) > SCROLL_MAX_HOLD_MS;
            boolean cont = touchScrollActive && !touchScrollCancel && !timedOut;
            float dx = touchScrollCancel ? 0f : scrollPendingDx;
            float dy = touchScrollCancel ? 0f : scrollPendingDy;
            scrollPendingDx = 0f;
            scrollPendingDy = 0f;

            float x0 = scrollCurX;
            float y0 = scrollCurY;
            float x1 = clamp(x0 + dx, scrollMinX, scrollMaxX);
            float y1 = clamp(y0 + dy, scrollMinY, scrollMaxY);
            Path p = new Path();
            p.moveTo(x0, y0);
            if (Math.abs(x1 - x0) > 0.25f || Math.abs(y1 - y0) > 0.25f) {
                p.lineTo(x1, y1);
            }
            dur = cont ? SCROLL_SEG_MS : (touchScrollCancel ? SCROLL_CANCEL_MS : SCROLL_LIFT_MS);
            GestureDescription.StrokeDescription next = activeScrollStroke.continueStroke(p, 0L, dur, cont);
            scrollCurX = x1;
            scrollCurY = y1;
            if (cont) {
                activeScrollStroke = next;
            } else {
                activeScrollStroke = null;
                touchScrollActive = false;
                touchScrollCancel = false;
            }
            gesture = new GestureDescription.Builder().addStroke(next).build();
        }
        markSyntheticGesture(dur);
        boolean ok = dispatchGesture(gesture, scrollGestureCallback, null);
        if (!ok) {
            synchronized (touchScrollLock) {
                touchScrollActive = false;
                touchScrollInFlight = false;
                touchScrollCancel = false;
                activeScrollStroke = null;
            }
        }
    }

    public boolean actionBack()    { return performGlobalAction(GLOBAL_ACTION_BACK); }
    public boolean actionHome()    { return performGlobalAction(GLOBAL_ACTION_HOME); }
    public boolean actionRecents() { return performGlobalAction(GLOBAL_ACTION_RECENTS); }
}
