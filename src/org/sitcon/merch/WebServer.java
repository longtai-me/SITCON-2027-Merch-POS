package org.sitcon.merch;

import android.graphics.Bitmap;
import android.util.Log;

import org.json.JSONArray;
import org.sitcon.merch.b1.EscPosRaster;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSocket;

/** SITCON 2027 紀念品攤位內嵌 HTTP/1.1 網頁主機（預設埠 8081，零第三方依賴，含完整安全防護）。 */
public class WebServer {
    private static final String TAG = "SitconWeb";
    private static final int MAX_HEADER_BYTES = 16 * 1024;
    private static final int MAX_BODY_BYTES = 512 * 1024;
    private static final int MAX_AUTH_BODY_BYTES = 4 * 1024;
    private static final long HEADER_READ_DEADLINE_MS = 5000L;
    private static final long BODY_READ_DEADLINE_MS = 15000L;
    private static final int MAX_CONNS_PER_IP = 6;
    private static final int PIN_FAIL_LOCK_1 = 5;
    private static final int PIN_FAIL_LOCK_2 = 10;
    private static final long PIN_LOCK_1_MS = 60 * 1000L;
    private static final long PIN_LOCK_2_MS = 5 * 60 * 1000L;
    private static final int EXT_REQ_PER_MIN = 60;
    private static final long EXT_HMAC_SKEW_SEC = 60L;
    private static final long EXT_NONCE_TTL_MS = 150 * 1000L;
    private static final int EXT_NONCE_MAX_CACHE = 4096;
    private static final int MAX_SYNC_WAITERS = 4;
    private static final long SEC_LOG_COOLDOWN_MS = 60 * 1000L;

    private static final Set<String> SINGLE_VALUE_HEADERS = new java.util.HashSet<String>(java.util.Arrays.asList(
            "host", "content-length", "transfer-encoding", "origin", "sec-fetch-site",
            "content-type", "authorization", "x-api-key", "x-signature", "x-timestamp",
            "x-nonce", "cookie", "x-requested-with", "idempotency-key"
    ));

    private final AppCore core;
    private volatile ServerSocket serverSocket;
    private volatile ExecutorService pool;
    private volatile java.util.concurrent.ScheduledExecutorService tlsWatchdog;
    private volatile Thread acceptThread;
    private volatile boolean running;
    private volatile boolean tlsActive;
    private volatile int port;
    private final AtomicInteger activeSyncWaiters = new AtomicInteger(0);
    private final Object secLogLock = new Object();
    private final Map<String, Long> secLogThrottle = new LinkedHashMap<String, Long>();

    private final Object ipConnLock = new Object();
    private final Map<String, AtomicInteger> activeConnsByIp = new HashMap<String, AtomicInteger>();

    private static class FailBucket {
        int count;
        long lockedUntil;
        long lastFailAt;
    }

    private static class WindowBucket {
        long windowStart;
        int count;
    }

    private final Object pinRateLock = new Object();
    private final Map<String, FailBucket> pinFailures = new LinkedHashMap<String, FailBucket>();
    private final Set<String> pinAuthInFlight = new HashSet<String>();
    private final Semaphore pinAuthSlots = new Semaphore(2, true);
    private final Semaphore rasterRenderLock = new Semaphore(1, true);
    private final Object auditThrottleLock = new Object();
    private final Map<String, Long> auditThrottleMap = new LinkedHashMap<String, Long>();

    private void auditThrottled(String actor, String source, String action, String detail) {
        long now = System.currentTimeMillis();
        String key = action + "|" + source;
        synchronized (auditThrottleLock) {
            Long prev = auditThrottleMap.get(key);
            if (prev != null && now - prev.longValue() < 15000L) return;
            if (auditThrottleMap.size() > 128) auditThrottleMap.clear();
            auditThrottleMap.put(key, now);
        }
        core.audit(actor, source, action, detail);
    }

    private final Object extRateLock = new Object();
    private final Map<String, FailBucket> extAuthFailures = new LinkedHashMap<String, FailBucket>();
    private final Set<String> extAuthInFlight = new HashSet<String>();
    private final Map<String, WindowBucket> extReqQuota = new LinkedHashMap<String, WindowBucket>();
    private final Map<String, Long> extSeenNonces = new LinkedHashMap<String, Long>();

    private final ConcurrentHashMap<String, byte[]> assetCache = new ConcurrentHashMap<String, byte[]>();

    private static class HttpStatusException extends IOException {
        final int status;
        final String clientMessage;
        HttpStatusException(int status, String clientMessage) {
            super(clientMessage);
            this.status = status;
            this.clientMessage = clientMessage;
        }
    }

    public WebServer(AppCore core) { this.core = core; }

    public boolean isRunning() { return running && serverSocket != null && !serverSocket.isClosed(); }
    public boolean isTlsActive() { return tlsActive && isRunning(); }
    public int getPort() { return port; }

    public synchronized void start(int preferredPort) throws Exception {
        start(preferredPort, false, null);
    }

    public synchronized void start(int preferredPort, boolean useTls, LocalTls.TlsBundle tlsBundle) throws Exception {
        if (isRunning()) return;
        SSLServerSocketFactory ssf = null;
        if (useTls) {
            if (tlsBundle == null) throw new IOException("缺少本機 HTTPS 憑證");
            SSLContext sc = LocalTls.createSslContext(tlsBundle);
            ssf = sc.getServerSocketFactory();
        }
        ServerSocket ss = null;
        IOException lastErr = null;
        for (int p = preferredPort; p <= preferredPort + 10; p++) {
            try {
                ServerSocket cand;
                if (useTls) {
                    SSLServerSocket tlsSock = (SSLServerSocket) ssf.createServerSocket();
                    tlsSock.setReuseAddress(true);
                    LocalTls.hardenServerSocket(tlsSock);
                    tlsSock.bind(new InetSocketAddress("0.0.0.0", p), 32);
                    cand = tlsSock;
                } else {
                    cand = new ServerSocket();
                    cand.setReuseAddress(true);
                    cand.bind(new InetSocketAddress("0.0.0.0", p), 32);
                }
                ss = cand;
                port = p;
                break;
            } catch (IOException e) {
                lastErr = e;
            }
        }
        if (ss == null) throw lastErr != null ? lastErr : new IOException("無法綁定網頁連接埠");
        serverSocket = ss;
        tlsActive = useTls;
        ThreadPoolExecutor tpe = new ThreadPoolExecutor(20, 20, 30L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(8), new ThreadPoolExecutor.AbortPolicy());
        tpe.allowCoreThreadTimeOut(true);
        pool = tpe;
        tlsWatchdog = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        running = true;
        acceptThread = new Thread(new Runnable() {
            @Override public void run() { acceptLoop(); }
        }, "SitconWebAccept");
        acceptThread.start();
    }

    public synchronized void stop() {
        running = false;
        tlsActive = false;
        if (serverSocket != null) { try { serverSocket.close(); } catch (Exception ignored) {} serverSocket = null; }
        if (pool != null) { try { pool.shutdownNow(); } catch (Exception ignored) {} pool = null; }
        if (tlsWatchdog != null) { try { tlsWatchdog.shutdownNow(); } catch (Exception ignored) {} tlsWatchdog = null; }
        synchronized (ipConnLock) { activeConnsByIp.clear(); }
    }

    private void acceptLoop() {
        while (running && serverSocket != null && !serverSocket.isClosed()) {
            try {
                final Socket s = serverSocket.accept();
                ExecutorService p = pool;
                if (!running || p == null) { closeQuiet(s); break; }
                final String ip = extractSocketIp(s);
                // 若所有啟用通道皆已設白名單且來源 IP 全數不符，在進入執行緒池與 TLS 握手前即刻丟棄
                if (!core.isWebIpAllowed(ip) && !(core.extApiEnabled() && core.isExtApiIpAllowed(ip))) {
                    logSecurityThrottled("NET", ip, "IP_PRE_DENIED", "拒絕非白名單來源連線");
                    closeQuiet(s);
                    continue;
                }
                if (!acquireIpSlot(ip)) {
                    closeQuiet(s);
                    continue;
                }
                try {
                    p.submit(new Runnable() {
                        @Override public void run() {
                            try { handleClient(s, ip); } finally { releaseIpSlot(ip); }
                        }
                    });
                } catch (RejectedExecutionException rej) {
                    releaseIpSlot(ip);
                    closeQuiet(s);
                }
            } catch (IOException e) {
                if (running) Log.w(TAG, "Accept error: " + e.getMessage());
            }
        }
    }

    private static String extractSocketIp(Socket s) {
        if (s != null && s.getInetAddress() != null && s.getInetAddress().getHostAddress() != null) {
            String h = s.getInetAddress().getHostAddress();
            int pct = h.indexOf('%');
            return (pct >= 0 ? h.substring(0, pct) : h).trim();
        }
        return "";
    }

    private boolean acquireIpSlot(String ip) {
        synchronized (ipConnLock) {
            AtomicInteger cnt = activeConnsByIp.get(ip);
            if (cnt == null) {
                if (activeConnsByIp.size() > 128) return false;
                cnt = new AtomicInteger(0);
                activeConnsByIp.put(ip, cnt);
            }
            if (cnt.get() >= MAX_CONNS_PER_IP) return false;
            cnt.incrementAndGet();
            return true;
        }
    }

    private void releaseIpSlot(String ip) {
        synchronized (ipConnLock) {
            AtomicInteger cnt = activeConnsByIp.get(ip);
            if (cnt != null && cnt.decrementAndGet() <= 0) activeConnsByIp.remove(ip);
        }
    }

    private static class HttpReq {
        String method, path, rawTarget = "", clientIp = "";
        int contentLength = 0;
        boolean bodyLoaded = false;
        Map<String, String> query = new HashMap<String, String>();
        Map<String, String> headers = new HashMap<String, String>();
        Map<String, String> cookies = new HashMap<String, String>();
        byte[] body = new byte[0];
    }

    private void handleClient(Socket sock, String clientIp) {
        BufferedInputStream in = null;
        HttpReq req = null;
        try {
            sock.setSoTimeout(5000);
            if (sock instanceof SSLSocket) {
                java.util.concurrent.ScheduledFuture<?> wd = null;
                if (tlsWatchdog != null) {
                    final Socket targetSock = sock;
                    wd = tlsWatchdog.schedule(new Runnable() {
                        @Override public void run() { closeQuiet(targetSock); }
                    }, 5000L, TimeUnit.MILLISECONDS);
                }
                try {
                    ((SSLSocket) sock).startHandshake();
                } finally {
                    if (wd != null) wd.cancel(false);
                }
            }
            in = new BufferedInputStream(sock.getInputStream(), 8192);
            OutputStream out = sock.getOutputStream();
            try {
                // 先只讀請求列與標頭（含總時間上限防 Slowloris），驗證通過後才依端點讀取 Body
                req = readHeaders(in, sock);
            } catch (HttpStatusException he) {
                sendJson(out, he.status, errJson(he.clientMessage));
                return;
            }
            if (req == null) return;
            req.clientIp = clientIp;

            // 1. Host 標頭驗證（含埠號）：防範 DNS Rebinding 攻擊
            if (!isValidHostHeader(req)) {
                sendJson(out, 403, errJson("不允許的主機位址"));
                return;
            }
            // 2. 禁止跨站預檢（不開放 CORS）
            if ("OPTIONS".equals(req.method)) {
                sendJson(out, 405, errJson("Method Not Allowed"));
                return;
            }
            // 3. 狀態變更請求同源驗證（Origin + Sec-Fetch-Site 防 CSRF）
            if (!"GET".equals(req.method) && !"HEAD".equals(req.method) && !isSameOriginRequest(req)) {
                sendJson(out, 403, errJson("拒絕跨站請求"));
                return;
            }
            route(req, in, sock, out);
        } catch (SSLException se) {
            Log.d(TAG, "TLS handshake rejected from " + clientIp + ": " + se.getMessage());
        } catch (Exception e) {
            Log.w(TAG, "Client error: " + e.getMessage());
        } finally {
            drainUnreadBodyQuiet(sock, in, req);
            closeQuiet(sock);
        }
    }

