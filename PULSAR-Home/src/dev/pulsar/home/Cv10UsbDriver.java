package dev.pulsar.home;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.hardware.usb.UsbRequest;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Unified USB Host driver for:
 * 1) Huawei VR Glass CV10 (12d1:107e): 3DoF 60-byte HID + 90Hz PC Mode Feature Report (04 02 0e 01).
 * 2) Par-CG012 6DoF Kit (12d1:3a09): UVC 1.10 640x481 stereo A/B stream + 128-byte HID IMU.
 * 3) Phone/tablet IMU fallback for preview testing without glasses attached.
 */
public final class Cv10UsbDriver implements SensorEventListener {
    private static final String TAG = "PulsarHomeUSB";
    public static final int VID_HUAWEI   = 0x12d1;
    public static final int PID_CV10     = 0x107e;
    public static final int PID_KIT_6DOF = 0x3a09;

    // Verified from .82 R bbd84 / bc334 and PULSAR Inputs.java
    private static final float ACC_SCALE  = 0.000244f * 9.8f;
    private static final float GYRO_SCALE = (float) (0.07 * Math.PI / 180.0);
    private static final int FRAME_BYTES  = 1280 * 481; // 615680 bytes

    private final Context ctx;
    private final UsbManager usbManager;
    private final SensorManager sensorManager;

    private volatile boolean running;
    private Thread cv10Thread;
    private Thread kitHidThread;
    private Thread kitUvcThread;
    private boolean phoneImuActive;
    private volatile boolean externalDisplayAttached;
    private volatile boolean cv10ImuEverReceived;
    private final float[] lastAcc = {0, 9.8f, 0};

    private volatile String status = "未检测到眼镜（正视前方待机）";

    public Cv10UsbDriver(Context context) {
        this.ctx = context.getApplicationContext();
        this.usbManager = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        this.sensorManager = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
    }

    public String getStatus() { return status; }

    public UsbDevice findDevice(int pid) {
        if (usbManager == null) return null;
        for (UsbDevice d : usbManager.getDeviceList().values()) {
            if (d.getVendorId() == VID_HUAWEI && d.getProductId() == pid) return d;
        }
        return null;
    }

    /**
     * Send exact HID Feature Report extracted from PC Hmd.dll::setPCMode (0x1cb0):
     * [0x04, 0x02, 0x0e, 0x01, 0x00, ...] via SET_REPORT (wValue = 0x0304) to switch CV10 to 90Hz.
     */
    public String enableCv10PcMode90Hz() {
        return setCv10RefreshMode(true);
    }

    public synchronized String setCv10RefreshMode(boolean hz90) {
        UsbDevice dev = findDevice(PID_CV10);
        if (dev == null) return "未检测到 CV10 眼镜 (12d1:107e)";
        if (!usbManager.hasPermission(dev)) return "请先授予 CV10 USB 访问权限";
        // Stop active HID reader FIRST so claiming HID interface never collides with live UsbRequest!
        boolean wasRunning = running;
        stopTracking();
        String result;
        UsbDeviceConnection conn = usbManager.openDevice(dev);
        if (conn == null) {
            DebugLogger.log("USB", "openDevice CV10 failed");
            result = "打开 CV10 USB 连接失败";
        } else {
            try {
                UsbInterface hidIf = findHidInterface(dev);
                if (hidIf == null) {
                    result = "未找到 CV10 HID 接口";
                } else if (!conn.claimInterface(hidIf, true)) {
                    result = "接管 CV10 HID 接口失败";
                } else {
                    try {
                        byte[] report = new byte[64];
                        report[0] = 0x04;
                        report[1] = 0x02;
                        report[2] = 0x0e;
                        report[3] = (byte) (hz90 ? 0x01 : 0x00);
                        int rc = conn.controlTransfer(0x21, 0x09, 0x0304, hidIf.getId(), report, report.length, 1500);
                        if (rc < 0) {
                            // Fallback 20-byte feature report length used by some CV10 firmware revisions
                            rc = conn.controlTransfer(0x21, 0x09, 0x0304, hidIf.getId(), report, 20, 1500);
                        }
                        Log.i(TAG, "CV10 setPCMode " + (hz90 ? "90Hz" : "70Hz") + " rc=" + rc);
                        DebugLogger.logf("USB", "CV10 setRefreshMode(%s) if=%d rc=%d", hz90 ? "90Hz" : "70Hz", hidIf.getId(), rc);
                        result = rc >= 0 ? ("已发送 " + (hz90 ? "90Hz" : "70Hz") + " 模式指令 (rc=" + rc + ")")
                                         : ("切屏指令返回错误 rc=" + rc);
                    } finally {
                        conn.releaseInterface(hidIf);
                    }
                }
            } finally {
                conn.close();
            }
        }
        // Automatically resume CV10 3DoF HID tracking after refresh-mode switch settles
        if (wasRunning || externalDisplayAttached) {
            new Thread(() -> {
                try { Thread.sleep(550); } catch (InterruptedException ignored) {}
                ensureTrackingAlive();
            }, "Cv10ResumeAfterHz").start();
        }
        return result;
    }

