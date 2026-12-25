package dev.pulsar.home;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.util.Log;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import javax.xml.parsers.DocumentBuilderFactory;

/**
 * Zero-dependency UPnP / DLNA MediaServer client (SSDP discovery + SOAP ContentDirectory:Browse).
 */
public final class DlnaClient {
    private static final String TAG = "PulsarDlna";
    private static final String SSDP_ADDR = "239.255.255.250";
    private static final int SSDP_PORT = 1900;
    private static final String CONTENT_DIR_SERVICE = "urn:schemas-upnp-org:service:ContentDirectory:1";

    /** Discover DLNA / UPnP MediaServers on the current Wi-Fi network. */
    public static List<LanServerConfig> discover(Context ctx, int timeoutMs) {
        List<LanServerConfig> results = new ArrayList<>();
        Set<String> seenLocations = new HashSet<>();
        WifiManager.MulticastLock mlock = null;
        try {
            if (ctx != null) {
                WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    mlock = wm.createMulticastLock("pulsar_dlna_ssdp");
                    mlock.setReferenceCounted(false);
                    mlock.acquire();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "MulticastLock unavailable: " + t.getMessage());
        }

        try (DatagramSocket sock = new DatagramSocket()) {
            sock.setSoTimeout(400);
            InetAddress group = InetAddress.getByName(SSDP_ADDR);
            String[] targets = {
                "urn:schemas-upnp-org:device:MediaServer:1",
                CONTENT_DIR_SERVICE
            };
            for (String st : targets) {
                String msg = "M-SEARCH * HTTP/1.1\r\n"
                    + "HOST: 239.255.255.250:1900\r\n"
                    + "MAN: \"ssdp:discover\"\r\n"
                    + "MX: 2\r\n"
                    + "ST: " + st + "\r\n\r\n";
                byte[] data = msg.getBytes(StandardCharsets.US_ASCII);
                sock.send(new DatagramPacket(data, data.length, group, SSDP_PORT));
            }

            long deadline = System.currentTimeMillis() + Math.max(800, timeoutMs);
            byte[] buf = new byte[4096];
            while (System.currentTimeMillis() < deadline) {
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                try {
                    sock.receive(pkt);
                    String resp = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                    String loc = extractHeader(resp, "location");
                    if (loc != null && !loc.isEmpty() && seenLocations.add(loc)) {
                        LanServerConfig cfg = fetchDeviceDescription(loc);
                        if (cfg != null) results.add(cfg);
                    }
                } catch (SocketTimeoutException ignored) {
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "SSDP discovery error: " + t.getMessage());
        } finally {
            if (mlock != null) {
                try { mlock.release(); } catch (Throwable ignored) {}
            }
        }
        return results;
    }

    /** Parse UPnP device XML to extract friendlyName and ContentDirectory controlURL. */
    static LanServerConfig fetchDeviceDescription(String locationUrl) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(locationUrl).openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(4000);
            if (conn.getResponseCode() < 200 || conn.getResponseCode() >= 300) return null;
            try (InputStream in = conn.getInputStream()) {
                return parseDeviceXml(in, locationUrl);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to fetch DLNA XML " + locationUrl + ": " + t.getMessage());
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    static LanServerConfig parseDeviceXml(InputStream in, String locationUrl) throws Exception {
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setNamespaceAware(true);
        Document doc = dbf.newDocumentBuilder().parse(in);

        String friendlyName = firstTagText(doc, "friendlyName");
        String urlBase = firstTagText(doc, "URLBase");
        String baseForResolve = (urlBase != null && !urlBase.trim().isEmpty()) ? urlBase.trim() : locationUrl;
        String resolvedControl = null;
        NodeList services = doc.getElementsByTagNameNS("*", "service");
        for (int i = 0; i < services.getLength(); i++) {
            Node sn = services.item(i);
            if (!(sn instanceof Element)) continue;
            Element svc = (Element) sn;
            String st = firstTagText(svc, "serviceType");
            String cu = firstTagText(svc, "controlURL");
            if (st != null && st.contains("ContentDirectory") && cu != null && !cu.trim().isEmpty()) {
                resolvedControl = URI.create(baseForResolve).resolve(cu.trim()).toString();
                break;
            }
        }
        if (resolvedControl == null) return null;

        URI locUri = URI.create(locationUrl);
        LanServerConfig cfg = new LanServerConfig();
        cfg.id = "dlna:" + resolvedControl;
        cfg.protocol = LanServerConfig.PROTO_DLNA;
        cfg.name = (friendlyName != null && !friendlyName.trim().isEmpty())
            ? friendlyName.trim() : ("DLNA · " + locUri.getHost());
        cfg.host = locUri.getHost() == null ? locationUrl : locUri.getHost();
        cfg.port = Math.max(0, locUri.getPort());
        cfg.dlnaControlUrl = resolvedControl;
        cfg.anonymous = true;
        cfg.discovered = true;
        return cfg;
    }

    /** Browse children of a DLNA ContentDirectory container (root objectId = "0"). */
    public static List<LanServerConfig.MediaItem> browse(LanServerConfig cfg, String objectId) throws IOException {
        String controlUrl = cfg.dlnaControlUrl;
        if (controlUrl == null || controlUrl.isEmpty()) {
            throw new IOException("缺少 DLNA ContentDirectory 控制地址");
        }
        String oid = (objectId == null || objectId.isEmpty()) ? "0" : objectId;

        List<LanServerConfig.MediaItem> all = new ArrayList<>();
        int startIndex = 0;
        final int pageSize = 200;
        for (int page = 0; page < 10; page++) {
            String soapBody = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body><u:Browse xmlns:u=\"" + CONTENT_DIR_SERVICE + "\">"
                + "<ObjectID>" + xmlEscape(oid) + "</ObjectID>"
                + "<BrowseFlag>BrowseDirectChildren</BrowseFlag>"
                + "<Filter>*</Filter>"
                + "<StartingIndex>" + startIndex + "</StartingIndex>"
                + "<RequestedCount>" + pageSize + "</RequestedCount>"
                + "<SortCriteria></SortCriteria>"
                + "</u:Browse></s:Body></s:Envelope>";

            HttpURLConnection conn = (HttpURLConnection) new URL(controlUrl).openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(12000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
            conn.setRequestProperty("SOAPACTION", "\"" + CONTENT_DIR_SERVICE + "#Browse\"");
            try {
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(soapBody.getBytes(StandardCharsets.UTF_8));
                }
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new IOException("DLNA Browse 失败: HTTP " + code);
                }
                BrowsePage bp;
                try (InputStream in = conn.getInputStream()) {
                    bp = parseSoapBrowseResponse(in);
                }
                if (bp.didlXml != null && !bp.didlXml.isEmpty()) {
                    all.addAll(parseDidlLite(bp.didlXml));
                }
                if (bp.numberReturned <= 0 || startIndex + bp.numberReturned >= bp.totalMatches) {
                    break;
                }
                startIndex += bp.numberReturned;
            } finally {
                conn.disconnect();
            }
        }

        Collections.sort(all, (a, b) -> {
            if (a.directory != b.directory) return a.directory ? -1 : 1;
            return a.name.compareToIgnoreCase(b.name);
        });
        return all;
    }

    private static final class BrowsePage {
        String didlXml = "";
        int numberReturned = 0;
        int totalMatches = 0;
    }

    static BrowsePage parseSoapBrowseResponse(InputStream in) throws IOException {
        BrowsePage bp = new BrowsePage();
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setNamespaceAware(true);
            Document doc = dbf.newDocumentBuilder().parse(in);
            String res = firstTagText(doc, "Result");
            if (res != null) bp.didlXml = res;
            String nr = firstTagText(doc, "NumberReturned");
            if (nr != null) try { bp.numberReturned = Integer.parseInt(nr.trim()); } catch (Throwable ignored) {}
            String tm = firstTagText(doc, "TotalMatches");
            if (tm != null) try { bp.totalMatches = Integer.parseInt(tm.trim()); } catch (Throwable ignored) {}
        } catch (Exception e) {
            throw new IOException("解析 DLNA SOAP 响应失败: " + e.getMessage(), e);
        }
        return bp;
    }

