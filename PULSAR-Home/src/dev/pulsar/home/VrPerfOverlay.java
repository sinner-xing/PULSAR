package dev.pulsar.home;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.os.BatteryManager;
import android.view.Surface;

import java.util.Locale;

/** Performance panel rendered on the HUD thread once per second while enabled. */
public final class VrPerfOverlay {
    public static final int W = 600;
    public static final int H = 560;
    public static final float RETINA_SCALE = 1.0f;
    public static final int BUF_W = W;
    public static final int BUF_H = H;

    private static final int HIST_LEN = 60;

    public static final class Snapshot {
        public float fps;
        public float targetHz;
        public int renderW, renderH;
        public float frameP50Ms, frameP95Ms, frameMaxMs;
        public float swapP50Ms;
        public float fenceP50Ms, fenceP95Ms;
        public int longFrames;
        public int atwOk, atwRej;
        public int swapErr;
        public String sceneLabel = "Home 空间";
        public String videoLabel = "";
        public String opticsLabel = "";
        public String trackingLabel = "";
        public String depthLabel = "";
    }

    private final Context ctx;
    private Surface surface;
    private final float[] frameHistMs = new float[HIST_LEN];
    private int histCount = 0;
    private int histHead = 0;
    private int totalLongFrames = 0;
    private long lastDrawMs = 0L;
    private long lastThermalMs = 0L;
    private String cachedThermal = "设备状态读取中";

