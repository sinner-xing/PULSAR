package dev.pulsar.home;

import android.content.Context;
import android.net.Uri;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Compliant user-supplied .82 runtime extractor.
 * Verifies the user's own HVR SDK Server 3.5.0.82 APK SHA-256 and extracts
 * assets/arm64-v8a/*.so into private app storage so no proprietary binaries are bundled.
 */
public final class Runtime82Importer {
    public static final String EXPECTED_SHA256 =
        "e0af366239d1c9c8ad384651a3173dfdfccac9ba221768f4db6c5349101d1444";

    private static final Set<String> REQUIRED_LIBS = new HashSet<>(Arrays.asList(
        "libarvr_slam.so",
        "libVR6Dof.so",
        "libctrl3dof.so",
        "libc++_shared.so",
        "libhcl.so",
        "libhiai.so",
        "libhiai_ir.so",
        "libhiai_hcl_model_runtime.so"
    ));

    public static File getRuntimeDir(Context ctx) {
        return new File(ctx.getFilesDir(), "runtime82");
    }

    public static boolean isInstalled(Context ctx) {
        File dir = getRuntimeDir(ctx);
        return new File(dir, "libarvr_slam.so").isFile() && new File(dir, "libc++_shared.so").isFile();
    }

    public static String importFromUri(Context ctx, Uri apkUri) throws Exception {
        // 1. Verify SHA-256 first
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[65536];
        try (InputStream in = ctx.getContentResolver().openInputStream(apkUri)) {
            if (in == null) throw new IOException("无法读取所选文件");
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : md.digest()) hex.append(String.format("%02x", b & 0xff));
        if (!EXPECTED_SHA256.equals(hex.toString())) {
            throw new IOException("APK SHA-256 不匹配 3.5.0.82 原版 (" + hex.substring(0, 12) + ")");
        }

        // 2. Extract assets/arm64-v8a/*.so to private runtime82/
        File dir = getRuntimeDir(ctx);
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("创建运行目录失败");
        int extracted = 0;
        try (InputStream in = ctx.getContentResolver().openInputStream(apkUri);
             ZipInputStream zis = new ZipInputStream(new BufferedInputStream(in))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                String name = e.getName();
                if (name.startsWith("assets/arm64-v8a/")) {
                    String base = name.substring("assets/arm64-v8a/".length());
                    if (REQUIRED_LIBS.contains(base)) {
                        File out = new File(dir, base);
                        try (FileOutputStream fos = new FileOutputStream(out)) {
                            int n;
                            while ((n = zis.read(buf)) > 0) fos.write(buf, 0, n);
                        }
                        out.setReadable(true, true);
                        extracted++;
                    }
                }
            }
        }
        if (extracted < 2) throw new IOException("未找到完整的 arm64-v8a 核心库 (" + extracted + ")");
        return VrEngineNative.load6DofRuntime(dir.getAbsolutePath());
    }

    public static byte[] loadDeviceConfig(Context ctx) throws IOException {
        // Prefer user-calibrated helmet.bin in app external files dir, fallback to bundled sample-mode2.bin
        File ext = ctx.getExternalFilesDir(null);
        if (ext != null) {
            File custom = new File(ext, "helmet.bin");
            if (custom.isFile() && custom.length() == 0x27e0) {
                return readFully(new FileInputStream(custom), 0x27e0);
            }
        }
        return readFully(ctx.getAssets().open("sample-mode2.bin"), 0x27e0);
    }

    private static byte[] readFully(InputStream in, int expected) throws IOException {
        byte[] out = new byte[expected];
        try (InputStream s = in) {
            int pos = 0;
            while (pos < expected) {
                int n = s.read(out, pos, expected - pos);
                if (n <= 0) throw new IOException("配置文件长度不足: " + pos);
                pos += n;
            }
        }
        return out;
    }
}
