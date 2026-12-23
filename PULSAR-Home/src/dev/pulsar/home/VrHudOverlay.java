package dev.pulsar.home;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.net.Uri;
import android.provider.MediaStore;
import android.view.Surface;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Native In-VR Floating HUD Dock & Interactive Drawer rendered directly onto SLOT_HUD's Surface.
 * Enables full hands-free (Gaze Dwell), Touchpad Ray, or PULSAR 6DoF Controller operation inside the glasses.
 */
public final class VrHudOverlay {
    public static final int W = 1600;
    public static final int H = 720;
    public static final float RETINA_SCALE = 2.0f;
    public static final int BUF_W = 3200; // 2.0x Retina Canvas for Direct Single-Pass 1058 PPI HUD text!
    public static final int BUF_H = 1440;

    public static final int DRAWER_NONE   = 0;
    public static final int DRAWER_PHONE  = 1;
    public static final int DRAWER_CINEMA = 2;
    public static final int DRAWER_PC     = 3;
    public static final int DRAWER_PULSAR = 4;
    public static final int DRAWER_CONFIG = 5;
    public static final int DRAWER_DEPTH  = 6;

    public interface Actions {
        void onTogglePhoneScreen();
        void onTogglePhoneCapture();
        void onSetPhonePreset(boolean portrait916);
        void onPhoneSwipe(boolean up);
        void onPhoneBack();
        void onPhoneHome();
        void onCycleCinemaLockMode();
        void onToggleScreenInteract();
        void onProjection(boolean phone, int projection);
        void onLayout(boolean phone, int layout);
        void onFullSize(boolean phone, int mode);
        void onTogglePhoneSwapEyes();
        void onTogglePhoneCrop169();
        void onTogglePhoneScreenDim();
        void onTogglePhoneTheaterMode();

        void onPlayVideoUri(Uri uri, String title);
        void onOpenSystemVideoPicker();
        void onCinemaPlayPause();
        void onCinemaSeekDelta(int deltaMs);
        void onCinemaSeekFraction(float fraction);
        void onCinemaCycleAudioTrack();
        void onCinemaToggleSubtitles();
        void onAdjustVolume(int step);
        void onToggleSwapEyes();
        void onToggleCinemaDim();

        void onTogglePcStream();

        void onLaunchPulsar();
        void onRecenter();
        void onToggleRequirePulsar();
        void onToggleGazeMode();
        void onSetControlMode(int mode);
        void onRecenterCf20();
        void onReconnectCf20();

        void onSetRefreshMode(boolean hz90);
        void onToggleAudioOutput();
        void onAdjustIpd(float deltaMm);
        void onAdjustDist(float deltaM);
        void onAdjustWidth(float deltaM);
        void onAdjustCurve(float delta);
        void onToggleDistortion();
        void onCycleSharpness();
        void onDepthMode(int mode);
        void onDepthStrength(int delta);
        void onDepthPosition(int delta);
        void onResetDefaults();
        void onToggleDebugLogging();
        void onMarkDebugAnomaly();
        void onExportDebugSnapshot();
    }

    public static final class HudStatus {
        public boolean phoneCapturing;
        public boolean phonePortrait;
        public int phoneStereoMode = VrEngineNative.STEREO_2D;
        public boolean phoneSwapEyes = false;
        public boolean phoneCrop169 = true;
        public boolean phoneTheaterMode = false;
        public boolean cinemaWinVisible = false;
        public int cinemaLockMode = VrEngineNative.LOCK_SPACE; // 0=空间悬停, 1=云台柔跟, 2=绝对锁屏0DoF
        public boolean cinemaPlaying;
        public String cinemaTitle = "未选择本地视频";
        public int cinemaPosMs = 0;
        public int cinemaDurMs = 0;
        public String cinemaAudioTrack = "默认音轨";
        public boolean cinemaSubEnabled = true;
        public String cinemaSubtitleText = "";
        public int volumePct = 50;
        public int stereoMode = VrEngineNative.STEREO_2D;
        public boolean swapEyes;
        public boolean cinemaDim;
        public boolean pcConnected;
        public String pcHost = "192.168.1.100";
        public int pcPort = HomePrefs.DEF_PC_PORT;
        public boolean hz90 = true;
        public int audioOutputMode = HomePrefs.DEF_AUDIO_OUTPUT;
        public boolean glassesAudioDetected = false;
        public float ipdMm = HomePrefs.DEF_IPD_MM;
        public float screenDist = 2.4f;
        public float screenWidth = 2.4f;
        public float screenCurve = 0.35f;
        public int depthMode, depthStrength, depthPosition;
        public String depthSummary = "已关闭";
        public float sharpness = HomePrefs.DEF_SHARPNESS;
        public boolean distortion = true;
        public boolean requirePulsar = false;
        public boolean gazeMode = false;
        /** gazeMode AND standalone 3DoF space-hover (auto-off with 6DoF / Gimbal / 0DoF). */
        public boolean gazeActive = false;
        public int controlMode = VrEngineNative.CTRL_6DOF_DUAL;
        public boolean cf20Connected = false;
        public int cf20Battery = -1;
        public String cf20Status = "未连接";
        public boolean cf20CalReady = true;
        public boolean screenInteract = false;
        public boolean phoneScreenDim = false;
        public boolean debugLogging = false;
        public int trackingState = 0; // 0=3DoF, 1=PULSAR Head, 2=PULSAR Head+Hand, 3=Waiting PULSAR
        public boolean pulsarConnected = false;
        public boolean pulsarHead6Dof = false;
        public boolean hand1Ok = false;
        public boolean hand2Ok = false;
        public int pulsarHz = 0;
        public float headX, headY, headZ;
        public boolean gestureConnected = false;
        public boolean gestureHand0Ok = false;
        public boolean gestureHand1Ok = false;
        public int gestureHz = 0;
    }

    private static final class ButtonItem {
        final String id;
        final String title;
        final String subtitle;
        final RectF rect;
        final boolean active;
        final boolean accent;
        final Runnable onClick;

        ButtonItem(String id, String title, String subtitle, RectF rect,
                   boolean active, boolean accent, Runnable onClick) {
            this.id = id;
            this.title = title;
            this.subtitle = subtitle;
            this.rect = rect;
            this.active = active;
            this.accent = accent;
            this.onClick = onClick;
        }
    }

    private static final class VideoEntry {
        final Uri uri;
        final String name;
        VideoEntry(Uri u, String n) { uri = u; name = n; }
    }

    private final Context ctx;
    private final Actions actions;
    public final HudStatus status = new HudStatus();

    private Surface surface;
    private volatile int activeDrawer = DRAWER_NONE;
    private volatile boolean collapsed = false;
    private boolean showCtrlGuide = false;
    private String hoveredId = null;
    private String dwellId = null;
    private long dwellStartMs = 0;
    private float dwellProgress = 0f;
    private boolean dwellFired = false;
    private volatile String toastText = "";
    private volatile long toastExpireMs = 0;
    private long resetConfirmUntilMs = 0;
    private volatile String lastDrawnSubText = "";
    private long lastClockMinute = -1;
    private final RectF cinemaSeekRect = new RectF(210, 162, W - 210, 198);
    private final List<ButtonItem> buttons = new ArrayList<>();
    private final List<VideoEntry> localVideos = new ArrayList<>();
    private boolean dirty = true;
    private long lastRedrawMs = 0;
    private int lastSyncedBtnHash = 0;

