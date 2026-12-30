package dev.pulsar.home;

import android.content.Intent;
import android.graphics.Point;
import android.graphics.SurfaceTexture;
import android.hardware.DataSpace;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.view.Display;
import android.view.Surface;

import java.util.concurrent.atomic.AtomicBoolean;

import static dev.pulsar.home.VrEngineNative.SLOT_PHONE_APP;

/** MediaProjection and VirtualDisplay belong to the main thread. Only GL consumes textures. */
final class PhoneProjectionSession {
    static final String DISPLAY_NAME = "PulsarHomePhoneScreen";

    enum State {
        IDLE("未开启投屏"), WAITING_SURFACE("投屏已授权，等待眼镜或预览"),
        HIDDEN("投屏窗口已隐藏"), WAITING_FRAME("等待投屏首帧"), READY("投屏运行中"), FAILED("投屏取帧失败");

        final String label;
        State(String label) { this.label = label; }
    }

    // Identity also marks a single binding. A detach invalidates input and queued work even at the same size.
    static final class Size {
        final int width, height, dpi, rotation;

        Size(int width, int height, int dpi, int rotation) {
            this.rotation = rotation;
            if (width <= 0 || height <= 0 || dpi <= 0) throw new IllegalArgumentException("投屏尺寸或密度无效");
            int edge = Math.max(width, height);
            float scale = edge > 3200 ? 3200f / edge : 1f;
            this.width = Math.round(width * scale);
            this.height = Math.round(height * scale);
            this.dpi = edge > 3200 ? Math.max(160, Math.round(dpi * scale)) : dpi;
        }
    }

    private final VrHostService host;
    private final Handler main;
    private MediaProjection projection;
    private MediaProjection.Callback callback;
    private volatile VirtualDisplay display;
    private volatile State state = State.IDLE;
    private volatile Size size;
    private volatile Output output;

    PhoneProjectionSession(VrHostService host, Handler main) {
        this.host = host;
        this.main = main;
        // Preserve the idle Home window size until the first authorization.
        size = new Size(1920, 1080, host.getResources().getConfiguration().densityDpi, Surface.ROTATION_0);
    }

    State state() { return state; }
    Size size() { return size; }

    boolean ready(Size capture) {
        return capture != null && state == State.READY && capture == size;
    }

    int displayId() {
        VirtualDisplay current = display;
        Display d = current == null ? null : current.getDisplay();
        return d == null ? Display.INVALID_DISPLAY : d.getDisplayId();
    }

    private Size screenSize() {
        Point p = new Point();
        Display screen = host.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        screen.getRealSize(p);
        return new Size(p.x, p.y, host.getResources().getConfiguration().densityDpi, screen.getRotation());
    }

    void start(int resultCode, Intent data) {
        MediaProjectionManager manager = host.getSystemService(MediaProjectionManager.class);
        if (manager == null) throw new IllegalStateException("系统投屏服务不可用");
        MediaProjection session = manager.getMediaProjection(resultCode, data);
        if (session == null) throw new IllegalStateException("未取得投屏授权");
        projection = session;
        size = screenSize();
        callback = new MediaProjection.Callback() {
            @Override public void onStop() {
                if (projection == session) host.stopPhoneProjection();
            }

            @Override public void onCapturedContentResize(int width, int height) {
                if (projection == session) onDisplayChanged();
            }
        };
        session.registerCallback(callback, main);
        state = State.WAITING_SURFACE;
    }

    void onDisplayChanged() {
        if (projection == null) return;
        try {
            // Late content callbacks must not undo a more recent default display rotation.
            Size next = screenSize();
            boolean resize = next.width != size.width || next.height != size.height || next.dpi != size.dpi;
            if (!resize && next.rotation == size.rotation) return;
            synchronized (this) {
                if (state == State.FAILED) return;
                retire(next, state == State.HIDDEN ? State.HIDDEN : State.WAITING_SURFACE);
                if (display != null && resize) display.resize(next.width, next.height, next.dpi);
            }
            host.onPhoneProjectionResized();
            DebugLogger.logf("PROJ", "resize %dx%d @%ddpi", next.width, next.height, next.dpi);
        } catch (RuntimeException error) {
            host.failPhoneProjection(error);
        }
    }

    // A fresh queue isolates late frames from the previous surface, session or orientation.
    private static final class Output {
        final Size size;
        final AtomicBoolean pending = new AtomicBoolean();
        final SurfaceTexture texture;
        final Surface surface;

