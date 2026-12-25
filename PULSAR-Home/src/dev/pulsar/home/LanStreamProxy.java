package dev.pulsar.home;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Local loopback-only (127.0.0.1) HTTP/1.1 Range streaming proxy for Android MediaPlayer.
 * Bridges SMB2/3, WebDAV/WebDAVS (including Digest Auth / self-signed TLS), and FTP/FTPS
 * random-access sources to MediaPlayer with proper 206 Partial Content seeking and read-ahead.
 */
public final class LanStreamProxy {
    private static final String TAG = "PulsarLanProxy";
    private static final int READ_CHUNK_BYTES = 256 * 1024; // 256 KB read-ahead chunks

    /** Factory opening an independent random-access or range stream for each HTTP request. */
    public interface SourceFactory {
        long getSize() throws IOException;
        String getMimeType();
        String getDisplayName();
        /** Open a stream starting at byte offset `startOffset` (inclusive). */
        RemoteStream openAt(long startOffset) throws IOException;
        /** Optional cleanup when this registration is evicted. */
        default void dispose() {}
    }

    public interface RemoteStream extends Closeable {
        /** Read up to `len` bytes into `buf[off..off+len]`; return -1 on EOF. */
        int read(byte[] buf, int off, int len) throws IOException;
    }

    private static final class Entry {
        final SourceFactory factory;
        volatile long cachedSize = -2L;
        Entry(SourceFactory f) { this.factory = f; }
    }

