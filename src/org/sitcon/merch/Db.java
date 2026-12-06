package org.sitcon.merch;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** SITCON 2027 紀念品攤位 SQLite 資料庫：訂單、品項、工作人員（支援選用 NFC 卡片綁定）。 */
public class Db extends SQLiteOpenHelper {

    public static final String ROLE_ADMIN = "admin";
    public static final String ROLE_CASHIER = "cashier";

    public static String normalizeRole(String raw, String fallback) {
        if (raw != null) {
            String s = raw.trim().toLowerCase(Locale.US);
            if ("admin".equals(s) || "管理員".equals(s) || "組長".equals(s) || "總召".equals(s) || "副召".equals(s)) {
                return ROLE_ADMIN;
            }
            if ("cashier".equals(s) || "收銀員".equals(s) || "booth".equals(s) || "staff".equals(s) || "工讀生".equals(s) || "工作人員".equals(s)) {
                return ROLE_CASHIER;
            }
        }
        return ROLE_ADMIN.equalsIgnoreCase(fallback) ? ROLE_ADMIN : ROLE_CASHIER;
    }

    public static String sanitizeSku(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        String up = raw.trim().toUpperCase(Locale.US);
        for (int i = 0; i < up.length() && sb.length() < 32; i++) {
            char ch = up.charAt(i);
            if ((ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || ch == '_' || ch == '-') {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    public static class Line {
        public String cat;
        public String name;
        public String sku = "";         // 選填固定商品代碼（例：T27-M），改名不影響庫存與報表歸戶
        public int price;
        public int qty;
        public int stockLimit = -1;     // -1 = 不限庫存（僅於商品目錄使用）
        public int perBadgeLimit = 0;   // 0 = 不限每人領取數；>0 = 每張 NTAG 名牌限領／限購數量

        public Line(String c, String n, int p, int q) {
            this(c, n, p, q, -1, 0, "");
        }

        public Line(String c, String n, int p, int q, int stock) {
            this(c, n, p, q, stock, 0, "");
        }

        public Line(String c, String n, int p, int q, int stock, int perBadge) {
            this(c, n, p, q, stock, perBadge, "");
        }

        public Line(String c, String n, int p, int q, int stock, int perBadge, String skuRaw) {
            cat = c == null ? "" : c;
            name = n;
            price = p;
            qty = q;
            stockLimit = stock;
            perBadgeLimit = Math.max(0, perBadge);
            sku = sanitizeSku(skuRaw);
        }

        public int amount() { return price * qty; }
        public String legacyKey() { return cat + "\u0001" + name; }
        public String key() { return (sku != null && sku.length() > 0) ? ("sku:" + sku) : legacyKey(); }
    }

    public static class Order {
        public long id;
        public String no = "";
        public long ts;
        public String method = "現金";
        public String cashier = "";
        public String note = "";
        public String couponCode = "";
        public int subtotal;
        public int discount;
        public int total;
        public int paid;
        public int changeAmt;
        public List<Line> lines = new ArrayList<Line>();
        public boolean voided;
        public String voidReason = "";
        public String voidBy = "";
        public long voidAt;
        public String badgeHash = "";      // 去識別化會眾 NTAG 名牌雜湊（h1:...），永不存明文 UID
        public String clientOrderId = "";  // 持久化防重複結帳冪等鍵（App 重啟不遺失）
        public String shift = "";          // 班別（例：早班／午班／晚班）
        public String terminal = "";       // 收銀台名稱（例：NB55-主機／網頁-A台）
        public String transferAccount = ""; // 轉帳帳戶／後五碼（付款方式為「轉帳」時記錄）
    }

    public static class Staff {
        public String sid;
        public String name;
        public String card;
        public String role = ROLE_CASHIER;

        public boolean isAdmin() { return ROLE_ADMIN.equalsIgnoreCase(role); }
    }

    public static class ExtIdempRow {
        public String scopeKey = "";
        public String reqHash = "";
        public String respJson = "";
        public long createdAt;
    }

    public static class AuditEntry {
        public long id;
        public long ts;
        public String actor = "";
        public String source = "";
        public String action = "";
        public String detail = "";
    }

    public static class SyncEvent {
        public long id;
        public long ts;
        public String type = "";
        public String scope = "";
        public String payloadJson = "{}";
    }

    public static class OrderStats {
        public int count;
        public int total;
        public int cash;
    }

    public Db(Context c) { super(c, "sitcon_merch.db", null, 8); }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE merch_order (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "no TEXT UNIQUE, ts INTEGER, method TEXT, cashier TEXT, note TEXT, coupon_code TEXT, " +
                "subtotal INTEGER, discount INTEGER, total INTEGER, paid INTEGER, change_amt INTEGER, " +
                "lines TEXT, voided INTEGER DEFAULT 0, void_reason TEXT, " +
                "void_by TEXT DEFAULT '', void_at INTEGER DEFAULT 0, badge_hash TEXT DEFAULT '', " +
                "client_order_id TEXT DEFAULT '', shift TEXT DEFAULT '', terminal TEXT DEFAULT '', " +
                "transfer_account TEXT DEFAULT '')");
        db.execSQL("CREATE INDEX merch_order_vts ON merch_order(voided, ts)");
        db.execSQL("CREATE INDEX merch_order_badge ON merch_order(badge_hash, voided)");
        db.execSQL("CREATE UNIQUE INDEX merch_order_idemp ON merch_order(client_order_id) WHERE client_order_id<>''");
        db.execSQL("CREATE INDEX merch_order_shift_term ON merch_order(shift, terminal, ts)");
        db.execSQL("CREATE TABLE staff (sid TEXT PRIMARY KEY, name TEXT, card TEXT, role TEXT DEFAULT 'cashier')");
        db.execSQL("CREATE INDEX staff_card ON staff(card)");
        db.execSQL("CREATE TABLE audit_log (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "ts INTEGER, actor TEXT, source TEXT, action TEXT, detail TEXT)");
        db.execSQL("CREATE INDEX audit_ts ON audit_log(ts)");
        db.execSQL("CREATE TABLE security_log (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "ts INTEGER, actor TEXT, source TEXT, action TEXT, detail TEXT)");
        db.execSQL("CREATE INDEX security_ts ON security_log(ts)");
        db.execSQL("CREATE TABLE sync_event (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "ts INTEGER, type TEXT, scope TEXT, payload TEXT)");
        db.execSQL("CREATE INDEX sync_event_ts ON sync_event(ts)");
        db.execSQL("CREATE TABLE ext_idempotency (" +
                "scope_key TEXT PRIMARY KEY, req_hash TEXT NOT NULL, resp_json TEXT NOT NULL, created_at INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX ext_idemp_ts ON ext_idempotency(created_at)");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int o, int n) {
        if (o < 2) {
            try { db.execSQL("ALTER TABLE merch_order ADD COLUMN void_by TEXT DEFAULT ''"); } catch (Exception ignored) {}
            try { db.execSQL("ALTER TABLE merch_order ADD COLUMN void_at INTEGER DEFAULT 0"); } catch (Exception ignored) {}
            db.execSQL("CREATE TABLE IF NOT EXISTS audit_log (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "ts INTEGER, actor TEXT, source TEXT, action TEXT, detail TEXT)");
            db.execSQL("CREATE INDEX IF NOT EXISTS audit_ts ON audit_log(ts)");
        }
        if (o < 3) {
            db.execSQL("CREATE TABLE IF NOT EXISTS sync_event (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "ts INTEGER, type TEXT, scope TEXT, payload TEXT)");
            db.execSQL("CREATE INDEX IF NOT EXISTS sync_event_ts ON sync_event(ts)");
        }
        if (o < 4) {
            db.execSQL("CREATE TABLE IF NOT EXISTS security_log (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "ts INTEGER, actor TEXT, source TEXT, action TEXT, detail TEXT)");
            db.execSQL("CREATE INDEX IF NOT EXISTS security_ts ON security_log(ts)");
            db.execSQL("CREATE INDEX IF NOT EXISTS merch_order_vts ON merch_order(voided, ts)");
        }
        if (o < 5) {
            try { db.execSQL("ALTER TABLE staff ADD COLUMN role TEXT DEFAULT 'admin'"); } catch (Exception ignored) {}
            try { db.execSQL("ALTER TABLE merch_order ADD COLUMN badge_hash TEXT DEFAULT ''"); } catch (Exception ignored) {}
            db.execSQL("CREATE INDEX IF NOT EXISTS merch_order_badge ON merch_order(badge_hash, voided)");
        }
        if (o < 6) {
            try { db.execSQL("ALTER TABLE merch_order ADD COLUMN client_order_id TEXT DEFAULT ''"); } catch (Exception ignored) {}
            try { db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS merch_order_idemp ON merch_order(client_order_id) WHERE client_order_id<>''"); } catch (Exception ignored) {}
        }
        if (o < 7) {
            try { db.execSQL("ALTER TABLE merch_order ADD COLUMN shift TEXT DEFAULT ''"); } catch (Exception ignored) {}
            try { db.execSQL("ALTER TABLE merch_order ADD COLUMN terminal TEXT DEFAULT ''"); } catch (Exception ignored) {}
            try { db.execSQL("ALTER TABLE merch_order ADD COLUMN transfer_account TEXT DEFAULT ''"); } catch (Exception ignored) {}
            try { db.execSQL("CREATE INDEX IF NOT EXISTS merch_order_shift_term ON merch_order(shift, terminal, ts)"); } catch (Exception ignored) {}
        }
        if (o < 8) {
            db.execSQL("CREATE TABLE IF NOT EXISTS ext_idempotency (" +
                    "scope_key TEXT PRIMARY KEY, req_hash TEXT NOT NULL, resp_json TEXT NOT NULL, created_at INTEGER NOT NULL)");
            db.execSQL("CREATE INDEX IF NOT EXISTS ext_idemp_ts ON ext_idempotency(created_at)");
        }
    }

    // ---------- 外部 API 持久化冪等表（重啟不遺失） ----------

    public ExtIdempRow getExtIdempotency(String scopeKey) {
        if (scopeKey == null || scopeKey.length() == 0) return null;
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT scope_key, req_hash, resp_json, created_at FROM ext_idempotency WHERE scope_key=?",
                new String[]{scopeKey});
        try {
            if (!c.moveToFirst()) return null;
            ExtIdempRow r = new ExtIdempRow();
            r.scopeKey = nz(c.getString(0));
            r.reqHash = nz(c.getString(1));
            r.respJson = nz(c.getString(2));
            r.createdAt = c.getLong(3);
            return r;
        } finally { c.close(); }
    }

    public void putExtIdempotency(String scopeKey, String reqHash, String respJson, long createdAt) {
        if (scopeKey == null || scopeKey.length() == 0 || respJson == null) return;
        SQLiteDatabase db = getWritableDatabase();
        ContentValues v = new ContentValues();
        v.put("scope_key", scopeKey);
        v.put("req_hash", reqHash == null ? "" : reqHash);
        v.put("resp_json", respJson);
        v.put("created_at", createdAt);
        db.insertWithOnConflict("ext_idempotency", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    public void pruneExtIdempotency(long cutoffMs) {
        SQLiteDatabase db = getWritableDatabase();
        db.delete("ext_idempotency", "created_at < ?", new String[]{String.valueOf(cutoffMs)});
    }

    // ---------- 工作人員（支援暱稱、角色權限 admin/cashier 與選用 NFC 卡片） ----------

    public Staff staff(String sid) {
        return oneStaff("SELECT sid,name,card,COALESCE(role,'cashier') FROM staff WHERE sid=?", sid);
    }

    public Staff staffByCard(String card) {
        return oneStaff("SELECT sid,name,card,COALESCE(role,'cashier') FROM staff WHERE card=?", card);
    }

    private Staff oneStaff(String sql, String arg) {
        Cursor c = getReadableDatabase().rawQuery(sql, new String[]{arg});
        try {
            if (!c.moveToFirst()) return null;
            Staff s = new Staff();
            s.sid = c.getString(0);
            s.name = c.getString(1);
            s.card = c.getString(2);
            s.role = normalizeRole(c.getString(3), ROLE_CASHIER);
            return s;
        } finally { c.close(); }
    }

    public void upsertStaff(String sid, String name, String card) {
        upsertStaff(sid, name, card, null);
    }

    public void upsertStaff(String sid, String name, String card, String role) {
        SQLiteDatabase db = getWritableDatabase();
        if (card != null) {
            ContentValues clr = new ContentValues();
            clr.putNull("card");
            db.update("staff", clr, "card=? AND sid<>?", new String[]{card, sid});
        }
        Staff old = staff(sid);
        ContentValues v = new ContentValues();
        v.put("sid", sid);
        if (name != null && name.length() > 0) v.put("name", name);
        else if (old == null) v.put("name", sid);
        if (card != null) v.put("card", card);
        if (role != null && role.trim().length() > 0) {
            v.put("role", normalizeRole(role, ROLE_CASHIER));
        } else if (old == null) {
            v.put("role", (card != null && card.length() > 0 && adminCardCount() == 0) ? ROLE_ADMIN : ROLE_CASHIER);
        }
        if (old == null) db.insert("staff", null, v);
        else db.update("staff", v, "sid=?", new String[]{sid});
    }

    public synchronized boolean updateStaffRole(String sid, String role) {
        if (sid == null || sid.trim().length() == 0) return false;
        ContentValues v = new ContentValues();
        v.put("role", normalizeRole(role, ROLE_CASHIER));
        return getWritableDatabase().update("staff", v, "sid=?", new String[]{sid.trim().toUpperCase(Locale.US)}) > 0;
    }

    public List<Staff> allStaff() {
        Cursor c = getReadableDatabase().rawQuery("SELECT sid,name,card,COALESCE(role,'cashier') FROM staff ORDER BY sid", null);
        List<Staff> out = new ArrayList<Staff>();
        try {
            while (c.moveToNext()) {
                Staff s = new Staff();
                s.sid = c.getString(0);
                s.name = c.getString(1);
                s.card = c.getString(2);
                s.role = normalizeRole(c.getString(3), ROLE_CASHIER);
                out.add(s);
            }
        } finally { c.close(); }
        return out;
    }

    public int staffCount() {
        Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM staff", null);
        try { c.moveToFirst(); return c.getInt(0); } finally { c.close(); }
    }

    public int boundCardCount() {
        Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM staff WHERE card IS NOT NULL AND card<>''", null);
        try { c.moveToFirst(); return c.getInt(0); } finally { c.close(); }
    }

    public int adminCardCount() {
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT COUNT(*) FROM staff WHERE card IS NOT NULL AND card<>'' AND LOWER(COALESCE(role,'cashier'))='admin'", null);
        try { c.moveToFirst(); return c.getInt(0); } finally { c.close(); }
    }

    public List<String> boundStaffIds() {
        Cursor c = getReadableDatabase().rawQuery("SELECT sid FROM staff WHERE card IS NOT NULL AND card<>''", null);
        List<String> out = new ArrayList<String>();
        try {
            while (c.moveToNext()) out.add(c.getString(0));
        } finally { c.close(); }
        return out;
    }

    public synchronized boolean unbindStaffCard(String sid) {
        if (sid == null || sid.trim().length() == 0) return false;
        ContentValues clr = new ContentValues();
        clr.putNull("card");
        return getWritableDatabase().update("staff", clr, "sid=?", new String[]{sid.trim().toUpperCase(Locale.US)}) > 0;
    }

    public synchronized boolean deleteStaff(String sid) {
        if (sid == null || sid.trim().length() == 0) return false;
        return getWritableDatabase().delete("staff", "sid=?", new String[]{sid.trim().toUpperCase(Locale.US)}) > 0;
    }

    // ---------- 操作稽核日誌（核心營運與財務事件，獨立於網路存取拒絕紀錄） ----------

    public synchronized void addAudit(String actor, String source, String action, String detail) {
        try {
            ContentValues v = new ContentValues();
            v.put("ts", System.currentTimeMillis());
            v.put("actor", clip(actor, 40));
            v.put("source", clip(source, 48));
            v.put("action", clip(action, 32));
            v.put("detail", clip(detail, 240));
            SQLiteDatabase w = getWritableDatabase();
            w.insert("audit_log", null, v);
            w.execSQL("DELETE FROM audit_log WHERE id NOT IN (SELECT id FROM audit_log ORDER BY id DESC LIMIT 5000)");
        } catch (Exception ignored) {}
    }

    /** 獨立記錄網路層拒絕／鎖定／重放事件，確保未授權流量絕不覆寫核心財務稽核 audit_log。 */
    public synchronized void addSecurityLog(String actor, String source, String action, String detail) {
        try {
            ContentValues v = new ContentValues();
            v.put("ts", System.currentTimeMillis());
            v.put("actor", clip(actor, 40));
            v.put("source", clip(source, 48));
            v.put("action", clip(action, 32));
            v.put("detail", clip(detail, 240));
            SQLiteDatabase w = getWritableDatabase();
            w.insert("security_log", null, v);
            w.execSQL("DELETE FROM security_log WHERE id NOT IN (SELECT id FROM security_log ORDER BY id DESC LIMIT 1000)");
        } catch (Exception ignored) {}
    }

    public List<AuditEntry> recentAudits(int limit) {
        return recentLogTable("audit_log", limit);
    }

    public List<AuditEntry> recentSecurityLogs(int limit) {
        return recentLogTable("security_log", limit);
    }

    private List<AuditEntry> recentLogTable(String table, int limit) {
        int lim = Math.max(1, Math.min(500, limit));
        Cursor c = getReadableDatabase().query(table, null, null, null, null, null, "id DESC", String.valueOf(lim));
        List<AuditEntry> out = new ArrayList<AuditEntry>();
        try {
            while (c.moveToNext()) {
                AuditEntry a = new AuditEntry();
                a.id = c.getLong(c.getColumnIndexOrThrow("id"));
                a.ts = c.getLong(c.getColumnIndexOrThrow("ts"));
                a.actor = nz(c.getString(c.getColumnIndexOrThrow("actor")));
                a.source = nz(c.getString(c.getColumnIndexOrThrow("source")));
                a.action = nz(c.getString(c.getColumnIndexOrThrow("action")));
                a.detail = nz(c.getString(c.getColumnIndexOrThrow("detail")));
                out.add(a);
            }
        } finally { c.close(); }
        return out;
    }

    /** 以單一 SQL 聚合查詢計算區間有效訂單筆數／總額／現金，避免同步時全表載入造成記憶體膨脹。 */
    public OrderStats orderStatsSince(long fromTs) {
        OrderStats st = new OrderStats();
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT COUNT(*), COALESCE(SUM(total),0), COALESCE(SUM(CASE WHEN method='現金' THEN total ELSE 0 END),0) " +
                "FROM merch_order WHERE voided=0 AND ts>=?",
                new String[]{String.valueOf(fromTs)});
        try {
            if (c.moveToFirst()) {
                st.count = c.getInt(0);
                st.total = c.getInt(1);
                st.cash = c.getInt(2);
            }
        } finally { c.close(); }
        return st;
    }

    /**
     * 僅讀取有效訂單之 lines 欄位統計各分類品項毛額（單價 × 數量），避免載入整份訂單紀錄。
     * 注意：此處為未扣除整單折扣碼折抵的毛額，因此各分類加總可能大於實收 total。
     */
    public Map<String, Integer> validCategoryTotals() {
        Map<String, Integer> byCat = new java.util.LinkedHashMap<String, Integer>();
        Cursor c = getReadableDatabase().rawQuery("SELECT lines FROM merch_order WHERE voided=0", null);
        try {
            while (c.moveToNext()) {
                String raw = c.getString(0);
                if (raw == null || raw.length() == 0) continue;
                try {
                    JSONArray a = new JSONArray(raw);
                    for (int i = 0; i < a.length(); i++) {
                        JSONObject j = a.getJSONObject(i);
                        String cat = j.optString("c", "").trim();
                        if (cat.length() == 0) cat = "其他";
                        int amt = j.optInt("p", 0) * j.optInt("q", 0);
                        Integer prev = byCat.get(cat);
                        byCat.put(cat, (prev == null ? 0 : prev.intValue()) + amt);
                    }
                } catch (Exception ignored) {}
            }
        } finally { c.close(); }
        return byCat;
    }

    // ---------- 外部整合增量事件流（Sync Events） ----------

    public synchronized long addSyncEvent(String type, String scope, String payloadJson) {
        try {
            ContentValues v = new ContentValues();
            v.put("ts", System.currentTimeMillis());
            v.put("type", clip(type, 32));
            v.put("scope", clip(scope, 24));
            v.put("payload", payloadJson == null ? "{}" : payloadJson);
            SQLiteDatabase w = getWritableDatabase();
            long id = w.insert("sync_event", null, v);
            w.execSQL("DELETE FROM sync_event WHERE id NOT IN (SELECT id FROM sync_event ORDER BY id DESC LIMIT 5000)");
            return id;
        } catch (Exception ignored) {
            return 0L;
        }
    }

    public long latestSyncEventId() {
        Cursor c = getReadableDatabase().rawQuery("SELECT COALESCE(MAX(id), 0) FROM sync_event", null);
        try { c.moveToFirst(); return c.getLong(0); } finally { c.close(); }
    }

    public List<SyncEvent> syncEventsSince(long sinceId, int limit) {
        int lim = Math.max(1, Math.min(200, limit));
        Cursor c = getReadableDatabase().query("sync_event", null, "id>?",
                new String[]{String.valueOf(Math.max(0L, sinceId))}, null, null, "id ASC", String.valueOf(lim));
        List<SyncEvent> out = new ArrayList<SyncEvent>();
        try {
            while (c.moveToNext()) {
                SyncEvent e = new SyncEvent();
                e.id = c.getLong(c.getColumnIndexOrThrow("id"));
                e.ts = c.getLong(c.getColumnIndexOrThrow("ts"));
                e.type = nz(c.getString(c.getColumnIndexOrThrow("type")));
                e.scope = nz(c.getString(c.getColumnIndexOrThrow("scope")));
                e.payloadJson = nz(c.getString(c.getColumnIndexOrThrow("payload")));
                out.add(e);
            }
        } finally { c.close(); }
        return out;
    }

    /** 一次性清除舊版 sync_event 殘留的明文 badgeUid 欄位（升級清理）。 */
    public synchronized int scrubLegacyPlainBadgeUids() {
        int cleaned = 0;
        SQLiteDatabase w = getWritableDatabase();
        Cursor c = w.rawQuery("SELECT id, payload FROM sync_event WHERE payload LIKE '%\"badgeUid\"%'", null);
        try {
            w.beginTransaction();
            try {
                while (c.moveToNext()) {
                    long id = c.getLong(0);
                    String raw = c.getString(1);
                    try {
                        JSONObject j = new JSONObject(raw);
                        if (j.has("badgeUid")) {
                            j.remove("badgeUid");
                            ContentValues v = new ContentValues();
                            v.put("payload", j.toString());
                            w.update("sync_event", v, "id=?", new String[]{String.valueOf(id)});
                            cleaned++;
                        }
                    } catch (Exception ignored) {}
                }
                w.setTransactionSuccessful();
            } finally { w.endTransaction(); }
        } finally { c.close(); }
        return cleaned;
    }

    private static String nz(String s) { return s == null ? "" : s; }
    private static String clip(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }

    // ---------- 訂單 ----------

    public synchronized String nextNo(String prefix) {
        String safePrefix = sanitizePrefix(prefix);
        String head = safePrefix + "-";
        String escaped = escapeLike(safePrefix);
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT no FROM merch_order WHERE no LIKE ? ESCAPE '\\'",
                new String[]{escaped + "-%"});
        int maxN = 0;
        try {
            while (c.moveToNext()) {
                String s = c.getString(0);
                if (s == null || !s.startsWith(head)) continue;
                String tail = s.substring(head.length());
                if (tail.length() == 0) continue;
                boolean allDigits = true;
                for (int i = 0; i < tail.length(); i++) {
                    char ch = tail.charAt(i);
                    if (ch < '0' || ch > '9') { allDigits = false; break; }
                }
                if (!allDigits) continue;
                try {
                    int val = Integer.parseInt(tail);
                    if (val > maxN) maxN = val;
                } catch (Exception ignored) {}
            }
        } finally { c.close(); }
        return String.format(Locale.US, "%s-%04d", safePrefix, maxN + 1);
    }

    public static String sanitizePrefix(String raw) {
        if (raw == null) return "S27";
        StringBuilder sb = new StringBuilder();
        String up = raw.trim().toUpperCase(Locale.US);
        for (int i = 0; i < up.length() && sb.length() < 12; i++) {
            char ch = up.charAt(i);
            if ((ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || ch == '_' || ch == '-') {
                sb.append(ch);
            }
        }
        return sb.length() > 0 ? sb.toString() : "S27";
    }

    private static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    public synchronized long insert(Order o) throws Exception {
        JSONArray a = new JSONArray();
        for (Line l : o.lines) {
            JSONObject obj = new JSONObject().put("c", l.cat).put("n", l.name).put("p", l.price).put("q", l.qty);
            if (l.sku != null && l.sku.length() > 0) obj.put("s", l.sku);
            a.put(obj);
        }
        ContentValues v = new ContentValues();
        v.put("no", o.no);
        v.put("ts", o.ts);
        v.put("method", o.method);
        v.put("cashier", o.cashier);
        v.put("note", o.note);
        v.put("coupon_code", o.couponCode == null ? "" : o.couponCode);
        v.put("subtotal", o.subtotal);
        v.put("discount", o.discount);
        v.put("total", o.total);
        v.put("paid", o.paid);
        v.put("change_amt", o.changeAmt);
        v.put("lines", a.toString());
        v.put("badge_hash", o.badgeHash == null ? "" : o.badgeHash);
        v.put("client_order_id", o.clientOrderId == null ? "" : o.clientOrderId);
        v.put("shift", o.shift == null ? "" : o.shift);
        v.put("terminal", o.terminal == null ? "" : o.terminal);
        v.put("transfer_account", o.transferAccount == null ? "" : o.transferAccount);
        if (o.voided) {
            v.put("voided", 1);
            v.put("void_reason", o.voidReason == null ? "" : o.voidReason);
            v.put("void_by", o.voidBy == null ? "" : o.voidBy);
            v.put("void_at", o.voidAt);
        }
        o.id = getWritableDatabase().insertOrThrow("merch_order", null, v);
        return o.id;
    }

    /** 僅作廢尚未作廢的訂單，並記錄作廢人員與時間，回傳是否成功變更狀態。 */
    public synchronized boolean setVoid(long id, String reason, String voidBy) {
        ContentValues v = new ContentValues();
        v.put("voided", 1);
        v.put("void_reason", reason == null ? "" : reason);
        v.put("void_by", voidBy == null ? "" : voidBy);
        v.put("void_at", System.currentTimeMillis());
        int rows = getWritableDatabase().update("merch_order", v, "id=? AND voided=0", new String[]{String.valueOf(id)});
        return rows > 0;
    }

    public synchronized boolean setVoid(long id, String reason) {
        return setVoid(id, reason, "");
    }

    public Order getOrder(long id) {
        Cursor c = getReadableDatabase().query("merch_order", null, "id=?",
                new String[]{String.valueOf(id)}, null, null, null, "1");
        try {
            if (!c.moveToFirst()) return null;
            return readOrder(c);
        } finally { c.close(); }
    }

    /** 以持久化冪等鍵（client_order_id）查詢既有訂單，跨重啟防止重複結帳入帳。 */
    public Order getOrderByClientOrderId(String clientOrderId) {
        if (clientOrderId == null || clientOrderId.trim().length() == 0) return null;
        Cursor c = getReadableDatabase().query("merch_order", null, "client_order_id=?",
                new String[]{clientOrderId.trim()}, null, null, null, "1");
        try {
            if (!c.moveToFirst()) return null;
            return readOrder(c);
        } finally { c.close(); }
    }

    private static Order readOrder(Cursor c) {
        Order o = new Order();
        o.id = c.getLong(c.getColumnIndexOrThrow("id"));
        o.no = c.getString(c.getColumnIndexOrThrow("no"));
        o.ts = c.getLong(c.getColumnIndexOrThrow("ts"));
        o.method = c.getString(c.getColumnIndexOrThrow("method"));
        o.cashier = c.getString(c.getColumnIndexOrThrow("cashier"));
        o.note = c.getString(c.getColumnIndexOrThrow("note"));
        String cc = c.getString(c.getColumnIndexOrThrow("coupon_code"));
        o.couponCode = cc == null ? "" : cc;
        o.subtotal = c.getInt(c.getColumnIndexOrThrow("subtotal"));
        o.discount = c.getInt(c.getColumnIndexOrThrow("discount"));
        o.total = c.getInt(c.getColumnIndexOrThrow("total"));
        o.paid = c.getInt(c.getColumnIndexOrThrow("paid"));
        o.changeAmt = c.getInt(c.getColumnIndexOrThrow("change_amt"));
        o.voided = c.getInt(c.getColumnIndexOrThrow("voided")) != 0;
        String vr = c.getString(c.getColumnIndexOrThrow("void_reason"));
        o.voidReason = vr == null ? "" : vr;
        int vbIdx = c.getColumnIndex("void_by");
        if (vbIdx >= 0) o.voidBy = nz(c.getString(vbIdx));
        int vaIdx = c.getColumnIndex("void_at");
        if (vaIdx >= 0) o.voidAt = c.getLong(vaIdx);
        int bhIdx = c.getColumnIndex("badge_hash");
        if (bhIdx >= 0) o.badgeHash = nz(c.getString(bhIdx));
        int coIdx = c.getColumnIndex("client_order_id");
        if (coIdx >= 0) o.clientOrderId = nz(c.getString(coIdx));
        int shIdx = c.getColumnIndex("shift");
        if (shIdx >= 0) o.shift = nz(c.getString(shIdx));
        int tmIdx = c.getColumnIndex("terminal");
        if (tmIdx >= 0) o.terminal = nz(c.getString(tmIdx));
        int taIdx = c.getColumnIndex("transfer_account");
        if (taIdx >= 0) o.transferAccount = nz(c.getString(taIdx));
        try {
            JSONArray a = new JSONArray(c.getString(c.getColumnIndexOrThrow("lines")));
            for (int i = 0; i < a.length(); i++) {
                JSONObject j = a.getJSONObject(i);
                o.lines.add(new Line(j.optString("c", ""), j.getString("n"), j.getInt("p"), j.getInt("q"),
                        -1, 0, j.optString("s", "")));
            }
        } catch (Exception ignored) {}
        return o;
    }

    public List<Order> query(String q, long since, int limit) {
        return query(q, since, Long.MAX_VALUE, limit);
    }

    public List<Order> query(String q, long since, long until, int limit) {
        String where = "ts>=? AND ts<?";
        List<String> args = new ArrayList<String>();
        args.add(String.valueOf(since));
        args.add(String.valueOf(until));
        if (q != null && q.trim().length() > 0) {
            where += " AND (no LIKE ? ESCAPE '\\' OR note LIKE ? ESCAPE '\\' OR cashier LIKE ? ESCAPE '\\' OR method LIKE ? ESCAPE '\\' OR coupon_code LIKE ? ESCAPE '\\' OR lines LIKE ? ESCAPE '\\' OR shift LIKE ? ESCAPE '\\' OR terminal LIKE ? ESCAPE '\\' OR transfer_account LIKE ? ESCAPE '\\')";
            String p = "%" + escapeLike(q.trim()) + "%";
            for (int i = 0; i < 9; i++) args.add(p);
        }
        Cursor c = getReadableDatabase().query("merch_order", null, where, args.toArray(new String[0]),
                null, null, "id DESC", limit > 0 ? String.valueOf(limit) : null);
        List<Order> out = new ArrayList<Order>();
        try {
            while (c.moveToNext()) out.add(readOrder(c));
        } finally { c.close(); }
        return out;
    }

    /** 依班別與收銀台查詢訂單（空字串代表不篩選該維度，依時間舊至新回傳供報表使用）。 */
    public List<Order> queryByShiftTerminal(String shift, String terminal) {
        StringBuilder where = new StringBuilder("1=1");
        List<String> args = new ArrayList<String>();
        if (shift != null && shift.trim().length() > 0) {
            if ("未分班".equals(shift.trim())) {
                where.append(" AND (shift IS NULL OR shift='')");
            } else {
                where.append(" AND shift=?");
                args.add(shift.trim());
            }
        }
        if (terminal != null && terminal.trim().length() > 0) {
            if ("未指定".equals(terminal.trim())) {
                where.append(" AND (terminal IS NULL OR terminal='')");
            } else {
                where.append(" AND terminal=?");
                args.add(terminal.trim());
            }
        }
        Cursor c = getReadableDatabase().query("merch_order", null, where.toString(),
                args.toArray(new String[0]), null, null, "ts ASC, id ASC", null);
        List<Order> out = new ArrayList<Order>();
        try {
            while (c.moveToNext()) out.add(readOrder(c));
        } finally { c.close(); }
        return out;
    }

    /** 以 SQL 聚合統計指定班別之有效訂單總額、現金與筆數。 */
    public OrderStats orderStatsForShift(String shift) {
        OrderStats s = new OrderStats();
        String sh = shift == null ? "" : shift.trim();
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT COUNT(*), COALESCE(SUM(total), 0), COALESCE(SUM(CASE WHEN method='現金' THEN total ELSE 0 END), 0) " +
                "FROM merch_order WHERE voided=0 AND shift=?",
                new String[]{sh});
        try {
            if (c.moveToFirst()) {
                s.count = c.getInt(0);
                s.total = c.getInt(1);
                s.cash = c.getInt(2);
            }
        } finally { c.close(); }
        return s;
    }

    public List<String> distinctShifts() {
        List<String> out = new ArrayList<String>();
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT CASE WHEN shift IS NULL OR shift='' THEN '未分班' ELSE shift END AS s " +
                "FROM merch_order GROUP BY s ORDER BY MIN(ts) ASC", null);
        try {
            while (c.moveToNext()) {
                String s = c.getString(0);
                if (s != null && s.trim().length() > 0) out.add(s.trim());
            }
        } finally { c.close(); }
        return out;
    }

    public List<String> distinctTerminals() {
        List<String> out = new ArrayList<String>();
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT DISTINCT CASE WHEN terminal IS NULL OR terminal='' THEN '未指定' ELSE terminal END FROM merch_order ORDER BY 1 ASC", null);
        try {
            while (c.moveToNext()) {
                String s = c.getString(0);
                if (s != null && s.trim().length() > 0) out.add(s.trim());
            }
        } finally { c.close(); }
        return out;
    }

    /** 統計所有有效訂單中各優惠券折扣碼已使用次數（作廢訂單自動歸還）。 */
    public Map<String, Integer> couponUsageCounts() {
        Map<String, Integer> map = new HashMap<String, Integer>();
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT coupon_code, COUNT(*) FROM merch_order WHERE voided=0 AND coupon_code IS NOT NULL AND coupon_code<>'' GROUP BY coupon_code", null);
        try {
            while (c.moveToNext()) {
                String code = c.getString(0);
                if (code != null && code.trim().length() > 0) {
                    map.put(code.trim().toUpperCase(Locale.US), c.getInt(1));
                }
            }
        } finally { c.close(); }
        return map;
    }

    /** 統計單一會眾 NTAG 名牌（以雜湊鍵查）於有效訂單中已領取／購買各商品之累計數量（作廢自動歸還）。 */
    public Map<String, Integer> badgeItemCounts(String badgeHash) {
        Map<String, Integer> counts = new HashMap<String, Integer>();
        if (badgeHash == null || badgeHash.trim().length() == 0) return counts;
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT lines FROM merch_order WHERE voided=0 AND badge_hash=?",
                new String[]{badgeHash.trim()});
        try {
            while (c.moveToNext()) {
                try {
                    JSONArray a = new JSONArray(c.getString(0));
                    for (int i = 0; i < a.length(); i++) {
                        JSONObject j = a.getJSONObject(i);
                        String sku = sanitizeSku(j.optString("s", ""));
                        String key = sku.length() > 0 ? ("sku:" + sku) : (j.optString("c", "") + "\u0001" + j.optString("n", ""));
                        int q = j.optInt("q", 0);
                        if (q > 0) {
                            Integer prev = counts.get(key);
                            counts.put(key, (prev == null ? 0 : prev) + q);
                        }
                    }
                } catch (Exception ignored) {}
            }
        } finally { c.close(); }
        return counts;
    }

    /** 統計所有有效訂單（未作廢）的各商品已售出總數量，供即時計算剩餘庫存。 */
    public Map<String, Integer> soldCountsByKey() {
        Map<String, Integer> sold = new HashMap<String, Integer>();
        Cursor c = getReadableDatabase().rawQuery("SELECT lines FROM merch_order WHERE voided=0", null);
        try {
            while (c.moveToNext()) {
                try {
                    JSONArray a = new JSONArray(c.getString(0));
                    for (int i = 0; i < a.length(); i++) {
                        JSONObject j = a.getJSONObject(i);
                        String sku = sanitizeSku(j.optString("s", ""));
                        String key = sku.length() > 0 ? ("sku:" + sku) : (j.optString("c", "") + "\u0001" + j.optString("n", ""));
                        int q = j.optInt("q", 0);
                        if (q > 0) {
                            Integer prev = sold.get(key);
                            sold.put(key, (prev == null ? 0 : prev) + q);
                        }
                    }
                } catch (Exception ignored) {}
            }
        } finally { c.close(); }
        return sold;
    }
}
