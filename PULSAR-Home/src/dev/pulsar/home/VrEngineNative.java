package dev.pulsar.home;

import android.view.Surface;

public final class VrEngineNative {
    static {
        System.loadLibrary("pulsar_home");
    }

    public static final int SLOT_PHONE_APP  = 0;
    public static final int SLOT_CINEMA_3D  = 1;
    public static final int SLOT_PC_DESKTOP = 2;
    public static final int SLOT_RESERVED   = 3;
    public static final int SLOT_HUD        = 4;
    public static final int MAX_WINDOWS     = 5;

    public static final int STEREO_2D       = 0;
    public static final int STEREO_HALF_SBS = 1;
    public static final int STEREO_FULL_SBS = 2;
    public static final int STEREO_HALF_OU  = 3;
    public static final int STEREO_FULL_OU  = 4;
    public static final int STEREO_VR180    = 5;
    public static final int STEREO_VR360    = 6;
    public static final int STEREO_VR360_OU = 7;

    public static native long create();
    public static native boolean initSurface(Surface surface, int width, int height);
    public static native void releaseSurface();
    public static native int getWindowTexture(int slot);
    public static native void setWindowTexMatrix(int slot, float[] matrix16, boolean hasFrame);
    public static native void configureWindow(
        int slot, boolean visible, float yawDeg, float pitchDeg,
        float distance, float width, float aspect, float curvature,
        int stereoMode, boolean swapEyes, boolean followHead);
    public static native void setWindowUvCrop(int slot, float offX, float offY, float scaleX, float scaleY);
    public static native void setWindowTexSize(int slot, int texW, int texH);
    public static native void setSharpness(float sharpness);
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
    /** Syncs normalized [u0,v0,u1,v1,...] rects of interactive HUD buttons so buttons never trigger window drag. */
    public static native void setHudButtonRects(float[] rects);
    /** Resets 4-corner resize multipliers back to 1.0 (used on factory reset / explicit width change). */
    public static native void resetWindowScales();
    public static native void notifyPointerActivity();
    public static native void endExternalSession();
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
    public static native void feedExternalHand6Dof(int handIdx, boolean valid,
                                                   float qx, float qy, float qz, float qw,
                                                   float px, float py, float pz);
    public static native void setExternalHandStates(int h0State, int h1State);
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
    public static native float[] handleCf20Button(boolean pressed);
    public static native void setCf20StickY(float sy);
    public static native boolean isCf20OnScreenCorner();
    public static native int getTrackingState();
    public static native void feedImu(long ns, float ax, float ay, float az, float gx, float gy, float gz);
    public static native boolean feedCv10Hid(byte[] data, int len);
    public static native float[] getImuDebug();
    public static native int[] consumeRenderStats();
    public static native void recenter();
    public static native void renderFrame(float dtSec);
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

    // 6DoF .82 ARM64 runtime bridge
    public static native String load6DofRuntime(String runtimeDir);
    public static native boolean start6DofSlam(byte[] config10208);
    public static native void push6DofImu(long ns, double headSec,
                                          float ax, float ay, float az,
                                          float gx, float gy, float gz);
    public static native boolean push6DofStereo(long ns, int exposureUs, byte[] left, byte[] right);
    public static native void stop6Dof();
}
