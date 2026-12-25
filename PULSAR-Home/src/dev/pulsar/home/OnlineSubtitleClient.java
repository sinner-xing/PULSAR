package dev.pulsar.home;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Zero-API-key online subtitle search & download client (Xunlei Oracle Subtitle CDN,
 * same fast mainland-China source used by 4XVR / Infuse / VidHub / PotPlayer).
 * Supports automatic matching by filename + cleaned movie title + duration proximity,
 * as well as manual keyword search and switching between candidates.
 */
public final class OnlineSubtitleClient {
    private static final String XUNLEI_SUB_API = "https://api-shoulei-ssl.xunlei.com/oracle/subtitle?name=";
    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36";
    private static final int CONNECT_TIMEOUT_MS = 6000;
    private static final int READ_TIMEOUT_MS = 8000;

    private static final Pattern BRACKET_TAG_RE = Pattern.compile("[\\[【(（][^\\]】)）]*[\\]】)）]");
    private static final Pattern NOISE_TOKENS_RE = Pattern.compile(
        "(?i)\\b(3d|hsbs|sbs|half[-_ ]?sbs|full[-_ ]?sbs|hou|ou|half[-_ ]?ou|vr180|vr360|lr|tb|"
        + "2160p|1080p|720p|480p|4k|8k|uhd|fhd|hd|bluray|blu-ray|bdrip|bdremux|remux|web-dl|webdl|webrip|hdtv|dvdrip|"
        + "x264|x265|h264|h265|hevc|avc|av1|xvid|divx|10bit|8bit|hdr|hdr10|dv|dovi|atmos|dts|dts-hd|truehd|ac3|aac|flac|"
        + "chs|cht|eng|multi|dual)\\b");

    public static final class SubCandidate {
        public final String name;
        public final String url;
        public final String ext;
        public final String langLabel;
        public final int durationMs;
        public final int score;
        public final String extra;
        public int rankScore;

        public SubCandidate(String name, String url, String ext, String langLabel,
                            int durationMs, int score, String extra) {
            this.name = name;
            this.url = url;
            this.ext = ext;
            this.langLabel = langLabel;
            this.durationMs = durationMs;
            this.score = score;
            this.extra = extra;
        }

        public String badgeText(int videoDurationMs) {
            StringBuilder sb = new StringBuilder();
            sb.append(ext.toUpperCase(Locale.ROOT));
            if (!langLabel.isEmpty()) sb.append(" · ").append(langLabel);
            if (durationMs > 0) {
                sb.append(" · ").append(CinemaPlayer.formatTimeMs(durationMs));
                if (videoDurationMs > 60_000) {
                    int diffSec = Math.abs(durationMs - videoDurationMs) / 1000;
                    if (diffSec <= 20) sb.append(" (时长吻合)");
                }
            }
            if (!extra.isEmpty()) sb.append(" ").append(extra);
            return sb.toString();
        }
    }

    private OnlineSubtitleClient() {}

    /** Clean a raw video filename into a readable movie title for broader subtitle matching. */
    public static String cleanTitleQuery(String rawName) {
        if (rawName == null) return "";
        String s = rawName.trim();
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        if (slash >= 0 && slash + 1 < s.length()) s = s.substring(slash + 1);
        int dot = s.lastIndexOf('.');
        if (dot > 0 && s.length() - dot <= 5) s = s.substring(0, dot);
        s = BRACKET_TAG_RE.matcher(s).replaceAll(" ");
        s = s.replace('.', ' ').replace('_', ' ');
        s = NOISE_TOKENS_RE.matcher(s).replaceAll(" ");
        s = s.replaceAll("\\s+", " ").trim();
        return s;
    }

    /**
     * Search online subtitles for a video title/filename.
     * Queries exact filename first (for best release sync), and falls back/merges with cleaned title
     * when fewer than 5 text subtitles are found.
     */
    public static List<SubCandidate> search(String titleOrFilename, int videoDurationMs) throws IOException {
        if (titleOrFilename == null || titleOrFilename.trim().isEmpty()) {
            return Collections.emptyList();
        }
        String raw = titleOrFilename.trim();
        String cleaned = cleanTitleQuery(raw);

        Map<String, SubCandidate> dedup = new LinkedHashMap<>();
        IOException firstErr = null;
        try {
            for (SubCandidate c : queryXunlei(raw)) {
                dedup.putIfAbsent(c.url, c);
            }
        } catch (IOException e) {
            firstErr = e;
        }
        if (dedup.size() < 5 && !cleaned.isEmpty() && !cleaned.equalsIgnoreCase(raw)) {
            try {
                for (SubCandidate c : queryXunlei(cleaned)) {
                    dedup.putIfAbsent(c.url, c);
                }
            } catch (IOException e) {
                if (firstErr == null) firstErr = e;
            }
        }
        if (dedup.isEmpty() && firstErr != null) throw firstErr;

        List<SubCandidate> list = new ArrayList<>(dedup.values());
        for (SubCandidate c : list) {
            c.rankScore = computeRankScore(c, raw, videoDurationMs);
        }
        Collections.sort(list, Comparator.comparingInt((SubCandidate a) -> a.rankScore).reversed());
        return list;
    }

