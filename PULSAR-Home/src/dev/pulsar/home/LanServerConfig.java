package dev.pulsar.home;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Data models and JSON SharedPreferences persistence for LAN media servers,
 * browsed items, and saved network stream URLs.
 */
public final class LanServerConfig {
    public static final String PROTO_SMB     = "smb";
    public static final String PROTO_WEBDAV  = "webdav";
    public static final String PROTO_WEBDAVS = "webdavs";
    public static final String PROTO_DLNA    = "dlna";
    public static final String PROTO_FTP     = "ftp";
    public static final String PROTO_FTPS    = "ftps";

    public String id;
    public String protocol;      // smb / webdav / webdavs / dlna / ftp / ftps
    public String name;          // display name
    public String host;          // IPv4, hostname, or full control/base URL for DLNA
    public int port;             // 0 = default port for protocol
    public String shareOrPath;   // SMB share (optional: blank lists shares) or WebDAV/FTP base path
    public String domain;        // SMB domain/workgroup (optional)
    public String username;      // blank for anonymous
    public String password;
    public boolean anonymous;
    public boolean allowSelfSigned; // WebDAVS / FTPS self-signed LAN certificate
    public String dlnaControlUrl;   // resolved ContentDirectory SOAP control URL for DLNA
    public boolean discovered;      // runtime flag: auto-discovered vs manually saved

    public LanServerConfig() {
        this.id = UUID.randomUUID().toString();
        this.protocol = PROTO_SMB;
        this.name = "";
        this.host = "";
        this.port = 0;
        this.shareOrPath = "";
        this.domain = "";
        this.username = "";
        this.password = "";
        this.anonymous = true;
        this.allowSelfSigned = true;
        this.dlnaControlUrl = "";
    }

    public int effectivePort() {
        if (port > 0) return port;
        switch (protocol) {
            case PROTO_SMB:     return 445;
            case PROTO_WEBDAV:  return 80;
            case PROTO_WEBDAVS: return 443;
            case PROTO_FTP:
            case PROTO_FTPS:    return 21;
            default:            return 80;
        }
    }

    public String protocolLabel() {
        switch (protocol) {
            case PROTO_SMB:     return "SMB";
            case PROTO_WEBDAV:  return "WebDAV";
            case PROTO_WEBDAVS: return "WebDAVS";
            case PROTO_DLNA:    return "DLNA";
            case PROTO_FTP:     return "FTP";
            case PROTO_FTPS:    return "FTPS";
            default:            return protocol.toUpperCase(Locale.ROOT);
        }
    }

    public String displayTitle() {
        if (name != null && !name.trim().isEmpty()) return name.trim();
        return protocolLabel() + " · " + host;
    }

