package dev.pulsar.home;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Cloud Drive UI inside MainActivity Tab 2 ("影院"):
 * - Quick-add grid for all 8 Thru3D-supported cloud drives (115, Quark, Aliyun, Baidu, 123Pan, OneDrive, PikPak, Thunder)
 * - Native pure-Java QR code login dialog with auto-polling (115, Aliyun, OneDrive)
 * - Embedded WebView login dialog with automatic Cookie & localStorage Token extraction (all 8 providers)
 * - Manual Cookie / AccessToken / RefreshToken fallback editor
 * - Cloud File Browser dialog with breadcrumb navigation & direct 3D Cinema playback
 */
public final class CloudBrowserUi {
    private static final int CARD_BG     = 0xff111b2e;
    private static final int CARD_STROKE = 0xff243652;
    private static final int BTN_BG      = 0xff192740;
    private static final int BTN_STROKE  = 0xff2c4163;
    private static final int INPUT_BG    = 0xff0d1524;
    private static final int ACCENT      = 0xff4ee8d2;
    private static final int TEXT_HI     = 0xffecf2ff;
    private static final int TEXT_LO     = 0xff93a6be;

    public interface HostCallback {
        void onPlayCloudItem(CloudAccountConfig account, LanServerConfig.MediaItem item,
                             List<LanServerConfig.MediaItem> siblings);
        void onLoadCloudSubtitle(CloudAccountConfig account, LanServerConfig.MediaItem subItem);
    }

    private final Activity activity;
    private final HostCallback callback;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final float density;

    private LinearLayout accountsListBox;

    public CloudBrowserUi(Activity activity, HostCallback callback) {
        this.activity = activity;
        this.callback = callback;
        this.density = activity.getResources().getDisplayMetrics().density;
    }

    /** Build the "云盘直连" card placed inside Tab 2 ("影院"). */
    public LinearLayout buildCloudCard() {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(pillBg(CARD_BG, CARD_STROKE, 14));
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.setMargins(0, 0, 0, dp(10));
        card.setLayoutParams(clp);

        TextView head = new TextView(activity);
        head.setText("云盘直连（APP 登录 · VR 内选片）");
        head.setTextColor(ACCENT);
        head.setTextSize(15);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(head);

        TextView sub = new TextView(activity);
        sub.setText("在 APP 完成 115 / 夸克 / 阿里 / 百度 / 123 / OneDrive / PikPak / 迅雷 / 光鸭 登录后，佩戴眼镜可在 VR 影院「选片 → 云盘」直接浏览播放");
        sub.setTextColor(TEXT_LO);
        sub.setTextSize(11);
        sub.setPadding(0, dp(2), 0, dp(8));
        card.addView(sub);

        // 3x3 quick-add provider grid (9 cloud drives)
        String[] providers = CloudAccountConfig.ALL_PROVIDERS;
        int cols = 3;
        for (int start = 0; start < providers.length; start += cols) {
            LinearLayout r = row();
            for (int c = 0; c < cols; c++) {
                int idx = start + c;
                if (idx < providers.length) {
                    final String p = providers[idx];
                    Button b = btn("☁ " + CloudAccountConfig.providerBadge(p), v -> showAddOrLoginDialog(p, null));
                    b.setTextSize(11.5f);
                    r.addView(b, weightLp());
                } else {
                    View spacer = new View(activity);
                    r.addView(spacer, weightLp());
                }
            }
            if (start > 0) {
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.setMargins(0, dp(5), 0, 0);
                r.setLayoutParams(rlp);
            }
            card.addView(r);
        }

        card.addView(sectionLabel("已登录云盘账号"));
        accountsListBox = new LinearLayout(activity);
        accountsListBox.setOrientation(LinearLayout.VERTICAL);
        card.addView(accountsListBox);

        refreshAccountsList();
        return card;
    }