        Output(Size size, Handler main) {
            this.size = size;
            texture = new SurfaceTexture(VrEngineNative.getWindowTexture(SLOT_PHONE_APP));
            try {
                texture.setDefaultBufferSize(size.width, size.height);
                texture.setOnFrameAvailableListener(t -> pending.set(true), main);
                surface = new Surface(texture);
            } catch (RuntimeException error) {
                texture.release();
                throw error;
            }
        }

        void release() {
            texture.setOnFrameAvailableListener(null);
            surface.release();
            texture.release();
        }
    }

    private void attach(Output target) {
        if (projection == null || target != output || target.size != size
                || !host.canBindPhoneOutput() || state != State.WAITING_SURFACE) return;
        try {
            if (display == null) {
                display = projection.createVirtualDisplay(DISPLAY_NAME,
                        size.width, size.height, size.dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        target.surface, null, main);
                if (display == null) throw new IllegalStateException("无法创建投屏显示");
            } else {
                display.setSurface(target.surface);
            }
            state = State.WAITING_FRAME;
            host.markHudDirty();
            DebugLogger.logf("PROJ", "attached %dx%d @%ddpi", size.width, size.height, size.dpi);
        } catch (RuntimeException error) {
            host.failPhoneProjection(error);
        }
    }

    // GL thread. Never hold the publication lock while waiting for the producer.
    boolean updateFrame(float[] matrix) {
        Size requested = size;
        if (state == State.FAILED) return false;
        try {
            return updateFrame(requested, matrix);
        } catch (RuntimeException error) {
            synchronized (this) {
                if (requested == size && state != State.IDLE) state = State.FAILED;
            }
            main.post(() -> {
                if (requested == size && state == State.FAILED) host.failPhoneProjection(error);
                else android.util.Log.e("PulsarHome", "Retired projection frame failed", error);
            });
            return false;
        }
    }

    private boolean updateFrame(Size requested, float[] matrix) {
        Output current = output;
        if (current != null && (current.size != requested || state == State.IDLE)) {
            releaseOutput();
            current = null;
        }
        if (state == State.IDLE || state == State.HIDDEN || !host.canBindPhoneOutput()) return false;
        if (current == null) {
            Output target = new Output(requested, main);
            output = target;
            main.post(() -> attach(target));
            return false;
        }
        if (state == State.WAITING_SURFACE || !current.pending.getAndSet(false)) return false;
        SurfaceTexture texture = current.texture;
        texture.updateTexImage();
        texture.getTransformMatrix(matrix);
        int transfer = Build.VERSION.SDK_INT >= 33 ? DataSpace.getTransfer(texture.getDataSpace()) : 0;
        boolean hdr = transfer == DataSpace.TRANSFER_ST2084 || transfer == DataSpace.TRANSFER_HLG;
        boolean first;
        synchronized (this) {
            if (requested != size || (state != State.WAITING_FRAME && state != State.READY)) return false;
            VrEngineNative.setWindowTexMatrix(SLOT_PHONE_APP, matrix, true, texture.getTimestamp(), 0, hdr);
            first = state == State.WAITING_FRAME;
            if (first) state = State.READY;
        }
        if (first) main.post(() -> {
            if (ready(requested)) host.onPhoneFrameReady();
        });
        return true;
    }

    void releaseOutput() {
        Output old = output;
        output = null;
        if (old != null) old.release();
    }

    // Invalidate the binding before disconnecting the producer. GL releases its own queue.
    private void retire(Size next, State waiting) {
        state = waiting;
        size = next;
        VrEngineNative.setWindowTexMatrix(SLOT_PHONE_APP, null, false, 0, 0, false);
        if (display != null) display.setSurface(null);
    }

    synchronized void detach() {
        if (projection == null || state == State.HIDDEN) return;
        retire(new Size(size.width, size.height, size.dpi, size.rotation), State.WAITING_SURFACE);
    }

    synchronized void setHidden(boolean hidden) {
        if (projection == null || hidden == (state == State.HIDDEN)) return;
        if (hidden) retire(new Size(size.width, size.height, size.dpi, size.rotation), State.HIDDEN);
        else state = State.WAITING_SURFACE;
    }

    void stop() {
        MediaProjection old = projection;
        projection = null;
        synchronized (this) {
            state = State.IDLE;
            VrEngineNative.setWindowTexMatrix(SLOT_PHONE_APP, null, false, 0, 0, false);
        }
        try {
            if (display != null) display.release();
        } finally {
            display = null;
            if (old != null) {
                try {
                    if (callback != null) old.unregisterCallback(callback);
                } finally {
                    callback = null;
                    old.stop();
                }
            }
        }
    }
}
