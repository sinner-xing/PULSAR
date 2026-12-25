package dev.pulsar.home;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Companion UI for LAN Media Servers (SMB2/3, WebDAV/WebDAVS, DLNA/UPnP, FTP/FTPS)
 * and Network Stream URL bookmarks/history inside MainActivity Tab 2 ("影院").
 */
public final class LanBrowserUi {
    private static final int BG_DARK     = 0xff090e17;
    private static final int CARD_BG     = 0xff111b2e;
    private static final int CARD_STROKE = 0xff243652;
    private static final int BTN_BG      = 0xff192740;
    private static final int BTN_STROKE  = 0xff2c4163;
    private static final int INPUT_BG    = 0xff0d1524;
    private static final int ACCENT      = 0xff4ee8d2;
    private static final int TEXT_HI     = 0xffecf2ff;
    private static final int TEXT_LO     = 0xff93a6be;

    public interface HostCallback {
        void onPlayLanItem(LanServerConfig server, LanServerConfig.MediaItem item, List<LanServerConfig.MediaItem> siblings);
        void onLoadLanSubtitle(LanServerConfig server, LanServerConfig.MediaItem subItem);
        void onPlayStreamUrl(String url);
    }

    private final Activity activity;
    private final HostCallback callback;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final float density;

    private LinearLayout savedListBox;
    private LinearLayout discoveredListBox;
    private TextView scanStatusView;
    private Button scanBtn;
    private volatile boolean scanning;
    private List<LanServerConfig> discoveredServers = new ArrayList<>();

    public LanBrowserUi(Activity activity, HostCallback callback) {
        this.activity = activity;
        this.callback = callback;
        this.density = activity.getResources().getDisplayMetrics().density;
    }

    /** Build the "局域网与网络串流" card placed inside Tab 2 ("影院"). */
    public LinearLayout buildLanCard() {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(pillBg(CARD_BG, CARD_STROKE, 14));
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.setMargins(0, 0, 0, dp(10));
        card.setLayoutParams(clp);

        TextView head = new TextView(activity);
        head.setText("局域网与网络串流");
        head.setTextColor(ACCENT);
        head.setTextSize(15);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(head);

        TextView sub = new TextView(activity);
        sub.setText("支持 SMB2/3、WebDAV/S、DLNA、FTP/S 与网络直链；已保存设备可在眼镜 VR 影院「选片 → 局域网」直接浏览");
        sub.setTextColor(TEXT_LO);
        sub.setTextSize(11);
        sub.setPadding(0, dp(2), 0, dp(8));
        card.addView(sub);

        LinearLayout actionRow = row();
        scanBtn = btn("🔍 扫描局域网", v -> triggerLanScan());
        actionRow.addView(scanBtn, weightLp());
        actionRow.addView(primaryBtn("➕ 添加设备", v -> showServerEditorDialog(null)), weightLp());
        actionRow.addView(btn("🌐 网络串流", v -> showStreamDialog()), weightLp());
        card.addView(actionRow);

        scanStatusView = new TextView(activity);
        scanStatusView.setText("点击「扫描局域网」自动发现 NAS / DLNA / SMB，或手动添加设备");
        scanStatusView.setTextColor(TEXT_LO);
        scanStatusView.setTextSize(11);
        scanStatusView.setPadding(dp(2), dp(6), dp(2), dp(4));
        card.addView(scanStatusView);

        TextView savedLbl = sectionLabel("已保存设备");
        card.addView(savedLbl);
        savedListBox = new LinearLayout(activity);
        savedListBox.setOrientation(LinearLayout.VERTICAL);
        card.addView(savedListBox);

        TextView discLbl = sectionLabel("自动发现的局域网设备");
        card.addView(discLbl);
        discoveredListBox = new LinearLayout(activity);
        discoveredListBox.setOrientation(LinearLayout.VERTICAL);
        card.addView(discoveredListBox);

        refreshServerLists();
        return card;
    }