    private ServerSocket serverSocket;
    private int port = -1;
    private volatile boolean running;
    private Thread acceptThread;
    private ExecutorService workers;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    public synchronized void ensureStarted() throws IOException {
        if (running && serverSocket != null && !serverSocket.isClosed()) return;
        serverSocket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        port = serverSocket.getLocalPort();
        running = true;
        workers = Executors.newCachedThreadPool();
        acceptThread = new Thread(this::acceptLoop, "LanStreamProxy-Accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        Log.i(TAG, "Started loopback proxy on 127.0.0.1:" + port);
    }

    /** Register a remote media source and return its local loopback HTTP URL (keeps filename for 3D auto-detect). */
    public String registerSource(SourceFactory factory) throws IOException {
        ensureStarted();
        // Keep only latest 2 active streams so old SMB/FTP connections don't linger
        clearAll();
        String token = UUID.randomUUID().toString().replace("-", "");
        entries.put(token, new Entry(factory));
        String safeName = encodePathSegment(factory.getDisplayName());
        return "http://127.0.0.1:" + port + "/s/" + token + "/" + safeName;
    }

    public void clearAll() {
        for (Entry e : entries.values()) {
            try { e.factory.dispose(); } catch (Throwable ignored) {}
        }
        entries.clear();
    }

    public synchronized void stop() {
        running = false;
        clearAll();
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (Throwable ignored) {}
            serverSocket = null;
        }
        if (workers != null) {
            workers.shutdownNow();
            workers = null;
        }
        port = -1;
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket sock = serverSocket.accept();
                sock.setTcpNoDelay(true);
                sock.setSoTimeout(30_000);
                ExecutorService pool = workers;
                if (pool != null && !pool.isShutdown()) {
                    pool.execute(() -> handleClient(sock));
                } else {
                    sock.close();
                }
            } catch (IOException e) {
                if (running) Log.w(TAG, "accept error: " + e.getMessage());
            }
        }
    }

    private void handleClient(Socket sock) {
        try (Socket s = sock;
             InputStream rawIn = new BufferedInputStream(s.getInputStream(), 8192);
             OutputStream rawOut = new BufferedOutputStream(s.getOutputStream(), 65536)) {

            String requestLine = readAsciiLine(rawIn);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                writeSimpleStatus(rawOut, "400 Bad Request");
                return;
            }
            String method = parts[0].toUpperCase(Locale.ROOT);
            String path = parts[1];
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                writeSimpleStatus(rawOut, "405 Method Not Allowed");
                return;
            }

            // Read headers
            String rangeHeader = null;
            String line;
            while ((line = readAsciiLine(rawIn)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String k = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    if ("range".equals(k)) {
                        rangeHeader = line.substring(colon + 1).trim();
                    }
                }
            }

            // Expected path: /s/<token>/<filename>
            String token = extractToken(path);
            Entry entry = (token != null) ? entries.get(token) : null;
            if (entry == null) {
                writeSimpleStatus(rawOut, "404 Not Found");
                return;
            }

            long totalSize = entry.cachedSize;
            if (totalSize == -2L) {
                totalSize = entry.factory.getSize();
                entry.cachedSize = totalSize;
            }
            String mime = entry.factory.getMimeType();
            if (mime == null || mime.isEmpty()) mime = "application/octet-stream";

            long start = 0L;
            long end = (totalSize > 0) ? (totalSize - 1L) : -1L;
            boolean isPartial = false;

            if (rangeHeader != null && rangeHeader.toLowerCase(Locale.ROOT).startsWith("bytes=")) {
                String spec = rangeHeader.substring(6).trim();
                int comma = spec.indexOf(',');
                if (comma >= 0) spec = spec.substring(0, comma).trim();
                int dash = spec.indexOf('-');
                if (dash >= 0) {
                    String sPart = spec.substring(0, dash).trim();
                    String ePart = spec.substring(dash + 1).trim();
                    try {
                        if (sPart.isEmpty() && !ePart.isEmpty() && totalSize > 0) {
                            long suffix = Long.parseLong(ePart);
                            start = Math.max(0L, totalSize - suffix);
                            end = totalSize - 1L;
                        } else {
                            start = Long.parseLong(sPart);
                            if (!ePart.isEmpty()) {
                                end = Long.parseLong(ePart);
                            } else if (totalSize > 0) {
                                end = totalSize - 1L;
                            }
                        }
                        if (totalSize > 0 && end >= totalSize) end = totalSize - 1L;
                        if (start < 0 || (totalSize > 0 && start >= totalSize) || (end >= 0 && end < start)) {
                            writeRangeNotSatisfiable(rawOut, totalSize);
                            return;
                        }
                        isPartial = true;
                    } catch (NumberFormatException ignored) {}
                }
            }

            StringBuilder hdr = new StringBuilder();
            if (isPartial) {
                hdr.append("HTTP/1.1 206 Partial Content\r\n");
            } else {
                hdr.append("HTTP/1.1 200 OK\r\n");
            }
            hdr.append("Content-Type: ").append(mime).append("\r\n");
            hdr.append("Accept-Ranges: bytes\r\n");
            hdr.append("Connection: close\r\n");
            long contentLen = -1L;
            if (totalSize > 0) {
                if (end < 0) end = totalSize - 1L;
                contentLen = (end - start) + 1L;
                hdr.append("Content-Length: ").append(contentLen).append("\r\n");
                if (isPartial) {
                    hdr.append("Content-Range: bytes ").append(start).append('-')
                       .append(end).append('/').append(totalSize).append("\r\n");
                }
            }
            hdr.append("\r\n");
            rawOut.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
            rawOut.flush();

            if ("HEAD".equals(method)) return;

            byte[] buf = new byte[READ_CHUNK_BYTES];
            long remaining = contentLen; // -1 means unknown length, read until EOF
            try (RemoteStream rs = entry.factory.openAt(start)) {
                while (running) {
                    int want = buf.length;
                    if (remaining >= 0) {
                        if (remaining == 0) break;
                        if (remaining < want) want = (int) remaining;
                    }
                    int n = rs.read(buf, 0, want);
                    if (n <= 0) break;
                    rawOut.write(buf, 0, n);
                    rawOut.flush();
                    if (remaining >= 0) remaining -= n;
                }
            }
        } catch (IOException ignored) {
            // Normal when MediaPlayer aborts/seeks and closes the socket
        } catch (Throwable t) {
            Log.w(TAG, "proxy worker error: " + t.getMessage());
        }
    }

    private static String extractToken(String path) {
        if (path == null) return null;
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        if (!path.startsWith("/s/")) return null;
        int slash = path.indexOf('/', 3);
        return slash > 3 ? path.substring(3, slash) : path.substring(3);
    }

    private static String readAsciiLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') sb.append((char) b);
            if (sb.length() > 8192) break;
        }
        if (b == -1 && sb.length() == 0) return null;
        return sb.toString();
    }

    private static void writeSimpleStatus(OutputStream out, String status) throws IOException {
        String resp = "HTTP/1.1 " + status + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static void writeRangeNotSatisfiable(OutputStream out, long total) throws IOException {
        String resp = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + total
            + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static String encodePathSegment(String name) {
        if (name == null || name.isEmpty()) return "video.mp4";
        try {
            return URLEncoder.encode(name, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return "video.mp4";
        }
    }

    /** Target URL + custom HTTP headers (Cookie / User-Agent / Referer / Authorization) for proxied HTTP Range streams. */
    public static final class HttpTarget {
        public final String url;
        public final Map<String, String> headers;
        public HttpTarget(String url, Map<String, String> headers) {
            this.url = url;
            this.headers = headers;
        }
    }

    public interface HttpTargetRefresher {
        HttpTarget refresh() throws IOException;
    }

    /**
     * Reusable HTTP/HTTPS Range SourceFactory with custom header injection, redirect following,
     * and automatic fresh-link retry on HTTP 401/403/410 (for expiring cloud drive CDN links).
     */
    public static final class HttpRangeSourceFactory implements SourceFactory {
        private final String displayName;
        private final String mimeType;
        private volatile long size;
        private volatile String currentUrl;
        private volatile Map<String, String> currentHeaders;
        private final HttpTargetRefresher refresher;

        public HttpRangeSourceFactory(String displayName, String mimeType, long knownSize,
                                      String initialUrl, Map<String, String> initialHeaders,
                                      HttpTargetRefresher refresher) {
            this.displayName = displayName == null ? "video.mp4" : displayName;
            this.mimeType = (mimeType == null || mimeType.isEmpty()) ? "video/mp4" : mimeType;
            this.size = knownSize;
            this.currentUrl = initialUrl;
            this.currentHeaders = initialHeaders;
            this.refresher = refresher;
        }

        @Override public long getSize() throws IOException {
            if (size > 0) return size;
            java.net.HttpURLConnection conn = null;
            try {
                conn = CloudDriveClient.openHttp(currentUrl, "HEAD", currentHeaders, 0L);
                long cl = conn.getContentLengthLong();
                if (cl > 0) size = cl;
            } catch (IOException ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
            return size;
        }

        @Override public String getMimeType() { return mimeType; }
        @Override public String getDisplayName() { return displayName; }

        @Override public RemoteStream openAt(long startOffset) throws IOException {
            java.net.HttpURLConnection conn = CloudDriveClient.openHttp(currentUrl, "GET", currentHeaders, startOffset);
            int code = conn.getResponseCode();
            if ((code == 401 || code == 403 || code == 410) && refresher != null) {
                conn.disconnect();
                HttpTarget fresh = refresher.refresh();
                if (fresh != null && fresh.url != null && !fresh.url.isEmpty()) {
                    currentUrl = fresh.url;
                    currentHeaders = fresh.headers;
                }
                conn = CloudDriveClient.openHttp(currentUrl, "GET", currentHeaders, startOffset);
                code = conn.getResponseCode();
            }
            if (code != 200 && code != 206) {
                conn.disconnect();
                throw new IOException("HTTP " + code + " 打开云盘视频流失败");
            }
            if (size <= 0 && code == 200) {
                long cl = conn.getContentLengthLong();
                if (cl > 0) size = cl;
            }
            final java.net.HttpURLConnection activeConn = conn;
            final InputStream rawIn = new BufferedInputStream(activeConn.getInputStream(), 65536);
            // If server ignored Range and returned 200 from byte 0, skip forward
            if (code == 200 && startOffset > 0) {
                long rem = startOffset;
                byte[] skipBuf = new byte[16384];
                while (rem > 0) {
                    int n = rawIn.read(skipBuf, 0, (int) Math.min(skipBuf.length, rem));
                    if (n <= 0) break;
                    rem -= n;
                }
            }
            return new RemoteStream() {
                @Override public int read(byte[] buf, int off, int len) throws IOException {
                    return rawIn.read(buf, off, len);
                }
                @Override public void close() throws IOException {
                    try { rawIn.close(); } finally { activeConn.disconnect(); }
                }
            };
        }
    }
}
