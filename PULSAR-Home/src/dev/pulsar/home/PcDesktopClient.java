package dev.pulsar.home;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;
import android.view.Surface;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;

/**
 * Low-latency LAN PC Desktop Stream Receiver for SpatialWindow[2].
 * Protocol (paired with tools/pc_stream_server.py):
 *   Header: magic "PHPC" (4B) + width (u16) + height (u16)
 *   Video frames: length (u32 BE) + Annex-B H.264 access unit bytes
 *   Backchannel (client -> PC): cmd (u8: 1=move, 2=click, 3=scroll) + u(f32) + v(f32) + arg(i32)
 */
public final class PcDesktopClient {
    private static final String TAG = "PulsarPcDesk";

    public interface Listener {
        void onConnected(int w, int h);
        void onStatus(String msg);
    }

    private static final class PointerEvent {
        final int cmd;
        final float u;
        final float v;
        final int arg;
        PointerEvent(int cmd, float u, float v, int arg) {
            this.cmd = cmd;
            this.u = u;
            this.v = v;
            this.arg = arg;
        }
    }

    private volatile boolean running;
    private Thread netThread;
    private Thread ptrThread;
    private Socket socket;
    private DataOutputStream outStream;
    private MediaCodec codec;

    // Single-worker backchannel queue: coalesces rapid move events (cmd=1) to latest coords,
    // while preserving discrete clicks/scrolls (cmd=2/3) with zero per-event thread creation.
    private final Object ptrLock = new Object();
    private final ArrayDeque<PointerEvent> discreteEvents = new ArrayDeque<>(16);
    private boolean hasPendingMove = false;
    private float pendingMoveU = 0f, pendingMoveV = 0f;
    private int pendingMoveArg = 0;

    public synchronized void connect(String host, int port, Surface surface, Listener listener) {
        disconnect();
        if (host == null || host.trim().isEmpty() || surface == null) return;
        running = true;
        final String targetHost = host.trim();
        netThread = new Thread(() -> {
            try {
                if (listener != null) listener.onStatus("正在连接电脑桌面 " + targetHost + ":" + port + "...");
                socket = new Socket();
                socket.setTcpNoDelay(true);
                socket.connect(new InetSocketAddress(targetHost, port), 4000);
                DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 262144));
                synchronized (this) {
                    outStream = new DataOutputStream(socket.getOutputStream());
                    startPointerWorkerLocked();
                }

                byte[] magic = new byte[4];
                in.readFully(magic);
                if (magic[0] != 'P' || magic[1] != 'H' || magic[2] != 'P' || magic[3] != 'C') {
                    throw new IllegalStateException("协议头不匹配");
                }
                int width = in.readUnsignedShort();
                int height = in.readUnsignedShort();
                if (listener != null) {
                    listener.onConnected(width, height);
                    listener.onStatus("已连接电脑桌面 (" + width + "x" + height + ")");
                }

                MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                }
                codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                codec.configure(fmt, surface, null, 0);
                codec.start();

                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                byte[] frameBuf = new byte[256 * 1024];
                long streamStartNs = System.nanoTime();
                while (running) {
                    int len = in.readInt();
                    if (len <= 0 || len > 8 * 1024 * 1024) break;
                    if (len > frameBuf.length) frameBuf = new byte[len];
                    in.readFully(frameBuf, 0, len);

                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer ib = codec.getInputBuffer(inIdx);
                        if (ib != null) {
                            ib.clear();
                            ib.put(frameBuf, 0, len);
                            long ptsUs = Math.max(0L, (System.nanoTime() - streamStartNs) / 1000L);
                            codec.queueInputBuffer(inIdx, 0, len, ptsUs, 0);
                        }
                    }
                    int outIdx;
                    while ((outIdx = codec.dequeueOutputBuffer(info, 0)) >= 0) {
                        codec.releaseOutputBuffer(outIdx, true);
                    }
                }
            } catch (Exception e) {
                if (running) {
                    Log.w(TAG, "PC stream closed: " + e.getMessage());
                    if (listener != null) listener.onStatus("电脑桌面断开: " + e.getMessage());
                }
            } finally {
                cleanup();
            }
        }, "PcDesktopClient");
        netThread.start();
    }

    private void startPointerWorkerLocked() {
        synchronized (ptrLock) {
            discreteEvents.clear();
            hasPendingMove = false;
        }
        ptrThread = new Thread(() -> {
            while (running) {
                PointerEvent ev = null;
                boolean sendMove = false;
                float mu = 0f, mv = 0f;
                int marg = 0;
                synchronized (ptrLock) {
                    while (running && discreteEvents.isEmpty() && !hasPendingMove) {
                        try {
                            ptrLock.wait(250);
                        } catch (InterruptedException ie) {
                            return;
                        }
                    }
                    if (!running) return;
                    if (!discreteEvents.isEmpty()) {
                        ev = discreteEvents.pollFirst();
                    } else if (hasPendingMove) {
                        sendMove = true;
                        mu = pendingMoveU;
                        mv = pendingMoveV;
                        marg = pendingMoveArg;
                        hasPendingMove = false;
                    }
                }
                DataOutputStream out;
                synchronized (PcDesktopClient.this) {
                    out = outStream;
                }
                if (out == null) continue;
                try {
                    if (ev != null) {
                        out.writeByte(ev.cmd);
                        out.writeFloat(ev.u);
                        out.writeFloat(ev.v);
                        out.writeInt(ev.arg);
                        out.flush();
                    } else if (sendMove) {
                        out.writeByte(1);
                        out.writeFloat(mu);
                        out.writeFloat(mv);
                        out.writeInt(marg);
                        out.flush();
                    }
                } catch (Exception ignored) {
                    // Main socket thread will observe disconnect and clean up
                }
            }
        }, "PcDesktopInputTx");
        ptrThread.start();
    }

    public void sendPointer(int cmd, float u, float v, int arg) {
        if (!running) return;
        synchronized (ptrLock) {
            if (cmd == 1) {
                pendingMoveU = u;
                pendingMoveV = v;
                pendingMoveArg = arg;
                hasPendingMove = true;
            } else {
                if (discreteEvents.size() >= 16) discreteEvents.pollFirst();
                discreteEvents.addLast(new PointerEvent(cmd, u, v, arg));
            }
            ptrLock.notify();
        }
    }

    public synchronized void disconnect() {
        running = false;
        synchronized (ptrLock) {
            discreteEvents.clear();
            hasPendingMove = false;
            ptrLock.notifyAll();
        }
        cleanup();
        if (ptrThread != null) {
            ptrThread.interrupt();
            try { ptrThread.join(300); } catch (InterruptedException ignored) {}
            ptrThread = null;
        }
        if (netThread != null) {
            try { netThread.join(400); } catch (InterruptedException ignored) {}
            netThread = null;
        }
    }

    private synchronized void cleanup() {
        if (outStream != null) { try { outStream.close(); } catch (Exception ignored) {} outStream = null; }
        if (socket != null)    { try { socket.close(); } catch (Exception ignored) {} socket = null; }
        if (codec != null) {
            try { codec.stop(); } catch (Exception ignored) {}
            try { codec.release(); } catch (Exception ignored) {}
            codec = null;
        }
        synchronized (ptrLock) {
            ptrLock.notifyAll();
        }
    }
}
