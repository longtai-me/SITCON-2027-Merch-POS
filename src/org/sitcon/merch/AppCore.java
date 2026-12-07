package org.sitcon.merch;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * SITCON 2027 紀念品攤位共享核心：
 * 統一管理商品目錄（含庫存）、優惠券折扣碼、SQLite 訂單、結帳報表、B1 優先雙向容錯印表機與網頁主機。
 */
public class AppCore {
    public static final String APP_VERSION = "2.7.2";
    public static final String API_VERSION = "v1";
    public static final String ORG = "SITCON 2027 學生計算機年會 · 紀念品攤位";
    public static final String[] METHODS = {"現金", "LINE Pay", "轉帳", "其他"};
    public static final int DEFAULT_WEB_PORT = 8081;
    public static final long WEB_RELOCK_MS = 10 * 60 * 1000L;
    public static final long WEB_SESSION_MAX_MS = 12 * 60 * 60 * 1000L;
    public static final long WEB_LOGIN_POLL_TTL_MS = 18 * 1000L;
    public static final int MAX_PENDING_LOGINS = 8;
    public static final long LOGIN_REQ_COOLDOWN_MS = 3000L;
    public static final int MAX_ITEM_PRICE = 100000;
    public static final int MAX_ITEM_QTY = 999;
    public static final int MAX_ORDER_LINES = 100;
    public static final int MAX_ORDER_TOTAL = 100000000;
    public static final int MAX_COUPONS = 200;
    private static final int PIN_PBKDF2_ITERS_LEGACY = 10000;
    private static final int PIN_PBKDF2_ITERS = 100000;
    private static final String PIN_HASH_V2_PREFIX = "p2:";
    private static final String CARD_HASH_PREFIX = "h1:";

    public static final int REV_ORDERS   = 1;
    public static final int REV_CATALOG  = 2;
    public static final int REV_COUPONS  = 4;
    public static final int REV_PRINTER  = 8;
    public static final int REV_SETTINGS = 16;
    public static final int REV_STAFF    = 32;
    public static final int REV_ALL      = 0x3F;

    public interface WebLoginListener {
        void onWebLoginStateChanged();
    }

    public interface DataChangeListener {
        void onDataChanged(long rev, int flags);
    }

    public static class StateChangeSnapshot {
        public final long rev;
        public final int flags;
        public StateChangeSnapshot(long rev, int flags) {
            this.rev = rev;
            this.flags = flags;
        }
    }

    public static class Category {
        public String name;
        public List<Db.Line> items = new ArrayList<Db.Line>();
    }

    public static class Coupon {
        public String code;
        public boolean isPercent;
        public int value;      // 固定折抵金額，或百分比（例如 10 代表折抵 10% = 九折）
        public String label;
        public int maxUses;    // <= 0 表示不限次數
    }

    public static class CouponResult {
        public boolean ok;
        public String code = "";
        public String label = "";
        public int discount;
        public int used;
        public int maxUses;
        public String error = "";
    }

    public static class PendingWebLogin {
        public static final String ST_PENDING = "pending";
        public static final String ST_APPROVED = "approved";
        public static final String ST_CANCELLED = "cancelled";

        public final String reqId;
        public final String code;
        public final String clientIp;
        public final long createdAt;
        public volatile long lastPollAt;
        public volatile String status = ST_PENDING;
        public volatile String sessionToken = "";
        public volatile boolean tokenConsumed;
        public volatile String staffSid = "";
        public volatile String staffName = "";
        public volatile String staffRole = Db.ROLE_CASHIER;

        public PendingWebLogin(String reqId, String code, String clientIp, long now) {
            this.reqId = reqId;
            this.code = code;
            this.clientIp = clientIp == null ? "" : clientIp;
            this.createdAt = now;
            this.lastPollAt = now;
        }
    }

    public static class PollResult {
        public final String status;
        public final String code;
        public final String sessionToken;
        public final String staffSid;
        public final String staffName;
        public final String staffRole;

        public PollResult(String status, String code, String sessionToken, String staffSid, String staffName) {
            this(status, code, sessionToken, staffSid, staffName, Db.ROLE_CASHIER);
        }

        public PollResult(String status, String code, String sessionToken, String staffSid, String staffName, String staffRole) {
            this.status = status;
            this.code = code;
            this.sessionToken = sessionToken;
            this.staffSid = staffSid;
            this.staffName = staffName;
            this.staffRole = Db.normalizeRole(staffRole, Db.ROLE_CASHIER);
        }
    }

    public static class WebSession {
        public final String token;
        public final String sid;
        public final String name;
        public final String role;
        public final String clientIp;
        public final long createdAt;
        public volatile long lastActiveAt;

        public WebSession(String token, String sid, String name, String clientIp, long now) {
            this(token, sid, name, Db.ROLE_CASHIER, clientIp, now);
        }

        public WebSession(String token, String sid, String name, String role, String clientIp, long now) {
            this.token = token;
            this.sid = sid;
            this.name = name;
            this.role = Db.normalizeRole(role, Db.ROLE_CASHIER);
            this.clientIp = clientIp == null ? "" : clientIp;
            this.createdAt = now;
            this.lastActiveAt = now;
        }

        public boolean isAdmin() {
            return Db.ROLE_ADMIN.equalsIgnoreCase(role);
        }
    }

    public static class CheckoutException extends Exception {
        public final String errorCode;
        public CheckoutException(String msg) { this(msg, "CHECKOUT_ERROR"); }
        public CheckoutException(String msg, String errorCode) {
            super(msg);
            this.errorCode = (errorCode == null || errorCode.trim().length() == 0) ? "CHECKOUT_ERROR" : errorCode.trim();
        }
    }

    public static class ApiConflictException extends Exception {
        public final String errorCode;
        public final Db.Line currentItem;
        public ApiConflictException(String msg, String errorCode, Db.Line currentItem) {
            super(msg);
            this.errorCode = (errorCode == null || errorCode.trim().length() == 0) ? "CONFLICT" : errorCode.trim();
            this.currentItem = currentItem;
        }
    }

    public static class CheckoutOutcome {
        public final Db.Order order;
        public final boolean deduplicated;

        public CheckoutOutcome(Db.Order order, boolean deduplicated) {
            this.order = order;
            this.deduplicated = deduplicated;
        }
    }

    private static class IdempEntry {
        final long orderId;
        final String reqHash;
        final long createdAt;
        IdempEntry(long orderId, String reqHash, long createdAt) {
            this.orderId = orderId;
            this.reqHash = reqHash == null ? "" : reqHash;
            this.createdAt = createdAt;
        }
    }

    public interface ExtIdempAction {
        String execute() throws Exception;
    }

    private static class EphemeralBadge {
        final String uid;
        final long createdAt;
        EphemeralBadge(String uid, long createdAt) {
            this.uid = uid;
            this.createdAt = createdAt;
        }
    }

    public static class Report {
        public String title, period;
        public boolean allTime;
        public String shiftFilter = "", terminalFilter = "";
        public long from, to;
        public List<Db.Order> all = new ArrayList<Db.Order>();
        public List<Db.Order> valid = new ArrayList<Db.Order>();
        public List<Db.Order> voided = new ArrayList<Db.Order>();
        public int total, cashTotal, totalDiscount, totalQty, voidTotal;
        public Map<String, int[]> byMethod = new LinkedHashMap<String, int[]>(); // {筆數, 金額}
        public Map<String, int[]> byTerminal = new LinkedHashMap<String, int[]>(); // {筆數, 金額, 現金}
        public Map<String, int[]> byCashier = new LinkedHashMap<String, int[]>();  // {筆數, 金額, 現金}
        public Map<String, int[]> byShift = new LinkedHashMap<String, int[]>();    // {筆數, 金額, 現金}
        public Map<String, List<Db.Order>> shiftDetails = new LinkedHashMap<String, List<Db.Order>>(); // 班別 -> 依人員+時間排序之有效訂單
        public Map<String, Map<String, int[]>> byCategory = new LinkedHashMap<String, Map<String, int[]>>(); // {售出數, 金額, 剩餘庫存(-1不限)}
        public Map<String, int[]> byCoupon = new LinkedHashMap<String, int[]>(); // {次數, 折抵總額}
        public Map<String, int[]> byHour = new TreeMap<String, int[]>();         // HH:00 -> {筆數, 金額}
        public String firstNo = "", lastNo = "";
    }

    private static volatile AppCore instance;

    public final Context ctx;
    public final Db db;
    public final Printer printer;
    public final SharedPreferences sp;
    public final Bitmap logoBw;

    private volatile Db.Staff currentStaff;
    private volatile WebServer webServer;
    private volatile boolean webRunning;
    private volatile int webPort = DEFAULT_WEB_PORT;
    private volatile String webError = "";

    private static class PinGrant {
        final String clientIp;
        final int pinVersion;
        final long createdAt;
        PinGrant(String clientIp, int pinVersion, long createdAt) {
            this.clientIp = clientIp == null ? "" : clientIp;
            this.pinVersion = pinVersion;
            this.createdAt = createdAt;
        }
    }

    private final SecureRandom rng = new SecureRandom();
    private final Object webAuthLock = new Object();
    private final Object checkoutLock = new Object();
    private final Map<String, PendingWebLogin> pendingLogins = new LinkedHashMap<String, PendingWebLogin>();
    private final Map<String, Long> lastLoginReqByIp = new HashMap<String, Long>();
    private final Map<String, WebSession> webSessions = new LinkedHashMap<String, WebSession>();
    private final Map<String, PinGrant> pinGrants = new LinkedHashMap<String, PinGrant>();
    private volatile int pinVersion = 1;
    private final Map<String, IdempEntry> recentIdempKeys = new LinkedHashMap<String, IdempEntry>();
    private final Map<Long, EphemeralBadge> ephemeralBadgeUids = new LinkedHashMap<Long, EphemeralBadge>();
    private final Object ephemeralBadgeLock = new Object();
    private static final long EPHEMERAL_BADGE_TTL_MS = 10 * 60 * 1000L;
    private volatile Map<String, Integer> cachedSoldCounts;
    private volatile Map<String, Integer> cachedCouponUsage;
    private final java.util.concurrent.ExecutorService autoBackupExec = java.util.concurrent.Executors.newSingleThreadExecutor();
    private final java.util.concurrent.ExecutorService secLogExec = new java.util.concurrent.ThreadPoolExecutor(
            1, 1, 30L, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.ArrayBlockingQueue<Runnable>(128),
            new java.util.concurrent.ThreadPoolExecutor.DiscardPolicy());
    private int ordersSinceAutoBackup = 0;
    private final java.util.concurrent.atomic.AtomicBoolean autoBackupInFlight = new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean autoBackupPending = new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final int AUTO_BACKUP_ORDER_INTERVAL = 10;
    private static final long AUTO_BACKUP_TIME_INTERVAL_MS = 15 * 60 * 1000L;
    private static final int AUTO_BACKUP_MAX_FILES = 10;
    private volatile String latestPendingReqId = "";
    private volatile WebLoginListener webLoginListener;
    private volatile DataChangeListener dataChangeListener;
    private final Object stateChangeLock = new Object();
    private long stateRev = 1L;
    private final int[] revHistoryFlags = new int[64];
    private volatile long localIpCacheAt;
    private volatile Set<String> localIpCache = Collections.emptySet();
    private volatile LocalTls.TlsBundle tlsBundle;

    private AppCore(Context c) {
        this.ctx = c.getApplicationContext();
        this.db = new Db(this.ctx);
        this.sp = this.ctx.getSharedPreferences("sitcon_cfg", Context.MODE_PRIVATE);
        this.printer = new Printer();
        this.printer.bind(this.ctx);
        this.printer.setStateListener(new Runnable() {
            @Override public void run() { notifyDataChanged(REV_PRINTER); }
        });
        Bitmap bw = null;
        try { bw = BitmapFactory.decodeStream(this.ctx.getAssets().open("logo_bw.png")); } catch (Exception ignored) {}
        this.logoBw = bw;
        migrateLegacySecurity();
    }

    public static AppCore get(Context c) {
        if (instance == null) {
            synchronized (AppCore.class) {
                if (instance == null) instance = new AppCore(c);
            }
        }
        return instance;
    }

    public void setCurrentStaff(Db.Staff st) { this.currentStaff = st; }
    public Db.Staff getCurrentStaff() { return this.currentStaff; }
    public String currentStaffName() {
        Db.Staff s = this.currentStaff;
        if (s == null) return "";
        return (s.name != null && s.name.length() > 0) ? s.name : s.sid;
    }

    // ---------- 網頁主機生命週期與內建 HTTPS (TLS 1.2/1.3) ----------

    public boolean webTlsEnabled() { return sp.getBoolean("web_tls_enabled", true); }

    public void setWebTlsEnabled(boolean enabled, String actor, String source) {
        sp.edit().putBoolean("web_tls_enabled", enabled).apply();
        audit(actor, source, "WEB_TLS_TOGGLE", enabled ? "啟用內建 HTTPS (TLS)" : "切換為明文 HTTP");
        notifyDataChanged(REV_SETTINGS);
    }

    public synchronized LocalTls.TlsBundle ensureTlsBundle() throws Exception {
        if (tlsBundle == null) {
            tlsBundle = LocalTls.loadOrCreate(ctx, sp, getLocalIpSet());
        }
        return tlsBundle;
    }

    public synchronized LocalTls.TlsBundle regenerateTlsCert(String actor, String source) throws Exception {
        localIpCacheAt = 0L;
        tlsBundle = LocalTls.regenerate(ctx, sp, getLocalIpSet());
        String fpShort = tlsBundle.sha256Colon.length() > 23 ? (tlsBundle.sha256Colon.substring(0, 23) + "…") : tlsBundle.sha256Colon;
        audit(actor, source, "TLS_CERT_ROTATE", "重建 HTTPS 憑證（" + fpShort + "）");
        notifyDataChanged(REV_SETTINGS);
        return tlsBundle;
    }

    public String getTlsFingerprintColon() {
        try { return ensureTlsBundle().sha256Colon; } catch (Exception e) { return ""; }
    }

    public String getTlsFingerprintHex() {
        try { return ensureTlsBundle().sha256Hex; } catch (Exception e) { return ""; }
    }

    public String getTlsPem() throws Exception {
        return ensureTlsBundle().pem;
    }

