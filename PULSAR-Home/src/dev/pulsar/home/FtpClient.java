package dev.pulsar.home;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Zero-dependency pure Java FTP / Explicit FTPS (AUTH TLS) client.
 * Supports:
 * - UTF-8 filenames (OPTS UTF8 ON), passive mode (EPSV / PASV)
 * - Directory listing via MLSD with fallback to Unix/DOS LIST
 * - File size query (SIZE) and byte-range streaming (REST + RETR) for LanStreamProxy
 */
public final class FtpClient {
    private static final Pattern PASV_RE = Pattern.compile("\\((\\d+),(\\d+),(\\d+),(\\d+),(\\d+),(\\d+)\\)");
    private static final Pattern EPSV_RE = Pattern.compile("\\(\\|\\|\\|(\\d+)\\|\\)");
    private static final Pattern UNIX_LIST_RE = Pattern.compile(
        "^([bcdlps-])([rwxstST-]{9}[.+@]?)\\s+\\d+\\s+\\S+\\s+\\S+\\s+(\\d+)\\s+\\S+\\s+\\S+\\s+\\S+\\s+(.+)$");
    private static final Pattern DOS_LIST_RE = Pattern.compile(
        "^\\d{2}-\\d{2}-\\d{2,4}\\s+\\d{2}:\\d{2}(?:[APap][Mm])?\\s+(<DIR>|\\d+)\\s+(.+)$");

    private static final class Session implements Closeable {
        Socket ctrl;
        BufferedReader reader;
        BufferedWriter writer;
        final boolean ftps;
        final boolean allowSelfSigned;
        final String host;

        Session(LanServerConfig cfg) throws IOException {
            this.ftps = LanServerConfig.PROTO_FTPS.equals(cfg.protocol);
            this.allowSelfSigned = cfg.allowSelfSigned;
            this.host = cfg.host.trim();
            int port = cfg.effectivePort();

            Socket s = new Socket();
            s.connect(new InetSocketAddress(this.host, port), 8000);
            s.setSoTimeout(15000);
            attachControl(s);

            Reply greet = readReply();
            if (greet.code < 200 || greet.code >= 400) {
                close();
                throw new IOException("FTP 握手失败: " + greet.text);
            }

            if (ftps) {
                Reply r = cmd("AUTH TLS");
                if (r.code != 234) {
                    close();
                    throw new IOException("FTPS AUTH TLS 失败: " + r.text);
                }
                SSLSocket ssl = wrapTls(ctrl, this.host, port, allowSelfSigned);
                attachControl(ssl);
                cmd("PBSZ 0");
                cmd("PROT P");
            }

            String user = (cfg.anonymous || cfg.username == null || cfg.username.isEmpty())
                ? "anonymous" : cfg.username;
            String pass = (cfg.anonymous || cfg.username == null || cfg.username.isEmpty())
                ? "pulsar@local" : (cfg.password == null ? "" : cfg.password);

            Reply ur = cmd("USER " + user);
            if (ur.code == 331) {
                Reply pr = cmd("PASS " + pass);
                if (pr.code < 200 || pr.code >= 300) {
                    close();
                    throw new IOException("FTP 登录失败: " + pr.text);
                }
            } else if (ur.code < 200 || ur.code >= 300) {
                close();
                throw new IOException("FTP USER 失败: " + ur.text);
            }

            cmd("OPTS UTF8 ON");
            cmd("TYPE I");
        }

