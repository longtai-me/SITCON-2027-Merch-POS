package org.sitcon.merch.client;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.Looper;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 三層並行極速區網 NB55 探索：
 * 1. <50ms 優先直探上次連線 IP、本機網段閘道 (.1) 與 Android 熱點預設位址 (192.168.43.1)
 * 2. ~350ms 並行掃描本機 Wi-Fi /24 網段預設埠 :8081（即使會場 Wi-Fi 擋掉 mDNS 也照樣秒抓）
 * 3. 背景 NsdManager 監聽 _sitconpos._tcp. 補充友善名稱、版本與自訂埠
 */
public class LanHostDiscovery {
    public static class DiscoveredHost {
        public final String name;
        public final String ip;
        public final int port;
        public final boolean isTls;
        public final String version;

        public DiscoveredHost(String name, String ip, int port, boolean isTls, String version) {
            this.name = name;
            this.ip = ip;
            this.port = port;
            this.isTls = isTls;
            this.version = version == null ? "" : version;
        }

        public String urlString() {
            return (isTls ? "https://" : "http://") + ip + ":" + port;
        }
    }

    public interface Listener {
        void onHostsUpdated(List<DiscoveredHost> hosts, boolean scanning);
    }

    private final Context ctx;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Map<String, DiscoveredHost> foundMap = new LinkedHashMap<String, DiscoveredHost>();
    private final AtomicBoolean active = new AtomicBoolean(false);
    private ExecutorService scanPool;
    private NsdManager nsdManager;
    private NsdManager.DiscoveryListener discoveryListener;
    private final Queue<NsdServiceInfo> resolveQueue = new LinkedList<NsdServiceInfo>();
    private boolean resolvingNsd = false;
    private Listener listener;

    public LanHostDiscovery(Context context) {
        this.ctx = context.getApplicationContext();
    }

    public synchronized void start(String preferredUrl, Listener l) {
        stop();
        this.listener = l;
        foundMap.clear();
        active.set(true);
        notifyListener(true);

        startNsd();
        startFastTcpScan(preferredUrl);
    }

    public synchronized void stop() {
        active.set(false);
        if (nsdManager != null && discoveryListener != null) {
            try { nsdManager.stopServiceDiscovery(discoveryListener); } catch (Exception ignored) {}
        }
        discoveryListener = null;
        synchronized (resolveQueue) {
            resolveQueue.clear();
            resolvingNsd = false;
        }
        if (scanPool != null) {
            try { scanPool.shutdownNow(); } catch (Exception ignored) {}
            scanPool = null;
        }
    }

    private void upsert(DiscoveredHost host, boolean preferExistingMetadata) {
        synchronized (foundMap) {
            String key = host.ip + ":" + host.port;
            DiscoveredHost cur = foundMap.get(key);
            if (cur != null && preferExistingMetadata && (!cur.version.isEmpty() || !cur.name.startsWith("NB55 主機"))) {
                return;
            }
            foundMap.put(key, host);
        }
        notifyListener(active.get());
    }

    private void notifyListener(final boolean scanning) {
        final Listener l = this.listener;
        if (l == null) return;
        final List<DiscoveredHost> snap;
        synchronized (foundMap) {
            snap = new ArrayList<DiscoveredHost>(foundMap.values());
        }
        mainHandler.post(new Runnable() {
            @Override public void run() { l.onHostsUpdated(snap, scanning); }
        });
    }

    private void startNsd() {
        try {
            NsdManager mgr = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
            if (mgr == null) return;
            nsdManager = mgr;
            discoveryListener = new NsdManager.DiscoveryListener() {
                @Override public void onDiscoveryStarted(String regType) {}
                @Override public void onServiceFound(NsdServiceInfo service) {
                    if (!active.get()) return;
                    synchronized (resolveQueue) {
                        resolveQueue.offer(service);
                        if (!resolvingNsd) {
                            resolvingNsd = true;
                            resolveNextNsdLocked(mgr);
                        }
                    }
                }
                @Override public void onServiceLost(NsdServiceInfo service) {}
                @Override public void onDiscoveryStopped(String serviceType) {}
                @Override public void onStartDiscoveryFailed(String serviceType, int errorCode) {}
                @Override public void onStopDiscoveryFailed(String serviceType, int errorCode) {}
            };
            mgr.discoverServices("_sitconpos._tcp.", NsdManager.PROTOCOL_DNS_SD, discoveryListener);
        } catch (Exception ignored) {}
    }