    private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint pStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG | Paint.LINEAR_TEXT_FLAG);
    private final Paint pSub = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG | Paint.LINEAR_TEXT_FLAG);
    private final SimpleDateFormat clockFmt = new SimpleDateFormat("HH:mm", Locale.ROOT);

    private static final String[] STEREO_NAMES = {
        "2D", "半SBS", "全SBS", "半OU", "全OU",
        "180° SBS", "360° 2D", "360° OU", "180° 2D", "180° OU", "360° SBS",
        "鱼眼 2D", "鱼眼 SBS", "鱼眼 OU", "EAC 2D", "EAC SBS", "EAC OU"
    };
    private static final String[] LOCK_NAMES = {
        "空间悬停", "云台柔跟", "绝对锁屏"
    };
    private static final String[] LOCK_SUBS = {
        "3DoF 钉墙", "慢速平滑防晕", "0DoF 纹丝不动"
    };

    public VrHudOverlay(Context ctx, Actions actions) {
        this.ctx = ctx.getApplicationContext();
        this.actions = actions;
        pStroke.setStyle(Paint.Style.STROKE);
        pText.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        pSub.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL));
        refreshLocalVideosAsync();
    }

    public synchronized void attachSurface(Surface s) {
        this.surface = s;
        this.dirty = true;
    }

    public synchronized void showToast(String msg) {
        this.toastText = msg != null ? msg : "";
        this.toastExpireMs = System.currentTimeMillis() + 2600;
        this.dirty = true;
    }

    public synchronized void markDirty() {
        this.dirty = true;
    }

    public synchronized void setCollapsed(boolean c) {
        if (this.collapsed != c) {
            this.collapsed = c;
            if (!c && activeDrawer == DRAWER_CINEMA) {
                refreshLocalVideosAsync();
            }
            this.dirty = true;
        }
    }

    public boolean isCollapsed() {
        return collapsed;
    }

    public int getActiveDrawer() {
        return activeDrawer;
    }

    public synchronized void closeDrawer() {
        if (activeDrawer == DRAWER_PULSAR && showCtrlGuide) {
            showCtrlGuide = false;
            dirty = true;
            return;
        }
        if (activeDrawer != DRAWER_NONE) {
            activeDrawer = DRAWER_NONE;
            showCtrlGuide = false;
            dirty = true;
        }
    }

    /** Normalized top V bound of actually visible HUD widgets so transparent sky space never traps the ray. */
    public float getActiveMinV() {
        if (collapsed) return 0.84f;
        return (activeDrawer == DRAWER_NONE) ? 0.70f : 0.08f;
    }

    /** Lock-free tight UV bounds covering visible HUD elements (used by Pass 4 to skip transparent pixels). */
    public void getActiveContentBounds(float[] out4) {
        boolean hasSub = (lastDrawnSubText != null && !lastDrawnSubText.isEmpty());
        boolean hasToast = (toastText != null && !toastText.isEmpty() && System.currentTimeMillis() < toastExpireMs);
        if (collapsed) {
            if (hasSub) {
                out4[0] = 0.02f; out4[1] = 0.58f; out4[2] = 0.98f; out4[3] = 1.00f;
            } else {
                out4[0] = 0.34f; out4[1] = 0.82f; out4[2] = 0.66f; out4[3] = 1.00f;
            }
        } else if (activeDrawer != DRAWER_NONE || hasToast) {
            out4[0] = 0.0f; out4[1] = 0.0f; out4[2] = 1.0f; out4[3] = 1.0f;
        } else if (hasSub) {
            out4[0] = 0.0f; out4[1] = 0.42f; out4[2] = 1.0f; out4[3] = 1.0f;
        } else {
            out4[0] = 0.0f; out4[1] = 0.64f; out4[2] = 1.0f; out4[3] = 1.0f;
        }
    }

    public void refreshLocalVideosAsync() {
        new Thread(() -> {
            List<VideoEntry> found = new ArrayList<>();
            try {
                String[] proj = {MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME};
                try (Cursor c = ctx.getContentResolver().query(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI, proj, null, null,
                        MediaStore.Video.Media.DATE_MODIFIED + " DESC")) {
                    if (c != null) {
                        while (c.moveToNext() && found.size() < 4) {
                            long id = c.getLong(0);
                            String name = c.getString(1);
                            Uri uri = Uri.withAppendedPath(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, String.valueOf(id));
                            found.add(new VideoEntry(uri, name != null ? name : ("视频 #" + id)));
                        }
                    }
                }
            } catch (Throwable ignored) {}
            synchronized (VrHudOverlay.this) {
                localVideos.clear();
                localVideos.addAll(found);
                dirty = true;
            }
        }, "HudVideoScan").start();
    }

    /**
     * Called from the VR render loop (~30-60Hz) with current hover UV on SLOT_HUD.
     * Handles hover highlight, optional Gaze Dwell auto-click, and throttled Canvas redraw.
     */
    public synchronized boolean updateHoverAndDraw(boolean isHoveringHud, float u, float v) {
        long now = System.currentTimeMillis();
        String newHover = null;
        if (isHoveringHud) {
            float px = u * W;
            float py = v * H;
            for (ButtonItem b : buttons) {
                if (b.rect.contains(px, py)) {
                    newHover = b.id;
                    break;
                }
            }
        }
        if ((newHover == null && hoveredId != null) || (newHover != null && !newHover.equals(hoveredId))) {
            hoveredId = newHover;
            dwellId = newHover;
            dwellStartMs = now;
            dwellProgress = 0f;
            dwellFired = false;
            dirty = true;
        }

        // Gaze Dwell auto-trigger (0.85s steady look at any HUD button when Gaze Mode is on)
        if (status.gazeActive && hoveredId != null && !dwellFired) {
            float prog = Math.min(1f, (now - dwellStartMs) / 1000f);
            if (Math.abs(prog - dwellProgress) > 0.05f) {
                dwellProgress = prog;
                dirty = true;
            }
            if (prog >= 1f) {
                dwellFired = true;
                dwellProgress = 0f;
                triggerButtonById(hoveredId);
                dirty = true;
            }
        } else if (dwellProgress > 0f) {
            dwellProgress = 0f;
            dirty = true;
        }

        // Immediate redraw when live subtitle text changes (keeps subtitles crisp at ~30Hz even when collapsed)
        String curSub = status.cinemaSubEnabled && status.cinemaSubtitleText != null ? status.cinemaSubtitleText : "";
        if (!curSub.equals(lastDrawnSubText)) {
            lastDrawnSubText = curSub;
            dirty = true;
        }

        // Clear expired toast once so it disappears cleanly without continuous polling redraws
        if (!toastText.isEmpty() && now >= toastExpireMs) {
            toastText = "";
            dirty = true;
        }

        // Redraw only when actually needed (zero periodic HWUI redraws while collapsed!)
        boolean needDraw;
        if (collapsed) {
            needDraw = dirty;
        } else if (activeDrawer == DRAWER_PULSAR && status.pulsarConnected) {
            needDraw = dirty || (now - lastRedrawMs >= 500);
        } else if (activeDrawer == DRAWER_CINEMA && status.cinemaPlaying) {
            needDraw = dirty || (now - lastRedrawMs >= 1000);
        } else {
            long curMin = now / 60000L;
            needDraw = dirty || (curMin != lastClockMinute);
        }
        if (!needDraw || surface == null || !surface.isValid()) return false;

        rebuildLayout();
        Canvas c = null;
        try {
            try {
                c = surface.lockHardwareCanvas();
            } catch (Throwable hwErr) {
                c = surface.lockCanvas(null);
            }
            drawCanvas(c, now);
            dirty = false;
            lastRedrawMs = now;
            lastClockMinute = now / 60000L;
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (c != null) {
                try { surface.unlockCanvasAndPost(c); } catch (Throwable ignored) {}
            }
        }
    }

    /** Called when user clicks while laser ray is on SLOT_HUD. */
    public synchronized boolean onClick(float u, float v) {
        float px = u * W;
        float py = v * H;
        if (!collapsed && activeDrawer == DRAWER_CINEMA && status.cinemaDurMs > 0
                && cinemaSeekRect.contains(px, py)) {
            float frac = Math.max(0f, Math.min(1f, (px - cinemaSeekRect.left) / cinemaSeekRect.width()));
            actions.onCinemaSeekFraction(frac);
            dirty = true;
            return true;
        }
        for (ButtonItem b : buttons) {
            if (b.rect.contains(px, py)) {
                if (b.onClick != null) b.onClick.run();
                dirty = true;
                return true;
            }
        }
        return false;
    }

    private void triggerButtonById(String id) {
        for (ButtonItem b : buttons) {
            if (b.id.equals(id) && b.onClick != null) {
                b.onClick.run();
                return;
            }
        }
    }

    private void toggleDrawer(int d) {
        activeDrawer = (activeDrawer == d) ? DRAWER_NONE : d;
        showCtrlGuide = false;
        if (activeDrawer == DRAWER_CINEMA) refreshLocalVideosAsync();
        dirty = true;
    }

    private void rebuildLayout() {
        buttons.clear();
        if (collapsed) {
            // Minimal ultra-subtle translucent pill at bottom edge (lights up only when deliberately looked at)
            buttons.add(new ButtonItem(
                "expand", "▲ 展开菜单", null,
                new RectF(630, 636, 970, 696), false, false,
                () -> setCollapsed(false)));
            syncButtonRectsToNative();
            return;
        }

        // --- Bottom Dock Bar (y = 540..692) ---
        float dockY1 = 556, dockY2 = 682;
        float startX = 76;
        float gap = 18;
        int psm = Math.max(0, Math.min(STEREO_NAMES.length - 1, status.phoneStereoMode));
        String phoneSub = (psm != VrEngineNative.STEREO_2D)
            ? ("3D · " + STEREO_NAMES[psm])
            : (status.phoneTheaterMode
                ? "影院巨幕"
                : (status.phoneCapturing ? (status.phonePortrait ? "竖屏投屏" : "横屏投屏") : "未投屏"));
        String cinemaStereo = STEREO_NAMES[Math.max(0, Math.min(STEREO_NAMES.length - 1, status.stereoMode))];
        String cinemaSub = status.cinemaPlaying ? ("播放中 · " + cinemaStereo) : cinemaStereo;
        String ctrlSub;
        if (status.controlMode == VrEngineNative.CTRL_GAZE) {
            ctrlSub = "注视操作";
        } else if (status.controlMode == VrEngineNative.CTRL_CF20) {
            ctrlSub = status.cf20Connected ? (status.cf20Battery >= 0 ? ("CF20 " + status.cf20Battery + "%") : "CF20在线") : "CF20待连";
        } else if (status.controlMode == VrEngineNative.CTRL_GESTURE) {
            ctrlSub = status.gestureConnected
                ? ("手势 " + (status.gestureHand0Ok ? "L" : "-") + (status.gestureHand1Ok ? "R" : "-"))
                : "手势待连";
        } else {
            ctrlSub = status.pulsarConnected ? "6DoF在线" : "6DoF手柄";
        }
        String[][] dockSpec = {
            {"dock_phone",  "投屏",   phoneSub},
            {"dock_cinema", "3D影院", cinemaSub},
            {"dock_pulsar", "操控模式", ctrlSub},
            {"dock_depth", "2D 转 3D", status.depthMode == VrHostService.DEPTH_OFF ? "关闭"
                : (status.depthMode == VrHostService.DEPTH_CPU ? "CPU" : "GPU") + " · " + status.depthStrength + "%"},
            {"dock_cfg",    "设置",   (status.hz90 ? "90Hz" : "70Hz") + " · " + String.format(Locale.ROOT, "%.0fmm", status.ipdMm)},
            {"dock_hide",   "▼ 收起", "记住当前页"}
        };
        int[] drawerMap = {DRAWER_PHONE, DRAWER_CINEMA, DRAWER_PULSAR, DRAWER_DEPTH, DRAWER_CONFIG, -1};
        float btnW = (W - startX * 2 - gap * (dockSpec.length - 1)) / dockSpec.length;
        for (int i = 0; i < dockSpec.length; i++) {
            float x1 = startX + i * (btnW + gap);
            RectF r = new RectF(x1, dockY1, x1 + btnW, dockY2);
            final int idx = i;
            boolean isPulsarAccent = (i == 2 && status.pulsarConnected);
            boolean active = (drawerMap[i] >= 0 && activeDrawer == drawerMap[i]) || isPulsarAccent;
            buttons.add(new ButtonItem(dockSpec[i][0], dockSpec[i][1], dockSpec[i][2], r, active, isPulsarAccent, () -> {
                if (drawerMap[idx] < 0) {
                    setCollapsed(true);
                } else {
                    toggleDrawer(drawerMap[idx]);
                }
            }));
        }

        // --- Upper Interactive Drawer (y = 128..516) ---
        if (activeDrawer == DRAWER_PHONE) {
            int lm = Math.max(0, Math.min(2, status.cinemaLockMode));
            // Row 1: Core cast & theater controls (5 buttons)
            boolean backToCast = status.cinemaWinVisible && status.phoneCapturing;
            String capTitle = backToCast ? "切回投屏" : (status.phoneCapturing ? "停止投屏" : "开启投屏");
            String capSub = backToCast ? "离开本地影院" : "自适应横竖屏";
            Runnable capAct = backToCast ? actions::onTogglePhoneScreen : actions::onTogglePhoneCapture;
            addRowButtons(168, 92, new String[][]{
                {"ph_cap", capTitle, capSub},
                {"ph_theater", status.phoneTheaterMode ? "影院巨幕: 开" : "影院巨幕: 关", status.phoneTheaterMode ? "7.5m 极暗巨幕" : "推远放大·纯黑背景"},
                {"ph_dim", status.phoneScreenDim ? "极暗省电: 开" : "极暗省电: 关", status.phoneScreenDim ? "平板极暗·眼镜原亮" : "压低背光不挡投屏"},
                {"ph_lock", "稳定: " + LOCK_NAMES[lm], LOCK_SUBS[lm]},
                {"ph_cursor", status.screenInteract ? "光标: 自动隐" : "光标: 仅菜单", status.screenInteract ? "2.5s淡出" : "纯净观影"}
            }, new boolean[]{
                status.phoneCapturing, status.phoneTheaterMode, status.phoneScreenDim,
                lm != VrEngineNative.LOCK_SPACE, status.screenInteract
            }, new Runnable[]{
                capAct,
                actions::onTogglePhoneTheaterMode,
                actions::onTogglePhoneScreenDim,
                actions::onCycleCinemaLockMode,
                actions::onToggleScreenInteract
            });
            addStereoRows(true, 268);
            // Row 3: Fixed 4 spacious slots (Collapse lives directly on the Dock!)
            if (status.phoneStereoMode == VrEngineNative.STEREO_2D) {
                addRowButtons(406, 86, new String[][]{
                    {"ph_home", "⌂ 手机桌面", "返回平板主屏"},
                    {"ph_c_dim", status.cinemaDim ? "暗场: 开" : "暗场: 关", "切换银河/暗场"},
                    {"ph_back", "◀ 返回", "系统 Back"},
                    {"ph_center", "◎ 视角居中", "重置正前方"}
                }, new boolean[]{false, status.cinemaDim, false, false}, new Runnable[]{
                    actions::onPhoneHome,
                    actions::onToggleCinemaDim,
                    actions::onPhoneBack,
                    actions::onRecenter
                });
            } else if (VrEngineNative.projectionOf(status.phoneStereoMode) != VrEngineNative.PROJ_FLAT) {
                addRowButtons(406, 86, new String[][]{
                    {"p3d_swap", status.phoneSwapEyes ? "左右眼互换" : "正常眼序", "纠正反向景深"},
                    {"ph_back", "◀ 返回", "系统 Back"},
                    {"ph_center", "◎ 视角居中", "重置正前方"}
                }, new boolean[]{status.phoneSwapEyes, false, false}, new Runnable[]{
                    actions::onTogglePhoneSwapEyes, actions::onPhoneBack, actions::onRecenter
                });
            } else {
                addRowButtons(406, 86, new String[][]{
                    {"p3d_swap", status.phoneSwapEyes ? "左右眼: 互换" : "左右眼: 正常", "纠正景深反了"},
                    {"p3d_crop", status.phoneCrop169 ? "16:9去黑边:开" : "全屏铺满:开", "对齐 16:10/长屏"},
                    {"ph_back", "◀ 返回", "系统 Back"},
                    {"ph_center", "◎ 视角居中", "重置正前方"}
                }, new boolean[]{status.phoneSwapEyes, status.phoneCrop169, false, false}, new Runnable[]{
                    actions::onTogglePhoneSwapEyes,
                    actions::onTogglePhoneCrop169,
                    actions::onPhoneBack,
                    actions::onRecenter
                });
            }
        } else if (activeDrawer == DRAWER_CINEMA) {
            // Row 1 (below interactive seek bar): Playback + Swap Eyes + Audio Track + Subtitles + Dim
            addRowButtons(206, 74, new String[][]{
                {"cin_pp", status.cinemaPlaying ? "⏸ 暂停" : "▶ 播放", "影院控制"},
                {"cin_rw", "⏪ -15秒", "快退"},
                {"cin_ff", "⏩ +15秒", "快进"},
                {"cin_swap", status.swapEyes ? "左右眼:互换" : "左右眼:正常", "景深纠偏"},
                {"cin_aud", "切换音轨", status.cinemaAudioTrack},
                {"cin_sub", status.cinemaSubEnabled ? "字幕:开" : "字幕:关", "内嵌/SRT"},
                {"cin_dim", status.cinemaDim ? "暗场:开" : "暗场:关", "压暗环境"}
            }, new boolean[]{status.cinemaPlaying, false, false, status.swapEyes, false, status.cinemaSubEnabled, status.cinemaDim},
            new Runnable[]{
                actions::onCinemaPlayPause,
                () -> actions.onCinemaSeekDelta(-15000),
                () -> actions.onCinemaSeekDelta(15000),
                actions::onToggleSwapEyes,
                actions::onCinemaCycleAudioTrack,
                actions::onCinemaToggleSubtitles,
                actions::onToggleCinemaDim
            });
            addStereoRows(false, 288);
            // Row 3: Up to 3 recent local videos + System Picker + Volume -/+
            int recentCount = Math.min(3, localVideos.size());
            int totalSlots = Math.max(1, recentCount) + 3;
            String[][] vids = new String[totalSlots][];
            boolean[] vAct = new boolean[totalSlots];
            Runnable[] vRun = new Runnable[totalSlots];
            int slotIdx = 0;
            if (recentCount == 0) {
                vids[slotIdx] = new String[]{"vid_empty", "暂无相册影片", "点右侧选片"};
                vRun[slotIdx] = actions::onOpenSystemVideoPicker;
                slotIdx++;
            } else {
                for (int i = 0; i < recentCount; i++) {
                    final VideoEntry ve = localVideos.get(i);
                    String shortName = ve.name.length() > 12 ? ve.name.substring(0, 11) + "…" : ve.name;
                    vids[slotIdx] = new String[]{"vid_" + i, shortName, "点击播放"};
                    vAct[slotIdx] = ve.name.equals(status.cinemaTitle);
                    vRun[slotIdx] = () -> { actions.onPlayVideoUri(ve.uri, ve.name); showToast("正在播放: " + shortName); };
                    slotIdx++;
                }
            }
            vids[slotIdx] = new String[]{"cin_pick", "📂 系统选片", "本地 3D 文件"};
            vRun[slotIdx++] = actions::onOpenSystemVideoPicker;
            vids[slotIdx] = new String[]{"cin_vol_m", "🔉 音量 -", status.volumePct + "%"};
            vRun[slotIdx++] = () -> actions.onAdjustVolume(-1);
            vids[slotIdx] = new String[]{"cin_vol_p", "🔊 音量 +", "媒体音量"};
            vRun[slotIdx] = () -> actions.onAdjustVolume(1);
            addRowButtons(424, 80, vids, vAct, vRun);
        } else if (activeDrawer == DRAWER_PC) {
            addRowButtons(252, new String[][]{
                {"pc_conn", status.pcConnected ? "断开 PC 桌面" : "连接 PC 桌面", status.pcHost + ":" + status.pcPort},
                {"pc_center", "◎ 视角居中", "重置 PC 巨幕位置"},
                {"pc_close", "收起抽屉", null}
            }, new boolean[]{status.pcConnected, false, false},
            new Runnable[]{
                actions::onTogglePcStream,
                () -> { actions.onRecenter(); showToast("视角已居中"); },
                () -> activeDrawer = DRAWER_NONE
            });
        } else if (activeDrawer == DRAWER_PULSAR) {
            if (showCtrlGuide) {
                addRowButtons(438, 64, new String[][]{
                    {"ctrl_guide_back", "← 返回操控面板", "也可短按返回键关闭"}
                }, new boolean[]{false}, new Runnable[]{
                    () -> { showCtrlGuide = false; dirty = true; }
                });
            } else {
                int cm = status.controlMode;
                int lm = Math.max(0, Math.min(2, status.cinemaLockMode));
                String cf20Sub = status.cf20Connected
                    ? (!status.cf20CalReady
                        ? "已连 · 建议静置/画8字校准"
                        : (status.cf20Battery >= 0 ? ("已连 · 电量" + status.cf20Battery + "%") : "已连 · 单遥控器独立操作"))
                    : status.cf20Status;
                String gestSub = status.gestureConnected
                    ? ((status.gestureHand0Ok ? "左✓" : "左-") + " " + (status.gestureHand1Ok ? "右✓" : "右-")
                        + (status.gestureHz > 0 ? (" · " + status.gestureHz + "Hz") : ""))
                    : "需 PULSAR 启动手势";
                addRowButtons(198, 102, new String[][]{
                    {"cm_gaze", "注视操作", "无外设 · 盯1秒点击"},
                    {"cm_cf20", "CF20 遥控器", cf20Sub},
                    {"cm_gest", "手势操作", gestSub},
                    {"cm_6dof", "6DoF 双手柄", status.pulsarHead6Dof ? ("PULSAR " + status.pulsarHz + "Hz") : "需 PULSAR 套件"}
                }, new boolean[]{
                    cm == VrEngineNative.CTRL_GAZE,
                    cm == VrEngineNative.CTRL_CF20,
                    cm == VrEngineNative.CTRL_GESTURE,
                    cm == VrEngineNative.CTRL_6DOF_DUAL
                }, new Runnable[]{
                    () -> { showCtrlGuide = false; actions.onSetControlMode(VrEngineNative.CTRL_GAZE); },
                    () -> { showCtrlGuide = false; actions.onSetControlMode(VrEngineNative.CTRL_CF20); },
                    () -> { showCtrlGuide = false; actions.onSetControlMode(VrEngineNative.CTRL_GESTURE); },
                    () -> { showCtrlGuide = false; actions.onSetControlMode(VrEngineNative.CTRL_6DOF_DUAL); }
                });

                if (cm == VrEngineNative.CTRL_GAZE) {
                    addRowButtons(328, 102, new String[][]{
                        {"gaze_rec", "◎ 头部视角居中", "重置正前方视野"},
                        {"gaze_int", status.screenInteract ? "画面可点: 自动隐" : "画面可点: 仅菜单", status.screenInteract ? "凝视2.5s自动淡出" : "纯净观影防误触"},
                        {"gaze_lock", "稳定: " + LOCK_NAMES[lm], LOCK_SUBS[lm]},
                        {"ctrl_guide", "📖 操作说明", "查看注视操控说明"}
                    }, new boolean[]{false, status.screenInteract, lm != VrEngineNative.LOCK_SPACE, false},
                    new Runnable[]{
                        actions::onRecenter,
                        actions::onToggleScreenInteract,
                        actions::onCycleCinemaLockMode,
                        () -> { showCtrlGuide = true; dirty = true; }
                    });
                } else if (cm == VrEngineNative.CTRL_CF20) {
                    addRowButtons(328, 102, new String[][]{
                        {"cf20_act", status.cf20Connected ? "◎ 回正CF20射线" : "↻ 重连 CF20", status.cf20Connected ? "对齐当前视线方向" : "请先在手机端配对"},
                        {"cf20_rec", "◎ 头部视角居中", "同步回正画面与射线"},
                        {"cf20_lock", "稳定: " + LOCK_NAMES[lm], LOCK_SUBS[lm]},
                        {"ctrl_guide", "📖 操作说明", "查看 CF20 按键指南"}
                    }, new boolean[]{status.cf20Connected, false, lm != VrEngineNative.LOCK_SPACE, false},
                    new Runnable[]{
                        () -> {
                            if (status.cf20Connected) {
                                actions.onRecenterCf20();
                            } else {
                                actions.onReconnectCf20();
                            }
                        },
                        actions::onRecenter,
                        actions::onCycleCinemaLockMode,
                        () -> { showCtrlGuide = true; dirty = true; }
                    });
                } else if (cm == VrEngineNative.CTRL_GESTURE) {
                    String gLaunchSub = status.gestureConnected
                        ? ("在线 " + (status.gestureHz > 0 ? (status.gestureHz + "Hz") : "已连"))
                        : "打开后点「启动手势」";
                    addRowButtons(328, 102, new String[][]{
                        {"gest_launch", "打开 PULSAR", gLaunchSub},
                        {"gest_rec", "◎ 头部视角居中", "重置 6DoF 与手部原点"},
                        {"gest_lock", "稳定: " + LOCK_NAMES[lm], LOCK_SUBS[lm]},
                        {"ctrl_guide", "📖 操作说明", "查看裸手手势指南"}
                    }, new boolean[]{status.gestureConnected, false, lm != VrEngineNative.LOCK_SPACE, false},
                    new Runnable[]{
                        actions::onLaunchPulsar,
                        actions::onRecenter,
                        actions::onCycleCinemaLockMode,
                        () -> { showCtrlGuide = true; dirty = true; }
                    });
                } else {
                    String plSub = status.pulsarHead6Dof
                        ? ("已定位 (" + status.pulsarHz + "Hz)")
                        : (status.pulsarConnected ? "已连UDP·待定位" : "打开后在前台启服务");
                    addRowButtons(328, 102, new String[][]{
                        {"pl_launch", "打开 PULSAR", plSub},
                        {"pl_req", status.requirePulsar ? "仅允许 PULSAR: 开" : "自动兜底 3DoF: 开", status.requirePulsar ? "严格依赖 PULSAR" : "无6DoF时用CV10 3DoF"},
                        {"pl_rec", "◎ 头部视角居中", "重置 6DoF 空间原点"},
                        {"ctrl_guide", "📖 操作说明", "查看 6DoF 手柄说明"}
                    }, new boolean[]{status.pulsarHead6Dof, status.requirePulsar, false, false},
                    new Runnable[]{
                        actions::onLaunchPulsar,
                        actions::onToggleRequirePulsar,
                        actions::onRecenter,
                        () -> { showCtrlGuide = true; dirty = true; }
                    });
                }
            }
        } else if (activeDrawer == DRAWER_DEPTH) {
            int mode = status.depthMode;
            addRowButtons(168, 92, new String[][]{
                {"depth_off", "关闭", "原始画面"},
                {"depth_cpu", "CPU 估深", "处理器"},
                {"depth_gpu", "GPU 估深", "图形处理器"}
            }, new boolean[]{mode == VrHostService.DEPTH_OFF, mode == VrHostService.DEPTH_CPU,
                mode == VrHostService.DEPTH_GPU}, new Runnable[]{
                () -> actions.onDepthMode(VrHostService.DEPTH_OFF),
                () -> actions.onDepthMode(VrHostService.DEPTH_CPU),
                () -> actions.onDepthMode(VrHostService.DEPTH_GPU)
            });
            String strength = "当前 " + status.depthStrength + "%";
            String position = "当前 " + (status.depthPosition > 0 ? "+" : "") + status.depthPosition;
            addRowButtons(276, 88, new String[][]{
                {"depth_less", "深度 −5%", strength}, {"depth_more", "深度 +5%", strength}
            }, new boolean[]{false, false}, new Runnable[]{
                () -> actions.onDepthStrength(-5), () -> actions.onDepthStrength(5)
            });
            addRowButtons(380, 96, new String[][]{
                {"depth_back", "出屏 −5 · 推远", position}, {"depth_front", "出屏 +5 · 拉近", position}
            }, new boolean[]{false, false}, new Runnable[]{
                () -> actions.onDepthPosition(-5), () -> actions.onDepthPosition(5)
            });
        } else if (activeDrawer == DRAWER_CONFIG) {
            int sharpPercent = Math.round(status.sharpness * 100f);
            String sharpSub = sharpPercent == 0 ? "关闭" : sharpPercent == 35 ? "柔和 35%"
                : sharpPercent == 65 ? "标准 65%" : sharpPercent == 100 ? "锐利 100%" : sharpPercent + "%";
            addRowButtons(168, 92, new String[][]{
                {"cfg_90", "90Hz 高刷", "CV10 PC 模式"},
                {"cfg_70", "70Hz 标准", "兼容模式"},
                {"cfg_ipd_m", "瞳距 IPD -", String.format(Locale.ROOT, "%.1f mm", status.ipdMm)},
                {"cfg_ipd_p", "瞳距 IPD +", "55~80 mm"},
                {"cfg_sharp", "画面锐度", sharpSub},
                {"cfg_dist", status.distortion ? "畸变校正: 开" : "畸变校正: 关", "CV10 色散"}
            }, new boolean[]{status.hz90, !status.hz90, false, false, sharpPercent > 0, status.distortion},
            new Runnable[]{
                () -> actions.onSetRefreshMode(true),
                () -> actions.onSetRefreshMode(false),
                () -> actions.onAdjustIpd(-1.0f),
                () -> actions.onAdjustIpd(1.0f),
                actions::onCycleSharpness,
                actions::onToggleDistortion
            });
            boolean audioPhone = (status.audioOutputMode == HomePrefs.AUDIO_OUT_PHONE);
            String audioSub = audioPhone ? "手机/平板扬声器" : (status.glassesAudioDetected ? "CV10 眼镜(已连)" : "眼镜优先");
            addRowButtons(276, 92, new String[][]{
                {"cfg_dm", "屏幕拉近", String.format(Locale.ROOT, "%.1f m", status.screenDist)},
                {"cfg_dp", "屏幕推远", "1.2~10.0 m"},
                {"cfg_wm", "屏幕缩小", String.format(Locale.ROOT, "宽 %.1f m", status.screenWidth)},
                {"cfg_wp", "屏幕放大", "1.2~10.0 m"},
                {"cfg_cv", String.format(Locale.ROOT, "弧度 %.0f%%", status.screenCurve * 100), "循环切换"},
                {"cfg_aud", audioPhone ? "声音: 手机" : "声音: 眼镜", audioSub}
            }, new boolean[]{false, false, false, false, false, !audioPhone && status.glassesAudioDetected},
            new Runnable[]{
                () -> actions.onAdjustDist(-0.4f),
                () -> actions.onAdjustDist(0.4f),
                () -> actions.onAdjustWidth(-0.4f),
                () -> actions.onAdjustWidth(0.4f),
                () -> actions.onAdjustCurve(0.2f),
                actions::onToggleAudioOutput
            });
            addRowButtons(384, 92, new String[][]{
                {"cfg_reset", "↺ 恢复默认参数", "双击确认 · 保留视角"},
                {"dbg_toggle", status.debugLogging ? "● 调试日志: 开" : "调试日志: 关", "默认关闭 · 写日志"},
                {"dbg_mark", "⚑ 标记异常时刻", "在日志中打点"},
                {"dbg_snap", "📋 导出诊断快照", "含 USB/显示/logcat"}
            }, new boolean[]{false, status.debugLogging, false, false},
            new Runnable[]{
                () -> {
                    long now = System.currentTimeMillis();
                    if (now < resetConfirmUntilMs) {
                        resetConfirmUntilMs = 0;
                        actions.onResetDefaults();
                    } else {
                        resetConfirmUntilMs = now + 4000;
                        showToast("4 秒内再点一次确认恢复默认空间与光学参数");
                    }
                },
                actions::onToggleDebugLogging,
                actions::onMarkDebugAnomaly,
                actions::onExportDebugSnapshot
            });
        }
        syncButtonRectsToNative();
    }

    private void syncButtonRectsToNative() {
        boolean hasSeek = (!collapsed && activeDrawer == DRAWER_CINEMA && status.cinemaDurMs > 0);
        int count = buttons.size() + (hasSeek ? 1 : 0);
        float[] rects = new float[count * 4];
        int h = 17;
        int idx = 0;
        for (ButtonItem b : buttons) {
            float u0 = b.rect.left / W;
            float v0 = b.rect.top / H;
            float u1 = b.rect.right / W;
            float v1 = b.rect.bottom / H;
            rects[idx++] = u0;
            rects[idx++] = v0;
            rects[idx++] = u1;
            rects[idx++] = v1;
            h = 31 * h + Float.floatToIntBits(u0);
            h = 31 * h + Float.floatToIntBits(v0);
            h = 31 * h + Float.floatToIntBits(u1);
            h = 31 * h + Float.floatToIntBits(v1);
        }
        if (hasSeek) {
            float u0 = cinemaSeekRect.left / W;
            float v0 = cinemaSeekRect.top / H;
            float u1 = cinemaSeekRect.right / W;
            float v1 = cinemaSeekRect.bottom / H;
            rects[idx++] = u0;
            rects[idx++] = v0;
            rects[idx++] = u1;
            rects[idx++] = v1;
            h = 31 * h + Float.floatToIntBits(u0);
            h = 31 * h + Float.floatToIntBits(v0);
            h = 31 * h + Float.floatToIntBits(u1);
            h = 31 * h + Float.floatToIntBits(v1);
        }
        if (h != lastSyncedBtnHash) {
            lastSyncedBtnHash = h;
            try {
                VrEngineNative.setHudButtonRects(rects);
            } catch (Throwable ignored) {}
        }
    }

    private void addStereoRows(boolean phone, float y) {
        int mode = phone ? status.phoneStereoMode : status.stereoMode;
        int projection = VrEngineNative.projectionOf(mode);
        int layout = VrEngineNative.layoutOf(mode);
        String prefix = phone ? "p_" : "c_";
        String[] names = {"平面", "VR180", "鱼眼 180°", "VR360", "EAC 360°"};
        String[][] items = new String[names.length][];
        boolean[] active = new boolean[names.length];
        Runnable[] clicks = new Runnable[names.length];
        for (int i = 0; i < names.length; i++) {
            final int proj = i;
            items[i] = new String[]{prefix + "proj_" + i, names[i]};
            active[i] = projection == i;
            clicks[i] = () -> actions.onProjection(phone, proj);
        }
        addRowButtons(y, 60, items, active, clicks);
        boolean sized = projection == VrEngineNative.PROJ_FLAT && layout != VrEngineNative.LAYOUT_2D;
        int n = sized ? 4 : 3;
        items = new String[n][];
        active = new boolean[n];
        clicks = new Runnable[n];
        String[] labels = {"2D 单眼", "左右 3D · SBS", "上下 3D · OU"};
        for (int i = 0; i < labels.length; ++i) {
            final int split = i;
            items[i] = new String[]{prefix + "lay_" + i, labels[i]};
            active[i] = layout == i;
            clicks[i] = () -> actions.onLayout(phone, split);
        }
        if (sized) {
            boolean full = VrEngineNative.isFullAspect3d(mode);
            String axis = layout == VrEngineNative.LAYOUT_SBS ? "宽" : "高";
            items[3] = new String[]{prefix + "size", (full ? "全" : "半") + axis + " · 切换比例"};
            active[3] = full;
            clicks[3] = () -> actions.onFullSize(phone, VrEngineNative.combineStereoMode(projection, layout, !full));
        }
        addRowButtons(y+68, 60, items, active, clicks);
    }

    private void addRowButtons(float y, String[][] items, boolean[] active, Runnable[] actionsArr) {
        addRowButtons(y, 96, items, active, actionsArr);
    }

    private void addRowButtons(float y, float bh, String[][] items, boolean[] active, Runnable[] actionsArr) {
        int n = items.length;
        float marginX = 96;
        float gap = 14;
        float totalW = W - marginX * 2;
        float bw = (totalW - gap * (n - 1)) / n;
        for (int i = 0; i < n; i++) {
            float x = marginX + i * (bw + gap);
            buttons.add(new ButtonItem(
                items[i][0], items[i][1], items[i].length > 2 ? items[i][2] : null,
                new RectF(x, y, x + bw, y + bh),
                active != null && i < active.length && active[i],
                false,
                actionsArr != null && i < actionsArr.length ? actionsArr[i] : null));
        }
    }

    private void drawCanvas(Canvas c, long now) {
        c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
        c.save();
        float sx = c.getWidth() / (float) W;
        float sy = c.getHeight() / (float) H;
        c.scale(sx > 0f ? sx : RETINA_SCALE, sy > 0f ? sy : RETINA_SCALE);
        try {
            drawCanvasLogical(c, now);
        } finally {
            c.restore();
        }
    }

    private void drawCanvasLogical(Canvas c, long now) {

        if (collapsed) {
            drawSubtitleOverlay(c, 540f);
            for (ButtonItem b : buttons) drawCollapsedPill(c, b);
            return;
        }

        // Upper Drawer Glass Panel (if open)
        if (activeDrawer != DRAWER_NONE) {
            RectF drawerBg = new RectF(60, 74, W - 60, 520);
            pFill.setColor(0xD80B1324);
            c.drawRoundRect(drawerBg, 30, 30, pFill);
            pStroke.setColor(0x8842D9C8);
            pStroke.setStrokeWidth(2.5f);
            c.drawRoundRect(drawerBg, 30, 30, pStroke);

            // Subtle non-button top drag handle pill in drawer header (buttons strictly click; drag here to move HUD)
            pFill.setColor(0x5594B8D8);
            c.drawRoundRect(new RectF(W * 0.5f - 70, 82, W * 0.5f + 70, 89), 4, 4, pFill);

            // Drawer Header Title & Telemetry
            String header = "";
            String sub = "";
            switch (activeDrawer) {
                case DRAWER_PHONE:
                    header = "投屏控制台";
                    sub = (status.phoneCapturing ? "投屏运行中" : "未开启投屏")
                        + (status.phoneTheaterMode ? " · 影院巨幕" : "")
                        + " · " + VrEngineNative.stereoShortName(status.phoneStereoMode)
                        + (status.phoneStereoMode != 0 && VrEngineNative.projectionOf(status.phoneStereoMode) == VrEngineNative.PROJ_FLAT && status.phoneCrop169 ? " · 16:9去黑边" : "");
                    break;
                case DRAWER_CINEMA: {
                    String shortT = status.cinemaTitle != null && status.cinemaTitle.length() > 14
                        ? status.cinemaTitle.substring(0, 13) + "…"
                        : status.cinemaTitle;
                    header = "3D 影院 · " + shortT;
                    sub = "当前 · " + VrEngineNative.stereoShortName(status.stereoMode);
                    break;
                }
                case DRAWER_PC:
                    header = "局域网 PC 桌面串流";
                    sub = "目标主机 " + status.pcHost + ":" + status.pcPort + " · 射线可直接操作电脑鼠标";
                    break;
                case DRAWER_PULSAR:
                    if (showCtrlGuide) {
                        if (status.controlMode == VrEngineNative.CTRL_GAZE) {
                            header = "注视操作 · 操作说明";
                            sub = "无外设单机观影指南";
                        } else if (status.controlMode == VrEngineNative.CTRL_CF20) {
                            header = "CF20 遥控器 · 操作说明";
                            sub = "华为官方 BLE 3DoF 单手遥控器完整按键指南";
                        } else if (status.controlMode == VrEngineNative.CTRL_GESTURE) {
                            header = "裸手手势 · 操作说明";
                            sub = "双目裸手 21 点 3D 骨骼与捏合交互指南（物理手柄自动互斥断开）";
                        } else {
                            header = "6DoF 双手柄 · 操作说明";
                            sub = "PULSAR 6DoF 套件联动与空间交互指南";
                        }
                    } else {
                        header = "操控方式切换";
                        sub = status.pulsarHead6Dof
                            ? String.format(Locale.ROOT, "四选一互斥 · 6DoF %dHz · 头显(%.2f,%.2f,%.2f)m · CF20:%s",
                                status.pulsarHz, status.headX, status.headY, status.headZ,
                                status.cf20Connected ? "已连" : "未连")
                            : (status.cf20Connected
                                ? ("四选一互斥 · CF20 已连接" + (status.cf20Battery >= 0 ? (" · 电量 " + status.cf20Battery + "%") : ""))
                                : "四选一互斥 · 下方显示当前模式专属按钮与说明");
                    }
                    break;
                case DRAWER_DEPTH:
                    header = "2D 转 3D · " + status.depthSummary;
                    sub = "仅作用于 Home 当前平面 2D 主屏";
                    break;
                case DRAWER_CONFIG:
                    header = "显示与光学设置";
                    sub = "眼镜内实时生效 · 支持 90Hz 切屏、瞳距与曲面巨幕尺寸微调";
                    break;
            }
            pText.setColor(0xFFECF4FF);
            pText.setTextSize(30);
            pText.setTextAlign(Paint.Align.LEFT);
            c.drawText(header, 98, 122, pText);

            pSub.setColor(0xFF8FA8C8);
            pSub.setTextSize(21);
            pSub.setTextAlign(Paint.Align.LEFT);
            c.drawText(sub, 98, 152, pSub);

            if (activeDrawer == DRAWER_CINEMA) {
                drawCinemaSeekBar(c);
            } else if (activeDrawer == DRAWER_PULSAR && showCtrlGuide) {
                drawControlGuide(c);
            }
        }

        // Bottom Dock Glass Bar
        RectF dockBg = new RectF(52, 534, W - 52, 704);
        pFill.setColor(0xE60B1324);
        c.drawRoundRect(dockBg, 34, 34, pFill);
        pStroke.setColor(0x9935567A);
        pStroke.setStrokeWidth(2.5f);
        c.drawRoundRect(dockBg, 34, 34, pStroke);

        // Floating Status Strip right above Dock (when no drawer open) or top-right of drawer
        float stripY = activeDrawer == DRAWER_NONE ? 516 : 122;
        String trackBadge;
        int badgeCol;
        if (status.trackingState == 2) { trackBadge = "● PULSAR 6DoF 头+手柄"; badgeCol = 0xFF42F5D8; }
        else if (status.trackingState == 1) { trackBadge = "● PULSAR 6DoF 头显"; badgeCol = 0xFF42F5D8; }
        else if (status.trackingState == 3) { trackBadge = "● 等待 PULSAR 6DoF"; badgeCol = 0xFFF5B842; }
        else { trackBadge = "● CV10 3DoF 模式"; badgeCol = 0xFF60B5FF; }

        int badgeLock = Math.max(0, Math.min(2, status.cinemaLockMode));
        String ctrlBadge;
        if (status.controlMode == VrEngineNative.CTRL_GAZE) ctrlBadge = "注视操作";
        else if (status.controlMode == VrEngineNative.CTRL_CF20) ctrlBadge = status.cf20Connected ? "CF20已连" : "CF20待连";
        else if (status.controlMode == VrEngineNative.CTRL_GESTURE) {
            ctrlBadge = status.gestureConnected
                ? ("手势(" + (status.gestureHand0Ok ? "L✓" : "L-") + (status.gestureHand1Ok ? "R✓" : "R-") + ")")
                : "手势待连";
        }
        else ctrlBadge = "6DoF手柄";
        String rightMeta = trackBadge + "  ·  " + LOCK_NAMES[badgeLock]
            + "  ·  " + (status.hz90 ? "90Hz" : "70Hz")
            + "  ·  " + ctrlBadge
            + "  ·  " + clockFmt.format(new Date(now));
        pSub.setColor(badgeCol);
        pSub.setTextSize(21);
        pSub.setTextAlign(Paint.Align.RIGHT);
        c.drawText(rightMeta, W - 96, stripY, pSub);

        if (activeDrawer == DRAWER_NONE) {
            pText.setColor(0xFF67EAD2);
            pText.setTextSize(23);
            pText.setTextAlign(Paint.Align.LEFT);
            c.drawText("PULSAR-HOME  VR 原生控制台", 96, stripY, pText);
        }

        // Draw all interactive buttons
        for (ButtonItem b : buttons) {
            drawButton(c, b);
        }

        // Live subtitle line when dock is open without a covering drawer
        if (activeDrawer == DRAWER_NONE) {
            drawSubtitleOverlay(c, 420f);
        }

        // Toast pill at very top if active (width adapts dynamically to text length so long Chinese never clips!)
        if (!toastText.isEmpty() && now < toastExpireMs) {
            pText.setTextSize(24);
            pText.setTextAlign(Paint.Align.CENTER);
            float tw = pText.measureText(toastText);
            float halfW = Math.max(220f, Math.min(W * 0.5f - 60f, tw * 0.5f + 46f));
            RectF tr = new RectF(W * 0.5f - halfW, 12, W * 0.5f + halfW, 62);
            pFill.setColor(0xEE102438);
            c.drawRoundRect(tr, 24, 24, pFill);
            pStroke.setColor(0xFF67EAD2);
            pStroke.setStrokeWidth(2f);
            c.drawRoundRect(tr, 24, 24, pStroke);
            pText.setColor(0xFF67EAD2);
            c.drawText(toastText, W * 0.5f, 45, pText);
        }
    }

    private void drawControlGuide(Canvas c) {
        RectF card = new RectF(96, 168, W - 96, 424);
        pFill.setColor(0x99101D33);
        c.drawRoundRect(card, 20f, 20f, pFill);
        pStroke.setColor(0x554CA8FF);
        pStroke.setStrokeWidth(2.0f);
        c.drawRoundRect(card, 20f, 20f, pStroke);

        String[][] lines;
        if (status.controlMode == VrEngineNative.CTRL_CF20) {
            lines = new String[][]{
                {"扳机键 / 确认键：", "点击画面或菜单；手机投屏画面内按住拖动可滑动手机"},
                {"屏幕外四角：", "靠近显现 → 按住拖动缩放大小；按住四角时点上/下推远拉近（最远 10m）"},
                {"屏幕外顶部/底部白条：", "靠近显现 → 按住白条拖动调整屏幕空间位置"},
                {"左右方向键按下：", "横屏投屏 / 3D 影院快退、快进 5 秒（按住可连续进退）"},
                {"返回键：", "短按返回 / 关菜单；手机投屏时长按返回手机桌面"},
                {"Home / 音量键：", "Home 短按开关菜单、长按一键回正视角与射线；音量键调媒体音量"}
            };
        } else if (status.controlMode == VrEngineNative.CTRL_GAZE) {
            lines = new String[][]{
                {"视线瞄准 + 凝视：", "无外设单机观影模式，将准星停留在按钮上约 1 秒自动点击"},
                {"仅空间悬停生效：", "切到「云台柔跟」或「绝对锁屏」时自动隐藏注视准星防干扰"},
                {"画面可点开关：", "关闭时仅菜单响应凝视，观影无误触；开启时 2.5 秒自动隐藏"},
                {"视角回中：", "画面偏移时可凝视菜单「头部视角居中」或手机端一键回正"}
            };
        } else if (status.controlMode == VrEngineNative.CTRL_GESTURE) {
            lines = new String[][]{
                {"前置联动：", "点「打开 PULSAR」并在首页启动手势；物理 6DoF 手柄与 CF20 自动互斥断开"},
                {"射线与骨骼：", "抬手进入视野自动显示 3D 双手骨骼与指向射线，靠近捏合时指尖高亮"},
                {"捏合点击：", "拇指与食指轻捏并松开，即可点击菜单、按钮或手机投屏画面"},
                {"捏合拖拽：", "手机画面内捏住滑动可刷屏；捏住屏幕外顶部/底部白条位移，捏住四角缩放大小"},
                {"失跟保护：", "手离开视野自动取消当前捏合与拖拽，绝不误触；再次入镜需先松开手指"}
            };
        } else {
            lines = new String[][]{
                {"前置联动：", "先点击「打开 PULSAR」启动 6DoF 服务，再切回 Home 自动接入头显与双手柄"},
                {"扳机 / 主键：", "点击菜单与画面；指向屏幕外顶部/底部白条拖动位移，指向屏幕外四角拖动缩放"},
                {"摇杆推拉：", "按住屏幕外四角时推摇杆前后调节距离（1.2m–10m）；普通状态推摇杆可切集/快进"},
                {"自动兜底 3DoF：", "关闭「仅允许 PULSAR」时，未连套件自动回落 CV10 3DoF 观影"}
            };
        }

        float y = 212f;
        float lineH = lines.length >= 6 ? 35f : 44f;
        pText.setTextSize(22f);
        pText.setTextAlign(Paint.Align.LEFT);
        pSub.setTextSize(22f);
        pSub.setTextAlign(Paint.Align.LEFT);
        for (String[] row : lines) {
            pText.setColor(0xFF67EAD2);
            c.drawText(row[0], 126f, y, pText);
            float kw = pText.measureText(row[0]);
            pSub.setColor(0xFFE8F1FF);
            c.drawText(row[1], 126f + kw, y, pSub);
            y += lineH;
        }
    }

    private void drawCinemaSeekBar(Canvas c) {
        String posStr = CinemaPlayer.formatTimeMs(status.cinemaPosMs);
        String durStr = CinemaPlayer.formatTimeMs(status.cinemaDurMs);
        float cy = cinemaSeekRect.centerY();

        pSub.setColor(0xFFD0E4FA);
        pSub.setTextSize(21);
        pSub.setTextAlign(Paint.Align.RIGHT);
        c.drawText(posStr, cinemaSeekRect.left - 18f, cy + 7f, pSub);
        pSub.setTextAlign(Paint.Align.LEFT);
        c.drawText(durStr, cinemaSeekRect.right + 18f, cy + 7f, pSub);

        RectF track = new RectF(cinemaSeekRect.left, cy - 5f, cinemaSeekRect.right, cy + 5f);
        pFill.setColor(0x88243A56);
        c.drawRoundRect(track, 5f, 5f, pFill);

        float frac = status.cinemaDurMs > 0
            ? Math.max(0f, Math.min(1f, status.cinemaPosMs / (float) status.cinemaDurMs))
            : 0f;
        float knobX = track.left + track.width() * frac;
        if (frac > 0.001f) {
            RectF fill = new RectF(track.left, track.top, knobX, track.bottom);
            pFill.setColor(0xFF4EE8D2);
            c.drawRoundRect(fill, 5f, 5f, pFill);
        }
        pFill.setColor(0xFFFFFFFF);
        c.drawCircle(knobX, cy, 10f, pFill);
    }

    private void drawSubtitleOverlay(Canvas c, float bottomY) {
        if (!status.cinemaSubEnabled || status.cinemaSubtitleText == null || status.cinemaSubtitleText.isEmpty()) {
            return;
        }
        String[] lines = status.cinemaSubtitleText.split("\\r?\\n");
        pText.setTextSize(28);
        pText.setTextAlign(Paint.Align.CENTER);
        float maxW = 0f;
        int lineCount = Math.min(2, lines.length);
        for (int i = 0; i < lineCount; i++) {
            maxW = Math.max(maxW, pText.measureText(lines[i]));
        }
        if (maxW < 1f) return;
        float padX = 28f, lineH = 36f;
        float boxH = lineCount * lineH + 18f;
        float halfW = Math.min(W * 0.5f - 60f, maxW * 0.5f + padX);
        RectF bg = new RectF(W * 0.5f - halfW, bottomY - boxH, W * 0.5f + halfW, bottomY);
        pFill.setColor(0xB8060B14);
        c.drawRoundRect(bg, 14f, 14f, pFill);
        pText.setColor(0xFFF6FAFF);
        for (int i = 0; i < lineCount; i++) {
            c.drawText(lines[i], W * 0.5f, bg.top + 34f + i * lineH, pText);
        }
    }

    private void drawCollapsedPill(Canvas c, ButtonItem b) {
        boolean isHover = b.id.equals(hoveredId);
        // Ultra-dim when not hovered so dark cinema feels 100% distraction-free; lights up when looked at
        pFill.setColor(isHover ? 0xE6183E52 : 0x3A0B1524);
        c.drawRoundRect(b.rect, 28, 28, pFill);

        if (isHover && status.gazeActive && dwellProgress > 0f) {
            RectF prog = new RectF(
                b.rect.left + 12, b.rect.bottom - 9,
                b.rect.left + 12 + (b.rect.width() - 24) * dwellProgress, b.rect.bottom - 3);
            pFill.setColor(0xFF67EAD2);
            c.drawRoundRect(prog, 4, 4, pFill);
        }

        pStroke.setColor(isHover ? 0xFF67EAD2 : 0x444A6888);
        pStroke.setStrokeWidth(isHover ? 3.0f : 1.5f);
        c.drawRoundRect(b.rect, 28, 28, pStroke);

        pText.setTextAlign(Paint.Align.CENTER);
        pText.setColor(isHover ? 0xFFFFFFFF : 0x779EB8D4);
        pText.setTextSize(isHover ? 24 : 21);
        c.drawText(b.title, b.rect.centerX(), b.rect.centerY() + 8, pText);
    }

    private void drawButton(Canvas c, ButtonItem b) {
        boolean isHover = b.id.equals(hoveredId);
        int bgCol;
        if (isHover) bgCol = 0xEE1B445A;
        else if (b.accent) bgCol = 0xDD133A46;
        else if (b.active) bgCol = 0xDD193352;
        else bgCol = 0xCC121E33;

        pFill.setColor(bgCol);
        c.drawRoundRect(b.rect, 20, 20, pFill);

        // Gaze Dwell fill bar along bottom of hovered button
        if (isHover && status.gazeActive && dwellProgress > 0f) {
            RectF prog = new RectF(
                b.rect.left + 8, b.rect.bottom - 10,
                b.rect.left + 8 + (b.rect.width() - 16) * dwellProgress, b.rect.bottom - 4);
            pFill.setColor(0xFF67EAD2);
            c.drawRoundRect(prog, 4, 4, pFill);
        }

        pStroke.setColor(isHover ? 0xFF67EAD2 : (b.active ? 0xFF4CA8FF : 0x66405C7D));
        pStroke.setStrokeWidth(isHover ? 3.5f : 2.0f);
        c.drawRoundRect(b.rect, 20, 20, pStroke);

        float cx = b.rect.centerX();
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setColor(isHover ? 0xFFFFFFFF : (b.active ? 0xFF7AF5E2 : 0xFFE8F1FF));
        pText.setTextSize(b.subtitle != null ? 26 : 27);
        float ty = b.subtitle != null ? (b.rect.centerY() - 4) : (b.rect.centerY() + 10);
        c.drawText(b.title, cx, ty, pText);

        if (b.subtitle != null) {
            pSub.setTextAlign(Paint.Align.CENTER);
            pSub.setColor(isHover ? 0xFFB8F8EC : 0xFF8CA5C4);
            pSub.setTextSize(19);
            c.drawText(b.subtitle, cx, b.rect.centerY() + 28, pSub);
        }
    }
}