    public void refreshAccountsList() {
        if (accountsListBox == null) return;
        accountsListBox.removeAllViews();
        List<CloudAccountConfig> accounts = CloudAccountConfig.loadAll(activity);
        if (accounts.isEmpty()) {
            TextView empty = new TextView(activity);
            empty.setText("尚未登录云盘，点击上方任意云盘图标开始扫码或网页登录");
            empty.setTextColor(TEXT_LO);
            empty.setTextSize(11);
            empty.setPadding(dp(4), dp(4), dp(4), dp(4));
            accountsListBox.addView(empty);
            return;
        }
        for (CloudAccountConfig acc : accounts) {
            accountsListBox.addView(buildAccountRow(acc));
        }
    }

    private View buildAccountRow(CloudAccountConfig acc) {
        LinearLayout r = new LinearLayout(activity);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setBackground(pillBg(INPUT_BG, CARD_STROKE, 10));
        r.setPadding(dp(10), dp(8), dp(8), dp(8));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.setMargins(0, dp(4), 0, 0);
        r.setLayoutParams(rlp);

        LinearLayout info = new LinearLayout(activity);
        info.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(activity);
        title.setText("[" + CloudAccountConfig.providerBadge(acc.provider) + "] " + acc.displayName);
        title.setTextColor(TEXT_HI);
        title.setTextSize(13);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(title);

        TextView detail = new TextView(activity);
        detail.setText(acc.summaryLabel());
        detail.setTextColor(TEXT_LO);
        detail.setTextSize(11);
        detail.setSingleLine(true);
        info.addView(detail);
        r.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button browse = primaryBtn("浏览", v -> openCloudBrowser(acc));
        browse.setPadding(dp(10), dp(5), dp(10), dp(5));
        r.addView(browse, wrapLp(dp(4)));

        Button relogin = btn("登录", v -> showAddOrLoginDialog(acc.provider, acc));
        relogin.setPadding(dp(8), dp(5), dp(8), dp(5));
        r.addView(relogin, wrapLp(dp(4)));

        Button del = btn("删", v -> {
            CloudAccountConfig.remove(activity, acc.id);
            refreshAccountsList();
            toast("已移除 " + acc.displayName);
        });
        del.setPadding(dp(8), dp(5), dp(8), dp(5));
        r.addView(del, wrapLp(dp(4)));
        return r;
    }

    // =========================================================================
    // Add / Login Dialog (Native QR + Embedded WebView + Manual Cookie/Token)
    // =========================================================================

    private void showAddOrLoginDialog(String provider, CloudAccountConfig existing) {
        ScrollView sv = new ScrollView(activity);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(12), dp(16), dp(12));
        sv.addView(box);

        TextView hint = new TextView(activity);
        hint.setText(CloudAccountConfig.loginHint(provider));
        hint.setTextColor(TEXT_LO);
        hint.setTextSize(11.5f);
        hint.setPadding(0, 0, 0, dp(10));
        box.addView(hint);

        final AlertDialog[] dlgRef = new AlertDialog[1];

