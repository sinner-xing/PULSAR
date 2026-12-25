package dev.pulsar.home;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.util.zip.GZIPInputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Enhanced subtitle parser & bilingual formatter for VR Cinema:
 * - Auto-detects encoding: UTF-8 BOM, UTF-16LE/BE BOM, strict UTF-8, or GB18030 (GBK/GB2312) fallback
 * - Parses .srt, .vtt (WebVTT), and .ass/.ssa Dialogue lines (stripping {\...} override tags)
 * - Bilingual CN/EN filtering (ALL / CN_ONLY / EN_ONLY)
 * - Subtitle time offset (ms) + color/size/vertical-position presets
 */
public final class CinemaSubtitleHelper {
    public static final int BILINGUAL_ALL     = 0;
    public static final int BILINGUAL_CN_ONLY = 1;
    public static final int BILINGUAL_EN_ONLY = 2;

    public static final int[] COLOR_PRESETS = {
        0xffffffff, // 白色
        0xffffe066, // 暖黄
        0xff4ee8d2, // 青绿
        0xff9be564, // 柔和绿
    };
    public static final String[] COLOR_NAMES = { "白色", "暖黄", "青绿", "柔绿" };

    private static final Pattern SRT_VTT_TIME_RE = Pattern.compile(
        "(?:(\\d{1,2}):)?(\\d{2}):(\\d{2})[,.](\\d{1,3})\\s*-->\\s*(?:(\\d{1,2}):)?(\\d{2}):(\\d{2})[,.](\\d{1,3})");

    private static final Pattern ASS_TIME_RE = Pattern.compile(
        "(\\d+):(\\d{2}):(\\d{2})\\.(\\d{1,3})");

    public static final class SubCue implements Comparable<SubCue> {
        public final int startMs;
        public final int endMs;
        public final String text;

        public SubCue(int startMs, int endMs, String text) {
            this.startMs = startMs;
            this.endMs = endMs;
            this.text = text;
        }

        @Override public int compareTo(SubCue o) {
            return Integer.compare(this.startMs, o.startMs);
        }
    }

    private CinemaSubtitleHelper() {}

    public static boolean isSubtitleFilename(String name) {
        if (name == null) return false;
        String lo = name.toLowerCase(Locale.ROOT);
        return lo.endsWith(".srt") || lo.endsWith(".ass") || lo.endsWith(".ssa") || lo.endsWith(".vtt");
    }

