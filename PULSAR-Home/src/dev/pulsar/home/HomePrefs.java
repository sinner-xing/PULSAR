package dev.pulsar.home;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Persistent storage for all spatial screen, optical, cinema, and tracking preferences.
 * Automatically restores user calibration across app restarts and supports explicit reset-to-defaults
 * (strictly separated from Recenter, which only re-aligns view orientation).
 */
public final class HomePrefs {
    private static final String PREF_NAME = "pulsar_home_prefs";

    // Factory defaults
    public static final float   DEF_IPD_MM            = 64.0f;
    public static final float   DEF_CENTER_SHIFT      = 0.0f;
    public static final float   DEF_SHARPNESS         = 0.65f;
    public static final boolean DEF_LOCAL_SR          = false;
    public static final int     DEF_UPSCALE_MODE      = VrEngineNative.UPSCALE_FSR1;
    public static final boolean DEF_DISTORTION        = true;
    public static final boolean DEF_STABILIZATION     = true;
    public static final float   DEF_CINEMA_DIM        = 1.0f;
    public static final float   DEF_SCREEN_DIST       = 2.4f;
    public static final float   DEF_SCREEN_WIDTH      = 2.4f;
    public static final float   DEF_SCREEN_CURVE      = 0.35f;
    public static final float   DEF_SCREEN_PITCH      = 0.0f;
    public static final int     DEF_CINEMA_LOCK_MODE  = VrEngineNative.LOCK_SPACE;
    public static final boolean DEF_ROLL_LOCK         = true;
    public static final float   DEF_PREDICT_LEAD_MS   = 20.0f;
    public static final boolean DEF_FORCE_PORTRAIT    = false;
    public static final boolean DEF_PHONE_CROP_169    = true;
    public static final boolean DEF_PHONE_SWAP_EYES   = false;
    public static final boolean DEF_PHONE_THEATER     = false;
    public static final int     DEF_STEREO_MODE       = VrEngineNative.STEREO_2D;
    public static final boolean DEF_SWAP_EYES         = false;
    public static final boolean DEF_REQUIRE_PULSAR    = false;
    public static final boolean DEF_GAZE_MODE         = false;
    public static final int     DEF_CONTROL_MODE      = VrEngineNative.CTRL_6DOF_DUAL;
    public static final String  DEF_CF20_ADDRESS      = "";
    public static final boolean DEF_SCREEN_INTERACT   = false;
    public static final boolean DEF_HZ90              = true;
    public static final String  DEF_PC_HOST           = "192.168.1.100";
    public static final int     DEF_PC_PORT           = 19090;
    public static final String  DEF_CINEMA_URL        = "";

    public float   ipdMm            = DEF_IPD_MM;
    public float   manualCenterShift= DEF_CENTER_SHIFT;
    public float   sharpness        = DEF_SHARPNESS;
    public boolean localSr          = DEF_LOCAL_SR;
    public int     upscaleMode      = DEF_UPSCALE_MODE;
    public boolean hardwareMipmap   = true;
    public boolean enableDistortion = DEF_DISTORTION;
    public boolean stabilization    = DEF_STABILIZATION;
    public float   cinemaDim        = DEF_CINEMA_DIM;
    public float   screenDistance   = DEF_SCREEN_DIST;
    public float   screenWidth      = DEF_SCREEN_WIDTH;
    public float   screenCurvature  = DEF_SCREEN_CURVE;
    public float   screenPitchDeg   = DEF_SCREEN_PITCH;
    public int     cinemaLockMode   = DEF_CINEMA_LOCK_MODE;
    public boolean rollLock         = DEF_ROLL_LOCK;
    public float   predictLeadMs    = DEF_PREDICT_LEAD_MS;
    public boolean forcePortrait    = DEF_FORCE_PORTRAIT;
    public boolean phoneCrop169     = DEF_PHONE_CROP_169;
    public boolean phoneSwapEyes    = DEF_PHONE_SWAP_EYES;
    public boolean phoneTheaterMode = DEF_PHONE_THEATER;
    public int     cinemaStereoMode = DEF_STEREO_MODE;
    public boolean cinemaSwapEyes   = DEF_SWAP_EYES;
    public int     cinemaAspectOverride = 0;
    public boolean cinemaCropLetterbox  = false;
    public boolean cinemaAudioToTablet  = false;
    public boolean requirePulsar    = DEF_REQUIRE_PULSAR;
    public boolean gazeMode         = DEF_GAZE_MODE;
    public int     controlMode      = DEF_CONTROL_MODE;
    public String  cf20Address      = DEF_CF20_ADDRESS;
    public boolean screenInteract   = DEF_SCREEN_INTERACT;
    public boolean hz90Preferred    = DEF_HZ90;
    public String  savedPcHost      = DEF_PC_HOST;
    public int     savedPcPort      = DEF_PC_PORT;
    public String  savedCinemaUrl   = DEF_CINEMA_URL;

