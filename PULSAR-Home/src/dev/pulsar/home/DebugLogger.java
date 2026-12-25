package dev.pulsar.home;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Off-by-default diagnostic logger for PULSAR-Home.
 * Writes timestamped logs and full hardware/logcat snapshots under:
 *   /sdcard/Android/data/dev.pulsar.home/files/debug_logs/
 * so issues can be inspected directly via `adb pull` without root.
 */
public final class DebugLogger {
    private static final String TAG = "PulsarDebug";
    private static final long MAX_FILE_BYTES = 8L * 1024L * 1024L;
    private static final int MAX_LOG_FILES = 6;
    private static final int RING_CAPACITY = 240;

    private static volatile boolean enabled = false;
    private static volatile boolean crashHandlerInstalled = false;
    private static File logDir;
    private static File currentFile;
    private static File latestFile;
    private static BufferedWriter writer;
    private static BufferedWriter latestWriter;
    private static long bytesWritten;
    private static int markerSeq;

    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PulsarDebugIO");
        t.setDaemon(true);
        return t;
    });
    private static final ArrayDeque<String> RING = new ArrayDeque<>(RING_CAPACITY);
    private static final ThreadLocal<SimpleDateFormat> LINE_FMT =
        ThreadLocal.withInitial(() -> new SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT));
    private static final ThreadLocal<SimpleDateFormat> FILE_FMT =
        ThreadLocal.withInitial(() -> new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT));

    private static String formatNowLine() {
        SimpleDateFormat fmt = LINE_FMT.get();
        return fmt != null ? fmt.format(new Date()) : "";
    }

    private static String formatNowFile() {
        SimpleDateFormat fmt = FILE_FMT.get();
        return fmt != null ? fmt.format(new Date()) : "";
    }

    private DebugLogger() {}

    public static synchronized void init(Context ctx) {
        if (logDir != null) return;
        File ext = ctx.getApplicationContext().getExternalFilesDir("debug_logs");
        if (ext == null) ext = new File(ctx.getApplicationContext().getFilesDir(), "debug_logs");
        if (!ext.exists()) ext.mkdirs();
        logDir = ext;
        latestFile = new File(logDir, "latest.log");
    }

    public static synchronized void installCrashHandler(Context ctx) {
        init(ctx);
        if (crashHandlerInstalled) return;
        crashHandlerInstalled = true;
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                File dir = logDir;
                if (dir != null) {
                    File crashFile = new File(dir, "last_crash.txt");
                    java.io.StringWriter sw = new java.io.StringWriter();
                    throwable.printStackTrace(new java.io.PrintWriter(sw));
                    String body = "Time: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT).format(new Date()) + "\n"
                        + "Device: " + Build.MANUFACTURER + " " + Build.BRAND + " " + Build.MODEL
                        + " (" + Build.DEVICE + ") / Android " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")\n"
                        + "Thread: " + thread.getName() + "\n\n"
                        + sw.toString();
                    try (FileOutputStream fos = new FileOutputStream(crashFile, false)) {
                        fos.write(body.getBytes(StandardCharsets.UTF_8));
                    }
                }
            } catch (Throwable ignored) {}
            if (prev != null) {
                prev.uncaughtException(thread, throwable);
            }
        });
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static String getLogDirPath() {
        return logDir != null ? logDir.getAbsolutePath() : "/sdcard/Android/data/dev.pulsar.home/files/debug_logs";
    }

    public static String getCurrentFileName() {
        return currentFile != null ? currentFile.getName() : "未开启记录";
    }

    public static synchronized void setEnabled(Context ctx, boolean on, String initialState) {
        init(ctx);
        if (enabled == on) return;
        enabled = on;
        if (on) {
            markerSeq = 0;
            IO.execute(() -> openNewSessionFile(ctx.getApplicationContext(), initialState));
        } else {
            appendInternal("DEBUG", "调试日志记录已关闭");
            IO.execute(DebugLogger::closeWriter);
        }
    }

    public static void log(String tag, String msg) {
        if (!enabled) return;
        appendInternal(tag, msg);
    }

    public static void logf(String tag, String fmt, Object... args) {
        if (!enabled) return;
        appendInternal(tag, String.format(Locale.ROOT, fmt, args));
    }

    public static void markAnomaly(Context ctx, String note, String liveState) {
        init(ctx);
        if (!enabled) {
            setEnabled(ctx, true, liveState);
        }
        int id = ++markerSeq;
        String block = "\n================ [USER ANOMALY MARKER #" + id + "] ================\n"
            + "Note: " + (note == null || note.isEmpty() ? "(user tapped mark)" : note) + "\n"
            + (liveState != null ? liveState : "")
            + "\n==================================================================";
        appendInternal("MARKER", block);
        IO.execute(DebugLogger::flushWriter);
    }

    /**
     * Captures a standalone diagnostic snapshot (device info, display modes, USB descriptors,
     * permissions, live VR telemetry, and app-scoped logcat) to debug_logs/snapshot-*.txt.
     */
    public static String captureFullSnapshot(Context ctx, String liveState) {
        init(ctx);
        String ts = formatNowFile();
        File out = new File(logDir, "snapshot-" + ts + ".txt");
        File latestSnap = new File(logDir, "latest_snapshot.txt");
        StringBuilder sb = new StringBuilder(16384);
        sb.append("=== PULSAR-Home Diagnostic Snapshot ===\n");
        sb.append("Time: ").append(ts).append('\n');
        sb.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
          .append(" (").append(Build.DEVICE).append(")\n");
        sb.append("Android: ").append(Build.VERSION.RELEASE).append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("ABIs: ").append(Arrays.toString(Build.SUPPORTED_ABIS)).append('\n');
        sb.append("OverlayPerm: ").append(Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(ctx)).append('\n');
        sb.append("AccessibilityConnected: ").append(VrAccessibilityService.isConnected()).append('\n');
        sb.append("PulsarInstalled: ").append(PulsarPoseClient.isPulsarInstalled(ctx)).append('\n');
        sb.append("DebugLoggingActive: ").append(enabled).append('\n');

        sb.append("\n--- Live VR Service State ---\n");
        sb.append(liveState != null ? liveState : "(unavailable)").append('\n');

        sb.append("\n--- Displays & Supported Modes ---\n");
        try {
            DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
            if (dm != null) {
                for (Display d : dm.getDisplays()) {
                    Display.Mode cur = d.getMode();
                    sb.append(String.format(Locale.ROOT, "Display #%d: name='%s' cur=%dx%d@%.2fHz state=%d\n",
                        d.getDisplayId(), d.getName(), cur.getPhysicalWidth(), cur.getPhysicalHeight(),
                        cur.getRefreshRate(), d.getState()));
                    for (Display.Mode m : d.getSupportedModes()) {
                        sb.append(String.format(Locale.ROOT, "   modeId=%d  %dx%d @ %.2f Hz\n",
                            m.getModeId(), m.getPhysicalWidth(), m.getPhysicalHeight(), m.getRefreshRate()));
                    }
                }
            }
        } catch (Throwable t) {
            sb.append("Display query error: ").append(t).append('\n');
        }

        sb.append("\n--- USB Devices ---\n");
        try {
            UsbManager um = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
            if (um != null) {
                sb.append("Total USB devices: ").append(um.getDeviceList().size()).append('\n');
                for (UsbDevice d : um.getDeviceList().values()) {
                    sb.append(String.format(Locale.ROOT, "USB %04x:%04x id=%d perm=%s product='%s' ifaces=%d\n",
                        d.getVendorId(), d.getProductId(), d.getDeviceId(), um.hasPermission(d),
                        d.getProductName(), d.getInterfaceCount()));
                    for (int i = 0; i < d.getInterfaceCount(); i++) {
                        UsbInterface f = d.getInterface(i);
                        sb.append(String.format(Locale.ROOT, "   if %d/%d class=%d.%d eps=%d\n",
                            f.getId(), f.getAlternateSetting(), f.getInterfaceClass(),
                            f.getInterfaceSubclass(), f.getEndpointCount()));
                        for (int j = 0; j < f.getEndpointCount(); j++) {
                            UsbEndpoint ep = f.getEndpoint(j);
                            sb.append(String.format(Locale.ROOT, "      ep 0x%02x dir=%d type=%d maxPkt=%d\n",
                                ep.getAddress(), ep.getDirection(), ep.getType(), ep.getMaxPacketSize()));
                        }
                    }
                }
            }
        } catch (Throwable t) {
            sb.append("USB query error: ").append(t).append('\n');
        }

        sb.append("\n--- Recent In-Memory Events ---\n");
        synchronized (RING) {
            for (String line : RING) sb.append(line).append('\n');
        }

        sb.append("\n--- App Logcat Tail (last 350 lines) ---\n");
        try {
            Process p = new ProcessBuilder(
                "logcat", "-d", "-t", "350", "-v", "time",
                "PulsarHome:V", "PulsarHostSvc:V", "PulsarHomeUSB:V", "PulsarUsb:V", "PulsarPoseClient:V",
                "PulsarCinema:V", "PulsarPcDesk:V", "PulsarAcc:V", "PulsarDebug:V",
                "Pulsar:V", "AndroidRuntime:E", "*:S"
            ).redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String l;
                while ((l = br.readLine()) != null) sb.append(l).append('\n');
            }
            p.waitFor();
        } catch (Throwable t) {
            sb.append("logcat capture error: ").append(t).append('\n');
        }

        String text = sb.toString();
        writeStringFile(out, text);
        writeStringFile(latestSnap, text);
        pruneOldFiles();
        if (enabled) appendInternal("SNAPSHOT", "已导出诊断快照: " + out.getName());
        return out.getAbsolutePath();
    }

    public static String readTail(int maxLines) {
        synchronized (RING) {
            if (RING.isEmpty()) {
                return enabled
                    ? "(已开启记录，等待事件...)"
                    : "(调试日志默认关闭；打开上方开关后开始记录，或点击「抓取诊断快照」)";
            }
            StringBuilder sb = new StringBuilder();
            int skip = Math.max(0, RING.size() - maxLines);
            int idx = 0;
            for (String line : RING) {
                if (idx++ >= skip) sb.append(line).append('\n');
            }
            return sb.toString();
        }
    }

    public static String listLogFilesSummary() {
        if (logDir == null || !logDir.exists()) return "目录尚未创建";
        File[] files = logDir.listFiles();
        if (files == null || files.length == 0) return "暂无日志文件";
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(files.length, 8); i++) {
            File f = files[i];
            sb.append(String.format(Locale.ROOT, "• %s (%.1f KB)\n", f.getName(), f.length() / 1024.0));
        }
        return sb.toString().trim();
    }

    public static void clearLogs(Context ctx) {
        init(ctx);
        synchronized (RING) { RING.clear(); }
        IO.execute(() -> {
            closeWriter();
            File[] files = logDir.listFiles();
            if (files != null) {
                for (File f : files) f.delete();
            }
            currentFile = null;
            bytesWritten = 0;
            if (enabled) openNewSessionFile(ctx.getApplicationContext(), "日志已清空并重新开启新会话");
        });
    }

    private static void appendInternal(String tag, String msg) {
        String line = formatNowLine() + " [" + tag + "] " + msg;
        Log.d(TAG, line);
        synchronized (RING) {
            if (RING.size() >= RING_CAPACITY) RING.removeFirst();
            RING.addLast(line);
        }
        IO.execute(() -> writeLine(line));
    }

    private static void openNewSessionFile(Context ctx, String initialState) {
        closeWriter();
        if (logDir == null) return;
        pruneOldFiles();
        String ts = formatNowFile();
        currentFile = new File(logDir, "session-" + ts + ".log");
        bytesWritten = 0;
        try {
            writer = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(currentFile, true), StandardCharsets.UTF_8));
            String header = "=== PULSAR-Home Debug Session " + ts + " ===\n"
                + "Device: " + Build.MANUFACTURER + " " + Build.MODEL + " / Android " + Build.VERSION.RELEASE + "\n"
                + "ADB pull path: " + logDir.getAbsolutePath() + "\n"
                + (initialState != null ? (initialState + "\n") : "")
                + "=================================================\n";
            writer.write(header);
            writer.flush();
            bytesWritten += header.length();
            if (latestFile != null) {
                latestWriter = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(latestFile, false), StandardCharsets.UTF_8));
                latestWriter.write(header);
                latestWriter.flush();
            }
        } catch (Throwable t) {
            Log.e(TAG, "openNewSessionFile failed", t);
        }
    }

    private static void writeLine(String line) {
        if (writer == null) return;
        if (bytesWritten >= MAX_FILE_BYTES) {
            try {
                writer.write("--- MAX FILE SIZE (8MB) REACHED, STOPPING FILE APPEND ---\n");
                writer.flush();
            } catch (Throwable ignored) {}
            closeWriter();
            return;
        }
        try {
            writer.write(line);
            writer.write('\n');
            writer.flush();
            bytesWritten += line.length() + 1;
            if (latestWriter != null) {
                latestWriter.write(line);
                latestWriter.write('\n');
                latestWriter.flush();
            }
        } catch (Throwable ignored) {}
    }

    private static void flushWriter() {
        try { if (writer != null) writer.flush(); } catch (Throwable ignored) {}
        try { if (latestWriter != null) latestWriter.flush(); } catch (Throwable ignored) {}
    }

    private static void closeWriter() {
        if (writer != null) {
            try { writer.flush(); writer.close(); } catch (Throwable ignored) {}
            writer = null;
        }
        if (latestWriter != null) {
            try { latestWriter.flush(); latestWriter.close(); } catch (Throwable ignored) {}
            latestWriter = null;
        }
    }

    private static void writeStringFile(File file, String content) {
        try (FileOutputStream fos = new FileOutputStream(file, false)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {}
    }

    private static void pruneOldFiles() {
        if (logDir == null) return;
        File[] files = logDir.listFiles((dir, name) -> name.startsWith("session-") || name.startsWith("snapshot-"));
        if (files == null || files.length <= MAX_LOG_FILES) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        for (int i = 0; i < files.length - MAX_LOG_FILES; i++) {
            files[i].delete();
        }
    }
}
