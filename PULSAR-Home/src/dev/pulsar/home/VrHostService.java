package dev.pulsar.home;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Presentation;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Independent Foreground Service hosting the entire VR Home lifecycle:
 * - External CV10 Presentation (auto-selecting 3200x1600@90Hz via preferredDisplayModeId, fallback 70Hz)
 * - Dedicated EGL 90/70Hz render thread (stays alive when Douyin/Bilibili/WeChat run in foreground!)
 * - MediaProjection VirtualDisplay -> SpatialWindow[0] (auto 9:16 portrait / 16:9 landscape!)
 * - 3D Cinema Player -> SpatialWindow[1]
 * - LAN PC Desktop Stream -> SpatialWindow[2]
 * - CV10 3DoF & Par-CG012 6DoF USB Driver
 */
public final class VrHostService extends Service {
    private static final String TAG = "PulsarHostSvc";
    private static final String CH_ID = "pulsar_home_vr";

    private static volatile VrHostService instance;
    public static VrHostService getInstance() { return instance; }

    public interface StatusListener {
        void onStatusChanged(String summary);
    }

    public interface HostUiBridge {
        void onRequestPhoneProjection();
        void onRequestVideoPicker();
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private StatusListener statusListener;
    private HostUiBridge uiBridge;

    private DisplayManager displayManager;
    private Cv10UsbDriver usbDriver;
    private CinemaPlayer cinemaPlayer;
    private LanStreamProxy lanStreamProxy;
    private final CinemaPlaylistStore cinemaQueue = new CinemaPlaylistStore();
    public volatile int cinemaAspectOverride = 0; // 0=自适应, 1=16:9, 2=21:9, 3=4:3, 4=9:16
    public volatile boolean cinemaAudioToTablet = false; // false=眼镜(默认), true=平板扬声器
    public volatile boolean cinemaCropLetterbox = false; // 裁切 16:9 封装内 2.39:1 上下黑边
    private volatile long cinemaSleepDeadlineMs = 0L;
    private volatile boolean cinemaSleepAfterCurrent = false;
    private final Runnable cinemaSleepChecker = new Runnable() {
        @Override public void run() {
            if (cinemaSleepDeadlineMs > 0L) {
                long left = cinemaSleepDeadlineMs - System.currentTimeMillis();
                if (left <= 0L) {
                    cinemaSleepDeadlineMs = 0L;
                    cinemaSleepAfterCurrent = false;
                    cinemaPlayer.pauseIfPlaying();
                    extraInfo = "定时关闭已触发，影院已暂停";
                    if (hudOverlay != null) hudOverlay.showToast(extraInfo);
                    notifyStatus();
                    return;
                }
                mainHandler.postDelayed(this, 5000L);
            }
        }
    };
    private PcDesktopClient pcDesktop;
    private PulsarPoseClient pulsarClient;
    private VrHudOverlay hudOverlay;
    private final VrSubtitleOverlay subtitleOverlay = new VrSubtitleOverlay();

    private VrPresentation presentation;
    private Surface renderSurface;
    private Display renderDisplay;
    private int renderW = 3200, renderH = 1600;
    private volatile float targetRefreshHz = 90.0f;

    // Last applied phone UV crop (used to map laser hit UVs back to real phone screen coordinates)
    private volatile float phoneCropOffX = 0f, phoneCropOffY = 0f;
    private volatile float phoneCropScaleX = 1f, phoneCropScaleY = 1f;

    // Render-thread dirty-check signature to avoid redundant 11x/frame JNI config roundtrips
    private int lastCfgHash = 0;
    private boolean cfgSyncedOnce = false;
    private final float[] hudBoundsTmp = new float[4];

    private Thread renderThread;
    private Thread hudThread;
    private volatile boolean rendering;
    private final AtomicReference<Consumer<String>> samplingRequest = new AtomicReference<>();
    private volatile boolean panelChart;

    private final SurfaceTexture[] winTextures = new SurfaceTexture[VrEngineNative.MAX_WINDOWS];
    private final Surface[] winSurfaces = new Surface[VrEngineNative.MAX_WINDOWS];
    private final boolean[] winDirty = new boolean[VrEngineNative.MAX_WINDOWS];
    private final boolean[] winHasFrame = new boolean[VrEngineNative.MAX_WINDOWS];

    private MediaProjection mediaProjection;
    private VirtualDisplay phoneVirtualDisplay;
    private boolean captureFullDisplay;
    private volatile int projW = 1920, projH = 1080;

    // Live user-tunable spatial parameters
    public volatile float ipdMm = 64.0f;
    public volatile float manualCenterShift = 0.0f;
    // Session controls for the composited Home screen, independent of source layout.
    static final int DEPTH_OFF = 0, DEPTH_CPU = 1, DEPTH_GPU = 2;
    static final int INITIAL_STRENGTH = 50, INITIAL_POSITION = 0; // Thru3D video settings
    volatile int depthMode = DEPTH_OFF;
    volatile int depthStrength = INITIAL_STRENGTH, depthPosition = INITIAL_POSITION;
    private volatile int depthStatus;

    String depthSummary() {
        if (depthMode == DEPTH_OFF) return "已关闭";
        switch (depthStatus) {
            case 0: return "等待平面 2D 主屏";
            case 1: return "正在估深";
            case 2: return "转换中";
            case -1: return "模型或推理库加载失败";
            case -2: return "所选估深后端不可用";
            case -3: return "估深失败";
            case -4: return "主屏取帧失败";
            default: throw new IllegalStateException("depth status " + depthStatus);
        }
    }

    void setDepthMode(int mode) {
        depthMode = mode;
    }

    void setDepthStrength(int value) {
        depthStrength = Math.max(0, Math.min(250, value));
    }

    void setDepthPosition(int value) {
        depthPosition = Math.max(-100, Math.min(100, value));
    }

