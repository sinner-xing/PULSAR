package dev.pulsar.home;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;
import java.util.Locale;

/**
 * Tier 1 + Tier 2 VR Cinema enhancement controls embedded inside MainActivity Tab 2 ("影院"):
 * - Speed, Playlist Prev/Next & Loop Mode, Cinema Audio EQ, Aspect Override & Letterbox Crop, Sleep Timer
 * - Subtitle Pro Dialog (GBK/ASS/VTT picker, embedded track cycle, delay, bilingual filter, size/color/height)
 * - Unified Playback History Dialog (local + SMB/WebDAV/DLNA/FTP + streams)
 * - libmpv Engine Panel (backend toggle, hwdec/swdec, HDR tone-mapping, Bluetooth audio delay, Media Info)
 */
public final class CinemaControlsUi {
    private static final int BG_DARK     = 0xff090e17;
    private static final int CARD_BG     = 0xff111b2e;
    private static final int CARD_STROKE = 0xff243652;
    private static final int BTN_BG      = 0xff192740;
    private static final int BTN_STROKE  = 0xff2c4163;
    private static final int INPUT_BG    = 0xff0d1524;
    private static final int ACCENT      = 0xff4ee8d2;
    private static final int TEXT_HI     = 0xffecf2ff;
    private static final int TEXT_LO     = 0xff93a6be;

    private final Activity activity;
    private final Runnable pickSubtitleAction;
    private final float density;

    private Button btnSpeed, btnLoop, btnEq, btnAspect, btnAudioOut, btnCrop, btnSleep;
    private Button btnVolGain, btnVoiceBoost;
    private Button btnBackend, btnHwdec, btnHdr, btnAudioDelay;

    public CinemaControlsUi(Activity activity, Runnable pickSubtitleAction) {
        this.activity = activity;
        this.pickSubtitleAction = pickSubtitleAction;
        this.density = activity.getResources().getDisplayMetrics().density;
    }

    /** Append compact primary Cinema controls (Speed, Loop, Audio Track, Subtitle Pro, Media Info). */
    public void appendCompactPrimaryControls(LinearLayout cinemaCard) {
        LinearLayout r = row();
        btnSpeed = btn("倍速 1x", v -> withSvc(s -> {
            float sp = s.getCinemaPlayer().cyclePlaybackSpeed();
            refreshButtons(s);
            toast(String.format(Locale.ROOT, "播放倍速: %.2fx", sp));
        }));
        btnLoop = btn("顺序连播", v -> withSvc(s -> {
            String lbl = s.cycleCinemaLoopMode();
            refreshButtons(s);
            toast("播放模式: " + lbl);
        }));
        Button btnAud = btn("音轨", v -> withSvc(s -> toast(s.getCinemaPlayer().cycleAudioTrack())));
        Button btnSub = btn("💬 字幕", v -> showSubtitleDialog());
        Button btnInfo = btn("ℹ 信息", v -> showMediaInfoDialog());
        btnSpeed.setTextSize(11);
        btnLoop.setTextSize(11);
        btnAud.setTextSize(11);
        btnSub.setTextSize(11);
        btnInfo.setTextSize(11);
        r.addView(btnSpeed, weightLp());
        r.addView(btnLoop, weightLp());
        r.addView(btnAud, weightLp());
        r.addView(btnSub, weightLp());
        r.addView(btnInfo, weightLp());
        cinemaCard.addView(r);
    }