    static List<LanServerConfig.MediaItem> parseDidlLite(String didlXml) throws IOException {
        List<LanServerConfig.MediaItem> out = new ArrayList<>();
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setNamespaceAware(true);
            Document doc = dbf.newDocumentBuilder().parse(new InputSource(new StringReader(didlXml)));

            NodeList containers = doc.getElementsByTagNameNS("*", "container");
            for (int i = 0; i < containers.getLength(); i++) {
                Node cn = containers.item(i);
                if (!(cn instanceof Element)) continue;
                Element c = (Element) cn;
                String id = c.getAttribute("id");
                String title = firstTagText(c, "title");
                if (id != null && !id.isEmpty()) {
                    out.add(new LanServerConfig.MediaItem(
                        (title != null && !title.trim().isEmpty()) ? title.trim() : id,
                        id, true, -1L, "", "", ""));
                }
            }

            NodeList items = doc.getElementsByTagNameNS("*", "item");
            for (int i = 0; i < items.getLength(); i++) {
                Node inNode = items.item(i);
                if (!(inNode instanceof Element)) continue;
                Element it = (Element) inNode;
                String id = it.getAttribute("id");
                String title = firstTagText(it, "title");
                String bestUrl = "";
                String bestMime = "";
                long bestSize = -1L;

                boolean bestIsVideo = false;
                NodeList resList = it.getElementsByTagNameNS("*", "res");
                for (int j = 0; j < resList.getLength(); j++) {
                    Node rn = resList.item(j);
                    if (!(rn instanceof Element)) continue;
                    Element resEl = (Element) rn;
                    String url = resEl.getTextContent() == null ? "" : resEl.getTextContent().trim();
                    String protoInfo = resEl.getAttribute("protocolInfo");
                    String sizeStr = resEl.getAttribute("size");
                    if (url.isEmpty()) continue;
                    boolean isVideo = protoInfo != null && protoInfo.toLowerCase(Locale.ROOT).contains("video");
                    long parsedSize = -1L;
                    if (sizeStr != null && !sizeStr.isEmpty()) {
                        try { parsedSize = Long.parseLong(sizeStr.trim()); } catch (Throwable ignored) {}
                    }
                    boolean better = bestUrl.isEmpty()
                        || (isVideo && !bestIsVideo)
                        || (isVideo && bestIsVideo && parsedSize > bestSize);
                    if (better) {
                        bestUrl = url;
                        bestIsVideo = isVideo;
                        bestMime = extractMimeFromProtocolInfo(protoInfo);
                        bestSize = parsedSize;
                    }
                }
                if (!bestUrl.isEmpty()) {
                    out.add(new LanServerConfig.MediaItem(
                        (title != null && !title.trim().isEmpty()) ? title.trim() : id,
                        id, false, bestSize, bestUrl, bestMime, ""));
                }
            }
        } catch (Exception e) {
            throw new IOException("解析 DLNA DIDL-Lite 失败: " + e.getMessage(), e);
        }
        return out;
    }

    private static String firstTagText(Document doc, String localName) {
        NodeList nl = doc.getElementsByTagNameNS("*", localName);
        return nl.getLength() > 0 ? nl.item(0).getTextContent() : null;
    }

    private static String firstTagText(Element el, String localName) {
        NodeList nl = el.getElementsByTagNameNS("*", localName);
        return nl.getLength() > 0 ? nl.item(0).getTextContent() : null;
    }

    private static String extractMimeFromProtocolInfo(String protoInfo) {
        if (protoInfo == null || protoInfo.isEmpty()) return "";
        String[] parts = protoInfo.split(":");
        return parts.length >= 3 ? parts[2] : "";
    }

    private static String extractHeader(String raw, String headerLower) {
        String[] lines = raw.split("\r?\n");
        for (String line : lines) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().toLowerCase(Locale.ROOT).equals(headerLower)) {
                return line.substring(colon + 1).trim();
            }
        }
        return null;
    }

    private static String xmlEscape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    // Convenience helper for unit tests passing raw bytes
    static List<LanServerConfig.MediaItem> parseDidlLiteBytes(byte[] bytes) throws IOException {
        return parseDidlLite(new String(bytes, StandardCharsets.UTF_8));
    }

    static LanServerConfig parseDeviceXmlBytes(byte[] bytes, String locationUrl) throws Exception {
        return parseDeviceXml(new ByteArrayInputStream(bytes), locationUrl);
    }
}