    private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pDash = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pTitle = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG | Paint.LINEAR_TEXT_FLAG);
    private final Paint pBig = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG | Paint.LINEAR_TEXT_FLAG);
    private final Paint pSub = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG | Paint.LINEAR_TEXT_FLAG);

    public VrPerfOverlay(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        pStroke.setStyle(Paint.Style.STROKE);
        pDash.setStyle(Paint.Style.STROKE);
        pDash.setStrokeWidth(2.5f);
        pDash.setPathEffect(new DashPathEffect(new float[]{8f, 6f}, 0f));
        pTitle.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        pBig.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        pSub.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    }

    public synchronized void attachSurface(Surface s) {
        this.surface = s;
        this.lastDrawMs = 0L;
    }

    public synchronized void resetHistory() {
        histCount = 0;
        histHead = 0;
        totalLongFrames = 0;
        lastDrawMs = 0L;
    }

    /** Refreshes the performance HUD at 1Hz (every 1000ms) to minimize CPU/GPU overhead. */
    public synchronized boolean maybeDraw(Snapshot snap) {
        long now = System.currentTimeMillis();
        if (now - lastDrawMs < 1000L) return false;
        if (surface == null || !surface.isValid()) return false;
        lastDrawMs = now;

        float sampleMs = snap.frameP95Ms > 0.1f ? snap.frameP95Ms
            : (snap.fps > 1f ? (1000f / snap.fps) : 0f);
        frameHistMs[histHead] = sampleMs;
        histHead = (histHead + 1) % HIST_LEN;
        if (histCount < HIST_LEN) histCount++;
        totalLongFrames += Math.max(0, snap.longFrames);

        Canvas c = null;
        try {
            try {
                c = surface.lockHardwareCanvas();
            } catch (Throwable hwErr) {
                c = surface.lockCanvas(null);
            }
            c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
            c.save();
            float sx = c.getWidth() / (float) W;
            float sy = c.getHeight() / (float) H;
            c.scale(sx > 0f ? sx : RETINA_SCALE, sy > 0f ? sy : RETINA_SCALE);
            try {
                drawPanel(c, snap);
            } finally {
                c.restore();
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (c != null) {
                try { surface.unlockCanvasAndPost(c); } catch (Throwable ignored) {}
            }
        }
    }

    private void drawPanel(Canvas c, Snapshot s) {
        float targetHz = s.targetHz > 10f ? s.targetHz : 90f;
        float budgetMs = 1000f / targetHz;
        float fpsRatio = s.fps / targetHz;

        // Stability grade
        int gradeCol;
        String gradeTxt;
        if (fpsRatio >= 0.95f && s.longFrames == 0 && s.atwRej == 0 && s.swapErr == 0) {
            gradeCol = 0xFF42F5C8; // mint emerald
            gradeTxt = "稳定流畅";
        } else if (fpsRatio >= 0.85f && s.longFrames <= 2) {
            gradeCol = 0xFFF5C842; // amber
            gradeTxt = "轻微波动";
        } else {
            gradeCol = 0xFFFF6B6B; // coral red
            gradeTxt = "掉帧/卡顿";
        }

        pFill.setColor(0xFF081323);
        c.drawRoundRect(2f, 2f, W - 2f, H - 2f, 22f, 22f, pFill);
        pStroke.setColor(0xFF406080);
        pStroke.setStrokeWidth(3f);
        c.drawRoundRect(2f, 2f, W - 2f, H - 2f, 22f, 22f, pStroke);

        pTitle.setTextSize(30f);
        pTitle.setColor(0xFFF3F8FF);
        c.drawText("性能监控", 22f, 44f, pTitle);
        pSub.setTextSize(28f);
        pSub.setColor(0xFFCEE1F7);
        c.drawText(String.format(Locale.ROOT, "%d×%d   %.0f Hz", s.renderW, s.renderH, targetHz),
            163f, 43f, pSub);
        pTitle.setTextAlign(Paint.Align.RIGHT);
        pTitle.setTextSize(27f);
        pTitle.setColor(gradeCol);
        c.drawText(gradeTxt, W - 22f, 43f, pTitle);
        pTitle.setTextAlign(Paint.Align.LEFT);

        pFill.setColor(0xFF12263E);
        c.drawRoundRect(16f, 62f, W - 16f, 172f, 14f, 14f, pFill);
        int ftCol = s.frameP95Ms <= budgetMs * 1.08f ? 0xFF67EAD2
            : (s.frameP95Ms <= budgetMs * 1.35f ? 0xFFF5C842 : 0xFFFF8282);
        int gpuCol = s.fenceP95Ms <= budgetMs * 0.75f ? 0xFF79CEFF
            : (s.fenceP95Ms <= budgetMs * 0.95f ? 0xFFF5C842 : 0xFFFF8282);
        drawMetric(c, 108f, "头显 FPS", s.fps, gradeCol);
        drawMetric(c, 300f, "帧 P95 ms", s.frameP95Ms, ftCol);
        drawMetric(c, 492f, "栅栏 P95 ms", s.fenceP95Ms, gpuCol);

        pSub.setTextAlign(Paint.Align.LEFT);
        pSub.setColor(0xFFF0F6FF);
        c.drawText(String.format(Locale.ROOT, "帧 P50 %.1f   峰值 %.1f   Swap %.1f ms",
            s.frameP50Ms, s.frameMaxMs, s.swapP50Ms), 22f, 208f, pSub);
        c.drawText(String.format(Locale.ROOT, "长帧 %d    累计 %d    交换错误 %d",
            s.longFrames, totalLongFrames, s.swapErr), 22f, 245f, pSub);

        pSub.setColor(0xFFBFD6EF);
        c.drawText(String.format(Locale.ROOT, "P95 虚线 %.1f ms   ATW 通过/拒绝 %d/%d",
            budgetMs, s.atwOk, s.atwRej), 22f, 287f, pSub);
        float plotB = 352f, plotH = 55f;
        float maxScaleMs = Math.max(budgetMs * 2.2f, 24f);
        float barSlot = (W - 44f) / HIST_LEN;
        int start = (histHead - histCount + HIST_LEN) % HIST_LEN;
        for (int i = 0; i < histCount; i++) {
            float ms = frameHistMs[(start + i) % HIST_LEN];
            float frac = Math.max(0.04f, Math.min(1f, ms / maxScaleMs));
            float bx = 22f + (HIST_LEN - histCount + i) * barSlot;
            pFill.setColor(ms <= budgetMs * 1.08f ? 0xFF41DCC1
                : (ms <= budgetMs * 1.40f ? 0xFFF5C842 : 0xFFFF8282));
            c.drawRect(bx, plotB - frac * plotH, bx + barSlot - 2f, plotB, pFill);
        }
        float budgetY = plotB - budgetMs / maxScaleMs * plotH;
        pDash.setColor(0xFFFFFFFF);
        c.drawLine(22f, budgetY, W - 22f, budgetY, pDash);

        pTitle.setTextSize(25f);
        pTitle.setColor(0xFF79E7D9);
        pSub.setTextSize(25f);
        pSub.setColor(0xFFF0F6FF);
        drawInfoRow(c, 384f, "场景", s.sceneLabel);
        drawInfoRow(c, 416f, "视频", (s.videoLabel != null && !s.videoLabel.isEmpty()) ? s.videoLabel : "--");
        drawInfoRow(c, 448f, "深度", s.depthLabel);
        drawInfoRow(c, 480f, "画质", s.opticsLabel);
        drawInfoRow(c, 512f, "追踪", s.trackingLabel);
        drawInfoRow(c, 544f, "设备", readBatteryThermal());
    }

    private void drawMetric(Canvas c, float x, String label, float value, int color) {
        pSub.setTextAlign(Paint.Align.CENTER);
        c.drawText(label, x, 99f, pSub);
        pBig.setTextAlign(Paint.Align.CENTER);
        pBig.setTextSize(56f);
        pBig.setColor(color);
        String text = String.format(Locale.ROOT, "%.1f", value);
        float width = pBig.measureText(text);
        if (width > 174f) pBig.setTextSize(56f * 174f / width);
        c.drawText(text, x, 155f, pBig);
    }

    private void drawInfoRow(Canvas c, float y, String label, String value) {
        c.drawText(label, 22f, y, pTitle);
        c.drawText(value, 94f, y, pSub);
    }

    private String readBatteryThermal() {
        long now = System.currentTimeMillis();
        if (now - lastThermalMs < 10_000L) return cachedThermal;
        lastThermalMs = now;
        try {
            Intent bi = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (bi != null) {
                int lvl = bi.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = bi.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                int tempTenths = bi.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1);
                int pct = (lvl >= 0 && scale > 0) ? Math.round(lvl * 100f / scale) : -1;
                String tempStr = tempTenths > 0 ? String.format(Locale.ROOT, "%.1f°C", tempTenths / 10f) : "--";
                cachedThermal = String.format(Locale.ROOT, "电池 %d%% · 电池温度 %s", pct, tempStr);
                return cachedThermal;
            }
        } catch (Throwable ignored) {}
        return cachedThermal;
    }
}
