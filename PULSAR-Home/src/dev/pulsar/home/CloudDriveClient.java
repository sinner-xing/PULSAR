package dev.pulsar.home;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java direct Cloud Drive client (Plan B — zero Go/OpenList native binary, zero external JARs).
 * Supports QR-code login, token refresh, directory browsing, subtitle reading, and Range-proxied
 * VR Cinema playback for all 8 cloud drives supported by Thru3D-Media-Player:
 * 115, Quark, Aliyun Drive, Baidu Netdisk, 123 Cloud Drive, OneDrive, PikPak, Thunder.
 */
public final class CloudDriveClient {
    private static final int CONNECT_TIMEOUT_MS = 12_000;
    private static final int READ_TIMEOUT_MS    = 20_000;

    public static final String UA_DESKTOP =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";
    public static final String UA_QUARK_PC =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
        + "quark-cloud-drive/2.5.20 Chrome/100.0.4896.160 Electron/18.3.5.4-b478491100 Safari/537.36 Channel/pckk_other_ch";
    public static final String UA_115 =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) 115Browser/27.0.5.7 Chrome/110.0.0.0 Safari/537.36";
    public static final String UA_BAIDU = "pan.baidu.com";

    // Public Microsoft Graph / OneDrive multi-tenant device-code client ID (Graph Explorer / rclone-style public client)
    private static final String ONEDRIVE_PUBLIC_CLIENT_ID = "b15665d9-eda6-4092-8539-0eec376afd59";
    private static final String PIKPAK_CLIENT_ID = "YUMx5nI8ZU8Ap8pm";

    /** Optional per-provider base URL override for unit testing against loopback mock servers. */
    static final Map<String, String> TEST_BASE_OVERRIDES = new HashMap<>();

    private CloudDriveClient() {}

    // =========================================================================
    // QR Code Login Session & Polling
    // =========================================================================

    public static final class QrLoginSession {
        public final String provider;
        public final String qrContent;     // URL/payload to render into QR code
        public final String userCode;      // Optional short code (e.g. OneDrive device code)
        public final String uid;           // 115 uid / Aliyun ck / OneDrive device_code
        public final String time;          // 115 time / Aliyun t
        public final String sign;          // 115 sign
        public final int intervalSec;
        public final String hintText;

        public QrLoginSession(String provider, String qrContent, String userCode,
                              String uid, String time, String sign, int intervalSec, String hintText) {
            this.provider = provider;
            this.qrContent = qrContent == null ? "" : qrContent;
            this.userCode = userCode == null ? "" : userCode;
            this.uid = uid == null ? "" : uid;
            this.time = time == null ? "" : time;
            this.sign = sign == null ? "" : sign;
            this.intervalSec = Math.max(2, intervalSec);
            this.hintText = hintText == null ? "" : hintText;
        }
    }

    public static final class QrPollResult {
        public static final int STATE_WAITING   = 0;
        public static final int STATE_SCANNED   = 1;
        public static final int STATE_CONFIRMED = 2;
        public static final int STATE_EXPIRED   = 3;
        public static final int STATE_ERROR     = 4;

        public final int state;
        public final String message;
        public final CloudAccountConfig account; // non-null when STATE_CONFIRMED

        public QrPollResult(int state, String message, CloudAccountConfig account) {
            this.state = state;
            this.message = message == null ? "" : message;
            this.account = account;
        }
    }

    public static final class ResolvedStream {
        public final String url;
        public final Map<String, String> headers;
        public final long size;

        public ResolvedStream(String url, Map<String, String> headers, long size) {
            this.url = url;
            this.headers = headers == null ? Collections.emptyMap() : headers;
            this.size = size;
        }
    }

    /** Start a native QR code login session for providers that support it (115, Aliyun, OneDrive). */
    public static QrLoginSession startQrLogin(String provider) throws IOException {
        if (CloudAccountConfig.PROVIDER_115.equals(provider)) {
            return start115Qr();
        } else if (CloudAccountConfig.PROVIDER_ALIYUN.equals(provider)) {
            return startAliyunQr();
        } else if (CloudAccountConfig.PROVIDER_ONEDRIVE.equals(provider)) {
            return startOneDriveDeviceCode();
        }
        throw new IOException(CloudAccountConfig.providerLabel(provider) + " 请使用「内置网页/扫码登录」");
    }

    /** Poll the native QR code login session once. */
    public static QrPollResult pollQrLogin(QrLoginSession session) throws IOException {
        if (session == null) return new QrPollResult(QrPollResult.STATE_ERROR, "无效的扫码会话", null);
        if (CloudAccountConfig.PROVIDER_115.equals(session.provider)) {
            return poll115Qr(session);
        } else if (CloudAccountConfig.PROVIDER_ALIYUN.equals(session.provider)) {
            return pollAliyunQr(session);
        } else if (CloudAccountConfig.PROVIDER_ONEDRIVE.equals(session.provider)) {
            return pollOneDriveDeviceCode(session);
        }
        return new QrPollResult(QrPollResult.STATE_ERROR, "不支持的扫码源", null);
    }

    // ---- 115 QR Login (qrcodeapi.115.com -> passportapi.115.com) ----
    private static QrLoginSession start115Qr() throws IOException {
        String base = baseOr(CloudAccountConfig.PROVIDER_115 + "_qr", "https://qrcodeapi.115.com");
        String body = httpGet(base + "/api/1.0/tv/1.0/token/", headersOf("User-Agent", UA_115));
        JSONObject root = parseJson(body);
        JSONObject data = root.optJSONObject("data");
        if (data == null || data.optString("uid", "").isEmpty()) {
            throw new IOException("115 获取二维码失败: " + root.optString("message", body));
        }
        String uid = data.optString("uid", "");
        String time = String.valueOf(data.optLong("time", 0L));
        String sign = data.optString("sign", "");
        String qr = data.optString("qrcode", "");
        if (qr.isEmpty()) qr = "https://115.com/scan/dg-" + uid;
        return new QrLoginSession(CloudAccountConfig.PROVIDER_115, qr, "", uid, time, sign, 2,
            "请打开手机「115 生活 / 115 网盘」App 扫描上方二维码并确认登录");
    }

    private static QrPollResult poll115Qr(QrLoginSession s) throws IOException {
        String qrBase = baseOr(CloudAccountConfig.PROVIDER_115 + "_qr", "https://qrcodeapi.115.com");
        String url = qrBase + "/get/status/?uid=" + enc(s.uid) + "&time=" + enc(s.time) + "&sign=" + enc(s.sign);
        String body = httpGet(url, headersOf("User-Agent", UA_115));
        JSONObject root = parseJson(body);
        JSONObject data = root.optJSONObject("data");
        if (data == null) {
            int state = root.optInt("state", 0);
            if (state == 0) return new QrPollResult(QrPollResult.STATE_EXPIRED, "二维码已过期，请刷新", null);
            return new QrPollResult(QrPollResult.STATE_WAITING, "等待扫码...", null);
        }
        int status = data.optInt("status", 0);
        if (status == 0) return new QrPollResult(QrPollResult.STATE_WAITING, "等待手机 115 App 扫码...", null);
        if (status == 1) return new QrPollResult(QrPollResult.STATE_SCANNED, "已扫码，请在手机上点击「确认登录」", null);
        if (status < 0) return new QrPollResult(QrPollResult.STATE_EXPIRED, "二维码已取消或过期，请重新生成", null);
        if (status == 2) {
            String passBase = baseOr(CloudAccountConfig.PROVIDER_115 + "_passport", "https://passportapi.115.com");
            String loginBody = httpPostForm(passBase + "/app/1.0/tv/1.0/login/qrcode/",
                "account=" + enc(s.uid) + "&app=tv", headersOf("User-Agent", UA_115));
            JSONObject lRoot = parseJson(loginBody);
            JSONObject lData = lRoot.optJSONObject("data");
            JSONObject cookieObj = lData != null ? lData.optJSONObject("cookie") : null;
            if (cookieObj == null) {
                return new QrPollResult(QrPollResult.STATE_ERROR, "115 换取 Cookie 失败: " + lRoot.optString("message", ""), null);
            }
            StringBuilder ck = new StringBuilder();
            String[] keys = {"UID", "CID", "SEID", "KID"};
            for (String k : keys) {
                String v = cookieObj.optString(k, "");
                if (!v.isEmpty()) {
                    if (ck.length() > 0) ck.append("; ");
                    ck.append(k).append('=').append(v);
                }
            }
            CloudAccountConfig acc = new CloudAccountConfig(CloudAccountConfig.PROVIDER_115,
                "115 · " + lData.optString("user_name", lData.optString("user_id", "已登录")));
            acc.cookie = ck.toString();
            acc.userAgent = UA_115;
            return new QrPollResult(QrPollResult.STATE_CONFIRMED, "115 网盘登录成功！", acc);
        }
        return new QrPollResult(QrPollResult.STATE_WAITING, "等待确认...", null);
    }

    // ---- Aliyun Drive QR Login (passport.aliyundrive.com) ----
    private static QrLoginSession startAliyunQr() throws IOException {
        String base = baseOr(CloudAccountConfig.PROVIDER_ALIYUN + "_qr", "https://passport.aliyundrive.com");
        String url = base + "/newlogin/qrcode/generate.do?appName=aliyun_drive&fromSite=52&appEntrance=web&isMobile=false&lang=zh_CN&returnUrl=&bizParams=&_bx-v=2.2.3";
        String body = httpGet(url, headersOf("User-Agent", UA_DESKTOP));
        JSONObject root = parseJson(body);
        JSONObject content = root.optJSONObject("content");
        JSONObject data = content != null ? content.optJSONObject("data") : null;
        if (data == null || data.optString("codeContent", "").isEmpty()) {
            throw new IOException("阿里云盘获取二维码失败");
        }
        String codeContent = data.optString("codeContent", "");
        String ck = data.optString("ck", "");
        String t = String.valueOf(data.optLong("t", 0L));
        return new QrLoginSession(CloudAccountConfig.PROVIDER_ALIYUN, codeContent, "", ck, t, "", 2,
            "请打开手机「阿里云盘」App 扫描上方二维码并确认授权");
    }

    private static QrPollResult pollAliyunQr(QrLoginSession s) throws IOException {
        String base = baseOr(CloudAccountConfig.PROVIDER_ALIYUN + "_qr", "https://passport.aliyundrive.com");
        String url = base + "/newlogin/qrcode/query.do?appName=aliyun_drive&fromSite=52&_bx-v=2.2.3";
        String body = httpPostForm(url, "t=" + enc(s.time) + "&ck=" + enc(s.uid) + "&appName=aliyun_drive&appEntrance=web&isMobile=false&lang=zh_CN",
            headersOf("User-Agent", UA_DESKTOP));
        JSONObject root = parseJson(body);
        JSONObject content = root.optJSONObject("content");
        JSONObject data = content != null ? content.optJSONObject("data") : null;
        if (data == null) return new QrPollResult(QrPollResult.STATE_WAITING, "等待扫码...", null);
        String st = data.optString("qrCodeStatus", "NEW");
        if ("NEW".equals(st)) return new QrPollResult(QrPollResult.STATE_WAITING, "等待手机阿里云盘 App 扫码...", null);
        if ("SCANED".equals(st)) return new QrPollResult(QrPollResult.STATE_SCANNED, "已扫码，请在手机上点击确认", null);
        if ("EXPIRED".equals(st) || "CANCELED".equals(st)) {
            return new QrPollResult(QrPollResult.STATE_EXPIRED, "二维码已失效，请重新生成", null);
        }
        if ("CONFIRMED".equals(st)) {
            String bizExtB64 = data.optString("bizExt", "");
            if (bizExtB64.isEmpty()) {
                return new QrPollResult(QrPollResult.STATE_ERROR, "未返回登录凭证", null);
            }
            byte[] decoded = Base64.getDecoder().decode(bizExtB64);
            JSONObject biz = parseJson(new String(decoded, StandardCharsets.UTF_8));
            JSONObject pds = biz.optJSONObject("pds_login_result");
            if (pds == null) pds = biz;
            String refreshToken = pds.optString("refreshToken", "");
            String accessToken = pds.optString("accessToken", "");
            String driveId = pds.optString("defaultDriveId", "");
            String nick = pds.optString("nickName", pds.optString("userName", "已登录"));
            CloudAccountConfig acc = new CloudAccountConfig(CloudAccountConfig.PROVIDER_ALIYUN, "阿里云盘 · " + nick);
            acc.refreshToken = refreshToken;
            acc.accessToken = accessToken;
            acc.driveId = driveId;
            return new QrPollResult(QrPollResult.STATE_CONFIRMED, "阿里云盘登录成功！", acc);
        }
        return new QrPollResult(QrPollResult.STATE_WAITING, "状态: " + st, null);
    }

    // ---- OneDrive Microsoft Device Code QR Login ----
    private static QrLoginSession startOneDriveDeviceCode() throws IOException {
        String base = baseOr(CloudAccountConfig.PROVIDER_ONEDRIVE + "_auth", "https://login.microsoftonline.com");
        String url = base + "/consumers/oauth2/v2.0/devicecode";
        String form = "client_id=" + enc(ONEDRIVE_PUBLIC_CLIENT_ID)
            + "&scope=" + enc("Files.Read Files.Read.All offline_access User.Read");
        String body = httpPostForm(url, form, headersOf("User-Agent", UA_DESKTOP));
        JSONObject root = parseJson(body);
        String devCode = root.optString("device_code", "");
        String userCode = root.optString("user_code", "");
        String verifyUri = root.optString("verification_uri", "https://microsoft.com/devicelogin");
        int interval = root.optInt("interval", 5);
        if (devCode.isEmpty() || userCode.isEmpty()) {
            throw new IOException("OneDrive 获取设备码失败: " + root.optString("error_description", body));
        }
        return new QrLoginSession(CloudAccountConfig.PROVIDER_ONEDRIVE, verifyUri, userCode, devCode, "", "", interval,
            "请用手机扫码打开微软授权页，并输入验证码: " + userCode);
    }

    private static QrPollResult pollOneDriveDeviceCode(QrLoginSession s) throws IOException {
        String base = baseOr(CloudAccountConfig.PROVIDER_ONEDRIVE + "_auth", "https://login.microsoftonline.com");
        String url = base + "/consumers/oauth2/v2.0/token";
        String form = "grant_type=" + enc("urn:ietf:params:oauth:grant-type:device_code")
            + "&client_id=" + enc(ONEDRIVE_PUBLIC_CLIENT_ID)
            + "&device_code=" + enc(s.uid);
        HttpResult res = httpRequest("POST", url, form.getBytes(StandardCharsets.UTF_8),
            headersOf("User-Agent", UA_DESKTOP, "Content-Type", "application/x-www-form-urlencoded"));
        JSONObject root = parseJson(res.body);
        String accessToken = root.optString("access_token", "");
        if (!accessToken.isEmpty()) {
            CloudAccountConfig acc = new CloudAccountConfig(CloudAccountConfig.PROVIDER_ONEDRIVE, "OneDrive");
            acc.accessToken = accessToken;
            acc.refreshToken = root.optString("refresh_token", "");
            return new QrPollResult(QrPollResult.STATE_CONFIRMED, "OneDrive 登录成功！", acc);
        }
        String err = root.optString("error", "");
        if ("authorization_pending".equals(err) || "slow_down".equals(err)) {
            return new QrPollResult(QrPollResult.STATE_WAITING, "等待在浏览器输入验证码 " + s.userCode + " 并同意授权...", null);
        }
        if ("expired_token".equals(err) || "authorization_declined".equals(err)) {
            return new QrPollResult(QrPollResult.STATE_EXPIRED, "设备码已过期或被拒绝，请重新生成", null);
        }
        return new QrPollResult(QrPollResult.STATE_ERROR, root.optString("error_description", err), null);
    }

    // =========================================================================
    // Directory Listing Dispatcher (All 8 Providers)
    // =========================================================================

    public static List<LanServerConfig.MediaItem> listDirectory(CloudAccountConfig acc, String folderId)
            throws IOException {
        if (acc == null) throw new IOException("未指定云盘账号");
        String fid = (folderId == null || folderId.isEmpty()) ? acc.defaultRootId() : folderId;
        List<LanServerConfig.MediaItem> items;
        switch (acc.provider) {
            case CloudAccountConfig.PROVIDER_115:      items = list115(acc, fid); break;
            case CloudAccountConfig.PROVIDER_QUARK:    items = listQuark(acc, fid); break;
            case CloudAccountConfig.PROVIDER_ALIYUN:   items = listAliyun(acc, fid); break;
            case CloudAccountConfig.PROVIDER_BAIDU:    items = listBaidu(acc, fid); break;
            case CloudAccountConfig.PROVIDER_123PAN:   items = list123Pan(acc, fid); break;
            case CloudAccountConfig.PROVIDER_ONEDRIVE: items = listOneDrive(acc, fid); break;
            case CloudAccountConfig.PROVIDER_PIKPAK:   items = listPikPak(acc, fid); break;
            case CloudAccountConfig.PROVIDER_THUNDER:  items = listThunder(acc, fid); break;
            case CloudAccountConfig.PROVIDER_GUANGYA:  items = listGuangya(acc, fid); break;
            default: throw new IOException("不支持的云盘类型: " + acc.provider);
        }
        // Sort directories first, then case-insensitive name
        items.sort((a, b) -> {
            if (a.directory != b.directory) return a.directory ? -1 : 1;
            return a.name.compareToIgnoreCase(b.name);
        });
        return items;
    }

    // ---- 1. 115 网盘 ----
    private static List<LanServerConfig.MediaItem> list115(CloudAccountConfig acc, String cid) throws IOException {
        requireCookie(acc, "115 网盘");
        String base = baseOr(CloudAccountConfig.PROVIDER_115, "https://webapi.115.com");
        String url = base + "/files?aid=1&cid=" + enc(cid)
            + "&o=user_ptime&asc=0&offset=0&show_dir=1&limit=200&natsort=1&format=json";
        String body = httpGet(url, headersOf("Cookie", acc.cookie, "User-Agent", uaOf(acc, UA_115)));
        JSONObject root = parseJson(body);
        if (!root.optBoolean("state", true) && root.has("error")) {
            throw new IOException("115 目录读取失败: " + root.optString("error"));
        }
        JSONArray arr = root.optJSONArray("data");
        List<LanServerConfig.MediaItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject it = arr.optJSONObject(i);
            if (it == null) continue;
            String name = it.optString("n", "");
            if (name.isEmpty()) continue;
            String fid = it.optString("fid", "");
            String subCid = it.optString("cid", "");
            boolean isDir = fid.isEmpty();
            String id = isDir ? subCid : fid;
            String pickcode = it.optString("pc", "");
            long size = it.optLong("s", 0L);
            out.add(new LanServerConfig.MediaItem(name, id, isDir, size, "", "", pickcode));
        }
        return out;
    }

    private static ResolvedStream resolve115(CloudAccountConfig acc, LanServerConfig.MediaItem item) throws IOException {
        requireCookie(acc, "115 网盘");
        String pickcode = item.shareName;
        if (pickcode == null || pickcode.isEmpty()) pickcode = item.path;
        String ua = uaOf(acc, UA_115);
        String base = baseOr(CloudAccountConfig.PROVIDER_115, "https://webapi.115.com");
        String body = httpGet(base + "/files/download?pickcode=" + enc(pickcode),
            headersOf("Cookie", acc.cookie, "User-Agent", ua));
        JSONObject root = parseJson(body);
        String fileUrl = root.optString("file_url", "");
        if (fileUrl.isEmpty() && root.optJSONObject("data") != null) {
            fileUrl = root.optJSONObject("data").optString("url", "");
        }
        if (fileUrl.isEmpty()) {
            throw new IOException("115 获取直链失败: " + root.optString("msg", root.optString("error", "请检查 Cookie 是否有效")));
        }
        return new ResolvedStream(fileUrl, headersOf("Cookie", acc.cookie, "User-Agent", ua), item.sizeBytes);
    }

    // ---- 2. 夸克网盘 ----
    private static List<LanServerConfig.MediaItem> listQuark(CloudAccountConfig acc, String pdirFid) throws IOException {
        requireCookie(acc, "夸克网盘");
        String base = baseOr(CloudAccountConfig.PROVIDER_QUARK, "https://drive-pc.quark.cn");
        String url = base + "/1/clouddrive/file/sort?pr=ucpro&fr=pc&uc_param_str=&pdir_fid=" + enc(pdirFid)
            + "&_page=1&_size=100&_fetch_total=1&_sort=file_type:asc,updated_at:desc";
        String body = httpGet(url, headersOf(
            "Cookie", acc.cookie,
            "User-Agent", uaOf(acc, UA_QUARK_PC),
            "Referer", "https://pan.quark.cn/"));
        JSONObject root = parseJson(body);
        if (root.optInt("code", 0) != 0) {
            throw new IOException("夸克目录读取失败: " + root.optString("message", "Cookie 可能已过期"));
        }
        JSONObject data = root.optJSONObject("data");
        JSONArray arr = data != null ? data.optJSONArray("list") : null;
        List<LanServerConfig.MediaItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject it = arr.optJSONObject(i);
            if (it == null) continue;
            String name = it.optString("file_name", "");
            String fid = it.optString("fid", "");
            if (name.isEmpty() || fid.isEmpty()) continue;
            boolean isDir = it.optBoolean("dir", false) || it.optInt("file_type", 1) == 0;
            long size = it.optLong("size", 0L);
            out.add(new LanServerConfig.MediaItem(name, fid, isDir, size, "", "", ""));
        }
        return out;
    }

    private static ResolvedStream resolveQuark(CloudAccountConfig acc, LanServerConfig.MediaItem item) throws IOException {
        requireCookie(acc, "夸克网盘");
        String ua = uaOf(acc, UA_QUARK_PC);
        String base = baseOr(CloudAccountConfig.PROVIDER_QUARK, "https://drive-pc.quark.cn");
        String payload = "{\"fids\":[\"" + jsonEsc(item.path) + "\"]}";
        String body = httpPostJson(base + "/1/clouddrive/file/download?pr=ucpro&fr=pc", payload,
            headersOf("Cookie", acc.cookie, "User-Agent", ua, "Referer", "https://pan.quark.cn/"));
        JSONObject root = parseJson(body);
        JSONArray arr = root.optJSONArray("data");
        if (arr == null || arr.length() == 0) {
            throw new IOException("夸克获取直链失败: " + root.optString("message", "请重新登录"));
        }
        JSONObject first = arr.optJSONObject(0);
        String dlUrl = first != null ? first.optString("download_url", "") : "";
        if (dlUrl.isEmpty()) throw new IOException("夸克未返回下载地址");
        return new ResolvedStream(dlUrl, headersOf(
            "Cookie", acc.cookie,
            "User-Agent", ua,
            "Referer", "https://pan.quark.cn/"), item.sizeBytes);
    }

    // ---- 3. 阿里云盘 ----
    private static void ensureAliyunAccessToken(CloudAccountConfig acc) throws IOException {
        if (acc.accessToken != null && !acc.accessToken.isEmpty() && acc.driveId != null && !acc.driveId.isEmpty()) {
            return;
        }
        if (acc.refreshToken == null || acc.refreshToken.isEmpty()) {
            if (acc.accessToken == null || acc.accessToken.isEmpty()) {
                throw new IOException("阿里云盘未登录（缺少 refresh_token 或 access_token）");
            }
            return;
        }
        String authBase = baseOr(CloudAccountConfig.PROVIDER_ALIYUN + "_auth", "https://auth.aliyundrive.com");
        String payload = "{\"grant_type\":\"refresh_token\",\"refresh_token\":\"" + jsonEsc(acc.refreshToken) + "\"}";
        String body = httpPostJson(authBase + "/v2/account/token", payload,
            headersOf("User-Agent", UA_DESKTOP, "Referer", "https://www.alipan.com/"));
        JSONObject root = parseJson(body);
        String at = root.optString("access_token", "");
        if (at.isEmpty()) throw new IOException("阿里云盘刷新 Token 失败: " + root.optString("message", body));
        acc.accessToken = at;
        String rt = root.optString("refresh_token", "");
        if (!rt.isEmpty()) acc.refreshToken = rt;
        String did = root.optString("default_drive_id", "");
        if (!did.isEmpty()) acc.driveId = did;
    }

    private static List<LanServerConfig.MediaItem> listAliyun(CloudAccountConfig acc, String parentFileId) throws IOException {
        ensureAliyunAccessToken(acc);
        String base = baseOr(CloudAccountConfig.PROVIDER_ALIYUN, "https://api.aliyundrive.com");
        String payload = "{\"drive_id\":\"" + jsonEsc(acc.driveId) + "\",\"parent_file_id\":\""
            + jsonEsc(parentFileId) + "\",\"limit\":100,\"order_by\":\"name\",\"order_direction\":\"ASC\"}";
        String body = httpPostJson(base + "/adrive/v3/file/list", payload,
            headersOf("Authorization", "Bearer " + acc.accessToken, "User-Agent", UA_DESKTOP, "Referer", "https://www.alipan.com/"));
        JSONObject root = parseJson(body);
        JSONArray arr = root.optJSONArray("items");
        if (arr == null) {
            throw new IOException("阿里云盘目录读取失败: " + root.optString("message", body));
        }
        List<LanServerConfig.MediaItem> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject it = arr.optJSONObject(i);
            if (it == null) continue;
            String name = it.optString("name", "");
            String fid = it.optString("file_id", "");
            if (name.isEmpty() || fid.isEmpty()) continue;
            boolean isDir = "folder".equalsIgnoreCase(it.optString("type", ""));
            long size = it.optLong("size", 0L);
            out.add(new LanServerConfig.MediaItem(name, fid, isDir, size, "", "", ""));
        }
        return out;
    }

    private static ResolvedStream resolveAliyun(CloudAccountConfig acc, LanServerConfig.MediaItem item) throws IOException {
        ensureAliyunAccessToken(acc);
        String base = baseOr(CloudAccountConfig.PROVIDER_ALIYUN, "https://api.aliyundrive.com");
        String payload = "{\"drive_id\":\"" + jsonEsc(acc.driveId) + "\",\"file_id\":\""
            + jsonEsc(item.path) + "\",\"expire_sec\":14400}";
        String body = httpPostJson(base + "/v2/file/get_download_url", payload,
            headersOf("Authorization", "Bearer " + acc.accessToken, "User-Agent", UA_DESKTOP, "Referer", "https://www.alipan.com/"));
        JSONObject root = parseJson(body);
        String url = root.optString("url", "");
        if (url.isEmpty()) throw new IOException("阿里云盘获取直链失败: " + root.optString("message", body));
        return new ResolvedStream(url, headersOf(
            "User-Agent", UA_DESKTOP,
            "Referer", "https://www.alipan.com/"), item.sizeBytes);
    }

    // ---- 4. 百度网盘 ----
    private static List<LanServerConfig.MediaItem> listBaidu(CloudAccountConfig acc, String dir) throws IOException {
        String base = baseOr(CloudAccountConfig.PROVIDER_BAIDU, "https://pan.baidu.com");
        String body;
        if (acc.accessToken != null && !acc.accessToken.isEmpty()) {
            String url = base + "/rest/2.0/xpan/file?method=list&dir=" + enc(dir)
                + "&order=name&limit=200&access_token=" + enc(acc.accessToken);
            body = httpGet(url, headersOf("User-Agent", UA_BAIDU));
        } else {
            requireCookie(acc, "百度网盘");
            String url = base + "/api/list?order=name&desc=0&showempty=0&web=1&page=1&num=200&dir=" + enc(dir);
            body = httpGet(url, headersOf("Cookie", acc.cookie, "User-Agent", UA_DESKTOP, "Referer", "https://pan.baidu.com/disk/main"));
        }
        JSONObject root = parseJson(body);
        int errno = root.optInt("errno", 0);
        if (errno != 0) throw new IOException("百度网盘目录读取失败 (errno=" + errno + ")");
        JSONArray arr = root.optJSONArray("list");
        List<LanServerConfig.MediaItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject it = arr.optJSONObject(i);
            if (it == null) continue;
            String name = it.optString("server_filename", "");
            String path = it.optString("path", "");
            if (name.isEmpty()) continue;
            boolean isDir = it.optInt("isdir", 0) == 1;
            long size = it.optLong("size", 0L);
            String fsId = String.valueOf(it.optLong("fs_id", 0L));
            out.add(new LanServerConfig.MediaItem(name, path, isDir, size, "", "", fsId));
        }
        return out;
    }

    private static ResolvedStream resolveBaidu(CloudAccountConfig acc, LanServerConfig.MediaItem item) throws IOException {
        String base = baseOr(CloudAccountConfig.PROVIDER_BAIDU, "https://pan.baidu.com");
        String fsId = item.shareName;
        if (fsId == null || fsId.isEmpty()) throw new IOException("百度网盘缺少 fs_id");
        if (acc.accessToken != null && !acc.accessToken.isEmpty()) {
            String url = base + "/rest/2.0/xpan/multimedia?method=filemetas&fsids=" + enc("[" + fsId + "]")
                + "&dlink=1&access_token=" + enc(acc.accessToken);
            String body = httpGet(url, headersOf("User-Agent", UA_BAIDU));
            JSONObject root = parseJson(body);
            JSONArray list = root.optJSONArray("list");
            if (list == null || list.length() == 0) throw new IOException("百度网盘获取直链失败");
            String dlink = list.optJSONObject(0).optString("dlink", "");
            if (dlink.isEmpty()) throw new IOException("百度网盘未返回 dlink");
            String finalUrl = dlink + (dlink.contains("?") ? "&" : "?") + "access_token=" + enc(acc.accessToken);
            return new ResolvedStream(finalUrl, headersOf("User-Agent", UA_BAIDU), item.sizeBytes);
        }
        requireCookie(acc, "百度网盘");
        String url = base + "/api/filemetas?dlink=1&fsids=" + enc("[" + fsId + "]");
        String body = httpGet(url, headersOf("Cookie", acc.cookie, "User-Agent", UA_BAIDU, "Referer", "https://pan.baidu.com/disk/main"));
        JSONObject root = parseJson(body);
        JSONArray list = root.optJSONArray("info");
        if (list == null) list = root.optJSONArray("list");
        if (list == null || list.length() == 0) throw new IOException("百度网盘获取直链失败，请重新登录或使用 Access Token");
        String dlink = list.optJSONObject(0).optString("dlink", "");
        if (dlink.isEmpty()) throw new IOException("百度网盘未返回 dlink");
        return new ResolvedStream(dlink, headersOf("Cookie", acc.cookie, "User-Agent", UA_BAIDU), item.sizeBytes);
    }

    // ---- 5. 123 云盘 ----
    private static List<LanServerConfig.MediaItem> list123Pan(CloudAccountConfig acc, String parentFileId) throws IOException {
        requireBearer(acc, "123 云盘");
        String base = baseOr(CloudAccountConfig.PROVIDER_123PAN, "https://www.123pan.com");
        String url = base + "/b/api/file/list/new?driveId=0&limit=100&next=0&orderBy=file_name"
            + "&orderDirection=asc&parentFileId=" + enc(parentFileId) + "&trashed=false&Page=1";
        String body = httpGet(url, headersOf(
            "Authorization", "Bearer " + acc.accessToken,
            "Platform", "web",
            "App-Version", "3",
            "User-Agent", UA_DESKTOP));
        JSONObject root = parseJson(body);
        if (root.optInt("code", 0) != 0) {
            throw new IOException("123 云盘目录读取失败: " + root.optString("message", body));
        }
        JSONObject data = root.optJSONObject("data");
        JSONArray arr = data != null ? data.optJSONArray("InfoList") : null;
        List<LanServerConfig.MediaItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject it = arr.optJSONObject(i);
            if (it == null) continue;
            if (it.optInt("Trashed", 0) == 1) continue;
            String name = it.optString("FileName", "");
            String fid = String.valueOf(it.optLong("FileId", 0L));
            if (name.isEmpty()) continue;
            boolean isDir = it.optInt("Type", 0) == 1;
            long size = it.optLong("Size", 0L);
            // Pack etag|s3keyFlag into shareName for download_info
            String meta = it.optString("Etag", "") + "|" + it.optString("S3KeyFlag", "");
            out.add(new LanServerConfig.MediaItem(name, fid, isDir, size, "", "", meta));
        }
        return out;
    }

    private static ResolvedStream resolve123Pan(CloudAccountConfig acc, LanServerConfig.MediaItem item) throws IOException {
        requireBearer(acc, "123 云盘");
        String[] parts = item.shareName != null ? item.shareName.split("\\|", -1) : new String[]{"", ""};
        String etag = parts.length > 0 ? parts[0] : "";
        String s3 = parts.length > 1 ? parts[1] : "";
        String base = baseOr(CloudAccountConfig.PROVIDER_123PAN, "https://www.123pan.com");
        String payload = "{\"driveId\":0,\"etag\":\"" + jsonEsc(etag) + "\",\"fileId\":" + item.path
            + ",\"s3keyFlag\":\"" + jsonEsc(s3) + "\",\"type\":0,\"fileName\":\"" + jsonEsc(item.name)
            + "\",\"size\":" + item.sizeBytes + "}";
        String body = httpPostJson(base + "/a/api/file/download_info", payload, headersOf(
            "Authorization", "Bearer " + acc.accessToken,
            "Platform", "web",
            "App-Version", "3",
            "User-Agent", UA_DESKTOP));
        JSONObject root = parseJson(body);
        JSONObject data = root.optJSONObject("data");
        String dlUrl = data != null ? data.optString("DownloadUrl", data.optString("downloadUrl", "")) : "";
        if (dlUrl.isEmpty()) throw new IOException("123 云盘获取直链失败: " + root.optString("message", body));
        return new ResolvedStream(dlUrl, headersOf("User-Agent", UA_DESKTOP), item.sizeBytes);
    }

    // ---- 6. OneDrive (Microsoft Graph) ----
    private static List<LanServerConfig.MediaItem> listOneDrive(CloudAccountConfig acc, String itemId) throws IOException {
        requireBearer(acc, "OneDrive");
        String base = baseOr(CloudAccountConfig.PROVIDER_ONEDRIVE, "https://graph.microsoft.com");
        String path = ("root".equals(itemId) || itemId.isEmpty())
            ? "/v1.0/me/drive/root/children?$top=200"
            : "/v1.0/me/drive/items/" + enc(itemId) + "/children?$top=200";
        String body = httpGet(base + path, headersOf("Authorization", "Bearer " + acc.accessToken, "User-Agent", UA_DESKTOP));
        JSONObject root = parseJson(body);
        JSONArray arr = root.optJSONArray("value");
        if (arr == null) {
            JSONObject err = root.optJSONObject("error");
            throw new IOException("OneDrive 目录读取失败: " + (err != null ? err.optString("message", body) : body));
        }
        List<LanServerConfig.MediaItem> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject it = arr.optJSONObject(i);
            if (it == null) continue;
            String name = it.optString("name", "");
            String id = it.optString("id", "");
            if (name.isEmpty() || id.isEmpty()) continue;
            boolean isDir = it.has("folder");
            long size = it.optLong("size", 0L);
            String dlUrl = it.optString("@microsoft.graph.downloadUrl", "");
            out.add(new LanServerConfig.MediaItem(name, id, isDir, size, dlUrl, "", ""));
        }
        return out;
    }

    private static ResolvedStream resolveOneDrive(CloudAccountConfig acc, LanServerConfig.MediaItem item) throws IOException {
        requireBearer(acc, "OneDrive");
        String dlUrl = item.directUrl;
        if (dlUrl == null || dlUrl.isEmpty()) {
            String base = baseOr(CloudAccountConfig.PROVIDER_ONEDRIVE, "https://graph.microsoft.com");
            String body = httpGet(base + "/v1.0/me/drive/items/" + enc(item.path),
                headersOf("Authorization", "Bearer " + acc.accessToken, "User-Agent", UA_DESKTOP));
            JSONObject root = parseJson(body);
            dlUrl = root.optString("@microsoft.graph.downloadUrl", "");
        }
        if (dlUrl == null || dlUrl.isEmpty()) throw new IOException("OneDrive 未返回下载链接");
        return new ResolvedStream(dlUrl, headersOf("User-Agent", UA_DESKTOP), item.sizeBytes);
    }

    // ---- 7. PikPak ----
    private static List<LanServerConfig.MediaItem> listPikPak(CloudAccountConfig acc, String parentId) throws IOException {
        requireBearer(acc, "PikPak");
        String base = baseOr(CloudAccountConfig.PROVIDER_PIKPAK, "https://api-drive.mypikpak.com");
        String filters = "{\"phase\":{\"eq\":\"PHASE_TYPE_COMPLETE\"},\"trashed\":{\"eq\":false}}";
        String url = base + "/drive/v1/files?thumbnail_size=SIZE_MEDIUM&limit=100&with_audit=true"
            + "&parent_id=" + enc(parentId) + "&filters=" + enc(filters);
        Map<String, String> h = headersOf(
            "Authorization", "Bearer " + acc.accessToken,
            "x-client-id", PIKPAK_CLIENT_ID,
            "User-Agent", UA_DESKTOP);
        if (acc.deviceId != null && !acc.deviceId.isEmpty()) h.put("x-device-id", acc.deviceId);
        String body = httpGet(url, h);
        return parseDriveV1Files(body, "PikPak");
    }

    private static ResolvedStream resolvePikPak(CloudAccountConfig acc, LanServerConfig.MediaItem item) throws IOException {
        requireBearer(acc, "PikPak");
        String base = baseOr(CloudAccountConfig.PROVIDER_PIKPAK, "https://api-drive.mypikpak.com");
        Map<String, String> h = headersOf(
            "Authorization", "Bearer " + acc.accessToken,
            "x-client-id", PIKPAK_CLIENT_ID,
            "User-Agent", UA_DESKTOP);
        if (acc.deviceId != null && !acc.deviceId.isEmpty()) h.put("x-device-id", acc.deviceId);
        String body = httpGet(base + "/drive/v1/files/" + enc(item.path), h);
        return parseDriveV1Download(body, item.sizeBytes, "PikPak");
    }

    // ---- 8. 迅雷云盘 (Thunder) ----
    private static List<LanServerConfig.MediaItem> listThunder(CloudAccountConfig acc, String parentId) throws IOException {
        requireBearer(acc, "迅雷云盘");
        String base = baseOr(CloudAccountConfig.PROVIDER_THUNDER, "https://api-pan.xunlei.com");
        String filters = "{\"phase\":{\"eq\":\"PHASE_TYPE_COMPLETE\"},\"trashed\":{\"eq\":false}}";
        String url = base + "/drive/v1/files?limit=100&with_audit=true"
            + "&parent_id=" + enc(parentId) + "&filters=" + enc(filters);
        Map<String, String> h = headersOf(
            "Authorization", "Bearer " + acc.accessToken,
            "User-Agent", UA_DESKTOP);
        if (acc.deviceId != null && !acc.deviceId.isEmpty()) h.put("x-device-id", acc.deviceId);
        String body = httpGet(url, h);
        return parseDriveV1Files(body, "迅雷云盘");
    }

    private static ResolvedStream resolveThunder(CloudAccountConfig acc, LanServerConfig.MediaItem item) throws IOException {
        requireBearer(acc, "迅雷云盘");
        String base = baseOr(CloudAccountConfig.PROVIDER_THUNDER, "https://api-pan.xunlei.com");
        Map<String, String> h = headersOf(
            "Authorization", "Bearer " + acc.accessToken,
            "User-Agent", UA_DESKTOP);
        if (acc.deviceId != null && !acc.deviceId.isEmpty()) h.put("x-device-id", acc.deviceId);
        String body = httpGet(base + "/drive/v1/files/" + enc(item.path), h);
        return parseDriveV1Download(body, item.sizeBytes, "迅雷云盘");
    }

    // ---- 9. 光鸭云盘 (GuangyaPan) ----
    private static Map<String, String> guangyaHeaders(CloudAccountConfig acc) {
        String tok = acc.accessToken == null ? "" : acc.accessToken.trim();
        String auth = tok.toLowerCase(Locale.ROOT).startsWith("bearer ") ? tok : ("Bearer " + tok);
        Map<String, String> h = headersOf(
            "Authorization", auth,
            "User-Agent", UA_DESKTOP,
            "Origin", "https://www.guangyapan.com",
            "Referer", "https://www.guangyapan.com/");
        if (acc.deviceId != null && !acc.deviceId.isEmpty()) h.put("x-device-id", acc.deviceId);
        if (acc.cookie != null && !acc.cookie.isEmpty()) h.put("Cookie", acc.cookie);
        return h;
    }

    // Both listing and resolving signed media URLs can return HTTP 200 with business code 117.
    private static HttpResult guangyaPost(CloudAccountConfig acc, String url, String payload) throws IOException {
        byte[] body = payload.getBytes(StandardCharsets.UTF_8);
        synchronized (acc) {
            HttpResult r = httpRequest("POST", url, body, withJsonContentType(guangyaHeaders(acc)));
            if (r.code == 404 || parseJson(r.body).optInt("code",0) != 117) return r;
            if (acc.renewGuangya == null)
                throw new IOException("光鸭令牌无效 (117)，请在平板重新保存网页登录");
            CloudAccountConfig next = acc.renewGuangya.renew(acc);
            if (!acc.id.equals(next.id) || !acc.provider.equals(next.provider)
                    || next.accessToken.isEmpty() || acc.accessToken.equals(next.accessToken))
                throw new IOException("光鸭未取得本账号的新令牌 (117)");
            HttpResult retry = httpRequest("POST", url, body, withJsonContentType(guangyaHeaders(next)));
            int code = parseJson(retry.body).optInt("code",0);
            if (code == 117) throw new IOException("光鸭续期后令牌仍无效 (117)，请重新登录");
            if (retry.code >= 200 && retry.code < 300 && (code == 0 || code == 200)) {
                acc.accessToken = next.accessToken;
                acc.refreshToken = next.refreshToken;
                acc.guangyaSubject = next.guangyaSubject;
                acc.cookie = next.cookie;
                acc.saveGuangya.accept(acc);
            }
            return retry;
        }
    }

    private static List<LanServerConfig.MediaItem> listGuangya(CloudAccountConfig acc, String parentId) throws IOException {
        requireBearer(acc, "光鸭云盘");
        String base = baseOr(CloudAccountConfig.PROVIDER_GUANGYA, "https://api.guangyapan.com");
        boolean isRoot = (parentId == null || parentId.isEmpty() || "/".equals(parentId)
            || "0".equals(parentId) || "root".equalsIgnoreCase(parentId));
        String pid = isRoot ? "" : parentId;

        String[] endpoints = {
            "/userres/v1/file/get_file_list",
            "/nd.bizuserres.s/v1/file/get_file_list"
        };
        // GuangyaPan's Go backend uses 0-based page index (page=0 is first page; page=1 omits empty slice via omitempty!)
        String[] payloads = isRoot
            ? new String[]{
                "{\"parentId\":\"\",\"page\":0,\"pageSize\":100}",
                "{\"parentId\":\"0\",\"page\":0,\"pageSize\":100}",
                "{\"parentId\":\"\",\"page\":1,\"pageSize\":100}",
                "{\"parentId\":\"0\",\"page\":1,\"pageSize\":100}"
            }
            : new String[]{
                "{\"parentId\":\"" + jsonEsc(pid) + "\",\"page\":0,\"pageSize\":100}",
                "{\"parentId\":\"" + jsonEsc(pid) + "\",\"page\":1,\"pageSize\":100}"
            };

        String lastBody = "";
        JSONObject lastRoot = null;
        boolean sawValidEmpty = false;
        for (String payload : payloads) {
            JSONObject root = null;
            for (int idx = 0; idx < endpoints.length; idx++) {
                HttpResult r = guangyaPost(acc, base + endpoints[idx], payload);
                lastBody = r.body;
                if (r.code == 404 && idx + 1 < endpoints.length) continue;
                JSONObject obj = parseJson(r.body);
                int apiCode = obj.optInt("code", 0);
                if (apiCode == 128 && idx + 1 < endpoints.length) continue;
                root = obj;
                break;
            }
            if (root == null) continue;
            lastRoot = root;
            int apiCode = root.optInt("code", 0);
            if (apiCode != 0 && apiCode != 200) {
                String msg = root.optString("msg", root.optString("message", lastBody));
                throw new IOException("光鸭云盘 目录读取失败 (code=" + apiCode + "): " + msg);
            }
            JSONArray arr = extractGuangyaArray(root);
            if (arr != null && arr.length() > 0) {
                List<LanServerConfig.MediaItem> parsed = parseGuangyaItems(arr);
                if (!parsed.isEmpty()) return parsed;
                String sample = arr.opt(0) != null ? String.valueOf(arr.opt(0)) : lastBody;
                if (sample.length() > 240) sample = sample.substring(0, 240);
                throw new IOException("光鸭云盘 目录字段待适配: " + sample);
            }
            if (arr != null) {
                sawValidEmpty = true;
            }
        }
        if (lastRoot == null) {
            throw new IOException("光鸭云盘 目录读取失败: " + lastBody);
        }
        if (!sawValidEmpty) {
            JSONObject data = lastRoot.optJSONObject("data");
            if (data != null && data.optInt("total", -1) == 0) {
                return new ArrayList<>();
            }
            String snippet = lastBody.length() > 240 ? lastBody.substring(0, 240) : lastBody;
            throw new IOException("光鸭云盘 目录响应结构待适配: " + snippet);
        }
        return new ArrayList<>();
    }

    private static JSONArray extractGuangyaArray(JSONObject root) {
        if (root == null) return null;
        JSONArray directDataArr = root.optJSONArray("data");
        if (directDataArr != null) return directDataArr;
        String[] keys = {"list", "fileList", "file_list", "files", "resList", "res_list",
            "fileInfoList", "dataList", "records", "items", "rows", "entries", "content"};
        JSONObject data = root.optJSONObject("data");
        if (data != null) {
            for (String k : keys) {
                JSONArray a = data.optJSONArray(k);
                if (a != null) return a;
            }
            JSONArray nested = data.optJSONArray("data");
            if (nested != null) return nested;
            // Fallback: find ANY JSONArray inside data
            java.util.Iterator<String> it = data.keys();
            while (it.hasNext()) {
                String k = it.next();
                JSONArray a = data.optJSONArray(k);
                if (a != null) return a;
            }
        }
        for (String k : keys) {
            JSONArray a = root.optJSONArray(k);
            if (a != null) return a;
        }
        return null;
    }

    private static List<LanServerConfig.MediaItem> parseGuangyaItems(JSONArray arr) {
        List<LanServerConfig.MediaItem> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject it = arr.optJSONObject(i);
            if (it == null) continue;
            String name = firstNonEmpty(it, "fileName", "file_name", "resName", "res_name", "name", "fname", "title");
            String id = firstNonEmpty(it, "fileId", "file_id", "resId", "res_id", "id", "fid");
            if (name.isEmpty() || id.isEmpty()) continue;
            int resType = it.optInt("resType", it.optInt("res_type", it.optInt("fileType", it.optInt("file_type", -1))));
            String kind = firstNonEmpty(it, "kind", "type", "category").toLowerCase(Locale.ROOT);
            boolean isDir = (resType == 2)
                || it.optBoolean("isDir", false)
                || it.optBoolean("is_dir", false)
                || it.optBoolean("isFolder", false)
                || it.optBoolean("is_folder", false)
                || it.optBoolean("dir", false)
                || kind.contains("folder")
                || "dir".equals(kind);
            long size = it.optLong("fileSize", it.optLong("file_size", it.optLong("resSize", it.optLong("size", 0L))));
            out.add(new LanServerConfig.MediaItem(name, id, isDir, size, "", "", ""));
        }
        return out;
    }

    private static String firstNonEmpty(JSONObject obj, String... keys) {
        for (String k : keys) {
            if (!obj.has(k) || obj.isNull(k)) continue;
            String v = obj.optString(k, "").trim();
            if (!v.isEmpty() && !"null".equalsIgnoreCase(v)) return v;
        }
        return "";
    }

    private static ResolvedStream resolveGuangya(CloudAccountConfig acc, LanServerConfig.MediaItem item) throws IOException {
        requireBearer(acc, "光鸭云盘");
        String base = baseOr(CloudAccountConfig.PROVIDER_GUANGYA, "https://api.guangyapan.com");
        String payload = "{\"fileId\":\"" + jsonEsc(item.path) + "\"}";

        String[] endpoints = {
            "/nd.bizuserres.s/v1/get_res_download_url",
            "/userres/v1/get_res_download_url"
        };
        String lastBody = "";
        JSONObject root = null;
        for (int idx = 0; idx < endpoints.length; idx++) {
            HttpResult r = guangyaPost(acc, base + endpoints[idx], payload);
            lastBody = r.body;
            if (r.code == 404 && idx + 1 < endpoints.length) continue;
            JSONObject obj = parseJson(r.body);
            int apiCode = obj.optInt("code", 0);
            if (apiCode == 128 && idx + 1 < endpoints.length) continue;
            root = obj;
            break;
        }
        if (root == null) {
            throw new IOException("光鸭云盘 未获取到直链: " + lastBody);
        }
        int apiCode = root.optInt("code", 0);
        if (apiCode != 0 && apiCode != 200) {
            String msg = root.optString("msg", root.optString("message", lastBody));
            throw new IOException("光鸭云盘 获取直链失败 (code=" + apiCode + "): " + msg);
        }
        JSONObject data = root.optJSONObject("data");
        JSONObject src = data != null ? data : root;
        String url = src.optString("signedURL", "");
        if (url.isEmpty()) url = src.optString("signedUrl", "");
        if (url.isEmpty()) url = src.optString("downloadUrl", "");
        if (url.isEmpty()) url = src.optString("download_url", "");
        if (url.isEmpty()) url = src.optString("url", "");
        if (url.isEmpty()) url = src.optString("web_content_link", "");
        if (url.isEmpty()) throw new IOException("光鸭云盘 未获取到直链: " + lastBody);
        long sz = src.optLong("fileSize", src.optLong("size", item.sizeBytes));
        if (sz <= 0) sz = item.sizeBytes;
        Map<String, String> streamHeaders = headersOf(
            "User-Agent", UA_DESKTOP,
            "Origin", "https://www.guangyapan.com",
            "Referer", "https://www.guangyapan.com/");
        return new ResolvedStream(url, streamHeaders, sz);
    }

    private static Map<String, String> withJsonContentType(Map<String, String> baseHeaders) {
        Map<String, String> m = new LinkedHashMap<>(baseHeaders);
        m.put("Content-Type", "application/json; charset=UTF-8");
        return m;
    }

    private static List<LanServerConfig.MediaItem> parseDriveV1Files(String body, String label) throws IOException {
        JSONObject root = parseJson(body);
        JSONArray arr = root.optJSONArray("files");
        if (arr == null) throw new IOException(label + " 目录读取失败: " + root.optString("error_description", body));
        List<LanServerConfig.MediaItem> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject it = arr.optJSONObject(i);
            if (it == null) continue;
            String name = it.optString("name", "");
            String id = it.optString("id", "");
            if (name.isEmpty() || id.isEmpty()) continue;
            boolean isDir = "drive#folder".equalsIgnoreCase(it.optString("kind", ""));
            long size = Long.parseLong(it.optString("size", "0").isEmpty() ? "0" : it.optString("size", "0"));
            out.add(new LanServerConfig.MediaItem(name, id, isDir, size, "", "", ""));
        }
        return out;
    }

    private static ResolvedStream parseDriveV1Download(String body, long fallbackSize, String label) throws IOException {
        JSONObject root = parseJson(body);
        String url = root.optString("web_content_link", "");
        if (url.isEmpty()) {
            JSONArray medias = root.optJSONArray("medias");
            if (medias != null && medias.length() > 0) {
                JSONObject link = medias.optJSONObject(0).optJSONObject("link");
                if (link != null) url = link.optString("url", "");
            }
        }
        if (url.isEmpty()) throw new IOException(label + " 未返回可播放直链");
        return new ResolvedStream(url, headersOf("User-Agent", UA_DESKTOP), fallbackSize);
    }

    // =========================================================================
    // Unified Stream Resolution, Loopback Proxy Factory, and Subtitles
    // =========================================================================

    public static ResolvedStream resolveDownload(CloudAccountConfig acc, LanServerConfig.MediaItem item)
            throws IOException {
        if (acc == null || item == null) throw new IOException("无效的云盘文件");
        switch (acc.provider) {
            case CloudAccountConfig.PROVIDER_115:      return resolve115(acc, item);
            case CloudAccountConfig.PROVIDER_QUARK:    return resolveQuark(acc, item);
            case CloudAccountConfig.PROVIDER_ALIYUN:   return resolveAliyun(acc, item);
            case CloudAccountConfig.PROVIDER_BAIDU:    return resolveBaidu(acc, item);
            case CloudAccountConfig.PROVIDER_123PAN:   return resolve123Pan(acc, item);
            case CloudAccountConfig.PROVIDER_ONEDRIVE: return resolveOneDrive(acc, item);
            case CloudAccountConfig.PROVIDER_PIKPAK:   return resolvePikPak(acc, item);
            case CloudAccountConfig.PROVIDER_THUNDER:  return resolveThunder(acc, item);
            case CloudAccountConfig.PROVIDER_GUANGYA:  return resolveGuangya(acc, item);
            default: throw new IOException("不支持的云盘: " + acc.provider);
        }
    }

    /** Create a loopback Range-proxy SourceFactory with lazy URL resolution and auto-refresh on 401/403/410. */
    public static LanStreamProxy.SourceFactory createProxySource(CloudAccountConfig acc, LanServerConfig.MediaItem item)
            throws IOException {
        ResolvedStream initial = resolveDownload(acc, item);
        return new LanStreamProxy.HttpRangeSourceFactory(
            item.name,
            guessMime(item.name),
            initial.size > 0 ? initial.size : item.sizeBytes,
            initial.url,
            initial.headers,
            () -> {
                ResolvedStream fresh = resolveDownload(acc, item);
                return new LanStreamProxy.HttpTarget(fresh.url, fresh.headers);
            }
        );
    }

    /** Register a cloud media file on LanStreamProxy and return its local loopback HTTP URL. */
    public static String resolvePlayableUrl(LanStreamProxy proxy, CloudAccountConfig acc,
                                            LanServerConfig.MediaItem item) throws IOException {
        return proxy.registerSource(createProxySource(acc, item));
    }

    /** Stable resume key independent of ephemeral CDN URLs and loopback proxy port. */
    public static String buildResumeKey(CloudAccountConfig acc, LanServerConfig.MediaItem item) {
        return "cloud://" + acc.provider + "/" + acc.id + "/" + item.path;
    }

    /** Open an InputStream for an external subtitle (.srt/.ass/.ssa/.vtt) stored on a cloud drive. */
    public static InputStream openSubtitleStream(CloudAccountConfig acc, LanServerConfig.MediaItem subItem)
            throws IOException {
        ResolvedStream rs = resolveDownload(acc, subItem);
        HttpURLConnection conn = openHttp(rs.url, "GET", rs.headers, 0L);
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            conn.disconnect();
            throw new IOException("云盘字幕下载失败 HTTP " + code);
        }
        return conn.getInputStream();
    }

    // =========================================================================
    // HTTP Helpers
    // =========================================================================

    private static final class HttpResult {
        final int code;
        final String body;
        HttpResult(int code, String body) { this.code = code; this.body = body; }
    }

    static HttpURLConnection openHttp(String urlStr, String method, Map<String, String> headers, long rangeStart)
            throws IOException {
        String current = urlStr;
        for (int hops = 0; hops < 6; hops++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod(method);
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            if (rangeStart > 0) {
                conn.setRequestProperty("Range", "bytes=" + rangeStart + "-");
            }
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) throw new IOException("HTTP " + code + " 缺少 Location");
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            return conn;
        }
        throw new IOException("HTTP 重定向次数过多");
    }

    private static String httpGet(String url, Map<String, String> headers) throws IOException {
        HttpResult r = httpRequest("GET", url, null, headers);
        return r.body;
    }

    private static String httpPostForm(String url, String formBody, Map<String, String> headers) throws IOException {
        Map<String, String> h = new LinkedHashMap<>(headers);
        h.put("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
        return httpRequest("POST", url, formBody.getBytes(StandardCharsets.UTF_8), h).body;
    }

    private static String httpPostJson(String url, String jsonBody, Map<String, String> headers) throws IOException {
        Map<String, String> h = new LinkedHashMap<>(headers);
        h.put("Content-Type", "application/json; charset=UTF-8");
        return httpRequest("POST", url, jsonBody.getBytes(StandardCharsets.UTF_8), h).body;
    }

    private static HttpResult httpRequest(String method, String urlStr, byte[] body, Map<String, String> headers)
            throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestMethod(method);
        conn.setInstanceFollowRedirects(true);
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
        }
        if (body != null) {
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body);
            }
        }
        int code = conn.getResponseCode();
        InputStream in = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
        String resp = readAllUtf8(in);
        conn.disconnect();
        return new HttpResult(code, resp);
    }

    private static String readAllUtf8(InputStream in) throws IOException {
        if (in == null) return "";
        try (InputStream s = in; ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = s.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toString("UTF-8");
        }
    }

    private static JSONObject parseJson(String raw) throws IOException {
        try {
            return new JSONObject(raw == null || raw.trim().isEmpty() ? "{}" : raw);
        } catch (Exception e) {
            throw new IOException("JSON 解析失败: " + e.getMessage());
        }
    }

    private static String baseOr(String key, String fallback) {
        String ov = TEST_BASE_OVERRIDES.get(key);
        return (ov != null && !ov.isEmpty()) ? ov : fallback;
    }

    private static void requireCookie(CloudAccountConfig acc, String label) throws IOException {
        if (acc.cookie == null || acc.cookie.trim().isEmpty()) {
            throw new IOException(label + " 未登录（缺少 Cookie）");
        }
    }

    private static void requireBearer(CloudAccountConfig acc, String label) throws IOException {
        if (acc.accessToken == null || acc.accessToken.trim().isEmpty()) {
            throw new IOException(label + " 未登录（缺少 Access Token）");
        }
    }

    private static String uaOf(CloudAccountConfig acc, String fallback) {
        return (acc.userAgent != null && !acc.userAgent.isEmpty()) ? acc.userAgent : fallback;
    }

    private static Map<String, String> headersOf(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            if (kv[i] != null && kv[i + 1] != null) m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s == null ? "" : s, "UTF-8"); }
        catch (Exception e) { return s == null ? "" : s; }
    }

    private static String jsonEsc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String guessMime(String name) {
        if (name == null) return "video/mp4";
        String n = name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".mkv")) return "video/x-matroska";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".mov")) return "video/quicktime";
        if (n.endsWith(".avi")) return "video/x-msvideo";
        if (n.endsWith(".ts") || n.endsWith(".m2ts")) return "video/mp2t";
        if (n.endsWith(".flv")) return "video/x-flv";
        return "video/mp4";
    }
}