    public boolean tlsCertMissingCurrentLanIp() {
        try {
            Set<String> san = ensureTlsBundle().sanIps;
            for (String ip : getLanIpList()) {
                if (!san.contains(ip)) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    public String webIpAllowlist() { return sp.getString("web_ip_allowlist", "").trim(); }

    public void setWebIpAllowlist(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.length() > 2048) s = s.substring(0, 2048);
        sp.edit().putString("web_ip_allowlist", s).apply();
        notifyDataChanged(REV_SETTINGS);
    }

    /** 驗證來源 IP 是否符合網頁 POS 白名單（留空不限；本機 127.0.0.1/::1 永遠放行以利 USB adb forward）。 */
    public boolean isWebIpAllowed(String clientIp) {
        String raw = webIpAllowlist();
        if (raw.length() == 0) return true;
        if (matchIpAllowlist("127.0.0.1, ::1", clientIp)) return true;
        return matchIpAllowlist(raw, clientIp);
    }

    public synchronized void startWebServer() throws Exception {
        if (webRunning && webServer != null && webServer.isRunning()) return;
        restartWebServer();
    }

    public synchronized void restartWebServer() throws Exception {
        stopWebServer();
        boolean useTls = webTlsEnabled();
        LocalTls.TlsBundle bundle = useTls ? ensureTlsBundle() : null;
        WebServer ws = new WebServer(this);
        ws.start(DEFAULT_WEB_PORT, useTls, bundle);
        this.webServer = ws;
        this.webPort = ws.getPort();
        this.webRunning = true;
        this.webError = "";
    }

    public synchronized void stopWebServer() {
        webRunning = false;
        synchronized (stateChangeLock) { stateChangeLock.notifyAll(); }
        if (webServer != null) {
            try { webServer.stop(); } catch (Exception ignored) {}
            webServer = null;
        }
        logoutAllWebSessions();
    }

    // ---------- 雙向即時狀態同步匯流排（NB55 ⇄ 網頁 POS ⇄ 外部 API） ----------

    public void setDataChangeListener(DataChangeListener l) { this.dataChangeListener = l; }

    public long getStateRev() {
        synchronized (stateChangeLock) { return stateRev; }
    }

    public void notifyDataChanged(int flags) {
        if ((flags & (REV_ORDERS | REV_CATALOG | REV_COUPONS)) != 0) {
            invalidateInventoryCache();
        }
        if (flags == 0) return;
        long nextRev;
        synchronized (stateChangeLock) {
            nextRev = ++stateRev;
            revHistoryFlags[(int) (nextRev & 63)] = flags;
            stateChangeLock.notifyAll();
        }
        DataChangeListener l = this.dataChangeListener;
        if (l != null) {
            try { l.onDataChanged(nextRev, flags); } catch (Exception ignored) {}
        }
    }

    /** 阻塞等待直到狀態版本號大於 sinceRev 或逾時（供網頁 /api/sync 長輪詢即時推送使用）。 */
    public StateChangeSnapshot waitForStateChange(long sinceRev, long maxWaitMs) {
        long deadline = System.currentTimeMillis() + Math.max(0L, maxWaitMs);
        synchronized (stateChangeLock) {
            while (stateRev == sinceRev && webRunning) {
                long rem = deadline - System.currentTimeMillis();
                if (rem <= 0L) break;
                try { stateChangeLock.wait(rem); } catch (InterruptedException ie) { break; }
            }
            if (stateRev == sinceRev) return new StateChangeSnapshot(stateRev, 0);
            int merged = 0;
            if (sinceRev <= 0L || stateRev < sinceRev || stateRev - sinceRev >= 64L) {
                merged = REV_ALL;
            } else {
                for (long r = sinceRev + 1L; r <= stateRev; r++) {
                    merged |= revHistoryFlags[(int) (r & 63)];
                }
            }
            return new StateChangeSnapshot(stateRev, merged);
        }
    }

    public boolean isWebRunning() { return webRunning && webServer != null && webServer.isRunning(); }
    public boolean webHostDesired() { return sp.getBoolean("web_host_desired", false); }
    public void setWebHostDesired(boolean on) { sp.edit().putBoolean("web_host_desired", on).apply(); }
    public boolean isWebTlsActive() { return isWebRunning() && webServer.isTlsActive(); }
    public int getWebPort() { return webPort; }
    public String getWebError() { return webError; }
    public void setWebError(String err) { this.webError = err == null ? "" : err; }

    // ---------- 安全性：PIN PBKDF2 雜湊、NFC 卡號 HMAC 雜湊、舊資料自動遷移 ----------

    private void migrateLegacySecurity() {
        // 1. 確保本機 NFC HMAC 金鑰存在
        ensureCardHmacKey();
        // 2. 遷移舊版明文 web_pin -> 鹽值 PBKDF2-HMAC-SHA256
        String legacyPin = sp.getString("web_pin", "");
        if (legacyPin != null && legacyPin.trim().length() > 0 && sp.getString("web_pin_hash", "").length() == 0) {
            setWebPinInternal(legacyPin.trim(), false);
        } else if (sp.contains("web_pin")) {
            sp.edit().remove("web_pin").apply();
        }
        // 3. 遷移 SQLite 內舊版明文 NFC 卡號 -> 本機 HMAC 雜湊
        try {
            List<Db.Staff> all = db.allStaff();
            boolean needMig = false;
            for (Db.Staff s : all) {
                if (s.card != null && s.card.length() > 0 && !s.card.startsWith(CARD_HASH_PREFIX)) {
                    needMig = true;
                    break;
                }
            }
            if (needMig) {
                SQLiteDatabase w = db.getWritableDatabase();
                w.beginTransaction();
                try {
                    for (Db.Staff s : all) {
                        if (s.card != null && s.card.length() > 0 && !s.card.startsWith(CARD_HASH_PREFIX)) {
                            db.upsertStaff(s.sid, s.name, hashCardUid(s.card));
                        }
                    }
                    w.setTransactionSuccessful();
                } finally {
                    w.endTransaction();
                }
            }
        } catch (Exception ignored) {}
        // 4. 一次性清理舊版升級殘留：移除外部儲存區舊明文自動備份與 SQLite sync_event 舊明文 badgeUid
        if (!sp.getBoolean("v251_legacy_scrub_done", false)) {
            try {
                File oldExt = ctx.getExternalFilesDir("backups");
                if (oldExt != null && oldExt.isDirectory()) {
                    File[] oldFiles = oldExt.listFiles();
                    if (oldFiles != null) {
                        for (File f : oldFiles) {
                            String fn = f.getName();
                            if (f.isFile() && fn.startsWith("auto_backup_") && (fn.endsWith(".json") || fn.endsWith(".tmp"))) {
                                f.delete();
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
            try { db.scrubLegacyPlainBadgeUids(); } catch (Exception ignored) {}
            sp.edit().putBoolean("v251_legacy_scrub_done", true).apply();
        }
    }

    private static final String AAD_CARD_HMAC = "card_hmac_key";
    private static final String AAD_EXT_API_KEY = "ext_api_key";

    private synchronized byte[] ensureCardHmacKey() {
        String enc = sp.getString("card_hmac_key_enc", "");
        if (enc.length() > 0) {
            byte[] k = LocalTls.unwrapSecret(ctx, sp, enc, AAD_CARD_HMAC);
            if (k != null && k.length == 32) {
                if (!LocalTls.isV2Blob(enc)) {
                    try {
                        sp.edit()
                                .putString("card_hmac_key_enc", LocalTls.wrapSecret(ctx, sp, k, AAD_CARD_HMAC))
                                .remove("vault_fb_aes_v1")
                                .apply();
                    } catch (Exception ignored) {}
                }
                return k;
            }
            // 絕不覆寫既有的 card_hmac_key_enc，避免暫時性 KeyStore 異常造成所有已綁卡管理員永久鎖死
            throw new IllegalStateException("無法解密既有本機 NFC 金鑰，拒絕覆蓋以免鎖死管理員卡片");
        }
        // 遷移舊版明文 card_hmac_key -> AndroidKeyStore AES-GCM（v2 + AAD）加密保存
        String legacyHex = sp.getString("card_hmac_key", "");
        byte[] k = null;
        if (legacyHex.length() == 64) {
            byte[] parsed = fromHex(legacyHex);
            if (parsed != null && parsed.length == 32) k = parsed;
        }
        if (k == null) {
            k = new byte[32];
            rng.nextBytes(k);
        }
        try {
            String wrapped = LocalTls.wrapSecret(ctx, sp, k, AAD_CARD_HMAC);
            sp.edit().putString("card_hmac_key_enc", wrapped).remove("card_hmac_key").remove("vault_fb_aes_v1").apply();
        } catch (Exception e) {
            throw new IllegalStateException("無法安全保護本機 NFC 金鑰", e);
        }
        return k;
    }

    public String hashCardUid(String rawUid) {
        if (rawUid == null) return "";
        String trimmed = rawUid.trim();
        if (trimmed.length() == 0) return "";
        if (trimmed.startsWith(CARD_HASH_PREFIX)) return trimmed;
        String norm = trimmed.replace(":", "").replace("-", "").replace(" ", "").toUpperCase(Locale.US);
        if (norm.length() == 0) return "";
        byte[] key = ensureCardHmacKey();
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            byte[] out = mac.doFinal(norm.getBytes("UTF-8"));
            return CARD_HASH_PREFIX + toHex(out);
        } catch (Exception e) {
            throw new IllegalStateException("NFC 卡號雜湊失敗", e);
        } finally {
            java.util.Arrays.fill(key, (byte) 0);
        }
    }

    public Db.Staff staffByCardUid(String rawUid) {
        if (rawUid == null || rawUid.trim().length() == 0) return null;
        String hashed = hashCardUid(rawUid);
        Db.Staff st = db.staffByCard(hashed);
        if (st != null) return st;
        // 相容備援：若仍有未遷移的舊明文列，命中即升級為雜湊
        String norm = rawUid.trim().replace(":", "").replace(" ", "").toUpperCase(Locale.US);
        st = db.staffByCard(norm);
        if (st != null) {
            db.upsertStaff(st.sid, st.name, hashed);
            st.card = hashed;
        }
        return st;
    }

    /** 正規化並驗證 7-byte NTAG213/215/216 名牌 UID（對齊 SITCON 2027 大地遊戲唯讀標準：14 位大寫十六進位）。 */
    public static String normalizeNtagUid(String raw) {
        if (raw == null) return "";
        String norm = raw.replaceAll("[\\s:-]", "").toUpperCase(Locale.US);
        return norm.matches("[0-9A-F]{14}") ? norm : "";
    }

    public static boolean isValidNtagUid(String raw) {
        return normalizeNtagUid(raw).length() == 14;
    }

    public void bindStaffCard(String sid, String name, String rawUid) {
        String role = db.adminCardCount() == 0 ? Db.ROLE_ADMIN : null;
        bindStaffCard(sid, name, rawUid, role);
    }

    /** 驗證綁卡／角色變更後不會使已綁卡管理員歸零，也不會搶走最後一位管理員的卡片。 */
    static int validateBindAdminGuard(int adminCards, boolean targetWasBoundAdmin,
                                      boolean cardHeldByOtherAdmin, String finalRole) {
        int nextAdminCards = adminCards
                - (targetWasBoundAdmin ? 1 : 0)
                - (cardHeldByOtherAdmin ? 1 : 0)
                + (Db.ROLE_ADMIN.equals(finalRole) ? 1 : 0);
        if (cardHeldByOtherAdmin && adminCards <= 1) {
            throw new IllegalStateException("此卡為最後一位管理員的卡片，無法轉綁給他人（請先新增備用管理員卡）");
        }
        if (nextAdminCards < 1) {
            throw new IllegalStateException("至少需保留 1 位已綁 NFC 卡的管理員，無法降級或轉綁最後管理員卡");
        }
        return nextAdminCards;
    }

    /** 驗證批次人員匯入／還原交易提交前仍保有至少一位已綁 NFC 卡的管理員。 */
    static void validateStaffImportAdminInvariant(int boundCardCount, int adminCardCount) {
        if (boundCardCount > 0 && adminCardCount == 0) {
            throw new IllegalStateException("匯入失敗：至少需保留 1 位已綁 NFC 卡的管理員，已自動回滾（請檢查角色欄或卡號欄）");
        }
    }

    /** 計算人員名單批次異動後，哪些人員被降級或卡片遺失／遭轉綁而須即時撤銷既有網頁 Session。 */
    static Set<String> collectStaffSidsToRevoke(Map<String, Db.Staff> beforeBySid, Map<String, Db.Staff> afterBySid) {
        Set<String> revoke = new LinkedHashSet<String>();
        if (beforeBySid == null) return revoke;
        for (Map.Entry<String, Db.Staff> en : beforeBySid.entrySet()) {
            String sid = en.getKey();
            Db.Staff prev = en.getValue();
            if (prev == null) continue;
            Db.Staff cur = afterBySid == null ? null : afterBySid.get(sid);
            boolean demoted = prev.isAdmin() && (cur == null || !cur.isAdmin());
            String prevCard = prev.card == null ? "" : prev.card.trim();
            String curCard = (cur == null || cur.card == null) ? "" : cur.card.trim();
            boolean cardLostOrChanged = prevCard.length() > 0 && !prevCard.equals(curCard);
            if (demoted || cardLostOrChanged) {
                revoke.add(sid);
            }
        }
        return revoke;
    }

    public void bindStaffCard(String sidRaw, String name, String rawUid, String role) {
        String sid = sidRaw == null ? "" : sidRaw.trim().toUpperCase(Locale.US);
        if (sid.length() == 0) throw new IllegalArgumentException("請輸入人員代號");
        String cardHash = hashCardUid(rawUid);
        if (cardHash.length() == 0) throw new IllegalArgumentException("無效的卡片 UID");
        synchronized (checkoutLock) {
            int adminCards = db.adminCardCount();
            Db.Staff existingTarget = db.staff(sid);
            Db.Staff prevHolder = db.staffByCard(cardHash);
            String finalRole;
            if (adminCards == 0) {
                finalRole = Db.ROLE_ADMIN;
            } else if (role != null && role.trim().length() > 0) {
                finalRole = Db.normalizeRole(role, Db.ROLE_CASHIER);
            } else if (existingTarget != null) {
                finalRole = Db.normalizeRole(existingTarget.role, Db.ROLE_CASHIER);
            } else {
                finalRole = Db.ROLE_CASHIER;
            }

            boolean targetWasBoundAdmin = existingTarget != null && existingTarget.isAdmin()
                    && existingTarget.card != null && existingTarget.card.trim().length() > 0;
            boolean cardHeldByOtherAdmin = prevHolder != null && !prevHolder.sid.equalsIgnoreCase(sid) && prevHolder.isAdmin();
            validateBindAdminGuard(adminCards, targetWasBoundAdmin, cardHeldByOtherAdmin, finalRole);

            db.upsertStaff(sid, name, cardHash, finalRole);
            if (prevHolder != null && !prevHolder.sid.equalsIgnoreCase(sid)) {
                revokeWebSessionsForStaff(prevHolder.sid);
            }
            if (existingTarget != null && existingTarget.isAdmin() && !Db.ROLE_ADMIN.equals(finalRole)) {
                revokeWebSessionsForStaff(sid);
            }
            if (currentStaff != null && sid.equalsIgnoreCase(currentStaff.sid)) {
                currentStaff.role = finalRole;
            }
        }
        notifyDataChanged(REV_STAFF);
    }

    /** 變更工作人員角色（admin/cashier），禁止降級最後一位已綁卡實體管理員，且降級時即時撤銷既有網頁管理員 Session。 */
    public void updateStaffRole(String sidRaw, String newRoleRaw, String actor, String source) {
        String sid = sidRaw == null ? "" : sidRaw.trim().toUpperCase(Locale.US);
        if (sid.length() == 0) throw new IllegalArgumentException("請指定人員編號");
        String targetRole = Db.normalizeRole(newRoleRaw, Db.ROLE_CASHIER);
        synchronized (checkoutLock) {
            Db.Staff st = db.staff(sid);
            if (st == null) throw new IllegalArgumentException("找不到工作人員：" + sid);
            boolean hasCard = st.card != null && st.card.length() > 0;
            if (!Db.ROLE_ADMIN.equals(targetRole) && st.isAdmin() && hasCard && db.adminCardCount() <= 1) {
                throw new IllegalStateException("至少需保留 1 位已綁 NFC 卡的管理員，無法降級");
            }
            db.updateStaffRole(sid, targetRole);
            if (!Db.ROLE_ADMIN.equals(targetRole)) {
                revokeWebSessionsForStaff(sid);
            }
            if (currentStaff != null && sid.equalsIgnoreCase(currentStaff.sid)) {
                currentStaff.role = targetRole;
            }
        }
        audit(actor, source, "STAFF_ROLE_CHANGE", sid + " -> " + targetRole);
        notifyDataChanged(REV_STAFF);
    }

    public boolean hasWebPin() {
        return sp.getString("web_pin_hash", "").length() > 0 && sp.getString("web_pin_salt", "").length() > 0;
    }

    public void setWebPin(String pin) {
        setWebPinInternal(pin, true);
    }

    private void setWebPinInternal(String pin, boolean revokeSessions) {
        String p = pin == null ? "" : pin.trim();
        if (p.length() == 0) {
            sp.edit().remove("web_pin").remove("web_pin_hash").remove("web_pin_salt").apply();
        } else {
            byte[] salt = new byte[16];
            rng.nextBytes(salt);
            byte[] hash = derivePinHash(p, salt, PIN_PBKDF2_ITERS);
            sp.edit()
                    .remove("web_pin")
                    .putString("web_pin_salt", toHex(salt))
                    .putString("web_pin_hash", PIN_HASH_V2_PREFIX + toHex(hash))
                    .apply();
        }
        synchronized (webAuthLock) {
            pinVersion++;
            pinGrants.clear();
        }
        if (revokeSessions) logoutAllWebSessions();
        notifyDataChanged(REV_SETTINGS | REV_STAFF);
    }

    public boolean verifyWebPin(String candidate) {
        String storedHash = sp.getString("web_pin_hash", "");
        String saltHex = sp.getString("web_pin_salt", "");
        if (storedHash.length() == 0 || saltHex.length() == 0) return true;
        if (candidate == null) return false;
        String c = candidate.trim();
        if (c.length() == 0 || c.length() > 128) return false;
        boolean isV2 = storedHash.startsWith(PIN_HASH_V2_PREFIX);
        String expectedHex = isV2 ? storedHash.substring(PIN_HASH_V2_PREFIX.length()) : storedHash;
        byte[] salt = fromHex(saltHex);
        byte[] expected = fromHex(expectedHex);
        if (salt == null || expected == null || expected.length != 32) return false;
        try {
            byte[] actual = derivePinHash(c, salt, isV2 ? PIN_PBKDF2_ITERS : PIN_PBKDF2_ITERS_LEGACY);
            boolean ok = MessageDigest.isEqual(expected, actual);
            if (ok && !isV2) {
                // 無縫升級舊版 10,000 次 PBKDF2 雜湊至 100,000 次
                byte[] newSalt = new byte[16];
                rng.nextBytes(newSalt);
                byte[] newHash = derivePinHash(c, newSalt, PIN_PBKDF2_ITERS);
                sp.edit()
                        .putString("web_pin_salt", toHex(newSalt))
                        .putString("web_pin_hash", PIN_HASH_V2_PREFIX + toHex(newHash))
                        .apply();
            }
            return ok;
        } catch (Exception e) {
            // Fail-Closed：任何密碼學異常一律拒絕驗證
            return false;
        }
    }

    /** 簽發單次 PIN 驗證後的高熵 Grant Token（綁定來源 IP 與 PIN 版本，後續請求不再重跑 PBKDF2 也不傳明文 PIN）。 */
    public String issuePinGrant(String clientIp) {
        long now = System.currentTimeMillis();
        String ip = clientIp == null ? "" : clientIp.trim();
        String tok = randomHex(24);
        synchronized (webAuthLock) {
            java.util.Iterator<Map.Entry<String, PinGrant>> it = pinGrants.entrySet().iterator();
            while (it.hasNext()) {
                PinGrant g = it.next().getValue();
                if (g.pinVersion != pinVersion || now - g.createdAt > WEB_SESSION_MAX_MS) it.remove();
            }
            if (pinGrants.size() >= 64) {
                java.util.Iterator<String> first = pinGrants.keySet().iterator();
                if (first.hasNext()) { first.next(); first.remove(); }
            }
            pinGrants.put(tok, new PinGrant(ip, pinVersion, now));
        }
        return tok;
    }

    public boolean verifyPinGrant(String token, String clientIp) {
        if (!hasWebPin()) return true;
        if (token == null || token.trim().length() == 0) return false;
        long now = System.currentTimeMillis();
        String ip = clientIp == null ? "" : clientIp.trim();
        synchronized (webAuthLock) {
            PinGrant g = pinGrants.get(token.trim());
            if (g == null) return false;
            if (g.pinVersion != pinVersion || now - g.createdAt > WEB_SESSION_MAX_MS) {
                pinGrants.remove(token.trim());
                return false;
            }
            return g.clientIp.length() == 0 || g.clientIp.equals(ip);
        }
    }

    private static byte[] derivePinHash(String pin, byte[] salt, int iters) {
        try {
            PBEKeySpec spec = new PBEKeySpec(pin.toCharArray(), salt, iters, 256);
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            byte[] out = skf.generateSecret(spec).getEncoded();
            if (out == null || out.length != 32) throw new IllegalStateException("PBKDF2 length error");
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("PBKDF2 衍生失敗", e);
        }
    }

    private static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x & 0xFF));
        return sb.toString();
    }

    private static byte[] fromHex(String hex) {
        if (hex == null || (hex.length() & 1) != 0) return null;
        int n = hex.length() / 2;
        byte[] out = new byte[n];
        try {
            for (int i = 0; i < n; i++) {
                out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    public Set<String> getLocalIpSet() {
        long now = System.currentTimeMillis();
        if (now - localIpCacheAt < 3000L && !localIpCache.isEmpty()) return localIpCache;
        Set<String> set = new HashSet<String>();
        set.add("127.0.0.1");
        set.add("localhost");
        set.add("::1");
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp()) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    String h = addr.getHostAddress();
                    if (h != null) {
                        int pct = h.indexOf('%');
                        if (pct >= 0) h = h.substring(0, pct);
                        set.add(h.toLowerCase(Locale.US));
                    }
                }
            }
        } catch (Exception ignored) {}
        localIpCache = set;
        localIpCacheAt = now;
        return set;
    }

    public List<String> getLanIpList() {
        List<String> preferred = new ArrayList<String>();
        List<String> others = new ArrayList<String>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback() || nif.isVirtual()) continue;
                String name = nif.getName() == null ? "" : nif.getName().toLowerCase(Locale.US);
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String host = addr.getHostAddress();
                        if (host == null || host.startsWith("169.254.")) continue;
                        if (name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("eth") || name.startsWith("swlan")) {
                            preferred.add(host);
                        } else {
                            others.add(host);
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        List<String> out = new ArrayList<String>(preferred);
        out.addAll(others);
        return out;
    }

    public List<String> getLanUrls() {
        int port = getWebPort();
        String scheme = (isWebRunning() ? isWebTlsActive() : webTlsEnabled()) ? "https://" : "http://";
        List<String> out = new ArrayList<String>();
        for (String host : getLanIpList()) {
            out.add(scheme + host + ":" + port);
        }
        return out;
    }

    // ---------- 網頁工作人員 NB55 授權與 Session ----------

    public void setWebLoginListener(WebLoginListener l) { this.webLoginListener = l; }

    private void notifyWebLoginChanged() {
        WebLoginListener l = this.webLoginListener;
        if (l != null) {
            try { l.onWebLoginStateChanged(); } catch (Exception ignored) {}
        }
    }

    public String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        rng.nextBytes(b);
        return toHex(b);
    }

    private void pruneWebAuthLocked(long now) {
        java.util.Iterator<Map.Entry<String, PendingWebLogin>> it = pendingLogins.entrySet().iterator();
        while (it.hasNext()) {
            PendingWebLogin p = it.next().getValue();
            if (PendingWebLogin.ST_PENDING.equals(p.status)) {
                if (now - p.lastPollAt > WEB_LOGIN_POLL_TTL_MS || now - p.createdAt > 5 * 60 * 1000L) it.remove();
            } else if (p.tokenConsumed || now - p.lastPollAt > 30 * 1000L) {
                it.remove();
            }
        }
        java.util.Iterator<Map.Entry<String, Long>> rit = lastLoginReqByIp.entrySet().iterator();
        while (rit.hasNext()) {
            if (now - rit.next().getValue().longValue() > 60 * 1000L) rit.remove();
        }
        java.util.Iterator<Map.Entry<String, WebSession>> sit = webSessions.entrySet().iterator();
        while (sit.hasNext()) {
            WebSession ws = sit.next().getValue();
            if (now - ws.lastActiveAt > WEB_RELOCK_MS || now - ws.createdAt > WEB_SESSION_MAX_MS) sit.remove();
        }
        if (latestPendingReqId.length() > 0 && !pendingLogins.containsKey(latestPendingReqId)) {
            latestPendingReqId = "";
            for (PendingWebLogin p : pendingLogins.values()) {
                if (PendingWebLogin.ST_PENDING.equals(p.status)) latestPendingReqId = p.reqId;
            }
        }
    }

    /** 建立網頁登入請求：限制同 IP 頻率與每 IP 僅保留 1 筆，全域上限防洪；達上限回傳 null。 */
    public PendingWebLogin createWebLoginRequest(String clientIp) {
        String ip = clientIp == null ? "" : clientIp.trim();
        long now = System.currentTimeMillis();
        PendingWebLogin req;
        synchronized (webAuthLock) {
            pruneWebAuthLocked(now);
            Long prevAt = lastLoginReqByIp.get(ip);
            if (prevAt != null && now - prevAt.longValue() < LOGIN_REQ_COOLDOWN_MS) {
                for (PendingWebLogin existing : pendingLogins.values()) {
                    if (PendingWebLogin.ST_PENDING.equals(existing.status) && existing.clientIp.equals(ip)) {
                        existing.lastPollAt = now;
                        return existing;
                    }
                }
            }
            // 移除同 IP 舊的未完成請求，避免單一裝置洗版
            java.util.Iterator<Map.Entry<String, PendingWebLogin>> it = pendingLogins.entrySet().iterator();
            while (it.hasNext()) {
                PendingWebLogin p = it.next().getValue();
                if (p.clientIp.equals(ip) && PendingWebLogin.ST_PENDING.equals(p.status)) it.remove();
            }
            int activePending = 0;
            for (PendingWebLogin p : pendingLogins.values()) {
                if (PendingWebLogin.ST_PENDING.equals(p.status)) activePending++;
            }
            if (activePending >= MAX_PENDING_LOGINS) return null;

            req = new PendingWebLogin(randomHex(16), String.format(Locale.US, "%04d", rng.nextInt(10000)), ip, now);
            pendingLogins.put(req.reqId, req);
            lastLoginReqByIp.put(ip, Long.valueOf(now));
            latestPendingReqId = req.reqId;
        }
        notifyWebLoginChanged();
        return req;
    }

    /** 輪詢登入狀態：必須吻合原請求 IP；核准後的 sessionToken 僅發放一次即銷毀。 */
    public PollResult pollWebLoginRequest(String reqId, String clientIp) {
        String ip = clientIp == null ? "" : clientIp.trim();
        long now = System.currentTimeMillis();
        synchronized (webAuthLock) {
            pruneWebAuthLocked(now);
            PendingWebLogin p = (reqId != null && reqId.length() > 0) ? pendingLogins.get(reqId) : null;
            if (p == null) return null;
            if (p.clientIp.length() > 0 && !p.clientIp.equals(ip)) return null;
            p.lastPollAt = now;
            if (PendingWebLogin.ST_PENDING.equals(p.status)) {
                return new PollResult(p.status, p.code, "", "", "");
            }
            if (PendingWebLogin.ST_APPROVED.equals(p.status)) {
                if (p.tokenConsumed || p.sessionToken == null || p.sessionToken.length() == 0) {
                    pendingLogins.remove(p.reqId);
                    return null;
                }
                String tok = p.sessionToken;
                String sid = p.staffSid;
                String nm = p.staffName;
                String role = p.staffRole;
                p.sessionToken = "";
                p.tokenConsumed = true;
                pendingLogins.remove(p.reqId);
                return new PollResult(PendingWebLogin.ST_APPROVED, p.code, tok, sid, nm, role);
            }
            String st = p.status;
            String code = p.code;
            pendingLogins.remove(p.reqId);
            return new PollResult(st, code, "", "", "", Db.ROLE_CASHIER);
        }
    }

    public PendingWebLogin getActivePendingWebLogin() {
        long now = System.currentTimeMillis();
        synchronized (webAuthLock) {
            pruneWebAuthLocked(now);
            if (latestPendingReqId.length() > 0) {
                PendingWebLogin p = pendingLogins.get(latestPendingReqId);
                if (p != null && PendingWebLogin.ST_PENDING.equals(p.status)) return p;
            }
            PendingWebLogin latest = null;
            for (PendingWebLogin p : pendingLogins.values()) {
                if (PendingWebLogin.ST_PENDING.equals(p.status)) latest = p;
            }
            return latest;
        }
    }

    /** 回傳目前所有待核准之網頁登入請求（依時間新至舊），供 NB55 精準挑選核對。 */
    public List<PendingWebLogin> getPendingWebLogins() {
        long now = System.currentTimeMillis();
        List<PendingWebLogin> out = new ArrayList<PendingWebLogin>();
        synchronized (webAuthLock) {
            pruneWebAuthLocked(now);
            for (PendingWebLogin p : pendingLogins.values()) {
                if (PendingWebLogin.ST_PENDING.equals(p.status)) out.add(p);
            }
        }
        Collections.reverse(out);
        return out;
    }

    /** 嚴格核准指定 reqId：絕不自動退回核准其他請求，杜絕登入劫持。 */
    public WebSession approveWebLogin(String reqId, Db.Staff staff) {
        return approveWebLogin(reqId, staff, null);
    }

    /** 嚴格核准指定 reqId 並指定工作階段權限（admin / cashier）；非管理員人員不得核發管理員工作階段。 */
    public WebSession approveWebLogin(String reqId, Db.Staff staff, String roleOverride) {
        if (reqId == null || reqId.trim().length() == 0) return null;
        long now = System.currentTimeMillis();
        String sid = (staff != null && staff.sid != null && staff.sid.length() > 0) ? staff.sid : "STAFF";
        String name = (staff != null && staff.name != null && staff.name.length() > 0) ? staff.name : sid;
        String effRole;
        if (staff != null && !staff.isAdmin()) {
            effRole = Db.ROLE_CASHIER;
        } else if (roleOverride != null && roleOverride.trim().length() > 0) {
            effRole = Db.normalizeRole(roleOverride, Db.ROLE_CASHIER);
        } else {
            effRole = (staff != null && staff.role != null) ? Db.normalizeRole(staff.role, Db.ROLE_CASHIER) : Db.ROLE_CASHIER;
        }
        WebSession sess;
        synchronized (webAuthLock) {
            pruneWebAuthLocked(now);
            PendingWebLogin target = pendingLogins.get(reqId.trim());
            if (target == null || !PendingWebLogin.ST_PENDING.equals(target.status)) return null;
            String tok = randomHex(24);
            sess = new WebSession(tok, sid, name, effRole, target.clientIp, now);
            webSessions.put(tok, sess);
            target.sessionToken = tok;
            target.staffSid = sid;
            target.staffName = name;
            target.staffRole = effRole;
            target.status = PendingWebLogin.ST_APPROVED;
            if (target.reqId.equals(latestPendingReqId)) latestPendingReqId = "";
        }
        notifyWebLoginChanged();
        return sess;
    }

    public void cancelWebLogin(String reqId) {
        if (reqId == null || reqId.trim().length() == 0) return;
        synchronized (webAuthLock) {
            PendingWebLogin target = pendingLogins.get(reqId.trim());
            if (target != null && PendingWebLogin.ST_PENDING.equals(target.status)) {
                target.status = PendingWebLogin.ST_CANCELLED;
                if (target.reqId.equals(latestPendingReqId)) latestPendingReqId = "";
            }
        }
        notifyWebLoginChanged();
    }

    /** 驗證網頁 Session：綁定來源 IP、檢查閒置/總期限，並確認人員仍在授權名單內。 */
    public WebSession verifyWebSession(String token, String clientIp) {
        return verifyWebSession(token, clientIp, true);
    }

    /** touchSession=false 供背景庫存輪詢使用，避免重置 10 分鐘閒置自動鎖定計時器。 */
    public WebSession verifyWebSession(String token, String clientIp, boolean touchSession) {
        if (token == null || token.trim().length() == 0) return null;
        String tok = token.trim();
        String ip = clientIp == null ? "" : clientIp.trim();
        long now = System.currentTimeMillis();
        LinkedHashSet<String> allowedStaff = staffList();
        synchronized (webAuthLock) {
            pruneWebAuthLocked(now);
            WebSession s = webSessions.get(tok);
            if (s == null) return null;
            if (now - s.lastActiveAt > WEB_RELOCK_MS || now - s.createdAt > WEB_SESSION_MAX_MS) {
                webSessions.remove(tok);
                return null;
            }
            if (s.clientIp.length() > 0 && !s.clientIp.equals(ip)) {
                return null;
            }
            if (!allowedStaff.isEmpty() && !allowedStaff.contains(s.sid)) {
                webSessions.remove(tok);
                return null;
            }
            if (touchSession) s.lastActiveAt = now;
            return s;
        }
    }

    public void logoutWebSession(String token) {
        if (token == null) return;
        synchronized (webAuthLock) { webSessions.remove(token.trim()); }
        notifyWebLoginChanged();
        notifyDataChanged(REV_STAFF);
    }

    public void logoutAllWebSessions() {
        synchronized (webAuthLock) {
            webSessions.clear();
            pendingLogins.clear();
            latestPendingReqId = "";
        }
        notifyWebLoginChanged();
        notifyDataChanged(REV_STAFF);
    }

    /** 撤銷指定工作人員的所有既有網頁 Session（用於遺失卡解綁、刪除或降級）。 */
    public void revokeWebSessionsForStaff(String sidRaw) {
        if (sidRaw == null || sidRaw.trim().length() == 0) return;
        String sid = sidRaw.trim();
        boolean kicked = false;
        synchronized (webAuthLock) {
            java.util.Iterator<Map.Entry<String, WebSession>> it = webSessions.entrySet().iterator();
            while (it.hasNext()) {
                if (sid.equalsIgnoreCase(it.next().getValue().sid)) {
                    it.remove();
                    kicked = true;
                }
            }
        }
        if (kicked) notifyWebLoginChanged();
    }

    public List<WebSession> getActiveWebSessions() {
        long now = System.currentTimeMillis();
        synchronized (webAuthLock) {
            pruneWebAuthLocked(now);
            return new ArrayList<WebSession>(webSessions.values());
        }
    }

    // ---------- SITCON 2027 設定、商品目錄、折扣碼 ----------

    public String prefix() { return Db.sanitizePrefix(sp.getString("prefix", "S27")); }
    public String catalogRaw() { return sp.getString("catalog", defaultCatalog()); }
    public String couponsRaw() { return sp.getString("coupons", defaultCoupons()); }
    public String footer() { return sp.getString("footer", defaultFooter()); }
    public boolean stubEnabled() { return sp.getBoolean("stub", false); }
    public boolean testWatermarkEnabled() { return sp.getBoolean("watermark_test", false); }
    public int cashFloat() { return Math.max(0, sp.getInt("cash_float", 0)); }
    public void setCashFloat(int amt) {
        sp.edit().putInt("cash_float", Math.max(0, Math.min(1000000, amt))).apply();
        notifyDataChanged(REV_SETTINGS);
    }

    // ---------- 班別與收銀台分帳設定 ----------

    public static String defaultShifts() {
        return "班A\n班B\n班C";
    }

    public String shiftsRaw() {
        String s = sp.getString("shifts", defaultShifts());
        return (s == null || s.trim().length() == 0) ? defaultShifts() : s;
    }

    public List<String> shiftList() {
        LinkedHashSet<String> set = new LinkedHashSet<String>();
        for (String line : shiftsRaw().split("[\r\n,，、]+")) {
            String t = line.trim();
            if (t.length() > 24) t = t.substring(0, 24);
            if (t.length() > 0) set.add(t);
        }
        if (set.isEmpty()) {
            set.add("班A");
            set.add("班B");
            set.add("班C");
        }
        return new ArrayList<String>(set);
    }

    public String currentShift() {
        String s = sp.getString("current_shift", "");
        if (s != null && s.trim().length() > 0) return s.trim();
        return shiftList().get(0);
    }

    /** 將英文字母序號遞增（A→B ... Z→AA → AB），供班A/班B/班C... 無限延伸。 */
    public static String incrementAlphaSuffix(String letters) {
        if (letters == null || letters.length() == 0) return "A";
        char[] arr = letters.toUpperCase(Locale.US).toCharArray();
        for (int i = arr.length - 1; i >= 0; i--) {
            if (arr[i] < 'Z') {
                arr[i] = (char) (arr[i] + 1);
                return new String(arr);
            }
            arr[i] = 'A';
        }
        return "A" + new String(arr);
    }

    /** 計算下一個班別名稱（優先走設定清單，超過上限時依 班A→班B→班C→...→班Z→班AA 自動無限延伸）。 */
    public String nextShiftName(String currentRaw) {
        String cur = (currentRaw == null || currentRaw.trim().length() == 0) ? currentShift() : currentRaw.trim();
        List<String> preset = shiftList();
        int idx = preset.indexOf(cur);
        if (idx >= 0 && idx + 1 < preset.size()) {
            return preset.get(idx + 1);
        }
        // 尾端為英文字母（如 班A、班B、班Z、ShiftA）→ 自動遞增（班C、班D...班AA）
        int split = cur.length();
        while (split > 0) {
            char ch = cur.charAt(split - 1);
            if ((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z')) split--;
            else break;
        }
        if (split < cur.length()) {
            String prefix = cur.substring(0, split);
            String nextAlpha = incrementAlphaSuffix(cur.substring(split));
            String cand = prefix + nextAlpha;
            return cand.length() > 24 ? cand.substring(0, 24) : cand;
        }
        // 含數字序號（如 第1班、班1）→ 數字 + 1
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(.*?)(\\d+)(\\D*)$").matcher(cur);
        if (m.matches()) {
            try {
                long num = Long.parseLong(m.group(2)) + 1L;
                String cand = m.group(1) + num + m.group(3);
                return cand.length() > 24 ? cand.substring(0, 24) : cand;
            } catch (Exception ignored) {}
        }
        String fallback = cur + "2";
        return fallback.length() > 24 ? fallback.substring(0, 24) : fallback;
    }

    /** 交班並自動切換至下一個班別，立即同步廣播至所有收銀台。 */
    public synchronized String handoverShift(String actor, String source) {
        String prev = currentShift();
        String next = nextShiftName(prev);
        sp.edit().putString("current_shift", next).apply();
        audit(actor, source, "SHIFT_HANDOVER", prev + " → " + next + "（交班自動切換）");
        notifyDataChanged(REV_SETTINGS);
        return next;
    }

    public void setCurrentShift(String shiftRaw, String actor, String source) {
        String s = shiftRaw == null ? "" : shiftRaw.trim();
        if (s.length() == 0) throw new IllegalArgumentException("請輸入班別名稱");
        if (s.length() > 24) s = s.substring(0, 24);
        if (containsForbiddenControl(s)) throw new IllegalArgumentException("班別名稱包含不允許的控制字元");
        String prev = currentShift();
        sp.edit().putString("current_shift", s).apply();
        if (!s.equals(prev)) {
            audit(actor, source, "SHIFT_CHANGE", prev + " → " + s);
        }
        notifyDataChanged(REV_SETTINGS);
    }

    public String nb55TerminalName() {
        String s = sp.getString("nb55_terminal", "NB55-主機");
        if (s == null || s.trim().length() == 0) return "NB55-主機";
        return s.trim();
    }

    public void setNb55TerminalName(String nameRaw) {
        String s = nameRaw == null ? "" : nameRaw.trim();
        if (s.length() == 0) s = "NB55-主機";
        if (s.length() > 32) s = s.substring(0, 32);
        sp.edit().putString("nb55_terminal", s).apply();
        notifyDataChanged(REV_SETTINGS);
    }

    /** 回傳所有可用班別（依序合併設定清單、目前班別與資料庫已有訂單之班別）。 */
    public List<String> availableShifts() {
        LinkedHashSet<String> set = new LinkedHashSet<String>(shiftList());
        set.add(currentShift());
        for (String s : db.distinctShifts()) {
            if (s != null && s.trim().length() > 0) set.add(s.trim());
        }
        return new ArrayList<String>(set);
    }

    /** 回傳所有可用收銀台（本機收銀台 + 資料庫已有訂單之收銀台）。 */
    public List<String> availableTerminals() {
        LinkedHashSet<String> set = new LinkedHashSet<String>();
        set.add(nb55TerminalName());
        for (String t : db.distinctTerminals()) {
            if (t != null && t.trim().length() > 0) set.add(t.trim());
        }
        return new ArrayList<String>(set);
    }

    public void audit(String actor, String source, String action, String detail) {
        db.addAudit(actor, source, action, detail);
    }

    /** 網路層拒絕／鎖定／重放等安全事件以非同步有界佇列獨立記入 security_log，絕不阻塞 acceptLoop 也不擠出核心 audit_log。 */
    public void auditSecurity(final String actor, final String source, final String action, final String detail) {
        secLogExec.execute(new Runnable() {
            @Override public void run() {
                try { db.addSecurityLog(actor, source, action, detail); } catch (Exception ignored) {}
            }
        });
    }

    public static String defaultCatalog() {
        return "[服飾]\n" +
                "SITCON 2027 紀念 T (S),350,,,T27-S\n" +
                "SITCON 2027 紀念 T (M),350,,,T27-M\n" +
                "SITCON 2027 紀念 T (L),350,,,T27-L\n" +
                "SITCON 2027 紀念 T (XL),350,,,T27-XL\n" +
                "SITCON 2027 紀念 T (2XL),350,,,T27-2XL\n\n" +
                "[包袋]\n" +
                "SITCON 2027 帆布袋,250,400,,BAG27\n\n" +
                "[免費索取]\n" +
                "SITCON 2027 年會貼紙,0,,1,STK27\n" +
                "SITCON 2027 明信片,0,,1,PC27";
    }

    public static String defaultCoupons() {
        return "SITCON42,42,主題 42 折抵\n" +
                "SPEAKER,100,講者紀念品折抵\n" +
                "STAFF,50,工作人員優惠\n" +
                "EARLY10,10%,九折優惠";
    }

    public static String defaultFooter() {
        return "2027.03.13 中央研究院人文社會科學館\n如果 42 是答案，帶著問題來吧 · sitcon.org\n本單為紀念品購買明細，非統一發票";
    }

    public LinkedHashSet<String> staffList() {
        LinkedHashSet<String> o = new LinkedHashSet<String>();
        for (String x : sp.getString("staff_list", "").split("[\\s,，、]+")) {
            if (x.trim().length() > 0) o.add(x.trim().toUpperCase(Locale.US));
        }
        return o;
    }

    public void saveStaffList(Collection<String> o) {
        LinkedHashSet<String> norm = new LinkedHashSet<String>();
        StringBuilder b = new StringBuilder();
        for (String x : o) {
            if (x == null) continue;
            String s = x.trim().toUpperCase(Locale.US);
            if (s.length() == 0) continue;
            if (norm.add(s)) {
                if (b.length() > 0) b.append('\n');
                b.append(s);
            }
        }
        sp.edit().putString("staff_list", b.toString()).apply();
        // 立即撤銷已被移除授權人員的既有網頁 Session
        if (!norm.isEmpty()) {
            boolean changed = false;
            synchronized (webAuthLock) {
                java.util.Iterator<Map.Entry<String, WebSession>> it = webSessions.entrySet().iterator();
                while (it.hasNext()) {
                    if (!norm.contains(it.next().getValue().sid)) {
                        it.remove();
                        changed = true;
                    }
                }
            }
            if (changed) notifyWebLoginChanged();
        }
        notifyDataChanged(REV_STAFF);
    }

    /** 原子化結帳建立訂單（含冪等鍵防重複入帳、目錄價格強制校驗、合併庫存、每人限領名牌控管、班別/收銀台分帳、轉帳帳戶與金額溢位防護）。 */
    public CheckoutOutcome createOrderAtomic(List<Db.Line> rawLines, String methodRaw, String couponRaw,
                                             int paidInput, String noteRaw, String cashierName,
                                             boolean enforceCatalogPrice, String clientOrderId) throws Exception {
        return createOrderAtomic(rawLines, methodRaw, couponRaw, paidInput, noteRaw, cashierName,
                enforceCatalogPrice, clientOrderId, "", "", "", "");
    }

    public CheckoutOutcome createOrderAtomic(List<Db.Line> rawLines, String methodRaw, String couponRaw,
                                             int paidInput, String noteRaw, String cashierName,
                                             boolean enforceCatalogPrice, String clientOrderId,
                                             String attendeeBadgeUid) throws Exception {
        return createOrderAtomic(rawLines, methodRaw, couponRaw, paidInput, noteRaw, cashierName,
                enforceCatalogPrice, clientOrderId, attendeeBadgeUid, "", "", "");
    }

    public CheckoutOutcome createOrderAtomic(List<Db.Line> rawLines, String methodRaw, String couponRaw,
                                             int paidInput, String noteRaw, String cashierName,
                                             boolean enforceCatalogPrice, String clientOrderId,
                                             String attendeeBadgeUid, String shiftRaw,
                                             String terminalRaw, String transferAccountRaw) throws Exception {
        if (rawLines == null || rawLines.isEmpty()) throw new CheckoutException("請選擇商品", "EMPTY_CART");
        if (rawLines.size() > MAX_ORDER_LINES) throw new CheckoutException("單筆商品列數過多", "TOO_MANY_LINES");

        String validMethod = null;
        String mReq = methodRaw == null ? "" : methodRaw.trim();
        for (String m : METHODS) {
            if (m.equals(mReq)) { validMethod = m; break; }
        }
        if (validMethod == null) throw new CheckoutException("無效的付款方式", "INVALID_METHOD");

        String note = noteRaw == null ? "" : noteRaw.trim();
        if (note.length() > 200) note = note.substring(0, 200);
        if (containsForbiddenControl(note)) throw new CheckoutException("備註包含不允許的控制字元", "INVALID_INPUT");
        String couponCode = couponRaw == null ? "" : couponRaw.trim().toUpperCase(Locale.US);
        String idemp = clientOrderId == null ? "" : clientOrderId.trim();
        if (idemp.length() > 80) idemp = idemp.substring(0, 80);

        String shift = (shiftRaw == null || shiftRaw.trim().length() == 0) ? currentShift() : shiftRaw.trim();
        if (shift.length() > 24) shift = shift.substring(0, 24);
        if (containsForbiddenControl(shift)) throw new CheckoutException("班別名稱包含不允許的控制字元", "INVALID_INPUT");
        String terminal = (terminalRaw == null || terminalRaw.trim().length() == 0) ? nb55TerminalName() : terminalRaw.trim();
        if (terminal.length() > 32) terminal = terminal.substring(0, 32);
        if (containsForbiddenControl(terminal) || terminal.contains("/") || terminal.contains("\\") || terminal.contains("..")) {
            throw new CheckoutException("收銀台名稱包含不允許的字元", "INVALID_INPUT");
        }
        if (enforceCatalogPrice && terminal.equalsIgnoreCase(nb55TerminalName())) {
            throw new CheckoutException("網頁收銀台名稱不可與本機「" + nb55TerminalName() + "」重複", "INVALID_TERMINAL");
        }
        String transferAccount = ("轉帳".equals(validMethod) || "LINE Pay".equals(validMethod)) && transferAccountRaw != null
                ? transferAccountRaw.trim() : "";
        if (transferAccount.length() > 64) transferAccount = transferAccount.substring(0, 64);
        if (containsForbiddenControl(transferAccount)) throw new CheckoutException("轉帳帳戶／交易編號包含不允許的控制字元", "INVALID_INPUT");

        StringBuilder fpSb = new StringBuilder();
        fpSb.append(validMethod).append('|').append(couponCode).append('|').append(paidInput).append('|');
        for (Db.Line rl : rawLines) {
            if (rl == null) continue;
            fpSb.append(rl.cat).append(':').append(rl.name).append(':').append(rl.sku).append(':').append(rl.price).append('x').append(rl.qty).append(';');
        }
        String orderReqHash = sha256Hex(fpSb.toString().getBytes("UTF-8"));

        String rawBadge = attendeeBadgeUid == null ? "" : attendeeBadgeUid.trim();
        String normBadgeUid = "";
        String badgeHash = "";
        if (rawBadge.length() > 0) {
            normBadgeUid = normalizeNtagUid(rawBadge);
            if (normBadgeUid.length() == 0) {
                throw new CheckoutException("無效的會眾 NTAG 名牌 UID（須為 7-byte / 14 位十六進位）", "INVALID_NTAG_UID");
            }
            badgeHash = hashCardUid(normBadgeUid);
            if (db.staffByCard(badgeHash) != null) {
                throw new CheckoutException("此卡片為工作人員名牌，請改刷會眾名牌", "OPERATOR_SELF_SCAN");
            }
        }

        synchronized (checkoutLock) {
            long now = System.currentTimeMillis();
            java.util.Iterator<Map.Entry<String, IdempEntry>> iit = recentIdempKeys.entrySet().iterator();
            while (iit.hasNext()) {
                if (now - iit.next().getValue().createdAt > 5 * 60 * 1000L) iit.remove();
            }
            if (idemp.length() > 0) {
                IdempEntry prev = recentIdempKeys.get(idemp);
                if (prev != null) {
                    if (prev.reqHash.length() > 0 && !prev.reqHash.equals(orderReqHash)) {
                        throw new ApiConflictException("同一個 clientOrderId 不可用於不同內容的訂單", "IDEMPOTENCY_CONFLICT", null);
                    }
                    Db.Order existing = db.getOrder(prev.orderId);
                    if (existing != null) return new CheckoutOutcome(existing, true);
                }
                // 持久化檢查：即使 NB55 重啟或背景清除記憶體，仍能防止同筆訂單重複入帳並嚴格核對內容一致（含現金實收）
                Db.Order persisted = db.getOrderByClientOrderId(idemp);
                if (persisted != null) {
                    boolean paidMatch = !"現金".equals(validMethod)
                            || (paidInput <= 0 ? (persisted.paid == persisted.total) : (persisted.paid == paidInput));
                    boolean match = validMethod.equals(persisted.method)
                            && couponCode.equals(persisted.couponCode == null ? "" : persisted.couponCode)
                            && paidMatch
                            && persisted.lines.size() == rawLines.size();
                    if (match) {
                        for (int idx = 0; idx < rawLines.size(); idx++) {
                            Db.Line a = rawLines.get(idx);
                            Db.Line b = persisted.lines.get(idx);
                            if (a == null || b == null || a.qty != b.qty || a.price != b.price) { match = false; break; }
                            String aSku = Db.sanitizeSku(a.sku);
                            String bSku = Db.sanitizeSku(b.sku);
                            if (aSku.length() > 0 && bSku.length() > 0) {
                                if (!aSku.equals(bSku)) { match = false; break; }
                            } else if (!(a.name == null ? "" : a.name.trim()).equals(b.name == null ? "" : b.name.trim())) {
                                match = false; break;
                            }
                        }
                    }
                    if (!match) {
                        throw new ApiConflictException("同一個 clientOrderId 不可用於不同內容的訂單", "IDEMPOTENCY_CONFLICT", null);
                    }
                    recentIdempKeys.put(idemp, new IdempEntry(persisted.id, orderReqHash, now));
                    return new CheckoutOutcome(persisted, true);
                }
            }

            Map<String, Db.Line> catalogByKey = new HashMap<String, Db.Line>();
            Map<String, Db.Line> catalogByLegacy = new HashMap<String, Db.Line>();
            Set<String> catalogNormNames = new HashSet<String>();
            for (Category c : loadCatalog()) {
                for (Db.Line it : c.items) {
                    catalogByKey.put(it.key(), it);
                    catalogByLegacy.put(it.legacyKey(), it);
                    catalogNormNames.add(normalizeItemName(it.name));
                }
            }
            Map<String, Integer> remStock = remainingStockMap();
            Map<String, Integer> badgeClaimed = null;
            Map<String, Integer> aggQty = new HashMap<String, Integer>();
            List<Db.Line> cleanLines = new ArrayList<Db.Line>();
            StringBuilder customAuditItems = new StringBuilder();
            long subtotalLong = 0L;

            for (Db.Line inLine : rawLines) {
                if (inLine == null) continue;
                String cat = inLine.cat == null ? "" : inLine.cat.trim();
                String nm = inLine.name == null ? "" : inLine.name.trim();
                if (containsForbiddenControl(cat) || containsForbiddenControl(nm)) {
                    throw new CheckoutException("商品名稱或分類包含不允許的控制字元", "INVALID_INPUT");
                }
                String inSku = Db.sanitizeSku(inLine.sku);
                if (cat.length() > 40) cat = cat.substring(0, 40);
                if (nm.length() > 80) nm = nm.substring(0, 80);
                if (nm.length() == 0 && inSku.length() == 0) continue;

                int qty = inLine.qty;
                if (qty <= 0 || qty > MAX_ITEM_QTY) throw new CheckoutException(nm + " 數量超出合理範圍", "INVALID_QTY");

                Db.Line catDef = null;
                if (inSku.length() > 0) catDef = catalogByKey.get("sku:" + inSku);
                if (catDef == null) catDef = catalogByLegacy.get(cat + "\u0001" + nm);
                int price;
                String finalCat = cat;
                String finalNm = nm;
                String finalSku = "";
                if (catDef != null) {
                    if (enforceCatalogPrice && inLine.price != catDef.price) {
                        throw new CheckoutException(catDef.name + " 價格與商品目錄不符，請重新整理後再結帳", "PRICE_MISMATCH");
                    }
                    price = catDef.price;
                    finalCat = catDef.cat;
                    finalNm = catDef.name;
                    finalSku = catDef.sku;
                } else {
                    if (enforceCatalogPrice && catalogNormNames.contains(normalizeItemName(nm))) {
                        throw new CheckoutException("「" + nm + "」為目錄商品，請從目錄點選（禁止以自訂品項繞過定價與庫存）", "CUSTOM_BYPASS_BLOCKED");
                    }
                    if (inLine.price < 0 || inLine.price > MAX_ITEM_PRICE) {
                        throw new CheckoutException(nm + " 單價超出合理範圍", "INVALID_PRICE");
                    }
                    price = inLine.price;
                    if (customAuditItems.length() > 0) customAuditItems.append("、");
                    customAuditItems.append(nm).append(" $").append(price).append("×").append(qty);
                }

                Db.Line clean = new Db.Line(finalCat, finalNm, price, qty, -1, 0, finalSku);
                String k = clean.key();
                Integer prevQ = aggQty.get(k);
                int nextAgg = (prevQ == null ? 0 : prevQ.intValue()) + qty;
                if (nextAgg > MAX_ITEM_QTY) throw new CheckoutException(finalNm + " 累計數量過多", "INVALID_QTY");
                aggQty.put(k, Integer.valueOf(nextAgg));

                Integer rem = remStock.get(k);
                if (rem != null && rem.intValue() >= 0 && nextAgg > rem.intValue()) {
                    throw new CheckoutException(finalNm + " 庫存不足（目前剩餘 " + rem + "）", "STOCK_INSUFFICIENT");
                }

                if (catDef != null && catDef.perBadgeLimit > 0) {
                    if (badgeHash.length() == 0) {
                        throw new CheckoutException("「" + finalNm + "」為每人限領 " + catDef.perBadgeLimit + " 件商品，結帳前請先感應會眾 NTAG 名牌", "BADGE_REQUIRED");
                    }
                    if (badgeClaimed == null) badgeClaimed = db.badgeItemCounts(badgeHash);
                    int already = soldForItem(badgeClaimed, catDef);
                    if (already + nextAgg > catDef.perBadgeLimit) {
                        throw new CheckoutException("此名牌已領取／購買「" + finalNm + "」" + already + " 件（每人限領 " + catDef.perBadgeLimit + " 件）", "BADGE_LIMIT_EXCEEDED");
                    }
                }

                subtotalLong += (long) price * (long) qty;
                if (subtotalLong > MAX_ORDER_TOTAL) throw new CheckoutException("訂單金額超出上限", "ORDER_TOTAL_EXCEEDED");
                cleanLines.add(clean);
            }
            if (cleanLines.isEmpty()) throw new CheckoutException("請選擇商品", "EMPTY_CART");

            int subtotal = (int) subtotalLong;
            int discount = 0;
            String appliedCode = "";
            if (couponCode.length() > 0) {
                CouponResult cr = evalCoupon(couponCode, subtotal);
                if (!cr.ok) throw new CheckoutException(cr.error, "COUPON_INVALID");
                if (cr.discount <= 0) {
                    throw new CheckoutException("折扣碼 " + cr.code + " 對此訂單無可折抵金額，請移除後再結帳", "COUPON_NO_EFFECT");
                }
                discount = cr.discount;
                appliedCode = cr.code;
            }
            int total = Math.max(0, subtotal - discount);

            int finalPaid = 0, changeAmt = 0;
            if ("現金".equals(validMethod)) {
                if (paidInput < 0 || paidInput > MAX_ORDER_TOTAL) throw new CheckoutException("實收金額無效", "INVALID_PAID");
                if (paidInput > 0) {
                    if (paidInput < total) {
                        throw new CheckoutException("實收金額不足（應收 NT$ " + total + "，尚差 NT$ " + (total - paidInput) + "）", "PAID_INSUFFICIENT");
                    }
                    finalPaid = paidInput;
                    changeAmt = paidInput - total;
                } else {
                    finalPaid = total;
                    changeAmt = 0;
                }
            }

            Db.Order order = new Db.Order();
            order.ts = now;
            order.method = validMethod;
            order.cashier = cashierName == null ? "" : cashierName.trim();
            order.note = note;
            order.couponCode = appliedCode;
            order.subtotal = subtotal;
            order.discount = discount;
            order.total = total;
            order.paid = finalPaid;
            order.changeAmt = changeAmt;
            order.lines = cleanLines;
            order.badgeHash = badgeHash;
            order.clientOrderId = idemp;
            order.shift = shift;
            order.terminal = terminal;
            order.transferAccount = transferAccount;

            SQLiteDatabase w = db.getWritableDatabase();
            w.beginTransaction();
            try {
                order.no = db.nextNo(prefix());
                db.insert(order);
                w.setTransactionSuccessful();
            } finally {
                w.endTransaction();
            }
            invalidateInventoryCache();
            if (idemp.length() > 0) {
                if (recentIdempKeys.size() >= 128) {
                    java.util.Iterator<String> first = recentIdempKeys.keySet().iterator();
                    if (first.hasNext()) { first.next(); first.remove(); }
                }
                recentIdempKeys.put(idemp, new IdempEntry(order.id, orderReqHash, now));
            }
            if (customAuditItems.length() > 0) {
                audit(order.cashier, enforceCatalogPrice ? "WEB" : "NB55", "CUSTOM_ITEM_ORDER",
                        order.no + " 含自訂品項：" + customAuditItems);
            }
            emitOrderEvent("ORDER_CREATED", order, normBadgeUid);
            notifyDataChanged(REV_ORDERS | REV_CATALOG | REV_COUPONS);
            maybeTriggerAutoBackup(false);
            return new CheckoutOutcome(order, false);
        }
    }

    private static String normalizeItemName(String s) {
        if (s == null) return "";
        String nfkc = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC);
        return nfkc.replaceAll("[\\s\\p{Punct}\\p{IsPunctuation}]+", "").toLowerCase(Locale.US);
    }

    /** 淨化匯出檔名標籤，僅保留安全字元避免路徑穿越或標頭注入。 */
    public static String sanitizeFileTag(String raw) {
        if (raw == null) return "ALL";
        String s = raw.trim().replaceAll("[\\\\/:*?\"<>|\\s.]+", "_");
        if (s.length() > 40) s = s.substring(0, 40);
        return s.length() == 0 ? "ALL" : s;
    }

    /** 原子化作廢訂單（與結帳／庫存共用 checkoutLock，避免併發競態）。 */
    public Db.Order voidOrderAtomic(long orderId, String reasonRaw, String actor, String source) throws CheckoutException {
        String reason = reasonRaw == null ? "" : reasonRaw.trim();
        if (reason.length() > 200) reason = reason.substring(0, 200);
        String who = actor == null ? "" : actor.trim();
        synchronized (checkoutLock) {
            Db.Order o = db.getOrder(orderId);
            if (o == null) return null;
            if (o.voided || !db.setVoid(orderId, reason, who)) {
                throw new CheckoutException("此訂單已作廢", "ALREADY_VOIDED");
            }
            o.voided = true;
            o.voidReason = reason;
            o.voidBy = who;
            o.voidAt = System.currentTimeMillis();
            invalidateInventoryCache();
            audit(who, source, "ORDER_VOID", o.no + " $" + o.total + (reason.length() > 0 ? "（" + reason + "）" : ""));
            emitOrderVoidedEvent(o);
            maybeTriggerAutoBackup(false);
            return o;
        }
    }

    /** 原子化儲存設定（與結帳／補貨／外部 API 共用 checkoutLock，消除覆寫遺失競態）。 */
    public String saveSettingsAtomic(String rawPrefix, String catalog, String coupons, String footer,
                                     boolean stubOn, boolean watermarkOn, String staffRaw,
                                     Collection<String> mustKeepStaffIds, String actor, String source) {
        return saveSettingsAtomic(rawPrefix, catalog, coupons, footer, stubOn, watermarkOn,
                staffRaw, null, null, mustKeepStaffIds, actor, source);
    }

    public String saveSettingsAtomic(String rawPrefix, String catalog, String coupons, String footer,
                                     boolean stubOn, boolean watermarkOn, String staffRaw,
                                     String shiftsRawInput, String nb55TerminalInput,
                                     Collection<String> mustKeepStaffIds, String actor, String source) {
        String rawP = rawPrefix == null ? "" : rawPrefix.trim();
        if (rawP.length() == 0) throw new IllegalArgumentException("請輸入單號前綴");
        String pref = Db.sanitizePrefix(rawP);
        if (!pref.equalsIgnoreCase(rawP)) {
            throw new IllegalArgumentException("單號前綴僅支援英文、數字、- 與 _（上限 12 字）");
        }
        String catStr = catalog == null ? "" : catalog;
        String cpStr = coupons == null ? "" : coupons;
        String ftStr = footer == null ? "" : footer.trim();
        String stStr = staffRaw == null ? "" : staffRaw;
        if (catStr.length() > 65536 || cpStr.length() > 32768 || ftStr.length() > 500 || stStr.length() > 65536) {
            throw new IllegalArgumentException("設定內容超出長度上限");
        }
        if (containsForbiddenControl(catStr) || containsForbiddenControl(cpStr)
                || containsForbiddenControl(ftStr) || containsForbiddenControl(stStr)) {
            throw new IllegalArgumentException("設定內容包含不允許的控制字元");
        }
        if (shiftsRawInput != null && (shiftsRawInput.length() > 1000 || containsForbiddenControl(shiftsRawInput))) {
            throw new IllegalArgumentException("班別清單格式無效");
        }
        if (nb55TerminalInput != null && (nb55TerminalInput.length() > 64 || containsForbiddenControl(nb55TerminalInput))) {
            throw new IllegalArgumentException("收銀台名稱格式無效");
        }
        validateCatalogText(catStr);
        validateCouponsText(cpStr);
        synchronized (checkoutLock) {
            LinkedHashSet<String> stSet = new LinkedHashSet<String>();
            for (String x : stStr.split("[\\s,，、]+")) {
                if (x.trim().length() > 0) stSet.add(x.trim().toUpperCase(Locale.US));
            }
            if (mustKeepStaffIds != null) {
                for (String keep : mustKeepStaffIds) {
                    if (keep != null && keep.trim().length() > 0) stSet.add(keep.trim().toUpperCase(Locale.US));
                }
            }
            // 核心層強制保護：白名單非空且存在已綁卡管理員時，至少保留一位已綁卡管理員避免系統鎖死
            if (!stSet.isEmpty()) {
                List<String> boundAdmins = new ArrayList<String>();
                boolean hasBoundAdmin = false;
                for (Db.Staff st : db.allStaff()) {
                    if (st != null && st.isAdmin() && st.card != null && st.card.trim().length() > 0) {
                        String up = st.sid.trim().toUpperCase(Locale.US);
                        boundAdmins.add(up);
                        if (stSet.contains(up)) hasBoundAdmin = true;
                    }
                }
                if (!boundAdmins.isEmpty() && !hasBoundAdmin) {
                    stSet.addAll(boundAdmins);
                }
            }
            saveStaffList(stSet);
            SharedPreferences.Editor ed = sp.edit()
                    .putString("prefix", pref)
                    .putString("catalog", catStr)
                    .putString("coupons", cpStr)
                    .putBoolean("stub", stubOn)
                    .putBoolean("watermark_test", watermarkOn)
                    .putString("footer", ftStr);
            if (shiftsRawInput != null) {
                String cleanedShifts = shiftsRawInput.trim();
                ed.putString("shifts", cleanedShifts.length() > 0 ? cleanedShifts : defaultShifts());
            }
            if (nb55TerminalInput != null) {
                String cleanedTerm = nb55TerminalInput.trim();
                if (cleanedTerm.length() > 32) cleanedTerm = cleanedTerm.substring(0, 32);
                ed.putString("nb55_terminal", cleanedTerm.length() > 0 ? cleanedTerm : "NB55-主機");
            }
            ed.apply();
            List<Category> cats = loadCatalog();
            int itemCnt = 0;
            for (Category c : cats) itemCnt += c.items.size();
            int cpCnt = loadCoupons().size();
            audit(actor, source, "SETTINGS_SAVE", "前綴 " + pref + "、" + itemCnt + " 項商品、" + cpCnt + " 組折扣碼");
            emitConfigChangedEvents(true, true, source);
            return "已儲存：" + cats.size() + " 個分類、" + itemCnt + " 項商品、" + cpCnt + " 組折扣碼";
        }
    }

    /** 快速補貨／調整單一商品庫存上限（與結帳共用鎖避免競態，並寫入稽核日誌）。 */
    public String restockItem(String targetCat, String targetName, int delta, String actor, String source) throws Exception {
        if (targetName == null || targetName.trim().length() == 0) throw new IllegalArgumentException("請指定商品名稱");
        if (delta == 0 || Math.abs(delta) > 9999) throw new IllegalArgumentException("補貨數量須為非零且 ±9999 以內");
        String wantCat = targetCat == null ? "" : targetCat.trim();
        String wantName = targetName.trim();

        synchronized (checkoutLock) {
            Map<String, Integer> soldMap = soldCountsCached();
            String[] lines = catalogRaw().split("\n", -1);
            String curCat = "紀念品";
            boolean found = false;
            int newLimit = 0;
            int soldCnt = 0;

            for (int i = 0; i < lines.length; i++) {
                String orig = lines[i];
                String s = orig.trim().replace('，', ',').replace('［', '[').replace('］', ']');
                if (s.length() == 0) continue;
                if (s.startsWith("[") && s.endsWith("]")) {
                    curCat = s.substring(1, s.length() - 1).trim();
                    if (curCat.length() == 0) curCat = "紀念品";
                    continue;
                }
                String[] parts = s.split(",", -1);
                if (parts.length < 2) continue;
                String nm = parts[0].trim();
                String ps = parts[1].trim();
                String rowSku = parts.length >= 5 ? Db.sanitizeSku(parts[4]) : "";
                if (!nm.equals(wantName) && (rowSku.length() == 0 || !rowSku.equalsIgnoreCase(wantName))) continue;
                if (wantCat.length() > 0 && !curCat.equals(wantCat)) continue;

                Db.Line probe = new Db.Line(curCat, nm, 0, 0, -1, 0, rowSku);
                soldCnt = soldForItem(soldMap, probe);
                int oldLimit = -1;
                if (parts.length >= 3 && parts[2].trim().length() > 0) {
                    try { oldLimit = Integer.parseInt(parts[2].trim()); } catch (Exception ignored) {}
                }
                if (oldLimit < 0) {
                    newLimit = Math.max(soldCnt, soldCnt + delta);
                } else {
                    newLimit = Math.max(soldCnt, oldLimit + delta);
                }
                String perBadgeCol = parts.length >= 4 ? parts[3].trim() : "";
                if (rowSku.length() > 0) {
                    lines[i] = nm + "," + ps + "," + newLimit + "," + perBadgeCol + "," + rowSku;
                } else if (perBadgeCol.length() > 0) {
                    lines[i] = nm + "," + ps + "," + newLimit + "," + perBadgeCol;
                } else {
                    lines[i] = nm + "," + ps + "," + newLimit;
                }
                found = true;
                break;
            }
            if (!found) throw new IllegalArgumentException("在商品目錄中找不到：" + wantName);

            StringBuilder rebuilt = new StringBuilder();
            for (int i = 0; i < lines.length; i++) {
                if (i > 0) rebuilt.append('\n');
                rebuilt.append(lines[i]);
            }
            sp.edit().putString("catalog", rebuilt.toString()).apply();
            int rem = Math.max(0, newLimit - soldCnt);
            String sign = delta > 0 ? ("+" + delta) : String.valueOf(delta);
            String summary = wantName + " " + sign + "（剩餘 " + rem + " / 總量 " + newLimit + "）";
            audit(actor, source, "STOCK_RESTOCK", summary);
            emitSimpleSyncEvent("INVENTORY_CHANGED", "inventory", source, summary);
            notifyDataChanged(REV_CATALOG);
            return summary;
        }
    }

    /** 驗證並正規化收據抬頭，防止遠端偽造任意文字。 */
    public static String normalizeReceiptLabel(String raw, String fallback) {
        String s = raw == null ? "" : raw.trim();
        if ("收執聯".equals(s) || "收執聯・補印".equals(s) || "存根聯".equals(s) || "作廢單".equals(s)) {
            return s;
        }
        return fallback;
    }

    private static boolean containsForbiddenControl(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if ((ch < 0x20 && ch != '\n' && ch != '\r' && ch != '\t') || ch == 0x7F) return true;
        }
        return false;
    }

    private static void validateCatalogText(String raw) {
        int itemCount = 0;
        Set<String> seenSkus = new HashSet<String>();
        for (String ln : raw.split("\n")) {
            String s = ln.trim().replace('，', ',').replace('［', '[').replace('］', ']');
            if (s.length() == 0) continue;
            if (s.startsWith("[") && s.endsWith("]")) {
                String catName = s.substring(1, s.length() - 1).trim();
                if (catName.length() > 40) throw new IllegalArgumentException("分類名稱過長（上限 40 字）：" + catName);
                continue;
            }
            String[] parts = s.split(",", -1);
            if (parts.length < 2) continue;
            String name = parts[0].trim();
            String ps = parts[1].trim();
            if (name.length() == 0 || ps.length() == 0) continue;
            if (name.length() > 80) throw new IllegalArgumentException("商品名稱過長（上限 80 字）：" + name);
            int price;
            try { price = Integer.parseInt(ps); } catch (Exception e) {
                throw new IllegalArgumentException("商品「" + name + "」單價格式無效");
            }
            if (price < 0 || price > MAX_ITEM_PRICE) {
                throw new IllegalArgumentException("商品「" + name + "」單價須介於 0～" + MAX_ITEM_PRICE);
            }
            if (parts.length >= 3 && parts[2].trim().length() > 0) {
                int st;
                try { st = Integer.parseInt(parts[2].trim()); } catch (Exception e) {
                    throw new IllegalArgumentException("商品「" + name + "」庫存格式無效");
                }
                if (st < 0 || st > 1000000) {
                    throw new IllegalArgumentException("商品「" + name + "」庫存須介於 0～1000000");
                }
            }
            if (parts.length >= 4 && parts[3].trim().length() > 0) {
                int pbl;
                try { pbl = Integer.parseInt(parts[3].trim()); } catch (Exception e) {
                    throw new IllegalArgumentException("商品「" + name + "」每人限領格式無效");
                }
                if (pbl < 0 || pbl > 99) {
                    throw new IllegalArgumentException("商品「" + name + "」每人限領須介於 0～99");
                }
            }
            if (parts.length >= 5 && parts[4].trim().length() > 0) {
                String rawSku = parts[4].trim();
                String cleanSku = Db.sanitizeSku(rawSku);
                if (cleanSku.length() == 0 || !cleanSku.equalsIgnoreCase(rawSku)) {
                    throw new IllegalArgumentException("商品「" + name + "」SKU 僅支援 1～32 字英數、- 與 _");
                }
                if (!seenSkus.add(cleanSku)) {
                    throw new IllegalArgumentException("商品目錄中存在重複的 SKU：" + cleanSku);
                }
            }
            if (++itemCount > 200) throw new IllegalArgumentException("商品項目數量超出上限（最多 200 項）");
        }
    }

    private static void validateCouponsText(String raw) {
        int cpCount = 0;
        for (String ln : raw.split("\n")) {
            String s = ln.trim().replace('，', ',');
            if (s.length() == 0 || s.startsWith("#")) continue;
            String[] p = s.split(",");
            if (p.length < 2) continue;
            String code = p[0].trim().toUpperCase(Locale.US);
            String valStr = p[1].trim().replace(" ", "");
            if (code.length() == 0 || valStr.length() == 0) continue;
            if (code.length() > 32) throw new IllegalArgumentException("折扣碼過長（上限 32 字）：" + code);
            if (valStr.endsWith("%")) {
                int pct;
                try { pct = Integer.parseInt(valStr.substring(0, valStr.length() - 1)); } catch (Exception e) {
                    throw new IllegalArgumentException("折扣碼「" + code + "」百分比格式無效");
                }
                if (pct <= 0 || pct > 100) throw new IllegalArgumentException("折扣碼「" + code + "」折抵百分比須為 1～100%");
            } else {
                int amt;
                try { amt = Integer.parseInt(valStr); } catch (Exception e) {
                    throw new IllegalArgumentException("折扣碼「" + code + "」折抵金額格式無效");
                }
                if (amt < 0 || amt > MAX_ORDER_TOTAL) {
                    throw new IllegalArgumentException("折扣碼「" + code + "」折抵金額須介於 0～" + MAX_ORDER_TOTAL);
                }
            }
            if (p.length >= 3 && p[2].trim().length() > 60) {
                throw new IllegalArgumentException("折扣碼「" + code + "」說明過長（上限 60 字）");
            }
            if (p.length >= 4 && p[3].trim().length() > 0) {
                int maxU;
                try { maxU = Integer.parseInt(p[3].trim()); } catch (Exception e) {
                    throw new IllegalArgumentException("折扣碼「" + code + "」次數上限格式無效");
                }
                if (maxU < 0 || maxU > 1000000) throw new IllegalArgumentException("折扣碼「" + code + "」次數上限超出範圍");
            }
            if (++cpCount > MAX_COUPONS) throw new IllegalArgumentException("折扣碼數量超出上限（最多 " + MAX_COUPONS + " 組）");
        }
    }

    /** 解析商品目錄：支援 [分類] 與「名稱,金額[,庫存[,每人限領[,SKU]]]」（支援 0 元品項、名牌限領與固定 SKU）。 */
    public List<Category> loadCatalog() {
        List<Category> cats = new ArrayList<Category>();
        Category cur = null;
        int totalItems = 0;
        for (String ln : catalogRaw().split("\n")) {
            String s = ln.trim().replace('，', ',').replace('［', '[').replace('］', ']');
            if (s.length() == 0) continue;
            if (s.startsWith("[") && s.endsWith("]")) {
                cur = new Category();
                cur.name = s.substring(1, s.length() - 1).trim();
                if (cur.name.length() == 0) cur.name = "紀念品";
                if (cur.name.length() > 40) cur.name = cur.name.substring(0, 40);
                cats.add(cur);
                continue;
            }
            String[] parts = s.split(",", -1);
            if (parts.length < 2) continue;
            String name = parts[0].trim();
            String ps = parts[1].trim();
            if (name.length() == 0 || ps.length() == 0) continue;
            if (name.length() > 80) name = name.substring(0, 80);
            int price;
            try { price = Integer.parseInt(ps); } catch (Exception e) { continue; }
            if (price < 0 || price > MAX_ITEM_PRICE) continue;
            int stock = -1;
            if (parts.length >= 3 && parts[2].trim().length() > 0) {
                try {
                    int st = Integer.parseInt(parts[2].trim());
                    if (st >= 0 && st <= 1000000) stock = st;
                } catch (Exception ignored) {}
            }
            int perBadge = 0;
            if (parts.length >= 4 && parts[3].trim().length() > 0) {
                try {
                    int pb = Integer.parseInt(parts[3].trim());
                    if (pb >= 0 && pb <= 99) perBadge = pb;
                } catch (Exception ignored) {}
            }
            String sku = parts.length >= 5 ? Db.sanitizeSku(parts[4]) : "";
            if (cur == null) { cur = new Category(); cur.name = "紀念品"; cats.add(cur); }
            if (++totalItems > 200) break;
            cur.items.add(new Db.Line(cur.name, name, price, 0, stock, perBadge, sku));
        }
        return cats;
    }

    /** 解析優惠券折扣碼：格式為「折扣碼,折抵值[,說明[,次數上限]]」（折抵值可為 50 或 10%）。 */
    public List<Coupon> loadCoupons() {
        List<Coupon> list = new ArrayList<Coupon>();
        for (String ln : couponsRaw().split("\n")) {
            String s = ln.trim().replace('，', ',');
            if (s.length() == 0 || s.startsWith("#")) continue;
            String[] p = s.split(",");
            if (p.length < 2) continue;
            String code = p[0].trim().toUpperCase(Locale.US);
            String valStr = p[1].trim().replace(" ", "");
            if (code.length() == 0 || valStr.length() == 0) continue;
            Coupon c = new Coupon();
            c.code = code;
            if (valStr.endsWith("%")) {
                c.isPercent = true;
                try { c.value = Integer.parseInt(valStr.substring(0, valStr.length() - 1)); } catch (Exception e) { continue; }
                if (c.value <= 0 || c.value > 100) continue;
            } else {
                c.isPercent = false;
                try { c.value = Integer.parseInt(valStr); } catch (Exception e) { continue; }
                if (c.value < 0 || c.value > MAX_ORDER_TOTAL) continue;
            }
            c.label = p.length >= 3 ? p[2].trim() : "";
            c.maxUses = 0;
            if (p.length >= 4 && p[3].trim().length() > 0) {
                try { c.maxUses = Math.max(0, Math.min(1000000, Integer.parseInt(p[3].trim()))); } catch (Exception ignored) {}
            }
            list.add(c);
            if (list.size() >= MAX_COUPONS) break;
        }
        return list;
    }

    /** 驗證優惠券折扣碼並計算折抵金額。 */
    public CouponResult evalCoupon(String rawCode, int subtotal) {
        CouponResult res = new CouponResult();
        String code = rawCode == null ? "" : rawCode.trim().toUpperCase(Locale.US);
        if (code.length() == 0) {
            res.error = "請輸入折扣碼";
            return res;
        }
        Coupon found = null;
        for (Coupon c : loadCoupons()) {
            if (c.code.equals(code)) { found = c; break; }
        }
        if (found == null) {
            res.error = "無效的折扣碼：" + code;
            return res;
        }
        Map<String, Integer> usage = couponUsageCached();
        Integer u = usage.get(code);
        int used = u == null ? 0 : u.intValue();
        res.used = used;
        res.maxUses = found.maxUses;
        if (found.maxUses > 0 && used >= found.maxUses) {
            res.error = "折扣碼 " + code + " 已達使用上限（" + used + "/" + found.maxUses + "）";
            return res;
        }
        int disc = found.isPercent
                ? (int) Math.round(subtotal * (found.value / 100.0))
                : found.value;
        disc = Math.max(0, Math.min(Math.max(0, subtotal), disc));

        res.ok = true;
        res.code = found.code;
        res.label = found.label.length() > 0
                ? found.label
                : (found.isPercent ? ("折 " + found.value + "%") : ("折 $" + found.value));
        res.discount = disc;
        return res;
    }

    /** 計算單一商品已售出數量：若商品含 SKU 則同時歸戶新版 SKU 與舊版分類+品名紀錄（兩者互斥絕不重複加總）。 */
    public static int soldForItem(Map<String, Integer> soldMap, Db.Line it) {
        if (soldMap == null || it == null) return 0;
        int total = 0;
        Integer byKey = soldMap.get(it.key());
        if (byKey != null) total += byKey.intValue();
        if (it.sku != null && it.sku.length() > 0) {
            Integer legacy = soldMap.get(it.legacyKey());
            if (legacy != null) total += legacy.intValue();
        }
        return total;
    }

    /** 清除已售出數量與折扣碼次數快取，於訂單異動、作廢、補貨或還原備份時自動呼叫。 */
    public void invalidateInventoryCache() {
        cachedSoldCounts = null;
        cachedCouponUsage = null;
    }

    /** 取得各商品已售出數量快取（未命中時僅掃描 SQLite 一次並快取，高併發同步零重複解析）。 */
    public Map<String, Integer> soldCountsCached() {
        Map<String, Integer> snap = cachedSoldCounts;
        if (snap != null) return snap;
        synchronized (checkoutLock) {
            snap = cachedSoldCounts;
            if (snap == null) {
                snap = Collections.unmodifiableMap(db.soldCountsByKey());
                cachedSoldCounts = snap;
            }
            return snap;
        }
    }

    /** 取得折扣碼使用次數快取。 */
    public Map<String, Integer> couponUsageCached() {
        Map<String, Integer> snap = cachedCouponUsage;
        if (snap != null) return snap;
        synchronized (checkoutLock) {
            snap = cachedCouponUsage;
            if (snap == null) {
                snap = Collections.unmodifiableMap(db.couponUsageCounts());
                cachedCouponUsage = snap;
            }
            return snap;
        }
    }

    /** 計算商品目錄各項目的剩餘庫存（key -> remaining，-1 代表不限庫存）。 */
    public Map<String, Integer> remainingStockMap() {
        Map<String, Integer> sold = soldCountsCached();
        Map<String, Integer> rem = new LinkedHashMap<String, Integer>();
        for (Category cat : loadCatalog()) {
            for (Db.Line it : cat.items) {
                if (it.stockLimit < 0) {
                    rem.put(it.key(), -1);
                } else {
                    int s = soldForItem(sold, it);
                    rem.put(it.key(), Math.max(0, it.stockLimit - s));
                }
            }
        }
        return rem;
    }

    // ---------- 結帳對帳報表與列印 ----------

    /** 依班別與收銀台篩選產生對帳報表（shiftFilter 為空代表全場總報表；terminalFilter 為空代表全部收銀台）。 */
    public Report buildShiftReport(String shiftFilter, String terminalFilter) {
        String sf = shiftFilter == null ? "" : shiftFilter.trim();
        String tf = terminalFilter == null ? "" : terminalFilter.trim();
        Report r = new Report();
        r.allTime = sf.length() == 0;
        r.shiftFilter = sf;
        r.terminalFilter = tf;
        r.from = 0;
        r.to = Long.MAX_VALUE;
        r.title = r.allTime ? "全場結帳總報表" : (sf + " 結帳報表");
        String termLbl = tf.length() == 0 ? "全部收銀台" : ("收銀台：" + tf);
        String shiftLbl = r.allTime ? "全場各班累計" : ("班別：" + sf);
        r.period = shiftLbl + " · " + termLbl;
        List<Db.Order> orders = db.queryByShiftTerminal(sf, tf);
        populateReport(r, orders);
        return r;
    }

    public Report buildReport(Calendar dayStart, boolean allTime) {
        Report r = new Report();
        r.allTime = allTime;
        if (allTime) {
            r.from = 0;
            r.to = Long.MAX_VALUE;
            r.title = "全場結帳總報表";
            r.period = "SITCON 2027 全場累計 · 全部收銀台";
        } else {
            Calendar s = (Calendar) dayStart.clone();
            s.set(Calendar.HOUR_OF_DAY, 0); s.set(Calendar.MINUTE, 0);
            s.set(Calendar.SECOND, 0); s.set(Calendar.MILLISECOND, 0);
            Calendar e = (Calendar) s.clone();
            e.add(Calendar.DAY_OF_MONTH, 1);
            r.from = s.getTimeInMillis();
            r.to = e.getTimeInMillis();
            r.title = "當日結帳報表";
            r.period = new SimpleDateFormat("yyyy/MM/dd（E）", Locale.TAIWAN).format(s.getTime());
        }
        List<Db.Order> orders = db.query(null, r.from, r.to, 0);
        Collections.reverse(orders);
        populateReport(r, orders);
        return r;
    }

    private void populateReport(Report r, List<Db.Order> orders) {
        r.all = orders;
        for (String m : METHODS) r.byMethod.put(m, new int[2]);
        Map<String, Integer> remMap = remainingStockMap();
        for (Category cat : loadCatalog()) r.byCategory.put(cat.name, new LinkedHashMap<String, int[]>());

        SimpleDateFormat hf = new SimpleDateFormat("HH:00", Locale.TAIWAN);
        for (Db.Order x : r.all) {
            if (r.firstNo.length() == 0) r.firstNo = x.no;
            r.lastNo = x.no;
            if (x.voided) {
                r.voided.add(x);
                r.voidTotal += x.total;
                continue;
            }
            r.valid.add(x);
            r.total += x.total;
            r.totalDiscount += x.discount;
            boolean isCash = "現金".equals(x.method);
            if (isCash) r.cashTotal += x.total;

            int[] m = r.byMethod.get(x.method);
            if (m == null) { m = new int[2]; r.byMethod.put(x.method, m); }
            m[0]++; m[1] += x.total;

            String termKey = (x.terminal == null || x.terminal.trim().length() == 0) ? "未指定收銀台" : x.terminal.trim();
            int[] tm = r.byTerminal.get(termKey);
            if (tm == null) { tm = new int[3]; r.byTerminal.put(termKey, tm); }
            tm[0]++; tm[1] += x.total; if (isCash) tm[2] += x.total;

            String cashierKey = (x.cashier == null || x.cashier.trim().length() == 0) ? "未指定" : x.cashier.trim();
            int[] cmCashier = r.byCashier.get(cashierKey);
            if (cmCashier == null) { cmCashier = new int[3]; r.byCashier.put(cashierKey, cmCashier); }
            cmCashier[0]++; cmCashier[1] += x.total; if (isCash) cmCashier[2] += x.total;

            String shiftKey = (x.shift == null || x.shift.trim().length() == 0) ? "未分班" : x.shift.trim();
            int[] sm = r.byShift.get(shiftKey);
            if (sm == null) { sm = new int[3]; r.byShift.put(shiftKey, sm); }
            sm[0]++; sm[1] += x.total; if (isCash) sm[2] += x.total;

            List<Db.Order> sdList = r.shiftDetails.get(shiftKey);
            if (sdList == null) {
                sdList = new ArrayList<Db.Order>();
                r.shiftDetails.put(shiftKey, sdList);
            }
            sdList.add(x);

            if (x.couponCode != null && x.couponCode.length() > 0) {
                int[] cp = r.byCoupon.get(x.couponCode);
                if (cp == null) { cp = new int[2]; r.byCoupon.put(x.couponCode, cp); }
                cp[0]++; cp[1] += x.discount;
            }

            String hr = hf.format(new Date(x.ts));
            int[] hh = r.byHour.get(hr);
            if (hh == null) { hh = new int[2]; r.byHour.put(hr, hh); }
            hh[0]++; hh[1] += x.total;

            for (Db.Line l : x.lines) {
                r.totalQty += l.qty;
                String catName = l.cat.length() > 0 ? l.cat : "其他";
                Map<String, int[]> cm = r.byCategory.get(catName);
                if (cm == null) { cm = new LinkedHashMap<String, int[]>(); r.byCategory.put(catName, cm); }
                int[] it = cm.get(l.name);
                if (it == null) {
                    Integer rem = remMap.get(l.key());
                    it = new int[]{0, 0, rem == null ? -1 : rem.intValue()};
                    cm.put(l.name, it);
                }
                it[0] += l.qty;
                it[1] += l.amount();
            }
        }
        // 各班別結帳細項嚴格依：1. 結帳人員 → 2. 結帳時間 排序
        java.util.Comparator<Db.Order> detailSort = new java.util.Comparator<Db.Order>() {
            @Override public int compare(Db.Order a, Db.Order b) {
                String ca = (a.cashier == null || a.cashier.trim().length() == 0) ? "未指定" : a.cashier.trim();
                String cb = (b.cashier == null || b.cashier.trim().length() == 0) ? "未指定" : b.cashier.trim();
                int cmp = ca.compareTo(cb);
                if (cmp != 0) return cmp;
                cmp = Long.compare(a.ts, b.ts);
                if (cmp != 0) return cmp;
                return Long.compare(a.id, b.id);
            }
        };
        for (List<Db.Order> list : r.shiftDetails.values()) {
            Collections.sort(list, detailSort);
        }
    }

    public static int sumCategory(Map<String, int[]> cm) {
        int t = 0;
        for (int[] v : cm.values()) t += v[1];
        return t;
    }

    public List<Object[]> buildReportOps(Report r, String cashierName) {
        return buildReportOps(r, cashierName, cashFloat(), -1);
    }

    public List<Object[]> buildReportOps(Report r, String cashierName, int openFloat, int countedCash) {
        List<Object[]> ops = new ArrayList<Object[]>();
        ops.add(new Object[]{"center", r.title, 30, true});
        ops.add(new Object[]{"center", r.period, 21, false});
        ops.add(new Object[]{"dash"});
        ops.add(new Object[]{"kv", "有效訂單", r.valid.size() + " 筆（" + r.totalQty + " 件）", 21, false});
        ops.add(new Object[]{"kv", "營業淨額", "NT$ " + ReceiptRenderer.fmt(r.total), 28, true});
        ops.add(new Object[]{"kv", "現金應收（錢箱）", "NT$ " + ReceiptRenderer.fmt(r.cashTotal), 24, true});
        if (openFloat > 0 || countedCash >= 0) {
            int expectedDrawer = Math.max(0, openFloat) + r.cashTotal;
            ops.add(new Object[]{"kv", "開攤零用金", "$" + ReceiptRenderer.fmt(Math.max(0, openFloat)), 20, false});
            ops.add(new Object[]{"kv", "錢箱應有現金", "NT$ " + ReceiptRenderer.fmt(expectedDrawer), 21, true});
            if (countedCash >= 0) {
                int diff = countedCash - expectedDrawer;
                String diffStr = diff == 0 ? "相符 ($0)"
                        : (diff > 0 ? ("溢款 +$" + ReceiptRenderer.fmt(diff)) : ("短款 -$" + ReceiptRenderer.fmt(-diff)));
                ops.add(new Object[]{"kv", "實點現金", "NT$ " + ReceiptRenderer.fmt(countedCash), 21, false});
                ops.add(new Object[]{"kv", "盤點溢短款", diffStr, 21, true});
            }
        }
        if (r.totalDiscount > 0) ops.add(new Object[]{"kv", "折扣折抵合計", "-$" + ReceiptRenderer.fmt(r.totalDiscount), 20, false});
        if (r.all.size() > 0) {
            int fDash = r.firstNo.lastIndexOf('-');
            int lDash = r.lastNo.lastIndexOf('-');
            boolean samePrefix = fDash > 0 && lDash > 0 && r.firstNo.substring(0, fDash).equals(r.lastNo.substring(0, lDash));
            String rangeStr = samePrefix ? (r.firstNo + "～" + r.lastNo.substring(lDash + 1)) : (r.firstNo + "～" + r.lastNo);
            ops.add(new Object[]{"kv", "單號", rangeStr, 19, false});
        }
        ops.add(new Object[]{"solid"});
        ops.add(new Object[]{"left", "【付款方式】", 21});
        for (Map.Entry<String, int[]> e : r.byMethod.entrySet()) {
            if (e.getValue()[0] > 0) {
                ops.add(new Object[]{"kv", "  " + e.getKey() + "（" + e.getValue()[0] + " 筆）", "$" + ReceiptRenderer.fmt(e.getValue()[1]), 21, false});
            }
        }
        if (!r.byTerminal.isEmpty()) {
            ops.add(new Object[]{"dash"});
            ops.add(new Object[]{"left", "【各收銀台彙總】", 21});
            for (Map.Entry<String, int[]> e : r.byTerminal.entrySet()) {
                ops.add(new Object[]{"kv", "  " + e.getKey() + "（" + e.getValue()[0] + " 筆）", "$" + ReceiptRenderer.fmt(e.getValue()[1]), 20, false});
                ops.add(new Object[]{"kv", "    現金應收", "$" + ReceiptRenderer.fmt(e.getValue()[2]), 18, false});
            }
        }
        if (!r.byCashier.isEmpty()) {
            ops.add(new Object[]{"dash"});
            ops.add(new Object[]{"left", "【各收銀員彙總】", 21});
            for (Map.Entry<String, int[]> e : r.byCashier.entrySet()) {
                ops.add(new Object[]{"kv", "  " + e.getKey() + "（" + e.getValue()[0] + " 筆）", "$" + ReceiptRenderer.fmt(e.getValue()[1]), 20, false});
                ops.add(new Object[]{"kv", "    現金應收", "$" + ReceiptRenderer.fmt(e.getValue()[2]), 18, false});
            }
        }
        if (r.byShift.size() > 1) {
            ops.add(new Object[]{"dash"});
            ops.add(new Object[]{"left", "【各班別彙總】", 21});
            for (Map.Entry<String, int[]> e : r.byShift.entrySet()) {
                ops.add(new Object[]{"kv", "  " + e.getKey() + "（" + e.getValue()[0] + " 筆）", "$" + ReceiptRenderer.fmt(e.getValue()[1]), 20, false});
                ops.add(new Object[]{"kv", "    現金應收", "$" + ReceiptRenderer.fmt(e.getValue()[2]), 18, false});
            }
        }
        if (!r.byCoupon.isEmpty()) {
            ops.add(new Object[]{"dash"});
            ops.add(new Object[]{"left", "【折扣碼使用統計】", 21});
            for (Map.Entry<String, int[]> e : r.byCoupon.entrySet()) {
                ops.add(new Object[]{"kv", "  " + e.getKey() + " ×" + e.getValue()[0], "-$" + ReceiptRenderer.fmt(e.getValue()[1]), 20, false});
            }
        }
        ops.add(new Object[]{"dash"});
        ops.add(new Object[]{"left", "【商品銷量與庫存】", 21});
        for (Map.Entry<String, Map<String, int[]>> e : r.byCategory.entrySet()) {
            if (e.getValue().isEmpty()) continue;
            ops.add(new Object[]{"kv", e.getKey(), "$" + ReceiptRenderer.fmt(sumCategory(e.getValue())), 21, true});
            for (Map.Entry<String, int[]> it : e.getValue().entrySet()) {
                String remStr = it.getValue()[2] >= 0 ? (" (剩" + it.getValue()[2] + ")") : "";
                ops.add(new Object[]{"kv", "  " + it.getKey() + " ×" + it.getValue()[0] + remStr, "$" + ReceiptRenderer.fmt(it.getValue()[1]), 19, false});
            }
        }
        if (!r.byHour.isEmpty()) {
            ops.add(new Object[]{"dash"});
            ops.add(new Object[]{"left", "【每小時銷售】", 21});
            for (Map.Entry<String, int[]> e : r.byHour.entrySet()) {
                ops.add(new Object[]{"kv", "  " + e.getKey() + "（" + e.getValue()[0] + " 筆）", "$" + ReceiptRenderer.fmt(e.getValue()[1]), 19, false});
            }
        }
        if (!r.shiftDetails.isEmpty()) {
            ops.add(new Object[]{"dash"});
            ops.add(new Object[]{"left", "【各班別結帳細項】", 21});
            ops.add(new Object[]{"left", "  (依結帳人員 → 結帳時間排序)", 17});
            SimpleDateFormat dtf = new SimpleDateFormat("HH:mm", Locale.TAIWAN);
            boolean showTermTag = (r.terminalFilter == null || r.terminalFilter.length() == 0) && r.byTerminal.size() > 1;
            for (Map.Entry<String, List<Db.Order>> se : r.shiftDetails.entrySet()) {
                List<Db.Order> sOrders = se.getValue();
                if (sOrders == null || sOrders.isEmpty()) continue;
                int[] st = r.byShift.get(se.getKey());
                String sSum = st != null ? ("$" + ReceiptRenderer.fmt(st[1])) : "";
                ops.add(new Object[]{"kv", "■ " + se.getKey() + "（" + sOrders.size() + " 筆）", sSum, 20, true});
                String lastCashier = null;
                for (Db.Order o : sOrders) {
                    String cName = (o.cashier == null || o.cashier.trim().length() == 0) ? "未指定" : o.cashier.trim();
                    if (!cName.equals(lastCashier)) {
                        ops.add(new Object[]{"left", "  ▸ 人員：" + cName, 19});
                        lastCashier = cName;
                    }
                    String tm = dtf.format(new Date(o.ts));
                    String termTag = (showTermTag && o.terminal != null && o.terminal.length() > 0) ? ("@" + o.terminal) : "";
                    ops.add(new Object[]{"kv", "  " + tm + " " + o.method + termTag, "$" + ReceiptRenderer.fmt(o.total), 18, false});
                    boolean hasRef = ("轉帳".equals(o.method) || "LINE Pay".equals(o.method)) && o.transferAccount != null && o.transferAccount.length() > 0;
                    boolean hasNote = o.note != null && o.note.length() > 0;
                    if (hasRef || hasNote) {
                        StringBuilder ex = new StringBuilder("    ");
                        if (hasRef) ex.append("LINE Pay".equals(o.method) ? "交易編號:" : "帳戶:").append(o.transferAccount);
                        if (hasRef && hasNote) ex.append(" / ");
                        if (hasNote) ex.append("備註:").append(o.note);
                        ops.add(new Object[]{"wrap", ex.toString(), 17});
                    }
                }
            }
        }
        if (!r.voided.isEmpty()) {
            ops.add(new Object[]{"dash"});
            ops.add(new Object[]{"left", "【作廢訂單 " + r.voided.size() + " 筆（合計 $" + ReceiptRenderer.fmt(r.voidTotal) + "）】", 20});
            SimpleDateFormat vtf = new SimpleDateFormat("HH:mm", Locale.TAIWAN);
            for (Db.Order x : r.voided) {
                String vBy = (x.voidBy != null && x.voidBy.trim().length() > 0) ? x.voidBy.trim() : "未記錄";
                String vShift = (x.shift != null && x.shift.trim().length() > 0) ? ("[" + x.shift.trim() + "] ") : "";
                ops.add(new Object[]{"kv", "  " + vShift + x.no + " " + vtf.format(new Date(x.ts)), "$" + ReceiptRenderer.fmt(x.total), 19, false});
                StringBuilder vDetail = new StringBuilder("    作廢人員：").append(vBy);
                if (x.voidReason != null && x.voidReason.trim().length() > 0) {
                    vDetail.append(" · 原因：").append(x.voidReason.trim());
                }
                ops.add(new Object[]{"wrap", vDetail.toString(), 17});
            }
        }
        ops.add(new Object[]{"solid"});
        if (cashierName != null && cashierName.length() > 0) {
            ops.add(new Object[]{"kv", r.allTime ? "製表人員" : "交班人員", cashierName, 21, false});
        }
        ops.add(new Object[]{"kv", "列印時間", new SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.TAIWAN).format(new Date()), 19, false});
        ops.add(new Object[]{"gap", 36});
        ops.add(new Object[]{"kv", "攤位負責人", "________________", 21, false});
        ops.add(new Object[]{"gap", 28});
        ops.add(new Object[]{"kv", "財務點交", "________________", 21, false});
        return ops;
    }