    /** Download a chosen online subtitle and return its raw UTF-8/GBK bytes stream. */
    public static InputStream download(SubCandidate candidate) throws IOException {
        if (candidate == null || candidate.url == null || candidate.url.isEmpty()) {
            throw new IOException("字幕链接为空");
        }
        String cur = candidate.url;
        for (int hops = 0; hops < 4; hops++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(cur).openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", UA);
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) throw new IOException("字幕下载重定向无效");
                cur = new URL(new URL(cur), loc).toString();
                continue;
            }
            if (code < 200 || code >= 300) {
                conn.disconnect();
                throw new IOException("字幕下载失败 (HTTP " + code + ")");
            }
            return conn.getInputStream();
        }
        throw new IOException("字幕下载重定向次数过多");
    }

    private static List<SubCandidate> queryXunlei(String query) throws IOException {
        String url = XUNLEI_SUB_API + URLEncoder.encode(query, "UTF-8");
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestMethod("GET");
        conn.setRequestProperty("User-Agent", UA);
        int code = conn.getResponseCode();
        InputStream in = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
        String body = readUtf8(in);
        conn.disconnect();
        if (code < 200 || code >= 300) {
            throw new IOException("在线字幕搜索失败 (HTTP " + code + ")");
        }
        List<SubCandidate> out = new ArrayList<>();
        try {
            JSONObject root = new JSONObject(body);
            JSONArray arr = root.optJSONArray("data");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it == null) continue;
                String subUrl = it.optString("url", "").trim();
                String name = it.optString("name", "").trim();
                String ext = it.optString("ext", "").trim().toLowerCase(Locale.ROOT);
                if (subUrl.isEmpty()) continue;
                if (ext.isEmpty() && name.contains(".")) {
                    ext = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
                }
                // Only keep text subtitle formats our 3D HUD parser supports
                if (!("srt".equals(ext) || "ass".equals(ext) || "ssa".equals(ext) || "vtt".equals(ext))) {
                    continue;
                }
                if (name.isEmpty()) name = "online_sub_" + (i + 1) + "." + ext;
                StringBuilder langSb = new StringBuilder();
                JSONArray langs = it.optJSONArray("languages");
                if (langs != null) {
                    for (int j = 0; j < langs.length(); j++) {
                        String l = langs.optString(j, "").trim();
                        if (l.isEmpty() || "默认".equals(l)) continue;
                        if (langSb.length() > 0) langSb.append('/');
                        langSb.append(l);
                    }
                }
                int dur = it.optInt("duration", 0);
                int sc = it.optInt("score", 0) + it.optInt("fingerprintf_score", 0);
                String extra = it.optString("extra_name", "").trim();
                String simpleName = it.optString("simple_name", "").trim();
                if (extra.isEmpty() && !simpleName.isEmpty()) extra = simpleName;
                out.add(new SubCandidate(name, subUrl, ext, langSb.toString(), dur, sc, extra));
            }
        } catch (Exception e) {
            throw new IOException("解析在线字幕列表失败: " + e.getMessage());
        }
        return out;
    }

    private static int computeRankScore(SubCandidate c, String rawQuery, int videoDurationMs) {
        int r = c.score;
        String lo = (c.name + " " + c.langLabel + " " + c.extra).toLowerCase(Locale.ROOT);
        if (lo.contains("双语") || lo.contains("中英") || lo.contains("chs&eng") || lo.contains("chs.eng")) {
            r += 170;
        } else if (lo.contains("简") || lo.contains("chs") || lo.contains("zh") || lo.contains("中") || lo.contains("chi")) {
            r += 135;
        } else if (lo.contains("繁") || lo.contains("cht")) {
            r += 100;
        }
        if ("srt".equals(c.ext) || "ass".equals(c.ext)) r += 20;
        // Token overlap bonus against original video filename (e.g. 3d, bluray, web-dl, year, release group)
        if (rawQuery != null && !rawQuery.isEmpty()) {
            String[] toks = rawQuery.toLowerCase(Locale.ROOT).split("[^a-z0-9\\u4e00-\\u9fff]+");
            int overlapBonus = 0;
            for (String tok : toks) {
                if (tok.length() >= 2 && lo.contains(tok)) {
                    overlapBonus += 45;
                    if (overlapBonus >= 225) break;
                }
            }
            r += overlapBonus;
        }
        if (videoDurationMs > 60_000 && c.durationMs > 0) {
            int diffSec = Math.abs(c.durationMs - videoDurationMs) / 1000;
            if (diffSec <= 15) r += 500;
            else if (diffSec <= 60) r += 260;
            else if (diffSec <= 180) r += 100;
            else if (diffSec > 900) r -= 120;
        }
        return r;
    }

    private static String readUtf8(InputStream in) throws IOException {
        if (in == null) return "";
        try (InputStream s = in; ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = s.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toString("UTF-8");
        }
    }
}
