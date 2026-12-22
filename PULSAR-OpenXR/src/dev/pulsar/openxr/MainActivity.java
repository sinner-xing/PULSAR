package dev.pulsar.openxr;

import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.graphics.Insets;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.view.Display;
import android.view.View;
import android.view.WindowInsets;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.Arrays;
import java.util.Locale;

/**
 * Informational launcher Activity for PULSAR-OpenXR.
 * Not required to run before launching an OpenXR client (e.g. hello_xr).
 */
public final class MainActivity extends Activity {
    private TextView statusView;
    private DisplayManager displayManager;

    private final DisplayManager.DisplayListener listener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int displayId) { refresh(); }
        @Override public void onDisplayRemoved(int displayId) { refresh(); }
        @Override public void onDisplayChanged(int displayId) { refresh(); }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ScrollView sv = new ScrollView(this);
        statusView = new TextView(this);
        final int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        statusView.setPadding(pad, pad, pad, pad);
        sv.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int left = 0, top = 0, right = 0, bottom = 0;
                if (Build.VERSION.SDK_INT >= 30) {
                    Insets sys = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    left = sys.left;
                    top = sys.top;
                    right = sys.right;
                    bottom = sys.bottom;
                } else {
                    left = insets.getSystemWindowInsetLeft();
                    top = insets.getSystemWindowInsetTop();
                    right = insets.getSystemWindowInsetRight();
                    bottom = insets.getSystemWindowInsetBottom();
                }
                statusView.setPadding(pad + left, pad + top, pad + right, pad + bottom);
                return insets;
            }
        });
        statusView.setTextSize(15f);
        statusView.setTextColor(0xFFECEFF4);
        statusView.setBackgroundColor(0xFF12161E);
        sv.setBackgroundColor(0xFF12161E);
        sv.addView(statusView);
        setContentView(sv);
        displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (displayManager != null) {
            displayManager.registerDisplayListener(listener, null);
        }
        refresh();
    }

    @Override
    protected void onPause() {
        if (displayManager != null) {
            displayManager.unregisterDisplayListener(listener);
        }
        super.onPause();
    }

    private void refresh() {
        StringBuilder sb = new StringBuilder();
        sb.append("PULSAR-OpenXR Runtime\n");
        sb.append("==============================\n");
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            sb.append("Package: ").append(pi.packageName).append("\n");
            sb.append("Version: ").append(pi.versionName).append(" (code ").append(pi.getLongVersionCode()).append(")\n");
        } catch (Throwable t) {
            sb.append("Package info error: ").append(t).append("\n");
        }
        sb.append("Device: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL)
          .append(" (Android ").append(Build.VERSION.RELEASE).append(" / API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("ABIs: ").append(Arrays.toString(Build.SUPPORTED_ABIS)).append("\n");

        String nativeDir = getApplicationInfo().nativeLibraryDir;
        File soFile = new File(nativeDir, "libopenxr_pulsar.so");
        sb.append("Native lib dir: ").append(nativeDir).append("\n");
        sb.append("libopenxr_pulsar.so: ").append(soFile.exists() ? ("OK (" + soFile.length() + " bytes)") : "MISSING").append("\n\n");

        sb.append("Displays\n");
        sb.append("------------------------------\n");
        if (displayManager != null) {
            Display[] displays = displayManager.getDisplays();
            for (Display d : displays) {
                Display.Mode m = d.getMode();
                Display.Mode[] modes = d.getSupportedModes();
                int modeCount = modes != null ? modes.length : 0;
                sb.append(String.format(Locale.ROOT, "id=%d \"%s\" mode=%dx%d@%.2fHz (modes=%d)\n",
                        d.getDisplayId(), d.getName(),
                        m != null ? m.getPhysicalWidth() : 0,
                        m != null ? m.getPhysicalHeight() : 0,
                        m != null ? m.getRefreshRate() : d.getRefreshRate(),
                        modeCount));
                if (modes != null) {
                    for (Display.Mode sm : modes) {
                        sb.append(String.format(Locale.ROOT, "   - modeId=%d %dx%d @ %.2fHz\n",
                                sm.getModeId(), sm.getPhysicalWidth(), sm.getPhysicalHeight(), sm.getRefreshRate()));
                    }
                }
            }
        }
        sb.append("\nUsage:\n");
        sb.append("1. Select PULSAR OpenXR Runtime in OpenXR Runtime Broker.\n");
        sb.append("2. Launch unmodified Khronos hello_xr (OpenGLES) with CV10 attached.\n");
        sb.append("3. Prototype XR-01/XR-02 uses static TEST_POSE_ONLY (no 6DoF/Home/PULSAR).\n");
        statusView.setText(sb.toString());
    }
}