    /** Append secondary Cinema tuning & libmpv Pro Engine controls inside a collapsible drawer. */
    public void appendAdvancedControls(LinearLayout box) {
        TextView fxLbl = new TextView(activity);
        fxLbl.setText("画面比例 · 音效 · 定时关闭");
        fxLbl.setTextColor(TEXT_LO);
        fxLbl.setTextSize(11);
        fxLbl.setPadding(dp(2), dp(8), dp(2), dp(4));
        box.addView(fxLbl);

        LinearLayout rowFx = row();
        btnEq = btn("音效: 标准", v -> withSvc(s -> {
            s.getCinemaPlayer().cycleEqPreset();
            refreshButtons(s);
            toast("影院音效: " + s.getCinemaPlayer().getEqPresetName());
        }));
        btnAspect = btn("比例: 自适应", v -> withSvc(s -> {
            String a = s.cycleCinemaAspectOverride();
            refreshButtons(s);
            toast("画面比例: " + a);
        }));
        btnAudioOut = btn("声音: 眼镜", v -> withSvc(s -> {
            boolean toTablet = s.toggleCinemaAudioOutput();
            refreshButtons(s);
            if (s.getCinemaPlayer().isUsingMpv()) {
                s.openSystemAudioOutputSwitcher(activity);
                toast("已打开系统音频切换（可在眼镜与平板扬声器间切换）");
            } else {
                toast(toTablet ? "影院声音: 平板扬声器" : "影院声音: CV10 眼镜");
            }
        }));
        btnCrop = btn("去黑边: 关", v -> withSvc(s -> {
            toast(s.toggleTrim(false));
            refreshButtons(s);
        }));
        btnSleep = btn("定时: 关闭", v -> withSvc(s -> {
            String lbl = s.cycleCinemaSleepTimer();
            refreshButtons(s);
            toast("定时关闭: " + lbl);
        }));
        rowFx.addView(btnEq, weightLp());
        rowFx.addView(btnAspect, weightLp());
        rowFx.addView(btnAudioOut, weightLp());
        rowFx.addView(btnCrop, weightLp());
        rowFx.addView(btnSleep, weightLp());
        box.addView(rowFx);

        LinearLayout rowGain = row();
        btnVolGain = btn("增益: 1.0x", v -> withSvc(s -> {
            float g = s.getCinemaPlayer().cycleVolumeGain();
            s.saveCurrentPerVideoSettings();
            refreshButtons(s);
            toast(String.format(Locale.ROOT, "本片音量增益: %.1fx", g));
        }));
        btnVoiceBoost = btn("轻声增强: 关", v -> withSvc(s -> {
            boolean on = s.getCinemaPlayer().toggleVoiceBoost();
            s.saveCurrentPerVideoSettings();
            refreshButtons(s);
            toast(on ? "轻声对白增强: 开" : "轻声对白增强: 关");
        }));
        rowGain.addView(btnVolGain, weightLp());
        rowGain.addView(btnVoiceBoost, weightLp());
        box.addView(rowGain);

        TextView mpvLbl = new TextView(activity);
        mpvLbl.setText("libmpv 全能解码引擎与蓝牙音轨延时（DTS/TrueHD/HDR/ASS）");
        mpvLbl.setTextColor(TEXT_LO);
        mpvLbl.setTextSize(11);
        mpvLbl.setPadding(dp(2), dp(8), dp(2), dp(4));
        box.addView(mpvLbl);

        LinearLayout r1 = row();
        btnBackend = btn("内核: libmpv", v -> withSvc(s -> {
            CinemaPlayer cp = s.getCinemaPlayer();
            int next = (cp.getPreferredBackend() == CinemaPlayer.BACKEND_MPV)
                ? CinemaPlayer.BACKEND_MEDIAPLAYER : CinemaPlayer.BACKEND_MPV;
            cp.setPreferredBackend(next);
            refreshButtons(s);
            toast("已切换首选内核: " + (next == CinemaPlayer.BACKEND_MPV ? "libmpv 全能" : "系统硬解") + "（下次开片生效）");
        }));
        btnHwdec = btn("解码: 硬解自动", v -> withSvc(s -> {
            int mode = s.getCinemaPlayer().toggleHwdecMode();
            refreshButtons(s);
            toast(mode == CinemaPlayer.HWDEC_SW ? "已切换为 FFmpeg 纯软解" : "已切换为 MediaCodec 硬解（自动回退软解）");
        }));
        btnHdr = btn("HDR: BT.2390", v -> withSvc(s -> {
            s.getCinemaPlayer().cycleHdrToneMapMode();
            refreshButtons(s);
            toast("HDR 色调映射: " + s.getCinemaPlayer().getHdrToneMapName());
        }));
        r1.addView(btnBackend, weightLp());
        r1.addView(btnHwdec, weightLp());
        r1.addView(btnHdr, weightLp());
        box.addView(r1);

        LinearLayout r2 = row();
        r2.addView(btn("-100ms", v -> adjustAudioDelay(-100)), weightLp());
        r2.addView(btn("-50ms", v -> adjustAudioDelay(-50)), weightLp());
        btnAudioDelay = btn("延时: 0ms", v -> withSvc(s -> {
            s.getCinemaPlayer().resetAudioDelay();
            refreshButtons(s);
            toast("音轨延时已归零");
        }));
        r2.addView(btnAudioDelay, weightLp());
        r2.addView(btn("+50ms", v -> adjustAudioDelay(50)), weightLp());
        r2.addView(btn("+100ms", v -> adjustAudioDelay(100)), weightLp());
        box.addView(r2);
    }

