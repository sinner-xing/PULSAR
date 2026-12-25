package dev.pulsar.home;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import javax.xml.parsers.DocumentBuilderFactory;

/**
 * Zero-dependency pure Java WebDAV / WebDAVS client.
 * Supports:
 * - PROPFIND (Depth: 1) directory listing via Android XmlPullParser
 * - Basic Auth and HTTP Digest Auth (MD5 / SHA-256)
 * - Optional self-signed TLS trust for LAN NAS servers
 * - Byte-range streaming adapter for LanStreamProxy + subtitle InputStream fetch
 */
public final class WebDavClient {
    private static final byte[] PROPFIND_BODY = (
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
        + "<D:propfind xmlns:D=\"DAV:\"><D:prop>"
        + "<D:displayname/><D:resourcetype/><D:getcontentlength/><D:getcontenttype/>"
        + "</D:prop></D:propfind>"
    ).getBytes(StandardCharsets.UTF_8);

    private static final AtomicInteger DIGEST_NC = new AtomicInteger(1);
    private static volatile SSLSocketFactory permissiveSslFactory;

    public static String buildRootUrl(LanServerConfig cfg) {
        String host = cfg.host == null ? "" : cfg.host.trim();
        if (host.startsWith("http://") || host.startsWith("https://")) {
            return appendPath(host, cfg.shareOrPath);
        }
        String scheme = LanServerConfig.PROTO_WEBDAVS.equals(cfg.protocol) ? "https" : "http";
        int port = cfg.port;
        StringBuilder sb = new StringBuilder();
        sb.append(scheme).append("://").append(host);
        if (port > 0 && !((scheme.equals("http") && port == 80) || (scheme.equals("https") && port == 443))) {
            sb.append(':').append(port);
        }
        return appendPath(sb.toString(), cfg.shareOrPath);
    }

    private static String appendPath(String base, String rel) {
        String b = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        if (rel == null || rel.trim().isEmpty() || "/".equals(rel.trim())) return b + "/";
        String r = rel.trim();
        if (!r.startsWith("/")) r = "/" + r;
        if (!r.endsWith("/")) r = r + "/";
        return b + encodePathPreserveSlashes(r);
    }

