package dev.pulsar.home;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Persistent storage for all spatial screen, optical, cinema, and tracking preferences.
 * Automatically restores user calibration across app restarts and supports explicit reset-to-defaults
 * (strictly separated from Recenter, which only re-aligns view orientation).
 */
public final class HomePrefs {
    private int[] phoneManualTrim;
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
    public static final float   DEF_SCREEN_ARC        = 20f;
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
    public static final String  DEF_CINEMA_URL        = "";
    // P0/P1/P2 2D->3D & viewing tuning defaults
    public static final int     DEF_DEPTH_MODE        = 0;
    public static final int     DEF_DEPTH_STRENGTH    = 50;
    public static final int     DEF_DEPTH_POSITION    = 0;
    public static final int     DEF_DEPTH_FOREGROUND  = 0;
    public static final boolean DEF_DEPTH_FLAT_EDGES  = true;
    public static final boolean DEF_DEPTH_STEADY_EDGES = true;
    public static final int     DEF_DEPTH_INTERP      = VrEngineNative.DEPTH_INTERP_BLEND;
    public static final int     DEF_DEPTH_FILL        = VrEngineNative.DEPTH_FILL_STRETCH;
    public static final int     DEF_COLOR_PRESET      = VrEngineNative.COLOR_ORIGINAL;
    public static final float   DEF_EXPOSURE          = 0.0f;
    public static final float   DEF_CONTRAST          = 1.0f;
    public static final float   DEF_SATURATION        = 1.0f;
    public static final float   DEF_GAMMA             = 1.0f;
    public static final float   DEF_TEMPERATURE       = 6500.0f;
    public static final float   DEF_TINT              = 0.0f;
    public static final int     DEF_STEREO_VIEW_EYE   = VrEngineNative.VIEW_EYE_BOTH;
    public static final float   DEF_STEREO_OFF_X      = 0.0f;
    public static final float   DEF_STEREO_OFF_Y      = 0.0f;
    public static final float   DEF_SPHERE_ZOOM       = 1.0f;
    public static final boolean DEF_VIDEO_FLIP_H      = false;
    public static final boolean DEF_VIDEO_FLIP_V      = false;
    public static final int     DEF_VIDEO_ROT_Q       = 0;
    public static final float   DEF_SUB_POP_OUT       = 30.0f;
    public static final int     DEF_SUB_EYE_MODE      = VrEngineNative.VIEW_EYE_BOTH;
    public static final float   DEF_CORNER_RADIUS     = 0.022f;
    public static final float   DEF_ENV_YAW_DEG       = 0.0f;
    public static final boolean DEF_EDIT_LOCKED       = false;
    public static final boolean DEF_PER_VIDEO_MEM     = true;
    public static final boolean DEF_REUSE_LAST_PIC    = false;
    public static final int     DEF_HOME_ENV_MODE     = VrHostService.ENV_PROCEDURAL;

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
    public float   cinemaDistance   = DEF_SCREEN_DIST;
    public float   screenWidth      = DEF_SCREEN_WIDTH;
    public float   cinemaWidth      = DEF_SCREEN_WIDTH;
    public float phoneArcDeg = DEF_SCREEN_ARC, cinemaArcDeg = DEF_SCREEN_ARC, theaterArcDeg = DEF_SCREEN_ARC;
    public float phoneFrameWidth, cinemaFrameWidth, theaterFrameWidth;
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
    public boolean cinemaCropLetterbox, phoneAutoTrim;
    public boolean cinemaAudioToTablet  = false;
    public boolean requirePulsar    = DEF_REQUIRE_PULSAR;
    public boolean gazeMode         = DEF_GAZE_MODE;
    public int controllerHands = 3, gestureHands = 3;
    public int     controlMode      = DEF_CONTROL_MODE;
    public String  cf20Address      = DEF_CF20_ADDRESS;
    public boolean screenInteract   = DEF_SCREEN_INTERACT;
    public boolean hz90Preferred    = DEF_HZ90;
    public String  savedCinemaUrl   = DEF_CINEMA_URL;
    public int     depthMode        = DEF_DEPTH_MODE;
    public int     depthStrength    = DEF_DEPTH_STRENGTH;
    public int     depthPosition    = DEF_DEPTH_POSITION;
    public int     depthForeground  = DEF_DEPTH_FOREGROUND;
    public boolean depthFlatEdges   = DEF_DEPTH_FLAT_EDGES;
    public boolean depthSteadyEdges = DEF_DEPTH_STEADY_EDGES;
    public int     depthInterpMode  = DEF_DEPTH_INTERP;
    public int     depthFillMode    = DEF_DEPTH_FILL;
    public int     colorPreset      = DEF_COLOR_PRESET;
    public float   colorExposure    = DEF_EXPOSURE;
    public float   colorContrast    = DEF_CONTRAST;
    public float   colorSaturation  = DEF_SATURATION;
    public float   colorGamma       = DEF_GAMMA;
    public float   colorTemp        = DEF_TEMPERATURE;
    public float   colorTint        = DEF_TINT;
    public int     stereoViewEye    = DEF_STEREO_VIEW_EYE;
    public float   stereoOffsetX    = DEF_STEREO_OFF_X;
    public float   stereoOffsetY    = DEF_STEREO_OFF_Y;
    public float   sphereZoom       = DEF_SPHERE_ZOOM;
    public boolean videoFlipH       = DEF_VIDEO_FLIP_H;
    public boolean videoFlipV       = DEF_VIDEO_FLIP_V;
    public int     videoRotateQ     = DEF_VIDEO_ROT_Q;
    public float   subtitlePopOut   = DEF_SUB_POP_OUT;
    public int     subtitleEyeMode  = DEF_SUB_EYE_MODE;
    public float   screenCornerRad  = DEF_CORNER_RADIUS;
    public float   envYawDeg        = DEF_ENV_YAW_DEG;
    public boolean editLocked       = DEF_EDIT_LOCKED;
    public boolean perVideoMemory   = DEF_PER_VIDEO_MEM;
    public boolean reuseLastPicture = DEF_REUSE_LAST_PIC;
    public int     homeEnvMode      = DEF_HOME_ENV_MODE;
    public String  customEnvPanoName = "";
    public String  customEnvGlbName  = "";