    volatile boolean localSr = HomePrefs.DEF_LOCAL_SR;
    volatile int upscaleMode = HomePrefs.DEF_UPSCALE_MODE;
    volatile boolean hardwareMipmap = true;
    public volatile float sharpness = HomePrefs.DEF_SHARPNESS;
    public volatile boolean enableDistortion = true;
    public volatile boolean stabilizationEnabled = true;
    public volatile float cinemaDim = 1.0f;
    public volatile long settingsVersion = 1L;
    public volatile float screenDistance = 2.4f;
    public volatile float screenWidth = 2.4f;
    public volatile float screenCurvature = 0.35f;
    public volatile float screenPitchDeg = 0.0f;
    public volatile int cinemaLockMode = VrEngineNative.LOCK_SPACE;
    public volatile boolean rollLock = true;
    public volatile float predictLeadMs = 20.0f;
    public volatile boolean forcePortrait = false;
    public volatile int phoneStereoMode = VrEngineNative.STEREO_2D; // Live 3D format for YouTube/Bilibili cast (starts 2D)
    public volatile boolean phoneSwapEyes = false;
    public volatile boolean phoneCrop169 = true; // Auto-strip 16:10 Y700 / 20:9 phone black bars in 3D cast
    public volatile boolean phoneTheaterMode = HomePrefs.DEF_PHONE_THEATER; // SteamVR-style 7.5m giant dark void mode
    public volatile int cinemaStereoMode = HomePrefs.DEF_STEREO_MODE;
    private volatile boolean cinemaAutoSize;
    private volatile float vr180Top;
    // Requests are replaced on a new source or explicit user selection.
    private static final class LayoutProbe {
        final boolean detectLayout;
        long nextSampleMs;
        LayoutProbe(boolean detect) { detectLayout = detect; }
    }
    private volatile LayoutProbe phoneProbe, cinemaProbe;
    public volatile boolean cinemaSwapEyes = false;
    public volatile boolean requirePulsar = false;
    public volatile boolean gazeMode = false;
    public volatile int controlMode = VrEngineNative.CTRL_6DOF_DUAL;
    public volatile String cf20Address = "";
    private volatile boolean cf20Connected = false;
    private volatile int cf20Battery = -1;
    private volatile float cf20Hz = 0.0f;
    private volatile String cf20StatusText = "未连接";
    private Cf20BleDriver cf20Driver;
    private long lastCf20ClickMonoMs = 0L;
    private boolean cf20DepthClickActive = false;
    private boolean cf20ConfirmAsPrimary = false;
    private static final long CF20_SEEK_REPEAT_INITIAL_MS = 650L;
    private static final long CF20_SEEK_REPEAT_INTERVAL_MS = 550L;
    private boolean cf20SeekClickConsumed = false;
    private boolean cf20SeekForward = true;
    private final Runnable cf20SeekRepeatRunnable = new Runnable() {
        @Override
        public void run() {
            if (!cf20SeekClickConsumed || suspendedForImmersive || controlMode != VrEngineNative.CTRL_CF20) {
                return;
            }
            if (!cinemaWinVisible && ((hudOverlay != null && !hudOverlay.isCollapsed())
                    || !(phoneWinVisible && isPhoneLandscape()))) {
                cf20SeekClickConsumed = false;
                return;
            }
            seekVideoHorizontal(cf20SeekForward);
            mainHandler.postDelayed(this, CF20_SEEK_REPEAT_INTERVAL_MS);
        }
    };
    public volatile boolean screenInteract = false;
    public volatile boolean phoneScreenDimActive = false;
    private View phoneDimOverlayView = null;
    private long phoneScreenDimEnabledUptimeMs = 0L;
    public volatile boolean hudVisible = true;
    public volatile boolean hz90Preferred = true;
    public volatile boolean ctrlModelPreview = false;
    private AudioManager audioManager;
    private final AudioDeviceCallback audioDeviceCallback = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
            notifyStatus();
            markHudDirty();
        }
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
            notifyStatus();
            markHudDirty();
        }
    };
    public volatile boolean ctrlModelPreviewShowHand = false;
    public volatile String savedPcHost = "192.168.1.100";
    public volatile int savedPcPort = 19090;
    public volatile String savedCinemaUrl = "";
    private volatile String cinemaTitle = "未选择本地视频";
    private volatile boolean suspendedForImmersive = false;
    private volatile boolean resumeCf20AfterImmersive = false;
    private volatile boolean resumeCinemaAfterImmersive = false;
    private volatile String immersiveAppLabel = "";

    private volatile boolean phoneWinVisible = true;
    private volatile boolean cinemaWinVisible = false;
    private volatile boolean pcWinVisible = false;
    private float theaterBlend = 0f; // Render-thread smooth transition 0..1 for Theater Mode
    private volatile float pcAspect = 16f / 9f;
    private volatile int pcW = 1920, pcH = 1080;
    private volatile String displayInfo = "未连接外屏（可用单屏预览）";
    private volatile String extraInfo = "";

    private final BroadcastReceiver screenWakeReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (intent == null || !Intent.ACTION_SCREEN_ON.equals(intent.getAction())) return;
            if (!suspendedForImmersive && controlMode == VrEngineNative.CTRL_CF20) {
                VrEngineNative.requestCf20WakeAlign();
            }
        }
    };
    private boolean screenWakeReceiverRegistered = false;

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int displayId) {
            if (DebugLogger.isEnabled()) logDisplayModeChange("ADDED", displayId);
            mainHandler.post(() -> tryAttachExternalDisplay());
        }
        @Override public void onDisplayRemoved(int displayId) {
            if (DebugLogger.isEnabled()) DebugLogger.logf("DISPLAY", "REMOVED id=%d", displayId);
            mainHandler.post(() -> tryAttachExternalDisplay());
        }
        @Override public void onDisplayChanged(int displayId) {
            if (suspendedForImmersive) return;
            if (DebugLogger.isEnabled()) logDisplayModeChange("CHANGED", displayId);
            if (displayId == Display.DEFAULT_DISPLAY) {
                if (captureFullDisplay && phoneVirtualDisplay != null) {
                    resizePhoneVirtualDisplayIfNeeded(defaultPhoneCaptureSpec());
                }
            } else if (presentation != null && presentation.getDisplay().getDisplayId() == displayId) {
                Display d = displayManager != null ? displayManager.getDisplay(displayId) : null;
                if (d != null) {
                    Display.Mode m = d.getMode();
                    float hz = m != null ? m.getRefreshRate() : d.getRefreshRate();
                    if (hz >= 50f && hz <= 180f) {
                        targetRefreshHz = hz;
                    }
                }
            }
        }
    };

    private void logDisplayModeChange(String ev, int displayId) {
        if (displayManager == null) return;
        Display d = displayManager.getDisplay(displayId);
        if (d == null) return;
        Display.Mode m = d.getMode();
        DebugLogger.logf("DISPLAY", "%s id=%d name=%s mode=%d (%dx%d@%.2fHz)",
            ev, displayId, d.getName(), m != null ? m.getModeId() : -1,
            m != null ? m.getPhysicalWidth() : 0, m != null ? m.getPhysicalHeight() : 0,
            m != null ? m.getRefreshRate() : d.getRefreshRate());
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        DebugLogger.installCrashHandler(this);
        HomePrefs.applyToService(HomePrefs.load(this), this);
        VrEngineNative.create();
        displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        usbDriver = new Cv10UsbDriver(this);
        cinemaPlayer = new CinemaPlayer(this);
        lanStreamProxy = new LanStreamProxy();
        if (audioManager != null) {
            audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler);
        }
        try {
            IntentFilter wakeFilter = new IntentFilter(Intent.ACTION_SCREEN_ON);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenWakeReceiver, wakeFilter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(screenWakeReceiver, wakeFilter);
            }
            screenWakeReceiverRegistered = true;
        } catch (Throwable ignored) {}
        pcDesktop = new PcDesktopClient();
        pulsarClient = new PulsarPoseClient();
        pulsarClient.setInputListener(new PulsarPoseClient.InputListener() {
            private final long[] lastTapClickMonoMs = new long[2];

            @Override public void onControllerClick(int handSlot, int rawButtons) {
                // Click vs Hold-Drag disambiguation is handled atomically on release in onControllerButtonState
            }

            @Override public void onControllerButtonState(int handSlot, boolean pressed, int rawButtons) {
                if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_6DOF_DUAL) return;
                long monoMs = System.nanoTime() / 1_000_000L;
                float[] r = VrEngineNative.handleControllerButton(handSlot, pressed);
                flushNativeInteractionTraces();
                int outcome   = (r != null && r.length >= 11) ? Math.round(r[0]) : VrEngineNative.CLICK_EMPTY;
                int slot      = (r != null && r.length >= 11) ? Math.round(r[1]) : -1;
                float u       = (r != null && r.length >= 11) ? r[2] : 0.5f;
                float v       = (r != null && r.length >= 11) ? r[3] : 0.5f;
                int pressSlot = (r != null && r.length >= 11) ? Math.round(r[4]) : -1;
                float pressU  = (r != null && r.length >= 11) ? r[5] : 0.5f;
                float pressV  = (r != null && r.length >= 11) ? r[6] : 0.5f;
                int visSlot   = (r != null && r.length >= 11) ? Math.round(r[7]) : -1;
                float visU    = (r != null && r.length >= 11) ? r[8] : 0.5f;
                float visV    = (r != null && r.length >= 11) ? r[9] : 0.5f;
                long holdMs   = (r != null && r.length >= 11) ? Math.round(r[10]) : 0L;

                if (pressed) {
                    DebugLogger.logf("CLICK",
                        "PRESS monoMs=%d hand=%d rawBtn=0x%08x outcome=%s hit=%s(%.4f,%.4f) vis=%s(%.4f,%.4f)",
                        monoMs, handSlot, rawButtons, clickOutcomeName(outcome),
                        slotName(slot), u, v, slotName(visSlot), visU, visV);
                    return;
                }

                DebugLogger.logf("CLICK",
                    "RELEASE monoMs=%d hand=%d rawBtn=0x%08x outcome=%s holdMs=%d hit=%s(%.4f,%.4f) press=%s(%.4f,%.4f) vis=%s(%.4f,%.4f)",
                    monoMs, handSlot, rawButtons, clickOutcomeName(outcome), holdMs,
                    slotName(slot), u, v, slotName(pressSlot), pressU, pressV,
                    slotName(visSlot), visU, visV);

                if (outcome == VrEngineNative.CLICK_OK && slot >= 0 && handSlot >= 0 && handSlot < 2) {
                    if (monoMs - lastTapClickMonoMs[handSlot] > 180L) {
                        lastTapClickMonoMs[handSlot] = monoMs;
                        // Dispatch strictly using the pressing hand's immutable (slot, u, v) — NEVER re-read global hover!
                        mainHandler.post(() -> dispatchClickAt(
                            handSlot, slot, u, v, rawButtons, visSlot, visU, visV, monoMs, "6DOF_BTN"));
                    } else {
                        DebugLogger.logf("CLICK", "DEBOUNCE monoMs=%d hand=%d slot=%s(%.4f,%.4f)",
                            monoMs, handSlot, slotName(slot), u, v);
                    }
                }
            }

            @Override public void onControllerSessionReset() {
                long monoMs = System.nanoTime() / 1_000_000L;
                DebugLogger.logf("CLICK", "SESSION_RESET monoMs=%d outcome=LOST (6DoF session reset, no click dispatched)", monoMs);
                // Ensure CV10 3DoF HID tracking is alive after PULSAR disconnects so user is never stuck in 0DoF
                if (!requirePulsar && usbDriver != null) {
                    usbDriver.ensureTrackingAlive();
                    if (hudOverlay != null) {
                        hudOverlay.showToast("PULSAR 6DoF 已断开，已切回 CV10 3DoF");
                    }
                } else if (requirePulsar && hudOverlay != null) {
                    hudOverlay.showToast("PULSAR 6DoF 已中断（当前仅依赖 6DoF，可在菜单切回 3DoF）");
                }
                notifyStatus();
            }

            @Override public void onControllerStickAxis(int handSlot, float stickX, float stickY) {
                if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_6DOF_DUAL) return;
                VrEngineNative.setControllerStick(handSlot, stickX, stickY);
            }

            @Override public void onControllerStickSwipe(boolean up) {
                if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_6DOF_DUAL) return;
                VrAccessibilityService acc = VrAccessibilityService.getInstance();
                if (acc != null) acc.swipeFeedNext(up);
            }

            @Override public void onControllerStickHorizontal(int handSlot, boolean right) {
                if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_6DOF_DUAL) return;
                mainHandler.post(() -> {
                    if (cinemaWinVisible) {
                        cinemaPlayer.seekDeltaMs(right ? 15000 : -15000);
                        if (hudOverlay != null) hudOverlay.showToast(right ? "快进 15 秒" : "快退 15 秒");
                    } else if (phoneWinVisible && !right) {
                        VrAccessibilityService acc = VrAccessibilityService.getInstance();
                        if (acc != null) acc.actionBack();
                    }
                });
            }

            @Override public void onGesturePinchState(int handSlot, boolean pressed) {
                if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_GESTURE) return;
                long monoMs = System.nanoTime() / 1_000_000L;
                float[] r = VrEngineNative.handleGesturePinch(handSlot, pressed);
                int outcome   = (r != null && r.length >= 11) ? Math.round(r[0]) : VrEngineNative.CLICK_EMPTY;
                int slot      = (r != null && r.length >= 11) ? Math.round(r[1]) : -1;
                float u       = (r != null && r.length >= 11) ? r[2] : 0.5f;
                float v       = (r != null && r.length >= 11) ? r[3] : 0.5f;
                int pressSlot = (r != null && r.length >= 11) ? Math.round(r[4]) : -1;
                float pressU  = (r != null && r.length >= 11) ? r[5] : u;
                float pressV  = (r != null && r.length >= 11) ? r[6] : v;
                int visSlot   = (r != null && r.length >= 11) ? Math.round(r[7]) : slot;
                float visU    = (r != null && r.length >= 11) ? r[8] : u;
                float visV    = (r != null && r.length >= 11) ? r[9] : v;
                long holdMs   = (r != null && r.length >= 11) ? Math.round(r[10]) : 0L;

                if (pressed) {
                    DebugLogger.logf("GESTURE",
                        "PINCH_DOWN monoMs=%d hand=%d outcome=%s hit=%s(%.4f,%.4f)",
                        monoMs, handSlot, clickOutcomeName(outcome), slotName(slot), u, v);
                    return;
                }

                DebugLogger.logf("GESTURE",
                    "PINCH_UP monoMs=%d hand=%d outcome=%s holdMs=%d hit=%s(%.4f,%.4f) press=%s(%.4f,%.4f)",
                    monoMs, handSlot, clickOutcomeName(outcome), holdMs,
                    slotName(slot), u, v, slotName(pressSlot), pressU, pressV);

                if (outcome != VrEngineNative.CLICK_OK || slot < 0 || handSlot < 0 || handSlot > 1) return;

                // Ignore brief taps on external handles (4-corner arcs or bottom drag bar)
                if ((slot == VrEngineNative.SLOT_PHONE_APP || slot == VrEngineNative.SLOT_PC_DESKTOP
                        || slot == VrEngineNative.SLOT_CINEMA_3D)
                        && (isOutsideScreenUv(pressU, pressV) || isOutsideScreenUv(u, v))) {
                    return;
                }

                // Pinch-drag swipe inside projected phone screen
                if (slot == VrEngineNative.SLOT_PHONE_APP && pressSlot == VrEngineNative.SLOT_PHONE_APP) {
                    double dragDist = Math.hypot(u - pressU, v - pressV);
                    if (dragDist >= 0.035) {
                        if (monoMs - lastTapClickMonoMs[handSlot] <= 120L) return;
                        lastTapClickMonoMs[handSlot] = monoMs;
                        float[] p0 = mapPhoneWindowUv(pressU, pressV);
                        float[] p1 = mapPhoneWindowUv(u, v);
                        long swipeDur = Math.max(110L, Math.min(600L, holdMs > 0L ? holdMs : 220L));
                        mainHandler.post(() -> {
                            VrAccessibilityService acc = VrAccessibilityService.getInstance();
                            if (acc != null) {
                                boolean ok = acc.swipeNormalized(p0[0], p0[1], p1[0], p1[1], swipeDur);
                                DebugLogger.logf("GESTURE",
                                    "PINCH_SWIPE hand=%d uv=(%.3f,%.3f)->(%.3f,%.3f) dur=%dms ok=%s",
                                    handSlot, pressU, pressV, u, v, swipeDur, ok);
                            } else if (hudOverlay != null) {
                                hudOverlay.showToast("请先开启无障碍手势服务才能拖拽滑动手机");
                            }
                        });
                        return;
                    }
                }

                if (monoMs - lastTapClickMonoMs[handSlot] > 180L) {
                    lastTapClickMonoMs[handSlot] = monoMs;
                    mainHandler.post(() -> dispatchClickAt(
                        handSlot, slot, u, v, 0, visSlot, visU, visV, monoMs, "GESTURE_PINCH"));
                }
            }

            @Override public void onGestureSessionReset() {
                DebugLogger.log("GESTURE", "PLSH 手势会话已结束或超时（已清理裸手与捏合状态，不合成点击）");
                if (controlMode == VrEngineNative.CTRL_GESTURE && hudOverlay != null) {
                    hudOverlay.showToast("PULSAR 裸手手势流已断开");
                }
                notifyStatus();
            }
        });
        VrEngineNative.setControlMode(controlMode);
        pulsarClient.setGestureModeActive(controlMode == VrEngineNative.CTRL_GESTURE);
        pulsarClient.start();
        cf20Driver = new Cf20BleDriver(this, buildCf20Listener());
        if (controlMode == VrEngineNative.CTRL_CF20 && !cf20Address.isEmpty()) {
            cf20Driver.start(cf20Address);
        }
        hudOverlay = new VrHudOverlay(this, buildHudActions());

        startAsForeground(false);
        if (displayManager != null) {
            displayManager.registerDisplayListener(displayListener, mainHandler);
        }
        if (Runtime82Importer.isInstalled(this)) {
            extraInfo = VrEngineNative.load6DofRuntime(Runtime82Importer.getRuntimeDir(this).getAbsolutePath());
        }
        loadBundledControllerModelsAsync();
        usbDriver.startTracking(false);
        tryAttachExternalDisplay();
    }

    private void loadBundledControllerModelsAsync() {
        new Thread(() -> {
            try {
                // Stage 1: load original L_handle & R_handle meshes + textures only (virtual hand OOB_Hand hidden)
                boolean lh = loadAssetMesh(0, 0, "models/left_handle.pvm");
                boolean rh = loadAssetMesh(1, 0, "models/right_handle.pvm");
                boolean lt = loadAssetTexture(0, "models/left_handle.jpg");
                boolean rt = loadAssetTexture(1, "models/right_handle.jpg");
                String st = VrEngineNative.getControllerModelStatus();
                Log.i(TAG, "Controller models loaded: L=" + lh + "/tex=" + lt
                    + " R=" + rh + "/tex=" + rt + " | " + st);
                DebugLogger.logf("MODEL", "load L=%s/tex=%s R=%s/tex=%s | %s",
                    lh, lt, rh, rt, st);
            } catch (Throwable t) {
                Log.w(TAG, "loadBundledControllerModelsAsync failed", t);
                DebugLogger.log("MODEL", "load failed: " + t);
            }
        }, "PulsarModelLoader").start();
    }

    private boolean loadAssetMesh(int handIdx, int meshKind, String assetPath) {
        try (InputStream is = getAssets().open(assetPath)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(65536);
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
            return VrEngineNative.loadControllerMesh(handIdx, meshKind, baos.toByteArray());
        } catch (Throwable t) {
            Log.w(TAG, "Failed to load mesh asset " + assetPath, t);
            return false;
        }
    }

    private boolean loadAssetTexture(int handIdx, String assetPath) {
        Bitmap bmp = null;
        try (InputStream is = getAssets().open(assetPath)) {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            opts.inPremultiplied = false;
            bmp = BitmapFactory.decodeStream(is, null, opts);
            if (bmp == null) return false;
            if (bmp.getConfig() != Bitmap.Config.ARGB_8888) {
                Bitmap conv = bmp.copy(Bitmap.Config.ARGB_8888, false);
                bmp.recycle();
                bmp = conv;
            }
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            ByteBuffer bb = ByteBuffer.allocate(w * h * 4);
            bmp.copyPixelsToBuffer(bb);
            return VrEngineNative.loadControllerTexture(handIdx, w, h, bb.array());
        } catch (Throwable t) {
            Log.w(TAG, "Failed to load texture asset " + assetPath, t);
            return false;
        } finally {
            if (bmp != null) bmp.recycle();
        }
    }

    public void setControllerModelPreview(boolean enabled, boolean showVirtualHand) {
        ctrlModelPreview = enabled;
        ctrlModelPreviewShowHand = showVirtualHand;
        VrEngineNative.setControllerModelPreview(enabled, showVirtualHand);
        DebugLogger.logf("MODEL", "preview enabled=%s showVirtualHand=%s | %s",
            enabled, showVirtualHand, VrEngineNative.getControllerModelStatus());
    }

    public String getControllerModelStatus() {
        return VrEngineNative.getControllerModelStatus();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    public void setStatusListener(StatusListener l) {
        this.statusListener = l;
        notifyStatus();
    }

    public void setUiBridge(HostUiBridge bridge) {
        this.uiBridge = bridge;
    }

    public PulsarPoseClient getPulsarClient() { return pulsarClient; }
    public Cf20BleDriver getCf20Driver() { return cf20Driver; }
    public VrHudOverlay getHudOverlay() { return hudOverlay; }

    public String getCf20SummaryText() {
        if (cf20Connected) {
            String bat = cf20Battery >= 0 ? (" · 电量 " + cf20Battery + "%") : "";
            String hz = cf20Hz > 0.5f ? String.format(java.util.Locale.ROOT, " · %.0fHz", cf20Hz) : "";
            String pose = (cf20Driver != null && cf20Driver.hasValidPose()) ? " · 射线✓" : " · 等待姿态(晃动遥控器)";
            String cal = (cf20Driver != null && !cf20Driver.isCalibrationReady()) ? " · 建议静置/画8字校准" : "";
            return "已连接 (" + Cf20BleDriver.shortMac(cf20Address) + ")" + bat + hz + pose + cal;
        }
        if (cf20Address == null || cf20Address.isEmpty()) return "未配对（点扫描选择 CF20）";
        return cf20StatusText + " (" + Cf20BleDriver.shortMac(cf20Address) + ")";
    }

    public String getGestureSummaryText() {
        PulsarPoseClient.Snapshot ps = pulsarClient != null ? pulsarClient.state : null;
        if (ps != null && ps.gestureConnected) {
            String l = ps.gestureHand0Valid ? (ps.gesturePinch0 ? "左手捏合" : "左手✓") : "左手-";
            String r = ps.gestureHand1Valid ? (ps.gesturePinch1 ? "右手捏合" : "右手✓") : "右手-";
            String hz = ps.gestureHz > 0 ? (" · " + ps.gestureHz + "Hz") : "";
            return "手势流在线 · " + l + " / " + r + hz;
        }
        return "等待 PULSAR 启动手势（物理手柄已互斥断开）";
    }

    public void setControlModeUser(int mode) {
        int clamped = Math.max(0, Math.min(3, mode));
        controlMode = clamped;
        gazeMode = (clamped == VrEngineNative.CTRL_GAZE);
        VrEngineNative.setControlMode(clamped);
        if (pulsarClient != null) {
            pulsarClient.setGestureModeActive(clamped == VrEngineNative.CTRL_GESTURE);
        }
        if (clamped == VrEngineNative.CTRL_CF20) {
            boolean autoPicked = false;
            if ((cf20Address == null || cf20Address.isEmpty()) && cf20Driver != null) {
                String bonded = cf20Driver.findBondedCf20Address();
                if (!bonded.isEmpty()) {
                    cf20Address = bonded;
                    autoPicked = true;
                }
            }
            if (cf20Driver != null && !cf20Address.isEmpty()) {
                cf20Driver.start(cf20Address);
            }
            if (hudOverlay != null) {
                if (autoPicked) {
                    hudOverlay.showToast("已切到 CF20 并自动连接已配对设备 " + Cf20BleDriver.shortMac(cf20Address));
                } else {
                    hudOverlay.showToast(cf20Address.isEmpty()
                        ? "已切到 CF20 遥控器（请在手机端扫描配对）"
                        : "已切到 CF20 遥控器模式（独立于头显追踪）");
                }
            }
        } else {
            clearCf20ClickFlags();
            if (cf20Driver != null && cf20Driver.isConnected()) {
                cf20Driver.stop();
            }
            VrEngineNative.setCf20Disconnected();
            if (hudOverlay != null) {
                if (clamped == VrEngineNative.CTRL_GAZE) {
                    hudOverlay.showToast("已切到注视操作（盯1秒点击，仅空间悬停生效）");
                } else if (clamped == VrEngineNative.CTRL_GESTURE) {
                    hudOverlay.showToast("已切到裸手手势模式（物理手柄已互斥断开）");
                } else {
                    hudOverlay.showToast("已切到 6DoF 双手柄模式");
                }
            }
        }
        saveSettings();
        notifyStatus();
    }

    public void setCf20AddressAndConnect(String address) {
        cf20Address = address == null ? "" : address.trim().toUpperCase(java.util.Locale.ROOT);
        controlMode = VrEngineNative.CTRL_CF20;
        gazeMode = false;
        VrEngineNative.setControlMode(controlMode);
        if (pulsarClient != null) pulsarClient.setGestureModeActive(false);
        if (cf20Driver != null) {
            cf20Driver.start(cf20Address);
        }
        saveSettings();
        notifyStatus();
    }

    public void recenterCf20() {
        VrEngineNative.recenterCf20();
        if (hudOverlay != null) hudOverlay.showToast("CF20 射线已对齐当前视线");
    }

    public void reconnectCf20() {
        if (cf20Driver != null && !cf20Address.isEmpty()) {
            cf20Driver.reconnectNow();
            if (hudOverlay != null) hudOverlay.showToast("正在重连 CF20…");
        } else if (hudOverlay != null) {
            hudOverlay.showToast("请先在手机端扫描配对 CF20");
        }
    }

    public void disconnectCf20() {
        if (cf20Driver != null) cf20Driver.stop();
        VrEngineNative.setCf20Disconnected();
        notifyStatus();
    }

    private void clearCf20ClickFlags() {
        cf20DepthClickActive = false;
        cf20ConfirmAsPrimary = false;
        cf20SeekClickConsumed = false;
        mainHandler.removeCallbacks(cf20SeekRepeatRunnable);
        mainHandler.removeCallbacks(cinemaSleepChecker);
        VrEngineNative.setCf20StickY(0.0f);
        VrAccessibilityService acc = VrAccessibilityService.getInstance();
        if (acc != null) acc.endTouchScroll(true);
    }

    private static boolean isOutsideScreenUv(float u, float v) {
        return u < 0.0f || u > 1.0f || v < 0.0f || v > 1.0f;
    }

    // The two eyes share the same framing. A pointer targets their midpoint.
    private static float depthSourceCoord(float uv, float inset) {
        return inset + uv * (1f - 2f * inset);
    }

    private float[] mapPhoneWindowUv(float u, float v) {
        int sm = phoneStereoMode;
        boolean swap = phoneSwapEyes;
        int effEye = swap ? 1 : 0;
        float su = u, sv = v;
        if (sm == VrEngineNative.STEREO_2D) {
            float inset = VrEngineNative.getDepthInset(VrEngineNative.SLOT_PHONE_APP);
            su = depthSourceCoord(u, inset);
            sv = depthSourceCoord(v, inset);
        } else if (VrEngineNative.layoutOf(sm) == VrEngineNative.LAYOUT_SBS) {
            su = u * 0.5f + (effEye == 1 ? 0.5f : 0.0f);
        } else if (VrEngineNative.layoutOf(sm) == VrEngineNative.LAYOUT_OU) {
            sv = v * 0.5f + (effEye == 1 ? 0.5f : 0.0f);
        }
        float mappedU = Math.max(0f, Math.min(1f, phoneCropOffX + su * phoneCropScaleX));
        float mappedV = Math.max(0f, Math.min(1f, phoneCropOffY + sv * phoneCropScaleY));
        return new float[]{mappedU, mappedV};
    }

    private void dispatchCf20Primary(boolean pressed) {
        if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_CF20) return;
        long monoMs = System.nanoTime() / 1_000_000L;
        float[] r = VrEngineNative.handleCf20Button(pressed);
        if (pressed) return;
        int outcome   = (r != null && r.length >= 11) ? Math.round(r[0]) : VrEngineNative.CLICK_EMPTY;
        int slot      = (r != null && r.length >= 11) ? Math.round(r[1]) : -1;
        float u       = (r != null && r.length >= 11) ? r[2] : 0.5f;
        float v       = (r != null && r.length >= 11) ? r[3] : 0.5f;
        int pressSlot = (r != null && r.length >= 11) ? Math.round(r[4]) : -1;
        float pressU  = (r != null && r.length >= 11) ? r[5] : u;
        float pressV  = (r != null && r.length >= 11) ? r[6] : v;
        int visSlot   = (r != null && r.length >= 11) ? Math.round(r[7]) : slot;
        float visU    = (r != null && r.length >= 11) ? r[8] : u;
        float visV    = (r != null && r.length >= 11) ? r[9] : v;
        long holdMs   = (r != null && r.length >= 11) ? Math.round(r[10]) : 0L;
        if (outcome != VrEngineNative.CLICK_OK || slot < 0) return;

        // Ignore brief taps on external handles (4-corner arcs or bottom drag bar)
        if ((slot == VrEngineNative.SLOT_PHONE_APP || slot == VrEngineNative.SLOT_PC_DESKTOP
                || slot == VrEngineNative.SLOT_CINEMA_3D)
                && (isOutsideScreenUv(pressU, pressV) || isOutsideScreenUv(u, v))) {
            return;
        }

        // CF20 ray drag/swipe on the projected phone screen
        if (slot == VrEngineNative.SLOT_PHONE_APP && pressSlot == VrEngineNative.SLOT_PHONE_APP) {
            double dragDist = Math.hypot(u - pressU, v - pressV);
            if (dragDist >= 0.035) {
                if (monoMs - lastCf20ClickMonoMs <= 120L) return;
                lastCf20ClickMonoMs = monoMs;
                float[] p0 = mapPhoneWindowUv(pressU, pressV);
                float[] p1 = mapPhoneWindowUv(u, v);
                long swipeDur = Math.max(110L, Math.min(600L, holdMs > 0L ? holdMs : 220L));
                VrAccessibilityService acc = VrAccessibilityService.getInstance();
                if (acc != null) {
                    boolean ok = acc.swipeNormalized(p0[0], p0[1], p1[0], p1[1], swipeDur);
                    DebugLogger.logf("CLICK",
                        "CF20_SWIPE uv=(%.3f,%.3f)->(%.3f,%.3f) mapped=(%.3f,%.3f)->(%.3f,%.3f) dur=%dms ok=%s",
                        pressU, pressV, u, v, p0[0], p0[1], p1[0], p1[1], swipeDur, ok);
                } else if (hudOverlay != null) {
                    hudOverlay.showToast("请先开启无障碍手势服务才能拖拽滑动手机");
                }
                return;
            }
        }

        if (monoMs - lastCf20ClickMonoMs > 180L) {
            lastCf20ClickMonoMs = monoMs;
            dispatchClickAt(-1, slot, u, v, 0, visSlot, visU, visV, monoMs, "CF20_BTN");
        }
    }

    private void seekVideoHorizontal(boolean forward) {
        if (cinemaWinVisible) {
            cinemaPlayer.seekDeltaMs(forward ? 5000 : -5000);
            if (hudOverlay != null) hudOverlay.showToast(forward ? "快进 5 秒" : "快退 5 秒");
        } else if (phoneWinVisible) {
            VrAccessibilityService acc = VrAccessibilityService.getInstance();
            if (acc != null) {
                acc.swipeSeekHorizontal(forward);
                if (hudOverlay != null) hudOverlay.showToast(forward ? "投屏快进 5 秒 →" : "← 投屏快退 5 秒");
            } else if (hudOverlay != null) {
                hudOverlay.showToast("请先开启无障碍手势以支持投屏快进/快退");
            }
        }
    }

    private Cf20BleDriver.Listener buildCf20Listener() {
        return new Cf20BleDriver.Listener() {
            @Override public void onStateChanged(boolean conn, String status, int bat, float hz) {
                boolean wasConn = cf20Connected;
                cf20Connected = conn;
                cf20StatusText = status == null ? "" : status;
                cf20Battery = bat;
                cf20Hz = hz;
                if (!conn) {
                    clearCf20ClickFlags();
                    VrEngineNative.setCf20Disconnected();
                    if (wasConn && hudOverlay != null) {
                        hudOverlay.showToast("CF20 遥控器已断开");
                    }
                } else if (!wasConn && hudOverlay != null) {
                    hudOverlay.showToast("CF20 遥控器已连接");
                }
                notifyStatus();
            }

            @Override public void onPose(float qx, float qy, float qz, float qw) {
                if (!suspendedForImmersive && controlMode == VrEngineNative.CTRL_CF20) {
                    VrEngineNative.feedCf20Pose(qx, qy, qz, qw);
                }
            }

            @Override public void onPrimaryButton(boolean pressed) {
                dispatchCf20Primary(pressed);
            }

            @Override public void onConfirmButton(boolean pressed, boolean touched, int tx, int ty) {
                if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_CF20) return;
                if (pressed) {
                    if (VrEngineNative.isCf20OnScreenCorner()) {
                        if (touched && (ty < 115 || ty > 140)) {
                            cf20DepthClickActive = true;
                            VrEngineNative.setCf20StickY(ty < 115 ? 1.0f : -1.0f);
                        }
                        // Consume BTN_CONFIRM while Trigger holds a corner so it never triggers resize or double-press
                    } else {
                        boolean hudHovered = false;
                        if (hudVisible && hudOverlay != null && !hudOverlay.isCollapsed()) {
                            float[] hHit = VrEngineNative.getWindowHoveredHit(VrEngineNative.SLOT_HUD);
                            hudHovered = (hHit != null && hHit.length >= 1 && hHit[0] > 0.5f);
                        }
                        boolean allowSeek = cinemaWinVisible
                            ? !hudHovered
                            : (phoneWinVisible && isPhoneLandscape() && (hudOverlay == null || hudOverlay.isCollapsed()));
                        boolean isLeftRight = touched
                            && (tx < 100 || tx > 156)
                            && Math.abs(tx - 128) >= Math.abs(ty - 128);
                        if (allowSeek && isLeftRight) {
                            cf20SeekClickConsumed = true;
                            cf20SeekForward = (tx > 128);
                            seekVideoHorizontal(cf20SeekForward);
                            mainHandler.removeCallbacks(cf20SeekRepeatRunnable);
                            mainHandler.postDelayed(cf20SeekRepeatRunnable, CF20_SEEK_REPEAT_INITIAL_MS);
                        } else {
                            cf20ConfirmAsPrimary = true;
                            dispatchCf20Primary(true);
                        }
                    }
                } else {
                    if (cf20DepthClickActive) {
                        cf20DepthClickActive = false;
                        VrEngineNative.setCf20StickY(0.0f);
                    } else if (cf20SeekClickConsumed) {
                        cf20SeekClickConsumed = false;
                        mainHandler.removeCallbacks(cf20SeekRepeatRunnable);
                    } else if (cf20ConfirmAsPrimary) {
                        cf20ConfirmAsPrimary = false;
                        dispatchCf20Primary(false);
                    }
                }
            }

            @Override public void onConfirmMove(boolean touched, int tx, int ty) {
                if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_CF20) return;
                if (cf20DepthClickActive) {
                    VrEngineNative.setCf20StickY(!touched ? 0.0f : (ty < 115 ? 1.0f : (ty > 140 ? -1.0f : 0.0f)));
                } else if (cf20SeekClickConsumed) {
                    if (!touched || (tx >= 100 && tx <= 156)) {
                        mainHandler.removeCallbacks(cf20SeekRepeatRunnable);
                    } else {
                        cf20SeekForward = (tx > 128);
                    }
                }
            }

            @Override public void onBack() {
                if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_CF20) return;
                if (hudOverlay != null && !hudOverlay.isCollapsed()) {
                    if (hudOverlay.getActiveDrawer() != VrHudOverlay.DRAWER_NONE) {
                        hudOverlay.closeDrawer();
                    } else {
                        hudOverlay.setCollapsed(true);
                    }
                    return;
                }
                VrAccessibilityService acc = VrAccessibilityService.getInstance();
                if (acc != null) acc.actionBack();
            }

            @Override public void onBackLong() {
                if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_CF20) return;
                if (!phoneWinVisible) return;
                VrAccessibilityService acc = VrAccessibilityService.getInstance();
                if (acc != null) {
                    boolean ok = acc.actionHome();
                    DebugLogger.logf("CF20", "BACK_LONG -> GLOBAL_ACTION_HOME ok=%s", ok);
                    if (hudOverlay != null) {
                        hudOverlay.showToast(ok ? "已返回手机桌面" : "返回手机桌面失败");
                    }
                } else if (hudOverlay != null) {
                    hudOverlay.showToast("请先开启无障碍手势以支持返回手机桌面");
                }
            }

            @Override public void onHomeShort() {
                if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_CF20) return;
                toggleHud();
            }

            @Override public void onHomeLong() {
                if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_CF20) return;
                recenterView();
            }

            @Override public void onVolume(int delta) {
                if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_CF20) return;
                int pct = adjustMediaVolume(delta);
                if (hudOverlay != null) hudOverlay.showToast("音量 " + pct + "%");
            }

            // Linear CF20 touchpad scroll mapping:
            // Raw CF20 pad is 0..255 (~160 usable units per thumb sweep).
            // 0.00145 normalized screen units per raw unit -> ~14.5% screen travel per 100 units (linear & controllable).
            private static final float CF20_TOUCH_SCROLL_SCALE = 0.00145f;
            private boolean cf20TouchScrollRunning = false;
            private boolean cf20TouchScrollStarted = false;
            private float cf20ScrollAnchorU = 0.50f;
            private float cf20ScrollAnchorV = 0.50f;

            private float[] resolveCf20ScrollAnchor() {
                float[] hov = VrEngineNative.getWindowHoveredHit(VrEngineNative.SLOT_PHONE_APP);
                if (hov != null && hov.length >= 3 && hov[0] > 0.5f
                        && hov[1] >= 0.08f && hov[1] <= 0.92f
                        && hov[2] >= 0.10f && hov[2] <= 0.90f) {
                    float[] mapped = mapPhoneWindowUv(hov[1], hov[2]);
                    return new float[]{
                        Math.max(0.12f, Math.min(0.88f, mapped[0])),
                        Math.max(0.14f, Math.min(0.86f, mapped[1]))
                    };
                }
                return new float[]{0.50f, 0.50f};
            }

            private float[] scaleCf20Delta(int dx, int dy, int totalDx, int totalDy) {
                float du = dx * CF20_TOUCH_SCROLL_SCALE;
                float dv = dy * CF20_TOUCH_SCROLL_SCALE;
                // Gentle dominant-axis stabilization so vertical list scrolling does not drift horizontally
                int ax = Math.abs(totalDx);
                int ay = Math.abs(totalDy);
                if (ay > ax * 2.4f && ay >= 14) {
                    du *= 0.20f;
                } else if (ax > ay * 2.4f && ax >= 14) {
                    dv *= 0.20f;
                }
                return new float[]{du, dv};
            }

            @Override public void onTouchScrollStart(int tx, int ty) {
                cf20TouchScrollRunning = false;
                cf20TouchScrollStarted = false;
                if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_CF20) return;
                if (!phoneWinVisible) return;
                float[] anchor = resolveCf20ScrollAnchor();
                cf20ScrollAnchorU = anchor[0];
                cf20ScrollAnchorV = anchor[1];
                cf20TouchScrollRunning = true;
            }

            @Override public void onTouchScrollMove(int dx, int dy, int totalDx, int totalDy) {
                if (!cf20TouchScrollRunning || suspendedForImmersive || controlMode != VrEngineNative.CTRL_CF20) return;
                VrAccessibilityService acc = VrAccessibilityService.getInstance();
                if (acc == null) return;
                float[] d = scaleCf20Delta(dx, dy, totalDx, totalDy);
                if (!cf20TouchScrollStarted) {
                    cf20TouchScrollStarted = true;
                    acc.beginTouchScroll(cf20ScrollAnchorU, cf20ScrollAnchorV, d[0], d[1]);
                } else {
                    acc.moveTouchScroll(d[0], d[1]);
                }
            }

            @Override public void onTouchScrollEnd(int totalDx, int totalDy, long durationMs, boolean cancelled) {
                boolean wasStarted = cf20TouchScrollStarted;
                cf20TouchScrollRunning = false;
                cf20TouchScrollStarted = false;
                if (!wasStarted) return;
                VrAccessibilityService acc = VrAccessibilityService.getInstance();
                if (acc != null) acc.endTouchScroll(cancelled);
            }

            @Override public void onTouchSwipe(int dx, int dy) {
                // Fallback for ultra-fast single-packet flicks: strictly proportional & short (never a giant 56% fling)
                if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_CF20 || !phoneWinVisible) return;
                VrAccessibilityService acc = VrAccessibilityService.getInstance();
                if (acc == null) return;
                float[] anchor = resolveCf20ScrollAnchor();
                float[] d = scaleCf20Delta(dx, dy, dx, dy);
                float du = Math.max(-0.32f, Math.min(0.32f, d[0]));
                float dv = Math.max(-0.32f, Math.min(0.32f, d[1]));
                float u0 = Math.max(0.12f, Math.min(0.88f, anchor[0] - du * 0.35f));
                float v0 = Math.max(0.14f, Math.min(0.86f, anchor[1] - dv * 0.35f));
                float u1 = Math.max(0.08f, Math.min(0.92f, u0 + du));
                float v1 = Math.max(0.10f, Math.min(0.90f, v0 + dv));
                acc.swipeNormalized(u0, v0, u1, v1, 180L);
            }

            @Override public void onTouchTap() {
                if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_CF20) return;
                if (cinemaWinVisible && (hudOverlay == null || hudOverlay.isCollapsed())) {
                    boolean p = cinemaPlayer.togglePlayPause();
                    if (hudOverlay != null) hudOverlay.showToast(p ? "播放" : "暂停");
                }
            }
        };
    }

    public void toggleHud() {
        if (hudOverlay != null) {
            if (!hudVisible) {
                hudVisible = true;
                hudOverlay.setCollapsed(false);
            } else {
                hudOverlay.setCollapsed(!hudOverlay.isCollapsed());
            }
        }
    }

    public Cv10UsbDriver getUsbDriver() { return usbDriver; }

    public void refreshUsbTracking() {
        if (usbDriver != null) {
            usbDriver.startTracking(false);
            notifyStatus();
        }
    }

    /** Non-destructive USB tracking check for onResume() / mode switches (never tears down live CV10 IMU!). */
    public void ensureUsbTrackingAlive() {
        if (usbDriver != null) {
            usbDriver.ensureTrackingAlive();
            notifyStatus();
        }
    }

    /**
     * User-initiated lock mode switch (3DoF / Gimbal / 0DoF).
     * When switching to 3DoF or Gimbal while PULSAR 6DoF is NOT connected, automatically clears
     * requirePulsar (if left enabled) and ensures CV10 3DoF USB tracking is alive so the user
     * is never trapped in 0DoF.
     * @return true if requirePulsar was automatically cleared to restore 3DoF/Gimbal tracking
     */
    public boolean setCinemaLockModeUser(int mode) {
        int clamped = Math.max(0, Math.min(2, mode));
        cinemaLockMode = clamped;
        boolean clearedRequirePulsar = false;
        if (clamped != VrEngineNative.LOCK_FIXED_0DOF) {
            boolean pulsarLive = (pulsarClient != null && pulsarClient.state.head6Dof);
            if (!pulsarLive) {
                if (requirePulsar) {
                    requirePulsar = false;
                    clearedRequirePulsar = true;
                    DebugLogger.log("TRACK", "Auto-cleared requirePulsar on user switch to mode=" + clamped + " (PULSAR offline)");
                }
                if (usbDriver != null) {
                    usbDriver.ensureTrackingAlive();
                }
            }
        }
        saveSettings();
        notifyStatus();
        return clearedRequirePulsar;
    }

    public void saveSettings() {
        HomePrefs.saveFromService(this, this);
        settingsVersion++;
        markHudDirty();
    }

    public HomePrefs resetSpatialAndOptics() {
        HomePrefs p = HomePrefs.resetSpatialAndOptics(this, this);
        VrEngineNative.resetWindowScales();
        VrEngineNative.resetWindowDistanceOffsets();
        settingsVersion++;
        markHudDirty();
        DebugLogger.log("PREFS", "Reset spatial & optical settings to factory defaults");
        notifyStatus();
        return p;
    }

    public void recenterView() {
        VrEngineNative.recenter();
        DebugLogger.log("RECENTER", "Unified recenterView invoked");
        if (hudOverlay != null) hudOverlay.showToast("视角已回正");
    }

    public void setPhoneStereoMode(int mode) {
        phoneProbe = null;
        phoneStereoMode = Math.max(0, Math.min(VrEngineNative.STEREO_MAX, mode));
        if (VrEngineNative.projectionOf(mode) == VrEngineNative.PROJ_180) {
            phoneProbe = new LayoutProbe(false);
        } else {
            vr180Top = 0;
        }
        hideCinemaForPhoneCast();
        phoneWinVisible = true;
        settingsVersion++;
        markHudDirty();
    }

    public void setCinemaStereoMode(int mode) {
        cinemaProbe = null;
        cinemaAutoSize = false;
        cinemaStereoMode = Math.max(0, Math.min(VrEngineNative.STEREO_MAX, mode));
        saveSettings();
    }

    private int sizedMode(boolean phone, int projection, int layout) {
        int w = phone ? projW : cinemaPlayer.getVideoWidth();
        int h = phone ? projH : cinemaPlayer.getVideoHeight();
        return VrEngineNative.combineStereoMode(projection, layout, StereoLayout.fullSize(layout, w, h));
    }

    void selectProjection(boolean phone, int projection) {
        int current = phone ? phoneStereoMode : cinemaStereoMode;
        int layout = VrEngineNative.layoutOf(current);
        int mode = sizedMode(phone, projection, layout);
        if (phone) setPhoneStereoMode(mode);
        else setCinemaStereoMode(mode);
        // Like video2webxr, check the picture when entering a projection from mono.
        // EAC's rotated halves and circular fisheye images require an explicit layout.
        if (layout == VrEngineNative.LAYOUT_2D && (projection == VrEngineNative.PROJ_180
                || projection == VrEngineNative.PROJ_360 || projection == VrEngineNative.PROJ_FLAT)) {
            if (phone) phoneProbe = new LayoutProbe(true);
            else cinemaProbe = new LayoutProbe(true);
        }
    }

    void selectLayout(boolean phone, int layout) {
        int current = phone ? phoneStereoMode : cinemaStereoMode;
        int projection = VrEngineNative.projectionOf(current);
        int mode = sizedMode(phone, projection, layout);
        if (phone) setPhoneStereoMode(mode);
        else {
            setCinemaStereoMode(mode);
            cinemaAutoSize = projection == VrEngineNative.PROJ_FLAT;
        }
    }

    private void inspectFrame(boolean phone, LayoutProbe request, int slot) {
        if (request == null || !winHasFrame[slot]) return;
        // Don't classify our own settings panel when the user switches modes from the tablet.
        if (phone && MainActivity.controlsVisible) return;
        long now = SystemClock.uptimeMillis();
        if (now < request.nextSampleMs) return;
        byte[] pixels = VrEngineNative.readStereoProbe(slot);
        StereoLayout sample = pixels == null ? null : new StereoLayout(pixels);
        if (sample != null && sample.layout == StereoLayout.UNDECIDED) {
            request.nextSampleMs = now + 250; // avoid synchronous readback every frame during fades
            return;
        }
        request.nextSampleMs = Long.MAX_VALUE;
        mainHandler.post(() -> {
            if (request != (phone ? phoneProbe : cinemaProbe)) return;
            if (phone) phoneProbe = null;
            else cinemaProbe = null;
            if (sample == null) {
                DebugLogger.log("STEREO", "OES read failed, slot=" + slot);
                hudOverlay.showToast("读取画面失败，请手动选择片源排列");
                return;
            }
            int current = phone ? phoneStereoMode : cinemaStereoMode;
            int projection = VrEngineNative.projectionOf(current);
            if (phone && projection == VrEngineNative.PROJ_180) vr180Top = sample.top;
            if (!request.detectLayout) return;
            int mode = sizedMode(phone, projection, sample.layout);
            if (phone) phoneStereoMode = mode;
            else {
                cinemaStereoMode = mode;
                cinemaAutoSize = projection == VrEngineNative.PROJ_FLAT;
            }
            settingsVersion++;
            markHudDirty();
            hudOverlay.showToast("画面识别 · " + VrEngineNative.stereoShortName(mode));
        });
    }

    public void setCinemaDimEnabled(boolean dim) {
        cinemaDim = dim ? 0.14f : 1.0f;
        saveSettings();
        if (hudOverlay != null) {
            hudOverlay.showToast(dim ? "影院暗场已开启" : "已恢复银河星空");
        }
    }

    public void toggleCinemaDim() {
        setCinemaDimEnabled(cinemaDim >= 0.5f);
    }

    public void setRefreshMode(boolean hz90) {
        hz90Preferred = hz90;
        saveSettings();
        String msg = usbDriver.setCv10RefreshMode(hz90);
        extraInfo = msg;
        if (hudOverlay != null) hudOverlay.showToast(hz90 ? "已发送 CV10 90Hz 指令" : "已切换 70Hz 指令");
        notifyStatus();
    }

    public void setScreenWidth(float w) {
        screenWidth = Math.max(1.2f, Math.min(10.0f, w));
        VrEngineNative.resetWindowScales();
        saveSettings();
    }

    public void setScreenDistance(float d) {
        screenDistance = Math.max(1.2f, Math.min(10.0f, d));
        VrEngineNative.resetWindowDistanceOffsets();
        saveSettings();
    }

    public void setScreenCurvature(float c) {
        screenCurvature = Math.max(0.0f, Math.min(0.80f, c));
        saveSettings();
    }

    public void setIpdMm(float mm) {
        ipdMm = Math.max(55f, Math.min(80f, mm));
        saveSettings();
    }

    void setLocalSr(boolean enabled) {
        setUpscaleMode(enabled ? VrEngineNative.UPSCALE_LOCAL_SR : VrEngineNative.UPSCALE_FSR1);
    }

    public void setUpscaleMode(int mode) {
        upscaleMode = Math.max(0, Math.min(3, mode));
        localSr = (upscaleMode == VrEngineNative.UPSCALE_LOCAL_SR);
        saveSettings();
    }

    void setHardwareMipmap(boolean enabled) {
        hardwareMipmap = enabled;
        saveSettings();
    }

    public void setSharpness(float s) {
        sharpness = Math.max(0.0f, Math.min(1.0f, s));
        saveSettings();
    }

    public void setDistortionEnabled(boolean en) {
        enableDistortion = en;
        saveSettings();
    }

    public void setScreenInteractEnabled(boolean en) {
        screenInteract = en;
        saveSettings();
    }

    private void hideCinemaForPhoneCast() {
        cinemaLoadSeq++;
        cinemaLoading = false;
        cinemaOverlayState = VrEngineNative.CINEMA_OVERLAY_NONE;
        autoSubAttemptedTitle = "";
        cachedOnlineSubIdx = -1;
        if (cinemaWinVisible || (cinemaPlayer != null && cinemaPlayer.isPlaying())) {
            cinemaPlayer.stop();
            if (lanStreamProxy != null) lanStreamProxy.clearAll();
            cinemaWinVisible = false;
            cinemaDim = 1.0f;
            DebugLogger.log("CINEMA", "Auto-stopped cinema for phone projection");
        }
    }

    private void stopPhoneProjectionForCinema() {
        if (isPhoneCapturing()) {
            stopPhoneProjection();
            DebugLogger.log("PROJ", "Auto-stopped phone projection for cinema playback");
        }
        phoneWinVisible = false;
        pcWinVisible = false;
    }

    public void switchToPhoneScreen() {
        hideCinemaForPhoneCast();
        phoneWinVisible = true;
        settingsVersion++;
        markHudDirty();
    }

    public String getStatusSummary() {
        PulsarPoseClient.Snapshot ps = pulsarClient != null ? pulsarClient.state : null;
        String pulsarStr;
        if (ps != null && ps.connected) {
            if (ps.head6Dof) {
                pulsarStr = "PULSAR 6DoF 已定位 (头姿 " + ps.hz + "Hz · UDP " + ps.packetHz + "包/s · 左手"
                    + (ps.hand1Valid ? (ps.hand1State >= 2 ? "光学✓" : "惯性✓") : "-")
                    + " 右手" + (ps.hand2Valid ? (ps.hand2State >= 2 ? "光学✓" : "惯性✓") : "-") + ")";
            } else {
                pulsarStr = "PULSAR UDP 已连 (UDP " + ps.packetHz + "包/s · 等待首次 6DoF 头姿定位)";
            }
        } else {
            pulsarStr = requirePulsar
                ? "等待 PULSAR 6DoF 推送 (127.0.0.1:28082)"
                : ("未联动 PULSAR（当前回落 " + usbDriver.getStatus() + "）");
        }
        float[] dbg = VrEngineNative.getImuDebug();
        String imuLine = (dbg != null && dbg.length >= 13 && dbg[0] > 0)
            ? String.format(java.util.Locale.ROOT,
                "\nCV10 IMU: pkt=%.0f dt=%.1fms A=(%.2f,%.2f,%.2f) G=(%.1f,%.1f,%.1f) bias=(%.2f,%.2f,%.2f)",
                dbg[1], dbg[3], dbg[4], dbg[5], dbg[6], dbg[7], dbg[8], dbg[9], dbg[10], dbg[11], dbg[12])
            : "";
        String ctrlStr;
        if (controlMode == VrEngineNative.CTRL_GAZE) ctrlStr = "注视操作";
        else if (controlMode == VrEngineNative.CTRL_CF20) ctrlStr = "CF20 遥控器 (" + getCf20SummaryText() + ")";
        else if (controlMode == VrEngineNative.CTRL_GESTURE) ctrlStr = "裸手手势 (" + getGestureSummaryText() + ")";
        else ctrlStr = "6DoF 双手柄";
        return "显示: " + displayInfo
            + "\n操控: " + ctrlStr
            + "\n追踪: " + pulsarStr
            + imuLine
            + (extraInfo.isEmpty() ? "" : "\n状态: " + extraInfo)
            + "\n无障碍手势: " + (VrAccessibilityService.isConnected() ? "已启用" : "未启用（用于射线点按/刷抖音）");
    }

    private void notifyStatus() {
        StatusListener l = statusListener;
        if (l != null) mainHandler.post(() -> l.onStatusChanged(getStatusSummary()));
    }

    private void startAsForeground(boolean withMediaProjection) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CH_ID, "PULSAR Home VR 引擎", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, CH_ID)
            : new Notification.Builder(this);
        Notification n = nb.setContentTitle("PULSAR Home 空间桌面运行中")
            .setContentText("保持眼镜外屏渲染与 6DoF/投屏连接")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build();
        if (Build.VERSION.SDK_INT >= 34) {
            int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
            if (withMediaProjection) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
            startForeground(1001, n, type);
        } else if (Build.VERSION.SDK_INT >= 29 && withMediaProjection) {
            try {
                startForeground(1001, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } catch (Throwable t) {
                DebugLogger.log("SVC", "startForeground(MEDIA_PROJECTION) failed: " + t);
                startForeground(1001, n);
            }
        } else {
            startForeground(1001, n);
        }
    }

    public Display findExternalDisplay() {
        if (displayManager == null) return null;
        Display[] pres = displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION);
        if (pres != null && pres.length > 0) return pres[0];
        for (Display d : displayManager.getDisplays()) {
            if (d.getDisplayId() != Display.DEFAULT_DISPLAY) return d;
        }
        return null;
    }

    public boolean isSuspendedForImmersive() { return suspendedForImmersive; }

    /**
     * Cleanly hands off CV10 external Presentation + GL render thread + CV10 USB HID to a native
     * immersive OpenXR/VR app (e.g. Thru3D, Wolvic) to prevent display/USB contention.
     */
    public synchronized void suspendForImmersiveApp(String appLabel) {
        if (suspendedForImmersive) return;
        suspendedForImmersive = true;
        setPhoneScreenDim(false);
        immersiveAppLabel = (appLabel != null && !appLabel.isEmpty()) ? appLabel : "沉浸 VR 应用";
        DebugLogger.log("HANDOFF", "Suspending VR Home display, USB, CF20, UDP & audio for immersive app: " + immersiveAppLabel);
        detachRenderSurface();
        if (presentation != null) {
            try { presentation.dismiss(); } catch (Throwable ignored) {}
            presentation = null;
        }
        VrEngineNative.stop6Dof();
        VrEngineNative.endExternalSession();
        if (usbDriver != null) {
            usbDriver.setExternalDisplayAttached(false);
            usbDriver.stopTracking();
        }
        resumeCf20AfterImmersive = (controlMode == VrEngineNative.CTRL_CF20 && cf20Address != null && !cf20Address.isEmpty());
        if (cf20Driver != null) {
            cf20Driver.stop();
        }
        VrEngineNative.setCf20Disconnected();
        if (pulsarClient != null) {
            pulsarClient.stop();
        }
        resumeCinemaAfterImmersive = (cinemaPlayer != null && cinemaPlayer.pauseIfPlaying());
        displayInfo = "已完整让出 CV10 外屏/USB/CF20 给沉浸 VR 应用: " + immersiveAppLabel;
        extraInfo = "退出该应用回到 PULSAR Home 时将自动恢复空间桌面";
        notifyStatus();
    }

    /** Restores CV10 external Presentation, USB 3DoF, PULSAR UDP & CF20 BLE after returning from an immersive VR app. */
    public synchronized void resumeFromImmersiveApp() {
        if (!suspendedForImmersive) return;
        DebugLogger.log("HANDOFF", "Resuming VR Home display, USB, UDP & CF20 after immersive app: " + immersiveAppLabel);
        suspendedForImmersive = false;
        immersiveAppLabel = "";
        extraInfo = resumeCinemaAfterImmersive ? "已恢复空间桌面（影院保持暂停，可随时继续播放）" : "已从沉浸 VR 应用恢复空间桌面";
        resumeCinemaAfterImmersive = false;
        if (pulsarClient != null) {
            pulsarClient.start();
        }
        if (usbDriver != null) {
            usbDriver.startTracking(false);
        }
        tryAttachExternalDisplay();
        boolean reconnectCf20 = resumeCf20AfterImmersive;
        resumeCf20AfterImmersive = false;
        if (reconnectCf20 && cf20Driver != null && controlMode == VrEngineNative.CTRL_CF20
                && cf20Address != null && !cf20Address.isEmpty()) {
            cf20Driver.start(cf20Address);
        }
        notifyStatus();
    }

    private static String audioDeviceTypeTag(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "SPK";
            case AudioDeviceInfo.TYPE_USB_HEADSET: return "USB_HEADSET";
            case AudioDeviceInfo.TYPE_USB_DEVICE: return "USB_DEV";
            case AudioDeviceInfo.TYPE_HDMI: return "HDMI";
            case AudioDeviceInfo.TYPE_HDMI_ARC: return "HDMI_ARC";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: return "WIRED_HS";
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: return "WIRED_HP";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: return "BT_A2DP";
            default: return "T" + type;
        }
    }

    private AudioDeviceInfo findBuiltInSpeakerDevice(AudioManager am) {
        if (am == null) return null;
        AudioDeviceInfo[] devs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        AudioDeviceInfo fallbackSafe = null;
        for (AudioDeviceInfo d : devs) {
            if (d.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) return d;
            if (Build.VERSION.SDK_INT >= 30 && d.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE) {
                fallbackSafe = d;
            }
        }
        return fallbackSafe;
    }

    private AudioDeviceInfo findGlassesAudioDevice(AudioManager am) {
        if (am == null) return null;
        AudioDeviceInfo[] devs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        AudioDeviceInfo namedUsb = null;
        AudioDeviceInfo anyUsb = null;
        AudioDeviceInfo anyHdmiOrWired = null;
        for (AudioDeviceInfo d : devs) {
            int t = d.getType();
            String name = d.getProductName() != null
                ? d.getProductName().toString().toLowerCase(java.util.Locale.ROOT) : "";
            if (t == AudioDeviceInfo.TYPE_USB_HEADSET || t == AudioDeviceInfo.TYPE_USB_DEVICE) {
                if (name.contains("huawei") || name.contains("cv10") || name.contains("vr") || name.contains("glass")) {
                    namedUsb = d;
                } else if (anyUsb == null) {
                    anyUsb = d;
                }
            } else if (t == AudioDeviceInfo.TYPE_HDMI || t == AudioDeviceInfo.TYPE_HDMI_ARC
                    || t == AudioDeviceInfo.TYPE_WIRED_HEADSET || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES) {
                if (anyHdmiOrWired == null) anyHdmiOrWired = d;
            }
        }
        if (namedUsb != null) return namedUsb;
        if (anyUsb != null) return anyUsb;
        return anyHdmiOrWired;
    }

    public boolean toggleCinemaAudioOutput() {
        cinemaAudioToTablet = !cinemaAudioToTablet;
        saveSettings();
        applyCinemaAudioRoute();
        markHudDirty();
        notifyStatus();
        return cinemaAudioToTablet;
    }

    public String getCinemaAudioOutputLabel() {
        return cinemaAudioToTablet ? "平板" : "眼镜";
    }

    private void applyCinemaAudioRoute() {
        if (audioManager == null || cinemaPlayer == null) return;
        AudioDeviceInfo target = cinemaAudioToTablet
            ? findBuiltInSpeakerDevice(audioManager)
            : findGlassesAudioDevice(audioManager);
        cinemaPlayer.setPreferredAudioDevice(target);
    }

    public boolean isGlassesAudioDetected() {
        return findGlassesAudioDevice(audioManager) != null;
    }

    public String getAudioDevicesDiagnosticText() {
        if (audioManager == null) return "无 AudioManager";
        AudioDeviceInfo[] devs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        StringBuilder sb = new StringBuilder();
        for (AudioDeviceInfo d : devs) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_TELEPHONY || t == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) continue;
            if (sb.length() > 0) sb.append(", ");
            sb.append(audioDeviceTypeTag(t));
            CharSequence pn = d.getProductName();
            if (pn != null && pn.length() > 0) sb.append('(').append(pn).append(')');
            int[] rates = d.getSampleRates();
            if (rates != null && rates.length > 0) {
                sb.append('@').append(rates[rates.length - 1] / 1000).append("k");
            }
        }
        return sb.length() > 0 ? sb.toString() : "仅默认扬声器";
    }

    public boolean openSystemAudioOutputSwitcher(Context ctx) {
        if (ctx == null) return false;
        // Android 14+ (API 34+) official public MediaRouter2 System Output Switcher API (requires Activity context)
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                android.media.MediaRouter2 mr = android.media.MediaRouter2.getInstance(ctx);
                if (mr != null && mr.showSystemOutputSwitcher()) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        Intent[] intents = new Intent[]{
            new Intent("com.android.systemui.action.LAUNCH_MEDIA_OUTPUT_DIALOG")
                .setPackage("com.android.systemui")
                .putExtra("package_name", ctx.getPackageName()),
            new Intent(android.provider.Settings.Panel.ACTION_VOLUME),
            new Intent(android.provider.Settings.ACTION_SOUND_SETTINGS)
        };
        for (Intent it : intents) {
            try {
                if (!(ctx instanceof android.app.Activity)) {
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                }
                ctx.startActivity(it);
                return true;
            } catch (Throwable ignored) {}
        }
        return false;
    }

    public boolean openUsbAudioRoutingSettings(Context ctx) {
        if (ctx == null) return false;
        Intent[] intents = new Intent[]{
            new Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
            new Intent(android.provider.Settings.ACTION_SOUND_SETTINGS)
        };
        for (Intent it : intents) {
            try {
                if (!(ctx instanceof android.app.Activity)) {
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                }
                ctx.startActivity(it);
                return true;
            } catch (Throwable ignored) {}
        }
        return false;
    }

    public int getMediaVolumePct() {
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (am == null) return 50;
        int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        return Math.round(cur * 100f / max);
    }

    public int adjustMediaVolume(int step) {
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (am == null) return 50;
        int dir = step > 0 ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER;
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0);
        return getMediaVolumePct();
    }

    public void tryAttachExternalDisplay() {
        if (suspendedForImmersive) return;
        Display ext = findExternalDisplay();
        if (ext == null) {
            if (presentation != null) {
                presentation.dismiss();
                presentation = null;
            }
            usbDriver.setExternalDisplayAttached(false);
            displayInfo = "未检测到 CV10 外屏（可点击“单屏预览”体验）";
            notifyStatus();
            return;
        }
        usbDriver.setExternalDisplayAttached(true);
        if (presentation != null && presentation.getDisplay().getDisplayId() == ext.getDisplayId()) {
            return;
        }
        if (presentation != null) {
            presentation.dismiss();
            presentation = null;
        }
        Display.Mode best = pickBestMode(ext);
        targetRefreshHz = best != null ? best.getRefreshRate() : ext.getRefreshRate();
        int mw = best != null ? best.getPhysicalWidth() : 3200;
        int mh = best != null ? best.getPhysicalHeight() : 1600;
        displayInfo = String.format("%s (%dx%d @ %.1f Hz)", ext.getName(), mw, mh, targetRefreshHz);
        DebugLogger.logf("DISPLAY", "Attached external display id=%d %s modeId=%d",
            ext.getDisplayId(), displayInfo, best != null ? best.getModeId() : -1);
        try {
            presentation = new VrPresentation(this, ext, best);
            presentation.show();
        } catch (Throwable t) {
            presentation = null;
            displayInfo = "外屏窗口启动失败（请授予“显示在其他应用上层”权限）";
            DebugLogger.log("DISPLAY", "VrPresentation.show() failed: " + t);
        }
        notifyStatus();
    }

    /** Prefer 3200x1600@90Hz when exposed by CV10 EDID, smoothly falling back to 70Hz or highest rate. */
    private static Display.Mode pickBestMode(Display d) {
        Display.Mode[] modes = d.getSupportedModes();
        Display.Mode best = d.getMode();
        for (Display.Mode m : modes) {
            boolean is3200 = (m.getPhysicalWidth() == 3200 && m.getPhysicalHeight() == 1600);
            boolean bestIs3200 = (best.getPhysicalWidth() == 3200 && best.getPhysicalHeight() == 1600);
            if (is3200 && !bestIs3200) {
                best = m;
            } else if (is3200 == bestIs3200 && m.getRefreshRate() > best.getRefreshRate()) {
                best = m;
            }
        }
        return best;
    }

    /** Attach either Presentation surface or phone preview SurfaceView. */
    public synchronized void attachRenderSurface(Surface surface, int w, int h, Display display) {
        stopRenderLoop();
        renderSurface = surface;
        renderDisplay = display;
        renderW = w;
        renderH = h;
        if (controlMode == VrEngineNative.CTRL_CF20) {
            VrEngineNative.requestCf20WakeAlign();
        }
        startRenderLoop();
    }

    public synchronized void detachRenderSurface() {
        stopRenderLoop();
        renderSurface = null;
        renderDisplay = null;
    }

    void inspectSampling(Consumer<String> result) {
        if (!rendering || renderThread == null || !renderThread.isAlive()) {
            result.accept("渲染未运行，请先连接眼镜或开启预览");
            return;
        }
        if (!samplingRequest.compareAndSet(null, result)) result.accept("已有采样请求正在处理");
    }

    boolean showPanelChart(boolean show) {
        if (show) {
            if (!rendering || renderThread == null || !renderThread.isAlive() ||
                renderDisplay == null || !renderDisplay.isValid() || presentation == null ||
                renderDisplay.getDisplayId() != presentation.getDisplay().getDisplayId()) return false;
            Display.Mode mode = renderDisplay.getMode();
            if (mode.getPhysicalWidth() != 3200 || mode.getPhysicalHeight() != 1600 ||
                renderW != 3200 || renderH != 1600) return false;
        }
        panelChart = show;
        return true;
    }

    private void startRenderLoop() {
        if (renderSurface == null) return;
        rendering = true;
        renderThread = new Thread(() -> {
            if (!VrEngineNative.initSurface(renderSurface, renderW, renderH, getAssets())) {
                extraInfo = "EGL 初始化失败";
                DebugLogger.logf("EGL", "initSurface FAILED (%dx%d)", renderW, renderH);
                notifyStatus();
                return;
            }
            DebugLogger.logf("EGL", "initSurface OK (%dx%d target=%.1fHz)", renderW, renderH, targetRefreshHz);
            // Create SurfaceTexture + Surface for all SpatialWindow slots on GL thread
            for (int i = 0; i < VrEngineNative.MAX_WINDOWS; i++) {
                int tex = VrEngineNative.getWindowTexture(i);
                final int slot = i;
                SurfaceTexture st = new SurfaceTexture(tex);
                if (i == VrEngineNative.SLOT_HUD) {
                    st.setDefaultBufferSize(VrHudOverlay.BUF_W, VrHudOverlay.BUF_H);
                } else if (i == VrEngineNative.SLOT_SUBTITLE) {
                    st.setDefaultBufferSize(VrSubtitleOverlay.BUF_W, VrSubtitleOverlay.BUF_H);
                } else {
                    st.setDefaultBufferSize(2560, 1440);
                }
                st.setOnFrameAvailableListener(t -> winDirty[slot] = true);
                winTextures[i] = st;
                winSurfaces[i] = new Surface(st);
                winDirty[i] = false;
                winHasFrame[i] = false;
            }
            subtitleOverlay.attachSurface(winSurfaces[VrEngineNative.SLOT_SUBTITLE]);
            if (hudOverlay != null) {
                hudOverlay.attachSurface(winSurfaces[VrEngineNative.SLOT_HUD]);
                // Run HUD Canvas redraws & standalone 3DoF Screen Gaze Dwell on an independent 30Hz worker thread
                // so the 90Hz GL thread NEVER stalls!
                hudThread = new Thread(() -> {
                    int dwellSlot = -1;
                    float dwellU = 0.5f, dwellV = 0.5f;
                    long dwellStartMs = 0L;
                    boolean dwellFired = false;
                    while (rendering) {
                        try {
                            if (hudVisible) {
                                syncHudStatus();
                                // Query SLOT_HUD specifically so two-hand cross-pointing still highlights HUD!
                                float[] hit = VrEngineNative.getWindowHoveredHit(VrEngineNative.SLOT_HUD);
                                hudOverlay.updateHoverAndDraw(hit != null && hit.length >= 3 && hit[0] > 0.5f,
                                    hit != null && hit.length >= 3 ? hit[1] : 0.5f,
                                    hit != null && hit.length >= 3 ? hit[2] : 0.5f);
                            }
                            // Independent Cinema-following subtitle layer (SLOT_SUBTITLE): updates even when HUD is collapsed
                            String subText = (cinemaWinVisible && hudOverlay != null)
                                ? hudOverlay.status.cinemaSubtitleText : "";
                            subtitleOverlay.updateAndDraw(
                                cinemaWinVisible && cinemaPlayer.isSubtitlesEnabled(),
                                subText,
                                cinemaPlayer.getSubtitleScale(),
                                cinemaPlayer.getSubtitleColor());
                            // Standalone 3DoF Screen Gaze Dwell Click (1s hold on Phone / PC / Cinema screen)
                            if (isGazeActive()) {
                                float[] gHit = VrEngineNative.getHoveredHit();
                                int gSlot = (gHit != null && gHit.length >= 3) ? (int) gHit[0] : -1;
                                float gu = (gHit != null && gHit.length >= 3) ? gHit[1] : 0.5f;
                                float gv = (gHit != null && gHit.length >= 3) ? gHit[2] : 0.5f;
                                if (gSlot == VrEngineNative.SLOT_PHONE_APP
                                        || gSlot == VrEngineNative.SLOT_PC_DESKTOP
                                        || gSlot == VrEngineNative.SLOT_CINEMA_3D) {
                                    long nowMs = System.currentTimeMillis();
                                    double dist = Math.hypot(gu - dwellU, gv - dwellV);
                                    if (gSlot != dwellSlot || dist > 0.045) {
                                        dwellSlot = gSlot;
                                        dwellU = gu;
                                        dwellV = gv;
                                        dwellStartMs = nowMs;
                                        dwellFired = false;
                                    } else if (!dwellFired && nowMs - dwellStartMs >= 1000L) {
                                        dwellFired = true;
                                        final int fSlot = gSlot;
                                        final float fu = gu, fv = gv;
                                        final long fMono = System.nanoTime() / 1_000_000L;
                                        mainHandler.post(() -> dispatchClickAt(
                                            -1, fSlot, fu, fv, 0, fSlot, fu, fv, fMono, "GAZE_DWELL"));
                                    }
                                } else {
                                    dwellSlot = -1;
                                    dwellFired = false;
                                }
                            } else {
                                dwellSlot = -1;
                                dwellFired = false;
                            }
                            boolean fastHud = isGazeActive()
                                || !hudOverlay.isCollapsed()
                                || (cf20Driver != null && cf20Driver.isConnected())
                                || (VrEngineNative.getTrackingState() == 2);
                            Thread.sleep(fastHud ? 33 : 200);
                        } catch (InterruptedException ie) {
                            break;
                        } catch (Throwable ignored) {}
                    }
                }, "PulsarHudThread");
                hudThread.start();
            }
            // Hint exact CV10 refresh rate directly on the Presentation Surface (Android 12+)
            if (Build.VERSION.SDK_INT >= 31 && renderSurface != null) {
                try {
                    renderSurface.setFrameRate(targetRefreshHz,
                        Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                        Surface.CHANGE_FRAME_RATE_ALWAYS);
                } catch (Throwable t) {
                    DebugLogger.logf("DISPLAY", "setFrameRate(%.1f) failed: %s", targetRefreshHz, t.toString());
                }
            }
            // Re-attach active VirtualDisplay to the newly created SurfaceTexture/Surface
            // (handles external display replug or preview toggle without leaving VirtualDisplay on a dead Surface!)
            if (mediaProjection != null) {
                mainHandler.post(this::reattachPhoneVirtualDisplaySurface);
            }

            cfgSyncedOnce = false;
            theaterBlend = (phoneTheaterMode && phoneWinVisible && !cinemaWinVisible) ? 1f : 0f;
            float[] mat = new float[16];
            long prevNs = System.nanoTime();
            long hbStartMs = System.currentTimeMillis();
            int hbFrames = 0;
            // Pace against the display period. Render duration alone cannot identify a VSync edge.
            long nextFrameNs = System.nanoTime();
            while (rendering) {
                long periodNs = Math.round(1_000_000_000.0 / Math.max(55.0f, targetRefreshHz));
                long nowNs = System.nanoTime();
                long waitNs = nextFrameNs - nowNs;
                if (waitNs > 300_000L && waitNs < 25_000_000L) {
                    java.util.concurrent.locks.LockSupport.parkNanos(waitNs - 200_000L);
                    nowNs = System.nanoTime();
                } else if (waitNs < -periodNs) {
                    nextFrameNs = nowNs;
                }

                float dt = Math.max(0.001f, Math.min(0.05f, (nowNs - prevNs) * 1e-9f));
                prevNs = nowNs;

                // Update any fresh frames from MediaProjection / Cinema / PC Desktop / VR HUD (zero-copy OES)
                for (int i = 0; i < VrEngineNative.MAX_WINDOWS; i++) {
                    if (winDirty[i] && winTextures[i] != null) {
                        winDirty[i] = false;
                        try {
                            winTextures[i].updateTexImage();
                            winTextures[i].getTransformMatrix(mat);
                            winHasFrame[i] = true;
                            VrEngineNative.setWindowTexMatrix(i, mat, true);
                        } catch (Exception ignored) {}
                    }
                }
                float theaterTarget = (phoneTheaterMode && phoneWinVisible && !cinemaWinVisible) ? 1f : 0f;
                if (theaterBlend < theaterTarget) {
                    theaterBlend = Math.min(theaterTarget, theaterBlend + dt / 0.35f);
                } else if (theaterBlend > theaterTarget) {
                    theaterBlend = Math.max(theaterTarget, theaterBlend - dt / 0.35f);
                }
                if (phoneWinVisible) inspectFrame(true, phoneProbe, VrEngineNative.SLOT_PHONE_APP);
                if (cinemaWinVisible) inspectFrame(false, cinemaProbe, VrEngineNative.SLOT_CINEMA_3D);
                applyWindowConfigsIfDirty();
                Consumer<String> request = samplingRequest.get();
                if (request != null && samplingRequest.compareAndSet(request, null)) {
                    Display display = renderDisplay;
                    String info = "显示设备已断开";
                    if (display != null && display.isValid()) {
                        Display.Mode active = display.getMode();
                        Point logical = new Point();
                        display.getRealSize(logical);
                        info = String.format(Locale.ROOT, "%s #%d  %dx%d @ %.2f Hz\n逻辑 %dx%d / Surface %dx%d",
                                display.getDisplayId() == Display.DEFAULT_DISPLAY ? "预览" : "外屏", display.getDisplayId(),
                                active.getPhysicalWidth(), active.getPhysicalHeight(), active.getRefreshRate(),
                                logical.x, logical.y, renderW, renderH);
                    }
                    String report = info + "\n" + VrEngineNative.inspectSampling()
                            + (cinemaWinVisible ? "\n" + cinemaPlayer.getBackendLabel() : "");
                    DebugLogger.log("SAMPLING", report);
                    mainHandler.post(() -> request.accept(report));
                }
                if (panelChart) {
                    if (!VrEngineNative.drawPanelChart()) {
                        panelChart = false;
                        mainHandler.post(() -> android.widget.Toast.makeText(this,
                                "测试图输出失败，请核查 EGL 尺寸和绘制日志", android.widget.Toast.LENGTH_LONG).show());
                    }
                    nextFrameNs = Math.max(nextFrameNs + periodNs, System.nanoTime());
                    continue;
                }
                // Late-latched render + Orientation Timewarp (ATW)
                depthStatus = VrEngineNative.renderFrame(dt, depthMode, depthStrength, depthPosition);
                if (DebugLogger.isEnabled() && (hbFrames & 7) == 0) {
                    flushNativeInteractionTraces();
                }
                long afterRenderNs = System.nanoTime();
                // Preserve cadence while on time. An overrun consumes the entire wait budget.
                nextFrameNs = Math.max(nextFrameNs + periodNs, afterRenderNs);
                hbFrames++;
                if (DebugLogger.isEnabled()) {
                    long nowMs = System.currentTimeMillis();
                    if (nowMs - hbStartMs >= 3000) {
                        float fps = hbFrames * 1000f / Math.max(1, nowMs - hbStartMs);
                        PulsarPoseClient.Snapshot ps = pulsarClient != null ? pulsarClient.state : null;
                        float[] hit = VrEngineNative.getHoveredHit();
                        int[] rs = VrEngineNative.consumeRenderStats();
                        int[] rx = pulsarClient != null ? pulsarClient.consumeRxIntervalStats() : new int[5];
                        Display d0 = displayManager != null ? displayManager.getDisplay(Display.DEFAULT_DISPLAY) : null;
                        Display dExt = presentation != null ? presentation.getDisplay() : null;
                        float hz0 = d0 != null ? d0.getRefreshRate() : 0f;
                        float hzExt = dExt != null ? dExt.getRefreshRate() : 0f;
                        int longF = (rs != null && rs.length >= 24) ? rs[13] : 0;
                        int fenceTo = (rs != null && rs.length >= 24) ? rs[14] : 0;
                        int fenceErr = (rs != null && rs.length >= 24) ? rs[15] : 0;
                        int atwOk = (rs != null && rs.length >= 24) ? rs[16] : 0;
                        int atwRej = (rs != null && rs.length >= 24) ? rs[17] : 0;
                        float stepMax = (rs != null && rs.length >= 24) ? (rs[18] / 10f) : 0f;
                        int presN = (rs != null && rs.length >= 24) ? rs[19] : 0;
                        String presStr = (presN > 0)
                            ? String.format(Locale.ROOT, "%.2f/%.2f/%.2f(n=%d,long=%d)",
                                rs[20] / 1000f, rs[21] / 1000f, rs[22] / 1000f, presN, rs[23])
                            : "NA";
                        DebugLogger.logf("HEARTBEAT",
                            "loopFps=%.1f surf=%dx%d d0=%.1fHz dExt=%.1fHz track=%d pulsar=%s(fix=%d head=%dHz udp=%d/s seq=%d gaps=%d headGapMs=%d/%d/%d) "
                            + "frameMs=%.2f/%.2f/%.2f swapMs=%.2f/%.2f/%.2f swapErr=%d reuseMax=%d headUpd=%d h1=%d h2=%d hov=%d(%.2f,%.2f) fenceMs=%.2f/%.2f/%.2f "
                            + "longF=%d fenceErr=%d/%d atw=%d/%d stepMax=%.1f presMs=%s",
                            fps, renderW, renderH, hz0, hzExt, VrEngineNative.getTrackingState(),
                            ps != null && ps.connected ? "ON" : "OFF",
                            ps != null && ps.head6Dof ? 1 : 0,
                            ps != null ? ps.hz : 0, ps != null ? ps.packetHz : 0,
                            ps != null ? ps.lastSeq : 0, rx[4], rx[1], rx[2], rx[3],
                            rs[1] / 1000f, rs[2] / 1000f, rs[3] / 1000f,
                            rs[4] / 1000f, rs[5] / 1000f, rs[6] / 1000f,
                            rs[7], rs[8], rs[9],
                            ps != null ? ps.hand1State : 0, ps != null ? ps.hand2State : 0,
                            (int) hit[0], hit[1], hit[2], rs[10] / 1000f, rs[11] / 1000f, rs[12] / 1000f,
                            longF, fenceTo, fenceErr, atwOk, atwRej, stepMax, presStr);
                        hbStartMs = nowMs;
                        hbFrames = 0;
                    }
                }
            }

            if (hudOverlay != null) hudOverlay.attachSurface(null);
            if (phoneVirtualDisplay != null) {
                try { phoneVirtualDisplay.setSurface(null); } catch (Throwable ignored) {}
            }

            for (int i = 0; i < VrEngineNative.MAX_WINDOWS; i++) {
                if (winSurfaces[i] != null) { winSurfaces[i].release(); winSurfaces[i] = null; }
                if (winTextures[i] != null) { winTextures[i].release(); winTextures[i] = null; }
            }
            VrEngineNative.releaseSurface();
            depthStatus = 0;
        }, "PulsarRenderThread");
        renderThread.start();
    }

    private void stopRenderLoop() {
        rendering = false;
        panelChart = false;
        if (hudThread != null) {
            hudThread.interrupt();
            try { hudThread.join(500); } catch (InterruptedException ignored) {}
            hudThread = null;
        }
        if (renderThread != null) {
            try { renderThread.join(1000); } catch (InterruptedException ignored) {}
            renderThread = null;
        }
        Consumer<String> request = samplingRequest.getAndSet(null);
        if (request != null) request.accept("渲染已停止，未取得采样信息");
    }

    /** Head-gaze works whenever CTRL_GAZE is selected and in Space Hover (works in both 3DoF and 6DoF head tracking). */
    private boolean isGazeActive() {
        return !panelChart && controlMode == VrEngineNative.CTRL_GAZE
            && cinemaLockMode == VrEngineNative.LOCK_SPACE;
    }

    public boolean isPhoneCapturing() {
        return mediaProjection != null;
    }

    public void markHudDirty() {
        if (hudOverlay != null) hudOverlay.markDirty();
    }

    public void refreshHudLocalVideos() {
        if (hudOverlay != null) hudOverlay.refreshLocalVideosAsync();
    }

    public void togglePhoneTheaterMode() {
        boolean wasInCinema = cinemaWinVisible;
        phoneTheaterMode = !phoneTheaterMode;
        String msg;
        if (phoneTheaterMode) {
            hideCinemaForPhoneCast();
            phoneWinVisible = true;
            VrEngineNative.resetWindowScales();
            VrEngineNative.resetWindowDistanceOffsets();
            msg = wasInCinema
                ? "已切换至投屏巨幕（影院已暂停）"
                : "已开启投屏巨幕（7.5m 极暗巨幕）";
        } else if (wasInCinema) {
            // Turning off Phone Theater Mode while watching Cinema should NOT kick the user out of Cinema!
            msg = "已关闭投屏巨幕（影院继续播放）";
        } else {
            VrEngineNative.resetWindowScales();
            VrEngineNative.resetWindowDistanceOffsets();
            msg = "已退出投屏巨幕，恢复标准窗口";
        }
        saveSettings();
        extraInfo = msg;
        if (hudOverlay != null) {
            hudOverlay.showToast(msg);
            hudOverlay.markDirty();
        }
        notifyStatus();
    }

    private boolean isPhoneLandscape() {
        return projW >= projH;
    }

    private void syncHudStatus() {
        VrHudOverlay.HudStatus st = hudOverlay.status;
        st.phoneCapturing = (mediaProjection != null);
        st.phonePortrait = (projH > projW);
        boolean layoutChanged = st.phoneStereoMode != phoneStereoMode || st.stereoMode != cinemaStereoMode;
        st.phoneStereoMode = phoneStereoMode;
        st.phoneSwapEyes = phoneSwapEyes;
        st.phoneCrop169 = phoneCrop169;
        st.phoneTheaterMode = phoneTheaterMode;
        st.cinemaWinVisible = cinemaWinVisible;
        st.cinemaLockMode = cinemaLockMode;
        boolean cinPlaying = cinemaPlayer.isPlaying();
        boolean cinBuf = cinemaWinVisible && (cinemaLoading || cinemaPlayer.isBuffering());
        boolean cinPaused = cinemaWinVisible && !cinBuf && cinemaPlayer.isPaused();
        if (st.cinemaPlaying != cinPlaying || st.cinemaBuffering != cinBuf || st.cinemaPaused != cinPaused) {
            hudOverlay.markDirty();
        }
        st.cinemaPlaying = cinPlaying;
        st.cinemaBuffering = cinBuf;
        st.cinemaPaused = cinPaused;
        cinemaOverlayState = !cinemaWinVisible
            ? VrEngineNative.CINEMA_OVERLAY_NONE
            : (cinBuf ? VrEngineNative.CINEMA_OVERLAY_BUFFERING
                : (cinPaused ? VrEngineNative.CINEMA_OVERLAY_PAUSED : VrEngineNative.CINEMA_OVERLAY_NONE));
        st.cinemaTitle = cinemaTitle;
        boolean hudOpen = !hudOverlay.isCollapsed();
        boolean cinemaDrawerOpen = hudOpen && hudOverlay.getActiveDrawer() == VrHudOverlay.DRAWER_CINEMA;
        boolean hasSubs = cinemaWinVisible && cinemaPlayer.hasSubtitles();
        if (cinemaWinVisible && (cinemaDrawerOpen || hasSubs)) {
            int posMs = cinemaPlayer.getPositionMs();
            st.cinemaPosMs = posMs;
            st.cinemaSubtitleText = hasSubs ? cinemaPlayer.getCurrentSubtitleTextAt(posMs) : "";
        } else {
            st.cinemaSubtitleText = "";
        }
        st.cinemaDurMs = cinemaPlayer.getDurationMs();
        if (cinemaDrawerOpen) {
            st.cinemaAudioTrack = cinemaPlayer.getAudioTrackSummary();
            st.cinemaSpeed = cinemaPlayer.getPlaybackSpeed();
            st.cinemaEqName = cinemaPlayer.getEqPresetName();
            st.cinemaLoopLabel = cinemaQueue.summaryLabel();
            st.cinemaSleepLabel = getCinemaSleepShortLabel();
            st.cinemaAspectLabel = getCinemaAspectOverrideLabel();
            st.cinemaAudioOutputLabel = getCinemaAudioOutputLabel();
            st.cinemaAudioToTablet = cinemaAudioToTablet;
            st.cinemaCropLetterbox = cinemaCropLetterbox;
            st.cinemaBackendLabel = cinemaPlayer.getBackendLabel();
            st.volumePct = getMediaVolumePct();
        }
        st.cinemaSubEnabled = cinemaPlayer.isSubtitlesEnabled();
        st.cinemaSubScale = cinemaPlayer.getSubtitleScale();
        st.cinemaSubColor = cinemaPlayer.getSubtitleColor();
        st.cinemaSubOffsetY = cinemaPlayer.getSubtitleOffsetY();
        st.stereoMode = cinemaStereoMode;
        if (layoutChanged) hudOverlay.markDirty();
        st.swapEyes = cinemaSwapEyes;
        st.cinemaDim = (cinemaDim < 0.5f);
        st.pcConnected = pcWinVisible;
        st.pcHost = savedPcHost;
        st.pcPort = savedPcPort;
        st.hz90 = hz90Preferred;
        st.ipdMm = ipdMm;
        st.screenDist = screenDistance;
        st.screenWidth = screenWidth;
        st.screenCurve = screenCurvature;
        st.sharpness = sharpness;
        st.localSr = localSr;
        st.upscaleMode = upscaleMode;
        st.hardwareMipmap = hardwareMipmap;
        String summary = depthSummary();
        if (st.depthMode != depthMode || st.depthStrength != depthStrength
                || st.depthPosition != depthPosition || !summary.equals(st.depthSummary)) {
            st.depthMode = depthMode;
            st.depthStrength = depthStrength;
            st.depthPosition = depthPosition;
            st.depthSummary = summary;
            hudOverlay.markDirty();
        }
        st.distortion = enableDistortion;
        st.requirePulsar = requirePulsar;
        st.gazeMode = (controlMode == VrEngineNative.CTRL_GAZE);
        st.gazeActive = isGazeActive();
        st.controlMode = controlMode;
        st.cf20Connected = cf20Connected;
        st.cf20Battery = cf20Battery;
        st.cf20Status = cf20StatusText;
        st.cf20CalReady = (cf20Driver == null || cf20Driver.isCalibrationReady());
        st.screenInteract = screenInteract;
        st.phoneScreenDim = phoneScreenDimActive;
        st.debugLogging = DebugLogger.isEnabled();
        st.trackingState = VrEngineNative.getTrackingState();
        if (pulsarClient != null) {
            st.pulsarConnected = pulsarClient.state.connected;
            st.pulsarHead6Dof = pulsarClient.state.head6Dof;
            st.hand1Ok = pulsarClient.state.hand1Valid;
            st.hand2Ok = pulsarClient.state.hand2Valid;
            st.pulsarHz = pulsarClient.state.hz;
            st.headX = pulsarClient.state.headX;
            st.headY = pulsarClient.state.headY;
            st.headZ = pulsarClient.state.headZ;
            st.gestureConnected = pulsarClient.state.gestureConnected;
            st.gestureHand0Ok = pulsarClient.state.gestureHand0Valid;
            st.gestureHand1Ok = pulsarClient.state.gestureHand1Valid;
            st.gestureHz = pulsarClient.state.gestureHz;
        }
    }

    private VrHudOverlay.Actions buildHudActions() {
        return new VrHudOverlay.Actions() {
            @Override public void onTogglePhoneScreen() {
                if (mediaProjection != null) {
                    switchToPhoneScreen();
                    if (phoneTheaterMode) {
                        hudOverlay.showToast("已切回投屏巨幕");
                    } else {
                        hudOverlay.showToast("已切回手机投屏");
                    }
                } else if (uiBridge != null) {
                    mainHandler.post(() -> uiBridge.onRequestPhoneProjection());
                    hudOverlay.showToast("请在手机端确认投屏授权");
                } else {
                    switchToPhoneScreen();
                    hudOverlay.showToast("请先打开手机端授权投屏");
                }
            }
            @Override public void onTogglePhoneCapture() {
                if (mediaProjection != null) {
                    mainHandler.post(() -> {
                        stopPhoneProjection();
                        extraInfo = "已停止手机投屏";
                        notifyStatus();
                    });
                    hudOverlay.showToast("已停止手机投屏");
                } else if (uiBridge != null) {
                    mainHandler.post(() -> uiBridge.onRequestPhoneProjection());
                    hudOverlay.showToast("请在手机端确认投屏授权");
                } else {
                    hudOverlay.showToast("请先打开手机端授权投屏");
                }
            }
            @Override public void onSetPhonePreset(boolean portrait916) {
                forcePortrait = portrait916;
                phoneWinVisible = true;
                cinemaWinVisible = false;
                saveSettings();
            }
            @Override public void onPhoneSwipe(boolean up) {
                VrAccessibilityService acc = VrAccessibilityService.getInstance();
                if (acc != null) acc.swipeFeedNext(up);
                else hudOverlay.showToast("请先开启无障碍手势服务");
            }
            @Override public void onPhoneBack() {
                VrAccessibilityService acc = VrAccessibilityService.getInstance();
                if (acc != null) acc.actionBack();
                else hudOverlay.showToast("请先开启无障碍手势服务");
            }
            @Override public void onPhoneHome() {
                VrAccessibilityService acc = VrAccessibilityService.getInstance();
                if (acc != null) {
                    acc.actionHome();
                    hudOverlay.showToast("已返回手机桌面");
                } else {
                    hudOverlay.showToast("请先开启无障碍手势服务");
                }
            }
            @Override public void onCycleCinemaLockMode() {
                boolean cleared = setCinemaLockModeUser((cinemaLockMode + 1) % 3);
                String msg = (cinemaLockMode == VrEngineNative.LOCK_FIXED_0DOF)
                    ? "已切换: 绝对锁屏 0DoF（纹丝不动 · 已保存）"
                    : (cinemaLockMode == VrEngineNative.LOCK_GIMBAL)
                        ? "已切换: 云台柔跟（保持当前位置 · 已保存）"
                        : "已切换: 空间悬停 3DoF（保持当前位置 · 已保存）";
                if (cleared) msg += " · 已自动切回 3DoF 追踪";
                hudOverlay.showToast(msg);
            }
            @Override public void onToggleScreenInteract() {
                setScreenInteractEnabled(!screenInteract);
                hudOverlay.showToast(screenInteract ? "画面光标已开启（静止2.5秒自动隐身）" : "已切换纯净观影（仅菜单显示光标）");
            }
            @Override public void onProjection(boolean phone, int projection) {
                mainHandler.post(() -> selectProjection(phone, projection));
            }
            @Override public void onLayout(boolean phone, int layout) {
                mainHandler.post(() -> selectLayout(phone, layout));
            }
            @Override public void onFullSize(boolean phone, int mode) {
                mainHandler.post(() -> {
                    if (phone) setPhoneStereoMode(mode);
                    else setCinemaStereoMode(mode);
                });
            }
            @Override public void onTogglePhoneTheaterMode() {
                togglePhoneTheaterMode();
            }
            @Override public void onTogglePhoneSwapEyes() {
                phoneSwapEyes = !phoneSwapEyes;
                saveSettings();
                hudOverlay.showToast(phoneSwapEyes ? "投屏 3D：已互换左右眼" : "投屏 3D：已恢复正常眼序");
            }
            @Override public void onTogglePhoneCrop169() {
                phoneCrop169 = !phoneCrop169;
                saveSettings();
                hudOverlay.showToast(phoneCrop169 ? "已开启 16:9 去黑边对位（推荐）" : "已切回全屏铺满采样");
            }
            @Override public void onTogglePhoneScreenDim() {
                mainHandler.post(VrHostService.this::togglePhoneScreenDim);
            }
            @Override public void onPlayVideoUri(Uri uri, String title) {
                cinemaTitle = title != null ? title : "本地 3D 视频";
                mainHandler.post(() -> openCinemaVideo(uri));
            }
            @Override public void onPlayHistoryEntry(CinemaPlaylistStore.HistoryEntry entry) {
                mainHandler.post(() -> openCinemaHistoryEntry(entry));
            }
            @Override public void onPlayLanItem(LanServerConfig server, LanServerConfig.MediaItem item,
                                                java.util.List<LanServerConfig.MediaItem> siblings) {
                mainHandler.post(() -> openLanMediaItem(server, item, siblings));
            }
            @Override public void onLoadLanSubtitle(LanServerConfig server, LanServerConfig.MediaItem subItem) {
                mainHandler.post(() -> loadLanSubtitleAsync(server, subItem));
            }
            @Override public void onPlayCloudItem(CloudAccountConfig account, LanServerConfig.MediaItem item,
                                                  java.util.List<LanServerConfig.MediaItem> siblings) {
                mainHandler.post(() -> openCloudMediaItem(account, item, siblings));
            }
            @Override public void onLoadCloudSubtitle(CloudAccountConfig account, LanServerConfig.MediaItem subItem) {
                mainHandler.post(() -> loadCloudSubtitleAsync(account, subItem));
            }
            @Override public void onCinemaStop() {
                mainHandler.post(() -> {
                    stopCinema();
                    if (hudOverlay != null) hudOverlay.showToast("已退出影院");
                });
            }
            @Override public void onCinemaPlayPause() {
                boolean p = cinemaPlayer.togglePlayPause();
                hudOverlay.showToast(p ? "继续播放" : "已暂停");
            }
            @Override public void onCinemaPrev() {
                mainHandler.post(VrHostService.this::cinemaPlayPrev);
            }
            @Override public void onCinemaNext() {
                mainHandler.post(VrHostService.this::cinemaPlayNext);
            }
            @Override public void onCinemaSeekDelta(int deltaMs) {
                cinemaPlayer.seekDeltaMs(deltaMs);
                hudOverlay.showToast(deltaMs > 0 ? "快进 15 秒" : "快退 15 秒");
            }
            @Override public void onCinemaSeekFraction(float fraction) {
                int targetMs = cinemaPlayer.seekToFraction(fraction);
                hudOverlay.showToast("跳转至 " + CinemaPlayer.formatTimeMs(targetMs));
            }
            @Override public void onCinemaCycleSpeed() {
                float sp = cinemaPlayer.cyclePlaybackSpeed();
                String msg = String.format(Locale.ROOT, "播放倍速: %.2fx", sp);
                hudOverlay.showToast(msg);
                markHudDirty();
            }
            @Override public void onCinemaCycleEq() {
                cinemaPlayer.cycleEqPreset();
                hudOverlay.showToast("影院音效: " + cinemaPlayer.getEqPresetName());
                markHudDirty();
            }
            @Override public void onCinemaCycleLoopMode() {
                String msg = "播放模式: " + cycleCinemaLoopMode();
                hudOverlay.showToast(msg);
                markHudDirty();
            }
            @Override public void onCinemaCycleSleepTimer() {
                String msg = "定时关闭: " + cycleCinemaSleepTimer();
                hudOverlay.showToast(msg);
                markHudDirty();
            }
            @Override public void onCinemaCycleAspect() {
                String msg = "画面比例: " + cycleCinemaAspectOverride();
                hudOverlay.showToast(msg);
                markHudDirty();
            }
            @Override public void onCinemaToggleCrop() {
                boolean on = toggleCinemaCropLetterbox();
                hudOverlay.showToast(on ? "已开启 2.39:1 去上下黑边" : "已关闭去黑边");
                markHudDirty();
            }
            @Override public void onCinemaCycleAudioTrack() {
                String msg = cinemaPlayer.cycleAudioTrack();
                hudOverlay.showToast(msg);
                extraInfo = msg;
                notifyStatus();
            }
            @Override public void onCinemaToggleAudioOutput() {
                boolean toTablet = toggleCinemaAudioOutput();
                String msg = toTablet ? "声音输出: 平板扬声器" : "声音输出: CV10 眼镜";
                if (cinemaPlayer.isUsingMpv()) {
                    msg += "（libmpv 需切系统解码或系统音频切换生效）";
                }
                hudOverlay.showToast(msg);
                extraInfo = msg;
                notifyStatus();
            }
            @Override public void onCinemaToggleSubtitles() {
                boolean on = cinemaPlayer.toggleSubtitles();
                hudOverlay.showToast(on ? "字幕已开启" : "字幕已关闭");
            }
            @Override public void onCinemaCycleOnlineSubtitle() {
                mainHandler.post(VrHostService.this::cycleOrSearchOnlineSubtitle);
            }
            @Override public void onAdjustVolume(int step) {
                int pct = adjustMediaVolume(step);
                hudOverlay.showToast("媒体音量: " + pct + "%");
            }
            @Override public void onToggleSwapEyes() {
                cinemaSwapEyes = !cinemaSwapEyes;
                saveSettings();
                hudOverlay.showToast(cinemaSwapEyes ? "已互换左右眼" : "已恢复正常眼序");
            }
            @Override public void onToggleCinemaDim() {
                toggleCinemaDim();
            }
            @Override public void onTogglePcStream() {
                if (pcWinVisible) {
                    disconnectPcDesktop();
                    hudOverlay.showToast("已断开电脑桌面");
                } else {
                    connectPcDesktop(savedPcHost, savedPcPort);
                    hudOverlay.showToast("正在连接 " + savedPcHost);
                }
            }
            @Override public void onLaunchPulsar() {
                PulsarPoseClient.LaunchResult res = PulsarPoseClient.launchPulsarBridgeDetailed(VrHostService.this);
                if (res.opened && controlMode == VrEngineNative.CTRL_GESTURE) {
                    hudOverlay.showToast("已打开 PULSAR，请在首页点「启动手势」");
                } else {
                    hudOverlay.showToast(res.userMessage);
                }
            }
            @Override public void onRecenter() {
                recenterView();
            }
            @Override public void onToggleRequirePulsar() {
                requirePulsar = !requirePulsar;
                saveSettings();
                hudOverlay.showToast(requirePulsar ? "已设为仅依赖 PULSAR 6DoF" : "已允许无 6DoF 时自动兜底 3DoF");
                notifyStatus();
            }
            @Override public void onToggleGazeMode() {
                setControlModeUser(controlMode == VrEngineNative.CTRL_GAZE
                    ? VrEngineNative.CTRL_6DOF_DUAL : VrEngineNative.CTRL_GAZE);
            }
            @Override public void onSetControlMode(int mode) {
                setControlModeUser(mode);
            }
            @Override public void onRecenterCf20() {
                recenterCf20();
            }
            @Override public void onReconnectCf20() {
                reconnectCf20();
            }
            @Override public void onSetRefreshMode(boolean hz90) {
                setRefreshMode(hz90);
            }
            @Override public void onAdjustIpd(float deltaMm) {
                setIpdMm(ipdMm + deltaMm);
                hudOverlay.showToast(String.format("瞳距 IPD: %.1f mm（已保存）", ipdMm));
            }
            @Override public void onAdjustDist(float deltaM) {
                setScreenDistance(screenDistance + deltaM);
                hudOverlay.showToast(String.format("屏幕距离: %.2f m（已保存）", screenDistance));
            }
            @Override public void onAdjustWidth(float deltaM) {
                setScreenWidth(screenWidth + deltaM);
                hudOverlay.showToast(String.format("屏幕宽度: %.2f m（已保存）", screenWidth));
            }
            @Override public void onAdjustCurve(float delta) {
                float next = screenCurvature + delta;
                if (next > 0.80f) next = 0.0f;
                setScreenCurvature(next);
                hudOverlay.showToast(String.format("曲面弧度: %.0f%%（已保存）", screenCurvature * 100));
            }
            @Override public void onToggleDistortion() {
                setDistortionEnabled(!enableDistortion);
                DebugLogger.log("HUD", "toggleDistortion=" + enableDistortion);
                hudOverlay.showToast(enableDistortion ? "CV10 畸变校正: 开（已保存）" : "CV10 畸变校正: 关（已保存）");
            }
            @Override public void onDepthMode(int mode) { setDepthMode(mode); }
            @Override public void onDepthStrength(int delta) { setDepthStrength(depthStrength + delta); }
            @Override public void onDepthPosition(int delta) { setDepthPosition(depthPosition + delta); }
            @Override public void onToggleLocalSr() {
                setLocalSr(!localSr);
                hudOverlay.showToast(localSr ? "局部 AI 超分已开启" : "局部 AI 超分已关闭");
            }
            @Override public void onCycleUpscaleMode() {
                int next = (upscaleMode + 1) % 4;
                setUpscaleMode(next);
                hudOverlay.showToast("超分引擎: " + VrEngineNative.upscaleShortName(upscaleMode));
            }
            @Override public void onToggleHardwareMipmap() {
                setHardwareMipmap(!hardwareMipmap);
                hudOverlay.showToast(hardwareMipmap ? "Mipmap 抗闪烁已开启（线性光 2xAF）" : "Mipmap 抗闪烁已关闭（线性 RGSS）");
            }
            @Override public void onCycleSharpness() {
                float next;
                if (sharpness < 0.05f) next = 0.35f;
                else if (sharpness < 0.48f) next = 0.65f;
                else if (sharpness < 0.82f) next = 1.0f;
                else next = 0.0f;
                setSharpness(next);
                String label = sharpness < 0.05f ? "关闭"
                    : (sharpness < 0.48f ? "柔和 (35%)" : (sharpness < 0.82f ? "标准 (65%)" : "锐利 (100%)"));
                hudOverlay.showToast("FSR 画面锐度: " + label + "（已保存）");
            }
            @Override public void onResetDefaults() {
                resetSpatialAndOptics();
                hudOverlay.showToast("已恢复默认空间与光学参数");
            }
            @Override public void onToggleDebugLogging() {
                boolean next = !DebugLogger.isEnabled();
                DebugLogger.setEnabled(VrHostService.this, next, getStatusSummary());
                hudOverlay.showToast(next ? "已开启调试日志 (debug_logs/)" : "已关闭调试日志");
                notifyStatus();
            }
            @Override public void onMarkDebugAnomaly() {
                DebugLogger.markAnomaly(VrHostService.this, "VR HUD 内标记异常", getStatusSummary());
                hudOverlay.showToast("已记录异常标记到日志");
            }
            @Override public void onExportDebugSnapshot() {
                new Thread(() -> {
                    String path = DebugLogger.captureFullSnapshot(VrHostService.this, getStatusSummary());
                    hudOverlay.showToast("已导出诊断快照");
                    extraInfo = "快照: " + path;
                    notifyStatus();
                }, "HudSnapshot").start();
            }
        };
    }

    private void applyWindowConfigsIfDirty() {
        boolean isCv10Output = (presentation != null);
        boolean hudCol = (hudOverlay != null && hudOverlay.isCollapsed());
        float hudMinV = (hudOverlay != null) ? hudOverlay.getActiveMinV() : 0.70f;
        if (hudOverlay != null) {
            hudOverlay.getActiveContentBounds(hudBoundsTmp);
        } else {
            hudBoundsTmp[0] = 0.0f; hudBoundsTmp[1] = 0.0f; hudBoundsTmp[2] = 1.0f; hudBoundsTmp[3] = 1.0f;
        }
        float cinAspect = computeEffectiveCinemaAspect();
        int cinW = cinemaPlayer.getVideoWidth();
        int cinH = cinemaPlayer.getVideoHeight();
        int h = 17;
        h = 31 * h + (isCv10Output ? 1 : 0);
        h = 31 * h + Float.floatToIntBits(ipdMm);
        h = 31 * h + Float.floatToIntBits(sharpness);
        h = 31 * h + (localSr ? 1 : 0);
        h = 31 * h + upscaleMode;
        h = 31 * h + (hardwareMipmap ? 1 : 0);
        h = 31 * h + (enableDistortion ? 1 : 0);
        h = 31 * h + Float.floatToIntBits(cinemaDim);
        h = 31 * h + Float.floatToIntBits(manualCenterShift);
        h = 31 * h + (stabilizationEnabled ? 1 : 0);
        h = 31 * h + cinemaLockMode;
        h = 31 * h + (rollLock ? 1 : 0);
        h = 31 * h + Float.floatToIntBits(predictLeadMs);
        h = 31 * h + (requirePulsar ? 1 : 0);
        h = 31 * h + controlMode;
        h = 31 * h + (gazeMode ? 1 : 0);
        h = 31 * h + (hudCol ? 1 : 0);
        h = 31 * h + Float.floatToIntBits(hudMinV);
        h = 31 * h + Float.floatToIntBits(hudBoundsTmp[0]);
        h = 31 * h + Float.floatToIntBits(hudBoundsTmp[1]);
        h = 31 * h + Float.floatToIntBits(hudBoundsTmp[2]);
        h = 31 * h + Float.floatToIntBits(hudBoundsTmp[3]);
        h = 31 * h + (screenInteract ? 1 : 0);
        h = 31 * h + (hudVisible ? 1 : 0);
        h = 31 * h + projW;
        h = 31 * h + projH;
        h = 31 * h + phoneStereoMode;
        h = 31 * h + Float.floatToIntBits(vr180Top);
        h = 31 * h + (forcePortrait ? 1 : 0);
        h = 31 * h + (phoneCrop169 ? 1 : 0);
        h = 31 * h + (phoneSwapEyes ? 1 : 0);
        h = 31 * h + (phoneTheaterMode ? 1 : 0);
        h = 31 * h + Math.round(theaterBlend * 1000f);
        h = 31 * h + (phoneWinVisible ? 1 : 0);
        int cinOverlay = cinemaWinVisible ? cinemaOverlayState : VrEngineNative.CINEMA_OVERLAY_NONE;
        h = 31 * h + (cinemaWinVisible ? 1 : 0);
        h = 31 * h + cinOverlay;
        h = 31 * h + (pcWinVisible ? 1 : 0);
        h = 31 * h + Float.floatToIntBits(screenDistance);
        h = 31 * h + Float.floatToIntBits(screenWidth);
        h = 31 * h + Float.floatToIntBits(screenCurvature);
        h = 31 * h + Float.floatToIntBits(screenPitchDeg);
        h = 31 * h + cinemaStereoMode;
        h = 31 * h + (cinemaSwapEyes ? 1 : 0);
        h = 31 * h + cinemaAspectOverride;
        h = 31 * h + (cinemaCropLetterbox ? 1 : 0);
        h = 31 * h + Float.floatToIntBits(cinAspect);
        h = 31 * h + cinW;
        h = 31 * h + cinH;
        h = 31 * h + Float.floatToIntBits(pcAspect);
        h = 31 * h + pcW;
        h = 31 * h + pcH;
        boolean subActive = cinemaWinVisible && subtitleOverlay.isActive();
        int subOffY = cinemaPlayer.getSubtitleOffsetY();
        h = 31 * h + (subActive ? 1 : 0);
        h = 31 * h + subOffY;
        h = 31 * h + Float.floatToIntBits(targetRefreshHz);
        h = 31 * h + (DebugLogger.isEnabled() ? 1 : 0);

        if (cfgSyncedOnce && h == lastCfgHash) return;
        lastCfgHash = h;
        cfgSyncedOnce = true;

        float tb = theaterBlend;
        float t = tb * tb * (3f - 2f * tb);
        float effDim = cinemaDim * (1f - t);
        boolean theaterActive = phoneTheaterMode && phoneWinVisible && !cinemaWinVisible;

        VrEngineNative.setInteractionTraceEnabled(DebugLogger.isEnabled());
        VrEngineNative.setTargetRefreshHz(targetRefreshHz);
        VrEngineNative.setOptics(ipdMm, enableDistortion, effDim, manualCenterShift, isCv10Output);
        VrEngineNative.setSharpness(sharpness);
        VrEngineNative.setUpscaleMode(upscaleMode);
        VrEngineNative.setHardwareMipmap(hardwareMipmap);
        VrEngineNative.setWindowTexSize(VrEngineNative.SLOT_PHONE_APP, projW, projH);
        VrEngineNative.setWindowTexSize(VrEngineNative.SLOT_CINEMA_3D, cinW, cinH);
        VrEngineNative.setWindowTexSize(VrEngineNative.SLOT_PC_DESKTOP, pcW, pcH);
        VrEngineNative.setWindowTexSize(VrEngineNative.SLOT_SUBTITLE, VrSubtitleOverlay.BUF_W, VrSubtitleOverlay.BUF_H);
        VrEngineNative.setWindowTexSize(VrEngineNative.SLOT_HUD, VrHudOverlay.BUF_W, VrHudOverlay.BUF_H);
        VrEngineNative.setSubtitleOffsetMeters(-subOffY * 0.0045f);
        VrEngineNative.setStabilization(stabilizationEnabled);
        VrEngineNative.setCinemaLockConfig(cinemaLockMode, rollLock, predictLeadMs);
        VrEngineNative.setTrackingOptions(requirePulsar, controlMode == VrEngineNative.CTRL_GAZE);
        VrEngineNative.setControlMode(controlMode);
        boolean pureCinema = (controlMode != VrEngineNative.CTRL_GAZE)
            && !screenInteract && (hudCol || cinemaWinVisible || theaterActive);
        VrEngineNative.setPointerOptions(pureCinema, screenInteract, hudCol, hudMinV);
        VrEngineNative.setHudActiveBounds(hudBoundsTmp[0], hudBoundsTmp[1], hudBoundsTmp[2], hudBoundsTmp[3]);

        boolean gimbalFollow = (cinemaLockMode == VrEngineNative.LOCK_GIMBAL);

        // Slot 0: Phone App / Giant Screen (supports 2D + live YouTube/Bilibili 3D SBS/OU/VR180/VR360!)
        float rawPhoneAspect = (float) projW / Math.max(1, projH);
        float phoneAspect;
        float cropOffX = 0f, cropOffY = 0f, cropScaleX = 1f, cropScaleY = 1f;
        int projection = VrEngineNative.projectionOf(phoneStereoMode);
        if (projection != VrEngineNative.PROJ_FLAT || phoneStereoMode == VrEngineNative.STEREO_2D) {
            if (projection == VrEngineNative.PROJ_180) {
                cropOffY = vr180Top;
                cropScaleY = 1f - 2f*cropOffY;
            }
            phoneAspect = rawPhoneAspect / cropScaleY;
        } else {
            if (phoneCrop169 && rawPhoneAspect >= 1.0f) {
                float targetSrcAspect = (phoneStereoMode == VrEngineNative.STEREO_FULL_SBS) ? (32f / 9f)
                    : (phoneStereoMode == VrEngineNative.STEREO_FULL_OU) ? (8f / 9f)
                    : (16f / 9f);
                if (rawPhoneAspect > targetSrcAspect + 0.01f) {
                    cropScaleX = targetSrcAspect / rawPhoneAspect;
                    cropOffX = (1f - cropScaleX) * 0.5f;
                } else if (rawPhoneAspect < targetSrcAspect - 0.01f) {
                    cropScaleY = rawPhoneAspect / targetSrcAspect;
                    cropOffY = (1f - cropScaleY) * 0.5f;
                }
                phoneAspect = 16f / 9f;
            } else {
                if (phoneStereoMode == VrEngineNative.STEREO_FULL_SBS) {
                    phoneAspect = rawPhoneAspect * 0.5f;
                } else if (phoneStereoMode == VrEngineNative.STEREO_FULL_OU) {
                    phoneAspect = rawPhoneAspect * 2.0f;
                } else {
                    phoneAspect = rawPhoneAspect;
                }
            }
        }
        phoneCropOffX = cropOffX;
        phoneCropOffY = cropOffY;
        phoneCropScaleX = cropScaleX;
        phoneCropScaleY = cropScaleY;
        float normalW = (phoneAspect < 1.0f) ? (screenWidth * 0.56f) : screenWidth;
        float normalCurve = (phoneAspect < 1.0f) ? (screenCurvature * 0.45f) : screenCurvature;
        float theaterDist = 7.5f;
        float theaterW = (phoneAspect < 1.0f) ? 4.6f : 8.4f;
        float theaterCurve = (phoneAspect < 1.0f) ? 0.08f : 0.18f;
        float phoneDist = screenDistance + (theaterDist - screenDistance) * t;
        float phoneW = normalW + (theaterW - normalW) * t;
        float phoneCurve = normalCurve + (theaterCurve - normalCurve) * t;
        float phoneYaw = (pcWinVisible && phoneWinVisible) ? 26.0f : 0.0f;
        // Lift flat/curved content screens slightly (+6 deg) so default sightline is comfortable
        // and cleanly separated above the floating HUD dock/drawer (keep VR180/360 horizons level).
        float contentPitch = screenPitchDeg + 6.0f;
        float phonePitch = (phoneStereoMode < VrEngineNative.STEREO_VR180) ? contentPitch : screenPitchDeg;
        float cinemaPitch = (cinemaStereoMode < VrEngineNative.STEREO_VR180) ? contentPitch : screenPitchDeg;
        VrEngineNative.setWindowUvCrop(VrEngineNative.SLOT_PHONE_APP, cropOffX, cropOffY, cropScaleX, cropScaleY);
        VrEngineNative.configureWindow(
            VrEngineNative.SLOT_PHONE_APP, phoneWinVisible,
            phoneYaw, phonePitch, phoneDist, phoneW, phoneAspect,
            phoneCurve,
            phoneStereoMode, phoneSwapEyes, gimbalFollow);

        // Slot 1: 3D Cinema (portrait adaptation matches Phone Cast FOV + supports aspect override & letterbox crop)
        float cinCropOffY = 0f, cinCropScaleY = 1f;
        if (cinemaCropLetterbox && VrEngineNative.projectionOf(cinemaStereoMode) == VrEngineNative.PROJ_FLAT) {
            cinCropOffY = 0.125f;
            cinCropScaleY = 0.75f;
        }
        boolean cinPortrait = (cinAspect < 1.0f);
        float cinWinW = cinPortrait ? (screenWidth * 0.72f) : (screenWidth * 1.45f);
        float cinCurve = cinPortrait ? (screenCurvature * 0.45f) : screenCurvature;
        VrEngineNative.setWindowUvCrop(VrEngineNative.SLOT_CINEMA_3D, 0f, cinCropOffY, 1f, cinCropScaleY);
        VrEngineNative.setCinemaOverlayState(cinOverlay);
        VrEngineNative.configureWindow(
            VrEngineNative.SLOT_CINEMA_3D, cinemaWinVisible,
            0.0f, cinemaPitch, screenDistance + 0.6f, cinWinW, cinAspect,
            cinCurve, cinemaStereoMode, cinemaSwapEyes, gimbalFollow);

        // Slot 2: PC Desktop
        float pcYaw = (pcWinVisible && phoneWinVisible) ? -26.0f : 0.0f;
        VrEngineNative.configureWindow(
            VrEngineNative.SLOT_PC_DESKTOP, pcWinVisible,
            pcYaw, contentPitch, screenDistance, screenWidth * 1.05f, pcAspect,
            screenCurvature, VrEngineNative.STEREO_2D, false, gimbalFollow);

        // Slot 3: Independent Cinema-following Subtitle Layer (non-interactive, Pass 4 direct single-pass)
        VrEngineNative.configureWindow(
            VrEngineNative.SLOT_SUBTITLE, subActive,
            0.0f, cinemaPitch, screenDistance + 0.56f, cinWinW * 0.92f,
            (float) VrSubtitleOverlay.W / VrSubtitleOverlay.H, cinCurve,
            VrEngineNative.STEREO_2D, false, gimbalFollow);

        // Slot 4: In-VR Native Floating HUD Dock & Drawers (glides smoothly below screen in Gimbal mode!)
        VrEngineNative.configureWindow(
            VrEngineNative.SLOT_HUD, hudVisible,
            0.0f, screenPitchDeg - 21.0f, 1.65f, 1.56f,
            (float) VrHudOverlay.W / VrHudOverlay.H, 0.16f,
            VrEngineNative.STEREO_2D, false, gimbalFollow);
    }

    // -------------------------------------------------------------------------
    // Public Actions invoked by Companion UI / Touchpad
    // -------------------------------------------------------------------------

    public void startPhoneProjection(int resultCode, Intent data, boolean fullDisplay) {
        startAsForeground(true);
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        if (mpm == null) return;
        stopPhoneProjection();
        mediaProjection = mpm.getMediaProjection(resultCode, data);
        if (mediaProjection == null) return;
        MediaProjection session = mediaProjection;
        captureFullDisplay = fullDisplay;
        session.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() {
                if (mediaProjection == session) stopPhoneProjection();
            }
            @Override public void onCapturedContentResize(int width, int height) {
                if (mediaProjection == session && phoneVirtualDisplay != null) {
                    // A delayed content callback must not undo a more recent display rotation.
                    resizePhoneVirtualDisplayIfNeeded(fullDisplay ? defaultPhoneCaptureSpec()
                            : phoneCaptureSpec(width, height));
                }
            }
        }, mainHandler);
        hideCinemaForPhoneCast();
        phoneWinVisible = true;
        cinemaWinVisible = false;
        reattachPhoneVirtualDisplaySurface();
        if (mediaProjection == null) return;
        extraInfo = "巨幕投屏已开启（支持把任意手机 App 拉进空间）";
        DebugLogger.logf("PROJ", "startPhoneProjection %dx%d portrait=%s", projW, projH, forcePortrait);
        notifyStatus();
    }

    private int[] defaultPhoneCaptureSpec() {
        Point size = new Point();
        displayManager.getDisplay(Display.DEFAULT_DISPLAY).getRealSize(size);
        return phoneCaptureSpec(size.x, size.y);
    }

    private int[] phoneCaptureSpec(int width, int height) {
        // OES receives the surface directly. Preserve odd window sizes too.
        int dpi = getResources().getConfiguration().densityDpi;
        int maxEdge = Math.max(width, height);
        if (maxEdge <= 3200) return new int[]{width, height, dpi};
        float scale = 3200f / maxEdge;
        return new int[]{Math.round(width * scale), Math.round(height * scale),
                         Math.max(160, Math.round(dpi * scale))};
    }

    private void failPhoneProjection(RuntimeException error) {
        Log.e(TAG, "Phone projection surface update failed", error);
        stopPhoneProjection();
        extraInfo = "投屏画面更新失败，请重新授权投屏：" + error.getMessage();
        notifyStatus();
    }

    private void reattachPhoneVirtualDisplaySurface() {
        Surface surface = winSurfaces[VrEngineNative.SLOT_PHONE_APP];
        SurfaceTexture texture = winTextures[VrEngineNative.SLOT_PHONE_APP];
        if (mediaProjection == null || surface == null || texture == null) return;
        try {
            // Only one createVirtualDisplay per authorization. Replugging replaces the surface.
            if (phoneVirtualDisplay != null) {
                texture.setDefaultBufferSize(projW, projH);
                phoneVirtualDisplay.setSurface(surface);
                DebugLogger.logf("PROJ", "reattached VirtualDisplay surface (%dx%d)", projW, projH);
                return;
            }
            int[] spec = defaultPhoneCaptureSpec();
            projW = spec[0];
            projH = spec[1];
            texture.setDefaultBufferSize(projW, projH);
            phoneVirtualDisplay = mediaProjection.createVirtualDisplay(
                "PulsarHomePhoneScreen", projW, projH, spec[2],
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, mainHandler);
            if (phoneVirtualDisplay == null) throw new IllegalStateException("无法创建投屏显示");
            DebugLogger.logf("PROJ", "createVirtualDisplay %dx%d @%ddpi", projW, projH, spec[2]);
        } catch (RuntimeException error) {
            failPhoneProjection(error);
        }
    }

    private void resizePhoneVirtualDisplayIfNeeded(int[] spec) {
        if (spec[0] == projW && spec[1] == projH) return;
        if (VrEngineNative.projectionOf(phoneStereoMode) == VrEngineNative.PROJ_180) {
            vr180Top = 0;
            winHasFrame[VrEngineNative.SLOT_PHONE_APP] = false;
            LayoutProbe current = phoneProbe;
            phoneProbe = new LayoutProbe(current != null && current.detectLayout);
        }
        try {
            SurfaceTexture texture = winTextures[VrEngineNative.SLOT_PHONE_APP];
            if (texture != null) texture.setDefaultBufferSize(spec[0], spec[1]);
            phoneVirtualDisplay.resize(spec[0], spec[1], spec[2]);
            projW = spec[0];
            projH = spec[1];
            DebugLogger.logf("PROJ", "resizeVirtualDisplay %dx%d @%ddpi", projW, projH, spec[2]);
        } catch (RuntimeException error) {
            failPhoneProjection(error);
        }
    }

    public boolean setPhoneScreenDim(boolean enable) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(() -> setPhoneScreenDim(enable));
            return enable;
        }
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        if (!enable) {
            if (phoneDimOverlayView != null && wm != null) {
                try {
                    wm.removeViewImmediate(phoneDimOverlayView);
                } catch (Throwable ignored) {}
            }
            phoneDimOverlayView = null;
            if (phoneScreenDimActive) {
                phoneScreenDimActive = false;
                DebugLogger.log("PROJ", "Ultra-dim power-save overlay disabled");
                notifyStatus();
            }
            return true;
        }
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            phoneScreenDimActive = false;
            if (hudOverlay != null) {
                hudOverlay.showToast("请先在平板端开启「悬浮窗」权限以支持极暗省电");
            }
            notifyStatus();
            return false;
        }
        if (phoneDimOverlayView != null) {
            phoneScreenDimActive = true;
            return true;
        }
        if (wm == null) return false;
        try {
            View v = new View(this);
            v.setBackgroundColor(Color.TRANSPARENT);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                1, 1,
                (Build.VERSION.SDK_INT >= 26)
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                    | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                    | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.screenBrightness = 0.001f;
            lp.alpha = 0.0f;
            phoneScreenDimEnabledUptimeMs = SystemClock.uptimeMillis();
            v.setOnTouchListener((view, ev) -> {
                int act = ev.getActionMasked();
                if (act == MotionEvent.ACTION_OUTSIDE || act == MotionEvent.ACTION_DOWN) {
                    long now = SystemClock.uptimeMillis();
                    // Ignore the enabling button tap (500ms grace) & VR/CF20-injected Accessibility gestures
                    if (now - phoneScreenDimEnabledUptimeMs < 500L) return false;
                    if (VrAccessibilityService.isSyntheticGestureActive()) return false;
                    DebugLogger.logf("PROJ", "Physical tablet touch detected (act=%d) -> disabling ultra-dim", act);
                    setPhoneScreenDim(false);
                    if (hudOverlay != null) {
                        hudOverlay.showToast("触碰平板已恢复正常亮度");
                    }
                }
                return false;
            });
            wm.addView(v, lp);
            phoneDimOverlayView = v;
            phoneScreenDimActive = true;
            DebugLogger.log("PROJ", "Ultra-dim power-save overlay enabled (brightness=0.001, keepScreenOn=true)");
            notifyStatus();
            return true;
        } catch (Throwable t) {
            phoneDimOverlayView = null;
            phoneScreenDimActive = false;
            DebugLogger.log("PROJ", "Ultra-dim overlay addView failed: " + t.getMessage());
            if (hudOverlay != null) {
                hudOverlay.showToast("开启极暗省电失败: " + t.getMessage());
            }
            notifyStatus();
            return false;
        }
    }

    public void togglePhoneScreenDim() {
        boolean want = !phoneScreenDimActive;
        boolean ok = setPhoneScreenDim(want);
        if (ok && hudOverlay != null) {
            hudOverlay.showToast(want ? "平板已进入极暗省电（眼镜亮度不变）" : "已恢复平板正常亮度");
        }
    }

    public void stopPhoneProjection() {
        if (phoneScreenDimActive) setPhoneScreenDim(false);
        if (phoneVirtualDisplay != null) { phoneVirtualDisplay.release(); phoneVirtualDisplay = null; }
        if (mediaProjection != null) { mediaProjection.stop(); mediaProjection = null; }
        winHasFrame[VrEngineNative.SLOT_PHONE_APP] = false;
        VrEngineNative.setWindowTexMatrix(VrEngineNative.SLOT_PHONE_APP, null, false);
        phoneProbe = null;
        vr180Top = 0;
        phoneStereoMode = VrEngineNative.STEREO_2D; // Reset to 2D on stop so next launch starts clean
    }

    private String queryDisplayName(Uri uri) {
        if (uri == null) return "本地 3D 视频";
        try (android.database.Cursor c = getContentResolver().query(
                uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.trim().isEmpty()) return n.trim();
            }
        } catch (Throwable ignored) {}
        String seg = uri.getLastPathSegment();
        return (seg != null && !seg.isEmpty()) ? seg : "本地 3D 视频";
    }

    private void applyAutoDetectedStereo(String name) {
        cinemaProbe = null;
        winHasFrame[VrEngineNative.SLOT_CINEMA_3D] = false;
        VrEngineNative.setWindowTexMatrix(VrEngineNative.SLOT_CINEMA_3D, null, false);
        int tagged = CinemaPlayer.detectStereoModeFromName(name);
        // Each new untagged source starts as one frame, never the previous movie's split.
        cinemaStereoMode = tagged < 0 ? VrEngineNative.STEREO_2D : tagged;
        cinemaAutoSize = tagged >= 0 && VrEngineNative.projectionOf(tagged) == VrEngineNative.PROJ_FLAT
                && !CinemaPlayer.explicitSize(name);
        if (tagged < 0) cinemaProbe = new LayoutProbe(true);
        settingsVersion++;
        markHudDirty();
    }

    private void updateCinemaAspectMode() {
        // Resize Cinema SurfaceTexture buffer to native video dimensions so libmpv (keepaspect=no)
        // never squishes portrait 9:16 gallery videos, 21:9 movies, or 4K/8K VR180/360 streams.
        SurfaceTexture st = winTextures[VrEngineNative.SLOT_CINEMA_3D];
        int vw = cinemaPlayer.getVideoWidth();
        int vh = cinemaPlayer.getVideoHeight();
        if (st != null && vw > 0 && vh > 0) {
            int maxDim = 7680;
            int bw = vw, bh = vh;
            if (bw > maxDim || bh > maxDim) {
                float s = (float) maxDim / Math.max(bw, bh);
                bw = Math.max(2, Math.round(bw * s) & ~1);
                bh = Math.max(2, Math.round(bh * s) & ~1);
            }
            try { st.setDefaultBufferSize(bw, bh); } catch (Throwable ignored) {}
        }
        if (!cinemaAutoSize) return;
        int layout = VrEngineNative.layoutOf(cinemaStereoMode);
        int mode = sizedMode(false, VrEngineNative.PROJ_FLAT, layout);
        if (mode == cinemaStereoMode) return;
        cinemaStereoMode = mode;
        settingsVersion++;
        markHudDirty();
    }

    public void openCinemaVideo(Uri uri) {
        if (uri == null) return;
        String name = queryDisplayName(uri);
        CinemaPlaylistStore.QueueItem qi = new CinemaPlaylistStore.QueueItem(
            CinemaPlaylistStore.KIND_LOCAL, name, uri.toString(), null, null, null);
        cinemaQueue.setSingle(qi);
        CinemaPlaylistStore.recordHistory(this, qi);
        openCinemaVideoInternal(uri, name);
    }

    private void openCinemaVideoInternal(Uri uri, String name) {
        Surface s = winSurfaces[VrEngineNative.SLOT_CINEMA_3D];
        if (s == null) {
            extraInfo = "请先开启 VR Home（连接外屏或开启单屏预览）";
            notifyStatus();
            return;
        }
        cinemaLoadSeq++;
        autoSubAttemptedTitle = "";
        cachedOnlineSubIdx = -1;
        cinemaTitle = name;
        applyAutoDetectedStereo(name);
        stopPhoneProjectionForCinema();
        cinemaWinVisible = true;
        cinemaDim = 0.14f;
        cinemaLoading = true;
        cinemaOverlayState = VrEngineNative.CINEMA_OVERLAY_BUFFERING;
        if (hudOverlay != null) hudOverlay.showToast("正在加载视频: " + name);
        cinemaPlayer.setLoopSingle(cinemaQueue.getLoopMode() == CinemaPlaylistStore.LOOP_SINGLE);
        DebugLogger.logf("CINEMA", "openVideo name=%s uri=%s stereo=%d", name, uri, cinemaStereoMode);
        cinemaPlayer.open(uri, s, cinemaStereoMode, makeCinemaCallback());
    }

    public void openCinemaUrl(String url) {
        if (url == null || url.trim().isEmpty()) return;
        String clean = url.trim();
        savedCinemaUrl = clean;
        saveSettings();
        LanServerConfig.Store.recordStream(this, null, clean);
        String seg = Uri.parse(clean).getLastPathSegment();
        String title = (seg == null || seg.isEmpty()) ? clean : seg;
        CinemaPlaylistStore.QueueItem qi = new CinemaPlaylistStore.QueueItem(
            CinemaPlaylistStore.KIND_STREAM, title, clean, null, null, null);
        cinemaQueue.setSingle(qi);
        CinemaPlaylistStore.recordHistory(this, qi);
        openCinemaUrlInternal(clean, title);
    }

    private void openCinemaUrlInternal(String clean, String title) {
        Surface s = winSurfaces[VrEngineNative.SLOT_CINEMA_3D];
        if (s == null) {
            extraInfo = "请先开启 VR Home（连接外屏或开启单屏预览）";
            notifyStatus();
            return;
        }
        cinemaLoadSeq++;
        autoSubAttemptedTitle = "";
        cachedOnlineSubIdx = -1;
        cinemaTitle = title;
        applyAutoDetectedStereo(title);
        stopPhoneProjectionForCinema();
        cinemaWinVisible = true;
        cinemaDim = 0.14f;
        cinemaLoading = true;
        cinemaOverlayState = VrEngineNative.CINEMA_OVERLAY_BUFFERING;
        if (hudOverlay != null) hudOverlay.showToast("正在缓冲视频流: " + title);
        cinemaPlayer.setLoopSingle(cinemaQueue.getLoopMode() == CinemaPlaylistStore.LOOP_SINGLE);
        DebugLogger.logf("CINEMA", "openUrl url=%s stereo=%d", clean, cinemaStereoMode);
        cinemaPlayer.openUrl(clean, s, cinemaStereoMode, makeCinemaCallback());
    }

    /** Open a video from SMB2/3, WebDAV/WebDAVS, DLNA, or FTP/FTPS into 3D Cinema (auto-queues folder + matches .srt). */
    public void openLanMediaItem(LanServerConfig server, LanServerConfig.MediaItem item,
                                 java.util.List<LanServerConfig.MediaItem> siblings) {
        if (server == null || item == null) return;
        // Build folder playlist queue from sibling videos so Prev/Next & auto-advance work seamlessly
        java.util.List<CinemaPlaylistStore.QueueItem> q = new java.util.ArrayList<>();
        int startIdx = 0;
        if (siblings != null && !siblings.isEmpty()) {
            for (LanServerConfig.MediaItem sib : siblings) {
                if (sib != null && !sib.directory && sib.isVideo()) {
                    if (sib.path.equals(item.path) && sib.name.equals(item.name)) startIdx = q.size();
                    q.add(new CinemaPlaylistStore.QueueItem(
                        CinemaPlaylistStore.KIND_LAN, sib.name, "", server, sib, siblings));
                }
            }
        }
        if (q.isEmpty()) {
            q.add(new CinemaPlaylistStore.QueueItem(
                CinemaPlaylistStore.KIND_LAN, item.name, "", server, item, siblings));
        }
        cinemaQueue.setQueue(q, startIdx);
        CinemaPlaylistStore.recordHistory(this, cinemaQueue.current());
        openLanMediaItemInternal(server, item, siblings);
    }

    private void openLanMediaItemInternal(LanServerConfig server, LanServerConfig.MediaItem item,
                                          java.util.List<LanServerConfig.MediaItem> siblings) {
        Surface s = winSurfaces[VrEngineNative.SLOT_CINEMA_3D];
        if (s == null) {
            extraInfo = "请先开启 VR Home（连接外屏或开启单屏预览）";
            notifyStatus();
            return;
        }
        final long seq = ++cinemaLoadSeq;
        autoSubAttemptedTitle = "";
        cachedOnlineSubIdx = -1;
        cinemaPlayer.stop();
        cinemaTitle = item.name;
        applyAutoDetectedStereo(item.name);
        stopPhoneProjectionForCinema();
        cinemaWinVisible = true;
        cinemaDim = 0.14f;
        cinemaLoading = true;
        cinemaOverlayState = VrEngineNative.CINEMA_OVERLAY_BUFFERING;
        extraInfo = "正在连接 " + server.protocolLabel() + " · " + item.name + "...";
        if (hudOverlay != null) hudOverlay.showToast("正在缓冲局域网视频: " + item.name);
        notifyStatus();
        Thread t = new Thread(() -> {
            try {
                String playUrl = LanMediaHub.resolvePlayableUrl(lanStreamProxy, server, item);
                String resumeKey = LanMediaHub.buildResumeKey(server, item);
                LanServerConfig.MediaItem autoSub = LanMediaHub.findMatchingSubtitle(item, siblings);
                mainHandler.post(() -> {
                    if (seq != cinemaLoadSeq) return;
                    Surface surf = winSurfaces[VrEngineNative.SLOT_CINEMA_3D];
                    if (surf == null) {
                        cinemaLoading = false;
                        return;
                    }
                    cinemaPlayer.setLoopSingle(cinemaQueue.getLoopMode() == CinemaPlaylistStore.LOOP_SINGLE);
                    DebugLogger.logf("CINEMA", "openLan proto=%s name=%s url=%s stereo=%d",
                        server.protocol, item.name, playUrl, cinemaStereoMode);
                    cinemaPlayer.openUrl(playUrl, null, resumeKey, surf, cinemaStereoMode, makeCinemaCallback());
                    if (autoSub != null) {
                        loadLanSubtitleAsync(server, autoSub);
                    }
                });
            } catch (Throwable e) {
                DebugLogger.log("CINEMA", "openLan failed: " + e.getMessage());
                mainHandler.post(() -> {
                    if (seq == cinemaLoadSeq) {
                        cinemaLoading = false;
                        cinemaOverlayState = VrEngineNative.CINEMA_OVERLAY_NONE;
                    }
                    extraInfo = "局域网播放失败: " + e.getMessage();
                    if (hudOverlay != null) hudOverlay.showToast(extraInfo);
                    notifyStatus();
                });
            }
        }, "PulsarLanOpen");
        t.setDaemon(true);
        t.start();
    }

    public interface OnlineSubSearchCallback {
        void onResult(java.util.List<OnlineSubtitleClient.SubCandidate> candidates, String error);
    }

    private volatile boolean cinemaLoading = false;
    private volatile long cinemaLoadSeq = 0L;
    private volatile int cinemaOverlayState = VrEngineNative.CINEMA_OVERLAY_NONE;
    private final java.util.List<OnlineSubtitleClient.SubCandidate> cachedOnlineSubs = new java.util.ArrayList<>();
    private volatile int cachedOnlineSubIdx = -1;
    private volatile String cachedOnlineSubTitle = "";
    private volatile String autoSubAttemptedTitle = "";
    private volatile boolean onlineSubSearching = false;

    public String getCinemaTitle() { return cinemaTitle; }

    public synchronized java.util.List<OnlineSubtitleClient.SubCandidate> getCachedOnlineSubtitles() {
        return new java.util.ArrayList<>(cachedOnlineSubs);
    }

    public int getCachedOnlineSubIndex() { return cachedOnlineSubIdx; }

    public void searchOnlineSubtitlesAsync(String query, OnlineSubSearchCallback cb) {
        final String q = (query == null || query.trim().isEmpty()) ? cinemaTitle : query.trim();
        final int durMs = cinemaPlayer.getDurationMs();
        if (q == null || q.isEmpty()) {
            if (cb != null) mainHandler.post(() -> cb.onResult(java.util.Collections.emptyList(), "请先输入片名或播放视频"));
            return;
        }
        onlineSubSearching = true;
        Thread t = new Thread(() -> {
            try {
                java.util.List<OnlineSubtitleClient.SubCandidate> list = OnlineSubtitleClient.search(q, durMs);
                synchronized (VrHostService.this) {
                    cachedOnlineSubs.clear();
                    cachedOnlineSubs.addAll(list);
                    cachedOnlineSubTitle = cinemaTitle != null ? cinemaTitle : q;
                    cachedOnlineSubIdx = -1;
                }
                onlineSubSearching = false;
                if (cb != null) mainHandler.post(() -> cb.onResult(list, null));
            } catch (Throwable e) {
                onlineSubSearching = false;
                DebugLogger.log("CINEMA", "onlineSub search failed: " + e.getMessage());
                if (cb != null) mainHandler.post(() -> cb.onResult(java.util.Collections.emptyList(), e.getMessage()));
            }
        }, "PulsarOnlineSubSearch");
        t.setDaemon(true);
        t.start();
    }

    public void applyOnlineSubtitleAsync(OnlineSubtitleClient.SubCandidate cand, int idx, Runnable onApplied) {
        if (cand == null) return;
        Thread t = new Thread(() -> {
            try (java.io.InputStream in = OnlineSubtitleClient.download(cand)) {
                int count = cinemaPlayer.loadExternalSrt(in, "在线: " + cand.name);
                if (count <= 0) {
                    String msg = "该在线字幕解析为空 (0 条)，建议切换其他字幕";
                    mainHandler.post(() -> {
                        extraInfo = msg;
                        if (hudOverlay != null) hudOverlay.showToast(msg);
                        notifyStatus();
                    });
                    return;
                }
                cachedOnlineSubIdx = idx;
                String msg = "已加载在线字幕: " + cand.name + " (" + count + " 条)";
                mainHandler.post(() -> {
                    extraInfo = msg;
                    if (hudOverlay != null) {
                        hudOverlay.showToast(msg);
                        hudOverlay.markDirty();
                    }
                    notifyStatus();
                    if (onApplied != null) onApplied.run();
                });
            } catch (Throwable e) {
                DebugLogger.log("CINEMA", "applyOnlineSubtitle failed: " + e.getMessage());
                mainHandler.post(() -> {
                    String msg = "在线字幕加载失败: " + e.getMessage();
                    extraInfo = msg;
                    if (hudOverlay != null) hudOverlay.showToast(msg);
                    notifyStatus();
                });
            }
        }, "PulsarOnlineSubLoad");
        t.setDaemon(true);
        t.start();
    }

    public void cycleOrSearchOnlineSubtitle() {
        final String curTitle = cinemaTitle != null ? cinemaTitle : "";
        if (curTitle.isEmpty()) {
            if (hudOverlay != null) hudOverlay.showToast("请先播放视频再搜索在线字幕");
            return;
        }
        OnlineSubtitleClient.SubCandidate nextCand = null;
        int nextIdx = -1;
        int total = 0;
        synchronized (this) {
            if (curTitle.equals(cachedOnlineSubTitle) && !cachedOnlineSubs.isEmpty()) {
                total = cachedOnlineSubs.size();
                nextIdx = (cachedOnlineSubIdx + 1) % total;
                nextCand = cachedOnlineSubs.get(nextIdx);
            }
        }
        if (nextCand != null) {
            final int fIdx = nextIdx;
            final int fTotal = total;
            final OnlineSubtitleClient.SubCandidate fCand = nextCand;
            if (hudOverlay != null) {
                hudOverlay.showToast("切换在线字幕 " + (fIdx + 1) + "/" + fTotal + "...");
            }
            applyOnlineSubtitleAsync(fCand, fIdx, null);
            return;
        }
        if (onlineSubSearching) {
            if (hudOverlay != null) hudOverlay.showToast("正在搜索在线字幕...");
            return;
        }
        if (hudOverlay != null) hudOverlay.showToast("正在联网匹配在线字幕...");
        searchOnlineSubtitlesAsync(curTitle, (list, err) -> {
            if (err != null) {
                if (hudOverlay != null) hudOverlay.showToast("在线字幕搜索失败: " + err);
            } else if (list == null || list.isEmpty()) {
                if (hudOverlay != null) hudOverlay.showToast("未搜到匹配在线字幕，可在 APP 手动改关键词搜");
            } else {
                applyOnlineSubtitleAsync(list.get(0), 0, null);
            }
        });
    }

    private void maybeAutoFetchOnlineSubtitle() {
        if (!cinemaWinVisible || !cinemaPlayer.isPrepared()) return;
        // Skip only when a local/external subtitle or an embedded Chinese subtitle track is already active
        if (cinemaPlayer.getExternalSubtitleCount() > 0 || cinemaPlayer.hasEmbeddedChineseSubtitle()) return;
        final String title = cinemaTitle != null ? cinemaTitle.trim() : "";
        if (title.isEmpty() || title.equals(autoSubAttemptedTitle) || onlineSubSearching) return;
        autoSubAttemptedTitle = title;
        final long openSeq = cinemaLoadSeq;
        searchOnlineSubtitlesAsync(title, (list, err) -> {
            if (err != null || list == null || list.isEmpty()) return;
            if (openSeq != cinemaLoadSeq || !title.equals(cinemaTitle)) return;
            if (cinemaPlayer.getExternalSubtitleCount() > 0 || cinemaPlayer.hasEmbeddedChineseSubtitle()) return;
            Thread t = new Thread(() -> {
                int maxTry = Math.min(3, list.size());
                for (int i = 0; i < maxTry; i++) {
                    if (openSeq != cinemaLoadSeq || !title.equals(cinemaTitle)) return;
                    OnlineSubtitleClient.SubCandidate cand = list.get(i);
                    try (java.io.InputStream in = OnlineSubtitleClient.download(cand)) {
                        int count = cinemaPlayer.loadExternalSrt(in, "在线: " + cand.name);
                        if (count > 0) {
                            cachedOnlineSubIdx = i;
                            String msg = "已自动匹配在线字幕: " + cand.name + " (" + count + " 条)";
                            mainHandler.post(() -> {
                                extraInfo = msg;
                                if (hudOverlay != null) {
                                    hudOverlay.showToast(msg);
                                    hudOverlay.markDirty();
                                }
                                notifyStatus();
                            });
                            return;
                        }
                    } catch (Throwable ignored) {}
                }
            }, "PulsarAutoSubTry");
            t.setDaemon(true);
            t.start();
        });
    }

    private CinemaPlayer.Callback makeCinemaCallback() {
        return new CinemaPlayer.Callback() {
            @Override public void onVideoAspect(float aspect) {
                cinemaLoading = false;
                updateCinemaAspectMode();
                mainHandler.postDelayed(VrHostService.this::maybeAutoFetchOnlineSubtitle, 800);
            }
            @Override public void onState(String msg) {
                if (msg != null && (msg.contains("出错") || msg.contains("错误") || msg.contains("失败"))) {
                    cinemaLoading = false;
                    cinemaOverlayState = VrEngineNative.CINEMA_OVERLAY_NONE;
                } else if (cinemaPlayer.isPrepared()) {
                    mainHandler.postDelayed(VrHostService.this::maybeAutoFetchOnlineSubtitle, 800);
                }
                extraInfo = msg;
                DebugLogger.log("CINEMA", msg);
                notifyStatus();
            }
            @Override public void onCompleted() {
                cinemaLoading = false;
                mainHandler.post(VrHostService.this::handleCinemaPlaybackCompleted);
            }
        };
    }

    private void handleCinemaPlaybackCompleted() {
        if (cinemaSleepAfterCurrent) {
            cinemaSleepAfterCurrent = false;
            cinemaSleepDeadlineMs = 0L;
            extraInfo = "本集已播完，定时关闭生效";
            if (hudOverlay != null) hudOverlay.showToast(extraInfo);
            notifyStatus();
            return;
        }
        CinemaPlaylistStore.QueueItem next = cinemaQueue.nextOnCompletion();
        if (next != null) {
            playQueueItem(next);
        } else {
            extraInfo = "播放完成";
            notifyStatus();
        }
    }

    private void playQueueItem(CinemaPlaylistStore.QueueItem qi) {
        if (qi == null) return;
        CinemaPlaylistStore.recordHistory(this, qi);
        if (CinemaPlaylistStore.KIND_LAN.equals(qi.kind) && qi.lanServer != null && qi.lanItem != null) {
            openLanMediaItemInternal(qi.lanServer, qi.lanItem, qi.lanSiblings);
        } else if (CinemaPlaylistStore.KIND_CLOUD.equals(qi.kind) && qi.cloudAccount != null && qi.lanItem != null) {
            openCloudMediaItemInternal(qi.cloudAccount, qi.lanItem, qi.lanSiblings);
        } else if (CinemaPlaylistStore.KIND_STREAM.equals(qi.kind)) {
            openCinemaUrlInternal(qi.uriOrUrl, qi.title);
        } else if (qi.uriOrUrl != null && !qi.uriOrUrl.isEmpty()) {
            openCinemaVideoInternal(Uri.parse(qi.uriOrUrl), qi.title);
        }
    }

    public void openCinemaHistoryEntry(CinemaPlaylistStore.HistoryEntry entry) {
        if (entry == null) return;
        if (CinemaPlaylistStore.KIND_LAN.equals(entry.kind) && entry.lanServer != null && entry.lanItem != null) {
            openLanMediaItem(entry.lanServer, entry.lanItem, null);
        } else if (CinemaPlaylistStore.KIND_CLOUD.equals(entry.kind) && entry.cloudAccount != null && entry.lanItem != null) {
            openCloudMediaItem(entry.cloudAccount, entry.lanItem, null);
        } else if (CinemaPlaylistStore.KIND_STREAM.equals(entry.kind)) {
            openCinemaUrl(entry.uriOrUrl);
        } else if (entry.uriOrUrl != null && !entry.uriOrUrl.isEmpty()) {
            openCinemaVideo(Uri.parse(entry.uriOrUrl));
        }
    }

    /** Open a cloud drive video into 3D Cinema (auto-queues folder + matches .srt/.ass/.vtt). */
    public void openCloudMediaItem(CloudAccountConfig account, LanServerConfig.MediaItem item,
                                   java.util.List<LanServerConfig.MediaItem> siblings) {
        if (account == null || item == null) return;
        java.util.List<CinemaPlaylistStore.QueueItem> q = new java.util.ArrayList<>();
        int startIdx = 0;
        if (siblings != null && !siblings.isEmpty()) {
            for (LanServerConfig.MediaItem sib : siblings) {
                if (sib != null && !sib.directory && sib.isVideo()) {
                    if (sib.path.equals(item.path) && sib.name.equals(item.name)) startIdx = q.size();
                    q.add(new CinemaPlaylistStore.QueueItem(
                        CinemaPlaylistStore.KIND_CLOUD, sib.name, "", null, account, sib, siblings));
                }
            }
        }
        if (q.isEmpty()) {
            q.add(new CinemaPlaylistStore.QueueItem(
                CinemaPlaylistStore.KIND_CLOUD, item.name, "", null, account, item, siblings));
        }
        cinemaQueue.setQueue(q, startIdx);
        CinemaPlaylistStore.recordHistory(this, cinemaQueue.current());
        openCloudMediaItemInternal(account, item, siblings);
    }

    private void openCloudMediaItemInternal(CloudAccountConfig account, LanServerConfig.MediaItem item,
                                            java.util.List<LanServerConfig.MediaItem> siblings) {
        Surface s = winSurfaces[VrEngineNative.SLOT_CINEMA_3D];
        if (s == null) {
            extraInfo = "请先开启 VR Home（连接外屏或开启单屏预览）";
            notifyStatus();
            return;
        }
        final long seq = ++cinemaLoadSeq;
        autoSubAttemptedTitle = "";
        cachedOnlineSubIdx = -1;
        cinemaPlayer.stop();
        cinemaTitle = item.name;
        applyAutoDetectedStereo(item.name);
        stopPhoneProjectionForCinema();
        cinemaWinVisible = true;
        cinemaDim = 0.14f;
        cinemaLoading = true;
        cinemaOverlayState = VrEngineNative.CINEMA_OVERLAY_BUFFERING;
        extraInfo = "正在缓冲 " + CloudAccountConfig.providerLabel(account.provider) + " · " + item.name + "...";
        if (hudOverlay != null) hudOverlay.showToast("正在缓冲云盘视频: " + item.name);
        notifyStatus();
        Thread t = new Thread(() -> {
            try {
                String playUrl = CloudDriveClient.resolvePlayableUrl(lanStreamProxy, account, item);
                String resumeKey = CloudDriveClient.buildResumeKey(account, item);
                LanServerConfig.MediaItem autoSub = LanMediaHub.findMatchingSubtitle(item, siblings);
                // Persist any refreshed accessToken / driveId
                CloudAccountConfig.upsert(VrHostService.this, account);
                mainHandler.post(() -> {
                    if (seq != cinemaLoadSeq) return;
                    Surface surf = winSurfaces[VrEngineNative.SLOT_CINEMA_3D];
                    if (surf == null) {
                        cinemaLoading = false;
                        return;
                    }
                    cinemaPlayer.setLoopSingle(cinemaQueue.getLoopMode() == CinemaPlaylistStore.LOOP_SINGLE);
                    DebugLogger.logf("CINEMA", "openCloud provider=%s name=%s url=%s stereo=%d",
                        account.provider, item.name, playUrl, cinemaStereoMode);
                    cinemaPlayer.openUrl(playUrl, null, resumeKey, surf, cinemaStereoMode, makeCinemaCallback());
                    if (autoSub != null) {
                        loadCloudSubtitleAsync(account, autoSub);
                    }
                });
            } catch (Throwable e) {
                DebugLogger.log("CINEMA", "openCloud failed: " + e.getMessage());
                mainHandler.post(() -> {
                    if (seq == cinemaLoadSeq) {
                        cinemaLoading = false;
                        cinemaOverlayState = VrEngineNative.CINEMA_OVERLAY_NONE;
                    }
                    extraInfo = "云盘播放失败: " + e.getMessage();
                    if (hudOverlay != null) hudOverlay.showToast(extraInfo);
                    notifyStatus();
                });
            }
        }, "PulsarCloudOpen");
        t.setDaemon(true);
        t.start();
    }

    public void loadCloudSubtitleAsync(CloudAccountConfig account, LanServerConfig.MediaItem subItem) {
        if (account == null || subItem == null) return;
        Thread t = new Thread(() -> {
            try (java.io.InputStream in = CloudDriveClient.openSubtitleStream(account, subItem)) {
                int count = cinemaPlayer.loadExternalSrt(in, "云盘: " + subItem.name);
                String msg = "已加载云盘字幕: " + subItem.name + " (" + count + " 条)";
                mainHandler.post(() -> {
                    extraInfo = msg;
                    if (hudOverlay != null) hudOverlay.showToast(msg);
                    notifyStatus();
                });
            } catch (Throwable e) {
                DebugLogger.log("CINEMA", "loadCloudSubtitle failed: " + e.getMessage());
            }
        }, "PulsarCloudSub");
        t.setDaemon(true);
        t.start();
    }

    public void cinemaPlayNext() {
        CinemaPlaylistStore.QueueItem next = cinemaQueue.nextManual();
        if (next == null) {
            if (hudOverlay != null) hudOverlay.showToast("当前播放队列为空");
            return;
        }
        if (hudOverlay != null) hudOverlay.showToast("下一集: " + next.title);
        playQueueItem(next);
    }

    public void cinemaPlayPrev() {
        CinemaPlaylistStore.QueueItem prev = cinemaQueue.prevManual();
        if (prev == null) {
            if (hudOverlay != null) hudOverlay.showToast("当前播放队列为空");
            return;
        }
        if (hudOverlay != null) hudOverlay.showToast("上一集: " + prev.title);
        playQueueItem(prev);
    }

    public String cycleCinemaLoopMode() {
        int mode = cinemaQueue.cycleLoopMode();
        cinemaPlayer.setLoopSingle(mode == CinemaPlaylistStore.LOOP_SINGLE);
        markHudDirty();
        return CinemaPlaylistStore.loopModeLabel(mode);
    }

    public String getCinemaLoopLabel() {
        return cinemaQueue.summaryLabel();
    }

    public String cycleCinemaAspectOverride() {
        cinemaAspectOverride = (cinemaAspectOverride + 1) % 5;
        saveSettings();
        markHudDirty();
        return getCinemaAspectOverrideLabel();
    }

    public String getCinemaAspectOverrideLabel() {
        switch (cinemaAspectOverride) {
            case 1:  return "16:9";
            case 2:  return "21:9";
            case 3:  return "4:3";
            case 4:  return "9:16";
            default: return "自适应";
        }
    }

    public boolean toggleCinemaCropLetterbox() {
        cinemaCropLetterbox = !cinemaCropLetterbox;
        saveSettings();
        markHudDirty();
        return cinemaCropLetterbox;
    }

    private float computeEffectiveCinemaAspect() {
        float base = cinemaPlayer.currentAspect(cinemaStereoMode);
        if (cinemaAspectOverride == 1) base = 16f / 9f;
        else if (cinemaAspectOverride == 2) base = 21f / 9f;
        else if (cinemaAspectOverride == 3) base = 4f / 3f;
        else if (cinemaAspectOverride == 4) base = 9f / 16f;
        if (cinemaCropLetterbox && VrEngineNative.projectionOf(cinemaStereoMode) == VrEngineNative.PROJ_FLAT) {
            base = base / 0.75f; // widen frame when cropping 25% vertical letterbox bars
        }
        return base;
    }

    /** Cycle sleep timer: 关闭 -> 15分 -> 30分 -> 60分 -> 播完本集 -> 关闭. */
    public String cycleCinemaSleepTimer() {
        mainHandler.removeCallbacks(cinemaSleepChecker);
        if (cinemaSleepDeadlineMs == 0L && !cinemaSleepAfterCurrent) {
            setSleepMinutes(15);
        } else if (cinemaSleepDeadlineMs > 0L) {
            long minsLeft = (cinemaSleepDeadlineMs - System.currentTimeMillis() + 59_999L) / 60_000L;
            if (minsLeft <= 18) setSleepMinutes(30);
            else if (minsLeft <= 35) setSleepMinutes(60);
            else {
                cinemaSleepDeadlineMs = 0L;
                cinemaSleepAfterCurrent = true;
            }
        } else {
            cinemaSleepAfterCurrent = false;
            cinemaSleepDeadlineMs = 0L;
        }
        markHudDirty();
        return getCinemaSleepShortLabel();
    }

    private void setSleepMinutes(int mins) {
        cinemaSleepAfterCurrent = false;
        cinemaSleepDeadlineMs = System.currentTimeMillis() + mins * 60_000L;
        mainHandler.postDelayed(cinemaSleepChecker, 5000L);
    }

    public String getCinemaSleepShortLabel() {
        if (cinemaSleepAfterCurrent) return "本集后";
        if (cinemaSleepDeadlineMs <= 0L) return "关闭";
        long leftMin = Math.max(1L, (cinemaSleepDeadlineMs - System.currentTimeMillis() + 59_999L) / 60_000L);
        return leftMin + "分";
    }

    public void loadLanSubtitleAsync(LanServerConfig server, LanServerConfig.MediaItem subItem) {
        if (server == null || subItem == null) return;
        Thread t = new Thread(() -> {
            try (java.io.InputStream in = LanMediaHub.openSubtitleStream(server, subItem)) {
                int count = cinemaPlayer.loadExternalSrt(in, "云盘: " + subItem.name);
                String msg = "已加载局域网字幕: " + subItem.name + " (" + count + " 条)";
                mainHandler.post(() -> {
                    extraInfo = msg;
                    if (hudOverlay != null) hudOverlay.showToast(msg);
                    notifyStatus();
                });
            } catch (Throwable e) {
                DebugLogger.log("CINEMA", "loadLanSubtitle failed: " + e.getMessage());
            }
        }, "PulsarLanSub");
        t.setDaemon(true);
        t.start();
    }

    public String loadCinemaSubtitle(Uri srtUri) {
        try {
            int count = cinemaPlayer.loadExternalSrt(srtUri);
            String msg = "已加载外挂字幕 (" + count + " 条)";
            extraInfo = msg;
            if (hudOverlay != null) hudOverlay.showToast(msg);
            notifyStatus();
            return msg;
        } catch (Exception e) {
            return "加载字幕失败: " + e.getMessage();
        }
    }

    public void stopCinema() {
        cinemaLoadSeq++;
        cinemaLoading = false;
        cinemaOverlayState = VrEngineNative.CINEMA_OVERLAY_NONE;
        autoSubAttemptedTitle = "";
        cachedOnlineSubIdx = -1;
        cinemaPlayer.stop();
        if (lanStreamProxy != null) lanStreamProxy.clearAll();
        cinemaWinVisible = false;
        phoneWinVisible = true;
        cinemaDim = 1.0f;
        notifyStatus();
    }

    public CinemaPlayer getCinemaPlayer() { return cinemaPlayer; }

    public void connectPcDesktop(String host, int port) {
        if (host != null && !host.trim().isEmpty()) {
            savedPcHost = host.trim();
            savedPcPort = port;
            saveSettings();
        }
        Surface s = winSurfaces[VrEngineNative.SLOT_PC_DESKTOP];
        if (s == null) {
            extraInfo = "请先开启 VR Home（连接外屏或开启单屏预览）";
            notifyStatus();
            return;
        }
        pcWinVisible = true;
        cinemaWinVisible = false;
        pcDesktop.connect(host, port, s, new PcDesktopClient.Listener() {
            @Override public void onConnected(int w, int h) {
                pcW = w > 0 ? w : 1920;
                pcH = h > 0 ? h : 1080;
                pcAspect = (h > 0) ? ((float) w / h) : (16f / 9f);
                DebugLogger.logf("PCDESK", "Connected %s:%d (%dx%d)", savedPcHost, savedPcPort, w, h);
                if (winTextures[VrEngineNative.SLOT_PC_DESKTOP] != null) {
                    winTextures[VrEngineNative.SLOT_PC_DESKTOP].setDefaultBufferSize(w, h);
                }
            }
            @Override public void onStatus(String msg) { extraInfo = msg; DebugLogger.log("PCDESK", msg); notifyStatus(); }
        });
    }

    public void disconnectPcDesktop() {
        pcDesktop.disconnect();
        pcWinVisible = false;
        extraInfo = "已断开电脑桌面";
        notifyStatus();
    }

    public String start6DofMode() {
        if (!Runtime82Importer.isInstalled(this)) {
            return "请先导入原版 3.5.0.82 APK 以提取 ARM64 6DoF 运行时";
        }
        try {
            byte[] cfg = Runtime82Importer.loadDeviceConfig(this);
            VrEngineNative.load6DofRuntime(Runtime82Importer.getRuntimeDir(this).getAbsolutePath());
            if (!VrEngineNative.start6DofSlam(cfg)) {
                return "6DoF SLAM Mode 2 启动失败";
            }
            usbDriver.startTracking(true);
            extraInfo = "6DoF Mode 2 已启动";
            notifyStatus();
            return extraInfo;
        } catch (Exception e) {
            return "6DoF 启动异常: " + e.getMessage();
        }
    }

    public String sendPcMode90Hz() {
        String msg = usbDriver.enableCv10PcMode90Hz();
        extraInfo = msg;
        notifyStatus();
        return msg;
    }

    private void flushNativeInteractionTraces() {
        if (!DebugLogger.isEnabled()) return;
        String[] lines = VrEngineNative.drainInteractionTraces();
        if (lines == null) return;
        for (String line : lines) {
            if (line != null && !line.isEmpty()) {
                DebugLogger.log("INTERACT", line);
            }
        }
    }

    private static String slotName(int slot) {
        switch (slot) {
            case VrEngineNative.SLOT_PHONE_APP:  return "PHONE";
            case VrEngineNative.SLOT_CINEMA_3D:  return "CINEMA";
            case VrEngineNative.SLOT_PC_DESKTOP: return "PC";
            case VrEngineNative.SLOT_RESERVED:   return "RES";
            case VrEngineNative.SLOT_HUD:        return "HUD";
            default:                             return "NONE";
        }
    }

    private static String clickOutcomeName(int outcome) {
        switch (outcome) {
            case VrEngineNative.CLICK_NONE:  return "PRESS";
            case VrEngineNative.CLICK_OK:    return "CLICK";
            case VrEngineNative.CLICK_DRAG:  return "DRAG";
            case VrEngineNative.CLICK_EMPTY: return "EMPTY";
            case VrEngineNative.CLICK_LOST:  return "LOST";
            default:                         return "UNK(" + outcome + ")";
        }
    }

    /** Trigger a click at the currently hovered SpatialWindow (used by 3DoF Phone Touchpad / Gaze). */
    public void clickHovered() {
        long monoMs = System.nanoTime() / 1_000_000L;
        VrEngineNative.notifyPointerActivity();
        float[] hit = VrEngineNative.getHoveredHit();
        int slot = (hit != null && hit.length >= 3) ? (int) hit[0] : -1;
        float u = (hit != null && hit.length >= 3) ? hit[1] : 0.5f;
        float v = (hit != null && hit.length >= 3) ? hit[2] : 0.5f;
        if (slot < 0) {
            DebugLogger.logf("CLICK", "DISPATCH monoMs=%d hand=-1 src=TOUCHPAD outcome=EMPTY hit=NONE", monoMs);
            return;
        }
        dispatchClickAt(-1, slot, u, v, 0, slot, u, v, monoMs, "TOUCHPAD");
    }

    /**
     * Dispatches a click at an immutable (slot, u, v) captured synchronously from the pressing hand.
     * Maps stereo split (including eye swap) + UV crop identically to cv10_optics.h::directStereoTransform()
     * and logs full-chain coordinates (window, UV, visible cursor UV, screen pixels, dispatch latency).
     */
    private void dispatchClickAt(int handSlot, int slot, float u, float v, int rawButtons,
                                 int visSlot, float visU, float visV, long eventMonoMs, String src) {
        if (suspendedForImmersive || panelChart) return;
        long dispatchMonoMs = System.nanoTime() / 1_000_000L;
        long lagMs = Math.max(0L, dispatchMonoMs - eventMonoMs);
        VrEngineNative.notifyPointerActivity();

        if (slot == VrEngineNative.SLOT_HUD && hudOverlay != null) {
            float logPx = u * VrHudOverlay.W;
            float logPy = v * VrHudOverlay.H;
            float bufPx = u * VrHudOverlay.BUF_W;
            float bufPy = v * VrHudOverlay.BUF_H;
            boolean hudHit = hudOverlay.onClick(u, v);
            DebugLogger.logf("CLICK",
                "DISPATCH monoMs=%d lagMs=%d src=%s hand=%d rawBtn=0x%08x win=HUD uv=(%.4f,%.4f) vis=%s(%.4f,%.4f) hudPx=(%.1f,%.1f) bufPx=(%.1f,%.1f) hudHit=%s",
                dispatchMonoMs, lagMs, src, handSlot, rawButtons, u, v,
                slotName(visSlot), visU, visV, logPx, logPy, bufPx, bufPy, hudHit);
        } else if (slot == VrEngineNative.SLOT_PHONE_APP) {
            if (isOutsideScreenUv(u, v)) return;
            if (mediaProjection == null) {
                if (uiBridge != null) {
                    mainHandler.post(() -> uiBridge.onRequestPhoneProjection());
                    if (hudOverlay != null) hudOverlay.showToast("请在手机端确认投屏授权");
                } else if (hudOverlay != null) {
                    hudOverlay.showToast("请先打开手机端授权投屏");
                }
                DebugLogger.logf("CLICK", "DISPATCH monoMs=%d src=%s win=PHONE idle=REQUEST_PROJ", dispatchMonoMs, src);
                return;
            }
            // Map window UV -> MediaProjection normalized UV identically to directStereoTransform(uv, eye=0)
            float[] mapped = mapPhoneWindowUv(u, v);
            float mappedU = mapped[0];
            float mappedV = mapped[1];

            VrAccessibilityService acc = VrAccessibilityService.getInstance();
            if (acc != null) {
                VrAccessibilityService.TapResult tr = acc.tapNormalizedDetailed(mappedU, mappedV);
                DebugLogger.logf("CLICK",
                    "DISPATCH monoMs=%d lagMs=%d src=%s hand=%d rawBtn=0x%08x win=PHONE uv=(%.4f,%.4f) vis=%s(%.4f,%.4f) "
                    + "stereo=%d swap=%s portrait=%s proj=%dx%d crop=(%.3f,%.3f,%.3f,%.3f) mapped=(%.4f,%.4f) screen=%dx%d px=(%.1f,%.1f) ok=%s",
                    dispatchMonoMs, lagMs, src, handSlot, rawButtons, u, v,
                    slotName(visSlot), visU, visV, phoneStereoMode, phoneSwapEyes, forcePortrait, projW, projH,
                    phoneCropOffX, phoneCropOffY, phoneCropScaleX, phoneCropScaleY, mappedU, mappedV,
                    tr.screenW, tr.screenH, tr.px, tr.py, tr.dispatched);
            } else {
                DebugLogger.logf("CLICK",
                    "DISPATCH monoMs=%d lagMs=%d src=%s hand=%d win=PHONE uv=(%.4f,%.4f) mapped=(%.4f,%.4f) acc=UNCONNECTED",
                    dispatchMonoMs, lagMs, src, handSlot, u, v, mappedU, mappedV);
                if (hudOverlay != null) {
                    hudOverlay.showToast("请先开启无障碍手势服务才能点击手机画面");
                }
            }
        } else if (slot == VrEngineNative.SLOT_PC_DESKTOP) {
            if (isOutsideScreenUv(u, v)) return;
            float inset = VrEngineNative.getDepthInset(slot);
            u = depthSourceCoord(u, inset);
            v = depthSourceCoord(v, inset);
            pcDesktop.sendPointer(2, u, v, 1);
            DebugLogger.logf("CLICK",
                "DISPATCH monoMs=%d lagMs=%d src=%s hand=%d rawBtn=0x%08x win=PC uv=(%.4f,%.4f) vis=%s(%.4f,%.4f) pcPx=(%.1f,%.1f)",
                dispatchMonoMs, lagMs, src, handSlot, rawButtons, u, v,
                slotName(visSlot), visU, visV, u * pcW, v * pcH);
        } else if (slot == VrEngineNative.SLOT_CINEMA_3D) {
            if (isOutsideScreenUv(u, v)) return;
            // Cinema-only: silent no-op when idle (not playing/loaded) or while loading
            if (cinemaLoading || !cinemaPlayer.isPrepared()) {
                return;
            }
            boolean nowPlaying = cinemaPlayer.togglePlayPause();
            cinemaOverlayState = nowPlaying
                ? VrEngineNative.CINEMA_OVERLAY_NONE
                : VrEngineNative.CINEMA_OVERLAY_PAUSED;
            if (hudOverlay != null) hudOverlay.markDirty();
            DebugLogger.logf("CLICK",
                "DISPATCH monoMs=%d lagMs=%d src=%s hand=%d rawBtn=0x%08x win=CINEMA uv=(%.4f,%.4f) vis=%s(%.4f,%.4f) action=TOGGLE_PLAY playing=%s",
                dispatchMonoMs, lagMs, src, handSlot, rawButtons, u, v,
                slotName(visSlot), visU, visV, nowPlaying);
        }
    }

    public void moveHoveredPcCursor() {
        float[] hit = VrEngineNative.getHoveredHit();
        if ((int) hit[0] == VrEngineNative.SLOT_PC_DESKTOP) {
            float inset = VrEngineNative.getDepthInset(VrEngineNative.SLOT_PC_DESKTOP);
            pcDesktop.sendPointer(1, depthSourceCoord(hit[1], inset), depthSourceCoord(hit[2], inset), 0);
        }
    }

    @Override
    public void onDestroy() {
        mainHandler.removeCallbacks(cf20SeekRepeatRunnable);
        mainHandler.removeCallbacks(cinemaSleepChecker);
        setPhoneScreenDim(false);
        if (displayManager != null) displayManager.unregisterDisplayListener(displayListener);
        if (screenWakeReceiverRegistered) {
            try { unregisterReceiver(screenWakeReceiver); } catch (Throwable ignored) {}
            screenWakeReceiverRegistered = false;
        }
        if (audioManager != null) {
            try { audioManager.unregisterAudioDeviceCallback(audioDeviceCallback); } catch (Throwable ignored) {}
        }
        stopPhoneProjection();
        cinemaPlayer.stop();
        if (lanStreamProxy != null) lanStreamProxy.stop();
        pcDesktop.disconnect();
        if (pulsarClient != null) pulsarClient.stop();
        if (cf20Driver != null) cf20Driver.stop();
        if (hudOverlay != null) hudOverlay.attachSurface(null);
        usbDriver.stopTracking();
        VrEngineNative.stop6Dof();
        detachRenderSurface();
        if (presentation != null) { presentation.dismiss(); presentation = null; }
        instance = null;
        super.onDestroy();
    }

    // -------------------------------------------------------------------------
    // External CV10 Presentation Window (3200x1600 @ 90Hz / 70Hz)
    // -------------------------------------------------------------------------
    private final class VrPresentation extends Presentation implements SurfaceHolder.Callback {
        private final Display.Mode preferredMode;

        VrPresentation(Context outerContext, Display display, Display.Mode mode) {
            super(outerContext, display);
            this.preferredMode = mode;
        }

        @Override
        protected void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            Window win = getWindow();
            if (win != null) {
                win.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN
                    | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                    | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
                if (preferredMode != null) {
                    WindowManager.LayoutParams lp = win.getAttributes();
                    lp.preferredDisplayModeId = preferredMode.getModeId();
                    win.setAttributes(lp);
                }
            }
            SurfaceView sv = new SurfaceView(getContext());
            // CRITICAL (Y700 ZUI fix): External Display 52 has physical 3200x1600 but logical 3200x1800,
            // causing HWC 0.8889x vertical rescaling blur if SurfaceView uses default logical size!
            // A matching buffer size still requires a check of compositor scaling and physical pixels.
            int physW = preferredMode != null ? preferredMode.getPhysicalWidth() : 3200;
            int physH = preferredMode != null ? preferredMode.getPhysicalHeight() : 1600;
            if (physW > 0 && physH > 0) {
                sv.getHolder().setFixedSize(physW, physH);
            }
            sv.getHolder().addCallback(this);
            setContentView(sv);
        }

        @Override public void surfaceCreated(SurfaceHolder holder) {}

        @Override
        public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            attachRenderSurface(holder.getSurface(), width, height, getDisplay());
        }

        @Override
        public void surfaceDestroyed(SurfaceHolder holder) {
            detachRenderSurface();
        }
    }
}