    public static boolean isStubLabel(String label) {
        return label != null && label.contains("存根聯");
    }

    public int printOrder(Db.Order o, String label, String customFooter) throws Exception {
        return printOrder(o, label, customFooter, null);
    }

    public int printOrder(Db.Order o, String label, String customFooter, String printerTarget) throws Exception {
        return printOrderAtomic(o, label, customFooter, printerTarget).rc;
    }

    public Printer.PrintResult printOrderAtomic(Db.Order o, String label, String customFooter, String printerTarget) throws Exception {
        String normTarget = Printer.normalizeTarget(printerTarget);
        if (Printer.MODE_NONE.equals(normTarget)) return new Printer.PrintResult(0, "", "");
        boolean isStub = isStubLabel(label);
        String f = isStub ? "" : (customFooter != null ? customFooter : footer());
        String targetMode = normTarget.length() > 0
                ? normTarget
                : (isStub ? printer.effectiveStubMode() : printer.getMode());
        Bitmap bmp = ReceiptRenderer.render(o, label, ORG, f, logoBw, testWatermarkEnabled(), printer.getDensity());
        try {
            return printer.printWithModeAtomic(bmp, targetMode);
        } finally {
            if (bmp != null && !bmp.isRecycled()) bmp.recycle();
        }
    }

