package dev.pulsar.home;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioRouting;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.media.audiofx.BassBoost;
import android.media.audiofx.Equalizer;
import android.media.audiofx.PresetReverb;
import android.media.audiofx.Virtualizer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Dual-backend VR 3D Cinema Player outputting directly to SpatialWindow[1] SurfaceTexture:
 * - Primary backend: libmpv (FFmpeg + MediaCodec/SW fallback + DTS/TrueHD/AC3 + HDR tone-mapping
 *   + audio/sub delay + libass/PGS subtitles + Blu-ray ISO)
 * - Automatic fallback backend: Android MediaPlayer (zero-dependency hardware decode + AudioFX EQ)
 *
 * Tier 1 + Tier 2 features:
 * - Playback speed (0.5x ~ 3.0x), audio EQ presets, subtitle encoding auto-detect (.srt/.ass/.ssa/.vtt),
 *   subtitle delay/bilingual filter/size/color/height, Bluetooth audio delay, HDR tone-mapping,
 *   hwdec/swdec live toggle, track cycling, resume persistence, and media info inspection.
 */
public final class CinemaPlayer {
    private static final String TAG = "PulsarCinema";
    private static final String RESUME_PREFS = "pulsar_cinema_resume";
    private static final String CINEMA_PREFS = "pulsar_cinema_prefs";

    public static final int BACKEND_MPV         = 0;
    public static final int BACKEND_MEDIAPLAYER = 1;

    public static final int HWDEC_AUTO = 0; // zero-copy mediacodec -> mediacodec-copy -> FFmpeg SW
    public static final int HWDEC_SW   = 1; // pure FFmpeg software decode
    private static final String MPV_HWDEC_AUTO = "mediacodec,mediacodec-copy";

    public static final int EQ_STANDARD      = 0;
    public static final int EQ_CINEMA_BASS   = 1;
    public static final int EQ_VOICE_CLEAR   = 2;
    public static final int EQ_HALL_SURROUND = 3;
    public static final int EQ_SOFT_NIGHT    = 4;
    public static final String[] EQ_NAMES = { "标准", "影院低音", "人声清晰", "大厅环绕", "夜间柔和" };

    public static final int HDR_BT2390 = 0;
    public static final int HDR_HABLE  = 1;
    public static final int HDR_MOBIUS = 2;
    public static final int HDR_CLIP   = 3;
    public static final String[] HDR_NAMES = { "自动(BT.2390)", "电影(Hable)", "柔和(Mobius)", "关闭(Clip)" };
    private static final String[] HDR_MPV_VALUES = { "bt.2390", "hable", "mobius", "clip" };

    public static final float[] SPEED_PRESETS = { 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 2.5f, 3.0f };
    public static final float[] SUB_SCALE_PRESETS = { 0.8f, 1.0f, 1.25f, 1.5f };
    public static final int[] SUB_BG_ALPHA_PRESETS = { 0x00, 0x66, 0xB8, 0xE6 };
    public static final String[] SUB_BG_ALPHA_NAMES = { "透明 0%", "轻柔 40%", "标准 72%", "深黑 90%" };

    public interface Callback {
        void onVideoAspect(float aspect);
        void onState(String msg);
        default void onCompleted() {}
    }

    private static final class AudioTrackEntry {
        final int trackIndex; // MediaPlayer trackIndex or mpv aid
        final String label;
        AudioTrackEntry(int trackIndex, String label) {
            this.trackIndex = trackIndex;
            this.label = label;
        }
    }

    private static final class SubTrackEntry {
        final int sid; // mpv sid
        final String label;
        SubTrackEntry(int sid, String label) {
            this.sid = sid;
            this.label = label;
        }
    }

    private final Context ctx;
    private MediaPlayer player;
    private long mpvHandle = 0L;
    private volatile boolean usingMpv = false;
    private volatile int preferredBackend = BACKEND_MPV;
    private volatile int hwdecMode = HWDEC_AUTO;
    private volatile int hdrToneMapMode = HDR_BT2390;
    private volatile int eqPreset = EQ_STANDARD;
    volatile int videoRevision;
    volatile float containerFps;
    volatile boolean videoHdr;
    private volatile float playbackSpeed = 1.0f;
    private volatile float volumeGain = 1.0f; // 0.2x .. 3.0x per-video gain (independent of system volume)
    private volatile boolean voiceBoost = false; // Quiet dialogue boost (dynaudnorm)
    private volatile int audioDelayMs = 0;
    private volatile boolean loopSingle = false;
    private volatile boolean aiDebandEnabled = false;

    // Android AudioFX attached to MediaPlayer fallback
    private Equalizer fxEqualizer;
    private BassBoost fxBassBoost;
    private Virtualizer fxVirtualizer;
    private PresetReverb fxReverb;

    private volatile boolean prepared;
    private volatile boolean mediaPlayerBuffering;
    private volatile int videoW = 1920, videoH = 1080;
    private volatile int cachedDurationMs = 0;
    private String currentMediaKey = null;
    private long lastResumeSaveMs = 0;
    private volatile Callback activeCallback;
    private volatile int activeStereoMode = VrEngineNative.STEREO_2D;

    private final List<AudioTrackEntry> audioTracks = new ArrayList<>();
    private int currentAudioPos = 0;
    private final List<SubTrackEntry> mpvSubTracks = new ArrayList<>();
    private int currentMpvSubPos = -1;

    private final List<CinemaSubtitleHelper.SubCue> externalSubs = new ArrayList<>();
    private volatile String activeSubtitleLabel = "";
    private volatile String embeddedSubText = "";
    private volatile boolean subtitlesEnabled = true;
    private volatile int subtitleDelayMs = 0;
    private volatile int subtitleBilingualMode = CinemaSubtitleHelper.BILINGUAL_ALL;
    private volatile int subtitleSizeIdx = 1; // 1.0x
    private volatile int subtitleColorIdx = 0; // white
    private volatile int subtitleBgAlphaIdx = 2; // 72% standard translucent pill
    private static final int MIN_SUBTITLE_OFFSET_Y = -200, MAX_SUBTITLE_OFFSET_Y = 80;
    private volatile int subtitleOffsetY = 0;

    private volatile AudioDeviceInfo preferredAudioDevice = null;
    private volatile AudioDeviceInfo actualRoutedDevice = null;
    private final AudioRouting.OnRoutingChangedListener routingChangedListener = router -> {
        try {
            actualRoutedDevice = router.getRoutedDevice();
        } catch (Throwable ignored) {}
    };

    public CinemaPlayer(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        loadCinemaPrefs();
    }

