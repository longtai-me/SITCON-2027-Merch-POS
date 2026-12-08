package org.sitcon.merch.client;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * SITCON 2027 紀念品 POS Android 副收銀端 HTTPS API 用戶端：
 * - 支援葉憑證 SHA-256 指紋綁定（TOFU 核對＋嚴格比對，免安裝 CA 描述檔）
 * - 自動管理 __Host-pos_pin / __Host-pos_sid HttpOnly Cookie 與 X-Requested-With: fetch
 * - 支援自動補齊預設埠 :8081 與瞬斷單次安全重試
 */
public class PosApiClient {
    public static final int DEFAULT_PORT = 8081;

    public static class UntrustedCertException extends IOException {
        public final String host;
        public final String fingerprint;
        public final boolean isMismatch;
        public final String expectedFingerprint;

        public UntrustedCertException(String host, String fingerprint, boolean isMismatch, String expectedFingerprint) {
            super(isMismatch
                    ? ("NB55 主機憑證指紋已變更（" + host + "），請重新核對")
                    : ("首次連線至 " + host + "，請核對 NB55 螢幕上的 TLS 憑證指紋"));
            this.host = host;
            this.fingerprint = fingerprint;
            this.isMismatch = isMismatch;
            this.expectedFingerprint = expectedFingerprint;
        }
    }

    public static class ApiHttpException extends IOException {
        public final int status;
        public final boolean needPin;
        public final boolean needWebLogin;
        public final String errorCode;

        public ApiHttpException(int status, String message, boolean needPin, boolean needWebLogin, String errorCode) {
            super(message != null && message.length() > 0 ? message : ("HTTP " + status));
            this.status = status;
            this.needPin = needPin;
            this.needWebLogin = needWebLogin;
            this.errorCode = errorCode == null ? "" : errorCode;
        }
    }

    private static final class EndpointConfig {
        final String baseUrl;
        final String pinnedHost;
        final String pinnedFp;
        EndpointConfig(String baseUrl, String pinnedHost, String pinnedFp) {
            this.baseUrl = baseUrl;
            this.pinnedHost = pinnedHost;
            this.pinnedFp = pinnedFp;
        }
    }

    private volatile EndpointConfig endpoint = new EndpointConfig("https://192.168.1.100:8081", "", "");
    private String cachedSslKey = "";
    private SSLSocketFactory cachedSslFactory = null;
    private final Map<String, String> cookies = new LinkedHashMap<String, String>();

    public synchronized void configure(String rawBaseUrl, String fingerprint) throws IOException {
        String norm = normalizeBaseUrl(rawBaseUrl);
        URL u = new URL(norm);
        if (u.getHost() == null || u.getHost().trim().isEmpty()) {
            throw new IOException("伺服器網址格式無效，請輸入例如 https://192.168.1.100:8081");
        }
        if (!"https".equalsIgnoreCase(u.getProtocol())) {
            throw new IOException("本副收銀端僅支援 HTTPS 加密連線，請改用 https://");
        }
        String newHost = u.getHost().toLowerCase(Locale.US);
        EndpointConfig cur = this.endpoint;
        if (!newHost.equalsIgnoreCase(cur.pinnedHost) || !norm.equals(cur.baseUrl)) {
            cookies.clear();
        }
        String normFp = normalizeFingerprint(fingerprint);
        if (fingerprint != null && !fingerprint.trim().isEmpty() && normFp.isEmpty()) {
            throw new IllegalArgumentException("TLS 指紋格式無效（須為 64 碼 SHA-256 十六進位字元）");
        }
        this.endpoint = new EndpointConfig(norm, newHost, normFp);
    }

    public String getBaseUrl() {
        return endpoint.baseUrl;
    }

    public synchronized void clearCookies() {
        cookies.clear();
    }

    public static String normalizeBaseUrl(String raw) {
        String s = raw == null ? "" : raw.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (!s.toLowerCase(Locale.US).startsWith("https://") && !s.toLowerCase(Locale.US).startsWith("http://")) {
            s = "https://" + s;
        }
        try {
            URL u = new URL(s);
            if (u.getPort() == -1 && u.getHost() != null && u.getHost().length() > 0) {
                return u.getProtocol() + "://" + u.getHost() + ":" + DEFAULT_PORT;
            }
        } catch (Exception ignored) {}
        return s;
    }