        private void attachControl(Socket s) throws IOException {
            this.ctrl = s;
            this.reader = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            this.writer = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));
        }

        Reply cmd(String line) throws IOException {
            writer.write(line);
            writer.write("\r\n");
            writer.flush();
            return readReply();
        }

        Reply readReply() throws IOException {
            String first = reader.readLine();
            if (first == null) throw new IOException("FTP 连接已断开");
            if (first.length() < 3) return new Reply(0, first);
            int code = parseCode(first);
            StringBuilder sb = new StringBuilder(first);
            if (first.length() >= 4 && first.charAt(3) == '-') {
                String endPrefix = first.substring(0, 3) + " ";
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append('\n').append(line);
                    if (line.startsWith(endPrefix)) break;
                }
            }
            return new Reply(code, sb.toString());
        }

        int lastDataPort = -1;

        /** Open TCP passive data socket without starting TLS yet (FTPS servers expect MLSD/LIST/RETR before TLS handshake). */
        Socket openPassiveDataSocket() throws IOException {
            int dataPort = -1;
            String dataHost = this.host;

            Reply epsv = cmd("EPSV");
            if (epsv.code == 229) {
                Matcher m = EPSV_RE.matcher(epsv.text);
                if (m.find()) dataPort = Integer.parseInt(m.group(1));
            }
            if (dataPort <= 0) {
                Reply pasv = cmd("PASV");
                if (pasv.code != 227) throw new IOException("FTP PASV 失败: " + pasv.text);
                Matcher m = PASV_RE.matcher(pasv.text);
                if (!m.find()) throw new IOException("无法解析 PASV 端口: " + pasv.text);
                dataPort = Integer.parseInt(m.group(5)) * 256 + Integer.parseInt(m.group(6));
            }
            this.lastDataPort = dataPort;

            Socket ds = new Socket();
            ds.connect(new InetSocketAddress(dataHost, dataPort), 8000);
            ds.setSoTimeout(20000);
            return ds;
        }

        Socket upgradeDataSocketIfFtps(Socket rawDataSock) throws IOException {
            if (!ftps) return rawDataSock;
            return wrapTls(rawDataSock, this.host, this.lastDataPort, allowSelfSigned);
        }

        @Override public void close() {
            try { if (writer != null) { writer.write("QUIT\r\n"); writer.flush(); } } catch (Throwable ignored) {}
            try { if (ctrl != null) ctrl.close(); } catch (Throwable ignored) {}
        }
    }

    private static final class Reply {
        final int code;
        final String text;
        Reply(int code, String text) { this.code = code; this.text = text; }
    }

    private static SSLSocket wrapTls(Socket base, String host, int port, boolean allowSelfSigned) throws IOException {
        SSLSocketFactory factory = allowSelfSigned
            ? WebDavClient.getPermissiveSslFactory()
            : (SSLSocketFactory) SSLSocketFactory.getDefault();
        SSLSocket ssl = (SSLSocket) factory.createSocket(base, host, port, true);
        ssl.startHandshake();
        return ssl;
    }

    private static int parseCode(String s) {
        try { return Integer.parseInt(s.substring(0, 3)); } catch (Throwable t) { return 0; }
    }

    public static String normalizeDir(String path) {
        if (path == null || path.trim().isEmpty()) return "/";
        String p = path.trim();
        if (!p.startsWith("/")) p = "/" + p;
        while (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }

    public static List<LanServerConfig.MediaItem> listDirectory(LanServerConfig cfg, String dirPath) throws IOException {
        String dir = normalizeDir((dirPath == null || dirPath.isEmpty()) ? cfg.shareOrPath : dirPath);
        try (Session s = new Session(cfg)) {
            Reply cwd = s.cmd("CWD " + dir);
            if (cwd.code < 200 || cwd.code >= 300) {
                throw new IOException("无法进入目录 " + dir + ": " + cwd.text);
            }

            // Try MLSD first (structured machine-readable listing)
            List<LanServerConfig.MediaItem> items = tryMlsd(s, dir);
            if (items == null) {
                items = tryList(s, dir);
            }
            Collections.sort(items, (a, b) -> {
                if (a.directory != b.directory) return a.directory ? -1 : 1;
                return a.name.compareToIgnoreCase(b.name);
            });
            return items;
        }
    }

    private static List<LanServerConfig.MediaItem> tryMlsd(Session s, String dir) throws IOException {
        Socket rawDs = s.openPassiveDataSocket();
        Socket ds = rawDs;
        try {
            Reply r = s.cmd("MLSD");
            if (r.code != 150 && r.code != 125) return null;
            ds = s.upgradeDataSocketIfFtps(rawDs);
            List<LanServerConfig.MediaItem> out = new ArrayList<>();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(ds.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    int sp = line.indexOf(' ');
                    if (sp <= 0 || sp + 1 >= line.length()) continue;
                    String facts = line.substring(0, sp).toLowerCase(Locale.ROOT);
                    String name = line.substring(sp + 1).trim();
                    if (name.isEmpty() || ".".equals(name) || "..".equals(name)) continue;
                    if (facts.contains("type=cdir") || facts.contains("type=pdir")) continue;
                    boolean isDir = facts.contains("type=dir");
                    long size = -1L;
                    int szIdx = facts.indexOf("size=");
                    if (szIdx >= 0) {
                        int semi = facts.indexOf(';', szIdx);
                        String val = semi > szIdx ? facts.substring(szIdx + 5, semi) : facts.substring(szIdx + 5);
                        try { size = Long.parseLong(val); } catch (Throwable ignored) {}
                    }
                    String fullPath = "/".equals(dir) ? ("/" + name) : (dir + "/" + name);
                    out.add(new LanServerConfig.MediaItem(name, fullPath, isDir, size, "", "", ""));
                }
            }
            s.readReply(); // 226 transfer complete
            return out;
        } finally {
            try { ds.close(); } catch (Throwable ignored) {}
        }
    }

    private static List<LanServerConfig.MediaItem> tryList(Session s, String dir) throws IOException {
        Socket rawDs = s.openPassiveDataSocket();
        Socket ds = rawDs;
        try {
            Reply r = s.cmd("LIST");
            if (r.code != 150 && r.code != 125) {
                throw new IOException("FTP LIST 失败: " + r.text);
            }
            ds = s.upgradeDataSocketIfFtps(rawDs);
            List<LanServerConfig.MediaItem> out = new ArrayList<>();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(ds.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    LanServerConfig.MediaItem item = parseListLine(line, dir);
                    if (item != null) out.add(item);
                }
            }
            s.readReply();
            return out;
        } finally {
            try { ds.close(); } catch (Throwable ignored) {}
        }
    }

    static LanServerConfig.MediaItem parseListLine(String line, String dir) {
        if (line == null) return null;
        String trimmed = line.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("total ")) return null;

        Matcher um = UNIX_LIST_RE.matcher(trimmed);
        if (um.matches()) {
            String type = um.group(1);
            boolean isDir = "d".equals(type);
            long size = -1L;
            try { size = Long.parseLong(um.group(3)); } catch (Throwable ignored) {}
            String name = um.group(4).trim();
            if ("l".equals(type)) {
                int arrow = name.indexOf(" -> ");
                if (arrow > 0) name = name.substring(0, arrow);
            }
            if (name.isEmpty() || ".".equals(name) || "..".equals(name)) return null;
            String fullPath = "/".equals(dir) ? ("/" + name) : (dir + "/" + name);
            return new LanServerConfig.MediaItem(name, fullPath, isDir, size, "", "", "");
        }

        Matcher dm = DOS_LIST_RE.matcher(trimmed);
        if (dm.matches()) {
            String kind = dm.group(1);
            boolean isDir = "<DIR>".equalsIgnoreCase(kind);
            long size = isDir ? -1L : Long.parseLong(kind);
            String name = dm.group(2).trim();
            if (name.isEmpty() || ".".equals(name) || "..".equals(name)) return null;
            String fullPath = "/".equals(dir) ? ("/" + name) : (dir + "/" + name);
            return new LanServerConfig.MediaItem(name, fullPath, isDir, size, "", "", "");
        }
        return null;
    }

    public static LanStreamProxy.SourceFactory createProxySource(LanServerConfig cfg, LanServerConfig.MediaItem item) {
        return new LanStreamProxy.SourceFactory() {
            @Override public long getSize() throws IOException {
                if (item.sizeBytes > 0) return item.sizeBytes;
                try (Session s = new Session(cfg)) {
                    Reply r = s.cmd("SIZE " + item.path);
                    if (r.code == 213) {
                        String[] parts = r.text.trim().split("\\s+");
                        if (parts.length >= 2) return Long.parseLong(parts[1]);
                    }
                } catch (Throwable ignored) {}
                return -1L;
            }

            @Override public String getMimeType() {
                return LanServerConfig.guessMimeType(item.name);
            }

            @Override public String getDisplayName() {
                return item.name;
            }

            @Override public LanStreamProxy.RemoteStream openAt(long startOffset) throws IOException {
                Session s = new Session(cfg);
                Socket ds = null;
                try {
                    ds = s.openPassiveDataSocket();
                    if (startOffset > 0) {
                        Reply rr = s.cmd("REST " + startOffset);
                        if (rr.code != 350) {
                            throw new IOException("FTP 不支持断点偏移 REST: " + rr.text);
                        }
                    }
                    Reply retr = s.cmd("RETR " + item.path);
                    if (retr.code != 150 && retr.code != 125) {
                        throw new IOException("FTP RETR 失败: " + retr.text);
                    }
                    ds = s.upgradeDataSocketIfFtps(ds);
                    final Socket dataSock = ds;
                    final InputStream in = new BufferedInputStream(dataSock.getInputStream(), 65536);
                    return new LanStreamProxy.RemoteStream() {
                        @Override public int read(byte[] buf, int off, int len) throws IOException {
                            return in.read(buf, off, len);
                        }
                        @Override public void close() {
                            try { in.close(); } catch (Throwable ignored) {}
                            try { dataSock.close(); } catch (Throwable ignored) {}
                            s.close();
                        }
                    };
                } catch (IOException e) {
                    if (ds != null) try { ds.close(); } catch (Throwable ignored) {}
                    s.close();
                    throw e;
                }
            }
        };
    }

    public static InputStream openSubtitleStream(LanServerConfig cfg, String remotePath) throws IOException {
        LanStreamProxy.RemoteStream rs = createProxySource(cfg,
            new LanServerConfig.MediaItem("sub.srt", remotePath, false, -1L, "", "", "")).openAt(0L);
        return new InputStream() {
            private final byte[] one = new byte[1];
            @Override public int read() throws IOException {
                int n = rs.read(one, 0, 1);
                return n <= 0 ? -1 : (one[0] & 0xff);
            }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                return rs.read(b, off, len);
            }
            @Override public void close() throws IOException {
                rs.close();
            }
        };
    }
}
