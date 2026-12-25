package dev.pulsar.home;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.util.Log;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Automatic LAN media device discovery combining:
 * 1) UPnP/DLNA SSDP multicast (239.255.255.250:1900)
 * 2) Android NsdManager mDNS/Bonjour (_smb._tcp., _webdav._tcp., _webdavs._tcp., _ftp._tcp.)
 * 3) Fast concurrent /24 subnet TCP port probe (445 SMB, 5244 AList/WebDAV, 5005/5006 NAS WebDAV, 21 FTP)
 */
public final class LanScanner {
    private static final String TAG = "PulsarLanScan";

    public interface Callback {
        void onScanFinished(List<LanServerConfig> discovered);
    }

    public static void scanAsync(Context ctx, Callback cb) {
        final Context appCtx = ctx.getApplicationContext();
        Thread t = new Thread(() -> {
            List<LanServerConfig> found = scanBlocking(appCtx);
            if (cb != null) cb.onScanFinished(found);
        }, "PulsarLanScanner");
        t.setDaemon(true);
        t.start();
    }

    public static List<LanServerConfig> scanBlocking(Context ctx) {
        Map<String, LanServerConfig> found = new ConcurrentHashMap<>();
        CountDownLatch allDone = new CountDownLatch(3);

        // 1. DLNA / UPnP SSDP
        Thread dlnaThread = new Thread(() -> {
            try {
                for (LanServerConfig c : DlnaClient.discover(ctx, 2200)) {
                    putUnique(found, c);
                }
            } catch (Throwable t) {
                Log.w(TAG, "DLNA scan failed: " + t.getMessage());
            } finally {
                allDone.countDown();
            }
        }, "LanScan-DLNA");
        dlnaThread.start();

        // 2. mDNS / Bonjour via NsdManager
        Thread mdnsThread = new Thread(() -> {
            try {
                discoverMdns(ctx, found, 2200);
            } catch (Throwable t) {
                Log.w(TAG, "mDNS scan failed: " + t.getMessage());
            } finally {
                allDone.countDown();
            }
        }, "LanScan-mDNS");
        mdnsThread.start();

        // 3. Fast /24 subnet port scan for Windows/NAS/AList
        Thread subnetThread = new Thread(() -> {
            try {
                scanLocalSubnet(found);
            } catch (Throwable t) {
                Log.w(TAG, "Subnet scan failed: " + t.getMessage());
            } finally {
                allDone.countDown();
            }
        }, "LanScan-Subnet");
        subnetThread.start();

        try {
            allDone.await(4500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {}

        List<LanServerConfig> out = new ArrayList<>(found.values());
        Collections.sort(out, (a, b) -> {
            int p = a.protocol.compareTo(b.protocol);
            if (p != 0) return p;
            return a.displayTitle().compareToIgnoreCase(b.displayTitle());
        });
        return out;
    }

    private static void putUnique(Map<String, LanServerConfig> map, LanServerConfig c) {
        if (c == null || c.host == null || c.host.isEmpty()) return;
        String key = c.protocol + "|" + c.host + "|" + c.effectivePort();
        LanServerConfig existing = map.get(key);
        // Prefer richer names (e.g. mDNS friendly name over raw IP from port scan)
        if (existing == null || (existing.name.startsWith(existing.protocolLabel()) && !c.name.startsWith(c.protocolLabel()))) {
            map.put(key, c);
        }
    }

    private static void discoverMdns(Context ctx, Map<String, LanServerConfig> found, int durationMs) {
        NsdManager nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
        if (nsd == null) return;

        String[][] types = {
            { "_smb._tcp.",     LanServerConfig.PROTO_SMB },
            { "_webdav._tcp.",  LanServerConfig.PROTO_WEBDAV },
            { "_webdavs._tcp.", LanServerConfig.PROTO_WEBDAVS },
            { "_ftp._tcp.",     LanServerConfig.PROTO_FTP },
        };
        List<NsdManager.DiscoveryListener> listeners = new ArrayList<>();
        for (String[] spec : types) {
            final String svcType = spec[0];
            final String proto = spec[1];
            NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
                @Override public void onStartDiscoveryFailed(String t, int e) {}
                @Override public void onStopDiscoveryFailed(String t, int e) {}
                @Override public void onDiscoveryStarted(String t) {}
                @Override public void onDiscoveryStopped(String t) {}
                @Override public void onServiceLost(NsdServiceInfo info) {}
                @Override public void onServiceFound(NsdServiceInfo info) {
                    try {
                        nsd.resolveService(info, new NsdManager.ResolveListener() {
                            @Override public void onResolveFailed(NsdServiceInfo si, int e) {}
                            @Override public void onServiceResolved(NsdServiceInfo si) {
                                InetAddress host = si.getHost();
                                if (host == null) return;
                                String ip = host.getHostAddress();
                                if (ip == null || ip.isEmpty()) return;
                                LanServerConfig c = new LanServerConfig();
                                c.id = "mdns:" + proto + ":" + ip + ":" + si.getPort();
                                c.protocol = proto;
                                c.name = si.getServiceName() != null ? si.getServiceName() : (proto.toUpperCase() + " · " + ip);
                                c.host = ip;
                                c.port = si.getPort();
                                c.anonymous = true;
                                c.discovered = true;
                                putUnique(found, c);
                            }
                        });
                    } catch (Throwable ignored) {}
                }
            };
            try {
                nsd.discoverServices(svcType, NsdManager.PROTOCOL_DNS_SD, dl);
                listeners.add(dl);
            } catch (Throwable ignored) {}
        }

        try { Thread.sleep(durationMs); } catch (InterruptedException ignored) {}
        for (NsdManager.DiscoveryListener dl : listeners) {
            try { nsd.stopServiceDiscovery(dl); } catch (Throwable ignored) {}
        }
    }

    private static void scanLocalSubnet(Map<String, LanServerConfig> found) {
        String localIp = getLocalWifiIpv4();
        if (localIp == null) return;
        int lastDot = localIp.lastIndexOf('.');
        if (lastDot < 0) return;
        String prefix = localIp.substring(0, lastDot + 1);
        int selfOctet = -1;
        try { selfOctet = Integer.parseInt(localIp.substring(lastDot + 1)); } catch (Throwable ignored) {}

        // Ports: SMB 445, AList WebDAV 5244, NAS WebDAV 5005, NAS WebDAVS 5006, FTP 21
        final int[] ports = { 445, 5244, 5005, 5006, 21 };
        ExecutorService pool = Executors.newFixedThreadPool(36);
        try {
            for (int i = 1; i <= 254; i++) {
                if (i == selfOctet) continue;
                final String ip = prefix + i;
                pool.execute(() -> {
                    for (int port : ports) {
                        if (probeTcp(ip, port, 160)) {
                            LanServerConfig c = new LanServerConfig();
                            c.host = ip;
                            c.port = port;
                            c.anonymous = true;
                            c.discovered = true;
                            if (port == 445) {
                                c.protocol = LanServerConfig.PROTO_SMB;
                                c.name = "SMB · " + ip;
                            } else if (port == 5244) {
                                c.protocol = LanServerConfig.PROTO_WEBDAV;
                                c.shareOrPath = "/dav";
                                c.name = "AList/WebDAV · " + ip;
                            } else if (port == 5005) {
                                c.protocol = LanServerConfig.PROTO_WEBDAV;
                                c.name = "WebDAV · " + ip;
                            } else if (port == 5006) {
                                c.protocol = LanServerConfig.PROTO_WEBDAVS;
                                c.name = "WebDAVS · " + ip;
                            } else {
                                c.protocol = LanServerConfig.PROTO_FTP;
                                c.name = "FTP · " + ip;
                            }
                            c.id = "scan:" + c.protocol + ":" + ip + ":" + port;
                            putUnique(found, c);
                        }
                    }
                });
            }
            pool.shutdown();
            pool.awaitTermination(3200, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
        } finally {
            pool.shutdownNow();
        }
    }

    private static boolean probeTcp(String ip, int port, int timeoutMs) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(ip, port), timeoutMs);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static String getLocalWifiIpv4() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            String fallback = null;
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                String name = ni.getName().toLowerCase();
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && addr.isSiteLocalAddress()) {
                        String ip = addr.getHostAddress();
                        if (name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("en")) {
                            return ip;
                        }
                        if (fallback == null) fallback = ip;
                    }
                }
            }
            return fallback;
        } catch (Throwable t) {
            return null;
        }
    }
}