    public void refreshServerLists() {
        if (savedListBox != null) {
            savedListBox.removeAllViews();
            List<LanServerConfig> saved = LanServerConfig.Store.loadServers(activity);
            if (saved.isEmpty()) {
                savedListBox.addView(emptyHint("暂无已保存设备，点「添加设备」配置 SMB / WebDAV / FTP"));
            } else {
                for (LanServerConfig c : saved) {
                    savedListBox.addView(buildServerRow(c, true));
                }
            }
        }
        if (discoveredListBox != null) {
            discoveredListBox.removeAllViews();
            if (discoveredServers.isEmpty()) {
                discoveredListBox.addView(emptyHint(scanning ? "正在扫描局域网设备..." : "暂无自动发现设备"));
            } else {
                for (LanServerConfig c : discoveredServers) {
                    discoveredListBox.addView(buildServerRow(c, false));
                }
            }
        }
    }

    private View buildServerRow(LanServerConfig cfg, boolean isSaved) {
        LinearLayout r = new LinearLayout(activity);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setBackground(pillBg(INPUT_BG, BTN_STROKE, 10));
        r.setPadding(dp(10), dp(8), dp(8), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(3), 0, dp(3));
        r.setLayoutParams(lp);

        LinearLayout info = new LinearLayout(activity);
        info.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(activity);
        title.setText("[" + cfg.protocolLabel() + "] " + cfg.displayTitle());
        title.setTextColor(TEXT_HI);
        title.setTextSize(13);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(title);

        TextView detail = new TextView(activity);
        detail.setText(cfg.endpointSummary());
        detail.setTextColor(TEXT_LO);
        detail.setTextSize(11);
        detail.setSingleLine(true);
        detail.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(detail);

        info.setOnClickListener(v -> showBrowserDialog(cfg));
        r.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (isSaved) {
            r.addView(miniBtn("浏览", v -> showBrowserDialog(cfg)));
            r.addView(miniBtn("编辑", v -> showServerEditorDialog(cfg)));
            r.addView(miniBtn("删", v -> {
                LanServerConfig.Store.deleteServer(activity, cfg.id);
                refreshServerLists();
                toast("已删除设备: " + cfg.displayTitle());
            }));
        } else {
            r.addView(miniBtn("打开", v -> showBrowserDialog(cfg)));
            if (!LanServerConfig.PROTO_DLNA.equals(cfg.protocol)) {
                r.addView(miniBtn("收藏", v -> {
                    LanServerConfig copy = LanServerConfig.fromJson(cfg.toJson());
                    copy.id = java.util.UUID.randomUUID().toString();
                    copy.discovered = false;
                    showServerEditorDialog(copy);
                }));
            }
        }
        return r;
    }

    private void triggerLanScan() {
        if (scanning) {
            toast("正在扫描中，请稍候...");
            return;
        }
        scanning = true;
        if (scanBtn != null) scanBtn.setText("扫描中...");
        if (scanStatusView != null) scanStatusView.setText("正在扫描局域网 DLNA / SMB / WebDAV / FTP 设备...");
        refreshServerLists();

        LanScanner.scanAsync(activity, list -> ui.post(() -> {
            scanning = false;
            discoveredServers = (list != null) ? list : new ArrayList<>();
            if (scanBtn != null) scanBtn.setText("🔍 扫描局域网");
            if (scanStatusView != null) {
                scanStatusView.setText(discoveredServers.isEmpty()
                    ? "未扫到设备，请确认已连接同一 Wi-Fi，或直接「添加设备」"
                    : ("扫描完成，发现 " + discoveredServers.size() + " 个局域网服务"));
            }
            refreshServerLists();
        }));
    }

    // =========================================================================
    // Add / Edit Server Dialog (SMB / WebDAV / WebDAVS / FTP / FTPS)
    // =========================================================================