        // Primary login buttons: Native QR (where supported) + Embedded WebView Login
        LinearLayout quickRow = row();
        if (CloudAccountConfig.supportsNativeQr(provider)) {
            Button qrBtn = primaryBtn("📱 原生扫码登录", v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                showNativeQrDialog(provider, existing);
            });
            quickRow.addView(qrBtn, weightLp());
        }
        Button webBtn = CloudAccountConfig.supportsNativeQr(provider)
            ? btn("🌐 内置网页登录", v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                showWebViewLoginDialog(provider, existing);
            })
            : primaryBtn("🌐 内置网页 / 扫码登录", v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                showWebViewLoginDialog(provider, existing);
            });
        quickRow.addView(webBtn, weightLp());
        box.addView(quickRow);

        box.addView(sectionLabel("或手动粘贴凭证（高级）"));
        EditText nameEdit = edit("显示名称", existing != null ? existing.displayName : CloudAccountConfig.providerLabel(provider));
        EditText cookieEdit = edit("Cookie（115 / 夸克 / 百度网页版）", existing != null ? existing.cookie : "");
        EditText tokenEdit = edit("Access Token（123云盘 / OneDrive / PikPak / 迅雷 / 百度OpenAPI）", existing != null ? existing.accessToken : "");
        EditText refreshEdit = edit("Refresh Token（阿里云盘 / OneDrive）", existing != null ? existing.refreshToken : "");
        EditText driveEdit = edit("Drive ID（阿里云盘可选，留空自动获取）", existing != null ? existing.driveId : "");

        box.addView(nameEdit);
        box.addView(cookieEdit);
        box.addView(tokenEdit);
        box.addView(refreshEdit);
        if (CloudAccountConfig.PROVIDER_ALIYUN.equals(provider)) box.addView(driveEdit);

        TextView statusTxt = new TextView(activity);
        statusTxt.setTextColor(ACCENT);
        statusTxt.setTextSize(11.5f);
        statusTxt.setPadding(0, dp(6), 0, 0);
        box.addView(statusTxt);

        AlertDialog dlg = new AlertDialog.Builder(activity)
            .setTitle((existing == null ? "登录 " : "更新 ") + CloudAccountConfig.providerLabel(provider))
            .setView(sv)
            .setPositiveButton("保存并浏览", null)
            .setNegativeButton("取消", null)
            .create();
        dlgRef[0] = dlg;
        dlg.show();

        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            CloudAccountConfig acc = existing != null ? existing : new CloudAccountConfig(provider, "");
            String nm = nameEdit.getText().toString().trim();
            acc.displayName = nm.isEmpty() ? CloudAccountConfig.providerLabel(provider) : nm;
            acc.cookie = cookieEdit.getText().toString().trim();
            if (CloudAccountConfig.PROVIDER_GUANGYA.equals(provider)) {
                acc.guangyaSubject = "";
                acc.renewGuangya = null;
            }
            acc.accessToken = tokenEdit.getText().toString().trim();
            acc.refreshToken = refreshEdit.getText().toString().trim();
            if (CloudAccountConfig.PROVIDER_ALIYUN.equals(provider)) {
                acc.driveId = driveEdit.getText().toString().trim();
            }
            if (acc.cookie.isEmpty() && acc.accessToken.isEmpty() && acc.refreshToken.isEmpty()) {
                statusTxt.setText("请先扫码/网页登录，或粘贴 Cookie / Token");
                return;
            }
            statusTxt.setText("正在验证云盘连接...");
            Thread t = new Thread(() -> {
                try {
                    List<LanServerConfig.MediaItem> items = CloudDriveClient.listDirectory(acc, acc.defaultRootId());
                    CloudAccountConfig.upsert(activity, acc);
                    ui.post(() -> {
                        refreshAccountsList();
                        dlg.dismiss();
                        toast("登录成功，根目录 " + items.size() + " 项");
                        openCloudBrowser(acc);
                    });
                } catch (Throwable e) {
                    ui.post(() -> statusTxt.setText("验证失败: " + e.getMessage()));
                }
            }, "CloudVerify");
            t.setDaemon(true);
            t.start();
        });
    }

    // =========================================================================
    // Native QR Code Login Dialog (115 / Aliyun Drive / OneDrive Device Code)
    // =========================================================================

    private void showNativeQrDialog(String provider, CloudAccountConfig existing) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(18), dp(14), dp(18), dp(14));

        TextView hintTv = new TextView(activity);
        hintTv.setText("正在向 " + CloudAccountConfig.providerLabel(provider) + " 请求登录二维码...");
        hintTv.setTextColor(TEXT_HI);
        hintTv.setTextSize(12.5f);
        hintTv.setGravity(Gravity.CENTER);
        hintTv.setPadding(0, 0, 0, dp(10));
        box.addView(hintTv);

        ImageView qrImg = new ImageView(activity);
        int qrPx = dp(220);
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(qrPx, qrPx);
        qrImg.setLayoutParams(qlp);
        qrImg.setBackgroundColor(0xFFFFFFFF);
        qrImg.setScaleType(ImageView.ScaleType.FIT_CENTER);
        box.addView(qrImg);

        TextView codeTv = new TextView(activity);
        codeTv.setTextColor(ACCENT);
        codeTv.setTextSize(20);
        codeTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        codeTv.setGravity(Gravity.CENTER);
        codeTv.setPadding(0, dp(8), 0, 0);
        codeTv.setVisibility(View.GONE);
        box.addView(codeTv);

        TextView statusTv = new TextView(activity);
        statusTv.setText("正在初始化...");
        statusTv.setTextColor(TEXT_LO);
        statusTv.setTextSize(12);
        statusTv.setGravity(Gravity.CENTER);
        statusTv.setPadding(0, dp(8), 0, 0);
        box.addView(statusTv);

        AtomicBoolean cancelled = new AtomicBoolean(false);
        AlertDialog dlg = new AlertDialog.Builder(activity)
            .setTitle(CloudAccountConfig.providerLabel(provider) + " · 扫码登录")
            .setView(box)
            .setNeutralButton("刷新二维码", null)
            .setNegativeButton("取消", (d, w) -> cancelled.set(true))
            .create();
        dlg.setOnDismissListener(d -> cancelled.set(true));
        dlg.show();

        final Runnable[] startSessionRef = new Runnable[1];
        startSessionRef[0] = () -> {
            cancelled.set(false);
            statusTv.setText("正在获取二维码...");
            Thread t = new Thread(() -> {
                try {
                    CloudDriveClient.QrLoginSession session = CloudDriveClient.startQrLogin(provider);
                    Bitmap bmp = QrCodeBitmap.renderBitmap(session.qrContent, Math.max(480, qrPx));
                    ui.post(() -> {
                        if (cancelled.get()) return;
                        qrImg.setImageBitmap(bmp);
                        hintTv.setText(session.hintText);
                        if (!session.userCode.isEmpty()) {
                            codeTv.setText("设备码: " + session.userCode);
                            codeTv.setVisibility(View.VISIBLE);
                        }
                        statusTv.setText("等待手机扫码...");
                    });

                    // Poll loop until confirmed, expired, or dialog dismissed
                    while (!cancelled.get()) {
                        try { Thread.sleep(session.intervalSec * 1000L); } catch (InterruptedException ie) { break; }
                        if (cancelled.get()) break;
                        CloudDriveClient.QrPollResult pr = CloudDriveClient.pollQrLogin(session);
                        ui.post(() -> {
                            if (!cancelled.get()) statusTv.setText(pr.message);
                        });
                        if (pr.state == CloudDriveClient.QrPollResult.STATE_CONFIRMED && pr.account != null) {
                            CloudAccountConfig acc = pr.account;
                            if (existing != null) acc.id = existing.id;
                            CloudAccountConfig.upsert(activity, acc);
                            ui.post(() -> {
                                cancelled.set(true);
                                refreshAccountsList();
                                dlg.dismiss();
                                toast(acc.displayName + " 登录成功");
                                openCloudBrowser(acc);
                            });
                            return;
                        }
                        if (pr.state == CloudDriveClient.QrPollResult.STATE_EXPIRED
                                || pr.state == CloudDriveClient.QrPollResult.STATE_ERROR) {
                            return;
                        }
                    }
                } catch (Throwable e) {
                    ui.post(() -> {
                        if (!cancelled.get()) statusTv.setText("获取二维码失败: " + e.getMessage());
                    });
                }
            }, "CloudQrPoll");
            t.setDaemon(true);
            t.start();
        };

        dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            cancelled.set(true);
            ui.postDelayed(() -> startSessionRef[0].run(), 150);
        });
        startSessionRef[0].run();
    }

    // =========================================================================
    // Embedded WebView Login Dialog (Auto-extracts Cookies & localStorage Tokens)
    // =========================================================================

    @SuppressLint("SetJavaScriptEnabled")
    private void showWebViewLoginDialog(String provider, CloudAccountConfig existing) {
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);

        TextView tip = new TextView(activity);
        tip.setText("请在下方网页中扫码或输入账号完成登录，看到文件列表后点击「✅ 提取凭证并保存」");
        tip.setTextColor(ACCENT);
        tip.setTextSize(11.5f);
        tip.setBackgroundColor(CARD_BG);
        tip.setPadding(dp(12), dp(8), dp(12), dp(8));
        root.addView(tip);

        WebView wv = new WebView(activity);
        wv.setFocusable(true);
        wv.setFocusableInTouchMode(true);
        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        ws.setUserAgentString(CloudDriveClient.UA_DESKTOP);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true);
        wv.setWebViewClient(new WebViewClient());
        wv.setWebChromeClient(new WebChromeClient());
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(420));
        wv.setLayoutParams(wlp);
        root.addView(wv);

        wv.loadUrl(CloudAccountConfig.webLoginUrl(provider));

        AlertDialog dlg = new AlertDialog.Builder(activity)
            .setTitle(CloudAccountConfig.providerLabel(provider) + " · 网页登录")
            .setView(root)
            .setPositiveButton("✅ 提取凭证并保存", null)
            .setNegativeButton("关闭", null)
            .create();
        dlg.setOnDismissListener(d -> {
            try { wv.destroy(); } catch (Throwable ignored) {}
        });
        dlg.show();
        // AlertDialog without an EditText sets FLAG_ALT_FOCUSABLE_IM by default, which blocks the soft keyboard
        // inside embedded WebViews (e.g., phone-number login on Quark/Guangya/Baidu/115). Clear it explicitly!
        if (dlg.getWindow() != null) {
            dlg.getWindow().clearFlags(
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
            dlg.getWindow().setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        wv.requestFocus(View.FOCUS_DOWN);

        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            CookieManager.getInstance().flush();
            String urlNow = wv.getUrl();
            String cookie = collectCookiesForProvider(provider, urlNow);

            // Also inspect localStorage & sessionStorage for Bearer / refresh tokens (123Pan, Aliyun, PikPak, Thunder, Guangya)
            String js = "(function(){try{var out={};function scan(st){if(!st)return;for(var i=0;i<st.length;i++){"
                + "var k=st.key(i);var val=st.getItem(k)||'';var kl=k.toLowerCase();"
                + "if(kl.indexOf('token')>=0||kl.indexOf('cred')>=0||kl.indexOf('auth')>=0||kl.indexOf('user')>=0){"
                + "out[k]=val;}}}scan(localStorage);scan(sessionStorage);return JSON.stringify(out);}catch(e){return '{}';}})();";

            boolean guangya = CloudAccountConfig.PROVIDER_GUANGYA.equals(provider);
            wv.evaluateJavascript(guangya ? GuangyaSession.READ : js, rawJson -> {
                CloudAccountConfig acc = existing != null ? existing
                    : new CloudAccountConfig(provider, CloudAccountConfig.providerLabel(provider));
                if (guangya) {
                    if (rawJson == null || "null".equals(rawJson)) {
                        toast("请先进入光鸭网盘文件列表"); return;
                    }
                    try {
                        GuangyaSession.applyWebLogin(acc, rawJson, false);
                    } catch (org.json.JSONException | java.io.IOException e) {
                        android.util.Log.e("PulsarHome", "光鸭登录解析失败 " + e.getClass().getSimpleName());
                        toast("无法核对光鸭登录，请确认已进入文件列表"); return;
                    }
                    acc.cookie = cookie;
                } else {
                    if (!cookie.isEmpty()) acc.cookie = cookie;
                    parseWebTokensIntoAccount(rawJson, acc);
                }

                if (acc.cookie.isEmpty() && acc.accessToken.isEmpty() && acc.refreshToken.isEmpty()) {
                    toast("尚未检测到登录凭证，请先完成网页登录再点击提取");
                    return;
                }
                CloudAccountConfig.upsert(activity, acc);
                refreshAccountsList();
                dlg.dismiss();
                toast("已提取 " + CloudAccountConfig.providerLabel(provider) + " 凭证");
                openCloudBrowser(acc);
            });
        });
    }

    private String collectCookiesForProvider(String provider, String currentUrl) {
        CookieManager cm = CookieManager.getInstance();
        String[] domains;
        switch (provider) {
            case CloudAccountConfig.PROVIDER_QUARK:
                domains = new String[]{"https://pan.quark.cn/", "https://drive-pc.quark.cn/", "https://quark.cn/"};
                break;
            case CloudAccountConfig.PROVIDER_115:
                domains = new String[]{"https://115.com/", "https://webapi.115.com/"};
                break;
            case CloudAccountConfig.PROVIDER_BAIDU:
                domains = new String[]{"https://pan.baidu.com/", "https://baidu.com/"};
                break;
            case CloudAccountConfig.PROVIDER_123PAN:
                domains = new String[]{"https://www.123pan.com/", "https://www.123865.com/"};
                break;
            case CloudAccountConfig.PROVIDER_GUANGYA:
                domains = new String[]{"https://www.guangyapan.com/", "https://api.guangyapan.com/", "https://account.guangyapan.com/"};
                break;
            default:
                domains = new String[]{CloudAccountConfig.webLoginUrl(provider)};
                break;
        }
        String best = "";
        if (currentUrl != null && currentUrl.startsWith("http")) {
            String c = cm.getCookie(currentUrl);
            if (c != null && c.length() > best.length()) best = c;
        }
        for (String d : domains) {
            String c = cm.getCookie(d);
            if (c != null && c.length() > best.length()) best = c;
        }
        return best;
    }

    private void parseWebTokensIntoAccount(String rawJsResult, CloudAccountConfig acc) {
        if (rawJsResult == null || rawJsResult.isEmpty() || "null".equals(rawJsResult)) return;
        try {
            // evaluateJavascript returns a JSON-encoded string literal
            String unwrapped = rawJsResult;
            if (unwrapped.startsWith("\"") && unwrapped.endsWith("\"")) {
                unwrapped = new JSONObject("{\"v\":" + unwrapped + "}").optString("v", "{}");
            }
            JSONObject map = new JSONObject(unwrapped);
            java.util.Iterator<String> keys = map.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                String val = map.optString(k, "").trim();
                if (val.isEmpty()) continue;
                if (val.startsWith("{")) {
                    JSONObject inner = new JSONObject(val);
                    String at = inner.optString("access_token", inner.optString("accessToken", ""));
                    String rt = inner.optString("refresh_token", inner.optString("refreshToken", ""));
                    String did = inner.optString("default_drive_id", inner.optString("defaultDriveId", ""));
                    if (!at.isEmpty()) acc.accessToken = at;
                    if (!rt.isEmpty()) acc.refreshToken = rt;
                    if (!did.isEmpty()) acc.driveId = did;
                } else if (k.equalsIgnoreCase("authorToken") || k.toLowerCase().contains("access_token")
                        || k.equalsIgnoreCase("token")) {
                    if (acc.accessToken.isEmpty()) acc.accessToken = val.replace("\"", "");
                } else if (k.toLowerCase().contains("refresh_token")) {
                    if (acc.refreshToken.isEmpty()) acc.refreshToken = val.replace("\"", "");
                }
            }
        } catch (Throwable ignored) {}
    }

    // =========================================================================
    // Cloud File Browser Dialog
    // =========================================================================

    private static final class BrowseNode {
        final String folderId;
        final String label;
        BrowseNode(String folderId, String label) { this.folderId = folderId; this.label = label; }
    }

    private void openCloudBrowser(CloudAccountConfig acc) {
        GuangyaSession.bind(activity, acc);
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(12), dp(8), dp(12), dp(8));

        LinearLayout navRow = row();
        Button upBtn = btn("⬅ 上级", null);
        Button refreshBtn = btn("🔄 刷新", null);
        navRow.addView(upBtn, wrapLp(0));
        navRow.addView(refreshBtn, wrapLp(dp(6)));

        TextView pathTv = new TextView(activity);
        pathTv.setTextColor(ACCENT);
        pathTv.setTextSize(12);
        pathTv.setSingleLine(true);
        pathTv.setEllipsize(TextUtils.TruncateAt.START);
        pathTv.setPadding(dp(8), 0, 0, 0);
        navRow.addView(pathTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(navRow);

        TextView statusTv = new TextView(activity);
        statusTv.setText("正在加载云盘目录...");
        statusTv.setTextColor(TEXT_LO);
        statusTv.setTextSize(11);
        statusTv.setPadding(dp(2), dp(6), dp(2), dp(6));
        root.addView(statusTv);

        ScrollView sv = new ScrollView(activity);
        LinearLayout listBox = new LinearLayout(activity);
        listBox.setOrientation(LinearLayout.VERTICAL);
        sv.addView(listBox);
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(380)));

        Deque<BrowseNode> stack = new ArrayDeque<>();
        stack.push(new BrowseNode(acc.defaultRootId(), "根目录"));
        AtomicReference<List<LanServerConfig.MediaItem>> currentItems = new AtomicReference<>(new ArrayList<>());

        AlertDialog dlg = new AlertDialog.Builder(activity)
            .setTitle("☁ " + acc.displayName)
            .setView(root)
            .setNegativeButton("关闭", null)
            .create();
        dlg.show();

        final Runnable[] loadRef = new Runnable[1];
        loadRef[0] = () -> {
            BrowseNode cur = stack.peek();
            if (cur == null) return;
            StringBuilder crumb = new StringBuilder();
            List<BrowseNode> rev = new ArrayList<>(stack);
            for (int i = rev.size() - 1; i >= 0; i--) {
                if (crumb.length() > 0) crumb.append(" / ");
                crumb.append(rev.get(i).label);
            }
            pathTv.setText(crumb.toString());
            upBtn.setEnabled(stack.size() > 1);
            statusTv.setText("正在读取云盘目录...");
            listBox.removeAllViews();

            Thread t = new Thread(() -> {
                try {
                    List<LanServerConfig.MediaItem> items = CloudDriveClient.listDirectory(acc, cur.folderId);
                    if (!CloudAccountConfig.PROVIDER_GUANGYA.equals(acc.provider))
                        CloudAccountConfig.upsert(activity, acc);
                    currentItems.set(items);
                    ui.post(() -> {
                        statusTv.setText("共 " + items.size() + " 项（点击视频直连 VR 3D 影院，点击字幕外挂）");
                        listBox.removeAllViews();
                        if (items.isEmpty()) {
                            TextView em = new TextView(activity);
                            em.setText("此文件夹为空");
                            em.setTextColor(TEXT_LO);
                            em.setPadding(dp(6), dp(10), dp(6), dp(10));
                            listBox.addView(em);
                            return;
                        }
                        for (LanServerConfig.MediaItem it : items) {
                            listBox.addView(buildFileRow(acc, it, items, stack, loadRef[0], dlg));
                        }
                    });
                } catch (Throwable e) {
                    ui.post(() -> statusTv.setText("加载失败: " + e.getMessage()));
                }
            }, "CloudList");
            t.setDaemon(true);
            t.start();
        };

        upBtn.setOnClickListener(v -> {
            if (stack.size() > 1) {
                stack.pop();
                loadRef[0].run();
            }
        });
        refreshBtn.setOnClickListener(v -> loadRef[0].run());
        loadRef[0].run();
    }

    private View buildFileRow(CloudAccountConfig acc, LanServerConfig.MediaItem item,
                              List<LanServerConfig.MediaItem> siblings,
                              Deque<BrowseNode> stack, Runnable reload, AlertDialog dlg) {
        LinearLayout r = new LinearLayout(activity);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setBackground(pillBg(INPUT_BG, CARD_STROKE, 8));
        r.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.setMargins(0, dp(4), 0, 0);
        r.setLayoutParams(rlp);

        String icon = item.directory ? "📁 " : (item.isVideo() ? "🎬 " : (item.isSubtitle() ? "💬 " : "📄 "));
        TextView nameTv = new TextView(activity);
        nameTv.setText(icon + item.name);
        nameTv.setTextColor(item.directory || item.isVideo() || item.isSubtitle() ? TEXT_HI : TEXT_LO);
        nameTv.setTextSize(12.5f);
        nameTv.setSingleLine(true);
        nameTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        r.addView(nameTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (!item.directory && item.sizeBytes > 0) {
            TextView sz = new TextView(activity);
            sz.setText(formatSize(item.sizeBytes));
            sz.setTextColor(TEXT_LO);
            sz.setTextSize(10.5f);
            sz.setPadding(dp(6), 0, 0, 0);
            r.addView(sz);
        }

        r.setOnClickListener(v -> {
            if (item.directory) {
                stack.push(new BrowseNode(item.path, item.name));
                reload.run();
            } else if (item.isVideo()) {
                dlg.dismiss();
                if (callback != null) callback.onPlayCloudItem(acc, item, siblings);
            } else if (item.isSubtitle()) {
                if (callback != null) callback.onLoadCloudSubtitle(acc, item);
                toast("正在加载云盘字幕: " + item.name);
            } else {
                toast("暂不支持直接播放此文件类型");
            }
        });
        return r;
    }

    // =========================================================================
    // UI Helpers (Matches LanBrowserUi dark glass theme)
    // =========================================================================

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(activity);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    private TextView sectionLabel(String txt) {
        TextView tv = new TextView(activity);
        tv.setText(txt);
        tv.setTextColor(TEXT_LO);
        tv.setTextSize(11.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(2), dp(8), dp(2), dp(2));
        return tv;
    }

    private EditText edit(String hint, String value) {
        EditText e = new EditText(activity);
        e.setHint(hint);
        e.setText(value == null ? "" : value);
        e.setTextColor(TEXT_HI);
        e.setHintTextColor(TEXT_LO);
        e.setTextSize(12);
        e.setSingleLine(true);
        e.setBackground(pillBg(INPUT_BG, BTN_STROKE, 8));
        e.setPadding(dp(10), dp(7), dp(10), dp(7));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, 0);
        e.setLayoutParams(lp);
        return e;
    }

    private Button btn(String label, View.OnClickListener l) {
        Button b = new Button(activity);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(TEXT_HI);
        b.setTextSize(12);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(8), dp(6), dp(8), dp(6));
        b.setBackground(pillBg(BTN_BG, BTN_STROKE, 9));
        if (l != null) b.setOnClickListener(l);
        return b;
    }

    private Button primaryBtn(String label, View.OnClickListener l) {
        Button b = btn(label, l);
        b.setTextColor(0xff07131a);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(pillBg(ACCENT, ACCENT, 9));
        return b;
    }

    private GradientDrawable pillBg(int fill, int stroke, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setStroke(Math.max(1, dp(1)), stroke);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private LinearLayout.LayoutParams weightLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(3), 0, dp(3), 0);
        return lp;
    }

    private LinearLayout.LayoutParams wrapLp(int leftMarginPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(leftMarginPx, 0, 0, 0);
        return lp;
    }

    private int dp(int v) { return Math.round(v * density); }

    private void toast(String msg) {
        ui.post(() -> Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show());
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024L * 1024L) return String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        return String.format(java.util.Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }
}
