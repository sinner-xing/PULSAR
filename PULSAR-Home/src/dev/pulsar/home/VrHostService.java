package dev.pulsar.home;

import dev.pulsar.link.Control;
import static dev.pulsar.link.Control.*;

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
    final VideoTrim phoneTrim = new VideoTrim(), cinemaTrim = new VideoTrim();
    private final int[] trimResult = new int[4];
    private int trimEpoch, trimErrors;
    private long nextTrimMs;
    private int trimSlot = -1, trimMode, trimWidth, trimHeight, trimRevision;
    private long trimSource;
    private float trimOuterX, trimOuterY, trimOuterW, trimOuterH;
    private volatile Consumer<int[]> estimateCallback;
    private boolean estimatePhone;
    private Consumer<int[]> pendingEstimate;

    void estimateTrim(boolean phone, Consumer<int[]> callback) {
        estimatePhone = phone;
        estimateCallback = callback;
        mainHandler.postDelayed(() -> {
            if (estimateCallback == callback) {
                estimateCallback = null;
                callback.accept(null);
            }
        }, 2000);
    }

    void setTrim(boolean phone, boolean automatic, int[] manual) {
        if (HomePrefs.panoramic(phone ? phoneStereoMode : cinemaStereoMode)) return;
        VideoTrim trim = phone ? phoneTrim : cinemaTrim;
        if (manual != null && !VideoTrim.valid(manual)) throw new IllegalArgumentException("裁切范围无效");
        trim.manual = manual;
        trim.automatic = automatic;
        trim.detected = VideoTrim.NONE;
        if (phone || !perVideoMemory) HomePrefs.saveFlatTrim(this, phone, manual);
        if (!phone) saveCurrentPerVideoSettings();
        saveSettings(!phone);
        notifyStatus();
    }

    String toggleTrim(boolean phone) {
        int mode = phone ? phoneStereoMode : cinemaStereoMode;
        if (VrEngineNative.projectionOf(mode) != VrEngineNative.PROJ_FLAT) return "智能去黑边仅支持平面视频";
        VideoTrim trim = phone ? phoneTrim : cinemaTrim;
        setTrim(phone, !trim.active(), null);
        return "智能去黑边 · " + trim.label();
    }

    // Runs after configuring the outer capture and before drawing, on the GL thread.
    private void inspectBlackBars() {
        boolean phone = !cinemaWinVisible;
        int slot = phone ? VrEngineNative.SLOT_PHONE_APP : VrEngineNative.SLOT_CINEMA_3D;
        int mode = phone ? phoneStereoMode : cinemaStereoMode;
        VideoTrim trim = phone ? phoneTrim : cinemaTrim;
        Consumer<int[]> requested = estimateCallback;
        boolean once = requested != null && estimatePhone == phone;
        if ((!once && (!trim.automatic || trim.manual != null)) || !winHasFrame[slot]
                || (phone && (!phoneWinVisible || MainActivity.controlsVisible))
                || VrEngineNative.projectionOf(mode) != VrEngineNative.PROJ_FLAT) {
            trimSlot = -1;
            if (trim.detected != VideoTrim.NONE) trim.detected = VideoTrim.NONE;
            return;
        }
        int width = phone ? projW : cinemaPlayer.getVideoWidth();
        int height = phone ? projH : cinemaPlayer.getVideoHeight();
        int revision = phone ? 0 : cinemaPlayer.videoRevision;
        if (slot != trimSlot || mode != trimMode || width != trimWidth || height != trimHeight
                || revision != trimRevision || trimSource != cinemaLoadSeq || pendingEstimate != requested
                || trim.x != trimOuterX || trim.y != trimOuterY || trim.w != trimOuterW || trim.h != trimOuterH) {
            trimSlot = slot;
            trimMode = mode;
            trimWidth = width;
            trimHeight = height;
            trimRevision = revision;
            trimSource = cinemaLoadSeq;
            trimOuterX = trim.x; trimOuterY = trim.y; trimOuterW = trim.w; trimOuterH = trim.h;
            pendingEstimate = requested;
            trimEpoch++;
            trimErrors = 0;
            nextTrimMs = 0;
            trim.detected = VideoTrim.NONE;
        }
        long now = SystemClock.uptimeMillis();
        if (now < nextTrimMs) return;
        int rc = VrEngineNative.pollTrim(slot, trimEpoch, once, trim.x, trim.y, trim.w, trim.h, trimResult);
        if (rc == 0) return;
        nextTrimMs = now + 500;
        if (rc < 0) {
            Log.e("PulsarHome", "黑边采样失败，窗口 " + slot);
            if (++trimErrors == 3) {
                trim.detected = VideoTrim.NONE;
                trimEpoch++;
                videoNotice("连续 3 次黑边采样失败，已恢复完整画面");
            }
        } else trimErrors = 0;
        if (once) {
            final int[] result = rc > 0 ? trimResult.clone() : null;
            mainHandler.post(() -> {
                if (estimateCallback == requested) {
                    estimateCallback = null;
                    requested.accept(result);
                }
            });
        } else if (rc > 0 && !java.util.Arrays.equals(trim.detected, trimResult)) {
            trim.detected = trimResult.clone();
            markHudDirty();
        }
    }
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
    private PulsarPoseClient pulsarClient;
    private VrHudOverlay hudOverlay;
    private final VrSubtitleOverlay subtitleOverlay = new VrSubtitleOverlay();
    private VrPerfOverlay perfOverlay;
    private volatile boolean perfMonitorEnabled = false;
    private long lastPerfSampleMs = 0L;

    private VrDisplayHost presentation;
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
    private final java.util.concurrent.atomic.AtomicIntegerArray winFrameTicks =
        new java.util.concurrent.atomic.AtomicIntegerArray(VrEngineNative.MAX_WINDOWS);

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
    public volatile int depthMode = DEPTH_OFF;
    public volatile int depthStrength = INITIAL_STRENGTH, depthPosition = INITIAL_POSITION;
    public volatile int depthForeground = HomePrefs.DEF_DEPTH_FOREGROUND;
    public volatile boolean depthFlatEdges = HomePrefs.DEF_DEPTH_FLAT_EDGES;
    public volatile boolean depthSteadyEdges = HomePrefs.DEF_DEPTH_STEADY_EDGES;
    public volatile int depthInterpMode = HomePrefs.DEF_DEPTH_INTERP;
    public volatile int depthFillMode = HomePrefs.DEF_DEPTH_FILL;
    private volatile int depthStatus;
    // Service session only. Both control surfaces read this same selection.
    volatile int videoFi;
    private volatile int videoStatus;
    private long lastVideoFpsNoticeMs = 0L;
    static final String[] FI = {"关", "60 fps", "随刷新率"};
    // Same order as VideoStatus in video_policy.h
    private static final String[] VIDEO_MESSAGES = {
        "", "等待影院或投屏画面", "视频补帧中", "等待连续视频帧",
        "仅支持平面视频补帧", "源帧率或倍速后超过 33 fps，未补帧",
        "超出 4096×2304 像素，未补帧", "转 3D 超出单眼 2560×1440 像素，未补帧",
        "视频效果渲染失败", "缺少画面时间戳，未补帧"
    };

    String videoSummary() {
        return (videoStatus >= 0 && videoStatus < VIDEO_MESSAGES.length) ? VIDEO_MESSAGES[videoStatus] : "";
    }

    private void videoNotice(String reason) {
        mainHandler.post(() -> {
            if (MainActivity.foreground) {
                android.widget.Toast.makeText(this, reason, android.widget.Toast.LENGTH_SHORT).show();
            }
            if (hudOverlay != null) hudOverlay.showToast(reason);
        });
    }

    void cycleVideoFi() {
        videoFi = (videoFi + 1) % FI.length;
        lastVideoFpsNoticeMs = 0L;
        markHudDirty();
    }

    // P1/P2 Picture Color Grading, Denoise, Stereo Viewing, Subtitle 3D, Screen Style & Lock
    public volatile int colorPreset = HomePrefs.DEF_COLOR_PRESET;
    public volatile float colorExposure = HomePrefs.DEF_EXPOSURE;
    public volatile float colorContrast = HomePrefs.DEF_CONTRAST;
    public volatile float colorSaturation = HomePrefs.DEF_SATURATION;
    public volatile float colorGamma = HomePrefs.DEF_GAMMA;
    public volatile float colorTemp = HomePrefs.DEF_TEMPERATURE;
    public volatile float colorTint = HomePrefs.DEF_TINT;
    public volatile int stereoViewEye = HomePrefs.DEF_STEREO_VIEW_EYE;
    public volatile float stereoOffsetX = HomePrefs.DEF_STEREO_OFF_X;
    public volatile float stereoOffsetY = HomePrefs.DEF_STEREO_OFF_Y;
    public volatile float sphereZoom = HomePrefs.DEF_SPHERE_ZOOM;
    public volatile boolean videoFlipH = HomePrefs.DEF_VIDEO_FLIP_H;
    public volatile boolean videoFlipV = HomePrefs.DEF_VIDEO_FLIP_V;
    public volatile int videoRotateQ = HomePrefs.DEF_VIDEO_ROT_Q;
    public volatile float subtitlePopOut = HomePrefs.DEF_SUB_POP_OUT;
    public volatile int subtitleEyeMode = HomePrefs.DEF_SUB_EYE_MODE;
    public volatile float screenCornerRad = HomePrefs.DEF_CORNER_RADIUS;
    public volatile float envYawDeg = HomePrefs.DEF_ENV_YAW_DEG;
    public volatile boolean editLocked = HomePrefs.DEF_EDIT_LOCKED;
    public volatile boolean perVideoMemory = HomePrefs.DEF_PER_VIDEO_MEM;
    public volatile boolean reuseLastPicture = HomePrefs.DEF_REUSE_LAST_PIC;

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

    public void saveCurrentPerVideoSettings() {
        if (cinemaWinVisible && cinemaTitle != null && !cinemaTitle.isEmpty()) {
            HomePrefs.savePerVideoSettings(this, cinemaTitle, this);
        }
    }

    void setDepthMode(int mode) {
        depthMode = Math.max(0, Math.min(2, mode));
        saveSettings();
        markHudDirty();
    }

    void setDepthStrength(int value) {
        depthStrength = Math.max(0, Math.min(250, value));
        saveSettings();
        markHudDirty();
    }

    void setDepthPosition(int value) {
        depthPosition = Math.max(-100, Math.min(100, value));
        saveSettings();
        markHudDirty();
    }

    public void setDepthForeground(int value) {
        depthForeground = Math.max(-100, Math.min(100, value));
        saveSettings();
        markHudDirty();
    }

    public void setDepthFlatEdges(boolean enabled) {
        depthFlatEdges = enabled;
        saveSettings();
        markHudDirty();
    }

    public void setDepthSteadyEdges(boolean enabled) {
        depthSteadyEdges = enabled;
        saveSettings();
        markHudDirty();
    }

    public void setDepthInterpMode(int mode) {
        depthInterpMode = Math.max(0, Math.min(3, mode));
        saveSettings();
        markHudDirty();
    }

    public void setDepthFillMode(int mode) {
        depthFillMode = Math.max(0, Math.min(1, mode));
        saveSettings();
        markHudDirty();
    }

    public void setColorPreset(int preset) {
        colorPreset = Math.max(0, Math.min(3, preset));
        saveSettings();
        saveCurrentPerVideoSettings();
        markHudDirty();
    }

    public void setColorCustom(float exposure, float contrast, float saturation,
                               float gamma, float temp, float tint) {
        colorPreset = VrEngineNative.COLOR_CUSTOM;
        colorExposure = Math.max(-2.0f, Math.min(2.0f, exposure));
        colorContrast = Math.max(0.5f, Math.min(1.5f, contrast));
        colorSaturation = Math.max(0.0f, Math.min(2.0f, saturation));
        colorGamma = Math.max(0.7f, Math.min(1.4f, gamma));
        colorTemp = Math.max(2700f, Math.min(9000f, temp));
        colorTint = Math.max(-50f, Math.min(50f, tint));
        saveSettings();
        saveCurrentPerVideoSettings();
        markHudDirty();
    }

    public void resetColorGrade() {
        colorPreset = HomePrefs.DEF_COLOR_PRESET;
        colorExposure = HomePrefs.DEF_EXPOSURE;
        colorContrast = HomePrefs.DEF_CONTRAST;
        colorSaturation = HomePrefs.DEF_SATURATION;
        colorGamma = HomePrefs.DEF_GAMMA;
        colorTemp = HomePrefs.DEF_TEMPERATURE;
        colorTint = HomePrefs.DEF_TINT;
        saveSettings();
        saveCurrentPerVideoSettings();
        markHudDirty();
    }

    public void setStereoViewEye(int eye) {
        stereoViewEye = Math.max(0, Math.min(2, eye));
        saveSettings(cinemaWinVisible);
        saveCurrentPerVideoSettings();
        markHudDirty();
    }

    public void setStereoOffsetX(float off) {
        stereoOffsetX = Math.max(-0.10f, Math.min(0.10f, off));
        saveSettings(cinemaWinVisible);
        saveCurrentPerVideoSettings();
        markHudDirty();
    }

    public void setStereoOffsetY(float off) {
        stereoOffsetY = Math.max(-0.05f, Math.min(0.05f, off));
        saveSettings(cinemaWinVisible);
        saveCurrentPerVideoSettings();
        markHudDirty();
    }

    public void setSphereZoom(float zoom) {
        if (!panoramicView()) return;
        sphereZoom = Math.max(0.50f, Math.min(1.50f, zoom));
        saveSettings(cinemaWinVisible);
        saveCurrentPerVideoSettings();
        markHudDirty();
    }

    public void toggleVideoFlipH() {
        videoFlipH = !videoFlipH;
        saveSettings(cinemaWinVisible);
        saveCurrentPerVideoSettings();
        markHudDirty();
    }

    public void toggleVideoFlipV() {
        videoFlipV = !videoFlipV;
        saveSettings(cinemaWinVisible);
        saveCurrentPerVideoSettings();
        markHudDirty();
    }

    public void cycleVideoRotate() {
        videoRotateQ = (videoRotateQ + 1) & 3;
        saveSettings(cinemaWinVisible);
        saveCurrentPerVideoSettings();
        markHudDirty();
    }

    public void resetStereoViewing() {
        stereoViewEye = HomePrefs.DEF_STEREO_VIEW_EYE;
        stereoOffsetX = HomePrefs.DEF_STEREO_OFF_X;
        stereoOffsetY = HomePrefs.DEF_STEREO_OFF_Y;
        sphereZoom = HomePrefs.DEF_SPHERE_ZOOM;
        videoFlipH = HomePrefs.DEF_VIDEO_FLIP_H;
        videoFlipV = HomePrefs.DEF_VIDEO_FLIP_V;
        videoRotateQ = HomePrefs.DEF_VIDEO_ROT_Q;
        saveSettings(cinemaWinVisible);
        saveCurrentPerVideoSettings();
        markHudDirty();
    }

    public void setSubtitlePopOut(float pct) {
        subtitlePopOut = Math.max(0f, Math.min(60f, pct));
        saveSettings(cinemaWinVisible);
        saveCurrentPerVideoSettings();
        markHudDirty();
    }

    public void setSubtitleEyeMode(int mode) {
        subtitleEyeMode = Math.max(0, Math.min(2, mode));
        saveSettings(cinemaWinVisible);
        saveCurrentPerVideoSettings();
        markHudDirty();
    }

    public void setScreenCornerRad(float r) {
        screenCornerRad = Math.max(0f, Math.min(0.12f, r));
        saveSettings();
        markHudDirty();
    }

    public void setCinemaDimLevel(float dim) {
        cinemaDim = Math.max(0.0f, Math.min(1.0f, dim));
        saveSettings();
        markHudDirty();
    }

    public void setEnvYawDeg(float deg) {
        envYawDeg = Math.max(-180f, Math.min(180f, deg));
        VrEngineNative.setEnvPanoYaw(envYawDeg / 360.0f);
        saveSettings();
        markHudDirty();
    }

    public void setEditLocked(boolean locked) {
        editLocked = locked;
        saveSettings();
        markHudDirty();
    }

    public void setPerVideoMemory(boolean enabled) {
        perVideoMemory = enabled;
        saveSettings();
        markHudDirty();
    }

    public void setReuseLastPicture(boolean enabled) {
        reuseLastPicture = enabled;
        saveSettings();
        markHudDirty();
    }

    volatile boolean localSr = HomePrefs.DEF_LOCAL_SR;
    volatile int upscaleMode = HomePrefs.DEF_UPSCALE_MODE;
    enum Subpixel {
        OFF("关闭", 0), X_POS("X 正向", 1), X_NEG("X 反向", -1),
        Y_POS("Y 正向", 2), Y_NEG("Y 反向", -2),
        CV10_SPLIT("CV10 分眼优化", 3);

        final String label;
        final int direction;
        Subpixel(String label, int direction) {
            this.label = label;
            this.direction = direction;
        }
    }
    volatile Subpixel subpixel = Subpixel.OFF;
    volatile boolean hardwareMipmap = true;
    public volatile float sharpness = HomePrefs.DEF_SHARPNESS;
    public volatile boolean enableDistortion = true;
    public volatile boolean stabilizationEnabled = true;
    public volatile float cinemaDim = 1.0f;
    public volatile long settingsVersion = 1L;
    public volatile float screenDistance = 2.4f;
    public volatile float cinemaDistance = 2.4f;
    public volatile float screenWidth = 2.4f;
    public volatile float cinemaWidth = 2.4f;
    volatile float phoneArcDeg = HomePrefs.DEF_SCREEN_ARC;
    volatile float cinemaArcDeg = HomePrefs.DEF_SCREEN_ARC;
    volatile float theaterArcDeg = HomePrefs.DEF_SCREEN_ARC;
    volatile float phoneFrameWidth, cinemaFrameWidth, theaterFrameWidth;
    public volatile float screenPitchDeg = 0.0f;
    public volatile int cinemaLockMode = VrEngineNative.LOCK_SPACE;
    public volatile boolean rollLock = true;
    public volatile float predictLeadMs = 20.0f;
    public volatile boolean forcePortrait = false;
    public volatile int phoneStereoMode = VrEngineNative.STEREO_2D; // Live 3D format for YouTube/Bilibili cast (starts 2D)
    public volatile boolean phoneSwapEyes = false;
    public volatile boolean phoneCrop169 = true; // Auto-strip 16:10 Y700 / 20:9 phone black bars in 3D cast
    public volatile boolean phoneTheaterMode = HomePrefs.DEF_PHONE_THEATER;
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
    public volatile int controllerHands = 3, gestureHands = 3;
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

    // 6DoF dual-controller shortcut state machine (mirrors CF20 ergonomics + dual-hand Grip volume)
    private static final long DOF6_LONG_PRESS_MS = 650L;
    private static final long DOF6_VOL_REPEAT_INITIAL_MS = 380L;
    private static final long DOF6_VOL_REPEAT_MS = 160L;
    private final boolean[] dof6HomeHeld = new boolean[2];
    private final boolean[] dof6HomeLongFired = new boolean[2];
    private final boolean[] dof6BackHeld = new boolean[2];
    private final boolean[] dof6BackLongFired = new boolean[2];
    private final boolean[] dof6ConfirmHeld = new boolean[2];
    private final boolean[] dof6ConfirmLongFired = new boolean[2];
    private final boolean[] dof6StickHeld = new boolean[2];
    private final boolean[] dof6StickLongFired = new boolean[2];
    private final boolean[] dof6GripHeld = new boolean[2];
    private int dof6VolRepeatDelta = 0;
    private int volumeHand = -1;
    private final Runnable[] dof6HomeLongRunnables = new Runnable[2];
    private final Runnable[] dof6BackLongRunnables = new Runnable[2];
    private final Runnable[] dof6ConfirmLongRunnables = new Runnable[2];
    private final Runnable[] dof6StickLongRunnables = new Runnable[2];
    private final Runnable dof6VolRepeatRunnable = new Runnable() {
        @Override public void run() {
            if (dof6VolRepeatDelta == 0 || suspendedForImmersive || controlMode != VrEngineNative.CTRL_6DOF_DUAL) {
                dof6VolRepeatDelta = 0;
                return;
            }
            int pct = adjustMediaVolume(dof6VolRepeatDelta);
            if (hudOverlay != null) hudOverlay.showToast("音量 " + pct + "%");
            mainHandler.postDelayed(this, DOF6_VOL_REPEAT_MS);
        }
    };

    private void clear6DofShortcutTimers() {
        volumeHand = -1;
        dof6VolRepeatDelta = 0;
        mainHandler.removeCallbacks(dof6VolRepeatRunnable);
        for (int h = 0; h < 2; h++) {
            dof6HomeHeld[h] = false;
            dof6HomeLongFired[h] = false;
            dof6BackHeld[h] = false;
            dof6BackLongFired[h] = false;
            dof6ConfirmHeld[h] = false;
            dof6ConfirmLongFired[h] = false;
            dof6StickHeld[h] = false;
            dof6StickLongFired[h] = false;
            dof6GripHeld[h] = false;
            if (dof6HomeLongRunnables[h] != null) mainHandler.removeCallbacks(dof6HomeLongRunnables[h]);
            if (dof6BackLongRunnables[h] != null) mainHandler.removeCallbacks(dof6BackLongRunnables[h]);
            if (dof6ConfirmLongRunnables[h] != null) mainHandler.removeCallbacks(dof6ConfirmLongRunnables[h]);
            if (dof6StickLongRunnables[h] != null) mainHandler.removeCallbacks(dof6StickLongRunnables[h]);
        }
    }

    private void init6DofShortcutRunnables() {
        for (int i = 0; i < 2; i++) {
            final int h = i;
            dof6HomeLongRunnables[h] = () -> {
                if (dof6HomeHeld[h] && !dof6HomeLongFired[h]
                        && !suspendedForImmersive && controlMode == VrEngineNative.CTRL_6DOF_DUAL) {
                    dof6HomeLongFired[h] = true;
                    DebugLogger.logf("6DOF", "hand=%d HOME_LONG -> recenterView", h);
                    recenterView();
                }
            };
            dof6BackLongRunnables[h] = () -> {
                if (dof6BackHeld[h] && !dof6BackLongFired[h]
                        && !suspendedForImmersive && controlMode == VrEngineNative.CTRL_6DOF_DUAL) {
                    dof6BackLongFired[h] = true;
                    if (phoneWinVisible) {
                        VrAccessibilityService acc = VrAccessibilityService.getInstance();
                        if (acc != null) {
                            boolean ok = acc.actionHome();
                            DebugLogger.logf("6DOF", "hand=%d BACK_LONG -> GLOBAL_ACTION_HOME ok=%s", h, ok);
                            if (hudOverlay != null) {
                                hudOverlay.showToast(ok ? "已返回手机桌面" : "返回手机桌面失败");
                            }
                        } else if (hudOverlay != null) {
                            hudOverlay.showToast("请先开启无障碍手势以支持返回手机桌面");
                        }
                    }
                }
            };
            dof6ConfirmLongRunnables[h] = () -> {
                if (dof6ConfirmHeld[h] && !dof6ConfirmLongFired[h]
                        && !suspendedForImmersive && controlMode == VrEngineNative.CTRL_6DOF_DUAL) {
                    dof6ConfirmLongFired[h] = true;
                    if (phoneWinVisible) {
                        VrAccessibilityService acc = VrAccessibilityService.getInstance();
                        if (acc != null) {
                            boolean ok = acc.actionRecents();
                            DebugLogger.logf("6DOF", "hand=%d CONFIRM_LONG -> GLOBAL_ACTION_RECENTS ok=%s", h, ok);
                            if (hudOverlay != null) {
                                hudOverlay.showToast(ok ? "已打开手机最近任务" : "打开最近任务失败");
                            }
                        } else if (hudOverlay != null) {
                            hudOverlay.showToast("请先开启无障碍手势以支持最近任务");
                        }
                    }
                }
            };
            dof6StickLongRunnables[h] = () -> {
                if (dof6StickHeld[h] && !dof6StickLongFired[h]
                        && !suspendedForImmersive && controlMode == VrEngineNative.CTRL_6DOF_DUAL) {
                    dof6StickLongFired[h] = true;
                    DebugLogger.logf("6DOF", "hand=%d STICK_LONG -> recenterView", h);
                    recenterView();
                }
            };
        }
    }

    private void handle6DofAuxButtonMainThread(int handSlot, int buttonMask, boolean pressed) {
        if (handSlot < 0 || handSlot > 1) return;
        if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_6DOF_DUAL) {
            if (!pressed) clear6DofShortcutTimers();
            return;
        }
        boolean grip = buttonMask == PulsarPoseClient.CTRL_BTN_GRIP;
        if (grip) dof6GripHeld[handSlot] = pressed;
        int delta = buttonMask == PulsarPoseClient.CTRL_BTN_BACK ? 1
                  : buttonMask == PulsarPoseClient.CTRL_BTN_CONFIRM ? -1 : 0;
        if (!pressed && volumeHand == handSlot && (grip || delta == dof6VolRepeatDelta)) {
            volumeHand = -1;
            dof6VolRepeatDelta = 0;
            mainHandler.removeCallbacks(dof6VolRepeatRunnable);
        }
        if (grip) return;
        // Only a face-button down with this hand's Grip held starts a repeat.
        // Its release has no Back/Confirm hold to complete, even if Grip came up first.
        if (pressed && delta != 0 && dof6GripHeld[handSlot]) {
            volumeHand = handSlot;
            dof6VolRepeatDelta = delta;
            int pct = adjustMediaVolume(delta);
            if (hudOverlay != null) hudOverlay.showToast("音量 " + pct + "%");
            mainHandler.removeCallbacks(dof6VolRepeatRunnable);
            mainHandler.postDelayed(dof6VolRepeatRunnable, DOF6_VOL_REPEAT_INITIAL_MS);
            return;
        }
        if (buttonMask == PulsarPoseClient.CTRL_BTN_HOME) {
            if (pressed) {
                dof6HomeHeld[handSlot] = true;
                dof6HomeLongFired[handSlot] = false;
                mainHandler.removeCallbacks(dof6HomeLongRunnables[handSlot]);
                mainHandler.postDelayed(dof6HomeLongRunnables[handSlot], DOF6_LONG_PRESS_MS);
            } else {
                boolean wasHeld = dof6HomeHeld[handSlot];
                boolean fired = dof6HomeLongFired[handSlot];
                dof6HomeHeld[handSlot] = false;
                dof6HomeLongFired[handSlot] = false;
                mainHandler.removeCallbacks(dof6HomeLongRunnables[handSlot]);
                if (wasHeld && !fired) {
                    DebugLogger.logf("6DOF", "hand=%d HOME_SHORT -> toggleHud", handSlot);
                    toggleHud();
                }
            }
            return;
        }
        if (buttonMask == PulsarPoseClient.CTRL_BTN_BACK) {
            if (pressed) {
                dof6BackHeld[handSlot] = true;
                dof6BackLongFired[handSlot] = false;
                mainHandler.removeCallbacks(dof6BackLongRunnables[handSlot]);
                mainHandler.postDelayed(dof6BackLongRunnables[handSlot], DOF6_LONG_PRESS_MS);
            } else {
                boolean wasHeld = dof6BackHeld[handSlot];
                boolean fired = dof6BackLongFired[handSlot];
                dof6BackHeld[handSlot] = false;
                dof6BackLongFired[handSlot] = false;
                mainHandler.removeCallbacks(dof6BackLongRunnables[handSlot]);
                if (wasHeld && !fired) {
                    DebugLogger.logf("6DOF", "hand=%d BACK_SHORT", handSlot);
                    if (hudOverlay != null && !hudOverlay.isCollapsed()) {
                        if (hudOverlay.getActiveDrawer() != VrHudOverlay.DRAWER_NONE) {
                            hudOverlay.closeDrawer();
                        } else {
                            hudOverlay.setCollapsed(true);
                        }
                    } else {
                        VrAccessibilityService acc = VrAccessibilityService.getInstance();
                        if (acc != null) acc.actionBack();
                    }
                }
            }
            return;
        }
        if (buttonMask == PulsarPoseClient.CTRL_BTN_CONFIRM) {
            if (pressed) {
                dof6ConfirmHeld[handSlot] = true;
                dof6ConfirmLongFired[handSlot] = false;
                mainHandler.removeCallbacks(dof6ConfirmLongRunnables[handSlot]);
                mainHandler.postDelayed(dof6ConfirmLongRunnables[handSlot], DOF6_LONG_PRESS_MS);
            } else {
                boolean wasHeld = dof6ConfirmHeld[handSlot];
                boolean fired = dof6ConfirmLongFired[handSlot];
                dof6ConfirmHeld[handSlot] = false;
                dof6ConfirmLongFired[handSlot] = false;
                mainHandler.removeCallbacks(dof6ConfirmLongRunnables[handSlot]);
                if (wasHeld && !fired) {
                    if (cinemaWinVisible && (hudOverlay == null || hudOverlay.isCollapsed())) {
                        boolean p = cinemaPlayer.togglePlayPause();
                        DebugLogger.logf("6DOF", "hand=%d CONFIRM_SHORT -> cinema play=%s", handSlot, p);
                        if (hudOverlay != null) hudOverlay.showToast(p ? "播放" : "暂停");
                    } else {
                        // Tap at this hand's current ray aim as a secondary confirm button
                        long monoMs = System.nanoTime() / 1_000_000L;
                        VrEngineNative.handleControllerButton(handSlot, true);
                        float[] r = VrEngineNative.handleControllerButton(handSlot, false);
                        int outcome = (r != null && r.length >= 11) ? Math.round(r[0]) : VrEngineNative.CLICK_EMPTY;
                        int slot    = (r != null && r.length >= 11) ? Math.round(r[1]) : -1;
                        float u     = (r != null && r.length >= 11) ? r[2] : 0.5f;
                        float v     = (r != null && r.length >= 11) ? r[3] : 0.5f;
                        int visSlot = (r != null && r.length >= 11) ? Math.round(r[7]) : slot;
                        float visU  = (r != null && r.length >= 11) ? r[8] : u;
                        float visV  = (r != null && r.length >= 11) ? r[9] : v;
                        if (outcome == VrEngineNative.CLICK_OK && slot >= 0 && !isOutsideScreenUv(u, v)) {
                            dispatchClickAt(handSlot, slot, u, v, PulsarPoseClient.CTRL_BTN_CONFIRM,
                                visSlot, visU, visV, monoMs, "6DOF_CONFIRM");
                        }
                    }
                }
            }
            return;
        }
        if (buttonMask == PulsarPoseClient.CTRL_BTN_THUMBSTICK) {
            if (pressed) {
                dof6StickHeld[handSlot] = true;
                dof6StickLongFired[handSlot] = false;
                mainHandler.removeCallbacks(dof6StickLongRunnables[handSlot]);
                mainHandler.postDelayed(dof6StickLongRunnables[handSlot], DOF6_LONG_PRESS_MS);
            } else {
                boolean wasHeld = dof6StickHeld[handSlot];
                boolean fired = dof6StickLongFired[handSlot];
                dof6StickHeld[handSlot] = false;
                dof6StickLongFired[handSlot] = false;
                mainHandler.removeCallbacks(dof6StickLongRunnables[handSlot]);
                if (wasHeld && !fired) {
                    DebugLogger.logf("6DOF", "hand=%d STICK_SHORT -> toggleCinemaDim", handSlot);
                    toggleCinemaDim();
                }
            }
            return;
        }
    }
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
    public volatile String savedCinemaUrl = "";
    private volatile String cinemaTitle = "未选择本地视频";
    private volatile boolean suspendedForImmersive = false;
    private volatile boolean resumeCf20AfterImmersive = false;
    private volatile boolean resumeCinemaAfterImmersive = false;
    private volatile String immersiveAppLabel = "";

    private volatile boolean phoneWinVisible = true;
    private volatile boolean cinemaWinVisible = false;
    private float theaterBlend = 0f; // Render-thread smooth transition 0..1 for Theater Mode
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
        HomePrefs.initializeDisplays(this);
        VrEngineNative.create();
        displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        usbDriver = new Cv10UsbDriver(this);
        cinemaPlayer = new CinemaPlayer(this);
        cinemaPlayer.setAiDebandEnabled(upscaleMode == VrEngineNative.UPSCALE_AI_SR);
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
        init6DofShortcutRunnables();
        pulsarClient = new PulsarPoseClient();
        pulsarClient.setInputListener(new PulsarPoseClient.InputListener() {
            private final long[] lastTapClickMonoMs = new long[2];

            private void postHandAction(Runnable action) {
                int mask = pulsarClient.packetHands();
                mainHandler.post(() -> {
                    if (!suspendedForImmersive && mask == selectedHands()) action.run();
                });
            }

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

                if (outcome == VrEngineNative.CLICK_DRAG) {
                    HomePrefs.saveWindowTransforms(VrHostService.this);
                    settingsVersion++;
                    return;
                }
                if (outcome == VrEngineNative.CLICK_OK && slot >= 0 && handSlot >= 0 && handSlot < 2) {
                    // Ignore brief taps on external handles (4-corner arcs or top/bottom drag bars)
                    if ((slot == VrEngineNative.SLOT_PHONE_APP || slot == VrEngineNative.SLOT_CINEMA_3D)
                            && (isOutsideScreenUv(pressU, pressV) || isOutsideScreenUv(u, v))) {
                        return;
                    }
                    // 6DoF trigger ray drag/swipe inside projected phone screen (same ergonomics as CF20)
                    if (slot == VrEngineNative.SLOT_PHONE_APP && pressSlot == VrEngineNative.SLOT_PHONE_APP) {
                        double dragDist = Math.hypot(u - pressU, v - pressV);
                        if (dragDist >= 0.035) {
                            if (monoMs - lastTapClickMonoMs[handSlot] <= 120L) return;
                            lastTapClickMonoMs[handSlot] = monoMs;
                            float[] p0 = mapPhoneWindowUv(pressU, pressV);
                            float[] p1 = mapPhoneWindowUv(u, v);
                            long swipeDur = Math.max(110L, Math.min(600L, holdMs > 0L ? holdMs : 220L));
                            int session = activeId;
                            postHandAction(() -> {
                                if (session != activeId || suspendedForImmersive || controlMode != VrEngineNative.CTRL_6DOF_DUAL) return;
                                VrAccessibilityService acc = VrAccessibilityService.getInstance();
                                if (acc != null) {
                                    boolean ok = acc.swipeNormalized(p0[0], p0[1], p1[0], p1[1], swipeDur);
                                    DebugLogger.logf("CLICK",
                                        "6DOF_SWIPE hand=%d uv=(%.3f,%.3f)->(%.3f,%.3f) mapped=(%.3f,%.3f)->(%.3f,%.3f) dur=%dms ok=%s",
                                        handSlot, pressU, pressV, u, v, p0[0], p0[1], p1[0], p1[1], swipeDur, ok);
                                } else if (hudOverlay != null) {
                                    hudOverlay.showToast("请先开启无障碍手势服务才能拖拽滑动手机");
                                }
                            });
                            return;
                        }
                    }
                    if (monoMs - lastTapClickMonoMs[handSlot] > 180L) {
                        lastTapClickMonoMs[handSlot] = monoMs;
                        // Dispatch strictly using the pressing hand's immutable (slot, u, v) — NEVER re-read global hover!
                        int session=activeId;
                        postHandAction(() -> {
                            if(session!=activeId||suspendedForImmersive||controlMode!=VrEngineNative.CTRL_6DOF_DUAL)return;
                            dispatchClickAt(handSlot, slot, u, v, rawButtons, visSlot, visU, visV, monoMs, "6DOF_BTN");
                        });
                    } else {
                        DebugLogger.logf("CLICK", "DEBOUNCE monoMs=%d hand=%d slot=%s(%.4f,%.4f)",
                            monoMs, handSlot, slotName(slot), u, v);
                    }
                }
            }

            @Override public void onControllerAuxButtonState(int handSlot, int buttonMask, boolean pressed) {
                if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_6DOF_DUAL) return;
                int session = activeId;
                postHandAction(() -> {
                    if (session != activeId) return;
                    handle6DofAuxButtonMainThread(handSlot, buttonMask, pressed);
                });
            }

            @Override public void onControllerSessionReset() {
                if(suspendedForImmersive)return;
                mainHandler.post(VrHostService.this::clear6DofShortcutTimers);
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

            @Override public void onControllerStickSwipe(boolean next) {
                if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_6DOF_DUAL) return;
                int session = activeId;
                postHandAction(() -> {
                    if (session != activeId || suspendedForImmersive || controlMode != VrEngineNative.CTRL_6DOF_DUAL) return;
                    if (!phoneWinVisible || (hudOverlay != null && !hudOverlay.isCollapsed())) return;
                    VrAccessibilityService acc = VrAccessibilityService.getInstance();
                    if (acc != null) acc.swipeFeedNext(next);
                });
            }

            @Override public void onControllerStickHorizontal(int handSlot, boolean right) {
                if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_6DOF_DUAL) return;
                int session=activeId;
                postHandAction(() -> {
                    if(session!=activeId||suspendedForImmersive||controlMode!=VrEngineNative.CTRL_6DOF_DUAL)return;
                    boolean hudHovered = false;
                    if (hudVisible && hudOverlay != null && !hudOverlay.isCollapsed()) {
                        float[] hHit = VrEngineNative.getWindowHoveredHit(VrEngineNative.SLOT_HUD);
                        hudHovered = (hHit != null && hHit.length >= 1 && hHit[0] > 0.5f);
                    }
                    if (cinemaWinVisible) {
                        if (!hudHovered) seekVideoHorizontal(right);
                    } else if (phoneWinVisible && (hudOverlay == null || hudOverlay.isCollapsed())) {
                        if (isPhoneLandscape()) {
                            seekVideoHorizontal(right);
                        } else {
                            // Portrait phone cast: safe center-screen horizontal swipe for tab/page switching
                            VrAccessibilityService acc = VrAccessibilityService.getInstance();
                            if (acc != null) {
                                if (right) acc.swipeNormalized(0.72f, 0.50f, 0.28f, 0.50f, 220);
                                else acc.swipeNormalized(0.28f, 0.50f, 0.72f, 0.50f, 220);
                            }
                        }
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

                if (outcome == VrEngineNative.CLICK_DRAG) {
                    HomePrefs.saveWindowTransforms(VrHostService.this);
                    settingsVersion++;
                    return;
                }
                if (outcome != VrEngineNative.CLICK_OK || slot < 0 || handSlot < 0 || handSlot > 1) return;

                // Ignore brief taps on external handles (4-corner arcs or bottom drag bar)
                if ((slot == VrEngineNative.SLOT_PHONE_APP || slot == VrEngineNative.SLOT_CINEMA_3D)
                        && (isOutsideScreenUv(pressU, pressV) || isOutsideScreenUv(u, v))) {
                    return;
                }

                if (slot == VrEngineNative.SLOT_PHONE_APP) {
                    boolean swipe = Math.hypot(u - pressU, v - pressV) >= 0.035;
                    int longPressMs = android.view.ViewConfiguration.getLongPressTimeout();
                    if (swipe || holdMs >= longPressMs) {
                        postHandAction(() -> {
                            if (controlMode != VrEngineNative.CTRL_GESTURE || panelChart || mediaProjection == null) return;
                            float[] start = mapPhoneWindowUv(pressU, pressV);
                            float[] end = swipe ? mapPhoneWindowUv(u, v) : start;
                            long duration = swipe ? Math.max(110L, Math.min(600L, holdMs)) : longPressMs + 100L;
                            VrAccessibilityService acc = VrAccessibilityService.getInstance();
                            if (acc != null) {
                                boolean ok = acc.swipeNormalized(start[0], start[1], end[0], end[1], duration);
                                DebugLogger.logf("GESTURE", "PINCH_%s hand=%d dur=%dms ok=%s",
                                    swipe ? "SWIPE" : "HOLD", handSlot, duration, ok);
                            } else if (hudOverlay != null) {
                                hudOverlay.showToast("请先开启无障碍手势服务才能长按或滑动手机");
                            }
                        });
                        return;
                    }
                }
                postHandAction(() -> {
                    if (controlMode == VrEngineNative.CTRL_GESTURE)
                        dispatchClickAt(handSlot, slot, u, v, 0, visSlot, visU, visV, monoMs, "GESTURE_PINCH");
                });
            }

            @Override public void onGestureShortcut(boolean recenter) {
                mainHandler.post(() -> {
                    if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_GESTURE
                            || pulsarClient == null || !pulsarClient.isGestureModeActive()) return;
                    if (recenter) {
                        recenterView();
                    } else if (hudOverlay != null && !hudOverlay.isCollapsed()) {
                        if (hudOverlay.getActiveDrawer() != VrHudOverlay.DRAWER_NONE) hudOverlay.closeDrawer();
                        else hudOverlay.setCollapsed(true);
                    } else {
                        VrAccessibilityService acc = VrAccessibilityService.getInstance();
                        if (acc != null) acc.actionBack();
                        else if (hudOverlay != null) hudOverlay.showToast("请开启无障碍手势服务以返回上一页");
                    }
                });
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
        pulsarClient.setHands(selectedHands());
        pulsarClient.setGestureModeActive(controlMode == VrEngineNative.CTRL_GESTURE);
        cf20Driver = new Cf20BleDriver(this, buildCf20Listener());
        hudOverlay = new VrHudOverlay(this, buildHudActions());

        startAsForeground(false);
        if (displayManager != null) {
            displayManager.registerDisplayListener(displayListener, mainHandler);
        }
        if (Runtime82Importer.isInstalled(this)) {
            extraInfo = VrEngineNative.load6DofRuntime(Runtime82Importer.getRuntimeDir(this).getAbsolutePath());
        }
        loadBundledControllerModelsAsync();
        loadHomeEnvironmentAsync(homeEnvMode, false);
        if(PulsarPoseClient.isPulsarInstalled(this)){
            suspendedForImmersive=true;
            managedWait=true;
            resumeCf20AfterImmersive=controlMode==VrEngineNative.CTRL_CF20;
            control=new Control(this,Looper.getMainLooper(),this::controlEvent,WATCH,0);
            control.bind();
        }else{
            usbDriver.startTracking(false);
            tryAttachExternalDisplay();
            if(controlMode==VrEngineNative.CTRL_CF20 && !cf20Address.isEmpty())cf20Driver.start(cf20Address);
        }
    }

    // -------------------------------------------------------------------------
    // Home Environment (Default Procedural Sky + User-Imported 360 Panorama / .glb 3D Room)
    // -------------------------------------------------------------------------
    public static final int ENV_PROCEDURAL      = 0;
    public static final int ENV_CUSTOM_PANO     = 6;
    public static final int ENV_CUSTOM_GLB      = 7;
    public static final int ENV_MAX             = ENV_CUSTOM_GLB;

    public volatile int homeEnvMode = HomePrefs.DEF_HOME_ENV_MODE;
    public volatile String customEnvPanoName = "";
    public volatile String customEnvGlbName = "";
    private final java.util.concurrent.atomic.AtomicInteger envLoadSeq = new java.util.concurrent.atomic.AtomicInteger(0);

    public java.io.File getCustomEnvFile(boolean glb) {
        java.io.File dir = new java.io.File(getFilesDir(), "envs");
        if (!dir.exists()) dir.mkdirs();
        return new java.io.File(dir, glb ? "custom_room.glb" : "custom_pano.jpg");
    }

    public boolean hasCustomEnv(boolean glb) {
        java.io.File f = getCustomEnvFile(glb);
        return f.exists() && f.length() > 64;
    }

    public String getHomeEnvLabel(int mode) {
        if (mode == ENV_CUSTOM_PANO) {
            return (customEnvPanoName != null && !customEnvPanoName.isEmpty()) ? customEnvPanoName : "自定义全景";
        }
        if (mode == ENV_CUSTOM_GLB) {
            return (customEnvGlbName != null && !customEnvGlbName.isEmpty()) ? customEnvGlbName : "自定义 3D";
        }
        return "默认星空";
    }

    public void setHomeEnvMode(int mode) {
        int normalized = (mode == ENV_CUSTOM_PANO || mode == ENV_CUSTOM_GLB) ? mode : ENV_PROCEDURAL;
        if (normalized == ENV_CUSTOM_PANO && !hasCustomEnv(false)) {
            if (hudOverlay != null) hudOverlay.showToast("尚未导入自定义 360° 全景图");
            return;
        }
        if (normalized == ENV_CUSTOM_GLB && !hasCustomEnv(true)) {
            if (hudOverlay != null) hudOverlay.showToast("尚未导入自定义 3D 房间 (.glb)");
            return;
        }
        homeEnvMode = normalized;
        saveSettings();
        notifyStatus();
        loadHomeEnvironmentAsync(normalized, true);
    }

    public void cycleHomeEnv() {
        java.util.List<Integer> order = new java.util.ArrayList<>();
        order.add(ENV_PROCEDURAL);
        if (hasCustomEnv(false)) order.add(ENV_CUSTOM_PANO);
        if (hasCustomEnv(true)) order.add(ENV_CUSTOM_GLB);
        if (order.size() <= 1) {
            if (hudOverlay != null) hudOverlay.showToast("可在 App 首页导入自定义 360° 全景图或 .glb 3D 房间");
            return;
        }
        int cur = order.indexOf(homeEnvMode);
        int next = order.get((cur + 1) % order.size());
        setHomeEnvMode(next);
    }

    public void importCustomEnvPanorama(Uri uri, java.util.function.Consumer<String> onDone) {
        if (uri == null) return;
        new Thread(() -> {
            try {
                java.io.File dst = getCustomEnvFile(false);
                copyUriToFile(uri, dst);
                String name = queryUriDisplayName(uri, "自定义全景");
                BitmapFactory.Options b = new BitmapFactory.Options();
                b.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(dst.getAbsolutePath(), b);
                if (b.outWidth <= 0 || b.outHeight <= 0) {
                    dst.delete();
                    postEnvImportDone(onDone, "导入失败：不是有效的图片文件");
                    return;
                }
                customEnvPanoName = trimEnvName(name);
                homeEnvMode = ENV_CUSTOM_PANO;
                saveSettings();
                loadHomeEnvironmentAsync(ENV_CUSTOM_PANO, true);
                postEnvImportDone(onDone, "已导入 360° 全景：" + customEnvPanoName);
            } catch (Throwable t) {
                Log.w(TAG, "importCustomEnvPanorama failed", t);
                postEnvImportDone(onDone, "导入全景失败: " + t.getMessage());
            }
        }, "EnvImportPano").start();
    }

    public void importCustomEnvGlb(Uri uri, java.util.function.Consumer<String> onDone) {
        if (uri == null) return;
        new Thread(() -> {
            try {
                java.io.File dst = getCustomEnvFile(true);
                copyUriToFile(uri, dst);
                byte[] bytes = readFileBytes(dst);
                GlbSceneLoader.LoadedScene test = GlbSceneLoader.parse(bytes);
                if (test.error != null || test.parts.isEmpty()) {
                    dst.delete();
                    postEnvImportDone(onDone, "导入失败：" + (test.error != null ? test.error : "无效 GLB"));
                    return;
                }
                String name = queryUriDisplayName(uri, "自定义 3D");
                customEnvGlbName = trimEnvName(name);
                homeEnvMode = ENV_CUSTOM_GLB;
                saveSettings();
                uploadLoadedGlbScene(test, false);
                VrEngineNative.clearEnvPanorama();
                String okMsg = "已导入 3D 房间：" + customEnvGlbName + " (" + test.totalTriangles + " 面)";
                mainHandler.post(() -> {
                    if (hudOverlay != null) hudOverlay.showToast(okMsg);
                    notifyStatus();
                });
                postEnvImportDone(onDone, okMsg);
            } catch (Throwable t) {
                Log.w(TAG, "importCustomEnvGlb failed", t);
                postEnvImportDone(onDone, "导入 GLB 失败: " + t.getMessage());
            }
        }, "EnvImportGlb").start();
    }

    private void postEnvImportDone(java.util.function.Consumer<String> onDone, String msg) {
        if (onDone != null) mainHandler.post(() -> onDone.accept(msg));
    }

    private static String trimEnvName(String raw) {
        if (raw == null || raw.isEmpty()) return "自定义场景";
        int dot = raw.lastIndexOf('.');
        String s = (dot > 0) ? raw.substring(0, dot) : raw;
        return s.length() > 14 ? (s.substring(0, 13) + "…") : s;
    }

    private String queryUriDisplayName(Uri uri, String fallback) {
        try (android.database.Cursor c = getContentResolver().query(
                uri, new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.trim().isEmpty()) return n.trim();
            }
        } catch (Throwable ignored) {}
        return fallback;
    }

    private void copyUriToFile(Uri uri, java.io.File dst) throws Exception {
        try (InputStream in = getContentResolver().openInputStream(uri);
             java.io.FileOutputStream out = new java.io.FileOutputStream(dst)) {
            if (in == null) throw new java.io.IOException("无法读取所选文件");
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static byte[] readFileBytes(java.io.File f) throws Exception {
        try (java.io.FileInputStream in = new java.io.FileInputStream(f);
             ByteArrayOutputStream baos = new ByteArrayOutputStream((int) Math.min(f.length(), 16 * 1024 * 1024))) {
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) baos.write(buf, 0, n);
            return baos.toByteArray();
        }
    }

    private byte[] readAssetBytes(String assetPath) throws Exception {
        try (InputStream is = getAssets().open(assetPath);
             ByteArrayOutputStream baos = new ByteArrayOutputStream(65536)) {
            byte[] buf = new byte[32768];
            int n;
            while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
            return baos.toByteArray();
        }
    }

    private void uploadLoadedGlbScene(GlbSceneLoader.LoadedScene scene, boolean fixedSpaceStation) {
        VrEngineNative.clearEnvMesh();
        for (int i = 0; i < scene.textures.size(); i++) {
            GlbSceneLoader.LoadedTexture t = scene.textures.get(i);
            VrEngineNative.setEnvMeshTexture(i, t.width, t.height, t.rgba);
        }
        for (GlbSceneLoader.LoadedPart p : scene.parts) {
            VrEngineNative.addEnvMeshPart(p.verts8, p.indices, p.texIdx, p.r, p.g, p.b, p.a, p.unlit);
        }
        float yOff = -1.60f;
        if (!fixedSpaceStation && Float.isFinite(scene.minY)) {
            if (scene.minY >= -0.5f && scene.minY <= 1.0f) {
                yOff = -1.60f - scene.minY;
            } else {
                yOff = 0.0f;
            }
        }
        VrEngineNative.commitEnvMesh(yOff);
    }

    private void loadHomeEnvironmentAsync(int mode, boolean showToast) {
        final int seq = envLoadSeq.incrementAndGet();
        new Thread(() -> {
            try {
                if (mode != ENV_CUSTOM_PANO && mode != ENV_CUSTOM_GLB) {
                    if (envLoadSeq.get() != seq) return;
                    VrEngineNative.clearEnvPanorama();
                    VrEngineNative.clearEnvMesh();
                    finishEnvLoad(seq, ENV_PROCEDURAL, showToast, "空间环境：默认星空");
                    return;
                }

                if (mode == ENV_CUSTOM_GLB) {
                    java.io.File glbFile = getCustomEnvFile(true);
                    if (!glbFile.exists()) {
                        VrEngineNative.clearEnvPanorama();
                        VrEngineNative.clearEnvMesh();
                        return;
                    }
                    byte[] bytes = readFileBytes(glbFile);
                    GlbSceneLoader.LoadedScene scene = GlbSceneLoader.parse(bytes);
                    if (envLoadSeq.get() != seq) return;
                    if (scene.error != null || scene.parts.isEmpty()) {
                        Log.w(TAG, "GLB env load failed: " + scene.error);
                        if (showToast) {
                            String err = scene.error != null ? scene.error : "3D 场景加载失败";
                            mainHandler.post(() -> { if (hudOverlay != null) hudOverlay.showToast(err); });
                        }
                        return;
                    }
                    VrEngineNative.clearEnvPanorama();
                    uploadLoadedGlbScene(scene, false);
                    finishEnvLoad(seq, mode, showToast, "空间环境：" + getHomeEnvLabel(mode));
                    return;
                }

                // User-imported 360-deg panorama
                java.io.File panoFile = getCustomEnvFile(false);
                if (!panoFile.exists()) {
                    VrEngineNative.clearEnvPanorama();
                    VrEngineNative.clearEnvMesh();
                    return;
                }
                Bitmap bmp = null;
                try {
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    BitmapFactory.decodeFile(panoFile.getAbsolutePath(), bounds);
                    int sample = 1;
                    while (bounds.outWidth / sample > 4096 || bounds.outHeight / sample > 2048) {
                        sample *= 2;
                    }
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inSampleSize = sample;
                    opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
                    opts.inPremultiplied = false;
                    bmp = BitmapFactory.decodeFile(panoFile.getAbsolutePath(), opts);
                    if (bmp == null || envLoadSeq.get() != seq) return;
                    if (bmp.getConfig() != Bitmap.Config.ARGB_8888) {
                        Bitmap conv = bmp.copy(Bitmap.Config.ARGB_8888, false);
                        bmp.recycle();
                        bmp = conv;
                    }
                    int bw = bmp.getWidth();
                    int bh = bmp.getHeight();
                    ByteBuffer bb = ByteBuffer.allocate(bw * bh * 4);
                    bmp.copyPixelsToBuffer(bb);
                    if (envLoadSeq.get() != seq) return;
                    VrEngineNative.clearEnvMesh();
                    VrEngineNative.setEnvPanorama(bw, bh, bb.array(), envYawDeg / 360.0f);
                    finishEnvLoad(seq, mode, showToast, "空间环境：" + getHomeEnvLabel(mode));
                } finally {
                    if (bmp != null) bmp.recycle();
                }
            } catch (Throwable t) {
                Log.w(TAG, "loadHomeEnvironmentAsync failed mode=" + mode, t);
            }
        }, "HomeEnvLoader").start();
    }

    private void finishEnvLoad(int seq, int mode, boolean showToast, String toastMsg) {
        if (envLoadSeq.get() != seq) return;
        DebugLogger.log("ENV", "Loaded home environment mode=" + mode + " (" + getHomeEnvLabel(mode) + ")");
        mainHandler.post(() -> {
            markHudDirty();
            if (showToast && hudOverlay != null) hudOverlay.showToast(toastMsg);
            notifyStatus();
        });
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
        return "等待手部追踪数据";
    }

    private Control control;
    private boolean managedWait,canReturn,trackingAvailable,requested,yieldedToXr;
    private int pendingMode,requestId;
    private volatile int activeId;
    private String pendingCf20;
    private final Runnable controlRebindRunnable = () -> {
        if (control != null && !control.isConnected()) {
            DebugLogger.log("HANDOFF", "Rebinding PULSAR ControlService");
            control.bind();
        }
    };
    private final Runnable controlRequestWatchdog = () -> {
        if (requested) {
            requested = false;
            pendingCf20 = null;
            DebugLogger.log("HANDOFF", "Control REQUEST watchdog cleared stale pending request");
            inputStatus("输入切换超时，请重试");
        }
    };

    private int trackingMode(int selection){
        if(selection==VrEngineNative.CTRL_GESTURE)return HAND;
        if(selection==VrEngineNative.CTRL_6DOF_DUAL)return CONTROLLER;
        return HEAD;
    }
    private void inputStatus(String detail){
        extraInfo=detail;
        DebugLogger.log("HANDOFF",detail);
        notifyStatus();
    }
    private void armRequestWatchdog(){
        mainHandler.removeCallbacks(controlRequestWatchdog);
        mainHandler.postDelayed(controlRequestWatchdog, TIMEOUT_MS + 1500L);
    }
    private void clearRequestWatchdog(){
        mainHandler.removeCallbacks(controlRequestWatchdog);
    }
    public void setControlModeUser(int mode) {
        if(requested || (managedWait && !canReturn)){
            inputStatus("控制权交接中");
            if (hudOverlay != null) hudOverlay.showToast("控制权交接中，请稍候");
            return;
        }
        if(!trackingAvailable){
            // Always allow switching tabs/preferences even before PULSAR tracking starts so the user can
            // open the 6DoF/Gesture panel, read shortcuts, launch PULSAR, and auto-attach once tracking starts.
            commitMode(mode);
            if (control != null && !control.isConnected()) {
                mainHandler.removeCallbacks(controlRebindRunnable);
                control.bind();
            }
            return;
        }
        requested=true;pendingMode=mode;
        armRequestWatchdog();
        inputStatus("正在切换输入方式");
        control.send(REQUEST,activeId,trackingMode(mode));
    }
    private void controlEvent(int event,int id,int value,String detail){
        switch(event){
            case OFF:
            case AVAILABLE:
                mainHandler.removeCallbacks(controlRebindRunnable);
                trackingAvailable=event==AVAILABLE;
                canReturn=true;
                if(managedWait){
                    // Commit the selected mode to the engine and UDP receiver only after ACTIVE.
                    if(event==AVAILABLE && !yieldedToXr) setControlModeUser(resolveAutoAttachMode(value));
                    else resumeFromImmersiveApp();
                } else if(event==OFF && !suspendedForImmersive) {
                    pulsarClient.start();
                } else if(trackingAvailable && !suspendedForImmersive && !requested) {
                    int targetMode = resolveAutoAttachMode(value);
                    setControlModeUser(targetMode);
                }
                break;
            case OCCUPIED:
                managedWait=true;yieldedToXr=true;canReturn=false;
                inputStatus("等待 XR 释放外屏与输入");
                break;
            case PENDING:
                if(requested){
                    requestId=id;
                    armRequestWatchdog();
                }
                break;
            case PREPARE:
                if(!requested||requestId!=id)return;
                pulsarClient.block();
                if(managedWait){
                    // Only gate on MainActivity.foreground when returning from an immersive OpenXR app.
                    // Cold start and background phone-casting (Douyin/Bilibili/Launcher) MUST attach 6DoF freely!
                    if(yieldedToXr && !MainActivity.foreground){
                        clearRequestWatchdog();
                        requested=false;
                        control.send(FAILED,id,0);
                        return;
                    }
                    managedWait=false;
                    yieldedToXr=false;
                    if(suspendedForImmersive) restoreDesktop();
                    if(presentation==null && findExternalDisplay()!=null){
                        clearRequestWatchdog();
                        requested=false;
                        control.send(FAILED,id,0);return;
                    }
                }
                pulsarClient.start(()->mainHandler.post(()->{
                    if(requested&&requestId==id)control.send(READY,id,0);
                }),error->mainHandler.post(()->{
                    clearRequestWatchdog();
                    if(requested&&requestId==id){requested=false;control.send(FAILED,id,0);}
                    else if(activeId==id)control.send(RELEASED,id,0);
                    inputStatus("姿态接收失败 "+error);
                }));
                break;
            case ACTIVE:
                if(!requested||id!=requestId){
                    if(id==activeId&&id!=0)pulsarClient.activate(value);
                    return;
                }
                clearRequestWatchdog();
                activeId=id;requested=false;
                if(pendingCf20!=null){cf20Address=pendingCf20;pendingCf20=null;}
                if(controlMode!=pendingMode)commitMode(pendingMode);
                pulsarClient.activate(value);
                inputStatus(detail);
                break;
            case YIELD:
                clearRequestWatchdog();
                managedWait=true;yieldedToXr=true;canReturn=false;requested=false;
                requestId=id;
                yieldToXr(id,detail);
                break;
            case STOPPED:
                clearRequestWatchdog();
                requested=trackingAvailable=false;
                pendingCf20=null;
                activeId=0;
                pulsarClient.block();
                VrEngineNative.endExternalSession();
                inputStatus(detail);
                if(control!=null && !control.isConnected()){
                    mainHandler.removeCallbacks(controlRebindRunnable);
                    mainHandler.postDelayed(controlRebindRunnable, 1500L);
                }
                break;
            case ERROR:
                if(id!=0 && id!=activeId && id!=requestId)return;
                clearRequestWatchdog();
                requested=false;pendingCf20=null;
                if(managedWait && !yieldedToXr && suspendedForImmersive){
                    managedWait=false;
                    restoreDesktop();
                    pulsarClient.start();
                }
                inputStatus("输入申请失败 "+detail);
                if (hudOverlay != null) hudOverlay.showToast("输入切换失败: " + detail);
                break;
        }
    }
    private int resolveAutoAttachMode(int pulsarRunningMode){
        boolean usingConnectedCf20 = (controlMode == VrEngineNative.CTRL_CF20 && cf20Connected);
        if (!usingConnectedCf20) {
            if (pulsarRunningMode == CONTROLLER && controlMode != VrEngineNative.CTRL_6DOF_DUAL) {
                return VrEngineNative.CTRL_6DOF_DUAL;
            }
            if (pulsarRunningMode == HAND && controlMode != VrEngineNative.CTRL_GESTURE) {
                return VrEngineNative.CTRL_GESTURE;
            }
        }
        return controlMode;
    }
    private void yieldToXr(int id,String app){
        suspendedForImmersive=true;
        immersiveAppLabel=app;
        clear6DofShortcutTimers();
        pulsarClient.block();
        rendering=false;
        Thread render=renderThread,hud=hudThread;
        if(hud!=null)hud.interrupt();
        try{
            setPhoneScreenDim(false);
            resumeCinemaAfterImmersive=cinemaPlayer!=null&&cinemaPlayer.pauseIfPlaying();
            resumeCf20AfterImmersive=controlMode==VrEngineNative.CTRL_CF20;
            cf20Driver.releaseForXr();
            VrEngineNative.setCf20Disconnected();
        }catch(RuntimeException e){releaseFailure(id,e);return;}
        new Thread(()->{
            try{
                pulsarClient.stop();
                if(render!=null)render.join();
                Thread finalHud=hudThread;
                if(finalHud!=null)finalHud.join();
                usbDriver.releaseForXr();
                mainHandler.post(()->{
                    if(requestId!=id||control==null)return;
                    try{
                        detachRenderSurface();
                        if(presentation!=null){presentation.dismiss();presentation=null;}
                        VrEngineNative.stop6Dof();
                        VrEngineNative.endExternalSession();
                        activeId=0;
                        control.send(RELEASED,id,0);
                        inputStatus("已让出外屏和输入给 "+app);
                    }catch(RuntimeException e){releaseFailure(id,e);}
                });
            }catch(Exception e){mainHandler.post(()->releaseFailure(id,e));}
        },"Home-XR-Release").start();
    }
    private void releaseFailure(int id,Exception error){
        if(control==null||requestId!=id)return;
        Log.e(TAG,"XR 交接释放失败 id="+id,error);
        inputStatus("释放失败 "+error);
        control.send(FAILED,id,0);
    }
    private int selectedHands() {
        return controlMode == VrEngineNative.CTRL_GESTURE ? gestureHands : controllerHands;
    }

    private void commitMode(int mode) {
        int clamped = Math.max(0, Math.min(3, mode));
        if (clamped != VrEngineNative.CTRL_6DOF_DUAL) {
            clear6DofShortcutTimers();
        }
        controlMode = clamped;
        gazeMode = (clamped == VrEngineNative.CTRL_GAZE);
        VrEngineNative.setControlMode(clamped);
        if (pulsarClient != null) {
            pulsarClient.setHands(selectedHands());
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
                    hudOverlay.showToast(trackingAvailable
                        ? "已切到裸手手势模式（物理手柄已互斥断开）"
                        : "已切到裸手手势（请先在 PULSAR 首页启动追踪）");
                } else {
                    hudOverlay.showToast(trackingAvailable
                        ? "已切到 6DoF 手柄模式"
                        : "已切到 6DoF 手柄（请先在 PULSAR 首页启动追踪）");
                }
            }
        }
        saveSettings();
        notifyStatus();
    }

    public void setCf20AddressAndConnect(String address) {
        if(requested||managedWait){inputStatus("控制权交接中");return;}
        if(trackingAvailable && controlMode!=VrEngineNative.CTRL_CF20){
            pendingCf20=address.trim().toUpperCase(java.util.Locale.ROOT);
            setControlModeUser(VrEngineNative.CTRL_CF20);
            return;
        }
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
        clear6DofShortcutTimers();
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
        }
        int[] trim = phoneTrim.edges(sm);
        if (VrEngineNative.projectionOf(sm) == VrEngineNative.PROJ_FLAT) {
            if (videoFlipH) su = 1f-su;
            if (videoFlipV) sv = 1f-sv;
            for (int i=0; i<(videoRotateQ & 3); i++) {
                float oldU = su;
                su = sv;
                sv = 1f-oldU;
            }
        }
        su = trim[0]*.001f + su*VideoTrim.width(trim);
        sv = trim[1]*.001f + sv*VideoTrim.height(trim);
        if (VrEngineNative.layoutOf(sm) == VrEngineNative.LAYOUT_SBS) {
            su = su * 0.5f + (effEye == 1 ? 0.5f : 0.0f);
        } else if (VrEngineNative.layoutOf(sm) == VrEngineNative.LAYOUT_OU) {
            sv = sv * 0.5f + (effEye == 1 ? 0.5f : 0.0f);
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
        if (outcome == VrEngineNative.CLICK_DRAG) {
            HomePrefs.saveWindowTransforms(this);
            settingsVersion++;
            return;
        }
        if (outcome != VrEngineNative.CLICK_OK || slot < 0) return;

        // Ignore brief taps on external handles (4-corner arcs or bottom drag bar)
        if ((slot == VrEngineNative.SLOT_PHONE_APP || slot == VrEngineNative.SLOT_CINEMA_3D)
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

    public void seekVideoHorizontal(boolean forward) {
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
                        HomePrefs.saveWindowTransforms(VrHostService.this);
                        settingsVersion++;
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

            // Smooth 4-way CF20 touchpad swipe:
            // Single native AccessibilityService Path gesture (~50% screen travel over 280ms) avoids
            // continueStroke IPC gaps and lift-debounce stalls, so short-video feeds & horizontal
            // pagers switch cleanly in one stroke without stopping halfway or feeling too fast.
            private static final long CF20_SWIPE_DURATION_MS = 280L;
            private static final long CF20_SWIPE_MIN_INTERVAL_MS = 260L;
            private long lastCf20SwipeUptimeMs = 0L;

            private float[] resolveCf20ScrollAnchor() {
                float[] hov = VrEngineNative.getWindowHoveredHit(VrEngineNative.SLOT_PHONE_APP);
                if (hov != null && hov.length >= 3 && hov[0] > 0.5f
                        && hov[1] >= 0.08f && hov[1] <= 0.92f
                        && hov[2] >= 0.10f && hov[2] <= 0.90f) {
                    float[] mapped = mapPhoneWindowUv(hov[1], hov[2]);
                    return new float[]{
                        Math.max(0.22f, Math.min(0.78f, mapped[0])),
                        Math.max(0.22f, Math.min(0.78f, mapped[1]))
                    };
                }
                return new float[]{0.50f, 0.50f};
            }

            @Override public void onTouchSwipe(int dx, int dy) {
                if (suspendedForImmersive || controlMode != VrEngineNative.CTRL_CF20 || !phoneWinVisible) return;
                VrAccessibilityService acc = VrAccessibilityService.getInstance();
                if (acc == null) return;
                long nowMs = SystemClock.uptimeMillis();
                if (nowMs - lastCf20SwipeUptimeMs < CF20_SWIPE_MIN_INTERVAL_MS) return;
                lastCf20SwipeUptimeMs = nowMs;

                float[] anchor = resolveCf20ScrollAnchor();
                boolean horizontal = Math.abs(dx) >= Math.abs(dy);
                if (!horizontal) {
                    float u = anchor[0];
                    if (dy < 0) {
                        acc.swipeNormalized(u, 0.76f, u, 0.24f, CF20_SWIPE_DURATION_MS);
                    } else {
                        acc.swipeNormalized(u, 0.24f, u, 0.76f, CF20_SWIPE_DURATION_MS);
                    }
                } else {
                    float v = anchor[1];
                    if (dx < 0) {
                        acc.swipeNormalized(0.74f, v, 0.26f, v, CF20_SWIPE_DURATION_MS);
                    } else {
                        acc.swipeNormalized(0.26f, v, 0.74f, v, CF20_SWIPE_DURATION_MS);
                    }
                }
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

    public boolean isPhoneWindowVisible() { return phoneWinVisible; }

    public void togglePhoneWindowVisible() {
        phoneWinVisible = !phoneWinVisible;
        if (phoneWinVisible) hideCinemaForPhoneCast();
        settingsVersion++;
        markHudDirty();
        if (hudOverlay != null) hudOverlay.showToast(phoneWinVisible ? "已显示投屏窗口" : "已隐藏投屏窗口");
        notifyStatus();
    }

    public void setForcePortraitUser(boolean portrait) {
        forcePortrait = portrait;
        saveSettings();
        if (hudOverlay != null) hudOverlay.showToast(portrait ? "画面比例：强制 9:16 竖屏" : "画面比例：自适应");
    }

    public boolean isPerfMonitorEnabled() { return perfMonitorEnabled; }

    public void togglePerfMonitor() {
        perfMonitorEnabled = !perfMonitorEnabled;
        if (perfMonitorEnabled) {
            lastPerfSampleMs = System.currentTimeMillis();
            try { VrEngineNative.consumePerfMonitorStats(); } catch (Throwable ignored) {}
            if (perfOverlay != null) perfOverlay.resetHistory();
        }
        settingsVersion++;
        markHudDirty();
        if (hudOverlay != null) {
            hudOverlay.showToast(perfMonitorEnabled ? "性能监控已开启（右侧）" : "性能监控层已关闭");
        }
        notifyStatus();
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
        if(suspendedForImmersive)return;
        if (usbDriver != null) {
            usbDriver.startTracking(false);
            notifyStatus();
        }
    }

    /** Non-destructive USB tracking check for onResume() / mode switches (never tears down live CV10 IMU!). */
    public void ensureUsbTrackingAlive() {
        if(suspendedForImmersive)return;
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
                if (!suspendedForImmersive && usbDriver != null) {
                    usbDriver.ensureTrackingAlive();
                }
            }
        }
        saveSettings();
        notifyStatus();
        return clearedRequirePulsar;
    }

    public void saveSettings() {
        saveSettings(false);
    }

    private void saveSettings(boolean saveCinemaView) {
        HomePrefs.saveFromService(this, this, saveCinemaView);
        settingsVersion++;
        markHudDirty();
    }

    public HomePrefs resetSpatialAndOptics() {
        HomePrefs p = HomePrefs.resetSpatialAndOptics(this, this);
        subpixel = Subpixel.OFF;
        VrEngineNative.resetWindowScales(-1);
        VrEngineNative.resetWindowDistanceOffsets(-1);
        settingsVersion++;
        markHudDirty();
        DebugLogger.log("PREFS", "Reset spatial & optical settings to factory defaults");
        notifyStatus();
        return p;
    }

    public void recenterView() {
        VrEngineNative.recenter(true);
        HomePrefs.saveWindowTransforms(this);
        DebugLogger.log("RECENTER", "Unified recenterView invoked");
        if (hudOverlay != null) hudOverlay.showToast("视角已回正（保留屏幕大小与远近）");
    }

    public void setPhoneStereoMode(int mode) {
        phoneProbe = null;
        hideCinemaForPhoneCast();
        changePhoneMode(Math.max(0, Math.min(VrEngineNative.STEREO_MAX, mode)));
        if (VrEngineNative.projectionOf(mode) == VrEngineNative.PROJ_180
                || mode == VrEngineNative.STEREO_FULL_SBS) {
            phoneProbe = new LayoutProbe(false);
        } else {
            vr180Top = 0;
        }
        phoneWinVisible = true;
        settingsVersion++;
        markHudDirty();
    }

    private void changePhoneMode(int mode) {
        boolean changed = HomePrefs.panoramic(phoneStereoMode) != HomePrefs.panoramic(mode);
        phoneStereoMode = mode;
        if (changed) HomePrefs.restoreDisplay(this, false);
    }

    public void setCinemaStereoMode(int mode) {
        cinemaProbe = null;
        cinemaAutoSize = false;
        int previous = cinemaStereoMode;
        cinemaStereoMode = Math.max(0, Math.min(VrEngineNative.STEREO_MAX, mode));
        if (HomePrefs.panoramic(previous) != HomePrefs.panoramic(cinemaStereoMode)) {
            HomePrefs.restoreDisplay(this, true);
            if (cinemaWinVisible) HomePrefs.loadPerVideoSettings(this, cinemaTitle, this, false);
        }
        saveSettings();
        saveCurrentPerVideoSettings();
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
            if (phone && (projection == VrEngineNative.PROJ_180
                    || current == VrEngineNative.STEREO_FULL_SBS)) vr180Top = sample.top;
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
        Display ext = (presentation != null) ? presentation.getDisplay() : findExternalDisplay();
        Display.Mode targetMode = (ext != null) ? pickBestMode(ext, hz90) : null;
        boolean targetMatches = targetMode != null && (hz90
            ? (targetMode.getRefreshRate() >= 82.0f)
            : (targetMode.getRefreshRate() >= 65.0f && targetMode.getRefreshRate() <= 76.0f));
        if (targetMatches && presentation != null) {
            final Display.Mode chosen = targetMode;
            final Display d = ext;
            mainHandler.post(() -> {
                if (presentation == null) return;
                presentation.setPreferredMode(chosen);
                targetRefreshHz = chosen.getRefreshRate();
                VrEngineNative.setTargetRefreshHz(targetRefreshHz);
                if (Build.VERSION.SDK_INT >= 31 && renderSurface != null) {
                    try {
                        renderSurface.setFrameRate(targetRefreshHz,
                            Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                            Surface.CHANGE_FRAME_RATE_ALWAYS);
                    } catch (Throwable ignored) {}
                }
                int mw = chosen.getPhysicalWidth();
                int mh = chosen.getPhysicalHeight();
                displayInfo = String.format("%s (%dx%d @ %.1f Hz)", d.getName(), mw, mh, targetRefreshHz);
                DebugLogger.logf("DISPLAY", "Live switched Presentation modeId=%d (%dx%d @ %.1fHz)",
                    chosen.getModeId(), mw, mh, targetRefreshHz);
                extraInfo = String.format("已切换外屏刷新率：%.0fHz", targetRefreshHz);
                if (hudOverlay != null) {
                    hudOverlay.showToast(String.format("外屏已切换 %.0fHz", targetRefreshHz));
                }
                notifyStatus();
            });
            return;
        }
        // Fallback: send CV10 USB HID firmware switch only if the requested refresh rate is not exposed in EDID yet.
        String msg = usbDriver.setCv10RefreshMode(hz90);
        extraInfo = msg;
        if (hudOverlay != null) hudOverlay.showToast(hz90 ? "已发送 CV10 90Hz 固件指令" : "已发送 CV10 70Hz 固件指令");
        notifyStatus();
    }

    boolean isCinemaVisible() { return cinemaWinVisible; }

    boolean panoramicView() {
        return HomePrefs.panoramic(cinemaWinVisible ? cinemaStereoMode : phoneStereoMode);
    }

    private void setCinemaVisible(boolean visible) {
        if (cinemaWinVisible == visible) return;
        cinemaWinVisible = visible;
        if (!visible) HomePrefs.restoreDisplay(this, false);
        settingsVersion++;
        markHudDirty();
    }

    public static final class ScreenPreset {
        public final String name;
        public final float width;
        public final float distance;
        public final float arcDeg;
        public final float frameWidth;
        public final String desc;

        public ScreenPreset(String name, float width, float distance, float arcDeg, boolean giant, String desc) {
            this.name = name;
            this.width = width;
            this.distance = distance;
            this.arcDeg = arcDeg;
            this.frameWidth = giant ? width : 0f;
            this.desc = desc;
        }

        String dimensions() {
            return String.format(java.util.Locale.ROOT, "%.1fm·距%.1fm", width, distance);
        }
    }

    static final float MAX_SCREEN_WIDTH = 160f, MAX_SCREEN_DISTANCE = 132f;
    // Measure the full 1.43:1 frame (SpatialWindow::kFrameAspect), independent of the film.
    // Leave similar sky margins around the three far screens (60.5°, 61.5°, 62.4°).
    static final float WIDTH_3600 = (float)(3600 * .0254 / Math.hypot(1, 1 / 1.43));
    public static final ScreenPreset[] SCREEN_PRESETS = {
        new ScreenPreset("书房小屏",  2.0f,  2.0f, 11f, false, "近距清晰"),
        new ScreenPreset("客厅影院",  3.8f,  3.4f, 16f, false, "舒适观影"),
        new ScreenPreset("私人影厅",  8.4f,  7.5f, 12f, false, "黄金中排"),
        new ScreenPreset("远景巨幕", 22.0f, 18.0f,  0f, true, "远距平幕"),
        new ScreenPreset("广角巨幕", 32.0f, 24.0f,  0f, true, "远距平幕"),
        new ScreenPreset("深空巨幕", 56.0f, 48.0f,  0f, true, "银河远幕"),
        new ScreenPreset("星际巨幕", WIDTH_3600, 63.0f, 0f, true, "3600 英寸"),
        new ScreenPreset("宇宙巨幕", MAX_SCREEN_WIDTH, MAX_SCREEN_DISTANCE, 0f, true, "约 7687 英寸")
    };

    public static int matchScreenPreset(float widthM, float distM, float frameWidth, float arc) {
        for (int i = 0; i < SCREEN_PRESETS.length; i++) {
            ScreenPreset p = SCREEN_PRESETS[i];
            if (p.frameWidth == frameWidth && Math.round(arc) == p.arcDeg
                && Math.abs(widthM - p.width) <= 0.35f && Math.abs(distM - p.distance) <= 0.35f) {
                return i;
            }
        }
        return -1;
    }

    // Existing theater transforms are relative to 8.4 m / 7.5 m until a giant preset is selected.
    private float theaterBaseWidth() { return theaterFrameWidth > 0f ? theaterFrameWidth : 8.4f; }
    // Saved cast distance offsets are relative to this base, independent of preset distance.
    private float theaterBaseDistance() { return theaterFrameWidth >= 56f ? theaterFrameWidth * 6f / 7f : theaterFrameWidth > 0f ? 24f : 7.5f; }

    public float currentFrameWidth() {
        return cinemaWinVisible ? cinemaFrameWidth : phoneTheaterMode ? theaterFrameWidth : phoneFrameWidth;
    }

    public float currentScreenArc() {
        return cinemaWinVisible ? cinemaArcDeg : phoneTheaterMode ? theaterArcDeg : phoneArcDeg;
    }

    public float currentScreenWidth() {
        if (cinemaWinVisible) {
            float[] tf = VrEngineNative.getWindowTransform(VrEngineNative.SLOT_CINEMA_3D);
            return Math.max(0.85f, Math.min(MAX_SCREEN_WIDTH, cinemaWidth * tf[0]));
        }
        float[] tf = VrEngineNative.getWindowTransform(VrEngineNative.SLOT_PHONE_APP);
        float baseW = phoneTheaterMode ? theaterBaseWidth() : screenWidth;
        return Math.max(0.85f, Math.min(MAX_SCREEN_WIDTH, baseW * tf[0]));
    }

    public void setScreenWidth(float w) {
        if (panoramicView()) return;
        float value = Math.max(1.2f, Math.min(MAX_SCREEN_WIDTH, w));
        if (cinemaWinVisible) {
            cinemaWidth = value;
            VrEngineNative.resetWindowScales(VrEngineNative.SLOT_CINEMA_3D);
        } else if (phoneTheaterMode) {
            float[] tf = VrEngineNative.getWindowTransform(VrEngineNative.SLOT_PHONE_APP);
            float newScale = value / theaterBaseWidth();
            VrEngineNative.setWindowTransform(VrEngineNative.SLOT_PHONE_APP, newScale, tf[1], tf[2], tf[3]);
        } else {
            screenWidth = value;
            VrEngineNative.resetWindowScales(VrEngineNative.SLOT_PHONE_APP);
        }
        HomePrefs.saveWindowTransforms(this);
        saveSettings();
        notifyStatus();
    }

    public float currentScreenDistance() {
        if (cinemaWinVisible) {
            float[] tf = VrEngineNative.getWindowTransform(VrEngineNative.SLOT_CINEMA_3D);
            return Math.max(1.2f, Math.min(MAX_SCREEN_DISTANCE, cinemaDistance + tf[1]));
        }
        float[] tf = VrEngineNative.getWindowTransform(VrEngineNative.SLOT_PHONE_APP);
        float baseDist = phoneTheaterMode ? theaterBaseDistance() : screenDistance;
        return Math.max(1.2f, Math.min(MAX_SCREEN_DISTANCE, baseDist + tf[1]));
    }

    public void setScreenDistance(float d) {
        if (panoramicView()) return;
        float value = Math.max(1.2f, Math.min(MAX_SCREEN_DISTANCE, d));
        if (cinemaWinVisible) {
            cinemaDistance = value;
            VrEngineNative.resetWindowDistanceOffsets(VrEngineNative.SLOT_CINEMA_3D);
        } else if (phoneTheaterMode) {
            float[] tf = VrEngineNative.getWindowTransform(VrEngineNative.SLOT_PHONE_APP);
            float newDistOff = value - theaterBaseDistance();
            VrEngineNative.setWindowTransform(VrEngineNative.SLOT_PHONE_APP, tf[0], newDistOff, tf[2], tf[3]);
        } else {
            screenDistance = value;
            VrEngineNative.resetWindowDistanceOffsets(VrEngineNative.SLOT_PHONE_APP);
        }
        HomePrefs.saveWindowTransforms(this);
        saveSettings();
        notifyStatus();
    }

    private void placePreset(int slot, float scale, float offset, boolean giant, boolean keepView) {
        if (giant && cinemaLockMode != VrEngineNative.LOCK_SPACE) {
            cinemaLockMode = VrEngineNative.LOCK_SPACE;
            // Bake the current heading before leveling the giant screen.
            VrEngineNative.setCinemaLockConfig(cinemaLockMode, rollLock, predictLeadMs);
        }
        float[] tf = VrEngineNative.getWindowTransform(slot);
        VrEngineNative.setWindowTransform(slot, scale, offset, tf[2], giant && !keepView ? 0f : tf[3]);
    }

    public void applyScreenPreset(int index) {
        if (panoramicView()) return;
        if (index < 0 || index >= SCREEN_PRESETS.length) return;
        ScreenPreset p = SCREEN_PRESETS[index];
        boolean keepView = currentFrameWidth() > 0f && currentScreenArc() == 0f && p.frameWidth > 0f;
        int slot = cinemaWinVisible ? VrEngineNative.SLOT_CINEMA_3D : VrEngineNative.SLOT_PHONE_APP;
        float scale = 1f, offset = 0f;
        if (cinemaWinVisible) {
            cinemaWidth = p.width;
            cinemaDistance = p.distance;
            cinemaFrameWidth = p.frameWidth;
            cinemaArcDeg = p.arcDeg;
        } else if (phoneTheaterMode) {
            theaterFrameWidth = p.frameWidth;
            theaterArcDeg = p.arcDeg;
            scale = p.width / theaterBaseWidth();
            offset = p.distance - theaterBaseDistance();
        } else {
            screenWidth = p.width;
            screenDistance = p.distance;
            phoneFrameWidth = p.frameWidth;
            phoneArcDeg = p.arcDeg;
        }
        if (p.frameWidth >= 56f) cinemaDim = 1f;
        placePreset(slot, scale, offset, p.frameWidth > 0f, keepView);
        HomePrefs.saveWindowTransforms(this);
        saveSettings();
        if (hudOverlay != null) {
            hudOverlay.showToast(String.format(java.util.Locale.ROOT,
                "%s（宽 %.1fm · 距 %.1fm · 曲面 %.0f°）",
                p.name, p.width, p.distance, p.arcDeg));
        }
        notifyStatus();
    }

    public void setScreenCurvature(float degrees) {
        if (panoramicView()) return;
        float arc = Math.max(0f, Math.min(180f, degrees));
        if (cinemaWinVisible) cinemaArcDeg = arc;
        else if (phoneTheaterMode) theaterArcDeg = arc;
        else phoneArcDeg = arc;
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
        upscaleMode = Math.max(0, Math.min(VrEngineNative.UPSCALE_AI_SR, mode));
        localSr = (upscaleMode == VrEngineNative.UPSCALE_LOCAL_SR);
        if (cinemaPlayer != null) {
            cinemaPlayer.setAiDebandEnabled(upscaleMode == VrEngineNative.UPSCALE_AI_SR);
        }
        saveSettings();
    }

    void setSubpixel(Subpixel mode) {
        subpixel = mode;
        settingsVersion++;
        markHudDirty();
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
            setCinemaVisible(false);
            DebugLogger.log("CINEMA", "Auto-stopped cinema for phone projection");
        }
    }

    private void stopPhoneProjectionForCinema() {
        if (isPhoneCapturing()) {
            stopPhoneProjection();
            DebugLogger.log("PROJ", "Auto-stopped phone projection for cinema playback");
        }
        phoneWinVisible = false;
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
        else ctrlStr = "6DoF 手柄";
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
        int virtualId = (phoneVirtualDisplay != null && phoneVirtualDisplay.getDisplay() != null)
            ? phoneVirtualDisplay.getDisplay().getDisplayId() : Display.INVALID_DISPLAY;
        Display[] pres = displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION);
        if (pres != null) {
            for (Display d : pres) {
                if (d != null && d.getDisplayId() != Display.DEFAULT_DISPLAY
                        && d.getDisplayId() != virtualId
                        && !"PulsarHomePhoneScreen".equals(d.getName())) {
                    return d;
                }
            }
        }
        for (Display d : displayManager.getDisplays()) {
            if (d != null && d.getDisplayId() != Display.DEFAULT_DISPLAY
                    && d.getDisplayId() != virtualId
                    && !"PulsarHomePhoneScreen".equals(d.getName())) {
                return d;
            }
        }
        return null;
    }

    public boolean isSuspendedForImmersive() { return suspendedForImmersive; }

    /** Restores CV10 external Presentation, USB 3DoF, PULSAR UDP & CF20 BLE after returning from an immersive VR app. */
    public synchronized void resumeFromImmersiveApp() {
        if (!suspendedForImmersive) return;
        if(managedWait){
            if((yieldedToXr && !MainActivity.foreground)||!canReturn||requested)return;
            if(trackingAvailable){setControlModeUser(controlMode);return;}
            managedWait=false;
            yieldedToXr=false;
        }
        restoreDesktop();
        pulsarClient.start();
    }
    private void restoreDesktop(){
        DebugLogger.log("HANDOFF", "Resuming VR Home display, USB, UDP & CF20 after immersive app: " + immersiveAppLabel);
        suspendedForImmersive = false;
        immersiveAppLabel = "";
        extraInfo = resumeCinemaAfterImmersive ? "已恢复空间桌面（影院保持暂停，可随时继续播放）" : "已从沉浸 VR 应用恢复空间桌面";
        resumeCinemaAfterImmersive = false;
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
        Display.Mode best = pickBestMode(ext, hz90Preferred);
        targetRefreshHz = best != null ? best.getRefreshRate() : ext.getRefreshRate();
        int mw = best != null ? best.getPhysicalWidth() : 3200;
        int mh = best != null ? best.getPhysicalHeight() : 1600;
        displayInfo = String.format("%s (%dx%d @ %.1f Hz)", ext.getName(), mw, mh, targetRefreshHz);
        DebugLogger.logf("DISPLAY", "Attached external display id=%d %s modeId=%d",
            ext.getDisplayId(), displayInfo, best != null ? best.getModeId() : -1);
        try {
            presentation = new VrDisplayHost(this, ext, best);
            presentation.show();
        } catch (Throwable t) {
            presentation = null;
            displayInfo = "外屏窗口启动失败（请授予“显示在其他应用上层”权限）";
            DebugLogger.log("DISPLAY", "VrDisplayHost.show() failed: " + t);
        }
        notifyStatus();
    }

    /** Select 3200x1600 matching the user's preferred refresh rate (90Hz or 70Hz), smoothly falling back if unavailable. */
    private static Display.Mode pickBestMode(Display d, boolean prefer90Hz) {
        Display.Mode[] modes = d.getSupportedModes();
        Display.Mode best = d.getMode();
        float desiredHz = prefer90Hz ? 90.0f : 70.0f;
        for (Display.Mode m : modes) {
            boolean is3200 = (m.getPhysicalWidth() == 3200 && m.getPhysicalHeight() == 1600);
            boolean bestIs3200 = (best.getPhysicalWidth() == 3200 && best.getPhysicalHeight() == 1600);
            if (is3200 && !bestIs3200) {
                best = m;
            } else if (is3200 == bestIs3200) {
                float dCur = Math.abs(m.getRefreshRate() - desiredHz);
                float dBest = Math.abs(best.getRefreshRate() - desiredHz);
                if (dCur + 0.5f < dBest) {
                    best = m;
                }
            }
        }
        return best;
    }

    /** Attach either Presentation surface or phone preview SurfaceView. */
    public synchronized void attachRenderSurface(Surface surface, int w, int h, Display display) {
        if(suspendedForImmersive)return;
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
            try {
                VrEngineNative.setDepthCacheDir(getCacheDir().getAbsolutePath());
            } catch (Throwable ignored) {}
            if (!VrEngineNative.initSurface(renderSurface, renderW, renderH, getAssets())) {
                extraInfo = "EGL 初始化失败";
                DebugLogger.logf("EGL", "initSurface FAILED (%dx%d)", renderW, renderH);
                notifyStatus();
                return;
            }
            DebugLogger.logf("EGL", "initSurface OK (%dx%d target=%.1fHz)", renderW, renderH, targetRefreshHz);
            HomePrefs.restoreWindowTransforms(VrHostService.this);
            // Center initial view straight ahead on startup while keeping saved screen size & distance.
            VrEngineNative.recenter(false);
            // Create SurfaceTexture + Surface for active SpatialWindow slots on GL thread
            for (int i = 0; i < VrEngineNative.MAX_WINDOWS; i++) {
                if (i != VrEngineNative.SLOT_PHONE_APP && i != VrEngineNative.SLOT_CINEMA_3D
                        && i != VrEngineNative.SLOT_SUBTITLE && i != VrEngineNative.SLOT_HUD
                        && i != VrEngineNative.SLOT_PERF) {
                    continue;
                }
                int tex = VrEngineNative.getWindowTexture(i);
                final int slot = i;
                SurfaceTexture st = new SurfaceTexture(tex);
                if (i == VrEngineNative.SLOT_HUD) {
                    st.setDefaultBufferSize(VrHudOverlay.BUF_W, VrHudOverlay.BUF_H);
                } else if (i == VrEngineNative.SLOT_SUBTITLE) {
                    st.setDefaultBufferSize(VrSubtitleOverlay.BUF_W, VrSubtitleOverlay.BUF_H);
                } else if (i == VrEngineNative.SLOT_PERF) {
                    st.setDefaultBufferSize(VrPerfOverlay.BUF_W, VrPerfOverlay.BUF_H);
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
            if (perfOverlay == null) perfOverlay = new VrPerfOverlay(VrHostService.this);
            perfOverlay.attachSurface(winSurfaces[VrEngineNative.SLOT_PERF]);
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
                                cinemaPlayer.getSubtitleColor(),
                                cinemaPlayer.getSubtitleBgAlpha());
                            if (perfMonitorEnabled && perfOverlay != null) {
                                updatePerfMonitorOverlay();
                            }
                            // Standalone 3DoF Screen Gaze Dwell Click (1s hold on Phone / Cinema screen)
                            if (isGazeActive()) {
                                float[] gHit = VrEngineNative.getHoveredHit();
                                int gSlot = (gHit != null && gHit.length >= 3) ? (int) gHit[0] : -1;
                                float gu = (gHit != null && gHit.length >= 3) ? gHit[1] : 0.5f;
                                float gv = (gHit != null && gHit.length >= 3) ? gHit[2] : 0.5f;
                                if (gSlot == VrEngineNative.SLOT_PHONE_APP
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
            trimSlot = -1;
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
                            winFrameTicks.incrementAndGet(i);
                            int transfer = Build.VERSION.SDK_INT >= 33
                                ? android.hardware.DataSpace.getTransfer(winTextures[i].getDataSpace()) : 0;
                            boolean hdr = transfer == android.hardware.DataSpace.TRANSFER_ST2084
                                || transfer == android.hardware.DataSpace.TRANSFER_HLG;
                            VrEngineNative.setWindowTexMatrix(i, mat, true, winTextures[i].getTimestamp(),
                                i == VrEngineNative.SLOT_CINEMA_3D ? cinemaPlayer.videoRevision : 0, hdr);
                        } catch (IllegalStateException e) {
                            Log.e("PulsarHome", "SurfaceTexture update failed for window " + i, e);
                            videoNotice("窗口取帧失败");
                        }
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
                inspectBlackBars();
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
                float sourceFps = cinemaPlayer.containerFps;
                VrEngineNative.setVideoEffects(videoFi,
                    Math.max(sourceFps, sourceFps * cinemaPlayer.getPlaybackSpeed()));
                depthStatus = VrEngineNative.renderFrame(dt, depthMode, depthStrength, depthPosition);
                int effect = VrEngineNative.videoStatus();
                if (effect != videoStatus) {
                    videoStatus = effect;
                    if (effect >= 4) {
                        if (effect != 5) {
                            videoNotice(videoSummary());
                        } else {
                            long nowUpMs = SystemClock.uptimeMillis();
                            if (lastVideoFpsNoticeMs == 0L || nowUpMs - lastVideoFpsNoticeMs >= 30_000L) {
                                lastVideoFpsNoticeMs = nowUpMs;
                                videoNotice(videoSummary());
                            }
                        }
                    }
                    markHudDirty();
                }
                if (DebugLogger.isEnabled() && (hbFrames & 7) == 0) {
                    flushNativeInteractionTraces();
                }
                long afterRenderNs = System.nanoTime();
                // Preserve cadence while on time. An overrun consumes the entire wait budget.
                nextFrameNs = Math.max(nextFrameNs + periodNs + VrEngineNative.controllerPacingNs(), afterRenderNs);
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
            videoStatus = 0;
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
        if (HomePrefs.panoramic(phoneStereoMode)) return;
        boolean wasInCinema = cinemaWinVisible;
        phoneTheaterMode = !phoneTheaterMode;
        String msg;
        if (phoneTheaterMode) {
            hideCinemaForPhoneCast();
            phoneWinVisible = true;
            theaterFrameWidth = 56f;
            cinemaDim = 1f;
            theaterArcDeg = 0f;
            placePreset(VrEngineNative.SLOT_PHONE_APP, 1f, 0f, true, false);
            msg = wasInCinema
                ? "已切换至投屏巨幕（影院已暂停）"
                : "已开启投屏巨幕（56m 宽 · 48m 远）";
        } else {
            VrEngineNative.resetWindowScales(VrEngineNative.SLOT_PHONE_APP);
            VrEngineNative.resetWindowDistanceOffsets(VrEngineNative.SLOT_PHONE_APP);
            msg = wasInCinema ? "已关闭投屏巨幕（影院继续播放）" : "已退出投屏巨幕，恢复标准窗口";
        }
        HomePrefs.saveWindowTransforms(this);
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
        st.phoneTrim = phoneTrim.label();
        st.phoneTheaterMode = phoneTheaterMode;
        st.envMode = homeEnvMode;
        st.envLabel = getHomeEnvLabel(homeEnvMode);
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
            st.cinemaTrim = cinemaTrim.label();
            st.cinemaBackendLabel = cinemaPlayer.getBackendLabel();
            st.volumePct = getMediaVolumePct();
        }
        st.cinemaSubEnabled = cinemaPlayer.isSubtitlesEnabled();
        st.cinemaSubSummary = cinemaPlayer.getActiveSubtitleSummary();
        st.cinemaSubScale = cinemaPlayer.getSubtitleScale();
        st.cinemaSubColor = cinemaPlayer.getSubtitleColor();
        st.cinemaSubColorName = cinemaPlayer.getSubtitleColorName();
        st.cinemaSubBgAlphaName = cinemaPlayer.getSubtitleBgAlphaName();
        st.cinemaSubBilingualName = CinemaSubtitleHelper.bilingualLabel(cinemaPlayer.getBilingualMode());
        st.cinemaSubDelayMs = cinemaPlayer.getSubtitleDelayMs();
        st.cinemaSubOffsetY = cinemaPlayer.getSubtitleOffsetY();
        st.stereoMode = cinemaStereoMode;
        if (layoutChanged) hudOverlay.markDirty();
        st.swapEyes = cinemaSwapEyes;
        st.cinemaDim = (cinemaDim < 0.5f);
        st.hz90 = hz90Preferred;
        st.ipdMm = ipdMm;
        st.screenDist = currentScreenDistance();
        st.screenWidth = currentScreenWidth();
        st.screenCurve = currentScreenArc();
        st.frameWidth = currentFrameWidth();
        st.sharpness = sharpness;
        st.localSr = localSr;
        st.upscaleMode = upscaleMode;
        st.subpixel = subpixel;
        st.hardwareMipmap = hardwareMipmap;
        st.videoFi = videoFi;
        st.videoSummary = videoSummary();
        String summary = depthSummary();
        if (st.depthMode != depthMode || st.depthStrength != depthStrength
                || st.depthPosition != depthPosition || st.depthForeground != depthForeground
                || st.depthFlatEdges != depthFlatEdges || st.depthSteadyEdges != depthSteadyEdges
                || st.depthInterpMode != depthInterpMode || st.depthFillMode != depthFillMode
                || !summary.equals(st.depthSummary)) {
            st.depthMode = depthMode;
            st.depthStrength = depthStrength;
            st.depthPosition = depthPosition;
            st.depthForeground = depthForeground;
            st.depthFlatEdges = depthFlatEdges;
            st.depthSteadyEdges = depthSteadyEdges;
            st.depthInterpMode = depthInterpMode;
            st.depthFillMode = depthFillMode;
            st.depthSummary = summary;
            hudOverlay.markDirty();
        }
        st.colorPreset = colorPreset;
        st.colorExposure = colorExposure;
        st.colorContrast = colorContrast;
        st.colorSaturation = colorSaturation;
        st.colorGamma = colorGamma;
        st.colorTemp = colorTemp;
        st.stereoViewEye = stereoViewEye;
        st.stereoOffsetX = stereoOffsetX;
        st.stereoOffsetY = stereoOffsetY;
        st.sphereZoom = sphereZoom;
        st.videoFlipH = videoFlipH;
        st.videoFlipV = videoFlipV;
        st.videoRotateQ = videoRotateQ;
        st.subtitlePopOut = subtitlePopOut;
        st.subtitleEyeMode = subtitleEyeMode;
        st.screenCornerRad = screenCornerRad;
        st.cinemaDimLevel = cinemaDim;
        st.envYawDeg = envYawDeg;
        st.editLocked = editLocked;
        st.cinemaVolumeGain = cinemaPlayer.getVolumeGain();
        st.cinemaVoiceBoost = cinemaPlayer.isVoiceBoostEnabled();
        st.distortion = enableDistortion;
        st.perfMonitorEnabled = perfMonitorEnabled;
        st.requirePulsar = requirePulsar;
        st.gazeMode = (controlMode == VrEngineNative.CTRL_GAZE);
        st.gazeActive = isGazeActive();
        st.handMask = selectedHands();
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
                hideCinemaForPhoneCast();
                phoneWinVisible = true;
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
            @Override public void onPhoneTrim() {
                hudOverlay.showToast(toggleTrim(true));
            }
            @Override public void onTogglePhoneCrop169() {
                phoneCrop169 = !phoneCrop169;
                saveSettings();
                hudOverlay.showToast(phoneCrop169 ? "已开启 16:9 投屏对位" : "已切回全屏铺满采样");
            }
            @Override public void onTogglePhoneScreenDim() {
                mainHandler.post(VrHostService.this::togglePhoneScreenDim);
            }
            @Override public void onPlayVideoUri(Uri uri, String title) {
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
                hudOverlay.showToast(toggleTrim(false));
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
                markHudDirty();
            }
            @Override public void onCinemaCycleOnlineSubtitle() {
                mainHandler.post(VrHostService.this::cycleOrSearchOnlineSubtitle);
            }
            @Override public void onCinemaCycleEmbeddedSubtitle() {
                String msg = cinemaPlayer.cycleEmbeddedSubtitleTrack();
                hudOverlay.showToast(msg);
                markHudDirty();
            }
            @Override public void onCinemaCycleSubtitleScale() {
                float sc = cinemaPlayer.cycleSubtitleScale();
                hudOverlay.showToast(String.format(Locale.ROOT, "字幕字号: %.0f%%", sc * 100f));
                markHudDirty();
            }
            @Override public void onCinemaCycleSubtitleColor() {
                hudOverlay.showToast("字幕颜色: " + cinemaPlayer.cycleSubtitleColor());
                markHudDirty();
            }
            @Override public void onCinemaCycleSubtitleBgAlpha() {
                hudOverlay.showToast("字幕背景: " + cinemaPlayer.cycleSubtitleBgAlpha());
                markHudDirty();
            }
            @Override public void onCinemaCycleSubtitleBilingual() {
                int m = cinemaPlayer.cycleBilingualMode();
                hudOverlay.showToast("字幕语言筛选: " + CinemaSubtitleHelper.bilingualLabel(m));
                markHudDirty();
            }
            @Override public void onCinemaAdjustSubtitleOffsetY(int deltaPx) {
                int cur = cinemaPlayer.adjustSubtitleOffsetY(deltaPx);
                hudOverlay.showToast(String.format(Locale.ROOT, "字幕位置: %+dpx", cur));
                markHudDirty();
            }
            @Override public void onCinemaResetSubtitleOffsetY() {
                cinemaPlayer.resetSubtitleOffsetY();
                hudOverlay.showToast("字幕位置已归零");
                markHudDirty();
            }
            @Override public void onCinemaAdjustSubtitleDelay(int deltaMs) {
                int cur = cinemaPlayer.adjustSubtitleDelayMs(deltaMs);
                hudOverlay.showToast("字幕延时: " + (cur > 0 ? ("+" + cur) : cur) + "ms");
                markHudDirty();
            }
            @Override public void onCinemaResetSubtitleDelay() {
                cinemaPlayer.resetSubtitleDelay();
                hudOverlay.showToast("字幕延时已归零");
                markHudDirty();
            }
            @Override public void onAdjustVolume(int step) {
                int pct = adjustMediaVolume(step);
                hudOverlay.showToast("媒体音量: " + pct + "%");
            }
            @Override public void onToggleSwapEyes() {
                setCinemaSwapEyes(!cinemaSwapEyes);
                hudOverlay.showToast(cinemaSwapEyes ? "已互换左右眼" : "已恢复正常眼序");
            }
            @Override public void onToggleCinemaDim() {
                toggleCinemaDim();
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
            @Override public void onSetHands(int mask) {
                if (mask == selectedHands()) return;
                if (controlMode == VrEngineNative.CTRL_GESTURE) gestureHands = mask;
                else if (controlMode == VrEngineNative.CTRL_6DOF_DUAL) controllerHands = mask;
                else return;
                clear6DofShortcutTimers();
                pulsarClient.setHands(mask);
                saveSettings();
                notifyStatus();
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
            @Override public void onApplyScreenPreset(int index) {
                if (panoramicView()) return;
                applyScreenPreset(index);
            }
            @Override public void onCycleHomeEnv() {
                cycleHomeEnv();
            }
            @Override public void onAdjustDist(float deltaM) {
                if (panoramicView()) return;
                setScreenDistance(currentScreenDistance() + deltaM);
                hudOverlay.showToast(String.format("屏幕距离: %.2f m（已保存）", currentScreenDistance()));
            }
            @Override public void onAdjustWidth(float deltaM) {
                if (panoramicView()) return;
                setScreenWidth(currentScreenWidth() + deltaM);
                hudOverlay.showToast(String.format("屏幕宽度: %.2f m（已保存）", currentScreenWidth()));
            }
            @Override public void onAdjustCurve(float delta) {
                if (panoramicView()) return;
                float next = currentScreenArc() + delta;
                if (next > 180f) next = 0.0f;
                setScreenCurvature(next);
                hudOverlay.showToast(String.format("曲面角度 %.0f°（已保存）", currentScreenArc()));
            }
            @Override public void onToggleDistortion() {
                setDistortionEnabled(!enableDistortion);
                DebugLogger.log("HUD", "toggleDistortion=" + enableDistortion);
                hudOverlay.showToast(enableDistortion ? "CV10 畸变校正: 开（已保存）" : "CV10 畸变校正: 关（已保存）");
            }
            @Override public void onDepthMode(int mode) { setDepthMode(mode); }
            @Override public void onDepthStrength(int delta) {
                setDepthStrength(depthStrength + delta);
            }
            @Override public void onDepthPosition(int delta) {
                setDepthPosition(depthPosition + delta);
            }
            @Override public void onDepthForeground(int delta) {
                setDepthForeground(depthForeground + delta);
            }
            @Override public void onDepthToggleFlatEdges() {
                setDepthFlatEdges(!depthFlatEdges);
                hudOverlay.showToast(depthFlatEdges ? "画框边缘平整: 开" : "画框边缘平整: 关");
            }
            @Override public void onDepthToggleSteadyEdges() {
                if (depthFillMode == VrEngineNative.DEPTH_FILL_LAYERED) {
                    hudOverlay.showToast("边缘贴合仅在边缘拉伸模式下生效");
                    return;
                }
                setDepthSteadyEdges(!depthSteadyEdges);
                hudOverlay.showToast(depthSteadyEdges ? "边缘贴合(引导滤波): 开" : "边缘贴合: 关");
            }
            @Override public void onDepthCycleInterp() {
                setDepthInterpMode((depthInterpMode + 1) % 4);
                hudOverlay.showToast("深度补帧: " + VrEngineNative.depthInterpLabel(depthInterpMode));
            }
            @Override public void onDepthToggleFillMode() {
                setDepthFillMode(depthFillMode == VrEngineNative.DEPTH_FILL_STRETCH
                    ? VrEngineNative.DEPTH_FILL_LAYERED : VrEngineNative.DEPTH_FILL_STRETCH);
                hudOverlay.showToast("补洞方式: " + VrEngineNative.depthFillLabel(depthFillMode));
            }
            @Override public void onCycleColorPreset() {
                int next = (colorPreset + 1) % 4;
                setColorPreset(next);
                hudOverlay.showToast("色彩风格: " + VrEngineNative.colorPresetLabel(colorPreset));
            }
            @Override public void onAdjustColorExposure(float delta) {
                setColorCustom(colorExposure + delta, colorContrast, colorSaturation, colorGamma, colorTemp, colorTint);
                hudOverlay.showToast(String.format(Locale.ROOT, "曝光亮度: %+.2f EV", colorExposure));
            }
            @Override public void onAdjustColorContrast(float delta) {
                setColorCustom(colorExposure, colorContrast + delta, colorSaturation, colorGamma, colorTemp, colorTint);
                hudOverlay.showToast(String.format(Locale.ROOT, "对比度: %.0f%%", colorContrast * 100f));
            }
            @Override public void onAdjustColorSaturation(float delta) {
                setColorCustom(colorExposure, colorContrast, colorSaturation + delta, colorGamma, colorTemp, colorTint);
                hudOverlay.showToast(String.format(Locale.ROOT, "饱和度: %.0f%%", colorSaturation * 100f));
            }
            @Override public void onAdjustColorGamma(float delta) {
                setColorCustom(colorExposure, colorContrast, colorSaturation, colorGamma + delta, colorTemp, colorTint);
                hudOverlay.showToast(String.format(Locale.ROOT, "暗部伽马: %.2f", 1.0f / Math.max(0.5f, colorGamma)));
            }
            @Override public void onResetColorGrade() {
                resetColorGrade();
                hudOverlay.showToast("已重置画面调色");
            }
            @Override public void onCycleVideoFi() { cycleVideoFi(); }
            @Override public void onCycleStereoViewEye() {
                setStereoViewEye((stereoViewEye + 1) % 3);
                hudOverlay.showToast("观看视角: " + VrEngineNative.viewEyeLabel(stereoViewEye));
            }
            @Override public void onAdjustStereoOffsetX(float delta) {
                setStereoOffsetX(stereoOffsetX + delta);
                hudOverlay.showToast(String.format(Locale.ROOT, "水平双目微调: %+.1f%%", stereoOffsetX * 100f));
            }
            @Override public void onAdjustStereoOffsetY(float delta) {
                setStereoOffsetY(stereoOffsetY + delta);
                hudOverlay.showToast(String.format(Locale.ROOT, "垂直双目微调: %+.2f%%", stereoOffsetY * 100f));
            }
            @Override public void onAdjustSphereZoom(float delta) {
                if (!panoramicView()) { hudOverlay.showToast("全景缩放仅用于 VR180/360"); return; }
                setSphereZoom(sphereZoom + delta);
                hudOverlay.showToast(String.format(Locale.ROOT, "全景缩放: %.0f%%", sphereZoom * 100f));
            }
            @Override public void onToggleVideoFlipH() {
                toggleVideoFlipH();
                hudOverlay.showToast(videoFlipH ? "画面水平翻转: 开" : "画面水平翻转: 关");
            }
            @Override public void onToggleVideoFlipV() {
                toggleVideoFlipV();
                hudOverlay.showToast(videoFlipV ? "画面垂直翻转: 开" : "画面垂直翻转: 关");
            }
            @Override public void onCycleVideoRotate() {
                cycleVideoRotate();
                hudOverlay.showToast("画面旋转: " + (videoRotateQ * 90) + "°");
            }
            @Override public void onResetStereoViewing() {
                resetStereoViewing();
                hudOverlay.showToast("已重置双目对齐与翻转");
            }
            @Override public void onAdjustSubtitlePopOut(float delta) {
                setSubtitlePopOut(subtitlePopOut + delta);
                hudOverlay.showToast(String.format(Locale.ROOT, "3D 字幕出屏: %.0f%%", subtitlePopOut));
            }
            @Override public void onCycleSubtitleEyeMode() {
                setSubtitleEyeMode((subtitleEyeMode + 1) % 3);
                hudOverlay.showToast("字幕眼别: " + VrEngineNative.viewEyeLabel(subtitleEyeMode));
            }
            @Override public void onToggleEditLock() {
                setEditLocked(!editLocked);
                hudOverlay.showToast(editLocked ? "屏幕锁定: 开（防误拖/防误缩放）" : "屏幕锁定: 关");
            }
            @Override public void onCycleCinemaVolumeGain() {
                float g = cinemaPlayer.cycleVolumeGain();
                saveCurrentPerVideoSettings();
                hudOverlay.showToast(String.format(Locale.ROOT, "本片音量增益: %.1fx", g));
            }
            @Override public void onToggleCinemaVoiceBoost() {
                boolean on = cinemaPlayer.toggleVoiceBoost();
                saveCurrentPerVideoSettings();
                hudOverlay.showToast(on ? "轻声对白增强: 开" : "轻声对白增强: 关");
            }
            @Override public void onToggleLocalSr() {
                setLocalSr(!localSr);
                hudOverlay.showToast(localSr ? "局部 AI 超分已开启" : "局部 AI 超分已关闭");
            }
            @Override public void onCycleUpscaleMode() {
                final int[] order = {
                    VrEngineNative.UPSCALE_FSR1,
                    VrEngineNative.UPSCALE_SGSR1,
                    VrEngineNative.UPSCALE_LOCAL_SR,
                    VrEngineNative.UPSCALE_AI_SR,
                    VrEngineNative.UPSCALE_OFF
                };
                int next = order[0];
                for (int i = 0; i < order.length; i++) {
                    if (order[i] == upscaleMode) {
                        next = order[(i + 1) % order.length];
                        break;
                    }
                }
                setUpscaleMode(next);
                hudOverlay.showToast("超分引擎: " + VrEngineNative.upscaleShortName(upscaleMode));
            }
            @Override public void onCycleSubpixel() {
                Subpixel[] modes = Subpixel.values();
                setSubpixel(modes[(subpixel.ordinal() + 1) % modes.length]);
                hudOverlay.showToast("静态子像素 · " + subpixel.label);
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
            @Override public void onTogglePerfMonitor() {
                perfMonitorEnabled = !perfMonitorEnabled;
                if (perfMonitorEnabled) {
                    lastPerfSampleMs = System.currentTimeMillis();
                    try { VrEngineNative.consumePerfMonitorStats(); } catch (Throwable ignored) {}
                    if (perfOverlay != null) perfOverlay.resetHistory();
                }
                hudOverlay.showToast(perfMonitorEnabled ? "性能监控已开启（右侧）" : "性能监控层已关闭");
                markHudDirty();
                notifyStatus();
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
        int[] cinMargins = cinemaTrim.edges(cinemaStereoMode);
        int[] phoneMargins = phoneTrim.edges(phoneStereoMode);
        float cinAspect = computeEffectiveCinemaAspect(cinMargins);
        int cinW = cinemaPlayer.getVideoWidth();
        int cinH = cinemaPlayer.getVideoHeight();
        int h = 17;
        h = 31 * h + (isCv10Output ? 1 : 0);
        h = 31 * h + Float.floatToIntBits(ipdMm);
        h = 31 * h + Float.floatToIntBits(sharpness);
        h = 31 * h + (localSr ? 1 : 0);
        h = 31 * h + upscaleMode;
        int direction = renderDisplay != null && renderDisplay.getDisplayId() != Display.DEFAULT_DISPLAY
                ? subpixel.direction : 0;
        h = 31 * h + direction;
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
        h = 31 * h + Float.floatToIntBits(screenDistance);
        h = 31 * h + Float.floatToIntBits(cinemaDistance);
        h = 31 * h + Float.floatToIntBits(screenWidth);
        h = 31 * h + Float.floatToIntBits(cinemaWidth);
        h = 31 * h + Float.floatToIntBits(phoneArcDeg);
        h = 31 * h + Float.floatToIntBits(cinemaArcDeg);
        h = 31 * h + Float.floatToIntBits(theaterArcDeg);
        h = 31 * h + Float.floatToIntBits(phoneFrameWidth);
        h = 31 * h + Float.floatToIntBits(cinemaFrameWidth);
        h = 31 * h + Float.floatToIntBits(theaterFrameWidth);
        h = 31 * h + Float.floatToIntBits(screenPitchDeg);
        h = 31 * h + cinemaStereoMode;
        h = 31 * h + (cinemaSwapEyes ? 1 : 0);
        h = 31 * h + cinemaAspectOverride;
        h = 31 * h + java.util.Arrays.hashCode(cinMargins);
        h = 31 * h + java.util.Arrays.hashCode(phoneMargins);
        h = 31 * h + Float.floatToIntBits(cinAspect);
        h = 31 * h + cinW;
        h = 31 * h + cinH;
        boolean subActive = cinemaWinVisible && subtitleOverlay.isActive();
        int subOffY = cinemaPlayer.getSubtitleOffsetY();
        h = 31 * h + (subActive ? 1 : 0);
        h = 31 * h + subOffY;
        h = 31 * h + (perfMonitorEnabled ? 1 : 0);
        h = 31 * h + Float.floatToIntBits(targetRefreshHz);
        h = 31 * h + (DebugLogger.isEnabled() ? 1 : 0);
        h = 31 * h + depthMode;
        h = 31 * h + depthStrength;
        h = 31 * h + depthPosition;
        h = 31 * h + depthForeground;
        h = 31 * h + (depthFlatEdges ? 1 : 0);
        h = 31 * h + (depthSteadyEdges ? 1 : 0);
        h = 31 * h + depthInterpMode;
        h = 31 * h + depthFillMode;
        h = 31 * h + colorPreset;
        h = 31 * h + Float.floatToIntBits(colorExposure);
        h = 31 * h + Float.floatToIntBits(colorContrast);
        h = 31 * h + Float.floatToIntBits(colorSaturation);
        h = 31 * h + Float.floatToIntBits(colorGamma);
        h = 31 * h + Float.floatToIntBits(colorTemp);
        h = 31 * h + Float.floatToIntBits(colorTint);
        h = 31 * h + stereoViewEye;
        h = 31 * h + Float.floatToIntBits(stereoOffsetX);
        h = 31 * h + Float.floatToIntBits(stereoOffsetY);
        h = 31 * h + Float.floatToIntBits(sphereZoom);
        h = 31 * h + (videoFlipH ? 1 : 0);
        h = 31 * h + (videoFlipV ? 1 : 0);
        h = 31 * h + videoRotateQ;
        h = 31 * h + Float.floatToIntBits(subtitlePopOut);
        h = 31 * h + subtitleEyeMode;
        h = 31 * h + Float.floatToIntBits(screenCornerRad);
        h = 31 * h + (editLocked ? 1 : 0);

        if (cfgSyncedOnce && h == lastCfgHash) return;
        lastCfgHash = h;
        cfgSyncedOnce = true;

        float tb = theaterBlend;
        float t = tb * tb * (3f - 2f * tb);
        float effDim = cinemaWinVisible || panoramicView() || theaterFrameWidth >= 56f ? cinemaDim : cinemaDim * (1f - t);
        boolean theaterActive = phoneTheaterMode && phoneWinVisible && !cinemaWinVisible && !panoramicView();

        VrEngineNative.setInteractionTraceEnabled(DebugLogger.isEnabled());
        VrEngineNative.setTargetRefreshHz(targetRefreshHz);
        VrEngineNative.setOptics(ipdMm, enableDistortion, effDim, manualCenterShift, isCv10Output);
        VrEngineNative.setSharpness(sharpness);
        VrEngineNative.setUpscaleMode(upscaleMode);
        VrEngineNative.setSubpixelDirection(direction);
        VrEngineNative.setHardwareMipmap(hardwareMipmap);
        VrEngineNative.setDepthConfig(depthMode, depthStrength, depthPosition, depthForeground,
            depthFlatEdges, depthSteadyEdges, depthInterpMode, depthFillMode);
        VrEngineNative.setColorGrade(colorPreset, colorExposure, colorContrast, colorSaturation,
            colorGamma, colorTemp, colorTint);
        VrEngineNative.setStereoViewing(stereoViewEye, stereoOffsetX, stereoOffsetY, sphereZoom,
            videoFlipH, videoFlipV, videoRotateQ);
        VrEngineNative.setScreenStyle(screenCornerRad, editLocked, 1.0f);
        VrEngineNative.setSubtitle3d(subtitlePopOut, subtitleEyeMode);
        VrEngineNative.setWindowTexSize(VrEngineNative.SLOT_PHONE_APP, projW, projH);
        VrEngineNative.setWindowTexSize(VrEngineNative.SLOT_CINEMA_3D, cinW, cinH);
        VrEngineNative.setWindowTexSize(VrEngineNative.SLOT_SUBTITLE, VrSubtitleOverlay.BUF_W, VrSubtitleOverlay.BUF_H);
        VrEngineNative.setWindowTexSize(VrEngineNative.SLOT_HUD, VrHudOverlay.BUF_W, VrHudOverlay.BUF_H);
        VrEngineNative.setWindowTexSize(VrEngineNative.SLOT_PERF, VrPerfOverlay.BUF_W, VrPerfOverlay.BUF_H);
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
            if (phoneStereoMode == VrEngineNative.STEREO_FULL_SBS && vr180Top > 0.02f && vr180Top < 0.45f) {
                // Strip actual symmetric letterbox black bars (e.g., 32:9 or 2.39:1 Full-SBS on 16:10/portrait screen)
                cropOffY = vr180Top;
                cropScaleY = 1f - 2f * cropOffY;
                phoneAspect = Math.max(0.5f, Math.min(2.6f, (rawPhoneAspect * 0.5f) / cropScaleY));
            } else if (phoneCrop169 && rawPhoneAspect >= 1.0f) {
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
        boolean phonePortrait = (rawPhoneAspect < 1.0f) && (phoneAspect < 1.0f);
        phoneAspect *= VideoTrim.width(phoneMargins) / VideoTrim.height(phoneMargins);
        if ((videoRotateQ & 1) != 0 && projection == VrEngineNative.PROJ_FLAT)
            phoneAspect = 1f / phoneAspect;
        phoneCropOffX = cropOffX;
        phoneCropOffY = cropOffY;
        phoneCropScaleX = cropScaleX;
        phoneCropScaleY = cropScaleY;
        float normalW = phonePortrait && phoneFrameWidth == 0f ? screenWidth * 0.56f : screenWidth;
        float theaterW = phonePortrait && theaterFrameWidth == 0f ? 4.6f : theaterBaseWidth();
        float phoneDist = screenDistance + (theaterBaseDistance() - screenDistance) * t;
        float phoneW = normalW + (theaterW - normalW) * t;
        float phoneCurve = phoneArcDeg + (theaterArcDeg - phoneArcDeg) * t;
        float phoneFrame = phoneFrameWidth + (theaterFrameWidth - phoneFrameWidth) * t;
        float phoneYaw = 0.0f;
        // Giant frames stand upright. Preserve the chosen reclining angle and sphere horizons.
        float contentPitch = screenPitchDeg + 6.0f;
        float phonePitch = phoneStereoMode < VrEngineNative.STEREO_VR180
            ? screenPitchDeg + (phoneFrameWidth == 0f ? 6f * (1f - t) : 0f)
                + (theaterFrameWidth == 0f ? 6f * t : 0f) : screenPitchDeg;
        float cinemaPitch = cinemaStereoMode < VrEngineNative.STEREO_VR180 && cinemaFrameWidth == 0f
            ? contentPitch : screenPitchDeg;
        phoneTrim.configure(VrEngineNative.SLOT_PHONE_APP, phoneStereoMode, phoneMargins, cropOffX, cropOffY, cropScaleX, cropScaleY);
        VrEngineNative.configureWindow(
            VrEngineNative.SLOT_PHONE_APP, phoneWinVisible,
            phoneYaw, phonePitch, phoneDist, phoneW, phoneAspect,
            phoneCurve, phoneFrame,
            phoneStereoMode, phoneSwapEyes, gimbalFollow);

        // Slot 1: 3D Cinema (portrait adaptation matches Phone Cast FOV + supports aspect override & letterbox crop)
        boolean cinPortrait = computeEffectiveCinemaAspect(VideoTrim.NONE) < 1f;
        // The configured width is also the width of a widescreen film. Giant fitting is native.
        float cinWinW = cinPortrait && cinemaFrameWidth == 0f ? cinemaWidth * 0.56f : cinemaWidth;
        cinemaTrim.configure(VrEngineNative.SLOT_CINEMA_3D, cinemaStereoMode, cinMargins, 0f, 0f, 1f, 1f);
        VrEngineNative.setCinemaOverlayState(cinOverlay);
        VrEngineNative.configureWindow(
            VrEngineNative.SLOT_CINEMA_3D, cinemaWinVisible,
            0.0f, cinemaPitch, cinemaDistance, cinWinW, cinAspect,
            cinemaArcDeg, cinemaFrameWidth, cinemaStereoMode, cinemaSwapEyes, gimbalFollow);

        // Slot 3: Independent Cinema-following Subtitle Layer (non-interactive, Pass 4 direct single-pass)
        VrEngineNative.configureWindow(
            VrEngineNative.SLOT_SUBTITLE, subActive,
            0.0f, cinemaPitch, cinemaDistance - 0.04f, cinWinW * 0.92f,
            (float) VrSubtitleOverlay.W / VrSubtitleOverlay.H, cinemaArcDeg, 0f,
            VrEngineNative.STEREO_2D, false, gimbalFollow);

        // Slot 4: In-VR Native Floating HUD Dock & Drawers (glides smoothly below screen in Gimbal mode!)
        VrEngineNative.configureWindow(
            VrEngineNative.SLOT_HUD, hudVisible,
            0.0f, screenPitchDeg - 21.0f, 1.65f, 1.56f,
            (float) VrHudOverlay.W / VrHudOverlay.H, 0.16f, 0f,
            VrEngineNative.STEREO_2D, false, gimbalFollow);

        // Slot 5: upper right in follow/locked view, docked beside the HUD in space mode.
        VrEngineNative.configureWindow(
            VrEngineNative.SLOT_PERF, perfMonitorEnabled,
            -20.0f, 10.0f, 1.65f, 0.7225f,
            (float) VrPerfOverlay.W / VrPerfOverlay.H, 0.06f, 0f,
            VrEngineNative.STEREO_2D, false, false);
    }

    private void updatePerfMonitorOverlay() {
        long now = System.currentTimeMillis();
        if (now - lastPerfSampleMs < 1000L) return;
        long elapsedMs = Math.max(1L, now - lastPerfSampleMs);
        lastPerfSampleMs = now;
        int[] rs = VrEngineNative.consumePerfMonitorStats();
        VrPerfOverlay.Snapshot snap = new VrPerfOverlay.Snapshot();
        int count = (rs != null && rs.length >= 24) ? rs[0] : 0;
        snap.fps = count * 1000f / elapsedMs;
        snap.targetHz = targetRefreshHz > 10f ? targetRefreshHz : (hz90Preferred ? 90f : 70f);
        snap.renderW = renderW;
        snap.renderH = renderH;
        if (rs != null && rs.length >= 24) {
            snap.frameP50Ms = rs[1] / 1000f;
            snap.frameP95Ms = rs[2] / 1000f;
            snap.frameMaxMs = rs[3] / 1000f;
            snap.swapP50Ms  = rs[4] / 1000f;
            snap.swapErr    = rs[7];
            snap.fenceP50Ms = rs[10] / 1000f;
            snap.fenceP95Ms = rs[11] / 1000f;
            snap.longFrames = rs[13];
            snap.atwOk      = rs[16];
            snap.atwRej     = rs[17];
        }
        if (cinemaWinVisible) {
            snap.sceneLabel = "3D影院 · " + cinemaPlayer.getBackendLabel();
            float liveVidFps = winFrameTicks.getAndSet(VrEngineNative.SLOT_CINEMA_3D, 0) * 1000f / elapsedMs;
            winFrameTicks.set(VrEngineNative.SLOT_PHONE_APP, 0);
            int vw = cinemaPlayer.getVideoWidth(), vh = cinemaPlayer.getVideoHeight();
            float srcFps = cinemaPlayer.containerFps;
            String fiTag = (videoStatus == 2)
                ? (videoFi == 1 ? " · 补帧60" : " · 补帧随刷") : "";
            snap.videoLabel = String.format(Locale.ROOT, "%.1f fps%s (%dx%d%s)",
                liveVidFps,
                srcFps > 1f ? String.format(Locale.ROOT, " / 源%.1f", srcFps) : "",
                vw, vh, fiTag);
        } else if (phoneWinVisible) {
            snap.sceneLabel = phoneTheaterMode ? "投屏巨幕" : (mediaProjection != null ? "巨幕投屏" : "投屏待机");
            float livePhoneFps = winFrameTicks.getAndSet(VrEngineNative.SLOT_PHONE_APP, 0) * 1000f / elapsedMs;
            snap.videoLabel = mediaProjection != null
                ? String.format(Locale.ROOT, "%.1f fps (%dx%d 投屏)", livePhoneFps, projW, projH)
                : "待机 (无投屏帧)";
        } else {
            snap.sceneLabel = "Home 空间";
            snap.videoLabel = "无大屏视频";
        }
        snap.depthLabel = "2D→3D  " + depthSummary();
        snap.opticsLabel = VrEngineNative.upscaleShortName(upscaleMode)
            + " · 锐度" + Math.round(sharpness * 100f) + "%"
            + " · MIP " + (hardwareMipmap ? "开" : "关")
            + " · 畸变" + (enableDistortion ? "开" : "关");
        int ts = VrEngineNative.getTrackingState();
        String[] lockNames = {"空间悬停", "云台柔跟", "绝对锁屏"};
        String trackStr = (ts == 2) ? "PULSAR 6DoF(头+手)" : (ts == 1 ? "PULSAR 6DoF(头)" : "CV10 3DoF");
        snap.trackingLabel = trackStr + " · " + lockNames[Math.max(0, Math.min(2, cinemaLockMode))];
        perfOverlay.maybeDraw(snap);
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
        setCinemaVisible(false);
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
        if (VrEngineNative.projectionOf(phoneStereoMode) == VrEngineNative.PROJ_180
                || phoneStereoMode == VrEngineNative.STEREO_FULL_SBS) {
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
        VrEngineNative.setWindowTexMatrix(VrEngineNative.SLOT_PHONE_APP, null, false, 0, 0, false);
        phoneProbe = null;
        vr180Top = 0;
        changePhoneMode(VrEngineNative.STEREO_2D);
        settingsVersion++;
        markHudDirty();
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

    private void prepareCinemaDisplay(String name) {
        cinemaTitle = name;
        stopPhoneProjectionForCinema();
        setCinemaVisible(true);
        cinemaProbe = null;
        winHasFrame[VrEngineNative.SLOT_CINEMA_3D] = false;
        VrEngineNative.setWindowTexMatrix(VrEngineNative.SLOT_CINEMA_3D, null, false, 0, 0, false);
        int tagged = CinemaPlayer.detectStereoModeFromName(name);
        // Each new untagged source starts as one frame, never the previous movie's split.
        cinemaStereoMode = tagged < 0 ? VrEngineNative.STEREO_2D : tagged;
        cinemaAutoSize = tagged >= 0 && VrEngineNative.projectionOf(tagged) == VrEngineNative.PROJ_FLAT
                && !CinemaPlayer.explicitSize(name);
        // Resolve the movie's projection before applying its group and then its own overrides.
        boolean restored = HomePrefs.loadPerVideoSettings(this, name, this, true);
        if (!restored) {
            HomePrefs.restoreDisplay(this, true);
            if (!reuseLastPicture) {
                colorPreset = HomePrefs.DEF_COLOR_PRESET;
                colorExposure = HomePrefs.DEF_EXPOSURE;
                colorContrast = HomePrefs.DEF_CONTRAST;
                colorSaturation = HomePrefs.DEF_SATURATION;
                colorGamma = HomePrefs.DEF_GAMMA;
                colorTemp = HomePrefs.DEF_TEMPERATURE;
                colorTint = HomePrefs.DEF_TINT;
            }
            if (cinemaPlayer != null) {
                cinemaPlayer.setVolumeGain(1.0f);
                cinemaPlayer.setVoiceBoostEnabled(false);
            }
            if (tagged < 0) cinemaProbe = new LayoutProbe(true);
        } else {
            cinemaAutoSize = false;
        }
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
        prepareCinemaDisplay(name);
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
        prepareCinemaDisplay(title);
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
        prepareCinemaDisplay(item.name);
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
            CloudAccountConfig account = entry.cloudAccount;
            if (CloudAccountConfig.PROVIDER_GUANGYA.equals(account.provider)) {
                account = CloudAccountConfig.findById(this, account.id);
                if (account == null) {
                    videoNotice("光鸭账号已移除，请在平板重新登录");
                    return;
                }
            }
            openCloudMediaItem(account, entry.lanItem, null);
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
        prepareCinemaDisplay(item.name);
        cinemaLoading = true;
        cinemaOverlayState = VrEngineNative.CINEMA_OVERLAY_BUFFERING;
        extraInfo = "正在缓冲 " + CloudAccountConfig.providerLabel(account.provider) + " · " + item.name + "...";
        if (hudOverlay != null) hudOverlay.showToast("正在缓冲云盘视频: " + item.name);
        notifyStatus();
        Thread t = new Thread(() -> {
            try {
                GuangyaSession.bind(VrHostService.this, account);
                String playUrl = CloudDriveClient.resolvePlayableUrl(lanStreamProxy, account, item);
                String resumeKey = CloudDriveClient.buildResumeKey(account, item);
                LanServerConfig.MediaItem autoSub = LanMediaHub.findMatchingSubtitle(item, siblings);
                // Persist any refreshed accessToken / driveId
                if (!CloudAccountConfig.PROVIDER_GUANGYA.equals(account.provider))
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

    public void setCinemaSwapEyes(boolean swap) {
        cinemaSwapEyes = swap;
        saveSettings(true);
        saveCurrentPerVideoSettings();
    }

    public String cycleCinemaAspectOverride() {
        cinemaAspectOverride = (cinemaAspectOverride + 1) % 5;
        saveSettings(true);
        saveCurrentPerVideoSettings();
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

    private float computeEffectiveCinemaAspect(int[] margins) {
        float base = cinemaPlayer.currentAspect(cinemaStereoMode);
        if (cinemaAspectOverride == 1) base = 16f / 9f;
        else if (cinemaAspectOverride == 2) base = 21f / 9f;
        else if (cinemaAspectOverride == 3) base = 4f / 3f;
        else if (cinemaAspectOverride == 4) base = 9f / 16f;
        base *= VideoTrim.width(margins) / VideoTrim.height(margins);
        if ((videoRotateQ & 1) == 1 && VrEngineNative.projectionOf(cinemaStereoMode) == VrEngineNative.PROJ_FLAT) {
            base = 1.0f / Math.max(0.25f, base);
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
        setCinemaVisible(false);
        phoneWinVisible = true;
        notifyStatus();
    }

    public CinemaPlayer getCinemaPlayer() { return cinemaPlayer; }

    public String start6DofMode() {
        if(control!=null||suspendedForImmersive)return "请在 PULSAR 首页启动追踪";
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
                if (hudOverlay != null) hudOverlay.showToast("尚未投屏，请在平板的「投屏」页开启投屏");
                DebugLogger.logf("CLICK", "DISPATCH monoMs=%d src=%s win=PHONE idle=HINT", dispatchMonoMs, src);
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

    @Override
    public void onDestroy() {
        requested=false;
        suspendedForImmersive=true;
        mainHandler.removeCallbacks(cf20SeekRepeatRunnable);
        mainHandler.removeCallbacks(cinemaSleepChecker);
        mainHandler.removeCallbacks(controlRebindRunnable);
        clearRequestWatchdog();
        clear6DofShortcutTimers();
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
        HomePrefs.saveWindowTransforms(this);
        cinemaPlayer.stop();
        if (lanStreamProxy != null) lanStreamProxy.stop();
        if (pulsarClient != null) pulsarClient.stop();
        if (cf20Driver != null) cf20Driver.stop();
        if (hudOverlay != null) hudOverlay.attachSurface(null);
        usbDriver.stopTracking();
        VrEngineNative.stop6Dof();
        detachRenderSurface();
        if (presentation != null) { presentation.dismiss(); presentation = null; }
        if(control!=null){
            control.send(CANCEL,activeId,0);
            control.close();
            control=null;
        }
        instance = null;
        super.onDestroy();
    }

    // -------------------------------------------------------------------------
    // External CV10 Display Host (3200x1600 @ 90Hz / 70Hz)
    // Prefer TYPE_APPLICATION_OVERLAY on the external Display when overlay
    // permission is granted so third-party TYPE_PRESENTATION windows (e.g.
    // Douyin Live) cannot obscure the VR output; fall back to Presentation.
    // -------------------------------------------------------------------------
    private static SurfaceView createExternalSurfaceView(
            Context ctx, Display.Mode preferredMode, SurfaceHolder.Callback cb) {
        SurfaceView sv = new SurfaceView(ctx);
        // CRITICAL (Y700 ZUI fix): External Display has physical 3200x1600 but logical 3200x1800,
        // causing HWC 0.8889x vertical rescaling blur if SurfaceView uses default logical size!
        // A matching buffer size still requires a check of compositor scaling and physical pixels.
        int physW = preferredMode != null ? preferredMode.getPhysicalWidth() : 3200;
        int physH = preferredMode != null ? preferredMode.getPhysicalHeight() : 1600;
        if (physW > 0 && physH > 0) {
            sv.getHolder().setFixedSize(physW, physH);
        }
        sv.getHolder().addCallback(cb);
        return sv;
    }

    private final class VrDisplayHost implements SurfaceHolder.Callback {
        private final Context outerContext;
        private final Display display;
        private Display.Mode preferredMode;
        private WindowManager overlayWm;
        private android.widget.FrameLayout overlayRoot;
        private SurfaceView overlaySurfaceView;
        private WindowManager.LayoutParams overlayLp;
        private VrPresentation fallbackPresentation;
        private boolean dismissed = false;
        private boolean overlaySurfaceReady = false;
        private final Runnable overlayFallbackRunnable = this::onOverlayFallbackTimeout;

        private void onOverlayFallbackTimeout() {
            if (dismissed || overlaySurfaceReady || overlayRoot == null) return;
            Log.w("PulsarHome", "External TYPE_APPLICATION_OVERLAY did not produce a surface on display "
                + display.getDisplayId() + ", falling back to Presentation");
            DebugLogger.logf("DISPLAY", "External overlay timeout on id=%d, fallback to Presentation",
                display.getDisplayId());
            cleanupOverlay();
            showPresentationFallback();
        }

        VrDisplayHost(Context outerContext, Display display, Display.Mode mode) {
            this.outerContext = outerContext;
            this.display = display;
            this.preferredMode = mode;
        }

        Display getDisplay() {
            return display;
        }

        void show() {
            // Secondary-display TYPE_APPLICATION_OVERLAY with WindowContext is only reliably
            // supported on Android 13+ (API 33+); Android 12 / HarmonyOS 4.2 and earlier require
            // standard Presentation (TYPE_PRESENTATION) to drive external DP displays cleanly.
            if (Build.VERSION.SDK_INT >= 33 && Settings.canDrawOverlays(outerContext)) {
                try {
                    Context winCtx = outerContext.createWindowContext(
                        display, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
                    WindowManager wm = (WindowManager) winCtx.getSystemService(Context.WINDOW_SERVICE);
                    if (wm != null) {
                        android.widget.FrameLayout root = new android.widget.FrameLayout(winCtx);
                        SurfaceView sv = createExternalSurfaceView(winCtx, preferredMode, this);
                        root.addView(sv, new android.widget.FrameLayout.LayoutParams(
                            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                            android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
                        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                            WindowManager.LayoutParams.MATCH_PARENT,
                            WindowManager.LayoutParams.MATCH_PARENT,
                            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                                | WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR
                                | WindowManager.LayoutParams.FLAG_FULLSCREEN
                                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                            PixelFormat.TRANSLUCENT);
                        lp.gravity = Gravity.TOP | Gravity.START;
                        lp.alpha = 1.0f;
                        lp.layoutInDisplayCutoutMode =
                            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                        lp.setFitInsetsTypes(0);
                        if (preferredMode != null) {
                            lp.preferredDisplayModeId = preferredMode.getModeId();
                        }
                        lp.setTitle("PulsarHomeVrDisplay");
                        overlaySurfaceReady = false;
                        wm.addView(root, lp);
                        overlayWm = wm;
                        overlayRoot = root;
                        overlaySurfaceView = sv;
                        overlayLp = lp;
                        mainHandler.removeCallbacks(overlayFallbackRunnable);
                        mainHandler.postDelayed(overlayFallbackRunnable, 800L);
                        Log.i("PulsarHome", "Attached external display id=" + display.getDisplayId()
                            + " via TYPE_APPLICATION_OVERLAY");
                        DebugLogger.logf("DISPLAY", "Attached external display id=%d via TYPE_APPLICATION_OVERLAY",
                            display.getDisplayId());
                        return;
                    }
                } catch (Throwable t) {
                    Log.w("PulsarHome", "External TYPE_APPLICATION_OVERLAY failed, falling back to Presentation", t);
                    DebugLogger.log("DISPLAY", "External TYPE_APPLICATION_OVERLAY failed, fallback: " + t);
                    cleanupOverlay();
                }
            }
            showPresentationFallback();
        }

        private void showPresentationFallback() {
            if (dismissed) return;
            fallbackPresentation = new VrPresentation(outerContext, display, preferredMode);
            fallbackPresentation.show();
            Log.i("PulsarHome", "Attached external display id=" + display.getDisplayId()
                + " via TYPE_PRESENTATION");
        }

        void setPreferredMode(Display.Mode mode) {
            preferredMode = mode;
            if (mode == null) return;
            if (overlayWm != null && overlayRoot != null && overlayLp != null) {
                overlayLp.preferredDisplayModeId = mode.getModeId();
                try {
                    overlayWm.updateViewLayout(overlayRoot, overlayLp);
                } catch (Throwable t) {
                    DebugLogger.log("DISPLAY", "updateViewLayout(preferredDisplayModeId) failed: " + t);
                }
            } else if (fallbackPresentation != null) {
                Window win = fallbackPresentation.getWindow();
                if (win != null) {
                    WindowManager.LayoutParams lp = win.getAttributes();
                    lp.preferredDisplayModeId = mode.getModeId();
                    win.setAttributes(lp);
                }
            }
        }

        void dismiss() {
            dismissed = true;
            mainHandler.removeCallbacks(overlayFallbackRunnable);
            cleanupOverlay();
            if (fallbackPresentation != null) {
                try {
                    fallbackPresentation.dismiss();
                } catch (Throwable ignored) {}
                fallbackPresentation = null;
            }
        }

        private void cleanupOverlay() {
            mainHandler.removeCallbacks(overlayFallbackRunnable);
            if (overlayWm != null && overlayRoot != null) {
                try {
                    overlayWm.removeViewImmediate(overlayRoot);
                } catch (Throwable t) {
                    try {
                        overlayWm.removeView(overlayRoot);
                    } catch (Throwable ignored) {}
                }
            }
            overlayWm = null;
            overlayRoot = null;
            overlaySurfaceView = null;
            overlayLp = null;
            overlaySurfaceReady = false;
        }

        @Override public void surfaceCreated(SurfaceHolder holder) {}

        @Override
        public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            if (overlayRoot != null) {
                Display actual = overlaySurfaceView != null ? overlaySurfaceView.getDisplay() : null;
                if (actual != null && actual.getDisplayId() != display.getDisplayId()) {
                    Log.w("PulsarHome", "Overlay attached to wrong display " + actual.getDisplayId()
                        + " (expected " + display.getDisplayId() + "), falling back to Presentation");
                    cleanupOverlay();
                    showPresentationFallback();
                    return;
                }
                overlaySurfaceReady = true;
                mainHandler.removeCallbacks(overlayFallbackRunnable);
            }
            attachRenderSurface(holder.getSurface(), width, height, display);
        }

        @Override
        public void surfaceDestroyed(SurfaceHolder holder) {
            detachRenderSurface();
        }
    }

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
            setContentView(createExternalSurfaceView(getContext(), preferredMode, this));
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