    /** Percent-encode unencoded UTF-8 / space / bracket chars in a URL path without double-encoding %XX. */
    static String encodePathPreserveSlashes(String path) {
        if (path == null || path.isEmpty()) return "/";
        byte[] bytes = path.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length + 16);
        for (int i = 0; i < bytes.length; i++) {
            int c = bytes[i] & 0xff;
            if (c == '%' && i + 2 < bytes.length
                    && isHexDigit(bytes[i + 1]) && isHexDigit(bytes[i + 2])) {
                sb.append('%').append((char) bytes[i + 1]).append((char) bytes[i + 2]);
                i += 2;
            } else if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '/' || c == '-' || c == '_' || c == '.' || c == '~'
                    || c == '!' || c == '$' || c == '&' || c == '\'' || c == '(' || c == ')'
                    || c == '*' || c == '+' || c == ',' || c == ';' || c == '=' || c == ':' || c == '@') {
                sb.append((char) c);
            } else {
                sb.append(String.format(Locale.ROOT, "%%%02X", c));
            }
        }
        return sb.toString();
    }

    private static boolean isHexDigit(byte b) {
        return (b >= '0' && b <= '9') || (b >= 'a' && b <= 'f') || (b >= 'A' && b <= 'F');
    }

    private static URI parseUriSafe(String urlStr) throws IOException {
        try {
            return URI.create(urlStr);
        } catch (IllegalArgumentException e) {
            try {
                URL u = new URL(urlStr);
                String encPath = encodePathPreserveSlashes(u.getPath());
                String q = u.getQuery();
                String rebuilt = u.getProtocol() + "://" + u.getAuthority() + encPath
                    + (q != null ? ("?" + q) : "");
                return URI.create(rebuilt);
            } catch (Exception ex) {
                throw new IOException("无效 WebDAV 地址: " + urlStr, ex);
            }
        }
    }

    public static List<LanServerConfig.MediaItem> listDirectory(LanServerConfig cfg, String dirUrl) throws IOException {
        String target = (dirUrl == null || dirUrl.isEmpty()) ? buildRootUrl(cfg) : dirUrl;
        if (!target.endsWith("/")) target = target + "/";

        String authHeader = buildBasicAuthHeader(cfg);
        RawHttpResp resp = sendPropfind(cfg, target, authHeader, 0);
        if (resp.status == 401 && !cfg.anonymous && cfg.username != null && !cfg.username.isEmpty()) {
            String wwwAuth = resp.headers.get("www-authenticate");
            if (wwwAuth != null && wwwAuth.toLowerCase(Locale.ROOT).startsWith("digest ")) {
                String digestHdr = buildDigestAuthHeader(wwwAuth, "PROPFIND", target, cfg.username,
                    cfg.password == null ? "" : cfg.password);
                if (digestHdr != null) {
                    resp = sendPropfind(cfg, target, digestHdr, 0);
                }
            }
        }
        if (resp.status == 401) throw new IOException("认证失败 (401)，请检查用户名和密码");
        if (resp.status != 207 && (resp.status < 200 || resp.status >= 300)) {
            throw new IOException("WebDAV PROPFIND 失败: HTTP " + resp.status);
        }
        return parseMultiStatus(new ByteArrayInputStream(resp.body), resp.finalUrl);
    }

    private static final class RawHttpResp {
        final int status;
        final Map<String, String> headers;
        final byte[] body;
        final String finalUrl;
        RawHttpResp(int status, Map<String, String> headers, byte[] body, String finalUrl) {
            this.status = status;
            this.headers = headers;
            this.body = body;
            this.finalUrl = finalUrl;
        }
    }

    /** Send WebDAV PROPFIND over raw Socket/SSLSocket (HttpURLConnection rejects non-standard verbs like PROPFIND). */
    private static RawHttpResp sendPropfind(LanServerConfig cfg, String urlStr, String authHeader, int depth)
            throws IOException {
        if (depth > 5) throw new IOException("WebDAV 重定向次数过多");
        URI u = parseUriSafe(urlStr);
        boolean tls = "https".equalsIgnoreCase(u.getScheme());
        String host = u.getHost();
        if (host == null || host.isEmpty()) throw new IOException("无效 WebDAV 地址: " + urlStr);
        int port = u.getPort() > 0 ? u.getPort() : (tls ? 443 : 80);
        String reqPath = u.getRawPath();
        if (reqPath == null || reqPath.isEmpty()) reqPath = "/";
        if (u.getRawQuery() != null && !u.getRawQuery().isEmpty()) reqPath += "?" + u.getRawQuery();
        String hostHdr = (u.getPort() > 0) ? (host + ":" + port) : host;

        Socket raw = new Socket();
        raw.connect(new InetSocketAddress(host, port), 8000);
        raw.setSoTimeout(15000);
        Socket sock = raw;
        if (tls) {
            SSLSocketFactory sf = cfg.allowSelfSigned
                ? getPermissiveSslFactory()
                : (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket ssl = (SSLSocket) sf.createSocket(raw, host, port, true);
            ssl.startHandshake();
            sock = ssl;
        }

        try (Socket s = sock) {
            StringBuilder req = new StringBuilder();
            req.append("PROPFIND ").append(reqPath).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(hostHdr).append("\r\n");
            req.append("User-Agent: PULSAR-Home/1.0\r\n");
            req.append("Depth: 1\r\n");
            req.append("Content-Type: application/xml; charset=utf-8\r\n");
            req.append("Content-Length: ").append(PROPFIND_BODY.length).append("\r\n");
            req.append("Connection: close\r\n");
            if (authHeader != null) {
                req.append("Authorization: ").append(authHeader).append("\r\n");
            }
            req.append("\r\n");

            OutputStream out = s.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.US_ASCII));
            out.write(PROPFIND_BODY);
            out.flush();

            InputStream in = new BufferedInputStream(s.getInputStream(), 16384);
            String statusLine = readAsciiLine(in);
            if (statusLine == null || !statusLine.startsWith("HTTP/")) {
                throw new IOException("WebDAV 响应格式无效");
            }
            String[] sp = statusLine.split(" ");
            int code = sp.length >= 2 ? Integer.parseInt(sp[1]) : 0;

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readAsciiLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String k = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    String v = line.substring(colon + 1).trim();
                    if ("www-authenticate".equals(k)) {
                        String prev = headers.get(k);
                        if (prev == null || v.toLowerCase(Locale.ROOT).startsWith("digest ")) {
                            headers.put(k, v);
                        }
                    } else {
                        headers.put(k, v);
                    }
                }
            }

            if (code == 301 || code == 302 || code == 307 || code == 308) {
                String loc = headers.get("location");
                if (loc != null && !loc.isEmpty()) {
                    String nextUrl = u.resolve(loc).toString();
                    return sendPropfind(cfg, nextUrl, authHeader, depth + 1);
                }
            }

            String te = headers.get("transfer-encoding");
            byte[] body;
            if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
                body = readChunkedBody(in);
            } else {
                String cl = headers.get("content-length");
                int len = -1;
                if (cl != null) try { len = Integer.parseInt(cl.trim()); } catch (Throwable ignored) {}
                body = readFixedOrEof(in, len);
            }
            return new RawHttpResp(code, headers, body, urlStr);
        }
    }

    private static String readAsciiLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') sb.append((char) b);
        }
        return (b == -1 && sb.length() == 0) ? null : sb.toString();
    }

    private static byte[] readChunkedBody(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String szLine = readAsciiLine(in);
            if (szLine == null) break;
            int semi = szLine.indexOf(';');
            if (semi >= 0) szLine = szLine.substring(0, semi);
            int chunkSize = Integer.parseInt(szLine.trim(), 16);
            if (chunkSize <= 0) break;
            byte[] buf = new byte[chunkSize];
            int off = 0;
            while (off < chunkSize) {
                int n = in.read(buf, off, chunkSize - off);
                if (n < 0) break;
                off += n;
            }
            out.write(buf, 0, off);
            readAsciiLine(in); // trailing CRLF
        }
        return out.toByteArray();
    }

    private static byte[] readFixedOrEof(InputStream in, int expectedLen) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int rem = expectedLen;
        while (true) {
            int want = (rem >= 0) ? Math.min(buf.length, rem) : buf.length;
            if (want == 0) break;
            int n = in.read(buf, 0, want);
            if (n < 0) break;
            out.write(buf, 0, n);
            if (rem >= 0) rem -= n;
        }
        return out.toByteArray();
    }

    private static String buildBasicAuthHeader(LanServerConfig cfg) {
        if (!cfg.anonymous && cfg.username != null && !cfg.username.isEmpty()) {
            String raw = cfg.username + ":" + (cfg.password == null ? "" : cfg.password);
            return "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        }
        return null;
    }

    public static LanStreamProxy.SourceFactory createProxySource(LanServerConfig cfg, LanServerConfig.MediaItem item) {
        return new LanStreamProxy.SourceFactory() {
            @Override public long getSize() throws IOException {
                if (item.sizeBytes > 0) return item.sizeBytes;
                HttpURLConnection conn = openWithAuth(cfg, item.path, "HEAD", -1L, false);
                try {
                    long len = conn.getContentLengthLong();
                    return len > 0 ? len : -1L;
                } finally {
                    conn.disconnect();
                }
            }

            @Override public String getMimeType() {
                if (item.mimeType != null && !item.mimeType.isEmpty()) return item.mimeType;
                return LanServerConfig.guessMimeType(item.name);
            }

            @Override public String getDisplayName() {
                return item.name;
            }

            @Override public LanStreamProxy.RemoteStream openAt(long startOffset) throws IOException {
                HttpURLConnection conn = openWithAuth(cfg, item.path, "GET", startOffset, false);
                int code = conn.getResponseCode();
                if (code != 200 && code != 206) {
                    conn.disconnect();
                    throw new IOException("WebDAV GET 失败: HTTP " + code);
                }
                InputStream in = conn.getInputStream();
                if (startOffset > 0 && code == 200) {
                    // Server ignored Range header; skip manually
                    long toSkip = startOffset;
                    while (toSkip > 0) {
                        long skipped = in.skip(toSkip);
                        if (skipped <= 0) {
                            if (in.read() < 0) break;
                            skipped = 1;
                        }
                        toSkip -= skipped;
                    }
                }
                return new LanStreamProxy.RemoteStream() {
                    @Override public int read(byte[] buf, int off, int len) throws IOException {
                        return in.read(buf, off, len);
                    }
                    @Override public void close() throws IOException {
                        try { in.close(); } finally { conn.disconnect(); }
                    }
                };
            }
        };
    }

    public static InputStream openSubtitleStream(LanServerConfig cfg, String fileUrl) throws IOException {
        HttpURLConnection conn = openWithAuth(cfg, fileUrl, "GET", -1L, false);
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            conn.disconnect();
            throw new IOException("读取字幕失败: HTTP " + code);
        }
        InputStream in = conn.getInputStream();
        return new InputStream() {
            @Override public int read() throws IOException { return in.read(); }
            @Override public int read(byte[] b, int off, int len) throws IOException { return in.read(b, off, len); }
            @Override public void close() throws IOException {
                try { in.close(); } finally { conn.disconnect(); }
            }
        };
    }

    private static HttpURLConnection openWithAuth(LanServerConfig cfg, String urlStr,
                                                  String method, long rangeStart, boolean isPropfind) throws IOException {
        String basicAuth = buildBasicAuthHeader(cfg);
        String curUrl = urlStr;
        String curAuth = basicAuth;
        URI originUri = parseUriSafe(urlStr);

        for (int hop = 0; hop <= 5; hop++) {
            HttpURLConnection conn = openSingle(cfg, curUrl, method, rangeStart, isPropfind, curAuth);
            int code = conn.getResponseCode();
            if (code == 401 && !cfg.anonymous && cfg.username != null && !cfg.username.isEmpty()
                    && sameOrigin(originUri, parseUriSafe(curUrl))) {
                String wwwAuth = findDigestChallenge(conn);
                conn.disconnect();
                if (wwwAuth != null) {
                    String digestHdr = buildDigestAuthHeader(wwwAuth, method, curUrl, cfg.username,
                        cfg.password == null ? "" : cfg.password);
                    if (digestHdr != null) {
                        curAuth = digestHdr;
                        conn = openSingle(cfg, curUrl, method, rangeStart, isPropfind, curAuth);
                        code = conn.getResponseCode();
                    }
                } else {
                    return openSingle(cfg, curUrl, method, rangeStart, isPropfind, curAuth);
                }
            }
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("WebDAV 重定向缺少 Location");
                }
                URI nextUri = parseUriSafe(curUrl).resolve(loc.trim());
                curUrl = nextUri.toString();
                // Do not leak NAS credentials when redirected to a different host (e.g. AList -> cloud CDN)
                if (!sameOrigin(originUri, nextUri)) {
                    curAuth = null;
                }
                continue;
            }
            return conn;
        }
        throw new IOException("WebDAV 重定向次数过多");
    }

    private static boolean sameOrigin(URI a, URI b) {
        if (a == null || b == null) return false;
        int pa = a.getPort() > 0 ? a.getPort() : ("https".equalsIgnoreCase(a.getScheme()) ? 443 : 80);
        int pb = b.getPort() > 0 ? b.getPort() : ("https".equalsIgnoreCase(b.getScheme()) ? 443 : 80);
        return pa == pb
            && a.getScheme() != null && a.getScheme().equalsIgnoreCase(b.getScheme())
            && a.getHost() != null && a.getHost().equalsIgnoreCase(b.getHost());
    }

    private static String findDigestChallenge(HttpURLConnection conn) {
        Map<String, List<String>> fields = conn.getHeaderFields();
        if (fields != null) {
            for (Map.Entry<String, List<String>> e : fields.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase("WWW-Authenticate") && e.getValue() != null) {
                    for (String v : e.getValue()) {
                        if (v != null && v.toLowerCase(Locale.ROOT).startsWith("digest ")) return v;
                    }
                }
            }
        }
        String single = conn.getHeaderField("WWW-Authenticate");
        return (single != null && single.toLowerCase(Locale.ROOT).startsWith("digest ")) ? single : null;
    }

    private static HttpURLConnection openSingle(LanServerConfig cfg, String urlStr, String method,
                                                long rangeStart, boolean isPropfind, String authHeader) throws IOException {
        URL url = new URL(urlStr);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        if (conn instanceof HttpsURLConnection && cfg.allowSelfSigned) {
            HttpsURLConnection https = (HttpsURLConnection) conn;
            https.setSSLSocketFactory(getPermissiveSslFactory());
            https.setHostnameVerifier((hostname, session) -> true);
        }
        conn.setConnectTimeout(8_000);
        conn.setReadTimeout(20_000);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod(method);
        conn.setRequestProperty("User-Agent", "PULSAR-Home/1.0");
        if (authHeader != null) {
            conn.setRequestProperty("Authorization", authHeader);
        }
        if (rangeStart >= 0) {
            conn.setRequestProperty("Range", "bytes=" + rangeStart + "-");
        }
        if (isPropfind) {
            conn.setRequestProperty("Depth", "1");
            conn.setRequestProperty("Content-Type", "application/xml; charset=utf-8");
            conn.setDoOutput(true);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(PROPFIND_BODY);
            }
        }
        return conn;
    }

    static List<LanServerConfig.MediaItem> parseMultiStatus(InputStream in, String baseUrl) throws IOException {
        List<LanServerConfig.MediaItem> items = new ArrayList<>();
        try {
            URI baseUri = parseUriSafe(baseUrl);
            String basePathNorm = normalizePath(baseUri.getPath());

            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setNamespaceAware(true);
            Document doc = dbf.newDocumentBuilder().parse(in);

            NodeList responses = doc.getElementsByTagNameNS("*", "response");
            for (int i = 0; i < responses.getLength(); i++) {
                Node rn = responses.item(i);
                if (!(rn instanceof Element)) continue;
                Element resp = (Element) rn;
                String href = firstTagText(resp, "href");
                if (href == null || href.trim().isEmpty()) continue;

                String displayName = firstTagText(resp, "displayname");
                String contentType = firstTagText(resp, "getcontenttype");
                String lenStr = firstTagText(resp, "getcontentlength");
                long contentLen = -1L;
                if (lenStr != null && !lenStr.trim().isEmpty()) {
                    try { contentLen = Long.parseLong(lenStr.trim()); } catch (Throwable ignored) {}
                }
                boolean isCollection = resp.getElementsByTagNameNS("*", "collection").getLength() > 0
                    || href.trim().endsWith("/");

                String resolvedUrl = resolveHref(baseUri, href.trim());
                String itemPathNorm = normalizePath(parseUriSafe(resolvedUrl).getPath());
                if (itemPathNorm.equals(basePathNorm)) continue;

                String name = (displayName != null && !displayName.trim().isEmpty())
                    ? displayName.trim() : lastPathSegmentDecoded(itemPathNorm);
                if (!name.isEmpty() && !name.startsWith(".")) {
                    items.add(new LanServerConfig.MediaItem(
                        name, resolvedUrl, isCollection, contentLen,
                        "", contentType == null ? "" : contentType.trim(), ""));
                }
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("解析 WebDAV 目录失败: " + e.getMessage(), e);
        }

        Collections.sort(items, (a, b) -> {
            if (a.directory != b.directory) return a.directory ? -1 : 1;
            return a.name.compareToIgnoreCase(b.name);
        });
        return items;
    }

    private static String firstTagText(Element parent, String localName) {
        NodeList nl = parent.getElementsByTagNameNS("*", localName);
        if (nl.getLength() == 0) return null;
        return nl.item(0).getTextContent();
    }

    private static String resolveHref(URI baseUri, String href) {
        if (href.startsWith("http://") || href.startsWith("https://")) {
            try { return parseUriSafe(href).toString(); } catch (IOException ignored) { return href; }
        }
        try {
            return baseUri.resolve(href).toString();
        } catch (Exception e) {
            // Fallback for unencoded spaces/Unicode/brackets in href
            String encoded = encodePathPreserveSlashes(href);
            try {
                return baseUri.resolve(encoded).toString();
            } catch (Exception ignored) {
                String origin = baseUri.getScheme() + "://" + baseUri.getAuthority();
                return encoded.startsWith("/") ? (origin + encoded) : (origin + "/" + encoded);
            }
        }
    }

    private static String normalizePath(String p) {
        if (p == null || p.isEmpty()) return "/";
        try {
            p = URLDecoder.decode(p.replace("+", "%2B"), "UTF-8");
        } catch (Exception ignored) {}
        while (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }

    private static String lastPathSegmentDecoded(String normPath) {
        int slash = normPath.lastIndexOf('/');
        return slash >= 0 ? normPath.substring(slash + 1) : normPath;
    }

    private static String buildDigestAuthHeader(String wwwAuth, String method, String urlStr,
                                                String user, String pass) {
        try {
            Map<String, String> params = parseAuthParams(wwwAuth.substring(7));
            String realm = params.get("realm");
            String nonce = params.get("nonce");
            if (realm == null || nonce == null) return null;
            String qop = params.get("qop");
            String opaque = params.get("opaque");
            String algo = params.getOrDefault("algorithm", "MD5");
            String digestName = algo.toUpperCase(Locale.ROOT).startsWith("SHA-256") ? "SHA-256" : "MD5";

            URI u = parseUriSafe(urlStr);
            String uri = u.getRawPath();
            if (uri == null || uri.isEmpty()) uri = "/";
            if (u.getRawQuery() != null) uri += "?" + u.getRawQuery();

            String ha1 = hexHash(digestName, user + ":" + realm + ":" + pass);
            String ha2 = hexHash(digestName, method + ":" + uri);
            String nc = String.format(Locale.ROOT, "%08x", DIGEST_NC.getAndIncrement());
            String cnonce = String.format(Locale.ROOT, "%08x", new SecureRandom().nextInt());

            String response;
            boolean useQop = qop != null && qop.contains("auth");
            if (useQop) {
                response = hexHash(digestName, ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":auth:" + ha2);
            } else {
                response = hexHash(digestName, ha1 + ":" + nonce + ":" + ha2);
            }

            StringBuilder sb = new StringBuilder("Digest ");
            sb.append("username=\"").append(user).append("\", ");
            sb.append("realm=\"").append(realm).append("\", ");
            sb.append("nonce=\"").append(nonce).append("\", ");
            sb.append("uri=\"").append(uri).append("\", ");
            sb.append("algorithm=").append(algo).append(", ");
            if (useQop) {
                sb.append("qop=auth, nc=").append(nc).append(", cnonce=\"").append(cnonce).append("\", ");
            }
            if (opaque != null) {
                sb.append("opaque=\"").append(opaque).append("\", ");
            }
            sb.append("response=\"").append(response).append('"');
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static Map<String, String> parseAuthParams(String s) {
        Map<String, String> map = new HashMap<>();
        int i = 0, n = s.length();
        while (i < n) {
            while (i < n && (s.charAt(i) == ' ' || s.charAt(i) == ',')) i++;
            int eq = s.indexOf('=', i);
            if (eq < 0) break;
            String k = s.substring(i, eq).trim().toLowerCase(Locale.ROOT);
            i = eq + 1;
            String v;
            if (i < n && s.charAt(i) == '"') {
                int end = s.indexOf('"', i + 1);
                if (end < 0) end = n;
                v = s.substring(i + 1, end);
                i = end + 1;
            } else {
                int end = s.indexOf(',', i);
                if (end < 0) end = n;
                v = s.substring(i, end).trim();
                i = end + 1;
            }
            map.put(k, v);
        }
        return map;
    }

    private static String hexHash(String algo, String input) throws Exception {
        MessageDigest md = MessageDigest.getInstance(algo);
        byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return sb.toString();
    }

    static SSLSocketFactory getPermissiveSslFactory() {
        if (permissiveSslFactory != null) return permissiveSslFactory;
        try {
            TrustManager[] tm = new TrustManager[] {
                new X509TrustManager() {
                    @Override public void checkClientTrusted(X509Certificate[] c, String a) {}
                    @Override public void checkServerTrusted(X509Certificate[] c, String a) {}
                    @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                }
            };
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, tm, new SecureRandom());
            permissiveSslFactory = sc.getSocketFactory();
        } catch (Exception ignored) {}
        return permissiveSslFactory;
    }
}