    /** Decode raw subtitle bytes with automatic BOM / UTF-8 / GB18030 detection. */
    public static String decodeBytes(byte[] raw) {
        if (raw == null || raw.length == 0) return "";
        if (raw.length >= 3 && (raw[0] & 0xff) == 0xEF && (raw[1] & 0xff) == 0xBB && (raw[2] & 0xff) == 0xBF) {
            return new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8);
        }
        if (raw.length >= 2 && (raw[0] & 0xff) == 0xFF && (raw[1] & 0xff) == 0xFE) {
            return new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16LE);
        }
        if (raw.length >= 2 && (raw[0] & 0xff) == 0xFE && (raw[1] & 0xff) == 0xFF) {
            return new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16BE);
        }
        // Strict UTF-8 check first
        try {
            CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
            return dec.decode(ByteBuffer.wrap(raw)).toString();
        } catch (CharacterCodingException ignored) {
            // Fall back to GB18030 (superset of GBK & GB2312) for Chinese subtitles
            try {
                return new String(raw, Charset.forName("GB18030"));
            } catch (Throwable t) {
                return new String(raw, StandardCharsets.UTF_8);
            }
        }
    }

    public static List<SubCue> parseStream(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
        byte[] raw = bos.toByteArray();
        // Transparently decompress gzip-encoded subtitle downloads (magic 0x1F 0x8B)
        if (raw.length >= 2 && (raw[0] & 0xff) == 0x1f && (raw[1] & 0xff) == 0x8b) {
            try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(raw));
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                while ((n = gis.read(buf)) != -1) out.write(buf, 0, n);
                raw = out.toByteArray();
            } catch (IOException ignored) {}
        }
        return parseText(decodeBytes(raw));
    }

    public static List<SubCue> parseText(String content) throws IOException {
        if (content == null || content.trim().isEmpty()) return Collections.emptyList();
        // Normalize CRLF and double-CR line endings (\r\r\n used by many Xunlei/Windows SRT files)
        content = content.replace("\r\r\n", "\n").replace("\r\n", "\n").replace('\r', '\n');
        if (content.contains("[Events]") || content.contains("Dialogue:")) {
            return parseAss(content);
        }
        return parseSrtOrVtt(content);
    }

    private static List<SubCue> parseSrtOrVtt(String content) throws IOException {
        List<SubCue> parsed = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new StringReader(content))) {
            String line;
            while ((line = br.readLine()) != null) {
                Matcher m = SRT_VTT_TIME_RE.matcher(line);
                if (!m.find()) continue;
                int startMs = toMs(m.group(1), m.group(2), m.group(3), m.group(4));
                int endMs = toMs(m.group(5), m.group(6), m.group(7), m.group(8));
                StringBuilder body = new StringBuilder();
                while ((line = br.readLine()) != null && !line.trim().isEmpty()) {
                    String clean = cleanMarkup(line);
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
        return parsed;
    }

    private static List<SubCue> parseAss(String content) throws IOException {
        List<SubCue> parsed = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new StringReader(content))) {
            String line;
            while ((line = br.readLine()) != null) {
                String trimmed = line.trim();
                if (!trimmed.startsWith("Dialogue:")) continue;
                // Format: Dialogue: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
                String rest = trimmed.substring(9).trim();
                String[] parts = rest.split(",", 10);
                if (parts.length < 10) continue;
                int startMs = parseAssTime(parts[1].trim());
                int endMs = parseAssTime(parts[2].trim());
                String rawText = parts[9]
                    .replace("\\N", "\n")
                    .replace("\\n", "\n")
                    .replace("\\h", " ");
                String clean = cleanMarkup(rawText);
                if (!clean.isEmpty() && endMs > startMs) {
                    parsed.add(new SubCue(startMs, endMs, clean));
                }
            }
        }
        Collections.sort(parsed);
        return parsed;
    }

    private static String cleanMarkup(String raw) {
        if (raw == null) return "";
        // Strip ASS {\...} override blocks, empty {} tags, and HTML/VTT <...> tags
        String s = raw.replaceAll("\\{\\\\[^}]*\\}", "")
            .replace("{}", "")
            .replaceAll("<[^>]+>", "");
        String[] lines = s.split("\n");
        LinkedHashSet<String> dedup = new LinkedHashSet<>();
        for (String ln : lines) {
            String t = ln.trim();
            if (!t.isEmpty()) dedup.add(t);
        }
        StringBuilder out = new StringBuilder();
        for (String t : dedup) {
            if (out.length() > 0) out.append('\n');
            out.append(t);
        }
        return out.toString();
    }

    /** Binary search active cue(s) at `posMs - delayMs`, merging overlapping cues cleanly without duplicate lines. */
    public static String lookupAt(List<SubCue> cues, int posMs, int delayMs, int bilingualMode) {
        if (cues == null || cues.isEmpty()) return "";
        int effectivePos = posMs - delayMs;
        int lo = 0, hi = cues.size() - 1, idx = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (cues.get(mid).startMs <= effectivePos) {
                idx = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        if (idx < 0) return "";
        // Collect overlapping cues near idx (handles dual-line ASS tracks) while deduplicating identical lines
        LinkedHashSet<String> uniqueLines = new LinkedHashSet<>();
        int scanStart = Math.max(0, idx - 4);
        for (int i = scanStart; i <= idx; i++) {
            SubCue c = cues.get(i);
            if (effectivePos >= c.startMs && effectivePos <= c.endMs) {
                for (String ln : c.text.split("\n")) {
                    String t = ln.trim();
                    if (!t.isEmpty()) uniqueLines.add(t);
                }
            }
        }
        if (uniqueLines.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String ln : uniqueLines) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(ln);
        }
        return filterBilingual(sb.toString(), bilingualMode);
    }

    /** Filter bilingual subtitles into Chinese-only or English-only when multiple lines are present. */
    public static String filterBilingual(String text, int mode) {
        if (text == null || text.isEmpty() || mode == BILINGUAL_ALL) return text == null ? "" : text;
        String[] lines = text.split("\n");
        if (lines.length <= 1) return text;

        StringBuilder cn = new StringBuilder();
        StringBuilder en = new StringBuilder();
        for (String line : lines) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (containsCjk(t)) {
                if (cn.length() > 0) cn.append('\n');
                cn.append(t);
            } else {
                if (en.length() > 0) en.append('\n');
                en.append(t);
            }
        }
        if (mode == BILINGUAL_CN_ONLY) {
            return cn.length() > 0 ? cn.toString() : text;
        }
        if (mode == BILINGUAL_EN_ONLY) {
            return en.length() > 0 ? en.toString() : text;
        }
        return text;
    }

    public static String bilingualLabel(int mode) {
        switch (mode) {
            case BILINGUAL_CN_ONLY: return "仅中文";
            case BILINGUAL_EN_ONLY: return "仅英文";
            default:                return "双语全部";
        }
    }

    private static boolean containsCjk(String s) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if ((ch >= 0x4E00 && ch <= 0x9FFF) || (ch >= 0x3400 && ch <= 0x4DBF)
                    || (ch >= 0x3000 && ch <= 0x303F) || (ch >= 0xFF00 && ch <= 0xFFEF)) {
                return true;
            }
        }
        return false;
    }

    private static int toMs(String h, String m, String s, String ms) {
        int hi = (h == null || h.isEmpty()) ? 0 : Integer.parseInt(h);
        int mi = Integer.parseInt(m);
        int si = Integer.parseInt(s);
        String padded = ms.length() == 1 ? (ms + "00") : (ms.length() == 2 ? (ms + "0") : ms);
        int msi = Integer.parseInt(padded);
        return ((hi * 3600 + mi * 60 + si) * 1000) + msi;
    }

    private static int parseAssTime(String t) {
        Matcher m = ASS_TIME_RE.matcher(t);
        if (!m.find()) return 0;
        int hi = Integer.parseInt(m.group(1));
        int mi = Integer.parseInt(m.group(2));
        int si = Integer.parseInt(m.group(3));
        String frac = m.group(4);
        int msi = frac.length() == 2 ? Integer.parseInt(frac) * 10
            : (frac.length() == 1 ? Integer.parseInt(frac) * 100 : Integer.parseInt(frac));
        return ((hi * 3600 + mi * 60 + si) * 1000) + msi;
    }
}