    /** Public entry so MainActivity can place Playback History right in Row 1. */
    public void openHistoryDialog() {
        showHistoryDialog();
    }

    /** Append Tier 1 quick rows right inside the main 3D Cinema card. */
    public void appendTier1Controls(LinearLayout cinemaCard) {
        LinearLayout rowNav = row();
        rowNav.addView(btn("⏮ 上一集", v -> withSvc(VrHostService::cinemaPlayPrev)), weightLp());
        rowNav.addView(btn("⏭ 下一集", v -> withSvc(VrHostService::cinemaPlayNext)), weightLp());
        btnSpeed = btn("倍速: 1.0x", v -> withSvc(s -> {
            float sp = s.getCinemaPlayer().cyclePlaybackSpeed();
            refreshButtons(s);
            toast(String.format(Locale.ROOT, "播放倍速: %.2fx", sp));
        }));
        rowNav.addView(btnSpeed, weightLp());
        btnLoop = btn("顺序连播", v -> withSvc(s -> {
            String lbl = s.cycleCinemaLoopMode();
            refreshButtons(s);
            toast("播放模式: " + lbl);
        }));
        rowNav.addView(btnLoop, weightLp());
        cinemaCard.addView(rowNav);

        LinearLayout rowFx = row();
        btnEq = btn("音效: 标准", v -> withSvc(s -> {
            s.getCinemaPlayer().cycleEqPreset();
            refreshButtons(s);
            toast("影院音效: " + s.getCinemaPlayer().getEqPresetName());
        }));
        btnAspect = btn("比例: 自适应", v -> withSvc(s -> {
            String a = s.cycleCinemaAspectOverride();
            refreshButtons(s);
            toast("画面比例: " + a);
        }));
        btnAudioOut = btn("声音: 眼镜", v -> withSvc(s -> {
            boolean toTablet = s.toggleCinemaAudioOutput();
            refreshButtons(s);
            if (s.getCinemaPlayer().isUsingMpv()) {
                s.openSystemAudioOutputSwitcher(activity);
                toast("已打开系统音频切换（可在眼镜与平板扬声器间切换）");
            } else {
                toast(toTablet ? "影院声音: 平板扬声器" : "影院声音: CV10 眼镜");
            }
        }));
        btnCrop = btn("去黑边: 关", v -> withSvc(s -> {
            toast(s.toggleTrim(false));
            refreshButtons(s);
        }));
        btnSleep = btn("定时: 关闭", v -> withSvc(s -> {
            String lbl = s.cycleCinemaSleepTimer();
            refreshButtons(s);
            toast("定时关闭: " + lbl);
        }));
        rowFx.addView(btnEq, weightLp());
        rowFx.addView(btnAspect, weightLp());
        rowFx.addView(btnAudioOut, weightLp());
        rowFx.addView(btnCrop, weightLp());
        rowFx.addView(btnSleep, weightLp());
        cinemaCard.addView(rowFx);

        LinearLayout rowTools = row();
        rowTools.addView(btn("💬 字幕设置", v -> showSubtitleDialog()), weightLp());
        rowTools.addView(btn("📜 播放历史", v -> showHistoryDialog()), weightLp());
        rowTools.addView(btn("ℹ 媒体信息", v -> showMediaInfoDialog()), weightLp());
        cinemaCard.addView(rowTools);
    }

