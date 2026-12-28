package dev.pulsar.home;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Cloud Drive account configuration & local persistence for PULSAR-Home Plan B (pure Java + QR/WebView).
 * Supports all 8 cloud drives from Thru3D-Media-Player:
 * 115, Quark (夸克), Aliyun Drive (阿里云盘), Baidu Netdisk (百度网盘),
 * 123 Cloud Drive (123云盘), OneDrive, PikPak, and Thunder (迅雷云盘).
 */
public final class CloudAccountConfig {
    public static final String PROVIDER_115      = "115";
    public static final String PROVIDER_QUARK    = "quark";
    public static final String PROVIDER_ALIYUN   = "aliyun";
    public static final String PROVIDER_BAIDU    = "baidu";
    public static final String PROVIDER_123PAN   = "123pan";
    public static final String PROVIDER_ONEDRIVE = "onedrive";
    public static final String PROVIDER_PIKPAK   = "pikpak";
    public static final String PROVIDER_THUNDER  = "thunder";
    public static final String PROVIDER_GUANGYA  = "guangya";

    public static final String[] ALL_PROVIDERS = {
        PROVIDER_115, PROVIDER_QUARK, PROVIDER_ALIYUN, PROVIDER_BAIDU,
        PROVIDER_123PAN, PROVIDER_ONEDRIVE, PROVIDER_PIKPAK, PROVIDER_THUNDER,
        PROVIDER_GUANGYA
    };

    private static final String PREFS_NAME = "pulsar_cloud_drives_v1";
    private static final String KEY_ACCOUNTS = "accounts_json";

    public String id = "";
    public String provider = PROVIDER_QUARK;
    public String displayName = "";
    public String cookie = "";
    public String accessToken = "";
    public String refreshToken = "";
    public String driveId = "";
    public String rootFolderId = "";
    public String deviceId = "";
    String guangyaSubject = "";
    interface GuangyaRenewal {
        CloudAccountConfig renew(CloudAccountConfig expired) throws java.io.IOException;
    }
    transient GuangyaRenewal renewGuangya;
    transient java.util.function.Consumer<CloudAccountConfig> saveGuangya;
    public String userAgent = "";
    public long updatedAtMs = 0L;

    public CloudAccountConfig() {}

    public CloudAccountConfig(String provider, String displayName) {
        this.id = UUID.randomUUID().toString();
        this.provider = provider == null ? PROVIDER_QUARK : provider;
        this.displayName = displayName == null ? providerLabel(this.provider) : displayName;
        this.updatedAtMs = System.currentTimeMillis();
    }

    public String defaultRootId() {
        if (rootFolderId != null && !rootFolderId.isEmpty()) return rootFolderId;
        switch (provider) {
            case PROVIDER_115:
            case PROVIDER_QUARK:
            case PROVIDER_123PAN:
                return "0";
            case PROVIDER_ALIYUN:
            case PROVIDER_ONEDRIVE:
                return "root";
            case PROVIDER_BAIDU:
                return "/";
            case PROVIDER_PIKPAK:
            case PROVIDER_THUNDER:
            case PROVIDER_GUANGYA:
            default:
                return "";
        }
    }

    public String summaryLabel() {
        String authMode;
        if (!accessToken.isEmpty() && !refreshToken.isEmpty()) authMode = "OAuth 已登录";
        else if (!accessToken.isEmpty()) authMode = "Token 已登录";
        else if (!refreshToken.isEmpty()) authMode = "RefreshToken";
        else if (!cookie.isEmpty()) authMode = "Cookie 已登录";
        else authMode = "未授权";
        return providerLabel(provider) + " · " + authMode;
    }

