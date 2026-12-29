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

    // 6DoF controller button layout inside the 32-bit rawButtons word (bytes 0..3 per hand):
    //   byte 0..1 (0x0000FFFF): analog trigger (0..4)
    //   byte 2    (0x00FF0000): analog grip    (0..4)
    //   byte 3    (0xFF000000): physical digital buttons from HID 0x31 / 0x55
    public static final int CTRL_BTN_TRIGGER    = 0x0000FFFF;
    public static final int CTRL_BTN_GRIP       = 0x00FF0000;
    public static final int CTRL_BTN_HOME       = 0x02000000; // HID bit 1
    public static final int CTRL_BTN_THUMBSTICK = 0x08000000; // HID bit 3
    public static final int CTRL_BTN_BACK       = 0x10000000; // HID bit 4 (B / Y)
    public static final int CTRL_BTN_CONFIRM    = 0x20000000; // HID bit 5 (A / X)

    // Verified Par-CG012 HID thumbstick raw range (~+-1500, resting drift <= ~60)
    public static final int STICK_DEADZONE = 240;
    public static final float STICK_FULL_SCALE = 1400f;
    private static final float STICK_SWIPE_THRESHOLD = 0.55f;

    public static boolean isTriggerPressed(int rawButtons) {
        return (rawButtons & CTRL_BTN_TRIGGER) != 0;
    }

    public static boolean isGripPressed(int rawButtons) {
        return (rawButtons & CTRL_BTN_GRIP) != 0;
    }

    public static boolean isDigitalPressed(int rawButtons, int mask) {
        return (rawButtons & mask) != 0;
    }

    /**
     * Normalizes raw Par-CG012 s16 thumbstick axis (~+-1500) to [-1, 1] with deadzone.
     * Official Huawei HID reports negative raw Y when pushing stick upward, so callers pass invert=true for Y.
     */
    public static float normalizeStickAxis(short raw, boolean invert) {
        int v = raw;
        int av = Math.abs(v);
        if (av <= STICK_DEADZONE) return 0f;
        float mag = (av - STICK_DEADZONE) / (STICK_FULL_SCALE - STICK_DEADZONE);
        if (mag > 1f) mag = 1f;
        float signed = v > 0 ? mag : -mag;
        return invert ? -signed : signed;
    }

    public interface InputListener {
        void onControllerClick(int handSlot, int rawButtons);
        void onControllerStickSwipe(boolean next);
        default void onControllerStickHorizontal(int handSlot, boolean right) {}
        default void onControllerButtonState(int handSlot, boolean pressed, int rawButtons) {}
        default void onControllerAuxButtonState(int handSlot, int buttonMask, boolean pressed) {}
        default void onControllerSessionReset() {}
        default void onControllerStickAxis(int handSlot, float stickX, float stickY) {}
        default void onGesturePinchState(int handSlot, boolean pressed) {}
        default void onGestureShortcut(boolean recenter) {}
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
    private volatile int requestedHands = 3;
    private int packetHands = 3;
    private final boolean[] waitForNeutral = new boolean[2];

    public void setHands(int mask) {
        requestedHands = mask;
    }

    int packetHands() { return packetHands; }

    private volatile boolean running;
    private volatile DatagramSocket socket;
    private volatile boolean blocked,managed;
    private volatile int nextSeq;
    private volatile boolean listening;

    void block(){blocked=true;}
    void activate(int first){
        nextSeq=first;
        prevBtn[0]=prevBtn[1]=prevSeq=0;
        lastClickMs[0]=lastClickMs[1]=lastStickSwipeMs=lastStickHorizMs=0;
        managed=true;
        blocked=false;
    }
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

    public static void dispatchAuxButtonEdges(InputListener il, int handSlot, int oldBtn, int newBtn) {
        if (il == null) return;
        boolean oldGrip = isGripPressed(oldBtn);
        boolean newGrip = isGripPressed(newBtn);
        if (newGrip != oldGrip) {
            il.onControllerAuxButtonState(handSlot, CTRL_BTN_GRIP, newGrip);
        }
        int[] masks = {CTRL_BTN_HOME, CTRL_BTN_BACK, CTRL_BTN_CONFIRM, CTRL_BTN_THUMBSTICK};
        for (int m : masks) {
            boolean was = isDigitalPressed(oldBtn, m);
            boolean now = isDigitalPressed(newBtn, m);
            if (now != was) {
                il.onControllerAuxButtonState(handSlot, m, now);
            }
        }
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
            DebugLogger.log("PULSAR", "已通过 ACTION_BRIDGE_HOME 打开 PULSAR（需在其首页启动追踪）");
            return new LaunchResult(true, "已打开 PULSAR，请在首页点「启动 6DoF 手柄」", "ACTION_BRIDGE_HOME");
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
            return new LaunchResult(true, "已打开 PULSAR，请在首页点「启动 6DoF 手柄」", "LAUNCHER_FALLBACK");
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
        managed=blocked=false;
        start(null,null);
    }
    synchronized void start(Runnable ready,java.util.function.Consumer<String> failure){
        if (running) {
            if(ready!=null){
                if(listening)ready.run();
                else failure.accept("UDP 尚未绑定");
            }
            return;
        }
        blocked=ready!=null;
        running = true;
        thread = new Thread(()->loop(ready,failure), "PulsarPoseRx");
        thread.start();
    }

    public synchronized void stop() {
        running = false;
        if (socket != null) {
            socket.close();
        }
        if(thread!=null){
            try{thread.join();}
            catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException(e);}
        }
        socket=null;thread=null;
        prevBtn[0]=prevBtn[1]=prevSeq=0;
        lastClickMs[0]=lastClickMs[1]=lastStickSwipeMs=lastStickHorizMs=0;
        lastHeadMs=lastHandsMs=lastGestureMs=0;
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

    private void loop(Runnable ready,java.util.function.Consumer<String> failure) {
        try {
            socket = new DatagramSocket(null);
            if(!running)return;
            socket.bind(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), PORT));
            socket.setSoTimeout(500);
            listening=true;
            if(ready!=null)ready.run();

            byte[] raw = new byte[1024];
            float[] jointsBuf = new float[63];
            ByteBuffer b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            DatagramPacket pkt = new DatagramPacket(raw, raw.length);

            long rateWinStart = System.nanoTime() / 1000000L;
            long gestRateWinStart = rateWinStart;
            int rateCount = 0, heads = 0, gestCount = 0;

            while (running) {
                try {
                    pkt.setLength(raw.length);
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
                if(!running||blocked)continue;
                int len = pkt.getLength();
                if(managed){
                    if(len<12 || b.getShort(4)!=1 || (b.getInt(0)!=0x52534c50 && b.getInt(0)!=0x48534c50))continue;
                    int seq=b.getInt(8);
                    if(seq-nextSeq<0)continue;
                    nextSeq=seq+1;
                }
                int selected = requestedHands;
                if (packetHands != selected) {
                    packetHands = selected;
                    prevBtn[0] = prevBtn[1] = 0;
                    waitForNeutral[0] = waitForNeutral[1] = true;
                    state.hand1Valid = state.hand2Valid = false;
                    state.hand1State = state.hand2State = 0;
                    state.gestureHand0Valid = state.gestureHand1Valid = false;
                    state.gesturePinch0 = state.gesturePinch1 = false;
                    VrEngineNative.resetHandInteraction();
                }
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
                        boolean hValid = ((handMask & selected & (1 << h)) != 0) && hState >= 1;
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
                            if (!hValid || edge == -2) {
                                if (h == 0) state.gesturePinch0 = false;
                                else state.gesturePinch1 = false;
                            } else if (edge == 2 || edge == 3) {
                                if (il != null) il.onGestureShortcut(edge == 3);
                            } else if (edge == 1 || edge == -1) {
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
                    boolean h1Ok = (selected & 1) != 0 && ((flags & (FLAG_HAND1_OK | FLAG_HAND1_ACTIVE)) != 0 || c1State >= 1);
                    boolean h2Ok = (selected & 2) != 0 && ((flags & (FLAG_HAND2_OK | FLAG_HAND2_ACTIVE)) != 0 || c2State >= 1);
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
                    VrEngineNative.feedExternalHands(seq,
                            state.hand1State, c1qx, c1qy, c1qz, c1qw, c1px, c1py, c1pz,
                            state.hand2State, c2qx, c2qy, c2qz, c2qw, c2px, c2py, c2pz);
                }

                // Optional 16-byte controller button/trigger/stick payload (bytes 136..151)
                if (!gestureModeActive && len >= PACKET_SIZE_INPUT) {
                    InputListener il = inputListener;
                    for (int s = 0; s < 2; s++) {
                        if ((selected & (1 << s)) == 0) continue;
                        if(managed && (s==0?c1State:c2State)==0){
                            if (prevBtn[s] != 0) {
                                int cleared = prevBtn[s];
                                prevBtn[s] = 0;
                                if (il != null) {
                                    if (isTriggerPressed(cleared)) il.onControllerButtonState(s, false, 0);
                                    dispatchAuxButtonEdges(il, s, cleared, 0);
                                    il.onControllerStickAxis(s, 0f, 0f);
                                }
                            }
                            continue;
                        }
                        int off = PACKET_SIZE_V1 + s * 8;
                        int btn = (raw[off] & 0xff)
                            | ((raw[off + 1] & 0xff) << 8)
                            | ((raw[off + 2] & 0xff) << 16)
                            | ((raw[off + 3] & 0xff) << 24);
                        short stickX = (short) ((raw[off + 4] & 0xff) | ((raw[off + 5] & 0xff) << 8));
                        short stickY = (short) ((raw[off + 6] & 0xff) | ((raw[off + 7] & 0xff) << 8));
                        float sx = normalizeStickAxis(stickX, false);
                        float sy = normalizeStickAxis(stickY, true);
                        if (waitForNeutral[s]) {
                            int keys = CTRL_BTN_TRIGGER | CTRL_BTN_GRIP | CTRL_BTN_HOME |
                                CTRL_BTN_BACK | CTRL_BTN_CONFIRM | CTRL_BTN_THUMBSTICK;
                            if ((btn & keys) != 0 || sx != 0f || sy != 0f) continue;
                            waitForNeutral[s] = false;
                        }
                        int oldBtn = prevBtn[s];
                        boolean wasTrigger = isTriggerPressed(oldBtn);
                        boolean isTrigger = isTriggerPressed(btn);
                        prevBtn[s] = btn;
                        if (btn != oldBtn) {
                            DebugLogger.logf("CTRL", "hand=%d monoMs=%d rawBtn=0x%08x->0x%08x trigger=%d",
                                s, now, oldBtn, btn, isTrigger ? 1 : 0);
                        }
                        if (il != null) {
                            if (isTrigger != wasTrigger) {
                                il.onControllerButtonState(s, isTrigger, btn);
                            }
                            if (btn != oldBtn) {
                                dispatchAuxButtonEdges(il, s, oldBtn, btn);
                            }
                        }
                        if (isTrigger && !wasTrigger && now - lastClickMs[s] > 220) {
                            lastClickMs[s] = now;
                            Log.i(TAG, String.format("Controller[%d] trigger down btn=0x%08x", s, btn));
                            if (il != null) il.onControllerClick(s, btn);
                        }
                        if (il != null) {
                            il.onControllerStickAxis(s, sx, sy);
                        }
                        float absX = Math.abs(sx);
                        float absY = Math.abs(sy);
                        int rawAbsX = Math.abs((int) stickX);
                        int rawAbsY = Math.abs((int) stickY);
                        if (!isTrigger) {
                            if (absY >= STICK_SWIPE_THRESHOLD && rawAbsY >= rawAbsX && now - lastStickSwipeMs > 420) {
                                lastStickSwipeMs = now;
                                // Pushing stick down (sy < 0) advances to next item; pushing up (sy > 0) goes previous
                                if (il != null) il.onControllerStickSwipe(sy < 0f);
                            } else if (absX >= STICK_SWIPE_THRESHOLD && rawAbsX > rawAbsY && now - lastStickHorizMs > 420) {
                                lastStickHorizMs = now;
                                if (il != null) il.onControllerStickHorizontal(s, sx > 0f);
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
            if (running){
                Log.w(TAG,"PoseBridge listener stopped: "+e);
                if(failure!=null)failure.accept(e.toString());
            }
        }finally{
            listening=false;
            if(socket!=null)socket.close();
            running=false;
        }
    }
}