    public static HomePrefs load(Context ctx) {
        HomePrefs p = new HomePrefs();
        if (ctx == null) return p;
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        p.ipdMm             = clamp(sp.getFloat("ipdMm", DEF_IPD_MM), 55f, 80f);
        p.manualCenterShift = clamp(sp.getFloat("manualCenterShift", DEF_CENTER_SHIFT), -0.15f, 0.15f);
        p.sharpness         = clamp(sp.getFloat("sharpness", DEF_SHARPNESS), 0.0f, 1.0f);
        p.localSr           = sp.getBoolean("localSr", DEF_LOCAL_SR);
        int legacyUpscale   = p.localSr ? VrEngineNative.UPSCALE_LOCAL_SR : DEF_UPSCALE_MODE;
        if (sp.contains("upscaleModeV2")) {
            p.upscaleMode   = Math.max(0, Math.min(3, sp.getInt("upscaleModeV2", legacyUpscale)));
        } else {
            int rawOld      = sp.getInt("upscaleMode", legacyUpscale);
            if (rawOld == 4) p.upscaleMode = VrEngineNative.UPSCALE_OFF;
            else if (rawOld == 3) p.upscaleMode = VrEngineNative.UPSCALE_FSR1; // legacy MNN removed
            else p.upscaleMode = Math.max(0, Math.min(3, rawOld));
        }
        p.localSr           = (p.upscaleMode == VrEngineNative.UPSCALE_LOCAL_SR);
        p.hardwareMipmap    = sp.getBoolean("hardwareMipmap", true);
        p.enableDistortion  = sp.getBoolean("enableDistortion", DEF_DISTORTION);
        p.stabilization     = sp.getBoolean("stabilization", DEF_STABILIZATION);
        p.cinemaDim         = clamp(sp.getFloat("cinemaDim", DEF_CINEMA_DIM), 0.08f, 1.0f);
        p.screenDistance    = clamp(sp.getFloat("screenDistance", DEF_SCREEN_DIST), 1.2f, 10.0f);
        p.screenWidth       = clamp(sp.getFloat("screenWidth", DEF_SCREEN_WIDTH), 1.2f, 10.0f);
        p.screenCurvature   = clamp(sp.getFloat("screenCurvature", DEF_SCREEN_CURVE), 0.0f, 0.80f);
        p.screenPitchDeg    = clamp(sp.getFloat("screenPitchDeg", DEF_SCREEN_PITCH), -15f, 75f);
        // Migrate legacy boolean followHead -> LOCK_GIMBAL if cinemaLockMode wasn't saved yet
        int legacyLock = sp.getBoolean("followHead", false)
            ? VrEngineNative.LOCK_GIMBAL : DEF_CINEMA_LOCK_MODE;
        int lm = sp.getInt("cinemaLockMode", legacyLock);
        p.cinemaLockMode    = Math.max(0, Math.min(2, lm));
        p.rollLock          = sp.getBoolean("rollLock", DEF_ROLL_LOCK);
        p.predictLeadMs     = clamp(sp.getFloat("predictLeadMs", DEF_PREDICT_LEAD_MS), 0f, 32f);
        p.forcePortrait     = sp.getBoolean("forcePortrait", DEF_FORCE_PORTRAIT);
        p.phoneCrop169      = sp.getBoolean("phoneCrop169", DEF_PHONE_CROP_169);
        p.phoneSwapEyes     = sp.getBoolean("phoneSwapEyes", DEF_PHONE_SWAP_EYES);
        p.phoneTheaterMode  = sp.getBoolean("phoneTheaterMode", DEF_PHONE_THEATER);
        p.cinemaStereoMode  = sp.getInt("cinemaStereoMode", DEF_STEREO_MODE);
        p.cinemaSwapEyes    = sp.getBoolean("cinemaSwapEyes", DEF_SWAP_EYES);
        p.cinemaAspectOverride = Math.max(0, Math.min(4, sp.getInt("cinemaAspectOverride", 0)));
        p.cinemaCropLetterbox  = sp.getBoolean("cinemaCropLetterbox", false);
        p.cinemaAudioToTablet  = sp.getBoolean("cinemaAudioToTablet", false);
        p.requirePulsar     = sp.getBoolean("requirePulsar", DEF_REQUIRE_PULSAR);
        p.gazeMode          = sp.getBoolean("gazeMode", DEF_GAZE_MODE);
        int legacyCtrl      = p.gazeMode ? VrEngineNative.CTRL_GAZE : DEF_CONTROL_MODE;
        p.controlMode       = Math.max(0, Math.min(3, sp.getInt("controlMode", legacyCtrl)));
        p.gazeMode          = (p.controlMode == VrEngineNative.CTRL_GAZE);
        p.cf20Address       = sp.getString("cf20Address", DEF_CF20_ADDRESS);
        if (p.cf20Address == null) p.cf20Address = DEF_CF20_ADDRESS;
        p.screenInteract    = sp.getBoolean("screenInteract", DEF_SCREEN_INTERACT);
        p.hz90Preferred     = sp.getBoolean("hz90Preferred", DEF_HZ90);
        p.savedPcHost       = sp.getString("savedPcHost", DEF_PC_HOST);
        p.savedPcPort       = sp.getInt("savedPcPort", DEF_PC_PORT);
        p.savedCinemaUrl    = sp.getString("savedCinemaUrl", DEF_CINEMA_URL);
        return p;
    }