    public synchronized void setExternalDisplayAttached(boolean attached) {
        if (this.externalDisplayAttached == attached) return;
        this.externalDisplayAttached = attached;
        DebugLogger.log("USB", "externalDisplayAttached=" + attached);
        if (attached && isCv10HidAlive()) return;
        startTracking(false);
    }

    public synchronized boolean isCv10HidAlive() {
        return running && cv10Thread != null && cv10Thread.isAlive();
    }

    /** Starts 3DoF tracking ONLY if not already running & healthy (avoids resetting IMU on Activity resume/dialogs). */
    public synchronized void ensureTrackingAlive() {
        if (running) {
            if (cv10Thread != null && cv10Thread.isAlive()) return;
            if (kitHidThread != null && kitHidThread.isAlive()) return;
            UsbDevice cv10 = findDevice(PID_CV10);
            if (!externalDisplayAttached && phoneImuActive && (cv10 == null || !usbManager.hasPermission(cv10))) {
                return;
            }
        }
        startTracking(false);
    }

    public synchronized void startTracking(boolean enable6Dof) {
        stopTracking();
        running = true;

        UsbDevice kit = findDevice(PID_KIT_6DOF);
        UsbDevice cv10 = findDevice(PID_CV10);

        if (enable6Dof && kit != null && usbManager.hasPermission(kit)) {
            startKit6Dof(kit);
            status = "6DoF 套件已连接 (12d1:3a09)";
            return;
        }
        if (cv10 != null && usbManager.hasPermission(cv10)) {
            startCv10Hid3Dof(cv10);
            status = "CV10 3DoF USB HID 追踪中";
            return;
        }
        if (externalDisplayAttached) {
            // Never drive HMD view from flat tablet/phone accelerometer when CV10 glasses are connected!
            if (!cv10ImuEverReceived) {
                VrEngineNative.resetImuToForward();
            }
            status = (cv10 != null)
                ? "CV10 外屏已连接（正视前方 · 点「授权 CV10 USB」开启 3DoF 或启动 PULSAR 6DoF）"
                : "外屏已连接（正视前方 · 等待 PULSAR 6DoF）";
            return;
        }
        startPhoneFallbackImu();
        status = "手机陀螺仪预览模式（接上眼镜自动切换）";
    }

    private volatile RuntimeException releaseError;
    synchronized void releaseForXr() throws InterruptedException {
        externalDisplayAttached=false;
        running=false;
        stopPhoneFallbackImu();
        for(Thread t:new Thread[]{cv10Thread,kitHidThread,kitUvcThread})if(t!=null)t.join();
        cv10Thread=kitHidThread=kitUvcThread=null;
        if(releaseError!=null)throw releaseError;
    }
    public synchronized void stopTracking() {
        running = false;
        stopPhoneFallbackImu();
        joinQuietly(cv10Thread);  cv10Thread = null;
        joinQuietly(kitHidThread); kitHidThread = null;
        joinQuietly(kitUvcThread); kitUvcThread = null;
    }