    public static String providerLabel(String provider) {
        if (provider == null) return "云盘";
        switch (provider) {
            case PROVIDER_115:      return "115 网盘";
            case PROVIDER_QUARK:    return "夸克网盘";
            case PROVIDER_ALIYUN:   return "阿里云盘";
            case PROVIDER_BAIDU:    return "百度网盘";
            case PROVIDER_123PAN:   return "123 云盘";
            case PROVIDER_ONEDRIVE: return "OneDrive";
            case PROVIDER_PIKPAK:   return "PikPak";
            case PROVIDER_THUNDER:  return "迅雷云盘";
            case PROVIDER_GUANGYA:  return "光鸭云盘";
            default:                return provider;
        }
    }

    public static String providerBadge(String provider) {
        if (provider == null) return "CLOUD";
        switch (provider) {
            case PROVIDER_115:      return "115";
            case PROVIDER_QUARK:    return "夸克";
            case PROVIDER_ALIYUN:   return "阿里";
            case PROVIDER_BAIDU:    return "百度";
            case PROVIDER_123PAN:   return "123";
            case PROVIDER_ONEDRIVE: return "OD";
            case PROVIDER_PIKPAK:   return "PP";
            case PROVIDER_THUNDER:  return "迅雷";
            case PROVIDER_GUANGYA:  return "光鸭";
            default:                return provider;
        }
    }

    public static boolean supportsNativeQr(String provider) {
        return PROVIDER_115.equals(provider)
            || PROVIDER_ALIYUN.equals(provider)
            || PROVIDER_ONEDRIVE.equals(provider);
    }

    public static String webLoginUrl(String provider) {
        if (provider == null) return "https://pan.quark.cn/";
        switch (provider) {
            case PROVIDER_115:      return "https://115.com/";
            case PROVIDER_QUARK:    return "https://pan.quark.cn/";
            case PROVIDER_ALIYUN:   return "https://www.alipan.com/drive/home";
            case PROVIDER_BAIDU:    return "https://pan.baidu.com/disk/main";
            case PROVIDER_123PAN:   return "https://www.123pan.com/";
            case PROVIDER_ONEDRIVE: return "https://onedrive.live.com/";
            case PROVIDER_PIKPAK:   return "https://mypikpak.com/drive/all";
            case PROVIDER_THUNDER:  return "https://pan.xunlei.com/";
            case PROVIDER_GUANGYA:  return "https://www.guangyapan.com/";
            default:                return "https://pan.quark.cn/";
        }
    }