    private static float readArc(SharedPreferences sp, String key, int slot, float width, float distance) {
        if (sp.contains(key)) return sp.getFloat(key, DEF_SCREEN_ARC);
        if (!sp.contains("screenCurvature")) return DEF_SCREEN_ARC;
        float ratio = sp.getFloat("screenCurvature", 0.35f);
        if (ratio < 0.02f) return 0f;
        float w = clamp(width * sp.getFloat("winTf_" + slot + "_scale", 1f), .85f, 32f);
        float d = clamp(distance + sp.getFloat("winTf_" + slot + "_dist", 0f), 1.2f, 24f);
        return (float) Math.toDegrees(Math.min(2.5f, w * Math.max(.05f, ratio) / d));
    }

    static boolean panoramic(int mode) {
        return VrEngineNative.projectionOf(mode) != VrEngineNative.PROJ_FLAT;
    }

    private static String displayKey(boolean cinema, int mode) {
        return (cinema ? "cinema." : "cast.") + (panoramic(mode) ? "vr." : "flat.");
    }

    private static void readDisplay(SharedPreferences sp, HomePrefs p, String key) {
        int legacyLock = key.isEmpty() && sp.getBoolean("followHead", false)
                ? VrEngineNative.LOCK_GIMBAL : DEF_CINEMA_LOCK_MODE;
        p.cinemaDim         = clamp(sp.getFloat(key + "cinemaDim", DEF_CINEMA_DIM), 0.0f, 1.0f);
        p.screenPitchDeg    = clamp(sp.getFloat(key + "screenPitchDeg", DEF_SCREEN_PITCH), -15f, 75f);
        p.cinemaLockMode    = Math.max(0, Math.min(2, sp.getInt(key + "cinemaLockMode", legacyLock)));
        p.rollLock          = sp.getBoolean(key + "rollLock", DEF_ROLL_LOCK);
        p.stereoViewEye     = Math.max(0, Math.min(2, sp.getInt(key + "stereoViewEye", DEF_STEREO_VIEW_EYE)));
        p.stereoOffsetX     = clamp(sp.getFloat(key + "stereoOffsetX", DEF_STEREO_OFF_X), -0.10f, 0.10f);
        p.stereoOffsetY     = clamp(sp.getFloat(key + "stereoOffsetY", DEF_STEREO_OFF_Y), -0.05f, 0.05f);
        p.sphereZoom        = clamp(sp.getFloat(key + "sphereZoom", DEF_SPHERE_ZOOM), 0.50f, 1.50f);
        p.videoFlipH        = sp.getBoolean(key + "videoFlipH", DEF_VIDEO_FLIP_H);
        p.videoFlipV        = sp.getBoolean(key + "videoFlipV", DEF_VIDEO_FLIP_V);
        p.videoRotateQ      = sp.getInt(key + "videoRotateQ", DEF_VIDEO_ROT_Q) & 3;
        p.subtitlePopOut    = clamp(sp.getFloat(key + "subtitlePopOut", DEF_SUB_POP_OUT), 0f, 60f);
        p.subtitleEyeMode   = Math.max(0, Math.min(2, sp.getInt(key + "subtitleEyeMode", DEF_SUB_EYE_MODE)));
        p.screenCornerRad   = clamp(sp.getFloat(key + "screenCornerRad", DEF_CORNER_RADIUS), 0f, 0.12f);
        p.envYawDeg         = clamp(sp.getFloat(key + "envYawDeg", DEF_ENV_YAW_DEG), -180f, 180f);
        p.editLocked        = sp.getBoolean(key + "editLocked", DEF_EDIT_LOCKED);
    }

    private static void writeDisplay(SharedPreferences.Editor ed, VrHostService s, String key, boolean saveView) {
        ed.putFloat(key + "cinemaDim", s.cinemaDim)
            .putFloat(key + "screenPitchDeg", s.screenPitchDeg)
            .putInt(key + "cinemaLockMode", s.cinemaLockMode)
            .putBoolean(key + "rollLock", s.rollLock)
            .putFloat(key + "screenCornerRad", s.screenCornerRad)
            .putFloat(key + "envYawDeg", s.envYawDeg)
            .putBoolean(key + "editLocked", s.editLocked);
        // Opening a remembered movie must not make its overrides the defaults on an unrelated save.
        if (!saveView) return;
        ed.putInt(key + "stereoViewEye", s.stereoViewEye)
            .putFloat(key + "stereoOffsetX", s.stereoOffsetX)
            .putFloat(key + "stereoOffsetY", s.stereoOffsetY)
            .putFloat(key + "sphereZoom", s.sphereZoom)
            .putBoolean(key + "videoFlipH", s.videoFlipH)
            .putBoolean(key + "videoFlipV", s.videoFlipV)
            .putInt(key + "videoRotateQ", s.videoRotateQ)
            .putFloat(key + "subtitlePopOut", s.subtitlePopOut)
            .putInt(key + "subtitleEyeMode", s.subtitleEyeMode);
    }