    private void startCv10Hid3Dof(UsbDevice initialDev) {
        cv10Thread = new Thread(() -> {
            UsbDevice dev = initialDev;
            while (running) {
                if (dev == null || !usbManager.hasPermission(dev)) {
                    dev = findDevice(PID_CV10);
                    if (dev == null || !usbManager.hasPermission(dev)) {
                        status = "等待 CV10 USB 3DoF 恢复...";
                        try { Thread.sleep(500); } catch (InterruptedException ie) { break; }
                        continue;
                    }
                }
                UsbDeviceConnection conn = usbManager.openDevice(dev);
                if (conn == null) {
                    status = "重连 CV10 USB 中...";
                    dev = null;
                    try { Thread.sleep(450); } catch (InterruptedException ie) { break; }
                    continue;
                }
                // Find CV10 HID sensor interface containing Interrupt IN ep 0x84 (Interface 3, maxPkt >= 60)
                UsbInterface hidIf = null;
                UsbEndpoint epIn = null;
                for (int i = 0; i < dev.getInterfaceCount(); i++) {
                    UsbInterface f = dev.getInterface(i);
                    if (f.getInterfaceClass() != UsbConstants.USB_CLASS_HID) continue;
                    for (int j = 0; j < f.getEndpointCount(); j++) {
                        UsbEndpoint e = f.getEndpoint(j);
                        if (e.getType() == UsbConstants.USB_ENDPOINT_XFER_INT
                                && e.getAddress() == 0x84
                                && e.getMaxPacketSize() >= 60) {
                            hidIf = f;
                            epIn = e;
                            break;
                        }
                    }
                    if (hidIf != null) break;
                }
                if (hidIf == null) {
                    hidIf = findHidInterface(dev);
                    epIn = hidIf != null ? findInterruptIn(hidIf) : null;
                }
                if (hidIf == null || epIn == null || !conn.claimInterface(hidIf, true)) {
                    conn.close();
                    dev = null;
                    try { Thread.sleep(450); } catch (InterruptedException ie) { break; }
                    continue;
                }
                // This claim starts a new USB connection. A previous disconnect is
                // already logged and cannot describe this connection's release.
                releaseError = null;
                final int RING = 4;
                UsbRequest[] reqs = new UsbRequest[RING];
                ByteBuffer[] bufs = new ByteBuffer[RING];
                int pktCap = Math.max(64, epIn.getMaxPacketSize());
                try {
                    boolean initOk = true;
                    for (int i = 0; i < RING; i++) {
                        reqs[i] = new UsbRequest();
                        if (!reqs[i].initialize(conn, epIn)) {
                            initOk = false;
                            break;
                        }
                        reqs[i].setClientData(i);
                        bufs[i] = ByteBuffer.allocateDirect(pktCap).order(ByteOrder.LITTLE_ENDIAN);
                    }
                    if (!initOk) {
                        status = "CV10 UsbRequest 初始化失败";
                        dev = null;
                        continue;
                    }
                    // Exact Android CV10 IMU enable command verified on Y700:
                    // SET_REPORT Feature Report ID 5 (wValue=0x0305), 5 bytes: [0x05, 0x02, 0x00, 0x00, 0x00]
                    byte[] enableCmd = new byte[]{0x05, 0x02, 0x00, 0x00, 0x00};
                    int startRc = conn.controlTransfer(0x21, 0x09, 0x0305, hidIf.getId(), enableCmd, 5, 500);
                    Log.i(TAG, "CV10 enableImu 0x0305 [05 02 00 00 00] if=" + hidIf.getId() + " rc=" + startRc + " ring=" + RING);
                    DebugLogger.logf("USB", "CV10 enableImu 0x0305 if=%d ep=0x%02x rc=%d ring=%d",
                        hidIf.getId(), epIn.getAddress(), startRc, RING);
                    status = "CV10 3DoF HID 追踪中 (if=" + hidIf.getId() + " rc=" + startRc + ")";

                    byte[] raw = new byte[pktCap];
                    int logged = 0;
                    int timeoutStreak = 0;

                    for (int i = 0; i < RING; i++) {
                        bufs[i].clear();
                        if (!reqs[i].queue(bufs[i])) {
                            initOk = false;
                            break;
                        }
                    }
                    if (!initOk) break;

                    while (running) {
                        UsbRequest done;
                        try {
                            done = conn.requestWait(250);
                        } catch (java.util.concurrent.TimeoutException te) {
                            timeoutStreak++;
                            if (timeoutStreak >= 8) {
                                DebugLogger.log("USB", "CV10 HID 2s idle timeout, re-enabling IMU...");
                                break;
                            }
                            continue;
                        }
                        if (done == null) continue;
                        Object tag = done.getClientData();
                        if (!(tag instanceof Integer)) continue;
                        int idx = (Integer) tag;
                        if (idx < 0 || idx >= RING) continue;
                        timeoutStreak = 0;

                        ByteBuffer b = bufs[idx];
                        int n = b.position();
                        if (n > 0) {
                            b.flip();
                            b.get(raw, 0, n);
                        }
                        // Re-queue URB IMMEDIATELY before JNI processing so the USB ring never starves
                        b.clear();
                        if (!reqs[idx].queue(b)) break;

                        if (n >= 60) {
                            if (logged < 1) {
                                logged++;
                                ByteBuffer le = ByteBuffer.wrap(raw, 0, n).order(ByteOrder.LITTLE_ENDIAN);
                                int tag0 = le.getInt(12);
                                int tag1 = le.getInt(28);
                                int tag2 = raw[44] & 0xff;
                                int magAcc = raw[45] & 0xff;
                                Log.i(TAG, String.format(java.util.Locale.ROOT,
                                    "CV10 HID 9-axis active: len=%d t0=%d t1=%d t2=%d(acc=%d)",
                                    n, tag0, tag1, tag2, magAcc));
                                DebugLogger.logf("USB", "CV10 HID rx len=%d b0=0x%02x t0=%d t1=%d t2=%d(acc=%d)",
                                    n, raw[0] & 0xff, tag0, tag1, tag2, magAcc);
                            }
                            cv10ImuEverReceived = true;
                            VrEngineNative.feedCv10Hid(raw, n);
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "CV10 HID loop ended: " + e.getMessage());
                    DebugLogger.log("USB", "CV10 HID loop ended: " + e.getMessage());
                } finally {
                    try {
                        for (int i = 0; i < RING; i++) {
                            if (reqs[i] != null) {
                                try { reqs[i].cancel(); } catch (Throwable ignored) {}
                                try { reqs[i].close(); } catch (Throwable ignored) {}
                            }
                        }
                        if(!conn.releaseInterface(hidIf))throw new IllegalStateException("CV10 USB 释放失败");
                    }catch(RuntimeException e){releaseError=e;Log.e(TAG,"CV10 release",e);}
                    finally{
                        try{conn.close();}
                        catch(RuntimeException e){releaseError=e;Log.e(TAG,"CV10 close",e);}
                    }
                }
                dev = null;
                if (running) {
                    try { Thread.sleep(450); } catch (InterruptedException ie) { break; }
                }
            }
        }, "Cv10Hid3Dof");
        cv10Thread.start();
    }

    private void startKit6Dof(UsbDevice kit) {
        // HID IMU thread (interface 2, ep 0x89)
        kitHidThread = new Thread(() -> {
            if (kit.getInterfaceCount() < 3) return;
            UsbInterface hidIf = kit.getInterface(2);
            UsbEndpoint epIn = findInterruptIn(hidIf);
            if (epIn == null) return;
            UsbDeviceConnection conn = usbManager.openDevice(kit);
            if (conn == null || !conn.claimInterface(hidIf, true)) {
                if (conn != null) conn.close();
                return;
            }
            byte[] raw = new byte[128];
            long lastNs = 0;
            try {
                while (running) {
                    int n = conn.bulkTransfer(epIn, raw, raw.length, 300);
                    if (n < 34) continue;
                    if (raw[0x14] != 0 || raw[0x1b] != 1) continue;
                    ByteBuffer be = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN);
                    long ns = be.getLong(0x0c);
                    if (ns <= lastNs) continue;
                    lastNs = ns;
                    // Original .82 axis remap: (-Y, X, Z)
                    float ax = -be.getShort(0x17) * ACC_SCALE;
                    float ay =  be.getShort(0x15) * ACC_SCALE;
                    float az =  be.getShort(0x19) * ACC_SCALE;
                    float gx = -be.getShort(0x1e) * GYRO_SCALE;
                    float gy =  be.getShort(0x1c) * GYRO_SCALE;
                    float gz =  be.getShort(0x20) * GYRO_SCALE;
                    // Feed both 3DoF smooth fallback and 6DoF SLAM
                    VrEngineNative.feedImu(ns, ax, ay, az, gx, gy, gz);
                    VrEngineNative.push6DofImu(ns, ns * 1e-9, ax, ay, az, gx, gy, gz);
                }
            } finally {
                conn.releaseInterface(hidIf);
                conn.close();
            }
        }, "Kit6DofHid");
        kitHidThread.start();

        // UVC 1.10 Stereo A/B thread (interface 1, Bulk IN 0x81, 8 async requests)
        kitUvcThread = new Thread(() -> {
            if (kit.getInterfaceCount() < 2) return;
            UsbInterface vs = kit.getInterface(1);
            UsbEndpoint ep = vs.getEndpointCount() > 0 ? vs.getEndpoint(0) : null;
            if (ep == null) return;
            UsbDeviceConnection conn = usbManager.openDevice(kit);
            if (conn == null || !conn.claimInterface(vs, true)) {
                if (conn != null) conn.close();
                return;
            }
            UsbRequest[] reqs = new UsbRequest[8];
            try {
                byte[] probe = new byte[34];
                ByteBuffer pb = ByteBuffer.wrap(probe).order(ByteOrder.LITTLE_ENDIAN);
                pb.putShort((short) 1).put((byte) 1).put((byte) 1).putInt(222222);
                conn.controlTransfer(0x21, 1, 1 << 8, 1, probe, probe.length, 1500);
                conn.controlTransfer(0xa1, 129, 1 << 8, 1, probe, probe.length, 1500);
                int payload = pb.getInt(22);
                if (payload < 64 || payload > FRAME_BYTES + 255) payload = 32768;
                conn.controlTransfer(0x21, 1, 2 << 8, 1, probe, probe.length, 1500);

                for (int i = 0; i < reqs.length; i++) {
                    reqs[i] = new UsbRequest();
                    ByteBuffer bb = ByteBuffer.allocateDirect(payload);
                    reqs[i].setClientData(bb);
                    if (reqs[i].initialize(conn, ep)) reqs[i].queue(bb);
                }
                byte[] pkt = new byte[payload];
                byte[] frame = new byte[FRAME_BYTES];
                byte[] left = new byte[640 * 480];
                byte[] right = new byte[640 * 480];
                boolean synced = false;
                int used = 0, part = 0, flags = 0;
                while (running) {
                    UsbRequest done = conn.requestWait(500);
                    if (done == null) continue;
                    ByteBuffer dst = (ByteBuffer) done.getClientData();
                    int n = dst.position();
                    dst.flip(); dst.get(pkt, 0, n); dst.clear();
                    done.queue(dst);
                    if (!synced) {
                        if (n >= 12 && pkt[0] == 12 && ((pkt[1] & 255) == 14 || (pkt[1] & 255) == 15)) {
                            synced = true;
                        }
                        continue;
                    }
                    int off = 0;
                    if (n == 0 && part == 0) continue;
                    if (part == 0) {
                        if (n < 2) { used = 0; continue; }
                        off = pkt[0] & 255;
                        flags = pkt[1] & 255;
                        if (off < 2 || off > n || (flags & 64) != 0) { used = 0; continue; }
                    }
                    int copy = n - off;
                    if (used + copy <= frame.length) {
                        System.arraycopy(pkt, off, frame, used, copy);
                        used += copy;
                    } else {
                        used = 0; part = 0; continue;
                    }
                    part += n;
                    if (n < payload || part >= payload) {
                        part = 0;
                        if ((flags & 2) != 0) {
                            if (used == frame.length) {
                                int meta = 1280 * 480;
                                ByteBuffer le = ByteBuffer.wrap(frame, meta, 1280).order(ByteOrder.LITTLE_ENDIAN);
                                long timeNs = le.getLong(0);
                                int expUs = le.getShort(0x16) & 0xffff;
                                int abFlag = frame[meta + 0x1c] & 0xff;
                                if (abFlag == 0) {
                                    // Deinterleave 1280x480 into Left(640x480) + Right(640x480)
                                    for (int r = 0; r < 480; r++) {
                                        System.arraycopy(frame, r * 1280, left, r * 640, 640);
                                        System.arraycopy(frame, r * 1280 + 640, right, r * 640, 640);
                                    }
                                    VrEngineNative.push6DofStereo(timeNs, expUs, left, right);
                                }
                            }
                            used = 0;
                        }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Kit UVC stopped: " + e.getMessage());
            } finally {
                for (UsbRequest r : reqs) if (r != null) { r.cancel(); r.close(); }
                conn.releaseInterface(vs);
                conn.close();
            }
        }, "Kit6DofUvc");
        kitUvcThread.start();
    }

    private void startPhoneFallbackImu() {
        if (sensorManager == null || phoneImuActive) return;
        Sensor acc = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        Sensor gyr = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        if (acc != null) sensorManager.registerListener(this, acc, SensorManager.SENSOR_DELAY_GAME);
        if (gyr != null) sensorManager.registerListener(this, gyr, SensorManager.SENSOR_DELAY_GAME);
        phoneImuActive = true;
    }

    private void stopPhoneFallbackImu() {
        if (sensorManager != null && phoneImuActive) {
            sensorManager.unregisterListener(this);
            phoneImuActive = false;
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.sensor.getType() == Sensor.TYPE_ACCELEROMETER) {
            lastAcc[0] = event.values[0];
            lastAcc[1] = event.values[1];
            lastAcc[2] = event.values[2];
        } else if (event.sensor.getType() == Sensor.TYPE_GYROSCOPE) {
            VrEngineNative.feedImu(event.timestamp,
                lastAcc[0], lastAcc[1], lastAcc[2],
                event.values[0], event.values[1], event.values[2]);
        }
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    private static UsbInterface findHidInterface(UsbDevice dev) {
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface iface = dev.getInterface(i);
            if (iface.getInterfaceClass() == UsbConstants.USB_CLASS_HID) return iface;
        }
        return null;
    }

    private static java.util.ArrayList<UsbInterface> findAllHidInterfaces(UsbDevice dev) {
        java.util.ArrayList<UsbInterface> list = new java.util.ArrayList<>();
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface iface = dev.getInterface(i);
            if (iface.getInterfaceClass() == UsbConstants.USB_CLASS_HID) list.add(iface);
        }
        return list;
    }

    private static UsbEndpoint findInterruptIn(UsbInterface iface) {
        for (int i = 0; i < iface.getEndpointCount(); i++) {
            UsbEndpoint ep = iface.getEndpoint(i);
            if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_INT &&
                ep.getDirection() == UsbConstants.USB_DIR_IN) return ep;
        }
        return null;
    }

    private static void joinQuietly(Thread t) {
        if (t == null) return;
        try { t.join(500); } catch (InterruptedException ignored) {}
    }
}