    public int printReport(Report r, String cashierName) throws Exception {
        return printReport(r, cashierName, cashFloat(), -1, null);
    }

    public int printReport(Report r, String cashierName, int openFloat, int countedCash) throws Exception {
        return printReport(r, cashierName, openFloat, countedCash, null);
    }

    public int printReport(Report r, String cashierName, int openFloat, int countedCash, String printerTarget) throws Exception {
        return printReportAtomic(r, cashierName, openFloat, countedCash, printerTarget).rc;
    }

    /** 報表點陣圖（NB55／藍牙列印與 B1 BLE 直連共用同一張）。呼叫端負責 recycle。 */
    public Bitmap renderReport(Report r, String cashierName, int openFloat, int countedCash) {
        return ReceiptRenderer.renderDoc(buildReportOps(r, cashierName, openFloat, countedCash), logoBw, testWatermarkEnabled(), printer.getDensity());
    }

    public Printer.PrintResult printReportAtomic(Report r, String cashierName, int openFloat, int countedCash, String printerTarget) throws Exception {
        String normTarget = Printer.normalizeTarget(printerTarget);
        if (Printer.MODE_NONE.equals(normTarget)) return new Printer.PrintResult(0, "", "");
        String targetMode = normTarget.length() > 0 ? normTarget : printer.getMode();
        Bitmap bmp = renderReport(r, cashierName, openFloat, countedCash);
        try {
            return printer.printWithModeAtomic(bmp, targetMode);
        } finally {
            if (bmp != null && !bmp.isRecycled()) bmp.recycle();
        }
    }