    private static void applyDisplay(HomePrefs p, VrHostService s) {
        s.cinemaDim            = p.cinemaDim;
        s.screenPitchDeg       = p.screenPitchDeg;
        s.cinemaLockMode       = p.cinemaLockMode;
        s.rollLock             = p.rollLock;
        s.stereoViewEye        = p.stereoViewEye;
        s.stereoOffsetX        = p.stereoOffsetX;
        s.stereoOffsetY        = p.stereoOffsetY;
        s.sphereZoom           = p.sphereZoom;
        s.videoFlipH           = p.videoFlipH;
        s.videoFlipV           = p.videoFlipV;
        s.videoRotateQ         = p.videoRotateQ;
        s.subtitlePopOut       = p.subtitlePopOut;
        s.subtitleEyeMode      = p.subtitleEyeMode;
        s.screenCornerRad      = p.screenCornerRad;
        s.envYawDeg            = p.envYawDeg;
        s.editLocked           = p.editLocked;
    }

    private static void writeSource(SharedPreferences.Editor ed, VrHostService s, String key, boolean cinema) {
        if (cinema) {
            ed.putBoolean(key + "cinemaSwapEyes", s.cinemaSwapEyes)
              .putInt(key + "cinemaAspectOverride", s.cinemaAspectOverride)
              .putBoolean(key + "cinemaCropLetterbox", s.cinemaTrim.automatic);
        } else {
            ed.putBoolean(key + "phoneSwapEyes", s.phoneSwapEyes)
              .putBoolean(key + "phoneCrop169", s.phoneCrop169)
              .putBoolean(key + "phoneAutoTrim", s.phoneTrim.automatic);
        }
    }

    // Seed once from the installed version, before any group can overwrite the shared values.
    static void initializeDisplays(VrHostService s) {
        SharedPreferences sp = s.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        if (sp.contains("cast.flat.cinemaLockMode")) return;
        SharedPreferences.Editor ed = sp.edit();
        for (boolean cinema : new boolean[]{false, true}) {
            for (int mode : new int[]{VrEngineNative.STEREO_2D, VrEngineNative.STEREO_VR180}) {
                String key = displayKey(cinema, mode);
                writeDisplay(ed, s, key, true);
                writeSource(ed, s, key, cinema);
                if (cinema && !sp.contains("cinemaDim") && (panoramic(mode) || s.cinemaFrameWidth < 56f))
                    ed.putFloat(key + "cinemaDim", 0.14f);
            }
        }
        ed.apply();
    }

    static void saveFlatTrim(VrHostService s, boolean phone, int[] margins) {
        String key = displayKey(!phone, VrEngineNative.STEREO_2D) + "margin";
        SharedPreferences.Editor ed = s.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit();
        for (int i = 0; i < 4; i++) {
            if (margins == null) ed.remove(key + i);
            else ed.putInt(key + i, margins[i]);
        }
        ed.apply();
    }

    private static int[] readFlatTrim(SharedPreferences sp, String key) {
        if (!sp.contains(key + "margin0")) return null;
        int[] m = new int[4];
        for (int i = 0; i < 4; i++) m[i] = sp.getInt(key + "margin" + i, -1);
        if (!VideoTrim.valid(m)) throw new IllegalArgumentException("裁切范围无效");
        return m;
    }

    static void restoreDisplay(VrHostService s, boolean cinema) {
        SharedPreferences sp = s.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String key = displayKey(cinema, cinema ? s.cinemaStereoMode : s.phoneStereoMode);
        if (cinema == s.isCinemaVisible()) {
            HomePrefs p = new HomePrefs();
            readDisplay(sp, p, key);
            applyDisplay(p, s);
            VrEngineNative.setEnvPanoYaw(s.envYawDeg / 360f);
        }
        if (cinema) {
            s.cinemaSwapEyes = sp.getBoolean(key + "cinemaSwapEyes", DEF_SWAP_EYES);
            s.cinemaAspectOverride = Math.max(0, Math.min(4, sp.getInt(key + "cinemaAspectOverride", 0)));
            s.cinemaTrim.automatic = sp.getBoolean(key + "cinemaCropLetterbox", false);
            s.cinemaTrim.manual = s.perVideoMemory ? null : readFlatTrim(sp, key);
            s.cinemaTrim.detected = VideoTrim.NONE;
        } else {
            s.phoneSwapEyes = sp.getBoolean(key + "phoneSwapEyes", DEF_PHONE_SWAP_EYES);
            s.phoneCrop169 = sp.getBoolean(key + "phoneCrop169", DEF_PHONE_CROP_169);
            s.phoneTrim.automatic = sp.getBoolean(key + "phoneAutoTrim", false);
            s.phoneTrim.manual = readFlatTrim(sp, key);
            s.phoneTrim.detected = VideoTrim.NONE;
        }
    }

