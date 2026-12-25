package dev.pulsar.home;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.projection.MediaProjectionManager;
import android.media.projection.MediaProjectionConfig;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Companion controller & spatial hub UI for PULSAR Home (ARM64).
 * Tabs:
 *  0) Home 控制台 (90Hz / 6DoF / Projection / Preview / Spatial Sliders)
 *  1) 手机应用墙 (Launch Douyin, Bilibili, WeChat, etc. right into SpatialWindow[0])
 *  2) 3D 影院 & 电脑桌面 (Local SBS/OU/VR180/360 Player + LAN PC Desktop Stream)
 *  3) 盲操触控板 (Laser Aim + Click + Quick Douyin Up/Down Swipe + Back/Home)
 */
public final class MainActivity extends Activity {
    static volatile boolean controlsVisible;

    @Override protected void onStart() {
        super.onStart();
        controlsVisible = true;
    }

    @Override protected void onStop() {
        controlsVisible = false;
        super.onStop();
    }
    private static final int REQ_MEDIA_PROJ    = 101;
    private static final int REQ_FULL_DISPLAY  = 107;
    private static final int REQ_CINEMA_FILE   = 102;
    private static final int REQ_APK_82        = 103;
    private static final int REQ_SUBTITLE_FILE = 105;
    private static final int REQ_BLE_PERMS     = 106;
    private static final int REQ_VIDEO_PERMS   = 107;
    private static final String ACTION_USB_PERM = "dev.pulsar.home.USB_PERMISSION";
    private static final String CAT_IMMERSIVE_HMD = "org.khronos.openxr.intent.category.IMMERSIVE_HMD";
    private static final String CAT_OCULUS_VR = "com.oculus.intent.category.VR";

    private static final class AppEntry {
        final ComponentName component;
        final String pkg;
        final String label;
        final boolean immersiveVr;
        final String vrCategory; // nullable when launched as plain component / 2D app
        AppEntry(ComponentName component, String pkg, String label, boolean immersiveVr, String vrCategory) {
            this.component = component;
            this.pkg = pkg;
            this.label = label;
            this.immersiveVr = immersiveVr;
            this.vrCategory = vrCategory;
        }
    }

    private static final int BG_DARK      = 0xff090e17;
    private static final int CARD_BG      = 0xff111b2e;
    private static final int CARD_STROKE  = 0xff243652;
    private static final int BTN_BG       = 0xff192740;
    private static final int BTN_STROKE   = 0xff2c4163;
    private static final int ACCENT       = 0xff4ee8d2;
    private static final int OK_BG        = 0xff11362e;
    private static final int OK_STROKE    = 0xff2dd4a8;
    private static final int WARN_BG      = 0xff3b2b12;
    private static final int WARN_STROKE  = 0xfff5b842;
    private static final int TEXT_HI      = 0xffecf2ff;
    private static final int TEXT_LO      = 0xff93a6be;

    private TextView statusView;
    private TextView lockModeHintView;
    private TextView ctrlModeHintView;
    private TextView cf20StatusView;
    private TextView gestureStatusView;
    private TextView authHeaderBadge;
    private Button authUsbBtn;
    private Button authAccBtn;
    private Button btnHomeCastToggle;
    private Button btnPhoneCastToggle;
    private Button btnPhoneTheater;
    private Button btnPhoneScreenDim;
    private LinearLayout phone3dExtraBox;
    private final Button[] appFilterButtons = new Button[3];
    private int appWallFilterMode = 0; // 0=全部, 1=VR沉浸, 2=常用影音
    private TextView debugFilesView;
    private TextView debugLogView;
    private TextView modelStatusView;
    private CheckBox debugEnableCheck;
    private AlertDialog panelChartDialog;
    private AlertDialog huaweiGuideDialog;
    private CheckBox cbCtrlModelPreview;
    private FrameLayout tabContainer;
    private final View[] tabPages = new View[5];
    private final Button[] tabButtons = new Button[5];

    private FrameLayout previewBox;
    private SurfaceView previewSurface;
    private boolean previewActive;

    // Live-synced preference controls (stay consistent with SharedPreferences & in-VR HUD edits)
    private boolean syncingUi;
    private boolean userDraggingSlider;
    private long lastSyncedSettingsVersion = -1L;
    private final Button[] depthButtons = new Button[3];
    private TextView depthStatus;
    private final Button[] upscaleButtons = new Button[4];
    private Button btnGazeScreenInteract, btnDofRequirePulsar, btnCinemaDim;
    private SeekBar cinemaSeekBar;
    private boolean userDraggingCinemaSeek;
    private SliderBinding slDepthStrength, slDepthPosition;
    private SliderBinding slIpd, slShift, slSharp, slWidth, slDist, slCurve, slPitch, slPredict;
    private CheckBox cbRequirePulsar, cbHardwareMipmap, cbDist, cbStab, cbRollLock, cbDim, cbPhoneCrop169, cbPhoneSwapEyes, cbPhoneFull3d, cbCinemaFull3d, cbSwapEyes;
    private final Button[] lockModeButtons = new Button[3];
    private final Button[] ctrlModeButtons = new Button[4];
    private LinearLayout ctrlPanelGaze, ctrlPanelCf20, ctrlPanelGesture, ctrlPanel6Dof;
    private int currentControlModeUi = VrEngineNative.CTRL_6DOF_DUAL;
    private final Button[] phoneProjButtons = new Button[5];
    private final Button[] phoneLayoutButtons = new Button[3];
    private final Button[] cinemaProjButtons = new Button[5];
    private final Button[] cinemaLayoutButtons = new Button[3];
    private int currentPhoneStereoUi = VrEngineNative.STEREO_2D;
    private int currentCinemaStereoUi = HomePrefs.DEF_STEREO_MODE;
    private EditText pcIpEdit;
    private EditText cinemaUrlEdit;
    private LanBrowserUi lanBrowserUi;
    private CloudBrowserUi cloudBrowserUi;
    private CinemaControlsUi cinemaControlsUi;
    private TextView cinemaProgressView;
    private EditText appSearchEdit;
    private LinearLayout appWallListBox;
    private final List<AppEntry> allAppEntries = new ArrayList<>();

