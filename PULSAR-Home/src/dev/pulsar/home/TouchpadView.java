package dev.pulsar.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

/**
 * Blind-operation VR touchpad:
 * - Single-finger slide: aim 3D laser pointer across SpatialWindows
 * - Single-finger tap: click hovered button/window
 * - Two-finger vertical slide: step volume up/down (or scroll)
 * - Two-finger horizontal slide: seek video -5s / +5s in cinema/cast
 */
public final class TouchpadView extends View {
    public interface Listener {
        void onAimDelta(float dYawDeg, float dPitchDeg);
        void onTouchStart();
        void onTap();
        default void onTwoFingerVerticalStep(int delta) {}
        default void onTwoFingerHorizontalStep(boolean right) {}
    }

    private static final float TAP_SLOP_PX = 24f;
    private static final long TAP_MAX_MS = 280L;
    private static final float TWO_FINGER_STEP_PX = 48f;

    private final Listener listener;
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint subPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    private float downX, downY, lastX, lastY;
    private float totalPathPx;
    private long downTime;
    private int activePointerId = MotionEvent.INVALID_POINTER_ID;
    private boolean touching;
    private boolean moved;
    private boolean tapCancelled;
    private boolean twoFingerMode;
    private float twoLastCx, twoLastCy;
    private float twoAccumX, twoAccumY;

    public TouchpadView(Context ctx, Listener listener) {
        super(ctx);
        this.listener = listener;
        bgPaint.setColor(0xff101826);
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(3f);
        borderPaint.setColor(0xff2c5268);
        textPaint.setColor(0xff8eb0cc);
        textPaint.setTextSize(32f);
        textPaint.setTextAlign(Paint.Align.CENTER);
        subPaint.setColor(0xff5f7c96);
        subPaint.setTextSize(24f);
        subPaint.setTextAlign(Paint.Align.CENTER);
        dotPaint.setColor(0xff4ee8d2);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        rect.set(6, 6, getWidth() - 6, getHeight() - 6);
        canvas.drawRoundRect(rect, 28, 28, bgPaint);
        canvas.drawRoundRect(rect, 28, 28, borderPaint);
        float cx = getWidth() * 0.5f;
        float cy = getHeight() * 0.5f;
        canvas.drawText("单指滑动瞄准射线 · 轻点确认点击", cx, cy - 12f, textPaint);
        canvas.drawText("双指上下滑调音量 · 双指左右滑快进退", cx, cy + 28f, subPaint);
        if (touching) {
            canvas.drawCircle(twoFingerMode ? twoLastCx : lastX, twoFingerMode ? twoLastCy : lastY,
                twoFingerMode ? 34f : 26f, dotPaint);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (listener != null) listener.onTouchStart();
                activePointerId = e.getPointerId(0);
                downX = lastX = e.getX();
                downY = lastY = e.getY();
                downTime = System.currentTimeMillis();
                totalPathPx = 0f;
                touching = true;
                moved = false;
                tapCancelled = false;
                twoFingerMode = false;
                twoAccumX = 0f;
                twoAccumY = 0f;
                invalidate();
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                // Secondary finger switches smoothly into two-finger gesture mode and revokes tap
                tapCancelled = true;
                moved = true;
                if (e.getPointerCount() >= 2) {
                    twoFingerMode = true;
                    twoLastCx = (e.getX(0) + e.getX(1)) * 0.5f;
                    twoLastCy = (e.getY(0) + e.getY(1)) * 0.5f;
                    twoAccumX = 0f;
                    twoAccumY = 0f;
                }
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE: {
                if (twoFingerMode && e.getPointerCount() >= 2) {
                    float cx = (e.getX(0) + e.getX(1)) * 0.5f;
                    float cy = (e.getY(0) + e.getY(1)) * 0.5f;
                    float dx = cx - twoLastCx;
                    float dy = cy - twoLastCy;
                    twoLastCx = cx;
                    twoLastCy = cy;
                    twoAccumX += dx;
                    twoAccumY += dy;
                    if (Math.abs(twoAccumY) >= TWO_FINGER_STEP_PX && Math.abs(twoAccumY) >= Math.abs(twoAccumX)) {
                        int delta = twoAccumY < 0 ? 1 : -1; // Two fingers up = volume up, down = volume down
                        twoAccumY = 0f;
                        twoAccumX = 0f;
                        if (listener != null) listener.onTwoFingerVerticalStep(delta);
                    } else if (Math.abs(twoAccumX) >= TWO_FINGER_STEP_PX * 1.4f && Math.abs(twoAccumX) > Math.abs(twoAccumY)) {
                        boolean right = twoAccumX > 0;
                        twoAccumX = 0f;
                        twoAccumY = 0f;
                        if (listener != null) listener.onTwoFingerHorizontalStep(right);
                    }
                    invalidate();
                    return true;
                }
                int idx = e.findPointerIndex(activePointerId);
                if (idx < 0) return true;
                float x = e.getX(idx);
                float y = e.getY(idx);
                float dx = x - lastX;
                float dy = y - lastY;
                lastX = x;
                lastY = y;
                totalPathPx += (float) Math.hypot(dx, dy);
                if (totalPathPx > TAP_SLOP_PX || Math.hypot(x - downX, y - downY) > TAP_SLOP_PX) {
                    moved = true;
                }
                if (!tapCancelled && listener != null) {
                    listener.onAimDelta(-dx * 0.14f, -dy * 0.14f);
                }
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP:
                if (e.getPointerCount() <= 2) {
                    twoFingerMode = false;
                }
                return true;
            case MotionEvent.ACTION_UP:
                touching = false;
                twoFingerMode = false;
                activePointerId = MotionEvent.INVALID_POINTER_ID;
                if (!moved && !tapCancelled
                        && (System.currentTimeMillis() - downTime) < TAP_MAX_MS
                        && listener != null) {
                    listener.onTap();
                }
                invalidate();
                return true;
            case MotionEvent.ACTION_CANCEL:
                touching = false;
                twoFingerMode = false;
                moved = true;
                tapCancelled = true;
                activePointerId = MotionEvent.INVALID_POINTER_ID;
                invalidate();
                return true;
        }
        return super.onTouchEvent(e);
    }
}
