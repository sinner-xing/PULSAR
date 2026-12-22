package dev.pulsar.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

/**
 * Blind-operation VR touchpad:
 * - Slide finger to aim 3D laser pointer across SpatialWindows
 * - Tap to click hovered button/app/PC desktop
 * - Tracks full-stroke movement & cancels tap on return-to-origin or multi-touch
 */
public final class TouchpadView extends View {
    public interface Listener {
        void onAimDelta(float dYawDeg, float dPitchDeg);
        void onTap();
    }

    private static final float TAP_SLOP_PX = 24f;
    private static final long TAP_MAX_MS = 280L;

    private final Listener listener;
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    private float downX, downY, lastX, lastY;
    private float totalPathPx;
    private long downTime;
    private int activePointerId = MotionEvent.INVALID_POINTER_ID;
    private boolean touching;
    private boolean moved;
    private boolean tapCancelled;

    public TouchpadView(Context ctx, Listener listener) {
        super(ctx);
        this.listener = listener;
        bgPaint.setColor(0xff101826);
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(3f);
        borderPaint.setColor(0xff2c5268);
        textPaint.setColor(0xff6f8da6);
        textPaint.setTextSize(34f);
        textPaint.setTextAlign(Paint.Align.CENTER);
        dotPaint.setColor(0xff4ee8d2);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        rect.set(6, 6, getWidth() - 6, getHeight() - 6);
        canvas.drawRoundRect(rect, 28, 28, bgPaint);
        canvas.drawRoundRect(rect, 28, 28, borderPaint);
        canvas.drawText("滑动瞄准射线 · 轻点确认点击", getWidth() * 0.5f, getHeight() * 0.5f, textPaint);
        if (touching) {
            canvas.drawCircle(lastX, lastY, 26f, dotPaint);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                activePointerId = e.getPointerId(0);
                downX = lastX = e.getX();
                downY = lastY = e.getY();
                downTime = System.currentTimeMillis();
                totalPathPx = 0f;
                touching = true;
                moved = false;
                tapCancelled = false;
                invalidate();
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                // Any secondary finger immediately revokes click intent
                tapCancelled = true;
                return true;
            case MotionEvent.ACTION_MOVE: {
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
            case MotionEvent.ACTION_UP:
                touching = false;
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
                moved = true;
                tapCancelled = true;
                activePointerId = MotionEvent.INVALID_POINTER_ID;
                invalidate();
                return true;
        }
        return super.onTouchEvent(e);
    }
}