    private void loadCinemaPrefs() {
        try {
            SharedPreferences sp = ctx.getSharedPreferences(CINEMA_PREFS, Context.MODE_PRIVATE);
            preferredBackend = (sp.getInt("preferredBackend", BACKEND_MPV) == BACKEND_MEDIAPLAYER)
                ? BACKEND_MEDIAPLAYER : BACKEND_MPV;
            hwdecMode = (sp.getInt("hwdecMode", HWDEC_AUTO) == HWDEC_SW) ? HWDEC_SW : HWDEC_AUTO;
            hdrToneMapMode = Math.max(0, Math.min(HDR_NAMES.length - 1, sp.getInt("hdrToneMapMode", HDR_BT2390)));
            eqPreset = Math.max(0, Math.min(EQ_NAMES.length - 1, sp.getInt("eqPreset", EQ_STANDARD)));
            playbackSpeed = Math.max(0.25f, Math.min(4.0f, sp.getFloat("playbackSpeed", 1.0f)));
            volumeGain = Math.max(0.2f, Math.min(3.0f, sp.getFloat("volumeGain", 1.0f)));
            voiceBoost = sp.getBoolean("voiceBoost", false);
            audioDelayMs = Math.max(-5000, Math.min(5000, sp.getInt("audioDelayMs", 0)));
            subtitlesEnabled = sp.getBoolean("subtitlesEnabled", true);
            subtitleDelayMs = Math.max(-30_000, Math.min(30_000, sp.getInt("subtitleDelayMs", 0)));
            subtitleBilingualMode = Math.max(0, Math.min(2, sp.getInt("subtitleBilingualMode", CinemaSubtitleHelper.BILINGUAL_ALL)));
            subtitleSizeIdx = Math.max(0, Math.min(SUB_SCALE_PRESETS.length - 1, sp.getInt("subtitleSizeIdx", 1)));
            subtitleColorIdx = Math.max(0, Math.min(CinemaSubtitleHelper.COLOR_PRESETS.length - 1, sp.getInt("subtitleColorIdx", 0)));
            subtitleBgAlphaIdx = Math.max(0, Math.min(SUB_BG_ALPHA_PRESETS.length - 1, sp.getInt("subtitleBgAlphaIdx", 2)));
            subtitleOffsetY = Math.max(MIN_SUBTITLE_OFFSET_Y,
                    Math.min(MAX_SUBTITLE_OFFSET_Y, sp.getInt("subtitleOffsetY", 0)));
        } catch (Throwable ignored) {}
    }

    private void saveCinemaPrefs() {
        try {
            ctx.getSharedPreferences(CINEMA_PREFS, Context.MODE_PRIVATE).edit()
                .putInt("preferredBackend", preferredBackend)
                .putInt("hwdecMode", hwdecMode)
                .putInt("hdrToneMapMode", hdrToneMapMode)
                .putInt("eqPreset", eqPreset)
                .putFloat("playbackSpeed", playbackSpeed)
                .putFloat("volumeGain", volumeGain)
                .putBoolean("voiceBoost", voiceBoost)
                .putInt("audioDelayMs", audioDelayMs)
                .putBoolean("subtitlesEnabled", subtitlesEnabled)
                .putInt("subtitleDelayMs", subtitleDelayMs)
                .putInt("subtitleBilingualMode", subtitleBilingualMode)
                .putInt("subtitleSizeIdx", subtitleSizeIdx)
                .putInt("subtitleColorIdx", subtitleColorIdx)
                .putInt("subtitleBgAlphaIdx", subtitleBgAlphaIdx)
                .putInt("subtitleOffsetY", subtitleOffsetY)
                .apply();
        } catch (Throwable ignored) {}
    }

    // =========================================================================
    // Backend & Tier 1 / Tier 2 Parameter Controls
    // =========================================================================

    public boolean isMpvAvailable() {
        return MpvNative.isAvailable();
    }

    public boolean isUsingMpv() {
        return usingMpv && mpvHandle != 0L;
    }

    public int getPreferredBackend() {
        return preferredBackend;
    }

    public void setPreferredBackend(int backend) {
        this.preferredBackend = (backend == BACKEND_MEDIAPLAYER) ? BACKEND_MEDIAPLAYER : BACKEND_MPV;
        saveCinemaPrefs();
    }

    public String getBackendLabel() {
        if (isUsingMpv()) return "libmpv (" + (hwdecMode == HWDEC_SW ? "软解" : "硬解/自动") + ")";
        if (player != null) return "系统硬解 (MediaPlayer)";
        return (preferredBackend == BACKEND_MPV && MpvNative.isAvailable()) ? "libmpv 就绪" : "系统硬解就绪";
    }

    public synchronized void setAiDebandEnabled(boolean enabled) {
        this.aiDebandEnabled = enabled;
        if (isUsingMpv()) {
            applyMpvDebandLocked(mpvHandle);
        }
    }

    private void applyMpvDebandLocked(long handle) {
        if (handle == 0L) return;
        if (aiDebandEnabled) {
            MpvNative.setString(handle, "deband", "yes");
            MpvNative.setString(handle, "deband-iterations", "2");
            MpvNative.setString(handle, "deband-threshold", "32");
            MpvNative.setString(handle, "deband-range", "16");
            MpvNative.setString(handle, "deband-grain", "8");
        } else {
            MpvNative.setString(handle, "deband", "no");
        }
    }

    public synchronized void setLoopSingle(boolean loop) {
        this.loopSingle = loop;
        if (isUsingMpv()) {
            MpvNative.setString(mpvHandle, "loop-file", loop ? "inf" : "no");
        } else if (player != null) {
            try { player.setLooping(loop); } catch (Throwable ignored) {}
        }
    }

    public float getPlaybackSpeed() { return playbackSpeed; }

    public synchronized float cyclePlaybackSpeed() {
        int nextIdx = 2; // 1.0x
        for (int i = 0; i < SPEED_PRESETS.length; i++) {
            if (Math.abs(SPEED_PRESETS[i] - playbackSpeed) < 0.05f) {
                nextIdx = (i + 1) % SPEED_PRESETS.length;
                break;
            }
        }
        setPlaybackSpeed(SPEED_PRESETS[nextIdx]);
        return playbackSpeed;
    }