    /** 早期回傳 401/403 等錯誤且未讀 Body 時，於總牆鐘上限 300ms 內排空小量殘留請求本體，避免核心送出 TCP RST 同時防慢速滴流佔線。 */
    private static void drainUnreadBodyQuiet(Socket sock, BufferedInputStream in, HttpReq req) {
        if (sock == null || in == null || req == null || req.bodyLoaded) return;
        int rem = req.contentLength;
        if (rem <= 0 || rem > 65536) return;
        try {
            long deadline = System.currentTimeMillis() + 300L;
            byte[] buf = new byte[Math.min(rem, 4096)];
            while (rem > 0) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0L) break;
                sock.setSoTimeout((int) Math.max(1L, left));
                int n = in.read(buf, 0, Math.min(buf.length, rem));
                if (n <= 0) break;
                rem -= n;
            }
        } catch (Exception ignored) {
        }
    }

    private HttpReq readHeaders(BufferedInputStream in, Socket sock) throws IOException {
        long deadline = System.currentTimeMillis() + HEADER_READ_DEADLINE_MS;
        ByteArrayOutputStream hdrBuf = new ByteArrayOutputStream(1024);
        int state = 0, b, readCount = 0;
        while (true) {
            // 每次即將阻塞讀取前（或每 512 bytes）精準重算剩餘截止時間，徹底阻斷 Slowloris 慢速滴流繞過
            if (in.available() == 0 || (readCount & 511) == 0) {
                long rem = deadline - System.currentTimeMillis();
                if (rem <= 0L) throw new HttpStatusException(408, "請求標頭逾時");
                sock.setSoTimeout((int) Math.min(HEADER_READ_DEADLINE_MS, Math.max(200L, rem)));
            }
            try {
                b = in.read();
            } catch (java.net.SocketTimeoutException ste) {
                throw new HttpStatusException(408, "請求標頭逾時");
            }
            if (b == -1) break;
            readCount++;
            hdrBuf.write(b);
            if (hdrBuf.size() > MAX_HEADER_BYTES) throw new HttpStatusException(431, "請求標頭過大");
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') break;
            else state = (b == '\r') ? 1 : 0;
        }
        if (hdrBuf.size() == 0) return null;
        if (state != 3) throw new HttpStatusException(400, "HTTP 標頭不完整");

        String[] lines = new String(hdrBuf.toByteArray(), "ISO-8859-1").split("\r\n");
        if (lines.length == 0) return null;
        String[] parts = lines[0].split(" ");
        if (parts.length < 2) return null;

        HttpReq req = new HttpReq();
        req.method = parts[0].toUpperCase(Locale.US);
        String rawTarget = parts[1];
        if (rawTarget.length() > 2048) throw new HttpStatusException(414, "請求網址過長");
        req.rawTarget = rawTarget;
        int qIdx = rawTarget.indexOf('?');
        if (qIdx >= 0) {
            req.path = rawTarget.substring(0, qIdx);
            parseQuery(rawTarget.substring(qIdx + 1), req.query);
        } else {
            req.path = rawTarget;
        }
        for (int i = 1; i < lines.length; i++) {
            int col = lines[i].indexOf(':');
            if (col <= 0) continue;
            String k = lines[i].substring(0, col).trim().toLowerCase(Locale.US);
            String v = lines[i].substring(col + 1).trim();
            if (SINGLE_VALUE_HEADERS.contains(k) && req.headers.containsKey(k)) {
                throw new HttpStatusException(400, "偵測到重複的關鍵 HTTP 標頭：" + k);
            }
            req.headers.put(k, v);
        }
        if (req.headers.containsKey("transfer-encoding")) {
            throw new HttpStatusException(400, "不支援的傳輸編碼");
        }
        if (req.headers.containsKey("content-length")) {
            int cl;
            try {
                cl = Integer.parseInt(req.headers.get("content-length"));
            } catch (Exception e) {
                throw new HttpStatusException(400, "無效的 Content-Length");
            }
            if (cl < 0) throw new HttpStatusException(400, "無效的 Content-Length");
            req.contentLength = cl;
        }
        String cookieHdr = req.headers.get("cookie");
        if (cookieHdr != null && cookieHdr.length() > 0) {
            parseCookies(cookieHdr, req.cookies);
        }
        return req;
    }

    /** 驗證通過後才依實際收到的資料漸進式配置記憶體讀取 Body（避免假 Content-Length 預佔記憶體），並以總截止時間防 Slowloris。 */
    private byte[] ensureBodyRead(HttpReq req, BufferedInputStream in, Socket sock, int maxBytes) throws IOException {
        if (req.bodyLoaded) return req.body;
        if (req.contentLength > maxBytes) throw new HttpStatusException(413, "請求內容過大");
        if (req.contentLength == 0) {
            req.body = new byte[0];
            req.bodyLoaded = true;
            return req.body;
        }
        long deadline = System.currentTimeMillis() + BODY_READ_DEADLINE_MS;
        ByteArrayOutputStream bo = new ByteArrayOutputStream(Math.min(req.contentLength, 4096));
        byte[] chunk = new byte[4096];
        int totalRead = 0;
        while (totalRead < req.contentLength) {
            long rem = deadline - System.currentTimeMillis();
            if (rem <= 0L) throw new HttpStatusException(408, "請求內容傳輸逾時");
            sock.setSoTimeout((int) Math.min(BODY_READ_DEADLINE_MS, Math.max(200L, rem)));
            int toRead = Math.min(chunk.length, req.contentLength - totalRead);
            int n;
            try {
                n = in.read(chunk, 0, toRead);
            } catch (java.net.SocketTimeoutException ste) {
                throw new HttpStatusException(408, "請求內容傳輸逾時");
            }
            if (n < 0) break;
            bo.write(chunk, 0, n);
            totalRead += n;
        }
        if (totalRead < req.contentLength) {
            throw new HttpStatusException(400, "請求內容不完整");
        }
        req.body = bo.toByteArray();
        req.bodyLoaded = true;
        return req.body;
    }

    private static void parseCookies(String hdr, Map<String, String> out) {
        for (String pair : hdr.split(";")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String k = pair.substring(0, eq).trim();
            String v = pair.substring(eq + 1).trim();
            if (k.length() > 0 && !out.containsKey(k)) out.put(k, v);
        }
    }

    private boolean isValidHostHeader(HttpReq req) {
        String host = req.headers.get("host");
        if (host == null || host.trim().length() == 0) return false;
        String h = host.trim().toLowerCase(Locale.US);
        String hostOnly;
        int parsedPort = -1;
        if (h.startsWith("[")) {
            int end = h.indexOf(']');
            if (end <= 1) return false;
            hostOnly = h.substring(1, end);
            if (end + 1 < h.length()) {
                if (h.charAt(end + 1) != ':') return false;
                try { parsedPort = Integer.parseInt(h.substring(end + 2)); } catch (Exception e) { return false; }
            }
        } else {
            int col = h.indexOf(':');
            if (col >= 0) {
                if (h.indexOf(':', col + 1) >= 0) return false;
                hostOnly = h.substring(0, col);
                try { parsedPort = Integer.parseInt(h.substring(col + 1)); } catch (Exception e) { return false; }
            } else {
                hostOnly = h;
            }
        }
        if (hostOnly.length() == 0) return false;
        int expectedDefaultPort = tlsActive ? 443 : 80;
        if (parsedPort >= 0) {
            if (parsedPort != this.port) return false;
        } else if (this.port != expectedDefaultPort) {
            return false;
        }
        Set<String> localIps = core.getLocalIpSet();
        return localIps.contains(hostOnly);
    }

    private boolean isSameOriginRequest(HttpReq req) {
        String fetchSite = req.headers.get("sec-fetch-site");
        if (fetchSite != null && fetchSite.length() > 0) {
            String fs = fetchSite.trim().toLowerCase(Locale.US);
            if (!"same-origin".equals(fs) && !"none".equals(fs)) return false;
        }
        String origin = req.headers.get("origin");
        if (origin != null && origin.length() > 0) {
            String host = req.headers.get("host");
            if (host == null || host.trim().length() == 0) return false;
            try {
                URI u = new URI(origin.trim());
                if (tlsActive) {
                    if (!"https".equalsIgnoreCase(u.getScheme())) return false;
                } else {
                    if (!"http".equalsIgnoreCase(u.getScheme()) && !"https".equalsIgnoreCase(u.getScheme())) return false;
                }
                String oHost = u.getHost();
                if (oHost == null) return false;
                String oAuthority = u.getPort() > 0 ? (oHost + ":" + u.getPort()) : oHost;
                if (!oAuthority.equalsIgnoreCase(host.trim())) return false;
            } catch (Exception e) {
                return false;
            }
        }
        return true;
    }

    /** 僅依來源 IP 鎖定 PIN 暴力破解（不設全域鎖定，避免惡意裝置阻斷交班新筆電輸入 PIN）。 */
    private long getPinLockRemainingSec(String ip) {
        long now = System.currentTimeMillis();
        synchronized (pinRateLock) {
            FailBucket b = pinFailures.get(ip);
            if (b != null && b.lockedUntil > now) {
                return Math.max(1L, (b.lockedUntil - now + 999L) / 1000L);
            }
            return 0L;
        }
    }

    private long recordPinFailure(String ip) {
        long now = System.currentTimeMillis();
        synchronized (pinRateLock) {
            if (pinFailures.size() >= 256) {
                java.util.Iterator<Map.Entry<String, FailBucket>> it = pinFailures.entrySet().iterator();
                while (it.hasNext()) {
                    FailBucket fb = it.next().getValue();
                    if (now - fb.lastFailAt > 10 * 60 * 1000L && fb.lockedUntil <= now) it.remove();
                }
                if (pinFailures.size() >= 256) {
                    java.util.Iterator<String> first = pinFailures.keySet().iterator();
                    if (first.hasNext()) { first.next(); first.remove(); }
                }
            }
            FailBucket b = pinFailures.get(ip);
            if (b == null || now - b.lastFailAt > 10 * 60 * 1000L) {
                b = new FailBucket();
                pinFailures.put(ip, b);
            }
            b.count++;
            b.lastFailAt = now;
            if (b.count >= PIN_FAIL_LOCK_2) {
                b.lockedUntil = now + PIN_LOCK_2_MS;
            } else if (b.count >= PIN_FAIL_LOCK_1) {
                b.lockedUntil = now + PIN_LOCK_1_MS;
            }
            long waitMs = b.lockedUntil - now;
            return waitMs > 0 ? Math.max(1L, (waitMs + 999L) / 1000L) : 0L;
        }
    }

    private boolean tryEnterInFlight(Set<String> set, Object lock, String ip) {
        String key = ip == null ? "" : ip;
        synchronized (lock) {
            if (set.size() >= 256 || set.contains(key)) return false;
            set.add(key);
            return true;
        }
    }

    private void leaveInFlight(Set<String> set, Object lock, String ip) {
        String key = ip == null ? "" : ip;
        synchronized (lock) {
            set.remove(key);
        }
    }

    private void clearPinFailures(String ip) {
        synchronized (pinRateLock) {
            pinFailures.remove(ip);
        }
    }

    /** 僅依來源 IP 鎖定外部 API 暴力破解，避免單一惡意 IP 透過全域鎖定誤殺合法的外部庫存／折扣碼伺服器。 */
    private long getExtLockRemainingSec(String ip) {
        long now = System.currentTimeMillis();
        synchronized (extRateLock) {
            FailBucket b = extAuthFailures.get(ip);
            if (b != null && b.lockedUntil > now) {
                return Math.max(1L, (b.lockedUntil - now + 999L) / 1000L);
            }
            return 0L;
        }
    }

    private long recordExtAuthFailure(String ip) {
        long now = System.currentTimeMillis();
        synchronized (extRateLock) {
            if (extAuthFailures.size() >= 256) {
                java.util.Iterator<Map.Entry<String, FailBucket>> it = extAuthFailures.entrySet().iterator();
                while (it.hasNext()) {
                    FailBucket fb = it.next().getValue();
                    if (now - fb.lastFailAt > 10 * 60 * 1000L && fb.lockedUntil <= now) it.remove();
                }
                if (extAuthFailures.size() >= 256) {
                    java.util.Iterator<String> first = extAuthFailures.keySet().iterator();
                    if (first.hasNext()) { first.next(); first.remove(); }
                }
            }
            FailBucket b = extAuthFailures.get(ip);
            if (b == null || now - b.lastFailAt > 10 * 60 * 1000L) {
                b = new FailBucket();
                extAuthFailures.put(ip, b);
            }
            b.count++;
            b.lastFailAt = now;
            if (b.count >= PIN_FAIL_LOCK_2) {
                b.lockedUntil = now + PIN_LOCK_2_MS;
            } else if (b.count >= PIN_FAIL_LOCK_1) {
                b.lockedUntil = now + PIN_LOCK_1_MS;
            }
            long waitMs = b.lockedUntil - now;
            return waitMs > 0 ? Math.max(1L, (waitMs + 999L) / 1000L) : 0L;
        }
    }

    /** 對網路層拒絕／鎖定／重放事件做每 IP 60 秒節流，並獨立寫入 security_log 絕不洗掉核心 audit_log。 */
    private void logSecurityThrottled(String actor, String ip, String action, String detail) {
        long now = System.currentTimeMillis();
        String key = action + "|" + (ip == null ? "" : ip);
        synchronized (secLogLock) {
            if (secLogThrottle.size() >= 256) {
                java.util.Iterator<Map.Entry<String, Long>> it = secLogThrottle.entrySet().iterator();
                while (it.hasNext()) {
                    if (now - it.next().getValue().longValue() > SEC_LOG_COOLDOWN_MS) it.remove();
                }
                if (secLogThrottle.size() >= 256) {
                    java.util.Iterator<String> first = secLogThrottle.keySet().iterator();
                    if (first.hasNext()) { first.next(); first.remove(); }
                }
            }
            Long prev = secLogThrottle.get(key);
            if (prev != null && now - prev.longValue() < SEC_LOG_COOLDOWN_MS) return;
            secLogThrottle.put(key, Long.valueOf(now));
        }
        core.auditSecurity(actor, ip, action, detail);
    }

    private void clearExtAuthFailures(String ip) {
        synchronized (extRateLock) {
            extAuthFailures.remove(ip);
        }
    }

    /** 外部 API 每 IP 每分鐘限流（60 次／分），超過回傳需等待秒數，否則回傳 0。 */
    private long checkAndConsumeExtQuota(String ip) {
        long now = System.currentTimeMillis();
        synchronized (extRateLock) {
            if (extReqQuota.size() >= 256) {
                java.util.Iterator<Map.Entry<String, WindowBucket>> it = extReqQuota.entrySet().iterator();
                while (it.hasNext()) {
                    if (now - it.next().getValue().windowStart > 60 * 1000L) it.remove();
                }
                if (extReqQuota.size() >= 256) {
                    java.util.Iterator<String> first = extReqQuota.keySet().iterator();
                    if (first.hasNext()) { first.next(); first.remove(); }
                }
            }
            WindowBucket wb = extReqQuota.get(ip);
            if (wb == null || now - wb.windowStart >= 60 * 1000L) {
                wb = new WindowBucket();
                wb.windowStart = now;
                wb.count = 1;
                extReqQuota.put(ip, wb);
                return 0L;
            }
            if (wb.count >= EXT_REQ_PER_MIN) {
                long remMs = 60 * 1000L - (now - wb.windowStart);
                return Math.max(1L, (remMs + 999L) / 1000L);
            }
            wb.count++;
            return 0L;
        }
    }

    /** 驗證並記錄 HMAC 請求的 Nonce，防止 150 秒內重放攻擊（僅在簽章通過後才呼叫）。 */
    private boolean checkAndRecordExtNonce(String nonce) {
        long now = System.currentTimeMillis();
        synchronized (extRateLock) {
            java.util.Iterator<Map.Entry<String, Long>> it = extSeenNonces.entrySet().iterator();
            while (it.hasNext()) {
                if (now - it.next().getValue().longValue() > EXT_NONCE_TTL_MS) it.remove();
            }
            if (extSeenNonces.containsKey(nonce)) return false;
            if (extSeenNonces.size() >= EXT_NONCE_MAX_CACHE) {
                java.util.Iterator<String> first = extSeenNonces.keySet().iterator();
                if (first.hasNext()) { first.next(); first.remove(); }
            }
            extSeenNonces.put(nonce, Long.valueOf(now));
            return true;
        }
    }

    private static String extractExtApiKey(HttpReq req) {
        String auth = req.headers.get("authorization");
        if (auth != null) {
            String trimmed = auth.trim();
            if (trimmed.length() > 7 && trimmed.substring(0, 7).equalsIgnoreCase("Bearer ")) {
                return trimmed.substring(7).trim();
            }
        }
        String xk = req.headers.get("x-api-key");
        return xk == null ? "" : xk.trim();
    }

    private static void parseQuery(String qs, Map<String, String> map) {
        for (String pair : qs.split("&")) {
            if (pair.length() == 0) continue;
            int eq = pair.indexOf('=');
            try {
                if (eq >= 0) map.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"), URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
                else map.put(URLDecoder.decode(pair, "UTF-8"), "");
            } catch (Exception ignored) {}
        }
    }

    private String sidCookieName() { return tlsActive ? "__Host-sitcon_sid" : "sitcon_sid"; }
    private String pinCookieName() { return tlsActive ? "__Host-sitcon_pin" : "sitcon_pin"; }

    /** 僅從 HttpOnly Cookie 讀取單次 PIN 驗證後簽發的高熵 Grant Token，前端不保存明文 PIN。 */
    private String extractPinGrant(HttpReq req) {
        String tok = req.cookies.get(pinCookieName());
        return tok == null ? "" : tok.trim();
    }

    /** 僅從 HttpOnly Cookie 讀取 Session Token，禁止由 JS 讀取或透過 URL 查詢參數傳遞。 */
    private String extractWebToken(HttpReq req) {
        String tok = req.cookies.get(sidCookieName());
        return tok == null ? "" : tok.trim();
    }

    private String buildCookieHeader(String name, String value, boolean expire) {
        StringBuilder sb = new StringBuilder();
        sb.append(name).append('=').append(expire ? "" : (value == null ? "" : value));
        sb.append("; Path=/; HttpOnly; SameSite=Strict");
        if (tlsActive) sb.append("; Secure");
        if (expire) sb.append("; Max-Age=0");
        return sb.toString();
    }

    private void route(HttpReq req, BufferedInputStream in, Socket sock, OutputStream out) throws IOException {
        try {
            // 外部系統整合 API（/api/v1/*）：獨立驗證通道、最小權限（僅庫存與折扣碼）、絕不進入 POS 內部路由
            if (req.path.startsWith("/api/v1/")) {
                handleExtApiV1(req, in, sock, out);
                return;
            }
            // 網頁端來源 IP 白名單（若未設定則不限；本機 127.0.0.1 / ::1 永遠允許供 USB adb forward 使用）
            if (!core.isWebIpAllowed(req.clientIp)) {
                logSecurityThrottled("WEB", req.clientIp, "WEB_IP_DENIED", "IP 不在網頁白名單內：" + req.path);
                sendJson(out, 403, errJson("來源 IP 不在允許白名單內"));
                return;
            }
            if ("GET".equals(req.method) && ("/".equals(req.path) || "/index.html".equals(req.path))) {
                sendHtmlWithCspNonce(out, "web/index.html"); return;
            }
            if ("GET".equals(req.method) && "/logo.png".equals(req.path)) {
                sendAsset(out, "logo.png", "image/png"); return;
            }
            if ("GET".equals(req.method) && "/sitcon-icon.svg".equals(req.path)) {
                sendAsset(out, "web/sitcon-icon.svg", "image/svg+xml"); return;
            }
            if ("GET".equals(req.method) && "/sitcon-wordmark.svg".equals(req.path)) {
                sendAsset(out, "web/sitcon-wordmark.svg", "image/svg+xml"); return;
            }
            // 所有網頁端 /api/*（含 GET 與寫入）均須攜帶自訂防跨站標頭，阻斷跨站請求與直接網址導向洩漏
            if ((req.path.startsWith("/api/") || (!"GET".equals(req.method) && !"HEAD".equals(req.method)))
                    && !"fetch".equalsIgnoreCase(safe(req.headers.get("x-requested-with")))) {
                sendJson(out, 403, errJson("缺少防跨站驗證標頭"));
                return;
            }

            if ("POST".equals(req.method) && "/api/auth".equals(req.path)) {
                if (!tryEnterInFlight(pinAuthInFlight, pinRateLock, req.clientIp)) {
                    sendRateLimitedJson(out, 1L, "存取碼驗證處理中，請勿重複送出");
                    return;
                }
                try {
                    long lockSec = getPinLockRemainingSec(req.clientIp);
                    if (lockSec > 0) {
                        sendRateLimitedJson(out, lockSec, "嘗試次數過多，請 " + lockSec + " 秒後再試");
                        return;
                    }
                    JSONObject j = bodyJson(req, in, sock, MAX_AUTH_BODY_BYTES);
                    boolean slotAcquired = false;
                    try {
                        slotAcquired = pinAuthSlots.tryAcquire(1500L, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    if (!slotAcquired) {
                        sendRateLimitedJson(out, 2L, "系統驗證忙碌中，請稍後再試");
                        return;
                    }
                    boolean ok;
                    try {
                        ok = !core.hasWebPin() || core.verifyWebPin(j.optString("pin", ""));
                    } finally {
                        pinAuthSlots.release();
                    }
                    if (ok) {
                        clearPinFailures(req.clientIp);
                        if (core.hasWebPin()) {
                            String grant = core.issuePinGrant(req.clientIp);
                            sendJsonWithCookies(out, 200, new JSONObject().put("ok", true),
                                    buildCookieHeader(pinCookieName(), grant, false));
                        } else {
                            sendJson(out, 200, new JSONObject().put("ok", true));
                        }
                    } else {
                        long nextLock = recordPinFailure(req.clientIp);
                        if (nextLock > 0) {
                            logSecurityThrottled("UNKNOWN", req.clientIp, "PIN_LOCKED", "網頁 PIN 連續輸入錯誤，鎖定 " + nextLock + " 秒");
                            sendRateLimitedJson(out, nextLock, "存取碼錯誤過多，已鎖定 " + nextLock + " 秒");
                        } else {
                            sendJson(out, 401, errJson("存取碼錯誤"));
                        }
                    }
                } finally {
                    leaveInFlight(pinAuthInFlight, pinRateLock, req.clientIp);
                }
                return;
            }

            if ("POST".equals(req.method) && "/api/web-login/logout".equals(req.path)) {
                String tok = extractWebToken(req);
                AppCore.WebSession cur = core.verifyWebSession(tok, req.clientIp, false);
                if (cur != null) {
                    core.audit(cur.name, req.clientIp, "LOGOUT", "網頁主動登出");
                    core.logoutWebSession(tok);
                }
                sendJsonWithCookies(out, 200, new JSONObject().put("ok", true),
                        buildCookieHeader(sidCookieName(), "", true));
                return;
            }

            // 優先檢查已核准的 NB55 Session：已登入收銀員不重跑 PBKDF2，也不會被他人的 PIN 失敗鎖定誤殺
            boolean touchSession = !"/api/stock".equals(req.path) && !"/api/sync".equals(req.path) && !"/api/ping".equals(req.path);
            String sidToken = extractWebToken(req);
            AppCore.WebSession session = core.verifyWebSession(sidToken, req.clientIp, touchSession);

            // 尚未持有有效 Session 且啟用 PIN 時，僅驗證一次簽發的 HttpOnly PIN Grant（改 PIN 會同步失效）
            if (session == null && core.hasWebPin() && !core.verifyPinGrant(extractPinGrant(req), req.clientIp)) {
                String clearPin = buildCookieHeader(pinCookieName(), "", true);
                String clearSid = sidToken.length() > 0 ? buildCookieHeader(sidCookieName(), "", true) : "";
                if ("GET".equals(req.method) && "/api/info".equals(req.path)) {
                    sendJsonWithCookies(out, 200,
                            new JSONObject().put("ok", true).put("needPin", true).put("pinEnabled", true).put("org", AppCore.ORG),
                            clearPin, clearSid);
                } else {
                    sendJsonWithCookies(out, 401,
                            new JSONObject().put("ok", false).put("needPin", true).put("error", "請輸入網頁存取碼"),
                            clearPin, clearSid);
                }
                return;
            }

            if ("POST".equals(req.method) && "/api/web-login/request".equals(req.path)) {
                if (req.contentLength > MAX_AUTH_BODY_BYTES) throw new HttpStatusException(413, "請求內容過大");
                AppCore.PendingWebLogin p = core.createWebLoginRequest(req.clientIp);
                if (p == null) {
                    sendJson(out, 429, errJson("待核准的登入請求過多，請稍後再試"));
                    return;
                }
                sendJson(out, 200, new JSONObject().put("ok", true).put("reqId", p.reqId).put("code", p.code).put("clientIp", p.clientIp));
                return;
            }
            if ("POST".equals(req.method) && "/api/web-login/status".equals(req.path)) {
                JSONObject j = bodyJson(req, in, sock, MAX_AUTH_BODY_BYTES);
                String reqId = j.optString("reqId", "").trim();
                AppCore.PollResult pr = core.pollWebLoginRequest(reqId, req.clientIp);
                if (pr == null) { sendJson(out, 200, new JSONObject().put("ok", true).put("status", "expired")); return; }
                JSONObject resp = new JSONObject().put("ok", true).put("status", pr.status).put("code", pr.code);
                if (AppCore.PendingWebLogin.ST_APPROVED.equals(pr.status) && pr.sessionToken.length() > 0) {
                    resp.put("staff", new JSONObject()
                            .put("sid", pr.staffSid)
                            .put("name", pr.staffName)
                            .put("role", pr.staffRole)
                            .put("isAdmin", Db.ROLE_ADMIN.equalsIgnoreCase(pr.staffRole)));
                    sendJsonWithCookies(out, 200, resp, buildCookieHeader(sidCookieName(), pr.sessionToken, false));
                } else {
                    sendJson(out, 200, resp);
                }
                return;
            }

            if ("GET".equals(req.method) && "/api/info".equals(req.path)) {
                if (session == null) {
                    String clearSid = sidToken.length() > 0 ? buildCookieHeader(sidCookieName(), "", true) : "";
                    sendJsonWithCookies(out, 200, new JSONObject()
                            .put("ok", true).put("needPin", false).put("needWebLogin", true)
                            .put("pinEnabled", core.hasWebPin()).put("org", AppCore.ORG), clearSid);
                    return;
                }
                JSONObject info = buildInfoJson(session);
                info.put("needWebLogin", false);
                info.put("webStaff", webStaffJson(session));
                sendJson(out, 200, info);
                return;
            }
            if (session == null) {
                String clearSid = sidToken.length() > 0 ? buildCookieHeader(sidCookieName(), "", true) : "";
                sendJsonWithCookies(out, 401,
                        new JSONObject().put("ok", false).put("needWebLogin", true)
                                .put("errorCode", "WEB_LOGIN_REQUIRED")
                                .put("error", "請先在 NB55 核准網頁登入"),
                        clearSid);
                return;
            }

            if ("GET".equals(req.method) && "/api/ping".equals(req.path)) {
                sendJson(out, 200, new JSONObject()
                        .put("ok", true)
                        .put("rev", core.getStateRev())
                        .put("ts", System.currentTimeMillis()));
                return;
            }

            if ("GET".equals(req.method) && "/api/sync".equals(req.path)) {
                handleSyncLongPoll(req, session, out);
                return;
            }

            if ("GET".equals(req.method) && "/api/stock".equals(req.path)) {
                sendJson(out, 200, buildStockSyncJson());
                return;
            }

            if ("POST".equals(req.method) && "/api/restock".equals(req.path)) {
                if (!requireAdmin(session, out)) return;
                JSONObject j = bodyJson(req, in, sock, MAX_BODY_BYTES);
                String cat = j.optString("cat", "").trim();
                String name = j.optString("name", "").trim();
                int delta = j.optInt("delta", 0);
                String summary = core.restockItem(cat, name, delta, session.name, req.clientIp);
                JSONObject info = buildInfoJson(session);
                info.put("needWebLogin", false);
                info.put("webStaff", webStaffJson(session));
                sendJson(out, 200, new JSONObject().put("ok", true).put("message", "已補貨：" + summary).put("info", info));
                return;
            }

            if ("GET".equals(req.method) && "/api/audits".equals(req.path)) {
                if (!requireAdmin(session, out)) return;
                int lim = AppCore.toInt(safe(req.query.get("limit")));
                if (lim <= 0 || lim > 300) lim = 120;
                sendJson(out, 200, buildAuditsJson(lim));
                return;
            }

            if ("GET".equals(req.method) && "/api/backup/export".equals(req.path)) {
                if (!requireAdmin(session, out)) return;
                String fn = "SITCON2027_完整備份_" + new SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(new Date()) + ".json";
                String body = core.exportFullBackupJson(session.name, req.clientIp);
                sendJsonDownload(out, fn, body);
                return;
            }

            if ("POST".equals(req.method) && "/api/backup/restore".equals(req.path)) {
                logSecurityThrottled(session.name, req.clientIp, "WEB_RESTORE_BLOCKED", "已拒絕從網頁遠端還原完整備份");
                sendJson(out, 403, errJson("還原完整備份僅限於 NB55 實體機操作，禁止透過網頁遠端覆蓋帳務資料", "PHYSICAL_DEVICE_ONLY"));
                return;
            }

            if ("POST".equals(req.method) && "/api/coupon/check".equals(req.path)) {
                JSONObject j = bodyJson(req, in, sock, MAX_BODY_BYTES);
                AppCore.CouponResult cr = core.evalCoupon(j.optString("code", ""), j.optInt("subtotal", 0));
                if (!cr.ok) { sendJson(out, 400, errJson(cr.error)); return; }
                if (cr.discount <= 0) {
                    sendJson(out, 400, errJson("折扣碼 " + cr.code + " 對此訂單無可折抵金額", "COUPON_NO_EFFECT"));
                    return;
                }
                sendJson(out, 200, new JSONObject()
                        .put("ok", true).put("code", cr.code).put("label", cr.label)
                        .put("discount", cr.discount).put("used", cr.used).put("maxUses", cr.maxUses));
                return;
            }

            if ("POST".equals(req.method) && "/api/checkout".equals(req.path)) {
                handleCheckout(req, in, sock, session, out);
                return;
            }

            if ("GET".equals(req.method) && "/api/orders".equals(req.path)) {
                String q = safe(req.query.get("q"));
                int limit = AppCore.toInt(safe(req.query.get("limit")));
                if (limit <= 0 || limit > 500) limit = 300;
                sendJson(out, 200, buildOrdersJson(q, limit));
                return;
            }

            if ("GET".equals(req.method) && "/api/order/preview".equals(req.path)) {
                long id = parseLong(req.query.get("id"));
                Db.Order o = core.db.getOrder(id);
                if (o == null) { sendJson(out, 404, errJson("找不到訂單")); return; }
                String fallback = o.voided ? "作廢單" : "收執聯";
                String label = AppCore.normalizeReceiptLabel(req.query.get("label"), fallback);
                String f = AppCore.isStubLabel(label) ? "" : core.footer();
                boolean acquired = false;
                try {
                    acquired = rasterRenderLock.tryAcquire(12, TimeUnit.SECONDS);
                    if (!acquired) { sendJson(out, 503, errJson("主機點陣算圖忙碌中，請稍候重試")); return; }
                    sendBitmapPng(out, ReceiptRenderer.render(o, label, AppCore.ORG, f, core.logoBw, core.testWatermarkEnabled(), core.printer.getDensity()));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    sendJson(out, 503, errJson("點陣算圖已中止"));
                } finally {
                    if (acquired) rasterRenderLock.release();
                }
                return;
            }

            // 收銀端 BLE 直連 B1（iOS / 網頁）：與預覽同一張收據，直接回傳 58mm ESC/POS 點陣資料（不含濃度與蜂鳴，由收銀端依主機設定附加）
            if ("GET".equals(req.method) && "/api/order/escpos".equals(req.path)) {
                long id = parseLong(req.query.get("id"));
                Db.Order o = core.db.getOrder(id);
                if (o == null) { sendJson(out, 404, errJson("找不到訂單")); return; }
                String fallback = o.voided ? "作廢單" : "收執聯";
                String label = AppCore.normalizeReceiptLabel(req.query.get("label"), fallback);
                String f = AppCore.isStubLabel(label) ? "" : core.footer();
                boolean acquired = false;
                try {
                    acquired = rasterRenderLock.tryAcquire(12, TimeUnit.SECONDS);
                    if (!acquired) { sendJson(out, 503, errJson("主機點陣算圖忙碌中，請稍候重試")); return; }
                    int[] head = new int[1];
                    sendEscPos(out, req, ReceiptRenderer.render(o, label, AppCore.ORG, f, core.logoBw, core.testWatermarkEnabled(), core.printer.getDensity(), head), head[0]);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    sendJson(out, 503, errJson("點陣算圖已中止"));
                } finally {
                    if (acquired) rasterRenderLock.release();
                }
                return;
            }
            if ("GET".equals(req.method) && "/api/printer/test-escpos".equals(req.path)) {
                String label = AppCore.normalizeReceiptLabel(req.query.get("label"), "收執聯");
                Db.Order o = buildTestOrder(session.name);
                auditThrottled(session.name, req.clientIp, "PRINTER_TEST_LOCAL", label);
                boolean acquired = false;
                try {
                    acquired = rasterRenderLock.tryAcquire(12, TimeUnit.SECONDS);
                    if (!acquired) { sendJson(out, 503, errJson("主機點陣算圖忙碌中，請稍候重試")); return; }
                    int[] head = new int[1];
                    sendEscPos(out, req, ReceiptRenderer.render(o, label, AppCore.ORG, AppCore.isStubLabel(label) ? "" : core.footer(),
                            core.logoBw, core.testWatermarkEnabled(), core.printer.getDensity(), head), head[0]);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    sendJson(out, 503, errJson("點陣算圖已中止"));
                } finally {
                    if (acquired) rasterRenderLock.release();
                }
                return;
            }
            // B1 BLE 直連：結帳前先送進 B1 暫存的收據頭（Logo／標題／聯別）。測試浮水印會跨過頭尾分界，此時不提供（204）。
            if ("GET".equals(req.method) && "/api/printer/escpos-head".equals(req.path)) {
                String label = AppCore.normalizeReceiptLabel(req.query.get("label"), "收執聯");
                if (core.testWatermarkEnabled()) { sendBytes(out, 204, "No Content", "application/octet-stream", new byte[0], null); return; }
                boolean acquired = false;
                byte[] rows;
                int headRows;
                try {
                    acquired = rasterRenderLock.tryAcquire(10, TimeUnit.SECONDS);
                    if (!acquired) { sendJson(out, 503, errJson("主機點陣算圖忙碌中")); return; }
                    int[] head = new int[1];
                    Bitmap bmp = ReceiptRenderer.render(buildTestOrder(session.name), label, AppCore.ORG, "", core.logoBw, false, core.printer.getDensity(), head);
                    headRows = head[0];
                    try { rows = EscPosRaster.packRows(bmp); } finally { bmp.recycle(); }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    sendJson(out, 503, errJson("點陣算圖已中止"));
                    return;
                } finally {
                    if (acquired) rasterRenderLock.release();
                }
                Map<String, String> hdr = new HashMap<String, String>();
                hdr.put("X-B1-Head", EscPosRaster.headHash(rows, headRows));
                sendBytes(out, 200, "OK", "application/octet-stream",
                        EscPosRaster.encodeRowsForBle(rows, 0, headRows, EscPosRaster.PART_HEAD, "1".equals(req.query.get("z"))), hdr);
                return;
            }

            if ("POST".equals(req.method) && "/api/order/print".equals(req.path)) {
                JSONObject j = bodyJson(req, in, sock, MAX_BODY_BYTES);
                long id = j.optLong("id", 0);
                Db.Order o = core.db.getOrder(id);
                if (o == null) { sendJson(out, 404, errJson("找不到訂單")); return; }
                String printerTarget = Printer.normalizeTarget(j.optString("printerTarget", ""));
                if (Printer.MODE_NONE.equals(printerTarget)) {
                    sendJson(out, 400, errJson("此收銀台設為「不出單」，請於設定選擇出單機後再補印"));
                    return;
                }
                String fallback = o.voided ? "作廢單" : "收執聯・補印";
                String label = AppCore.normalizeReceiptLabel(j.optString("label", fallback), fallback);
                String f = AppCore.isStubLabel(label) ? "" : core.footer();
                Printer.PrintResult pr;
                try {
                    pr = core.printOrderAtomic(o, label, f, printerTarget);
                } catch (Exception pe) {
                    Log.w(TAG, "Order print failed: " + pe.getMessage());
                    sendJson(out, 500, errJson("列印失敗，請檢查印表機狀態或藍牙連線"));
                    return;
                }
                String via = Printer.viaLabel(pr.via);
                String viaSuffix = via.length() > 0 ? ("〔" + via + "〕") : "";
                if (pr.rc != 0) sendJson(out, 500, errJson(Printer.explain(pr.rc)));
                else sendJson(out, 200, new JSONObject().put("ok", true)
                        .put("message", "已列印 " + o.no + "（" + label + "）" + viaSuffix + pr.note)
                        .put("printer", buildPrinterJson()));
                return;
            }

            if ("POST".equals(req.method) && "/api/order/void".equals(req.path)) {
                if (!requireAdmin(session, out)) return;
                JSONObject j = bodyJson(req, in, sock, MAX_BODY_BYTES);
                long id = j.optLong("id", 0);
                String reason = j.optString("reason", "").trim();
                boolean doPrint = j.optBoolean("print", false);
                String printerTarget = Printer.normalizeTarget(j.optString("printerTarget", ""));
                Db.Order o = core.voidOrderAtomic(id, reason, session.name, req.clientIp);
                if (o == null) { sendJson(out, 404, errJson("找不到訂單")); return; }
                String printMsg = "";
                if (doPrint && !Printer.MODE_NONE.equals(printerTarget)) {
                    try {
                        Printer.PrintResult pr = core.printOrderAtomic(o, "作廢單", core.footer(), printerTarget);
                        printMsg = pr.rc == 0 ? ("（已印出作廢單" + pr.note + "）") : ("（作廢單" + Printer.explain(pr.rc) + "）");
                    } catch (Exception e) {
                        printMsg = "（作廢單列印失敗）";
                    }
                }
                sendJson(out, 200, new JSONObject().put("ok", true)
                        .put("message", "已作廢 " + o.no + "（庫存與折扣碼已歸還）" + printMsg)
                        .put("order", orderToJson(o)));
                return;
            }

            if ("POST".equals(req.method) && "/api/shift".equals(req.path)) {
                if (!requireAdmin(session, out)) return;
                JSONObject j = bodyJson(req, in, sock, MAX_BODY_BYTES);
                String shift = j.optString("shift", "").trim();
                core.setCurrentShift(shift, session.name, req.clientIp);
                JSONObject info = buildInfoJson(session);
                info.put("needWebLogin", false);
                info.put("webStaff", webStaffJson(session));
                sendJson(out, 200, new JSONObject()
                        .put("ok", true)
                        .put("currentShift", core.currentShift())
                        .put("nextShift", core.nextShiftName(core.currentShift()))
                        .put("message", "已切換班別為：" + core.currentShift())
                        .put("info", info));
                return;
            }

            if ("POST".equals(req.method) && "/api/shift/handover".equals(req.path)) {
                if (!requireAdmin(session, out)) return;
                String prev = core.currentShift();
                String next = core.handoverShift(session.name, req.clientIp);
                JSONObject info = buildInfoJson(session);
                info.put("needWebLogin", false);
                info.put("webStaff", webStaffJson(session));
                sendJson(out, 200, new JSONObject()
                        .put("ok", true)
                        .put("prevShift", prev)
                        .put("currentShift", next)
                        .put("nextShift", core.nextShiftName(next))
                        .put("message", "已交班：" + prev + " → " + next)
                        .put("info", info));
                return;
            }

            if ("GET".equals(req.method) && "/api/report".equals(req.path)) {
                String mode = safe(req.query.get("mode"));
                boolean allMode = "all".equals(mode);
                String shiftFilter = allMode ? "" : safe(req.query.get("shift"));
                if (!allMode && shiftFilter.length() == 0) shiftFilter = core.currentShift();
                String terminalFilter = safe(req.query.get("terminal"));
                AppCore.Report rep = core.buildShiftReport(shiftFilter, terminalFilter);
                sendJson(out, 200, buildReportJson(rep));
                return;
            }

            if ("POST".equals(req.method) && "/api/report/cash-float".equals(req.path)) {
                if (!requireAdmin(session, out)) return;
                JSONObject j = bodyJson(req, in, sock, MAX_BODY_BYTES);
                int cf = Math.max(0, Math.min(1000000, j.optInt("cashFloat", 0)));
                core.setCashFloat(cf);
                core.audit(session.name, req.clientIp, "CASH_FLOAT", "開攤零用金設為 $" + cf);
                sendJson(out, 200, new JSONObject().put("ok", true).put("cashFloat", cf));
                return;
            }

            if ("POST".equals(req.method) && "/api/report/print".equals(req.path)) {
                JSONObject j = bodyJson(req, in, sock, MAX_BODY_BYTES);
                String mode = j.optString("mode", "shift").trim();
                boolean allMode = "all".equals(mode);
                String shiftFilter = allMode ? "" : j.optString("shift", "").trim();
                if (!allMode && shiftFilter.length() == 0) shiftFilter = core.currentShift();
                String terminalFilter = j.optString("terminal", "").trim();
                int openFloat = core.cashFloat();
                if (session.isAdmin() && j.has("cashFloat")) {
                    int reqFloat = Math.max(0, Math.min(1000000, j.optInt("cashFloat", openFloat)));
                    if (reqFloat != openFloat) {
                        core.setCashFloat(reqFloat);
                        core.audit(session.name, req.clientIp, "CASH_FLOAT", "列印報表更新開攤零用金為 $" + reqFloat);
                    }
                    openFloat = reqFloat;
                }
                int countedCash = j.has("countedCash") && !j.isNull("countedCash") ? j.optInt("countedCash", -1) : -1;
                // 收銀端 BLE 直連 B1：不在主機列印，改回傳分段的 ESC/POS（每段 ≤ 600 列，B1 的列緩衝放得下，逐段印完再送下一段）
                if (j.optBoolean("escpos", false)) {
                    boolean acquired = false;
                    byte[] rows;
                    int h;
                    AppCore.Report rep;
                    try {
                        acquired = rasterRenderLock.tryAcquire(15, TimeUnit.SECONDS);
                        if (!acquired) { sendJson(out, 503, errJson("主機報表算圖忙碌中，請稍候重試")); return; }
                        rep = core.buildShiftReport(shiftFilter, terminalFilter);
                        Bitmap bmp = core.renderReport(rep, session.name, openFloat, countedCash);
                        try { rows = EscPosRaster.packRows(bmp); h = bmp.getHeight(); } finally { bmp.recycle(); }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        sendJson(out, 503, errJson("報表算圖已中止"));
                        return;
                    } finally {
                        if (acquired) rasterRenderLock.release();
                    }
                    boolean z = j.optBoolean("z", false);
                    JSONArray chunks = new JSONArray();
                    for (int[] c : EscPosRaster.splitForB1(rows, h)) {
                        chunks.put(android.util.Base64.encodeToString(
                                EscPosRaster.encodeRowsForBle(rows, c[0], c[1], EscPosRaster.PART_FULL, z), android.util.Base64.NO_WRAP));
                    }
                    auditThrottled(session.name, req.clientIp, "REPORT_PRINT_LOCAL", rep.title + "（" + chunks.length() + " 段）");
                    sendJson(out, 200, new JSONObject().put("ok", true)
                            .put("message", rep.title + "已列印")
                            .put("currentShift", core.currentShift())
                            .put("nextShift", core.nextShiftName(core.currentShift()))
                            .put("chunks", chunks));
                    return;
                }
                String printerTarget = Printer.normalizeTarget(j.optString("printerTarget", ""));
                if (Printer.MODE_NONE.equals(printerTarget)) {
                    sendJson(out, 400, errJson("此收銀台設為「不出單」，請於設定選擇出單機後再列印報表"));
                    return;
                }
                AppCore.Report rep = core.buildShiftReport(shiftFilter, terminalFilter);
                Printer.PrintResult pr;
                try {
                    pr = core.printReportAtomic(rep, session.name, openFloat, countedCash, printerTarget);
                } catch (Exception pe) {
                    Log.w(TAG, "Report print failed: " + pe.getMessage());
                    sendJson(out, 500, errJson("報表列印失敗，請檢查印表機狀態或藍牙連線"));
                    return;
                }
                String via = Printer.viaLabel(pr.via);
                String viaSuffix = via.length() > 0 ? ("〔" + via + "〕") : "";
                if (pr.rc != 0) sendJson(out, 500, errJson(Printer.explain(pr.rc)));
                else sendJson(out, 200, new JSONObject().put("ok", true)
                        .put("message", rep.title + "已列印" + viaSuffix + pr.note)
                        .put("currentShift", core.currentShift())
                        .put("nextShift", core.nextShiftName(core.currentShift()))
                        .put("printer", buildPrinterJson()));
                return;
            }

            if ("GET".equals(req.method) && "/api/export/orders.csv".equals(req.path)) {
                if (!requireAdmin(session, out)) return;
                String fn = "SITCON2027_紀念品訂單_" + new SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(new Date()) + ".csv";
                sendCsv(out, fn, core.buildAllOrdersCsv());
                return;
            }
            if ("GET".equals(req.method) && "/api/export/report.csv".equals(req.path)) {
                if (!requireAdmin(session, out)) return;
                String mode = safe(req.query.get("mode"));
                boolean allMode = "all".equals(mode);
                String shiftFilter = allMode ? "" : safe(req.query.get("shift"));
                if (!allMode && shiftFilter.length() == 0) shiftFilter = core.currentShift();
                String terminalFilter = safe(req.query.get("terminal"));
                AppCore.Report rep = core.buildShiftReport(shiftFilter, terminalFilter);
                String tag = AppCore.sanitizeFileTag((allMode ? "ALL" : shiftFilter) + (terminalFilter.length() > 0 ? ("_" + terminalFilter) : ""));
                sendCsv(out, "SITCON2027_紀念品明細_" + tag + ".csv", core.buildDetailCsv(rep.all));
                return;
            }
            if ("GET".equals(req.method) && "/api/export/staff.csv".equals(req.path)) {
                if (!requireAdmin(session, out)) return;
                sendCsv(out, "SITCON2027_攤位工作人員.csv", core.buildStaffCsv());
                return;
            }
            if ("POST".equals(req.method) && "/api/staff/import".equals(req.path)) {
                if (!requireAdmin(session, out)) return;
                byte[] csvBytes = ensureBodyRead(req, in, sock, MAX_BODY_BYTES);
                if (csvBytes.length == 0) { sendJson(out, 400, errJson("未收到 CSV 內容", "BAD_REQUEST")); return; }
                // 網頁端匯入僅允許新增／更新未綁卡人員，禁止遠端寫入或覆蓋實體 NFC 管理員紀錄
                String msg = core.importStaffBytes(csvBytes, false);
                core.audit(session.name, req.clientIp, "STAFF_IMPORT", msg);
                sendJson(out, 200, new JSONObject().put("ok", true).put("message", msg));
                return;
            }

            if ("GET".equals(req.method) && "/api/printer/bt-devices".equals(req.path)) {
                if (!requireAdmin(session, out)) return;
                List<EscPosBtPrinter.PairedDevice> list = core.printer.listPairedBtDevices();
                JSONArray arr = new JSONArray();
                for (EscPosBtPrinter.PairedDevice d : list) arr.put(new JSONObject().put("name", d.name).put("address", d.address));
                sendJson(out, 200, new JSONObject().put("ok", true).put("devices", arr).put("printer", buildPrinterJson()));
                return;
            }
            if ("POST".equals(req.method) && "/api/printer/config".equals(req.path)) {
                if (!requireAdmin(session, out)) return;
                JSONObject j = bodyJson(req, in, sock, MAX_BODY_BYTES);
                if (j.has("btAddr")) {
                    String btAddr = j.optString("btAddr", "").trim();
                    if (btAddr.length() > 0 && !core.printer.isBondedBtAddress(btAddr)) {
                        sendJson(out, 400, errJson("僅允許連線已在 NB55 系統藍牙配對的印表機"));
                        return;
                    }
                    core.printer.setSavedBtDevice(btAddr, j.optString("btName", ""));
                }
                if (j.has("mode")) {
                    core.printer.setMode(j.optString("mode", Printer.MODE_AUTO));
                }
                if (j.has("stubMode")) {
                    core.printer.setStubMode(j.optString("stubMode", Printer.MODE_SAME));
                }
                if (j.has("density")) {
                    core.printer.setDensity(j.optInt("density", Printer.DEFAULT_DENSITY));
                }
                if (j.has("b1Beep")) {
                    core.printer.setB1BeepEnabled(j.optBoolean("b1Beep", false));
                }
                if (j.optBoolean("disconnect", false)) core.printer.disconnectBt();
                if (j.optBoolean("connect", false)) {
                    String targetAddr = j.optString("btAddr", "").trim();
                    if (targetAddr.length() > 0 && !core.printer.isBondedBtAddress(targetAddr)) {
                        sendJson(out, 400, errJson("僅允許連線已在 NB55 系統藍牙配對的印表機"));
                        return;
                    }
                    core.printer.connectBt(targetAddr, null);
                }
                sendJson(out, 200, new JSONObject().put("ok", true).put("printer", buildPrinterJson()));
                return;
            }
            if ("POST".equals(req.method) && "/api/printer/test-beep".equals(req.path)) {
                JSONObject j = bodyJson(req, in, sock, MAX_BODY_BYTES);
                try {
                    String dev = core.printer.testB1Beep(j.optString("printerTarget", ""));
                    auditThrottled(session.name, req.clientIp, "PRINTER_TEST_BEEP", dev);
                    sendJson(out, 200, new JSONObject().put("ok", true)
                            .put("message", "已讓 " + dev + " 響一聲（沒聽到請確認 B1 為新版 receipt 韌體）"));
                } catch (Exception e) {
                    Log.w(TAG, "Test beep failed: " + e.getMessage());
                    String m = e.getMessage();
                    String safeMsg = (m != null && (m.contains("B1") || m.contains("不出單") || m.contains("內建") || m.contains("未回應") || m.contains("尚未")))
                            ? m : "測試蜂鳴器失敗，請檢查藍牙連線";
                    sendJson(out, 400, errJson(safeMsg));
                }
                return;
            }
            if ("POST".equals(req.method) && "/api/printer/test".equals(req.path)) {
                JSONObject j = bodyJson(req, in, sock, MAX_BODY_BYTES);
                String printerTarget = Printer.normalizeTarget(j.optString("printerTarget", ""));
                if (Printer.MODE_NONE.equals(printerTarget)) {
                    sendJson(out, 400, errJson("此收銀台設為「不出單」，請先選擇出單機再列印測試頁"));
                    return;
                }
                String label = AppCore.normalizeReceiptLabel(j.optString("label", "收執聯"), "收執聯");
                Db.Order o = buildTestOrder(session.name);
                boolean isStubCall = AppCore.isStubLabel(label);
                Printer.PrintResult pr1;
                try {
                    pr1 = core.printOrderAtomic(o, label, isStubCall ? "" : core.footer(), printerTarget);
                } catch (Exception pe) {
                    Log.w(TAG, "Test print failed: " + pe.getMessage());
                    sendJson(out, 500, errJson("測試列印失敗，請檢查印表機狀態或藍牙連線"));
                    return;
                }
                String note = pr1.note;
                String via1 = pr1.via;
                if (pr1.rc != 0) { sendJson(out, 500, errJson(Printer.explain(pr1.rc))); return; }

                boolean needStubPrompt = false;
                boolean stubAutoPrinted = false;
                String msg;
                if (isStubCall) {
                    String viaLbl = Printer.viaLabel(via1);
                    msg = "已列印 " + o.no + "（收執聯＋存根聯" + (viaLbl.length() > 0 ? "〔" + viaLbl + "〕" : "") + "）" + note;
                } else if (core.stubEnabled()) {
                    if (printerTarget.length() == 0 && core.printer.isSplitTarget(via1, core.printer.effectiveStubMode())) {
                        try {
                            Printer.PrintResult pr2 = core.printOrderAtomic(o, "存根聯", "", printerTarget);
                            if (pr2.rc == 0) {
                                stubAutoPrinted = true;
                                msg = "已分機列印 " + o.no + "（收執聯：" + Printer.viaLabel(via1) + "／存根聯：" + Printer.viaLabel(pr2.via) + "）" + note + pr2.note;
                            } else {
                                msg = "收執聯已印出，存根聯失敗：" + Printer.explain(pr2.rc);
                            }
                        } catch (Exception se) {
                            msg = "收執聯已印出，存根聯列印失敗";
                        }
                    } else {
                        needStubPrompt = true;
                        msg = "已列印 " + o.no + "（收執聯）" + note;
                    }
                } else {
                    String viaLbl = Printer.viaLabel(via1);
                    msg = "已列印 " + o.no + (viaLbl.length() > 0 ? "〔" + viaLbl + "〕" : "") + note;
                }
                sendJson(out, 200, new JSONObject().put("ok", true)
                        .put("no", o.no).put("stub", needStubPrompt).put("stubAutoPrinted", stubAutoPrinted)
                        .put("failoverNote", note).put("message", msg)
                        .put("printer", buildPrinterJson()));
                return;
            }

            if ("POST".equals(req.method) && "/api/settings".equals(req.path)) {
                if (!requireAdmin(session, out)) return;
                JSONObject j = bodyJson(req, in, sock, MAX_BODY_BYTES);
                String rawPrefix = j.optString("prefix", "").trim();
                String catalog = j.optString("catalog", core.catalogRaw());
                String coupons = j.optString("coupons", core.couponsRaw());
                String footer = j.optString("footer", core.footer());
                String staffRaw = j.optString("staffRaw", "");
                String shiftsRaw = j.has("shiftsRaw") ? j.optString("shiftsRaw", "") : null;
                String nb55Terminal = j.has("nb55Terminal") ? j.optString("nb55Terminal", "") : null;
                // 防護：網頁端儲存不得移除已綁定實體 NFC 卡片的管理員或目前登入者，避免遠端鎖死 NB55
                LinkedHashSet<String> mustKeep = new LinkedHashSet<String>(core.db.boundStaffIds());
                if (session.sid != null && session.sid.length() > 0) mustKeep.add(session.sid);
                String msg = core.saveSettingsAtomic(
                        rawPrefix, catalog, coupons, footer,
                        j.optBoolean("stub", core.stubEnabled()),
                        j.optBoolean("testWatermark", core.testWatermarkEnabled()),
                        staffRaw, shiftsRaw, nb55Terminal, mustKeep, session.name, req.clientIp);
                JSONObject info = buildInfoJson(session);
                info.put("needWebLogin", false);
                info.put("webStaff", webStaffJson(session));
                sendJson(out, 200, new JSONObject().put("ok", true).put("message", msg).put("info", info));
                return;
            }

            sendJson(out, 404, errJson("Not Found", "NOT_FOUND"));
        } catch (HttpStatusException he) {
            try { sendJson(out, he.status, errJson(he.clientMessage, httpStatusErrorCode(he.status))); } catch (Exception ignored) {}
        } catch (AppCore.ApiConflictException ace) {
            try {
                JSONObject err = errJson(ace.getMessage(), ace.errorCode);
                if (ace.currentItem != null) {
                    err.put("currentItem", extInventoryItemJson(ace.currentItem, core.soldCountsCached()));
                }
                sendJson(out, 409, err);
            } catch (Exception ignored) {}
        } catch (AppCore.CheckoutException ce) {
            try { sendJson(out, 400, errJson(ce.getMessage(), ce.errorCode)); } catch (Exception ignored) {}
        } catch (IllegalArgumentException ie) {
            try { sendJson(out, 400, errJson(ie.getMessage() != null ? ie.getMessage() : "請求參數錯誤", "BAD_REQUEST")); } catch (Exception ignored) {}
        } catch (JSONException je) {
            Log.w(TAG, "JSON error on " + req.path + ": " + je.getMessage());
            try { sendJson(out, 400, errJson("JSON 格式錯誤", "INVALID_JSON")); } catch (Exception ignored) {}
        } catch (Exception e) {
            Log.w(TAG, "Route error on " + req.path + ": " + e.getMessage());
            try { sendJson(out, 500, errJson("系統處理失敗", "INTERNAL_ERROR")); } catch (Exception ignored) {}
        }
    }

    /** 外部系統整合 API（/api/v1/*）：僅限庫存與折扣碼管理 + 增量同步事件，完全隔離於 POS 內部權限。 */
    private void handleExtApiV1(HttpReq req, BufferedInputStream in, Socket sock, OutputStream out) throws Exception {
        for (String qk : req.query.keySet()) {
            String low = qk == null ? "" : qk.toLowerCase(Locale.US);
            if ("api_key".equals(low) || "apikey".equals(low) || "key".equals(low)
                    || "token".equals(low) || "sig".equals(low) || "signature".equals(low)) {
                sendJson(out, 400, errJson("禁止透過 URL 參數傳遞金鑰或簽章，請使用 HTTP 標頭"));
                return;
            }
        }
        if (!core.extApiEnabled()) {
            sendJson(out, 403, errJson("外部整合 API 未啟用（請於 NB55 設定開啟並產生金鑰）"));
            return;
        }
        if (!core.isExtApiIpAllowed(req.clientIp)) {
            logSecurityThrottled("EXT_API", req.clientIp, "EXT_API_DENIED", "IP 不在白名單內：" + req.path);
            sendJson(out, 403, errJson("來源 IP 不在允許白名單內"));
            return;
        }
        if (!tryEnterInFlight(extAuthInFlight, extRateLock, req.clientIp)) {
            sendRateLimitedJson(out, 1L, "同來源 API 驗證處理中，請稍後重試");
            return;
        }
        try {
            long lockSec = getExtLockRemainingSec(req.clientIp);
            if (lockSec > 0) {
                sendRateLimitedJson(out, lockSec, "API 驗證錯誤過多，請 " + lockSec + " 秒後再試");
                return;
            }

            String xSig = safe(req.headers.get("x-signature"));
            String xTs = safe(req.headers.get("x-timestamp"));
            String xNonce = safe(req.headers.get("x-nonce"));
            boolean requireHmac = core.extApiRequireHmac();
            boolean useHmac = requireHmac || xSig.length() > 0 || xTs.length() > 0 || xNonce.length() > 0;

            if (useHmac) {
                if (!core.hasExtHmacSecret()) {
                    sendJson(out, 500, errJson("本機尚未升級 HMAC 金鑰格式，請於 NB55 點選「輪替金鑰」重新產生一次"));
                    return;
                }
                if (xSig.length() == 0 || xTs.length() == 0 || xNonce.length() == 0) {
                    long nextLock = recordExtAuthFailure(req.clientIp);
                    if (nextLock > 0) {
                        logSecurityThrottled("EXT_API", req.clientIp, "EXT_API_LOCKED", "外部 API 簽章驗證連續失敗，鎖定 " + nextLock + " 秒");
                        sendRateLimitedJson(out, nextLock, "API 驗證錯誤過多，已鎖定 " + nextLock + " 秒");
                    } else {
                        sendJson(out, 401, errJson("已啟用強制 HMAC 簽章模式，請提供 X-Timestamp、X-Nonce、X-Signature 標頭"));
                    }
                    return;
                }
                long tsSec;
                try {
                    tsSec = Long.parseLong(xTs);
                } catch (Exception e) {
                    recordExtAuthFailure(req.clientIp);
                    sendJson(out, 401, errJson("X-Timestamp 格式無效（須為 Unix 秒數）"));
                    return;
                }
                long nowSec = System.currentTimeMillis() / 1000L;
                if (Math.abs(nowSec - tsSec) > EXT_HMAC_SKEW_SEC) {
                    recordExtAuthFailure(req.clientIp);
                    sendJson(out, 401, errJson("X-Timestamp 已過期或與 NB55 時間誤差超過 " + EXT_HMAC_SKEW_SEC + " 秒"));
                    return;
                }
                if (!xNonce.matches("[A-Za-z0-9._-]{16,64}")) {
                    recordExtAuthFailure(req.clientIp);
                    sendJson(out, 401, errJson("X-Nonce 格式無效（須為 16～64 字英數或 ._-）"));
                    return;
                }
                // 所有標頭、時間窗與 Nonce 格式驗證通過後，才讀取請求內容並驗算 HMAC 簽章
                byte[] bodyBytes;
                try {
                    bodyBytes = ensureBodyRead(req, in, sock, MAX_BODY_BYTES);
                } catch (HttpStatusException he) {
                    if (he.status == 408 || he.status == 400) recordExtAuthFailure(req.clientIp);
                    throw he;
                }
                if (!core.verifyExtHmacSignature(req.method, req.rawTarget, xTs, xNonce, bodyBytes, xSig)) {
                    long nextLock = recordExtAuthFailure(req.clientIp);
                    if (nextLock > 0) {
                        logSecurityThrottled("EXT_API", req.clientIp, "EXT_API_LOCKED", "外部 API HMAC 簽章連續錯誤，鎖定 " + nextLock + " 秒");
                        sendRateLimitedJson(out, nextLock, "API 簽章錯誤過多，已鎖定 " + nextLock + " 秒");
                    } else {
                        sendJson(out, 401, errJson("HMAC 簽章驗證失敗"));
                    }
                    return;
                }
                // 先通過密碼學簽章驗證後才記錄 Nonce，防止未授權流量灌爆快取
                if (!checkAndRecordExtNonce(xNonce)) {
                    logSecurityThrottled("EXT_API", req.clientIp, "EXT_API_REPLAY", "拒絕重複 X-Nonce：" + req.path);
                    sendJson(out, 401, errJson("重複的 X-Nonce（已拒絕重放請求）"));
                    return;
                }
            } else {
                String apiKey = extractExtApiKey(req);
                if (!core.verifyExtApiKey(apiKey)) {
                    long nextLock = recordExtAuthFailure(req.clientIp);
                    if (nextLock > 0) {
                        logSecurityThrottled("EXT_API", req.clientIp, "EXT_API_LOCKED", "外部 API 金鑰連續錯誤，鎖定 " + nextLock + " 秒");
                        sendRateLimitedJson(out, nextLock, "API 金鑰錯誤過多，已鎖定 " + nextLock + " 秒");
                    } else {
                        sendJson(out, 401, errJson("API 金鑰無效或未提供（請使用 HMAC 簽章或 Authorization: Bearer <key>）"));
                    }
                    return;
                }
            }
            clearExtAuthFailures(req.clientIp);
        } finally {
            leaveInFlight(extAuthInFlight, extRateLock, req.clientIp);
        }

        long quotaWait = checkAndConsumeExtQuota(req.clientIp);
        if (quotaWait > 0) {
            sendRateLimitedJson(out, quotaWait, "超過外部 API 呼叫頻率上限（每分鐘 " + EXT_REQ_PER_MIN + " 次）");
            return;
        }

        if ("GET".equals(req.method) && "/api/v1/health".equals(req.path)) {
            JSONArray caps = new JSONArray();
            caps.put("inventory.read");
            caps.put("inventory.write");
            caps.put("inventory.optimistic_lock");
            caps.put("inventory.idempotency");
            caps.put("coupons.read");
            caps.put("coupons.write");
            caps.put("events.poll");
            caps.put("events.game_bridge");
            caps.put("summary.read");
            caps.put("rbac.admin_cashier");
            caps.put("webhooks.reserved");
            caps.put("payments.reserved");
            sendJson(out, 200, new JSONObject()
                    .put("ok", true)
                    .put("service", "sitcon-merch-pos")
                    .put("appVersion", AppCore.APP_VERSION)
                    .put("apiVersion", AppCore.API_VERSION)
                    .put("org", AppCore.ORG)
                    .put("tls", isTlsActive())
                    .put("authMode", core.extApiRequireHmac() ? "hmac-required" : "hmac-or-bearer")
                    .put("gameBridgeEnabled", core.extApiGameBridgeEnabled())
                    .put("certSha256", isTlsActive() ? core.getTlsFingerprintHex() : "")
                    .put("scopes", new JSONArray(core.extScopeList()))
                    .put("capabilities", caps)
                    .put("serverTime", System.currentTimeMillis())
                    .put("latestEventId", core.db.latestSyncEventId()));
            return;
        }

        if ("GET".equals(req.method) && "/api/v1/summary".equals(req.path)) {
            if (!requireExtScope(out, "inventory:read")) return;
            Calendar todayCal = Calendar.getInstance();
            todayCal.set(Calendar.HOUR_OF_DAY, 0); todayCal.set(Calendar.MINUTE, 0);
            todayCal.set(Calendar.SECOND, 0); todayCal.set(Calendar.MILLISECOND, 0);
            Db.OrderStats todayStats = core.db.orderStatsSince(todayCal.getTimeInMillis());
            Db.OrderStats allStats = core.db.orderStatsSince(0L);
            Map<String, Integer> byCat = core.db.validCategoryTotals();
            JSONArray catArr = new JSONArray();
            for (Map.Entry<String, Integer> e : byCat.entrySet()) {
                catArr.put(new JSONObject().put("name", e.getKey()).put("total", e.getValue().intValue()));
            }
            sendJson(out, 200, new JSONObject()
                    .put("ok", true)
                    .put("appVersion", AppCore.APP_VERSION)
                    .put("latestEventId", core.db.latestSyncEventId())
                    .put("todayStats", new JSONObject().put("total", todayStats.total).put("count", todayStats.count))
                    .put("allStats", new JSONObject().put("total", allStats.total).put("count", allStats.count))
                    .put("byCategory", catArr));
            return;
        }

        if ("GET".equals(req.method) && "/api/v1/inventory".equals(req.path)) {
            if (!requireExtScope(out, "inventory:read")) return;
            Map<String, Integer> soldMap = core.soldCountsCached();
            JSONArray arr = new JSONArray();
            for (AppCore.Category cat : core.loadCatalog()) {
                for (Db.Line it : cat.items) arr.put(extInventoryItemJson(it, soldMap));
            }
            sendJson(out, 200, new JSONObject()
                    .put("ok", true)
                    .put("latestEventId", core.db.latestSyncEventId())
                    .put("items", arr));
            return;
        }

        if ("GET".equals(req.method) && "/api/v1/inventory/item".equals(req.path)) {
            if (!requireExtScope(out, "inventory:read")) return;
            String wantSku = Db.sanitizeSku(req.query.get("sku"));
            String wantName = safe(req.query.get("name"));
            String wantCat = safe(req.query.get("cat"));
            if (wantSku.length() == 0 && wantName.length() == 0) {
                sendJson(out, 400, errJson("請提供查詢參數 name 或 sku", "BAD_REQUEST"));
                return;
            }
            Map<String, Integer> soldMap = core.soldCountsCached();
            for (AppCore.Category cat : core.loadCatalog()) {
                if (wantSku.length() == 0 && wantCat.length() > 0 && !cat.name.equals(wantCat)) continue;
                for (Db.Line it : cat.items) {
                    boolean match = (wantSku.length() > 0 && wantSku.equals(it.sku))
                            || (wantSku.length() == 0 && it.name.equals(wantName));
                    if (match) {
                        sendJson(out, 200, new JSONObject()
                                .put("ok", true)
                                .put("latestEventId", core.db.latestSyncEventId())
                                .put("item", extInventoryItemJson(it, soldMap)));
                        return;
                    }
                }
            }
            sendJson(out, 404, errJson("找不到商品：" + (wantSku.length() > 0 ? wantSku : wantName), "NOT_FOUND"));
            return;
        }

        if ("POST".equals(req.method) && "/api/v1/inventory/adjust".equals(req.path)) {
            if (!requireExtScope(out, "inventory:write")) return;
            final JSONObject j = bodyJson(req, in, sock, MAX_BODY_BYTES);
            String idempKey = extractExtIdempotencyKey(req, j);
            String idempScopeKey = idempKey.length() > 0 ? ("adj:" + idempKey) : "";
            String reqHash = idempKey.length() > 0 ? AppCore.sha256Hex(req.body) : "";
            final String reasonRaw = j.optString("reason", "").trim();
            final String reason = reasonRaw.length() > 120 ? reasonRaw.substring(0, 120) : reasonRaw;
            final List<AppCore.StockAdjustment> adjs = new ArrayList<AppCore.StockAdjustment>();
            if (j.has("adjustments")) {
                JSONArray arr = j.getJSONArray("adjustments");
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    Integer expRem = o.has("expectedRemaining") && !o.isNull("expectedRemaining")
                            ? Integer.valueOf(o.getInt("expectedRemaining")) : null;
                    Integer expLim = o.has("expectedStockLimit") && !o.isNull("expectedStockLimit")
                            ? Integer.valueOf(o.getInt("expectedStockLimit")) : null;
                    adjs.add(new AppCore.StockAdjustment(
                            o.optString("cat", ""), o.optString("name", ""), o.optString("sku", ""),
                            o.getInt("delta"), expRem, expLim));
                }
            } else {
                Integer expRem = j.has("expectedRemaining") && !j.isNull("expectedRemaining")
                        ? Integer.valueOf(j.getInt("expectedRemaining")) : null;
                Integer expLim = j.has("expectedStockLimit") && !j.isNull("expectedStockLimit")
                        ? Integer.valueOf(j.getInt("expectedStockLimit")) : null;
                adjs.add(new AppCore.StockAdjustment(
                        j.optString("cat", ""), j.optString("name", ""), j.optString("sku", ""),
                        j.getInt("delta"), expRem, expLim));
            }
            final String clientIp = req.clientIp;
            String respStr = core.runExtIdempotentLocked(idempScopeKey, reqHash, new AppCore.ExtIdempAction() {
                @Override public String execute() throws Exception {
                    List<Db.Line> updated = core.extAdjustInventoryBatch(adjs, reason, clientIp);
                    Map<String, Integer> soldMap = core.soldCountsCached();
                    JSONArray outArr = new JSONArray();
                    for (Db.Line it : updated) outArr.put(extInventoryItemJson(it, soldMap));
                    return new JSONObject()
                            .put("ok", true)
                            .put("deduplicated", false)
                            .put("latestEventId", core.db.latestSyncEventId())
                            .put("updated", outArr).toString();
                }
            });
            sendJson(out, 200, new JSONObject(respStr));
            return;
        }

        if ("PUT".equals(req.method) && "/api/v1/inventory/item".equals(req.path)) {
            if (!requireExtScope(out, "inventory:write")) return;
            final JSONObject j = bodyJson(req, in, sock, MAX_BODY_BYTES);
            String idempKey = extractExtIdempotencyKey(req, j);
            String idempScopeKey = idempKey.length() > 0 ? ("item:" + idempKey) : "";
            String reqHash = idempKey.length() > 0 ? AppCore.sha256Hex(req.body) : "";
            final Integer priceOpt = j.has("price") && !j.isNull("price") ? Integer.valueOf(j.getInt("price")) : null;
            final Integer stockLimitOpt = j.has("stockLimit") && !j.isNull("stockLimit") ? Integer.valueOf(j.getInt("stockLimit")) : null;
            final Integer remainingOpt = j.has("remaining") && !j.isNull("remaining") ? Integer.valueOf(j.getInt("remaining")) : null;
            final Integer perBadgeOpt = j.has("perBadgeLimit") && !j.isNull("perBadgeLimit") ? Integer.valueOf(j.getInt("perBadgeLimit")) : null;
            final Integer expRemOpt = j.has("expectedRemaining") && !j.isNull("expectedRemaining") ? Integer.valueOf(j.getInt("expectedRemaining")) : null;
            final Integer expLimOpt = j.has("expectedStockLimit") && !j.isNull("expectedStockLimit") ? Integer.valueOf(j.getInt("expectedStockLimit")) : null;
            final boolean unlimited = j.optBoolean("unlimited", false);
            final boolean createIfMissing = j.optBoolean("createIfMissing", false);
            final String clientIp = req.clientIp;
            String respStr = core.runExtIdempotentLocked(idempScopeKey, reqHash, new AppCore.ExtIdempAction() {
                @Override public String execute() throws Exception {
                    Db.Line updated = core.extUpsertInventoryItem(
                            j.optString("cat", ""), j.optString("name", ""),
                            j.has("sku") ? j.optString("sku", "") : null,
                            priceOpt, stockLimitOpt, remainingOpt, unlimited, createIfMissing,
                            perBadgeOpt, expRemOpt, expLimOpt, clientIp);
                    Map<String, Integer> soldMap = core.soldCountsCached();
                    return new JSONObject()
                            .put("ok", true)
                            .put("deduplicated", false)
                            .put("latestEventId", core.db.latestSyncEventId())
                            .put("item", extInventoryItemJson(updated, soldMap)).toString();
                }
            });
            sendJson(out, 200, new JSONObject(respStr));
            return;
        }

        if ("PUT".equals(req.method) && "/api/v1/inventory/catalog".equals(req.path)) {
            if (!requireExtScope(out, "inventory:write")) return;
            JSONObject j = bodyJson(req, in, sock, MAX_BODY_BYTES);
            String idempKey = extractExtIdempotencyKey(req, j);
            String idempScopeKey = idempKey.length() > 0 ? ("cat:" + idempKey) : "";
            String reqHash = idempKey.length() > 0 ? AppCore.sha256Hex(req.body) : "";
            JSONArray cArr = j.getJSONArray("categories");
            final List<AppCore.Category> cats = new ArrayList<AppCore.Category>();
            for (int i = 0; i < cArr.length(); i++) {
                JSONObject cObj = cArr.getJSONObject(i);
                AppCore.Category c = new AppCore.Category();
                c.name = cObj.optString("name", "");
                JSONArray itArr = cObj.getJSONArray("items");
                for (int k = 0; k < itArr.length(); k++) {
                    JSONObject itObj = itArr.getJSONObject(k);
                    int stockLimit = itObj.has("stockLimit") && !itObj.isNull("stockLimit")
                            ? itObj.getInt("stockLimit") : -1;
                    int perBadge = itObj.has("perBadgeLimit") && !itObj.isNull("perBadgeLimit")
                            ? itObj.getInt("perBadgeLimit") : 0;
                    String sku = itObj.optString("sku", "");
                    c.items.add(new Db.Line(c.name, itObj.optString("name", ""), itObj.getInt("price"), 0, stockLimit, perBadge, sku));
                }
                cats.add(c);
            }
            final String clientIp = req.clientIp;
            String respStr = core.runExtIdempotentLocked(idempScopeKey, reqHash, new AppCore.ExtIdempAction() {
                @Override public String execute() throws Exception {
                    int itemCount = core.extReplaceCatalog(cats, clientIp);
                    return new JSONObject()
                            .put("ok", true)
                            .put("deduplicated", false)
                            .put("itemCount", itemCount)
                            .put("latestEventId", core.db.latestSyncEventId()).toString();
                }
            });
            sendJson(out, 200, new JSONObject(respStr));
            return;
        }

        if ("GET".equals(req.method) && "/api/v1/coupons".equals(req.path)) {
            if (!requireExtScope(out, "coupons:read")) return;
            Map<String, Integer> usage = core.couponUsageCached();
            JSONArray arr = new JSONArray();
            for (AppCore.Coupon c : core.loadCoupons()) arr.put(extCouponJson(c, usage));
            sendJson(out, 200, new JSONObject()
                    .put("ok", true)
                    .put("latestEventId", core.db.latestSyncEventId())
                    .put("coupons", arr));
            return;
        }

        if (("POST".equals(req.method) || "PUT".equals(req.method)) && "/api/v1/coupons".equals(req.path)) {
            if (!requireExtScope(out, "coupons:write")) return;
            JSONObject j = bodyJson(req, in, sock, MAX_BODY_BYTES);
            String idempKey = extractExtIdempotencyKey(req, j);
            String idempScopeKey = idempKey.length() > 0 ? ("cp:" + idempKey) : "";
            String reqHash = idempKey.length() > 0 ? AppCore.sha256Hex(req.body) : "";
            final List<AppCore.Coupon> incoming = new ArrayList<AppCore.Coupon>();
            if (j.has("coupons")) {
                JSONArray arr = j.getJSONArray("coupons");
                for (int i = 0; i < arr.length(); i++) incoming.add(parseExtCouponJson(arr.getJSONObject(i)));
            } else {
                incoming.add(parseExtCouponJson(j));
            }
            final String clientIp = req.clientIp;
            String respStr = core.runExtIdempotentLocked(idempScopeKey, reqHash, new AppCore.ExtIdempAction() {
                @Override public String execute() throws Exception {
                    List<AppCore.Coupon> saved = core.extUpsertCoupons(incoming, clientIp);
                    Map<String, Integer> usage = core.couponUsageCached();
                    JSONArray outArr = new JSONArray();
                    for (AppCore.Coupon c : saved) outArr.put(extCouponJson(c, usage));
                    return new JSONObject()
                            .put("ok", true)
                            .put("deduplicated", false)
                            .put("latestEventId", core.db.latestSyncEventId())
                            .put("coupons", outArr).toString();
                }
            });
            sendJson(out, 200, new JSONObject(respStr));
            return;
        }

        if ("DELETE".equals(req.method)
                && ("/api/v1/coupons".equals(req.path) || req.path.startsWith("/api/v1/coupons/"))) {
            if (!requireExtScope(out, "coupons:write")) return;
            String code = "";
            if (req.path.startsWith("/api/v1/coupons/")) {
                code = URLDecoder.decode(req.path.substring("/api/v1/coupons/".length()), "UTF-8").trim();
            }
            if (code.length() == 0) code = safe(req.query.get("code"));
            if (code.length() == 0 && req.contentLength > 0) {
                code = bodyJson(req, in, sock, MAX_BODY_BYTES).optString("code", "").trim();
            }
            boolean removed = core.extDeleteCoupon(code, req.clientIp);
            if (!removed) {
                sendJson(out, 404, errJson("找不到折扣碼：" + code.toUpperCase(Locale.US)));
                return;
            }
            sendJson(out, 200, new JSONObject()
                    .put("ok", true)
                    .put("deleted", code.toUpperCase(Locale.US))
                    .put("latestEventId", core.db.latestSyncEventId()));
            return;
        }

        if ("POST".equals(req.method) && "/api/v1/coupons/verify".equals(req.path)) {
            if (!requireExtScope(out, "coupons:read")) return;
            JSONObject j = bodyJson(req, in, sock, MAX_BODY_BYTES);
            String rawCode = j.optString("code", "").trim().toUpperCase(Locale.US);
            int subtotal = Math.max(0, j.optInt("subtotal", 0));
            AppCore.CouponResult cr = core.evalCoupon(rawCode, subtotal);
            sendJson(out, 200, new JSONObject()
                    .put("ok", true)
                    .put("valid", cr.ok)
                    .put("code", cr.ok ? cr.code : rawCode)
                    .put("label", cr.label)
                    .put("discount", cr.discount)
                    .put("used", cr.used)
                    .put("maxUses", cr.maxUses)
                    .put("error", cr.ok ? "" : cr.error));
            return;
        }

        if ("GET".equals(req.method) && "/api/v1/events".equals(req.path)) {
            boolean canInv = core.hasExtScope("inventory:read");
            boolean canCp = core.hasExtScope("coupons:read");
            if (!canInv && !canCp) {
                sendJson(out, 403, errJson("API 權限不足（至少需 inventory:read 或 coupons:read）"));
                return;
            }
            long sinceId = Math.max(0L, parseLong(req.query.get("sinceId")));
            int limit = AppCore.toInt(safe(req.query.get("limit")));
            if (limit <= 0) limit = 100;
            if (limit > 200) limit = 200;

            List<Db.SyncEvent> rawEvents = core.db.syncEventsSince(sinceId, limit);
            long nextSinceId = sinceId;
            JSONArray outArr = new JSONArray();
            for (Db.SyncEvent ev : rawEvents) {
                if (ev.id > nextSinceId) nextSinceId = ev.id;
                boolean allowed = ("both".equals(ev.scope) && (canInv || canCp))
                        || ("inventory".equals(ev.scope) && canInv)
                        || ("coupons".equals(ev.scope) && canCp);
                if (!allowed) continue;
                JSONObject payload = new JSONObject(ev.payloadJson);
                payload.remove("badgeUid");
                if ("ORDER_CREATED".equals(ev.type) || "ORDER_VOIDED".equals(ev.type)) {
                    if (!canInv) payload.remove("items");
                    if (!canCp) {
                        payload.remove("couponCode");
                        payload.remove("discount");
                    }
                    if ("ORDER_CREATED".equals(ev.type) && core.extApiGameBridgeEnabled()) {
                        String ephUid = core.getEphemeralBadgeUid(ev.id);
                        if (ephUid.length() == 14) payload.put("badgeUid", ephUid);
                    }
                }
                outArr.put(new JSONObject()
                        .put("id", ev.id)
                        .put("ts", ev.ts)
                        .put("type", ev.type)
                        .put("scope", ev.scope)
                        .put("payload", payload));
            }
            sendJson(out, 200, new JSONObject()
                    .put("ok", true)
                    .put("latestEventId", core.db.latestSyncEventId())
                    .put("nextSinceId", nextSinceId)
                    .put("events", outArr));
            return;
        }

        if ("/api/v1/webhooks".equals(req.path) || req.path.startsWith("/api/v1/webhooks/")
                || "/api/v1/payments".equals(req.path) || req.path.startsWith("/api/v1/payments/")) {
            sendJson(out, 501, new JSONObject()
                    .put("ok", false)
                    .put("code", "RESERVED_INTERFACE")
                    .put("errorCode", "RESERVED_INTERFACE")
                    .put("endpoint", req.path)
                    .put("error", "此接口已為後續商業模組預留（事件同步請優先使用 GET /api/v1/events，契約詳見 docs/openapi-v1.yaml）"));
            return;
        }

        sendJson(out, 404, errJson("Not Found", "NOT_FOUND"));
    }

    private static String extractExtIdempotencyKey(HttpReq req, JSONObject j) {
        String h = safe(req.headers.get("idempotency-key"));
        if (h.length() > 0) return h;
        if (j != null) {
            String k = j.optString("idempotencyKey", "").trim();
            if (k.length() > 0) return k;
            String d = j.optString("deliveryId", "").trim();
            if (d.length() > 0) return d;
        }
        return "";
    }

    private boolean requireAdmin(AppCore.WebSession session, OutputStream out) throws IOException {
        if (session != null && session.isAdmin()) return true;
        sendJson(out, 403, errJson("此操作僅限攤位管理員（目前身分：收銀員）", "ROLE_ADMIN_REQUIRED"));
        return false;
    }

    private static JSONObject webStaffJson(AppCore.WebSession s) throws Exception {
        return new JSONObject()
                .put("sid", s.sid)
                .put("name", s.name)
                .put("role", s.role)
                .put("isAdmin", s.isAdmin());
    }

    private boolean requireExtScope(OutputStream out, String scope) throws IOException {
        if (core.hasExtScope(scope)) return true;
        sendJson(out, 403, errJson("API 權限不足（缺少 " + scope + "）", "SCOPE_INSUFFICIENT"));
        return false;
    }

    private void sendRateLimitedJson(OutputStream out, long retryAfterSec, String msg) throws IOException {
        Map<String, String> extra = new HashMap<String, String>();
        extra.put("Retry-After", String.valueOf(Math.max(1L, retryAfterSec)));
        sendBytes(out, 429, statusText(429), "application/json; charset=utf-8",
                errJson(msg, "RATE_LIMITED").toString().getBytes("UTF-8"), extra);
    }

    private static JSONObject extInventoryItemJson(Db.Line it, Map<String, Integer> soldMap) throws Exception {
        int sold = AppCore.soldForItem(soldMap, it);
        boolean unlimited = it.stockLimit < 0;
        int remaining = unlimited ? -1 : Math.max(0, it.stockLimit - sold);
        return new JSONObject()
                .put("cat", it.cat)
                .put("name", it.name)
                .put("sku", it.sku == null ? "" : it.sku)
                .put("price", it.price)
                .put("stockLimit", it.stockLimit)
                .put("sold", sold)
                .put("remaining", remaining)
                .put("unlimited", unlimited)
                .put("perBadgeLimit", it.perBadgeLimit);
    }

    private static JSONObject extCouponJson(AppCore.Coupon c, Map<String, Integer> usage) throws Exception {
        Integer uObj = usage.get(c.code);
        int used = uObj == null ? 0 : uObj.intValue();
        int remainingUses = c.maxUses > 0 ? Math.max(0, c.maxUses - used) : -1;
        boolean exhausted = c.maxUses > 0 && used >= c.maxUses;
        return new JSONObject()
                .put("code", c.code)
                .put("type", c.isPercent ? "percent" : "fixed")
                .put("value", c.value)
                .put("label", c.label)
                .put("maxUses", c.maxUses)
                .put("used", used)
                .put("remainingUses", remainingUses)
                .put("exhausted", exhausted);
    }

    private static AppCore.Coupon parseExtCouponJson(JSONObject o) throws Exception {
        AppCore.Coupon c = new AppCore.Coupon();
        c.code = o.optString("code", "").trim();
        String type = o.optString("type", "").trim().toLowerCase(Locale.US);
        if ("percent".equals(type)) {
            c.isPercent = true;
            c.value = o.getInt("value");
        } else if ("fixed".equals(type)) {
            c.isPercent = false;
            c.value = o.getInt("value");
        } else if (type.length() > 0) {
            throw new IllegalArgumentException("折扣類型僅支援 fixed 或 percent");
        } else {
            Object rawVal = o.opt("value");
            if (rawVal instanceof String) {
                String vs = ((String) rawVal).trim().replace(" ", "");
                if (vs.endsWith("%")) {
                    c.isPercent = true;
                    c.value = Integer.parseInt(vs.substring(0, vs.length() - 1));
                } else {
                    c.isPercent = false;
                    c.value = Integer.parseInt(vs);
                }
            } else {
                c.isPercent = false;
                c.value = o.getInt("value");
            }
        }
        c.label = o.optString("label", "").trim();
        c.maxUses = o.has("maxUses") && !o.isNull("maxUses") ? o.getInt("maxUses") : 0;
        return c;
    }

    private void handleCheckout(HttpReq req, BufferedInputStream in, Socket sock, AppCore.WebSession session, OutputStream out) throws Exception {
        JSONObject j = bodyJson(req, in, sock, MAX_BODY_BYTES);
        String method = j.optString("method", AppCore.METHODS[0]).trim();
        String note = j.optString("note", "").trim();
        String couponCode = j.optString("couponCode", "").trim().toUpperCase(Locale.US);
        String clientOrderId = j.optString("clientOrderId", "").trim();
        String badgeUid = j.optString("badgeUid", "").trim();
        String terminal = j.optString("terminal", "").trim();
        if (terminal.length() == 0) {
            String ipTail = req.clientIp != null && req.clientIp.contains(".")
                    ? req.clientIp.substring(req.clientIp.lastIndexOf('.') + 1)
                    : req.clientIp;
            terminal = "網頁-" + (ipTail == null || ipTail.length() == 0 ? "收銀台" : ipTail);
        }
        String transferAccount = j.optString("paymentRef", "").trim();
        if (transferAccount.length() == 0) transferAccount = j.optString("transferAccount", "").trim();
        int paid = j.optInt("paid", 0);

        JSONArray arr = j.optJSONArray("lines");
        if (arr == null || arr.length() == 0) { sendJson(out, 400, errJson("請選擇商品", "EMPTY_CART")); return; }
        if (arr.length() > AppCore.MAX_ORDER_LINES) { sendJson(out, 400, errJson("單筆商品列數過多", "TOO_MANY_LINES")); return; }

        List<Db.Line> lines = new ArrayList<Db.Line>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            String cat = o.optString("cat", "").trim();
            String ln = o.optString("name", "").trim();
            String sku = o.optString("sku", "").trim();
            int price = o.optInt("price", -1);
            int qty = o.optInt("qty", 0);
            if ((ln.length() == 0 && sku.length() == 0) || price < 0 || qty <= 0) {
                sendJson(out, 400, errJson("第 " + (i + 1) + " 筆商品列格式或數量無效", "INVALID_LINE"));
                return;
            }
            lines.add(new Db.Line(cat, ln, price, qty, -1, 0, sku));
        }
        AppCore.CheckoutOutcome outcome = core.createOrderAtomic(
                lines, method, couponCode, paid, note, session.name, true, clientOrderId,
                badgeUid, core.currentShift(), terminal, transferAccount);
        Db.Order order = outcome.order;
        if (outcome.deduplicated) {
            sendJson(out, 200, new JSONObject()
                    .put("ok", true)
                    .put("deduplicated", true)
                    .put("order", orderToJson(order))
                    .put("printed", false)
                    .put("printError", "")
                    .put("failoverNote", "")
                    .put("stub", false)
                    .put("stubAutoPrinted", false)
                    .put("stubError", "")
                    .put("receiptVia", "")
                    .put("stubVia", "")
                    .put("printer", buildPrinterJson()));
            return;
        }

        boolean printed = false;
        String printError = "";
        String failoverNote = "";
        boolean needStubPrompt = false;
        boolean stubAutoPrinted = false;
        String stubError = "";
        String receiptVia = "";
        String stubVia = "";

        String printerTarget = Printer.normalizeTarget(j.optString("printerTarget", ""));
        if (Printer.MODE_NONE.equals(printerTarget)) {
            failoverNote = "（此收銀台設為不出單）";
        } else {
            try {
                Printer.PrintResult pr1 = core.printOrderAtomic(order, "收執聯", core.footer(), printerTarget);
                failoverNote = pr1.note;
                receiptVia = pr1.via;
                if (pr1.rc != 0) {
                    printError = Printer.explain(pr1.rc);
                } else {
                    printed = true;
                    if (core.stubEnabled()) {
                        if (printerTarget.length() == 0 && core.printer.isSplitTarget(receiptVia, core.printer.effectiveStubMode())) {
                            try {
                                Printer.PrintResult pr2 = core.printOrderAtomic(order, "存根聯", "", printerTarget);
                                stubVia = pr2.via;
                                if (pr2.rc == 0) {
                                    stubAutoPrinted = true;
                                    if (pr2.note.length() > 0) failoverNote += pr2.note;
                                } else {
                                    stubError = Printer.explain(pr2.rc);
                                }
                            } catch (Exception se) {
                                stubError = "存根聯列印失敗";
                            }
                        } else {
                            needStubPrompt = true;
                        }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Checkout print error: " + e.getMessage());
                printError = "列印失敗，請檢查印表機狀態";
            }
        }

        sendJson(out, 200, new JSONObject()
                .put("ok", true)
                .put("order", orderToJson(order))
                .put("printed", printed)
                .put("printError", printError)
                .put("failoverNote", failoverNote)
                .put("stub", needStubPrompt)
                .put("stubAutoPrinted", stubAutoPrinted)
                .put("stubError", stubError)
                .put("receiptVia", Printer.viaLabel(receiptVia))
                .put("stubVia", Printer.viaLabel(stubVia))
                .put("printer", buildPrinterJson()));
    }

    private JSONObject buildInfoJson(AppCore.WebSession session) throws Exception {
        boolean isAdm = (session != null && session.isAdmin());
        JSONArray methods = new JSONArray();
        for (String m : AppCore.METHODS) methods.put(m);

        Map<String, Integer> remMap = core.remainingStockMap();
        JSONArray catArr = new JSONArray();
        for (AppCore.Category cat : core.loadCatalog()) {
            JSONArray items = new JSONArray();
            for (Db.Line l : cat.items) {
                Integer rem = remMap.get(l.key());
                items.put(new JSONObject()
                        .put("cat", l.cat).put("name", l.name).put("sku", l.sku == null ? "" : l.sku).put("price", l.price)
                        .put("stockLimit", l.stockLimit)
                        .put("perBadgeLimit", l.perBadgeLimit)
                        .put("remaining", rem == null ? -1 : rem.intValue()));
            }
            catArr.put(new JSONObject().put("name", cat.name).put("items", items));
        }

        Map<String, Integer> cpUsage = core.couponUsageCached();
        JSONArray cpArr = new JSONArray();
        for (AppCore.Coupon c : core.loadCoupons()) {
            Integer used = cpUsage.get(c.code);
            cpArr.put(new JSONObject()
                    .put("code", c.code).put("isPercent", c.isPercent).put("value", c.value)
                    .put("label", c.label).put("maxUses", c.maxUses)
                    .put("used", used == null ? 0 : used.intValue()));
        }

        JSONArray staffArr = new JSONArray();
        for (String sid : core.staffList()) {
            Db.Staff st = core.db.staff(sid);
            staffArr.put(new JSONObject()
                    .put("sid", sid)
                    .put("name", st != null && st.name != null && st.name.length() > 0 ? st.name : sid)
                    .put("role", st != null ? st.role : Db.ROLE_CASHIER)
                    .put("hasCard", st != null && st.card != null && st.card.length() > 0));
        }

        Calendar todayCal = Calendar.getInstance();
        todayCal.set(Calendar.HOUR_OF_DAY, 0); todayCal.set(Calendar.MINUTE, 0);
        todayCal.set(Calendar.SECOND, 0); todayCal.set(Calendar.MILLISECOND, 0);
        Db.OrderStats todayStats = core.db.orderStatsSince(todayCal.getTimeInMillis());
        Db.OrderStats allStats = core.db.orderStatsSince(0L);

        return new JSONObject()
                .put("ok", true)
                .put("appVersion", AppCore.APP_VERSION)
                .put("rev", core.getStateRev())
                .put("needPin", false)
                .put("pinEnabled", core.hasWebPin())
                .put("webTlsActive", isTlsActive())
                .put("tlsFingerprint", (isAdm && isTlsActive()) ? core.getTlsFingerprintColon() : "")
                .put("webHasAllowlist", core.webIpAllowlist().length() > 0)
                .put("extApiEnabled", core.extApiEnabled())
                .put("extApiHasKey", core.hasExtApiKey())
                .put("extApiRequireHmac", core.extApiRequireHmac())
                .put("extApiGameBridge", core.extApiGameBridgeEnabled())
                .put("extApiScopes", isAdm ? new JSONArray(core.extScopeList()) : new JSONArray())
                .put("extApiHasAllowlist", core.extApiAllowlist().length() > 0)
                .put("org", AppCore.ORG)
                .put("prefix", core.prefix())
                .put("methods", methods)
                .put("catalog", catArr)
                .put("catalogRaw", core.catalogRaw())
                .put("coupons", cpArr)
                .put("couponsRaw", core.couponsRaw())
                .put("footer", core.footer())
                .put("stub", core.stubEnabled())
                .put("testWatermark", core.testWatermarkEnabled())
                .put("cashFloat", core.cashFloat())
                .put("currentShift", core.currentShift())
                .put("nextShift", core.nextShiftName(core.currentShift()))
                .put("shifts", new JSONArray(core.shiftList()))
                .put("shiftsRaw", core.shiftsRaw())
                .put("nb55Terminal", core.nb55TerminalName())
                .put("availableShifts", new JSONArray(core.availableShifts()))
                .put("availableTerminals", new JSONArray(core.availableTerminals()))
                .put("staffList", isAdm ? staffArr : new JSONArray())
                .put("staffRaw", isAdm ? core.sp.getString("staff_list", "") : "")
                .put("staffCount", core.db.staffCount())
                .put("boundCardCount", core.db.boundCardCount())
                .put("adminCardCount", core.db.adminCardCount())
                .put("printer", buildPrinterJson())
                .put("todayStats", statsJson(todayStats))
                .put("allStats", statsJson(allStats));
    }

    private JSONObject buildPrinterJson() throws Exception {
        JSONArray targets = new JSONArray();
        targets.put(new JSONObject().put("id", "default").put("label", "跟隨主機預設（" + Printer.modeLabel(core.printer.getMode()) + "）"));
        if (core.printer.hasNb55Service()) {
            targets.put(new JSONObject().put("id", Printer.MODE_NB55).put("label", "NB55 內建熱感印表機"));
        }
        String savedBtName = core.printer.getSavedBtName();
        String b1Label = (savedBtName != null && savedBtName.length() > 0)
                ? ("主機預設藍牙（" + savedBtName + "）")
                : "主機預設藍牙出單機";
        targets.put(new JSONObject().put("id", Printer.MODE_BT).put("label", b1Label));
        try {
            for (EscPosBtPrinter.PairedDevice d : core.printer.listAllowedBtPrintersCached()) {
                if (d.address != null && d.address.length() > 0) {
                    targets.put(new JSONObject()
                            .put("id", Printer.BT_TARGET_PREFIX + d.address.toUpperCase(Locale.US))
                            .put("label", "藍牙：" + d.name));
                }
            }
        } catch (Exception ignored) {}
        targets.put(new JSONObject().put("id", Printer.MODE_NONE).put("label", "不出單（僅記帳）"));

        return new JSONObject()
                .put("mode", core.printer.getMode())
                .put("stubMode", core.printer.getStubMode())
                .put("effectiveStubMode", core.printer.effectiveStubMode())
                .put("splitConfigured", core.printer.isSplitConfigured())
                .put("routingSummary", core.printer.routingSummary(core.stubEnabled()))
                .put("density", core.printer.getDensity())
                .put("densityLabel", Printer.densityLabel(core.printer.getDensity()))
                .put("b1Beep", core.printer.isB1BeepEnabled())
                .put("hasNb55", core.printer.hasNb55Service())
                .put("useBt", core.printer.useBt())
                .put("connected", core.printer.ready())
                .put("status", core.printer.statusSummary())
                .put("savedAddr", core.printer.getSavedBtAddress())
                .put("savedName", core.printer.getSavedBtName())
                .put("availableTargets", targets);
    }

    private JSONObject buildOrdersJson(String q, int limit) throws Exception {
        Calendar todayCal = Calendar.getInstance();
        todayCal.set(Calendar.HOUR_OF_DAY, 0); todayCal.set(Calendar.MINUTE, 0);
        todayCal.set(Calendar.SECOND, 0); todayCal.set(Calendar.MILLISECOND, 0);
        Db.OrderStats todayStats = core.db.orderStatsSince(todayCal.getTimeInMillis());
        Db.OrderStats shiftStats = core.db.orderStatsForShift(core.currentShift());
        Db.OrderStats allStats = core.db.orderStatsSince(0L);
        List<Db.Order> list = core.db.query(q, 0, limit);
        Map<String, Integer> byCat = core.db.validCategoryTotals();
        JSONArray catArr = new JSONArray();
        for (Map.Entry<String, Integer> e : byCat.entrySet()) {
            catArr.put(new JSONObject().put("name", e.getKey()).put("total", e.getValue().intValue()));
        }
        JSONArray ordArr = new JSONArray();
        for (Db.Order o : list) ordArr.put(orderToJson(o));

        return new JSONObject()
                .put("ok", true)
                .put("currentShift", core.currentShift())
                .put("shiftStats", statsJson(shiftStats))
                .put("todayStats", statsJson(todayStats))
                .put("allStats", statsJson(allStats))
                .put("byCategory", catArr)
                .put("orders", ordArr);
    }

    private JSONObject buildReportJson(AppCore.Report r) throws Exception {
        JSONArray byMethod = new JSONArray();
        for (Map.Entry<String, int[]> e : r.byMethod.entrySet()) {
            if (e.getValue()[0] > 0) byMethod.put(new JSONObject().put("name", e.getKey()).put("count", e.getValue()[0]).put("total", e.getValue()[1]));
        }
        JSONArray byTerminal = new JSONArray();
        for (Map.Entry<String, int[]> e : r.byTerminal.entrySet()) {
            byTerminal.put(new JSONObject().put("name", e.getKey()).put("count", e.getValue()[0]).put("total", e.getValue()[1]).put("cash", e.getValue()[2]));
        }
        JSONArray byCashier = new JSONArray();
        for (Map.Entry<String, int[]> e : r.byCashier.entrySet()) {
            byCashier.put(new JSONObject().put("name", e.getKey()).put("count", e.getValue()[0]).put("total", e.getValue()[1]).put("cash", e.getValue()[2]));
        }
        JSONArray byShift = new JSONArray();
        for (Map.Entry<String, int[]> e : r.byShift.entrySet()) {
            byShift.put(new JSONObject().put("name", e.getKey()).put("count", e.getValue()[0]).put("total", e.getValue()[1]).put("cash", e.getValue()[2]));
        }
        SimpleDateFormat dtf = new SimpleDateFormat("HH:mm", Locale.TAIWAN);
        JSONArray shiftDetails = new JSONArray();
        for (Map.Entry<String, List<Db.Order>> se : r.shiftDetails.entrySet()) {
            int[] st = r.byShift.get(se.getKey());
            JSONArray ordArr = new JSONArray();
            for (Db.Order o : se.getValue()) {
                ordArr.put(new JSONObject()
                        .put("id", o.id)
                        .put("no", o.no)
                        .put("ts", o.ts)
                        .put("timeStr", dtf.format(new Date(o.ts)))
                        .put("cashier", o.cashier == null || o.cashier.trim().length() == 0 ? "未指定" : o.cashier.trim())
                        .put("method", o.method)
                        .put("total", o.total)
                        .put("terminal", o.terminal == null ? "" : o.terminal)
                        .put("transferAccount", o.transferAccount == null ? "" : o.transferAccount)
                .put("paymentRef", o.transferAccount == null ? "" : o.transferAccount)
                        .put("note", o.note == null ? "" : o.note));
            }
            shiftDetails.put(new JSONObject()
                    .put("shift", se.getKey())
                    .put("count", st != null ? st[0] : se.getValue().size())
                    .put("total", st != null ? st[1] : 0)
                    .put("cash", st != null ? st[2] : 0)
                    .put("orders", ordArr));
        }
        JSONArray byCat = new JSONArray();
        for (Map.Entry<String, Map<String, int[]>> e : r.byCategory.entrySet()) {
            if (e.getValue().isEmpty()) continue;
            JSONArray items = new JSONArray();
            for (Map.Entry<String, int[]> it : e.getValue().entrySet()) {
                items.put(new JSONObject().put("name", it.getKey()).put("qty", it.getValue()[0]).put("total", it.getValue()[1]).put("remaining", it.getValue()[2]));
            }
            byCat.put(new JSONObject().put("name", e.getKey()).put("total", AppCore.sumCategory(e.getValue())).put("items", items));
        }
        JSONArray byCoupon = new JSONArray();
        for (Map.Entry<String, int[]> e : r.byCoupon.entrySet()) {
            byCoupon.put(new JSONObject().put("code", e.getKey()).put("count", e.getValue()[0]).put("discount", e.getValue()[1]));
        }
        JSONArray byHour = new JSONArray();
        for (Map.Entry<String, int[]> e : r.byHour.entrySet()) {
            byHour.put(new JSONObject().put("hour", e.getKey()).put("count", e.getValue()[0]).put("total", e.getValue()[1]));
        }
        JSONArray voided = new JSONArray();
        for (Db.Order x : r.voided) voided.put(orderToJson(x));

        return new JSONObject()
                .put("ok", true)
                .put("mode", r.allTime ? "all" : "shift")
                .put("shiftFilter", r.shiftFilter == null ? "" : r.shiftFilter)
                .put("terminalFilter", r.terminalFilter == null ? "" : r.terminalFilter)
                .put("availableShifts", new JSONArray(core.availableShifts()))
                .put("availableTerminals", new JSONArray(core.availableTerminals()))
                .put("title", r.title)
                .put("period", r.period)
                .put("total", r.total)
                .put("cashTotal", r.cashTotal)
                .put("cashFloat", core.cashFloat())
                .put("totalDiscount", r.totalDiscount)
                .put("totalQty", r.totalQty)
                .put("validCount", r.valid.size())
                .put("voidTotal", r.voidTotal)
                .put("voidCount", r.voided.size())
                .put("firstNo", r.firstNo)
                .put("lastNo", r.lastNo)
                .put("byMethod", byMethod)
                .put("byTerminal", byTerminal)
                .put("byCashier", byCashier)
                .put("byShift", byShift)
                .put("shiftDetails", shiftDetails)
                .put("byCategory", byCat)
                .put("byCoupon", byCoupon)
                .put("byHour", byHour)
                .put("voided", voided);
    }

    private static JSONObject statsJson(Db.OrderStats s) throws Exception {
        return new JSONObject().put("total", s.total).put("cash", s.cash).put("count", s.count);
    }

    private static JSONObject orderToJson(Db.Order o) throws Exception {
        JSONArray lines = new JSONArray();
        for (Db.Line l : o.lines) {
            lines.put(new JSONObject().put("cat", l.cat).put("name", l.name).put("sku", l.sku == null ? "" : l.sku).put("price", l.price).put("qty", l.qty).put("amount", l.amount()));
        }
        SimpleDateFormat f = new SimpleDateFormat("MM/dd HH:mm", Locale.TAIWAN);
        return new JSONObject()
                .put("id", o.id).put("no", o.no).put("ts", o.ts).put("timeStr", f.format(new Date(o.ts)))
                .put("method", o.method).put("cashier", o.cashier).put("note", o.note)
                .put("shift", o.shift == null ? "" : o.shift)
                .put("terminal", o.terminal == null ? "" : o.terminal)
                .put("transferAccount", o.transferAccount == null ? "" : o.transferAccount)
                .put("paymentRef", o.transferAccount == null ? "" : o.transferAccount)
                .put("couponCode", o.couponCode).put("subtotal", o.subtotal).put("discount", o.discount)
                .put("total", o.total).put("paid", o.paid).put("changeAmt", o.changeAmt)
                .put("voided", o.voided).put("voidReason", o.voidReason)
                .put("voidBy", o.voidBy).put("voidAt", o.voidAt)
                .put("hasBadge", o.badgeHash != null && o.badgeHash.length() > 0)
                .put("lines", lines);
    }

    private void handleSyncLongPoll(HttpReq req, AppCore.WebSession initialSession, OutputStream out) throws Exception {
        long since = Math.max(0L, parseLong(req.query.get("since")));
        int waitSec = AppCore.toInt(safe(req.query.get("wait")));
        if (waitSec < 0) waitSec = 0;
        if (waitSec > 15) waitSec = 15;
        if (req.query.get("wait") == null) waitSec = 12;

        long curRev = core.getStateRev();
        AppCore.StateChangeSnapshot snap;
        if (since != curRev || waitSec == 0) {
            snap = core.waitForStateChange(since, 0L);
        } else {
            int curWaiters = activeSyncWaiters.incrementAndGet();
            try {
                if (curWaiters > MAX_SYNC_WAITERS) {
                    sendJson(out, 200, new JSONObject()
                            .put("ok", true).put("changed", false).put("rev", curRev).put("retryMs", 2500));
                    return;
                }
                snap = core.waitForStateChange(since, waitSec * 1000L);
            } finally {
                activeSyncWaiters.decrementAndGet();
            }
        }

        // 喚醒後再次確認連線權限（若等待期間遭 NB55 踢出、改 PIN 或移出白名單，立刻生效）
        if (!core.isWebIpAllowed(req.clientIp)) {
            sendJson(out, 403, errJson("來源 IP 不在允許白名單內"));
            return;
        }
        AppCore.WebSession latestSess = core.verifyWebSession(extractWebToken(req), req.clientIp, false);
        if (latestSess == null) {
            if (core.hasWebPin() && !core.verifyPinGrant(extractPinGrant(req), req.clientIp)) {
                sendJsonWithCookies(out, 401,
                        new JSONObject().put("ok", false).put("needPin", true).put("error", "請重新輸入網頁存取碼"),
                        buildCookieHeader(sidCookieName(), "", true),
                        buildCookieHeader(pinCookieName(), "", true));
            } else {
                sendJsonWithCookies(out, 401,
                        new JSONObject().put("ok", false).put("needWebLogin", true).put("error", "連線已登出，請重新核准登入"),
                        buildCookieHeader(sidCookieName(), "", true));
            }
            return;
        }

        if (snap.flags == 0) {
            sendJson(out, 200, new JSONObject().put("ok", true).put("changed", false).put("rev", snap.rev));
            return;
        }
        JSONObject info = buildInfoJson(latestSess);
        info.put("needWebLogin", false);
        info.put("webStaff", webStaffJson(latestSess));
        sendJson(out, 200, new JSONObject()
                .put("ok", true)
                .put("changed", true)
                .put("rev", snap.rev)
                .put("flags", snap.flags)
                .put("info", info));
    }

    private JSONObject buildStockSyncJson() throws Exception {
        Map<String, Integer> remMap = core.remainingStockMap();
        JSONArray arr = new JSONArray();
        for (AppCore.Category cat : core.loadCatalog()) {
            for (Db.Line l : cat.items) {
                Integer rem = remMap.get(l.key());
                arr.put(new JSONObject()
                        .put("cat", l.cat).put("name", l.name).put("sku", l.sku == null ? "" : l.sku).put("price", l.price)
                        .put("stockLimit", l.stockLimit)
                        .put("perBadgeLimit", l.perBadgeLimit)
                        .put("remaining", rem == null ? -1 : rem.intValue()));
            }
        }
        return new JSONObject().put("ok", true).put("items", arr).put("printer", buildPrinterJson());
    }

    private JSONObject buildAuditsJson(int limit) throws Exception {
        SimpleDateFormat f = new SimpleDateFormat("MM/dd HH:mm:ss", Locale.TAIWAN);
        JSONArray arr = new JSONArray();
        for (Db.AuditEntry a : core.db.recentAudits(limit)) {
            arr.put(new JSONObject()
                    .put("id", a.id).put("ts", a.ts).put("timeStr", f.format(new Date(a.ts)))
                    .put("actor", a.actor).put("source", a.source)
                    .put("action", a.action).put("detail", a.detail));
        }
        return new JSONObject().put("ok", true).put("audits", arr);
    }

    private void sendJsonDownload(OutputStream out, String filename, String body) throws IOException {
        String encoded = URLEncoder.encode(filename, "UTF-8").replace("+", "%20");
        Map<String, String> extra = new HashMap<String, String>();
        extra.put("Content-Disposition", "attachment; filename=\"backup.json\"; filename*=UTF-8''" + encoded);
        sendBytes(out, 200, "OK", "application/json; charset=utf-8", body.getBytes("UTF-8"), extra);
    }

    private static Calendar parseDateParam(String dateStr) {
        Calendar c = Calendar.getInstance();
        if (dateStr != null && dateStr.trim().length() >= 10) {
            try {
                String[] p = dateStr.trim().split("-");
                c.set(Integer.parseInt(p[0]), Integer.parseInt(p[1]) - 1, Integer.parseInt(p[2]), 0, 0, 0);
                c.set(Calendar.MILLISECOND, 0);
                return c;
            } catch (Exception ignored) {}
        }
        c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0);
        return c;
    }

    private JSONObject bodyJson(HttpReq req, BufferedInputStream in, Socket sock, int maxBytes) throws Exception {
        if (req.contentLength > 0) {
            String ct = safe(req.headers.get("content-type")).toLowerCase(Locale.US);
            int semi = ct.indexOf(';');
            String mimeOnly = (semi >= 0 ? ct.substring(0, semi) : ct).trim();
            if (!"application/json".equals(mimeOnly)) {
                throw new HttpStatusException(415, "Content-Type 須為 application/json");
            }
        }
        byte[] raw = ensureBodyRead(req, in, sock, maxBytes);
        if (raw == null || raw.length == 0) return new JSONObject();
        return new JSONObject(new String(raw, "UTF-8"));
    }

    private static JSONObject errJson(String msg) {
        return errJson(msg, "ERROR");
    }

    private static JSONObject errJson(String msg, String errorCode) {
        try {
            return new JSONObject()
                    .put("ok", false)
                    .put("errorCode", (errorCode == null || errorCode.trim().length() == 0) ? "ERROR" : errorCode.trim())
                    .put("error", msg);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static String httpStatusErrorCode(int status) {
        switch (status) {
            case 400: return "BAD_REQUEST";
            case 401: return "UNAUTHORIZED";
            case 403: return "FORBIDDEN";
            case 404: return "NOT_FOUND";
            case 405: return "METHOD_NOT_ALLOWED";
            case 408: return "REQUEST_TIMEOUT";
            case 409: return "CONFLICT";
            case 413: return "PAYLOAD_TOO_LARGE";
            case 414: return "URI_TOO_LONG";
            case 415: return "UNSUPPORTED_MEDIA_TYPE";
            case 429: return "RATE_LIMITED";
            case 431: return "HEADER_TOO_LARGE";
            default: return "HTTP_" + status;
        }
    }

    private static String safe(String s) { return s == null ? "" : s.trim(); }
    private static long parseLong(String s) { try { return Long.parseLong(safe(s)); } catch (Exception e) { return 0L; } }

    private byte[] loadAssetCached(String assetPath) throws IOException {
        byte[] cached = assetCache.get(assetPath);
        if (cached != null) return cached;
        InputStream in = core.ctx.getAssets().open(assetPath);
        byte[] raw;
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            raw = bo.toByteArray();
        } finally { in.close(); }
        assetCache.putIfAbsent(assetPath, raw);
        return raw;
    }

    private void sendHtmlWithCspNonce(OutputStream out, String assetPath) throws IOException {
        byte[] raw = loadAssetCached(assetPath);
        String nonce = core.randomHex(16);
        String html = new String(raw, "UTF-8").replaceFirst("<script>", "<script nonce=\"" + nonce + "\">");
        Map<String, String> extra = new HashMap<String, String>();
        extra.put("Content-Security-Policy",
                "default-src 'self'; script-src 'nonce-" + nonce + "'; style-src 'self' 'unsafe-inline'; " +
                "img-src 'self' blob: data:; connect-src 'self'; object-src 'none'; base-uri 'none'; " +
                "frame-ancestors 'none'; form-action 'self'");
        sendBytes(out, 200, "OK", "text/html; charset=utf-8", html.getBytes("UTF-8"), extra);
    }

    private void sendAsset(OutputStream out, String assetPath, String mime) throws IOException {
        sendBytes(out, 200, "OK", mime, loadAssetCached(assetPath), null);
    }

    /** 測試頁用的固定示範訂單（/api/printer/test 與 /api/printer/test-escpos 共用）。 */
    private Db.Order buildTestOrder(String cashier) {
        Db.Order o = new Db.Order();
        o.no = core.prefix() + "-TEST";
        o.ts = System.currentTimeMillis();
        o.method = "現金";
        o.cashier = cashier;
        o.lines.add(new Db.Line("周邊小物", "主題 42 貼紙組", 100, 1));
        o.subtotal = 100;
        o.couponCode = "SITCON42";
        o.discount = 42;
        o.total = 58;
        o.paid = 100;
        o.changeAmt = 42;
        return o;
    }

    /**
     * z=1：點陣改用 B1 receipt 韌體的 GS ( Z 壓縮。head=&lt;識別碼&gt;：收銀端說 B1 已暫存這個收據頭，
     * 與本張收據的頭逐點相同時只回本體（X-B1-Part: body），否則回整張（full）。
     * split=1：當訂單高度超過 B1 600 列單段上限時，改以 JSON 分段（X-B1-Part: chunks）避免超過 B1 720 列重印門檻。
     */
    private void sendEscPos(OutputStream out, HttpReq req, Bitmap bmp, int headRows) throws IOException {
        byte[] rows;
        int h;
        try { rows = EscPosRaster.packRows(bmp); h = bmp.getHeight(); } finally { bmp.recycle(); }
        String want = safe(req.query.get("head"));
        boolean z = "1".equals(req.query.get("z"));
        boolean body = headRows > 0 && headRows < h && want.length() > 0 && want.equals(EscPosRaster.headHash(rows, headRows));
        if ("1".equals(req.query.get("split")) && h > EscPosRaster.B1_JOB_ROWS) {
            List<int[]> segs = EscPosRaster.splitForB1(rows, h);
            if (segs.size() > 1) {
                boolean useBodyOnFirst = body && segs.get(0)[1] > headRows;
                try {
                    JSONArray chunks = new JSONArray();
                    for (int i = 0; i < segs.size(); i++) {
                        int y0 = (i == 0 && useBodyOnFirst) ? headRows : segs.get(i)[0];
                        int y1 = segs.get(i)[1];
                        int part = (i == 0 && useBodyOnFirst) ? EscPosRaster.PART_BODY : EscPosRaster.PART_FULL;
                        chunks.put(android.util.Base64.encodeToString(
                                EscPosRaster.encodeRowsForBle(rows, y0, y1, part, z), android.util.Base64.NO_WRAP));
                    }
                    JSONObject obj = new JSONObject()
                            .put("ok", true)
                            .put("part", useBodyOnFirst ? "body" : "full")
                            .put("chunks", chunks);
                    Map<String, String> hdr = new HashMap<String, String>();
                    hdr.put("X-B1-Part", "chunks");
                    sendBytes(out, 200, "OK", "application/json; charset=utf-8", obj.toString().getBytes("UTF-8"), hdr);
                    return;
                } catch (Exception je) {
                    throw new IOException("分段收據編碼失敗", je);
                }
            }
        }
        byte[] payload = EscPosRaster.encodeRowsForBle(rows, body ? headRows : 0, h,
                body ? EscPosRaster.PART_BODY : EscPosRaster.PART_FULL, z);
        Map<String, String> hdr = new HashMap<String, String>();
        hdr.put("X-B1-Part", body ? "body" : "full");
        sendBytes(out, 200, "OK", "application/octet-stream", payload, hdr);
    }

    private void sendBitmapPng(OutputStream out, Bitmap bmp) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try { bmp.compress(Bitmap.CompressFormat.PNG, 100, bo); } finally { bmp.recycle(); }
        sendBytes(out, 200, "OK", "image/png", bo.toByteArray(), null);
    }

    private void sendJson(OutputStream out, int code, JSONObject obj) throws IOException {
        sendBytes(out, code, statusText(code), "application/json; charset=utf-8", obj.toString().getBytes("UTF-8"), null, null);
    }

    private void sendJsonWithCookies(OutputStream out, int code, JSONObject obj, String... setCookies) throws IOException {
        List<String> cookies = new ArrayList<String>();
        if (setCookies != null) {
            for (String c : setCookies) {
                if (c != null && c.length() > 0) cookies.add(c);
            }
        }
        sendBytes(out, code, statusText(code), "application/json; charset=utf-8",
                obj.toString().getBytes("UTF-8"), null, cookies);
    }

    private void sendCsv(OutputStream out, String filename, String body) throws IOException {
        String encoded = URLEncoder.encode(filename, "UTF-8").replace("+", "%20");
        Map<String, String> extra = new HashMap<String, String>();
        extra.put("Content-Disposition", "attachment; filename=\"export.csv\"; filename*=UTF-8''" + encoded);
        sendBytes(out, 200, "OK", "text/csv; charset=utf-8", body.getBytes("UTF-8"), extra, null);
    }

    private void sendBytes(OutputStream out, int code, String status, String mime, byte[] body, Map<String, String> extra) throws IOException {
        sendBytes(out, code, status, mime, body, extra, null);
    }

    private void sendBytes(OutputStream out, int code, String status, String mime, byte[] body, Map<String, String> extra, List<String> setCookies) throws IOException {
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(code).append(' ').append(status).append("\r\n");
        h.append("Content-Type: ").append(mime).append("\r\n");
        h.append("Content-Length: ").append(body.length).append("\r\n");
        h.append("Cache-Control: no-store, max-age=0\r\n");
        h.append("X-Content-Type-Options: nosniff\r\n");
        h.append("X-Frame-Options: DENY\r\n");
        h.append("Referrer-Policy: no-referrer\r\n");
        h.append("Cross-Origin-Resource-Policy: same-origin\r\n");
        h.append("Permissions-Policy: camera=(), microphone=(), geolocation=(), payment=()\r\n");
        if (tlsActive) {
            h.append("Strict-Transport-Security: max-age=86400\r\n");
        }
        h.append("Connection: close\r\n");
        if (extra != null) {
            for (Map.Entry<String, String> e : extra.entrySet()) h.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        }
        if (setCookies != null) {
            for (String sc : setCookies) h.append("Set-Cookie: ").append(sc).append("\r\n");
        }
        h.append("\r\n");
        out.write(h.toString().getBytes("ISO-8859-1"));
        if (body.length > 0) out.write(body);
        out.flush();
    }

    private static String statusText(int code) {
        switch (code) {
            case 200: return "OK";
            case 204: return "No Content";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 408: return "Request Timeout";
            case 409: return "Conflict";
            case 413: return "Payload Too Large";
            case 414: return "URI Too Long";
            case 415: return "Unsupported Media Type";
            case 429: return "Too Many Requests";
            case 431: return "Request Header Fields Too Large";
            case 500: return "Internal Server Error";
            case 501: return "Not Implemented";
            default: return "OK";
        }
    }

    private static void closeQuiet(Socket s) {
        if (s != null) { try { s.close(); } catch (Exception ignored) {} }
    }
}