    private void showServerEditorDialog(LanServerConfig editing) {
        final boolean isNew = (editing == null);
        final LanServerConfig cfg = isNew ? new LanServerConfig() : LanServerConfig.fromJson(editing.toJson());

        ScrollView sv = new ScrollView(activity);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(BG_DARK);
        box.setPadding(dp(16), dp(14), dp(16), dp(10));
        sv.addView(box);

        TextView head = new TextView(activity);
        head.setText(isNew ? "添加局域网设备" : "编辑设备");
        head.setTextColor(ACCENT);
        head.setTextSize(16);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        head.setPadding(0, 0, 0, dp(8));
        box.addView(head);

        final String[] protos = {
            LanServerConfig.PROTO_SMB, LanServerConfig.PROTO_WEBDAV,
            LanServerConfig.PROTO_WEBDAVS, LanServerConfig.PROTO_FTP, LanServerConfig.PROTO_FTPS
        };
        final String[] protoLabels = { "SMB", "WebDAV", "WebDAVS", "FTP", "FTPS" };
        final Button[] protoBtns = new Button[protos.length];
        final String[] selectedProto = { cfg.protocol };

        EditText nameEdit = input("显示名称（选填，例如 客厅 NAS）", cfg.name, false);
        EditText hostEdit = input("IPv4 地址或域名（例如 192.168.1.10）", cfg.host, false);
        EditText portEdit = input("端口（留空使用默认端口）", cfg.port > 0 ? String.valueOf(cfg.port) : "", false);
        portEdit.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditText pathEdit = input("共享名 / 路径（SMB 可留空自动列共享；AList 填 /dav）", cfg.shareOrPath, false);
        EditText domainEdit = input("域 / 工作组（仅 SMB 选填，可留空）", cfg.domain, false);
        EditText userEdit = input("用户名", cfg.username, false);
        EditText passEdit = input("密码", cfg.password, true);
        CheckBox cbAnon = check("匿名 / 访客登录", cfg.anonymous);
        CheckBox cbSelfSigned = check("信任局域网自签名证书（WebDAVS / FTPS）", cfg.allowSelfSigned);

        Runnable updateProtoUi = () -> {
            String p = selectedProto[0];
            for (int i = 0; i < protos.length; i++) {
                boolean active = protos[i].equals(p);
                protoBtns[i].setTextColor(active ? BG_DARK : TEXT_HI);
                protoBtns[i].setBackground(pillBg(active ? ACCENT : BTN_BG, active ? ACCENT : BTN_STROKE, 8));
            }
            boolean isSmb = LanServerConfig.PROTO_SMB.equals(p);
            boolean isTls = LanServerConfig.PROTO_WEBDAVS.equals(p) || LanServerConfig.PROTO_FTPS.equals(p);
            domainEdit.setVisibility(isSmb ? View.VISIBLE : View.GONE);
            cbSelfSigned.setVisibility(isTls ? View.VISIBLE : View.GONE);
            int defPort = LanServerConfig.PROTO_SMB.equals(p) ? 445
                : LanServerConfig.PROTO_WEBDAV.equals(p) ? 80
                : LanServerConfig.PROTO_WEBDAVS.equals(p) ? 443 : 21;
            portEdit.setHint("端口（留空默认 " + defPort + "）");
        };

        LinearLayout pRow = row();
        for (int i = 0; i < protos.length; i++) {
            final String p = protos[i];
            Button b = btn(protoLabels[i], v -> {
                selectedProto[0] = p;
                updateProtoUi.run();
            });
            b.setTextSize(11);
            b.setPadding(dp(2), dp(6), dp(2), dp(6));
            protoBtns[i] = b;
            pRow.addView(b, weightLp());
        }
        box.addView(sectionLabel("网络协议"));
        box.addView(pRow);

        box.addView(sectionLabel("连接信息"));
        box.addView(nameEdit);
        box.addView(hostEdit);
        box.addView(portEdit);
        box.addView(pathEdit);
        box.addView(domainEdit);
        box.addView(cbAnon);
        box.addView(userEdit);
        box.addView(passEdit);
        box.addView(cbSelfSigned);

        Runnable syncAuthEnabled = () -> {
            boolean a = cbAnon.isChecked();
            userEdit.setVisibility(a ? View.GONE : View.VISIBLE);
            passEdit.setVisibility(a ? View.GONE : View.VISIBLE);
        };
        cbAnon.setOnCheckedChangeListener((b, c) -> syncAuthEnabled.run());
        syncAuthEnabled.run();
        updateProtoUi.run();

        TextView testResult = new TextView(activity);
        testResult.setTextColor(TEXT_LO);
        testResult.setTextSize(12);
        testResult.setPadding(dp(2), dp(6), dp(2), dp(4));
        box.addView(testResult);

        AlertDialog dlg = new AlertDialog.Builder(activity)
            .setView(sv)
            .create();

        Runnable collectIntoCfg = () -> {
            cfg.protocol = selectedProto[0];
            cfg.name = nameEdit.getText().toString().trim();
            cfg.host = hostEdit.getText().toString().trim();
            String ps = portEdit.getText().toString().trim();
            cfg.port = 0;
            if (!ps.isEmpty()) {
                try { cfg.port = Integer.parseInt(ps); } catch (Throwable ignored) {}
            }
            cfg.shareOrPath = pathEdit.getText().toString().trim();
            cfg.domain = domainEdit.getText().toString().trim();
            cfg.anonymous = cbAnon.isChecked();
            cfg.username = userEdit.getText().toString().trim();
            cfg.password = passEdit.getText().toString();
            cfg.allowSelfSigned = cbSelfSigned.isChecked();
        };

        LinearLayout btnRow = row();
        btnRow.addView(btn("测试连接", v -> {
            collectIntoCfg.run();
            if (cfg.host.isEmpty()) {
                testResult.setTextColor(0xfff5b842);
                testResult.setText("请先填写 IP 地址或域名");
                return;
            }
            testResult.setTextColor(TEXT_LO);
            testResult.setText("正在连接 " + cfg.host + ":" + cfg.effectivePort() + " ...");
            Thread t = new Thread(() -> {
                try {
                    int cnt = LanMediaHub.testConnection(cfg);
                    ui.post(() -> {
                        testResult.setTextColor(ACCENT);
                        testResult.setText("连接成功！发现 " + cnt + " 个条目");
                    });
                } catch (Throwable e) {
                    ui.post(() -> {
                        testResult.setTextColor(0xffff7b7b);
                        testResult.setText("连接失败: " + e.getMessage());
                    });
                }
            }, "LanTestConn");
            t.setDaemon(true);
            t.start();
        }), weightLp());

        btnRow.addView(primaryBtn("保存并打开", v -> {
            collectIntoCfg.run();
            if (cfg.host.isEmpty()) {
                toast("主机名或 IP 地址不能为空");
                return;
            }
            LanServerConfig.Store.upsertServer(activity, cfg);
            refreshServerLists();
            dlg.dismiss();
            showBrowserDialog(cfg);
        }), weightLp());

        btnRow.addView(btn("取消", v -> dlg.dismiss()), weightLp());
        box.addView(btnRow);
        dlg.show();
    }