    public static HomePrefs load(Context ctx) {
        HomePrefs p = new HomePrefs();
        if (ctx == null) return p;
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        // The service always starts on the flat cast screen.
        boolean migrated = sp.contains("cast.flat.cinemaLockMode");
        String castKey = migrated ? displayKey(false, VrEngineNative.STEREO_2D) : "";
        readDisplay(sp, p, castKey);
        p.ipdMm             = clamp(sp.getFloat("ipdMm", DEF_IPD_MM), 55f, 80f);
        p.manualCenterShift = clamp(sp.getFloat("manualCenterShift", DEF_CENTER_SHIFT), -0.15f, 0.15f);
        p.sharpness         = clamp(sp.getFloat("sharpness", DEF_SHARPNESS), 0.0f, 1.0f);
        p.localSr           = sp.getBoolean("localSr", DEF_LOCAL_SR);
        int legacyUpscale   = p.localSr ? VrEngineNative.UPSCALE_LOCAL_SR : DEF_UPSCALE_MODE;
        if (sp.contains("upscaleModeV2")) {
            p.upscaleMode   = Math.max(0, Math.min(VrEngineNative.UPSCALE_AI_SR, sp.getInt("upscaleModeV2", legacyUpscale)));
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
        p.screenDistance    = clamp(sp.getFloat("screenDistance", DEF_SCREEN_DIST), 1.2f, VrHostService.MAX_SCREEN_DISTANCE);
        // Convert the old shared controls once, including the old renderer caps.
        p.cinemaDistance = sp.contains("cinemaDistance")
            ? clamp(sp.getFloat("cinemaDistance", DEF_SCREEN_DIST), 1.2f, VrHostService.MAX_SCREEN_DISTANCE)
            : Math.min(10f, p.screenDistance + 0.6f);
        p.screenWidth       = clamp(sp.getFloat("screenWidth", DEF_SCREEN_WIDTH), 1.2f, VrHostService.MAX_SCREEN_WIDTH);
        p.cinemaWidth = sp.contains("cinemaWidth")
            ? clamp(sp.getFloat("cinemaWidth", DEF_SCREEN_WIDTH), 1.2f, VrHostService.MAX_SCREEN_WIDTH)
            : Math.min(12f, p.screenWidth * 1.45f);
        p.phoneArcDeg = readArc(sp, "phoneArcDeg", VrEngineNative.SLOT_PHONE_APP, p.screenWidth, p.screenDistance);
        p.cinemaArcDeg = readArc(sp, "cinemaArcDeg", VrEngineNative.SLOT_CINEMA_3D, p.cinemaWidth, p.cinemaDistance);
        p.theaterArcDeg = readArc(sp, "theaterArcDeg", VrEngineNative.SLOT_PHONE_APP, 8.4f, 7.5f);
        p.phoneFrameWidth = sp.getFloat("phoneFrameWidth", 0f);
        p.cinemaFrameWidth = sp.getFloat("cinemaFrameWidth", 0f);
        p.theaterFrameWidth = sp.getFloat("theaterFrameWidth", 0f);
        p.predictLeadMs     = clamp(sp.getFloat("predictLeadMs", DEF_PREDICT_LEAD_MS), 0f, 32f);
        p.forcePortrait     = sp.getBoolean("forcePortrait", DEF_FORCE_PORTRAIT);
        p.cinemaStereoMode  = sp.getInt("cinemaStereoMode", DEF_STEREO_MODE);
        String cinemaKey = migrated ? displayKey(true, p.cinemaStereoMode) : "";
        p.phoneCrop169      = sp.getBoolean(castKey + "phoneCrop169", DEF_PHONE_CROP_169);
        p.phoneSwapEyes     = sp.getBoolean(castKey + "phoneSwapEyes", DEF_PHONE_SWAP_EYES);
        p.phoneTheaterMode  = sp.getBoolean("phoneTheaterMode", DEF_PHONE_THEATER);
        p.cinemaSwapEyes    = sp.getBoolean(cinemaKey + "cinemaSwapEyes", DEF_SWAP_EYES);
        p.cinemaAspectOverride = Math.max(0, Math.min(4, sp.getInt(cinemaKey + "cinemaAspectOverride", 0)));
        p.phoneAutoTrim = sp.getBoolean(castKey + "phoneAutoTrim", false);
        p.phoneManualTrim = readFlatTrim(sp, castKey);
        p.cinemaCropLetterbox  = sp.getBoolean(cinemaKey + "cinemaCropLetterbox", false);
        p.cinemaAudioToTablet  = sp.getBoolean("cinemaAudioToTablet", false);
        p.requirePulsar     = sp.getBoolean("requirePulsar", DEF_REQUIRE_PULSAR);
        p.gazeMode          = sp.getBoolean("gazeMode", DEF_GAZE_MODE);
        int legacyCtrl      = p.gazeMode ? VrEngineNative.CTRL_GAZE : DEF_CONTROL_MODE;
        p.controllerHands = sp.getInt("controllerHands", 3);
        p.gestureHands = sp.getInt("gestureHands", 3);
        p.controlMode       = Math.max(0, Math.min(3, sp.getInt("controlMode", legacyCtrl)));
        p.gazeMode          = (p.controlMode == VrEngineNative.CTRL_GAZE);
        p.cf20Address       = sp.getString("cf20Address", DEF_CF20_ADDRESS);
        if (p.cf20Address == null) p.cf20Address = DEF_CF20_ADDRESS;
        p.screenInteract    = sp.getBoolean("screenInteract", DEF_SCREEN_INTERACT);
        p.hz90Preferred     = sp.getBoolean("hz90Preferred", DEF_HZ90);
        p.savedCinemaUrl    = sp.getString("savedCinemaUrl", DEF_CINEMA_URL);
        p.depthMode         = Math.max(0, Math.min(2, sp.getInt("depthMode", DEF_DEPTH_MODE)));
        p.depthStrength     = Math.max(0, Math.min(250, sp.getInt("depthStrength", DEF_DEPTH_STRENGTH)));
        p.depthPosition     = Math.max(-100, Math.min(100, sp.getInt("depthPosition", DEF_DEPTH_POSITION)));
        p.depthForeground   = Math.max(-100, Math.min(100, sp.getInt("depthForeground", DEF_DEPTH_FOREGROUND)));
        p.depthFlatEdges    = sp.getBoolean("depthFlatEdges", DEF_DEPTH_FLAT_EDGES);
        p.depthSteadyEdges  = sp.getBoolean("depthSteadyEdges", DEF_DEPTH_STEADY_EDGES);
        p.depthInterpMode   = Math.max(0, Math.min(3, sp.getInt("depthInterpMode", DEF_DEPTH_INTERP)));
        p.depthFillMode     = Math.max(0, Math.min(1, sp.getInt("depthFillMode", DEF_DEPTH_FILL)));
        p.colorPreset       = Math.max(0, Math.min(3, sp.getInt("colorPreset", DEF_COLOR_PRESET)));
        p.colorExposure     = clamp(sp.getFloat("colorExposure", DEF_EXPOSURE), -2.0f, 2.0f);
        p.colorContrast     = clamp(sp.getFloat("colorContrast", DEF_CONTRAST), 0.5f, 1.5f);
        p.colorSaturation   = clamp(sp.getFloat("colorSaturation", DEF_SATURATION), 0.0f, 2.0f);
        p.colorGamma        = clamp(sp.getFloat("colorGamma", DEF_GAMMA), 0.7f, 1.4f);
        p.colorTemp         = clamp(sp.getFloat("colorTemp", DEF_TEMPERATURE), 2700f, 9000f);
        p.colorTint         = clamp(sp.getFloat("colorTint", DEF_TINT), -50f, 50f);
        p.perVideoMemory    = sp.getBoolean("perVideoMemory", DEF_PER_VIDEO_MEM);
        p.reuseLastPicture  = sp.getBoolean("reuseLastPicture", DEF_REUSE_LAST_PIC);
        int rawEnv          = sp.getInt("homeEnvMode", DEF_HOME_ENV_MODE);
        p.homeEnvMode       = (rawEnv == VrHostService.ENV_CUSTOM_PANO || rawEnv == VrHostService.ENV_CUSTOM_GLB)
            ? rawEnv : VrHostService.ENV_PROCEDURAL;
        p.customEnvPanoName = sp.getString("customEnvPanoName", "");
        p.customEnvGlbName  = sp.getString("customEnvGlbName", "");
        if (p.customEnvPanoName == null) p.customEnvPanoName = "";
        if (p.customEnvGlbName == null) p.customEnvGlbName = "";
        if (sp.contains("imuBiasSaved")) {
            sp.edit().remove("imuBiasSaved").remove("imuBiasX").remove("imuBiasY").remove("imuBiasZ").apply();
        }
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
        int clamped = Math.max(0, Math.min(VrEngineNative.UPSCALE_AI_SR, mode));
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

    static void saveFromService(Context ctx, VrHostService s, boolean saveCinemaView) {
        if (ctx == null || s == null) return;
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        SharedPreferences.Editor ed = sp.edit();
        String castKey = displayKey(false, s.phoneStereoMode);
        String cinemaKey = displayKey(true, s.cinemaStereoMode);
        boolean saveView = saveCinemaView || !s.perVideoMemory;
        writeDisplay(ed, s, s.isCinemaVisible() ? cinemaKey : castKey, !s.isCinemaVisible() || saveView);
        writeSource(ed, s, castKey, false);
        if (saveView) writeSource(ed, s, cinemaKey, true);
        ed.putFloat("ipdMm", s.ipdMm)
            .putFloat("manualCenterShift", s.manualCenterShift)
            .putFloat("sharpness", s.sharpness)
            .putBoolean("localSr", s.localSr)
            .putInt("upscaleMode", s.upscaleMode)
            .putInt("upscaleModeV2", s.upscaleMode)
            .putBoolean("hardwareMipmap", s.hardwareMipmap)
            .putBoolean("enableDistortion", s.enableDistortion)
            .putBoolean("stabilization", s.stabilizationEnabled)
            .putFloat("screenDistance", s.screenDistance)
            .putFloat("cinemaDistance", s.cinemaDistance)
            .putFloat("screenWidth", s.screenWidth)
            .putFloat("cinemaWidth", s.cinemaWidth)
            .putFloat("phoneArcDeg", s.phoneArcDeg)
            .putFloat("cinemaArcDeg", s.cinemaArcDeg)
            .putFloat("theaterArcDeg", s.theaterArcDeg)
            .putFloat("phoneFrameWidth", s.phoneFrameWidth)
            .putFloat("cinemaFrameWidth", s.cinemaFrameWidth)
            .putFloat("theaterFrameWidth", s.theaterFrameWidth)
            .putFloat("predictLeadMs", s.predictLeadMs)
            .putBoolean("forcePortrait", s.forcePortrait)
            .putBoolean("phoneTheaterMode", s.phoneTheaterMode)
            .putInt("cinemaStereoMode", s.cinemaStereoMode)
            .putBoolean("cinemaAudioToTablet", s.cinemaAudioToTablet)
            .putBoolean("requirePulsar", s.requirePulsar)
            .putBoolean("gazeMode", s.controlMode == VrEngineNative.CTRL_GAZE)
            .putInt("controllerHands", s.controllerHands)
            .putInt("gestureHands", s.gestureHands)
            .putInt("controlMode", s.controlMode)
            .putString("cf20Address", s.cf20Address == null ? "" : s.cf20Address)
            .putBoolean("screenInteract", s.screenInteract)
            .putBoolean("hz90Preferred", s.hz90Preferred)
            .putString("savedCinemaUrl", s.savedCinemaUrl)
            .putInt("homeEnvMode", s.homeEnvMode)
            .putString("customEnvPanoName", s.customEnvPanoName == null ? "" : s.customEnvPanoName)
            .putString("customEnvGlbName", s.customEnvGlbName == null ? "" : s.customEnvGlbName)
            .putInt("depthMode", s.depthMode)
            .putInt("depthStrength", s.depthStrength)
            .putInt("depthPosition", s.depthPosition)
            .putInt("depthForeground", s.depthForeground)
            .putBoolean("depthFlatEdges", s.depthFlatEdges)
            .putBoolean("depthSteadyEdges", s.depthSteadyEdges)
            .putInt("depthInterpMode", s.depthInterpMode)
            .putInt("depthFillMode", s.depthFillMode)
            .putInt("colorPreset", s.colorPreset)
            .putFloat("colorExposure", s.colorExposure)
            .putFloat("colorContrast", s.colorContrast)
            .putFloat("colorSaturation", s.colorSaturation)
            .putFloat("colorGamma", s.colorGamma)
            .putFloat("colorTemp", s.colorTemp)
            .putFloat("colorTint", s.colorTint)
            .putBoolean("perVideoMemory", s.perVideoMemory)
            .putBoolean("reuseLastPicture", s.reuseLastPicture)
            .apply();
    }

    public static void applyToService(HomePrefs p, VrHostService s) {
        if (p == null || s == null) return;
        applyDisplay(p, s);
        s.ipdMm                = p.ipdMm;
        s.manualCenterShift    = p.manualCenterShift;
        s.sharpness            = p.sharpness;
        s.localSr              = p.localSr;
        s.upscaleMode          = p.upscaleMode;
        s.hardwareMipmap       = p.hardwareMipmap;
        s.enableDistortion     = p.enableDistortion;
        s.stabilizationEnabled = p.stabilization;
        s.screenDistance       = p.screenDistance;
        s.cinemaDistance       = p.cinemaDistance;
        s.screenWidth          = p.screenWidth;
        s.cinemaWidth          = p.cinemaWidth;
        s.phoneArcDeg = p.phoneArcDeg;
        s.cinemaArcDeg = p.cinemaArcDeg;
        s.theaterArcDeg = p.theaterArcDeg;
        s.phoneFrameWidth = p.phoneFrameWidth;
        s.cinemaFrameWidth = p.cinemaFrameWidth;
        s.theaterFrameWidth = p.theaterFrameWidth;
        s.predictLeadMs        = p.predictLeadMs;
        s.forcePortrait        = p.forcePortrait;
        s.phoneCrop169         = p.phoneCrop169;
        s.phoneSwapEyes        = p.phoneSwapEyes;
        s.phoneTheaterMode     = p.phoneTheaterMode;
        s.cinemaStereoMode     = p.cinemaStereoMode;
        s.cinemaSwapEyes       = p.cinemaSwapEyes;
        s.cinemaAspectOverride = p.cinemaAspectOverride;
        s.phoneTrim.automatic = p.phoneAutoTrim;
        s.phoneTrim.manual = p.phoneManualTrim;
        s.cinemaTrim.automatic = p.cinemaCropLetterbox;
        s.cinemaAudioToTablet  = p.cinemaAudioToTablet;
        s.requirePulsar        = p.requirePulsar;
        s.controllerHands = p.controllerHands;
        s.gestureHands = p.gestureHands;
        s.controlMode          = p.controlMode;
        s.gazeMode             = (p.controlMode == VrEngineNative.CTRL_GAZE);
        s.cf20Address          = p.cf20Address == null ? "" : p.cf20Address;
        s.screenInteract       = p.screenInteract;
        s.hz90Preferred        = p.hz90Preferred;
        s.savedCinemaUrl       = p.savedCinemaUrl;
        s.homeEnvMode          = p.homeEnvMode;
        s.customEnvPanoName    = p.customEnvPanoName;
        s.customEnvGlbName     = p.customEnvGlbName;
        s.depthMode            = p.depthMode;
        s.depthStrength        = p.depthStrength;
        s.depthPosition        = p.depthPosition;
        s.depthForeground      = p.depthForeground;
        s.depthFlatEdges       = p.depthFlatEdges;
        s.depthSteadyEdges     = p.depthSteadyEdges;
        s.depthInterpMode      = p.depthInterpMode;
        s.depthFillMode        = p.depthFillMode;
        s.colorPreset          = p.colorPreset;
        s.colorExposure        = p.colorExposure;
        s.colorContrast        = p.colorContrast;
        s.colorSaturation      = p.colorSaturation;
        s.colorGamma           = p.colorGamma;
        s.colorTemp            = p.colorTemp;
        s.colorTint            = p.colorTint;
        s.perVideoMemory       = p.perVideoMemory;
        s.reuseLastPicture     = p.reuseLastPicture;
    }

    private static final String VIDEO_PREF_NAME = "pulsar_per_video_prefs";

    /** Save per-video picture/3D/audio settings keyed by normalized video identifier. */
    public static void savePerVideoSettings(Context ctx, String videoKey, VrHostService s) {
        if (ctx == null || s == null || videoKey == null || videoKey.isEmpty() || !s.perVideoMemory) return;
        try {
            SharedPreferences videos = ctx.getApplicationContext().getSharedPreferences(VIDEO_PREF_NAME, Context.MODE_PRIVATE);
            org.json.JSONObject o = new org.json.JSONObject();
            // The top level keeps the last selected format. Keep at most one other projection.
            String raw = videos.getString(videoKey, null);
            if (raw != null) {
                org.json.JSONObject prior = new org.json.JSONObject(raw);
                Object other = prior.remove("otherView");
                if (panoramic(prior.getInt("stereoMode")) != panoramic(s.cinemaStereoMode)) other = prior;
                if (other != null) o.put("otherView", other);
            }
            o.put("stereoMode", s.cinemaStereoMode);
            o.put("swapEyes", s.cinemaSwapEyes);
            o.put("viewEye", s.stereoViewEye);
            o.put("offX", s.stereoOffsetX);
            o.put("offY", s.stereoOffsetY);
            o.put("sphereZoom", s.sphereZoom);
            o.put("flipH", s.videoFlipH);
            o.put("flipV", s.videoFlipV);
            o.put("rotQ", s.videoRotateQ);
            o.put("aspect", s.cinemaAspectOverride);
            o.put("crop", s.cinemaTrim.automatic);
            int[] margins = panoramic(s.cinemaStereoMode) ? null : s.cinemaTrim.manual;
            if (margins != null) o.put("cropMargins", new org.json.JSONArray(margins));
            o.put("colorPreset", s.colorPreset);
            o.put("exp", s.colorExposure);
            o.put("con", s.colorContrast);
            o.put("sat", s.colorSaturation);
            o.put("gam", s.colorGamma);
            o.put("temp", s.colorTemp);
            o.put("tint", s.colorTint);
            o.put("subPop", s.subtitlePopOut);
            o.put("subEye", s.subtitleEyeMode);
            if (s.getCinemaPlayer() != null) {
                o.put("volGain", s.getCinemaPlayer().getVolumeGain());
                o.put("voiceBoost", s.getCinemaPlayer().isVoiceBoostEnabled());
            }
            videos.edit().putString(videoKey, o.toString()).apply();
        } catch (org.json.JSONException e) {
            android.util.Log.e("PulsarHome", "无法保存影片设置", e);
        }
    }

    /** A manual projection change only restores the matching view, never the previous format or audio. */
    static boolean loadPerVideoSettings(Context ctx, String videoKey, VrHostService s, boolean opening) {
        if (ctx == null || s == null || videoKey == null || videoKey.isEmpty() || !s.perVideoMemory) return false;
        String raw = ctx.getApplicationContext().getSharedPreferences(VIDEO_PREF_NAME, Context.MODE_PRIVATE)
            .getString(videoKey, null);
        if (raw == null || raw.isEmpty()) return false;
        try {
            org.json.JSONObject o = new org.json.JSONObject(raw);
            if (opening) {
                s.cinemaStereoMode = o.getInt("stereoMode");
                restoreDisplay(s, true);
            } else if (panoramic(o.getInt("stereoMode")) != panoramic(s.cinemaStereoMode)) {
                if (!o.has("otherView")) return false;
                o = o.getJSONObject("otherView");
            }
            if (o.has("swapEyes")) s.cinemaSwapEyes = o.optBoolean("swapEyes", s.cinemaSwapEyes);
            s.stereoViewEye = Math.max(0, Math.min(2, o.optInt("viewEye", DEF_STEREO_VIEW_EYE)));
            s.stereoOffsetX = clamp((float) o.optDouble("offX", DEF_STEREO_OFF_X), -0.10f, 0.10f);
            s.stereoOffsetY = clamp((float) o.optDouble("offY", DEF_STEREO_OFF_Y), -0.05f, 0.05f);
            s.sphereZoom = clamp((float) o.optDouble("sphereZoom", DEF_SPHERE_ZOOM), 0.50f, 1.50f);
            s.videoFlipH = o.optBoolean("flipH", DEF_VIDEO_FLIP_H);
            s.videoFlipV = o.optBoolean("flipV", DEF_VIDEO_FLIP_V);
            s.videoRotateQ = o.optInt("rotQ", DEF_VIDEO_ROT_Q) & 3;
            s.cinemaAspectOverride = Math.max(0, Math.min(4, o.optInt("aspect", 0)));
            s.cinemaTrim.automatic = o.optBoolean("crop", false);
            if (!panoramic(s.cinemaStereoMode) && o.has("cropMargins")) {
                org.json.JSONArray a = o.getJSONArray("cropMargins");
                int[] m = {a.getInt(0),a.getInt(1),a.getInt(2),a.getInt(3)};
                if (!VideoTrim.valid(m)) throw new IllegalArgumentException("裁切范围无效");
                s.cinemaTrim.manual = m;
            }
            s.subtitlePopOut = clamp((float) o.optDouble("subPop", DEF_SUB_POP_OUT), 0f, 60f);
            s.subtitleEyeMode = Math.max(0, Math.min(2, o.optInt("subEye", DEF_SUB_EYE_MODE)));
            if (!opening) return true;
            s.colorPreset = Math.max(0, Math.min(3, o.optInt("colorPreset", DEF_COLOR_PRESET)));
            s.colorExposure = clamp((float) o.optDouble("exp", DEF_EXPOSURE), -2.0f, 2.0f);
            s.colorContrast = clamp((float) o.optDouble("con", DEF_CONTRAST), 0.5f, 1.5f);
            s.colorSaturation = clamp((float) o.optDouble("sat", DEF_SATURATION), 0.0f, 2.0f);
            s.colorGamma = clamp((float) o.optDouble("gam", DEF_GAMMA), 0.7f, 1.4f);
            s.colorTemp = clamp((float) o.optDouble("temp", DEF_TEMPERATURE), 2700f, 9000f);
            s.colorTint = clamp((float) o.optDouble("tint", DEF_TINT), -50f, 50f);
            if (s.getCinemaPlayer() != null) {
                s.getCinemaPlayer().setVolumeGain((float) o.optDouble("volGain", 1.0));
                s.getCinemaPlayer().setVoiceBoostEnabled(o.optBoolean("voiceBoost", false));
            }
            return true;
        } catch (org.json.JSONException | IllegalArgumentException e) {
            android.util.Log.e("PulsarHome", "无法读取影片设置", e);
            return false;
        }
    }

    public static void clearPerVideoSettings(Context ctx, String videoKey) {
        if (ctx == null) return;
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(VIDEO_PREF_NAME, Context.MODE_PRIVATE);
        if (videoKey == null || videoKey.isEmpty()) sp.edit().clear().apply();
        else sp.edit().remove(videoKey).apply();
    }

    private static final int[] PERSISTED_WIN_SLOTS = {
        VrEngineNative.SLOT_PHONE_APP,
        VrEngineNative.SLOT_CINEMA_3D,
        VrEngineNative.SLOT_HUD
    };

    public static void saveWindowTransforms(Context ctx) {
        if (ctx == null) return;
        SharedPreferences.Editor ed = ctx.getApplicationContext()
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit();
        for (int slot : PERSISTED_WIN_SLOTS) {
            try {
                float[] tf = VrEngineNative.getWindowTransform(slot);
                if (tf != null && tf.length >= 4) {
                    ed.putFloat("winTf_" + slot + "_scale", tf[0]);
                    ed.putFloat("winTf_" + slot + "_dist",  tf[1]);
                    ed.putFloat("winTf_" + slot + "_yaw",   tf[2]);
                    ed.putFloat("winTf_" + slot + "_pitch", tf[3]);
                }
            } catch (Throwable ignored) {}
        }
        ed.apply();
    }

    public static void restoreWindowTransforms(Context ctx) {
        if (ctx == null) return;
        SharedPreferences sp = ctx.getApplicationContext()
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        for (int slot : PERSISTED_WIN_SLOTS) {
            if (!sp.contains("winTf_" + slot + "_scale")) continue;
            float sc = sp.getFloat("winTf_" + slot + "_scale", 1.0f);
            float di = sp.getFloat("winTf_" + slot + "_dist", 0.0f);
            // Always start centered straight ahead (yaw=0, pitch=0) while keeping the user's saved size & distance.
            try {
                VrEngineNative.setWindowTransform(slot, sc, di, 0.0f, 0.0f);
            } catch (Throwable ignored) {}
        }
    }

    public static void clearWindowTransforms(Context ctx) {
        if (ctx == null) return;
        SharedPreferences.Editor ed = ctx.getApplicationContext()
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit();
        for (int slot : PERSISTED_WIN_SLOTS) {
            ed.remove("winTf_" + slot + "_scale");
            ed.remove("winTf_" + slot + "_dist");
            ed.remove("winTf_" + slot + "_yaw");
            ed.remove("winTf_" + slot + "_pitch");
        }
        ed.apply();
    }

    public static HomePrefs resetSpatialAndOptics(Context ctx, VrHostService s) {
        clearWindowTransforms(ctx);
        if (ctx != null) {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            SharedPreferences.Editor ed = sp.edit();
            for (boolean cinema : new boolean[]{false, true}) {
                for (int mode : new int[]{VrEngineNative.STEREO_2D, VrEngineNative.STEREO_VR180}) {
                    String key = displayKey(cinema, mode);
                    for (String name : new String[]{"cinemaDim", "screenPitchDeg", "rollLock", "stereoViewEye",
                            "stereoOffsetX", "stereoOffsetY", "sphereZoom", "videoFlipH", "videoFlipV", "videoRotateQ",
                            "subtitlePopOut", "subtitleEyeMode", "screenCornerRad", "envYawDeg", "editLocked"})
                        ed.remove(key + name);
                    ed.putInt(key + "cinemaLockMode", DEF_CINEMA_LOCK_MODE);
                }
            }
            ed.apply();
        }
        HomePrefs def = new HomePrefs();
        if (s != null) {
            // Reset spatial screen & optical settings while keeping PC host / tracking linkage intact
            s.ipdMm                = DEF_IPD_MM;
            s.manualCenterShift    = DEF_CENTER_SHIFT;
            s.sharpness            = DEF_SHARPNESS;
            s.localSr              = DEF_LOCAL_SR;
            s.upscaleMode          = DEF_UPSCALE_MODE;
            if (s.getCinemaPlayer() != null) {
                s.getCinemaPlayer().setAiDebandEnabled(DEF_UPSCALE_MODE == VrEngineNative.UPSCALE_AI_SR);
            }
            s.hardwareMipmap       = true;
            s.enableDistortion     = DEF_DISTORTION;
            s.stabilizationEnabled = DEF_STABILIZATION;
            s.screenDistance       = DEF_SCREEN_DIST;
            s.cinemaDistance       = DEF_SCREEN_DIST;
            s.screenWidth          = DEF_SCREEN_WIDTH;
            s.cinemaWidth          = DEF_SCREEN_WIDTH;
            s.phoneArcDeg = s.cinemaArcDeg = s.theaterArcDeg = DEF_SCREEN_ARC;
            s.phoneFrameWidth = s.cinemaFrameWidth = s.theaterFrameWidth = 0f;
            s.predictLeadMs        = DEF_PREDICT_LEAD_MS;
            s.screenInteract       = DEF_SCREEN_INTERACT;
            s.phoneTheaterMode     = DEF_PHONE_THEATER;
            s.depthStrength        = DEF_DEPTH_STRENGTH;
            s.depthPosition        = DEF_DEPTH_POSITION;
            s.depthForeground      = DEF_DEPTH_FOREGROUND;
            s.depthFlatEdges       = DEF_DEPTH_FLAT_EDGES;
            s.depthSteadyEdges     = DEF_DEPTH_STEADY_EDGES;
            s.depthInterpMode      = DEF_DEPTH_INTERP;
            s.depthFillMode        = DEF_DEPTH_FILL;
            s.colorPreset          = DEF_COLOR_PRESET;
            s.colorExposure        = DEF_EXPOSURE;
            s.colorContrast        = DEF_CONTRAST;
            s.colorSaturation      = DEF_SATURATION;
            s.colorGamma           = DEF_GAMMA;
            s.colorTemp            = DEF_TEMPERATURE;
            s.colorTint            = DEF_TINT;
            applyDisplay(def, s);
            VrEngineNative.setEnvPanoYaw(s.envYawDeg / 360f);
            saveFromService(ctx, s, true);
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
                .putFloat("cinemaDistance", DEF_SCREEN_DIST)
                .putFloat("screenWidth", DEF_SCREEN_WIDTH)
                .putFloat("cinemaWidth", DEF_SCREEN_WIDTH)
                .remove("screenCurvature")
                .remove("phoneArcDeg")
                .remove("cinemaArcDeg")
                .remove("theaterArcDeg")
                .remove("phoneFrameWidth")
                .remove("cinemaFrameWidth")
                .remove("theaterFrameWidth")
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
