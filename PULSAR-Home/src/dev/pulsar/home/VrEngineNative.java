package dev.pulsar.home;

import android.view.Surface;

public final class VrEngineNative {
    static {
        System.loadLibrary("pulsar_home");
    }

    public static final int SLOT_PHONE_APP  = 0;
    public static final int SLOT_CINEMA_3D  = 1;
    // Slot 2 is unused (reserved to preserve persisted SLOT_HUD=4 window transform keys).
    public static final int SLOT_SUBTITLE   = 3;
    public static final int SLOT_RESERVED   = SLOT_SUBTITLE;
    public static final int SLOT_HUD        = 4;
    public static final int SLOT_PERF       = 5;
    public static final int MAX_WINDOWS     = 6;

    public static final int STEREO_2D              = 0;
    public static final int STEREO_HALF_SBS        = 1;
    public static final int STEREO_FULL_SBS        = 2;
    public static final int STEREO_HALF_OU         = 3;
    public static final int STEREO_FULL_OU         = 4;
    public static final int STEREO_VR180           = 5;  // 180 deg Equirect SBS 3D
    public static final int STEREO_VR360           = 6;  // 360 deg Equirect 2D Mono
    public static final int STEREO_VR360_OU        = 7;  // 360 deg Equirect Over-Under 3D
    public static final int STEREO_VR180_2D        = 8;  // 180 deg Equirect 2D Mono
    public static final int STEREO_VR180_OU        = 9;  // 180 deg Equirect Over-Under 3D
    public static final int STEREO_VR360_SBS       = 10; // 360 deg Equirect SBS 3D
    public static final int STEREO_FISHEYE_180_2D  = 11; // 180 deg Equidistant Fisheye 2D
    public static final int STEREO_FISHEYE_180_SBS = 12; // 180 deg Dual-Fisheye SBS 3D
    public static final int STEREO_FISHEYE_180_OU  = 13; // 180 deg Dual-Fisheye OU 3D
    public static final int STEREO_EAC_360_2D      = 14; // 360 deg YouTube 3x2 EAC 2D
    public static final int STEREO_EAC_360_SBS     = 15; // 360 deg YouTube 3x2 EAC SBS 3D
    public static final int STEREO_EAC_360_OU      = 16; // 360 deg YouTube 3x2 EAC OU 3D
    public static final int STEREO_MAX             = 16;

    // video2webxr-style two-axis projection + stereo layout decomposition
    public static final int PROJ_FLAT        = 0;
    public static final int PROJ_180         = 1;
    public static final int PROJ_FISHEYE_180 = 2;
    public static final int PROJ_360         = 3;
    public static final int PROJ_EAC_360     = 4;

    public static final int LAYOUT_2D  = 0;
    public static final int LAYOUT_SBS = 1;
    public static final int LAYOUT_OU  = 2;

    public static int projectionOf(int stereoMode) {
        if (stereoMode == STEREO_VR180 || stereoMode == STEREO_VR180_2D || stereoMode == STEREO_VR180_OU) {
            return PROJ_180;
        }
        if (stereoMode >= STEREO_FISHEYE_180_2D && stereoMode <= STEREO_FISHEYE_180_OU) {
            return PROJ_FISHEYE_180;
        }
        if (stereoMode == STEREO_VR360 || stereoMode == STEREO_VR360_OU || stereoMode == STEREO_VR360_SBS) {
            return PROJ_360;
        }
        if (stereoMode >= STEREO_EAC_360_2D && stereoMode <= STEREO_EAC_360_OU) {
            return PROJ_EAC_360;
        }
        return PROJ_FLAT;
    }

    public static int layoutOf(int stereoMode) {
        if (stereoMode == STEREO_HALF_SBS || stereoMode == STEREO_FULL_SBS
                || stereoMode == STEREO_VR180 || stereoMode == STEREO_VR360_SBS
                || stereoMode == STEREO_FISHEYE_180_SBS || stereoMode == STEREO_EAC_360_SBS) {
            return LAYOUT_SBS;
        }
        if (stereoMode == STEREO_HALF_OU || stereoMode == STEREO_FULL_OU
                || stereoMode == STEREO_VR180_OU || stereoMode == STEREO_VR360_OU
                || stereoMode == STEREO_FISHEYE_180_OU || stereoMode == STEREO_EAC_360_OU) {
            return LAYOUT_OU;
        }
        return LAYOUT_2D;
    }