    static void saveLocalSr(Context ctx, boolean enabled) {
        int mode = enabled ? VrEngineNative.UPSCALE_LOCAL_SR : VrEngineNative.UPSCALE_FSR1;
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean("localSr", enabled)
            .putInt("upscaleMode", mode)
            .putInt("upscaleModeV2", mode)
            .apply();
    }

    static void saveUpscaleMode(Context ctx, int mode) {
        int clamped = Math.max(0, Math.min(3, mode));
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putInt("upscaleMode", clamped)
            .putInt("upscaleModeV2", clamped)
            .putBoolean("localSr", clamped == VrEngineNative.UPSCALE_LOCAL_SR)
            .apply();
    }

    static void saveHardwareMipmap(Context ctx, boolean enabled) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().putBoolean("hardwareMipmap", enabled).apply();
    }

    static void saveScreenInteract(Context ctx, boolean enabled) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().putBoolean("screenInteract", enabled).apply();
    }

    public static boolean isHuaweiGuideDismissed(Context ctx) {
        if (ctx == null) return false;
        return ctx.getApplicationContext()
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean("huaweiGuideDismissed", false);
    }

    public static void setHuaweiGuideDismissed(Context ctx, boolean dismissed) {
        if (ctx == null) return;
        ctx.getApplicationContext()
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean("huaweiGuideDismissed", dismissed)
            .apply();
    }

    public static void saveFromService(Context ctx, VrHostService s) {
        if (ctx == null || s == null) return;
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        sp.edit()
            .putFloat("ipdMm", s.ipdMm)
            .putFloat("manualCenterShift", s.manualCenterShift)
            .putFloat("sharpness", s.sharpness)
            .putBoolean("localSr", s.localSr)
            .putInt("upscaleMode", s.upscaleMode)
            .putInt("upscaleModeV2", s.upscaleMode)
            .putBoolean("hardwareMipmap", s.hardwareMipmap)
            .putBoolean("enableDistortion", s.enableDistortion)
            .putBoolean("stabilization", s.stabilizationEnabled)
            .putFloat("cinemaDim", s.cinemaDim)
            .putFloat("screenDistance", s.screenDistance)
            .putFloat("screenWidth", s.screenWidth)
            .putFloat("screenCurvature", s.screenCurvature)
            .putFloat("screenPitchDeg", s.screenPitchDeg)
            .putInt("cinemaLockMode", s.cinemaLockMode)
            .putBoolean("rollLock", s.rollLock)
            .putFloat("predictLeadMs", s.predictLeadMs)
            .putBoolean("forcePortrait", s.forcePortrait)
            .putBoolean("phoneCrop169", s.phoneCrop169)
            .putBoolean("phoneSwapEyes", s.phoneSwapEyes)
            .putBoolean("phoneTheaterMode", s.phoneTheaterMode)
            .putInt("cinemaStereoMode", s.cinemaStereoMode)
            .putBoolean("cinemaSwapEyes", s.cinemaSwapEyes)
            .putInt("cinemaAspectOverride", s.cinemaAspectOverride)
            .putBoolean("cinemaCropLetterbox", s.cinemaCropLetterbox)
            .putBoolean("cinemaAudioToTablet", s.cinemaAudioToTablet)
            .putBoolean("requirePulsar", s.requirePulsar)
            .putBoolean("gazeMode", s.controlMode == VrEngineNative.CTRL_GAZE)
            .putInt("controlMode", s.controlMode)
            .putString("cf20Address", s.cf20Address == null ? "" : s.cf20Address)
            .putBoolean("screenInteract", s.screenInteract)
            .putBoolean("hz90Preferred", s.hz90Preferred)
            .putString("savedPcHost", s.savedPcHost)
            .putInt("savedPcPort", s.savedPcPort)
            .putString("savedCinemaUrl", s.savedCinemaUrl)
            .apply();
    }

    public static void applyToService(HomePrefs p, VrHostService s) {
        if (p == null || s == null) return;
        s.ipdMm                = p.ipdMm;
        s.manualCenterShift    = p.manualCenterShift;
        s.sharpness            = p.sharpness;
        s.localSr              = p.localSr;
        s.upscaleMode          = p.upscaleMode;
        s.hardwareMipmap       = p.hardwareMipmap;
        s.enableDistortion     = p.enableDistortion;
        s.stabilizationEnabled = p.stabilization;
        s.cinemaDim            = p.cinemaDim;
        s.screenDistance       = p.screenDistance;
        s.screenWidth          = p.screenWidth;
        s.screenCurvature      = p.screenCurvature;
        s.screenPitchDeg       = p.screenPitchDeg;
        s.cinemaLockMode       = p.cinemaLockMode;
        s.rollLock             = p.rollLock;
        s.predictLeadMs        = p.predictLeadMs;
        s.forcePortrait        = p.forcePortrait;
        s.phoneCrop169         = p.phoneCrop169;
        s.phoneSwapEyes        = p.phoneSwapEyes;
        s.phoneTheaterMode     = p.phoneTheaterMode;
        s.cinemaStereoMode     = p.cinemaStereoMode;
        s.cinemaSwapEyes       = p.cinemaSwapEyes;
        s.cinemaAspectOverride = p.cinemaAspectOverride;
        s.cinemaCropLetterbox  = p.cinemaCropLetterbox;
        s.cinemaAudioToTablet  = p.cinemaAudioToTablet;
        s.requirePulsar        = p.requirePulsar;
        s.controlMode          = p.controlMode;
        s.gazeMode             = (p.controlMode == VrEngineNative.CTRL_GAZE);
        s.cf20Address          = p.cf20Address == null ? "" : p.cf20Address;
        s.screenInteract       = p.screenInteract;
        s.hz90Preferred        = p.hz90Preferred;
        s.savedPcHost          = p.savedPcHost;
        s.savedPcPort          = p.savedPcPort;
        s.savedCinemaUrl       = p.savedCinemaUrl;
    }

    public static HomePrefs resetSpatialAndOptics(Context ctx, VrHostService s) {
        HomePrefs def = new HomePrefs();
        if (s != null) {
            // Reset spatial screen & optical settings while keeping PC host / tracking linkage intact
            s.ipdMm                = DEF_IPD_MM;
            s.manualCenterShift    = DEF_CENTER_SHIFT;
            s.sharpness            = DEF_SHARPNESS;
            s.localSr              = DEF_LOCAL_SR;
            s.upscaleMode          = DEF_UPSCALE_MODE;
            s.hardwareMipmap       = true;
            s.enableDistortion     = DEF_DISTORTION;
            s.stabilizationEnabled = DEF_STABILIZATION;
            s.cinemaDim            = DEF_CINEMA_DIM;
            s.screenDistance       = DEF_SCREEN_DIST;
            s.screenWidth          = DEF_SCREEN_WIDTH;
            s.screenCurvature      = DEF_SCREEN_CURVE;
            s.screenPitchDeg       = DEF_SCREEN_PITCH;
            s.cinemaLockMode       = DEF_CINEMA_LOCK_MODE;
            s.rollLock             = DEF_ROLL_LOCK;
            s.predictLeadMs        = DEF_PREDICT_LEAD_MS;
            s.screenInteract       = DEF_SCREEN_INTERACT;
            s.phoneTheaterMode     = DEF_PHONE_THEATER;
            saveFromService(ctx, s);
            return load(ctx);
        }
        if (ctx != null) {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            sp.edit()
                .putFloat("ipdMm", DEF_IPD_MM)
                .putFloat("manualCenterShift", DEF_CENTER_SHIFT)
                .putFloat("sharpness", DEF_SHARPNESS)
                .putBoolean("localSr", DEF_LOCAL_SR)
                .putInt("upscaleMode", DEF_UPSCALE_MODE)
                .putInt("upscaleModeV2", DEF_UPSCALE_MODE)
                .putBoolean("enableDistortion", DEF_DISTORTION)
                .putBoolean("stabilization", DEF_STABILIZATION)
                .putFloat("cinemaDim", DEF_CINEMA_DIM)
                .putFloat("screenDistance", DEF_SCREEN_DIST)
                .putFloat("screenWidth", DEF_SCREEN_WIDTH)
                .putFloat("screenCurvature", DEF_SCREEN_CURVE)
                .putFloat("screenPitchDeg", DEF_SCREEN_PITCH)
                .putInt("cinemaLockMode", DEF_CINEMA_LOCK_MODE)
                .putBoolean("rollLock", DEF_ROLL_LOCK)
                .putFloat("predictLeadMs", DEF_PREDICT_LEAD_MS)
                .putBoolean("screenInteract", DEF_SCREEN_INTERACT)
                .putBoolean("phoneTheaterMode", DEF_PHONE_THEATER)
                .apply();
        }
        return def;
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