    private void resolveNextNsdLocked(final NsdManager mgr) {
        if (!active.get()) {
            resolveQueue.clear();
            resolvingNsd = false;
            return;
        }
        NsdServiceInfo next = resolveQueue.poll();
        if (next == null) {
            resolvingNsd = false;
            return;
        }
        try {
            mgr.resolveService(next, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo si, int errorCode) {
                    synchronized (resolveQueue) { resolveNextNsdLocked(mgr); }
                }
                @Override public void onServiceResolved(NsdServiceInfo si) {
                    try {
                        if (active.get() && si.getHost() instanceof Inet4Address) {
                            String ip = si.getHost().getHostAddress();
                            if (ip != null && !ip.isEmpty() && !"127.0.0.1".equals(ip)) {
                                int port = si.getPort() > 0 ? si.getPort() : PosApiClient.DEFAULT_PORT;
                                boolean tls = true;
                                String ver = "";
                                Map<String, byte[]> attrs = si.getAttributes();
                                if (attrs != null) {
                                    byte[] tb = attrs.get("tls");
                                    if (tb != null) tls = !"0".equals(new String(tb));
                                    byte[] vb = attrs.get("ver");
                                    if (vb != null) ver = new String(vb);
                                }
                                upsert(new DiscoveredHost(si.getServiceName(), ip, port, tls, ver), false);
                            }
                        }
                    } finally {
                        synchronized (resolveQueue) { resolveNextNsdLocked(mgr); }
                    }
                }
            });
        } catch (Exception e) {
            resolveNextNsdLocked(mgr);
        }
    }

    private void startFastTcpScan(final String preferredUrl) {
        final ExecutorService pool = Executors.newFixedThreadPool(48);
        this.scanPool = pool;
        pool.execute(new Runnable() {
            @Override public void run() {
                try {
                    String localIp = getLocalWiFiIPv4();
                    int port = PosApiClient.DEFAULT_PORT;
                    String prefIp = null;
                    if (preferredUrl != null && preferredUrl.trim().length() > 0) {
                        try {
                            URL u = new URL(PosApiClient.normalizeBaseUrl(preferredUrl));
                            if (u.getPort() > 0) port = u.getPort();
                            String h = u.getHost();
                            if (h != null && h.matches("\\d+\\.\\d+\\.\\d+\\.\\d+")) prefIp = h;
                        } catch (Exception ignored) {}
                    }
                    final int targetPort = port;
                    Set<String> priority = new LinkedHashSet<String>();
                    if (prefIp != null) priority.add(prefIp);
                    String prefix = localIp != null ? subnetPrefix(localIp) : null;
                    if (prefix != null) priority.add(prefix + ".1");
                    priority.add("192.168.43.1");

                    // Phase A: priority probe (< 50ms)
                    for (final String ip : priority) {
                        if (!active.get()) return;
                        pool.execute(new Runnable() {
                            @Override public void run() { probeAndRecord(ip, targetPort, 220); }
                        });
                    }

                    // Phase B: parallel /24 subnet scan (~350ms)
                    if (prefix != null) {
                        for (int i = 1; i <= 254; i++) {
                            if (!active.get()) return;
                            final String ip = prefix + "." + i;
                            if (priority.contains(ip) || ip.equals(localIp)) continue;
                            pool.execute(new Runnable() {
                                @Override public void run() { probeAndRecord(ip, targetPort, 260); }
                            });
                        }
                    }

                    Thread.sleep(1600L);
                    if (active.get()) {
                        notifyListener(false);
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } finally {
                    pool.shutdown();
                }
            }
        });
    }

    private void probeAndRecord(String ip, int port, int timeoutMs) {
        if (!active.get()) return;
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(ip, port), timeoutMs);
            s.close();
        } catch (Exception e) {
            try { s.close(); } catch (Exception ignored) {}
            return;
        }
        if (!active.get()) return;
        boolean isTls = probeIsTls(ip, port);
        upsert(new DiscoveredHost("NB55 主機 (" + ip + ")", ip, port, isTls, ""), true);
    }

    private static boolean probeIsTls(String ip, int port) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(ip, port), 300);
            s.setSoTimeout(300);
            OutputStream os = s.getOutputStream();
            os.write(("HEAD / HTTP/1.1\r\nHost: " + ip + ":" + port + "\r\n\r\n").getBytes("ISO-8859-1"));
            os.flush();
            InputStream is = s.getInputStream();
            byte[] buf = new byte[8];
            int n = is.read(buf);
            if (n >= 4 && new String(buf, 0, 4, "ISO-8859-1").equals("HTTP")) return false;
            return true;
        } catch (Exception e) {
            return true;
        } finally {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    private static String getLocalWiFiIPv4() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces == null) return null;
            String fallback = null;
            for (NetworkInterface nif : Collections.list(ifaces)) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName();
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String ip = addr.getHostAddress();
                        if (name != null && name.startsWith("wlan")) return ip;
                        if (fallback == null) fallback = ip;
                    }
                }
            }
            return fallback;
        } catch (Exception e) {
            return null;
        }
    }

    private static String subnetPrefix(String ip) {
        String[] p = ip.split("\\.");
        return p.length == 4 ? (p[0] + "." + p[1] + "." + p[2]) : null;
    }
}
