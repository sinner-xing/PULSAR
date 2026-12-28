package dev.pulsar.home;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Cinema playback queue, loop mode controller, and unified playback history
 * (local content:// URIs, LAN SMB/WebDAV/DLNA/FTP items, and network streams).
 */
public final class CinemaPlaylistStore {
    public static final int LOOP_SEQUENTIAL    = 0; // 顺序连播
    public static final int LOOP_SINGLE        = 1; // 单片循环
    public static final int LOOP_STOP_AFTER    = 2; // 播完停止
    public static final int LOOP_SHUFFLE       = 3; // 随机循环

    public static final String KIND_LOCAL  = "local";
    public static final String KIND_STREAM = "stream";
    public static final String KIND_LAN    = "lan";
    public static final String KIND_CLOUD  = "cloud";

    public static final class QueueItem {
        public final String kind;      // local / stream / lan / cloud
        public final String title;
        public final String uriOrUrl;  // local content URI or HTTP stream URL
        public final LanServerConfig lanServer;
        public final CloudAccountConfig cloudAccount;
        public final LanServerConfig.MediaItem lanItem;
        public final List<LanServerConfig.MediaItem> lanSiblings;

        public QueueItem(String kind, String title, String uriOrUrl,
                         LanServerConfig lanServer, LanServerConfig.MediaItem lanItem,
                         List<LanServerConfig.MediaItem> lanSiblings) {
            this(kind, title, uriOrUrl, lanServer, null, lanItem, lanSiblings);
        }

        public QueueItem(String kind, String title, String uriOrUrl,
                         LanServerConfig lanServer, CloudAccountConfig cloudAccount,
                         LanServerConfig.MediaItem lanItem,
                         List<LanServerConfig.MediaItem> lanSiblings) {
            this.kind = kind;
            this.title = title == null ? "" : title;
            this.uriOrUrl = uriOrUrl == null ? "" : uriOrUrl;
            this.lanServer = lanServer;
            this.cloudAccount = cloudAccount;
            this.lanItem = lanItem;
            this.lanSiblings = lanSiblings;
        }
    }

    public static final class HistoryEntry {
        public final String kind;
        public final String title;
        public final String summary;
        public final String uriOrUrl;
        public final LanServerConfig lanServer;
        public final CloudAccountConfig cloudAccount;
        public final LanServerConfig.MediaItem lanItem;
        public final long timestampMs;

        public HistoryEntry(String kind, String title, String summary, String uriOrUrl,
                            LanServerConfig lanServer, LanServerConfig.MediaItem lanItem, long timestampMs) {
            this(kind, title, summary, uriOrUrl, lanServer, null, lanItem, timestampMs);
        }

        public HistoryEntry(String kind, String title, String summary, String uriOrUrl,
                            LanServerConfig lanServer, CloudAccountConfig cloudAccount,
                            LanServerConfig.MediaItem lanItem, long timestampMs) {
            this.kind = kind;
            this.title = title;
            this.summary = summary;
            this.uriOrUrl = uriOrUrl;
            this.lanServer = lanServer;
            this.cloudAccount = cloudAccount;
            this.lanItem = lanItem;
            this.timestampMs = timestampMs;
        }
    }

    private final List<QueueItem> queue = new ArrayList<>();
    private int currentIndex = -1;
    private int loopMode = LOOP_SEQUENTIAL;
    private final Random rng = new Random();

    public synchronized void setQueue(List<QueueItem> items, int startIndex) {
        queue.clear();
        if (items != null) queue.addAll(items);
        if (queue.isEmpty()) {
            currentIndex = -1;
        } else {
            currentIndex = Math.max(0, Math.min(startIndex, queue.size() - 1));
        }
    }

    public synchronized void setSingle(QueueItem item) {
        queue.clear();
        if (item != null) {
            queue.add(item);
            currentIndex = 0;
        } else {
            currentIndex = -1;
        }
    }

    public synchronized int size() { return queue.size(); }
    public synchronized int currentIndex() { return currentIndex; }

    public synchronized QueueItem current() {
        return (currentIndex >= 0 && currentIndex < queue.size()) ? queue.get(currentIndex) : null;
    }

    public synchronized String summaryLabel() {
        if (queue.size() <= 1) return loopModeLabel(loopMode);
        return (currentIndex + 1) + "/" + queue.size() + " · " + loopModeLabel(loopMode);
    }

    public synchronized int getLoopMode() { return loopMode; }
    public synchronized void setLoopMode(int mode) { this.loopMode = ((mode % 4) + 4) % 4; }
    public synchronized int cycleLoopMode() {
        loopMode = (loopMode + 1) % 4;
        return loopMode;
    }

    public static String loopModeLabel(int mode) {
        switch (mode) {
            case LOOP_SINGLE:     return "单片循环";
            case LOOP_STOP_AFTER: return "播完停止";
            case LOOP_SHUFFLE:    return "随机循环";
            default:              return "顺序连播";
        }
    }

    /** Advance on manual "Next" tap. */
    public synchronized QueueItem nextManual() {
        if (queue.isEmpty()) return null;
        if (queue.size() == 1) return queue.get(0);
        if (loopMode == LOOP_SHUFFLE) {
            int cand = currentIndex;
            for (int i = 0; i < 6 && cand == currentIndex; i++) cand = rng.nextInt(queue.size());
            currentIndex = cand;
        } else {
            currentIndex = (currentIndex + 1) % queue.size();
        }
        return queue.get(currentIndex);
    }

    /** Go back on manual "Previous" tap. */
    public synchronized QueueItem prevManual() {
        if (queue.isEmpty()) return null;
        if (queue.size() == 1) return queue.get(0);
        currentIndex = (currentIndex - 1 + queue.size()) % queue.size();
        return queue.get(currentIndex);
    }

    /** Decide next item when current video finishes naturally (returns null if playback should stop). */
    public synchronized QueueItem nextOnCompletion() {
        if (queue.isEmpty()) return null;
        switch (loopMode) {
            case LOOP_SINGLE:
                return current();
            case LOOP_STOP_AFTER:
                return null;
            case LOOP_SHUFFLE:
                if (queue.size() == 1) return queue.get(0);
                int cand = currentIndex;
                for (int i = 0; i < 6 && cand == currentIndex; i++) cand = rng.nextInt(queue.size());
                currentIndex = cand;
                return queue.get(currentIndex);
            case LOOP_SEQUENTIAL:
            default:
                if (queue.size() == 1) return null;
                if (currentIndex + 1 < queue.size()) {
                    currentIndex++;
                    return queue.get(currentIndex);
                }
                return null;
        }
    }

    // =========================================================================
    // Persistent Unified Playback History (SharedPreferences JSON)
    // =========================================================================

    private static final String HIST_PREFS = "pulsar_cinema_history";
    private static final String KEY_HIST = "history_json";
    private static final int MAX_HIST = 40;

    public static void recordHistory(Context ctx, QueueItem item) {
        if (ctx == null || item == null || item.title.isEmpty()) return;
        String summary;
        String dedupKey;
        if (KIND_LAN.equals(item.kind) && item.lanServer != null && item.lanItem != null) {
            summary = "[" + item.lanServer.protocolLabel() + "] " + item.lanServer.displayTitle();
            dedupKey = LanMediaHub.buildResumeKey(item.lanServer, item.lanItem);
        } else if (KIND_CLOUD.equals(item.kind) && item.cloudAccount != null && item.lanItem != null) {
            summary = "[" + CloudAccountConfig.providerBadge(item.cloudAccount.provider) + "] " + item.cloudAccount.displayName;
            dedupKey = CloudDriveClient.buildResumeKey(item.cloudAccount, item.lanItem);
        } else if (KIND_STREAM.equals(item.kind)) {
            summary = "网络串流 · " + item.uriOrUrl;
            dedupKey = item.uriOrUrl;
        } else {
            summary = "本地视频";
            dedupKey = item.uriOrUrl;
        }

        List<HistoryEntry> list = loadHistory(ctx);
        for (int i = list.size() - 1; i >= 0; i--) {
            HistoryEntry e = list.get(i);
            String k;
            if (KIND_LAN.equals(e.kind) && e.lanServer != null && e.lanItem != null) {
                k = LanMediaHub.buildResumeKey(e.lanServer, e.lanItem);
            } else if (KIND_CLOUD.equals(e.kind) && e.cloudAccount != null && e.lanItem != null) {
                k = CloudDriveClient.buildResumeKey(e.cloudAccount, e.lanItem);
            } else {
                k = e.uriOrUrl;
            }
            if (dedupKey.equals(k)) list.remove(i);
        }
        list.add(0, new HistoryEntry(item.kind, item.title, summary, item.uriOrUrl,
            item.lanServer, item.cloudAccount, item.lanItem, System.currentTimeMillis()));
        while (list.size() > MAX_HIST) list.remove(list.size() - 1);
        saveHistory(ctx, list);
    }

    public static List<HistoryEntry> loadHistory(Context ctx) {
        List<HistoryEntry> out = new ArrayList<>();
        if (ctx == null) return out;
        String raw = ctx.getSharedPreferences(HIST_PREFS, Context.MODE_PRIVATE).getString(KEY_HIST, "[]");
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String kind = o.optString("kind", KIND_LOCAL);
                String title = o.optString("title", "");
                if (title.isEmpty()) continue;
                String summary = o.optString("summary", "");
                String uri = o.optString("uri", "");
                long ts = o.optLong("ts", 0L);
                LanServerConfig srv = o.has("lanServer") ? LanServerConfig.fromJson(o.optJSONObject("lanServer")) : null;
                CloudAccountConfig cloudAcc = o.has("cloudAccount") ? CloudAccountConfig.fromJson(o.optJSONObject("cloudAccount")) : null;
                LanServerConfig.MediaItem mi = null;
                if (o.has("lanItem")) {
                    JSONObject io = o.optJSONObject("lanItem");
                    if (io != null) {
                        mi = new LanServerConfig.MediaItem(
                            io.optString("name", title),
                            io.optString("path", ""),
                            false,
                            io.optLong("size", -1L),
                            io.optString("directUrl", ""),
                            io.optString("mime", ""),
                            io.optString("share", ""));
                    }
                }
                out.add(new HistoryEntry(kind, title, summary, uri, srv, cloudAcc, mi, ts));
            }
        } catch (Throwable ignored) {}
        return out;
    }

    public static void clearHistory(Context ctx) {
        if (ctx != null) {
            ctx.getSharedPreferences(HIST_PREFS, Context.MODE_PRIVATE).edit().remove(KEY_HIST).apply();
        }
    }

    private static void saveHistory(Context ctx, List<HistoryEntry> list) {
        JSONArray arr = new JSONArray();
        for (HistoryEntry e : list) {
            try {
                JSONObject o = new JSONObject();
                o.put("kind", e.kind);
                o.put("title", e.title);
                o.put("summary", e.summary);
                o.put("uri", e.uriOrUrl);
                o.put("ts", e.timestampMs);
                if (e.lanServer != null) o.put("lanServer", e.lanServer.toJson());
                if (e.cloudAccount != null) {
                    CloudAccountConfig a = e.cloudAccount;
                    if (CloudAccountConfig.PROVIDER_GUANGYA.equals(a.provider)) {
                        o.put("cloudAccount", new JSONObject().put("provider",a.provider).put("id",a.id));
                    } else o.put("cloudAccount", a.toJson());
                }
                if (e.lanItem != null) {
                    JSONObject io = new JSONObject();
                    io.put("name", e.lanItem.name);
                    io.put("path", e.lanItem.path);
                    io.put("size", e.lanItem.sizeBytes);
                    io.put("directUrl", e.lanItem.directUrl);
                    io.put("mime", e.lanItem.mimeType);
                    io.put("share", e.lanItem.shareName);
                    o.put("lanItem", io);
                }
                arr.put(o);
            } catch (Throwable ignored) {}
        }
        ctx.getSharedPreferences(HIST_PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_HIST, arr.toString()).apply();
    }
}