    public static boolean isFullAspect3d(int stereoMode) {
        return stereoMode == STEREO_FULL_SBS || stereoMode == STEREO_FULL_OU;
    }

    public static int combineStereoMode(int proj, int layout, boolean fullAspect) {
        if (proj == PROJ_180) {
            if (layout == LAYOUT_SBS) return STEREO_VR180;
            if (layout == LAYOUT_OU)  return STEREO_VR180_OU;
            return STEREO_VR180_2D;
        }
        if (proj == PROJ_FISHEYE_180) {
            if (layout == LAYOUT_SBS) return STEREO_FISHEYE_180_SBS;
            if (layout == LAYOUT_OU)  return STEREO_FISHEYE_180_OU;
            return STEREO_FISHEYE_180_2D;
        }
        if (proj == PROJ_360) {
            if (layout == LAYOUT_SBS) return STEREO_VR360_SBS;
            if (layout == LAYOUT_OU)  return STEREO_VR360_OU;
            return STEREO_VR360;
        }
        if (proj == PROJ_EAC_360) {
            if (layout == LAYOUT_SBS) return STEREO_EAC_360_SBS;
            if (layout == LAYOUT_OU)  return STEREO_EAC_360_OU;
            return STEREO_EAC_360_2D;
        }
        if (layout == LAYOUT_SBS) return fullAspect ? STEREO_FULL_SBS : STEREO_HALF_SBS;
        if (layout == LAYOUT_OU)  return fullAspect ? STEREO_FULL_OU : STEREO_HALF_OU;
        return STEREO_2D;
    }

    public static String stereoShortName(int stereoMode) {
        switch (stereoMode) {
            case STEREO_HALF_SBS:        return "平面·半SBS";
            case STEREO_FULL_SBS:        return "平面·全SBS";
            case STEREO_HALF_OU:         return "平面·半OU";
            case STEREO_FULL_OU:         return "平面·全OU";
            case STEREO_VR180:           return "180°·左右3D";
            case STEREO_VR180_2D:        return "180°·2D";
            case STEREO_VR180_OU:        return "180°·上下3D";
            case STEREO_FISHEYE_180_2D:  return "鱼眼180°·2D";
            case STEREO_FISHEYE_180_SBS: return "鱼眼180°·左右3D";
            case STEREO_FISHEYE_180_OU:  return "鱼眼180°·上下3D";
            case STEREO_VR360:           return "360°·2D";
            case STEREO_VR360_SBS:       return "360°·左右3D";
            case STEREO_VR360_OU:        return "360°·上下3D";
            case STEREO_EAC_360_2D:      return "EAC360°·2D";
            case STEREO_EAC_360_SBS:     return "EAC360°·左右3D";
            case STEREO_EAC_360_OU:      return "EAC360°·上下3D";
            default:                     return "2D";
        }
    }

    public static native long create();
    public static native boolean initSurface(Surface surface, int width, int height, android.content.res.AssetManager assets);
    public static native void releaseSurface();
    public static native int getWindowTexture(int slot);
    public static native int pollTrim(int slot, int epoch, boolean once, float x, float y, float w, float h, int[] edges);
    static native byte[] readStereoProbe(int slot);
    static native String inspectSampling();
    static native boolean drawPanelChart();
    public static native void setWindowTexMatrix(int slot, float[] matrix16, boolean hasFrame,
                                                 long timestamp, int revision, boolean hdr);
    public static native void setVideoEffects(int fi, float fps);
    public static native int videoStatus();
    public static native void configureWindow(
        int slot, boolean visible, float yawDeg, float pitchDeg,
        float distance, float width, float aspect, float curvature, float frameWidth,
        int stereoMode, boolean swapEyes, boolean followHead);
    public static native void setWindowUvCrop(int slot, float offX, float offY, float scaleX, float scaleY, int mode, int[] margins);
    public static native void setWindowTexSize(int slot, int texW, int texH);
    public static final int UPSCALE_FSR1     = 0; // FSR 1.0 (EASU + RCAS)
    public static final int UPSCALE_SGSR1    = 1; // Snapdragon Game Super Resolution 1.0 (1-pass directional)
    public static final int UPSCALE_LOCAL_SR = 2; // LocalSR 24-ReLU subpixel MLP + EASU/RCAS
    public static final int UPSCALE_OFF      = 3; // Raw direct layer (bilinear/RGSS + Mipmap)
    public static final int UPSCALE_AI_SR    = 4; // FSRCNNX 8-0-4-1 CNN (1080p 3D Half-SBS/OU & 2D Cinema AI SR)

