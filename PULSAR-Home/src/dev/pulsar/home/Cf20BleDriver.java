package dev.pulsar.home;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * BLE GATT driver for the official Huawei CF20 3DoF VR controller.
 * Supports scanning (bonded + active BLE scan), auto-reconnect with backoff,
 * API 33+ and legacy API 28-32 GATT APIs, button edge/long-press/repeat handling,
 * and touchpad swipe / drag-depth axis events.
 */
@SuppressLint("MissingPermission")
public final class Cf20BleDriver {
    private static final String TAG = "Cf20BleDriver";
    private static final long HOME_LONG_PRESS_MS = 750L;
    private static final long BACK_LONG_PRESS_MS = 650L;
    private static final long VOLUME_REPEAT_INITIAL_MS = 380L;
    private static final long VOLUME_REPEAT_MS = 160L;
    private static final int TOUCH_SWIPE_TRIGGER_DIST = 42;
    private static final int TOUCH_FAST_SWIPE_MIN = 20;
    private static final int TOUCH_MAX_SINGLE_STEP = 96;
    private static final long TOUCH_LIFT_DEBOUNCE_MS = 25L;
    private static final float TOUCH_SMOOTH_ALPHA = 0.65f;
    private static final int MAX_RECONNECT_BACKOFF_MS = 8000;
    private static final long CONNECT_DISCOVER_TIMEOUT_MS = 20000L; // Matches official Huawei VrDeviceService
    private static final long DISCOVER_SERVICES_DELAY_MS = 1000L;   // Official Huawei waits 1s after STATE_CONNECTED
    private static final long INPUT_SUBSCRIBE_DELAY_MS = 500L;      // Official Huawei waits 500ms after control CCCD
    private static final long INPUT_REPORT_WATCHDOG_MS = 5000L;     // Retry if no valid 20B report arrives in 5s
    private static final long GATT_133_RETRY_DELAY_MS = 5000L;      // Official Huawei uses 5s delay on status 133

    public static final class ScannedDevice {
        public final String address;
        public final String name;
        public final int rssi;
        public final boolean bonded;
        public final boolean matchedService;

        public ScannedDevice(String address, String name, int rssi, boolean bonded, boolean matchedService) {
            this.address = address;
            this.name = name;
            this.rssi = rssi;
            this.bonded = bonded;
            this.matchedService = matchedService;
        }

        public boolean isLikelyCf20() {
            if (matchedService) return true;
            String n = (name == null ? "" : name).toUpperCase(Locale.ROOT);
            return n.contains("CF20") || n.contains("VR") || n.contains("HUAWEI")
                || n.contains("GLASS") || n.contains("REMOTE") || n.contains("CONTROLLER");
        }
    }

    public interface Listener {
        void onStateChanged(boolean connected, String statusText, int battery, float hz);
        void onPose(float qx, float qy, float qz, float qw);
        void onPrimaryButton(boolean pressed);
        void onConfirmButton(boolean pressed, boolean touched, int touchX, int touchY);
        void onConfirmMove(boolean touched, int touchX, int touchY);
        void onBack();
        void onBackLong();
        void onHomeShort();
        void onHomeLong();
        void onVolume(int delta);
        void onTouchStart();
        void onTouchSwipe(int dx, int dy);
        void onTouchTap();
        default void onTouchScrollStart(int tx, int ty) {}
        default void onTouchScrollMove(int dx, int dy, int totalDx, int totalDy) {}
        default void onTouchScrollMoveFloat(float dx, float dy, float totalDx, float totalDy) {
            onTouchScrollMove(Math.round(dx), Math.round(dy), Math.round(totalDx), Math.round(totalDy));
        }
        default void onTouchScrollEnd(int totalDx, int totalDy, long durationMs, boolean cancelled) {}
    }

    private final Context appCtx;
    private final Listener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private BluetoothGatt gatt;
    private String targetAddress = "";
    private boolean wantConnected = false;
    private volatile boolean connected = false;
    private volatile int battery = -1;
    private volatile float packetHz = 0.0f;
    private volatile boolean stillnessDone = true;
    private volatile boolean figureEightDone = true;
    private volatile boolean gotFirstReport = false;
    private volatile long validPoseCount = 0L;
    private volatile String statusText = "未连接";

    private int reconnectAttempts = 0;
    private boolean gattRefreshed = false;
    private boolean subscribingControl = false;
    private BluetoothGattCharacteristic pendingInputChar;
    private boolean scanning = false;
    private final Map<String, ScannedDevice> scanMap = new LinkedHashMap<>();
    private ScanResultsCallback scanUiCallback;

