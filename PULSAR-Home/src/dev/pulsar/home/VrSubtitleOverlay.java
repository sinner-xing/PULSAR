package dev.pulsar.home;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.Surface;

import java.util.ArrayList;
import java.util.List;

/**
 * Dedicated independent 2x Retina subtitle layer rendered onto SpatialWindow[SLOT_SUBTITLE].
 * Positioned and anchored directly below the Cinema big screen in Pass 4 so subtitles:
 * - Always follow the Cinema big screen (move, resize, distance, curvature, gimbal, 0DoF lock)
 * - Stay razor-sharp & mono-fused even during 3D SBS/OU movies
 * - Never block pointer rays or depend on HUD visibility/collapse state
 */
public final class VrSubtitleOverlay {
    public static final int W = 1024;
    public static final int H = 192;
    public static final float RETINA_SCALE = 2.0f;
    public static final int BUF_W = (int) (W * RETINA_SCALE); // 2048
    public static final int BUF_H = (int) (H * RETINA_SCALE); // 384

    private Surface surface;
    private String lastText = "";
    private float lastScale = -1f;
    private int lastColor = 0;
    private int lastBgAlpha = -1;
    private boolean lastEnabled = false;
    private boolean dirty = true;
    private volatile boolean active = false;

    private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG | Paint.LINEAR_TEXT_FLAG);

    public VrSubtitleOverlay() {
        pText.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setShadowLayer(4.0f, 0f, 1.5f, 0xCC000000);
    }

    public synchronized void attachSurface(Surface s) {
        this.surface = s;
        this.dirty = true;
    }

    public boolean isActive() {
        return active;
    }

    /** Updates subtitle state and redraws the SurfaceTexture ONLY when text or style changes. */
    public synchronized boolean updateAndDraw(boolean enabled, String text, float scale, int color, int bgAlpha) {
        String clean = (enabled && text != null) ? text.trim() : "";
        boolean hasText = !clean.isEmpty();
        float clampedScale = Math.max(0.75f, Math.min(1.6f, scale));
        int effColor = (color != 0) ? color : 0xFFF6FAFF;
        int effBgAlpha = Math.max(0, Math.min(255, bgAlpha));

        if (!dirty && enabled == lastEnabled && clean.equals(lastText)
                && Math.abs(clampedScale - lastScale) < 0.001f && effColor == lastColor
                && effBgAlpha == lastBgAlpha) {
            return false;
        }
        lastEnabled = enabled;
        lastText = clean;
        lastScale = clampedScale;
        lastColor = effColor;
        lastBgAlpha = effBgAlpha;
        active = hasText;

        if (surface == null || !surface.isValid()) {
            dirty = true;
            return false;
        }

        Canvas c = null;
        try {
            try {
                c = surface.lockHardwareCanvas();
            } catch (Throwable hwErr) {
                c = surface.lockCanvas(null);
            }
            c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
            if (hasText) {
                c.save();
                float sx = c.getWidth() / (float) W;
                float sy = c.getHeight() / (float) H;
                c.scale(sx > 0f ? sx : RETINA_SCALE, sy > 0f ? sy : RETINA_SCALE);
                try {
                    drawSubtitle(c, clean, clampedScale, effColor, effBgAlpha);
                } finally {
                    c.restore();
                }
            }
            dirty = false;
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (c != null) {
                try { surface.unlockCanvasAndPost(c); } catch (Throwable ignored) {}
            }
        }
    }

    private void drawSubtitle(Canvas c, String text, float scale, int color, int bgAlpha) {
        float textSize = 31f * scale;
        pText.setTextSize(textSize);
        float maxLineW = W - 96f;

        // Split lines and auto-wrap overly wide lines so long subtitles never clip
        String[] rawLines = text.split("\\r?\\n");
        List<String> wrapped = new ArrayList<>();
        for (String raw : rawLines) {
            String t = raw.trim();
            if (t.isEmpty()) continue;
            if (pText.measureText(t) <= maxLineW) {
                wrapped.add(t);
            } else {
                int start = 0;
                while (start < t.length() && wrapped.size() < 3) {
                    int count = pText.breakText(t, start, t.length(), true, maxLineW, null);
                    if (count <= 0) break;
                    int end = start + count;
                    if (end < t.length()) {
                        int sp = t.lastIndexOf(' ', end);
                        if (sp > start + count / 2) end = sp;
                    }
                    wrapped.add(t.substring(start, end).trim());
                    start = end;
                    while (start < t.length() && t.charAt(start) == ' ') start++;
                }
            }
            if (wrapped.size() >= 3) break;
        }
        if (wrapped.isEmpty()) return;

        int lineCount = Math.min(3, wrapped.size());
        // If 3 lines at large scale exceed canvas height, shrink slightly to fit cleanly
        float lineH = textSize * 1.24f;
        float padY = 12f * scale;
        float boxH = lineCount * lineH + padY * 2f;
        if (boxH > H - 12f) {
            float shrink = (H - 12f) / boxH;
            textSize *= shrink;
            lineH *= shrink;
            padY *= shrink;
            boxH = H - 12f;
            pText.setTextSize(textSize);
        }

        float maxW = 0f;
        for (int i = 0; i < lineCount; i++) {
            maxW = Math.max(maxW, pText.measureText(wrapped.get(i)));
        }
        if (maxW < 1f) return;

        float padX = 28f * scale;
        float halfW = Math.min(W * 0.5f - 20f, maxW * 0.5f + padX);
        float top = (H - boxH) * 0.5f;
        if (bgAlpha > 0) {
            RectF bg = new RectF(W * 0.5f - halfW, top, W * 0.5f + halfW, top + boxH);
            pFill.setColor((bgAlpha << 24) | 0x060B14);
            c.drawRoundRect(bg, 14f, 14f, pFill);
        }

        pText.setColor(color);
        Paint.FontMetrics fm = pText.getFontMetrics();
        float baselineOffset = (lineH - (fm.descent - fm.ascent)) * 0.5f - fm.ascent;
        for (int i = 0; i < lineCount; i++) {
            float y = top + padY + i * lineH + baselineOffset;
            c.drawText(wrapped.get(i), W * 0.5f, y, pText);
        }
    }
}