    public static String upscaleShortName(int mode) {
        switch (mode) {
            case UPSCALE_SGSR1:    return "SGSR 1.0";
            case UPSCALE_LOCAL_SR: return "局部轻AI";
            case UPSCALE_OFF:      return "关闭";
            case UPSCALE_AI_SR:    return "AI 超分";
            default:               return "FSR 1.0";
        }
    }

    public static native void setSharpness(float sharpness);
    public static native void setLocalSr(boolean enabled);
    public static native void setUpscaleMode(int mode);
    public static native void setSubpixelDirection(int direction); // 0 off, ±1 X, ±2 Y, 3 CV10 (L −X, R +X)
    public static native void setHardwareMipmap(boolean enabled);
    public static native void setOptics(float ipdMm, boolean enableDistort, float cinemaDim,
                                        float centerShift, boolean cv10Rotate);
    public static final int LOCK_SPACE      = 0; // 3DoF Space Hover (nailed to wall)
    public static final int LOCK_GIMBAL     = 1; // RayNeo/XREAL-style slow 2nd-order Smooth Follow
    public static final int LOCK_FIXED_0DOF = 2; // Absolute 0DoF Cinema Lock (zero pixel jitter)

    public static native void setStabilization(boolean enabled);
    public static native void setCinemaLockConfig(int lockMode, boolean rollLock, float predictLeadMs);
    public static native void resetImuToForward();
    public static native void setPointerAngles(float yawDeg, float pitchDeg);
    public static native void setPointerOptions(boolean pureCinemaMode, boolean screenInteractEnabled,
                                                boolean hudCollapsed, float hudActiveMinV);
    public static native void setHudActiveBounds(float u0, float v0, float u1, float v1);
    public static final int CINEMA_OVERLAY_NONE      = 0;
    public static final int CINEMA_OVERLAY_PAUSED    = 1;
    public static final int CINEMA_OVERLAY_BUFFERING = 2;
    /** Cinema-only (SLOT_CINEMA_3D) big-screen center overlay: 0=none, 1=paused play icon, 2=buffering spinner. */
    public static native void setCinemaOverlayState(int state);
    /** Vertical offset (meters) for the independent Cinema-following subtitle layer (SLOT_SUBTITLE). */
    public static native void setSubtitleOffsetMeters(float offsetMeters);
    /** Syncs normalized [u0,v0,u1,v1,...] rects of interactive HUD buttons so buttons never trigger window drag. */
    public static native void setHudButtonRects(float[] rects);
    /** Resets 4-corner resize multipliers back to 1.0 (used on factory reset / explicit width change). */
    public static native void resetWindowScales(int slot);
    /** Resets ray-drag distance offsets back to 0.0 (used on factory reset / explicit distance change). */
    public static native void resetWindowDistanceOffsets(int slot);
    /** Returns [dragWidthScale, dragDistOffset, dragYawDeg, dragPitchDeg] for a SpatialWindow slot. */
    public static native float[] getWindowTransform(int slot);
    /** Restores persisted [dragWidthScale, dragDistOffset, dragYawDeg, dragPitchDeg] for a SpatialWindow slot. */
    public static native void setWindowTransform(int slot, float widthScale, float distOffset, float yawDeg, float pitchDeg);
    public static native void notifyPointerActivity();
    public static native void endExternalSession();
    public static native void resetHandInteraction();
    public static native void endExternalGestureSession();
    public static final int CLICK_NONE  = -1;
    public static final int CLICK_OK    = 0;
    public static final int CLICK_DRAG  = 1;
    public static final int CLICK_EMPTY = 2;
    public static final int CLICK_LOST  = 3;