    public synchronized boolean setPlaybackSpeed(float speed) {
        float clamped = Math.max(0.25f, Math.min(4.0f, speed));
        this.playbackSpeed = clamped;
        saveCinemaPrefs();
        if (isUsingMpv()) {
            MpvNative.setDouble(mpvHandle, "speed", clamped);
            return true;
        }
        if (player != null && prepared) {
            try {
                boolean wasPlaying = player.isPlaying();
                PlaybackParams pp = player.getPlaybackParams();
                pp.setSpeed(clamped);
                player.setPlaybackParams(pp);
                if (!wasPlaying && player.isPlaying()) player.pause();
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "MediaPlayer setSpeed(" + clamped + ") failed: " + t.getMessage());
                return false;
            }
        }
        return true;
    }

    public int getEqPreset() { return eqPreset; }

    public synchronized int cycleEqPreset() {
        setEqPreset((eqPreset + 1) % EQ_NAMES.length);
        return eqPreset;
    }

    public synchronized void setEqPreset(int preset) {
        this.eqPreset = ((preset % EQ_NAMES.length) + EQ_NAMES.length) % EQ_NAMES.length;
        saveCinemaPrefs();
        if (isUsingMpv()) {
            applyMpvEqLocked();
        } else if (player != null && prepared) {
            applyMediaPlayerEqLocked(player.getAudioSessionId());
        }
    }

    public String getEqPresetName() {
        return EQ_NAMES[Math.max(0, Math.min(eqPreset, EQ_NAMES.length - 1))];
    }

    public String getCurrentMediaKey() { return currentMediaKey; }

    public float getVolumeGain() { return volumeGain; }

    public synchronized float setVolumeGain(float gain) {
        this.volumeGain = Math.max(0.2f, Math.min(3.0f, gain));
        saveCinemaPrefs();
        if (isUsingMpv()) {
            MpvNative.setDouble(mpvHandle, "volume", this.volumeGain * 100.0);
        } else if (player != null) {
            float v = Math.min(1.0f, this.volumeGain);
            try { player.setVolume(v, v); } catch (Throwable ignored) {}
        }
        return this.volumeGain;
    }

    public synchronized float cycleVolumeGain() {
        float[] steps = {0.5f, 1.0f, 1.5f, 2.0f, 2.5f, 3.0f};
        int next = 1;
        for (int i = 0; i < steps.length; i++) {
            if (Math.abs(steps[i] - volumeGain) < 0.12f) {
                next = (i + 1) % steps.length;
                break;
            }
        }
        return setVolumeGain(steps[next]);
    }

    public boolean isVoiceBoostEnabled() { return voiceBoost; }

    public synchronized boolean setVoiceBoostEnabled(boolean enabled) {
        this.voiceBoost = enabled;
        saveCinemaPrefs();
        if (isUsingMpv()) {
            applyMpvEqLocked();
        }
        return this.voiceBoost;
    }

    public synchronized boolean toggleVoiceBoost() {
        return setVoiceBoostEnabled(!voiceBoost);
    }

    public int getHwdecMode() { return hwdecMode; }

    public synchronized int toggleHwdecMode() {
        hwdecMode = (hwdecMode == HWDEC_AUTO) ? HWDEC_SW : HWDEC_AUTO;
        saveCinemaPrefs();
        if (isUsingMpv()) {
            MpvNative.setString(mpvHandle, "hwdec", hwdecMode == HWDEC_SW ? "no" : MPV_HWDEC_AUTO);
        }
        return hwdecMode;
    }

    public int getHdrToneMapMode() { return hdrToneMapMode; }

    public synchronized int cycleHdrToneMapMode() {
        hdrToneMapMode = (hdrToneMapMode + 1) % HDR_NAMES.length;
        saveCinemaPrefs();
        if (isUsingMpv()) {
            MpvNative.setString(mpvHandle, "tone-mapping", HDR_MPV_VALUES[hdrToneMapMode]);
        }
        return hdrToneMapMode;
    }

    public String getHdrToneMapName() {
        return HDR_NAMES[Math.max(0, Math.min(hdrToneMapMode, HDR_NAMES.length - 1))];
    }

    public int getAudioDelayMs() { return audioDelayMs; }

    public synchronized int adjustAudioDelayMs(int deltaMs) {
        audioDelayMs = Math.max(-5000, Math.min(5000, audioDelayMs + deltaMs));
        saveCinemaPrefs();
        if (isUsingMpv()) {
            MpvNative.setDouble(mpvHandle, "audio-delay", audioDelayMs / 1000.0);
        }
        return audioDelayMs;
    }

    public synchronized void resetAudioDelay() {
        audioDelayMs = 0;
        saveCinemaPrefs();
        if (isUsingMpv()) {
            MpvNative.setDouble(mpvHandle, "audio-delay", 0.0);
        }
    }

    public int getSubtitleDelayMs() { return subtitleDelayMs; }

    public synchronized int adjustSubtitleDelayMs(int deltaMs) {
        subtitleDelayMs = Math.max(-30_000, Math.min(30_000, subtitleDelayMs + deltaMs));
        saveCinemaPrefs();
        if (isUsingMpv()) {
            MpvNative.setDouble(mpvHandle, "sub-delay", subtitleDelayMs / 1000.0);
        }
        return subtitleDelayMs;
    }

    public synchronized void resetSubtitleDelay() {
        subtitleDelayMs = 0;
        saveCinemaPrefs();
        if (isUsingMpv()) {
            MpvNative.setDouble(mpvHandle, "sub-delay", 0.0);
        }
    }

    public int getBilingualMode() { return subtitleBilingualMode; }

    public synchronized int cycleBilingualMode() {
        subtitleBilingualMode = (subtitleBilingualMode + 1) % 3;
        saveCinemaPrefs();
        return subtitleBilingualMode;
    }

    public float getSubtitleScale() {
        return SUB_SCALE_PRESETS[Math.max(0, Math.min(subtitleSizeIdx, SUB_SCALE_PRESETS.length - 1))];
    }

    public synchronized float cycleSubtitleScale() {
        subtitleSizeIdx = (subtitleSizeIdx + 1) % SUB_SCALE_PRESETS.length;
        saveCinemaPrefs();
        return getSubtitleScale();
    }

    public int getSubtitleColor() {
        return CinemaSubtitleHelper.COLOR_PRESETS[Math.max(0, Math.min(subtitleColorIdx, CinemaSubtitleHelper.COLOR_PRESETS.length - 1))];
    }

    public String getSubtitleColorName() {
        return CinemaSubtitleHelper.COLOR_NAMES[Math.max(0, Math.min(subtitleColorIdx, CinemaSubtitleHelper.COLOR_NAMES.length - 1))];
    }

    public synchronized String cycleSubtitleColor() {
        subtitleColorIdx = (subtitleColorIdx + 1) % CinemaSubtitleHelper.COLOR_PRESETS.length;
        saveCinemaPrefs();
        return getSubtitleColorName();
    }

    public int getSubtitleBgAlpha() {
        return SUB_BG_ALPHA_PRESETS[Math.max(0, Math.min(subtitleBgAlphaIdx, SUB_BG_ALPHA_PRESETS.length - 1))];
    }

    public String getSubtitleBgAlphaName() {
        return SUB_BG_ALPHA_NAMES[Math.max(0, Math.min(subtitleBgAlphaIdx, SUB_BG_ALPHA_NAMES.length - 1))];
    }

    public synchronized String cycleSubtitleBgAlpha() {
        subtitleBgAlphaIdx = (subtitleBgAlphaIdx + 1) % SUB_BG_ALPHA_PRESETS.length;
        saveCinemaPrefs();
        return getSubtitleBgAlphaName();
    }

    public int getSubtitleOffsetY() { return subtitleOffsetY; }

    public synchronized int adjustSubtitleOffsetY(int deltaPx) {
        subtitleOffsetY = Math.max(MIN_SUBTITLE_OFFSET_Y,
                Math.min(MAX_SUBTITLE_OFFSET_Y, subtitleOffsetY + deltaPx));
        saveCinemaPrefs();
        return subtitleOffsetY;
    }

    public synchronized void resetSubtitleOffsetY() {
        subtitleOffsetY = 0;
        saveCinemaPrefs();
    }

    /** Detailed media diagnostics panel text (codec, resolution, fps, audio, HDR, hwdec). */
    public synchronized String getMediaInfoSummary() {
        StringBuilder sb = new StringBuilder();
        sb.append("播放内核：").append(getBackendLabel()).append('\n');
        sb.append("分辨率：").append(videoW).append('x').append(videoH).append('\n');
        if (isUsingMpv()) {
            String vcodec = safeMpvStr("video-codec");
            String hwCur = safeMpvStr("hwdec-current");
            double fps = MpvNative.getDouble(mpvHandle, "container-fps", 0.0);
            double estFps = MpvNative.getDouble(mpvHandle, "estimated-vf-fps", 0.0);
            String acodec = safeMpvStr("audio-codec-name");
            long ch = MpvNative.getLong(mpvHandle, "audio-params/channel-count", 0);
            long sr = MpvNative.getLong(mpvHandle, "audio-params/samplerate", 0);
            String fmt = safeMpvStr("file-format");
            String prim = safeMpvStr("video-params/primaries");
            String gamma = safeMpvStr("video-params/gamma");
            sb.append("封装格式：").append(fmt.isEmpty() ? "未知" : fmt).append('\n');
            sb.append("视频编码：").append(vcodec.isEmpty() ? "未知" : vcodec).append('\n');
            sb.append("当前解码：").append(hwCur.isEmpty() || "no".equals(hwCur) ? "FFmpeg 软解" : ("硬解 (" + hwCur + ")")).append('\n');
            if (fps > 0.1 || estFps > 0.1) {
                sb.append(String.format(Locale.ROOT, "帧率：源 %.2f fps / 实测 %.1f fps\n", fps, estFps));
            }
            if (!prim.isEmpty() || !gamma.isEmpty()) {
                sb.append("色彩/HDR：").append(prim).append(" / ").append(gamma)
                  .append(" → 映射 ").append(getHdrToneMapName()).append('\n');
            }
            sb.append("音频编码：").append(acodec.isEmpty() ? "未知" : acodec);
            if (ch > 0) sb.append(" · ").append(ch).append("声道");
            if (sr > 0) sb.append(" · ").append(sr).append(" Hz");
            sb.append('\n');
            sb.append("音轨数：").append(audioTracks.size())
              .append(" · 内封字幕轨：").append(mpvSubTracks.size())
              .append(" · 外挂字幕条数：").append(externalSubs.size()).append('\n');
        } else {
            sb.append("音轨：").append(getAudioTrackSummary())
              .append(" · 外挂字幕：").append(externalSubs.size()).append(" 条\n");
        }
        sb.append(String.format(Locale.ROOT, "倍速：%.2fx · 音效：%s\n", playbackSpeed, getEqPresetName()));
        sb.append(String.format(Locale.ROOT, "音轨延时：%dms · 字幕延时：%dms", audioDelayMs, subtitleDelayMs));
        return sb.toString();
    }

    private String safeMpvStr(String prop) {
        String s = MpvNative.getString(mpvHandle, prop);
        return s == null ? "" : s.trim();
    }

    /** Routes MediaPlayer audio to a specific device (null = system default). */
    public synchronized boolean setPreferredAudioDevice(AudioDeviceInfo device) {
        this.preferredAudioDevice = device;
        if (player == null) return true;
        try {
            boolean ok = player.setPreferredDevice(device);
            try { actualRoutedDevice = player.getRoutedDevice(); } catch (Throwable ignored) {}
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "setPreferredDevice failed: " + t.getMessage());
            return false;
        }
    }

    public AudioDeviceInfo getActualRoutedDevice() {
        return actualRoutedDevice;
    }

    // =========================================================================
    // Stereo Auto-Detection (Unchanged, tested by StereoTest)
    // =========================================================================

    private static boolean tag(String name, String codes) {
        return Pattern.compile("(?<![a-z0-9])(?:" + codes + ")(?![a-z0-9])").matcher(name).find();
    }

    static boolean explicitSize(String name) {
        String s = name.toLowerCase(Locale.ROOT);
        return tag(s, "(?:half|full)[ _-]?(?:sbs|ou|tb)|[hf](?:sbs|ou|tb)")
            || s.contains("半宽") || s.contains("半高") || s.contains("全宽") || s.contains("全高");
    }

    public static int detectStereoModeFromName(String name) {
        if (name == null || name.isEmpty()) return -1;
        String s = name.toLowerCase(Locale.ROOT);
        boolean ou = tag(s, "(?:half[ _-]?|full[ _-]?|h|f)?(?:ou|tb)|tab|over[ _-]under")
                || s.contains("上下") || s.contains("全高") || s.contains("半高");
        boolean sbs = tag(s, "(?:half[ _-]?|full[ _-]?|h|f)?sbs|sxs|lr")
                || s.contains("左右") || s.contains("全宽") || s.contains("半宽");
        boolean mono = tag(s, "mono|2d");
        if (tag(s, "fisheye(?:180)?|mkx") || s.contains("鱼眼")) {
            if (ou) return VrEngineNative.STEREO_FISHEYE_180_OU;
            return mono ? VrEngineNative.STEREO_FISHEYE_180_2D : VrEngineNative.STEREO_FISHEYE_180_SBS;
        }
        if (tag(s, "eac(?:360)?")) {
            if (ou) return VrEngineNative.STEREO_EAC_360_OU;
            return sbs ? VrEngineNative.STEREO_EAC_360_SBS : VrEngineNative.STEREO_EAC_360_2D;
        }
        if (tag(s, "cubemap")) return -1;
        if (tag(s, "(?:vr)?360") || s.contains("360°") || s.contains("360度")) {
            if (ou || (tag(s, "3d") && !sbs)) return VrEngineNative.STEREO_VR360_OU;
            return sbs ? VrEngineNative.STEREO_VR360_SBS : VrEngineNative.STEREO_VR360;
        }
        if (tag(s, "(?:vr)?180|180x180") || s.contains("180°") || s.contains("180度")) {
            if (ou) return VrEngineNative.STEREO_VR180_OU;
            return mono ? VrEngineNative.STEREO_VR180_2D : VrEngineNative.STEREO_VR180;
        }
        if (mono) return VrEngineNative.STEREO_2D;
        if (sbs) return tag(s, "(?:full[ _-]?|f)sbs") || s.contains("全宽")
            ? VrEngineNative.STEREO_FULL_SBS : VrEngineNative.STEREO_HALF_SBS;
        if (ou) return tag(s, "(?:full[ _-]?|f)(?:ou|tb)") || s.contains("全高")
            ? VrEngineNative.STEREO_FULL_OU : VrEngineNative.STEREO_HALF_OU;
        return -1;
    }

    public static String formatTimeMs(int ms) {
        if (ms <= 0) return "00:00";
        int totalSec = ms / 1000;
        int h = totalSec / 3600;
        int m = (totalSec % 3600) / 60;
        int s = totalSec % 60;
        if (h > 0) return String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s);
        return String.format(Locale.ROOT, "%02d:%02d", m, s);
    }

    // =========================================================================
    // Open / Playback Lifecycle (libmpv primary -> MediaPlayer fallback)
    // =========================================================================

    public synchronized void open(Uri uri, Surface surface, int stereoMode, Callback cb) {
        if (uri == null || surface == null) return;
        openInternal(uri, null, null, uri.toString(), surface, stereoMode, cb);
    }

    public synchronized void openUrl(String url, Surface surface, int stereoMode, Callback cb) {
        if (url == null || url.trim().isEmpty() || surface == null) return;
        String clean = url.trim();
        openInternal(null, clean, null, clean, surface, stereoMode, cb);
    }

    public synchronized void openUrl(String url, Map<String, String> headers, String resumeKey,
                                     Surface surface, int stereoMode, Callback cb) {
        if (url == null || url.trim().isEmpty() || surface == null) return;
        String clean = url.trim();
        String key = (resumeKey != null && !resumeKey.isEmpty()) ? resumeKey : clean;
        openInternal(null, clean, headers, key, surface, stereoMode, cb);
    }

    private void openInternal(Uri uri, String url, Map<String, String> headers, String mediaKey,
                              Surface surface, int stereoMode, Callback cb) {
        stop();
        currentMediaKey = mediaKey;
        activeCallback = cb;
        activeStereoMode = stereoMode;
        embeddedSubText = "";
        actualRoutedDevice = null;
        audioTracks.clear();
        mpvSubTracks.clear();
        currentAudioPos = 0;
        currentMpvSubPos = -1;
        externalSubs.clear();
        activeSubtitleLabel = "";

        if (preferredBackend == BACKEND_MPV && MpvNative.isAvailable()) {
            if (tryOpenMpvLocked(uri, url, surface, cb)) {
                return;
            }
            Log.w(TAG, "libmpv open failed, falling back to Android MediaPlayer");
        }
        openMediaPlayerLocked(uri, url, headers, surface, stereoMode, cb);
    }

    private boolean tryOpenMpvLocked(Uri uri, String url, Surface surface, Callback cb) {
        String mpvTarget = url;
        if (uri != null) {
            if ("file".equalsIgnoreCase(uri.getScheme()) && uri.getPath() != null) {
                mpvTarget = uri.getPath();
            } else {
                try {
                    ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(uri, "r");
                    if (pfd == null) return false;
                    int fd = pfd.detachFd(); // mpv takes ownership via fdclose://
                    mpvTarget = "fdclose://" + fd;
                } catch (Throwable t) {
                    Log.w(TAG, "openFileDescriptor for libmpv failed: " + t.getMessage());
                    return false;
                }
            }
        }
        if (mpvTarget == null || mpvTarget.isEmpty()) return false;

        long handle = MpvNative.create(surface, this::onMpvEvent);
        if (handle == 0L) return false;

        mpvHandle = handle;
        usingMpv = true;

        // Apply active Tier 1 + Tier 2 settings before loading
        MpvNative.setString(handle, "hwdec", hwdecMode == HWDEC_SW ? "no" : MPV_HWDEC_AUTO);
        MpvNative.setString(handle, "tone-mapping", HDR_MPV_VALUES[hdrToneMapMode]);
        MpvNative.setString(handle, "loop-file", loopSingle ? "inf" : "no");
        MpvNative.setDouble(handle, "speed", playbackSpeed);
        MpvNative.setDouble(handle, "volume-max", 300.0);
        MpvNative.setDouble(handle, "volume", volumeGain * 100.0);
        MpvNative.setDouble(handle, "audio-delay", audioDelayMs / 1000.0);
        MpvNative.setDouble(handle, "sub-delay", subtitleDelayMs / 1000.0);
        // Hide mpv's own bitmap/text OSD when external HUD subtitle is used; keep visible for embedded PGS/ASS
        MpvNative.setFlag(handle, "sub-visibility", subtitlesEnabled);
        applyMpvDebandLocked(handle);
        applyMpvEqLocked();

        int rc = MpvNative.command(handle, "loadfile", mpvTarget, "replace");
        if (rc < 0) {
            MpvNative.destroy(handle);
            mpvHandle = 0L;
            usingMpv = false;
            return false;
        }
        if (cb != null) cb.onState("正在通过 libmpv 加载视频...");
        return true;
    }

    private void onMpvEvent(int eventId, int arg1, int arg2) {
        Callback cb;
        synchronized (this) {
            if (!usingMpv || mpvHandle == 0L) return;
            cb = activeCallback;
            if (eventId == MpvNative.EVENT_PLAYBACK_RESTART || eventId == MpvNative.EVENT_START_FILE) {
                ++videoRevision;
            } else if (eventId == MpvNative.EVENT_FILE_LOADED) {
                prepared = true;
                double durSec = MpvNative.getDouble(mpvHandle, "duration", 0.0);
                cachedDurationMs = (durSec > 0.0) ? (int) Math.round(durSec * 1000.0) : 0;
                refreshMpvVideoDimsLocked(cb);
                scanMpvTracksLocked();

                int resumeMs = loadResumePosition(currentMediaKey);
                String resumeTag = "";
                if (resumeMs > 10_000 && cachedDurationMs > 30_000
                        && resumeMs < (int) (cachedDurationMs * 0.95f)) {
                    MpvNative.command(mpvHandle, "seek", String.format(Locale.ROOT, "%.3f", resumeMs / 1000.0), "absolute");
                    resumeTag = " · 从 " + formatTimeMs(resumeMs) + " 续播";
                }
                if (cb != null) {
                    String trackNote = audioTracks.size() > 1 ? (" · " + audioTracks.size() + "音轨") : "";
                    String hw = safeMpvStr("hwdec-current");
                    String decTag = (hw.isEmpty() || "no".equals(hw)) ? "软解" : ("硬解:" + hw);
                    cb.onState("libmpv " + decTag + " (" + videoW + "x" + videoH + trackNote + resumeTag + ")");
                }
            } else if (eventId == MpvNative.EVENT_VIDEO_RECONFIG) {
                refreshMpvVideoDimsLocked(cb);
                if (cb != null && prepared) {
                    String hw = safeMpvStr("hwdec-current");
                    String decTag = (hw.isEmpty() || "no".equals(hw)) ? "软解" : ("硬解:" + hw);
                    cb.onState("libmpv " + decTag + " (" + videoW + "x" + videoH + ")");
                }
            } else if (eventId == MpvNative.EVENT_END_FILE) {
                if (arg1 == MpvNative.END_REASON_EOF) {
                    prepared = false;
                    if (currentMediaKey != null && cachedDurationMs > 30_000) {
                        saveResumePosition(currentMediaKey, cachedDurationMs, cachedDurationMs);
                    }
                    if (cb != null) cb.onCompleted();
                } else if (arg1 == MpvNative.END_REASON_ERROR) {
                    prepared = false;
                    if (cb != null) cb.onState("libmpv 播放出错 (err=" + arg2 + ")");
                }
            }
        }
    }

    private void refreshMpvVideoDimsLocked(Callback cb) {
        if (mpvHandle == 0L) return;
        containerFps = (float)MpvNative.getDouble(mpvHandle, "container-fps", 0.0);
        String transfer = safeMpvStr("video-params/gamma");
        videoHdr = "pq".equals(transfer) || "hlg".equals(transfer);
        long w = MpvNative.getLong(mpvHandle, "dwidth", 0);
        long h = MpvNative.getLong(mpvHandle, "dheight", 0);
        if (w <= 0 || h <= 0) {
            w = MpvNative.getLong(mpvHandle, "video-params/w", 0);
            h = MpvNative.getLong(mpvHandle, "video-params/h", 0);
        }
        if (w > 0 && h > 0) {
            videoW = (int) w;
            videoH = (int) h;
            if (cb != null) cb.onVideoAspect(computeAspect(videoW, videoH, activeStereoMode));
        }
    }

    private void scanMpvTracksLocked() {
        audioTracks.clear();
        mpvSubTracks.clear();
        currentAudioPos = 0;
        currentMpvSubPos = -1;
        String json = MpvNative.getString(mpvHandle, "track-list");
        if (json == null || json.isEmpty()) return;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String type = o.optString("type", "");
                int id = o.optInt("id", -1);
                boolean selected = o.optBoolean("selected", false);
                String lang = o.optString("lang", "");
                String title = o.optString("title", "");
                String codec = o.optString("codec", "");
                StringBuilder lbl = new StringBuilder();
                if (!lang.isEmpty()) lbl.append(lang);
                if (!title.isEmpty()) {
                    if (lbl.length() > 0) lbl.append(' ');
                    lbl.append(title);
                }
                if (!codec.isEmpty()) {
                    if (lbl.length() > 0) lbl.append(' ');
                    lbl.append('[').append(codec).append(']');
                }
                if ("audio".equals(type) && id > 0) {
                    if (lbl.length() == 0) lbl.append("音轨").append(audioTracks.size() + 1);
                    if (selected) currentAudioPos = audioTracks.size();
                    audioTracks.add(new AudioTrackEntry(id, lbl.toString()));
                } else if ("sub".equals(type) && id > 0) {
                    if (lbl.length() == 0) lbl.append("字幕").append(mpvSubTracks.size() + 1);
                    if (selected) currentMpvSubPos = mpvSubTracks.size();
                    mpvSubTracks.add(new SubTrackEntry(id, lbl.toString()));
                }
            }
            // Auto-select Chinese subtitle track (or first available track) if none was selected by default
            if (!mpvSubTracks.isEmpty() && currentMpvSubPos < 0 && externalSubs.isEmpty()) {
                int bestIdx = 0;
                for (int i = 0; i < mpvSubTracks.size(); i++) {
                    String low = mpvSubTracks.get(i).label.toLowerCase(Locale.ROOT);
                    if (low.contains("zh") || low.contains("chi") || low.contains("chs")
                            || low.contains("cht") || low.contains("中") || low.contains("简") || low.contains("繁")) {
                        bestIdx = i;
                        break;
                    }
                }
                currentMpvSubPos = bestIdx;
                MpvNative.setString(mpvHandle, "sid", String.valueOf(mpvSubTracks.get(bestIdx).sid));
            }
            // Route text subtitles through the 3D-safe VR HUD overlay (prevents 3D SBS/OU half-split!)
            if (externalSubs.isEmpty() && currentMpvSubPos >= 0 && currentMpvSubPos < mpvSubTracks.size()) {
                String lbl = mpvSubTracks.get(currentMpvSubPos).label.toLowerCase(Locale.ROOT);
                boolean isBitmapSub = lbl.contains("pgs") || lbl.contains("dvd_subtitle") || lbl.contains("vobsub") || lbl.contains("hdmv");
                MpvNative.setFlag(mpvHandle, "sub-visibility", subtitlesEnabled && isBitmapSub);
            }
        } catch (Throwable t) {
            Log.w(TAG, "parse mpv track-list failed: " + t.getMessage());
        }
    }

    private void applyMpvEqLocked() {
        if (mpvHandle == 0L) return;
        StringBuilder af = new StringBuilder();
        switch (eqPreset) {
            case EQ_CINEMA_BASS:
                af.append("lavfi=[bass=g=6:f=100:w=0.6,treble=g=2:f=4000]");
                break;
            case EQ_VOICE_CLEAR:
                af.append("lavfi=[equalizer=f=1800:t=q:w=1.2:g=5,highpass=f=80]");
                break;
            case EQ_HALL_SURROUND:
                af.append("lavfi=[extrastereo=m=1.5,aecho=0.8:0.88:35:0.22]");
                break;
            case EQ_SOFT_NIGHT:
                af.append("lavfi=[acompressor=threshold=-20dB:ratio=4:attack=10:release=150]");
                break;
            case EQ_STANDARD:
            default:
                break;
        }
        if (voiceBoost) {
            if (af.length() > 0) af.append(",");
            af.append("lavfi=[dynaudnorm=f=150:g=15:p=0.9:m=6]");
        }
        MpvNative.setString(mpvHandle, "af", af.toString());
    }

    private void openMediaPlayerLocked(Uri uri, String url, Map<String, String> headers,
                                       Surface surface, int stereoMode, Callback cb) {
        usingMpv = false;
        try {
            player = new MediaPlayer();
            player.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build());
            if (preferredAudioDevice != null) {
                try { player.setPreferredDevice(preferredAudioDevice); } catch (Throwable ignored) {}
            }
            player.setSurface(surface);
            if (uri != null) {
                player.setDataSource(ctx, uri);
            } else if (headers != null && !headers.isEmpty()) {
                player.setDataSource(ctx, Uri.parse(url), headers);
            } else {
                player.setDataSource(url);
            }
            player.setLooping(loopSingle);
            player.setOnVideoSizeChangedListener((mp, w, h) -> {
                if (mp == player && w > 0 && h > 0) {
                    videoW = w;
                    videoH = h;
                    if (cb != null) cb.onVideoAspect(computeAspect(w, h, stereoMode));
                }
            });
            player.setOnTimedTextListener((mp, text) -> {
                embeddedSubText = (text != null && text.getText() != null) ? text.getText().trim() : "";
            });
            player.setOnCompletionListener(mp -> {
                synchronized (CinemaPlayer.this) {
                    if (mp != player || loopSingle) return;
                    if (currentMediaKey != null && cachedDurationMs > 30_000) {
                        saveResumePosition(currentMediaKey, cachedDurationMs, cachedDurationMs);
                    }
                    if (cb != null) cb.onCompleted();
                }
            });
            player.setOnSeekCompleteListener(mp -> {
                synchronized (CinemaPlayer.this) {
                    if (mp == player) ++videoRevision;
                }
            });
            player.setOnPreparedListener(mp -> {
                synchronized (CinemaPlayer.this) {
                    prepared = true;
                    mediaPlayerBuffering = false;
                    cachedDurationMs = Math.max(0, mp.getDuration());
                    scanMediaPlayerTracksLocked(mp);
                    try { mp.addOnRoutingChangedListener(routingChangedListener, null); } catch (Throwable ignored) {}
                    if (preferredAudioDevice != null) {
                        try { mp.setPreferredDevice(preferredAudioDevice); } catch (Throwable ignored) {}
                    }
                    int resumeMs = loadResumePosition(currentMediaKey);
                    String resumeTag = "";
                    if (resumeMs > 10_000 && cachedDurationMs > 30_000
                            && resumeMs < (int) (cachedDurationMs * 0.95f)) {
                        try {
                            mp.seekTo(resumeMs);
                            resumeTag = " · 从 " + formatTimeMs(resumeMs) + " 续播";
                        } catch (Throwable ignored) {}
                    }
                    mp.start();
                    if (Math.abs(playbackSpeed - 1.0f) > 0.01f) {
                        setPlaybackSpeed(playbackSpeed);
                    }
                    applyMediaPlayerEqLocked(mp.getAudioSessionId());
                    if (preferredAudioDevice != null) {
                        try { mp.setPreferredDevice(preferredAudioDevice); } catch (Throwable ignored) {}
                    }
                    try { actualRoutedDevice = mp.getRoutedDevice(); } catch (Throwable ignored) {}
                    if (cb != null) {
                        String trackNote = audioTracks.size() > 1 ? (" · " + audioTracks.size() + "音轨") : "";
                        cb.onState("影院播放中 (" + videoW + "x" + videoH + trackNote + resumeTag + ")");
                    }
                }
            });
            player.setOnInfoListener((mp, what, extra) -> {
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                    mediaPlayerBuffering = true;
                } else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END
                        || what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    mediaPlayerBuffering = false;
                }
                return false;
            });
            player.setOnErrorListener((mp, what, extra) -> {
                mediaPlayerBuffering = false;
                Log.e(TAG, "MediaPlayer error " + what + "/" + extra);
                if (cb != null) cb.onState("视频解码错误: " + what + "/" + extra + "（建议切换 libmpv 内核）");
                return true;
            });
            player.prepareAsync();
            if (cb != null) cb.onState("正在加载视频...");
        } catch (Exception e) {
            Log.e(TAG, "open failed", e);
            if (cb != null) cb.onState("打开视频失败: " + e.getMessage());
        }
    }

    private void applyMediaPlayerEqLocked(int audioSessionId) {
        releaseAudioFxLocked();
        if (audioSessionId <= 0 || eqPreset == EQ_STANDARD) return;
        try {
            fxEqualizer = new Equalizer(0, audioSessionId);
            fxEqualizer.setEnabled(true);
            short bands = fxEqualizer.getNumberOfBands();
            short[] range = fxEqualizer.getBandLevelRange();
            short maxLvl = range[1];
            short minLvl = range[0];
            for (short b = 0; b < bands; b++) {
                int freqHz = fxEqualizer.getCenterFreq(b) / 1000;
                short target = 0;
                if (eqPreset == EQ_CINEMA_BASS) {
                    target = (freqHz < 200) ? (short) (maxLvl * 0.65f) : (freqHz > 3000 ? (short) (maxLvl * 0.25f) : 0);
                } else if (eqPreset == EQ_VOICE_CLEAR) {
                    target = (freqHz >= 800 && freqHz <= 4000) ? (short) (maxLvl * 0.55f) : (short) (minLvl * 0.15f);
                } else if (eqPreset == EQ_SOFT_NIGHT) {
                    target = (freqHz < 150) ? (short) (minLvl * 0.35f) : (freqHz > 6000 ? (short) (minLvl * 0.2f) : 0);
                }
                fxEqualizer.setBandLevel(b, target);
            }
            if (eqPreset == EQ_CINEMA_BASS) {
                fxBassBoost = new BassBoost(0, audioSessionId);
                fxBassBoost.setStrength((short) 650);
                fxBassBoost.setEnabled(true);
            } else if (eqPreset == EQ_HALL_SURROUND) {
                fxVirtualizer = new Virtualizer(0, audioSessionId);
                fxVirtualizer.setStrength((short) 700);
                fxVirtualizer.setEnabled(true);
                fxReverb = new PresetReverb(0, audioSessionId);
                fxReverb.setPreset(PresetReverb.PRESET_MEDIUMHALL);
                fxReverb.setEnabled(true);
            }
        } catch (Throwable t) {
            Log.w(TAG, "AudioFX skipped: " + t.getMessage());
        }
    }

    private void releaseAudioFxLocked() {
        if (fxEqualizer != null) { try { fxEqualizer.release(); } catch (Throwable ignored) {} fxEqualizer = null; }
        if (fxBassBoost != null) { try { fxBassBoost.release(); } catch (Throwable ignored) {} fxBassBoost = null; }
        if (fxVirtualizer != null) { try { fxVirtualizer.release(); } catch (Throwable ignored) {} fxVirtualizer = null; }
        if (fxReverb != null) { try { fxReverb.release(); } catch (Throwable ignored) {} fxReverb = null; }
    }

    private void scanMediaPlayerTracksLocked(MediaPlayer mp) {
        audioTracks.clear();
        currentAudioPos = 0;
        try {
            MediaPlayer.TrackInfo[] infos = mp.getTrackInfo();
            if (infos == null) return;
            int selectedAudio = -1;
            try { selectedAudio = mp.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO); } catch (Throwable ignored) {}
            int firstTimedText = -1;
            for (int i = 0; i < infos.length; i++) {
                int type = infos[i].getTrackType();
                if (type == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) {
                    String lang = infos[i].getLanguage();
                    if (lang == null || lang.isEmpty() || "und".equalsIgnoreCase(lang)) {
                        lang = "音轨" + (audioTracks.size() + 1);
                    }
                    if (i == selectedAudio) currentAudioPos = audioTracks.size();
                    audioTracks.add(new AudioTrackEntry(i, lang));
                } else if (type == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT && firstTimedText < 0) {
                    firstTimedText = i;
                }
            }
            if (firstTimedText >= 0) {
                try { mp.selectTrack(firstTimedText); } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            Log.w(TAG, "scanTracks skipped: " + t.getMessage());
        }
    }

    // =========================================================================
    // Audio / Subtitle Track Cycling & External Subtitles
    // =========================================================================

    public synchronized String cycleAudioTrack() {
        if (!prepared || audioTracks.isEmpty()) return "当前视频无额外可切音轨";
        if (audioTracks.size() == 1) return "仅 1 条音轨 (" + audioTracks.get(0).label + ")";
        currentAudioPos = (currentAudioPos + 1) % audioTracks.size();
        AudioTrackEntry entry = audioTracks.get(currentAudioPos);
        if (isUsingMpv()) {
            MpvNative.setString(mpvHandle, "aid", String.valueOf(entry.trackIndex));
            return String.format(Locale.ROOT, "已切换音轨 %d/%d (%s)", currentAudioPos + 1, audioTracks.size(), entry.label);
        }
        if (player == null) return "播放器未就绪";
        try {
            player.selectTrack(entry.trackIndex);
            return String.format(Locale.ROOT, "已切换音轨 %d/%d (%s)",
                currentAudioPos + 1, audioTracks.size(), entry.label);
        } catch (Throwable t) {
            return "切换音轨失败: " + t.getMessage();
        }
    }

    public synchronized String getAudioTrackSummary() {
        if (audioTracks.isEmpty()) return "默认音轨";
        AudioTrackEntry e = audioTracks.get(Math.min(currentAudioPos, audioTracks.size() - 1));
        return (currentAudioPos + 1) + "/" + audioTracks.size() + " " + e.label;
    }

    /** Cycle embedded libmpv subtitle tracks (MKV SRT/ASS/PGS .sup/VobSub). */
    public synchronized String cycleEmbeddedSubtitleTrack() {
        if (!isUsingMpv() || mpvSubTracks.isEmpty()) return "当前视频无内封字幕轨";
        currentMpvSubPos = (currentMpvSubPos + 1) % mpvSubTracks.size();
        SubTrackEntry st = mpvSubTracks.get(currentMpvSubPos);
        externalSubs.clear(); // Switch to embedded track
        activeSubtitleLabel = "内封: " + st.label;
        subtitlesEnabled = true;
        MpvNative.setString(mpvHandle, "sid", String.valueOf(st.sid));
        String low = st.label.toLowerCase(Locale.ROOT);
        boolean isBitmapSub = low.contains("pgs") || low.contains("dvd_subtitle") || low.contains("vobsub") || low.contains("hdmv");
        MpvNative.setFlag(mpvHandle, "sub-visibility", isBitmapSub);
        return String.format(Locale.ROOT, "已切换内封字幕 %d/%d (%s)",
            currentMpvSubPos + 1, mpvSubTracks.size(), st.label);
    }

    public synchronized int loadExternalSrt(Uri srtUri) throws Exception {
        String name = srtUri != null ? srtUri.getLastPathSegment() : null;
        if (name != null && name.contains("/")) name = name.substring(name.lastIndexOf('/') + 1);
        try (InputStream in = ctx.getContentResolver().openInputStream(srtUri)) {
            if (in == null) throw new IllegalStateException("无法读取字幕文件");
            return loadExternalSrt(in, "本地: " + (name != null && !name.isEmpty() ? name : "外挂字幕"));
        }
    }

    public synchronized int loadExternalSrt(InputStream in) throws Exception {
        return loadExternalSrt(in, "外挂字幕");
    }

    public synchronized int loadExternalSrt(InputStream in, String label) throws Exception {
        if (in == null) throw new IllegalStateException("无法读取字幕流");
        List<CinemaSubtitleHelper.SubCue> parsed = CinemaSubtitleHelper.parseStream(in);
        externalSubs.clear();
        externalSubs.addAll(parsed);
        activeSubtitleLabel = (label != null && !label.isEmpty()) ? label : "外挂字幕";
        subtitlesEnabled = true;
        if (isUsingMpv()) {
            // Suppress mpv's built-in sub overlay when rendering parsed external text via crisp VR HUD
            MpvNative.setFlag(mpvHandle, "sub-visibility", false);
        }
        return parsed.size();
    }

    public synchronized int getEmbeddedSubtitleTrackCount() {
        return mpvSubTracks.size();
    }

    public synchronized boolean hasEmbeddedChineseSubtitle() {
        for (SubTrackEntry st : mpvSubTracks) {
            String low = st.label.toLowerCase(Locale.ROOT);
            if (low.contains("zh") || low.contains("chi") || low.contains("chs")
                    || low.contains("cht") || low.contains("中") || low.contains("简") || low.contains("繁")) {
                return true;
            }
        }
        return false;
    }

    public synchronized String getActiveSubtitleSummary() {
        if (!subtitlesEnabled) return "已关闭";
        if (!externalSubs.isEmpty()) {
            return (activeSubtitleLabel.isEmpty() ? "外挂字幕" : activeSubtitleLabel)
                + " (" + externalSubs.size() + "条)";
        }
        if (isUsingMpv() && !mpvSubTracks.isEmpty() && currentMpvSubPos >= 0 && currentMpvSubPos < mpvSubTracks.size()) {
            return "内封 " + (currentMpvSubPos + 1) + "/" + mpvSubTracks.size()
                + " " + mpvSubTracks.get(currentMpvSubPos).label;
        }
        return "无字幕";
    }

    public synchronized boolean toggleSubtitles() {
        subtitlesEnabled = !subtitlesEnabled;
        saveCinemaPrefs();
        if (isUsingMpv() && externalSubs.isEmpty()) {
            MpvNative.setFlag(mpvHandle, "sub-visibility", subtitlesEnabled);
        }
        return subtitlesEnabled;
    }

    public boolean isSubtitlesEnabled() { return subtitlesEnabled; }

    public synchronized int getExternalSubtitleCount() { return externalSubs.size(); }

    public synchronized boolean hasSubtitles() {
        if (!subtitlesEnabled || !prepared) return false;
        if (!externalSubs.isEmpty()) return true;
        if (isUsingMpv() && !mpvSubTracks.isEmpty()) return true;
        if (!embeddedSubText.isEmpty()) return true;
        return false;
    }

    public synchronized String getCurrentSubtitleTextAt(int pos) {
        if (!subtitlesEnabled || !prepared) return "";
        if (!externalSubs.isEmpty()) {
            return CinemaSubtitleHelper.lookupAt(externalSubs, pos, subtitleDelayMs, subtitleBilingualMode);
        }
        if (isUsingMpv() && !mpvSubTracks.isEmpty()) {
            String raw = MpvNative.getString(mpvHandle, "sub-text");
            if (raw != null && !raw.trim().isEmpty()) {
                return CinemaSubtitleHelper.filterBilingual(raw.trim(), subtitleBilingualMode);
            }
            return "";
        }
        return CinemaSubtitleHelper.filterBilingual(embeddedSubText, subtitleBilingualMode);
    }

    public synchronized String getCurrentSubtitleText() {
        if (!subtitlesEnabled || !prepared) return "";
        if (!externalSubs.isEmpty()) {
            return getCurrentSubtitleTextAt(getPositionMsLocked());
        }
        if (isUsingMpv() && !mpvSubTracks.isEmpty()) {
            String raw = MpvNative.getString(mpvHandle, "sub-text");
            if (raw != null && !raw.trim().isEmpty()) {
                return CinemaSubtitleHelper.filterBilingual(raw.trim(), subtitleBilingualMode);
            }
            return "";
        }
        return CinemaSubtitleHelper.filterBilingual(embeddedSubText, subtitleBilingualMode);
    }

    // =========================================================================
    // Aspect / Position / Transport Controls
    // =========================================================================

    public float computeAspect(int w, int h, int stereoMode) {
        float raw = (h > 0) ? ((float) w / h) : (16f / 9f);
        if (stereoMode == VrEngineNative.STEREO_FULL_SBS) return raw * 0.5f;
        if (stereoMode == VrEngineNative.STEREO_FULL_OU)  return raw * 2.0f;
        return raw;
    }

    public float currentAspect(int stereoMode) {
        return computeAspect(videoW, videoH, stereoMode);
    }

    public int getVideoWidth()  { return videoW; }
    public int getVideoHeight() { return videoH; }

    private int getPositionMsLocked() {
        if (!prepared) return 0;
        if (isUsingMpv()) {
            double sec = MpvNative.getDouble(mpvHandle, "time-pos", 0.0);
            return sec > 0.0 ? (int) Math.round(sec * 1000.0) : 0;
        }
        if (player == null) return 0;
        try { return Math.max(0, player.getCurrentPosition()); } catch (Throwable ignored) { return 0; }
    }

    public synchronized int getPositionMs() {
        int pos = getPositionMsLocked();
        long now = System.currentTimeMillis();
        if (prepared && currentMediaKey != null && now - lastResumeSaveMs > 5000) {
            lastResumeSaveMs = now;
            saveResumePosition(currentMediaKey, pos, cachedDurationMs);
        }
        return pos;
    }

    public int getDurationMs() {
        return cachedDurationMs;
    }

    public synchronized boolean togglePlayPause() {
        if (!prepared) return false;
        if (isUsingMpv()) {
            boolean paused = MpvNative.getFlag(mpvHandle, "pause", false);
            if (!paused) saveResumePosition(currentMediaKey, getPositionMsLocked(), cachedDurationMs);
            MpvNative.setFlag(mpvHandle, "pause", !paused);
            return paused; // now playing if previously paused
        }
        if (player == null) return false;
        if (player.isPlaying()) {
            saveResumePosition(currentMediaKey, getPositionMsLocked(), cachedDurationMs);
            player.pause();
            return false;
        }
        player.start();
        return true;
    }

    public synchronized boolean pauseIfPlaying() {
        if (!prepared) return false;
        if (isUsingMpv()) {
            if (MpvNative.getFlag(mpvHandle, "pause", false)) return false;
            saveResumePosition(currentMediaKey, getPositionMsLocked(), cachedDurationMs);
            MpvNative.setFlag(mpvHandle, "pause", true);
            return true;
        }
        if (player == null || !player.isPlaying()) return false;
        saveResumePosition(currentMediaKey, getPositionMsLocked(), cachedDurationMs);
        player.pause();
        return true;
    }

    public synchronized void seekDeltaMs(int deltaMs) {
        if (!prepared) return;
        ++videoRevision;
        if (isUsingMpv()) {
            MpvNative.command(mpvHandle, "seek", String.format(Locale.ROOT, "%.3f", deltaMs / 1000.0), "relative");
            return;
        }
        if (player == null) return;
        int dur = Math.max(cachedDurationMs, player.getDuration());
        int target = Math.max(0, Math.min(dur, getPositionMsLocked() + deltaMs));
        player.seekTo(target);
    }

    public synchronized int seekToFraction(float fraction) {
        if (!prepared) return 0;
        int dur = cachedDurationMs;
        if (dur <= 0 && !isUsingMpv() && player != null) dur = player.getDuration();
        if (dur <= 0) return 0;
        float f = Math.max(0f, Math.min(1f, fraction));
        int target = Math.round(dur * f);
        ++videoRevision;
        if (isUsingMpv()) {
            MpvNative.command(mpvHandle, "seek", String.format(Locale.ROOT, "%.3f", target / 1000.0), "absolute");
        } else if (player != null) {
            player.seekTo(target);
        }
        return target;
    }

    public boolean isPrepared() {
        return prepared;
    }

    public synchronized boolean isBuffering() {
        if (isUsingMpv()) {
            if (!prepared) return true;
            return MpvNative.getFlag(mpvHandle, "paused-for-cache", false);
        }
        if (player != null) {
            if (!prepared) return true;
            return mediaPlayerBuffering;
        }
        return false;
    }

    public synchronized boolean isPaused() {
        if (!prepared) return false;
        if (isBuffering()) return false;
        return !isPlaying();
    }

    public synchronized boolean isPlaying() {
        if (!prepared) return false;
        if (isUsingMpv()) {
            return !MpvNative.getFlag(mpvHandle, "pause", true);
        }
        return player != null && player.isPlaying();
    }

    public synchronized void stop() {
        ++videoRevision;
        containerFps = 0;
        videoHdr = false;
        if (prepared && currentMediaKey != null) {
            saveResumePosition(currentMediaKey, getPositionMsLocked(), cachedDurationMs);
        }
        prepared = false;
        mediaPlayerBuffering = false;
        cachedDurationMs = 0;
        embeddedSubText = "";
        actualRoutedDevice = null;
        activeCallback = null;
        audioTracks.clear();
        mpvSubTracks.clear();
        currentAudioPos = 0;
        currentMpvSubPos = -1;
        releaseAudioFxLocked();
        if (mpvHandle != 0L) {
            MpvNative.destroy(mpvHandle);
            mpvHandle = 0L;
        }
        usingMpv = false;
        if (player != null) {
            try { player.stop(); } catch (Exception ignored) {}
            try { player.release(); } catch (Exception ignored) {}
            player = null;
        }
    }

    private void saveResumePosition(String key, int posMs, int durMs) {
        if (key == null || key.isEmpty()) return;
        SharedPreferences sp = ctx.getSharedPreferences(RESUME_PREFS, Context.MODE_PRIVATE);
        if (durMs > 30_000 && posMs > (int) (durMs * 0.95f)) {
            sp.edit().remove(key).apply();
        } else if (posMs > 5_000) {
            sp.edit().putInt(key, posMs).apply();
        }
    }

    private int loadResumePosition(String key) {
        if (key == null || key.isEmpty()) return 0;
        SharedPreferences sp = ctx.getSharedPreferences(RESUME_PREFS, Context.MODE_PRIVATE);
        return sp.getInt(key, 0);
    }
}
