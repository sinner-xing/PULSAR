package dev.pulsar.home;

import android.util.Log;
import android.view.Surface;

/**
 * JNI bridge for libmpv (via libpulsar_mpv.so dynamic loader).
 * Safely degrades to unavailable when libmpv.so is not bundled.
 */
public final class MpvNative {
    private static final String TAG = "PulsarMpv";

    public static final int EVENT_START_FILE       = 6;
    public static final int EVENT_END_FILE         = 7;
    public static final int EVENT_FILE_LOADED      = 8;
    public static final int EVENT_VIDEO_RECONFIG   = 17;
    public static final int EVENT_PLAYBACK_RESTART = 21;

    public static final int END_REASON_EOF      = 0;
    public static final int END_REASON_STOP     = 2;
    public static final int END_REASON_QUIT     = 3;
    public static final int END_REASON_ERROR    = 4;
    public static final int END_REASON_REDIRECT = 5;

    public interface EventCallback {
        void onMpvEvent(int eventId, int arg1, int arg2);
    }

    private static volatile boolean loadAttempted = false;
    private static volatile boolean available = false;

    public static boolean isAvailable() {
        if (!loadAttempted) {
            synchronized (MpvNative.class) {
                if (!loadAttempted) {
                    loadAttempted = true;
                    try {
                        // Load dependency chain so linker finds all symbols cleanly on Android 9-16
                        String[] chain = {
                            "c++_shared", "avutil", "swresample", "swscale",
                            "avcodec", "avformat", "avfilter", "avdevice", "mpv", "pulsar_mpv"
                        };
                        for (String lib : chain) {
                            try { System.loadLibrary(lib); } catch (Throwable ignored) {}
                        }
                        available = nativeIsAvailable();
                        Log.i(TAG, "libmpv available=" + available);
                    } catch (Throwable t) {
                        Log.w(TAG, "libmpv unavailable: " + t.getMessage());
                        available = false;
                    }
                }
            }
        }
        return available;
    }

    public static long create(Surface surface, EventCallback cb) {
        if (!isAvailable()) return 0L;
        return nativeCreate(surface, cb);
    }

    public static void destroy(long handle) {
        if (handle != 0L) nativeDestroy(handle);
    }

    public static int command(long handle, String... args) {
        return handle == 0L ? -1 : nativeCommand(handle, args);
    }

    public static int setString(long handle, String prop, String val) {
        return handle == 0L ? -1 : nativeSetPropertyString(handle, prop, val);
    }

    public static int setDouble(long handle, String prop, double val) {
        return handle == 0L ? -1 : nativeSetPropertyDouble(handle, prop, val);
    }

    public static int setFlag(long handle, String prop, boolean val) {
        return handle == 0L ? -1 : nativeSetPropertyFlag(handle, prop, val);
    }

    public static String getString(long handle, String prop) {
        return handle == 0L ? null : nativeGetPropertyString(handle, prop);
    }

    public static double getDouble(long handle, String prop, double fallback) {
        return handle == 0L ? fallback : nativeGetPropertyDouble(handle, prop, fallback);
    }

    public static long getLong(long handle, String prop, long fallback) {
        return handle == 0L ? fallback : nativeGetPropertyLong(handle, prop, fallback);
    }

    public static boolean getFlag(long handle, String prop, boolean fallback) {
        return handle == 0L ? fallback : nativeGetPropertyFlag(handle, prop, fallback);
    }

    private static native boolean nativeIsAvailable();
    private static native long nativeCreate(Surface surface, EventCallback callback);
    private static native void nativeDestroy(long handle);
    private static native int nativeCommand(long handle, String[] args);
    private static native int nativeSetPropertyString(long handle, String name, String val);
    private static native int nativeSetPropertyDouble(long handle, String name, double val);
    private static native int nativeSetPropertyFlag(long handle, String name, boolean val);
    private static native String nativeGetPropertyString(long handle, String name);
    private static native double nativeGetPropertyDouble(long handle, String name, double fallback);
    private static native long nativeGetPropertyLong(long handle, String name, long fallback);
    private static native boolean nativeGetPropertyFlag(long handle, String name, boolean fallback);
}