    public static String loginHint(String provider) {
        if (provider == null) return "";
        switch (provider) {
            case PROVIDER_115:
                return "推荐「原生扫码登录」（手机 115 App 扫一扫即得 Cookie），也支持网页登录或手动粘贴 UID/CID/SEID Cookie";
            case PROVIDER_QUARK:
                return "推荐「内置网页/扫码登录」登录 pan.quark.cn（自动提取 Cookie），或粘贴浏览器 Cookie";
            case PROVIDER_ALIYUN:
                return "推荐「原生扫码登录」（手机阿里云盘 App 扫一扫即得 RefreshToken），也支持网页登录或粘贴 refresh_token";
            case PROVIDER_BAIDU:
                return "推荐「内置网页/扫码登录」登录 pan.baidu.com（自动提取 BDUSS/STOKEN），或粘贴 Open API access_token";
            case PROVIDER_123PAN:
                return "支持「内置网页登录」自动提取 authorToken，或直接粘贴 Bearer Token";
            case PROVIDER_ONEDRIVE:
                return "推荐「原生扫码 / 设备码登录」（Microsoft OAuth），或粘贴 Graph access_token";
            case PROVIDER_PIKPAK:
                return "支持「内置网页登录」自动提取 PikPak Token，或粘贴 Bearer Token / refresh_token";
            case PROVIDER_THUNDER:
                return "支持「内置网页/扫码登录」自动提取迅雷云盘 Token，或手动粘贴 Token";
            case PROVIDER_GUANGYA:
                return "支持「内置网页/扫码登录」登录 guangyapan.com 自动提取 Token，或手动粘贴 Bearer Token";
            default:
                return "";
        }
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id == null ? "" : id);
            o.put("provider", provider == null ? "" : provider);
            o.put("displayName", displayName == null ? "" : displayName);
            o.put("cookie", cookie == null ? "" : cookie);
            o.put("accessToken", accessToken == null ? "" : accessToken);
            o.put("refreshToken", refreshToken == null ? "" : refreshToken);
            o.put("driveId", driveId == null ? "" : driveId);
            o.put("rootFolderId", rootFolderId == null ? "" : rootFolderId);
            if (PROVIDER_GUANGYA.equals(provider)) o.put("guangyaSubject", guangyaSubject);
            o.put("deviceId", deviceId == null ? "" : deviceId);
            o.put("userAgent", userAgent == null ? "" : userAgent);
            o.put("updatedAtMs", updatedAtMs);
        } catch (Exception ignored) {}
        return o;
    }

    public static CloudAccountConfig fromJson(JSONObject o) {
        if (o == null) return null;
        CloudAccountConfig c = new CloudAccountConfig();
        c.id = o.optString("id", "");
        if (c.id.isEmpty()) c.id = UUID.randomUUID().toString();
        c.provider = o.optString("provider", PROVIDER_QUARK);
        c.displayName = o.optString("displayName", providerLabel(c.provider));
        c.cookie = o.optString("cookie", "");
        c.accessToken = o.optString("accessToken", "");
        c.refreshToken = o.optString("refreshToken", "");
        c.driveId = o.optString("driveId", "");
        c.rootFolderId = o.optString("rootFolderId", "");
        c.guangyaSubject = o.optString("guangyaSubject","");
        c.deviceId = o.optString("deviceId", "");
        c.userAgent = o.optString("userAgent", "");
        c.updatedAtMs = o.optLong("updatedAtMs", 0L);
        return c;
    }

    public static List<CloudAccountConfig> loadAll(Context ctx) {
        List<CloudAccountConfig> out = new ArrayList<>();
        if (ctx == null) return out;
        SharedPreferences sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String raw = sp.getString(KEY_ACCOUNTS, "[]");
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                CloudAccountConfig c = fromJson(arr.optJSONObject(i));
                if (c != null) out.add(c);
            }
        } catch (Exception ignored) {}
        return out;
    }

    public static void saveAll(Context ctx, List<CloudAccountConfig> accounts) {
        if (ctx == null) return;
        JSONArray arr = new JSONArray();
        if (accounts != null) {
            for (CloudAccountConfig c : accounts) {
                if (c != null) arr.put(c.toJson());
            }
        }
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_ACCOUNTS, arr.toString()).apply();
    }

    public static void upsert(Context ctx, CloudAccountConfig account) {
        if (ctx == null || account == null) return;
        if (account.id == null || account.id.isEmpty()) account.id = UUID.randomUUID().toString();
        account.updatedAtMs = System.currentTimeMillis();
        List<CloudAccountConfig> list = loadAll(ctx);
        boolean replaced = false;
        for (int i = 0; i < list.size(); i++) {
            if (account.id.equals(list.get(i).id)) {
                list.set(i, account);
                replaced = true;
                break;
            }
        }
        if (!replaced) list.add(0, account);
        saveAll(ctx, list);
    }

    public static void remove(Context ctx, String accountId) {
        if (ctx == null || accountId == null) return;
        List<CloudAccountConfig> list = loadAll(ctx);
        for (int i = list.size() - 1; i >= 0; i--) {
            if (accountId.equals(list.get(i).id)) list.remove(i);
        }
        saveAll(ctx, list);
    }

    public static CloudAccountConfig findById(Context ctx, String accountId) {
        if (ctx == null || accountId == null) return null;
        for (CloudAccountConfig c : loadAll(ctx)) {
            if (accountId.equals(c.id)) return c;
        }
        return null;
    }
}