    public static native boolean setControllerGrab(int handIdx, boolean pressed);
    /**
     * Atomically evaluates per-hand press/release against that exact hand's ray & visible cursor.
     * Returns float[11]: [outcome, slot, u, v, pressSlot, pressU, pressV, visSlot, visU, visV, holdMs].
     */
    public static native float[] handleControllerButton(int handIdx, boolean pressed);
    /** Enables/disables native pre-press, press, drag-start, and per-frame interaction traces. */
    public static native void setInteractionTraceEnabled(boolean enabled);
    /** Drains queued native interaction trace lines (empty when disabled). */
    public static native String[] drainInteractionTraces();
    public static native void setControllerStick(int handIdx, float stickX, float stickY);
    public static native void feedExternalHead6Dof(long ns, float qx, float qy, float qz, float qw,
                                                   float px, float py, float pz);
    public static native void feedExternalHands(int seq,
            int s0, float qx0, float qy0, float qz0, float qw0, float x0, float y0, float z0,
            int s1, float qx1, float qy1, float qz1, float qw1, float x1, float y1, float z1);
    /**
     * Feeds one bare-hand update from PLSH v1 (CTRL_GESTURE mode only).
     * Returns +1/-1 for middle press/release, -2 for cancellation, 2 for back, 3 for recenter, 0 otherwise.
     */
    public static native int feedExternalBareHand(int handIdx, boolean valid, long deviceNs,
                                                  int gestureFlags, float pinchStrength, float confidence,
                                                  float aimOx, float aimOy, float aimOz,
                                                  float aimDx, float aimDy, float aimDz,
                                                  float[] joints63);
    /**
     * Atomically evaluates per-hand bare-hand pinch press/release against that hand's ray & cursor.
     * Returns float[11]: [outcome, slot, u, v, pressSlot, pressU, pressV, visSlot, visU, visV, holdMs].
     */
    public static native float[] handleGesturePinch(int handIdx, boolean pressed);
    public static final int CTRL_GAZE      = 0;
    public static final int CTRL_CF20      = 1;
    public static final int CTRL_GESTURE   = 2;
    public static final int CTRL_6DOF_DUAL = 3;

    public static native void setTargetRefreshHz(float hz);
    public static native void setTrackingOptions(boolean requirePulsar, boolean gazeMode);
    public static native void setControlMode(int mode);
    public static native void feedCf20Pose(float qx, float qy, float qz, float qw);
    public static native void setCf20Disconnected();
    public static native void recenterCf20();
    public static native void requestCf20WakeAlign();
    public static native float[] handleCf20Button(boolean pressed);
    public static native void setCf20StickY(float sy);
    public static native boolean isCf20OnScreenCorner();
    public static native int getTrackingState();
    public static native void feedImu(long ns, float ax, float ay, float az, float gx, float gy, float gz);
    public static native boolean feedCv10Hid(byte[] data, int len);
    public static native float[] getImuDebug();
    public static native int[] consumeRenderStats();
    /** Non-interfering rolling render telemetry snapshot for the in-VR Performance Monitor HUD. */
    public static native int[] consumePerfMonitorStats();
    public static native void recenter(boolean centerScreens);
    public static native int renderFrame(float dtSec, int depthMode, int strength, int position);
    public static native long controllerPacingNs();
    static native float getDepthInset(int slot);
    public static native float[] getHoveredHit();
    /** Returns float[3]: [hovered(1/0), u, v] specifically for the given window slot. */
    public static native float[] getWindowHoveredHit(int slot);

