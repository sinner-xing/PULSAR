package dev.pulsar.home;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.util.Log;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Receives 136/152-byte "PLSR" v1 6DoF pose + controller input packets and 608-byte "PLSH" v1
 * bare-hand gesture packets over loopback UDP (127.0.0.1:28082) published by the PULSAR app
 * (dev.pulsar.vr). Physical 6DoF controllers and bare-hand gestures are strictly mutually exclusive.
 */
public final class PulsarPoseClient {
    private static final String TAG = "PulsarPoseClient";
    public static final int PORT = 28082;
    private static final int PACKET_SIZE_V1 = 136;
    private static final int PACKET_SIZE_INPUT = 152;
    public static final int PLSH_PACKET_SIZE = 608;
    public static final int PLSH_VERSION = 1;
    public static final int PLSH_FLAG_SESSION_END = 1;
    public static final int PLSH_HAND_STRIDE = 292;
    public static final int GESTURE_FLAG_PINCH_ACTIVE = 1;
    public static final int GESTURE_FLAG_PINCH_VALID  = 2;
    public static final int GESTURE_FLAG_AIM_VALID    = 4;
    public static final int GESTURE_FLAG_JOINTS_VALID = 8;

    private static final int FLAG_HEAD_6DOF    = 1;
    private static final int FLAG_HAND1_OK     = 2;
    private static final int FLAG_HAND2_OK     = 4;
    private static final int FLAG_PREDICTED    = 8;
    private static final int FLAG_HAND1_ACTIVE = 32;
    private static final int FLAG_HAND2_ACTIVE = 64;

    private static final int FLAG_HAND_UPDATE = 128;
    private static final int FLAG_SESSION_END = 256;

    public interface InputListener {
        void onControllerClick(int handSlot, int rawButtons);
        void onControllerStickSwipe(boolean up);
        default void onControllerStickHorizontal(int handSlot, boolean right) {}
        default void onControllerButtonState(int handSlot, boolean pressed, int rawButtons) {}
        default void onControllerSessionReset() {}
        default void onControllerStickAxis(int handSlot, float stickX, float stickY) {}
        default void onGesturePinchState(int handSlot, boolean pressed) {}
        default void onGestureSessionReset() {}
    }

    public static final class LaunchResult {
        public final boolean opened;
        public final String userMessage;
        public final String detail;

        LaunchResult(boolean opened, String userMessage, String detail) {
            this.opened = opened;
            this.userMessage = userMessage;
            this.detail = detail;
        }
    }

    public static final class Snapshot {
        public volatile boolean connected;
        public volatile boolean head6Dof;
        public volatile boolean hand1Valid;
        public volatile boolean hand2Valid;
        public volatile int hand1State, hand2State; // 0=invalid, 1=inertial, 2=optical
        public volatile boolean predicted;
        public volatile float headX, headY, headZ;
        public volatile int hz, packetHz;
        public volatile int lastSeq, seqGaps;
        public volatile long lastRxMs;
        public volatile long lastHeadDeviceNs;
        public volatile long lastHeadRxMonoMs;
        public volatile long lastExpireCheckMonoMs;

        // Dedicated PLSH v1 bare-hand gesture stream telemetry
        public volatile boolean gestureConnected;
        public volatile boolean gestureHand0Valid;
        public volatile boolean gestureHand1Valid;
        public volatile boolean gesturePinch0;
        public volatile boolean gesturePinch1;
        public volatile int gestureHz;
        public volatile int lastGestureSeq;
        public volatile long lastGestureRxMs;
    }

    public final Snapshot state = new Snapshot();
    private volatile InputListener inputListener;
    private volatile boolean gestureModeActive;
    private volatile boolean running;
    private DatagramSocket socket;
    private Thread thread;

    private final int[] prevBtn = new int[2];
    private final long[] lastClickMs = new long[2];
    private long lastStickSwipeMs = 0;
    private long lastStickHorizMs = 0;

    // P0-C: In-memory rolling head arrival interval stats (zero allocation on hot path)
    private final Object statsLock = new Object();
    private final int[] headGapMsBuf = new int[512];
    private int headGapCount = 0;
    private int windowHeadGapMaxMs = 0;
    private int windowSeqGaps = 0;

    public void setInputListener(InputListener l) {
        this.inputListener = l;
    }