    // Input state tracking
    private int prevButtons = 0;
    private boolean homeLongFired = false;
    private boolean backLongFired = false;
    private int volRepeatDelta = 0;
    private boolean prevTouched = false;
    private boolean curTouched = false;
    private int curTouchX = 0, curTouchY = 0;
    private int touchDownX = 0, touchDownY = 0;
    private int touchLastX = 0, touchLastY = 0;
    private float touchSmoothX = 0f, touchSmoothY = 0f;
    private int touchJumpSkipCount = 0;
    private long touchDownMs = 0L;
    private long touchLiftAtMs = 0L;
    private boolean touchActive = false;
    private boolean touchPendingLift = false;
    private boolean touchSwiped = false;
    private boolean touchScrolling = false;
    private boolean touchSuppressedByButton = false;

    private final Runnable touchLiftConfirmRunnable = () -> {
        if (!touchPendingLift) return;
        touchPendingLift = false;
        finalizeTouchUp(touchLiftAtMs);
    };

    // Packet rate tracking
    private int hzCounter = 0;
    private long hzWindowStartMs = 0L;

    public interface ScanResultsCallback {
        void onDevicesUpdated(List<ScannedDevice> devices);
        void onScanError(String message);
    }

    private final Runnable reconnectRunnable = this::connectInternal;
    private final Runnable discoverRunnable = () -> {
        BluetoothGatt g = gatt;
        if (g == null) return;
        armGattTimeout();
        try {
            if (!g.discoverServices()) {
                disconnectInternal("服务发现失败");
                scheduleReconnect(nextBackoffMs());
            }
        } catch (Throwable t) {
            disconnectInternal("服务发现异常");
            scheduleReconnect(nextBackoffMs());
        }
    };
    private final Runnable gattTimeoutRunnable = () -> {
        if (gatt != null && !connected) {
            Log.w(TAG, "GATT connect/discover timeout (20s)");
            resetInputState();
            disconnectInternal("连接超时");
            if (wantConnected) {
                scheduleReconnect(nextBackoffMs());
            }
        }
    };
    private final Runnable subscribeInputRunnable = () -> {
        BluetoothGatt g = gatt;
        BluetoothGattCharacteristic ch = pendingInputChar;
        pendingInputChar = null;
        if (g == null || ch == null) return;
        subscribeInputChar(g, ch);
    };
    private final Runnable inputWatchdogRunnable = () -> {
        if (gatt != null && !gotFirstReport && wantConnected) {
            Log.w(TAG, "No valid CF20 input report within 5s, retrying");
            resetInputState();
            disconnectInternal("无数据包，重连中…");
            scheduleReconnect(nextBackoffMs());
        }
    };
    private final Runnable homeLongRunnable = new Runnable() {
        @Override
        public void run() {
            if ((prevButtons & Cf20Report.BTN_HOME) != 0 && !homeLongFired) {
                homeLongFired = true;
                if (listener != null) listener.onHomeLong();
            }
        }
    };
    private final Runnable backLongRunnable = new Runnable() {
        @Override
        public void run() {
            if ((prevButtons & Cf20Report.BTN_BACK) != 0 && !backLongFired) {
                backLongFired = true;
                if (listener != null) listener.onBackLong();
            }
        }
    };
    private final Runnable volumeRepeatRunnable = new Runnable() {
        @Override
        public void run() {
            if (volRepeatDelta != 0 && listener != null) {
                listener.onVolume(volRepeatDelta);
                mainHandler.postDelayed(this, VOLUME_REPEAT_MS);
            }
        }
    };

    public Cf20BleDriver(Context ctx, Listener listener) {
        this.appCtx = ctx.getApplicationContext();
        this.listener = listener;
        BluetoothManager bm = (BluetoothManager) appCtx.getSystemService(Context.BLUETOOTH_SERVICE);
        if (bm != null) adapter = bm.getAdapter();
    }

