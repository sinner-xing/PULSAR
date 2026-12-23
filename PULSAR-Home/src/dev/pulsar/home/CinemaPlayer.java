package dev.pulsar.home;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.MediaPlayer;
import android.media.TimedText;
import android.net.Uri;
import android.util.Log;
import android.view.Surface;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Hardware-accelerated local & LAN HTTP/NAS 3D cinema player outputting directly to SpatialWindow[1] Surface.
 * Features:
 * - 2D / Half-SBS / Full-SBS / Half-OU / Full-OU / VR180 / VR360 / VR360-3D (with filename auto-detection)
 * - Automatic resume-from-last-position persistence (SharedPreferences)
 * - Multi-audio track inspection & one-tap cycling (MediaPlayer TrackInfo)
 * - Embedded TimedText & external .srt subtitle parsing + live timed cue lookup
 */
public final class CinemaPlayer {
    private static final String TAG = "PulsarCinema";
    private static final String RESUME_PREFS = "pulsar_cinema_resume";
    private static final Pattern SRT_TIME_RE = Pattern.compile(
        "(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})\\s*-->\\s*(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})");

    public interface Callback {
        void onVideoAspect(float aspect);
        void onState(String msg);
    }

    private static final class AudioTrackEntry {
        final int trackIndex;
        final String label;
        AudioTrackEntry(int trackIndex, String label) {
            this.trackIndex = trackIndex;
            this.label = label;
        }
    }

    private static final class SubCue implements Comparable<SubCue> {
        final int startMs;
        final int endMs;
        final String text;
        SubCue(int startMs, int endMs, String text) {
            this.startMs = startMs;
            this.endMs = endMs;
            this.text = text;
        }
        @Override public int compareTo(SubCue o) {
            return Integer.compare(this.startMs, o.startMs);
        }
    }

    private final Context ctx;
    private MediaPlayer player;
    private volatile boolean prepared;
    private volatile int videoW = 1920, videoH = 1080;
    private volatile int cachedDurationMs = 0;
    private String currentMediaKey = null;
    private long lastResumeSaveMs = 0;

    private final List<AudioTrackEntry> audioTracks = new ArrayList<>();
    private int currentAudioPos = 0;

    private final List<SubCue> externalSubs = new ArrayList<>();
    private volatile String embeddedSubText = "";
    private volatile boolean subtitlesEnabled = true;
    private volatile AudioDeviceInfo preferredAudioDevice = null;

