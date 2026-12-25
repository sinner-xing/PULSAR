package dev.pulsar.home;

import android.os.Build;

import java.util.Locale;

/**
 * Device-specific compatibility helpers (e.g., Huawei DP auto-output workaround guidance).
 */
public final class DeviceCompat {
    private DeviceCompat() {}

    /**
     * Returns true when running on a Huawei or Honor device (EMUI / HarmonyOS / MagicOS).
     */
    public static boolean isHuaweiDevice() {
        return isHuaweiDevice(Build.MANUFACTURER, Build.BRAND);
    }

    static boolean isHuaweiDevice(String manufacturer, String brand) {
        return isHuaweiOrHonor(manufacturer) || isHuaweiOrHonor(brand);
    }

    private static boolean isHuaweiOrHonor(String value) {
        if (value == null) return false;
        String upper = value.trim().toUpperCase(Locale.ROOT);
        return upper.contains("HUAWEI") || upper.contains("HONOR");
    }

    public static String deviceLabel() {
        String m = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        String model = Build.MODEL == null ? "" : Build.MODEL.trim();
        if (m.isEmpty()) return model;
        if (model.isEmpty()) return m;
        if (model.toUpperCase(Locale.ROOT).startsWith(m.toUpperCase(Locale.ROOT))) {
            return model;
        }
        return m + " " + model;
    }
}