    public static boolean hasBlePermissions(Context ctx) {
        if (ctx == null) return false;
        if (Build.VERSION.SDK_INT >= 31) {
            return ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                && ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        }
        return ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    public boolean isConnected() {
        return connected;
    }

    public int getBattery() {
        return battery;
    }

    public float getPacketHz() {
        return packetHz;
    }

    public String getStatusText() {
        return statusText;
    }

    public String getTargetAddress() {
        return targetAddress;
    }

    public boolean isStillnessDone() {
        return stillnessDone;
    }

    public boolean isFigureEightDone() {
        return figureEightDone;
    }

    public boolean isCalibrationReady() {
        return stillnessDone && figureEightDone;
    }

    public boolean hasValidPose() {
        return validPoseCount > 0L;
    }

    public String findBondedCf20Address() {
        if (!hasBlePermissions(appCtx) || adapter == null || !adapter.isEnabled()) return "";
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    String addr = d.getAddress();
                    if (addr == null || addr.isEmpty()) continue;
                    String name = d.getName();
                    ScannedDevice sd = new ScannedDevice(addr.toUpperCase(Locale.ROOT), name == null ? "" : name, -120, true, false);
                    if (sd.isLikelyCf20()) {
                        return sd.address;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private void emitStatus(boolean conn, String text) {
        connected = conn;
        statusText = text;
        if (listener != null) {
            listener.onStateChanged(conn, text, battery, packetHz);
        }
    }

    public void start(String address) {
        targetAddress = address == null ? "" : address.trim().toUpperCase(Locale.ROOT);
        wantConnected = !targetAddress.isEmpty();
        reconnectAttempts = 0;
        mainHandler.removeCallbacks(reconnectRunnable);
        if (!wantConnected) {
            disconnectInternal("未配置CF20地址");
            return;
        }
        if (!hasBlePermissions(appCtx)) {
            emitStatus(false, "缺少蓝牙权限");
            return;
        }
        if (adapter == null || !adapter.isEnabled()) {
            emitStatus(false, "蓝牙未开启");
            return;
        }
        connectInternal();
    }

    public void reconnectNow() {
        if (targetAddress == null || targetAddress.isEmpty()) {
            emitStatus(false, "未配置CF20地址");
            return;
        }
        start(targetAddress);
    }

    private void clearGattTimers() {
        mainHandler.removeCallbacks(discoverRunnable);
        mainHandler.removeCallbacks(gattTimeoutRunnable);
        mainHandler.removeCallbacks(subscribeInputRunnable);
        mainHandler.removeCallbacks(inputWatchdogRunnable);
    }

    private void armGattTimeout() {
        mainHandler.removeCallbacks(gattTimeoutRunnable);
        mainHandler.postDelayed(gattTimeoutRunnable, CONNECT_DISCOVER_TIMEOUT_MS);
    }

    private boolean refreshDeviceCache(BluetoothGatt g) {
        if (g == null) return false;
        try {
            java.lang.reflect.Method m = g.getClass().getMethod("refresh");
            Object res = m.invoke(g);
            return Boolean.TRUE.equals(res);
        } catch (Throwable t) {
            Log.w(TAG, "refreshDeviceCache failed: " + t.getMessage());
            return false;
        }
    }

    void releaseForXr(){
        BluetoothGatt old=gatt;
        gatt=null;
        stop();
        if(old!=null)try{old.disconnect();}finally{old.close();}
    }
    public void stop() {
        wantConnected = false;
        stopScan();
        mainHandler.removeCallbacks(reconnectRunnable);
        clearGattTimers();
        resetInputState();
        disconnectInternal("已断开");
    }

    private void resetInputState() {
        boolean confirmWasHeld = (prevButtons & Cf20Report.BTN_CONFIRM) != 0;
        boolean wasScrolling = touchScrolling;
        prevButtons = 0;
        homeLongFired = false;
        backLongFired = false;
        volRepeatDelta = 0;
        prevTouched = false;
        curTouched = false;
        curTouchX = 0;
        curTouchY = 0;
        touchJumpSkipCount = 0;
        touchActive = false;
        touchPendingLift = false;
        touchSwiped = false;
        touchScrolling = false;
        touchSuppressedByButton = false;
        mainHandler.removeCallbacks(touchLiftConfirmRunnable);
        mainHandler.removeCallbacks(homeLongRunnable);
        mainHandler.removeCallbacks(backLongRunnable);
        mainHandler.removeCallbacks(volumeRepeatRunnable);
        if (wasScrolling && listener != null) {
            listener.onTouchScrollEnd(0, 0, 0L, true);
        }
        if (confirmWasHeld && listener != null) {
            listener.onConfirmButton(false, false, 0, 0);
        }
    }

    private void disconnectInternal(String reason) {
        clearGattTimers();
        BluetoothGatt old = gatt;
        gatt = null;
        if (old != null) {
            try {
                old.disconnect();
            } catch (Throwable ignored) {}
            try {
                old.close();
            } catch (Throwable ignored) {}
        }
        battery = -1;
        packetHz = 0.0f;
        stillnessDone = true;
        figureEightDone = true;
        gotFirstReport = false;
        validPoseCount = 0L;
        subscribingControl = false;
        pendingInputChar = null;
        hzCounter = 0;
        hzWindowStartMs = 0L;
        DebugLogger.log("CF20", "Disconnected: " + reason);
        emitStatus(false, reason);
    }

    private void connectInternal() {
        if (!wantConnected || targetAddress.isEmpty()) return;
        if (!hasBlePermissions(appCtx)) {
            emitStatus(false, "缺少蓝牙权限");
            return;
        }
        if (adapter == null || !adapter.isEnabled()) {
            emitStatus(false, "蓝牙未开启");
            scheduleReconnect(2500);
            return;
        }
        BluetoothDevice dev;
        try {
            dev = adapter.getRemoteDevice(targetAddress);
        } catch (IllegalArgumentException e) {
            emitStatus(false, "CF20地址无效");
            return;
        }
        BluetoothGatt old = gatt;
        gatt = null;
        if (old != null) {
            try { old.close(); } catch (Throwable ignored) {}
        }
        gattRefreshed = false;
        armGattTimeout();
        emitStatus(false, "连接中 " + shortMac(targetAddress));
        try {
            gatt = dev.connectGatt(appCtx, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
        } catch (Throwable t) {
            Log.w(TAG, "connectGatt failed: " + t.getMessage());
            clearGattTimers();
            emitStatus(false, "连接异常");
            scheduleReconnect(nextBackoffMs());
        }
    }

    private int nextBackoffMs() {
        reconnectAttempts = Math.min(reconnectAttempts + 1, 6);
        int ms = 750 * (1 << Math.min(reconnectAttempts - 1, 4));
        return Math.min(ms, MAX_RECONNECT_BACKOFF_MS);
    }

    private void scheduleReconnect(long delayMs) {
        if (!wantConnected) return;
        mainHandler.removeCallbacks(reconnectRunnable);
        mainHandler.postDelayed(reconnectRunnable, delayMs);
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            mainHandler.post(() -> {
                if (g != gatt) return;
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Log.w(TAG, "GATT error status=" + status + " newState=" + newState);
                    resetInputState();
                    disconnectInternal("连接断开(" + status + ")");
                    if (wantConnected) {
                        scheduleReconnect(status == 133
                            ? Math.max(GATT_133_RETRY_DELAY_MS, nextBackoffMs())
                            : Math.max(1000L, nextBackoffMs()));
                    }
                    return;
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    reconnectAttempts = 0;
                    mainHandler.removeCallbacks(gattTimeoutRunnable);
                    DebugLogger.log("CF20", "GATT STATE_CONNECTED " + shortMac(targetAddress) + ", discovering services in 1000ms");
                    emitStatus(false, "发现服务中…");
                    // Official Huawei VrDeviceService waits 1000ms before discoverServices() to avoid BLE races.
                    // Delay requestConnectionPriority(HIGH) until first input report arrives (matching Monado-CV10).
                    mainHandler.removeCallbacks(discoverRunnable);
                    mainHandler.postDelayed(discoverRunnable, DISCOVER_SERVICES_DELAY_MS);
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    resetInputState();
                    disconnectInternal("已断开");
                    if (wantConnected) {
                        scheduleReconnect(nextBackoffMs());
                    }
                }
            });
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            mainHandler.post(() -> {
                if (g != gatt) return;
                mainHandler.removeCallbacks(gattTimeoutRunnable);
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    disconnectInternal("服务发现失败(" + status + ")");
                    scheduleReconnect(nextBackoffMs());
                    return;
                }
                BluetoothGattService svc = g.getService(Cf20Report.SERVICE_UUID);
                if (svc == null) {
                    if (!gattRefreshed) {
                        gattRefreshed = true;
                        boolean refreshed = refreshDeviceCache(g);
                        Log.w(TAG, "CF20 service missing, refreshDeviceCache=" + refreshed + ", retrying discovery in 1s");
                        emitStatus(false, "刷新GATT缓存重试…");
                        mainHandler.removeCallbacks(discoverRunnable);
                        mainHandler.postDelayed(discoverRunnable, DISCOVER_SERVICES_DELAY_MS);
                        return;
                    }
                    disconnectInternal("非CF20服务");
                    return;
                }
                BluetoothGattCharacteristic ch = svc.getCharacteristic(Cf20Report.INPUT_NOTIFY_UUID);
                if (ch == null) {
                    disconnectInternal("缺少输入特征");
                    return;
                }
                DebugLogger.log("CF20", "Service discovered OK, input char found for " + shortMac(targetAddress));
                // Official Huawei VrDeviceService (Lt0/s5;) 2-step subscription:
                // 1) Subscribe 233827E5 (control notify) first if present;
                // 2) Wait 500ms after its CCCD write completes, then subscribe ffb4a651 (input notify).
                BluetoothGattCharacteristic ctrlNotify = svc.getCharacteristic(Cf20Report.CONTROL_NOTIFY_UUID);
                if (ctrlNotify != null && ctrlNotify.getDescriptor(Cf20Report.CCCD_UUID) != null) {
                    subscribingControl = true;
                    pendingInputChar = ch;
                    if (writeCccd(g, ctrlNotify)) {
                        armGattTimeout();
                        return;
                    }
                    // Fallback immediately to input notify if control notify write failed to initiate
                    subscribingControl = false;
                    pendingInputChar = null;
                }
                subscribeInputChar(g, ch);
            });
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor descriptor, int status) {
            mainHandler.post(() -> {
                if (g != gatt) return;
                if (subscribingControl) {
                    subscribingControl = false;
                    BluetoothGattCharacteristic inputCh = pendingInputChar;
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        Log.w(TAG, "Control CCCD write status=" + status + ", continuing to input notify");
                    }
                    if (inputCh != null) {
                        mainHandler.removeCallbacks(subscribeInputRunnable);
                        mainHandler.postDelayed(subscribeInputRunnable, INPUT_SUBSCRIBE_DELAY_MS);
                    }
                    return;
                }
                mainHandler.removeCallbacks(gattTimeoutRunnable);
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    hzCounter = 0;
                    hzWindowStartMs = SystemClock.elapsedRealtime();
                    gotFirstReport = false;
                    mainHandler.removeCallbacks(inputWatchdogRunnable);
                    mainHandler.postDelayed(inputWatchdogRunnable, INPUT_REPORT_WATCHDOG_MS);
                    DebugLogger.log("CF20", "Input CCCD subscribed, waiting for first 20B report");
                    emitStatus(false, "已订阅，等待数据…");
                } else {
                    disconnectInternal("订阅失败(" + status + ")");
                    scheduleReconnect(nextBackoffMs());
                }
            });
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value) {
            if (g != gatt || value == null) return;
            if (!Cf20Report.INPUT_NOTIFY_UUID.equals(ch.getUuid())) return;
            handleReportBytes(value);
        }