    /** Build Tier 2 libmpv Pro Engine card (decoder backend, hwdec/swdec, HDR tone-mapping, BT audio delay). */
    public LinearLayout buildMpvEngineCard() {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(pillBg(CARD_BG, CARD_STROKE, 14));
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.setMargins(0, 0, 0, dp(10));
        card.setLayoutParams(clp);

        TextView head = new TextView(activity);
        head.setText("libmpv 全能解码引擎与高级音画");
        head.setTextColor(ACCENT);
        head.setTextSize(15);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(head);

        TextView sub = new TextView(activity);
        sub.setText("支持 DTS/TrueHD/AC3 音轨、HDR 色调映射、蓝牙音轨延时、ASS/PGS 内封字幕与蓝光 ISO");
        sub.setTextColor(TEXT_LO);
        sub.setTextSize(11);
        sub.setPadding(0, dp(2), 0, dp(8));
        card.addView(sub);

        LinearLayout r1 = row();
        btnBackend = btn("内核: libmpv", v -> withSvc(s -> {
            CinemaPlayer cp = s.getCinemaPlayer();
            int next = (cp.getPreferredBackend() == CinemaPlayer.BACKEND_MPV)
                ? CinemaPlayer.BACKEND_MEDIAPLAYER : CinemaPlayer.BACKEND_MPV;
            cp.setPreferredBackend(next);
            refreshButtons(s);
            toast("已切换首选内核: " + (next == CinemaPlayer.BACKEND_MPV ? "libmpv 全能" : "系统硬解") + "（下次开片生效）");
        }));
        btnHwdec = btn("解码: 硬解自动", v -> withSvc(s -> {
            int mode = s.getCinemaPlayer().toggleHwdecMode();
            refreshButtons(s);
            toast(mode == CinemaPlayer.HWDEC_SW ? "已切换为 FFmpeg 纯软解" : "已切换为 MediaCodec 硬解（自动回退软解）");
        }));
        btnHdr = btn("HDR: BT.2390", v -> withSvc(s -> {
            s.getCinemaPlayer().cycleHdrToneMapMode();
            refreshButtons(s);
            toast("HDR 色调映射: " + s.getCinemaPlayer().getHdrToneMapName());
        }));
        r1.addView(btnBackend, weightLp());
        r1.addView(btnHwdec, weightLp());
        r1.addView(btnHdr, weightLp());
        card.addView(r1);

        LinearLayout r2 = row();
        r2.addView(btn("音轨 -100ms", v -> adjustAudioDelay(-100)), weightLp());
        r2.addView(btn("-50ms", v -> adjustAudioDelay(-50)), weightLp());
        btnAudioDelay = btn("延时: 0ms", v -> withSvc(s -> {
            s.getCinemaPlayer().resetAudioDelay();
            refreshButtons(s);
            toast("音轨延时已归零");
        }));
        r2.addView(btnAudioDelay, weightLp());
        r2.addView(btn("+50ms", v -> adjustAudioDelay(50)), weightLp());
        r2.addView(btn("+100ms", v -> adjustAudioDelay(100)), weightLp());
        card.addView(r2);

        return card;
    }

    public void refreshButtons(VrHostService svc) {
        if (svc == null) return;
        CinemaPlayer cp = svc.getCinemaPlayer();
        if (cp == null) return;
        if (btnSpeed != null) {
            btnSpeed.setText(String.format(Locale.ROOT, "倍速: %.2fx", cp.getPlaybackSpeed())
                .replace(".00x", "x").replace("0x", "x"));
        }
        if (btnLoop != null) btnLoop.setText(svc.getCinemaLoopLabel());
        if (btnEq != null) btnEq.setText("音效: " + cp.getEqPresetName());
        if (btnAspect != null) btnAspect.setText("比例: " + svc.getCinemaAspectOverrideLabel());
        if (btnAudioOut != null) btnAudioOut.setText("声音: " + svc.getCinemaAudioOutputLabel());
        if (btnCrop != null) btnCrop.setText("去黑边 · " + svc.cinemaTrim.label());
        if (btnSleep != null) btnSleep.setText("定时: " + svc.getCinemaSleepShortLabel());
        if (btnVolGain != null) {
            btnVolGain.setText(String.format(Locale.ROOT, "增益: %.1fx", cp.getVolumeGain()));
        }
        if (btnVoiceBoost != null) {
            btnVoiceBoost.setText(cp.isVoiceBoostEnabled() ? "轻声增强: 开" : "轻声增强: 关");
        }
        if (btnBackend != null) {
            boolean mpvPref = cp.getPreferredBackend() == CinemaPlayer.BACKEND_MPV;
            btnBackend.setText(mpvPref
                ? (cp.isMpvAvailable() ? "内核: libmpv" : "内核: 无mpv")
                : "内核: 系统硬解");
        }
        if (btnHwdec != null) {
            btnHwdec.setText(cp.getHwdecMode() == CinemaPlayer.HWDEC_SW ? "解码: FFmpeg软解" : "解码: 硬解自动");
        }
        if (btnHdr != null) {
            btnHdr.setText("HDR: " + cp.getHdrToneMapName());
        }
        if (btnAudioDelay != null) {
            int d = cp.getAudioDelayMs();
            btnAudioDelay.setText("延时: " + (d > 0 ? ("+" + d) : d) + "ms");
        }
    }