    public String endpointSummary() {
        if (PROTO_DLNA.equals(protocol)) {
            return "DLNA · " + (host == null ? "" : host);
        }
        StringBuilder sb = new StringBuilder();
        sb.append(protocolLabel()).append(" · ").append(host);
        if (port > 0) sb.append(':').append(port);
        if (shareOrPath != null && !shareOrPath.trim().isEmpty()) {
            String p = shareOrPath.trim();
            if (!p.startsWith("/")) sb.append('/');
            sb.append(p);
        }
        if (!anonymous && username != null && !username.isEmpty()) {
            sb.append(" (").append(username).append(')');
        }
        return sb.toString();
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("protocol", protocol);
            o.put("name", name);
            o.put("host", host);
            o.put("port", port);
            o.put("shareOrPath", shareOrPath);
            o.put("domain", domain);
            o.put("username", username);
            o.put("password", password);
            o.put("anonymous", anonymous);
            o.put("allowSelfSigned", allowSelfSigned);
            o.put("dlnaControlUrl", dlnaControlUrl);
        } catch (Throwable ignored) {}
        return o;
    }

    public static LanServerConfig fromJson(JSONObject o) {
        LanServerConfig c = new LanServerConfig();
        if (o == null) return c;
        c.id = o.optString("id", c.id);
        c.protocol = o.optString("protocol", PROTO_SMB);
        c.name = o.optString("name", "");
        c.host = o.optString("host", "");
        c.port = o.optInt("port", 0);
        c.shareOrPath = o.optString("shareOrPath", "");
        c.domain = o.optString("domain", "");
        c.username = o.optString("username", "");
        c.password = o.optString("password", "");
        c.anonymous = o.optBoolean("anonymous", true);
        c.allowSelfSigned = o.optBoolean("allowSelfSigned", true);
        c.dlnaControlUrl = o.optString("dlnaControlUrl", "");
        return c;
    }

    /** Unified media or folder entry returned by any LAN protocol browser. */
    public static final class MediaItem {
        public final String name;
        public final String path;       // relative path, full URL (WebDAV), or ObjectID (DLNA)
        public final boolean directory;
        public final long sizeBytes;
        public final String directUrl;  // non-empty for DLNA/HTTP direct streams
        public final String mimeType;
        public final String shareName;  // non-empty for SMB share/file entries

        public MediaItem(String name, String path, boolean directory, long sizeBytes,
                         String directUrl, String mimeType, String shareName) {
            this.name = name == null ? "" : name;
            this.path = path == null ? "" : path;
            this.directory = directory;
            this.sizeBytes = sizeBytes;
            this.directUrl = directUrl == null ? "" : directUrl;
            this.mimeType = mimeType == null ? "" : mimeType;
            this.shareName = shareName == null ? "" : shareName;
        }

        public boolean isVideo() {
            if (directory) return false;
            if (mimeType.toLowerCase(Locale.ROOT).startsWith("video/")) return true;
            return isVideoFilename(name);
        }

        public boolean isSubtitle() {
            if (directory) return false;
            return CinemaSubtitleHelper.isSubtitleFilename(name);
        }

        public String formattedSize() {
            if (directory) return "文件夹";
            if (sizeBytes <= 0) return "";
            if (sizeBytes >= 1024L * 1024L * 1024L) {
                return String.format(Locale.ROOT, "%.2f GB", sizeBytes / (1024.0 * 1024.0 * 1024.0));
            }
            if (sizeBytes >= 1024L * 1024L) {
                return String.format(Locale.ROOT, "%.1f MB", sizeBytes / (1024.0 * 1024.0));
            }
            if (sizeBytes >= 1024L) {
                return String.format(Locale.ROOT, "%.0f KB", sizeBytes / 1024.0);
            }
            return sizeBytes + " B";
        }
    }

    public static boolean isVideoFilename(String name) {
        if (name == null) return false;
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot + 1 >= name.length()) return false;
        String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        switch (ext) {
            case "mp4": case "mkv": case "mov": case "m4v": case "webm":
            case "avi": case "ts": case "m2ts": case "mts": case "flv":
            case "wmv": case "asf": case "3gp": case "mpg": case "mpeg":
            case "vob": case "rmvb": case "rm": case "ogv": case "m3u8": case "iso":
                return true;
            default:
                return false;
        }
    }

    public static String guessMimeType(String filename) {
        if (filename == null) return "application/octet-stream";
        int dot = filename.lastIndexOf('.');
        if (dot < 0) return "video/mp4";
        String ext = filename.substring(dot + 1).toLowerCase(Locale.ROOT);
        switch (ext) {
            case "mp4": case "m4v": return "video/mp4";
            case "mkv":             return "video/x-matroska";
            case "webm":            return "video/webm";
            case "mov":             return "video/quicktime";
            case "ts": case "m2ts": case "mts": return "video/mp2t";
            case "avi":             return "video/x-msvideo";
            case "flv":             return "video/x-flv";
            case "wmv":             return "video/x-ms-wmv";
            case "3gp":             return "video/3gpp";
            case "mpg": case "mpeg": return "video/mpeg";
            case "m3u8":            return "application/vnd.apple.mpegurl";
            case "srt":             return "application/x-subrip";
            default:                return "application/octet-stream";
        }
    }

    /** Saved network stream bookmark/history entry. */
    public static final class StreamEntry {
        public final String name;
        public final String url;
        public final long lastUsedMs;

        public StreamEntry(String name, String url, long lastUsedMs) {
            this.name = name == null ? "" : name;
            this.url = url == null ? "" : url;
            this.lastUsedMs = lastUsedMs;
        }
    }

    /** Persistent store for saved LAN servers and stream URLs. */
    public static final class Store {
        private static final String PREFS = "pulsar_lan_media";
        private static final String KEY_SERVERS = "servers_json";
        private static final String KEY_STREAMS = "streams_json";
        private static final int MAX_STREAMS = 30;

        public static List<LanServerConfig> loadServers(Context ctx) {
            List<LanServerConfig> out = new ArrayList<>();
            SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String raw = sp.getString(KEY_SERVERS, "[]");
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    out.add(LanServerConfig.fromJson(arr.optJSONObject(i)));
                }
            } catch (Throwable ignored) {}
            return out;
        }

        public static void saveServers(Context ctx, List<LanServerConfig> servers) {
            JSONArray arr = new JSONArray();
            if (servers != null) {
                for (LanServerConfig c : servers) {
                    arr.put(c.toJson());
                }
            }
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_SERVERS, arr.toString()).apply();
        }

        public static void upsertServer(Context ctx, LanServerConfig server) {
            List<LanServerConfig> list = loadServers(ctx);
            boolean replaced = false;
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).id.equals(server.id)) {
                    list.set(i, server);
                    replaced = true;
                    break;
                }
            }
            if (!replaced) list.add(0, server);
            saveServers(ctx, list);
        }

        public static void deleteServer(Context ctx, String serverId) {
            List<LanServerConfig> list = loadServers(ctx);
            for (int i = list.size() - 1; i >= 0; i--) {
                if (list.get(i).id.equals(serverId)) list.remove(i);
            }
            saveServers(ctx, list);
        }

        public static List<StreamEntry> loadStreams(Context ctx) {
            List<StreamEntry> out = new ArrayList<>();
            SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String raw = sp.getString(KEY_STREAMS, "[]");
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String url = o.optString("url", "");
                    if (url.isEmpty()) continue;
                    out.add(new StreamEntry(o.optString("name", ""), url, o.optLong("ts", 0L)));
                }
            } catch (Throwable ignored) {}
            return out;
        }

        public static void recordStream(Context ctx, String name, String url) {
            if (url == null || url.trim().isEmpty()) return;
            String clean = url.trim();
            List<StreamEntry> list = loadStreams(ctx);
            for (int i = list.size() - 1; i >= 0; i--) {
                if (clean.equals(list.get(i).url)) list.remove(i);
            }
            String label = (name != null && !name.trim().isEmpty()) ? name.trim() : deriveStreamLabel(clean);
            list.add(0, new StreamEntry(label, clean, System.currentTimeMillis()));
            while (list.size() > MAX_STREAMS) list.remove(list.size() - 1);
            saveStreams(ctx, list);
        }

        public static void deleteStream(Context ctx, String url) {
            List<StreamEntry> list = loadStreams(ctx);
            for (int i = list.size() - 1; i >= 0; i--) {
                if (url.equals(list.get(i).url)) list.remove(i);
            }
            saveStreams(ctx, list);
        }

        private static void saveStreams(Context ctx, List<StreamEntry> list) {
            JSONArray arr = new JSONArray();
            for (StreamEntry e : list) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("name", e.name);
                    o.put("url", e.url);
                    o.put("ts", e.lastUsedMs);
                    arr.put(o);
                } catch (Throwable ignored) {}
            }
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_STREAMS, arr.toString()).apply();
        }

        private static String deriveStreamLabel(String url) {
            int q = url.indexOf('?');
            String base = q >= 0 ? url.substring(0, q) : url;
            int slash = base.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < base.length()) {
                return base.substring(slash + 1);
            }
            return url;
        }
    }
}