    // ---------- CSV 匯入 / 匯出 ----------

    public String importStaffBytes(byte[] raw) throws Exception {
        return importStaffBytes(raw, false);
    }

    /** 匯入工作人員 CSV；網頁端呼叫必須傳 allowCardBind=false，禁止遠端寫入或覆蓋 NFC 卡號。 */
    public String importStaffBytes(byte[] raw, boolean allowCardBind) throws Exception {
        if (raw == null || raw.length == 0) throw new IllegalArgumentException("未收到 CSV 內容");
        if (raw.length > 512 * 1024) throw new IllegalArgumentException("CSV 檔案過大（上限 512 KB）");
        String textAll;
        try {
            textAll = Charset.forName("UTF-8").newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw)).toString();
        } catch (Exception e) {
            textAll = new String(raw, "Big5");
        }
        if (textAll.startsWith("\uFEFF")) textAll = textAll.substring(1);
        String[] rows = textAll.split("\r?\n|\r");
        if (rows.length > 2000) throw new IllegalArgumentException("CSV 列數過多（上限 2000 列）");
        int iSid = 0, iName = 1, iCard = -1, iRole = -1, start = 0;
        if (rows.length > 0) {
            String[] h = splitCsv(rows[0]);
            boolean header = false;
            boolean foundSid = false, foundName = false;
            for (int i = 0; i < h.length; i++) {
                String c = h[i] == null ? "" : h[i].trim();
                String cl = c.toLowerCase(Locale.US);
                if (!foundSid && (c.contains("編號") || c.contains("代號") || c.contains("學號") || c.contains("帳號")
                        || cl.equals("id") || cl.equals("sid") || cl.contains("github") || cl.equals("handle"))) {
                    iSid = i; foundSid = true; header = true;
                } else if (!foundName && (c.contains("暱稱") || c.contains("姓名") || c.equals("名字")
                        || cl.equals("name") || cl.equals("nickname") || cl.contains("display"))) {
                    iName = i; foundName = true; header = true;
                } else if (iRole < 0 && (c.contains("角色") || c.contains("權限") || c.contains("職稱")
                        || c.contains("身分") || c.contains("身份") || cl.equals("role") || cl.contains("permission"))) {
                    iRole = i; header = true;
                } else if (iCard < 0 && ((c.contains("卡") && !c.contains("狀態")) || cl.equals("uid") || (cl.contains("nfc") && !c.contains("狀態")))) {
                    iCard = i; header = true;
                }
            }
            if (header) start = 1;
        }
        int added = 0, updated = 0, skippedBound = 0;
        Set<String> sidsToRevoke;
        int totalStaffAfter;
        synchronized (checkoutLock) {
            LinkedHashSet<String> list = staffList();
            Map<String, Db.Staff> beforeBySid = new HashMap<String, Db.Staff>();
            for (Db.Staff st : db.allStaff()) {
                if (st != null && st.sid != null) beforeBySid.put(st.sid.toUpperCase(Locale.US), st);
            }
            SQLiteDatabase w = db.getWritableDatabase();
            w.beginTransaction();
            try {
                for (int r = start; r < rows.length; r++) {
                    String[] c = splitCsv(rows[r]);
                    String sid = iSid < c.length ? c[iSid].trim().toUpperCase(Locale.US) : "";
                    String name = iName < c.length ? c[iName].trim() : "";
                    if (sid.length() == 0 || sid.length() > 32) continue;
                    if (name.length() > 40) name = name.substring(0, 40);
                    Db.Staff existing = db.staff(sid);
                    // 防護：網頁端匯入不得覆寫已綁定實體 NFC 卡片之管理員紀錄（含暱稱與角色）
                    if (!allowCardBind && existing != null && existing.card != null && existing.card.length() > 0) {
                        list.add(sid);
                        skippedBound++;
                        continue;
                    }
                    String cardToStore = null;
                    if (allowCardBind && iCard >= 0 && iCard < c.length) {
                        String rawCard = c[iCard].trim();
                        if (rawCard.startsWith(CARD_HASH_PREFIX)) {
                            cardToStore = rawCard;
                        } else {
                            String hexCard = rawCard.replace(":", "").replace("-", "").replace(" ", "").toUpperCase(Locale.US);
                            if (hexCard.matches("[0-9A-F]{8,32}")) {
                                cardToStore = hashCardUid(hexCard);
                            }
                        }
                    }
                    String roleToStore = null;
                    if (iRole >= 0 && iRole < c.length && c[iRole].trim().length() > 0) {
                        roleToStore = Db.normalizeRole(c[iRole], Db.ROLE_CASHIER);
                    } else if (existing == null) {
                        roleToStore = Db.ROLE_CASHIER;
                    }
                    if (existing == null) added++; else updated++;
                    db.upsertStaff(sid, name.length() > 0 ? name : sid, cardToStore, roleToStore);
                    list.add(sid);
                }
                // 守門不變量：交易提交前確保不會因角色誤判或轉綁卡號使已綁卡管理員歸零
                validateStaffImportAdminInvariant(db.boundCardCount(), db.adminCardCount());
                w.setTransactionSuccessful();
            } finally { w.endTransaction(); }
            saveStaffList(list);
            Map<String, Db.Staff> afterBySid = new HashMap<String, Db.Staff>();
            for (Db.Staff st : db.allStaff()) {
                if (st != null && st.sid != null) afterBySid.put(st.sid.toUpperCase(Locale.US), st);
            }
            sidsToRevoke = collectStaffSidsToRevoke(beforeBySid, afterBySid);
            if (currentStaff != null && currentStaff.sid != null) {
                Db.Staff curLatest = afterBySid.get(currentStaff.sid.toUpperCase(Locale.US));
                if (curLatest != null) currentStaff.role = curLatest.role;
            }
            totalStaffAfter = db.staffCount();
        }
        for (String revSid : sidsToRevoke) {
            revokeWebSessionsForStaff(revSid);
        }
        notifyDataChanged(REV_STAFF);
        String skipMsg = skippedBound > 0 ? ("（略過 " + skippedBound + " 位已綁卡管理員）") : "";
        return "新增 " + added + " 人，更新 " + updated + " 人" + skipMsg + "（目前共 " + totalStaffAfter + " 位工作人員）";
    }

    public String importStaff(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            bo.write(buf, 0, n);
            if (bo.size() > 512 * 1024) throw new IllegalArgumentException("CSV 檔案過大（上限 512 KB）");
        }
        return importStaffBytes(bo.toByteArray(), true);
    }

    public String buildAllOrdersCsv() {
        List<Db.Order> all = db.query(null, 0, 0);
        StringBuilder sb = new StringBuilder("\uFEFF單號,日期時間,班別,收銀台,付款方式,轉帳帳戶/交易編號,商品明細,小計,折扣碼,折抵金額,合計,現金實收,找零,攤位人員,備註,狀態,作廢人員,作廢原因\n");
        SimpleDateFormat f = new SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.TAIWAN);
        for (int i = all.size() - 1; i >= 0; i--) {
            Db.Order o = all.get(i);
            StringBuilder it = new StringBuilder();
            for (Db.Line l : o.lines) {
                if (it.length() > 0) it.append("、");
                it.append(l.name).append(" $").append(l.price).append("×").append(l.qty);
            }
            sb.append(csv(o.no)).append(',').append(csv(f.format(new Date(o.ts)))).append(',')
                    .append(csv(o.shift)).append(',').append(csv(o.terminal)).append(',')
                    .append(csv(o.method)).append(',').append(csv(o.transferAccount)).append(',').append(csv(it.toString())).append(',')
                    .append(o.subtotal).append(',').append(csv(o.couponCode)).append(',').append(o.discount).append(',')
                    .append(o.total).append(',').append(o.paid).append(',').append(o.changeAmt).append(',')
                    .append(csv(o.cashier)).append(',').append(csv(o.note)).append(',')
                    .append(o.voided ? "作廢" : "有效").append(',').append(csv(o.voidBy)).append(',')
                    .append(csv(o.voidReason)).append('\n');
        }
        return sb.toString();
    }

    public String buildDetailCsv(List<Db.Order> list) {
        StringBuilder sb = new StringBuilder("\uFEFF單號,日期,時間,班別,收銀台,分類,品名,單價,數量,品項小計,折扣碼,整單折抵,整單實付,付款方式,轉帳帳戶/交易編號,攤位人員,備註,狀態,作廢人員,作廢原因\n");
        SimpleDateFormat d = new SimpleDateFormat("yyyy/MM/dd", Locale.TAIWAN);
        SimpleDateFormat t = new SimpleDateFormat("HH:mm:ss", Locale.TAIWAN);
        for (Db.Order o : list) {
            for (Db.Line l : o.lines) {
                Date dt = new Date(o.ts);
                sb.append(csv(o.no)).append(',').append(d.format(dt)).append(',').append(t.format(dt)).append(',')
                        .append(csv(o.shift)).append(',').append(csv(o.terminal)).append(',')
                        .append(csv(l.cat)).append(',').append(csv(l.name)).append(',').append(l.price).append(',')
                        .append(l.qty).append(',').append(l.amount()).append(',').append(csv(o.couponCode)).append(',')
                        .append(o.discount).append(',').append(o.total).append(',').append(csv(o.method)).append(',')
                        .append(csv(o.transferAccount)).append(',').append(csv(o.cashier)).append(',').append(csv(o.note)).append(',')
                        .append(o.voided ? "作廢" : "有效").append(',')
                        .append(csv(o.voidBy)).append(',').append(csv(o.voidReason)).append('\n');
            }
        }
        return sb.toString();
    }

    /** 匯出工作人員名單（不外洩實體 NFC 卡號 UID，僅標示角色與綁定狀態）。 */
    public String buildStaffCsv() {
        StringBuilder sb = new StringBuilder("\uFEFF編號,暱稱,角色,NFC狀態\n");
        for (Db.Staff s : db.allStaff()) {
            boolean hasCard = s.card != null && s.card.length() > 0;
            sb.append(csv(s.sid)).append(',').append(csv(s.name)).append(',')
                    .append(csv(s.role)).append(',')
                    .append(hasCard ? "已綁定" : "未綁定").append('\n');
        }
        return sb.toString();
    }

    // ---------- 完整系統備份 / 還原（JSON 快照，不含任何明文 PIN 或實體卡號金鑰） ----------

    public String exportFullBackupJson(String actor, String source) throws Exception {
        return exportFullBackupJsonInternal(actor, source, true);
    }

    private String exportFullBackupJsonInternal(String actor, String source, boolean recordAudit) throws Exception {
        // 僅於鎖內快速截取一致快照，JSON 組裝與縮排序列化一律在鎖外執行，避免長鎖拖累 NB55 / 網頁結帳
        final long exportedAt;
        final String snapPrefix, snapCatalog, snapCoupons, snapFooter, snapStaffRaw, snapShiftsRaw, snapCurShift, snapNb55Term;
        final boolean snapStub, snapWm;
        final int snapCashFloat;
        final List<Db.Staff> snapStaff;
        final List<Db.Order> snapOrders;
        synchronized (checkoutLock) {
            exportedAt = System.currentTimeMillis();
            snapPrefix = prefix();
            snapCatalog = catalogRaw();
            snapCoupons = couponsRaw();
            snapFooter = footer();
            snapStub = stubEnabled();
            snapWm = testWatermarkEnabled();
            snapCashFloat = cashFloat();
            snapStaffRaw = sp.getString("staff_list", "");
            snapShiftsRaw = shiftsRaw();
            snapCurShift = currentShift();
            snapNb55Term = nb55TerminalName();
            snapStaff = db.allStaff();
            snapOrders = db.query(null, 0, 0);
        }

        JSONObject root = new JSONObject();
        root.put("schema", "sitcon-merch-backup-v1");
        root.put("org", ORG);
        root.put("exportedAt", exportedAt);

        JSONObject cfg = new JSONObject();
        cfg.put("prefix", snapPrefix);
        cfg.put("catalog", snapCatalog);
        cfg.put("coupons", snapCoupons);
        cfg.put("footer", snapFooter);
        cfg.put("stub", snapStub);
        cfg.put("testWatermark", snapWm);
        cfg.put("cashFloat", snapCashFloat);
        cfg.put("staffRaw", snapStaffRaw);
        cfg.put("shiftsRaw", snapShiftsRaw);
        cfg.put("currentShift", snapCurShift);
        cfg.put("nb55Terminal", snapNb55Term);
        root.put("settings", cfg);

        JSONArray stArr = new JSONArray();
        for (Db.Staff s : snapStaff) {
            stArr.put(new JSONObject()
                    .put("sid", s.sid)
                    .put("name", s.name == null ? s.sid : s.name)
                    .put("role", s.role == null ? Db.ROLE_CASHIER : s.role));
        }
        root.put("staff", stArr);

        JSONArray ordArr = new JSONArray();
        for (int i = snapOrders.size() - 1; i >= 0; i--) {
            Db.Order o = snapOrders.get(i);
            JSONArray ls = new JSONArray();
            for (Db.Line l : o.lines) {
                JSONObject lo = new JSONObject().put("c", l.cat).put("n", l.name).put("p", l.price).put("q", l.qty);
                if (l.sku != null && l.sku.length() > 0) lo.put("s", l.sku);
                ls.put(lo);
            }
            ordArr.put(new JSONObject()
                    .put("no", o.no).put("ts", o.ts).put("method", o.method)
                    .put("cashier", o.cashier).put("note", o.note).put("couponCode", o.couponCode)
                    .put("subtotal", o.subtotal).put("discount", o.discount).put("total", o.total)
                    .put("paid", o.paid).put("changeAmt", o.changeAmt)
                    .put("voided", o.voided).put("voidReason", o.voidReason)
                    .put("voidBy", o.voidBy).put("voidAt", o.voidAt)
                    .put("badgeHash", o.badgeHash == null ? "" : o.badgeHash)
                    .put("clientOrderId", o.clientOrderId == null ? "" : o.clientOrderId)
                    .put("shift", o.shift == null ? "" : o.shift)
                    .put("terminal", o.terminal == null ? "" : o.terminal)
                    .put("transferAccount", o.transferAccount == null ? "" : o.transferAccount)
                    .put("lines", ls));
        }
        root.put("orders", ordArr);

        if (recordAudit) {
            audit(actor, source, "BACKUP_EXPORT", "匯出完整備份（" + snapOrders.size() + " 筆訂單）");
        }
        return root.toString(2);
    }

    // ---------- 自動滾動備份（每 10 筆訂單或每 15 分鐘背景寫入，保留最新 10 份快照） ----------

    public boolean autoBackupEnabled() {
        return sp.getBoolean("auto_backup_enabled", true);
    }

    public void setAutoBackupEnabled(boolean enabled, String actor, String source) {
        sp.edit().putBoolean("auto_backup_enabled", enabled).apply();
        audit(actor, source, "AUTO_BACKUP_TOGGLE", enabled ? "開啟自動滾動備份" : "關閉自動滾動備份");
        notifyDataChanged(REV_SETTINGS);
    }

    public long lastAutoBackupAt() {
        return sp.getLong("auto_backup_last_ts", 0L);
    }

    public int autoBackupCount() {
        return sp.getInt("auto_backup_count", 0);
    }

    public File getAutoBackupDir() {
        // 強制寫入 App 私有內部儲存區（0700），避免未加密帳務快照經外部儲存區 USB / MTP 遭免權限讀取
        File dir = new File(ctx.getFilesDir(), "backups");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public String autoBackupStatusSummary() {
        if (!autoBackupEnabled()) return "已關閉";
        long ts = lastAutoBackupAt();
        int cnt = autoBackupCount();
        if (ts <= 0L) return "已啟用（每 " + AUTO_BACKUP_ORDER_INTERVAL + " 筆訂單或 15 分鐘自動快照）";
        String tStr = new SimpleDateFormat("MM/dd HH:mm", Locale.TAIWAN).format(new Date(ts));
        return "已啟用 · 上次 " + tStr + "（已保留最多 " + AUTO_BACKUP_MAX_FILES + " 份，累計 " + cnt + " 次）";
    }

    public void maybeTriggerAutoBackup(boolean force) {
        if (!force && !autoBackupEnabled()) return;
        long now = System.currentTimeMillis();
        boolean due;
        synchronized (this) {
            ordersSinceAutoBackup++;
            long elapsed = now - lastAutoBackupAt();
            due = force || ordersSinceAutoBackup >= AUTO_BACKUP_ORDER_INTERVAL || elapsed >= AUTO_BACKUP_TIME_INTERVAL_MS;
            if (due) ordersSinceAutoBackup = 0;
        }
        if (!due) return;
        if (!autoBackupInFlight.compareAndSet(false, true)) {
            autoBackupPending.set(true);
            if (autoBackupInFlight.compareAndSet(false, true)) {
                autoBackupPending.set(false);
                submitAutoBackupTask();
            }
            return;
        }
        submitAutoBackupTask();
    }

    private void submitAutoBackupTask() {
        autoBackupExec.submit(new Runnable() {
            @Override public void run() {
                try {
                    runAutoBackupNow();
                } finally {
                    autoBackupInFlight.set(false);
                    if (autoBackupPending.compareAndSet(true, false)
                            && autoBackupInFlight.compareAndSet(false, true)) {
                        submitAutoBackupTask();
                    }
                }
            }
        });
    }

    public File runAutoBackupNow() {
        try {
            String json = exportFullBackupJsonInternal("AUTO_BACKUP", "NB55", false);
            File dir = getAutoBackupDir();
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date());
            File tmp = new File(dir, "auto_backup_" + stamp + ".tmp");
            File target = new File(dir, "auto_backup_" + stamp + ".json");
            FileOutputStream fos = new FileOutputStream(tmp);
            try {
                fos.write(json.getBytes("UTF-8"));
                fos.getFD().sync();
            } finally {
                fos.close();
            }
            if (!tmp.renameTo(target)) {
                tmp.delete();
                return null;
            }
            pruneAutoBackups(dir, AUTO_BACKUP_MAX_FILES);
            sp.edit()
                    .putLong("auto_backup_last_ts", System.currentTimeMillis())
                    .putInt("auto_backup_count", autoBackupCount() + 1)
                    .apply();
            return target;
        } catch (Exception ignored) {
            return null;
        }
    }

    public static void pruneAutoBackups(File dir, int maxKeep) {
        if (dir == null || !dir.isDirectory() || maxKeep < 1) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        List<File> backups = new ArrayList<File>();
        for (File f : files) {
            if (f.isFile() && f.getName().startsWith("auto_backup_") && f.getName().endsWith(".json")) {
                backups.add(f);
            }
        }
        if (backups.size() <= maxKeep) return;
        Collections.sort(backups, new java.util.Comparator<File>() {
            @Override public int compare(File a, File b) {
                return a.getName().compareTo(b.getName());
            }
        });
        int toDelete = backups.size() - maxKeep;
        for (int i = 0; i < toDelete; i++) {
            backups.get(i).delete();
        }
    }

    public String restoreFullBackupJson(String rawJson, String actor, String source) throws Exception {
        if (rawJson == null || rawJson.trim().length() == 0) throw new IllegalArgumentException("備份檔內容為空");
        if (rawJson.length() > 4 * 1024 * 1024) throw new IllegalArgumentException("備份檔過大（上限 4 MB）");
        JSONObject root = new JSONObject(rawJson);
        if (!"sitcon-merch-backup-v1".equals(root.optString("schema", ""))) {
            throw new IllegalArgumentException("不支援的備份檔格式");
        }
        JSONObject cfg = root.optJSONObject("settings");
        if (cfg == null) throw new IllegalArgumentException("備份檔缺少 settings 區塊");
        JSONArray stArr = root.optJSONArray("staff");
        JSONArray ordArr = root.optJSONArray("orders");
        if (ordArr != null && ordArr.length() > 20000) throw new IllegalArgumentException("訂單數量超過還原上限");
        String cfgCatalog = cfg.optString("catalog", defaultCatalog());
        String cfgCoupons = cfg.optString("coupons", defaultCoupons());
        String cfgFooter = cfg.optString("footer", defaultFooter());
        String cfgStaffRaw = cfg.optString("staffRaw", "");
        String cfgShiftsRaw = cfg.optString("shiftsRaw", defaultShifts());
        if (cfgCatalog.length() > 65536 || cfgCoupons.length() > 32768 || cfgFooter.length() > 500
                || cfgStaffRaw.length() > 65536 || cfgShiftsRaw.length() > 1000) {
            throw new IllegalArgumentException("備份檔設定欄位超出長度上限");
        }
        if (containsForbiddenControl(cfgCatalog) || containsForbiddenControl(cfgCoupons)
                || containsForbiddenControl(cfgFooter) || containsForbiddenControl(cfgStaffRaw)
                || containsForbiddenControl(cfgShiftsRaw)) {
            throw new IllegalArgumentException("備份檔包含不允許的控制字元");
        }
        validateCatalogText(cfgCatalog);
        validateCouponsText(cfgCoupons);
        Set<String> validMethods = new HashSet<String>(java.util.Arrays.asList(METHODS));

        synchronized (checkoutLock) {
            SQLiteDatabase w = db.getWritableDatabase();
            w.beginTransaction();
            int ordCount = 0;
            LinkedHashSet<String> mergedStaff = new LinkedHashSet<String>();
            try {
                // 還原人員姓名（保留本機既有 NFC 卡號雜湊，不外洩也不覆蓋現有實體卡片綁定）
                for (String x : cfgStaffRaw.split("[\\s,，、]+")) {
                    if (x.trim().length() > 0) mergedStaff.add(x.trim().toUpperCase(Locale.US));
                }
                if (stArr != null) {
                    if (stArr.length() > 2000) throw new IllegalArgumentException("備份檔人員名單過多");
                    for (int i = 0; i < stArr.length(); i++) {
                        JSONObject sj = stArr.optJSONObject(i);
                        if (sj == null) continue;
                        String sid = sj.optString("sid", "").trim().toUpperCase(Locale.US);
                        String nm = sj.optString("name", "").trim();
                        String role = sj.has("role") ? sj.optString("role", "") : null;
                        if (sid.length() == 0 || sid.length() > 32) continue;
                        if (nm.length() > 40) nm = nm.substring(0, 40);
                        db.upsertStaff(sid, nm.length() > 0 ? nm : sid, null, role);
                        mergedStaff.add(sid);
                    }
                }
                // 保護本機已綁定卡片的管理員，避免還原將所有管理員降級導致系統永久鎖死
                if (db.boundCardCount() > 0 && db.adminCardCount() == 0) {
                    throw new IllegalArgumentException("備份檔會將所有已綁卡管理員降級為收銀員，已中止還原以防系統鎖死");
                }
                for (String bSid : db.boundStaffIds()) mergedStaff.add(bSid);

                w.delete("merch_order", null, null);
                w.delete("ext_idempotency", null, null);
                if (ordArr != null) {
                    for (int i = 0; i < ordArr.length(); i++) {
                        JSONObject oj = ordArr.optJSONObject(i);
                        if (oj == null) continue;
                        Db.Order o = new Db.Order();
                        o.no = oj.optString("no", "").trim();
                        if (o.no.length() == 0 || o.no.length() > 40) continue;
                        o.ts = Math.max(0L, oj.optLong("ts", System.currentTimeMillis()));
                        String m = oj.optString("method", METHODS[0]).trim();
                        o.method = validMethods.contains(m) ? m : METHODS[0];
                        o.cashier = clipStr(oj.optString("cashier", ""), 40);
                        o.note = clipStr(oj.optString("note", ""), 200);
                        o.couponCode = clipStr(oj.optString("couponCode", ""), 32).toUpperCase(Locale.US);
                        o.subtotal = clampInt(oj.optInt("subtotal", 0), 0, MAX_ORDER_TOTAL);
                        o.discount = clampInt(oj.optInt("discount", 0), 0, MAX_ORDER_TOTAL);
                        o.total = clampInt(oj.optInt("total", 0), 0, MAX_ORDER_TOTAL);
                        o.paid = clampInt(oj.optInt("paid", 0), 0, MAX_ORDER_TOTAL);
                        o.changeAmt = clampInt(oj.optInt("changeAmt", 0), 0, MAX_ORDER_TOTAL);
                        o.voided = oj.optBoolean("voided", false);
                        o.voidReason = clipStr(oj.optString("voidReason", ""), 200);
                        o.voidBy = clipStr(oj.optString("voidBy", ""), 40);
                        o.voidAt = Math.max(0L, oj.optLong("voidAt", 0L));
                        o.badgeHash = clipStr(oj.optString("badgeHash", ""), 80);
                        o.clientOrderId = clipStr(oj.optString("clientOrderId", ""), 80);
                        o.shift = clipStr(oj.optString("shift", ""), 24);
                        o.terminal = clipStr(oj.optString("terminal", ""), 32);
                        o.transferAccount = clipStr(oj.optString("transferAccount", ""), 64);
                        JSONArray ls = oj.optJSONArray("lines");
                        if (ls != null) {
                            int lnCap = Math.min(ls.length(), MAX_ORDER_LINES);
                            for (int k = 0; k < lnCap; k++) {
                                JSONObject lj = ls.optJSONObject(k);
                                if (lj == null) continue;
                                String lc = clipStr(lj.optString("c", ""), 40);
                                String ln = clipStr(lj.optString("n", ""), 80);
                                if (ln.length() == 0) continue;
                                int lp = clampInt(lj.optInt("p", 0), 0, MAX_ITEM_PRICE);
                                int lq = clampInt(lj.optInt("q", 1), 1, MAX_ITEM_QTY);
                                String lsSku = Db.sanitizeSku(lj.optString("s", ""));
                                o.lines.add(new Db.Line(lc, ln, lp, lq, -1, 0, lsSku));
                            }
                        }
                        db.insert(o);
                        ordCount++;
                    }
                }
                w.setTransactionSuccessful();
            } finally {
                w.endTransaction();
            }
            saveStaffList(mergedStaff);
            sp.edit()
                    .putString("prefix", Db.sanitizePrefix(cfg.optString("prefix", "S27")))
                    .putString("catalog", cfgCatalog)
                    .putString("coupons", cfgCoupons)
                    .putString("footer", cfgFooter.trim())
                    .putBoolean("stub", cfg.optBoolean("stub", false))
                    .putBoolean("watermark_test", cfg.optBoolean("testWatermark", false))
                    .putInt("cash_float", Math.max(0, Math.min(1000000, cfg.optInt("cashFloat", 0))))
                    .putString("shifts", cfgShiftsRaw)
                    .putString("current_shift", clipStr(cfg.optString("currentShift", ""), 24))
                    .putString("nb55_terminal", clipStr(cfg.optString("nb55Terminal", "NB55-主機"), 32))
                    .apply();
            recentIdempKeys.clear();
            invalidateInventoryCache();
            logoutAllWebSessions();
            int itemCnt = 0;
            for (Category c : loadCatalog()) itemCnt += c.items.size();
            String msg = "已還原：" + ordCount + " 筆訂單、" + itemCnt + " 項商品、" + db.staffCount() + " 位人員";
            audit(actor, source, "BACKUP_RESTORE", msg);
            emitConfigChangedEvents(true, true, source);
            notifyDataChanged(REV_ALL);
            return msg;
        }
    }

    // ---------- 外部系統整合 API（/api/v1）：獨立金鑰、最小權限 Scope、IP 白名單與同步事件 ----------

    public static final String EXT_SCOPE_NONE = "none";
    public static final String EXT_SCOPE_READ = "read";
    public static final String EXT_SCOPE_RW = "rw";

    public static class StockAdjustment {
        public String cat;
        public String name;
        public String sku;
        public int delta;
        public Integer expectedRemaining;
        public Integer expectedStockLimit;

        public StockAdjustment(String cat, String name, int delta) {
            this(cat, name, "", delta, null, null);
        }

        public StockAdjustment(String cat, String name, int delta, Integer expectedRemaining, Integer expectedStockLimit) {
            this(cat, name, "", delta, expectedRemaining, expectedStockLimit);
        }

        public StockAdjustment(String cat, String name, String sku, int delta, Integer expectedRemaining, Integer expectedStockLimit) {
            this.cat = cat == null ? "" : cat.trim();
            this.name = name == null ? "" : name.trim();
            this.sku = Db.sanitizeSku(sku);
            this.delta = delta;
            this.expectedRemaining = expectedRemaining;
            this.expectedStockLimit = expectedStockLimit;
        }
    }

    public boolean extApiEnabled() {
        return sp.getBoolean("ext_api_enabled", false) && hasExtApiKey();
    }

    /** 是否在 /api/v1/events 的 ORDER_CREATED 事件中附帶會眾明文 NTAG UID（預設關閉以保護隱私，僅於串接 SITCON 2027 大地遊戲時由管理員開啟）。 */
    public boolean extApiGameBridgeEnabled() {
        return sp.getBoolean("ext_api_game_bridge", false);
    }

    public void setExtApiGameBridgeEnabled(boolean enabled, String actor, String source) {
        sp.edit().putBoolean("ext_api_game_bridge", enabled).apply();
        if (!enabled) {
            synchronized (ephemeralBadgeLock) { ephemeralBadgeUids.clear(); }
        }
        audit(actor, source, "EXT_API_GAME_BRIDGE", enabled ? "開啟大地遊戲 NTAG UID 事件橋接" : "關閉大地遊戲 NTAG UID 事件橋接");
        notifyDataChanged(REV_SETTINGS);
    }

    /** 讀取短效記憶體中的會眾明文 NTAG UID（永不落盤 SQLite，關閉橋接或逾 10 分鐘即失效）。 */
    public String getEphemeralBadgeUid(long eventId) {
        if (!extApiGameBridgeEnabled() || eventId <= 0L) return "";
        long now = System.currentTimeMillis();
        synchronized (ephemeralBadgeLock) {
            pruneEphemeralBadgesLocked(now);
            EphemeralBadge eb = ephemeralBadgeUids.get(Long.valueOf(eventId));
            return eb != null ? eb.uid : "";
        }
    }

    private void pruneEphemeralBadgesLocked(long now) {
        java.util.Iterator<Map.Entry<Long, EphemeralBadge>> it = ephemeralBadgeUids.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue().createdAt > EPHEMERAL_BADGE_TTL_MS) it.remove();
        }
    }

    /** 在 checkoutLock 臨界區內原子執行外部 API 冪等寫入（持久化於 SQLite ext_idempotency，消除 TOCTOU 併發重複寫入與重啟遺失）。 */
    public String runExtIdempotentLocked(String rawScopeKey, String reqHash, ExtIdempAction action) throws Exception {
        String key = rawScopeKey == null ? "" : rawScopeKey.trim();
        if (key.length() > 120) key = key.substring(0, 120);
        synchronized (checkoutLock) {
            if (key.length() == 0) return action.execute();
            long now = System.currentTimeMillis();
            Db.ExtIdempRow existing = db.getExtIdempotency(key);
            if (existing != null && (now - existing.createdAt <= 24 * 60 * 60 * 1000L)) {
                if (!existing.reqHash.equals(reqHash)) {
                    throw new ApiConflictException("同一個 idempotencyKey / deliveryId 不可重複用於不同的請求內容", "IDEMPOTENCY_CONFLICT", null);
                }
                return new JSONObject(existing.respJson).put("deduplicated", true).toString();
            }
            String respJson = action.execute();
            db.putExtIdempotency(key, reqHash, respJson, now);
            db.pruneExtIdempotency(now - 24 * 60 * 60 * 1000L);
            return respJson;
        }
    }

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toHex(md.digest(data == null ? new byte[0] : data));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 失敗", e);
        }
    }

    public boolean extApiRequireHmac() {
        return sp.getBoolean("ext_api_require_hmac", true);
    }

    public void setExtApiRequireHmac(boolean requireHmac, String actor, String source) {
        sp.edit().putBoolean("ext_api_require_hmac", requireHmac).apply();
        audit(actor, source, "EXT_API_AUTH_MODE", requireHmac ? "強制 HMAC-SHA256 請求簽章" : "允許 HMAC 或 Bearer");
        notifyDataChanged(REV_SETTINGS);
    }

    public boolean hasExtApiKey() {
        return sp.getString("ext_api_key_hash", "").length() == 64
                && sp.getString("ext_api_key_salt", "").length() == 32;
    }

    public boolean hasExtHmacSecret() {
        return sp.getString("ext_api_key_enc", "").length() > 0;
    }

    public String extApiKeyPrefix() {
        return sp.getString("ext_api_key_prefix", "");
    }

    public void setExtApiEnabled(boolean enabled, String actor, String source) {
        if (enabled && !hasExtApiKey()) return;
        sp.edit().putBoolean("ext_api_enabled", enabled).apply();
        audit(actor, source, "EXT_API_TOGGLE", enabled ? "啟用外部整合 API" : "停用外部整合 API");
        notifyDataChanged(REV_SETTINGS);
    }

    /** 產生或輪替 256-bit 外部系統 API 金鑰（雜湊＋AndroidKeyStore 加密保存，明文僅於此時回傳一次）。 */
    public synchronized String rotateExtApiKey(String actor, String source) {
        String key = "sitcon_" + randomHex(32);
        byte[] salt = new byte[16];
        rng.nextBytes(salt);
        byte[] hash = hashApiKey(key, salt);
        String prefix = key.substring(0, 13) + "…";
        String encKey;
        byte[] keyRaw = null;
        try {
            keyRaw = key.getBytes("UTF-8");
            encKey = LocalTls.wrapSecret(ctx, sp, keyRaw, AAD_EXT_API_KEY);
        } catch (Exception e) {
            throw new IllegalStateException("無法安全加密儲存外部 API 金鑰", e);
        } finally {
            if (keyRaw != null) java.util.Arrays.fill(keyRaw, (byte) 0);
        }
        if (encKey == null || encKey.length() == 0) {
            throw new IllegalStateException("外部 API 金鑰加密結果為空");
        }
        sp.edit()
                .putString("ext_api_key_salt", toHex(salt))
                .putString("ext_api_key_hash", toHex(hash))
                .putString("ext_api_key_enc", encKey)
                .putString("ext_api_key_prefix", prefix)
                .putBoolean("ext_api_enabled", true)
                .apply();
        audit(actor, source, "EXT_API_KEY_ROTATE", "產生／輪替外部 API 金鑰（" + prefix + "）");
        notifyDataChanged(REV_SETTINGS);
        return key;
    }

    public synchronized void revokeExtApiKey(String actor, String source) {
        sp.edit()
                .putBoolean("ext_api_enabled", false)
                .remove("ext_api_key_salt")
                .remove("ext_api_key_hash")
                .remove("ext_api_key_enc")
                .remove("ext_api_key_prefix")
                .apply();
        audit(actor, source, "EXT_API_REVOKE", "停用並撤銷外部 API 金鑰");
        notifyDataChanged(REV_SETTINGS);
    }

    public boolean verifyExtApiKey(String candidate) {
        if (!extApiEnabled()) return false;
        if (candidate == null) return false;
        String c = candidate.trim();
        if (c.length() < 20 || c.length() > 160) return false;
        byte[] salt = fromHex(sp.getString("ext_api_key_salt", ""));
        byte[] expected = fromHex(sp.getString("ext_api_key_hash", ""));
        if (salt == null || expected == null || expected.length != 32) return false;
        try {
            byte[] actual = hashApiKey(c, salt);
            return MessageDigest.isEqual(expected, actual);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 驗證外部 API 的 HMAC-SHA256 請求簽章（金鑰永不經網路明文傳輸）。
     * 簽章原文：METHOD + "\n" + rawTarget + "\n" + tsStr + "\n" + nonce + "\n" + sha256Hex(body)
     */
    public boolean verifyExtHmacSignature(String method, String rawTarget, String tsStr, String nonce, byte[] body, String providedHex) {
        if (!extApiEnabled()) return false;
        if (providedHex == null) return false;
        String sigClean = providedHex.trim().toLowerCase(Locale.US);
        if (sigClean.length() != 64) return false;
        byte[] provided = fromHex(sigClean);
        if (provided == null || provided.length != 32) return false;
        String enc = sp.getString("ext_api_key_enc", "");
        if (enc.length() == 0) return false;
        byte[] keyBytes = LocalTls.unwrapSecret(ctx, sp, enc, AAD_EXT_API_KEY);
        if (keyBytes == null || keyBytes.length < 20) return false;
        try {
            if (!LocalTls.isV2Blob(enc)) {
                try {
                    sp.edit()
                            .putString("ext_api_key_enc", LocalTls.wrapSecret(ctx, sp, keyBytes, AAD_EXT_API_KEY))
                            .remove("vault_fb_aes_v1")
                            .apply();
                } catch (Exception ignored) {}
            }
            byte[] expected = computeExtHmacBytes(keyBytes, method, rawTarget, tsStr, nonce, body);
            return expected != null && MessageDigest.isEqual(expected, provided);
        } finally {
            java.util.Arrays.fill(keyBytes, (byte) 0);
        }
    }

    public static byte[] computeExtHmacBytes(byte[] keyBytes, String method, String rawTarget, String tsStr, String nonce, byte[] body) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] bodyHash = md.digest(body == null ? new byte[0] : body);
            String canonical = (method == null ? "" : method.toUpperCase(Locale.US))
                    + "\n" + (rawTarget == null ? "" : rawTarget)
                    + "\n" + (tsStr == null ? "" : tsStr)
                    + "\n" + (nonce == null ? "" : nonce)
                    + "\n" + toHex(bodyHash);
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(keyBytes, "HmacSHA256"));
            return mac.doFinal(canonical.getBytes("UTF-8"));
        } catch (Exception e) {
            return null;
        }
    }

    public static String computeExtHmacHex(byte[] keyBytes, String method, String rawTarget, String tsStr, String nonce, byte[] body) {
        byte[] b = computeExtHmacBytes(keyBytes, method, rawTarget, tsStr, nonce, body);
        return b == null ? "" : toHex(b);
    }

    private static byte[] hashApiKey(String key, byte[] salt) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(salt);
            md.update(key.getBytes("UTF-8"));
            byte[] out = md.digest();
            if (out == null || out.length != 32) throw new IllegalStateException("SHA-256 length error");
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("API 金鑰雜湊失敗", e);
        }
    }

    private static String normExtScope(String raw) {
        if (EXT_SCOPE_NONE.equals(raw) || EXT_SCOPE_READ.equals(raw) || EXT_SCOPE_RW.equals(raw)) return raw;
        return EXT_SCOPE_RW;
    }

    public String extInvScope() { return normExtScope(sp.getString("ext_api_scope_inv", EXT_SCOPE_RW)); }
    public String extCouponScope() { return normExtScope(sp.getString("ext_api_scope_cp", EXT_SCOPE_RW)); }

    public void setExtScopes(String invScope, String couponScope, String actor, String source) {
        String is = normExtScope(invScope);
        String cs = normExtScope(couponScope);
        sp.edit().putString("ext_api_scope_inv", is).putString("ext_api_scope_cp", cs).apply();
        audit(actor, source, "EXT_API_SCOPE", "庫存=" + is + "、折扣碼=" + cs);
        notifyDataChanged(REV_SETTINGS);
    }

    public boolean hasExtScope(String required) {
        if ("inventory:read".equals(required)) return !EXT_SCOPE_NONE.equals(extInvScope());
        if ("inventory:write".equals(required)) return EXT_SCOPE_RW.equals(extInvScope());
        if ("coupons:read".equals(required)) return !EXT_SCOPE_NONE.equals(extCouponScope());
        if ("coupons:write".equals(required)) return EXT_SCOPE_RW.equals(extCouponScope());
        return false;
    }

    public List<String> extScopeList() {
        List<String> out = new ArrayList<String>();
        if (hasExtScope("inventory:read")) out.add("inventory:read");
        if (hasExtScope("inventory:write")) out.add("inventory:write");
        if (hasExtScope("coupons:read")) out.add("coupons:read");
        if (hasExtScope("coupons:write")) out.add("coupons:write");
        return out;
    }

    public String extApiAllowlist() { return sp.getString("ext_api_allowlist", "").trim(); }

    public void setExtApiAllowlist(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.length() > 2048) s = s.substring(0, 2048);
        sp.edit().putString("ext_api_allowlist", s).apply();
        notifyDataChanged(REV_SETTINGS);
    }

    /** 驗證來源 IP 是否符合外部 API 白名單（支援精確 IPv4/IPv6 與 IPv4 CIDR 如 192.168.1.0/24；空白表示不限）。 */
    public boolean isExtApiIpAllowed(String clientIp) {
        return matchIpAllowlist(extApiAllowlist(), clientIp);
    }

    /** 位元組層級 IP / IPv4 / IPv6 / CIDR 白名單驗證（正規化 IPv4-mapped IPv6，拒絕 /0 萬用網段且絕不觸發 DNS 查詢）。 */
    public static boolean matchIpAllowlist(String rawAllowlist, String clientIp) {
        String raw = rawAllowlist == null ? "" : rawAllowlist.trim();
        if (raw.length() == 0) return true;
        byte[] ipBytes = parseIpLiteralBytes(clientIp);
        if (ipBytes == null) return false;
        for (String token : raw.split("[\\s,，;；]+")) {
            String rule = token.trim();
            if (rule.length() == 0) continue;
            int slash = rule.indexOf('/');
            if (slash < 0) {
                byte[] ruleBytes = parseIpLiteralBytes(rule);
                if (ruleBytes != null && java.util.Arrays.equals(ipBytes, ruleBytes)) return true;
            } else {
                byte[] netBytes = parseIpLiteralBytes(rule.substring(0, slash));
                if (netBytes == null || netBytes.length != ipBytes.length) continue;
                int maxBits = netBytes.length * 8;
                int prefixLen;
                try { prefixLen = Integer.parseInt(rule.substring(slash + 1).trim()); } catch (Exception e) { continue; }
                // 禁止 /0 全域萬用規則，避免誤填導致白名單完全失效
                if (prefixLen < 1 || prefixLen > maxBits) continue;
                if (matchCidrBytes(ipBytes, netBytes, prefixLen)) return true;
            }
        }
        return false;
    }

    private static boolean matchCidrBytes(byte[] ip, byte[] net, int prefixLen) {
        int fullBytes = prefixLen / 8;
        int remBits = prefixLen % 8;
        for (int i = 0; i < fullBytes; i++) {
            if (ip[i] != net[i]) return false;
        }
        if (remBits > 0) {
            int mask = (0xFF << (8 - remBits)) & 0xFF;
            if ((ip[fullBytes] & mask) != (net[fullBytes] & mask)) return false;
        }
        return true;
    }

    private static byte[] parseIpLiteralBytes(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        int pct = s.indexOf('%');
        if (pct >= 0) s = s.substring(0, pct);
        if (s.startsWith("[") && s.endsWith("]") && s.length() > 2) s = s.substring(1, s.length() - 1);
        if (s.length() == 0 || s.length() > 45) return null;
        // 僅接受純數字 IPv4 或含冒號的純 hex IPv6 字面值，嚴禁任何主機名稱以避免阻塞式 DNS 查詢
        boolean isIpv4 = s.matches("[0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+");
        boolean isIpv6 = !isIpv4 && s.indexOf(':') >= 0 && s.matches("[0-9a-fA-F:.]+");
        if (!isIpv4 && !isIpv6) return null;
        try {
            byte[] b = InetAddress.getByName(s).getAddress();
            if (b != null && b.length == 16) {
                boolean v4Mapped = true;
                for (int i = 0; i < 10; i++) if (b[i] != 0) { v4Mapped = false; break; }
                if (v4Mapped && b[10] == (byte) 0xFF && b[11] == (byte) 0xFF) {
                    return new byte[]{b[12], b[13], b[14], b[15]};
                }
            }
            return b;
        } catch (Exception e) {
            return null;
        }
    }

    private static String clipStr(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max);
    }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    public static String validateSafeField(String raw, String fieldLabel, int maxLen) {
        String s = raw == null ? "" : raw.trim();
        if (s.length() == 0) throw new IllegalArgumentException(fieldLabel + "不可為空");
        if (s.length() > maxLen) throw new IllegalArgumentException(fieldLabel + "長度超過上限（" + maxLen + " 字）");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ',' || c == '，' || c == '\n' || c == '\r' || c == '[' || c == ']' || c == '［' || c == '］' || c < 0x20) {
                throw new IllegalArgumentException(fieldLabel + "包含不允許的控制或分隔字元");
            }
        }
        return s;
    }

    private static String serializeCatalog(List<Category> cats) {
        StringBuilder sb = new StringBuilder();
        for (int ci = 0; ci < cats.size(); ci++) {
            Category c = cats.get(ci);
            if (ci > 0) sb.append("\n\n");
            sb.append('[').append(c.name).append(']');
            for (Db.Line it : c.items) {
                sb.append('\n').append(it.name).append(',').append(it.price);
                boolean hasSku = it.sku != null && it.sku.length() > 0;
                if (hasSku) {
                    sb.append(',').append(it.stockLimit >= 0 ? String.valueOf(it.stockLimit) : "")
                            .append(',').append(it.perBadgeLimit > 0 ? String.valueOf(it.perBadgeLimit) : "")
                            .append(',').append(it.sku);
                } else if (it.perBadgeLimit > 0) {
                    sb.append(',').append(it.stockLimit >= 0 ? String.valueOf(it.stockLimit) : "")
                            .append(',').append(it.perBadgeLimit);
                } else if (it.stockLimit >= 0) {
                    sb.append(',').append(it.stockLimit);
                }
            }
        }
        return sb.toString();
    }

    private static String serializeCoupons(List<Coupon> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            Coupon c = list.get(i);
            if (i > 0) sb.append('\n');
            sb.append(c.code).append(',').append(c.value).append(c.isPercent ? "%" : "");
            if (c.label.length() > 0 || c.maxUses > 0) {
                sb.append(',').append(c.label);
                if (c.maxUses > 0) sb.append(',').append(c.maxUses);
            }
        }
        return sb.toString();
    }

    /** 批次庫存調整第一階段原子驗證：去重、樂觀鎖、單筆上限 1,000,000，全部通過才回傳預計新上限列表。 */
    static List<Integer> validateAndPlanAdjustBatch(List<Db.Line> resolvedTargets, List<StockAdjustment> adjs,
                                                    Map<String, Integer> soldMap) throws ApiConflictException {
        if (resolvedTargets == null || adjs == null || resolvedTargets.size() != adjs.size()) {
            throw new IllegalArgumentException("批次調整目標與明細數量不一致");
        }
        Set<Db.Line> seenTargets = Collections.newSetFromMap(new java.util.IdentityHashMap<Db.Line, Boolean>());
        List<Integer> nextLimits = new ArrayList<Integer>(resolvedTargets.size());
        for (int i = 0; i < resolvedTargets.size(); i++) {
            Db.Line target = resolvedTargets.get(i);
            StockAdjustment adj = adjs.get(i);
            if (target == null) throw new IllegalArgumentException("找不到商品");
            if (!seenTargets.add(target)) {
                throw new IllegalArgumentException("同一批次不可重複調整相同商品：" + target.name);
            }
            int sold = soldForItem(soldMap, target);
            int curRem = target.stockLimit < 0 ? -1 : Math.max(0, target.stockLimit - sold);
            if (adj.expectedRemaining != null && curRem != adj.expectedRemaining.intValue()) {
                throw new ApiConflictException(
                        target.name + " 剩餘庫存已異動（預期 " + adj.expectedRemaining + "，目前為 " + curRem + "），請重新查詢後再試",
                        "CONFLICT_STOCK_MISMATCH", target);
            }
            if (adj.expectedStockLimit != null && target.stockLimit != adj.expectedStockLimit.intValue()) {
                throw new ApiConflictException(
                        target.name + " 庫存上限已異動（預期 " + adj.expectedStockLimit + "，目前為 " + target.stockLimit + "），請重新查詢後再試",
                        "CONFLICT_STOCK_MISMATCH", target);
            }
            int nextLimit = (target.stockLimit < 0) ? Math.max(sold, sold + adj.delta) : Math.max(sold, target.stockLimit + adj.delta);
            if (nextLimit > 1000000) {
                throw new IllegalArgumentException(target.name + " 調整後庫存上限不可超過 1,000,000");
            }
            nextLimits.add(Integer.valueOf(nextLimit));
        }
        return nextLimits;
    }

    /** 外部 API 批次增量調整庫存（支援樂觀鎖 expectedRemaining / expectedStockLimit，全數驗證通過才套用）。 */
    public List<Db.Line> extAdjustInventoryBatch(List<StockAdjustment> adjs, String reason, String source) throws Exception {
        if (adjs == null || adjs.isEmpty()) throw new IllegalArgumentException("請提供至少一筆調整項目");
        if (adjs.size() > 100) throw new IllegalArgumentException("單次調整上限 100 筆");

        synchronized (checkoutLock) {
            List<Category> cats = loadCatalog();
            Map<String, Integer> soldMap = soldCountsCached();
            List<Db.Line> targets = new ArrayList<Db.Line>();
            StringBuilder detail = new StringBuilder();

            // 第一階段：解析並驗證所有項目、去重與樂觀鎖，確保發生 409/400 時不會產生部分寫入
            for (StockAdjustment adj : adjs) {
                String skuWant = Db.sanitizeSku(adj.sku);
                String nm = (adj.name != null && adj.name.trim().length() > 0) ? validateSafeField(adj.name, "商品名稱", 80) : "";
                if (skuWant.length() == 0 && nm.length() == 0) {
                    throw new IllegalArgumentException("請提供商品名稱（name）或固定代碼（sku）");
                }
                String label = nm.length() > 0 ? nm : skuWant;
                if (adj.delta == 0 || Math.abs(adj.delta) > 9999) {
                    throw new IllegalArgumentException(label + " delta 須為非零且 ±9999 以內");
                }
                Db.Line target = null;
                if (skuWant.length() > 0) {
                    for (Category c : cats) {
                        for (Db.Line it : c.items) {
                            if (skuWant.equals(it.sku)) { target = it; break; }
                        }
                        if (target != null) break;
                    }
                }
                if (target == null && nm.length() > 0) {
                    for (Category c : cats) {
                        if (adj.cat.length() > 0 && !c.name.equals(adj.cat)) continue;
                        for (Db.Line it : c.items) {
                            if (it.name.equals(nm)) { target = it; break; }
                        }
                        if (target != null) break;
                    }
                }
                if (target == null) throw new IllegalArgumentException("找不到商品：" + label);
                targets.add(target);
            }
            List<Integer> nextLimits = validateAndPlanAdjustBatch(targets, adjs, soldMap);

            // 第二階段：套用更新
            for (int i = 0; i < targets.size(); i++) {
                Db.Line target = targets.get(i);
                StockAdjustment adj = adjs.get(i);
                target.stockLimit = nextLimits.get(i).intValue();
                if (detail.length() > 0) detail.append("、");
                detail.append(target.name).append(adj.delta > 0 ? "+" : "").append(adj.delta);
            }
            sp.edit().putString("catalog", serializeCatalog(cats)).apply();
            String rsn = reason == null ? "" : reason.trim();
            String fullDetail = detail.toString() + (rsn.length() > 0 ? ("（" + rsn + "）") : "");
            audit("EXT_API", source, "EXT_INVENTORY_WRITE", fullDetail);
            emitSimpleSyncEvent("INVENTORY_CHANGED", "inventory", source, fullDetail);
            notifyDataChanged(REV_CATALOG);
            return targets;
        }
    }

    /** 外部 API 設定單一商品價格／絕對庫存／絕對剩餘數／每人限領，或新增商品。 */
    public Db.Line extUpsertInventoryItem(String catRaw, String nameRaw, Integer priceOpt,
                                          Integer stockLimitOpt, Integer remainingOpt,
                                          boolean setUnlimited, boolean createIfMissing, String source) throws Exception {
        return extUpsertInventoryItem(catRaw, nameRaw, priceOpt, stockLimitOpt, remainingOpt,
                setUnlimited, createIfMissing, null, null, null, source);
    }

    public Db.Line extUpsertInventoryItem(String catRaw, String nameRaw, Integer priceOpt,
                                          Integer stockLimitOpt, Integer remainingOpt,
                                          boolean setUnlimited, boolean createIfMissing,
                                          Integer perBadgeLimitOpt, Integer expectedRemainingOpt,
                                          Integer expectedStockLimitOpt, String source) throws Exception {
        return extUpsertInventoryItem(catRaw, nameRaw, null, priceOpt, stockLimitOpt, remainingOpt,
                setUnlimited, createIfMissing, perBadgeLimitOpt, expectedRemainingOpt, expectedStockLimitOpt, source);
    }

    public Db.Line extUpsertInventoryItem(String catRaw, String nameRaw, String skuRaw, Integer priceOpt,
                                          Integer stockLimitOpt, Integer remainingOpt,
                                          boolean setUnlimited, boolean createIfMissing,
                                          Integer perBadgeLimitOpt, Integer expectedRemainingOpt,
                                          Integer expectedStockLimitOpt, String source) throws Exception {
        String skuWant = skuRaw != null ? Db.sanitizeSku(skuRaw) : "";
        String nm = (nameRaw != null && nameRaw.trim().length() > 0) ? validateSafeField(nameRaw, "商品名稱", 80) : "";
        if (skuWant.length() == 0 && nm.length() == 0) {
            throw new IllegalArgumentException("請提供商品名稱（name）或固定代碼（sku）");
        }
        String catWant = (catRaw != null && catRaw.trim().length() > 0) ? validateSafeField(catRaw, "分類名稱", 40) : "";
        if (perBadgeLimitOpt != null && (perBadgeLimitOpt.intValue() < 0 || perBadgeLimitOpt.intValue() > 99)) {
            throw new IllegalArgumentException("perBadgeLimit 須為 0..99");
        }

        synchronized (checkoutLock) {
            List<Category> cats = loadCatalog();
            Map<String, Integer> soldMap = soldCountsCached();
            Db.Line target = null;
            Category targetCat = null;
            if (skuWant.length() > 0) {
                for (Category c : cats) {
                    for (Db.Line it : c.items) {
                        if (skuWant.equals(it.sku)) { target = it; targetCat = c; break; }
                    }
                    if (target != null) break;
                }
            }
            if (target == null && nm.length() > 0) {
                for (Category c : cats) {
                    if (catWant.length() > 0 && !c.name.equals(catWant)) continue;
                    for (Db.Line it : c.items) {
                        if (it.name.equals(nm)) { target = it; targetCat = c; break; }
                    }
                    if (target != null) break;
                }
            }
            if (target == null) {
                if (!createIfMissing) throw new IllegalArgumentException("找不到商品：" + (nm.length() > 0 ? nm : skuWant));
                if (nm.length() == 0) throw new IllegalArgumentException("新增商品時必須提供 name");
                if (priceOpt == null) throw new IllegalArgumentException("新增商品時必須提供 price");
                int p = priceOpt.intValue();
                if (p < 0 || p > MAX_ITEM_PRICE) throw new IllegalArgumentException("單價超出範圍（0.." + MAX_ITEM_PRICE + "）");
                String useCat = catWant.length() > 0 ? catWant : "紀念品";
                for (Category c : cats) if (c.name.equals(useCat)) { targetCat = c; break; }
                if (targetCat == null) {
                    targetCat = new Category();
                    targetCat.name = useCat;
                    cats.add(targetCat);
                }
                target = new Db.Line(targetCat.name, nm, p, 0, -1, 0, skuWant);
                targetCat.items.add(target);
            } else {
                int sold0 = soldForItem(soldMap, target);
                int curRem = target.stockLimit < 0 ? -1 : Math.max(0, target.stockLimit - sold0);
                if (expectedRemainingOpt != null && curRem != expectedRemainingOpt.intValue()) {
                    throw new ApiConflictException(
                            target.name + " 剩餘庫存已異動（預期 " + expectedRemainingOpt + "，目前為 " + curRem + "），請重新查詢後再試",
                            "CONFLICT_STOCK_MISMATCH", target);
                }
                if (expectedStockLimitOpt != null && target.stockLimit != expectedStockLimitOpt.intValue()) {
                    throw new ApiConflictException(
                            target.name + " 庫存上限已異動（預期 " + expectedStockLimitOpt + "，目前為 " + target.stockLimit + "），請重新查詢後再試",
                            "CONFLICT_STOCK_MISMATCH", target);
                }
                if (nm.length() > 0) target.name = nm;
                if (skuWant.length() > 0) target.sku = skuWant;
                if (priceOpt != null) {
                    int p = priceOpt.intValue();
                    if (p < 0 || p > MAX_ITEM_PRICE) throw new IllegalArgumentException("單價超出範圍（0.." + MAX_ITEM_PRICE + "）");
                    target.price = p;
                }
            }

            int sold = soldForItem(soldMap, target);
            if (setUnlimited) {
                target.stockLimit = -1;
            } else if (remainingOpt != null) {
                int wantRem = remainingOpt.intValue();
                if (wantRem < 0 || wantRem > 1000000) throw new IllegalArgumentException("remaining 須為 0..1000000");
                target.stockLimit = sold + wantRem;
            } else if (stockLimitOpt != null) {
                int lim = stockLimitOpt.intValue();
                if (lim < -1 || lim > 1000000) throw new IllegalArgumentException("stockLimit 無效");
                target.stockLimit = lim < 0 ? -1 : Math.max(sold, lim);
            }
            if (perBadgeLimitOpt != null) {
                target.perBadgeLimit = perBadgeLimitOpt.intValue();
            }

            sp.edit().putString("catalog", serializeCatalog(cats)).apply();
            String msg = target.name + " $" + target.price + (target.stockLimit >= 0 ? (" 總量=" + target.stockLimit) : " 不限庫存")
                    + (target.perBadgeLimit > 0 ? (" 限領=" + target.perBadgeLimit) : "");
            audit("EXT_API", source, "EXT_INVENTORY_WRITE", msg);
            emitSimpleSyncEvent("INVENTORY_CHANGED", "inventory", source, msg);
            notifyDataChanged(REV_CATALOG);
            return target;
        }
    }

    /** 外部 API 完整同步商品目錄（取代現有目錄文字，保留既售數量紀錄）。 */
    public int extReplaceCatalog(List<Category> newCats, String source) throws Exception {
        if (newCats == null || newCats.isEmpty()) throw new IllegalArgumentException("商品目錄不可為空");
        int totalItems = 0;
        Set<String> seenSkus = new HashSet<String>();
        List<Category> cleanCats = new ArrayList<Category>();
        for (Category c : newCats) {
            if (c == null || c.items == null || c.items.isEmpty()) continue;
            Category cc = new Category();
            cc.name = validateSafeField(c.name, "分類名稱", 40);
            for (Db.Line it : c.items) {
                if (it == null) continue;
                String nm = validateSafeField(it.name, "商品名稱", 80);
                if (it.price < 0 || it.price > MAX_ITEM_PRICE) throw new IllegalArgumentException(nm + " 單價超出範圍");
                if (it.stockLimit < -1 || it.stockLimit > 1000000) throw new IllegalArgumentException(nm + " 庫存上限無效");
                if (it.perBadgeLimit < 0 || it.perBadgeLimit > 99) throw new IllegalArgumentException(nm + " 每人限領上限須為 0..99");
                String sku = Db.sanitizeSku(it.sku);
                if (sku.length() > 0 && !seenSkus.add(sku)) throw new IllegalArgumentException("商品目錄存在重複 SKU：" + sku);
                cc.items.add(new Db.Line(cc.name, nm, it.price, 0, it.stockLimit, it.perBadgeLimit, sku));
                totalItems++;
                if (totalItems > 200) throw new IllegalArgumentException("商品數量上限 200 項");
            }
            if (!cc.items.isEmpty()) cleanCats.add(cc);
        }
        if (totalItems == 0) throw new IllegalArgumentException("商品目錄不可為空");
        synchronized (checkoutLock) {
            sp.edit().putString("catalog", serializeCatalog(cleanCats)).apply();
            String msg = "完整同步目錄：" + cleanCats.size() + " 分類、" + totalItems + " 項商品";
            audit("EXT_API", source, "EXT_INVENTORY_WRITE", msg);
            emitSimpleSyncEvent("INVENTORY_CHANGED", "inventory", source, msg);
            notifyDataChanged(REV_CATALOG);
            return totalItems;
        }
    }

    /** 外部 API 新增或更新單組／多組折扣碼（冪等 Upsert）。 */
    public List<Coupon> extUpsertCoupons(List<Coupon> incoming, String source) throws Exception {
        if (incoming == null || incoming.isEmpty()) throw new IllegalArgumentException("請提供至少一組折扣碼");
        if (incoming.size() > 200) throw new IllegalArgumentException("單次上限 200 組折扣碼");

        List<Coupon> validated = new ArrayList<Coupon>();
        for (Coupon raw : incoming) {
            if (raw == null) continue;
            String code = raw.code == null ? "" : raw.code.trim().toUpperCase(Locale.US);
            if (!code.matches("[A-Z0-9_-]{1,32}")) {
                throw new IllegalArgumentException("折扣碼僅支援 1~32 字英數、- 與 _：" + code);
            }
            if (raw.isPercent && (raw.value <= 0 || raw.value > 100)) {
                throw new IllegalArgumentException(code + " 百分比折抵須為 1..100");
            }
            if (!raw.isPercent && (raw.value < 0 || raw.value > MAX_ITEM_PRICE)) {
                throw new IllegalArgumentException(code + " 固定折抵超出範圍");
            }
            if (raw.maxUses < 0 || raw.maxUses > 1000000) {
                throw new IllegalArgumentException(code + " 使用上限無效");
            }
            String lbl = raw.label == null ? "" : raw.label.trim();
            if (lbl.length() > 0) lbl = validateSafeField(lbl, "折扣說明", 60);
            Coupon clean = new Coupon();
            clean.code = code;
            clean.isPercent = raw.isPercent;
            clean.value = raw.value;
            clean.label = lbl;
            clean.maxUses = raw.maxUses;
            validated.add(clean);
        }
        if (validated.isEmpty()) throw new IllegalArgumentException("無有效折扣碼");

        synchronized (checkoutLock) {
            LinkedHashMap<String, Coupon> map = new LinkedHashMap<String, Coupon>();
            for (Coupon existing : loadCoupons()) map.put(existing.code, existing);
            StringBuilder codes = new StringBuilder();
            for (Coupon c : validated) {
                map.put(c.code, c);
                if (codes.length() > 0) codes.append(',');
                codes.append(c.code);
            }
            if (map.size() > MAX_COUPONS) throw new IllegalArgumentException("系統折扣碼總數上限 " + MAX_COUPONS + " 組");
            List<Coupon> finalList = new ArrayList<Coupon>(map.values());
            sp.edit().putString("coupons", serializeCoupons(finalList)).apply();
            String msg = "更新折扣碼：" + codes;
            audit("EXT_API", source, "EXT_COUPON_WRITE", msg);
            emitSimpleSyncEvent("COUPONS_CHANGED", "coupons", source, msg);
            notifyDataChanged(REV_COUPONS);
            return validated;
        }
    }

    /** 外部 API 刪除指定折扣碼。 */
    public boolean extDeleteCoupon(String rawCode, String source) throws Exception {
        String code = rawCode == null ? "" : rawCode.trim().toUpperCase(Locale.US);
        if (!code.matches("[A-Z0-9_-]{1,32}")) throw new IllegalArgumentException("無效的折扣碼格式");
        synchronized (checkoutLock) {
            List<Coupon> list = loadCoupons();
            boolean removed = false;
            java.util.Iterator<Coupon> it = list.iterator();
            while (it.hasNext()) {
                if (it.next().code.equals(code)) { it.remove(); removed = true; }
            }
            if (!removed) return false;
            sp.edit().putString("coupons", serializeCoupons(list)).apply();
            String msg = "刪除折扣碼：" + code;
            audit("EXT_API", source, "EXT_COUPON_WRITE", msg);
            emitSimpleSyncEvent("COUPONS_CHANGED", "coupons", source, msg);
            notifyDataChanged(REV_COUPONS);
            return true;
        }
    }

    public void emitOrderVoidedEvent(Db.Order o) {
        emitOrderEvent("ORDER_VOIDED", o, "");
        notifyDataChanged(REV_ORDERS | REV_CATALOG | REV_COUPONS);
    }

    public void emitConfigChangedEvents(boolean invChanged, boolean cpChanged, String source) {
        if (invChanged) emitSimpleSyncEvent("INVENTORY_CHANGED", "inventory", source, "目錄與庫存更新");
        if (cpChanged) emitSimpleSyncEvent("COUPONS_CHANGED", "coupons", source, "折扣碼設定更新");
        int flags = REV_SETTINGS;
        if (invChanged) flags |= REV_CATALOG;
        if (cpChanged) flags |= REV_COUPONS;
        notifyDataChanged(flags);
    }

    private void emitOrderEvent(String type, Db.Order o, String plainBadgeUid) {
        if (o == null) return;
        try {
            JSONArray items = new JSONArray();
            int sign = "ORDER_VOIDED".equals(type) ? 1 : -1;
            for (Db.Line l : o.lines) {
                items.put(new JSONObject()
                        .put("cat", l.cat)
                        .put("name", l.name)
                        .put("qty", l.qty)
                        .put("stockDelta", sign * l.qty));
            }
            boolean hasBadge = o.badgeHash != null && o.badgeHash.length() > 0;
            JSONObject p = new JSONObject()
                    .put("orderNo", o.no)
                    .put("deliveryId", "pos-" + o.no)
                    .put("ts", o.ts)
                    .put("total", o.total)
                    .put("couponCode", o.couponCode == null ? "" : o.couponCode)
                    .put("discount", o.discount)
                    .put("hasBadge", hasBadge)
                    .put("items", items);
            if (hasBadge) {
                p.put("badgeHash", o.badgeHash);
            }
            // 明文 NTAG UID 絕不落盤 SQLite，僅於橋接開啟時暫存於短效記憶體環形緩衝區（TTL 10 分鐘）
            long evId = db.addSyncEvent(type, "both", p.toString());
            if (evId > 0L && hasBadge && "ORDER_CREATED".equals(type) && extApiGameBridgeEnabled()
                    && plainBadgeUid != null && plainBadgeUid.length() == 14) {
                long now = System.currentTimeMillis();
                synchronized (ephemeralBadgeLock) {
                    pruneEphemeralBadgesLocked(now);
                    if (ephemeralBadgeUids.size() >= 512) {
                        java.util.Iterator<Long> first = ephemeralBadgeUids.keySet().iterator();
                        if (first.hasNext()) { first.next(); first.remove(); }
                    }
                    ephemeralBadgeUids.put(Long.valueOf(evId), new EphemeralBadge(plainBadgeUid, now));
                }
            }
        } catch (Exception ignored) {}
    }

    private void emitSimpleSyncEvent(String type, String scope, String source, String detail) {
        try {
            JSONObject p = new JSONObject()
                    .put("source", source == null ? "" : source)
                    .put("detail", detail == null ? "" : detail);
            db.addSyncEvent(type, scope, p.toString());
        } catch (Exception ignored) {}
    }

    public static String[] splitCsv(String line) {
        List<String> out = new ArrayList<String>();
        StringBuilder cur = new StringBuilder();
        boolean q = false;
        char sep = line.indexOf('\t') >= 0 && line.indexOf(',') < 0 ? '\t' : ',';
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (q) {
                if (ch == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') { cur.append('"'); i++; }
                    else q = false;
                } else cur.append(ch);
            } else if (ch == '"') q = true;
            else if (ch == sep) { out.add(cur.toString()); cur.setLength(0); }
            else cur.append(ch);
        }
        out.add(cur.toString());
        return out.toArray(new String[0]);
    }

    /** CSV 轉義並防範試算表公式注入（DDE / Formula Injection）。 */
    public static String csv(String s) {
        if (s == null || s.length() == 0) return "";
        String out = s;
        char first = out.charAt(0);
        String trimmed = out.trim();
        char trimFirst = trimmed.length() > 0 ? trimmed.charAt(0) : 0;
        if (isFormulaTrigger(first) || isFormulaTrigger(trimFirst)) {
            out = "'" + out;
        }
        if (out.contains(",") || out.contains("\"") || out.contains("\n") || out.contains("\r")) {
            return "\"" + out.replace("\"", "\"\"") + "\"";
        }
        return out;
    }

    private static boolean isFormulaTrigger(char ch) {
        return ch == '=' || ch == '+' || ch == '-' || ch == '@' || ch == '\t' || ch == '\r';
    }

    public static int toInt(String s) {
        try { return Integer.parseInt(s.trim().replace(",", "")); } catch (Exception e) { return 0; }
    }
}