    private void adjustAudioDelay(int deltaMs) {
        withSvc(s -> {
            int cur = s.getCinemaPlayer().adjustAudioDelayMs(deltaMs);
            refreshButtons(s);
            toast("蓝牙/音轨延时: " + (cur > 0 ? ("+" + cur) : cur) + " ms");
        });
    }

    // =========================================================================
    // Subtitle Pro Dialog (Encoding/ASS/VTT, Delay, Bilingual Filter, Style)
    // =========================================================================

    private void showSubtitleDialog() {
        VrHostService svc = VrHostService.getInstance();
        CinemaPlayer cp = svc != null ? svc.getCinemaPlayer() : null;

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(BG_DARK);
        box.setPadding(dp(16), dp(14), dp(16), dp(12));

        TextView head = new TextView(activity);
        head.setText("字幕高级设置（支持 SRT / ASS / SSA / VTT · 自动识 GBK/UTF-8）");
        head.setTextColor(ACCENT);
        head.setTextSize(14);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(head);

        TextView stateTv = new TextView(activity);
        stateTv.setTextColor(TEXT_LO);
        stateTv.setTextSize(11);
        stateTv.setPadding(0, dp(4), 0, dp(8));
        box.addView(stateTv);

        Runnable syncState = () -> {
            if (cp == null) {
                stateTv.setText("影院服务未就绪");
                return;
            }
            stateTv.setText(String.format(Locale.ROOT,
                "当前:%s\n延时:%dms · 筛选:%s · 字号:%.0f%% · 颜色:%s · 背景:%s · 高度:%+dpx\n3D出屏:%.0f%% · 字幕眼别:%s",
                cp.getActiveSubtitleSummary(),
                cp.getSubtitleDelayMs(),
                CinemaSubtitleHelper.bilingualLabel(cp.getBilingualMode()),
                cp.getSubtitleScale() * 100f,
                cp.getSubtitleColorName(),
                cp.getSubtitleBgAlphaName(),
                cp.getSubtitleOffsetY(),
                svc != null ? svc.subtitlePopOut : 30f,
                VrEngineNative.viewEyeLabel(svc != null ? svc.subtitleEyeMode : 0)));
        };
        syncState.run();

        AlertDialog dlg = new AlertDialog.Builder(activity).setView(box).create();

        LinearLayout r1 = row();
        r1.addView(primaryBtn("🌐 搜在线字幕", v -> showOnlineSubtitleDialog(syncState)), weightLp());
        r1.addView(btn("📂 本地挂载", v -> {
            dlg.dismiss();
            if (pickSubtitleAction != null) pickSubtitleAction.run();
        }), weightLp());
        r1.addView(btn("切内封轨", v -> withSvc(s -> {
            toast(s.getCinemaPlayer().cycleEmbeddedSubtitleTrack());
            syncState.run();
        })), weightLp());
        r1.addView(btn("开/关", v -> withSvc(s -> {
            toast(s.getCinemaPlayer().toggleSubtitles() ? "字幕已开启" : "字幕已关闭");
            syncState.run();
        })), weightLp());
        box.addView(r1);

        box.addView(label("字幕时间延时微调"));
        LinearLayout rDelay = row();
        rDelay.addView(btn("-1.0s", v -> { if (cp != null) cp.adjustSubtitleDelayMs(-1000); syncState.run(); }), weightLp());
        rDelay.addView(btn("-0.1s", v -> { if (cp != null) cp.adjustSubtitleDelayMs(-100); syncState.run(); }), weightLp());
        rDelay.addView(btn("归零", v -> { if (cp != null) cp.resetSubtitleDelay(); syncState.run(); }), weightLp());
        rDelay.addView(btn("+0.1s", v -> { if (cp != null) cp.adjustSubtitleDelayMs(100); syncState.run(); }), weightLp());
        rDelay.addView(btn("+1.0s", v -> { if (cp != null) cp.adjustSubtitleDelayMs(1000); syncState.run(); }), weightLp());
        box.addView(rDelay);

        box.addView(label("双语筛选与样式（实时同步眼镜 HUD）"));
        LinearLayout rStyle = row();
        rStyle.addView(btn("双语筛选", v -> {
            if (cp != null) {
                int m = cp.cycleBilingualMode();
                toast("字幕语言筛选: " + CinemaSubtitleHelper.bilingualLabel(m));
                syncState.run();
            }
        }), weightLp());
        rStyle.addView(btn("字号切换", v -> {
            if (cp != null) {
                float sc = cp.cycleSubtitleScale();
                toast(String.format(Locale.ROOT, "字幕字号: %.0f%%", sc * 100f));
                syncState.run();
            }
        }), weightLp());
        rStyle.addView(btn("颜色切换", v -> {
            if (cp != null) {
                toast("字幕颜色: " + cp.cycleSubtitleColor());
                syncState.run();
            }
        }), weightLp());
        rStyle.addView(btn("背景透明", v -> {
            if (cp != null) {
                toast("字幕背景: " + cp.cycleSubtitleBgAlpha());
                syncState.run();
            }
        }), weightLp());
        box.addView(rStyle);

        box.addView(label("3D 字幕立体深度与眼别"));
        LinearLayout rSub3d = row();
        rSub3d.addView(btn("出屏 -10%", v -> {
            if (svc != null) svc.setSubtitlePopOut(svc.subtitlePopOut - 10f);
            syncState.run();
        }), weightLp());
        rSub3d.addView(btn("出屏 +10%", v -> {
            if (svc != null) svc.setSubtitlePopOut(svc.subtitlePopOut + 10f);
            syncState.run();
        }), weightLp());
        rSub3d.addView(btn("眼别切换", v -> {
            if (svc != null) {
                svc.setSubtitleEyeMode((svc.subtitleEyeMode + 1) % 3);
                toast("字幕眼别: " + VrEngineNative.viewEyeLabel(svc.subtitleEyeMode));
            }
            syncState.run();
        }), weightLp());
        box.addView(rSub3d);

        LinearLayout rPos = row();
        rPos.addView(btn("⬆ 上移字幕", v -> { if (cp != null) cp.adjustSubtitleOffsetY(-20); syncState.run(); }), weightLp());
        rPos.addView(btn("⬇ 下移字幕", v -> { if (cp != null) cp.adjustSubtitleOffsetY(20); syncState.run(); }), weightLp());
        rPos.addView(btn("关闭", v -> dlg.dismiss()), weightLp());
        box.addView(rPos);

        dlg.show();
    }