    // Original 6DoF FBX controller model import & rendering verification
    public static native boolean loadControllerMesh(int handIdx, int meshKind, byte[] pvmBytes);
    public static native boolean loadControllerTexture(int handIdx, int width, int height, byte[] rgbaBytes);
    public static native void setControllerModelPreview(boolean enabled, boolean showVirtualHand);
    public static native void setControllerModelTransform(
        int handIdx, boolean calibrated, float unitToMeters,
        float fbxToModelQx, float fbxToModelQy, float fbxToModelQz, float fbxToModelQw,
        float fbxToModelTx, float fbxToModelTy, float fbxToModelTz,
        float aimToModelQx, float aimToModelQy, float aimToModelQz, float aimToModelQw);
    public static native String getControllerModelStatus();

    public static final int DEPTH_INTERP_OFF    = 0;
    public static final int DEPTH_INTERP_MOTION = 1;
    public static final int DEPTH_INTERP_EDGE   = 2;
    public static final int DEPTH_INTERP_BLEND  = 3;

    public static final int DEPTH_FILL_STRETCH  = 0;
    public static final int DEPTH_FILL_LAYERED  = 1;

    public static final int COLOR_ORIGINAL      = 0;
    public static final int COLOR_WARM          = 1;
    public static final int COLOR_COOL          = 2;
    public static final int COLOR_CUSTOM        = 3;

    public static final int VIEW_EYE_BOTH       = 0;
    public static final int VIEW_EYE_LEFT       = 1;
    public static final int VIEW_EYE_RIGHT      = 2;

    public static String depthInterpLabel(int mode) {
        switch (mode) {
            case DEPTH_INTERP_MOTION: return "运动跟随";
            case DEPTH_INTERP_EDGE:   return "轮廓贴边";
            case DEPTH_INTERP_BLEND:  return "融合";
            default:                  return "关闭";
        }
    }

    public static String depthFillLabel(int mode) {
        return mode == DEPTH_FILL_LAYERED ? "分层补洞" : "边缘拉伸";
    }

    public static String colorPresetLabel(int preset) {
        switch (preset) {
            case COLOR_WARM:   return "暖色";
            case COLOR_COOL:   return "冷色";
            case COLOR_CUSTOM: return "自定义";
            default:           return "原色";
        }
    }

    public static String viewEyeLabel(int eye) {
        switch (eye) {
            case VIEW_EYE_LEFT:  return "仅左眼";
            case VIEW_EYE_RIGHT: return "仅右眼";
            default:             return "双眼";
        }
    }

    // Custom 360-deg panorama skybox & 3D glTF (.glb) Home environment renderer
    public static native void clearEnvPanorama();
    public static native boolean setEnvPanorama(int width, int height, byte[] rgbaBytes, float yawOffsetTurns);
    public static native void setEnvPanoYaw(float yawOffsetTurns);
    public static native void setDepthCacheDir(String dir);
    public static native void setDepthConfig(int mode, int strength, int position, int foreground,
                                             boolean flatEdges, boolean steadyEdges, int interpMode, int fillMode);
    public static native void setColorGrade(int preset, float exposure, float contrast, float saturation,
                                            float gamma, float temperature, float tint);
    public static native void setStereoViewing(int viewEye, float offsetX, float offsetY, float sphereZoom,
                                               boolean flipH, boolean flipV, int rotateQuarter);
    public static native void setScreenStyle(float cornerRadius, boolean editLocked, float hudOpacity);
    public static native void setSubtitle3d(float popOutPercent, int eyeMode);
    public static native void clearEnvMesh();
    public static native boolean setEnvMeshTexture(int texIdx, int width, int height, byte[] rgbaBytes);
    public static native boolean addEnvMeshPart(float[] verts8, int[] indices, int texIdx,
                                                float r, float g, float b, float a, boolean unlit);
    public static native void commitEnvMesh(float yOffset);

    // 6DoF .82 ARM64 runtime bridge
    public static native String load6DofRuntime(String runtimeDir);
    public static native boolean start6DofSlam(byte[] config10208);
    public static native void push6DofImu(long ns, double headSec,
                                          float ax, float ay, float az,
                                          float gx, float gy, float gz);
    public static native boolean push6DofStereo(long ns, int exposureUs, byte[] left, byte[] right);
    public static native void stop6Dof();
}
