package dev.pulsar.home;

import java.util.UUID;

/**
 * Pure Java parser for the official Huawei CF20 BLE 3DoF controller 20-byte input report.
 * Zero android.* imports so it can be unit-tested directly on the host JDK.
 */
public final class Cf20Report {
    public static final UUID SERVICE_UUID        = UUID.fromString("622f5b2a-60da-4484-929a-69e3a9140258");
    public static final UUID INPUT_NOTIFY_UUID   = UUID.fromString("ffb4a651-c224-420b-a134-13d3aba313fb");
    public static final UUID CONTROL_WRITE_UUID  = UUID.fromString("233827e4-09cc-45a4-a59b-4d024138cbbe");
    public static final UUID CONTROL_NOTIFY_UUID = UUID.fromString("233827e5-09cc-45a4-a59b-4d024138cbbe");
    public static final UUID CCCD_UUID           = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    public static final int REPORT_MIN_LEN = 18;

    public static final int BTN_TRIGGER     = 0x01;
    public static final int BTN_CONFIRM     = 0x02;
    public static final int BTN_VOLUME_DOWN = 0x04;
    public static final int BTN_VOLUME_UP   = 0x08;
    public static final int BTN_HOME        = 0x10;
    public static final int BTN_BACK        = 0x20;

    public final int buttons;
    public final float qx;
    public final float qy;
    public final float qz;
    public final float qw;
    public final boolean orientationValid;
    public final float accelX;
    public final float accelY;
    public final float accelZ;
    public final float gyroX;
    public final float gyroY;
    public final float gyroZ;
    public final boolean stillnessDone;
    public final boolean figureEightDone;
    public final int touchX;
    public final int touchY;
    public final boolean touched;
    public final int battery;

    private Cf20Report(int buttons,
                       float qx, float qy, float qz, float qw, boolean orientationValid,
                       float accelX, float accelY, float accelZ,
                       float gyroX, float gyroY, float gyroZ,
                       boolean stillnessDone, boolean figureEightDone,
                       int touchX, int touchY, boolean touched, int battery) {
        this.buttons = buttons;
        this.qx = qx;
        this.qy = qy;
        this.qz = qz;
        this.qw = qw;
        this.orientationValid = orientationValid;
        this.accelX = accelX;
        this.accelY = accelY;
        this.accelZ = accelZ;
        this.gyroX = gyroX;
        this.gyroY = gyroY;
        this.gyroZ = gyroZ;
        this.stillnessDone = stillnessDone;
        this.figureEightDone = figureEightDone;
        this.touchX = touchX;
        this.touchY = touchY;
        this.touched = touched;
        this.battery = battery;
    }

    public static Cf20Report parse(byte[] raw) {
        if (raw == null || raw.length < REPORT_MIN_LEN) {
            return null;
        }
        int buttons = raw[0] & 0xFF;

        float qx =  readS16Be(raw, 1) / 32767.0f;
        float qy = -readS16Be(raw, 3) / 32767.0f;
        float qw = -readS16Be(raw, 5) / 32767.0f;
        float qz =  readS16Be(raw, 7) / 32767.0f;
        float norm2 = qx * qx + qy * qy + qz * qz + qw * qw;
        boolean valid = (norm2 >= 0.81f && norm2 <= 1.21f);

        float ax = raw[9]  * 16.0f / 127.0f;
        float ay = raw[10] * 16.0f / 127.0f;
        float az = raw[11] * 16.0f / 127.0f;

        float gx = raw[12] * 2000.0f / 127.0f;
        float gy = raw[13] * 2000.0f / 127.0f;
        float gz = raw[14] * 2000.0f / 127.0f;
        boolean stillnessDone = (raw[12] & 1) != 0;
        boolean figureEightDone = (raw[14] & 1) != 0;

        int tx = raw[15] & 0xFF;
        int ty = raw[16] & 0xFF;
        boolean touched = (tx != 0 || ty != 0);

        int bat = raw[17] & 0xFF;
        if (bat > 100) bat = 100;

        return new Cf20Report(buttons, qx, qy, qz, qw, valid,
                              ax, ay, az, gx, gy, gz,
                              stillnessDone, figureEightDone,
                              tx, ty, touched, bat);
    }

    public boolean isPressed(int mask) {
        return (buttons & mask) != 0;
    }

    private static int readS16Be(byte[] b, int off) {
        int hi = b[off];       // sign-extended
        int lo = b[off + 1] & 0xFF;
        return (hi << 8) | lo;
    }
}