    private void showOnlineSubtitleDialog(Runnable onParentSync) {
        VrHostService svc = VrHostService.getInstance();
        if (svc == null) {
            toast("影院服务未就绪");
            return;
        }
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG_DARK);
        root.setPadding(dp(14), dp(12), dp(14), dp(10));

        TextView head = new TextView(activity);
        head.setText("🌐 在线字幕搜索与切换（自动按片名与时长匹配）");
        head.setTextColor(ACCENT);
        head.setTextSize(14);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(head);

        LinearLayout searchRow = row();
        EditText queryEdit = new EditText(activity);
        String defaultQuery = OnlineSubtitleClient.cleanTitleQuery(svc.getCinemaTitle());
        if (defaultQuery.isEmpty()) defaultQuery = svc.getCinemaTitle() != null ? svc.getCinemaTitle() : "";
        queryEdit.setText(defaultQuery);
        queryEdit.setHint("输入电影名/剧名（中英文均可）");
        queryEdit.setTextColor(TEXT_HI);
        queryEdit.setHintTextColor(TEXT_LO);
        queryEdit.setTextSize(12);
        queryEdit.setSingleLine(true);
        queryEdit.setBackground(pillBg(INPUT_BG, BTN_STROKE, 8));
        queryEdit.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        qlp.setMargins(dp(2), dp(2), dp(6), dp(2));
        searchRow.addView(queryEdit, qlp);

        TextView statusTv = new TextView(activity);
        statusTv.setTextColor(TEXT_LO);
        statusTv.setTextSize(11);
        statusTv.setPadding(dp(2), dp(4), dp(2), dp(6));

        ScrollView sv = new ScrollView(activity);
        LinearLayout listBox = new LinearLayout(activity);
        listBox.setOrientation(LinearLayout.VERTICAL);
        sv.addView(listBox);

        AlertDialog dlg = new AlertDialog.Builder(activity).setView(root).create();

