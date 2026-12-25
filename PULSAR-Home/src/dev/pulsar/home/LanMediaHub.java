package dev.pulsar.home;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Locale;

/**
 * Unified protocol dispatcher bridging SMB2/3, WebDAV/WebDAVS, DLNA/UPnP, and FTP/FTPS
 * into CinemaPlayer & LanStreamProxy.
 */
public final class LanMediaHub {
    private LanMediaHub() {}

    /** List entries of a LAN server at the given share/path (or objectId for DLNA). */
    public static List<LanServerConfig.MediaItem> list(LanServerConfig server, String shareName, String pathOrId)
            throws IOException {
        if (server == null) throw new IOException("未指定服务器");
        switch (server.protocol) {
            case LanServerConfig.PROTO_SMB:
                return Smb2Client.list(server, shareName, pathOrId);
            case LanServerConfig.PROTO_WEBDAV:
            case LanServerConfig.PROTO_WEBDAVS:
                return WebDavClient.listDirectory(server, pathOrId);
            case LanServerConfig.PROTO_DLNA:
                return DlnaClient.browse(server, pathOrId);
            case LanServerConfig.PROTO_FTP:
            case LanServerConfig.PROTO_FTPS:
                return FtpClient.listDirectory(server, pathOrId);
            default:
                throw new IOException("不支持的协议: " + server.protocol);
        }
    }

    /** Test connectivity by listing the configured root. Returns number of entries found. */
    public static int testConnection(LanServerConfig server) throws IOException {
        List<LanServerConfig.MediaItem> items = list(server, server.shareOrPath, "");
        return items.size();
    }

    /**
     * Prepare a playback URL suitable for Android MediaPlayer:
     * - DLNA returns its direct HTTP media URL
     * - SMB / WebDAV / WebDAVS / FTP / FTPS are bridged through the local loopback HTTP Range proxy
     */
    public static String resolvePlayableUrl(LanStreamProxy proxy, LanServerConfig server,
                                            LanServerConfig.MediaItem item) throws IOException {
        if (LanServerConfig.PROTO_DLNA.equals(server.protocol)) {
            if (item.directUrl != null && !item.directUrl.isEmpty()) return item.directUrl;
            throw new IOException("DLNA 条目缺少可播放地址");
        }
        LanStreamProxy.SourceFactory factory;
        switch (server.protocol) {
            case LanServerConfig.PROTO_SMB:
                factory = Smb2Client.createProxySource(server, item);
                break;
            case LanServerConfig.PROTO_WEBDAV:
            case LanServerConfig.PROTO_WEBDAVS:
                factory = WebDavClient.createProxySource(server, item);
                break;
            case LanServerConfig.PROTO_FTP:
            case LanServerConfig.PROTO_FTPS:
                factory = FtpClient.createProxySource(server, item);
                break;
            default:
                throw new IOException("不支持的协议: " + server.protocol);
        }
        return proxy.registerSource(factory);
    }

    /** Stable logical resume key (independent of ephemeral loopback proxy ports). */
    public static String buildResumeKey(LanServerConfig server, LanServerConfig.MediaItem item) {
        if (LanServerConfig.PROTO_DLNA.equals(server.protocol)) {
            return "dlna://" + server.host + "/" + (item.directUrl.isEmpty() ? item.path : item.directUrl);
        }
        String sharePart = item.shareName.isEmpty() ? "" : ("/" + item.shareName);
        String p = item.path.startsWith("/") ? item.path : ("/" + item.path);
        return server.protocol + "://" + server.host + ":" + server.effectivePort() + sharePart + p;
    }

    /** Find a same-stem .srt subtitle file in the same directory (if present). */
    public static LanServerConfig.MediaItem findMatchingSubtitle(LanServerConfig.MediaItem videoItem,
                                                                 List<LanServerConfig.MediaItem> siblings) {
        if (videoItem == null || siblings == null || siblings.isEmpty()) return null;
        String base = stripExtension(videoItem.name).toLowerCase(Locale.ROOT);
        String normBase = normalizeSubName(base);
        if (base.isEmpty()) return null;

        LanServerConfig.MediaItem exactMatch = null;
        LanServerConfig.MediaItem prefixMatch = null;
        LanServerConfig.MediaItem normMatch = null;
        LanServerConfig.MediaItem soleSub = null;
        int subCount = 0;
        int videoCount = 0;

        for (LanServerConfig.MediaItem sib : siblings) {
            if (sib == null) continue;
            if (sib.isVideo()) videoCount++;
            if (!sib.isSubtitle()) continue;
            subCount++;
            soleSub = sib;
            String sibBase = stripExtension(sib.name).toLowerCase(Locale.ROOT);
            boolean zh = isChineseSubName(sibBase);
            if (sibBase.equals(base)) {
                exactMatch = sib;
            } else if (sibBase.startsWith(base + ".") || sibBase.startsWith(base + "_")
                    || sibBase.startsWith(base + "-") || sibBase.startsWith(base + " ")) {
                if (prefixMatch == null || zh) prefixMatch = sib;
            } else if (!normBase.isEmpty()) {
                String normSib = normalizeSubName(sibBase);
                if (normSib.equals(normBase) || normSib.startsWith(normBase)) {
                    if (normMatch == null || zh) normMatch = sib;
                }
            }
        }
        if (exactMatch != null) return exactMatch;
        if (prefixMatch != null) return prefixMatch;
        if (normMatch != null) return normMatch;
        // Single-movie folder (or only one subtitle file in the directory): auto-load it!
        if (subCount == 1 && videoCount <= 1) return soleSub;
        return null;
    }

    private static String normalizeSubName(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\s._\\-\\[\\]()（）]+", "");
    }

    private static boolean isChineseSubName(String lower) {
        return lower.contains("chs") || lower.contains("cht") || lower.contains("zh")
            || lower.contains("chi") || lower.contains("sc") || lower.contains("tc")
            || lower.contains("简") || lower.contains("繁") || lower.contains("中");
    }

    public static InputStream openSubtitleStream(LanServerConfig server, LanServerConfig.MediaItem subItem)
            throws IOException {
        switch (server.protocol) {
            case LanServerConfig.PROTO_SMB:
                return Smb2Client.openSubtitleStream(server, subItem);
            case LanServerConfig.PROTO_WEBDAV:
            case LanServerConfig.PROTO_WEBDAVS:
                return WebDavClient.openSubtitleStream(server, subItem.path);
            case LanServerConfig.PROTO_FTP:
            case LanServerConfig.PROTO_FTPS:
                return FtpClient.openSubtitleStream(server, subItem.path);
            default:
                throw new IOException("当前协议不支持读取外挂字幕");
        }
    }

    private static String stripExtension(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }
}
