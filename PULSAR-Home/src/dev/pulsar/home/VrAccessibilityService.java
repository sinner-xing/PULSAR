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
    // Improvements over fixed-step segments:
    //  1) Shorter 28ms segments + displacement-conserving velocity bridging eliminates IPC stutter gaps;
    //  2) Natural velocity-matched release tail lets Android's native VelocityTracker produce smooth flings
    //     when flicking, while stopping dead-still with zero overshoot after a slow drag;
    //  3) Queued next-scroll handoff prevents rapid consecutive swipes from being dropped while a lift finishes.
    private static final long SCROLL_SEG_MS = 28L;
    private static final long SCROLL_LIFT_MS = 24L;
    private static final long SCROLL_CANCEL_MS = 16L;
    private static final long SCROLL_MAX_HOLD_MS = 12000L;
    private static final long SCROLL_BRIDGE_IDLE_MS = 75L;
    private static final long SCROLL_FLING_IDLE_MS = 115L;
    private static final float SCROLL_FLING_MIN_SPEED_PX = 240f;
    private static final float SCROLL_MAX_VEL_PX = 5200f;

    private final Object touchScrollLock = new Object();
    private boolean touchScrollActive = false;
    private boolean touchScrollInFlight = false;
    private boolean touchScrollCancel = false;
    private GestureDescription.StrokeDescription activeScrollStroke = null;
    private float scrollCurX, scrollCurY;
    private float scrollPendingDx, scrollPendingDy;
    private float scrollLeadX, scrollLeadY;
    private float scrollVelX, scrollVelY;
    private long scrollLastMoveUptimeMs = 0L;
    private float scrollMinX, scrollMaxX, scrollMinY, scrollMaxY;
    private int scrollScreenW = 1920, scrollScreenH = 1080;
    private long scrollStartUptimeMs = 0L;

    // Pending consecutive swipe queued if user starts a new swipe during the previous lift's 24ms tail
    private boolean queuedScrollValid = false;
    private boolean queuedScrollEnded = false;
    private boolean queuedScrollCancel = false;
    private float queuedAnchorU = 0.5f, queuedAnchorV = 0.5f;
    private float queuedDu = 0f, queuedDv = 0f;

    private final GestureResultCallback scrollGestureCallback = new GestureResultCallback() {
        @Override public void onCompleted(GestureDescription gestureDescription) {
            dispatchNextTouchScrollSegment();
        }
        @Override public void onCancelled(GestureDescription gestureDescription) {
            boolean startQueued = false;
            boolean quickSwipe = false;
            float qAu = 0.5f, qAv = 0.5f, qDu = 0f, qDv = 0f;
            synchronized (touchScrollLock) {
                touchScrollActive = false;
                touchScrollInFlight = false;
                touchScrollCancel = false;
                activeScrollStroke = null;
                scrollPendingDx = scrollPendingDy = 0f;
                scrollLeadX = scrollLeadY = 0f;
                scrollVelX = scrollVelY = 0f;
                if (queuedScrollValid && !queuedScrollCancel) {
                    qAu = queuedAnchorU; qAv = queuedAnchorV;
                    qDu = queuedDu; qDv = queuedDv;
                    quickSwipe = queuedScrollEnded;
                    startQueued = !queuedScrollEnded;
                }
                queuedScrollValid = false;
                queuedScrollEnded = false;
                queuedScrollCancel = false;
            }
            if (startQueued) {
                beginTouchScroll(qAu, qAv, qDu, qDv);
            } else if (quickSwipe && (Math.abs(qDu) > 0.005f || Math.abs(qDv) > 0.005f)) {
                dispatchQueuedQuickSwipe(qAu, qAv, qDu, qDv);
            }
        }
    };

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private void dispatchQueuedQuickSwipe(float anchorU, float anchorV, float du, float dv) {
        float cdu = clamp(du, -0.45f, 0.45f);
        float cdv = clamp(dv, -0.45f, 0.45f);
        float u0 = clamp(anchorU - cdu * 0.25f, 0.12f, 0.88f);
        float v0 = clamp(anchorV - cdv * 0.25f, 0.14f, 0.86f);
        float u1 = clamp(u0 + cdu, 0.08f, 0.92f);
        float v1 = clamp(v0 + cdv, 0.10f, 0.90f);
        swipeNormalized(u0, v0, u1, v1, 160L);
    }

    private void accumulateMoveLocked(float dxPx, float dyPx, long nowMs) {
        // Reconcile displacement against any speculative bridge lead so total travel is strictly conserved
        if (scrollLeadX != 0f) {
            if ((scrollLeadX > 0f && dxPx > 0f) || (scrollLeadX < 0f && dxPx < 0f)) {
                if (Math.abs(dxPx) >= Math.abs(scrollLeadX)) {
                    dxPx -= scrollLeadX;
                    scrollLeadX = 0f;
                } else {
                    scrollLeadX -= dxPx;
                    dxPx = 0f;
                }
            } else {
                scrollLeadX = 0f;
            }
        }
        if (scrollLeadY != 0f) {
            if ((scrollLeadY > 0f && dyPx > 0f) || (scrollLeadY < 0f && dyPx < 0f)) {
                if (Math.abs(dyPx) >= Math.abs(scrollLeadY)) {
                    dyPx -= scrollLeadY;
                    scrollLeadY = 0f;
                } else {
                    scrollLeadY -= dyPx;
                    dyPx = 0f;
                }
            } else {
                scrollLeadY = 0f;
            }
        }
        scrollPendingDx += dxPx;
        scrollPendingDy += dyPx;

        long rawDtMs = (scrollLastMoveUptimeMs > 0L && nowMs > scrollLastMoveUptimeMs)
            ? (nowMs - scrollLastMoveUptimeMs) : 16L;
        float dtSec = clamp(rawDtMs / 1000f, 0.008f, 0.080f);
        float instVx = clamp(dxPx / dtSec, -SCROLL_MAX_VEL_PX, SCROLL_MAX_VEL_PX);
        float instVy = clamp(dyPx / dtSec, -SCROLL_MAX_VEL_PX, SCROLL_MAX_VEL_PX);
        if (rawDtMs > 80L) {
            scrollVelX = instVx * 0.6f;
            scrollVelY = instVy * 0.6f;
        } else {
            scrollVelX = scrollVelX * 0.55f + instVx * 0.45f;
            scrollVelY = scrollVelY * 0.55f + instVy * 0.45f;
        }
        scrollLastMoveUptimeMs = nowMs;
    }

    public void beginTouchScroll(float anchorU, float anchorV, float initialDu, float initialDv) {
        int[] sz = getRealScreenSize();
        long nowMs = SystemClock.uptimeMillis();
        GestureDescription gesture = null;
        synchronized (touchScrollLock) {
            if (touchScrollInFlight) {
                if (activeScrollStroke == null) {
                    // Previous scroll is in its final lift segment: queue this new scroll so it is NEVER dropped!
                    queuedScrollValid = true;
                    queuedScrollEnded = false;
                    queuedScrollCancel = false;
                    queuedAnchorU = anchorU;
                    queuedAnchorV = anchorV;
                    queuedDu = initialDu;
                    queuedDv = initialDv;
                } else {
                    touchScrollActive = true;
                    touchScrollCancel = false;
                    accumulateMoveLocked(initialDu * scrollScreenW, initialDv * scrollScreenH, nowMs);
                }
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
            float initDx = initialDu * scrollScreenW;
            float initDy = initialDv * scrollScreenH;
            float x1 = clamp(x0 + initDx, scrollMinX, scrollMaxX);
            float y1 = clamp(y0 + initDy, scrollMinY, scrollMaxY);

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
            scrollLeadX = 0f;
            scrollLeadY = 0f;
            float segSec = SCROLL_SEG_MS / 1000f;
            scrollVelX = clamp(initDx / segSec, -SCROLL_MAX_VEL_PX, SCROLL_MAX_VEL_PX);
            scrollVelY = clamp(initDy / segSec, -SCROLL_MAX_VEL_PX, SCROLL_MAX_VEL_PX);
            scrollLastMoveUptimeMs = nowMs;
            touchScrollActive = true;
            touchScrollInFlight = true;
            touchScrollCancel = false;
            queuedScrollValid = false;
            queuedScrollEnded = false;
            queuedScrollCancel = false;
            scrollStartUptimeMs = nowMs;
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
        long nowMs = SystemClock.uptimeMillis();
        synchronized (touchScrollLock) {
            if (queuedScrollValid && !queuedScrollEnded) {
                queuedDu += du;
                queuedDv += dv;
                return;
            }
            if (!touchScrollActive) return;
            accumulateMoveLocked(du * scrollScreenW, dv * scrollScreenH, nowMs);
        }
    }

    public void endTouchScroll(boolean cancel) {
        synchronized (touchScrollLock) {
            if (queuedScrollValid) {
                queuedScrollEnded = true;
                if (cancel) queuedScrollCancel = true;
                return;
            }
            touchScrollActive = false;
            if (cancel) {
                touchScrollCancel = true;
                scrollPendingDx = 0f;
                scrollPendingDy = 0f;
                scrollLeadX = 0f;
                scrollLeadY = 0f;
                scrollVelX = 0f;
                scrollVelY = 0f;
            }
        }
    }

    private void dispatchNextTouchScrollSegment() {
        GestureDescription gesture = null;
        long dur = SCROLL_SEG_MS;
        boolean startQueued = false;
        boolean quickSwipe = false;
        float qAu = 0.5f, qAv = 0.5f, qDu = 0f, qDv = 0f;
        long nowMs = SystemClock.uptimeMillis();

        synchronized (touchScrollLock) {
            if (activeScrollStroke == null) {
                touchScrollInFlight = false;
                touchScrollActive = false;
                scrollLeadX = scrollLeadY = 0f;
                scrollVelX = scrollVelY = 0f;
                if (queuedScrollValid && !queuedScrollCancel) {
                    qAu = queuedAnchorU; qAv = queuedAnchorV;
                    qDu = queuedDu; qDv = queuedDv;
                    quickSwipe = queuedScrollEnded;
                    startQueued = !queuedScrollEnded;
                }
                queuedScrollValid = false;
                queuedScrollEnded = false;
                queuedScrollCancel = false;
            } else {
                boolean timedOut = (nowMs - scrollStartUptimeMs) > SCROLL_MAX_HOLD_MS;
                boolean cont = touchScrollActive && !touchScrollCancel && !timedOut;
                float dx = touchScrollCancel ? 0f : scrollPendingDx;
                float dy = touchScrollCancel ? 0f : scrollPendingDy;
                scrollPendingDx = 0f;
                scrollPendingDy = 0f;

                long idleMs = Math.max(0L, nowMs - scrollLastMoveUptimeMs);
                if (cont) {
                    // Velocity bridging across BLE/IPC segment boundaries (displacement-conserving)
                    if (idleMs <= SCROLL_BRIDGE_IDLE_MS) {
                        float segSec = SCROLL_SEG_MS / 1000f;
                        float predDx = scrollVelX * segSec * 0.55f;
                        float predDy = scrollVelY * segSec * 0.55f;
                        if (Math.abs(dx) < Math.abs(predDx) && (dx == 0f || (dx > 0f) == (predDx > 0f))) {
                            float add = predDx - dx;
                            dx = predDx;
                            scrollLeadX += add;
                        }
                        if (Math.abs(dy) < Math.abs(predDy) && (dy == 0f || (dy > 0f) == (predDy > 0f))) {
                            float add = predDy - dy;
                            dy = predDy;
                            scrollLeadY += add;
                        }
                    } else {
                        scrollVelX *= 0.45f;
                        scrollVelY *= 0.45f;
                    }
                } else if (!touchScrollCancel) {
                    // Natural fling release tail: hand real release velocity to Android's VelocityTracker
                    float speed = (float) Math.hypot(scrollVelX, scrollVelY);
                    if (idleMs <= SCROLL_FLING_IDLE_MS && speed >= SCROLL_FLING_MIN_SPEED_PX) {
                        float freshness = clamp(1.0f - (idleMs / (float) SCROLL_FLING_IDLE_MS) * 0.45f, 0.55f, 1.0f);
                        float liftSec = SCROLL_LIFT_MS / 1000f;
                        float tailDx = scrollVelX * liftSec * freshness;
                        float tailDy = scrollVelY * liftSec * freshness;
                        if (Math.abs(tailDx) > Math.abs(dx)) dx = tailDx;
                        if (Math.abs(tailDy) > Math.abs(dy)) dy = tailDy;
                    }
                    scrollLeadX = scrollLeadY = 0f;
                    scrollVelX = scrollVelY = 0f;
                }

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
        }

        if (gesture != null) {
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
        } else if (startQueued) {
            beginTouchScroll(qAu, qAv, qDu, qDv);
        } else if (quickSwipe && (Math.abs(qDu) > 0.005f || Math.abs(qDv) > 0.005f)) {
            dispatchQueuedQuickSwipe(qAu, qAv, qDu, qDv);
        }
    }

    public boolean actionBack()    { return performGlobalAction(GLOBAL_ACTION_BACK); }
    public boolean actionHome()    { return performGlobalAction(GLOBAL_ACTION_HOME); }
    public boolean actionRecents() { return performGlobalAction(GLOBAL_ACTION_RECENTS); }
}