        final Runnable[] doSearch = new Runnable[1];
        final java.util.function.Consumer<List<OnlineSubtitleClient.SubCandidate>> renderList = list -> {
            listBox.removeAllViews();
            if (list == null || list.isEmpty()) {
                TextView empty = new TextView(activity);
                empty.setText("未找到匹配的在线字幕，可修改上方片名关键词（如中文/英文片名）重新搜索");
                empty.setTextColor(TEXT_LO);
                empty.setTextSize(12);
                empty.setPadding(dp(4), dp(12), dp(4), dp(12));
                listBox.addView(empty);
                return;
            }
            int vidDur = svc.getCinemaPlayer().getDurationMs();
            int activeIdx = svc.getCachedOnlineSubIndex();
            for (int i = 0; i < list.size(); i++) {
                final int idx = i;
                final OnlineSubtitleClient.SubCandidate cand = list.get(i);
                LinearLayout rowBox = new LinearLayout(activity);
                rowBox.setOrientation(LinearLayout.VERTICAL);
                boolean selected = (idx == activeIdx);
                rowBox.setBackground(pillBg(selected ? 0xff16333d : INPUT_BG, selected ? ACCENT : BTN_STROKE, 9));
                rowBox.setPadding(dp(10), dp(8), dp(10), dp(8));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.setMargins(0, dp(3), 0, dp(3));
                rowBox.setLayoutParams(lp);

                TextView t1 = new TextView(activity);
                t1.setText((selected ? "✓ " : "") + (i + 1) + ". " + cand.name);
                t1.setTextColor(selected ? ACCENT : TEXT_HI);
                t1.setTextSize(12);
                t1.setTypeface(Typeface.DEFAULT_BOLD);
                t1.setSingleLine(true);
                t1.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                rowBox.addView(t1);

                TextView t2 = new TextView(activity);
                t2.setText(cand.badgeText(vidDur));
                t2.setTextColor(TEXT_LO);
                t2.setTextSize(10.5f);
                t2.setPadding(0, dp(2), 0, 0);
                rowBox.addView(t2);

                rowBox.setOnClickListener(v -> {
                    statusTv.setText("正在下载并加载: " + cand.name + "...");
                    svc.applyOnlineSubtitleAsync(cand, idx, () -> {
                        if (onParentSync != null) onParentSync.run();
                        dlg.dismiss();
                    });
                });
                listBox.addView(rowBox);
            }
        };

        doSearch[0] = () -> {
            String q = queryEdit.getText().toString().trim();
            if (q.isEmpty()) {
                toast("请输入搜索片名");
                return;
            }
            statusTv.setText("正在联网搜索「" + q + "」...");
            listBox.removeAllViews();
            svc.searchOnlineSubtitlesAsync(q, (cands, err) -> {
                if (err != null) {
                    statusTv.setText("搜索失败: " + err);
                } else {
                    statusTv.setText("共找到 " + cands.size() + " 条在线字幕 · 点击任意一条立即切换加载");
                    renderList.accept(cands);
                }
            });
        };