    public CinemaPlayer(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    /** Routes local 3D Cinema MediaPlayer audio to a specific device (e.g. CV10 USB/HDMI or phone speaker; null = system default). */
    public synchronized boolean setPreferredAudioDevice(AudioDeviceInfo device) {
        this.preferredAudioDevice = device;
        if (player == null) return true;
        try {
            return player.setPreferredDevice(device);
        } catch (Throwable t) {
            Log.w(TAG, "setPreferredDevice failed: " + t.getMessage());
            return false;
        }
    }

    // English format codes must be whole tokens (beach, House and table are titles).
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

    public synchronized void open(Uri uri, Surface surface, int stereoMode, Callback cb) {
        if (uri == null || surface == null) return;
        openInternal(uri, null, uri.toString(), surface, stereoMode, cb);
    }

    public synchronized void openUrl(String url, Surface surface, int stereoMode, Callback cb) {
        if (url == null || url.trim().isEmpty() || surface == null) return;
        String clean = url.trim();
        openInternal(null, clean, clean, surface, stereoMode, cb);
    }

    private void openInternal(Uri uri, String url, String mediaKey, Surface surface, int stereoMode, Callback cb) {
        stop();
        currentMediaKey = mediaKey;
        embeddedSubText = "";
        audioTracks.clear();
        currentAudioPos = 0;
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
            } else {
                player.setDataSource(url);
            }
            player.setLooping(true);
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
            player.setOnPreparedListener(mp -> {
                synchronized (CinemaPlayer.this) {
                    prepared = true;
                    cachedDurationMs = Math.max(0, mp.getDuration());
                    scanTracksLocked(mp);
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
                    if (cb != null) {
                        String trackNote = audioTracks.size() > 1 ? (" · " + audioTracks.size() + "音轨") : "";
                        cb.onState("3D 影院播放中 (" + videoW + "x" + videoH + trackNote + resumeTag + ")");
                    }
                }
            });
            player.setOnErrorListener((mp, what, extra) -> {
                Log.e(TAG, "MediaPlayer error " + what + "/" + extra);
                if (cb != null) cb.onState("视频解码错误: " + what + "/" + extra + "（建议转码 H.264/HEVC+AAC）");
                return true;
            });
            player.prepareAsync();
            if (cb != null) cb.onState("正在加载视频...");
        } catch (Exception e) {
            Log.e(TAG, "open failed", e);
            if (cb != null) cb.onState("打开视频失败: " + e.getMessage());
        }
    }

    private void scanTracksLocked(MediaPlayer mp) {
        audioTracks.clear();
        currentAudioPos = 0;
        try {
            MediaPlayer.TrackInfo[] infos = mp.getTrackInfo();
            if (infos == null) return;
            int selectedAudio = -1;
            try {
                selectedAudio = mp.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO);
            } catch (Throwable ignored) {}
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

    public synchronized String cycleAudioTrack() {
        if (player == null || !prepared || audioTracks.isEmpty()) {
            return "当前视频无额外可切音轨";
        }
        if (audioTracks.size() == 1) {
            return "仅 1 条音轨 (" + audioTracks.get(0).label + ")";
        }
        currentAudioPos = (currentAudioPos + 1) % audioTracks.size();
        AudioTrackEntry entry = audioTracks.get(currentAudioPos);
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

    public synchronized int loadExternalSrt(Uri srtUri) throws Exception {
        List<SubCue> parsed = new ArrayList<>();
        try (InputStream in = ctx.getContentResolver().openInputStream(srtUri)) {
            if (in == null) throw new IllegalStateException("无法读取字幕文件");
            BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = br.readLine()) != null) {
                Matcher m = SRT_TIME_RE.matcher(line);
                if (!m.find()) continue;
                int startMs = toMs(m.group(1), m.group(2), m.group(3), m.group(4));
                int endMs = toMs(m.group(5), m.group(6), m.group(7), m.group(8));
                StringBuilder body = new StringBuilder();
                while ((line = br.readLine()) != null && !line.trim().isEmpty()) {
                    String clean = line.replaceAll("<[^>]+>", "").trim();
                    if (!clean.isEmpty()) {
                        if (body.length() > 0) body.append('\n');
                        body.append(clean);
                    }
                }
                if (body.length() > 0 && endMs > startMs) {
                    parsed.add(new SubCue(startMs, endMs, body.toString()));
                }
            }
        }
        Collections.sort(parsed);
        externalSubs.clear();
        externalSubs.addAll(parsed);
        subtitlesEnabled = true;
        return parsed.size();
    }

    private static int toMs(String h, String m, String s, String ms) {
        int hi = Integer.parseInt(h);
        int mi = Integer.parseInt(m);
        int si = Integer.parseInt(s);
        String padded = ms.length() == 1 ? (ms + "00") : (ms.length() == 2 ? (ms + "0") : ms);
        int msi = Integer.parseInt(padded);
        return ((hi * 3600 + mi * 60 + si) * 1000) + msi;
    }

    public synchronized boolean toggleSubtitles() {
        subtitlesEnabled = !subtitlesEnabled;
        return subtitlesEnabled;
    }

    public boolean isSubtitlesEnabled() { return subtitlesEnabled; }

    public synchronized int getExternalSubtitleCount() { return externalSubs.size(); }

    public synchronized boolean hasSubtitles() {
        return subtitlesEnabled && prepared && player != null
            && (!externalSubs.isEmpty() || !embeddedSubText.isEmpty());
    }

    public synchronized String getCurrentSubtitleTextAt(int pos) {
        if (!subtitlesEnabled || player == null || !prepared) return "";
        if (!externalSubs.isEmpty()) {
            // Binary search for latest cue with startMs <= pos
            int lo = 0, hi = externalSubs.size() - 1, idx = -1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                if (externalSubs.get(mid).startMs <= pos) {
                    idx = mid;
                    lo = mid + 1;
                } else {
                    hi = mid - 1;
                }
            }
            if (idx >= 0) {
                SubCue c = externalSubs.get(idx);
                if (pos >= c.startMs && pos <= c.endMs) return c.text;
            }
            return "";
        }
        return embeddedSubText;
    }

    public synchronized String getCurrentSubtitleText() {
        if (!subtitlesEnabled || player == null || !prepared) return "";
        if (!externalSubs.isEmpty()) {
            return getCurrentSubtitleTextAt(getPositionMsLocked());
        }
        return embeddedSubText;
    }

    public float computeAspect(int w, int h, int stereoMode) {
        float raw = (h > 0) ? ((float) w / h) : (16f / 9f);
        if (stereoMode == VrEngineNative.STEREO_FULL_SBS) return raw * 0.5f;
        if (stereoMode == VrEngineNative.STEREO_FULL_OU)  return raw * 2.0f;
        // Half-SBS and Half-OU keep original 16:9 / 21:9 aspect ratio
        return raw;
    }

    public float currentAspect(int stereoMode) {
        return computeAspect(videoW, videoH, stereoMode);
    }

    public int getVideoWidth()  { return videoW; }
    public int getVideoHeight() { return videoH; }

    private int getPositionMsLocked() {
        if (player == null || !prepared) return 0;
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
        if (player == null || !prepared) return false;
        if (player.isPlaying()) {
            saveResumePosition(currentMediaKey, getPositionMsLocked(), cachedDurationMs);
            player.pause();
            return false;
        }
        player.start();
        return true;
    }

    public synchronized boolean pauseIfPlaying() {
        if (player == null || !prepared || !player.isPlaying()) return false;
        saveResumePosition(currentMediaKey, getPositionMsLocked(), cachedDurationMs);
        player.pause();
        return true;
    }

    public synchronized void seekDeltaMs(int deltaMs) {
        if (player == null || !prepared) return;
        int dur = Math.max(cachedDurationMs, player.getDuration());
        int target = Math.max(0, Math.min(dur, getPositionMsLocked() + deltaMs));
        player.seekTo(target);
    }

    public synchronized int seekToFraction(float fraction) {
        if (player == null || !prepared) return 0;
        int dur = Math.max(cachedDurationMs, player.getDuration());
        if (dur <= 0) return 0;
        float f = Math.max(0f, Math.min(1f, fraction));
        int target = Math.round(dur * f);
        player.seekTo(target);
        return target;
    }

    public synchronized boolean isPlaying() {
        return player != null && prepared && player.isPlaying();
    }

    public synchronized void stop() {
        if (prepared && currentMediaKey != null) {
            saveResumePosition(currentMediaKey, getPositionMsLocked(), cachedDurationMs);
        }
        prepared = false;
        cachedDurationMs = 0;
        embeddedSubText = "";
        audioTracks.clear();
        currentAudioPos = 0;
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
