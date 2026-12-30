package dev.pulsar.home;

import android.content.Intent;
import android.graphics.SurfaceTexture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

import static dev.pulsar.home.PhoneProjectionSession.State.*;

public final class PhoneProjectionSessionTest {
    private final VrHostService host = new VrHostService();
    private final PhoneProjectionSession session = host.session;
    private final float[] matrix = new float[16];

    private SurfaceTexture bind() {
        assert !session.updateFrame(matrix);
        host.main.drain();
        assert session.state() == WAITING_FRAME;
        assert host.manager.last.creates == 1;
        return host.manager.last.display.surface.texture;
    }

    private void publish(SurfaceTexture texture) {
        texture.listener.frame(texture);
        assert session.updateFrame(matrix);
        assert session.ready(session.size()) && VrEngineNative.live;
    }

    private void rotationAndVisibility() {
        session.start(-1, new Intent());
        var projection = host.manager.last;
        var screen = host.dm.screen;
        var texture = bind();
        var display = projection.display;
        for (int i = 0; i < 101; i++) {
            var previous = session.size();
            var late = texture.listener;
            publish(texture);
            int w = screen.w;
            screen.w = screen.h;
            screen.h = w;
            session.onDisplayChanged();
            projection.cb.onCapturedContentResize(previous.width, previous.height);
            assert display.changes == i + 1 && display.w == screen.w && display.h == screen.h;
            assert !session.ready(previous) && display.surface == null && !VrEngineNative.live;
            var fresh = bind();
            late.frame(texture);
            assert texture.released && !session.updateFrame(matrix);
            texture = fresh;
        }
        assert host.first == 0; // All pending first-frame callbacks belonged to retired outputs.
        publish(texture);
        host.main.drain();
        assert host.first == 1;
        var previous = session.size();
        screen.rotation = 2;
        session.onDisplayChanged();
        publish(bind());
        assert display.changes == 101 && !session.ready(previous);
        session.setHidden(true);
        screen.w = 1200;
        screen.h = 900;
        session.onDisplayChanged();
        for (int i = 0; i < 200; i++) assert !session.updateFrame(matrix);
        host.main.drain();
        assert session.state() == HIDDEN && display.surface == null && host.first == 1;
        session.setHidden(false);
        publish(bind());
        host.main.drain();
        assert display.w == 1200 && display.h == 900 && host.first == 2;
        session.stop();
        assert projection.stopped && display.released;
    }

    private void detachDuringFrame() throws InterruptedException, ExecutionException {
        session.start(-1, new Intent());
        var t = bind();
        publish(t);
        var old = session.size();
        CountDownLatch entered = new CountDownLatch(1), resume = new CountDownLatch(1);
        t.duringUpdate = () -> {
            entered.countDown();
            try {
                resume.await();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            throw new IllegalStateException("injected unlock error");
        };
        t.listener.frame(t);
        var pending = new FutureTask<Boolean>(() -> session.updateFrame(matrix));
        new Thread(pending).start();
        entered.await();
        session.detach();
        resume.countDown();
        assert !pending.get();
        host.main.drain();
        assert session.state() == WAITING_SURFACE && host.failures == 0 && !host.manager.last.stopped;
        publish(bind());
        assert !session.ready(old) && t.released;
        session.stop();
    }

    private void restartAndFailure() {
        session.start(-1, new Intent());
        var old = host.manager.last;
        assert !session.updateFrame(matrix);
        session.stop();
        session.start(-1, new Intent());
        old.cb.onStop();
        var current = bind();
        assert old.creates == 0;
        current.fail = true;
        current.listener.frame(current);
        assert !session.updateFrame(matrix);
        host.main.drain();
        assert host.failures == 1 && session.state() == IDLE;
        session.start(-1, new Intent());
        host.manager.last.fail = true;
        assert !session.updateFrame(matrix);
        host.main.drain();
        assert host.failures == 2 && session.state() == IDLE;
    }

    public static void main(String[] args) throws InterruptedException, ExecutionException {
        new PhoneProjectionSessionTest().rotationAndVisibility();
        new PhoneProjectionSessionTest().detachDuringFrame();
        new PhoneProjectionSessionTest().restartAndFailure();
        var scaled = new PhoneProjectionSession.Size(3840, 2160, 480, 0);
        assert scaled.width == 3200 && scaled.height == 1800 && scaled.dpi == 400;
        System.out.println("Phone projection session tests passed");
    }
}