    // =========================================================================
    // LAN File Browser Dialog (Share -> Folders -> Videos / Subtitles)
    // =========================================================================

    private static final class NavFrame {
        final String shareName;
        final String pathOrId;
        final String label;
        NavFrame(String shareName, String pathOrId, String label) {
            this.shareName = shareName;
            this.pathOrId = pathOrId;
            this.label = label;
        }
    }

    private void showBrowserDialog(LanServerConfig serverCfg) {
        final LanServerConfig activeServer = LanServerConfig.fromJson(serverCfg.toJson());
        activeServer.discovered = serverCfg.discovered;

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG_DARK);
        root.setPadding(dp(14), dp(12), dp(14), dp(10));

        TextView titleView = new TextView(activity);
        titleView.setText("[" + activeServer.protocolLabel() + "] " + activeServer.displayTitle());
        titleView.setTextColor(ACCENT);
        titleView.setTextSize(15);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(titleView);

        TextView pathView = new TextView(activity);
        pathView.setTextColor(TEXT_LO);
        pathView.setTextSize(11);
        pathView.setPadding(0, dp(2), 0, dp(6));
        root.addView(pathView);

        final boolean[] filterVideoOnly = { true };
        final Deque<NavFrame> stack = new ArrayDeque<>();
        String initShare = LanServerConfig.PROTO_SMB.equals(activeServer.protocol) ? activeServer.shareOrPath : "";
        String initPath = LanServerConfig.PROTO_DLNA.equals(activeServer.protocol) ? "0" : "";
        stack.push(new NavFrame(initShare, initPath, "/"));