        Button searchBtn = primaryBtn("🔍 搜索", v -> doSearch[0].run());
        searchRow.addView(searchBtn, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(searchRow);
        root.addView(statusTv);
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(320)));

        LinearLayout foot = row();
        foot.addView(btn("关闭", v -> dlg.dismiss()), weightLp());
        root.addView(foot);

        dlg.show();

        List<OnlineSubtitleClient.SubCandidate> cached = svc.getCachedOnlineSubtitles();
        if (!cached.isEmpty()) {
            statusTv.setText("已缓存 " + cached.size() + " 条在线字幕 · 点击即可切换，也可改关键词重搜");
            renderList.accept(cached);
        } else if (!defaultQuery.isEmpty()) {
            doSearch[0].run();
        } else {
            statusTv.setText("输入片名后点「🔍 搜索」即可查找在线字幕");
        }
    }

    // =========================================================================
    // Unified Playback History Dialog
    // =========================================================================

    private void showHistoryDialog() {
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG_DARK);
        root.setPadding(dp(14), dp(12), dp(14), dp(10));

        TextView head = new TextView(activity);
        head.setText("最近播放历史（本地 + 局域网 + 串流）");
        head.setTextColor(ACCENT);
        head.setTextSize(15);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(head);

        ScrollView sv = new ScrollView(activity);
        LinearLayout listBox = new LinearLayout(activity);
        listBox.setOrientation(LinearLayout.VERTICAL);
        sv.addView(listBox);
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(320)));

        AlertDialog dlg = new AlertDialog.Builder(activity).setView(root).create();

        Runnable[] render = new Runnable[1];
        render[0] = () -> {
            listBox.removeAllViews();
            List<CinemaPlaylistStore.HistoryEntry> entries = CinemaPlaylistStore.loadHistory(activity);
            if (entries.isEmpty()) {
                TextView empty = new TextView(activity);
                empty.setText("暂无播放记录");
                empty.setTextColor(TEXT_LO);
                empty.setTextSize(12);
                empty.setPadding(dp(4), dp(12), dp(4), dp(12));
                listBox.addView(empty);
                return;
            }
            for (CinemaPlaylistStore.HistoryEntry e : entries) {
                LinearLayout itemRow = new LinearLayout(activity);
                itemRow.setOrientation(LinearLayout.VERTICAL);
                itemRow.setBackground(pillBg(INPUT_BG, BTN_STROKE, 9));
                itemRow.setPadding(dp(10), dp(8), dp(10), dp(8));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.setMargins(0, dp(3), 0, dp(3));
                itemRow.setLayoutParams(lp);

                TextView t1 = new TextView(activity);
                t1.setText("🎬 " + e.title);
                t1.setTextColor(TEXT_HI);
                t1.setTextSize(13);
                t1.setSingleLine(true);
                t1.setEllipsize(TextUtils.TruncateAt.END);
                itemRow.addView(t1);

                TextView t2 = new TextView(activity);
                t2.setText(e.summary);
                t2.setTextColor(TEXT_LO);
                t2.setTextSize(11);
                t2.setSingleLine(true);
                t2.setEllipsize(TextUtils.TruncateAt.END);
                itemRow.addView(t2);

                itemRow.setOnClickListener(v -> {
                    withSvc(s -> s.openCinemaHistoryEntry(e));
                    dlg.dismiss();
                    toast("续播: " + e.title);
                });
                listBox.addView(itemRow);
            }
        };
        render[0].run();

        LinearLayout bot = row();
        bot.addView(btn("清空历史", v -> {
            CinemaPlaylistStore.clearHistory(activity);
            render[0].run();
            toast("已清空播放历史");
        }), weightLp());
        bot.addView(btn("关闭", v -> dlg.dismiss()), weightLp());
        root.addView(bot);
        dlg.show();
    }

    // =========================================================================
    // Media Info Diagnostics Dialog
    // =========================================================================

    private void showMediaInfoDialog() {
        VrHostService svc = VrHostService.getInstance();
        String info = (svc != null && svc.getCinemaPlayer() != null)
            ? svc.getCinemaPlayer().getMediaInfoSummary()
            : "影院服务未启动";

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(BG_DARK);
        box.setPadding(dp(16), dp(14), dp(16), dp(12));

        TextView head = new TextView(activity);
        head.setText("当前影片媒体信息");
        head.setTextColor(ACCENT);
        head.setTextSize(15);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(head);

        TextView body = new TextView(activity);
        body.setText(info);
        body.setTextColor(TEXT_HI);
        body.setTextSize(12);
        body.setPadding(0, dp(8), 0, dp(10));
        box.addView(body);

        AlertDialog dlg = new AlertDialog.Builder(activity).setView(box).create();
        box.addView(primaryBtn("知道了", v -> dlg.dismiss()));
        dlg.show();
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private interface SvcConsumer { void accept(VrHostService s); }

    private void withSvc(SvcConsumer c) {
        VrHostService svc = VrHostService.getInstance();
        if (svc == null) {
            toast("VR 空间服务尚未就绪");
            return;
        }
        c.accept(svc);
    }

    private TextView label(String text) {
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextColor(TEXT_LO);
        tv.setTextSize(11);
        tv.setPadding(dp(2), dp(8), dp(2), dp(3));
        return tv;
    }

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(activity);
        l.setOrientation(LinearLayout.HORIZONTAL);
        return l;
    }

    private Button btn(String text, View.OnClickListener l) {
        Button b = new Button(activity);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(TEXT_HI);
        b.setTextSize(11);
        b.setBackground(pillBg(BTN_BG, BTN_STROKE, 10));
        b.setPadding(dp(4), dp(7), dp(4), dp(7));
        b.setMinimumHeight(dp(36));
        b.setMinHeight(dp(36));
        b.setOnClickListener(l);
        return b;
    }

    private Button primaryBtn(String text, View.OnClickListener l) {
        Button b = btn(text, l);
        b.setTextColor(BG_DARK);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(pillBg(ACCENT, ACCENT, 10));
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

    private int dp(int v) { return Math.round(v * density); }
    private void toast(String msg) { Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show(); }
}
