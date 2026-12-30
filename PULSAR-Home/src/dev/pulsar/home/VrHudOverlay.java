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

    public static final int DRAWER_NONE    = 0;
    public static final int DRAWER_PHONE   = 1;
    public static final int DRAWER_CINEMA  = 2;
    public static final int DRAWER_PULSAR  = 4;
    public static final int DRAWER_CONFIG  = 5;
    public static final int DRAWER_DEPTH   = 6;
    public static final int DRAWER_QUALITY = 7;

    public interface Actions {
        void onTogglePhoneScreen();
        void onTogglePhoneCapture();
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
        void onPhoneTrim();
        void onTogglePhoneScreenDim();
        void onTogglePhoneTheaterMode();

        void onPlayVideoUri(Uri uri, String title);
        void onPlayHistoryEntry(CinemaPlaylistStore.HistoryEntry entry);
        void onPlayLanItem(LanServerConfig server, LanServerConfig.MediaItem item,
                           List<LanServerConfig.MediaItem> siblings);
        void onLoadLanSubtitle(LanServerConfig server, LanServerConfig.MediaItem subItem);
        void onPlayCloudItem(CloudAccountConfig account, LanServerConfig.MediaItem item,
                             List<LanServerConfig.MediaItem> siblings);
        void onLoadCloudSubtitle(CloudAccountConfig account, LanServerConfig.MediaItem subItem);
        void onCinemaStop();
        void onCinemaPlayPause();
        void onCinemaPrev();
        void onCinemaNext();
        void onCinemaSeekDelta(int deltaMs);
        void onCinemaSeekFraction(float fraction);
        void onCinemaCycleSpeed();
        void onCinemaCycleEq();
        void onCinemaCycleLoopMode();
        void onCinemaCycleSleepTimer();
        void onCinemaCycleAspect();
        void onCinemaToggleCrop();
        void onCinemaCycleAudioTrack();
        void onCinemaToggleAudioOutput();
        void onCinemaToggleSubtitles();
        void onCinemaCycleOnlineSubtitle();
        void onCinemaCycleEmbeddedSubtitle();
        void onCinemaCycleSubtitleScale();
        void onCinemaCycleSubtitleColor();
        void onCinemaCycleSubtitleBgAlpha();
        void onCinemaCycleSubtitleBilingual();
        void onCinemaAdjustSubtitleOffsetY(int deltaPx);
        void onCinemaResetSubtitleOffsetY();
        void onCinemaAdjustSubtitleDelay(int deltaMs);
        void onCinemaResetSubtitleDelay();
        void onAdjustVolume(int step);
        void onToggleSwapEyes();
        void onToggleCinemaDim();

        void onLaunchPulsar();
        void onRecenter();
        void onToggleRequirePulsar();
        void onToggleGazeMode();
        void onSetHands(int mask);
        void onSetControlMode(int mode);
        void onRecenterCf20();
        void onReconnectCf20();

        void onSetRefreshMode(boolean hz90);
        void onApplyScreenPreset(int index);
        void onCycleHomeEnv();
        void onAdjustIpd(float deltaMm);
        void onAdjustDist(float deltaM);
        void onAdjustWidth(float deltaM);
        void onAdjustCurve(float delta);
        void onToggleDistortion();
        void onCycleSharpness();
        void onToggleLocalSr();
        void onCycleUpscaleMode();
        void onCycleSubpixel();
        void onToggleHardwareMipmap();
        void onDepthMode(int mode);
        void onDepthStrength(int delta);
        void onDepthPosition(int delta);
        void onDepthForeground(int delta);
        void onDepthToggleFlatEdges();
        void onDepthToggleSteadyEdges();
        void onDepthCycleInterp();
        void onDepthToggleFillMode();
        void onCycleColorPreset();
        void onAdjustColorExposure(float delta);
        void onAdjustColorContrast(float delta);
        void onAdjustColorSaturation(float delta);
        void onAdjustColorGamma(float delta);
        void onResetColorGrade();
        void onCycleVideoFi();
        void onCycleStereoViewEye();
        void onAdjustStereoOffsetX(float delta);
        void onAdjustStereoOffsetY(float delta);
        void onAdjustSphereZoom(float delta);
        void onToggleVideoFlipH();
        void onToggleVideoFlipV();
        void onCycleVideoRotate();
        void onResetStereoViewing();
        void onAdjustSubtitlePopOut(float delta);
        void onCycleSubtitleEyeMode();
        void onToggleEditLock();
        void onCycleCinemaVolumeGain();
        void onToggleCinemaVoiceBoost();
        void onResetDefaults();
        void onTogglePerfMonitor();
        void onToggleDebugLogging();
        void onMarkDebugAnomaly();
        void onExportDebugSnapshot();
    }

    public static final class HudStatus {
        PhoneProjectionSession.State phoneState = PhoneProjectionSession.State.IDLE;
        boolean phoneCapturing() { return phoneState != PhoneProjectionSession.State.IDLE; }
        public boolean phonePortrait;
        public int phoneStereoMode = VrEngineNative.STEREO_2D;
        public boolean phoneSwapEyes = false;
        public boolean phoneCrop169 = true;
        public boolean phoneTheaterMode = false;
        public int envMode = VrHostService.ENV_PROCEDURAL;
        public String envLabel = "默认星空";
        public boolean cinemaWinVisible = false;
        public int cinemaLockMode = VrEngineNative.LOCK_SPACE; // 0=空间悬停, 1=云台柔跟, 2=绝对锁屏0DoF
        public boolean cinemaPlaying;
        public boolean cinemaPaused;
        public boolean cinemaBuffering;
        public String cinemaTitle = "未选择本地视频";
        public int cinemaPosMs = 0;
        public int cinemaDurMs = 0;
        public String cinemaAudioTrack = "默认音轨";
        public boolean cinemaSubEnabled = true;
        public String cinemaSubtitleText = "";
        public String cinemaSubSummary = "无字幕";
        public float cinemaSubScale = 1.0f;
        public int cinemaSubColor = 0xFFF6FAFF;
        public String cinemaSubColorName = "白色";
        public String cinemaSubBgAlphaName = "标准 72%";
        public String cinemaSubBilingualName = "双语全部";
        public int cinemaSubDelayMs = 0;
        public int cinemaSubOffsetY = 0;
        public float cinemaSpeed = 1.0f;
        public String cinemaEqName = "标准";
        public String cinemaLoopLabel = "顺序连播";
        public String cinemaSleepLabel = "关闭";
        public String cinemaAspectLabel = "自适应";
        public String cinemaAudioOutputLabel = "眼镜";
        public boolean cinemaAudioToTablet = false;
        public String cinemaTrim = "关", phoneTrim = "关";
        public String cinemaBackendLabel = "libmpv";
        public int volumePct = 50;
        public int stereoMode = VrEngineNative.STEREO_2D;
        public boolean swapEyes;
        public boolean cinemaDim;
        public boolean hz90 = true;
        public float ipdMm = HomePrefs.DEF_IPD_MM;
        public float screenDist = 2.4f;
        public float screenWidth = 2.4f;
        public float screenCurve = HomePrefs.DEF_SCREEN_ARC;
        public float frameWidth;
        public int depthMode, depthStrength, depthPosition, depthForeground;
        public boolean depthFlatEdges = true, depthSteadyEdges = true;
        public int depthInterpMode = VrEngineNative.DEPTH_INTERP_BLEND;
        public int depthFillMode = VrEngineNative.DEPTH_FILL_STRETCH;
        public int videoFi;
        public String videoSummary = "";
        public String depthSummary = "已关闭";
        public int colorPreset = VrEngineNative.COLOR_ORIGINAL;
        public float colorExposure = 0f, colorContrast = 1f, colorSaturation = 1f, colorGamma = 1f, colorTemp = 6500f;
        public int stereoViewEye = VrEngineNative.VIEW_EYE_BOTH;
        public float stereoOffsetX = 0f, stereoOffsetY = 0f, sphereZoom = 1f;
        public boolean videoFlipH = false, videoFlipV = false;
        public int videoRotateQ = 0;
        public float subtitlePopOut = 30f;
        public int subtitleEyeMode = VrEngineNative.VIEW_EYE_BOTH;
        public float screenCornerRad = 0.022f;
        public float cinemaDimLevel = 1.0f, envYawDeg = 0f;
        public boolean editLocked = false;
        public float cinemaVolumeGain = 1.0f;
        public boolean cinemaVoiceBoost = false;
        public boolean localSr;
        public int upscaleMode = VrEngineNative.UPSCALE_FSR1;
        public VrHostService.Subpixel subpixel = VrHostService.Subpixel.OFF;
        public boolean hardwareMipmap = true;
        public float sharpness = HomePrefs.DEF_SHARPNESS;
        public boolean distortion = true;
        public boolean requirePulsar = false;
        public boolean gazeMode = false;
        /** gazeMode AND standalone 3DoF space-hover (auto-off with 6DoF / Gimbal / 0DoF). */
        public boolean gazeActive = false;
        public int handMask = 3;
        public int controlMode = VrEngineNative.CTRL_6DOF_DUAL;
        public boolean cf20Connected = false;
        public int cf20Battery = -1;
        public String cf20Status = "未连接";
        public boolean cf20CalReady = true;
        public boolean screenInteract = false;
        public boolean phoneScreenDim = false;
        public boolean perfMonitorEnabled = false;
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
        final long durationMs;
        final long sizeBytes;
        VideoEntry(Uri u, String n, long dur, long sz) {
            uri = u; name = n; durationMs = dur; sizeBytes = sz;
        }
    }

    private static final class DirNode {
        final String idOrPath;
        final String shareName;
        final String label;
        DirNode(String idOrPath, String shareName, String label) {
            this.idOrPath = idOrPath == null ? "" : idOrPath;
            this.shareName = shareName == null ? "" : shareName;
            this.label = label == null ? "" : label;
        }
    }

    private static final int CINEMA_TAB_PICKER = 0;
    private static final int CINEMA_TAB_PLAYER = 1;
    private static final int CINEMA_TAB_STEREO = 2;

    private static final int SRC_LOCAL   = 0;
    private static final int SRC_HISTORY = 1;
    private static final int SRC_LAN     = 2;
    private static final int SRC_CLOUD   = 3;
    private static final int PICKER_PAGE_SIZE = 6;

    private final Context ctx;
    private final Actions actions;
    public final HudStatus status = new HudStatus();

    private Surface surface;
    private volatile int activeDrawer = DRAWER_NONE;
    private volatile boolean collapsed = false;
    private boolean showCtrlGuide = false;
    private boolean showCinemaSubPanel = false;
    private boolean showPhonePresetPanel = false;
    private boolean showConfigFlipPanel = false;

    // Reorganized Cinema Drawer state (Sub-tabs + In-VR Media Picker)
    private int cinemaSubTab = CINEMA_TAB_PICKER;
    private int pickerSource = SRC_LOCAL;
    private int pickerPage = 0;
    private boolean pickerLoading = false;
    private String pickerError = "";
    private final List<CinemaPlaylistStore.HistoryEntry> historyEntries = new ArrayList<>();
    private final List<LanServerConfig> lanServers = new ArrayList<>();
    private LanServerConfig activeLanServer = null;
    private final List<CloudAccountConfig> cloudAccounts = new ArrayList<>();
    private CloudAccountConfig activeCloudAccount = null;
    private final java.util.Deque<DirNode> remoteStack = new java.util.ArrayDeque<>();
    private final List<LanServerConfig.MediaItem> remoteItems = new ArrayList<>();
    private int remoteLoadSeq = 0;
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
        if (activeDrawer == DRAWER_PHONE && showPhonePresetPanel) {
            showPhonePresetPanel = false;
            dirty = true;
            return;
        }
        if (activeDrawer == DRAWER_CONFIG && showConfigFlipPanel) {
            showConfigFlipPanel = false;
            dirty = true;
            return;
        }
        if (activeDrawer == DRAWER_PULSAR && showCtrlGuide) {
            showCtrlGuide = false;
            dirty = true;
            return;
        }
        if (activeDrawer == DRAWER_CINEMA && showCinemaSubPanel) {
            showCinemaSubPanel = false;
            dirty = true;
            return;
        }
        if (activeDrawer == DRAWER_CINEMA && cinemaSubTab == CINEMA_TAB_PICKER && navigatePickerUp()) {
            return;
        }
        if (activeDrawer != DRAWER_NONE) {
            activeDrawer = DRAWER_NONE;
            showCtrlGuide = false;
            showPhonePresetPanel = false;
            showConfigFlipPanel = false;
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
        boolean hasToast = (toastText != null && !toastText.isEmpty() && System.currentTimeMillis() < toastExpireMs);
        if (collapsed) {
            out4[0] = 0.34f; out4[1] = 0.82f; out4[2] = 0.66f; out4[3] = 1.00f;
        } else if (activeDrawer != DRAWER_NONE || hasToast) {
            out4[0] = 0.0f; out4[1] = 0.0f; out4[2] = 1.0f; out4[3] = 1.0f;
        } else {
            out4[0] = 0.0f; out4[1] = 0.64f; out4[2] = 1.0f; out4[3] = 1.0f;
        }
    }

    public void refreshLocalVideosAsync() {
        new Thread(() -> {
            List<VideoEntry> found = new ArrayList<>();
            try {
                String[] proj = {
                    MediaStore.Video.Media._ID,
                    MediaStore.Video.Media.DISPLAY_NAME,
                    MediaStore.Video.Media.DURATION,
                    MediaStore.Video.Media.SIZE
                };
                try (Cursor c = ctx.getContentResolver().query(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI, proj, null, null,
                        MediaStore.Video.Media.DATE_MODIFIED + " DESC")) {
                    if (c != null) {
                        while (c.moveToNext() && found.size() < 200) {
                            long id = c.getLong(0);
                            String name = c.getString(1);
                            long dur = c.getLong(2);
                            long sz = c.getLong(3);
                            Uri uri = Uri.withAppendedPath(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, String.valueOf(id));
                            found.add(new VideoEntry(uri, name != null ? name : ("视频 #" + id), dur, sz));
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

    private void refreshPickerSources() {
        refreshLocalVideosAsync();
        historyEntries.clear();
        historyEntries.addAll(CinemaPlaylistStore.loadHistory(ctx));
        lanServers.clear();
        lanServers.addAll(LanServerConfig.Store.loadServers(ctx));
        cloudAccounts.clear();
        cloudAccounts.addAll(CloudAccountConfig.loadAll(ctx));
        dirty = true;
    }

    private boolean isInsideRemoteDir() {
        return (pickerSource == SRC_LAN && activeLanServer != null)
            || (pickerSource == SRC_CLOUD && activeCloudAccount != null);
    }

    private boolean navigatePickerUp() {
        if (!isInsideRemoteDir()) return false;
        if (remoteStack.size() > 1) {
            remoteStack.pop();
            pickerPage = 0;
            loadCurrentRemoteFolderAsync();
        } else {
            activeLanServer = null;
            activeCloudAccount = null;
            remoteStack.clear();
            remoteItems.clear();
            pickerError = "";
            pickerLoading = false;
            pickerPage = 0;
            dirty = true;
        }
        return true;
    }

    private void enterLanServer(LanServerConfig srv) {
        activeLanServer = srv;
        activeCloudAccount = null;
        remoteStack.clear();
        String rootShare = srv.shareOrPath != null ? srv.shareOrPath : "";
        String rootPath = LanServerConfig.PROTO_DLNA.equals(srv.protocol) ? "0" : "";
        remoteStack.push(new DirNode(rootPath, rootShare, srv.displayTitle()));
        pickerPage = 0;
        loadCurrentRemoteFolderAsync();
    }

    private void enterCloudAccount(CloudAccountConfig acc) {
        activeCloudAccount = acc;
        activeLanServer = null;
        remoteStack.clear();
        remoteStack.push(new DirNode(acc.defaultRootId(), "", acc.displayName));
        pickerPage = 0;
        loadCurrentRemoteFolderAsync();
    }

    private void loadCurrentRemoteFolderAsync() {
        final int seq = ++remoteLoadSeq;
        final LanServerConfig srv = activeLanServer;
        final CloudAccountConfig acc = activeCloudAccount;
        final DirNode cur = remoteStack.peek();
        if (cur == null || (srv == null && acc == null)) return;
        pickerLoading = true;
        pickerError = "";
        remoteItems.clear();
        dirty = true;
        Thread t = new Thread(() -> {
            try {
                List<LanServerConfig.MediaItem> items;
                if (srv != null) {
                    items = LanMediaHub.list(srv, cur.shareName, cur.idOrPath);
                } else {
                    GuangyaSession.bind(ctx, acc);
                    items = CloudDriveClient.listDirectory(acc, cur.idOrPath);
                    if (!CloudAccountConfig.PROVIDER_GUANGYA.equals(acc.provider)) CloudAccountConfig.upsert(ctx, acc);
                }
                synchronized (VrHudOverlay.this) {
                    if (seq != remoteLoadSeq) return;
                    remoteItems.clear();
                    if (items != null) remoteItems.addAll(items);
                    pickerLoading = false;
                    pickerError = "";
                    pickerPage = 0;
                    dirty = true;
                }
            } catch (Throwable e) {
                synchronized (VrHudOverlay.this) {
                    if (seq != remoteLoadSeq) return;
                    remoteItems.clear();
                    pickerLoading = false;
                    pickerError = e.getMessage() != null ? e.getMessage() : "读取目录失败";
                    dirty = true;
                }
            }
        }, "HudRemoteList");
        t.setDaemon(true);
        t.start();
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
        if (!collapsed && activeDrawer == DRAWER_CINEMA && !showCinemaSubPanel && cinemaSubTab == CINEMA_TAB_PLAYER
                && status.cinemaDurMs > 0 && cinemaSeekRect.contains(px, py)) {
            float frac = Math.max(0f, Math.min(1f, (px - cinemaSeekRect.left) / cinemaSeekRect.width()));
            actions.onCinemaSeekFraction(frac);
            dirty = true;
            return true;
        }
        for (ButtonItem b : buttons) {
            if (b.rect.contains(px, py)) {
                if (DebugLogger.isEnabled()) DebugLogger.logf("CLICK", "HUD_SELECT id=%s monoNs=%d", b.id, System.nanoTime());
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
        showCinemaSubPanel = false;
        showPhonePresetPanel = false;
        showConfigFlipPanel = false;
        if (activeDrawer == DRAWER_CINEMA) {
            cinemaSubTab = status.cinemaWinVisible ? CINEMA_TAB_PLAYER : CINEMA_TAB_PICKER;
            refreshPickerSources();
        }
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
        String phoneSub = status.phoneCapturing() && status.phoneState != PhoneProjectionSession.State.READY
            ? status.phoneState.label : (psm != VrEngineNative.STEREO_2D)
            ? ("3D · " + STEREO_NAMES[psm])
            : (status.phoneTheaterMode
                ? "投屏巨幕"
                : (status.phoneCapturing() ? (status.phonePortrait ? "竖屏投屏" : "横屏投屏") : "未投屏"));
        String cinemaStereo = STEREO_NAMES[Math.max(0, Math.min(STEREO_NAMES.length - 1, status.stereoMode))];
        String cinemaSub = status.cinemaBuffering
            ? ("缓冲中 · " + cinemaStereo)
            : (status.cinemaPlaying
                ? ("播放中 · " + cinemaStereo)
                : (status.cinemaPaused ? ("已暂停 · " + cinemaStereo) : cinemaStereo));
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
        int sharpPctDock = Math.round(status.sharpness * 100f);
        String qualitySub = VrEngineNative.upscaleShortName(status.upscaleMode)
            + (sharpPctDock > 0 ? (" · " + sharpPctDock + "%") : "");
        String[][] dockSpec = {
            {"dock_phone",   "投屏",     phoneSub},
            {"dock_cinema",  "影院",     cinemaSub},
            {"dock_pulsar",  "操控模式", ctrlSub},
            {"dock_depth",   "2D 转 3D", status.depthMode == VrHostService.DEPTH_OFF ? "关闭"
                : (status.depthMode == VrHostService.DEPTH_CPU ? "CPU" : "GPU") + " · " + status.depthStrength + "%"},
            {"dock_quality", "画质",     qualitySub},
            {"dock_cfg",     "设置",     (status.hz90 ? "90Hz" : "70Hz") + " · " + String.format(Locale.ROOT, "%.0fmm", status.ipdMm)},
            {"dock_hide",    "▼ 收起",   "记住当前页"}
        };
        int[] drawerMap = {DRAWER_PHONE, DRAWER_CINEMA, DRAWER_PULSAR, DRAWER_DEPTH, DRAWER_QUALITY, DRAWER_CONFIG, -1};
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
        boolean sphere = HomePrefs.panoramic(status.cinemaWinVisible ? status.stereoMode : status.phoneStereoMode);
        if (activeDrawer == DRAWER_PHONE) {
            int activePreset = VrHostService.matchScreenPreset(status.screenWidth, status.screenDist,
                status.frameWidth, status.screenCurve);
            VrHostService.ScreenPreset[] presets = VrHostService.SCREEN_PRESETS;
            if (sphere) showPhonePresetPanel = false;
            if (showPhonePresetPanel) {
                buttons.add(new ButtonItem("ph_pre_back", "⬅ 返回投屏", null,
                    new RectF(W - 96f - 176f, 92f, W - 96f, 146f), false, true, () -> {
                        showPhonePresetPanel = false;
                        dirty = true;
                    }));
                int half = (presets.length + 1) / 2;
                for (int row = 0; row < 2; row++) {
                    int s = row * half;
                    int e = Math.min(presets.length, s + half);
                    if (s >= e) break;
                    int cnt = e - s;
                    String[][] items = new String[cnt][];
                    boolean[] act = new boolean[cnt];
                    Runnable[] clks = new Runnable[cnt];
                    for (int j = 0; j < cnt; j++) {
                        final int idx = s + j;
                        VrHostService.ScreenPreset p = presets[idx];
                        items[j] = new String[]{"ph_pre_" + idx, p.name, p.dimensions() + " · " + p.desc};
                        act[j] = (idx == activePreset);
                        clks[j] = () -> {
                            actions.onApplyScreenPreset(idx);
                            showPhonePresetPanel = false;
                            dirty = true;
                        };
                    }
                    addRowButtons(row == 0 ? 186 : 334, 126, items, act, clks);
                }
            } else {
                int lm = Math.max(0, Math.min(2, status.cinemaLockMode));
                // Row 1: 投屏、投屏巨幕（弹出预设）、暗场、手机省电
                boolean backToCast = status.phoneState == PhoneProjectionSession.State.HIDDEN;
                String capTitle = backToCast ? "切回投屏" : (status.phoneCapturing() ? "停止投屏" : "开启投屏");
                String capSub = backToCast ? null : "自适应横竖屏";
                Runnable capAct = backToCast ? actions::onTogglePhoneScreen : actions::onTogglePhoneCapture;
                String presetSub = activePreset >= 0
                    ? (presets[activePreset].name + " · " + presets[activePreset].dimensions())
                    : String.format(Locale.ROOT, "宽 %.1fm · 距 %.1fm", status.screenWidth, status.screenDist);
                addRowButtons(168, 92, new String[][]{
                    {"ph_cap", capTitle, capSub},
                    {"ph_theater", sphere ? "全景缩放" : "投屏巨幕",
                        sphere ? String.format(Locale.ROOT, "%.0f%%", status.sphereZoom * 100f) : presetSub},
                    {"ph_c_dim", "暗场", status.cinemaDim ? "开" : "关"},
                    {"ph_dim", "手机省电", status.phoneScreenDim ? "开" : "关"}
                }, new boolean[]{
                    status.phoneCapturing(), !sphere && activePreset >= 3, status.cinemaDim, status.phoneScreenDim
                }, new Runnable[]{
                    capAct,
                    sphere ? this::cycleSphereZoom : () -> { showPhonePresetPanel = true; dirty = true; },
                    actions::onToggleCinemaDim,
                    actions::onTogglePhoneScreenDim
                });
                // Row 2 & Row 3: 投影与 3D 排列（方案 B：3D 时左右眼/16:9对位追加在第 3 排）
                addStereoRows(true, 268);
                // Row 4: 去黑边、稳定、视角居中、手机桌面、返回
                addRowButtons(406, 86, new String[][]{
                    {"ph_trim", "去黑边", status.phoneTrim},
                    {"ph_lock", "稳定", LOCK_NAMES[lm]},
                    {"ph_center", "◎ 视角居中", "重置正前方"},
                    {"ph_home", "⌂ 手机桌面", "返回平板主屏"},
                    {"ph_back", "◀ 返回", "系统 Back"}
                }, new boolean[]{!"关".equals(status.phoneTrim), lm != VrEngineNative.LOCK_SPACE, false, false, false}, new Runnable[]{
                    actions::onPhoneTrim,
                    actions::onCycleCinemaLockMode,
                    actions::onRecenter,
                    actions::onPhoneHome,
                    actions::onPhoneBack
                });
            }
        } else if (activeDrawer == DRAWER_CINEMA) {
            buildCinemaDrawerLayout();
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
                boolean controller = cm == VrEngineNative.CTRL_6DOF_DUAL;
                boolean chooseHands = controller || cm == VrEngineNative.CTRL_GESTURE;
                addRowButtons(198, chooseHands ? 86 : 102, new String[][]{
                    {"cm_gaze", "注视操作", "无外设 · 盯1秒点击"},
                    {"cm_cf20", "CF20 遥控器", cf20Sub},
                    {"cm_gest", "手势操作", gestSub},
                    {"cm_6dof", "6DoF 手柄", status.pulsarHead6Dof ? ("PULSAR " + status.pulsarHz + "Hz") : "需 PULSAR 套件"}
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

                if (chooseHands) {
                    String name = controller ? "手柄" : "手";
                    addRowButtons(300, 86, new String[][]{
                        {"hands_l", "左" + name, "仅左侧操作"},
                        {"hands_r", "右" + name, "仅右侧操作"},
                        {"hands_both", "双" + name, "两侧均可操作"}
                    }, new boolean[]{status.handMask == 1, status.handMask == 2, status.handMask == 3},
                    new Runnable[]{() -> actions.onSetHands(1), () -> actions.onSetHands(2), () -> actions.onSetHands(3)});
                }
                if (cm == VrEngineNative.CTRL_GAZE) {
                    addRowButtons(328, 102, new String[][]{
                        {"gaze_rec", "◎ 头部视角居中", "重置正前方视野"},
                        {"gaze_int", "画面可点", status.screenInteract ? "自动隐" : "仅菜单"},
                        {"gaze_lock", "稳定", LOCK_NAMES[lm]},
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
                        {"cf20_lock", "稳定", LOCK_NAMES[lm]},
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
                    addRowButtons(402, 86, new String[][]{
                        {"gest_launch", "打开 PULSAR", gLaunchSub},
                        {"gest_rec", "◎ 头部视角居中", "普通屏幕对准当前视线"},
                        {"gest_lock", "稳定", LOCK_NAMES[lm]},
                        {"ctrl_guide", "📖 操作说明", "中指点击 · 食指返回或回正"}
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
                    addRowButtons(402, 86, new String[][]{
                        {"pl_launch", "打开 PULSAR", plSub},
                        {"pl_req", "追踪模式", status.requirePulsar ? "仅 PULSAR" : "自动兜底 3DoF"},
                        {"pl_rec", "◎ 头部视角居中", "普通屏幕对准当前视线"},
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
            addRowButtons(174, 92, new String[][]{
                {"depth_off", "关闭", "原始 2D 画面"},
                {"depth_cpu", "CPU 估深", "处理器推理"},
                {"depth_gpu", "GPU 估深", "OpenCL 加速"},
                {"depth_fill", "补洞", VrEngineNative.depthFillLabel(status.depthFillMode)},
                {"depth_interp", "深度插值", VrEngineNative.depthInterpLabel(status.depthInterpMode)}
            }, new boolean[]{
                mode == VrHostService.DEPTH_OFF,
                mode == VrHostService.DEPTH_CPU,
                mode == VrHostService.DEPTH_GPU,
                status.depthFillMode == VrEngineNative.DEPTH_FILL_LAYERED,
                status.depthInterpMode != VrEngineNative.DEPTH_INTERP_OFF
            }, new Runnable[]{
                () -> actions.onDepthMode(VrHostService.DEPTH_OFF),
                () -> actions.onDepthMode(VrHostService.DEPTH_CPU),
                () -> actions.onDepthMode(VrHostService.DEPTH_GPU),
                actions::onDepthToggleFillMode,
                actions::onDepthCycleInterp
            });
            String strength = "当前 " + status.depthStrength + "%";
            String position = (status.depthPosition > 0 ? "+" : "") + status.depthPosition;
            addRowButtons(282, 92, new String[][]{
                {"depth_less", "3D 强度 −", strength},
                {"depth_more", "3D 强度 +", strength},
                {"depth_back", "出屏感 −", "推入幕内 · 当前 " + position},
                {"depth_front", "出屏感 +", "突出幕外 · 当前 " + position}
            }, new boolean[]{false, false, false, false}, new Runnable[]{
                () -> actions.onDepthStrength(-10),
                () -> actions.onDepthStrength(10),
                () -> actions.onDepthPosition(-10),
                () -> actions.onDepthPosition(10)
            });
            boolean stretch = status.depthFillMode == VrEngineNative.DEPTH_FILL_STRETCH;
            String fgStr = (status.depthForeground > 0 ? "+" : "") + status.depthForeground;
            addRowButtons(390, 92, new String[][]{
                {"depth_fg_m", "主体立体 −", "偏重远景 · 当前 " + fgStr},
                {"depth_fg_p", "主体立体 +", "人物更突出 · 当前 " + fgStr},
                {"depth_flat", "边缘平整", status.depthFlatEdges ? "开" : "关"},
                {"depth_steady", "边缘贴合", !stretch ? "仅限边缘拉伸" : (status.depthSteadyEdges ? "开" : "关")}
            }, new boolean[]{false, false, status.depthFlatEdges, stretch && status.depthSteadyEdges}, new Runnable[]{
                () -> actions.onDepthForeground(-15),
                () -> actions.onDepthForeground(15),
                actions::onDepthToggleFlatEdges,
                actions::onDepthToggleSteadyEdges
            });
        } else if (activeDrawer == DRAWER_QUALITY) {
            int sharpPercent = Math.round(status.sharpness * 100f);
            String sharpSub = sharpPercent == 0 ? "关闭" : sharpPercent == 35 ? "柔和 35%"
                : sharpPercent == 65 ? "标准 65%" : sharpPercent == 100 ? "锐利 100%" : sharpPercent + "%";
            addRowButtons(174, 92, new String[][]{
                {"q_upscale", "超分引擎", VrEngineNative.upscaleShortName(status.upscaleMode)},
                {"q_sharp", "画面锐度", sharpSub},
                {"q_mip", "抗闪烁 Mipmap", status.hardwareMipmap ? "开" : "关"},
                {"q_subpixel", "静态子像素", status.subpixel.label},
                {"q_fi", "视频补帧", VrHostService.FI[status.videoFi]}
            }, new boolean[]{
                status.upscaleMode != VrEngineNative.UPSCALE_OFF,
                sharpPercent > 0,
                status.hardwareMipmap,
                status.subpixel != VrHostService.Subpixel.OFF,
                status.videoFi != 0
            }, new Runnable[]{
                actions::onCycleUpscaleMode,
                actions::onCycleSharpness,
                actions::onToggleHardwareMipmap,
                actions::onCycleSubpixel,
                actions::onCycleVideoFi
            });
            String expStr = String.format(Locale.ROOT, "%+.2f EV", status.colorExposure);
            String conStr = String.format(Locale.ROOT, "%.0f%%", status.colorContrast * 100f);
            addRowButtons(282, 92, new String[][]{
                {"col_preset", "色彩", VrEngineNative.colorPresetLabel(status.colorPreset)},
                {"col_exp_m", "曝光 −", expStr},
                {"col_exp_p", "曝光 +", "亮度微调"},
                {"col_con_m", "对比度 −", conStr},
                {"col_con_p", "对比度 +", "50~150%"}
            }, new boolean[]{status.colorPreset != VrEngineNative.COLOR_ORIGINAL, false, false, false, false}, new Runnable[]{
                actions::onCycleColorPreset,
                () -> actions.onAdjustColorExposure(-0.15f),
                () -> actions.onAdjustColorExposure(0.15f),
                () -> actions.onAdjustColorContrast(-0.08f),
                () -> actions.onAdjustColorContrast(0.08f)
            });
            String satStr = String.format(Locale.ROOT, "%.0f%%", status.colorSaturation * 100f);
            String gamStr = String.format(Locale.ROOT, "提亮 %.2f", 1.0f / Math.max(0.5f, status.colorGamma));
            addRowButtons(390, 92, new String[][]{
                {"col_sat_m", "饱和度 −", satStr},
                {"col_sat_p", "饱和度 +", "0~200%"},
                {"col_gam_m", "暗部压深", gamStr},
                {"col_gam_p", "暗部提亮", "伽马曲线"},
                {"col_reset", "↺ 重置调色", "恢复原色"}
            }, new boolean[]{false, false, false, false, false}, new Runnable[]{
                () -> actions.onAdjustColorSaturation(-0.10f),
                () -> actions.onAdjustColorSaturation(0.10f),
                () -> actions.onAdjustColorGamma(0.08f),
                () -> actions.onAdjustColorGamma(-0.08f),
                actions::onResetColorGrade
            });
        } else if (activeDrawer == DRAWER_CONFIG) {
            if (showConfigFlipPanel) {
                buttons.add(new ButtonItem("cfg_flip_back", "⬅ 返回设置", null,
                    new RectF(W - 96f - 176f, 92f, W - 96f, 146f), false, true, () -> {
                        showConfigFlipPanel = false;
                        dirty = true;
                    }));
                addRowButtons(262, 130, new String[][]{
                    {"col_fliph", "水平翻转", status.videoFlipH ? "开" : "关"},
                    {"col_flipv", "垂直翻转", status.videoFlipV ? "开" : "关"},
                    {"col_rot", "画面旋转", (status.videoRotateQ * 90) + "°"}
                }, new boolean[]{status.videoFlipH, status.videoFlipV, status.videoRotateQ != 0}, new Runnable[]{
                    actions::onToggleVideoFlipH,
                    actions::onToggleVideoFlipV,
                    actions::onCycleVideoRotate
                });
            } else {
                if (sphere) {
                    addRowButtons(166, 74, new String[][]{
                        {"cfg_zoom", "全景缩放", String.format(Locale.ROOT, "%.0f%%", status.sphereZoom * 100f)}
                    }, null, new Runnable[]{this::cycleSphereZoom});
                } else {
                    int activePreset = VrHostService.matchScreenPreset(status.screenWidth, status.screenDist,
                        status.frameWidth, status.screenCurve);
                    VrHostService.ScreenPreset[] presets = VrHostService.SCREEN_PRESETS;
                    String[][] presetItems = new String[presets.length][];
                    boolean[] presetActive = new boolean[presets.length];
                    Runnable[] presetClicks = new Runnable[presets.length];
                    for (int i = 0; i < presets.length; i++) {
                        final int idx = i;
                        VrHostService.ScreenPreset p = presets[i];
                        presetItems[i] = new String[]{
                            "cfg_pre_" + i,
                            p.name,
                            p.dimensions()
                        };
                        presetActive[i] = (i == activePreset);
                        presetClicks[i] = () -> actions.onApplyScreenPreset(idx);
                    }
                    addRowButtons(166, 74, presetItems, presetActive, presetClicks);
                }
                addRowButtons(250, 74, new String[][]{
                    {"cfg_90", "90Hz 高刷", "CV10 PC 模式"},
                    {"cfg_70", "70Hz 标准", "兼容模式"},
                    {"cfg_ipd_m", "瞳距 IPD -", String.format(Locale.ROOT, "%.1f mm", status.ipdMm)},
                    {"cfg_ipd_p", "瞳距 IPD +", "55~80 mm"},
                    {"cfg_dist", "畸变校正", status.distortion ? "开" : "关"}
                }, new boolean[]{status.hz90, !status.hz90, false, false, status.distortion},
                new Runnable[]{
                    () -> actions.onSetRefreshMode(true),
                    () -> actions.onSetRefreshMode(false),
                    () -> actions.onAdjustIpd(-1.0f),
                    () -> actions.onAdjustIpd(1.0f),
                    actions::onToggleDistortion
                });
                if (!sphere) addRowButtons(334, 74, new String[][]{
                    {"cfg_dm", "屏幕拉近", String.format(Locale.ROOT, "%.1f m", status.screenDist)},
                    {"cfg_dp", "屏幕推远", "1.2~" + VrHostService.MAX_SCREEN_DISTANCE + " m"},
                    {"cfg_wm", "屏幕缩小", String.format(Locale.ROOT, "宽 %.1f m", status.screenWidth)},
                    {"cfg_wp", "屏幕放大", "1.2~" + VrHostService.MAX_SCREEN_WIDTH + " m"},
                    {"cfg_cv", "曲面", String.format(Locale.ROOT, "%.0f°", status.screenCurve)},
                    {"cfg_lock", status.editLocked ? "🔒 锁定屏幕" : "🔓 锁定屏幕", status.editLocked ? "已锁定" : "未锁定"}
                }, new boolean[]{false, false, false, false, false, status.editLocked},
                new Runnable[]{
                    () -> actions.onAdjustDist(-0.4f),
                    () -> actions.onAdjustDist(0.4f),
                    () -> actions.onAdjustWidth(-0.4f),
                    () -> actions.onAdjustWidth(0.4f),
                    () -> actions.onAdjustCurve(30f),
                    actions::onToggleEditLock
                });
                boolean flipActive = status.videoFlipH || status.videoFlipV || status.videoRotateQ != 0;
                String flipSub = !flipActive ? "正常"
                    : ((status.videoFlipH ? "水平 " : "")
                        + (status.videoFlipV ? "垂直 " : "")
                        + (status.videoRotateQ != 0 ? (status.videoRotateQ * 90) + "°" : "")).trim();
                addRowButtons(418, 74, new String[][]{
                    {"cfg_flip", "翻转", flipSub},
                    {"cfg_perf", "📊 性能监控", status.perfMonitorEnabled ? "开" : "关"},
                    {"cfg_reset", "↺ 恢复默认", "双击确认"},
                    {"dbg_toggle", "调试日志", status.debugLogging ? "开" : "关"},
                    {"dbg_snap", "📋 导出诊断快照", "含 USB/显示/logcat"}
                }, new boolean[]{flipActive, status.perfMonitorEnabled, false, status.debugLogging, false},
                new Runnable[]{
                    () -> { showConfigFlipPanel = true; dirty = true; },
                    actions::onTogglePerfMonitor,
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
                    actions::onExportDebugSnapshot
                });
            }
        }
        syncButtonRectsToNative();
    }

    private void buildCinemaDrawerLayout() {
        if (showCinemaSubPanel) {
            // Top-right Return button to go back to Cinema Player controls
            buttons.add(new ButtonItem("csub_back", "⬅ 返回播控", null,
                new RectF(W - 96f - 176f, 92f, W - 96f, 146f), false, true, () -> {
                    showCinemaSubPanel = false;
                    dirty = true;
                }));

            // Row 1: Subtitle Toggle, Online Search/Cycle, Embedded Track, Bilingual Filter, Color
            addRowButtons(166, 74, new String[][]{
                {"csub_on", "字幕", status.cinemaSubEnabled ? "开" : "关"},
                {"csub_online", "🌐 搜/切在线字幕", "联网匹配与切换"},
                {"csub_embed", "🎞 切内封轨", "MKV/MP4 内封字幕"},
                {"csub_bi", "双语筛选", status.cinemaSubBilingualName},
                {"csub_col", "字幕颜色", status.cinemaSubColorName}
            }, new boolean[]{status.cinemaSubEnabled, false, false, !"双语全部".equals(status.cinemaSubBilingualName), false},
            new Runnable[]{
                actions::onCinemaToggleSubtitles,
                actions::onCinemaCycleOnlineSubtitle,
                actions::onCinemaCycleEmbeddedSubtitle,
                actions::onCinemaCycleSubtitleBilingual,
                actions::onCinemaCycleSubtitleColor
            });

            // Row 2: Size, Background Opacity, Vertical Position Up/Down/Reset
            String scaleStr = String.format(Locale.ROOT, "%.0f%%", status.cinemaSubScale * 100f);
            String offStr = String.format(Locale.ROOT, "%+dpx", status.cinemaSubOffsetY);
            addRowButtons(250, 74, new String[][]{
                {"csub_sz", "字号", scaleStr},
                {"csub_bg", "背景透明", status.cinemaSubBgAlphaName},
                {"csub_up", "⬆ 上移字幕", "靠近画面"},
                {"csub_dn", "⬇ 下移字幕", "下移 " + offStr},
                {"csub_pos0", "↕ 位置归零", "重置高度"}
            }, new boolean[]{Math.abs(status.cinemaSubScale - 1.0f) > 0.05f, false, false, false, status.cinemaSubOffsetY != 0},
            new Runnable[]{
                actions::onCinemaCycleSubtitleScale,
                actions::onCinemaCycleSubtitleBgAlpha,
                () -> actions.onCinemaAdjustSubtitleOffsetY(-20),
                () -> actions.onCinemaAdjustSubtitleOffsetY(20),
                actions::onCinemaResetSubtitleOffsetY
            });

            // Row 3: 3D Subtitle Depth Pop-Out & Eye Mode
            String popStr = String.format(Locale.ROOT, "当前 %.0f%%", status.subtitlePopOut);
            addRowButtons(334, 74, new String[][]{
                {"csub_pop_m", "3D出屏 −10%", popStr},
                {"csub_pop_p", "3D出屏 +10%", "0~60% 防前景打架"},
                {"csub_eye", "字幕眼别", VrEngineNative.viewEyeLabel(status.subtitleEyeMode)},
                {"csub_dm100", "延时 -0.1s", "提前 0.1 秒"},
                {"csub_dp100", "延时 +0.1s", "延后 0.1 秒"}
            }, new boolean[]{false, false, status.subtitleEyeMode != VrEngineNative.VIEW_EYE_BOTH, false, false},
            new Runnable[]{
                () -> actions.onAdjustSubtitlePopOut(-10f),
                () -> actions.onAdjustSubtitlePopOut(10f),
                actions::onCycleSubtitleEyeMode,
                () -> actions.onCinemaAdjustSubtitleDelay(-100),
                () -> actions.onCinemaAdjustSubtitleDelay(100)
            });

            // Row 4: Subtitle Time Delay Large Steps & Reset
            String delayStr = (status.cinemaSubDelayMs > 0 ? "+" : "") + status.cinemaSubDelayMs + "ms";
            addRowButtons(418, 74, new String[][]{
                {"csub_dm1000", "延时 -1.0s", "字幕提前 1 秒"},
                {"csub_d0", "⏱ 延时归零", "当前 " + delayStr},
                {"csub_dp1000", "延时 +1.0s", "字幕延后 1 秒"}
            }, new boolean[]{false, status.cinemaSubDelayMs != 0, false},
            new Runnable[]{
                () -> actions.onCinemaAdjustSubtitleDelay(-1000),
                actions::onCinemaResetSubtitleDelay,
                () -> actions.onCinemaAdjustSubtitleDelay(1000)
            });
            return;
        }

        // Top-right Sub-Tab Switcher (3 spacious pill tabs right in the Cinema header: y = 92..146)
        float tabW = 148f, tabGap = 12f, tabY1 = 92f, tabY2 = 146f;
        float tabX0 = W - 96f - (tabW * 3 + tabGap * 2);
        String[] tabIds = {"ctab_pick", "ctab_play", "ctab_3d"};
        String[] tabLabels = {"📂 选片", "🎬 播控", "🥽 3D格式"};
        for (int i = 0; i < 3; i++) {
            final int tabIdx = i;
            float x = tabX0 + i * (tabW + tabGap);
            buttons.add(new ButtonItem(tabIds[i], tabLabels[i], null,
                new RectF(x, tabY1, x + tabW, tabY2), cinemaSubTab == i, cinemaSubTab == i,
                () -> {
                    cinemaSubTab = tabIdx;
                    showCinemaSubPanel = false;
                    if (tabIdx == CINEMA_TAB_PICKER) refreshPickerSources();
                    dirty = true;
                }));
        }

        if (cinemaSubTab == CINEMA_TAB_PICKER) {
            buildCinemaPickerLayout();
        } else if (cinemaSubTab == CINEMA_TAB_STEREO) {
            addStereoRows(false, 166);
            String oxStr = String.format(Locale.ROOT, "水平 %+.1f%%", status.stereoOffsetX * 100f);
            String oyStr = String.format(Locale.ROOT, "垂直 %+.2f%%", status.stereoOffsetY * 100f);
            addRowButtons(306, 86, new String[][]{
                {"cin_swap", "左右眼", status.swapEyes ? "互换" : "正常"},
                {"cin_eye", "视角", VrEngineNative.viewEyeLabel(status.stereoViewEye)},
                {"cin_ox_m", "水平对齐 −", oxStr},
                {"cin_ox_p", "水平对齐 +", "±10% 舒适合像"},
                {"cin_oy_m", "垂直对齐 −", oyStr},
                {"cin_oy_p", "垂直对齐 +", "±5% 去高低差"}
            }, new boolean[]{status.swapEyes, status.stereoViewEye != VrEngineNative.VIEW_EYE_BOTH,
                false, false, false, false},
            new Runnable[]{
                actions::onToggleSwapEyes,
                actions::onCycleStereoViewEye,
                () -> actions.onAdjustStereoOffsetX(-0.005f),
                () -> actions.onAdjustStereoOffsetX(0.005f),
                () -> actions.onAdjustStereoOffsetY(-0.0025f),
                () -> actions.onAdjustStereoOffsetY(0.0025f)
            });
            String zoomStr = String.format(Locale.ROOT, "%.0f%%", status.sphereZoom * 100f);
            addRowButtons(404, 86, new String[][]{
                {"cin_aspect", "比例", status.cinemaAspectLabel},
                {"cin_crop", "去黑边", status.cinemaTrim},
                {"cin_fliph", "水平翻转", status.videoFlipH ? "开" : "关"},
                {"cin_rot", "旋转", (status.videoRotateQ * 90) + "°"},
                {"cin_zm_p", "全景缩放", zoomStr},
                {"cin_align_rst", "↺ 重置对齐", "回中 & 归零"}
            }, new boolean[]{!"自适应".equals(status.cinemaAspectLabel), !"关".equals(status.cinemaTrim),
                status.videoFlipH, status.videoRotateQ != 0, Math.abs(status.sphereZoom - 1.0f) > 0.02f, false},
            new Runnable[]{
                actions::onCinemaCycleAspect,
                actions::onCinemaToggleCrop,
                actions::onToggleVideoFlipH,
                actions::onCycleVideoRotate,
                this::cycleSphereZoom,
                actions::onResetStereoViewing
            });
        } else {
            // CINEMA_TAB_PLAYER: Clean 5-button rows (large hit targets, zero clutter!)
            String spdStr = String.format(Locale.ROOT, "%.2fx", status.cinemaSpeed).replace(".00x", "x").replace("0x", "x");
            addRowButtons(212, 82, new String[][]{
                {"cin_prev", "⏮ 上一集", "播放队列"},
                {"cin_rw", "⏪ -15秒", "快退"},
                {"cin_pp", status.cinemaPlaying ? "⏸ 暂停" : "▶ 播放", status.cinemaPlaying ? "正在播放" : "点击继续"},
                {"cin_ff", "⏩ +15秒", "快进"},
                {"cin_next", "⏭ 下一集", "播放队列"}
            }, new boolean[]{false, false, status.cinemaPlaying, false, false},
            new Runnable[]{
                actions::onCinemaPrev,
                () -> actions.onCinemaSeekDelta(-15000),
                actions::onCinemaPlayPause,
                () -> actions.onCinemaSeekDelta(15000),
                actions::onCinemaNext
            });

            addRowButtons(308, 82, new String[][]{
                {"cin_spd", "倍速", spdStr},
                {"cin_aspect_p", "比例", status.cinemaAspectLabel},
                {"cin_aud_out", "声音输出", status.cinemaAudioOutputLabel},
                {"cin_aud", "切换音轨", trimLabel(status.cinemaAudioTrack, 10)},
                {"cin_sub", "💬 字幕设置", status.cinemaSubEnabled ? "开" : "关"},
                {"cin_dim", "暗场", status.cinemaDim ? "开" : "关"}
            }, new boolean[]{Math.abs(status.cinemaSpeed - 1.0f) > 0.05f, !"自适应".equals(status.cinemaAspectLabel),
                status.cinemaAudioToTablet, false, status.cinemaSubEnabled, status.cinemaDim},
            new Runnable[]{
                actions::onCinemaCycleSpeed,
                actions::onCinemaCycleAspect,
                actions::onCinemaToggleAudioOutput,
                actions::onCinemaCycleAudioTrack,
                () -> {
                    showCinemaSubPanel = true;
                    dirty = true;
                },
                actions::onToggleCinemaDim
            });

            String gainStr = String.format(Locale.ROOT, "%.1fx", status.cinemaVolumeGain);
            addRowButtons(404, 82, new String[][]{
                {"cin_eq", "音效", status.cinemaEqName},
                {"cin_gain", "音量增益", gainStr},
                {"cin_voice", "轻声增强", status.cinemaVoiceBoost ? "开" : "关"},
                {"cin_loop", "播放模式", status.cinemaLoopLabel},
                {"cin_vol_m", "🔉 音量 -", status.volumePct + "%"},
                {"cin_vol_p", "🔊 音量 +", "媒体音量"},
                {"cin_stop", "⏹ 退出影院", "关闭影院幕布"}
            }, new boolean[]{!"标准".equals(status.cinemaEqName), Math.abs(status.cinemaVolumeGain - 1.0f) > 0.05f,
                status.cinemaVoiceBoost, false, false, false, false},
            new Runnable[]{
                actions::onCinemaCycleEq,
                actions::onCycleCinemaVolumeGain,
                actions::onToggleCinemaVoiceBoost,
                actions::onCinemaCycleLoopMode,
                () -> actions.onAdjustVolume(-1),
                () -> actions.onAdjustVolume(1),
                () -> {
                    actions.onCinemaStop();
                    cinemaSubTab = CINEMA_TAB_PICKER;
                    dirty = true;
                }
            });
        }
    }

    private void buildCinemaPickerLayout() {
        // Row 1 (y = 160..212): 4 Media Sources + optional Up + Refresh
        float y1 = 160f, bh = 52f;
        boolean inDir = isInsideRemoteDir();
        String[][] srcSpec = {
            {"pk_src_local",   "📱 本地 (" + localVideos.size() + ")"},
            {"pk_src_hist",    "🕒 历史 (" + historyEntries.size() + ")"},
            {"pk_src_lan",     "🌐 局域网 (" + lanServers.size() + ")"},
            {"pk_src_cloud",   "☁ 云盘 (" + cloudAccounts.size() + ")"}
        };
        float x = 96f;
        float srcW = 224f;
        float gap = 12f;
        for (int i = 0; i < srcSpec.length; i++) {
            final int src = i;
            buttons.add(new ButtonItem(srcSpec[i][0], srcSpec[i][1], null,
                new RectF(x, y1, x + srcW, y1 + bh), pickerSource == i, false,
                () -> {
                    if (pickerSource != src) {
                        pickerSource = src;
                        pickerPage = 0;
                        activeLanServer = null;
                        activeCloudAccount = null;
                        remoteStack.clear();
                        remoteItems.clear();
                        pickerLoading = false;
                        pickerError = "";
                        refreshPickerSources();
                    } else if (isInsideRemoteDir()) {
                        activeLanServer = null;
                        activeCloudAccount = null;
                        remoteStack.clear();
                        remoteItems.clear();
                        pickerPage = 0;
                        dirty = true;
                    }
                }));
            x += srcW + gap;
        }

        // Right side of source row: Up (when inside folder) + Refresh
        float refW = 136f;
        float refX = W - 96f - refW;
        buttons.add(new ButtonItem("pk_refresh", "🔄 刷新", null,
            new RectF(refX, y1, refX + refW, y1 + bh), false, false, () -> {
                if (isInsideRemoteDir()) loadCurrentRemoteFolderAsync();
                else refreshPickerSources();
                showToast("正在刷新片库...");
            }));
        if (inDir) {
            float upW = 148f;
            float upX = refX - gap - upW;
            buttons.add(new ButtonItem("pk_up", "⬅ 返回上级", null,
                new RectF(upX, y1, upX + upW, y1 + bh), false, true, this::navigatePickerUp));
        }

        // Content Grid (y = 226..442): 2 columns x 3 rows = 6 large cards per page
        int totalItems = getCurrentPickerItemCount();
        int totalPages = Math.max(1, (totalItems + PICKER_PAGE_SIZE - 1) / PICKER_PAGE_SIZE);
        if (pickerPage >= totalPages) pickerPage = totalPages - 1;
        if (pickerPage < 0) pickerPage = 0;

        if (!pickerLoading && pickerError.isEmpty() && totalItems > 0) {
            int start = pickerPage * PICKER_PAGE_SIZE;
            int end = Math.min(totalItems, start + PICKER_PAGE_SIZE);
            float colGap = 16f, rowGap = 12f;
            float cardW = (W - 96f * 2 - colGap) / 2f;
            float cardH = 64f;
            for (int idx = start; idx < end; idx++) {
                int slot = idx - start;
                int col = slot % 2;
                int row = slot / 2;
                float cx = 96f + col * (cardW + colGap);
                float cy = 226f + row * (cardH + rowGap);
                addPickerItemButton(idx, new RectF(cx, cy, cx + cardW, cy + cardH));
            }
        }

        // Bottom Pagination Bar (y = 456..506)
        float py1 = 456f, py2 = 506f, pBtnW = 176f;
        if (pickerPage > 0) {
            buttons.add(new ButtonItem("pk_prev_pg", "◀ 上一页", null,
                new RectF(96f, py1, 96f + pBtnW, py2), false, false, () -> {
                    pickerPage = Math.max(0, pickerPage - 1);
                    dirty = true;
                }));
        }
        if (pickerPage + 1 < totalPages) {
            buttons.add(new ButtonItem("pk_next_pg", "下一页 ▶", null,
                new RectF(W - 96f - pBtnW, py1, W - 96f, py2), false, false, () -> {
                    pickerPage++;
                    dirty = true;
                }));
        }
    }

    private int getCurrentPickerItemCount() {
        switch (pickerSource) {
            case SRC_LOCAL:   return localVideos.size();
            case SRC_HISTORY: return historyEntries.size();
            case SRC_LAN:     return activeLanServer != null ? remoteItems.size() : lanServers.size();
            case SRC_CLOUD:   return activeCloudAccount != null ? remoteItems.size() : cloudAccounts.size();
            default:          return 0;
        }
    }

    private void addPickerItemButton(int index, RectF rect) {
        if (pickerSource == SRC_LOCAL) {
            VideoEntry v = localVideos.get(index);
            String sub = (v.durationMs > 0 ? CinemaPlayer.formatTimeMs((int) v.durationMs) : "本地视频")
                + (v.sizeBytes > 0 ? (" · " + formatShortSize(v.sizeBytes)) : "");
            buttons.add(new ButtonItem("pk_loc_" + index, "🎬 " + trimLabel(v.name, 26), sub, rect, false, false, () -> {
                actions.onPlayVideoUri(v.uri, v.name);
                cinemaSubTab = CINEMA_TAB_PLAYER;
                activeDrawer = DRAWER_NONE;
                dirty = true;
            }));
        } else if (pickerSource == SRC_HISTORY) {
            CinemaPlaylistStore.HistoryEntry h = historyEntries.get(index);
            buttons.add(new ButtonItem("pk_hist_" + index, "🕒 " + trimLabel(h.title, 26),
                trimLabel(h.summary, 32), rect, false, false, () -> {
                    actions.onPlayHistoryEntry(h);
                    cinemaSubTab = CINEMA_TAB_PLAYER;
                    activeDrawer = DRAWER_NONE;
                    dirty = true;
                }));
        } else if (pickerSource == SRC_LAN) {
            if (activeLanServer == null) {
                LanServerConfig srv = lanServers.get(index);
                buttons.add(new ButtonItem("pk_srv_" + index,
                    "🌐 [" + srv.protocolLabel() + "] " + trimLabel(srv.displayTitle(), 20),
                    trimLabel(srv.endpointSummary(), 34), rect, false, false,
                    () -> enterLanServer(srv)));
            } else {
                addRemoteItemButton(index, rect, true);
            }
        } else if (pickerSource == SRC_CLOUD) {
            if (activeCloudAccount == null) {
                CloudAccountConfig acc = cloudAccounts.get(index);
                buttons.add(new ButtonItem("pk_cld_" + index,
                    "☁ [" + CloudAccountConfig.providerBadge(acc.provider) + "] " + trimLabel(acc.displayName, 20),
                    acc.summaryLabel() + " · 点击浏览目录", rect, false, false,
                    () -> enterCloudAccount(acc)));
            } else {
                addRemoteItemButton(index, rect, false);
            }
        }
    }

    private void addRemoteItemButton(int index, RectF rect, boolean isLan) {
        LanServerConfig.MediaItem it = remoteItems.get(index);
        String icon = it.directory ? "📁 " : (it.isVideo() ? "🎬 " : (it.isSubtitle() ? "💬 " : "📄 "));
        String sub = it.directory ? "文件夹 · 点击进入"
            : (it.isVideo() ? ("视频" + (it.sizeBytes > 0 ? (" · " + formatShortSize(it.sizeBytes)) : ""))
                : (it.isSubtitle() ? "外挂字幕 · 点击加载" : "其他文件"));
        final List<LanServerConfig.MediaItem> siblingsSnap = new ArrayList<>(remoteItems);
        buttons.add(new ButtonItem("pk_rem_" + index, icon + trimLabel(it.name, 26), sub, rect, false, false, () -> {
            if (it.directory) {
                if (isLan) {
                    String nextShare = (it.shareName != null && !it.shareName.isEmpty())
                        ? it.shareName
                        : (remoteStack.peek() != null ? remoteStack.peek().shareName : "");
                    remoteStack.push(new DirNode(it.path, nextShare, it.name));
                } else {
                    remoteStack.push(new DirNode(it.path, "", it.name));
                }
                pickerPage = 0;
                loadCurrentRemoteFolderAsync();
            } else if (it.isVideo()) {
                if (isLan && activeLanServer != null) {
                    actions.onPlayLanItem(activeLanServer, it, siblingsSnap);
                } else if (!isLan && activeCloudAccount != null) {
                    actions.onPlayCloudItem(activeCloudAccount, it, siblingsSnap);
                }
                cinemaSubTab = CINEMA_TAB_PLAYER;
                activeDrawer = DRAWER_NONE;
                dirty = true;
            } else if (it.isSubtitle()) {
                if (isLan && activeLanServer != null) {
                    actions.onLoadLanSubtitle(activeLanServer, it);
                } else if (!isLan && activeCloudAccount != null) {
                    actions.onLoadCloudSubtitle(activeCloudAccount, it);
                }
                showToast("正在加载外挂字幕: " + it.name);
            } else {
                showToast("暂不支持直接播放此文件类型");
            }
        }));
    }

    private static String trimLabel(String s, int maxChars) {
        if (s == null) return "";
        if (s.length() <= maxChars) return s;
        return s.substring(0, Math.max(1, maxChars - 1)) + "…";
    }

    private static String formatShortSize(long bytes) {
        if (bytes < 1024L * 1024L) return String.format(Locale.US, "%.0fKB", bytes / 1024.0);
        if (bytes < 1024L * 1024L * 1024L) return String.format(Locale.US, "%.0fMB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.2fGB", bytes / (1024.0 * 1024.0 * 1024.0));
    }

    private void syncButtonRectsToNative() {
        boolean hasSeek = (!collapsed && activeDrawer == DRAWER_CINEMA && !showCinemaSubPanel
            && cinemaSubTab == CINEMA_TAB_PLAYER && status.cinemaDurMs > 0);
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
        boolean phone3dFlat = phone && sized;
        boolean phone3dSphere = phone && projection != VrEngineNative.PROJ_FLAT && mode != VrEngineNative.STEREO_2D;
        int n = 3 + (sized ? 1 : 0) + (phone3dFlat ? 2 : (phone3dSphere ? 1 : 0));
        items = new String[n][];
        active = new boolean[n];
        clicks = new Runnable[n];
        String[] labels = phone3dFlat
            ? new String[]{"2D 单眼", "左右 3D", "上下 3D"}
            : new String[]{"2D 单眼", "左右 3D · SBS", "上下 3D · OU"};
        for (int i = 0; i < labels.length; ++i) {
            final int split = i;
            items[i] = new String[]{prefix + "lay_" + i, labels[i]};
            active[i] = layout == i;
            clicks[i] = () -> actions.onLayout(phone, split);
        }
        int col = 3;
        if (sized) {
            boolean full = VrEngineNative.isFullAspect3d(mode);
            String axis = layout == VrEngineNative.LAYOUT_SBS ? "宽" : "高";
            items[col] = new String[]{prefix + "size", phone3dFlat
                ? ((full ? "全" : "半") + axis + " 3D")
                : ((full ? "全" : "半") + axis + " · 切换比例")};
            active[col] = full;
            clicks[col] = () -> actions.onFullSize(phone, VrEngineNative.combineStereoMode(projection, layout, !full));
            col++;
        }
        if (phone3dFlat) {
            items[col] = new String[]{"p3d_swap", status.phoneSwapEyes ? "左右眼: 互换" : "左右眼: 正常"};
            active[col] = status.phoneSwapEyes;
            clicks[col] = actions::onTogglePhoneSwapEyes;
            col++;
            items[col] = new String[]{"p3d_crop", status.phoneCrop169 ? "16:9 对位" : "全屏铺满"};
            active[col] = status.phoneCrop169;
            clicks[col] = actions::onTogglePhoneCrop169;
        } else if (phone3dSphere) {
            items[col] = new String[]{"p3d_swap", status.phoneSwapEyes ? "左右眼: 互换" : "左右眼: 正常"};
            active[col] = status.phoneSwapEyes;
            clicks[col] = actions::onTogglePhoneSwapEyes;
        }
        addRowButtons(y+68, 60, items, active, clicks);
    }

    private void cycleSphereZoom() {
        actions.onAdjustSphereZoom(status.sphereZoom >= 1.45f ? (0.70f - status.sphereZoom) : 0.15f);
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
                    if (showPhonePresetPanel) {
                        header = "投屏巨幕 · 尺寸预设";
                        sub = "点击任意档位立即应用对应屏幕宽度、距离与曲率";
                    } else {
                        header = "投屏控制台";
                        sub = status.phoneState.label
                            + " · " + VrEngineNative.stereoShortName(status.phoneStereoMode)
                            + (status.phoneStereoMode != 0 && VrEngineNative.projectionOf(status.phoneStereoMode) == VrEngineNative.PROJ_FLAT && status.phoneCrop169 ? " · 16:9对位" : "");
                    }
                    break;
                case DRAWER_CINEMA: {
                    if (showCinemaSubPanel) {
                        header = "影院 · 字幕高级设置";
                        sub = "当前: " + trimLabel(status.cinemaSubSummary, 42);
                    } else if (cinemaSubTab == CINEMA_TAB_PICKER) {
                        header = "影院 · 选片库";
                        sub = "VR 内直接选片 · 支持本地视频、播放历史、局域网与已登录云盘";
                    } else if (cinemaSubTab == CINEMA_TAB_STEREO) {
                        header = "影院 · 画面与 3D 格式";
                        sub = VrEngineNative.stereoShortName(status.stereoMode)
                            + " · 比例 " + status.cinemaAspectLabel
                            + (!"关".equals(status.cinemaTrim) ? " · 去黑边" : "");
                    } else {
                        String shortT = status.cinemaTitle != null && status.cinemaTitle.length() > 16
                            ? status.cinemaTitle.substring(0, 15) + "…"
                            : status.cinemaTitle;
                        header = "影院 · " + shortT;
                        sub = status.cinemaBackendLabel + " · " + VrEngineNative.stereoShortName(status.stereoMode);
                    }
                    break;
                }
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
                            sub = "左右手均可单独操作。自然伸出食指瞄准，放松隐藏射线。";
                        } else {
                            header = "6DoF 手柄 · 操作说明";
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
                case DRAWER_QUALITY:
                    header = "画质与增强" + (status.videoSummary.isEmpty() ? "" : " · " + status.videoSummary);
                    sub = "通用超分、补帧与色彩调校 · 眼镜内实时生效";
                    break;
                case DRAWER_CONFIG:
                    if (showConfigFlipPanel) {
                        header = "设置 · 画面翻转与旋转";
                        sub = "纠正倒置或镜像片源 · 水平翻转 3D 时自动换眼";
                    } else {
                        header = "显示与光学设置";
                        sub = "眼镜内实时生效 · 支持 90Hz 切屏、瞳距与曲面巨幕尺寸微调";
                    }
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

            if (activeDrawer == DRAWER_CINEMA && !showCinemaSubPanel) {
                if (cinemaSubTab == CINEMA_TAB_PLAYER) {
                    drawCinemaSeekBar(c);
                } else if (cinemaSubTab == CINEMA_TAB_PICKER) {
                    drawCinemaPickerOverlayText(c);
                }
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

        // Floating Status Strip right above Dock (when no drawer open) or top-right of drawer (except Cinema which has sub-tabs there)
        float stripY = activeDrawer == DRAWER_NONE ? 516 : 122;
        boolean hideTopRightStatus = (activeDrawer == DRAWER_CINEMA)
            || (activeDrawer == DRAWER_PHONE && showPhonePresetPanel)
            || (activeDrawer == DRAWER_CONFIG && showConfigFlipPanel);
        if (!hideTopRightStatus) {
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
        }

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
                {"左右方向键按下：", "横屏投屏 / 影院快退、快进 5 秒（按住可连续进退）"},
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
                {"点击　", "食指伸出瞄准，放松隐藏。拇指捏中指松开点击，投屏内可长按"},
                {"拖动　", "捏住中指移动整只手，拖白条移窗，拖四角缩放，投屏内滑动翻页"},
                {"返回　", "拇指捏食指暂停射线，短于 650 毫秒松开返回"},
                {"回正　", "面向正前方，拇指捏食指 2 秒至进度条满，中途松开不回正"},
                {"失跟　", "操作立即取消，重新入镜先松开手指"},
                {"投屏　", "点击、滑动和系统返回需要开启无障碍服务"}
            };
        } else {
            lines = new String[][]{
                {"扳机键：", "点击画面/菜单；手机画面内按住拖动滑屏；按住白条移位、按住四角缩放"},
                {"Home / 摇杆按下：", "Home 短按开关菜单、长按一键回正视角；摇杆短按切暗场、长按也可回正"},
                {"B / Y 返回键：", "短按返回 / 关抽屉 / 收起菜单；手机投屏时长按返回手机桌面"},
                {"A / X 确认键：", "影院短按播放/暂停，投屏短按点击；手机投屏时长按打开最近任务"},
                {"摇杆推拉：", "按住四角/白条推拉远近（1.2–" + (int) VrHostService.MAX_SCREEN_DISTANCE + "m）；观影左右推快进退 5 秒；竖屏上下刷屏"},
                {"侧握持键 Grip：", "按住 Grip，同手 B/Y 加、A/X 减音量（长按连续调节）"}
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

    private void drawCinemaPickerOverlayText(Canvas c) {
        int totalItems = getCurrentPickerItemCount();
        int totalPages = Math.max(1, (totalItems + PICKER_PAGE_SIZE - 1) / PICKER_PAGE_SIZE);

        // Center empty/loading/error message when grid has no cards
        String centerMsg = null;
        String centerSub = null;
        if (pickerLoading) {
            centerMsg = "正在读取目录…";
            centerSub = "请稍候";
        } else if (!pickerError.isEmpty()) {
            centerMsg = "目录读取失败";
            centerSub = trimLabel(pickerError, 46);
        } else if (totalItems == 0) {
            if (pickerSource == SRC_LOCAL) {
                centerMsg = "未检测到本地视频";
                centerSub = "请先在手机/平板 APP「影院」授予视频读取权限后点击「刷新」";
            } else if (pickerSource == SRC_HISTORY) {
                centerMsg = "暂无播放历史";
                centerSub = "播放任意本地、局域网或云盘视频后将自动记录在此";
            } else if (pickerSource == SRC_LAN) {
                centerMsg = activeLanServer != null ? "此目录为空" : "尚未添加局域网设备";
                centerSub = activeLanServer != null ? "点击「返回上级」查看其他文件夹"
                    : "请在手机/平板 APP「影院 → 局域网」添加 SMB / WebDAV / DLNA / FTP";
            } else {
                centerMsg = activeCloudAccount != null ? "此云盘文件夹为空" : "尚未登录云盘账号";
                centerSub = activeCloudAccount != null ? "点击「返回上级」查看其他文件夹"
                    : "云盘登录请在手机/平板 APP「影院 → 云盘直连」完成，登录后此处自动显示";
            }
        }
        if (centerMsg != null) {
            RectF box = new RectF(160, 256, W - 160, 412);
            pFill.setColor(0x88101D33);
            c.drawRoundRect(box, 22f, 22f, pFill);
            pStroke.setColor(0x55405C7D);
            pStroke.setStrokeWidth(2f);
            c.drawRoundRect(box, 22f, 22f, pStroke);
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setColor(0xFFE8F1FF);
            pText.setTextSize(28f);
            c.drawText(centerMsg, W * 0.5f, 322f, pText);
            if (centerSub != null) {
                pSub.setTextAlign(Paint.Align.CENTER);
                pSub.setColor(0xFF93AAC8);
                pSub.setTextSize(21f);
                c.drawText(centerSub, W * 0.5f, 368f, pSub);
            }
        }

        // Bottom status/breadcrumb + page indicator centered between Prev/Next page buttons
        StringBuilder pathLbl = new StringBuilder();
        if (isInsideRemoteDir() && !remoteStack.isEmpty()) {
            List<DirNode> rev = new ArrayList<>(remoteStack);
            for (int i = rev.size() - 1; i >= 0; i--) {
                if (pathLbl.length() > 0) pathLbl.append(" / ");
                pathLbl.append(rev.get(i).label);
            }
        } else {
            String[] srcNames = {"本地视频", "最近播放", "局域网设备", "已登录云盘（APP端管理登录）"};
            pathLbl.append(srcNames[Math.max(0, Math.min(3, pickerSource))]);
        }
        String footer = trimLabel(pathLbl.toString(), 34) + "  ·  第 " + (pickerPage + 1) + "/" + totalPages
            + " 页（共 " + totalItems + " 项）";
        pSub.setTextAlign(Paint.Align.CENTER);
        pSub.setColor(0xFF9DB8D6);
        pSub.setTextSize(21f);
        c.drawText(footer, W * 0.5f, 488f, pSub);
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
        float scale = Math.max(0.75f, Math.min(1.6f, status.cinemaSubScale));
        float textSize = 28f * scale;
        pText.setTextSize(textSize);
        pText.setTextAlign(Paint.Align.CENTER);
        float maxW = 0f;
        int lineCount = Math.min(3, lines.length);
        for (int i = 0; i < lineCount; i++) {
            maxW = Math.max(maxW, pText.measureText(lines[i]));
        }
        if (maxW < 1f) return;
        float padX = 28f * scale, lineH = 36f * scale;
        float boxH = lineCount * lineH + 18f * scale;
        float halfW = Math.min(W * 0.5f - 60f, maxW * 0.5f + padX);
        float effBottom = Math.max(boxH + 20f, Math.min(H - 20f, bottomY + status.cinemaSubOffsetY));
        RectF bg = new RectF(W * 0.5f - halfW, effBottom - boxH, W * 0.5f + halfW, effBottom);
        pFill.setColor(0xB8060B14);
        c.drawRoundRect(bg, 14f, 14f, pFill);
        pText.setColor(status.cinemaSubColor != 0 ? status.cinemaSubColor : 0xFFF6FAFF);
        for (int i = 0; i < lineCount; i++) {
            c.drawText(lines[i], W * 0.5f, bg.top + textSize + 8f + i * lineH, pText);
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

        boolean compact = b.rect.height() <= 68f;
        boolean listCard = b.id.startsWith("pk_loc_") || b.id.startsWith("pk_hist_")
            || b.id.startsWith("pk_srv_") || b.id.startsWith("pk_cld_") || b.id.startsWith("pk_rem_");
        float tx = listCard ? (b.rect.left + 22f) : b.rect.centerX();
        pText.setTextAlign(listCard ? Paint.Align.LEFT : Paint.Align.CENTER);
        pText.setColor(isHover ? 0xFFFFFFFF : (b.active ? 0xFF7AF5E2 : 0xFFE8F1FF));
        pText.setTextSize(compact ? (b.subtitle != null ? 23 : 24) : (b.subtitle != null ? 26 : 27));
        float ty = b.subtitle != null
            ? (b.rect.centerY() - (compact ? 3f : 4f))
            : (b.rect.centerY() + (compact ? 8f : 10f));
        c.drawText(b.title, tx, ty, pText);

        if (b.subtitle != null) {
            pSub.setTextAlign(listCard ? Paint.Align.LEFT : Paint.Align.CENTER);
            pSub.setColor(isHover ? 0xFFB8F8EC : 0xFF8CA5C4);
            pSub.setTextSize(compact ? 17 : 19);
            c.drawText(b.subtitle, tx, b.rect.centerY() + (compact ? 22f : 28f), pSub);
        }
    }
}