    private float ptrYaw = 0f, ptrPitch = 0f;
    private final android.os.Handler uiHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable statusPoller = new Runnable() {
        @Override
        public void run() {
            VrHostService svc = VrHostService.getInstance();
            if (svc != null && statusView != null) {
                statusView.setText(svc.getStatusSummary());
                if (cf20StatusView != null) {
                    cf20StatusView.setText("CF20 状态：" + svc.getCf20SummaryText());
                }
                if (gestureStatusView != null) {
                    gestureStatusView.setText("手势状态：" + svc.getGestureSummaryText());
                }
                if (svc.settingsVersion != lastSyncedSettingsVersion && !userDraggingSlider) {
                    lastSyncedSettingsVersion = svc.settingsVersion;
                    syncControlsFromService(svc);
                }
                boolean casting = svc.isPhoneCapturing();
                updateCastToggleButton(btnHomeCastToggle, casting, "▶ 开启巨幕投屏", "■ 停止投屏（投屏中）");
                updateCastToggleButton(btnPhoneCastToggle, casting, "▶ 开启投屏", "■ 停止投屏");
                if (btnPhoneTheater != null) {
                    updatePhoneTheaterButton(svc.phoneTheaterMode);
                }
                if (btnPhoneScreenDim != null) {
                    boolean dimOn = svc.phoneScreenDimActive;
                    btnPhoneScreenDim.setText(dimOn ? "🌙 省电: 开" : "🌙 极暗省电");
                    btnPhoneScreenDim.setTextColor(dimOn ? BG_DARK : TEXT_HI);
                    btnPhoneScreenDim.setBackground(pillBg(dimOn ? ACCENT : BTN_BG, dimOn ? ACCENT : BTN_STROKE, 10));
                }
                updatePhone3dButtons(svc.phoneStereoMode);
                updateCinemaProgressBanner(svc);
                if (cinemaControlsUi != null) cinemaControlsUi.refreshButtons(svc);
                syncDepthPanel(svc);
                updateUpscaleButtons(svc.upscaleMode);
            }
            updateAuthBadges();
            uiHandler.postDelayed(this, 800);
        }
    };
    private final BroadcastReceiver usbPermReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (ACTION_USB_PERM.equals(intent.getAction())) {
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                DebugLogger.log("USB", "USB permission broadcast granted=" + granted);
                runSvc(VrHostService::refreshUsbTracking);
                updateAuthBadges();
                toast(granted ? "CV10 USB 已授权，已开启头显追踪" : "CV10 USB 授权被拒绝");
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        DebugLogger.installCrashHandler(this);

        Intent svc = new Intent(this, VrHostService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
        } catch (Throwable t) {
            DebugLogger.log("SVC", "startForegroundService failed, fallback startService: " + t);
            try { startService(svc); } catch (Throwable ignored) {}
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG_DARK);
        final int padH = dp(14), padB = dp(10);
        root.setPadding(padH, dp(28), padH, padB);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int top = Math.max(dp(14), insets.getSystemWindowInsetTop() + dp(8));
            int bot = Math.max(padB, insets.getSystemWindowInsetBottom() + dp(6));
            view.setPadding(padH, top, padH, bot);
            return insets;
        });

        IntentFilter uf = new IntentFilter(ACTION_USB_PERM);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbPermReceiver, uf, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(usbPermReceiver, uf);
        }

        // Header
        TextView title = new TextView(this);
        title.setText("PULSAR Home · ARM64 空间桌面");
        title.setTextColor(ACCENT);
        title.setTextSize(20);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        statusView = new TextView(this);
        statusView.setText("正在初始化 VR 空间服务...");
        statusView.setTextColor(TEXT_LO);
        statusView.setTextSize(12);
        statusView.setPadding(0, dp(4), 0, dp(8));
        root.addView(statusView);

        // Inline 3D Preview Box (collapsed until user taps "单屏预览")
        previewBox = new FrameLayout(this);
        previewBox.setVisibility(View.GONE);
        previewBox.setBackgroundColor(0xff000000);
        root.addView(previewBox, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(210)));

        // Tab Bar
        LinearLayout tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        String[] names = {"常用", "投屏", "影院", "触控板", "调试"};
        for (int i = 0; i < 5; i++) {
            final int idx = i;
            Button b = new Button(this);
            b.setText(names[i]);
            b.setAllCaps(false);
            b.setTextSize(12);
            b.setPadding(dp(2), dp(6), dp(2), dp(6));
            b.setMinimumHeight(dp(36));
            b.setMinHeight(dp(36));
            b.setOnClickListener(v -> selectTab(idx));
            tabButtons[i] = b;
            tabBar.addView(b, weightLp());
        }
        root.addView(tabBar);

        tabContainer = new FrameLayout(this);
        root.addView(tabContainer, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        tabPages[0] = buildHomeTab();
        tabPages[1] = buildAppWallTab();
        tabPages[2] = buildCinemaPcTab();
        tabPages[3] = buildTouchpadTab();
        tabPages[4] = buildDebugTab();
        for (View p : tabPages) {
            p.setVisibility(View.GONE);
            tabContainer.addView(p);
        }
        selectTab(0);
        setContentView(root);
        requestDisplay0Match90Hz();

        if (savedInstanceState == null && DeviceCompat.isHuaweiDevice()
                && !HomePrefs.isHuaweiGuideDismissed(this)) {
            VrHostService host = VrHostService.getInstance();
            if (host == null || !host.isPhoneCapturing()) {
                DebugLogger.log("DEVICE", "Huawei device detected (" + DeviceCompat.deviceLabel() + "), showing startup guide");
                uiHandler.post(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        showHuaweiGuideDialog(true);
                    }
                });
            }
        }
    }

    /** Match built-in Display 0 to 90Hz (when supported, e.g. Y700 modeId=4) so SurfaceFlinger runs 1:1 with CV10 90Hz! */
    private void requestDisplay0Match90Hz() {
        try {
            android.view.Display d = (Build.VERSION.SDK_INT >= 30)
                ? getDisplay()
                : getWindowManager().getDefaultDisplay();
            if (d == null) return;
            android.view.Display.Mode cur = d.getMode();
            android.view.Display.Mode best90 = null;
            float bestDiff = 999f;
            for (android.view.Display.Mode m : d.getSupportedModes()) {
                if (m.getPhysicalWidth() == cur.getPhysicalWidth()
                        && m.getPhysicalHeight() == cur.getPhysicalHeight()) {
                    float diff = Math.abs(m.getRefreshRate() - 90.0f);
                    if (diff < 2.5f && diff < bestDiff) {
                        bestDiff = diff;
                        best90 = m;
                    }
                }
            }
            if (best90 != null && getWindow() != null) {
                android.view.WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.preferredDisplayModeId = best90.getModeId();
                getWindow().setAttributes(lp);
                DebugLogger.logf("DISPLAY", "Display 0 locked to %.1fHz (modeId=%d) for 1:1 CV10 sync",
                    best90.getRefreshRate(), best90.getModeId());
            }
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onResume() {
        super.onResume();
        VrHostService svc = VrHostService.getInstance();
        if (svc != null) {
            svc.setStatusListener(s -> statusView.setText(s));
            svc.setUiBridge(new VrHostService.HostUiBridge() {
                @Override public void onRequestPhoneProjection() { requestProjection(); }
                @Override public void onRequestVideoPicker() { openPicker(REQ_CINEMA_FILE, "video/*"); }
            });
            if (svc.isSuspendedForImmersive()) {
                svc.resumeFromImmersiveApp();
            } else {
                svc.ensureUsbTrackingAlive();
            }
        }
        syncControlsFromPrefs(HomePrefs.load(this));
        updateAuthBadges();
        uiHandler.removeCallbacks(statusPoller);
        uiHandler.postDelayed(statusPoller, 250);
    }

    @Override
    protected void onPause() {
        if (panelChartDialog != null) panelChartDialog.dismiss();
        if (huaweiGuideDialog != null) {
            huaweiGuideDialog.dismiss();
            huaweiGuideDialog = null;
        }
        uiHandler.removeCallbacks(statusPoller);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(usbPermReceiver); } catch (Exception ignored) {}
        super.onDestroy();
    }

    private boolean videoPermPromptedOnce = false;

    private void selectTab(int index) {
        for (int i = 0; i < 5; i++) {
            tabPages[i].setVisibility(i == index ? View.VISIBLE : View.GONE);
            tabButtons[i].setTextColor(i == index ? BG_DARK : TEXT_HI);
            tabButtons[i].setBackground(pillBg(i == index ? ACCENT : CARD_BG, i == index ? ACCENT : CARD_STROKE, 10));
        }
        if (index == 2) {
            if (!videoPermPromptedOnce) {
                videoPermPromptedOnce = true;
                ensureVideoReadPermissionIfNeeded();
            } else {
                runSvc(VrHostService::refreshHudLocalVideos);
            }
        }
        if (index == 4) refreshDebugUi();
    }

    // -------------------------------------------------------------------------
    // Tab 0: Clean Card-Based Everyday Control + One-Time Auth + Collapsible Advanced
    // -------------------------------------------------------------------------
    private View buildHomeTab() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(8), 0, dp(20));

        HomePrefs p = HomePrefs.load(this);

        if (DeviceCompat.isHuaweiDevice()) {
            LinearLayout hwBanner = new LinearLayout(this);
            hwBanner.setOrientation(LinearLayout.HORIZONTAL);
            hwBanner.setGravity(Gravity.CENTER_VERTICAL);
            hwBanner.setBackground(pillBg(WARN_BG, WARN_STROKE, 12));
            hwBanner.setPadding(dp(12), dp(9), dp(10), dp(9));
            LinearLayout.LayoutParams hwLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hwLp.setMargins(0, 0, 0, dp(10));

            TextView hwText = new TextView(this);
            hwText.setText("华为机型：请先点「开启巨幕投屏」，再插上眼镜");
            hwText.setTextColor(0xffffe29e);
            hwText.setTextSize(12);
            hwText.setTypeface(Typeface.DEFAULT_BOLD);
            hwBanner.addView(hwText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Button hwGuideBtn = btn("查看指南", v -> showHuaweiGuideDialog(false));
            LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            btnLp.setMargins(dp(8), 0, 0, 0);
            hwBanner.addView(hwGuideBtn, btnLp);
            box.addView(hwBanner, hwLp);
        }

        // =====================================================================
        // Card 1: Everyday Actions (日常观影)
        // =====================================================================
        LinearLayout cardDaily = card("日常观影", "戴上眼镜点这里 · 投影与 3D 切换去「投屏」");
        btnHomeCastToggle = primaryBtn("▶ 开启巨幕投屏", v -> togglePhoneProjectionFromUi());
        LinearLayout.LayoutParams ctaLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ctaLp.setMargins(dp(2), dp(4), dp(2), dp(6));
        cardDaily.addView(btnHomeCastToggle, ctaLp);

        LinearLayout quickRow = row();
        quickRow.addView(btn("◎ 视角回中", v -> runSvc(VrHostService::recenterView)), weightLp());
        quickRow.addView(btn("☰ 显隐眼镜菜单", v -> runSvc(s -> { s.toggleHud(); toast("已切换眼镜内悬浮菜单"); })), weightLp());
        cardDaily.addView(quickRow);

        TextView stabLbl = subLabel("观影画面稳定模式（自动记忆）：");
        cardDaily.addView(stabLbl);
        LinearLayout lockRow = row();
        String[] lockLabels = {"空间悬停", "云台柔跟", "绝对锁屏"};
        for (int i = 0; i < 3; i++) {
            final int mode = i;
            Button lb = btn(lockLabels[i], v -> {
                runSvc(s -> {
                    boolean cleared = s.setCinemaLockModeUser(mode);
                    if (cleared) {
                        if (cbRequirePulsar != null) {
                            syncingUi = true;
                            cbRequirePulsar.setChecked(false);
                            syncingUi = false;
                        }
                        toast("未连接 PULSAR，已自动切回 CV10 3DoF/云台追踪");
                    }
                });
                updateLockModeButtons(mode);
            });
            lockModeButtons[i] = lb;
            lockRow.addView(lb, weightLp());
        }
        cardDaily.addView(lockRow);
        lockModeHintView = new TextView(this);
        lockModeHintView.setTextColor(TEXT_LO);
        lockModeHintView.setTextSize(11);
        lockModeHintView.setPadding(dp(4), dp(4), dp(4), dp(2));
        cardDaily.addView(lockModeHintView);
        updateLockModeButtons(p.cinemaLockMode);
        box.addView(cardDaily);

        LinearLayout depth = card("2D 转 3D", "仅作用于 Home 当前平面 2D 主屏 · 投屏 / 影院 / PC");
        LinearLayout modes = row();
        String[] names = {"关闭", "CPU 估深", "GPU 估深"};
        for (int i = 0; i < names.length; ++i) {
            final int mode = i;
            depthButtons[i] = btn(names[i], v -> runSvc(s -> {
                s.setDepthMode(mode);
                syncDepthPanel(s);
            }));
            modes.addView(depthButtons[i], weightLp());
        }
        depth.addView(modes);
        depthStatus = subLabel("已关闭");
        depth.addView(depthStatus);
        slDepthStrength = slider("深度强度", 0, 250, VrHostService.INITIAL_STRENGTH,
            v -> v + "%", v -> runSvc(s -> s.setDepthStrength(v)));
        slDepthPosition = slider("出屏位置（负值推远，正值拉近）", -100, 100, VrHostService.INITIAL_POSITION,
            v -> (v > 0 ? "+" : "") + v, v -> runSvc(s -> s.setDepthPosition(v)));
        depth.addView(slDepthStrength.view);
        depth.addView(slDepthPosition.view);
        box.addView(depth);

        // =====================================================================
        // Card 2: Four-Way Mutually Exclusive Control Mode Switcher
        // =====================================================================
        LinearLayout cardCtrl = card("操控方式（四选一）", "与头显 3DoF/6DoF 解耦 · 自动记忆");
        LinearLayout ctrlRow = row();
        String[] ctrlLabels = {"注视", "CF20", "手势", "6DoF手柄"};
        for (int i = 0; i < 4; i++) {
            final int mode = i;
            Button cb = btn(ctrlLabels[i], v -> {
                runSvc(s -> s.setControlModeUser(mode));
                updateControlModeButtons(mode);
            });
            ctrlModeButtons[i] = cb;
            ctrlRow.addView(cb, weightLp());
        }
        cardCtrl.addView(ctrlRow);

        ctrlModeHintView = new TextView(this);
        ctrlModeHintView.setTextColor(TEXT_LO);
        ctrlModeHintView.setTextSize(11);
        ctrlModeHintView.setPadding(dp(4), dp(4), dp(4), dp(4));
        cardCtrl.addView(ctrlModeHintView);

        // Per-mode dynamic action panels (matches VR HUD per-mode actions!)
        ctrlPanelGaze = new LinearLayout(this);
        ctrlPanelGaze.setOrientation(LinearLayout.VERTICAL);
        LinearLayout gazeRow = row();
        gazeRow.addView(btn("◎ 视角居中", v -> {
            runSvc(VrHostService::recenterView);
            toast("视角已居中");
        }), weightLp());
        btnGazeScreenInteract = btn(p.screenInteract ? "画面可点: 自动隐" : "画面可点: 仅菜单", v -> {
            VrHostService s = VrHostService.getInstance();
            boolean next = (s != null) ? !s.screenInteract : !HomePrefs.load(this).screenInteract;
            if (s != null) s.setScreenInteractEnabled(next);
            else HomePrefs.saveScreenInteract(this, next);
            updateGazeScreenInteractButton(next);
            toast(next ? "画面可点已开启（凝视 2.5 秒自动隐藏）" : "画面可点已关闭（仅菜单响应，纯净观影）");
        });
        btnGazeScreenInteract.setTextSize(11);
        updateGazeScreenInteractButton(p.screenInteract);
        gazeRow.addView(btnGazeScreenInteract, weightLp());
        gazeRow.addView(btn("📖 说明", v -> showControlModeGuideDialog(VrEngineNative.CTRL_GAZE)), weightLp());
        ctrlPanelGaze.addView(gazeRow);
        cardCtrl.addView(ctrlPanelGaze);

        ctrlPanelCf20 = new LinearLayout(this);
        ctrlPanelCf20.setOrientation(LinearLayout.VERTICAL);
        cf20StatusView = new TextView(this);
        cf20StatusView.setTextColor(0xff7af5d8);
        cf20StatusView.setTextSize(11);
        cf20StatusView.setPadding(dp(4), dp(2), dp(4), dp(4));
        cf20StatusView.setText("CF20 状态：" + (VrHostService.getInstance() != null
            ? VrHostService.getInstance().getCf20SummaryText()
            : (p.cf20Address.isEmpty() ? "未配对（点扫描选择 CF20）" : ("已记忆 " + Cf20BleDriver.shortMac(p.cf20Address)))));
        ctrlPanelCf20.addView(cf20StatusView);

        LinearLayout cf20Row = row();
        cf20Row.addView(btn("扫描配对", v -> startCf20ScanFlow()), weightLp());
        cf20Row.addView(btn("回正射线", v -> runSvc(VrHostService::recenterCf20)), weightLp());
        cf20Row.addView(btn("重连/断开", v -> runSvc(s -> {
            if (s.getCf20Driver() != null && s.getCf20Driver().isConnected()) {
                s.disconnectCf20();
                toast("已断开 CF20");
            } else {
                s.reconnectCf20();
            }
        })), weightLp());
        cf20Row.addView(btn("📖 说明", v -> showControlModeGuideDialog(VrEngineNative.CTRL_CF20)), weightLp());
        ctrlPanelCf20.addView(cf20Row);
        cardCtrl.addView(ctrlPanelCf20);

        ctrlPanelGesture = new LinearLayout(this);
        ctrlPanelGesture.setOrientation(LinearLayout.VERTICAL);
        gestureStatusView = new TextView(this);
        gestureStatusView.setTextColor(0xff7af5d8);
        gestureStatusView.setTextSize(11);
        gestureStatusView.setPadding(dp(4), dp(2), dp(4), dp(4));
        gestureStatusView.setText("手势状态：" + (VrHostService.getInstance() != null
            ? VrHostService.getInstance().getGestureSummaryText()
            : "等待 PULSAR 启动手势（物理手柄已互斥断开）"));
        ctrlPanelGesture.addView(gestureStatusView);

        LinearLayout gestRow = row();
        gestRow.addView(btn("打开 PULSAR", v -> {
            PulsarPoseClient.LaunchResult res = PulsarPoseClient.launchPulsarBridgeDetailed(this);
            toast(res.opened ? "已打开 PULSAR，请在首页点「启动手势」" : res.userMessage);
        }), weightLp());
        gestRow.addView(btn("◎ 视角居中", v -> {
            runSvc(VrHostService::recenterView);
            toast("视角与手部原点已居中");
        }), weightLp());
        gestRow.addView(btn("📖 说明", v -> showControlModeGuideDialog(VrEngineNative.CTRL_GESTURE)), weightLp());
        ctrlPanelGesture.addView(gestRow);
        cardCtrl.addView(ctrlPanelGesture);

        ctrlPanel6Dof = new LinearLayout(this);
        ctrlPanel6Dof.setOrientation(LinearLayout.VERTICAL);
        LinearLayout dofRow = row();
        dofRow.addView(btn("打开 PULSAR", v -> {
            PulsarPoseClient.LaunchResult res = PulsarPoseClient.launchPulsarBridgeDetailed(this);
            toast(res.userMessage);
        }), weightLp());
        btnDofRequirePulsar = btn(p.requirePulsar ? "仅PULSAR: 开" : "自动3DoF兜底", v -> {
            runSvc(s -> {
                s.requirePulsar = !s.requirePulsar;
                s.saveSettings();
                updateDofRequirePulsarButton(s.requirePulsar);
                if (cbRequirePulsar != null) {
                    syncingUi = true;
                    cbRequirePulsar.setChecked(s.requirePulsar);
                    syncingUi = false;
                }
                toast(s.requirePulsar ? "已开启严格依赖 PULSAR 6DoF" : "已开启无 6DoF 时自动回落 CV10 3DoF");
            });
        });
        btnDofRequirePulsar.setTextSize(11);
        updateDofRequirePulsarButton(p.requirePulsar);
        dofRow.addView(btnDofRequirePulsar, weightLp());
        dofRow.addView(btn("◎ 居中", v -> {
            runSvc(VrHostService::recenterView);
            toast("6DoF 空间原点已居中");
        }), weightLp());
        dofRow.addView(btn("📖 说明", v -> showControlModeGuideDialog(VrEngineNative.CTRL_6DOF_DUAL)), weightLp());
        ctrlPanel6Dof.addView(dofRow);
        cardCtrl.addView(ctrlPanel6Dof);

        updateControlModeButtons(p.controlMode);
        box.addView(cardCtrl);

        // =====================================================================
        // Card 3: One-Time Setup & Permissions
        // =====================================================================
        LinearLayout cardAuth = card("首次授权与权限", "首次插眼镜点一次即可，绿勾代表已就绪");
        authHeaderBadge = new TextView(this);
        authHeaderBadge.setTextSize(11);
        authHeaderBadge.setTypeface(Typeface.DEFAULT_BOLD);
        authHeaderBadge.setPadding(dp(8), dp(3), dp(8), dp(3));
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.setMargins(dp(2), 0, 0, dp(6));
        cardAuth.addView(authHeaderBadge, bLp);

        LinearLayout authRow = row();
        authUsbBtn = btn("授权 CV10 USB", v -> requestUsbAndCamera());
        authAccBtn = btn("无障碍/悬浮窗", v -> openSystemPermissions());
        authRow.addView(authUsbBtn, weightLp());
        authRow.addView(authAccBtn, weightLp());
        cardAuth.addView(authRow);

        TextView authTip = new TextView(this);
        authTip.setText("USB 授权：3DoF 必点 · 无障碍：仅隔空点抖音/返回需要");
        authTip.setTextColor(TEXT_LO);
        authTip.setTextSize(11);
        authTip.setPadding(dp(4), dp(4), dp(4), 0);
        cardAuth.addView(authTip);
        box.addView(cardAuth);

        // =====================================================================
        // Card 4: Spatial Screen & Optics (auto-saved)
        // =====================================================================
        LinearLayout cardScreen = card("屏幕尺寸与光学（自动记忆）", "调到舒适尺寸与瞳距，下次自动恢复");
        slWidth = slider("屏幕大小 (1.2–10.0 m)", 12, 100, Math.round(p.screenWidth * 10f),
            v -> String.format(java.util.Locale.ROOT, "%.1f m", v / 10f),
            val -> runSvc(s -> s.setScreenWidth(val / 10f)));
        slDist = slider("屏幕距离 (1.2–10.0 m)", 12, 100, Math.round(p.screenDistance * 10f),
            v -> String.format(java.util.Locale.ROOT, "%.1f m", v / 10f),
            val -> runSvc(s -> s.setScreenDistance(val / 10f)));
        slCurve = slider("屏幕曲率 (0–80%)", 0, 80, Math.round(p.screenCurvature * 100f),
            v -> v + "%",
            val -> runSvc(s -> s.setScreenCurvature(val / 100f)));
        slPitch = slider("躺卧仰角 (-15°..+75°)", 0, 90, Math.round(p.screenPitchDeg) + 15,
            v -> ((v - 15) >= 0 ? "+" : "") + (v - 15) + "°",
            val -> runSvc(s -> { s.screenPitchDeg = val - 15f; s.saveSettings(); }));
        slIpd = slider("瞳距 IPD (55–80 mm)", 55, 80, Math.round(p.ipdMm),
            v -> v + " mm",
            val -> runSvc(s -> s.setIpdMm(val)));
        cardScreen.addView(slWidth.view);
        cardScreen.addView(slDist.view);
        cardScreen.addView(slCurve.view);
        cardScreen.addView(slPitch.view);
        cardScreen.addView(slIpd.view);

        LinearLayout habitRow = row();
        cbRollLock = check("水平防歪头", p.rollLock, c -> runSvc(s -> { s.rollLock = c; s.saveSettings(); }));
        cbDim = check("暗场背景", p.cinemaDim < 0.5f, c -> runSvc(s -> {
            s.setCinemaDimEnabled(c);
            updateCinemaDimButton(c);
        }));
        habitRow.addView(cbRollLock, weightLp());
        habitRow.addView(cbDim, weightLp());
        cardScreen.addView(habitRow);

        // Collapsible advanced optics & reset inside Card 4
        LinearLayout advOpticsBox = new LinearLayout(this);
        advOpticsBox.setOrientation(LinearLayout.VERTICAL);
        advOpticsBox.setVisibility(View.GONE);
        advOpticsBox.setPadding(0, dp(6), 0, 0);

        slShift = slider("合像中心微调 (-15..+15%)", 0, 30, Math.round(p.manualCenterShift * 100f) + 15,
            v -> ((v - 15) >= 0 ? "+" : "") + (v - 15) + "%",
            val -> runSvc(s -> { s.manualCenterShift = (val - 15) * 0.01f; s.saveSettings(); }));
        slSharp = slider("FSR 画面锐度 (0–100%)", 0, 100, Math.round(p.sharpness * 100f),
            v -> v == 0 ? "关闭" : (v + "%"),
            val -> runSvc(s -> s.setSharpness(val / 100f)));
        slPredict = slider("3DoF 预测延迟补偿 (0–32 ms)", 0, 32, Math.round(p.predictLeadMs),
            v -> v + " ms",
            val -> runSvc(s -> { s.predictLeadMs = val; s.saveSettings(); }));
        advOpticsBox.addView(slShift.view);
        advOpticsBox.addView(slSharp.view);
        TextView upscaleLabel = new TextView(this);
        upscaleLabel.setText("直采超分重建算法（互斥切换 · 支持同帧盲测）");
        upscaleLabel.setTextColor(TEXT_LO);
        upscaleLabel.setTextSize(12);
        upscaleLabel.setPadding(0, dp(6), 0, dp(4));
        advOpticsBox.addView(upscaleLabel);
        LinearLayout upscaleRow = row();
        String[] upscaleNames = {"FSR 1.0", "SGSR 1.0", "局部轻AI", "关闭"};
        for (int i = 0; i < upscaleButtons.length; i++) {
            final int mode = i;
            upscaleButtons[i] = btn(upscaleNames[i], v -> {
                VrHostService service = VrHostService.getInstance();
                if (service == null) HomePrefs.saveUpscaleMode(this, mode);
                else service.setUpscaleMode(mode);
                updateUpscaleButtons(mode);
            });
            upscaleButtons[i].setTextSize(11);
            upscaleRow.addView(upscaleButtons[i], weightLp());
        }
        advOpticsBox.addView(upscaleRow);
        updateUpscaleButtons(p.upscaleMode);
        cbHardwareMipmap = check("抗闪烁 Mipmap（线性光 2×AF · 投屏 / 影院）", p.hardwareMipmap, enabled -> {
            VrHostService service = VrHostService.getInstance();
            if (service == null) HomePrefs.saveHardwareMipmap(this, enabled);
            else service.setHardwareMipmap(enabled);
        });
        advOpticsBox.addView(cbHardwareMipmap);
        advOpticsBox.addView(slPredict.view);

        LinearLayout advCheckRow = row();
        cbDist = check("CV10 畸变校正", p.enableDistortion, c -> runSvc(s -> s.setDistortionEnabled(c)));
        cbStab = check("3DoF 预测防抖", p.stabilization, c -> runSvc(s -> { s.stabilizationEnabled = c; s.saveSettings(); }));
        advCheckRow.addView(cbDist, weightLp());
        advCheckRow.addView(cbStab, weightLp());
        advOpticsBox.addView(advCheckRow);

        LinearLayout resetRow = row();
        resetRow.addView(btn("↺ 恢复默认空间与光学参数", v -> confirmResetDefaults()), weightLp());
        advOpticsBox.addView(resetRow);

        Button advOpticsToggle = subtleToggleBtn("▸ 高级光学微调与恢复默认（合像 / 锐度 / 超分 / 预测 / 重置）", advOpticsBox);
        cardScreen.addView(advOpticsToggle);
        cardScreen.addView(advOpticsBox);
        box.addView(cardScreen);

        // =====================================================================
        // Card 5: Collapsible Advanced Hardware / 6DoF / Preview Tools
        // =====================================================================
        LinearLayout cardAdv = card("进阶外设与预览", "日常观影无需操作");
        LinearLayout advHwBox = new LinearLayout(this);
        advHwBox.setOrientation(LinearLayout.VERTICAL);
        advHwBox.setVisibility(View.GONE);
        advHwBox.setPadding(0, dp(4), 0, 0);

        LinearLayout utilRow = row();
        utilRow.addView(btn("切换 CV10 90Hz 模式", v -> runSvc(s -> { s.setRefreshMode(true); toast("已发送 CV10 90Hz 指令"); })), weightLp());
        utilRow.addView(btn("无眼镜单屏 VR 预览", v -> togglePreview()), weightLp());
        advHwBox.addView(utilRow);

        LinearLayout sixDofRow = row();
        sixDofRow.addView(btn("打开 PULSAR（前台启动 6DoF）", v -> {
            PulsarPoseClient.LaunchResult res = PulsarPoseClient.launchPulsarBridgeDetailed(this);
            toast(res.userMessage);
        }), weightLp());
        advHwBox.addView(sixDofRow);

        cbRequirePulsar = check("严格依赖 PULSAR 6DoF（无套件请勿勾选）", p.requirePulsar,
            c -> runSvc(s -> {
                s.requirePulsar = c;
                s.saveSettings();
                updateDofRequirePulsarButton(c);
            }));
        advHwBox.addView(cbRequirePulsar);

        Button advHwToggle = subtleToggleBtn("▸ 90Hz 切屏 / 单屏预览 / PULSAR 6DoF 联动", advHwBox);
        cardAdv.addView(advHwToggle);
        cardAdv.addView(advHwBox);
        box.addView(cardAdv);

        updateAuthBadges();
        sv.addView(box);
        return sv;
    }

    // -------------------------------------------------------------------------
    // Tab 1: Screen Cast Live 3D Switcher + Phone App Wall
    // -------------------------------------------------------------------------
    private View buildAppWallTab() {
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setPadding(0, dp(8), 0, dp(8));

        HomePrefs p = HomePrefs.load(this);

        // Row 1: Compact cast, theater mode & ultra-dim power-save control bar
        LinearLayout top = row();
        btnPhoneCastToggle = primaryBtn("▶ 开启投屏", v -> togglePhoneProjectionFromUi());
        btnPhoneTheater = btn("🎬 投屏巨幕", v -> {
            runSvc(s -> {
                s.togglePhoneTheaterMode();
                uiHandler.post(() -> updatePhoneTheaterButton(s.phoneTheaterMode));
            });
        });
        updatePhoneTheaterButton(p.phoneTheaterMode);
        btnPhoneScreenDim = btn("🌙 极暗省电", v -> {
            if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
                toast("请先授权「悬浮窗」权限以开启极暗省电");
                openSystemPermissions();
                return;
            }
            runSvc(VrHostService::togglePhoneScreenDim);
        });
        top.addView(btnPhoneCastToggle, weightLp());
        top.addView(btnPhoneTheater, weightLp());
        top.addView(btnPhoneScreenDim, weightLp());
        outer.addView(top);

        // Card A: video2webxr-style two-axis Projection (Flat / 180° / Fisheye 180° / 360° / 360° EAC) + Stereo Layout
        LinearLayout card3d = card("投影与 3D 切换", "B 站 VR180 请先关闭网页全景模式，横屏全屏显示左右两幅原画");
        String[] projNames = {"平面", "VR180", "鱼眼180°", "VR360", "EAC 360°"};
        String[] layoutNames = {"2D 单眼", "左右 3D (SBS)", "上下 3D (OU)"};
        LinearLayout p3dRow1 = row(), p3dRow2 = row();
        for (int i = 0; i < projNames.length; i++) {
            final int proj = i;
            Button pb = btn(projNames[i], v -> {
                runSvc(s -> {
                    s.selectProjection(true, proj);
                    updatePhone3dButtons(s.phoneStereoMode);
                });
            });
            pb.setTextSize(11);
            phoneProjButtons[i] = pb;
            p3dRow1.addView(pb, weightLp());
        }
        for (int i = 0; i < 3; i++) {
            final int layout = i;
            Button lb = btn(layoutNames[i], v -> {
                runSvc(s -> {
                    s.selectLayout(true, layout);
                    updatePhone3dButtons(s.phoneStereoMode);
                });
            });
            phoneLayoutButtons[i] = lb;
            p3dRow2.addView(lb, weightLp());
        }
        card3d.addView(subLabel("投影方式"));
        card3d.addView(p3dRow1);
        card3d.addView(subLabel("片源排列"));
        card3d.addView(p3dRow2);

        phone3dExtraBox = new LinearLayout(this);
        phone3dExtraBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout p3dOpts = row();
        cbPhoneCrop169 = check("16:9 去黑边", p.phoneCrop169, c -> runSvc(s -> { s.phoneCrop169 = c; s.saveSettings(); }));
        cbPhoneSwapEyes = check("左右眼互换", p.phoneSwapEyes, c -> runSvc(s -> { s.phoneSwapEyes = c; s.saveSettings(); }));
        cbPhoneFull3d = check("全宽/全高", false, c -> {
            if (syncingUi) return;
            int curProj = VrEngineNative.projectionOf(currentPhoneStereoUi);
            int curLayout = VrEngineNative.layoutOf(currentPhoneStereoUi);
            int nextMode = VrEngineNative.combineStereoMode(curProj, curLayout, c);
            runSvc(s -> s.setPhoneStereoMode(nextMode));
            updatePhone3dButtons(nextMode);
        });
        p3dOpts.addView(cbPhoneCrop169, weightLp());
        p3dOpts.addView(cbPhoneSwapEyes, weightLp());
        p3dOpts.addView(cbPhoneFull3d, weightLp());
        phone3dExtraBox.addView(p3dOpts);
        TextView p3dTip = new TextView(this);
        p3dTip.setText("左右矩形选 VR180 ＋ 左右 3D，双圆选鱼眼 180° ＋ 左右 3D。人物偏离正前方时请回中。");
        p3dTip.setTextColor(0xfff5b842);
        p3dTip.setTextSize(11);
        p3dTip.setPadding(dp(4), dp(2), dp(4), dp(2));
        phone3dExtraBox.addView(p3dTip);
        card3d.addView(phone3dExtraBox);
        updatePhone3dButtons(VrEngineNative.STEREO_2D);
        outer.addView(card3d);

        // App Launcher Wall (search + quick filter pills + spacious scrollable list)
        appSearchEdit = new EditText(this);
        appSearchEdit.setHint("搜索手机 App 或 [VR] 沉浸应用（如 Thru3D / Wolvic / 抖音）...");
        appSearchEdit.setTextColor(TEXT_HI);
        appSearchEdit.setHintTextColor(TEXT_LO);
        appSearchEdit.setTextSize(12);
        appSearchEdit.setSingleLine(true);
        appSearchEdit.setBackground(pillBg(0xff0d1524, BTN_STROKE, 8));
        appSearchEdit.setPadding(dp(10), dp(7), dp(10), dp(7));
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sLp.setMargins(dp(2), dp(4), dp(2), dp(4));
        outer.addView(appSearchEdit, sLp);
        appSearchEdit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                renderAppWallList(s != null ? s.toString() : "");
            }
            @Override public void afterTextChanged(Editable s) {}
        });

        LinearLayout filterRow = row();
        String[] filterLabels = {"全部", "🥽 VR 沉浸", "🎬 常用影音"};
        for (int i = 0; i < 3; i++) {
            final int fm = i;
            Button fb = btn(filterLabels[i], v -> {
                appWallFilterMode = fm;
                updateAppFilterButtons();
                renderAppWallList(appSearchEdit != null ? appSearchEdit.getText().toString() : "");
            });
            appFilterButtons[i] = fb;
            filterRow.addView(fb, weightLp());
        }
        updateAppFilterButtons();
        outer.addView(filterRow);

        ScrollView sv = new ScrollView(this);
        appWallListBox = new LinearLayout(this);
        appWallListBox.setOrientation(LinearLayout.VERTICAL);
        TextView loadingTv = new TextView(this);
        loadingTv.setText("正在后台扫描已安装的普通应用与 OpenXR 沉浸 VR 应用...");
        loadingTv.setTextColor(TEXT_LO);
        loadingTv.setTextSize(12);
        loadingTv.setPadding(dp(8), dp(12), dp(8), dp(12));
        appWallListBox.addView(loadingTv);
        sv.addView(appWallListBox);
        outer.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        loadAppWallAsync();
        return outer;
    }

    private void loadAppWallAsync() {
        new Thread(() -> {
            PackageManager pm = getPackageManager();
            String selfPkg = getPackageName();
            Set<String> runtimePkgs = new HashSet<>();
            for (String action : new String[]{
                    "org.khronos.openxr.OpenXRRuntimeService",
                    "org.khronos.openxr.OpenXRBrokerService"}) {
                try {
                    List<ResolveInfo> svcs = pm.queryIntentServices(new Intent(action), 0);
                    for (ResolveInfo ri : svcs) {
                        if (ri.serviceInfo != null) runtimePkgs.add(ri.serviceInfo.packageName);
                    }
                } catch (Throwable ignored) {}
            }

            Map<String, AppEntry> byComponent = new LinkedHashMap<>();
            java.util.Set<String> immersivePkgs = new java.util.HashSet<>();
            // 1. Discover native immersive VR HMD entries (OpenXR IMMERSIVE_HMD & legacy VR)
            for (String vrCat : new String[]{CAT_IMMERSIVE_HMD, CAT_OCULUS_VR}) {
                try {
                    Intent vrQuery = new Intent(Intent.ACTION_MAIN, null);
                    vrQuery.addCategory(vrCat);
                    List<ResolveInfo> vrApps = pm.queryIntentActivities(vrQuery, 0);
                    for (ResolveInfo ri : vrApps) {
                        if (ri.activityInfo == null) continue;
                        String pkg = ri.activityInfo.packageName;
                        if (selfPkg.equals(pkg)) continue;
                        ComponentName cn = new ComponentName(pkg, ri.activityInfo.name);
                        String key = cn.flattenToShortString();
                        immersivePkgs.add(pkg);
                        if (!byComponent.containsKey(key)) {
                            CharSequence cs = ri.loadLabel(pm);
                            String label = cs != null ? cs.toString().trim() : pkg;
                            byComponent.put(key, new AppEntry(cn, pkg, label, true, vrCat));
                        }
                    }
                } catch (Throwable ignored) {}
            }

            // 2. Discover normal launcher apps (skip runtime services & deduplicate packages that already have a VR entry)
            Intent query = new Intent(Intent.ACTION_MAIN, null);
            query.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> apps = pm.queryIntentActivities(query, 0);
            for (ResolveInfo ri : apps) {
                if (ri.activityInfo == null) continue;
                String pkg = ri.activityInfo.packageName;
                if (selfPkg.equals(pkg) || runtimePkgs.contains(pkg) || immersivePkgs.contains(pkg)) continue;
                ComponentName cn = new ComponentName(pkg, ri.activityInfo.name);
                String key = cn.flattenToShortString();
                if (!byComponent.containsKey(key)) {
                    boolean isXr = false;
                    String pkgLow = pkg.toLowerCase(Locale.ROOT);
                    if (pkgLow.contains("wolvic") || pkgLow.contains("openxr")) {
                        isXr = true;
                    } else {
                        try {
                            android.content.pm.PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_CONFIGURATIONS);
                            if (pi != null && pi.reqFeatures != null) {
                                for (android.content.pm.FeatureInfo fi : pi.reqFeatures) {
                                    if (fi != null && "android.hardware.vr.headtracking".equals(fi.name)) {
                                        isXr = true;
                                        break;
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                    if (isXr) immersivePkgs.add(pkg);
                    CharSequence cs = ri.loadLabel(pm);
                    String label = cs != null ? cs.toString().trim() : pkg;
                    byComponent.put(key, new AppEntry(cn, pkg, label, isXr, null));
                }
            }

            List<AppEntry> sorted = new ArrayList<>(byComponent.values());
            String[] priority = {"com.google.android.youtube", "tv.danmaku.bilibilihd", "tv.danmaku.bili",
                                 "com.ss.android.ugc.aweme", "com.tencent.mm",
                                 "com.xingin.xhs", "com.qiyi.video", "com.youku.phone", "com.android.chrome"};
            Collections.sort(sorted, (a, b) -> {
                if (a.immersiveVr != b.immersiveVr) return a.immersiveVr ? -1 : 1;
                int pa = rankOf(a.pkg, priority);
                int pb = rankOf(b.pkg, priority);
                if (pa != pb) return Integer.compare(pa, pb);
                return a.label.compareToIgnoreCase(b.label);
            });

            runOnUiThread(() -> {
                allAppEntries.clear();
                allAppEntries.addAll(sorted);
                String q = appSearchEdit != null ? appSearchEdit.getText().toString() : "";
                renderAppWallList(q);
            });
        }, "AppWallScan").start();
    }

    private void updateAppFilterButtons() {
        for (int i = 0; i < appFilterButtons.length; i++) {
            Button b = appFilterButtons[i];
            if (b == null) continue;
            boolean sel = (i == appWallFilterMode);
            b.setTextColor(sel ? BG_DARK : TEXT_HI);
            b.setBackground(pillBg(sel ? ACCENT : BTN_BG, sel ? ACCENT : BTN_STROKE, 10));
        }
    }

    private static boolean isCommonMediaApp(AppEntry e) {
        if (e == null || e.pkg == null) return false;
        String p = e.pkg.toLowerCase(Locale.ROOT);
        return p.contains("youtube") || p.contains("bili") || p.contains("aweme")
            || p.contains("xhs") || p.contains("gifmaker") || p.contains("qiyi")
            || p.contains("youku") || p.contains("qqlive") || p.contains("mgtv")
            || p.contains("netflix") || p.contains("disney") || p.contains("plex")
            || p.contains("kodi") || p.contains("vlc") || p.contains("mxtech")
            || p.contains("nova") || p.contains("chrome") || p.contains("firefox")
            || p.contains("emqx") || p.contains("edge") || p.contains("tencent.mm")
            || p.contains("quark") || p.contains("ucmobile");
    }

    private void renderAppWallList(String filterRaw) {
        if (appWallListBox == null) return;
        appWallListBox.removeAllViews();
        String q = filterRaw != null ? filterRaw.trim().toLowerCase(Locale.ROOT) : "";
        LinearLayout currentRow = null;
        int shown = 0;
        for (AppEntry entry : allAppEntries) {
            if (appWallFilterMode == 1 && !entry.immersiveVr) continue;
            if (appWallFilterMode == 2 && !isCommonMediaApp(entry)) continue;
            if (!q.isEmpty()) {
                boolean match = entry.label.toLowerCase(Locale.ROOT).contains(q)
                    || entry.pkg.toLowerCase(Locale.ROOT).contains(q)
                    || (entry.immersiveVr && ("vr".equals(q) || "openxr".equals(q)));
                if (!match) continue;
            }
            if (shown % 2 == 0) {
                currentRow = row();
                appWallListBox.addView(currentRow);
            }
            String caption = entry.immersiveVr ? ("🥽 [VR] " + entry.label) : entry.label;
            Button b = btn(caption, v -> launchAppEntry(entry));
            if (entry.immersiveVr) {
                b.setTextColor(0xff7af5d8);
                b.setBackground(pillBg(OK_BG, OK_STROKE, 10));
            }
            currentRow.addView(b, weightLp());
            shown++;
        }
        if (shown == 0) {
            TextView empty = new TextView(this);
            empty.setText(allAppEntries.isEmpty() ? "未找到可启动应用" : "无匹配结果，请换个关键词");
            empty.setTextColor(TEXT_LO);
            empty.setTextSize(12);
            empty.setPadding(dp(8), dp(12), dp(8), dp(12));
            appWallListBox.addView(empty);
        }
    }

    private void launchAppEntry(AppEntry entry) {
        if (entry.immersiveVr) {
            if (previewActive) {
                togglePreview();
            }
            // Safely release CV10 Presentation, USB HID, CF20 BLE, PULSAR UDP & audio BEFORE starting OpenXR/VR app!
            VrHostService svc = VrHostService.getInstance();
            if (svc != null) svc.suspendForImmersiveApp(entry.label);
            toast("正在释放眼镜与遥控器，即将启动: " + entry.label);
            // Allow 250ms for WindowManager, USB HID, and BLE GATT teardown to settle
            uiHandler.postDelayed(() -> {
                try {
                    Intent launch = new Intent(Intent.ACTION_MAIN);
                    if (entry.vrCategory != null) launch.addCategory(entry.vrCategory);
                    launch.setComponent(entry.component);
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(launch);
                    toast("已让出眼镜与遥控器并启动: " + entry.label);
                } catch (Throwable t1) {
                    try {
                        Intent fallback = new Intent(Intent.ACTION_MAIN);
                        fallback.setComponent(entry.component);
                        fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(fallback);
                        toast("已让出眼镜与遥控器并启动: " + entry.label);
                    } catch (Throwable t2) {
                        if (svc != null) svc.resumeFromImmersiveApp();
                        DebugLogger.log("HANDOFF", "Immersive launch failed (" + entry.component + "): " + t2);
                        toast("启动沉浸应用失败，已恢复 VR Home: " + t2.getMessage());
                    }
                }
            }, 250L);
            return;
        }
        // Regular 2D phone app: keep Home rendering alive and cast into SpatialWindow[0] (auto orientation!)
        try {
            Intent launch = new Intent(Intent.ACTION_MAIN);
            launch.addCategory(Intent.CATEGORY_LAUNCHER);
            launch.setComponent(entry.component);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(launch);
            toast("已打开 " + entry.label);
        } catch (Throwable t) {
            Intent fallback = getPackageManager().getLaunchIntentForPackage(entry.pkg);
            if (fallback != null) {
                fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(fallback);
                toast("已打开 " + entry.label);
            } else {
                toast("无法启动 " + entry.label);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Tab 2: 3D Local Cinema & LAN PC Desktop
    // -------------------------------------------------------------------------
    private View buildCinemaPcTab() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(8), 0, dp(16));

        HomePrefs p = HomePrefs.load(this);

        LinearLayout cardCinema = card("3D 影院播控", "自动识别 3D 排列与外挂字幕；眼镜内「3D影院 → 选片」可直接选本地/局域网/云盘视频");
        cinemaProgressView = new TextView(this);
        cinemaProgressView.setText("待机 · 可选择本地视频、云盘或局域网片源开始观影");
        cinemaProgressView.setTextColor(ACCENT);
        cinemaProgressView.setTextSize(11);
        cinemaProgressView.setPadding(dp(4), 0, dp(4), dp(2));
        cardCinema.addView(cinemaProgressView);

        cinemaSeekBar = new SeekBar(this);
        cinemaSeekBar.setMax(1000);
        cinemaSeekBar.setProgress(0);
        cinemaSeekBar.setEnabled(false);
        cinemaSeekBar.setPadding(dp(4), dp(2), dp(4), dp(6));
        cinemaSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (!fromUser) return;
                VrHostService svc = VrHostService.getInstance();
                if (svc == null) return;
                int dur = svc.getCinemaPlayer().getDurationMs();
                if (dur > 0 && cinemaProgressView != null) {
                    int target = (int) ((long) dur * progress / 1000L);
                    cinemaProgressView.setText("定位到 " + CinemaPlayer.formatTimeMs(target)
                        + " / " + CinemaPlayer.formatTimeMs(dur));
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { userDraggingCinemaSeek = true; }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                userDraggingCinemaSeek = false;
                VrHostService svc = VrHostService.getInstance();
                if (svc == null) return;
                int dur = svc.getCinemaPlayer().getDurationMs();
                if (dur > 0) {
                    svc.getCinemaPlayer().seekToFraction(sb.getProgress() / 1000f);
                }
            }
        });
        cardCinema.addView(cinemaSeekBar);

        cinemaControlsUi = new CinemaControlsUi(this, () -> openPicker(REQ_SUBTITLE_FILE, "*/*"));

        // Row 1: Quick Local Picker + Playback History + Exit Cinema
        LinearLayout cRow1 = row();
        cRow1.addView(primaryBtn("📂 选本地片", v -> {
            ensureVideoReadPermissionIfNeeded();
            openPicker(REQ_CINEMA_FILE, "video/*");
        }), weightLp());
        cRow1.addView(btn("📜 播放历史", v -> cinemaControlsUi.openHistoryDialog()), weightLp());
        cRow1.addView(btn("⏹ 退出影院", v -> runSvc(VrHostService::stopCinema)), weightLp());
        cardCinema.addView(cRow1);

        // Row 2: Compact 5-button Transport Bar
        LinearLayout cRow2 = row();
        Button bPrev = btn("⏮ 上集", v -> runSvc(VrHostService::cinemaPlayPrev));
        Button bRw   = btn("⏪ -15s", v -> runSvc(s -> s.getCinemaPlayer().seekDeltaMs(-15000)));
        Button bPp   = btn("⏯ 播/停", v -> runSvc(s -> s.getCinemaPlayer().togglePlayPause()));
        Button bFf   = btn("⏩ +15s", v -> runSvc(s -> s.getCinemaPlayer().seekDeltaMs(15000)));
        Button bNext = btn("⏭ 下集", v -> runSvc(VrHostService::cinemaPlayNext));
        bPrev.setTextSize(11); bRw.setTextSize(11); bPp.setTextSize(11); bFf.setTextSize(11); bNext.setTextSize(11);
        cRow2.addView(bPrev, weightLp());
        cRow2.addView(bRw, weightLp());
        cRow2.addView(bPp, weightLp());
        cRow2.addView(bFf, weightLp());
        cRow2.addView(bNext, weightLp());
        cardCinema.addView(cRow2);

        // Row 3: Compact Core Cinema Bar (Speed, Loop, Audio Track, Subtitle Pro Dialog, Media Info)
        cinemaControlsUi.appendCompactPrimaryControls(cardCinema);

        // Row 4: HUD-Parity Quick Cinema Bar (Dark Room, Recenter, Volume - / +)
        LinearLayout cRow4 = row();
        btnCinemaDim = btn(p.cinemaDim < 0.5f ? "暗场: 开" : "暗场: 关", v -> runSvc(s -> {
            boolean next = !(s.cinemaDim < 0.5f);
            s.setCinemaDimEnabled(next);
            updateCinemaDimButton(next);
            if (cbDim != null) {
                syncingUi = true;
                cbDim.setChecked(next);
                syncingUi = false;
            }
        }));
        btnCinemaDim.setTextSize(11);
        updateCinemaDimButton(p.cinemaDim < 0.5f);
        Button bCinRec = btn("◎ 居中", v -> {
            runSvc(VrHostService::recenterView);
            toast("影院视角已居中");
        });
        Button bVolM = btn("🔉 音量-", v -> runSvc(s -> {
            int pct = s.adjustMediaVolume(-1);
            toast("媒体音量: " + pct + "%");
        }));
        Button bVolP = btn("🔊 音量+", v -> runSvc(s -> {
            int pct = s.adjustMediaVolume(1);
            toast("媒体音量: " + pct + "%");
        }));
        bCinRec.setTextSize(11); bVolM.setTextSize(11); bVolP.setTextSize(11);
        cRow4.addView(btnCinemaDim, weightLp());
        cRow4.addView(bCinRec, weightLp());
        cRow4.addView(bVolM, weightLp());
        cRow4.addView(bVolP, weightLp());
        cardCinema.addView(cRow4);

        // Collapsible Advanced Drawer: 3D Format + Aspect/EQ/Sleep + libmpv Pro Engine
        LinearLayout advCinemaBox = new LinearLayout(this);
        advCinemaBox.setOrientation(LinearLayout.VERTICAL);
        advCinemaBox.setVisibility(View.GONE);
        advCinemaBox.setPadding(0, dp(4), 0, 0);

        String[] cProjNames = {"平面", "VR180", "鱼眼180°", "VR360", "EAC 360°"};
        String[] cLayoutNames = {"2D 单眼", "左右 3D (SBS)", "上下 3D (OU)"};
        LinearLayout mRow1 = row(), mRow2 = row();
        for (int i = 0; i < cProjNames.length; i++) {
            final int proj = i;
            Button mb = btn(cProjNames[i], v -> {
                runSvc(s -> {
                    s.selectProjection(false, proj);
                    updateCinema3dButtons(s.cinemaStereoMode);
                });
            });
            mb.setTextSize(11);
            cinemaProjButtons[i] = mb;
            mRow1.addView(mb, weightLp());
        }
        for (int i = 0; i < 3; i++) {
            final int layout = i;
            Button mb = btn(cLayoutNames[i], v -> {
                runSvc(s -> {
                    s.selectLayout(false, layout);
                    updateCinema3dButtons(s.cinemaStereoMode);
                });
            });
            cinemaLayoutButtons[i] = mb;
            mRow2.addView(mb, weightLp());
        }
        advCinemaBox.addView(subLabel("投影方式"));
        advCinemaBox.addView(mRow1);
        advCinemaBox.addView(subLabel("片源排列 · 可手动更正识别结果"));
        advCinemaBox.addView(mRow2);
        LinearLayout cOptsRow = row();
        cbSwapEyes = check("左右眼互换", p.cinemaSwapEyes, c -> runSvc(s -> { s.cinemaSwapEyes = c; s.saveSettings(); }));
        cbCinemaFull3d = check("全宽/全高比例", VrEngineNative.isFullAspect3d(p.cinemaStereoMode), c -> {
            if (syncingUi) return;
            int curProj = VrEngineNative.projectionOf(currentCinemaStereoUi);
            int curLayout = VrEngineNative.layoutOf(currentCinemaStereoUi);
            int nextMode = VrEngineNative.combineStereoMode(curProj, curLayout, c);
            runSvc(s -> s.setCinemaStereoMode(nextMode));
            updateCinema3dButtons(nextMode);
        });
        cOptsRow.addView(cbSwapEyes, weightLp());
        cOptsRow.addView(cbCinemaFull3d, weightLp());
        advCinemaBox.addView(cOptsRow);
        updateCinema3dButtons(p.cinemaStereoMode);

        cinemaControlsUi.appendAdvancedControls(advCinemaBox);
        cardCinema.addView(subtleToggleBtn("▸ 展开 3D 格式 · 画面比例 · libmpv 解码引擎", advCinemaBox));
        cardCinema.addView(advCinemaBox);
        box.addView(cardCinema);

        // Cloud Drive Direct Play (APP handles login; VR HUD browses logged-in accounts directly!)
        cloudBrowserUi = new CloudBrowserUi(this, new CloudBrowserUi.HostCallback() {
            @Override
            public void onPlayCloudItem(CloudAccountConfig account, LanServerConfig.MediaItem item,
                                        List<LanServerConfig.MediaItem> siblings) {
                runSvc(s -> s.openCloudMediaItem(account, item, siblings));
                toast("正在打开 " + CloudAccountConfig.providerLabel(account.provider) + " · " + item.name);
            }

            @Override
            public void onLoadCloudSubtitle(CloudAccountConfig account, LanServerConfig.MediaItem subItem) {
                runSvc(s -> s.loadCloudSubtitleAsync(account, subItem));
            }
        });
        box.addView(cloudBrowserUi.buildCloudCard());

        // LAN Media Servers (SMB2/3, WebDAV/WebDAVS, DLNA/UPnP, FTP/FTPS) & Network Stream UI
        lanBrowserUi = new LanBrowserUi(this, new LanBrowserUi.HostCallback() {
            @Override
            public void onPlayLanItem(LanServerConfig server, LanServerConfig.MediaItem item,
                                      List<LanServerConfig.MediaItem> siblings) {
                runSvc(s -> s.openLanMediaItem(server, item, siblings));
                toast("正在打开 " + server.protocolLabel() + " · " + item.name);
            }

            @Override
            public void onLoadLanSubtitle(LanServerConfig server, LanServerConfig.MediaItem subItem) {
                runSvc(s -> s.loadLanSubtitleAsync(server, subItem));
            }

            @Override
            public void onPlayStreamUrl(String url) {
                runSvc(s -> s.openCinemaUrl(url));
                toast("正在连接网络视频流...");
            }
        });
        box.addView(lanBrowserUi.buildLanCard());

        // Collapsed card for LAN PC Desktop Stream (duplicate stream URL input removed — use "网络串流" above)
        LinearLayout cardRemote = card("局域网 PC 桌面串流", "将电脑桌面串流到 VR 巨幕（需电脑运行 pc_stream_server.py）");
        LinearLayout remoteBox = new LinearLayout(this);
        remoteBox.setOrientation(LinearLayout.VERTICAL);
        remoteBox.setVisibility(View.GONE);
        remoteBox.setPadding(0, dp(6), 0, 0);

        pcIpEdit = new EditText(this);
        pcIpEdit.setHint("电脑局域网 IP，例如 192.168.1.100");
        pcIpEdit.setText(p.savedPcHost);
        pcIpEdit.setTextColor(TEXT_HI);
        pcIpEdit.setHintTextColor(TEXT_LO);
        pcIpEdit.setBackground(pillBg(0xff0d1524, BTN_STROKE, 8));
        pcIpEdit.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams ipLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ipLp.setMargins(dp(2), dp(2), dp(2), dp(6));
        remoteBox.addView(pcIpEdit, ipLp);

        LinearLayout pRow = row();
        pRow.addView(btn("连接电脑桌面", v -> runSvc(s -> s.connectPcDesktop(pcIpEdit.getText().toString(), 19090))), weightLp());
        pRow.addView(btn("断开电脑", v -> runSvc(VrHostService::disconnectPcDesktop)), weightLp());
        remoteBox.addView(pRow);

        cardRemote.addView(subtleToggleBtn("▸ 展开 PC 桌面串流", remoteBox));
        cardRemote.addView(remoteBox);
        box.addView(cardRemote);

        sv.addView(box);
        return sv;
    }

    // -------------------------------------------------------------------------
    // Tab 3: Blind-Operation VR Touchpad + Douyin Quick Swipes
    // -------------------------------------------------------------------------
    private View buildTouchpadTab() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(8), 0, dp(8));

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.HORIZONTAL);

        TouchpadView pad = new TouchpadView(this, new TouchpadView.Listener() {
            @Override
            public void onAimDelta(float dYawDeg, float dPitchDeg) {
                ptrYaw = Math.max(-55f, Math.min(55f, ptrYaw + dYawDeg));
                ptrPitch = Math.max(-45f, Math.min(45f, ptrPitch + dPitchDeg));
                VrEngineNative.setPointerAngles(ptrYaw, ptrPitch);
                runSvc(VrHostService::moveHoveredPcCursor);
            }
            @Override
            public void onTap() {
                runSvc(VrHostService::clickHovered);
            }
        });
        mid.addView(pad, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 3f));

        // Quick vertical feed swipe controls (tailored for Douyin / short videos!)
        LinearLayout side = new LinearLayout(this);
        side.setOrientation(LinearLayout.VERTICAL);
        side.setPadding(dp(8), 0, 0, 0);
        side.addView(btn("↑\n上一条", v -> swipeFeed(false)), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        side.addView(btn("↓\n下一条\n(刷抖音)", v -> swipeFeed(true)), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.3f));
        side.addView(btn("射线回正", v -> { ptrYaw = 0; ptrPitch = 0; VrEngineNative.setPointerAngles(0, 0); }), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.8f));
        mid.addView(side, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        box.addView(mid, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout nav = row();
        nav.addView(btn("返回", v -> { VrAccessibilityService a = VrAccessibilityService.getInstance(); if (a != null) a.actionBack(); }), weightLp());
        nav.addView(btn("VR 菜单", v -> runSvc(VrHostService::toggleHud)), weightLp());
        nav.addView(btn("手机桌面", v -> { VrAccessibilityService a = VrAccessibilityService.getInstance(); if (a != null) a.actionHome(); }), weightLp());
        nav.addView(btn("视角回中", v -> runSvc(VrHostService::recenterView)), weightLp());
        box.addView(nav);
        return box;
    }

    // -------------------------------------------------------------------------
    // Tab 4: Off-by-default Debug Menu & Diagnostics Logger
    // -------------------------------------------------------------------------
    private View buildDebugTab() {
        DebugLogger.init(this);
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(8), 0, dp(16));

        LinearLayout cardLogs = card("调试日志与诊断快照", "默认关闭，零开销");
        debugEnableCheck = check("开启实时调试日志记录（写盘 + 3秒心跳）", DebugLogger.isEnabled(), on -> {
            VrHostService s = VrHostService.getInstance();
            DebugLogger.setEnabled(this, on, s != null ? s.getStatusSummary() : "");
            toast(on ? "已开启调试日志记录" : "已关闭调试日志记录");
            refreshDebugUi();
        });
        cardLogs.addView(debugEnableCheck);

        TextView pathInfo = new TextView(this);
        pathInfo.setText("ADB 读取路径（免 Root）：\nadb pull " + DebugLogger.getLogDirPath() + " .");
        pathInfo.setTextColor(ACCENT);
        pathInfo.setTextSize(11);
        pathInfo.setTypeface(Typeface.MONOSPACE);
        pathInfo.setTextIsSelectable(true);
        pathInfo.setBackground(pillBg(0xff0d1524, CARD_STROKE, 8));
        pathInfo.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams boxGap = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        boxGap.setMargins(0, dp(4), 0, dp(6));
        cardLogs.addView(pathInfo, boxGap);

        LinearLayout dRow1 = row();
        dRow1.addView(btn("⚑ 标记异常时刻", v -> {
            VrHostService s = VrHostService.getInstance();
            DebugLogger.markAnomaly(this, "手机端手动标记异常", s != null ? s.getStatusSummary() : "");
            debugEnableCheck.setChecked(DebugLogger.isEnabled());
            toast("已写入异常标记点");
            refreshDebugUi();
        }), weightLp());
        dRow1.addView(btn("📋 抓取完整诊断快照", v -> {
            toast("正在抓取 USB / 显示模式 / logcat...");
            new Thread(() -> {
                VrHostService s = VrHostService.getInstance();
                String path = DebugLogger.captureFullSnapshot(this, s != null ? s.getStatusSummary() : "");
                runOnUiThread(() -> {
                    toast("诊断快照已保存: " + new java.io.File(path).getName());
                    refreshDebugUi();
                });
            }, "ManualSnapshot").start();
        }), weightLp());
        cardLogs.addView(dRow1);

        LinearLayout dRow2 = row();
        dRow2.addView(btn("刷新日志预览", v -> refreshDebugUi()), weightLp());
        dRow2.addView(btn("清空全部日志", v -> {
            DebugLogger.clearLogs(this);
            toast("已清空调试日志");
            box.postDelayed(this::refreshDebugUi, 200);
        }), weightLp());
        cardLogs.addView(dRow2);
        box.addView(cardLogs);

        LinearLayout sampling = card("投屏与影院采样核查", "读取当前帧，不保存画面。外屏测试图仅用于镜内微距观察。");
        TextView sampleInfo = subLabel("播放时读取 OES 实际纹理和窗口配置尺寸。尺寸相同仍需核实面板映射。");
        sampleInfo.setTextIsSelectable(true);
        LinearLayout checks = row();
        checks.addView(btn("读取采样尺寸", v -> {
            VrHostService s = VrHostService.getInstance();
            if (s == null) { sampleInfo.setText("Home 服务未运行"); return; }
            sampleInfo.setText("正在读取当前帧…");
            s.inspectSampling(sampleInfo::setText);
        }), weightLp());
        checks.addView(btn("外屏像素测试图", v -> {
            VrHostService s = VrHostService.getInstance();
            if (s == null || !s.showPanelChart(true)) {
                toast("测试图需要运行中的 3200×1600 外屏");
                return;
            }
            panelChartDialog = new AlertDialog.Builder(this).setTitle("外屏像素测试图")
                    .setMessage("请分别拍摄左右眼中心的单像素条纹和红绿蓝白色块。关闭后恢复原画面。")
                    .setPositiveButton("关闭测试图", null).create();
            panelChartDialog.setOnDismissListener(d -> {
                s.showPanelChart(false);
                panelChartDialog = null;
            });
            panelChartDialog.show();
        }), weightLp());
        sampling.addView(checks);
        sampling.addView(sampleInfo);
        box.addView(sampling);

        LinearLayout cardModels = card("原厂 6DoF 手柄模型", "阶段 1 仅显示手柄");
        VrHostService curSvc = VrHostService.getInstance();
        cbCtrlModelPreview = check("开启静态预览台（对比左/右手柄及高亮扳机/侧键）",
            curSvc != null && curSvc.ctrlModelPreview, on -> {
                runSvc(s -> s.setControllerModelPreview(on, false));
                toast(on ? "已在空间前方显示原厂左/右手柄预览台" : "已关闭原厂手柄预览台");
                refreshDebugUi();
            });
        cardModels.addView(cbCtrlModelPreview);

        modelStatusView = new TextView(this);
        modelStatusView.setTextColor(ACCENT);
        modelStatusView.setTextSize(11);
        modelStatusView.setTypeface(Typeface.MONOSPACE);
        modelStatusView.setTextIsSelectable(true);
        modelStatusView.setBackground(pillBg(0xff0d1524, CARD_STROKE, 8));
        modelStatusView.setPadding(dp(10), dp(8), dp(10), dp(8));
        cardModels.addView(modelStatusView);
        box.addView(cardModels);

        LinearLayout cardFiles = card("日志文件与最近输出", "长按文本框可复制");
        cardFiles.addView(subLabel("已保存的日志文件："));
        debugFilesView = new TextView(this);
        debugFilesView.setTextColor(TEXT_LO);
        debugFilesView.setTextSize(11);
        debugFilesView.setTypeface(Typeface.MONOSPACE);
        debugFilesView.setTextIsSelectable(true);
        debugFilesView.setBackground(pillBg(0xff0d1524, CARD_STROKE, 8));
        debugFilesView.setPadding(dp(10), dp(8), dp(10), dp(8));
        cardFiles.addView(debugFilesView);

        cardFiles.addView(subLabel("最近日志内容："));
        debugLogView = new TextView(this);
        debugLogView.setTextColor(TEXT_HI);
        debugLogView.setTextSize(11);
        debugLogView.setTypeface(Typeface.MONOSPACE);
        debugLogView.setTextIsSelectable(true);
        debugLogView.setBackground(pillBg(0xff0d1524, CARD_STROKE, 8));
        debugLogView.setPadding(dp(10), dp(8), dp(10), dp(8));
        cardFiles.addView(debugLogView);
        box.addView(cardFiles);

        refreshDebugUi();
        sv.addView(box);
        return sv;
    }

    private void refreshDebugUi() {
        if (debugEnableCheck != null) debugEnableCheck.setChecked(DebugLogger.isEnabled());
        VrHostService s = VrHostService.getInstance();
        if (cbCtrlModelPreview != null && s != null) cbCtrlModelPreview.setChecked(s.ctrlModelPreview);
        if (modelStatusView != null) {
            modelStatusView.setText(s != null ? s.getControllerModelStatus() : "服务未启动");
        }
        if (debugFilesView != null) {
            debugFilesView.setText("当前会话: " + DebugLogger.getCurrentFileName() + "\n"
                + DebugLogger.listLogFilesSummary());
        }
        if (debugLogView != null) {
            debugLogView.setText(DebugLogger.readTail(80));
        }
    }

    private void swipeFeed(boolean next) {
        VrAccessibilityService acc = VrAccessibilityService.getInstance();
        if (acc == null) {
            toast("请先在系统设置中开启“PULSAR Home 无障碍手势”");
            return;
        }
        acc.swipeFeedNext(next);
    }

    // -------------------------------------------------------------------------
    // Preview / Permissions / Activity Results
    // -------------------------------------------------------------------------
    private void togglePreview() {
        previewActive = !previewActive;
        if (!previewActive) {
            runSvc(VrHostService::detachRenderSurface);
            previewBox.removeAllViews();
            previewBox.setVisibility(View.GONE);
            runSvc(VrHostService::tryAttachExternalDisplay);
            return;
        }
        previewBox.removeAllViews();
        previewSurface = new SurfaceView(this);
        previewSurface.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) {}
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int ht) {
                runSvc(s -> s.attachRenderSurface(h.getSurface(), w, ht, previewSurface.getDisplay()));
            }
            @Override public void surfaceDestroyed(SurfaceHolder h) {
                runSvc(VrHostService::detachRenderSurface);
            }
        });
        previewBox.addView(previewSurface);
        previewBox.setVisibility(View.VISIBLE);
    }

    private void requestProjection() {
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        if (mpm == null) { toast("系统投屏服务不可用"); return; }
        if (Build.VERSION.SDK_INT < 34) {
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_FULL_DISPLAY);
            return;
        }
        // The system picker does not tell us whether a full-size window is the whole display.
        new AlertDialog.Builder(this).setTitle("选择投屏范围")
                .setItems(new String[]{"整个屏幕（跟随平板旋转）", "单个应用（在系统中选择窗口）"}, (d, which) -> {
                    if (which == 0) {
                        startActivityForResult(mpm.createScreenCaptureIntent(
                                MediaProjectionConfig.createConfigForDefaultDisplay()), REQ_FULL_DISPLAY);
                    } else {
                        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJ);
                    }
                }).show();
    }

    private void requestUsbAndCamera() {
        UsbManager um = (UsbManager) getSystemService(USB_SERVICE);
        if (um == null) return;
        int count = 0;
        for (UsbDevice d : um.getDeviceList().values()) {
            // Only request CV10 HID (12d1:107e); leave 12d1:3a09 exclusively for PULSAR 6DoF!
            if (d.getVendorId() == Cv10UsbDriver.VID_HUAWEI && d.getProductId() == Cv10UsbDriver.PID_CV10) {
                if (um.hasPermission(d)) {
                    runSvc(VrHostService::refreshUsbTracking);
                    toast("CV10 USB 已有权限，已启动 3DoF 追踪");
                    return;
                }
                Intent piIntent = new Intent(ACTION_USB_PERM);
                piIntent.setPackage(getPackageName());
                PendingIntent pi = PendingIntent.getBroadcast(this, count++, piIntent,
                    Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                um.requestPermission(d, pi);
            }
        }
        toast(count > 0 ? "已发起 CV10 眼镜 USB 授权" : "未检测到 CV10 HID 设备 (12d1:107e)");
    }

    private void openSystemPermissions() {
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
            toast("请授予“显示在其他应用上层”以支持 CV10 外屏托管");
        } else {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            toast("请在列表中开启 PULSAR Home 无障碍手势服务");
        }
    }

    private void openPicker(int reqCode, String mime) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType(mime);
        startActivityForResult(i, reqCode);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) return;
        if (req == REQ_MEDIA_PROJ || req == REQ_FULL_DISPLAY) {
            runSvc(s -> s.startPhoneProjection(res, data, req == REQ_FULL_DISPLAY));
        } else if (req == REQ_CINEMA_FILE) {
            Uri uri = data.getData();
            runSvc(s -> {
                s.openCinemaVideo(uri);
                updateCinema3dButtons(s.cinemaStereoMode);
            });
        } else if (req == REQ_SUBTITLE_FILE) {
            Uri uri = data.getData();
            runSvc(s -> toast(s.loadCinemaSubtitle(uri)));
        } else if (req == REQ_APK_82) {
            Uri uri = data.getData();
            new Thread(() -> {
                try {
                    String msg = Runtime82Importer.importFromUri(this, uri);
                    runOnUiThread(() -> toast("导入成功: " + msg));
                } catch (Exception e) {
                    runOnUiThread(() -> toast("导入失败: " + e.getMessage()));
                }
            }).start();
        }
    }

    // -------------------------------------------------------------------------
    // UI Helpers
    // -------------------------------------------------------------------------
    private interface SvcOp { void run(VrHostService s); }
    private interface IntConsumer { void accept(int v); }
    private interface BoolConsumer { void accept(boolean v); }
    private interface ValueFormatter { String format(int v); }

    private static final class SliderBinding {
        final View view;
        final TextView tv;
        final SeekBar sb;
        final String label;
        final int min;
        final ValueFormatter fmt;

        SliderBinding(View view, TextView tv, SeekBar sb, String label, int min, ValueFormatter fmt) {
            this.view = view;
            this.tv = tv;
            this.sb = sb;
            this.label = label;
            this.min = min;
            this.fmt = fmt;
        }

        void setValue(int val) {
            int p = Math.max(0, Math.min(sb.getMax(), val - min));
            sb.setProgress(p);
            tv.setText(label + ": " + fmt.format(min + p));
        }
    }

    private void confirmResetDefaults() {
        new AlertDialog.Builder(this)
            .setTitle("恢复默认空间与光学参数")
            .setMessage("将瞳距(64mm)、合像微调(0%)、屏幕大小(2.4m)、距离(2.4m)、曲率(35%)、仰角(0°)及防抖/畸变开关恢复为出厂推荐值？\n（不影响当前视角回中）")
            .setPositiveButton("恢复默认", (d, w) -> {
                VrHostService s = VrHostService.getInstance();
                HomePrefs p = (s != null)
                    ? s.resetSpatialAndOptics()
                    : HomePrefs.resetSpatialAndOptics(this, null);
                syncControlsFromPrefs(p);
                toast("已恢复默认空间与光学参数");
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void updateControlModeButtons(int activeMode) {
        currentControlModeUi = activeMode;
        String[] hints = {
            "注视操作：无外设、仅装 Home 即可使用（盯 1 秒点击，适合观影；仅空间悬停生效）",
            "CF20 遥控器：华为官方 BLE 3DoF 遥控器单手完成观影、菜单、音量、快进退与拖拽",
            "手势操作：双目裸手 3D 骨骼 + 射线 + 拇指食指捏合点击/拖拽/缩放（自动断开物理手柄，防止性能冲突）",
            "6DoF 双手柄：完整 VR 游戏 + 观影交互，需要 PULSAR 6DoF 套件联动"
        };
        for (int i = 0; i < ctrlModeButtons.length; i++) {
            Button b = ctrlModeButtons[i];
            if (b == null) continue;
            boolean sel = (i == activeMode);
            b.setTextColor(sel ? BG_DARK : TEXT_HI);
            b.setBackground(pillBg(sel ? ACCENT : BTN_BG, sel ? ACCENT : BTN_STROKE, 10));
        }
        if (ctrlModeHintView != null && activeMode >= 0 && activeMode < hints.length) {
            ctrlModeHintView.setText(hints[activeMode]);
        }
        if (ctrlPanelGaze != null) {
            ctrlPanelGaze.setVisibility(activeMode == VrEngineNative.CTRL_GAZE ? View.VISIBLE : View.GONE);
        }
        if (ctrlPanelCf20 != null) {
            ctrlPanelCf20.setVisibility(activeMode == VrEngineNative.CTRL_CF20 ? View.VISIBLE : View.GONE);
        }
        if (ctrlPanelGesture != null) {
            ctrlPanelGesture.setVisibility(activeMode == VrEngineNative.CTRL_GESTURE ? View.VISIBLE : View.GONE);
        }
        if (ctrlPanel6Dof != null) {
            ctrlPanel6Dof.setVisibility(activeMode == VrEngineNative.CTRL_6DOF_DUAL ? View.VISIBLE : View.GONE);
        }
    }

    private void showControlModeGuideDialog(int mode) {
        String title;
        String msg;
        if (mode == VrEngineNative.CTRL_CF20) {
            title = "CF20 遥控器 · 操作说明";
            msg = "• 扳机键 / 确认键：点击画面或菜单；手机投屏画面内按住拖动可滑动手机\n\n"
                + "• 屏幕外四角：靠近显现 → 按住拖动缩放大小；按住四角时点上/下推远拉近（最远 10m）\n\n"
                + "• 屏幕外顶部/底部白条：靠近显现 → 按住白条拖动调整屏幕空间位置\n\n"
                + "• 左右方向键按下：横屏投屏 / 3D 影院快退、快进 5 秒（按住可连续进退）\n\n"
                + "• 返回键：短按返回 / 关菜单；手机投屏时长按返回手机桌面\n\n"
                + "• Home 键：短按开关菜单，长按一键回正视角与 CF20 射线\n\n"
                + "• 音量键：直接调节媒体音量\n\n"
                + "提示：投屏点击、滑动、快进退与返回手机桌面需要开启系统「无障碍手势」服务。";
        } else if (mode == VrEngineNative.CTRL_GAZE) {
            title = "注视操作 · 操作说明";
            msg = "• 视线瞄准 + 凝视：无外设单机观影模式，将准星停留在按钮上约 1 秒自动点击\n\n"
                + "• 仅空间悬停生效：切到「云台柔跟」或「绝对锁屏」时自动隐藏注视准星防干扰\n\n"
                + "• 画面可点开关：关闭时仅菜单响应凝视，观影无误触；开启时 2.5 秒自动隐藏\n\n"
                + "• 视角回中：画面偏移时可凝视菜单「头部视角居中」或点平板「◎ 视角回中」";
        } else if (mode == VrEngineNative.CTRL_GESTURE) {
            title = "裸手手势 · 操作说明";
            msg = "• 前置联动：先点击「打开 PULSAR」并在首页启动手势；物理 6DoF 手柄与 CF20 自动互斥断开\n\n"
                + "• 3D 骨骼与射线：抬手进入视野自动显示双手 21 点 3D 骨骼与指向射线，拇指与食指靠近时指尖高亮\n\n"
                + "• 捏合点击：拇指与食指轻捏并松开，可点击菜单、按钮与手机投屏画面\n\n"
                + "• 捏合拖拽与缩放：投屏画面内捏住滑动可刷屏；捏住屏幕外顶部/底部白条移动位置，捏住四角缩放窗口\n\n"
                + "• 失跟保护：手离开视野立即取消捏合与拖拽（不误触点击），再次入镜需先松开手指\n\n"
                + "提示：投屏点击与滑动需要开启系统「无障碍手势」服务。";
        } else {
            title = "6DoF 双手柄 · 操作说明";
            msg = "• 前置联动：先点击「打开 PULSAR」启动 6DoF 服务，再切回 Home 自动接入头显与双手柄\n\n"
                + "• 扳机 / 主键：点击菜单与画面；指向屏幕外顶部/底部白条拖动位移，指向屏幕外四角拖动缩放\n\n"
                + "• 摇杆推拉：按住屏幕外四角时推摇杆前后调节距离（1.2m–10m）；普通状态推摇杆可切集/快进\n\n"
                + "• 自动兜底 3DoF：关闭「严格依赖 PULSAR」时，未连套件自动回落 CV10 3DoF 观影";
        }
        new AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(msg)
            .setPositiveButton("知道了", null)
            .show();
    }

    private void showHuaweiGuideDialog(boolean allowDontShowAgain) {
        if (huaweiGuideDialog != null && huaweiGuideDialog.isShowing()) {
            return;
        }
        ScrollView sv = new ScrollView(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(18), dp(14), dp(18), dp(8));

        String devLabel = DeviceCompat.deviceLabel();
        TextView intro = new TextView(this);
        intro.setText((devLabel.isEmpty() ? "检测到华为设备。" : ("检测到华为设备（" + devLabel + "）。"))
            + "\n华为手机直接插入 VR Glass 时会自动输出系统画面，可能导致戴上眼镜后看不到 PULSAR Home 画面。请按图示顺序操作：");
        intro.setTextColor(TEXT_LO);
        intro.setTextSize(13);
        intro.setLineSpacing(dp(3), 1f);
        content.addView(intro);

        ImageView guideImg = new ImageView(this);
        guideImg.setImageResource(R.drawable.huawei_connect_guide);
        guideImg.setAdjustViewBounds(true);
        guideImg.setScaleType(ImageView.ScaleType.FIT_CENTER);
        guideImg.setClipToOutline(true);
        guideImg.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(View view, android.graphics.Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(12));
            }
        });
        LinearLayout.LayoutParams imgLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        imgLp.setMargins(0, dp(12), 0, dp(4));
        content.addView(guideImg, imgLp);

        String[][] steps = {
            {"1. 断开眼镜", "如果已连接，请先拔掉 VR Glass 连接线。"},
            {"2. 打开 APP", "在手机上启动 PULSAR Home。"},
            {"3. 点击投屏", "点下方「立即开启投屏」（或首页「▶ 开启巨幕投屏」）并同意授权。"},
            {"4. 重连眼镜", "投屏启动后再插上 VR Glass 并佩戴，即可看到空间桌面。"}
        };
        LinearLayout stepsCard = new LinearLayout(this);
        stepsCard.setOrientation(LinearLayout.VERTICAL);
        stepsCard.setBackground(pillBg(CARD_BG, CARD_STROKE, 10));
        stepsCard.setPadding(dp(12), dp(8), dp(12), dp(8));
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scLp.setMargins(0, dp(8), 0, 0);
        for (int i = 0; i < steps.length; i++) {
            TextView line = new TextView(this);
            line.setText(steps[i][0] + "：" + steps[i][1]);
            line.setTextColor(TEXT_HI);
            line.setTextSize(12);
            line.setLineSpacing(dp(2), 1f);
            if (i > 0) line.setPadding(0, dp(5), 0, 0);
            stepsCard.addView(line);
        }
        content.addView(stepsCard, scLp);

        final CheckBox cbDontShow;
        if (allowDontShowAgain) {
            cbDontShow = new CheckBox(this);
            cbDontShow.setText("下次启动不再自动提示（可在首页顶部随时重看）");
            cbDontShow.setTextColor(TEXT_LO);
            cbDontShow.setTextSize(12);
            LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cbLp.setMargins(0, dp(12), 0, 0);
            content.addView(cbDontShow, cbLp);
        } else {
            cbDontShow = null;
        }
        sv.addView(content);

        VrHostService host = VrHostService.getInstance();
        boolean alreadyCasting = (host != null && host.isPhoneCapturing());

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
            .setTitle("华为机型使用指南")
            .setView(sv);

        if (!alreadyCasting) {
            builder.setPositiveButton("立即开启投屏", (d, w) -> {
                if (cbDontShow != null && cbDontShow.isChecked()) {
                    HomePrefs.setHuaweiGuideDismissed(this, true);
                }
                requestProjection();
            });
            builder.setNegativeButton("知道了", (d, w) -> {
                if (cbDontShow != null && cbDontShow.isChecked()) {
                    HomePrefs.setHuaweiGuideDismissed(this, true);
                }
            });
        } else {
            builder.setPositiveButton("知道了", (d, w) -> {
                if (cbDontShow != null && cbDontShow.isChecked()) {
                    HomePrefs.setHuaweiGuideDismissed(this, true);
                }
            });
        }

        huaweiGuideDialog = builder.create();
        huaweiGuideDialog.setOnDismissListener(d -> {
            if (huaweiGuideDialog == d) huaweiGuideDialog = null;
        });
        huaweiGuideDialog.show();
    }

    private void startCf20ScanFlow() {
        if (!Cf20BleDriver.hasBlePermissions(this)) {
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                requestPermissions(new String[]{
                    android.Manifest.permission.BLUETOOTH_SCAN,
                    android.Manifest.permission.BLUETOOTH_CONNECT
                }, REQ_BLE_PERMS);
            } else {
                requestPermissions(new String[]{
                    android.Manifest.permission.ACCESS_FINE_LOCATION
                }, REQ_BLE_PERMS);
            }
            return;
        }
        showCf20ScanDialog();
    }

    private void ensureVideoReadPermissionIfNeeded() {
        String perm = android.os.Build.VERSION.SDK_INT >= 33
            ? android.Manifest.permission.READ_MEDIA_VIDEO
            : android.Manifest.permission.READ_EXTERNAL_STORAGE;
        if (checkSelfPermission(perm) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{perm}, REQ_VIDEO_PERMS);
        } else {
            runSvc(VrHostService::refreshHudLocalVideos);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_BLE_PERMS) {
            if (Cf20BleDriver.hasBlePermissions(this)) {
                showCf20ScanDialog();
            } else {
                toast("需要蓝牙权限才能扫描和连接 CF20 遥控器");
            }
        } else if (requestCode == REQ_VIDEO_PERMS) {
            if (grantResults != null && grantResults.length > 0
                    && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                runSvc(VrHostService::refreshHudLocalVideos);
                toast("已授权本地视频读取，VR 影院「选片 → 本地」已就绪");
            }
        }
    }

    private void showCf20ScanDialog() {
        VrHostService svc = VrHostService.getInstance();
        final Cf20BleDriver driver = (svc != null && svc.getCf20Driver() != null)
            ? svc.getCf20Driver()
            : new Cf20BleDriver(this, null);
        final List<Cf20BleDriver.ScannedDevice> current = new ArrayList<>();
        final android.widget.ArrayAdapter<String> adapter = new android.widget.ArrayAdapter<>(
            this, android.R.layout.simple_list_item_1, new ArrayList<>());

        AlertDialog dialog = new AlertDialog.Builder(this)
            .setTitle("扫描配对华为 CF20 遥控器")
            .setAdapter(adapter, (d, which) -> {
                driver.stopScan();
                if (which >= 0 && which < current.size()) {
                    String addr = current.get(which).address;
                    runSvc(s -> s.setCf20AddressAndConnect(addr));
                    updateControlModeButtons(VrEngineNative.CTRL_CF20);
                    toast("正在连接 CF20: " + addr);
                }
            })
            .setNeutralButton("手动输入MAC", (d, w) -> {
                driver.stopScan();
                showCf20ManualMacDialog();
            })
            .setNegativeButton("关闭", (d, w) -> driver.stopScan())
            .create();
        dialog.setOnDismissListener(d -> driver.stopScan());
        dialog.show();

        driver.startScan(new Cf20BleDriver.ScanResultsCallback() {
            @Override public void onDevicesUpdated(List<Cf20BleDriver.ScannedDevice> devices) {
                current.clear();
                current.addAll(devices);
                adapter.clear();
                if (devices.isEmpty()) {
                    adapter.add("正在扫描附近蓝牙设备…请短按 CF20 唤醒");
                } else {
                    for (Cf20BleDriver.ScannedDevice dev : devices) {
                        String tag = dev.isLikelyCf20() ? "★ " : "";
                        String name = (dev.name == null || dev.name.isEmpty()) ? "未命名BLE设备" : dev.name;
                        String extra = dev.bonded ? " [已配对]" : "";
                        adapter.add(tag + name + extra + "\n" + dev.address + "  RSSI " + dev.rssi);
                    }
                }
                adapter.notifyDataSetChanged();
            }

            @Override public void onScanError(String message) {
                toast(message);
            }
        });
    }

    private void showCf20ManualMacDialog() {
        EditText et = new EditText(this);
        et.setHint("例如 AA:BB:CC:DD:EE:FF");
        HomePrefs p = HomePrefs.load(this);
        if (p.cf20Address != null && !p.cf20Address.isEmpty()) et.setText(p.cf20Address);
        new AlertDialog.Builder(this)
            .setTitle("手动输入 CF20 蓝牙 MAC")
            .setView(et)
            .setPositiveButton("连接", (d, w) -> {
                String mac = et.getText().toString().trim().toUpperCase(java.util.Locale.ROOT);
                if (!mac.matches("([0-9A-F]{2}:){5}[0-9A-F]{2}")) {
                    toast("MAC 格式无效，应为 AA:BB:CC:DD:EE:FF");
                    return;
                }
                runSvc(s -> s.setCf20AddressAndConnect(mac));
                updateControlModeButtons(VrEngineNative.CTRL_CF20);
                toast("正在连接 CF20: " + mac);
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void updateLockModeButtons(int activeMode) {
        String[] hints = {
            "空间悬停：银幕钉在空间中，像真 IMAX 墙面，可自由转头看边角",
            "云台柔跟：大角度转头时慢速平滑跟过来，锁死水平防歪头不晕",
            "绝对锁屏：画面焊死视野正中（0DoF），零抖动纹丝不动，躺床/坐车最稳"
        };
        for (int i = 0; i < lockModeButtons.length; i++) {
            Button b = lockModeButtons[i];
            if (b == null) continue;
            boolean sel = (i == activeMode);
            b.setTextColor(sel ? BG_DARK : TEXT_HI);
            b.setBackground(pillBg(sel ? ACCENT : BTN_BG, sel ? ACCENT : BTN_STROKE, 10));
        }
        if (lockModeHintView != null && activeMode >= 0 && activeMode < hints.length) {
            lockModeHintView.setText(hints[activeMode]);
        }
    }

    private void syncDepthPanel(VrHostService s) {
        depthStatus.setText(s.depthSummary());
        for (int i = 0; i < depthButtons.length; ++i) {
            Button b = depthButtons[i];
            boolean on = i == s.depthMode;
            b.setTextColor(on ? BG_DARK : TEXT_HI);
            b.setBackground(pillBg(on ? ACCENT : BTN_BG, on ? ACCENT : BTN_STROKE, 10));
        }
        if (!userDraggingSlider) {
            syncingUi = true;
            slDepthStrength.setValue(s.depthStrength);
            slDepthPosition.setValue(s.depthPosition);
            syncingUi = false;
        }
    }

    private void updatePhone3dButtons(int activeMode) {
        currentPhoneStereoUi = activeMode;
        int proj = VrEngineNative.projectionOf(activeMode);
        int layout = VrEngineNative.layoutOf(activeMode);
        for (int i = 0; i < phoneProjButtons.length; i++) {
            Button b = phoneProjButtons[i];
            if (b == null) continue;
            boolean sel = (i == proj);
            b.setTextColor(sel ? BG_DARK : TEXT_HI);
            b.setBackground(pillBg(sel ? ACCENT : BTN_BG, sel ? ACCENT : BTN_STROKE, 10));
        }
        for (int i = 0; i < phoneLayoutButtons.length; i++) {
            Button b = phoneLayoutButtons[i];
            if (b == null) continue;
            boolean sel = (i == layout);
            b.setTextColor(sel ? BG_DARK : TEXT_HI);
            b.setBackground(pillBg(sel ? ACCENT : BTN_BG, sel ? ACCENT : BTN_STROKE, 10));
        }
        if (cbPhoneFull3d != null) {
            boolean showFull = (proj == VrEngineNative.PROJ_FLAT && layout != VrEngineNative.LAYOUT_2D);
            cbPhoneFull3d.setVisibility(showFull ? View.VISIBLE : View.GONE);
            cbPhoneCrop169.setVisibility(showFull ? View.VISIBLE : View.GONE);
            cbPhoneFull3d.setText(layout == VrEngineNative.LAYOUT_SBS ? "全宽 SBS" : "全高 OU");
            boolean prevSync = syncingUi;
            syncingUi = true;
            cbPhoneFull3d.setChecked(VrEngineNative.isFullAspect3d(activeMode));
            syncingUi = prevSync;
        }
        if (phone3dExtraBox != null) {
            phone3dExtraBox.setVisibility(activeMode != VrEngineNative.STEREO_2D ? View.VISIBLE : View.GONE);
        }
    }

    private void updateCinema3dButtons(int activeMode) {
        currentCinemaStereoUi = activeMode;
        int proj = VrEngineNative.projectionOf(activeMode);
        int layout = VrEngineNative.layoutOf(activeMode);
        for (int i = 0; i < cinemaProjButtons.length; i++) {
            Button b = cinemaProjButtons[i];
            if (b == null) continue;
            boolean sel = (i == proj);
            b.setTextColor(sel ? BG_DARK : TEXT_HI);
            b.setBackground(pillBg(sel ? ACCENT : BTN_BG, sel ? ACCENT : BTN_STROKE, 10));
        }
        for (int i = 0; i < cinemaLayoutButtons.length; i++) {
            Button b = cinemaLayoutButtons[i];
            if (b == null) continue;
            boolean sel = (i == layout);
            b.setTextColor(sel ? BG_DARK : TEXT_HI);
            b.setBackground(pillBg(sel ? ACCENT : BTN_BG, sel ? ACCENT : BTN_STROKE, 10));
        }
        if (cbCinemaFull3d != null) {
            boolean showFull = (proj == VrEngineNative.PROJ_FLAT && layout != VrEngineNative.LAYOUT_2D);
            cbCinemaFull3d.setVisibility(showFull ? View.VISIBLE : View.GONE);
            cbCinemaFull3d.setText(layout == VrEngineNative.LAYOUT_SBS ? "全宽 SBS" : "全高 OU");
            boolean prevSync = syncingUi;
            syncingUi = true;
            cbCinemaFull3d.setChecked(VrEngineNative.isFullAspect3d(activeMode));
            syncingUi = prevSync;
        }
    }

    private void updateCinemaProgressBanner(VrHostService svc) {
        if (cinemaProgressView == null || svc == null) return;
        CinemaPlayer cp = svc.getCinemaPlayer();
        int dur = cp.getDurationMs();
        if (dur > 0) {
            int pos = cp.getPositionMs();
            if (!userDraggingCinemaSeek) {
                cinemaProgressView.setText(String.format(Locale.ROOT,
                    "进度 %s / %s  ·  %s  ·  字幕:%s  ·  音量:%d%%",
                    CinemaPlayer.formatTimeMs(pos), CinemaPlayer.formatTimeMs(dur),
                    cp.getAudioTrackSummary(),
                    cp.isSubtitlesEnabled() ? (cp.getExternalSubtitleCount() > 0 ? "SRT" : "内嵌") : "关",
                    svc.getMediaVolumePct()));
                if (cinemaSeekBar != null) {
                    cinemaSeekBar.setEnabled(true);
                    cinemaSeekBar.setProgress((int) Math.max(0L, Math.min(1000L, (long) pos * 1000L / dur)));
                }
            }
            updateCinema3dButtons(svc.cinemaStereoMode);
        } else if (cinemaSeekBar != null && !userDraggingCinemaSeek) {
            cinemaSeekBar.setEnabled(false);
            cinemaSeekBar.setProgress(0);
        }
    }

    private int getCv10UsbState() {
        UsbManager um = (UsbManager) getSystemService(USB_SERVICE);
        if (um == null) return 0;
        for (UsbDevice d : um.getDeviceList().values()) {
            if (d.getVendorId() == 0x12d1 && d.getProductId() == 0x107e) {
                return um.hasPermission(d) ? 2 : 1;
            }
        }
        return 0;
    }

    private void updateAuthBadges() {
        int usbState = getCv10UsbState(); // 0=not plugged, 1=needs perm, 2=granted
        boolean accOk = VrAccessibilityService.isConnected();
        boolean ovOk = (Build.VERSION.SDK_INT < 23) || Settings.canDrawOverlays(this);

        if (authUsbBtn != null) {
            if (usbState == 2) {
                authUsbBtn.setText("✓ CV10 追踪已授权");
                authUsbBtn.setTextColor(0xff7af5d8);
                authUsbBtn.setBackground(pillBg(OK_BG, OK_STROKE, 10));
            } else if (usbState == 1) {
                authUsbBtn.setText("! 点此授权 CV10 USB");
                authUsbBtn.setTextColor(0xffffd479);
                authUsbBtn.setBackground(pillBg(WARN_BG, WARN_STROKE, 10));
            } else {
                authUsbBtn.setText("CV10 USB（未插眼镜）");
                authUsbBtn.setTextColor(TEXT_LO);
                authUsbBtn.setBackground(pillBg(BTN_BG, BTN_STROKE, 10));
            }
        }
        if (authAccBtn != null) {
            if (accOk && ovOk) {
                authAccBtn.setText("✓ 无障碍/悬浮已就绪");
                authAccBtn.setTextColor(0xff7af5d8);
                authAccBtn.setBackground(pillBg(OK_BG, OK_STROKE, 10));
            } else {
                authAccBtn.setText("无障碍/悬浮（可选）");
                authAccBtn.setTextColor(TEXT_HI);
                authAccBtn.setBackground(pillBg(BTN_BG, BTN_STROKE, 10));
            }
        }
        if (authHeaderBadge != null) {
            if (usbState == 2) {
                authHeaderBadge.setText(accOk ? "● 全部授权已就绪，以后直接点①区观影" : "● 眼镜 3DoF 已就绪（无障碍按需可选）");
                authHeaderBadge.setTextColor(0xff7af5d8);
                authHeaderBadge.setBackground(pillBg(OK_BG, OK_STROKE, 8));
            } else if (usbState == 1) {
                authHeaderBadge.setText("● 检测到 CV10，请点下方黄色按钮授权一次");
                authHeaderBadge.setTextColor(0xffffd479);
                authHeaderBadge.setBackground(pillBg(WARN_BG, WARN_STROKE, 8));
            } else {
                authHeaderBadge.setText("● 插上 CV10 眼镜后点此区完成一次授权");
                authHeaderBadge.setTextColor(TEXT_LO);
                authHeaderBadge.setBackground(pillBg(BTN_BG, BTN_STROKE, 8));
            }
        }
    }

    private void syncControlsFromPrefs(HomePrefs p) {
        if (p == null) return;
        syncingUi = true;
        try {
            updateLockModeButtons(p.cinemaLockMode);
            updateControlModeButtons(p.controlMode);
            updateCinema3dButtons(p.cinemaStereoMode);
            updatePhoneTheaterButton(p.phoneTheaterMode);
            VrHostService liveSvc = VrHostService.getInstance();
            if (liveSvc != null) {
                updatePhone3dButtons(liveSvc.phoneStereoMode);
                updateCinema3dButtons(liveSvc.cinemaStereoMode);
                updatePhoneTheaterButton(liveSvc.phoneTheaterMode);
            }
            if (slIpd != null) slIpd.setValue(Math.round(p.ipdMm));
            if (slShift != null) slShift.setValue(Math.round(p.manualCenterShift * 100f) + 15);
            if (slSharp != null) slSharp.setValue(Math.round(p.sharpness * 100f));
            if (slWidth != null) slWidth.setValue(Math.round(p.screenWidth * 10f));
            if (slDist != null) slDist.setValue(Math.round(p.screenDistance * 10f));
            if (slCurve != null) slCurve.setValue(Math.round(p.screenCurvature * 100f));
            if (slPitch != null) slPitch.setValue(Math.round(p.screenPitchDeg) + 15);
            if (slPredict != null) slPredict.setValue(Math.round(p.predictLeadMs));
            if (cbRequirePulsar != null) cbRequirePulsar.setChecked(p.requirePulsar);
            updateDofRequirePulsarButton(p.requirePulsar);
            updateGazeScreenInteractButton(p.screenInteract);
            updateCinemaDimButton(p.cinemaDim < 0.5f);
            updateUpscaleButtons(p.upscaleMode);
            if (cbHardwareMipmap != null) cbHardwareMipmap.setChecked(p.hardwareMipmap);
            if (cbDist != null) cbDist.setChecked(p.enableDistortion);
            if (cbStab != null) cbStab.setChecked(p.stabilization);
            if (cbRollLock != null) cbRollLock.setChecked(p.rollLock);
            if (cbDim != null) cbDim.setChecked(p.cinemaDim < 0.5f);
            if (cbPhoneCrop169 != null) cbPhoneCrop169.setChecked(p.phoneCrop169);
            if (cbPhoneSwapEyes != null) cbPhoneSwapEyes.setChecked(p.phoneSwapEyes);
            if (cbSwapEyes != null) cbSwapEyes.setChecked(p.cinemaSwapEyes);
            if (pcIpEdit != null && p.savedPcHost != null) pcIpEdit.setText(p.savedPcHost);
            if (cinemaUrlEdit != null && p.savedCinemaUrl != null) cinemaUrlEdit.setText(p.savedCinemaUrl);
        } finally {
            syncingUi = false;
        }
    }

    private void togglePhoneProjectionFromUi() {
        VrHostService s = VrHostService.getInstance();
        if (s != null && s.isPhoneCapturing()) {
            s.stopPhoneProjection();
            toast("已停止投屏");
        } else {
            requestProjection();
        }
    }

    private void updateCastToggleButton(Button b, boolean casting, String startLabel, String stopLabel) {
        if (b == null) return;
        b.setText(casting ? stopLabel : startLabel);
        b.setTextColor(casting ? 0xfff5b842 : BG_DARK);
        b.setBackground(pillBg(casting ? WARN_BG : ACCENT, casting ? WARN_STROKE : ACCENT, 10));
    }

    private void syncControlsFromService(VrHostService svc) {
        if (svc == null) return;
        syncingUi = true;
        try {
            updateLockModeButtons(svc.cinemaLockMode);
            updateControlModeButtons(svc.controlMode);
            updatePhone3dButtons(svc.phoneStereoMode);
            updateCinema3dButtons(svc.cinemaStereoMode);
            updatePhoneTheaterButton(svc.phoneTheaterMode);
            if (slIpd != null) slIpd.setValue(Math.round(svc.ipdMm));
            if (slShift != null) slShift.setValue(Math.round(svc.manualCenterShift * 100f) + 15);
            if (slSharp != null) slSharp.setValue(Math.round(svc.sharpness * 100f));
            if (slWidth != null) slWidth.setValue(Math.round(svc.screenWidth * 10f));
            if (slDist != null) slDist.setValue(Math.round(svc.screenDistance * 10f));
            if (slCurve != null) slCurve.setValue(Math.round(svc.screenCurvature * 100f));
            if (slPitch != null) slPitch.setValue(Math.round(svc.screenPitchDeg) + 15);
            if (slPredict != null) slPredict.setValue(Math.round(svc.predictLeadMs));
            if (cbRequirePulsar != null) cbRequirePulsar.setChecked(svc.requirePulsar);
            updateDofRequirePulsarButton(svc.requirePulsar);
            updateGazeScreenInteractButton(svc.screenInteract);
            updateCinemaDimButton(svc.cinemaDim < 0.5f);
            updateUpscaleButtons(svc.upscaleMode);
            if (cbHardwareMipmap != null) cbHardwareMipmap.setChecked(svc.hardwareMipmap);
            if (cbDist != null) cbDist.setChecked(svc.enableDistortion);
            if (cbStab != null) cbStab.setChecked(svc.stabilizationEnabled);
            if (cbRollLock != null) cbRollLock.setChecked(svc.rollLock);
            if (cbDim != null) cbDim.setChecked(svc.cinemaDim < 0.5f);
            if (cbPhoneCrop169 != null) cbPhoneCrop169.setChecked(svc.phoneCrop169);
            if (cbPhoneSwapEyes != null) cbPhoneSwapEyes.setChecked(svc.phoneSwapEyes);
            if (cbSwapEyes != null) cbSwapEyes.setChecked(svc.cinemaSwapEyes);
        } finally {
            syncingUi = false;
        }
    }

    private void updateUpscaleButtons(int mode) {
        for (int i = 0; i < upscaleButtons.length; i++) {
            Button b = upscaleButtons[i];
            if (b == null) continue;
            boolean active = (i == mode);
            b.setTextColor(active ? BG_DARK : TEXT_HI);
            b.setBackground(pillBg(active ? ACCENT : BTN_BG, active ? ACCENT : BTN_STROKE, 10));
        }
    }

    private void updateGazeScreenInteractButton(boolean on) {
        if (btnGazeScreenInteract == null) return;
        btnGazeScreenInteract.setText(on ? "画面可点: 自动隐" : "画面可点: 仅菜单");
        btnGazeScreenInteract.setTextColor(on ? BG_DARK : TEXT_HI);
        btnGazeScreenInteract.setBackground(pillBg(on ? ACCENT : BTN_BG, on ? ACCENT : BTN_STROKE, 10));
    }

    private void updateDofRequirePulsarButton(boolean on) {
        if (btnDofRequirePulsar == null) return;
        btnDofRequirePulsar.setText(on ? "仅PULSAR: 开" : "自动3DoF兜底");
        btnDofRequirePulsar.setTextColor(on ? BG_DARK : TEXT_HI);
        btnDofRequirePulsar.setBackground(pillBg(on ? ACCENT : BTN_BG, on ? ACCENT : BTN_STROKE, 10));
    }

    private void updateCinemaDimButton(boolean on) {
        if (btnCinemaDim == null) return;
        btnCinemaDim.setText(on ? "暗场: 开" : "暗场: 关");
        btnCinemaDim.setTextColor(on ? BG_DARK : TEXT_HI);
        btnCinemaDim.setBackground(pillBg(on ? ACCENT : BTN_BG, on ? ACCENT : BTN_STROKE, 10));
    }

    private void updatePhoneTheaterButton(boolean on) {
        if (btnPhoneTheater == null) return;
        btnPhoneTheater.setText(on ? "🎬 投屏巨幕: 开" : "🎬 投屏巨幕");
        btnPhoneTheater.setTextColor(on ? BG_DARK : TEXT_HI);
        btnPhoneTheater.setBackground(pillBg(on ? ACCENT : BTN_BG, on ? ACCENT : BTN_STROKE, 10));
    }

    private void runSvc(SvcOp op) {
        VrHostService s = VrHostService.getInstance();
        if (s != null) op.run(s);
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        return r;
    }

    private LinearLayout.LayoutParams weightLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(3), dp(3), dp(3), dp(3));
        return lp;
    }

    private GradientDrawable pillBg(int fill, int stroke, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        d.setStroke(dp(1), stroke);
        return d;
    }

    private LinearLayout card(String title, String subtitle) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(pillBg(CARD_BG, CARD_STROKE, 14));
        c.setPadding(dp(12), dp(10), dp(12), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(10));
        c.setLayoutParams(lp);

        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextColor(ACCENT);
        tv.setTextSize(14);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        c.addView(tv);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = new TextView(this);
            sub.setText(subtitle);
            sub.setTextColor(TEXT_LO);
            sub.setTextSize(11);
            sub.setPadding(0, dp(2), 0, dp(6));
            c.addView(sub);
        }
        return c;
    }

    private TextView subLabel(String s) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextColor(TEXT_LO);
        tv.setTextSize(12);
        tv.setPadding(dp(2), dp(8), 0, dp(3));
        return tv;
    }

    private TextView sectionLabel(String s) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextColor(ACCENT);
        tv.setTextSize(13);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, dp(10), 0, dp(4));
        return tv;
    }

    private Button primaryBtn(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(BG_DARK);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(pillBg(ACCENT, ACCENT, 10));
        b.setTextSize(14);
        b.setPadding(dp(10), dp(10), dp(10), dp(10));
        b.setMinimumHeight(dp(44));
        b.setMinHeight(dp(44));
        b.setOnClickListener(l);
        return b;
    }

    private Button subtleToggleBtn(String closedLabel, View targetBox) {
        Button b = new Button(this);
        b.setText(closedLabel);
        b.setAllCaps(false);
        b.setTextColor(TEXT_LO);
        b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        b.setBackground(pillBg(0xff0d1524, CARD_STROKE, 8));
        b.setTextSize(12);
        b.setPadding(dp(10), dp(7), dp(10), dp(7));
        b.setMinimumHeight(dp(36));
        b.setMinHeight(dp(36));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(6), 0, 0);
        b.setLayoutParams(lp);
        final String openLabel = closedLabel.replace("▸", "▾");
        b.setOnClickListener(v -> {
            boolean show = (targetBox.getVisibility() != View.VISIBLE);
            targetBox.setVisibility(show ? View.VISIBLE : View.GONE);
            b.setText(show ? openLabel : closedLabel);
            b.setTextColor(show ? ACCENT : TEXT_LO);
        });
        return b;
    }

    private Button btn(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(TEXT_HI);
        b.setBackground(pillBg(BTN_BG, BTN_STROKE, 10));
        b.setTextSize(12);
        b.setPadding(dp(6), dp(8), dp(6), dp(8));
        b.setMinimumHeight(dp(40));
        b.setMinHeight(dp(40));
        b.setOnClickListener(l);
        return b;
    }

    private CheckBox check(String text, boolean init, BoolConsumer cb) {
        CheckBox c = new CheckBox(this);
        c.setText(text);
        c.setTextColor(TEXT_HI);
        c.setTextSize(12);
        c.setChecked(init);
        c.setOnCheckedChangeListener((v, checked) -> {
            if (!syncingUi) cb.accept(checked);
        });
        return c;
    }

    private SliderBinding slider(String label, int min, int max, int init, ValueFormatter fmt, IntConsumer cb) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        int clampedInit = Math.max(min, Math.min(max, init));
        TextView tv = new TextView(this);
        tv.setText(label + ": " + fmt.format(clampedInit));
        tv.setTextColor(TEXT_LO);
        tv.setTextSize(12);
        SeekBar sb = new SeekBar(this);
        sb.setMax(max - min);
        sb.setProgress(clampedInit - min);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) {
                int v = min + p;
                tv.setText(label + ": " + fmt.format(v));
                if (!syncingUi) cb.accept(v);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { userDraggingSlider = true; }
            @Override public void onStopTrackingTouch(SeekBar s) { userDraggingSlider = false; }
        });
        l.addView(tv);
        l.addView(sb);
        return new SliderBinding(l, tv, sb, label, min, fmt);
    }

    private static int rankOf(String pkg, String[] list) {
        for (int i = 0; i < list.length; i++) if (pkg.equals(list[i])) return i;
        return list.length;
    }
}