        @SuppressWarnings("deprecation")
        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
            if (Build.VERSION.SDK_INT >= 33) return;
            if (g != gatt || ch == null) return;
            if (!Cf20Report.INPUT_NOTIFY_UUID.equals(ch.getUuid())) return;
            byte[] value = ch.getValue();
            if (value != null) handleReportBytes(value);
        }
    };

    private boolean writeCccd(BluetoothGatt g, BluetoothGattCharacteristic ch) {
        g.setCharacteristicNotification(ch, true);
        BluetoothGattDescriptor cccd = ch.getDescriptor(Cf20Report.CCCD_UUID);
        if (cccd == null) return false;
        if (Build.VERSION.SDK_INT >= 33) {
            return g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == 0;
        }
        return writeDescriptorLegacy(g, cccd);
    }

    private void subscribeInputChar(BluetoothGatt g, BluetoothGattCharacteristic ch) {
        subscribingControl = false;
        g.setCharacteristicNotification(ch, true);
        BluetoothGattDescriptor cccd = ch.getDescriptor(Cf20Report.CCCD_UUID);
        if (cccd == null) {
            gotFirstReport = false;
            mainHandler.removeCallbacks(inputWatchdogRunnable);
            mainHandler.postDelayed(inputWatchdogRunnable, INPUT_REPORT_WATCHDOG_MS);
            DebugLogger.log("CF20", "Input char has no CCCD, waiting for first 20B report");
            emitStatus(false, "已订阅，等待数据…");
            return;
        }
        if (!writeCccd(g, ch)) {
            disconnectInternal("订阅失败");
            scheduleReconnect(nextBackoffMs());
        } else {
            armGattTimeout();
        }
    }

    @SuppressWarnings("deprecation")
    private boolean writeDescriptorLegacy(BluetoothGatt g, BluetoothGattDescriptor cccd) {
        cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
        return g.writeDescriptor(cccd);
    }

    private void handleReportBytes(byte[] raw) {
        Cf20Report r = Cf20Report.parse(raw);
        if (r == null) return;

        if (!gotFirstReport) {
            gotFirstReport = true;
            mainHandler.removeCallbacks(inputWatchdogRunnable);
            final BluetoothGatt activeGatt = gatt;
            DebugLogger.logf("CF20", "First 20B report: bat=%d oriValid=%s cal=(%s,%s)",
                r.battery, r.orientationValid, r.stillnessDone, r.figureEightDone);
            mainHandler.post(() -> {
                BluetoothGatt g = gatt;
                if (g != null && g == activeGatt) {
                    try {
                        g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
                    } catch (Throwable ignored) {}
                }
            });
        }

        long nowMs = SystemClock.elapsedRealtime();
        if (hzWindowStartMs == 0L) {
            hzWindowStartMs = nowMs;
        }
        hzCounter++;
        long dtMs = nowMs - hzWindowStartMs;
        boolean statusChanged = false;
        if (r.battery != battery) {
            battery = r.battery;
            statusChanged = true;
        }
        if (r.stillnessDone != stillnessDone || r.figureEightDone != figureEightDone) {
            stillnessDone = r.stillnessDone;
            figureEightDone = r.figureEightDone;
            statusChanged = true;
        }
        if (dtMs >= 1000L) {
            packetHz = hzCounter * 1000.0f / dtMs;
            hzCounter = 0;
            hzWindowStartMs = nowMs;
            statusChanged = true;
        }
        if (r.orientationValid && listener != null) {
            validPoseCount++;
            listener.onPose(r.qx, r.qy, r.qz, r.qw);
        }

        // Marshal discrete button/touch events to main thread while keeping pose low-latency
        mainHandler.post(() -> {
            if (!connected && listener != null) {
                connected = true;
                statusText = "已连接";
                listener.onStateChanged(true, statusText, battery, packetHz);
            }
            curTouched = r.touched;
            curTouchX = r.touchX;
            curTouchY = r.touchY;
            processButtons(r.buttons);
            processTouchpad(r.touched, r.touchX, r.touchY, nowMs);
        });
        if (statusChanged) {
            mainHandler.post(() -> {
                if (listener != null && connected) {
                    listener.onStateChanged(true, statusText, battery, packetHz);
                }
            });
        }
    }

    private void processButtons(int cur) {
        int prev = prevButtons;
        prevButtons = cur;
        int down = cur & ~prev;
        int up = prev & ~cur;

        if ((down & Cf20Report.BTN_TRIGGER) != 0 && listener != null) {
            listener.onPrimaryButton(true);
        } else if ((up & Cf20Report.BTN_TRIGGER) != 0 && listener != null) {
            listener.onPrimaryButton(false);
        }

        if ((down & Cf20Report.BTN_CONFIRM) != 0 && listener != null) {
            listener.onConfirmButton(true, curTouched, curTouchX, curTouchY);
        } else if ((up & Cf20Report.BTN_CONFIRM) != 0 && listener != null) {
            listener.onConfirmButton(false, curTouched, curTouchX, curTouchY);
        } else if ((cur & Cf20Report.BTN_CONFIRM) != 0 && listener != null) {
            listener.onConfirmMove(curTouched, curTouchX, curTouchY);
        }

        if ((down & Cf20Report.BTN_BACK) != 0) {
            backLongFired = false;
            mainHandler.removeCallbacks(backLongRunnable);
            mainHandler.postDelayed(backLongRunnable, BACK_LONG_PRESS_MS);
        }
        if ((up & Cf20Report.BTN_BACK) != 0) {
            mainHandler.removeCallbacks(backLongRunnable);
            if (!backLongFired && listener != null) {
                listener.onBack();
            }
            backLongFired = false;
        }

        if ((down & Cf20Report.BTN_HOME) != 0) {
            homeLongFired = false;
            mainHandler.removeCallbacks(homeLongRunnable);
            mainHandler.postDelayed(homeLongRunnable, HOME_LONG_PRESS_MS);
        }
        if ((up & Cf20Report.BTN_HOME) != 0) {
            mainHandler.removeCallbacks(homeLongRunnable);
            if (!homeLongFired && listener != null) {
                listener.onHomeShort();
            }
            homeLongFired = false;
        }

        if ((down & Cf20Report.BTN_VOLUME_UP) != 0) {
            volRepeatDelta = 1;
            if (listener != null) listener.onVolume(1);
            mainHandler.removeCallbacks(volumeRepeatRunnable);
            mainHandler.postDelayed(volumeRepeatRunnable, VOLUME_REPEAT_INITIAL_MS);
        } else if ((down & Cf20Report.BTN_VOLUME_DOWN) != 0) {
            volRepeatDelta = -1;
            if (listener != null) listener.onVolume(-1);
            mainHandler.removeCallbacks(volumeRepeatRunnable);
            mainHandler.postDelayed(volumeRepeatRunnable, VOLUME_REPEAT_INITIAL_MS);
        }
        if ((up & (Cf20Report.BTN_VOLUME_UP | Cf20Report.BTN_VOLUME_DOWN)) != 0) {
            if ((cur & Cf20Report.BTN_VOLUME_UP) != 0) {
                volRepeatDelta = 1;
            } else if ((cur & Cf20Report.BTN_VOLUME_DOWN) != 0) {
                volRepeatDelta = -1;
            } else {
                volRepeatDelta = 0;
                mainHandler.removeCallbacks(volumeRepeatRunnable);
            }
        }
    }

    private void finalizeTouchUp(long liftMs) {
        if (!touchActive) return;
        touchActive = false;
        touchPendingLift = false;
        mainHandler.removeCallbacks(touchLiftConfirmRunnable);
        int totalDx = Math.round(touchSmoothX) - touchDownX;
        int totalDy = Math.round(touchSmoothY) - touchDownY;
        long durMs = Math.max(1L, liftMs - touchDownMs);
        if (touchScrolling) {
            touchScrolling = false;
            if (listener != null) listener.onTouchScrollEnd(totalDx, totalDy, durMs, false);
        } else if (!touchSuppressedByButton && !touchSwiped) {
            if (Math.hypot(totalDx, totalDy) >= TOUCH_FAST_SWIPE_MIN) {
                touchSwiped = true;
                if (listener != null) listener.onTouchSwipe(totalDx, totalDy);
            } else if (durMs < 240L && Math.abs(totalDx) < 18 && Math.abs(totalDy) < 18) {
                if (listener != null) listener.onTouchTap();
            }
        }
        touchSuppressedByButton = false;
        touchJumpSkipCount = 0;
    }

    private void processTouchpad(boolean touched, int tx, int ty, long nowMs) {
        boolean btnHeld = (prevButtons & (Cf20Report.BTN_TRIGGER | Cf20Report.BTN_CONFIRM)) != 0;
        if (touched) {
            if (!touchActive) {
                touchActive = true;
                if (listener != null) listener.onTouchStart();
                touchPendingLift = false;
                mainHandler.removeCallbacks(touchLiftConfirmRunnable);
                touchDownX = tx;
                touchDownY = ty;
                touchLastX = tx;
                touchLastY = ty;
                touchSmoothX = tx;
                touchSmoothY = ty;
                touchJumpSkipCount = 0;
                touchDownMs = nowMs;
                touchSwiped = false;
                touchScrolling = false;
                touchSuppressedByButton = btnHeld;
            } else {
                // Recovered from a transient 1-2 packet capacitive dropout: seamlessly keep scrolling!
                if (touchPendingLift) {
                    touchPendingLift = false;
                    mainHandler.removeCallbacks(touchLiftConfirmRunnable);
                }
                if (btnHeld) {
                    if (touchScrolling) {
                        touchScrolling = false;
                        if (listener != null) listener.onTouchScrollEnd(0, 0, Math.max(1L, nowMs - touchDownMs), true);
                    }
                    touchSuppressedByButton = true;
                    touchLastX = tx;
                    touchLastY = ty;
                    touchSmoothX = tx;
                    touchSmoothY = ty;
                    touchJumpSkipCount = 0;
                } else if (!touchSuppressedByButton) {
                    int rawStepX = tx - touchLastX;
                    int rawStepY = ty - touchLastY;
                    if (Math.abs(rawStepX) > TOUCH_MAX_SINGLE_STEP || Math.abs(rawStepY) > TOUCH_MAX_SINGLE_STEP) {
                        // Filter isolated single-packet edge spikes, but re-anchor on 2nd consecutive jump so fast swipes never stall
                        touchJumpSkipCount++;
                        if (touchJumpSkipCount >= 2) {
                            touchLastX = tx;
                            touchLastY = ty;
                            touchSmoothX = tx;
                            touchSmoothY = ty;
                            touchJumpSkipCount = 0;
                        }
                    } else {
                        touchJumpSkipCount = 0;
                        touchLastX = tx;
                        touchLastY = ty;
                        touchSmoothX += (tx - touchSmoothX) * TOUCH_SMOOTH_ALPHA;
                        touchSmoothY += (ty - touchSmoothY) * TOUCH_SMOOTH_ALPHA;
                        float totalDx = touchSmoothX - touchDownX;
                        float totalDy = touchSmoothY - touchDownY;
                        if (!touchSwiped && Math.hypot(totalDx, totalDy) >= TOUCH_SWIPE_TRIGGER_DIST) {
                            touchSwiped = true;
                            if (listener != null) {
                                listener.onTouchSwipe(Math.round(totalDx), Math.round(totalDy));
                            }
                        }
                    }
                }
            }
        } else if (touchActive) {
            if (btnHeld) {
                if (touchScrolling) {
                    touchScrolling = false;
                    if (listener != null) listener.onTouchScrollEnd(0, 0, Math.max(1L, nowMs - touchDownMs), true);
                }
                touchActive = false;
                touchPendingLift = false;
                touchSuppressedByButton = false;
                mainHandler.removeCallbacks(touchLiftConfirmRunnable);
            } else if (!touchPendingLift) {
                touchPendingLift = true;
                touchLiftAtMs = nowMs;
                mainHandler.removeCallbacks(touchLiftConfirmRunnable);
                mainHandler.postDelayed(touchLiftConfirmRunnable, TOUCH_LIFT_DEBOUNCE_MS);
            }
        }
        prevTouched = touched;
    }

    public void startScan(ScanResultsCallback cb) {
        scanUiCallback = cb;
        scanMap.clear();
        if (!hasBlePermissions(appCtx)) {
            if (cb != null) cb.onScanError("缺少蓝牙扫描/连接权限");
            return;
        }
        if (adapter == null || !adapter.isEnabled()) {
            if (cb != null) cb.onScanError("请先开启平板蓝牙");
            return;
        }
        // Seed list with bonded devices first
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    if (d.getAddress() == null) continue;
                    String addr = d.getAddress().toUpperCase(Locale.ROOT);
                    String name = d.getName();
                    scanMap.put(addr, new ScannedDevice(addr, name == null ? "" : name, -120, true, false));
                }
            }
        } catch (Throwable ignored) {}
        emitScanList();

        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) {
            if (cb != null) cb.onScanError("无法获取BLE扫描器");
            return;
        }
        stopScan();
        scanning = true;
        try {
            ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();
            scanner.startScan(null, settings, leScanCallback);
            mainHandler.postDelayed(this::stopScan, 12000L);
        } catch (Throwable t) {
            scanning = false;
            if (cb != null) cb.onScanError("扫描启动失败: " + t.getMessage());
        }
    }

    public void stopScan() {
        if (!scanning) return;
        scanning = false;
        try {
            if (scanner != null) scanner.stopScan(leScanCallback);
        } catch (Throwable ignored) {}
    }

    private final ScanCallback leScanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            if (result == null || result.getDevice() == null) return;
            BluetoothDevice d = result.getDevice();
            String addr = d.getAddress();
            if (addr == null || addr.isEmpty()) return;
            addr = addr.toUpperCase(Locale.ROOT);
            String name = d.getName();
            if ((name == null || name.isEmpty()) && result.getScanRecord() != null) {
                name = result.getScanRecord().getDeviceName();
            }
            boolean matchedSvc = false;
            if (result.getScanRecord() != null && result.getScanRecord().getServiceUuids() != null) {
                for (ParcelUuid pu : result.getScanRecord().getServiceUuids()) {
                    if (pu != null && Cf20Report.SERVICE_UUID.equals(pu.getUuid())) {
                        matchedSvc = true;
                        break;
                    }
                }
            }
            boolean bonded = (d.getBondState() == BluetoothDevice.BOND_BONDED);
            ScannedDevice prev = scanMap.get(addr);
            String finalName = (name != null && !name.isEmpty()) ? name : (prev != null ? prev.name : "");
            boolean finalMatch = matchedSvc || (prev != null && prev.matchedService);
            scanMap.put(addr, new ScannedDevice(addr, finalName, result.getRssi(), bonded, finalMatch));
            mainHandler.post(Cf20BleDriver.this::emitScanList);
        }
    };

    private void emitScanList() {
        if (scanUiCallback == null) return;
        List<ScannedDevice> list = new ArrayList<>(scanMap.values());
        Collections.sort(list, Comparator
            .comparing((ScannedDevice s) -> !s.isLikelyCf20())
            .thenComparing(s -> !s.bonded)
            .thenComparingInt(s -> -s.rssi));
        scanUiCallback.onDevicesUpdated(list);
    }

    public static String shortMac(String mac) {
        if (mac == null || mac.length() < 5) return mac == null ? "" : mac;
        return mac.substring(mac.length() - 5);
    }
}