        LinearLayout toolRow = row();
        Button backBtn = btn("← 返回上级", null);
        Button refreshBtn = btn("刷新", null);
        Button filterBtn = btn("筛选: 视频", null);
        Button closeBtn = btn("关闭", null);
        toolRow.addView(backBtn, weightLp());
        toolRow.addView(refreshBtn, weightLp());
        toolRow.addView(filterBtn, weightLp());
        if (!LanServerConfig.PROTO_DLNA.equals(activeServer.protocol)) {
            toolRow.addView(btn("账号", v -> showQuickLoginDialog(activeServer, () -> refreshBtn.performClick())), weightLp());
        }
        toolRow.addView(closeBtn, weightLp());
        root.addView(toolRow);

        TextView stateView = new TextView(activity);
        stateView.setTextColor(TEXT_LO);
        stateView.setTextSize(12);
        stateView.setPadding(dp(2), dp(6), dp(2), dp(4));
        root.addView(stateView);

        ScrollView listScroll = new ScrollView(activity);
        LinearLayout listBox = new LinearLayout(activity);
        listBox.setOrientation(LinearLayout.VERTICAL);
        listScroll.addView(listBox);
        root.addView(listScroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(380)));

        AlertDialog dlg = new AlertDialog.Builder(activity)
            .setView(root)
            .create();
        closeBtn.setOnClickListener(v -> dlg.dismiss());

        final AtomicReference<List<LanServerConfig.MediaItem>> lastLoaded =
            new AtomicReference<>(new ArrayList<>());

        final Runnable[] loadCurrent = new Runnable[1];
        Runnable renderItems = () -> {
            listBox.removeAllViews();
            List<LanServerConfig.MediaItem> all = lastLoaded.get();
            int shown = 0;
            for (LanServerConfig.MediaItem item : all) {
                if (filterVideoOnly[0] && !item.directory && !item.isVideo() && !item.isSubtitle()) {
                    continue;
                }
                shown++;
                listBox.addView(buildMediaItemRow(activeServer, item, all, stack, loadCurrent[0], dlg));
            }
            if (shown == 0) {
                listBox.addView(emptyHint(all.isEmpty() ? "当前目录为空" : "当前目录无视频文件（点「筛选」查看全部）"));
            }
        };

        loadCurrent[0] = () -> {
            NavFrame cur = stack.peek();
            if (cur == null) return;
            backBtn.setEnabled(stack.size() > 1);
            backBtn.setAlpha(stack.size() > 1 ? 1.0f : 0.45f);
            pathView.setText(buildBreadcrumb(stack));
            stateView.setTextColor(TEXT_LO);
            stateView.setText("正在加载目录...");
            listBox.removeAllViews();

            Thread t = new Thread(() -> {
                try {
                    List<LanServerConfig.MediaItem> items = LanMediaHub.list(activeServer, cur.shareName, cur.pathOrId);
                    ui.post(() -> {
                        lastLoaded.set(items);
                        stateView.setTextColor(TEXT_LO);
                        stateView.setText("共 " + items.size() + " 项 · 点击视频即在 VR 3D 影院播放（自动匹配同名字幕）");
                        renderItems.run();
                    });
                } catch (Throwable e) {
                    ui.post(() -> {
                        stateView.setTextColor(0xffff7b7b);
                        stateView.setText("加载失败: " + e.getMessage());
                        if (!LanServerConfig.PROTO_DLNA.equals(activeServer.protocol)) {
                            listBox.removeAllViews();
                            listBox.addView(primaryBtn("🔑 输入用户名 / 密码重试", v ->
                                showQuickLoginDialog(activeServer, loadCurrent[0])));
                        }
                    });
                }
            }, "LanBrowse");
            t.setDaemon(true);
            t.start();
        };

        backBtn.setOnClickListener(v -> {
            if (stack.size() > 1) {
                stack.pop();
                loadCurrent[0].run();
            }
        });
        refreshBtn.setOnClickListener(v -> loadCurrent[0].run());
        filterBtn.setOnClickListener(v -> {
            filterVideoOnly[0] = !filterVideoOnly[0];
            filterBtn.setText(filterVideoOnly[0] ? "筛选: 视频" : "筛选: 全部");
            renderItems.run();
        });

        dlg.show();
        loadCurrent[0].run();
    }

    private View buildMediaItemRow(LanServerConfig server, LanServerConfig.MediaItem item,
                                   List<LanServerConfig.MediaItem> siblings, Deque<NavFrame> stack,
                                   Runnable reload, AlertDialog browserDlg) {
        LinearLayout r = new LinearLayout(activity);
        r.setOrientation(LinearLayout.VERTICAL);
        r.setBackground(pillBg(INPUT_BG, BTN_STROKE, 9));
        r.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(3), 0, dp(3));
        r.setLayoutParams(lp);

        String prefix = item.directory ? "📁 " : (item.isVideo() ? "🎬 " : (item.isSubtitle() ? "💬 " : "📄 "));
        TextView title = new TextView(activity);
        title.setText(prefix + item.name);
        title.setTextColor(item.directory || item.isVideo() || item.isSubtitle() ? TEXT_HI : TEXT_LO);
        title.setTextSize(13);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        r.addView(title);

        StringBuilder meta = new StringBuilder();
        String sz = item.formattedSize();
        if (!sz.isEmpty()) meta.append(sz);
        if (item.isVideo()) {
            int detected = CinemaPlayer.detectStereoModeFromName(item.name);
            if (detected >= 0 && detected != VrEngineNative.STEREO_2D) {
                if (meta.length() > 0) meta.append(" · ");
                meta.append("自动识别 3D/VR");
            }
        } else if (item.isSubtitle()) {
            if (meta.length() > 0) meta.append(" · ");
            meta.append("点击加载为当前影片外挂字幕");
        }
        if (meta.length() > 0) {
            TextView sub = new TextView(activity);
            sub.setText(meta.toString());
            sub.setTextColor(item.isVideo() ? ACCENT : TEXT_LO);
            sub.setTextSize(11);
            r.addView(sub);
        }

        r.setOnClickListener(v -> {
            if (item.directory) {
                String nextShare = !item.shareName.isEmpty() ? item.shareName
                    : (stack.peek() != null ? stack.peek().shareName : "");
                stack.push(new NavFrame(nextShare, item.path, item.name));
                reload.run();
            } else if (item.isSubtitle()) {
                if (callback != null) callback.onLoadLanSubtitle(server, item);
                toast("正在加载局域网字幕: " + item.name);
            } else {
                if (callback != null) callback.onPlayLanItem(server, item, siblings);
                browserDlg.dismiss();
            }
        });
        return r;
    }

    private void showQuickLoginDialog(LanServerConfig server, Runnable onUpdated) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(BG_DARK);
        box.setPadding(dp(16), dp(14), dp(16), dp(10));

        TextView h = new TextView(activity);
        h.setText("登录 " + server.displayTitle());
        h.setTextColor(ACCENT);
        h.setTextSize(15);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(h);

        EditText domainEdit = input("域（SMB 可留空）", server.domain, false);
        EditText userEdit = input("用户名（留空则匿名访问）", server.anonymous ? "" : server.username, false);
        EditText passEdit = input("密码", server.anonymous ? "" : server.password, true);
        if (LanServerConfig.PROTO_SMB.equals(server.protocol)) box.addView(domainEdit);
        box.addView(userEdit);
        box.addView(passEdit);

        CheckBox cbSave = check("保存到已保存设备列表", true);
        box.addView(cbSave);

        AlertDialog d = new AlertDialog.Builder(activity).setView(box).create();
        LinearLayout r = row();
        r.addView(primaryBtn("连接", v -> {
            String u = userEdit.getText().toString().trim();
            server.domain = domainEdit.getText().toString().trim();
            server.username = u;
            server.password = passEdit.getText().toString();
            server.anonymous = u.isEmpty();
            if (cbSave.isChecked()) {
                if (server.discovered) {
                    server.id = java.util.UUID.randomUUID().toString();
                    server.discovered = false;
                }
                LanServerConfig.Store.upsertServer(activity, server);
                refreshServerLists();
            }
            d.dismiss();
            if (onUpdated != null) onUpdated.run();
        }), weightLp());
        r.addView(btn("取消", v -> d.dismiss()), weightLp());
        box.addView(r);
        d.show();
    }

    // =========================================================================
    // Network Stream URL Input & History Dialog
    // =========================================================================

    public void showStreamDialog() {
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG_DARK);
        root.setPadding(dp(16), dp(14), dp(16), dp(12));

        TextView head = new TextView(activity);
        head.setText("网络串流（HTTP / HTTPS / RTSP / HLS .m3u8）");
        head.setTextColor(ACCENT);
        head.setTextSize(15);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(head);

        EditText nameEdit = input("备注名称（选填）", "", false);
        EditText urlEdit = input("输入 http://、https://、rtsp:// 或 .m3u8 地址", HomePrefs.load(activity).savedCinemaUrl, false);
        root.addView(nameEdit);
        root.addView(urlEdit);

        AlertDialog dlg = new AlertDialog.Builder(activity).setView(root).create();

        LinearLayout actRow = row();
        actRow.addView(btn("📋 粘贴", v -> {
            try {
                ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip().getItemCount() > 0) {
                    CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(activity);
                    if (cs != null) urlEdit.setText(cs.toString().trim());
                }
            } catch (Throwable ignored) {}
        }), weightLp());
        actRow.addView(primaryBtn("▶ 立即播放", v -> {
            String u = urlEdit.getText().toString().trim();
            if (u.isEmpty()) {
                toast("请先输入视频链接");
                return;
            }
            LanServerConfig.Store.recordStream(activity, nameEdit.getText().toString().trim(), u);
            if (callback != null) callback.onPlayStreamUrl(u);
            dlg.dismiss();
        }), weightLp());
        actRow.addView(btn("关闭", v -> dlg.dismiss()), weightLp());
        root.addView(actRow);

        root.addView(sectionLabel("最近串流记录"));
        ScrollView sv = new ScrollView(activity);
        LinearLayout histBox = new LinearLayout(activity);
        histBox.setOrientation(LinearLayout.VERTICAL);
        sv.addView(histBox);
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220)));

        Runnable[] refreshHist = new Runnable[1];
        refreshHist[0] = () -> {
            histBox.removeAllViews();
            List<LanServerConfig.StreamEntry> entries = LanServerConfig.Store.loadStreams(activity);
            if (entries.isEmpty()) {
                histBox.addView(emptyHint("暂无串流历史"));
                return;
            }
            for (LanServerConfig.StreamEntry e : entries) {
                LinearLayout rowBox = new LinearLayout(activity);
                rowBox.setOrientation(LinearLayout.HORIZONTAL);
                rowBox.setGravity(Gravity.CENTER_VERTICAL);
                rowBox.setBackground(pillBg(INPUT_BG, BTN_STROKE, 8));
                rowBox.setPadding(dp(8), dp(6), dp(6), dp(6));
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.setMargins(0, dp(3), 0, dp(3));
                rowBox.setLayoutParams(rlp);

                LinearLayout txt = new LinearLayout(activity);
                txt.setOrientation(LinearLayout.VERTICAL);
                TextView t1 = new TextView(activity);
                t1.setText(e.name);
                t1.setTextColor(TEXT_HI);
                t1.setTextSize(12);
                t1.setSingleLine(true);
                t1.setEllipsize(TextUtils.TruncateAt.END);
                txt.addView(t1);
                TextView t2 = new TextView(activity);
                t2.setText(e.url);
                t2.setTextColor(TEXT_LO);
                t2.setTextSize(10);
                t2.setSingleLine(true);
                t2.setEllipsize(TextUtils.TruncateAt.END);
                txt.addView(t2);
                txt.setOnClickListener(v -> {
                    LanServerConfig.Store.recordStream(activity, e.name, e.url);
                    if (callback != null) callback.onPlayStreamUrl(e.url);
                    dlg.dismiss();
                });
                rowBox.addView(txt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                rowBox.addView(miniBtn("删", v -> {
                    LanServerConfig.Store.deleteStream(activity, e.url);
                    refreshHist[0].run();
                }));
                histBox.addView(rowBox);
            }
        };
        refreshHist[0].run();
        dlg.show();
    }

    // =========================================================================
    // Small UI Helpers
    // =========================================================================

    private static String buildBreadcrumb(Deque<NavFrame> stack) {
        List<NavFrame> list = new ArrayList<>(stack);
        StringBuilder sb = new StringBuilder();
        for (int i = list.size() - 1; i >= 0; i--) {
            String lbl = list.get(i).label;
            if (i == list.size() - 1) {
                sb.append(lbl);
            } else {
                if (!sb.toString().endsWith("/")) sb.append('/');
                sb.append(lbl);
            }
        }
        return sb.toString();
    }

    private TextView sectionLabel(String text) {
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextColor(TEXT_LO);
        tv.setTextSize(11);
        tv.setPadding(dp(2), dp(6), dp(2), dp(3));
        return tv;
    }

    private TextView emptyHint(String text) {
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextColor(TEXT_LO);
        tv.setTextSize(11);
        tv.setPadding(dp(4), dp(6), dp(4), dp(6));
        return tv;
    }

    private EditText input(String hint, String value, boolean password) {
        EditText et = new EditText(activity);
        et.setHint(hint);
        et.setText(value == null ? "" : value);
        et.setTextColor(TEXT_HI);
        et.setHintTextColor(TEXT_LO);
        et.setTextSize(12);
        et.setSingleLine(true);
        if (password) {
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        et.setBackground(pillBg(INPUT_BG, BTN_STROKE, 8));
        et.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(3), 0, dp(3));
        et.setLayoutParams(lp);
        return et;
    }

    private CheckBox check(String label, boolean checked) {
        CheckBox cb = new CheckBox(activity);
        cb.setText(label);
        cb.setTextColor(TEXT_HI);
        cb.setTextSize(12);
        cb.setChecked(checked);
        return cb;
    }

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(activity);
        l.setOrientation(LinearLayout.HORIZONTAL);
        return l;
    }

    private Button btn(String label, View.OnClickListener l) {
        Button b = new Button(activity);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(TEXT_HI);
        b.setTextSize(12);
        b.setBackground(pillBg(BTN_BG, BTN_STROKE, 10));
        b.setPadding(dp(6), dp(8), dp(6), dp(8));
        b.setMinimumHeight(dp(36));
        b.setMinHeight(dp(36));
        if (l != null) b.setOnClickListener(l);
        return b;
    }

    private Button primaryBtn(String label, View.OnClickListener l) {
        Button b = btn(label, l);
        b.setTextColor(BG_DARK);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(pillBg(ACCENT, ACCENT, 10));
        return b;
    }

    private Button miniBtn(String label, View.OnClickListener l) {
        Button b = new Button(activity);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(TEXT_HI);
        b.setTextSize(11);
        b.setBackground(pillBg(BTN_BG, BTN_STROKE, 7));
        b.setPadding(dp(8), dp(4), dp(8), dp(4));
        b.setMinimumWidth(0);
        b.setMinWidth(0);
        b.setMinimumHeight(dp(28));
        b.setMinHeight(dp(28));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(4), 0, 0, 0);
        b.setLayoutParams(lp);
        b.setOnClickListener(l);
        return b;
    }

    private LinearLayout.LayoutParams weightLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(2), dp(2), dp(2), dp(2));
        return lp;
    }

    private GradientDrawable pillBg(int fill, int stroke, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setStroke(dp(1), stroke);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private int dp(int v) {
        return Math.round(v * density);
    }

    private void toast(String msg) {
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
    }
}