    public void setGestureModeActive(boolean active) {
        if (this.gestureModeActive == active) return;
        this.gestureModeActive = active;
        if (active) {
            prevBtn[0] = 0;
            prevBtn[1] = 0;
            state.hand1Valid = false;
            state.hand2Valid = false;
            state.hand1State = 0;
            state.hand2State = 0;
        } else {
            state.gestureHand0Valid = false;
            state.gestureHand1Valid = false;
            state.gesturePinch0 = false;
            state.gesturePinch1 = false;
        }
    }

    public boolean isGestureModeActive() {
        return gestureModeActive;
    }

    public static boolean isPulsarInstalled(Context ctx) {
        try {
            ctx.getPackageManager().getPackageInfo("dev.pulsar.vr", 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private static String stackTraceOf(Throwable t) {
        if (t == null) return "";
        java.io.StringWriter sw = new java.io.StringWriter();
        t.printStackTrace(new java.io.PrintWriter(sw));
        return sw.toString();
    }

    public static LaunchResult launchPulsarBridgeDetailed(Context ctx) {
        if (!isPulsarInstalled(ctx)) {
            String msg = "未安装 PULSAR (dev.pulsar.vr)，不影响单独使用 3DoF";
            DebugLogger.log("PULSAR", "launch failed: package dev.pulsar.vr not installed");
            return new LaunchResult(false, msg, "NameNotFoundException");
        }
        Exception bridgeErr = null;
        try {
            Intent it = new Intent("dev.pulsar.vr.ACTION_BRIDGE_HOME");
            it.setPackage("dev.pulsar.vr");
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(it);
            DebugLogger.log("PULSAR", "已通过 ACTION_BRIDGE_HOME 打开 PULSAR（需在其前台手动启动 6DoF 联动服务）");
            return new LaunchResult(true, "已打开 PULSAR，请在首页点「启动 6DoF 追踪」", "ACTION_BRIDGE_HOME");
        } catch (Exception e) {
            bridgeErr = e;
            String errDesc = e.getClass().getSimpleName() + ": " + e.getMessage();
            Log.w(TAG, "ACTION_BRIDGE_HOME launch failed: " + errDesc);
            DebugLogger.logf("PULSAR", "ACTION_BRIDGE_HOME 启动异常: %s | stack=%s", errDesc, stackTraceOf(e));
        }
        try {
            Intent it = ctx.getPackageManager().getLaunchIntentForPackage("dev.pulsar.vr");
            if (it == null) {
                String d = "getLaunchIntentForPackage returned null; prior=" + bridgeErr;
                DebugLogger.log("PULSAR", "launch fallback failed: " + d);
                return new LaunchResult(false, "无法打开 PULSAR：" + bridgeErr.getClass().getSimpleName(), d);
            }
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(it);
            DebugLogger.logf("PULSAR", "已通过普通桌面入口打开 PULSAR（ACTION_BRIDGE_HOME 失败原因: %s）", bridgeErr.toString());
            return new LaunchResult(true, "已打开 PULSAR，请在首页点「启动 6DoF 追踪」", "LAUNCHER_FALLBACK");
        } catch (Exception e2) {
            String d = "bridge=" + bridgeErr + " | launcher=" + e2;
            Log.w(TAG, "Launcher fallback also failed: " + d);
            DebugLogger.logf("PULSAR", "PULSAR 两种入口均启动失败: %s | stack=%s", d, stackTraceOf(e2));
            return new LaunchResult(false, "打开 PULSAR 失败: " + e2.getClass().getSimpleName() + " (" + e2.getMessage() + ")", d);
        }
    }

    public static boolean launchPulsarBridge(Context ctx) {
        return launchPulsarBridgeDetailed(ctx).opened;
    }

    /** Consumes P0-C rolling receive stats: [headSamples, p50Ms, p95Ms, maxMs, seqGaps]. */
    public int[] consumeRxIntervalStats() {
        synchronized (statsLock) {
            int n = headGapCount;
            int gaps = windowSeqGaps;
            int p50 = 0, p95 = 0, mx = windowHeadGapMaxMs;
            if (n > 0) {
                int[] copy = Arrays.copyOf(headGapMsBuf, n);
                Arrays.sort(copy);
                p50 = copy[(n - 1) * 50 / 100];
                p95 = copy[(n - 1) * 95 / 100];
                mx = Math.max(mx, copy[n - 1]);
            }
            headGapCount = 0;
            windowHeadGapMaxMs = 0;
            windowSeqGaps = 0;
            return new int[]{n, p50, p95, mx, gaps};
        }
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::loop, "PulsarPoseRx");
        thread.start();
    }

    public synchronized void stop() {
        running = false;
        if (socket != null) {
            try { socket.close(); } catch (Exception ignored) {}
            socket = null;
        }
        state.connected = false;
        state.head6Dof = false;
        state.hand1Valid = false;
        state.hand2Valid = false;
        state.hand1State = state.hand2State = 0;
        state.predicted = false;
        state.packetHz = state.hz = 0;
        state.gestureConnected = false;
        state.gestureHand0Valid = false;
        state.gestureHand1Valid = false;
        state.gesturePinch0 = false;
        state.gesturePinch1 = false;
        state.gestureHz = 0;
    }

    private long lastHeadMs, lastHandsMs, lastGestureMs;
    private boolean seenFirstPkt, seenFirstHead, seenFirstHand0, seenFirstHand1, seenFirstGesture;
    private int prevSeq = 0;

    private void resetGestureState(boolean notify) {
        boolean hadGesture = state.gestureConnected || state.gestureHand0Valid || state.gestureHand1Valid
            || state.gesturePinch0 || state.gesturePinch1;
        state.gestureConnected = false;
        state.gestureHand0Valid = false;
        state.gestureHand1Valid = false;
        state.gesturePinch0 = false;
        state.gesturePinch1 = false;
        state.gestureHz = 0;
        seenFirstGesture = false;
        if (hadGesture) {
            VrEngineNative.endExternalGestureSession();
        }
        InputListener il = inputListener;
        if (notify && hadGesture && il != null) {
            il.onGestureSessionReset();
        }
    }

    private void resetMilestones(boolean notifySessionEnd) {
        seenFirstPkt = false;
        seenFirstHead = false;
        seenFirstHand0 = false;
        seenFirstHand1 = false;
        prevSeq = 0;
        InputListener il = inputListener;
        boolean hadPressed = false;
        for (int s = 0; s < 2; s++) {
            if (prevBtn[s] != 0) {
                DebugLogger.logf("CTRL", "sessionReset clearing held hand=%d prevBtn=0x%08x (no synthetic click)", s, prevBtn[s]);
                prevBtn[s] = 0;
                hadPressed = true;
            }
            if (il != null) il.onControllerStickAxis(s, 0f, 0f);
        }
        if ((hadPressed || notifySessionEnd) && il != null) il.onControllerSessionReset();
    }

    private void expire(long now) {
        state.lastExpireCheckMonoMs = now;
        if (now - lastHeadMs >= 1200) {
            state.head6Dof = state.predicted = false;
            state.hz = 0;
        }
        if (now - lastHandsMs >= 1200) {
            state.hand1Valid = state.hand2Valid = false;
            state.hand1State = state.hand2State = 0;
        }
        if (state.gestureConnected && now - lastGestureMs >= 1200) {
            DebugLogger.logf("GESTURE", "PLSH 手势流超时断开 (>1200ms) lastSeq=%d monoMs=%d",
                state.lastGestureSeq, now);
            resetGestureState(gestureModeActive);
        }
    }

    private void loop() {
        try {
            socket = new DatagramSocket(null);
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), PORT));
            socket.setSoTimeout(500);

            byte[] raw = new byte[1024];
            float[] jointsBuf = new float[63];
            ByteBuffer b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            DatagramPacket pkt = new DatagramPacket(raw, raw.length);

            long rateWinStart = System.nanoTime() / 1000000L;
            long gestRateWinStart = rateWinStart;
            int rateCount = 0, heads = 0, gestCount = 0;

            while (running) {
                try {
                    socket.receive(pkt);
                } catch (java.net.SocketTimeoutException timeout) {
                    long now = System.nanoTime() / 1000000L;
                    expire(now);
                    if (now - state.lastRxMs > 1200) {
                        boolean wasConnected = state.connected;
                        if (wasConnected) {
                            DebugLogger.logf("PULSAR", "UDP 链路超时断开 (>1200ms) lastSeq=%d checkMonoMs=%d",
                                state.lastSeq, now);
                        }
                        state.connected = false;
                        state.head6Dof = false;
                        state.hand1Valid = false;
                        state.hand2Valid = false;
                        state.hand1State = state.hand2State = 0;
                        state.hz = 0;
                        state.packetHz = 0;
                        if (wasConnected) {
                            VrEngineNative.endExternalSession();
                        }
                        resetMilestones(wasConnected);
                    }
                    continue;
                }
                int len = pkt.getLength();
                // Branch 1: Dedicated 608-byte "PLSH" v1 bare-hand gesture packet
                if (len >= PLSH_PACKET_SIZE && raw[0] == 'P' && raw[1] == 'L' && raw[2] == 'S' && raw[3] == 'H') {
                    b.position(4);
                    int version = b.getShort() & 0xffff;
                    if (version != PLSH_VERSION) continue;
                    int gPktFlags = b.getShort() & 0xffff;
                    int gSeq = b.getInt();
                    long gDeviceNs = b.getLong();
                    int handMask = b.getInt();
                    long now = System.nanoTime() / 1000000L;
                    expire(now);
                    state.lastGestureSeq = gSeq;

                    if ((gPktFlags & PLSH_FLAG_SESSION_END) != 0) {
                        DebugLogger.logf("GESTURE", "收到 PLSH 会话结束包 seq=%d monoMs=%d", gSeq, now);
                        resetGestureState(gestureModeActive);
                        continue;
                    }

                    boolean newlyGest = !state.gestureConnected;
                    lastGestureMs = now;
                    state.lastGestureRxMs = now;
                    state.gestureConnected = true;
                    if (newlyGest) {
                        gestRateWinStart = now;
                        gestCount = 0;
                    }
                    if (!seenFirstGesture) {
                        seenFirstGesture = true;
                        Log.i(TAG, String.format("First valid PLSH gesture packet seq=%d mask=0x%x active=%s",
                            gSeq, handMask, gestureModeActive));
                        DebugLogger.logf("GESTURE", "收到首个合法 PLSH 手势包 seq=%d mask=0x%x gestureMode=%d",
                            gSeq, handMask, gestureModeActive ? 1 : 0);
                    }

                    boolean allowGesture = gestureModeActive;
                    InputListener il = inputListener;
                    for (int h = 0; h < 2; h++) {
                        int base = 24 + h * PLSH_HAND_STRIDE;
                        b.position(base);
                        int hState = b.getInt();
                        int gFlags = b.getInt();
                        float pinchStr = b.getFloat();
                        float conf = b.getFloat();
                        float aimOx = b.getFloat(), aimOy = b.getFloat(), aimOz = b.getFloat();
                        float aimDx = b.getFloat(), aimDy = b.getFloat(), aimDz = b.getFloat();
                        boolean hValid = ((handMask & (1 << h)) != 0) && hState >= 1;
                        boolean hasJoints = hValid && ((gFlags & GESTURE_FLAG_JOINTS_VALID) != 0);
                        if (hasJoints) {
                            for (int j = 0; j < 63; j++) jointsBuf[j] = b.getFloat();
                        }
                        if (h == 0) state.gestureHand0Valid = hValid;
                        else state.gestureHand1Valid = hValid;

                        if (allowGesture) {
                            int edge = VrEngineNative.feedExternalBareHand(
                                h, hValid, gDeviceNs, gFlags, pinchStr, conf,
                                aimOx, aimOy, aimOz, aimDx, aimDy, aimDz,
                                hasJoints ? jointsBuf : null);
                            if (!hValid) {
                                if (h == 0) state.gesturePinch0 = false;
                                else state.gesturePinch1 = false;
                            } else if (edge != 0) {
                                boolean pressed = edge > 0;
                                if (h == 0) state.gesturePinch0 = pressed;
                                else state.gesturePinch1 = pressed;
                                if (il != null) il.onGesturePinchState(h, pressed);
                            }
                        } else {
                            if (h == 0) state.gesturePinch0 = false;
                            else state.gesturePinch1 = false;
                        }
                    }

                    gestCount++;
                    if (now - gestRateWinStart >= 1000) {
                        state.gestureHz = Math.round(gestCount * 1000f / (now - gestRateWinStart));
                        gestCount = 0;
                        gestRateWinStart = now;
                    }
                    continue;
                }

                // Branch 2: Standard 136/152-byte "PLSR" v1 head 6DoF + physical controller packet
                if (len < PACKET_SIZE_V1) continue;
                if (raw[0] != 'P' || raw[1] != 'L' || raw[2] != 'S' || raw[3] != 'R') continue;

                b.position(4);
                int version = b.getShort() & 0xffff;
                if (version != 1) continue;
                int flags = b.getShort() & 0xffff;
                int seq = b.getInt();
                long deviceNs = b.getLong();

                float hqx = b.getFloat(), hqy = b.getFloat(), hqz = b.getFloat(), hqw = b.getFloat();
                float hpx = b.getFloat(), hpy = b.getFloat(), hpz = b.getFloat();

                float c1qx = b.getFloat(), c1qy = b.getFloat(), c1qz = b.getFloat(), c1qw = b.getFloat();
                float c1px = b.getFloat(), c1py = b.getFloat(), c1pz = b.getFloat();
                int c1State = b.getInt();

                float c2qx = b.getFloat(), c2qy = b.getFloat(), c2qz = b.getFloat(), c2qw = b.getFloat();
                float c2px = b.getFloat(), c2py = b.getFloat(), c2pz = b.getFloat();
                int c2State = b.getInt();

                float ax = b.getFloat(), ay = b.getFloat(), az = b.getFloat();
                float gx = b.getFloat(), gy = b.getFloat(), gz = b.getFloat();
                // Keep unused IMU float reads intact for fixed 136B layout
                if (Float.isNaN(ax + ay + az + gx + gy + gz)) { /* no-op */ }

                long now = System.nanoTime() / 1000000L;
                expire(now);
                state.lastSeq = seq;
                if (prevSeq > 0 && seq > prevSeq + 1) {
                    int gap = seq - prevSeq - 1;
                    state.seqGaps += gap;
                    synchronized (statsLock) { windowSeqGaps += gap; }
                }
                prevSeq = seq;

                if ((flags & FLAG_SESSION_END) != 0) {
                    DebugLogger.logf("PULSAR", "收到会话结束包 seq=%d flags=0x%x monoMs=%d（已清理外部原点与双手）",
                        seq, flags, now);
                    state.connected = state.head6Dof = state.predicted = false;
                    state.hand1Valid = state.hand2Valid = false;
                    state.hand1State = state.hand2State = 0;
                    state.packetHz = state.hz = 0;
                    resetMilestones(true);
                    resetGestureState(gestureModeActive);
                    VrEngineNative.endExternalSession();
                    continue;
                }
                boolean newlyConnected = !state.connected;
                state.lastRxMs = now;
                state.connected = true;
                if (newlyConnected) {
                    rateWinStart = now;
                    rateCount = heads = 0;
                }
                if (!seenFirstPkt) {
                    seenFirstPkt = true;
                    Log.i(TAG, String.format("First valid PLSR packet seq=%d flags=0x%x (headBit=%d)",
                        seq, flags, (flags & FLAG_HEAD_6DOF) != 0 ? 1 : 0));
                    DebugLogger.logf("PULSAR", "收到首个合法 UDP 包 seq=%d flags=0x%x monoMs=%d（%s）",
                        seq, flags, now, (flags & FLAG_HEAD_6DOF) != 0 ? "含头姿" : "仅IMU/心跳，尚未定位");
                }

                if ((flags & FLAG_HEAD_6DOF) != 0) {
                    if (lastHeadMs > 0 && now >= lastHeadMs && seenFirstHead) {
                        int gapMs = (int) Math.min(5000L, now - lastHeadMs);
                        synchronized (statsLock) {
                            if (headGapCount < headGapMsBuf.length) headGapMsBuf[headGapCount++] = gapMs;
                            if (gapMs > windowHeadGapMaxMs) windowHeadGapMaxMs = gapMs;
                        }
                    }
                    lastHeadMs = now;
                    state.lastHeadRxMonoMs = now;
                    state.lastHeadDeviceNs = deviceNs;
                    heads++;
                    state.predicted = (flags & FLAG_PREDICTED) != 0;
                    state.head6Dof = true;
                    state.headX = hpx;
                    state.headY = hpy;
                    state.headZ = hpz;
                    if (!seenFirstHead) {
                        seenFirstHead = true;
                        Log.i(TAG, String.format("First valid 6DoF head fix seq=%d devNs=%d pred=%s pos=(%.3f,%.3f,%.3f)",
                            seq, deviceNs, state.predicted, hpx, hpy, hpz));
                        DebugLogger.logf("PULSAR", "首次 6DoF 头姿定位成功 seq=%d devNs=%d monoMs=%d pred=%s pos=(%.3f,%.3f,%.3f)",
                            seq, deviceNs, now, state.predicted ? "1" : "0", hpx, hpy, hpz);
                    }
                    VrEngineNative.feedExternalHead6Dof(deviceNs, hqx, hqy, hqz, hqw, hpx, hpy, hpz);
                }
                // The local CV10 driver owns the 3DoF filter. Kit IMU packets carry input only.
                // Strict mutual exclusion: physical 6DoF controller poses & buttons are ignored in gesture mode.
                if (!gestureModeActive && (flags & FLAG_HAND_UPDATE) != 0) {
                    lastHandsMs = now;
                    boolean h1Ok = (flags & (FLAG_HAND1_OK | FLAG_HAND1_ACTIVE)) != 0 || c1State >= 1;
                    boolean h2Ok = (flags & (FLAG_HAND2_OK | FLAG_HAND2_ACTIVE)) != 0 || c2State >= 1;
                    state.hand1Valid = h1Ok;
                    state.hand2Valid = h2Ok;
                    state.hand1State = h1Ok ? Math.max(1, c1State) : 0;
                    state.hand2State = h2Ok ? Math.max(1, c2State) : 0;
                    if (h1Ok && !seenFirstHand0) {
                        seenFirstHand0 = true;
                        DebugLogger.logf("PULSAR", "首次收到左手有效姿态 seq=%d devNs=%d state=%d", seq, deviceNs, state.hand1State);
                    }
                    if (h2Ok && !seenFirstHand1) {
                        seenFirstHand1 = true;
                        DebugLogger.logf("PULSAR", "首次收到右手有效姿态 seq=%d devNs=%d state=%d", seq, deviceNs, state.hand2State);
                    }
                    VrEngineNative.feedExternalHand6Dof(0, h1Ok, c1qx, c1qy, c1qz, c1qw, c1px, c1py, c1pz);
                    VrEngineNative.feedExternalHand6Dof(1, h2Ok, c2qx, c2qy, c2qz, c2qw, c2px, c2py, c2pz);
                    VrEngineNative.setExternalHandStates(state.hand1State, state.hand2State);
                }

                // Optional 16-byte controller button/trigger/stick payload (bytes 136..151)
                if (!gestureModeActive && len >= PACKET_SIZE_INPUT) {
                    InputListener il = inputListener;
                    for (int s = 0; s < 2; s++) {
                        int off = PACKET_SIZE_V1 + s * 8;
                        int btn = (raw[off] & 0xff)
                            | ((raw[off + 1] & 0xff) << 8)
                            | ((raw[off + 2] & 0xff) << 16)
                            | ((raw[off + 3] & 0xff) << 24);
                        int oldBtn = prevBtn[s];
                        boolean wasPressed = (oldBtn != 0);
                        boolean isPressed = (btn != 0);
                        int rising = btn & ~oldBtn;
                        prevBtn[s] = btn;
                        if (btn != oldBtn) {
                            DebugLogger.logf("CTRL", "hand=%d monoMs=%d rawBtn=0x%08x->0x%08x pressed=%d",
                                s, now, oldBtn, btn, isPressed ? 1 : 0);
                        }
                        if (isPressed != wasPressed && il != null) {
                            il.onControllerButtonState(s, isPressed, btn);
                        }
                        if (rising != 0 && now - lastClickMs[s] > 220) {
                            lastClickMs[s] = now;
                            Log.i(TAG, String.format("Controller[%d] btn=0x%08x rising=0x%08x", s, btn, rising));
                            if (il != null) il.onControllerClick(s, btn);
                        }
                        short stickX = (short) ((raw[off + 4] & 0xff) | ((raw[off + 5] & 0xff) << 8));
                        short stickY = (short) ((raw[off + 6] & 0xff) | ((raw[off + 7] & 0xff) << 8));
                        if (il != null) {
                            float sx = Math.max(-1f, Math.min(1f, stickX / 32767f));
                            float sy = Math.max(-1f, Math.min(1f, stickY / 32767f));
                            il.onControllerStickAxis(s, sx, sy);
                        }
                        int absX = Math.abs(stickX);
                        int absY = Math.abs(stickY);
                        if (!isPressed) {
                            if (absY > 14000 && absY >= absX && now - lastStickSwipeMs > 420) {
                                lastStickSwipeMs = now;
                                if (il != null) il.onControllerStickSwipe(stickY > 0);
                            } else if (absX > 14000 && absX > absY && now - lastStickHorizMs > 420) {
                                lastStickHorizMs = now;
                                if (il != null) il.onControllerStickHorizontal(s, stickX > 0);
                            }
                        }
                    }
                }

                rateCount++;
                if (now - rateWinStart >= 1000) {
                    state.hz = Math.round(heads * 1000f / (now - rateWinStart));
                    state.packetHz = Math.round(rateCount * 1000f / (now - rateWinStart));
                    rateCount = heads = 0;
                    rateWinStart = now;
                }
            }
        } catch (Exception e) {
            if (running) Log.w(TAG, "PoseBridge listener stopped: " + e.getMessage());
        }
    }
}