    public static String normalizeFingerprint(String raw) {
        if (raw == null) return "";
        StringBuilder hex = new StringBuilder();
        String up = raw.toUpperCase(Locale.US);
        for (int i = 0; i < up.length(); i++) {
            char c = up.charAt(i);
            if ((c >= '0' && c <= '9') || (c >= 'A' && c <= 'F')) hex.append(c);
        }
        if (hex.length() != 64) return "";
        StringBuilder out = new StringBuilder(95);
        for (int i = 0; i < 64; i += 2) {
            if (i > 0) out.append(':');
            out.append(hex.charAt(i)).append(hex.charAt(i + 1));
        }
        return out.toString();
    }

    public static String sha256ColonHex(byte[] der) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(der);
        StringBuilder sb = new StringBuilder(d.length * 3);
        for (int i = 0; i < d.length; i++) {
            if (i > 0) sb.append(':');
            sb.append(String.format(Locale.US, "%02X", d[i] & 0xFF));
        }
        return sb.toString();
    }

    private synchronized SSLSocketFactory getOrBuildPinnedSslFactory(final String targetHost, final EndpointConfig cfg) throws Exception {
        final String expHost = cfg.pinnedHost;
        final String expFp = cfg.pinnedFp;
        final String key = (targetHost == null ? "" : targetHost.toLowerCase(Locale.US)) + "|" + expHost + "|" + expFp;
        if (cachedSslFactory != null && key.equals(cachedSslKey)) {
            return cachedSslFactory;
        }
        X509TrustManager tm = new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                if (chain == null || chain.length == 0) {
                    throw new CertificateException("伺服器未提供憑證");
                }
                String actualFp;
                try {
                    actualFp = sha256ColonHex(chain[0].getEncoded());
                } catch (Exception e) {
                    throw new CertificateException("無法計算憑證指紋", e);
                }
                if (expFp != null && expFp.length() > 0 && (expHost.isEmpty() || expHost.equalsIgnoreCase(targetHost))) {
                    if (actualFp.equals(expFp)) return;
                    throw new CertificateException("TLS fingerprint mismatch", new UntrustedCertException(targetHost, actualFp, true, expFp));
                }
                throw new CertificateException("TLS certificate not yet trusted", new UntrustedCertException(targetHost, actualFp, false, null));
            }
        };
        SSLContext sc = SSLContext.getInstance("TLS");
        sc.init(null, new TrustManager[]{tm}, new SecureRandom());
        SSLSocketFactory factory = sc.getSocketFactory();
        cachedSslKey = key;
        cachedSslFactory = factory;
        return factory;
    }

    private static UntrustedCertException findUntrustedCert(Throwable t) {
        Throwable cur = t;
        for (int depth = 0; cur != null && depth < 12; depth++) {
            if (cur instanceof UntrustedCertException) return (UntrustedCertException) cur;
            cur = cur.getCause();
        }
        return null;
    }

    private synchronized String buildCookieHeader(boolean isHttps) {
        if (cookies.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : cookies.entrySet()) {
            String name = e.getKey();
            if (!isHttps && name != null && name.startsWith("__Host-")) continue;
            if (sb.length() > 0) sb.append("; ");
            sb.append(name).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    private synchronized void storeResponseCookies(HttpURLConnection conn, boolean isHttps) {
        Map<String, List<String>> hdrs = conn.getHeaderFields();
        if (hdrs == null) return;
        for (Map.Entry<String, List<String>> e : hdrs.entrySet()) {
            if (e.getKey() == null || !e.getKey().equalsIgnoreCase("Set-Cookie")) continue;
            if (e.getValue() == null) continue;
            for (String sc : e.getValue()) {
                if (sc == null) continue;
                String[] parts = sc.split(";");
                if (parts.length == 0) continue;
                int eq = parts[0].indexOf('=');
                if (eq <= 0) continue;
                String name = parts[0].substring(0, eq).trim();
                String val = parts[0].substring(eq + 1).trim();
                if (!isHttps && name.startsWith("__Host-")) continue;
                boolean cleared = val.isEmpty() || sc.toLowerCase(Locale.US).contains("max-age=0");
                if (cleared) cookies.remove(name);
                else cookies.put(name, val);
            }
        }
    }

    private byte[] requestRaw(String method, String path, byte[] body, int connectMs, int readMs, boolean retryOnce) throws IOException {
        int maxAttempts = retryOnce ? 2 : 1;
        IOException lastErr = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            HttpURLConnection conn = null;
            final EndpointConfig cfg = this.endpoint;
            try {
                URL url = new URL(cfg.baseUrl + path);
                boolean isHttps = "https".equalsIgnoreCase(url.getProtocol());
                conn = (HttpURLConnection) url.openConnection();
                conn.setInstanceFollowRedirects(false);
                if (conn instanceof HttpsURLConnection) {
                    HttpsURLConnection https = (HttpsURLConnection) conn;
                    https.setSSLSocketFactory(getOrBuildPinnedSslFactory(url.getHost(), cfg));
                    https.setHostnameVerifier(new HostnameVerifier() {
                        @Override public boolean verify(String hostname, SSLSession session) {
                            return hostname != null && hostname.equalsIgnoreCase(url.getHost());
                        }
                    });
                }
                conn.setRequestMethod(method);
                conn.setConnectTimeout(connectMs);
                conn.setReadTimeout(readMs);
                conn.setUseCaches(false);
                conn.setRequestProperty("X-Requested-With", "fetch");
                conn.setRequestProperty("Connection", "close");
                String ck = buildCookieHeader(isHttps);
                if (ck.length() > 0) conn.setRequestProperty("Cookie", ck);

                if (body != null) {
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    conn.setFixedLengthStreamingMode(body.length);
                    OutputStream os = conn.getOutputStream();
                    os.write(body);
                    os.flush();
                    os.close();
                }

                int code = conn.getResponseCode();
                storeResponseCookies(conn, isHttps);
                InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
                byte[] respBytes = readAllBytes(is);

                if (code < 200 || code >= 300) {
                    String errMsg = "伺服器錯誤 (HTTP " + code + ")";
                    boolean needPin = false;
                    boolean needWebLogin = false;
                    String errorCode = "";
                    try {
                        JSONObject j = new JSONObject(new String(respBytes, "UTF-8"));
                        errMsg = j.optString("error", errMsg);
                        needPin = j.optBoolean("needPin", false);
                        needWebLogin = j.optBoolean("needWebLogin", false);
                        errorCode = j.optString("errorCode", "");
                    } catch (Exception ignored) {}
                    throw new ApiHttpException(code, errMsg, needPin, needWebLogin, errorCode);
                }
                return respBytes;
            } catch (ApiHttpException ahe) {
                throw ahe;
            } catch (Exception e) {
                UntrustedCertException uce = findUntrustedCert(e);
                if (uce != null) throw uce;
                lastErr = (e instanceof IOException) ? (IOException) e : new IOException(e.getMessage(), e);
                if (attempt < maxAttempts) {
                    try { Thread.sleep(160L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    continue;
                }
                throw lastErr;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        throw lastErr != null ? lastErr : new IOException("連線失敗");
    }

    private JSONObject requestJson(String method, String path, JSONObject payload, int connectMs, int readMs, boolean retryOnce) throws IOException {
        try {
            byte[] body = payload != null ? payload.toString().getBytes("UTF-8") : ("POST".equals(method) ? "{}".getBytes("UTF-8") : null);
            byte[] raw = requestRaw(method, path, body, connectMs, readMs, retryOnce);
            return new JSONObject(new String(raw, "UTF-8"));
        } catch (IOException ioe) {
            throw ioe;
        } catch (Exception e) {
            throw new IOException("回應格式解析失敗：" + e.getMessage(), e);
        }
    }

    private static final int MAX_RESP_BYTES = 16 * 1024 * 1024; // 16 MB OOM guard

    private static byte[] readAllBytes(InputStream is) throws IOException {
        if (is == null) return new byte[0];
        ByteArrayOutputStream bo = new ByteArrayOutputStream(1024);
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        try {
            while ((n = is.read(buf)) >= 0) {
                total += n;
                if (total > MAX_RESP_BYTES) {
                    throw new IOException("伺服器回應超過 16 MB 上限");
                }
                bo.write(buf, 0, n);
            }
            return bo.toByteArray();
        } finally {
            try { is.close(); } catch (Exception ignored) {}
        }
    }

    // ---------- Public API Endpoints ----------

    public JSONObject fetchInfo(int timeoutMs) throws IOException {
        return requestJson("GET", "/api/info", null, timeoutMs, timeoutMs, true);
    }

    public JSONObject submitPin(String pin) throws IOException {
        try {
            return requestJson("POST", "/api/auth", new JSONObject().put("pin", pin), 6000, 8000, true);
        } catch (IOException e) { throw e; } catch (Exception e) { throw new IOException(e); }
    }

    public JSONObject requestWebLogin() throws IOException {
        return requestJson("POST", "/api/web-login/request", new JSONObject(), 6000, 8000, true);
    }

    public JSONObject pollWebLoginStatus(String reqId) throws IOException {
        try {
            return requestJson("POST", "/api/web-login/status", new JSONObject().put("reqId", reqId), 5000, 6000, false);
        } catch (IOException e) { throw e; } catch (Exception e) { throw new IOException(e); }
    }

    public JSONObject logout() throws IOException {
        return requestJson("POST", "/api/web-login/logout", new JSONObject(), 4000, 5000, false);
    }

    public JSONObject ping() throws IOException {
        return requestJson("GET", "/api/ping", null, 3500, 4000, false);
    }

    public JSONObject syncLongPoll(long since, int waitSec) throws IOException {
        return requestJson("GET", "/api/sync?since=" + since + "&wait=" + waitSec, null, 5000, (waitSec + 6) * 1000, false);
    }

    public JSONObject checkCoupon(String code, int subtotal) throws IOException {
        try {
            JSONObject j = new JSONObject().put("code", code).put("subtotal", subtotal);
            return requestJson("POST", "/api/coupon/check", j, 6000, 8000, true);
        } catch (IOException e) { throw e; } catch (Exception e) { throw new IOException(e); }
    }

    public JSONObject checkout(JSONArray lines, String method, String couponCode, int paid,
                               String note, String clientOrderId, String badgeUid,
                               String terminal, String printerTarget, String paymentRef) throws IOException {
        try {
            JSONObject j = new JSONObject()
                    .put("lines", lines)
                    .put("method", method)
                    .put("couponCode", couponCode)
                    .put("paid", paid)
                    .put("note", note)
                    .put("clientOrderId", clientOrderId)
                    .put("badgeUid", badgeUid)
                    .put("terminal", terminal)
                    .put("printerTarget", printerTarget)
                    .put("paymentRef", paymentRef)
                    .put("transferAccount", paymentRef);
            return requestJson("POST", "/api/checkout", j, 6000, 18000, false);
        } catch (IOException e) { throw e; } catch (Exception e) { throw new IOException(e); }
    }

    public JSONObject fetchOrders(String query, int limit) throws IOException {
        String path = "/api/orders?limit=" + limit;
        if (query != null && query.trim().length() > 0) {
            path += "&q=" + URLEncoder.encode(query.trim(), "UTF-8");
        }
        return requestJson("GET", path, null, 6000, 10000, true);
    }

    public byte[] fetchOrderPreviewPng(long id, String label) throws IOException {
        String path = "/api/order/preview?id=" + id + "&label=" + URLEncoder.encode(label, "UTF-8");
        return requestRaw("GET", path, null, 6000, 10000, true);
    }

    public JSONObject printOrder(long id, String label, String printerTarget) throws IOException {
        try {
            JSONObject j = new JSONObject().put("id", id).put("label", label).put("printerTarget", printerTarget);
            return requestJson("POST", "/api/order/print", j, 6000, 15000, false);
        } catch (IOException e) { throw e; } catch (Exception e) { throw new IOException(e); }
    }

    public JSONObject voidOrder(long id, String reason, boolean doPrint, String printerTarget) throws IOException {
        try {
            JSONObject j = new JSONObject()
                    .put("id", id).put("reason", reason)
                    .put("print", doPrint).put("printerTarget", printerTarget);
            return requestJson("POST", "/api/order/void", j, 6000, 15000, false);
        } catch (IOException e) { throw e; } catch (Exception e) { throw new IOException(e); }
    }

    public JSONObject fetchReport(String mode, String shift, String terminal) throws IOException {
        StringBuilder sb = new StringBuilder("/api/report?mode=").append(URLEncoder.encode(mode, "UTF-8"));
        if (!"all".equals(mode) && shift != null && shift.length() > 0) {
            sb.append("&shift=").append(URLEncoder.encode(shift, "UTF-8"));
        }
        if (terminal != null && terminal.length() > 0) {
            sb.append("&terminal=").append(URLEncoder.encode(terminal, "UTF-8"));
        }
        return requestJson("GET", sb.toString(), null, 6000, 10000, true);
    }

    public JSONObject updateCashFloat(int amount) throws IOException {
        try {
            return requestJson("POST", "/api/report/cash-float", new JSONObject().put("cashFloat", amount), 6000, 8000, true);
        } catch (IOException e) { throw e; } catch (Exception e) { throw new IOException(e); }
    }

    public JSONObject printReport(String mode, String shift, String terminal, Integer cashFloat, Integer countedCash, String printerTarget) throws IOException {
        return printReport(mode, shift, terminal, cashFloat, countedCash, printerTarget, false);
    }

    public JSONObject printReport(String mode, String shift, String terminal, Integer cashFloat, Integer countedCash, String printerTarget, boolean escpos) throws IOException {
        try {
            JSONObject j = new JSONObject()
                    .put("mode", mode)
                    .put("shift", shift == null ? "" : shift)
                    .put("terminal", terminal == null ? "" : terminal)
                    .put("printerTarget", printerTarget);
            if (cashFloat != null) j.put("cashFloat", cashFloat.intValue());
            if (countedCash != null) j.put("countedCash", countedCash.intValue());
            if (escpos) j.put("escpos", true);
            return requestJson("POST", "/api/report/print", j, 6000, 25000, false);
        } catch (IOException e) { throw e; } catch (Exception e) { throw new IOException(e); }
    }

    public JSONObject handoverShift() throws IOException {
        return requestJson("POST", "/api/shift/handover", new JSONObject(), 6000, 10000, false);
    }

    public JSONObject restockItem(String cat, String name, int delta) throws IOException {
        try {
            JSONObject j = new JSONObject().put("cat", cat).put("name", name).put("delta", delta);
            return requestJson("POST", "/api/restock", j, 6000, 10000, false);
        } catch (IOException e) { throw e; } catch (Exception e) { throw new IOException(e); }
    }

    public JSONObject testPrint(String label, String printerTarget) throws IOException {
        try {
            JSONObject j = new JSONObject().put("label", label).put("printerTarget", printerTarget);
            return requestJson("POST", "/api/printer/test", j, 6000, 15000, false);
        } catch (IOException e) { throw e; } catch (Exception e) { throw new IOException(e); }
    }

    /** 測試 B1 蜂鳴器（不出紙；需新版 B1 receipt 韌體）。 */
    public JSONObject testBeep(String printerTarget) throws IOException {
        try {
            JSONObject j = new JSONObject().put("printerTarget", printerTarget);
            return requestJson("POST", "/api/printer/test-beep", j, 6000, 15000, false);
        } catch (IOException e) { throw e; } catch (Exception e) { throw new IOException(e); }
    }

    public JSONObject fetchBtDevices() throws IOException {
        return requestJson("GET", "/api/printer/bt-devices", null, 6000, 10000, true);
    }

    public JSONObject updatePrinterConfig(JSONObject body) throws IOException {
        return requestJson("POST", "/api/printer/config", body, 6000, 15000, false);
    }

    public JSONObject saveSettings(JSONObject body) throws IOException {
        return requestJson("POST", "/api/settings", body, 6000, 15000, false);
    }

    public JSONObject setShift(String shift) throws IOException {
        try {
            return requestJson("POST", "/api/shift", new JSONObject().put("shift", shift), 6000, 10000, false);
        } catch (IOException e) { throw e; } catch (Exception e) { throw new IOException(e); }
    }

    public JSONObject fetchAudits(int limit) throws IOException {
        return requestJson("GET", "/api/audits?limit=" + limit, null, 6000, 10000, true);
    }

    public byte[] exportBackupJson() throws IOException {
        return requestRaw("GET", "/api/backup/export", null, 6000, 15000, true);
    }

    public byte[] exportOrdersCsv() throws IOException {
        return requestRaw("GET", "/api/export/orders.csv", null, 6000, 15000, true);
    }

    public byte[] exportReportCsv(String mode, String shift, String terminal) throws IOException {
        StringBuilder sb = new StringBuilder("/api/export/report.csv?mode=").append(URLEncoder.encode(mode, "UTF-8"));
        if (!"all".equals(mode) && shift != null && shift.length() > 0) {
            sb.append("&shift=").append(URLEncoder.encode(shift, "UTF-8"));
        }
        if (terminal != null && terminal.length() > 0) {
            sb.append("&terminal=").append(URLEncoder.encode(terminal, "UTF-8"));
        }
        return requestRaw("GET", sb.toString(), null, 6000, 15000, true);
    }

    public byte[] exportStaffCsv() throws IOException {
        return requestRaw("GET", "/api/export/staff.csv", null, 6000, 15000, true);
    }
}
