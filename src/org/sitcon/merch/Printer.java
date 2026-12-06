package org.sitcon.merch;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 統一印表機介面：同時支援 NB55 內建印表機（com.incar.printerservice）與經典藍牙 ESC/POS（RFCOMM SPP），
 * 並支援「收執聯」與「存根聯」分別指定在不同印表機印出。
 *
 * 模式說明：
 * - "auto"：雙向自動容錯（B1 藍牙優先 ⇄ NB55 內建）。
 * - "nb55"：強制僅使用 NB55 內建熱感印表機。
 * - "b1"  ：強制僅使用經典藍牙 ESC/POS 印表機。
 * - "same"：僅供存根聯使用，表示與收執聯相同印表機。
 */
public class Printer {
    private static final String TAG = "SitconPrinter";
    static final String DESC = "net.nyx.printerservice.print.IPrinterService";
    static final int TX_PRINT_BITMAP = 11, TX_PAPER_OUT = 21;

    public static final String MODE_AUTO = "auto";
    public static final String MODE_NB55 = "nb55";
    public static final String MODE_BT = "b1";
    public static final String MODE_SAME = "same";
    public static final String MODE_NONE = "none";
    public static final String BT_TARGET_PREFIX = "bt:";

    private Context appCtx;
    private volatile boolean bound;
    private volatile IBinder binder;
    private volatile boolean nb55Available;
    private EscPosBtPrinter bt;
    private SharedPreferences sp;
    private volatile String lastBtStatus = "";
    private volatile boolean preferBtInAuto = true;
    private volatile String lastPrintNote = "";
    private volatile String lastPrintedVia = "";
    public static class PrintResult {
        public final int rc;
        public final String via;
        public final String note;
        public PrintResult(int rc, String via, String note) {
            this.rc = rc;
            this.via = via == null ? "" : via;
            this.note = note == null ? "" : note;
        }
    }

    private volatile List<EscPosBtPrinter.PairedDevice> cachedBtDevices = new java.util.ArrayList<EscPosBtPrinter.PairedDevice>();
    private volatile long cachedBtDevicesAt = 0L;
    private static final long BT_CACHE_TTL_MS = 8000L;

    private volatile Runnable stateListener;

    public void setStateListener(Runnable listener) { this.stateListener = listener; }

    private void notifyStateChanged() {
        Runnable l = this.stateListener;
        if (l != null) {
            try { l.run(); } catch (Exception ignored) {}
        }
    }

    private volatile CountDownLatch bindLatch;

