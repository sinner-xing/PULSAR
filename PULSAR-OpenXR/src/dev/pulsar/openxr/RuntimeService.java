package dev.pulsar.openxr;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/**
 * Discovery-only Service advertised via org.khronos.openxr.OpenXRRuntimeService.
 * Khronos Runtime Broker and OpenXR Android Loader inspect this service's metadata
 * (SoFilename, MajorVersion) and the owning package's nativeLibraryDir.
 */
public final class RuntimeService extends Service {
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