    private final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName n, IBinder b) {
            binder = b;
            nb55Available = true;
            CountDownLatch l = bindLatch;
            if (l != null) l.countDown();
            notifyStateChanged();
        }
        @Override public void onServiceDisconnected(ComponentName n) { binder = null; notifyStateChanged(); }
    };

    public synchronized boolean bind(Context c) {
        if (bound) return nb55Available;
        appCtx = c.getApplicationContext();
        sp = appCtx.getSharedPreferences("cfg", Context.MODE_PRIVATE);
        bt = new EscPosBtPrinter(appCtx);
        bindNb55Service();
        bound = true;
        return nb55Available;
    }

    private void bindNb55Service() {
        if (appCtx == null) return;
        Intent svc = new Intent("com.incar.printerservice.IPrinterService");
        svc.setPackage("com.incar.printerservice");
        try {
            nb55Available = appCtx.bindService(svc, conn, Context.BIND_AUTO_CREATE);
        } catch (Exception e) {
            nb55Available = false;
        }
    }

    public synchronized void unbind() {
        if (!bound) return;
        bound = false;
        try { if (bt != null) bt.forceDisconnect(); } catch (Exception ignored) {}
        try { if (appCtx != null) appCtx.unbindService(conn); } catch (Exception ignored) {}
        binder = null;
    }

    public static String normalizeMode(String raw, boolean allowSame) {
        if (raw == null) return allowSame ? MODE_SAME : MODE_AUTO;
        String m = raw.trim().toLowerCase(java.util.Locale.US);
        if ("bt".equals(m) || MODE_BT.equals(m)) return MODE_BT;
        if (MODE_NB55.equals(m)) return MODE_NB55;
        if (MODE_AUTO.equals(m)) return MODE_AUTO;
        if (allowSame && MODE_SAME.equals(m)) return MODE_SAME;
        return allowSame ? MODE_SAME : MODE_AUTO;
    }

    public static String modeLabel(String mode) {
        if (MODE_SAME.equals(mode)) return "同收執聯";
        if (MODE_NB55.equals(mode)) return "NB55 內建";
        if (MODE_BT.equals(mode)) return "藍牙 ESC/POS";
        return "自動（B1優先）";
    }

    public static String normalizeTarget(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        if (t.length() == 0 || "default".equalsIgnoreCase(t) || MODE_SAME.equalsIgnoreCase(t)) return "";
        String low = t.toLowerCase(java.util.Locale.US);
        if (MODE_NONE.equals(low)) return MODE_NONE;
        if (MODE_NB55.equals(low)) return MODE_NB55;
        if (MODE_BT.equals(low) || "bt".equals(low)) return MODE_BT;
        if (MODE_AUTO.equals(low)) return MODE_AUTO;
        if (low.startsWith(BT_TARGET_PREFIX)) {
            String mac = t.substring(BT_TARGET_PREFIX.length()).trim().toUpperCase(java.util.Locale.US).replace('-', ':');
            if (mac.matches("([0-9A-F]{2}:){5}[0-9A-F]{2}")) {
                return BT_TARGET_PREFIX + mac;
            }
        }
        return "";
    }

    public static String viaLabel(String via) {
        if (MODE_NB55.equals(via)) return "NB55 內建";
        if (MODE_BT.equals(via)) return "藍牙";
        if (via != null && via.startsWith("bt_name:")) return via.substring("bt_name:".length());
        return "";
    }

    /** 收執聯（與一般報表／補印）印表機模式。 */
    public String getMode() {
        return sp == null ? MODE_AUTO : normalizeMode(sp.getString("printer_mode", MODE_AUTO), false);
    }

    public void setMode(String mode) {
        String norm = normalizeMode(mode, false);
        if (sp != null) sp.edit().putString("printer_mode", norm).apply();
        if (MODE_AUTO.equals(norm) || MODE_BT.equals(norm)) {
            preferBtInAuto = true;
        } else if (MODE_NB55.equals(norm)) {
            preferBtInAuto = false;
        }
        notifyStateChanged();
    }

    /** 存根聯印表機模式（預設 same＝同收執聯）。 */
    public String getStubMode() {
        return sp == null ? MODE_SAME : normalizeMode(sp.getString("stub_printer_mode", MODE_SAME), true);
    }

    public void setStubMode(String mode) {
        String norm = normalizeMode(mode, true);
        if (sp != null) sp.edit().putString("stub_printer_mode", norm).apply();
        notifyStateChanged();
    }

    /** 存根聯實際解析後的目標模式（auto / nb55 / b1）。 */
    public String effectiveStubMode() {
        String sm = getStubMode();
        return MODE_SAME.equals(sm) ? getMode() : sm;
    }

    /** 是否已設定成「收執聯與存根聯分開不同機器印出」。 */
    public boolean isSplitConfigured() {
        String rm = getMode();
        String sm = getStubMode();
        if (MODE_SAME.equals(sm)) return false;
        if (MODE_NB55.equals(sm) && (MODE_BT.equals(rm) || MODE_AUTO.equals(rm))) return true;
        if (MODE_BT.equals(sm) && (MODE_NB55.equals(rm) || MODE_AUTO.equals(rm))) return true;
        return false;
    }

    /** 判斷剛印完收執聯的實體機器（receiptVia）與存根聯目標模式是否確定為不同機器（可立即出紙免等撕紙）。 */
    public boolean isSplitTarget(String receiptVia, String stubMode) {
        if (MODE_SAME.equals(getStubMode())) return false;
        String eff = normalizeMode(stubMode, false);
        if (MODE_BT.equals(receiptVia) && MODE_NB55.equals(eff)) return true;
        if (MODE_NB55.equals(receiptVia) && MODE_BT.equals(eff)) return true;
        return false;
    }

    public String routingSummary(boolean stubEnabled) {
        if (!stubEnabled) return "收執聯：" + modeLabel(getMode());
        String sm = getStubMode();
        if (MODE_SAME.equals(sm)) return "收執聯與存根聯：" + modeLabel(getMode()) + "（同機）";
        return "收執聯：" + modeLabel(getMode()) + " ／ 存根聯：" + modeLabel(sm);
    }

    public boolean hasNb55Service() {
        return binder != null || nb55Available;
    }

    public boolean usesBtFor(String mode) {
        String m = normalizeMode(mode, false);
        if (MODE_BT.equals(m)) return true;
        if (MODE_NB55.equals(m)) return false;
        return (binder == null && !nb55Available) || preferBtInAuto;
    }

    public boolean useBt() {
        return usesBtFor(getMode());
    }

    public boolean needsBtPermission(boolean includeStub) {
        if (usesBtFor(getMode())) return true;
        return includeStub && usesBtFor(effectiveStubMode());
    }

    /** 取得最近一次列印的自動切換提示（讀取後清除）。 */
    public synchronized String consumeLastPrintNote() {
        String n = lastPrintNote;
        lastPrintNote = "";
        return n == null ? "" : n;
    }

    /** 取得最近一次成功列印使用的實體機器（"b1" 或 "nb55"）。 */
    public synchronized String getLastPrintedVia() {
        return lastPrintedVia == null ? "" : lastPrintedVia;
    }

    public String getSavedBtAddress() {
        return sp == null ? "" : sp.getString("b1_addr", "");
    }

    public String getSavedBtName() {
        return sp == null ? "" : sp.getString("bt_name", "");
    }

    public void setSavedBtDevice(String addr, String name) {
        if (sp == null) return;
        sp.edit()
                .putString("b1_addr", addr == null ? "" : addr.trim())
                .putString("bt_name", name == null ? "" : name.trim())
                .apply();
        notifyStateChanged();
    }

    public boolean isBtConnected() {
        return bt != null && bt.isConnected();
    }

    public List<EscPosBtPrinter.PairedDevice> listPairedBtDevices() throws IOException {
        if (bt == null) throw new IOException("藍牙模組未初始化");
        List<EscPosBtPrinter.PairedDevice> list = bt.listPairedDevices();
        cachedBtDevices = list;
        cachedBtDevicesAt = System.currentTimeMillis();
        return list;
    }

    /** 快取 8 秒的已配對藍牙出單機清單（僅回傳符合印表機特徵或已綁定主機的裝置，避免每次 /api/info 觸發 Binder IPC 與曝露非印表機裝置）。 */
    public List<EscPosBtPrinter.PairedDevice> listAllowedBtPrintersCached() {
        long now = System.currentTimeMillis();
        List<EscPosBtPrinter.PairedDevice> raw = cachedBtDevices;
        if (raw == null || now - cachedBtDevicesAt > BT_CACHE_TTL_MS) {
            try {
                raw = listPairedBtDevices();
            } catch (Exception ignored) {
                cachedBtDevicesAt = now;
                raw = cachedBtDevices != null ? cachedBtDevices : new java.util.ArrayList<EscPosBtPrinter.PairedDevice>();
            }
        }
        String savedAddr = getSavedBtAddress();
        List<EscPosBtPrinter.PairedDevice> filtered = new java.util.ArrayList<EscPosBtPrinter.PairedDevice>();
        for (EscPosBtPrinter.PairedDevice d : raw) {
            if (d == null || d.address == null || d.address.trim().length() == 0) continue;
            boolean isSaved = savedAddr != null && savedAddr.length() > 0 && savedAddr.equalsIgnoreCase(d.address);
            if (isSaved || EscPosBtPrinter.printerScore(d.name) > 0) {
                filtered.add(d);
            }
        }
        return filtered;
    }

    public boolean isAllowedBtPrinterAddress(String addr) {
        if (addr == null || addr.trim().length() == 0) return false;
        String want = addr.trim().toUpperCase(java.util.Locale.US).replace('-', ':');
        String savedAddr = getSavedBtAddress();
        if (savedAddr != null && savedAddr.length() > 0 && want.equalsIgnoreCase(savedAddr)) {
            return isBondedBtAddress(want);
        }
        for (EscPosBtPrinter.PairedDevice d : listAllowedBtPrintersCached()) {
            if (want.equalsIgnoreCase(d.address)) return true;
        }
        return false;
    }

    public boolean isBondedBtAddress(String addr) {
        return bt != null && bt.isBondedAddress(addr);
    }

    public void disconnectBt() {
        lastBtStatus = "";
        if (bt != null) bt.disconnect();
        notifyStateChanged();
    }

    private String btShortLabel() {
        if (bt != null && bt.isConnected()) {
            String tail = lastBtStatus.length() > 0 ? "（" + lastBtStatus + "）" : "";
            return bt.getDeviceName() + " 已連線" + tail;
        }
        String savedName = getSavedBtName();
        String savedAddr = getSavedBtAddress();
        if (savedAddr.length() > 0) {
            return (savedName.length() > 0 ? savedName : savedAddr) + "（待命）";
        }
        return "未配對／待偵測";
    }

    public String statusSummary() {
        String m = getMode();
        if (MODE_NB55.equals(m)) {
            String base = binder != null ? "NB55 內建已就緒" : "找不到 NB55 內建服務";
            if (!MODE_SAME.equals(getStubMode()) && !MODE_NB55.equals(getStubMode())) {
                return base + " · 藍牙 " + btShortLabel();
            }
            return base;
        }
        if (MODE_BT.equals(m)) {
            String base;
            if (bt != null && bt.isConnected()) {
                String tail = lastBtStatus.length() > 0 ? "（" + lastBtStatus + "）" : "";
                base = "藍牙 " + bt.getDeviceName() + " 已連線" + tail;
            } else {
                String savedName = getSavedBtName();
                String savedAddr = getSavedBtAddress();
                if (savedAddr.length() > 0) {
                    base = "藍牙待命（" + (savedName.length() > 0 ? savedName : savedAddr) + "）";
                } else {
                    base = "藍牙尚未配對／連線";
                }
            }
            if (MODE_NB55.equals(getStubMode())) {
                return base + " · " + (binder != null ? "NB55 內建就緒" : "NB55 服務連線中");
            }
            return base;
        }
        if (binder == null && !nb55Available) {
            return "自動：藍牙 " + btShortLabel();
        }
        String nbState = binder != null ? "NB55 內建就緒" : "NB55 連線中";
        if (preferBtInAuto) {
            return "B1 藍牙優先：" + btShortLabel() + " ⇄ " + nbState;
        }
        return "目前 NB55 優先：" + nbState + " ⇄ 藍牙 " + btShortLabel();
    }

    public synchronized String connectBt(String overrideAddress, EscPosBtPrinter.StatusListener cb) throws Exception {
        if (bt == null) throw new Exception("藍牙模組未初始化");
        String target = (overrideAddress != null && overrideAddress.trim().length() > 0)
                ? overrideAddress.trim()
                : getSavedBtAddress();
        bt.connect(target, cb);
        if (bt.getDeviceAddress().length() > 0) {
            setSavedBtDevice(bt.getDeviceAddress(), bt.getDeviceName());
        }
        try {
            lastBtStatus = bt.queryStatus();
        } catch (Exception e) {
            lastBtStatus = "";
        }
        notifyStateChanged();
        return statusSummary();
    }

    public boolean ready() {
        String m = getMode();
        if (MODE_NB55.equals(m)) return binder != null;
        if (MODE_BT.equals(m)) return isBtConnected();
        return binder != null || isBtConnected();
    }

    private void printViaNb55(Bitmap bmp) throws Exception {
        IBinder b = binder;
        if (b == null) {
            CountDownLatch latch = new CountDownLatch(1);
            bindLatch = latch;
            bindNb55Service();
            try { latch.await(500L, TimeUnit.MILLISECONDS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            b = binder;
        }
        if (b == null) throw new Exception("找不到 NB55 內建印表機服務");
        int r = printBitmap(b, bmp);
        if (r != 0) throw new Nb55PrintException(r);
        int r2 = call(b, TX_PAPER_OUT);
        if (r2 != 0) {
            // 收據點陣圖已實際印完，進紙異常絕不觸發自動切換藍牙重印第二張
            Log.w(TAG, "NB55 TX_PAPER_OUT returned non-zero after bitmap printed: " + r2);
            lastPrintNote = "（NB55 已印出，進紙異常：" + explain(r2) + "，請手動撕紙）";
        }
    }

    public static final int DEFAULT_DENSITY = 3; // 1=極淡, 2=偏淡, 3=標準(推薦預設), 4=偏濃, 5=極濃

    public int getDensity() {
        int d = sp == null ? DEFAULT_DENSITY : sp.getInt("print_density", DEFAULT_DENSITY);
        return Math.max(1, Math.min(5, d));
    }

    public void setDensity(int d) {
        int clamped = Math.max(1, Math.min(5, d));
        if (sp != null) sp.edit().putInt("print_density", clamped).apply();
        notifyStateChanged();
    }

    public static String densityLabel(int d) {
        switch (Math.max(1, Math.min(5, d))) {
            case 1: return "1 極淡";
            case 2: return "2 偏淡";
            case 3: return "3 標準";
            case 4: return "4 偏濃";
            default: return "5 極濃";
        }
    }

    /** B1 出單提示音（ESC B）：僅新版 B1 receipt 韌體支援，預設關閉；只對名稱判定為 B1 的經典藍牙出單機生效。 */
    public boolean isB1BeepEnabled() {
        return sp != null && sp.getBoolean("b1_beep", false);
    }

    public void setB1BeepEnabled(boolean enabled) {
        if (sp != null) sp.edit().putBoolean("b1_beep", enabled).apply();
        notifyStateChanged();
    }

    /**
     * 測試 B1 蜂鳴器（不出紙）。target 同列印路由：空字串＝主機預設、b1、bt:&lt;MAC&gt;；NB55 內建與不出單模式無蜂鳴器。
     * 回傳實際響鈴的裝置名稱。
     */
    public synchronized String testB1Beep(String target) throws Exception {
        if (bt == null) throw new Exception("藍牙模組未初始化");
        String norm = normalizeTarget(target);
        String addr;
        if (MODE_NONE.equals(norm)) throw new Exception("此收銀台設為「不出單」，沒有可測試的出單機");
        if (norm.startsWith(BT_TARGET_PREFIX)) {
            addr = norm.substring(BT_TARGET_PREFIX.length());
            if (!isBondedBtAddress(addr)) throw new Exception("指定的藍牙印表機尚未於 NB55 系統藍牙配對");
            if (!isAllowedBtPrinterAddress(addr)) throw new Exception("僅允許指定符合出單機特徵或已由管理員綁定的藍牙裝置");
        } else {
            String m = norm.length() == 0 ? getMode() : normalizeMode(norm, false);
            if (MODE_NB55.equals(m)) throw new Exception("NB55 內建印表機沒有可控制的蜂鳴器，請改選 B1 藍牙出單機");
            addr = getSavedBtAddress();
        }
        try {
            bt.testB1Beep(addr, null);
        } catch (SecurityException se) {
            throw new Exception("尚未授予藍牙權限（請先到設定按「連線藍牙」授權）", se);
        }
        lastBtStatus = "線上就緒";
        notifyStateChanged();
        return bt.getDeviceName();
    }

    private void printViaBt(Bitmap bmp) throws Exception {
        printViaBtAddress(bmp, getSavedBtAddress(), true);
    }

    private void printViaBtAddress(Bitmap bmp, String addr, boolean persistSaved) throws Exception {
        if (bt == null) throw new Exception("藍牙模組未初始化");
        if (addr != null && addr.trim().length() > 0) {
            if (!isBondedBtAddress(addr)) {
                throw new Exception("指定的藍牙印表機尚未於 NB55 系統藍牙配對");
            }
            if (!persistSaved && !isAllowedBtPrinterAddress(addr)) {
                throw new Exception("僅允許指定符合出單機特徵或已由管理員綁定的藍牙裝置");
            }
        }
        try {
            bt.printBitmap(bmp, addr, getDensity(), isB1BeepEnabled(), null);
        } catch (SecurityException se) {
            throw new Exception("尚未授予藍牙權限（請先到設定按「連線藍牙」授權）", se);
        }
        if (persistSaved && bt.getDeviceAddress().length() > 0) {
            setSavedBtDevice(bt.getDeviceAddress(), bt.getDeviceName());
        }
        lastBtStatus = "線上就緒";
    }

    private static class Nb55PrintException extends Exception {
        final int code;
        Nb55PrintException(int code) {
            super(explainShort(code));
            this.code = code;
        }
    }

    /** 原子化列印：於同一鎖內回傳 (rc, via, note)，杜絕多台並發列印時互相搶走 lastPrintedVia / lastPrintNote。 */
    public synchronized PrintResult printWithModeAtomic(Bitmap bmp, String modeOverride) throws Exception {
        int rc = printWithMode(bmp, modeOverride);
        String via = lastPrintedVia == null ? "" : lastPrintedVia;
        String note = lastPrintNote == null ? "" : lastPrintNote;
        lastPrintNote = "";
        return new PrintResult(rc, via, note);
    }

    /** 依收執聯預設模式印圖並出紙到撕紙口。 */
    public synchronized int print(Bitmap bmp) throws Exception {
        return printWithMode(bmp, getMode());
    }

    /** 依指定模式或目標（auto / nb55 / b1 / bt:<MAC> / none）印圖並出紙到撕紙口。回傳 0 成功。 */
    public synchronized int printWithMode(Bitmap bmp, String modeOverride) throws Exception {
        lastPrintNote = "";
        lastPrintedVia = "";
        String normTarget = normalizeTarget(modeOverride);
        if (MODE_NONE.equals(normTarget)) {
            return 0;
        }
        if (normTarget.startsWith(BT_TARGET_PREFIX)) {
            String mac = normTarget.substring(BT_TARGET_PREFIX.length());
            printViaBtAddress(bmp, mac, false);
            String dName = (bt != null && bt.getDeviceName().length() > 0) ? bt.getDeviceName() : mac;
            lastPrintedVia = "bt_name:" + dName;
            return 0;
        }
        String m = (normTarget.length() == 0) ? getMode() : normalizeMode(normTarget, false);

        if (MODE_NB55.equals(m)) {
            try {
                printViaNb55(bmp);
                lastPrintedVia = MODE_NB55;
                return 0;
            } catch (Nb55PrintException e) {
                return e.code;
            }
        }

        if (MODE_BT.equals(m)) {
            printViaBt(bmp);
            lastPrintedVia = MODE_BT;
            return 0;
        }

        // MODE_AUTO: true bidirectional failover between NB55 built-in and Classic BT ESC/POS
        boolean hasNb55 = (binder != null || nb55Available);
        if (!hasNb55) {
            printViaBt(bmp);
            preferBtInAuto = true;
            lastPrintedVia = MODE_BT;
            return 0;
        }

        if (!preferBtInAuto) {
            try {
                printViaNb55(bmp);
                lastPrintedVia = MODE_NB55;
                return 0;
            } catch (Exception nbErr) {
                try {
                    printViaBt(bmp);
                    preferBtInAuto = true;
                    lastPrintedVia = MODE_BT;
                    String btName = (bt != null && bt.getDeviceName().length() > 0) ? bt.getDeviceName() : "經典藍牙";
                    lastPrintNote = "（NB55 內建異常：" + errMsg(nbErr) + "，已自動切換 " + btName + " 印出）";
                    return 0;
                } catch (Exception btErr) {
                    throw new Exception("NB55 內建失敗（" + errMsg(nbErr) + "）；自動切換藍牙也失敗（" + errMsg(btErr) + "）");
                }
            }
        } else {
            try {
                printViaBt(bmp);
                lastPrintedVia = MODE_BT;
                return 0;
            } catch (Exception btErr) {
                try {
                    printViaNb55(bmp);
                    preferBtInAuto = false;
                    lastPrintedVia = MODE_NB55;
                    String nbNote = lastPrintNote;
                    lastPrintNote = "（藍牙異常：" + errMsg(btErr) + "，已自動切回 NB55 內建印出）" + (nbNote != null ? nbNote : "");
                    return 0;
                } catch (Exception nbErr) {
                    throw new Exception("經典藍牙失敗（" + errMsg(btErr) + "）；自動切回 NB55 內建也失敗（" + errMsg(nbErr) + "）");
                }
            }
        }
    }

    private static String errMsg(Exception e) {
        return (e != null && e.getMessage() != null && e.getMessage().length() > 0) ? e.getMessage() : "未知錯誤";
    }

    static String explainShort(int code) {
        return "錯誤碼 " + code + "，請檢查紙張/上蓋/過熱";
    }

    static String explain(int code) {
        if (code == 0) return "成功";
        return "列印失敗（錯誤碼 " + code + "），請檢查紙張、上蓋或是否過熱";
    }

    private static int call(IBinder b, int code, int... args) throws Exception {
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESC);
            for (int a : args) d.writeInt(a);
            b.transact(code, d, r, 0);
            r.readException();
            return r.readInt();
        } finally { d.recycle(); r.recycle(); }
    }

    private static int printBitmap(IBinder b, Bitmap bmp) throws Exception {
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESC);
            d.writeInt(1);
            bmp.writeToParcel(d, 0);
            d.writeInt(0);   // 黑白
            d.writeInt(1);   // 置中
            b.transact(TX_PRINT_BITMAP, d, r, 0);
            r.readException();
            return r.readInt();
        } finally { d.recycle(); r.recycle(); }
    }
}
