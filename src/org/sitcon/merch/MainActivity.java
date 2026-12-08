package org.sitcon.merch;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * SITCON 2027（主題 42）學生計算機年會 — 紀念品攤位專用 POS（NB55 手持機）。
 * - 精簡高質感 SITCON 2027 淺色編輯風格介面
 * - 支援優惠券折扣碼、0 元品項與即時庫存管理
 * - 支援「收執聯」與「存根聯」分別指定不同印表機（雙機分流免等撕紙）
 * - 支援 5 段墨水濃度（熱感列印深淺）調整
 * - NB55 網頁主機預設關閉，僅於手動開啟時啟動
 */
public class MainActivity extends Activity {

    // 精簡高質感 SITCON 2027 編輯色系（統一單色黑曜石＋克制森林綠點綴）
    static final int BG = 0xFFF5F5F4;           // 柔和石白底色
    static final int SURFACE = 0xFFFFFFFF;      // 純白卡片與導覽列
    static final int SOFT = 0xFFF4F4F5;         // 次要柔和灰底（分段軌／次按鈕）
    static final int INPUT_BG = 0xFFFAFAF9;     // 輸入框淡底
    static final int BORDER = 0xFFE7E5E4;       // 極細邊框
    static final int BORDER_STRONG = 0xFFD6D3D1;
    static final int INK = 0xFF18181B;          // 主黑曜石字色與主按鈕底
    static final int INK2 = 0xFF52525B;         // 次要字色
    static final int INK3 = 0xFF8A8A93;         // 輔助提示字色
    static final int ACCENT = 0xFF15803D;       // SITCON 森林綠（找零／折扣／連線／已選）
    static final int ACCENT_BG = 0xFFECFDF3;    // 柔和淺綠底
    static final int ACCENT_BORDER = 0xFFBBF7D0;
    static final int WARN = 0xFFB45309;         // 低庫存琥珀色
    static final int WARN_BG = 0xFFFEF3C7;
    static final int DANGER = 0xFFDC2626;       // 售完／作廢／錯誤
    static final int DANGER_BG = 0xFFFEE2E2;

    static final int REQ_IMPORT = 1, REQ_BT = 2, REQ_RESTORE = 3;
    static final long RELOCK_MS = 10 * 60 * 1000L;

    AppCore core;
    Db db;
    Printer printer;
    SharedPreferences sp;
    Bitmap logoBw;
    NfcAdapter nfc;
    final ExecutorService io = Executors.newSingleThreadExecutor();
    final ExecutorService dbExec = Executors.newSingleThreadExecutor();
    final android.os.Handler uiHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    Runnable pendingBtAction;
    Runnable activeStubTick;
    final List<AlertDialog> openDialogs = new ArrayList<AlertDialog>();

    AlertDialog trackDialog(final AlertDialog d) {
        java.util.Iterator<AlertDialog> it = openDialogs.iterator();
        while (it.hasNext()) {
            AlertDialog prev = it.next();
            if (prev == null || !prev.isShowing()) it.remove();
        }
        openDialogs.add(d);
        return d;
    }

    void dismissAllDialogs() {
        for (AlertDialog d : new ArrayList<AlertDialog>(openDialogs)) {
            if (d != null && d.isShowing()) {
                try { d.dismiss(); } catch (Exception ignored) {}
            }
        }
        openDialogs.clear();
    }

    FrameLayout content;
    LinearLayout tabBar;
    static final int[] TAB_IDS = {0, 1, 4, 2}; // 結帳, 紀錄, 報表, 設定
    Button[] tabs = new Button[4];
    TextView tvStaff, tvShiftPill;
    int curTab = 5; // 0=結帳, 1=紀錄, 2=設定, 3=綁卡, 4=報表, 5=登入, 6=網頁核准

    // 結帳頁狀態
    List<AppCore.Category> categories = new ArrayList<AppCore.Category>();
    Map<String, Integer> remStock = new HashMap<String, Integer>();
    int curCat = 0;
    final Map<String, Integer> qty = new HashMap<String, Integer>();
    final List<Db.Line> extras = new ArrayList<Db.Line>();
    String method = AppCore.METHODS[0];
    String appliedCouponCode = "";
    String appliedCouponLabel = "";
    int appliedDiscount = 0;
    String pendingAttendeeBadgeUid = "";
    boolean checkoutInFlight = false;

    LinearLayout chipRow, itemList, cashBox, transferBox;
    EditText etCoupon, etPaid, etTransferAcct, etNote;
    TextView tvSelected, tvCouponStatus, tvChange, tvTotal, tvSubHint, tvAttendeeBadge, tvTransferLabel;
    Button btnCheckout, btnClearBadge, btnClearCart;

    // 工作人員登入與網頁驗證
    Db.Staff currentStaff;
    long pausedAt;
    long lastTouchAt = System.currentTimeMillis();
    TextView loginStatus;
    String webVerifyReqId;
    TextView webVerifyStatus;
    Runnable webHostCardRefresher;
    Runnable settingsSyncRefresher;
    String lastHistoryQuery = "";
    String lastReportCounted = "";
    int pendingDataChangeFlags = 0;
    final Runnable applyDataChangeTick = new Runnable() {
        @Override public void run() {
            int f = pendingDataChangeFlags;
            pendingDataChangeFlags = 0;
            if (f != 0) applyLiveDataChange(f);
        }
    };
    final Runnable webHostPollTick = new Runnable() {
        @Override public void run() {
            if (curTab == 2 && webHostCardRefresher != null) {
                webHostCardRefresher.run();
                uiHandler.postDelayed(this, 2500);
            }
        }
    };
    final Runnable idleLockTick = new Runnable() {
        @Override public void run() {
            if (currentStaff != null && curTab != 5) {
                if (System.currentTimeMillis() - lastTouchAt > RELOCK_MS) {
                    toast("閒置逾時，已自動鎖定");
                    showLogin();
                    return;
                }
                uiHandler.postDelayed(this, 30000);
            }
        }
    };

    // 報表
    boolean repAllTime = false;
    String repShift = "";
    String repTerminal = "";
    Calendar repDay;

    // 快速綁卡
    String bindUid;
    String bindTargetRole = Db.ROLE_CASHIER;
    EditText bSid, bName;
    TextView bStatus, bCount;
    Button bRoleToggle;
    LinearLayout bLog;
    int boundCnt;

    @SuppressWarnings("deprecation")
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Window win = getWindow();
        if (win != null) {
            win.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            win.setStatusBarColor(SURFACE);
            win.setNavigationBarColor(SURFACE);
            View decor = win.getDecorView();
            if (Build.VERSION.SDK_INT >= 30 && decor != null) {
                WindowInsetsController ctrl = decor.getWindowInsetsController();
                if (ctrl != null) {
                    int flags = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    ctrl.setSystemBarsAppearance(flags, flags);
                }
            } else if (Build.VERSION.SDK_INT >= 27 && decor != null) {
                decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            } else if (Build.VERSION.SDK_INT >= 23 && decor != null) {
                decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
            }
        }
        core = AppCore.get(this);
        db = core.db;
        sp = core.sp;
        printer = core.printer;
        logoBw = core.logoBw;
        if (core.webHostDesired() && !core.isWebRunning()) {
            WebHostService.start(this);
        }
        // 安全設計：NB55 網頁主機預設關閉，不於開機或啟動 App 時自動開埠；需用時再於「設定」手動開啟
        nfc = NfcAdapter.getDefaultAdapter(this);
        reloadCatalogAndStock();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        // 精簡純白頂部列（高解析 SITCON | 2027 標誌）
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setBackgroundColor(SURFACE);
        head.setPadding(dp(16), dp(12), dp(14), dp(12));

        ImageView logo = new ImageView(this);
        try { logo.setImageBitmap(BitmapFactory.decodeStream(getAssets().open("logo.png"))); } catch (Exception ignored) {}
        logo.setAdjustViewBounds(true);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        head.addView(logo, new LinearLayout.LayoutParams(-2, dp(18)));

        TextView tag = pill("主機端", SOFT, INK2, 0);
        head.addView(tag, mlp(-2, -2, dp(6), 0, 0, 0));

        tvShiftPill = pill("", ACCENT_BG, ACCENT, ACCENT_BORDER);
        tvShiftPill.setSingleLine(true);
        tvShiftPill.setVisibility(View.GONE);
        head.addView(tvShiftPill, mlp(-2, -2, dp(5), 0, 0, 0));

        View spacer = new View(this);
        head.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1));

        tvStaff = text("", 12.5f, INK, true);
        tvStaff.setSingleLine(true);
        tvStaff.setEllipsize(TextUtils.TruncateAt.END);
        tvStaff.setMaxWidth(dp(140));
        tvStaff.setBackground(round(SOFT, 999, BORDER));
        tvStaff.setPadding(dp(10), dp(5), dp(10), dp(5));
        tvStaff.setVisibility(View.GONE);
        tvStaff.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            if (currentStaff == null) return;
            trackDialog(new AlertDialog.Builder(MainActivity.this).setTitle("登出 / 切換人員？")
                    .setMessage("目前登入：" + staffName() + "（登出不影響目前班別）")
                    .setPositiveButton("登出", new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                        if (currentStaff == null) return;
                        core.audit(staffName(), "NB55", "LOGOUT", "主動登出");
                        showLogin();
                    }})
                    .setNegativeButton("取消", null).create()).show();
        }});
        head.addView(tvStaff);
        root.addView(head);
        root.addView(divider(), new LinearLayout.LayoutParams(-1, 1));

        content = new FrameLayout(this);
        root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));

        tabBar = new LinearLayout(this);
        tabBar.setBackgroundColor(SURFACE);
        tabBar.setPadding(dp(10), dp(7), dp(10), dp(7));
        String[] names = {"結帳", "紀錄", "報表", "設定"};
        for (int i = 0; i < 4; i++) {
            final int targetTab = TAB_IDS[i];
            Button bt = flatButton(names[i]);
            bt.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { show(targetTab); } });
            tabs[i] = bt;
            tabBar.addView(bt, mlp(0, dp(42), dp(3), 0, dp(3), 0, 1));
        }
        root.addView(divider(), new LinearLayout.LayoutParams(-1, 1));
        root.addView(tabBar);
        setContentView(root);

        showLogin();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        lastTouchAt = System.currentTimeMillis();
        return super.dispatchTouchEvent(ev);
    }

    @Override protected void onResume() {
        super.onResume();
        reloadCatalogAndStock();
        long now = System.currentTimeMillis();
        if (currentStaff != null && ((pausedAt > 0 && now - pausedAt > RELOCK_MS) || now - lastTouchAt > RELOCK_MS)) {
            showLogin();
        } else if (currentStaff != null) {
            lastTouchAt = now;
            uiHandler.removeCallbacks(idleLockTick);
            uiHandler.postDelayed(idleLockTick, 30000);
        }
        updateKeepScreenOn();
        core.setWebLoginListener(new AppCore.WebLoginListener() {
            @Override public void onWebLoginStateChanged() {
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (curTab == 2 && webHostCardRefresher != null) webHostCardRefresher.run();
                    }
                });
            }
        });
        core.setDataChangeListener(new AppCore.DataChangeListener() {
            @Override public void onDataChanged(long rev, final int flags) {
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        pendingDataChangeFlags |= flags;
                        uiHandler.removeCallbacks(applyDataChangeTick);
                        uiHandler.postDelayed(applyDataChangeTick, 120);
                    }
                });
            }
        });
        if (currentStaff != null && curTab != 5) {
            applyLiveDataChange(AppCore.REV_ALL);
        }
        if (curTab == 2 && webHostCardRefresher != null) {
            webHostCardRefresher.run();
            uiHandler.removeCallbacks(webHostPollTick);
            uiHandler.postDelayed(webHostPollTick, 2500);
        }
        if (nfc != null && nfc.isEnabled()) {
            nfc.enableReaderMode(this, new NfcAdapter.ReaderCallback() {
                public void onTagDiscovered(Tag tag) {
                    final String uid = hex(tag.getId());
                    runOnUiThread(new Runnable() { public void run() { onCard(uid); } });
                }
            }, NfcAdapter.FLAG_READER_NFC_A | NfcAdapter.FLAG_READER_NFC_B | NfcAdapter.FLAG_READER_NFC_F
                    | NfcAdapter.FLAG_READER_NFC_V | NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK, null);
        }
    }

    @Override protected void onPause() {
        pausedAt = System.currentTimeMillis();
        core.setWebLoginListener(null);
        core.setDataChangeListener(null);
        uiHandler.removeCallbacks(webHostPollTick);
        uiHandler.removeCallbacks(applyDataChangeTick);
        uiHandler.removeCallbacks(idleLockTick);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (nfc != null) try { nfc.disableReaderMode(this); } catch (Exception ignored) {}
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (activeStubTick != null) { uiHandler.removeCallbacks(activeStubTick); activeStubTick = null; }
        dismissAllDialogs();
        io.shutdown();
        dbExec.shutdown();
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() {
        if (curTab == 3 || curTab == 6) {
            show(2);
            return;
        }
        if (curTab == 1 || curTab == 2 || curTab == 4) {
            show(0);
            return;
        }
        super.onBackPressed();
    }

    void reloadCatalogAndStock() {
        categories = core.loadCatalog();
        remStock = core.remainingStockMap();
    }

    /** 即時套用來自網頁端、外部 API 或印表機服務的資料異動，且絕不覆蓋正在輸入的欄位。 */
    void applyLiveDataChange(int flags) {
        if (isFinishing() || currentStaff == null) return;
        if ((flags & AppCore.REV_STAFF) != 0) {
            Db.Staff latest = db.staff(currentStaff.sid);
            LinkedHashSet<String> allowedList = core.staffList();
            if (latest == null || latest.card == null || latest.card.trim().length() == 0) {
                toast("此人員帳號或卡片授權已變更，請重新感應卡片登入");
                showLogin();
                return;
            }
            if (!allowedList.isEmpty() && !allowedList.contains(latest.sid)) {
                toast("您的帳號已移出授權人員名單，系統已自動登出");
                showLogin();
                return;
            }
            boolean roleChanged = !latest.role.equals(currentStaff.role);
            boolean nameChanged = latest.name != null && !latest.name.equals(currentStaff.name);
            currentStaff = latest;
            if ((roleChanged || nameChanged) && tvStaff != null) {
                tvStaff.setText("● " + currentStaff.name + (currentStaff.isAdmin() ? "" : " · 收銀員"));
            }
            if (roleChanged && curTab == 2) show(2);
        }
        if ((flags & AppCore.REV_SETTINGS) != 0) refreshHeaderShift();
        if (curTab == 0 && (flags & (AppCore.REV_ORDERS | AppCore.REV_CATALOG | AppCore.REV_COUPONS)) != 0) {
            reloadCatalogAndStock();
            StringBuilder clamped = new StringBuilder();
            java.util.Iterator<Map.Entry<String, Integer>> it = qty.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Integer> e = it.next();
                Integer rem = remStock.get(e.getKey());
                if (rem != null && rem.intValue() >= 0 && e.getValue().intValue() > rem.intValue()) {
                    String itemName = e.getKey().contains("\u0001")
                            ? e.getKey().substring(e.getKey().indexOf('\u0001') + 1) : e.getKey();
                    if (clamped.length() > 0) clamped.append("、");
                    if (rem.intValue() <= 0) {
                        it.remove();
                        clamped.append(itemName).append("（已售完）");
                    } else {
                        e.setValue(rem);
                        clamped.append(itemName).append("→").append(rem);
                    }
                }
            }
            if (curCat >= categories.size()) curCat = 0;
            if (appliedCouponCode.length() > 0) {
                AppCore.CouponResult cr = core.evalCoupon(appliedCouponCode, currentSubtotal());
                if (!cr.ok) {
                    appliedCouponCode = "";
                    appliedCouponLabel = "";
                    appliedDiscount = 0;
                    if (tvCouponStatus != null) {
                        tvCouponStatus.setText("✗ " + cr.error);
                        tvCouponStatus.setTextColor(DANGER);
                        tvCouponStatus.setBackground(round(DANGER_BG, 8, 0));
                        tvCouponStatus.setVisibility(View.VISIBLE);
                    }
                } else {
                    appliedCouponLabel = cr.label;
                    appliedDiscount = cr.discount;
                }
            }
            if (chipRow != null && itemList != null) {
                rebuildChips();
                rebuildItems();
            }
            if (clamped.length() > 0) toast("庫存即時同步：" + clamped);
        } else if (curTab == 1 && (flags & (AppCore.REV_ORDERS | AppCore.REV_CATALOG)) != 0) {
            View focused = getCurrentFocus();
            if (!(focused instanceof EditText)) {
                content.removeAllViews();
                content.addView(buildHistory(lastHistoryQuery));
            }
        } else if (curTab == 4 && (flags & (AppCore.REV_ORDERS | AppCore.REV_CATALOG | AppCore.REV_SETTINGS)) != 0) {
            View focused = getCurrentFocus();
            if (!(focused instanceof EditText)) {
                showReport();
            }
        } else if (curTab == 2) {
            if (settingsSyncRefresher != null) settingsSyncRefresher.run();
            if ((flags & AppCore.REV_SETTINGS) != 0 && webHostCardRefresher != null) webHostCardRefresher.run();
        }
    }

    boolean ensureBtPerm(Runnable after) {
        if (Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                pendingBtAction = after;
                requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, REQ_BT);
                return false;
            }
        }
        return true;
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(req, perms, grants);
        if (req == REQ_BT) {
            Runnable r = pendingBtAction; pendingBtAction = null;
            long now = System.currentTimeMillis();
            if (currentStaff == null || (pausedAt > 0 && now - pausedAt > RELOCK_MS) || (now - lastTouchAt > RELOCK_MS)) {
                showLogin();
                return;
            }
            boolean ok = grants.length > 0;
            for (int g : grants) if (g != PackageManager.PERMISSION_GRANTED) ok = false;
            if (ok && r != null) r.run();
            else toast("未授予藍牙權限，無法連線經典藍牙印表機");
        }
    }

    void refreshHeaderShift() {
        if (tvShiftPill == null) return;
        if (currentStaff == null || curTab == 5) {
            tvShiftPill.setVisibility(View.GONE);
        } else {
            tvShiftPill.setText(core.currentShift());
            tvShiftPill.setVisibility(View.VISIBLE);
        }
    }

    void highlightBottomTab(int activeTabId) {
        for (int i = 0; i < tabs.length; i++) {
            boolean on = (TAB_IDS[i] == activeTabId);
            tabs[i].setBackground(round(on ? SOFT : Color.TRANSPARENT, 10, on ? BORDER : 0));
            tabs[i].setTextColor(on ? INK : INK3);
            tabs[i].setTypeface(Typeface.DEFAULT, on ? Typeface.BOLD : Typeface.NORMAL);
        }
    }

    void show(int idx) {
        if (checkoutInFlight) { toast("結帳入帳中，請稍候…"); return; }
        curTab = idx;
        refreshHeaderShift();
        webHostCardRefresher = null;
        settingsSyncRefresher = null;
        uiHandler.removeCallbacks(webHostPollTick);
        highlightBottomTab(idx);
        if (idx == 4) {
            showReport();
            return;
        }
        content.removeAllViews();
        if (idx == 0) {
            reloadCatalogAndStock();
            content.addView(buildCheckout());
        } else if (idx == 1) {
            content.addView(buildHistory(""));
        } else {
            content.addView(buildSettings());
            uiHandler.postDelayed(webHostPollTick, 2500);
        }
    }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format(Locale.US, "%02X", x));
        return s.toString();
    }

    void onCard(String uid) {
        lastTouchAt = System.currentTimeMillis();
        if (curTab == 5) { loginCard(uid); return; }
        if (curTab == 6) { verifyWebLoginCard(uid); return; }
        if (curTab == 3) { bindOnCard(uid); return; }
        if (curTab == 0) { onCheckoutAttendeeCard(uid); return; }
    }

    void onCheckoutAttendeeCard(String uid) {
        if (checkoutInFlight) {
            toast("結帳入帳中，請稍候再感應名牌");
            return;
        }
        if (core.staffByCardUid(uid) != null) {
            toast("⚠ 此卡片為工作人員名牌，請勿作為會眾名牌感應");
            return;
        }
        String norm = AppCore.normalizeNtagUid(uid);
        if (norm.length() == 0) {
            toast("請感應會眾 7-byte NTAG213/215/216 名牌");
            return;
        }
        pendingAttendeeBadgeUid = norm;
        updateAttendeeBadgeUi();
        toast("✓ 已感應會眾名牌（尾碼 " + norm.substring(10) + "）");
    }

    void updateAttendeeBadgeUi() {
        if (tvAttendeeBadge == null) return;
        if (pendingAttendeeBadgeUid != null && pendingAttendeeBadgeUid.length() == 14) {
            tvAttendeeBadge.setText("✓ 已感應會眾名牌（NTAG ****" + pendingAttendeeBadgeUid.substring(10) + "）");
            tvAttendeeBadge.setTextColor(ACCENT);
            tvAttendeeBadge.setBackground(round(ACCENT_BG, 8, ACCENT_BORDER));
            if (btnClearBadge != null) btnClearBadge.setVisibility(View.VISIBLE);
        } else {
            tvAttendeeBadge.setText("未感應名牌（選填，將 NFC 名牌靠機身感應）");
            tvAttendeeBadge.setTextColor(INK3);
            tvAttendeeBadge.setBackground(round(SOFT, 8, BORDER));
            if (btnClearBadge != null) btnClearBadge.setVisibility(View.GONE);
        }
    }

    boolean isAdminStaff() {
        return currentStaff != null && currentStaff.isAdmin();
    }

    static String roleLabel(String role) {
        return Db.ROLE_ADMIN.equalsIgnoreCase(role) ? "管理員" : "收銀員";
    }

    String staffName() {
        if (currentStaff == null) return "";
        return (currentStaff.name != null && currentStaff.name.length() > 0) ? currentStaff.name : currentStaff.sid;
    }

    void updateKeepScreenOn() {
        boolean on = currentStaff != null && sp.getBoolean("keep_awake", true);
        if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    // ======================= 工作人員登入 =======================

    void showLogin() {
        curTab = 5;
        currentStaff = null;
        core.setCurrentStaff(null);
        updateKeepScreenOn();
        if (activeStubTick != null) { uiHandler.removeCallbacks(activeStubTick); activeStubTick = null; }
        dismissAllDialogs();
        webHostCardRefresher = null;
        settingsSyncRefresher = null;
        pendingBtAction = null;
        uiHandler.removeCallbacks(webHostPollTick);
        uiHandler.removeCallbacks(idleLockTick);
        tabBar.setVisibility(View.GONE);
        tvStaff.setVisibility(View.GONE);
        if (tvShiftPill != null) tvShiftPill.setVisibility(View.GONE);

        boolean hasAdmin = db.boundCardCount() > 0;

        LinearLayout col = column();
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(dp(22), dp(40), dp(22), dp(24));

        TextView badge = pill("SITCON 2027 · 主機端", SOFT, INK2, BORDER);
        col.addView(badge, mlp(-2, -2, 0, 0, 0, dp(16)));

        TextView t = text(hasAdmin ? "工作人員登入" : "設定第一位管理員", 24, INK, true);
        t.setGravity(Gravity.CENTER);
        col.addView(t, mlp(-1, -2, 0, 0, 0, hasAdmin ? dp(20) : dp(8)));

        if (!hasAdmin) {
            TextView sub = text("綁定第一位管理員後，登入畫面將自動鎖定。", 13.5f, INK2, false);
            sub.setGravity(Gravity.CENTER);
            col.addView(sub, mlp(-1, -2, 0, 0, 0, dp(20)));
        }

        loginStatus = text(hasAdmin ? "請感應工作人員 NFC 卡片" : "請感應第一位管理員 NFC 卡片", 16, INK, true);
        loginStatus.setGravity(Gravity.CENTER);
        loginStatus.setBackground(round(SURFACE, 14, BORDER_STRONG));
        loginStatus.setPadding(dp(18), dp(32), dp(18), dp(32));
        col.addView(loginStatus, mlp(-1, -2, 0, 0, 0, dp(16)));
        if (nfc == null || !nfc.isEnabled()) {
            loginStatus.setText("NFC 未開啟，請至系統設定開啟");
            loginStatus.setTextColor(DANGER);
        }

        if (hasAdmin) {
            TextView lockHint = text("新增人員請登入後至「設定 → 快速綁卡」", 12.5f, INK3, false);
            lockHint.setGravity(Gravity.CENTER);
            col.addView(lockHint, mlp(-1, -2, 0, 0, 0, dp(12)));
        }

        if (core.isWebRunning()) {
            List<String> urls = core.getLanUrls();
            String webInfo = urls.isEmpty()
                    ? ("網頁主機運作中（埠 " + core.getWebPort() + "）")
                    : ("網頁主機：" + urls.get(0));
            TextView tvWeb = text(webInfo, 12.5f, ACCENT, true);
            tvWeb.setGravity(Gravity.CENTER);
            tvWeb.setTextIsSelectable(true);
            col.addView(tvWeb, mlp(-1, -2, 0, dp(4), 0, 0));
        }

        ScrollView sv = new ScrollView(this);
        sv.addView(col);
        content.removeAllViews();
        content.addView(sv);
    }

    void loginCard(final String uid) {
        final LinkedHashSet<String> list = core.staffList();
        Db.Staff st = core.staffByCardUid(uid);
        if (st != null) {
            if (list.isEmpty()) {
                // 相容舊資料：若已有綁卡人員但名單為空，自動把已綁卡人員寫入名單並允許登入
                for (Db.Staff s : db.allStaff()) {
                    if (s.card != null && s.card.length() > 0) list.add(s.sid);
                }
                core.saveStaffList(list);
                doLogin(st);
                return;
            }
            if (list.contains(st.sid)) {
                doLogin(st);
            } else {
                loginStatus.setText(st.sid + " " + st.name + "\n不在授權人員名單內");
                loginStatus.setTextColor(DANGER);
            }
            return;
        }
        // 只要已經設定過第一位管理員（有任一張已綁卡片），就禁止在登入畫面感應新卡或輸入代號登入！
        if (db.boundCardCount() > 0) {
            loginStatus.setText("卡片未授權\n請由管理員登入後至「設定 → 快速綁卡」新增");
            loginStatus.setTextColor(DANGER);
            return;
        }
        // 僅限首次初始化（尚無任何已綁卡管理員時）：設定第一位管理員
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        final EditText etSid = field(box, "管理員代號", "例：STAFF01", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        final EditText etName = field(box, "暱稱（選填）", "例：小石", InputType.TYPE_CLASS_TEXT);
        new AlertDialog.Builder(this)
                .setTitle("設定第一位管理員")
                .setMessage("綁定完成後，未授權卡片將無法由登入畫面註冊。")
                .setView(box)
                .setPositiveButton("綁定並登入", new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                    String sid = etSid.getText().toString().trim().toUpperCase(Locale.US);
                    String nick = etName.getText().toString().trim();
                    if (sid.length() == 0) { toast("請輸入管理員代號"); return; }
                    if (nick.length() == 0) nick = sid;
                    if (!list.isEmpty() && !list.contains(sid)) {
                        loginStatus.setText(sid + " 不在預先匯入的名單內");
                        loginStatus.setTextColor(DANGER);
                        return;
                    }
                    core.bindStaffCard(sid, nick, uid);
                    list.add(sid);
                    core.saveStaffList(list);
                    core.audit(nick, "NB55", "CARD_BIND", "設定第一位管理員：" + sid + " " + nick);
                    doLogin(db.staff(sid));
                }}).setNegativeButton("取消", null).show();
    }

    void doLogin(Db.Staff st) {
        currentStaff = st;
        lastTouchAt = System.currentTimeMillis();
        if (st.name == null || st.name.length() == 0) st.name = st.sid;
        core.setCurrentStaff(st);
        core.audit(st.name, "NB55", "LOGIN", st.sid + " 感應登入（" + roleLabel(st.role) + "）");
        tvStaff.setText("● " + st.name + (st.isAdmin() ? "" : " · 收銀員"));
        tvStaff.setVisibility(View.VISIBLE);
        refreshHeaderShift();
        tabBar.setVisibility(View.VISIBLE);
        uiHandler.removeCallbacks(idleLockTick);
        uiHandler.postDelayed(idleLockTick, 30000);
        updateKeepScreenOn();
        toast("歡迎值班：" + st.name + "（" + roleLabel(st.role) + "）");
        show(0);
    }

    // ======================= 網頁工作人員授權（NFC 或一鍵核准） =======================

    void showWebVerify(final AppCore.PendingWebLogin req) {
        if (req == null) { toast("目前沒有等待登入的網頁請求"); show(2); return; }
        curTab = 6;
        webHostCardRefresher = null;
        settingsSyncRefresher = null;
        uiHandler.removeCallbacks(webHostPollTick);
        webVerifyReqId = req.reqId;
        for (Button t : tabs) { t.setBackground(round(Color.TRANSPARENT, 10, 0)); t.setTextColor(INK3); }

        LinearLayout col = column();
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(dp(20), dp(26), dp(20), dp(24));

        TextView t = text("網頁登入核准", 22, INK, true);
        t.setGravity(Gravity.CENTER);
        col.addView(t);

        TextView codeView = text(req.code, 34, INK, true);
        codeView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        codeView.setGravity(Gravity.CENTER);
        codeView.setBackground(round(SURFACE, 14, BORDER_STRONG));
        codeView.setPadding(dp(24), dp(14), dp(24), dp(14));
        col.addView(codeView, mlp(-1, -2, 0, dp(16), 0, dp(10)));

        String info = (req.clientIp.length() > 0 ? "來源 " + req.clientIp + " · " : "")
                + "核對驗證碼後感應卡片或選擇核准權限";
        TextView sub = text(info, 13.5f, INK2, false);
        sub.setGravity(Gravity.CENTER);
        col.addView(sub, mlp(-1, -2, 0, 0, 0, dp(16)));

        webVerifyStatus = text("請感應工作人員 NFC 卡片（將依該卡角色核准）", 14.5f, ACCENT, true);
        webVerifyStatus.setGravity(Gravity.CENTER);
        webVerifyStatus.setBackground(round(ACCENT_BG, 12, ACCENT_BORDER));
        webVerifyStatus.setPadding(dp(16), dp(18), dp(16), dp(18));
        col.addView(webVerifyStatus, mlp(-1, -2, 0, 0, 0, dp(16)));

        if (isAdminStaff()) {
            Button approveAdmin = primaryButton("以 " + staffName() + "（管理員）核准");
            approveAdmin.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                AppCore.WebSession sess = core.approveWebLogin(webVerifyReqId, currentStaff, Db.ROLE_ADMIN);
                if (sess == null) { toast("網頁請求已過期"); show(2); return; }
                core.audit(staffName(), "NB55", "WEB_LOGIN_APPROVE", "核准網頁管理員：" + sess.name + " (" + sess.clientIp + ")");
                toast("✓ 網頁已登入（管理員）：" + sess.name);
                show(2);
            }});
            col.addView(approveAdmin, mlp(-1, dp(48), 0, 0, 0, dp(8)));

            Button approveCashier = secondaryButton("核准為一般收銀員（僅結帳與查單）");
            approveCashier.setTextColor(ACCENT);
            approveCashier.setBackground(round(ACCENT_BG, 10, ACCENT_BORDER));
            approveCashier.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                AppCore.WebSession sess = core.approveWebLogin(webVerifyReqId, currentStaff, Db.ROLE_CASHIER);
                if (sess == null) { toast("網頁請求已過期"); show(2); return; }
                core.audit(staffName(), "NB55", "WEB_LOGIN_APPROVE", "核准網頁收銀員：" + sess.name + " (" + sess.clientIp + ")");
                toast("✓ 網頁已登入（收銀員）：" + sess.name);
                show(2);
            }});
            col.addView(approveCashier, mlp(-1, dp(46), 0, 0, 0, dp(10)));
        } else {
            Button approveNow = primaryButton("以 " + staffName() + "（收銀員）核准");
            approveNow.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                AppCore.WebSession sess = core.approveWebLogin(webVerifyReqId, currentStaff, Db.ROLE_CASHIER);
                if (sess == null) { toast("網頁請求已過期"); show(2); return; }
                core.audit(staffName(), "NB55", "WEB_LOGIN_APPROVE", "核准網頁收銀員：" + sess.name + " (" + sess.clientIp + ")");
                toast("✓ 網頁已登入（收銀員）：" + sess.name);
                show(2);
            }});
            col.addView(approveNow, mlp(-1, dp(48), 0, 0, 0, dp(10)));
        }

        LinearLayout br = new LinearLayout(this);
        Button cancel = secondaryButton("拒絕");
        cancel.setTextColor(DANGER);
        Button back = secondaryButton("返回");
        br.addView(cancel, mlp(0, dp(44), 0, 0, dp(6), 0, 1));
        br.addView(back, mlp(0, dp(44), dp(6), 0, 0, 0, 1));
        col.addView(br, new LinearLayout.LayoutParams(-1, -2));

        cancel.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            core.cancelWebLogin(webVerifyReqId);
            core.audit(staffName(), "NB55", "WEB_LOGIN_CANCEL", "拒絕網頁登入請求");
            toast("已取消網頁登入");
            show(2);
        }});
        back.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { show(2); } });

        ScrollView sv = new ScrollView(this);
        sv.addView(col);
        content.removeAllViews();
        content.addView(sv);
    }

    void verifyWebLoginCard(String uid) {
        if (webVerifyStatus == null) return;
        Db.Staff st = core.staffByCardUid(uid);
        if (st == null) {
            webVerifyStatus.setText("這張卡尚未綁定工作人員\n可至「設定 → 快速綁卡」或點下方一鍵核准");
            webVerifyStatus.setTextColor(DANGER);
            return;
        }
        LinkedHashSet<String> list = core.staffList();
        if (!list.isEmpty() && !list.contains(st.sid)) {
            webVerifyStatus.setText(st.name + " 不在工作人員名單");
            webVerifyStatus.setTextColor(DANGER);
            return;
        }
        AppCore.WebSession sess = core.approveWebLogin(webVerifyReqId, st);
        if (sess == null) {
            webVerifyStatus.setText("網頁請求已過期，請重整網頁後再試");
            webVerifyStatus.setTextColor(DANGER);
            return;
        }
        core.audit(st.name, "NB55", "WEB_LOGIN_APPROVE", "刷卡核准網頁（" + roleLabel(sess.role) + "）：" + sess.name + " (" + sess.clientIp + ")");
        toast("✓ 網頁已登入（" + roleLabel(sess.role) + "）：" + sess.name);
        show(2);
    }

    // ======================= 快速綁卡（工作人員 NFC） =======================

    void showBind() {
        curTab = 3;
        webHostCardRefresher = null;
        settingsSyncRefresher = null;
        uiHandler.removeCallbacks(webHostPollTick);
        bindUid = null; boundCnt = 0;
        bindTargetRole = db.adminCardCount() == 0 ? Db.ROLE_ADMIN : Db.ROLE_CASHIER;
        for (Button t : tabs) { t.setBackground(round(Color.TRANSPARENT, 10, 0)); t.setTextColor(INK3); }

        LinearLayout col = column();
        ScrollView sv = new ScrollView(this);
        sv.addView(col);

        LinearLayout c = card(col, "快速綁卡");
        bStatus = text("請感應 NFC 卡片", 16, INK, true);
        bStatus.setGravity(Gravity.CENTER);
        bStatus.setBackground(round(SOFT, 12, BORDER));
        bStatus.setPadding(dp(12), dp(18), dp(12), dp(18));
        c.addView(bStatus, mlp(-1, -2, 0, dp(2), 0, dp(4)));
        bSid = field(c, "代號", "例：STAFF01", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        bName = field(c, "暱稱", "例：小石", InputType.TYPE_CLASS_TEXT);
        bRoleToggle = secondaryButton("");
        bRoleToggle.setTextSize(13.5f);
        bRoleToggle.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            bindTargetRole = Db.ROLE_ADMIN.equals(bindTargetRole) ? Db.ROLE_CASHIER : Db.ROLE_ADMIN;
            updateBindRoleButton();
        }});
        c.addView(bRoleToggle, mlp(-1, dp(42), 0, dp(10), 0, 0));
        updateBindRoleButton();
        LinearLayout br = new LinearLayout(this);
        Button ok = primaryButton("綁定");
        Button end = secondaryButton("完成");
        br.addView(ok, mlp(0, dp(44), 0, dp(12), dp(6), 0, 2));
        br.addView(end, mlp(0, dp(44), dp(6), dp(12), 0, 0, 1));
        c.addView(br);
        ok.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { doBind(); } });
        end.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { show(2); } });

        LinearLayout c2 = card(col, null);
        bCount = text("", 13.5f, INK, true);
        c2.addView(bCount);
        bLog = new LinearLayout(this);
        bLog.setOrientation(LinearLayout.VERTICAL);
        c2.addView(bLog, mlp(-1, -2, 0, dp(6), 0, 0));

        content.removeAllViews();
        content.addView(sv);
        updateBindCount();
    }

    void updateBindRoleButton() {
        if (bRoleToggle == null) return;
        boolean adm = Db.ROLE_ADMIN.equals(bindTargetRole);
        bRoleToggle.setText(adm ? "綁定角色：管理員（完整權限）" : "綁定角色：收銀員（僅結帳、列印與查單）");
        bRoleToggle.setTextColor(adm ? ACCENT : INK);
        bRoleToggle.setBackground(round(adm ? ACCENT_BG : SOFT, 10, adm ? ACCENT_BORDER : BORDER));
    }

    void updateBindCount() { bCount.setText("本次 " + boundCnt + " 張 · 共已綁 " + db.boundCardCount() + " / " + db.staffCount() + " 人（管理員 " + db.adminCardCount() + "）"); }

    void bindOnCard(String uid) {
        bindUid = uid;
        Db.Staff st = core.staffByCardUid(uid);
        if (st != null) {
            bSid.setText(st.sid); bName.setText(st.name);
            bindTargetRole = st.role;
            updateBindRoleButton();
            bStatus.setText("已綁定：" + st.sid + " " + st.name + "（" + roleLabel(st.role) + "）");
            bStatus.setTextColor(INK);
        } else {
            bSid.setText(""); bName.setText("");
            bindTargetRole = Db.ROLE_CASHIER;
            updateBindRoleButton();
            bStatus.setText("感應到新卡片，請輸入代號");
            bStatus.setTextColor(ACCENT);
        }
        bSid.requestFocus();
    }

    void doBind() {
        if (bindUid == null) { toast("請先感應卡片"); return; }
        String sid = bSid.getText().toString().trim().toUpperCase(Locale.US);
        String nm = bName.getText().toString().trim();
        if (sid.length() == 0) { toast("請輸入代號"); return; }
        if (nm.length() == 0) nm = sid;
        try {
            core.bindStaffCard(sid, nm, bindUid, bindTargetRole);
        } catch (Exception e) {
            toast(e.getMessage() != null ? e.getMessage() : "綁定失敗");
            return;
        }
        LinkedHashSet<String> list = core.staffList();
        list.add(sid);
        core.saveStaffList(list);
        Db.Staff saved = db.staff(sid);
        String savedRole = saved != null ? saved.role : bindTargetRole;
        core.audit(staffName(), "NB55", "CARD_BIND", "綁定 NFC 卡片：" + sid + " " + nm + "（" + roleLabel(savedRole) + "）");
        boundCnt++;
        bLog.addView(text("✓ " + sid + " " + nm + "〔" + roleLabel(savedRole) + "〕", 13.5f, INK, false), 0);
        bindUid = null; bSid.setText(""); bName.setText("");
        bindTargetRole = Db.ROLE_CASHIER;
        updateBindRoleButton();
        bStatus.setText("✓ 已綁定 " + nm + "（" + roleLabel(savedRole) + "），可繼續感應");
        bStatus.setTextColor(ACCENT);
        updateBindCount();
    }

    // ======================= 結帳（紀念品 POS） =======================

    View buildCheckout() {
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        LinearLayout col = column();
        ScrollView sv = new ScrollView(this);
        sv.addView(col);
        outer.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1));

        // 1. 紀念品商品目錄（Pixel 10 風格：頂部分類膠囊＋兩欄商品卡片網格，保留 NB55 黑色配色）
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        chipRow = new LinearLayout(this);
        chipRow.setGravity(Gravity.CENTER_VERTICAL);
        hs.addView(chipRow);
        col.addView(hs, mlp(-1, -2, 0, 0, 0, dp(10)));

        itemList = new LinearLayout(this);
        itemList.setOrientation(LinearLayout.VERTICAL);
        col.addView(itemList);

        tvSelected = text("", 12.5f, INK, true);
        tvSelected.setBackground(round(SURFACE, 10, BORDER_STRONG));
        tvSelected.setPadding(dp(12), dp(8), dp(12), dp(8));
        tvSelected.setVisibility(View.GONE);
        col.addView(tvSelected, mlp(-1, -2, 0, 0, 0, dp(12)));
        if (curCat >= categories.size()) curCat = 0;

        // 2. 折扣碼
        LinearLayout cCp = card(col, "折扣碼");
        LinearLayout cpRow = new LinearLayout(this);
        cpRow.setGravity(Gravity.CENTER_VERTICAL);
        etCoupon = field(cpRow, null, "輸入折扣碼",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        etCoupon.setLayoutParams(new LinearLayout.LayoutParams(0, dp(44), 1));
        final Button bApply = primaryButton("套用");
        bApply.setTextSize(14f);
        bApply.setPadding(dp(14), 0, dp(14), 0);
        final Button bClearCp = secondaryButton("清除");
        bClearCp.setTextSize(13.5f);
        bClearCp.setPadding(dp(11), 0, dp(11), 0);
        cpRow.addView(bApply, mlp(-2, dp(44), dp(8), 0, 0, 0));
        cpRow.addView(bClearCp, mlp(-2, dp(44), dp(6), 0, 0, 0));
        cCp.addView(cpRow);

        tvCouponStatus = text("", 13, ACCENT, true);
        tvCouponStatus.setPadding(dp(10), dp(7), dp(10), dp(7));
        tvCouponStatus.setVisibility(View.GONE);
        cCp.addView(tvCouponStatus, mlp(-1, -2, 0, dp(8), 0, 0));

        bApply.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { applyCouponFromInput(); } });
        bClearCp.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            appliedCouponCode = ""; appliedCouponLabel = ""; appliedDiscount = 0;
            etCoupon.setText("");
            tvCouponStatus.setVisibility(View.GONE);
            updateTotals();
        }});
        etCoupon.addTextChangedListener(new SimpleWatcher() {
            void changed() {
                if (etCoupon.getText().toString().trim().length() == 0 && appliedCouponCode.length() > 0) {
                    appliedCouponCode = ""; appliedCouponLabel = ""; appliedDiscount = 0;
                    if (tvCouponStatus != null) tvCouponStatus.setVisibility(View.GONE);
                    updateTotals();
                }
            }
        });

        // 2.5. 會眾名牌感應（限領商品必掃）
        LinearLayout cBadge = card(col, "會眾名牌（選填，限領商品必掃）");
        LinearLayout badgeRow = new LinearLayout(this);
        badgeRow.setGravity(Gravity.CENTER_VERTICAL);
        tvAttendeeBadge = text("", 13, INK3, true);
        tvAttendeeBadge.setPadding(dp(10), dp(9), dp(10), dp(9));
        btnClearBadge = secondaryButton("清除");
        btnClearBadge.setTextSize(13f);
        btnClearBadge.setPadding(dp(11), 0, dp(11), 0);
        btnClearBadge.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            pendingAttendeeBadgeUid = "";
            updateAttendeeBadgeUi();
        }});
        badgeRow.addView(tvAttendeeBadge, new LinearLayout.LayoutParams(0, -2, 1));
        badgeRow.addView(btnClearBadge, mlp(-2, dp(38), dp(8), 0, 0, 0));
        cBadge.addView(badgeRow);
        updateAttendeeBadgeUi();

        // 3. 付款方式、現金實收（純輸入，無快捷金額按鈕）、備註
        LinearLayout c3 = card(col, "付款方式");
        LinearLayout segTrack = new LinearLayout(this);
        segTrack.setBackground(round(SOFT, 10, BORDER));
        segTrack.setPadding(dp(3), dp(3), dp(3), dp(3));
        c3.addView(segTrack);
        final Button[] mb = new Button[AppCore.METHODS.length];
        for (int i = 0; i < AppCore.METHODS.length; i++) {
            final String m = AppCore.METHODS[i];
            mb[i] = flatButton(m);
            mb[i].setSingleLine(true);
            mb[i].setTextSize(13.5f);
            mb[i].setPadding(dp(2), 0, dp(2), 0);
            mb[i].setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                method = m;
                styleMethods(mb);
                updateCashBox();
            }});
            segTrack.addView(mb[i], mlp(0, dp(38), 0, 0, 0, 0, 1));
        }

        // 現金實收欄：實收金額輸入欄＋快速金額鍵＋即時找零預覽
        cashBox = new LinearLayout(this);
        cashBox.setOrientation(LinearLayout.VERTICAL);
        etPaid = field(cashBox, "實收金額", "留空＝剛剛好", InputType.TYPE_CLASS_NUMBER);
        etPaid.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        etPaid.setTextSize(17f);
        etPaid.addTextChangedListener(new SimpleWatcher() { void changed() { updateChangeDisplay(); } });
        LinearLayout quickCashRow = new LinearLayout(this);
        String[] qcLabels = {"剛好", "+$100", "+$500", "+$1000"};
        final int[] qcVals = {0, 100, 500, 1000};
        for (int qi = 0; qi < qcLabels.length; qi++) {
            final int addV = qcVals[qi];
            Button qb = secondaryButton(qcLabels[qi]);
            qb.setSingleLine(true);
            qb.setTextSize(12f);
            qb.setPadding(dp(4), 0, dp(4), 0);
            qb.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                if (addV == 0) {
                    etPaid.setText("");
                } else {
                    int cur = Math.max(0, AppCore.toInt(etPaid.getText().toString()));
                    etPaid.setText(String.valueOf(cur + addV));
                }
            }});
            quickCashRow.addView(qb, mlp(0, dp(34), qi > 0 ? dp(6) : 0, dp(8), 0, 0, 1));
        }
        cashBox.addView(quickCashRow);
        tvChange = text("", 14.5f, ACCENT, true);
        tvChange.setPadding(0, dp(6), 0, 0);
        tvChange.setVisibility(View.GONE);
        cashBox.addView(tvChange);
        c3.addView(cashBox, mlp(-1, -2, 0, dp(10), 0, 0));

        // 轉帳帳戶／LINE Pay 交易編號欄：選擇「轉帳」或「LINE Pay」時顯示
        transferBox = new LinearLayout(this);
        transferBox.setOrientation(LinearLayout.VERTICAL);
        tvTransferLabel = text("轉帳帳戶／後五碼", 12.5f, INK2, true);
        transferBox.addView(tvTransferLabel, mlp(-1, -2, 0, dp(2), 0, dp(4)));
        etTransferAcct = field(transferBox, null, "例：王小明 12345（選填）", InputType.TYPE_CLASS_TEXT);
        c3.addView(transferBox, mlp(-1, -2, 0, dp(10), 0, 0));

        etNote = field(c3, "備註", "選填", InputType.TYPE_CLASS_TEXT);

        // 底部純白高質感結帳列（與純白頁籤列自然銜接）
        outer.addView(divider(), new LinearLayout.LayoutParams(-1, 1));
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(SURFACE);
        bar.setPadding(dp(16), dp(10), dp(16), dp(10));
        LinearLayout tcol = new LinearLayout(this);
        tcol.setOrientation(LinearLayout.VERTICAL);
        tvSubHint = text("合計", 12, INK3, false);
        tvTotal = text("NT$ 0", 24, INK, true);
        tvTotal.setSingleLine(true);
        tvTotal.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tcol.addView(tvSubHint);
        tcol.addView(tvTotal);
        bar.addView(tcol, new LinearLayout.LayoutParams(0, -2, 1));

        btnClearCart = secondaryButton("清空");
        btnClearCart.setTextColor(DANGER);
        btnClearCart.setBackground(round(DANGER_BG, 10, BORDER));
        btnClearCart.setTextSize(13.5f);
        btnClearCart.setPadding(dp(12), 0, dp(12), 0);
        btnClearCart.setVisibility(View.GONE);
        btnClearCart.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            if (checkoutInFlight) return;
            qty.clear(); extras.clear();
            appliedCouponCode = ""; appliedCouponLabel = ""; appliedDiscount = 0;
            pendingAttendeeBadgeUid = "";
            if (etCoupon != null) etCoupon.setText("");
            if (tvCouponStatus != null) tvCouponStatus.setVisibility(View.GONE);
            if (etPaid != null) etPaid.setText("");
            if (etTransferAcct != null) etTransferAcct.setText("");
            if (etNote != null) etNote.setText("");
            updateAttendeeBadgeUi();
            rebuildChips();
            rebuildItems();
            toast("已清空購物車");
        }});
        bar.addView(btnClearCart, mlp(-2, dp(48), 0, 0, dp(8), 0));

        btnCheckout = primaryButton("結帳並列印");
        btnCheckout.setTextSize(15.5f);
        btnCheckout.setBackground(round(INK, 12, 0));
        btnCheckout.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { confirmCheckout(); } });
        bar.addView(btnCheckout, new LinearLayout.LayoutParams(dp(140), dp(48)));
        outer.addView(bar);

        styleMethods(mb);
        rebuildChips();
        rebuildItems();
        updateCashBox();
        updateTotals();
        return outer;
    }

    void styleMethods(Button[] bs) {
        for (Button b : bs) {
            boolean on = b.getText().toString().equals(method);
            b.setBackground(round(on ? SURFACE : Color.TRANSPARENT, 8, on ? BORDER : 0));
            b.setTextColor(on ? INK : INK2);
            b.setTypeface(Typeface.DEFAULT, on ? Typeface.BOLD : Typeface.NORMAL);
        }
    }

    void updateCashBox() {
        if (cashBox != null) cashBox.setVisibility("現金".equals(method) ? View.VISIBLE : View.GONE);
        boolean isTransfer = "轉帳".equals(method);
        boolean isLinePay = "LINE Pay".equals(method);
        if (transferBox != null) transferBox.setVisibility((isTransfer || isLinePay) ? View.VISIBLE : View.GONE);
        if (tvTransferLabel != null) tvTransferLabel.setText(isLinePay ? "LINE Pay 交易編號" : "轉帳帳戶／後五碼");
        if (etTransferAcct != null) etTransferAcct.setHint(isLinePay ? "例：2027031300123456（選填）" : "例：王小明 12345（選填）");
        updateChangeDisplay();
    }

    String curCatName() {
        if (curCat == categories.size() && !extras.isEmpty()) return "其他";
        return categories.isEmpty() ? "紀念品" : categories.get(Math.min(curCat, categories.size() - 1)).name;
    }

    void rebuildChips() {
        chipRow.removeAllViews();
        if (curCat > categories.size() || (curCat == categories.size() && extras.isEmpty())) curCat = 0;
        for (int i = 0; i < categories.size(); i++) {
            final int idx = i;
            AppCore.Category c = categories.get(i);
            int n = 0;
            for (Db.Line l : currentLines()) if (l.cat.equals(c.name)) n += l.qty;
            Button b = flatButton(n > 0 ? c.name + " · " + n : c.name);
            boolean on = i == curCat;
            b.setBackground(round(on ? INK : SURFACE, 999, on ? 0 : BORDER));
            b.setTextColor(on ? Color.WHITE : INK2);
            b.setTypeface(Typeface.DEFAULT, on ? Typeface.BOLD : Typeface.NORMAL);
            b.setTextSize(13f);
            b.setPadding(dp(14), 0, dp(14), 0);
            b.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { curCat = idx; rebuildChips(); rebuildItems(); } });
            chipRow.addView(b, mlp(-2, dp(36), 0, 0, dp(8), 0));
        }
        if (!extras.isEmpty()) {
            int extraQty = 0;
            for (Db.Line l : extras) extraQty += l.qty;
            final int extraIdx = categories.size();
            boolean on = curCat == extraIdx;
            Button bEx = flatButton(extraQty > 0 ? "其他 · " + extraQty : "其他");
            bEx.setBackground(round(on ? INK : SURFACE, 999, on ? 0 : BORDER));
            bEx.setTextColor(on ? Color.WHITE : INK2);
            bEx.setTypeface(Typeface.DEFAULT, on ? Typeface.BOLD : Typeface.NORMAL);
            bEx.setTextSize(13f);
            bEx.setPadding(dp(14), 0, dp(14), 0);
            bEx.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { curCat = extraIdx; rebuildChips(); rebuildItems(); } });
            chipRow.addView(bEx, mlp(-2, dp(36), 0, 0, dp(8), 0));
        }
        Button addOther = flatButton("＋ 其他");
        addOther.setTextSize(13f);
        addOther.setTextColor(INK);
        addOther.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        addOther.setBackground(round(SURFACE, 999, INK));
        addOther.setPadding(dp(14), 0, dp(14), 0);
        addOther.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { addExtraDialog(); } });
        chipRow.addView(addOther, mlp(-2, dp(36), 0, 0, 0, 0));
    }

    void rebuildItems() {
        itemList.removeAllViews();
        if (curCat > categories.size() || (curCat == categories.size() && extras.isEmpty())) curCat = 0;
        List<Db.Line> displayItems = new ArrayList<Db.Line>();
        List<Boolean> displayExtra = new ArrayList<Boolean>();
        if (curCat == categories.size() && !extras.isEmpty()) {
            for (Db.Line it : extras) {
                displayItems.add(it);
                displayExtra.add(Boolean.TRUE);
            }
        } else if (!categories.isEmpty()) {
            for (Db.Line it : categories.get(curCat).items) {
                displayItems.add(it);
                displayExtra.add(Boolean.FALSE);
            }
            for (Db.Line it : extras) {
                if (it.cat.equals(curCatName())) {
                    displayItems.add(it);
                    displayExtra.add(Boolean.TRUE);
                }
            }
        }
        if (displayItems.isEmpty()) {
            LinearLayout emptyC = card(itemList, null);
            emptyC.addView(text("尚未設定商品，請到「設定」新增。", 14, INK3, false));
        } else {
            for (int i = 0; i < displayItems.size(); i += 2) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setBaselineAligned(false);
                LinearLayout.LayoutParams rlp = mlp(-1, -2, 0, 0, 0, dp(10));
                row.addView(buildItemCard(displayItems.get(i), displayExtra.get(i).booleanValue()), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
                View spc = new View(this);
                row.addView(spc, new LinearLayout.LayoutParams(dp(10), dp(1)));
                if (i + 1 < displayItems.size()) {
                    row.addView(buildItemCard(displayItems.get(i + 1), displayExtra.get(i + 1).booleanValue()), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
                } else {
                    row.addView(new View(this), new LinearLayout.LayoutParams(0, dp(1), 1));
                }
                itemList.addView(row, rlp);
            }
        }
        updateTotals();
    }

    View buildItemCard(final Db.Line it, final boolean extra) {
        Integer remObj = extra ? null : remStock.get(it.key());
        final int rem = remObj == null ? -1 : remObj.intValue();
        final boolean soldOut = (rem == 0);
        int inQty = extra ? it.qty : getQty(it);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setMinimumHeight(dp(96));
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        card.setBackground(round(SURFACE, 14, inQty > 0 ? INK : BORDER));
        card.setAlpha(soldOut ? 0.5f : 1f);

        LinearLayout tapArea = new LinearLayout(this);
        tapArea.setOrientation(LinearLayout.VERTICAL);
        tapArea.addView(text(it.name + (extra ? "（其他）" : ""), 14f, soldOut ? INK3 : INK, true));

        LinearLayout priceRow = new LinearLayout(this);
        priceRow.setGravity(Gravity.CENTER_VERTICAL);
        priceRow.setPadding(0, dp(6), 0, 0);
        String priceStr = it.price == 0 ? "$0 兌換" : ("$" + ReceiptRenderer.fmt(it.price));
        TextView tvPrice = text(priceStr, 15f, it.price == 0 ? ACCENT : INK, true);
        tvPrice.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        priceRow.addView(tvPrice, new LinearLayout.LayoutParams(0, -2, 1));
        if (rem >= 0) {
            TextView tvRem = text(soldOut ? "已售完" : ("剩 " + rem), 11f, soldOut ? DANGER : (rem <= 5 ? WARN : INK3), true);
            priceRow.addView(tvRem);
        }
        tapArea.addView(priceRow);

        if (!extra && it.perBadgeLimit > 0) {
            TextView limTv = text("限領 " + it.perBadgeLimit + "（需名牌）", 11f, WARN, false);
            limTv.setPadding(0, dp(3), 0, 0);
            tapArea.addView(limTv);
        }

        if (!soldOut) {
            tapArea.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                if (checkoutInFlight) return;
                int cur = extra ? it.qty : getQty(it);
                if (rem >= 0 && cur + 1 > rem) { toast(it.name + " 庫存僅剩 " + rem); return; }
                if (extra) it.qty++; else qty.put(it.key(), cur + 1);
                rebuildChips();
                rebuildItems();
            }});
        }
        card.addView(tapArea, new LinearLayout.LayoutParams(-1, 0, 1));

        if (inQty > 0) {
            LinearLayout step = new LinearLayout(this);
            step.setOrientation(LinearLayout.HORIZONTAL);
            step.setGravity(Gravity.CENTER_VERTICAL);
            step.setBackground(round(SOFT, 8, 0));

            TextView minus = text(inQty == 1 ? "✕" : "−", 15f, inQty == 1 ? DANGER : INK, true);
            minus.setGravity(Gravity.CENTER);
            minus.setMinHeight(dp(36));
            minus.setPadding(0, dp(6), 0, dp(6));
            minus.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                if (checkoutInFlight) return;
                if (extra) {
                    it.qty--;
                    if (it.qty <= 0) extras.remove(it);
                } else {
                    int cur = getQty(it);
                    if (cur > 0) qty.put(it.key(), cur - 1);
                }
                rebuildChips();
                rebuildItems();
            }});

            TextView qtyTv = text(String.valueOf(inQty), 14f, INK, true);
            qtyTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            qtyTv.setGravity(Gravity.CENTER);

            TextView plus = text("+", 15f, soldOut ? INK3 : INK, true);
            plus.setGravity(Gravity.CENTER);
            plus.setMinHeight(dp(36));
            plus.setPadding(0, dp(6), 0, dp(6));
            if (!soldOut) {
                plus.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                    if (checkoutInFlight) return;
                    int cur = extra ? it.qty : getQty(it);
                    if (rem >= 0 && cur + 1 > rem) { toast(it.name + " 庫存僅剩 " + rem); return; }
                    if (extra) it.qty++; else qty.put(it.key(), cur + 1);
                    rebuildChips();
                    rebuildItems();
                }});
            }

            step.addView(minus, new LinearLayout.LayoutParams(0, -2, 1));
            step.addView(qtyTv, new LinearLayout.LayoutParams(0, -2, 1));
            step.addView(plus, new LinearLayout.LayoutParams(0, -2, 1));
            card.addView(step, mlp(-1, -2, 0, dp(8), 0, 0));
        }
        return card;
    }

    int getQty(Db.Line it) { Integer n = qty.get(it.key()); return n == null ? 0 : n; }

    void addExtraDialog() {
        if (checkoutInFlight) { toast("結帳入帳中，請稍候…"); return; }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        final EditText n = field(box, "品名", "商品名稱", InputType.TYPE_CLASS_TEXT);
        final EditText p = field(box, "單價（支援 0 元）", "0", InputType.TYPE_CLASS_NUMBER);
        trackDialog(new AlertDialog.Builder(this).setTitle("加入其他商品").setView(box)
                .setPositiveButton("加入", new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                    if (currentStaff == null) return;
                    String name = n.getText().toString().trim();
                    String ps = p.getText().toString().trim();
                    long parsed = -1L;
                    try { parsed = Long.parseLong(ps); } catch (Exception ignored) {}
                    if (name.length() == 0 || ps.length() == 0 || parsed < 0 || parsed > AppCore.MAX_ITEM_PRICE) {
                        toast("請輸入品名與有效金額（0 ～ " + AppCore.MAX_ITEM_PRICE + "）");
                        return;
                    }
                    extras.add(new Db.Line("其他", name, (int) parsed, 1));
                    curCat = categories.size();
                    rebuildChips(); rebuildItems();
                }}).setNegativeButton("取消", null).create()).show();
    }

    List<Db.Line> currentLines() {
        List<Db.Line> out = new ArrayList<Db.Line>();
        java.util.Set<String> seenCats = new java.util.HashSet<String>();
        for (AppCore.Category c : categories) {
            seenCats.add(c.name);
            for (Db.Line it : c.items) { int n = getQty(it); if (n > 0) out.add(new Db.Line(c.name, it.name, it.price, n, -1, 0, it.sku)); }
            for (Db.Line l : extras) if (l.qty > 0 && l.cat.equals(c.name)) out.add(new Db.Line(l.cat, l.name, l.price, l.qty));
        }
        for (Db.Line l : extras) {
            if (l.qty > 0 && !seenCats.contains(l.cat)) out.add(new Db.Line(l.cat, l.name, l.price, l.qty));
        }
        return out;
    }

    int currentSubtotal() { int t = 0; for (Db.Line l : currentLines()) t += l.amount(); return t; }

    void applyCouponFromInput() {
        String code = etCoupon.getText().toString().trim().toUpperCase(Locale.US);
        if (code.length() == 0) {
            appliedCouponCode = ""; appliedCouponLabel = ""; appliedDiscount = 0;
            tvCouponStatus.setVisibility(View.GONE);
            updateTotals();
            return;
        }
        AppCore.CouponResult cr = core.evalCoupon(code, currentSubtotal());
        tvCouponStatus.setVisibility(View.VISIBLE);
        if (!cr.ok) {
            appliedCouponCode = ""; appliedCouponLabel = ""; appliedDiscount = 0;
            tvCouponStatus.setText("✗ " + cr.error);
            tvCouponStatus.setTextColor(DANGER);
            tvCouponStatus.setBackground(round(DANGER_BG, 8, 0));
        } else if (cr.discount <= 0) {
            appliedCouponCode = ""; appliedCouponLabel = ""; appliedDiscount = 0;
            tvCouponStatus.setText("✗ " + cr.code + " 對此訂單無可折抵金額，請先加入有價商品或移除折扣碼");
            tvCouponStatus.setTextColor(DANGER);
            tvCouponStatus.setBackground(round(DANGER_BG, 8, 0));
        } else {
            appliedCouponCode = cr.code;
            appliedCouponLabel = cr.label;
            appliedDiscount = cr.discount;
            String lim = cr.maxUses > 0 ? ("（已用 " + cr.used + "/" + cr.maxUses + "）") : "";
            tvCouponStatus.setText("✓ " + cr.code + "（" + cr.label + "）折抵 -$" + ReceiptRenderer.fmt(cr.discount) + lim);
            tvCouponStatus.setTextColor(ACCENT);
            tvCouponStatus.setBackground(round(ACCENT_BG, 8, ACCENT_BORDER));
        }
        updateTotals();
    }

    int currentFinalTotal() {
        int sub = currentSubtotal();
        if (appliedCouponCode.length() > 0) {
            AppCore.CouponResult cr = core.evalCoupon(appliedCouponCode, sub);
            appliedDiscount = cr.ok ? cr.discount : 0;
        } else {
            appliedDiscount = 0;
        }
        return Math.max(0, sub - appliedDiscount);
    }

    void updateTotals() {
        if (tvTotal == null) return;
        List<Db.Line> ls = currentLines();
        int sub = 0, totalQty = 0;
        StringBuilder sb = new StringBuilder();
        for (Db.Line l : ls) {
            sub += l.amount();
            totalQty += l.qty;
            if (sb.length() > 0) sb.append("、");
            sb.append(l.name).append(l.qty > 1 ? "×" + l.qty : "");
        }
        int total = currentFinalTotal();
        if (appliedCouponCode.length() > 0 && tvCouponStatus != null) {
            if (appliedDiscount <= 0) {
                tvCouponStatus.setText("⚠ " + appliedCouponCode + " 目前無可折抵金額（結帳前請移除或加入有價商品）");
                tvCouponStatus.setTextColor(DANGER);
                tvCouponStatus.setBackground(round(DANGER_BG, 8, 0));
            } else {
                tvCouponStatus.setText("✓ " + appliedCouponCode + "（" + appliedCouponLabel + "）折抵 -$" + ReceiptRenderer.fmt(appliedDiscount));
                tvCouponStatus.setTextColor(ACCENT);
                tvCouponStatus.setBackground(round(ACCENT_BG, 8, ACCENT_BORDER));
            }
            tvCouponStatus.setVisibility(View.VISIBLE);
        }
        tvTotal.setText("NT$ " + ReceiptRenderer.fmt(total));
        tvTotal.setTextSize(total >= 100000 ? 17f : (total >= 10000 ? 18.5f : (total >= 1000 ? 20.5f : 23f)));
        if (tvSubHint != null) {
            if (appliedDiscount > 0) {
                tvSubHint.setText("共 " + totalQty + " 件 · 折 -$" + ReceiptRenderer.fmt(appliedDiscount));
                tvSubHint.setTextColor(ACCENT);
            } else {
                tvSubHint.setText(totalQty > 0 ? ("共 " + totalQty + " 件") : "合計");
                tvSubHint.setTextColor(INK3);
            }
        }
        if (tvSelected != null) {
            tvSelected.setText(ls.isEmpty() ? "" : "已選：" + sb);
            tvSelected.setVisibility(ls.isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (btnCheckout != null) {
            boolean empty = ls.isEmpty();
            btnCheckout.setEnabled(!checkoutInFlight);
            btnCheckout.setText(checkoutInFlight ? "入帳中…" : "結帳並列印");
            btnCheckout.setBackground(round((empty || checkoutInFlight) ? BORDER_STRONG : INK, 12, 0));
            btnCheckout.setTextColor((empty || checkoutInFlight) ? INK3 : Color.WHITE);
        }
        if (btnClearCart != null) {
            btnClearCart.setEnabled(!checkoutInFlight);
            btnClearCart.setVisibility(ls.isEmpty() ? View.GONE : View.VISIBLE);
        }
        updateChangeDisplay();
    }

    void setCheckoutInFlight(boolean busy) {
        checkoutInFlight = busy;
        if (btnCheckout != null) {
            btnCheckout.setEnabled(!busy);
            btnCheckout.setText(busy ? "入帳中…" : "結帳並列印");
        }
        if (btnClearCart != null) btnClearCart.setEnabled(!busy);
        if (btnClearBadge != null) btnClearBadge.setEnabled(!busy);
        if (etCoupon != null) etCoupon.setEnabled(!busy);
        if (etPaid != null) etPaid.setEnabled(!busy);
        if (etTransferAcct != null) etTransferAcct.setEnabled(!busy);
        if (etNote != null) etNote.setEnabled(!busy);
        updateTotals();
    }

    void updateChangeDisplay() {
        if (tvChange == null || etPaid == null) return;
        if (!"現金".equals(method)) { tvChange.setVisibility(View.GONE); return; }
        String raw = etPaid.getText().toString().trim();
        if (raw.length() == 0) {
            tvChange.setVisibility(View.GONE);
            return;
        }
        int total = currentFinalTotal();
        int paid = AppCore.toInt(raw);
        tvChange.setVisibility(View.VISIBLE);
        if (paid < total) {
            tvChange.setText("尚差 NT$ " + ReceiptRenderer.fmt(total - paid));
            tvChange.setTextColor(DANGER);
        } else {
            tvChange.setText("找零 NT$ " + ReceiptRenderer.fmt(paid - total));
            tvChange.setTextColor(ACCENT);
        }
    }

    void confirmCheckout() {
        if (checkoutInFlight) { toast("結帳入帳中，請稍候…"); return; }
        final List<Db.Line> lines = currentLines();
        if (lines.isEmpty()) { toast("請選擇紀念品項目"); return; }

        String rawCp = etCoupon.getText().toString().trim().toUpperCase(Locale.US);
        if (rawCp.length() > 0 && !rawCp.equals(appliedCouponCode)) {
            applyCouponFromInput();
            if (appliedCouponCode.length() == 0) { toast("折扣碼無效，請檢查或清除"); return; }
        }

        final int sub = currentSubtotal();
        final int disc = appliedDiscount;
        final int total = Math.max(0, sub - disc);
        int paidVal = 0, changeVal = 0;
        if ("現金".equals(method)) {
            String pRaw = etPaid.getText().toString().trim();
            if (pRaw.length() > 0) {
                paidVal = AppCore.toInt(pRaw);
                if (paidVal < total) { toast("實收金額不足（應收 NT$ " + total + "）"); return; }
                changeVal = paidVal - total;
            } else {
                paidVal = total;
                changeVal = 0;
            }
        }
        final int finalPaid = paidVal;
        final int finalChange = changeVal;

        StringBuilder sb = new StringBuilder();
        String last = null;
        for (Db.Line l : lines) {
            if (!l.cat.equals(last)) { sb.append("【").append(l.cat).append("】\n"); last = l.cat; }
            sb.append(l.name).append(l.qty > 1 ? " × " + l.qty : "").append("　$").append(ReceiptRenderer.fmt(l.amount())).append("\n");
        }
        if (disc > 0 || appliedCouponCode.length() > 0) {
            sb.append("\n小計 $").append(ReceiptRenderer.fmt(sub));
            sb.append("\n折扣碼 ").append(appliedCouponCode).append("　-$").append(ReceiptRenderer.fmt(disc));
        }
        boolean cashExact = "現金".equals(method) && etPaid.getText().toString().trim().length() == 0;
        sb.append("\n\n合計 NT$ ").append(ReceiptRenderer.fmt(total)).append("（").append(cashExact ? "現金・剛剛好" : method).append("）");
        if ("現金".equals(method) && !cashExact) {
            sb.append("\n實收 $").append(ReceiptRenderer.fmt(finalPaid)).append("　找零 $").append(ReceiptRenderer.fmt(finalChange));
        }
        final String transferAcct = (("轉帳".equals(method) || "LINE Pay".equals(method)) && etTransferAcct != null)
                ? etTransferAcct.getText().toString().trim() : "";
        if (transferAcct.length() > 0) {
            sb.append("LINE Pay".equals(method) ? "\n交易編號：" : "\n轉帳帳戶：").append(transferAcct);
        }
        if (pendingAttendeeBadgeUid != null && pendingAttendeeBadgeUid.length() == 14) {
            sb.append("\n會眾名牌：NTAG ****").append(pendingAttendeeBadgeUid.substring(10));
        }
        sb.append("\n班別：").append(core.currentShift()).append(" · 收銀台：").append(core.nb55TerminalName());

        final String orderKey = "nb55-" + core.randomHex(8);
        final String badgeUidSnap = pendingAttendeeBadgeUid;
        final String couponSnap = appliedCouponCode;
        final String methodSnap = method;
        final boolean[] submitted = {false};
        trackDialog(new AlertDialog.Builder(this).setTitle("確認結帳").setMessage(sb)
                .setPositiveButton("確認並列印", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        if (currentStaff == null) { toast("已逾時鎖定，請重新感應卡片登入"); return; }
                        if (checkoutInFlight || submitted[0]) return;
                        submitted[0] = true;
                        setCheckoutInFlight(true);
                        final int paidArg = "現金".equals(methodSnap) && etPaid.getText().toString().trim().length() > 0 ? finalPaid : 0;
                        final String noteSnap = etNote.getText().toString().trim();
                        final String actorSnap = staffName();
                        final String shiftSnap = core.currentShift();
                        final String termSnap = core.nb55TerminalName();
                        toast("結帳入帳中…");
                        dbExec.submit(new Runnable() {
                            @Override public void run() {
                                try {
                                    final AppCore.CheckoutOutcome outcome = core.createOrderAtomic(
                                            lines, methodSnap, couponSnap, paidArg,
                                            noteSnap, actorSnap, false, orderKey, badgeUidSnap,
                                            shiftSnap, termSnap, transferAcct);
                                    runOnUiThread(new Runnable() {
                                        @Override public void run() {
                                            setCheckoutInFlight(false);
                                            if (isFinishing() || isDestroyed()) return;
                                            reloadCatalogAndStock();
                                            clearCheckoutForm();
                                            if (!outcome.deduplicated) printOrder(outcome.order, false);
                                        }
                                    });
                                } catch (final Exception e) {
                                    runOnUiThread(new Runnable() {
                                        @Override public void run() {
                                            submitted[0] = false;
                                            setCheckoutInFlight(false);
                                            if (isFinishing() || isDestroyed()) return;
                                            toast(e.getMessage() != null ? e.getMessage() : "結帳失敗");
                                            reloadCatalogAndStock();
                                            rebuildItems();
                                        }
                                    });
                                }
                            }
                        });
                    }
                })
                .setNegativeButton("返回修改", null).create()).show();
    }

    void clearCheckoutForm() {
        qty.clear();
        extras.clear();
        appliedCouponCode = ""; appliedCouponLabel = ""; appliedDiscount = 0;
        pendingAttendeeBadgeUid = "";
        updateAttendeeBadgeUi();
        if (etCoupon != null) etCoupon.setText("");
        if (tvCouponStatus != null) tvCouponStatus.setVisibility(View.GONE);
        if (etPaid != null) etPaid.setText("");
        if (etTransferAcct != null) etTransferAcct.setText("");
        if (etNote != null) etNote.setText("");
        rebuildChips();
        rebuildItems();
    }

    void showPrintRetryDialog(final Db.Order o, final String label, final String customFooter, final String errMsg, final boolean stubAfter) {
        if (isFinishing() || isDestroyed()) return;
        trackDialog(new AlertDialog.Builder(this)
                .setTitle("列印失敗")
                .setMessage("訂單 " + o.no + " 已入帳，但「" + label + "」列印失敗：\n" + errMsg + "\n\n請檢查紙張或印表機後重試。")
                .setPositiveButton("立即重試", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        if (stubAfter) printOrder(o, false);
                        else printSingleCopy(o, label, customFooter);
                    }
                })
                .setNegativeButton("稍後補印", null)
                .create()).show();
    }

    void printSingleCopy(final Db.Order o, final String label, final String customFooter) {
        boolean needBt = printer.usesBtFor(AppCore.isStubLabel(label) ? printer.effectiveStubMode() : printer.getMode());
        if (needBt && !ensureBtPerm(new Runnable() { public void run() { printSingleCopy(o, label, customFooter); } })) return;
        toast("列印中… " + o.no);
        io.submit(new Runnable() { public void run() {
            try {
                Printer.PrintResult pr = core.printOrderAtomic(o, label, customFooter, null);
                int rc = pr.rc;
                final String note = pr.note;
                final String viaTag = Printer.viaLabel(pr.via);
                if (rc != 0) {
                    final String err = Printer.explain(rc);
                    runOnUiThread(new Runnable() { public void run() { showPrintRetryDialog(o, label, customFooter, err, false); } });
                } else {
                    final String okMsg = "已列印 " + o.no + "（" + label + "）" + (viaTag.length() > 0 ? "〔" + viaTag + "〕" : "") + note;
                    runOnUiThread(new Runnable() { public void run() { toast(okMsg); } });
                }
            } catch (final Exception e) {
                final String err = e.getMessage() != null ? e.getMessage() : "列印失敗";
                runOnUiThread(new Runnable() { public void run() { showPrintRetryDialog(o, label, customFooter, err, false); } });
            }
        }});
    }

    void printOrder(final Db.Order o, final boolean reprint) {
        final boolean stub = core.stubEnabled() && !reprint;
        if (printer.needsBtPermission(stub) && !ensureBtPerm(new Runnable() { public void run() { printOrder(o, reprint); } })) return;
        toast("列印中… " + o.no);
        io.submit(new Runnable() { public void run() {
            final String label = o.voided ? "作廢單" : (reprint ? "收執聯・補印" : "收執聯");
            try {
                Printer.PrintResult pr1 = core.printOrderAtomic(o, label, core.footer(), null);
                int rc = pr1.rc;
                final String note1 = pr1.note;
                final String via1 = pr1.via;
                if (rc != 0) {
                    final String err = Printer.explain(rc);
                    runOnUiThread(new Runnable() { public void run() { showPrintRetryDialog(o, label, core.footer(), err, stub); } });
                    return;
                }
                if (stub) {
                    if (printer.isSplitTarget(via1, printer.effectiveStubMode())) {
                        // 收執聯與存根聯分別在不同機器印出：立刻連續印出存根聯，免等撕紙！
                        try {
                            Printer.PrintResult pr2 = core.printOrderAtomic(o, "存根聯", "", null);
                            int rc2 = pr2.rc;
                            String note2 = pr2.note;
                            String via2 = pr2.via;
                            if (rc2 == 0) {
                                final String okMsg = "已分機列印 " + o.no + "（收執聯：" + Printer.viaLabel(via1) + "／存根聯：" + Printer.viaLabel(via2) + "）" + note1 + note2;
                                runOnUiThread(new Runnable() { public void run() { toast(okMsg); } });
                            } else {
                                final String err2 = Printer.explain(rc2);
                                runOnUiThread(new Runnable() { public void run() { showPrintRetryDialog(o, "存根聯", "", err2, false); } });
                            }
                        } catch (final Exception se) {
                            final String err2 = se.getMessage() != null ? se.getMessage() : "存根聯列印失敗";
                            runOnUiThread(new Runnable() { public void run() { showPrintRetryDialog(o, "存根聯", "", err2, false); } });
                        }
                    } else {
                        runOnUiThread(new Runnable() { public void run() {
                            if (note1.length() > 0) toast("已列印收執聯 " + o.no + note1);
                            askStub(o);
                        }});
                    }
                    return;
                }
                String viaTag = Printer.viaLabel(via1);
                final String okMsg = "已列印 " + o.no + (viaTag.length() > 0 ? "〔" + viaTag + "〕" : "") + note1;
                runOnUiThread(new Runnable() { public void run() { toast(okMsg); } });
            } catch (final Exception e) {
                final String err = e.getMessage() != null ? e.getMessage() : "列印失敗";
                runOnUiThread(new Runnable() { public void run() { showPrintRetryDialog(o, label, core.footer(), err, stub); } });
            }
        }});
    }

    void askStub(final Db.Order o) {
        if (isFinishing() || isDestroyed()) return;
        if (activeStubTick != null) { uiHandler.removeCallbacks(activeStubTick); activeStubTick = null; }
        final boolean[] done = {false};
        final int[] left = {10};
        final AlertDialog d = trackDialog(new AlertDialog.Builder(this).setTitle("收執聯已印出")
                .setMessage("請撕下收執聯交給會眾，再按確認印出存根聯。\n沒有操作的話 10 秒後自動列印，或點「略過」不列印。")
                .setCancelable(true)
                .setPositiveButton("列印存根聯（10）", null)
                .setNegativeButton("略過", new DialogInterface.OnClickListener() { public void onClick(DialogInterface di, int w) {
                    done[0] = true;
                    if (activeStubTick != null) { uiHandler.removeCallbacks(activeStubTick); activeStubTick = null; }
                }})
                .create());
        d.setOnCancelListener(new DialogInterface.OnCancelListener() { public void onCancel(DialogInterface di) {
            done[0] = true;
            if (activeStubTick != null) { uiHandler.removeCallbacks(activeStubTick); activeStubTick = null; }
        }});
        d.setOnDismissListener(new DialogInterface.OnDismissListener() { public void onDismiss(DialogInterface di) {
            done[0] = true;
            if (activeStubTick != null) { uiHandler.removeCallbacks(activeStubTick); activeStubTick = null; }
        }});
        final Runnable go = new Runnable() { public void run() {
            if (done[0] || isFinishing() || isDestroyed() || io.isShutdown()) return;
            done[0] = true;
            if (activeStubTick != null) { uiHandler.removeCallbacks(activeStubTick); activeStubTick = null; }
            if (d.isShowing()) { try { d.dismiss(); } catch (Exception ignored) {} }
            io.submit(new Runnable() { public void run() {
                try {
                    Printer.PrintResult pr = core.printOrderAtomic(o, "存根聯", "", null);
                    int rc = pr.rc;
                    final String note = pr.note;
                    if (rc != 0) {
                        final String err = Printer.explain(rc);
                        runOnUiThread(new Runnable() { public void run() { showPrintRetryDialog(o, "存根聯", "", err, false); } });
                    } else {
                        runOnUiThread(new Runnable() { public void run() { toast("已列印 " + o.no + "（收執聯＋存根聯）" + note); } });
                    }
                } catch (final Exception e) {
                    final String err = e.getMessage() != null ? e.getMessage() : "存根聯列印失敗";
                    runOnUiThread(new Runnable() { public void run() { showPrintRetryDialog(o, "存根聯", "", err, false); } });
                }
            }});
        }};
        d.setOnShowListener(new DialogInterface.OnShowListener() { public void onShow(DialogInterface di) {
            final Button b = d.getButton(AlertDialog.BUTTON_POSITIVE);
            b.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { go.run(); } });
            activeStubTick = new Runnable() { public void run() {
                if (done[0] || isFinishing() || isDestroyed()) return;
                left[0]--;
                if (left[0] <= 0) { go.run(); return; }
                b.setText("列印存根聯（" + left[0] + "）");
                uiHandler.postDelayed(this, 1000);
            }};
            uiHandler.postDelayed(activeStubTick, 1000);
        }});
        d.show();
    }

    // ======================= 紀錄 =======================

    View buildHistory(final String query) {
        lastHistoryQuery = query == null ? "" : query;
        LinearLayout col = column();
        ScrollView sv = new ScrollView(this);
        sv.addView(col);

        String curShift = core.currentShift();
        Db.OrderStats shiftStats = db.orderStatsForShift(curShift);
        Db.OrderStats allStats = db.orderStatsSince(0L);

        LinearLayout stats = new LinearLayout(this);
        stats.setBaselineAligned(false);
        stats.addView(statCard(curShift + " 營業", shiftStats.total, shiftStats.count + " 筆 · 現金 $" + ReceiptRenderer.fmt(shiftStats.cash), true), mlp(0, LinearLayout.LayoutParams.MATCH_PARENT, 0, 0, dp(5), 0, 1));
        stats.addView(statCard("全場累計", allStats.total, allStats.count + " 筆", false), mlp(0, LinearLayout.LayoutParams.MATCH_PARENT, dp(5), 0, 0, 0, 1));
        col.addView(stats, mlp(-1, -2, 0, 0, 0, dp(12)));

        LinearLayout c = card(col, null);
        final EditText search = field(c, null, "搜尋單號、品名、折扣碼、收銀員、帳戶、備註", InputType.TYPE_CLASS_TEXT);
        search.setText(query);
        LinearLayout br = new LinearLayout(this);
        Button bs = secondaryButton("搜尋");
        Button be = secondaryButton("匯出 CSV");
        br.addView(bs, mlp(0, dp(40), 0, dp(8), isAdminStaff() ? dp(5) : 0, 0, 1));
        if (isAdminStaff()) {
            br.addView(be, mlp(0, dp(40), dp(5), dp(8), 0, 0, 1));
        }
        c.addView(br);
        bs.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            content.removeAllViews(); content.addView(buildHistory(search.getText().toString()));
        }});
        be.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            String fn = "SITCON2027_紀念品訂單_" + new SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(new Date()) + ".csv";
            if (writeDownload(fn, core.buildAllOrdersCsv())) alert("已匯出", "檔案：Download/" + fn);
        }});

        List<Db.Order> list = db.query(query, 0, 300);
        if (list.isEmpty()) {
            LinearLayout emptyC = card(col, null);
            TextView emptyTv = text(query.length() > 0 ? ("查無符合「" + query + "」的訂單") : "尚無訂單紀錄", 13.5f, INK3, false);
            emptyTv.setGravity(Gravity.CENTER);
            emptyTv.setPadding(0, dp(16), 0, dp(16));
            emptyC.addView(emptyTv);
        }
        final SimpleDateFormat f = new SimpleDateFormat("MM/dd HH:mm", Locale.TAIWAN);
        for (final Db.Order o : list) {
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(round(o.voided ? DANGER_BG : SURFACE, 12, BORDER));
            row.setPadding(dp(14), dp(11), dp(14), dp(11));
            LinearLayout left = new LinearLayout(this);
            left.setOrientation(LinearLayout.VERTICAL);
            StringBuilder it = new StringBuilder();
            for (Db.Line l : o.lines) { if (it.length() > 0) it.append("、"); it.append(l.name).append(l.qty > 1 ? "×" + l.qty : ""); }

            LinearLayout topLine = new LinearLayout(this);
            topLine.setGravity(Gravity.CENTER_VERTICAL);
            TextView tvNo = text(o.no, 14.5f, o.voided ? INK3 : INK, true);
            tvNo.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            topLine.addView(tvNo);
            if (o.couponCode.length() > 0) {
                topLine.addView(pill(o.couponCode + " -$" + o.discount, ACCENT_BG, ACCENT, 0), mlp(-2, -2, dp(6), 0, 0, 0));
            }
            if (o.badgeHash != null && o.badgeHash.length() > 0) {
                topLine.addView(pill("名牌", SOFT, INK2, 0), mlp(-2, -2, dp(6), 0, 0, 0));
            }
            left.addView(topLine);
            left.addView(text(it.toString(), 13, INK2, false), mlp(-1, -2, 0, dp(3), 0, 0));
            String metaLine = f.format(new Date(o.ts)) + " · " + o.method
                    + (o.transferAccount != null && o.transferAccount.length() > 0 ? ("(" + o.transferAccount + ")") : "")
                    + (o.cashier.length() > 0 ? " · " + o.cashier : "");
            if (o.shift != null && o.shift.length() > 0) metaLine += " · " + o.shift;
            if (o.terminal != null && o.terminal.length() > 0) metaLine += "@" + o.terminal;
            if (o.voided && o.voidBy != null && o.voidBy.length() > 0) metaLine += " · 作廢：" + o.voidBy;
            left.addView(text(metaLine, 12, INK3, false), mlp(-1, -2, 0, dp(2), 0, 0));
            row.addView(left, mlp(0, -2, 0, 0, dp(10), 0, 1));

            TextView tvAmt = text(o.voided ? "作廢" : "$" + ReceiptRenderer.fmt(o.total), 17, o.voided ? DANGER : INK, true);
            tvAmt.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            row.addView(tvAmt);
            row.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { orderActions(o, query); } });
            col.addView(row, mlp(-1, -2, 0, 0, 0, dp(8)));
        }
        return sv;
    }

    void orderActions(final Db.Order o, final String query) {
        final boolean canVoid = !o.voided && isAdminStaff();
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(12), dp(18), dp(12));
        sv.addView(box);

        SimpleDateFormat df = new SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.TAIWAN);
        box.addView(text("單號：" + o.no + " · $" + ReceiptRenderer.fmt(o.total) + (o.voided ? " [已作廢]" : ""), 15f, o.voided ? DANGER : INK, true));
        box.addView(text("時間：" + df.format(new Date(o.ts)) + " · " + o.method, 12.5f, INK3, false));
        if (o.transferAccount != null && o.transferAccount.length() > 0) {
            box.addView(text("交易資訊：" + o.transferAccount, 12.5f, INK3, false));
        }
        String shTerm = (o.shift != null ? o.shift : "") + (o.terminal != null && o.terminal.length() > 0 ? (" · " + o.terminal) : "");
        if (shTerm.length() > 0) box.addView(text("班別／收銀台：" + shTerm, 12.5f, INK3, false));
        if (o.cashier != null && o.cashier.length() > 0) box.addView(text("收銀員：" + o.cashier, 12.5f, INK3, false));
        if (o.voided) {
            String vr = (o.voidReason != null && o.voidReason.length() > 0) ? ("（" + o.voidReason + "）") : "";
            box.addView(text("作廢人員：" + (o.voidBy != null && o.voidBy.length() > 0 ? o.voidBy : "管理員") + vr, 12.5f, DANGER, false));
        }

        if (!o.voided) {
            Button btnStub = secondaryButton("補印存根聯");
            btnStub.setTextSize(13f);
            btnStub.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { printStubOnly(o); } });
            box.addView(btnStub, mlp(-2, dp(36), 0, dp(8), 0, dp(6)));
        }

        final ImageView iv = new ImageView(this);
        iv.setAdjustViewBounds(true);
        iv.setBackgroundColor(Color.WHITE);
        iv.setPadding(dp(8), dp(8), dp(8), dp(8));
        box.addView(iv, mlp(-1, -2, 0, dp(6), 0, 0));

        final Bitmap[] previewHolder = new Bitmap[1];
        final boolean[] dismissed = {false};
        io.submit(new Runnable() { public void run() {
            try {
                final Bitmap bmp = ReceiptRenderer.render(o, o.voided ? "作廢單" : "收執聯", "SITCON 2027 紀念品", core.footer(), logoBw, core.testWatermarkEnabled(), printer.getDensity());
                runOnUiThread(new Runnable() { public void run() {
                    if (dismissed[0] || isFinishing() || isDestroyed()) {
                        if (bmp != null && !bmp.isRecycled()) bmp.recycle();
                        return;
                    }
                    previewHolder[0] = bmp;
                    if (bmp != null && !bmp.isRecycled()) iv.setImageBitmap(bmp);
                }});
            } catch (Exception ignored) {}
        }});

        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("訂單明細與收據預覽")
                .setView(sv)
                .setPositiveButton(o.voided ? "補印作廢單" : "補印收執聯", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        if (currentStaff == null) { toast("請先登入"); return; }
                        printOrder(o, true);
                    }
                })
                .setNegativeButton("關閉", null);
        if (canVoid) {
            b.setNeutralButton("作廢訂單", new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface d, int w) {
                    if (!isAdminStaff()) { toast("權限不足"); return; }
                    voidDialog(o, query);
                }
            });
        }
        AlertDialog dlg = trackDialog(b.create());
        dlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface dialog) {
                dismissed[0] = true;
                iv.setImageDrawable(null);
                if (previewHolder[0] != null && !previewHolder[0].isRecycled()) {
                    previewHolder[0].recycle();
                    previewHolder[0] = null;
                }
            }
        });
        dlg.show();
    }

    void printStubOnly(final Db.Order o) {
        if (currentStaff == null) { toast("請先登入"); return; }
        String sm = printer.effectiveStubMode();
        boolean needBt = Printer.MODE_BT.equals(sm) || Printer.MODE_AUTO.equals(sm);
        if (needBt && !ensureBtPerm(new Runnable() { public void run() { printStubOnly(o); } })) return;
        toast("補印存根聯中…");
        io.submit(new Runnable() { public void run() {
            try {
                Printer.PrintResult pr = core.printOrderAtomic(o, "存根聯", "", null);
                final String msg = pr.rc == 0 ? ("已補印存根聯 " + o.no + pr.note) : ("存根聯列印失敗：" + Printer.explain(pr.rc));
                runOnUiThread(new Runnable() { public void run() { toast(msg); } });
            } catch (final Exception e) {
                runOnUiThread(new Runnable() { public void run() { toast("存根聯列印失敗：" + e.getMessage()); } });
            }
        }});
    }

    void voidDialog(final Db.Order o, final String query) {
        if (!isAdminStaff()) { toast("權限不足"); return; }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        final EditText reason = field(box, "作廢原因", "選填", InputType.TYPE_CLASS_TEXT);
        trackDialog(new AlertDialog.Builder(this).setTitle("作廢 " + o.no + "？")
                .setMessage("作廢後將歸還庫存與折扣碼次數。")
                .setView(box)
                .setPositiveButton("作廢並列印", new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                    if (!isAdminStaff()) { toast("權限不足"); return; }
                    doVoid(o, reason.getText().toString().trim(), true, query);
                }})
                .setNeutralButton("只作廢", new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                    if (!isAdminStaff()) { toast("權限不足"); return; }
                    doVoid(o, reason.getText().toString().trim(), false, query);
                }})
                .setNegativeButton("取消", null).create()).show();
    }

    void doVoid(Db.Order o, String reason, boolean print, String query) {
        Db.Order voided;
        try {
            voided = core.voidOrderAtomic(o.id, reason, staffName(), "NB55");
        } catch (AppCore.CheckoutException ce) {
            toast(ce.getMessage() != null ? ce.getMessage() : "此訂單已作廢");
            return;
        }
        if (voided == null) {
            toast("找不到訂單");
            return;
        }
        reloadCatalogAndStock();
        if (print) printOrder(voided, true);
        toast("已作廢 " + voided.no + "（庫存與折扣碼已歸還）");
        content.removeAllViews(); content.addView(buildHistory(query));
    }

    // ======================= 結帳對帳報表 =======================

    void showReport() {
        curTab = 4;
        highlightBottomTab(4);
        if (!repAllTime && (repShift == null || repShift.trim().length() == 0)) {
            repShift = core.currentShift();
        }
        final String activeShift = repAllTime ? "" : repShift;
        final AppCore.Report r = core.buildShiftReport(activeShift, repTerminal);
        LinearLayout col = column();
        ScrollView sv = new ScrollView(this);
        sv.addView(col);

        LinearLayout mode = new LinearLayout(this);
        mode.setBackground(round(SOFT, 10, BORDER));
        mode.setPadding(dp(3), dp(3), dp(3), dp(3));
        Button bD = flatButton("依班別"), bA = flatButton("全場總表");
        Button[] mb = {bD, bA};
        for (int i = 0; i < 2; i++) {
            boolean on = (i == 1) == repAllTime;
            mb[i].setBackground(round(on ? SURFACE : Color.TRANSPARENT, 8, on ? BORDER : 0));
            mb[i].setTextColor(on ? INK : INK2);
            mb[i].setTypeface(Typeface.DEFAULT, on ? Typeface.BOLD : Typeface.NORMAL);
            mode.addView(mb[i], mlp(0, dp(38), 0, 0, 0, 0, 1));
        }
        bD.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { if (repAllTime) { repAllTime = false; lastReportCounted = ""; if (repShift.length() == 0) repShift = core.currentShift(); showReport(); } } });
        bA.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { if (!repAllTime) { repAllTime = true; lastReportCounted = ""; showReport(); } } });
        col.addView(mode, mlp(-1, -2, 0, 0, 0, dp(10)));

        // 班別快速切換列（依班別模式）
        if (!repAllTime) {
            HorizontalScrollView shScroll = new HorizontalScrollView(this);
            shScroll.setHorizontalScrollBarEnabled(false);
            LinearLayout shRow = new LinearLayout(this);
            for (final String sh : core.availableShifts()) {
                Button sb = flatButton(sh);
                boolean on = sh.equals(repShift);
                sb.setBackground(round(on ? INK : SOFT, 999, on ? 0 : BORDER));
                sb.setTextColor(on ? Color.WHITE : INK2);
                sb.setTypeface(Typeface.DEFAULT, on ? Typeface.BOLD : Typeface.NORMAL);
                sb.setTextSize(13f);
                sb.setPadding(dp(14), 0, dp(14), 0);
                sb.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { repShift = sh; lastReportCounted = ""; showReport(); } });
                shRow.addView(sb, mlp(-2, dp(34), 0, 0, dp(6), 0));
            }
            shScroll.addView(shRow);
            col.addView(shScroll, mlp(-1, -2, 0, 0, 0, dp(8)));
        }

        // 收銀台分帳篩選列（全部收銀台 / 個別收銀台）
        HorizontalScrollView tmScroll = new HorizontalScrollView(this);
        tmScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout tmRow = new LinearLayout(this);
        List<String> terms = new ArrayList<String>();
        terms.add("");
        terms.addAll(core.availableTerminals());
        for (final String tm : terms) {
            String lbl = tm.length() == 0 ? "全部收銀台" : tm;
            Button tb = flatButton(lbl);
            boolean on = tm.equals(repTerminal == null ? "" : repTerminal);
            tb.setBackground(round(on ? INK : SOFT, 999, on ? 0 : BORDER));
            tb.setTextColor(on ? Color.WHITE : INK2);
            tb.setTypeface(Typeface.DEFAULT, on ? Typeface.BOLD : Typeface.NORMAL);
            tb.setTextSize(12.5f);
            tb.setPadding(dp(12), 0, dp(12), 0);
            tb.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { repTerminal = tm; lastReportCounted = ""; showReport(); } });
            tmRow.addView(tb, mlp(-2, dp(32), 0, 0, dp(6), 0));
        }
        tmScroll.addView(tmRow);
        col.addView(tmScroll, mlp(-1, -2, 0, 0, 0, dp(8)));

        String rangeHint = r.firstNo.length() > 0 ? ("單號：" + r.firstNo + " ～ " + r.lastNo) : "尚無訂單";
        if (r.totalDiscount > 0 || !r.voided.isEmpty()) {
            rangeHint += " · 折抵 -$" + ReceiptRenderer.fmt(r.totalDiscount) + " · 作廢 " + r.voided.size() + " 筆";
        }
        TextView tvPer = text(rangeHint, 12.5f, INK3, false);
        col.addView(tvPer, mlp(-1, -2, dp(2), 0, 0, dp(8)));

        int[] cashBucket = r.byMethod.get("現金");
        int cashCnt = cashBucket != null ? cashBucket[0] : 0;
        LinearLayout stats = new LinearLayout(this);
        stats.addView(statCard("營業淨額", r.total, r.valid.size() + " 筆 · " + r.totalQty + " 件", false), mlp(0, -2, 0, 0, dp(5), 0, 1));
        stats.addView(statCard("現金應收", r.cashTotal, "現金 " + cashCnt + " 筆", false), mlp(0, -2, dp(5), 0, 0, 0, 1));
        col.addView(stats, mlp(-1, -2, 0, 0, 0, dp(12)));

        // 交班錢箱實盤對帳卡片
        LinearLayout cDrawer = card(col, "錢箱盤點");
        LinearLayout drRow = new LinearLayout(this);
        LinearLayout flCol = new LinearLayout(this); flCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout ctCol = new LinearLayout(this); ctCol.setOrientation(LinearLayout.VERTICAL);
        final EditText etFloat = field(flCol, "開攤零用金", "0", InputType.TYPE_CLASS_NUMBER);
        etFloat.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        int curFloat = core.cashFloat();
        if (curFloat > 0) etFloat.setText(String.valueOf(curFloat));
        if (!isAdminStaff()) {
            etFloat.setEnabled(false);
            etFloat.setFocusable(false);
        }
        final EditText etCounted = field(ctCol, "實點現金", "選填", InputType.TYPE_CLASS_NUMBER);
        etCounted.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        if (lastReportCounted.length() > 0) etCounted.setText(lastReportCounted);
        drRow.addView(flCol, mlp(0, -2, 0, 0, dp(5), 0, 1));
        drRow.addView(ctCol, mlp(0, -2, dp(5), 0, 0, 0, 1));
        cDrawer.addView(drRow);
        if (isAdminStaff()) {
            Button bSaveFloat = secondaryButton("儲存開攤零用金");
            bSaveFloat.setTextSize(12.5f);
            bSaveFloat.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                int fl = Math.max(0, AppCore.toInt(etFloat.getText().toString()));
                core.setCashFloat(fl);
                core.audit(staffName(), "NB55", "CASH_FLOAT", "開攤零用金設為 $" + fl);
                toast("開攤零用金已儲存：$" + ReceiptRenderer.fmt(fl));
            }});
            cDrawer.addView(bSaveFloat, mlp(-2, dp(34), 0, dp(8), 0, 0));
        }
        final TextView tvDrawerResult = text("", 13.5f, INK2, true);
        tvDrawerResult.setPadding(dp(10), dp(8), dp(10), dp(8));
        cDrawer.addView(tvDrawerResult, mlp(-1, -2, 0, dp(10), 0, 0));

        final Runnable updateDrawer = new Runnable() { public void run() {
            int fl = Math.max(0, AppCore.toInt(etFloat.getText().toString()));
            int expected = fl + r.cashTotal;
            String rawC = etCounted.getText().toString().trim();
            if (rawC.length() == 0) {
                tvDrawerResult.setText("錢箱應有現金：NT$ " + ReceiptRenderer.fmt(expected));
                tvDrawerResult.setTextColor(INK2);
                tvDrawerResult.setBackground(round(SOFT, 8, 0));
            } else {
                int counted = Math.max(0, AppCore.toInt(rawC));
                int diff = counted - expected;
                if (diff == 0) {
                    tvDrawerResult.setText("應有 $" + ReceiptRenderer.fmt(expected) + " · ✓ 帳實相符 ($0)");
                    tvDrawerResult.setTextColor(ACCENT);
                    tvDrawerResult.setBackground(round(ACCENT_BG, 8, ACCENT_BORDER));
                } else if (diff > 0) {
                    tvDrawerResult.setText("應有 $" + ReceiptRenderer.fmt(expected) + " · 溢款 +$" + ReceiptRenderer.fmt(diff));
                    tvDrawerResult.setTextColor(WARN);
                    tvDrawerResult.setBackground(round(WARN_BG, 8, 0));
                } else {
                    tvDrawerResult.setText("應有 $" + ReceiptRenderer.fmt(expected) + " · 短款 -$" + ReceiptRenderer.fmt(-diff));
                    tvDrawerResult.setTextColor(DANGER);
                    tvDrawerResult.setBackground(round(DANGER_BG, 8, 0));
                }
            }
        }};
        etFloat.addTextChangedListener(new SimpleWatcher() { void changed() { updateDrawer.run(); } });
        etCounted.addTextChangedListener(new SimpleWatcher() { void changed() {
            lastReportCounted = etCounted.getText().toString().trim();
            updateDrawer.run();
        }});
        updateDrawer.run();

        if (!r.all.isEmpty()) {
            if (!r.valid.isEmpty()) {
                LinearLayout cm = card(col, "付款方式");
                for (Map.Entry<String, int[]> e : r.byMethod.entrySet())
                    if (e.getValue()[0] > 0) cm.addView(row3(e.getKey(), e.getValue()[0] + " 筆", "$" + ReceiptRenderer.fmt(e.getValue()[1]), false));

                if (!r.byTerminal.isEmpty()) {
                    LinearLayout ct = card(col, "各收銀台彙總");
                    for (Map.Entry<String, int[]> e : r.byTerminal.entrySet())
                        ct.addView(row3(e.getKey(), e.getValue()[0] + " 筆 · 現金 $" + ReceiptRenderer.fmt(e.getValue()[2]), "$" + ReceiptRenderer.fmt(e.getValue()[1]), false));
                }

                if (!r.byCashier.isEmpty()) {
                    LinearLayout ccsh = card(col, "各收銀員彙總");
                    for (Map.Entry<String, int[]> e : r.byCashier.entrySet())
                        ccsh.addView(row3(e.getKey(), e.getValue()[0] + " 筆 · 現金 $" + ReceiptRenderer.fmt(e.getValue()[2]), "$" + ReceiptRenderer.fmt(e.getValue()[1]), false));
                }

                if (r.byShift.size() > 1) {
                    LinearLayout csh = card(col, "各班別彙總");
                    for (Map.Entry<String, int[]> e : r.byShift.entrySet())
                        csh.addView(row3(e.getKey(), e.getValue()[0] + " 筆 · 現金 $" + ReceiptRenderer.fmt(e.getValue()[2]), "$" + ReceiptRenderer.fmt(e.getValue()[1]), false));
                }

                if (!r.byCoupon.isEmpty()) {
                    LinearLayout cc = card(col, "折扣碼");
                    for (Map.Entry<String, int[]> e : r.byCoupon.entrySet())
                        cc.addView(row3(e.getKey(), "× " + e.getValue()[0], "-$" + ReceiptRenderer.fmt(e.getValue()[1]), false));
                }

                LinearLayout ce = card(col, "商品銷量與庫存");
                for (Map.Entry<String, Map<String, int[]>> e : r.byCategory.entrySet()) {
                    if (e.getValue().isEmpty()) continue;
                    ce.addView(row3(e.getKey(), "", "$" + ReceiptRenderer.fmt(AppCore.sumCategory(e.getValue())), true));
                    for (Map.Entry<String, int[]> it : e.getValue().entrySet()) {
                        String remStr = it.getValue()[2] >= 0 ? (" 剩" + it.getValue()[2]) : "";
                        ce.addView(row3("  " + it.getKey(), "×" + it.getValue()[0] + remStr, "$" + ReceiptRenderer.fmt(it.getValue()[1]), false));
                    }
                }

                if (!r.shiftDetails.isEmpty()) {
                    LinearLayout csd = card(col, "各班別結帳細項（依人員 → 時間）");
                    SimpleDateFormat dtf = new SimpleDateFormat("HH:mm", Locale.TAIWAN);
                    for (Map.Entry<String, List<Db.Order>> se : r.shiftDetails.entrySet()) {
                        List<Db.Order> sOrders = se.getValue();
                        if (sOrders == null || sOrders.isEmpty()) continue;
                        int[] st = r.byShift.get(se.getKey());
                        csd.addView(row3("■ " + se.getKey() + "（" + sOrders.size() + " 筆）", "", st != null ? ("$" + ReceiptRenderer.fmt(st[1])) : "", true));
                        String lastCashier = null;
                        for (Db.Order o : sOrders) {
                            String cName = (o.cashier == null || o.cashier.trim().length() == 0) ? "未指定" : o.cashier.trim();
                            if (!cName.equals(lastCashier)) {
                                csd.addView(text("  ▸ " + cName, 13, INK, true), mlp(-1, -2, 0, dp(4), 0, dp(2)));
                                lastCashier = cName;
                            }
                            String extra = "";
                            if (("轉帳".equals(o.method) || "LINE Pay".equals(o.method)) && o.transferAccount != null && o.transferAccount.length() > 0) {
                                extra += ("LINE Pay".equals(o.method) ? "交易編號:" : "帳戶:") + o.transferAccount;
                            }
                            if (o.note != null && o.note.length() > 0) {
                                if (extra.length() > 0) extra += " / ";
                                extra += o.note;
                            }
                            csd.addView(row3("  " + dtf.format(new Date(o.ts)) + " " + o.method, extra, "$" + ReceiptRenderer.fmt(o.total), false));
                        }
                    }
                }
            }
            if (!r.voided.isEmpty()) {
                LinearLayout cv = card(col, "作廢訂單（" + r.voided.size() + " 筆）");
                for (Db.Order x : r.voided) {
                    String vBy = (x.voidBy != null && x.voidBy.trim().length() > 0) ? x.voidBy.trim() : "未記錄";
                    String meta = "作廢人員：" + vBy
                            + (x.voidReason != null && x.voidReason.trim().length() > 0 ? (" · " + x.voidReason.trim()) : "");
                    String noLbl = (x.shift != null && x.shift.trim().length() > 0 ? ("[" + x.shift.trim() + "] ") : "") + x.no;
                    cv.addView(row3(noLbl, meta, "$" + ReceiptRenderer.fmt(x.total), false));
                }
            }
        }

        LinearLayout br = new LinearLayout(this);
        Button bp = primaryButton("列印報表");
        Button bx = secondaryButton("匯出 CSV");
        br.addView(bp, mlp(0, dp(46), 0, 0, isAdminStaff() ? dp(6) : 0, 0, 1));
        if (isAdminStaff()) {
            br.addView(bx, mlp(0, dp(46), dp(6), 0, 0, 0, 1));
        }
        col.addView(br, mlp(-1, -2, 0, 0, 0, dp(6)));

        bp.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            int fl = isAdminStaff() ? Math.max(0, AppCore.toInt(etFloat.getText().toString())) : core.cashFloat();
            if (isAdminStaff() && fl != core.cashFloat()) {
                core.setCashFloat(fl);
                core.audit(staffName(), "NB55", "CASH_FLOAT", "開攤零用金設為 $" + fl);
            }
            String rawC = etCounted.getText().toString().trim();
            int counted = rawC.length() > 0 ? Math.max(0, AppCore.toInt(rawC)) : -1;
            printReport(r, fl, counted);
        }});
        bx.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            String tag = AppCore.sanitizeFileTag((repAllTime ? "ALL" : activeShift) + (repTerminal.length() > 0 ? ("_" + repTerminal) : ""));
            String fn = "SITCON2027_紀念品明細_" + tag + ".csv";
            if (writeDownload(fn, core.buildDetailCsv(r.all))) alert("已匯出", "檔案：Download/" + fn);
        }});

        content.removeAllViews();
        content.addView(sv);
    }

    void printReport(final AppCore.Report r, final int openFloat, final int countedCash) {
        if (printer.useBt() && !ensureBtPerm(new Runnable() { public void run() { printReport(r, openFloat, countedCash); } })) return;
        toast("列印報表中…");
        io.submit(new Runnable() { public void run() {
            String msg;
            boolean ok = false;
            try {
                Printer.PrintResult pr = core.printReportAtomic(r, staffName(), openFloat, countedCash, null);
                int rc = pr.rc;
                String note = pr.note;
                ok = (rc == 0);
                msg = ok ? ("報表已列印" + note) : Printer.explain(rc);
            } catch (Exception e) { msg = "列印失敗：" + e.getMessage(); }
            final String m = msg;
            final boolean printedOk = ok;
            runOnUiThread(new Runnable() { public void run() {
                toast(m);
                boolean canHandover = printedOk && !r.allTime && isAdminStaff() && !isFinishing()
                        && core.currentShift().equals(r.shiftFilter)
                        && (r.terminalFilter == null || r.terminalFilter.length() == 0);
                if (canHandover) askHandoverShift();
            }});
        }});
    }

    void askHandoverShift() {
        final String cur = core.currentShift();
        final String next = core.nextShiftName(cur);
        trackDialog(new AlertDialog.Builder(this)
                .setTitle("報表已列印，是否交班？")
                .setMessage("目前班別為「" + cur + "」。\n確認交班後，所有收銀台將自動切換為「" + next + "」。")
                .setPositiveButton("確認交班（切至 " + next + "）", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
                        String switched = core.handoverShift(staffName(), "NB55");
                        repShift = switched;
                        lastReportCounted = "";
                        toast("✓ 已交班：" + cur + " → " + switched);
                        if (curTab == 4) showReport();
                    }
                })
                .setNegativeButton("先不交班", null)
                .show());
    }

    // ======================= 設定 =======================

    View buildSettings() {
        LinearLayout col = column();
        ScrollView sv = new ScrollView(this);
        sv.addView(col);

        if (!isAdminStaff()) {
            LinearLayout cNotice = card(col, "收銀員權限說明");
            cNotice.addView(text("目前登入身分：" + staffName() + "（收銀員）", 14.5f, INK, true));
            cNotice.addView(text("收銀員可執行結帳、列印、查單與對帳。商品定價、作廢訂單、匯出 CSV、交班切換、修改零用金、網頁主機、外部 API、備份還原與人員卡片管理須由攤位管理員刷卡操作。", 13, INK2, false),
                    mlp(-1, -2, 0, dp(6), 0, 0));

            LinearLayout cPrt = card(col, "印表機狀態");
            final TextView tvSt = text(printer.statusSummary(), 13.5f, INK2, false);
            cPrt.addView(tvSt, mlp(-1, -2, 0, 0, 0, dp(10)));
            Button bTest = secondaryButton("測試列印");
            bTest.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                Db.Order o = new Db.Order();
                o.no = core.prefix() + "-TEST";
                o.ts = System.currentTimeMillis();
                o.method = "現金";
                o.cashier = staffName();
                o.lines.add(new Db.Line("周邊小物", "主題 42 貼紙組", 100, 1));
                o.subtotal = 100; o.couponCode = "SITCON42"; o.discount = 42;
                o.total = 58; o.paid = 100; o.changeAmt = 42;
                printOrder(o, false);
            }});
            cPrt.addView(bTest, mlp(-1, dp(44), 0, 0, 0, 0));
            settingsSyncRefresher = new Runnable() { public void run() { tvSt.setText(printer.statusSummary()); } };
            return sv;
        }

        final boolean[] stub = {core.stubEnabled()};
        final Runnable[] refreshPrtHolder = new Runnable[1];

        // 1. 印表機分流與墨水濃度卡片
        LinearLayout cp = card(col, "印表機與濃度");
        final TextView tvPrtStatus = text(printer.statusSummary(), 13, INK2, false);
        tvPrtStatus.setPadding(0, 0, 0, dp(10));
        cp.addView(tvPrtStatus);

        // 收執聯印表機
        cp.addView(text("收執聯", 12.5f, INK2, true), mlp(-1, -2, 0, 0, 0, dp(5)));
        LinearLayout pmTrack = new LinearLayout(this);
        pmTrack.setBackground(round(SOFT, 10, BORDER));
        pmTrack.setPadding(dp(3), dp(3), dp(3), dp(3));
        final String[] pModes = {Printer.MODE_AUTO, Printer.MODE_BT, Printer.MODE_NB55};
        final String[] pLabels = {"自動(B1)", "藍牙", "NB55 內建"};
        final Button[] pmBtns = new Button[3];
        for (int i = 0; i < 3; i++) {
            final String m = pModes[i];
            pmBtns[i] = flatButton(pLabels[i]);
            pmBtns[i].setSingleLine(true);
            pmBtns[i].setTextSize(12.5f);
            pmBtns[i].setPadding(dp(2), 0, dp(2), 0);
            pmBtns[i].setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                printer.setMode(m);
                if (refreshPrtHolder[0] != null) refreshPrtHolder[0].run();
            }});
            pmTrack.addView(pmBtns[i], mlp(0, dp(36), 0, 0, 0, 0, 1));
        }
        cp.addView(pmTrack, mlp(-1, -2, 0, 0, 0, dp(12)));

        // 存根聯印表機
        cp.addView(text("存根聯", 12.5f, INK2, true), mlp(-1, -2, 0, 0, 0, dp(5)));
        LinearLayout smTrack = new LinearLayout(this);
        smTrack.setBackground(round(SOFT, 10, BORDER));
        smTrack.setPadding(dp(3), dp(3), dp(3), dp(3));
        final String[] sModes = {Printer.MODE_SAME, Printer.MODE_NB55, Printer.MODE_BT, Printer.MODE_AUTO};
        final String[] sLabels = {"同收執聯", "NB55", "藍牙", "自動"};
        final Button[] smBtns = new Button[4];
        for (int i = 0; i < 4; i++) {
            final String m = sModes[i];
            smBtns[i] = flatButton(sLabels[i]);
            smBtns[i].setSingleLine(true);
            smBtns[i].setTextSize(12.5f);
            smBtns[i].setPadding(dp(2), 0, dp(2), 0);
            smBtns[i].setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                printer.setStubMode(m);
                if (refreshPrtHolder[0] != null) refreshPrtHolder[0].run();
            }});
            smTrack.addView(smBtns[i], mlp(0, dp(36), 0, 0, 0, 0, 1));
        }
        cp.addView(smTrack, mlp(-1, -2, 0, 0, 0, dp(8)));

        final TextView tvRouteHint = text("", 12.5f, INK2, false);
        tvRouteHint.setPadding(dp(10), dp(7), dp(10), dp(7));
        cp.addView(tvRouteHint, mlp(-1, -2, 0, 0, 0, dp(12)));

        // 5 段墨水濃度
        cp.addView(text("墨水濃度", 12.5f, INK2, true), mlp(-1, -2, 0, 0, 0, dp(5)));
        LinearLayout dnTrack = new LinearLayout(this);
        dnTrack.setBackground(round(SOFT, 10, BORDER));
        dnTrack.setPadding(dp(3), dp(3), dp(3), dp(3));
        final String[] dLabels = {"1極淡", "2偏淡", "3標準", "4偏濃", "5極濃"};
        final Button[] dnBtns = new Button[5];
        for (int i = 0; i < 5; i++) {
            final int level = i + 1;
            dnBtns[i] = flatButton(dLabels[i]);
            dnBtns[i].setSingleLine(true);
            dnBtns[i].setTextSize(11.5f);
            dnBtns[i].setPadding(0, 0, 0, 0);
            dnBtns[i].setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                printer.setDensity(level);
                if (refreshPrtHolder[0] != null) refreshPrtHolder[0].run();
                toast("濃度：" + Printer.densityLabel(level));
            }});
            dnTrack.addView(dnBtns[i], mlp(0, dp(36), 0, 0, 0, 0, 1));
        }
        cp.addView(dnTrack, mlp(-1, -2, 0, 0, 0, dp(12)));

        // B1 出單提示音（ESC B，需新版 B1 receipt 韌體；只對 B1 藍牙出單機生效）
        LinearLayout beepRow = new LinearLayout(this);
        final Button bB1Beep = secondaryButton("");
        final Button bB1BeepTest = secondaryButton("測試蜂鳴器");
        bB1Beep.setSingleLine(true); bB1Beep.setTextSize(13f);
        bB1BeepTest.setSingleLine(true); bB1BeepTest.setTextSize(13f);
        beepRow.addView(bB1Beep, mlp(0, dp(42), 0, 0, dp(4), 0, 2));
        beepRow.addView(bB1BeepTest, mlp(0, dp(42), dp(4), 0, 0, 0, 1));
        cp.addView(beepRow);
        cp.addView(text("B1 收到整張收據時嗶一聲（約開始出紙時），需新版 B1 receipt 韌體；NB55 內建與其他出單機不受影響。", 11.5f, INK3, false),
                mlp(-1, -2, 0, dp(4), 0, dp(12)));

        LinearLayout btActRow = new LinearLayout(this);
        final Button bBtConn = secondaryButton("連線藍牙");
        final Button bBtDisc = secondaryButton("中斷藍牙");
        final Button bBtPick = secondaryButton("選擇藍牙");
        bBtConn.setSingleLine(true); bBtConn.setTextSize(13f);
        bBtDisc.setSingleLine(true); bBtDisc.setTextSize(13f);
        bBtPick.setSingleLine(true); bBtPick.setTextSize(13f);
        btActRow.addView(bBtConn, mlp(0, dp(42), 0, 0, dp(4), 0, 1));
        btActRow.addView(bBtDisc, mlp(0, dp(42), dp(4), 0, dp(4), 0, 1));
        btActRow.addView(bBtPick, mlp(0, dp(42), dp(4), 0, 0, 0, 1));
        cp.addView(btActRow);

        final Runnable refreshPrtUi = new Runnable() { public void run() {
            String curM = printer.getMode();
            for (int i = 0; i < 3; i++) {
                boolean on = pModes[i].equals(curM);
                pmBtns[i].setBackground(round(on ? SURFACE : Color.TRANSPARENT, 8, on ? BORDER : 0));
                pmBtns[i].setTextColor(on ? INK : INK2);
                pmBtns[i].setTypeface(Typeface.DEFAULT, on ? Typeface.BOLD : Typeface.NORMAL);
            }
            String curS = printer.getStubMode();
            for (int i = 0; i < 4; i++) {
                boolean on = sModes[i].equals(curS);
                smBtns[i].setBackground(round(on ? SURFACE : Color.TRANSPARENT, 8, on ? BORDER : 0));
                smBtns[i].setTextColor(on ? INK : INK2);
                smBtns[i].setTypeface(Typeface.DEFAULT, on ? Typeface.BOLD : Typeface.NORMAL);
            }
            int curD = printer.getDensity();
            for (int i = 0; i < 5; i++) {
                boolean on = (i + 1) == curD;
                dnBtns[i].setBackground(round(on ? SURFACE : Color.TRANSPARENT, 8, on ? BORDER : 0));
                dnBtns[i].setTextColor(on ? INK : INK2);
                dnBtns[i].setTypeface(Typeface.DEFAULT, on ? Typeface.BOLD : Typeface.NORMAL);
            }
            boolean beepOn = printer.isB1BeepEnabled();
            bB1Beep.setText(beepOn ? "B1 出單提示音：開啟" : "B1 出單提示音：關閉");
            bB1Beep.setTextColor(beepOn ? ACCENT : INK);
            bB1Beep.setBackground(round(beepOn ? ACCENT_BG : SOFT, 10, beepOn ? ACCENT_BORDER : BORDER));
            tvPrtStatus.setText(printer.statusSummary());
            boolean btOn = printer.isBtConnected();
            bBtDisc.setEnabled(btOn);
            bBtDisc.setTextColor(btOn ? DANGER : INK3);
            bBtDisc.setBackground(round(btOn ? DANGER_BG : SOFT, 10, BORDER));
            if (printer.isSplitConfigured()) {
                if (stub[0]) {
                    tvRouteHint.setText("✓ 雙機分流：" + printer.routingSummary(true));
                    tvRouteHint.setTextColor(ACCENT);
                    tvRouteHint.setBackground(round(ACCENT_BG, 8, ACCENT_BORDER));
                } else {
                    tvRouteHint.setText("請開啟下方「雙聯出單」才會印出存根聯");
                    tvRouteHint.setTextColor(WARN);
                    tvRouteHint.setBackground(round(WARN_BG, 8, 0));
                }
            } else {
                tvRouteHint.setText(printer.routingSummary(stub[0]));
                tvRouteHint.setTextColor(INK2);
                tvRouteHint.setBackground(round(SOFT, 8, 0));
            }
        }};
        refreshPrtHolder[0] = refreshPrtUi;

        final Runnable connectBt = new Runnable() { public void run() {
            bBtConn.setEnabled(false); bBtDisc.setEnabled(false); bBtPick.setEnabled(false);
            tvPrtStatus.setText("正在連線經典藍牙 SPP…");
            io.submit(new Runnable() { public void run() {
                String res;
                try { res = printer.connectBt(null, null); } catch (Exception e) { res = "藍牙連線失敗：" + e.getMessage(); }
                final String fm = res;
                runOnUiThread(new Runnable() { public void run() {
                    bBtConn.setEnabled(true); bBtPick.setEnabled(true);
                    refreshPrtUi.run();
                    tvPrtStatus.setText(fm);
                    toast(fm);
                }});
            }});
        }};
        bB1Beep.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            boolean on = !printer.isB1BeepEnabled();
            printer.setB1BeepEnabled(on);
            refreshPrtUi.run();
            toast(on ? "已開啟 B1 出單提示音" : "已關閉 B1 出單提示音");
        }});
        bB1BeepTest.setOnClickListener(new View.OnClickListener() { public void onClick(final View v) {
            if (!ensureBtPerm(new Runnable() { public void run() { onClick(v); } })) return;
            bB1BeepTest.setEnabled(false);
            io.submit(new Runnable() { public void run() {
                String res;
                try {
                    String dev = printer.testB1Beep(Printer.MODE_BT);
                    core.audit(staffName(), "NB55", "PRINTER_TEST_BEEP", dev);
                    res = "已讓 " + dev + " 響一聲（沒聽到請確認 B1 為新版 receipt 韌體）";
                } catch (Exception e) {
                    res = "測試蜂鳴器失敗：" + e.getMessage();
                }
                final String fm = res;
                runOnUiThread(new Runnable() { public void run() {
                    bB1BeepTest.setEnabled(true);
                    refreshPrtUi.run();
                    toast(fm);
                }});
            }});
        }});
        bBtConn.setOnClickListener(new View.OnClickListener() { public void onClick(final View v) {
            if (!ensureBtPerm(new Runnable() { public void run() { onClick(v); } })) return;
            connectBt.run();
        }});
        bBtDisc.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            printer.disconnectBt();
            refreshPrtUi.run();
            toast("已中斷藍牙連線");
        }});
        bBtPick.setOnClickListener(new View.OnClickListener() { public void onClick(final View v) {
            if (!ensureBtPerm(new Runnable() { public void run() { onClick(v); } })) return;
            try {
                final List<EscPosBtPrinter.PairedDevice> devs = printer.listPairedBtDevices();
                if (devs.isEmpty()) { alert("找不到已配對裝置", "請先到 Android 系統藍牙配對 B1-* 或商用出單機。"); return; }
                String[] labels = new String[devs.size()];
                for (int i = 0; i < devs.size(); i++) labels[i] = devs.get(i).name + "\n" + devs.get(i).address;
                trackDialog(new AlertDialog.Builder(MainActivity.this).setTitle("選擇已配對的經典藍牙印表機")
                        .setItems(labels, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int which) {
                            if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
                            EscPosBtPrinter.PairedDevice pick = devs.get(which);
                            printer.setSavedBtDevice(pick.address, pick.name);
                            refreshPrtUi.run();
                            connectBt.run();
                        }}).setNegativeButton("取消", null).create()).show();
            } catch (Exception e) { toast("讀取失敗：" + e.getMessage()); }
        }});

        // 2. 收據選項卡片
        LinearLayout c3 = card(col, "收據選項");
        final Button bStub = secondaryButton("");
        final Runnable rs = new Runnable() { public void run() {
            bStub.setText(stub[0] ? "雙聯出單：收執聯＋存根聯" : "單聯出單：僅收執聯");
            bStub.setTextColor(stub[0] ? ACCENT : INK);
            bStub.setBackground(round(stub[0] ? ACCENT_BG : SOFT, 10, stub[0] ? ACCENT_BORDER : BORDER));
            if (refreshPrtHolder[0] != null) refreshPrtHolder[0].run();
        }};
        rs.run();
        bStub.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            stub[0] = !stub[0];
            sp.edit().putBoolean("stub", stub[0]).apply();
            rs.run();
            core.notifyDataChanged(AppCore.REV_SETTINGS);
        }});
        c3.addView(bStub, mlp(-1, dp(42), 0, 0, 0, dp(8)));

        final boolean[] wmTest = {core.testWatermarkEnabled()};
        final Button bWm = secondaryButton("");
        final Runnable rwm = new Runnable() { public void run() {
            bWm.setText(wmTest[0] ? "測試浮水印：開啟" : "測試浮水印：關閉");
            bWm.setTextColor(wmTest[0] ? DANGER : INK);
            bWm.setBackground(round(wmTest[0] ? DANGER_BG : SOFT, 10, BORDER));
        }};
        rwm.run();
        bWm.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            wmTest[0] = !wmTest[0];
            sp.edit().putBoolean("watermark_test", wmTest[0]).apply();
            rwm.run();
            core.notifyDataChanged(AppCore.REV_SETTINGS);
        }});
        c3.addView(bWm, mlp(-1, dp(42), 0, 0, 0, dp(8)));

        final boolean[] keepAwake = {sp.getBoolean("keep_awake", true)};
        final Button bAwake = secondaryButton("");
        final Runnable raw = new Runnable() { public void run() {
            bAwake.setText(keepAwake[0] ? "收銀時保持螢幕常亮：開啟" : "收銀時保持螢幕常亮：關閉");
            bAwake.setTextColor(keepAwake[0] ? ACCENT : INK);
            bAwake.setBackground(round(keepAwake[0] ? ACCENT_BG : SOFT, 10, keepAwake[0] ? ACCENT_BORDER : BORDER));
        }};
        raw.run();
        bAwake.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            keepAwake[0] = !keepAwake[0];
            sp.edit().putBoolean("keep_awake", keepAwake[0]).apply();
            raw.run();
            updateKeepScreenOn();
        }});
        c3.addView(bAwake, mlp(-1, dp(42), 0, 0, 0, dp(2)));

        final EditText etFooter = field(c3, "收據頁尾", "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etFooter.setText(core.footer());

        Button test = secondaryButton("測試列印");
        test.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            Db.Order o = new Db.Order();
            o.no = core.prefix() + "-TEST";
            o.ts = System.currentTimeMillis();
            o.method = "現金";
            o.cashier = staffName();
            o.lines.add(new Db.Line("周邊小物", "主題 42 貼紙組", 100, 1));
            o.subtotal = 100; o.couponCode = "SITCON42"; o.discount = 42;
            o.total = 58; o.paid = 100; o.changeAmt = 42;
            printOrder(o, false);
        }});
        c3.addView(test, mlp(-1, dp(44), 0, dp(12), 0, 0));

        // 3. 網頁主機卡片（預設關閉）
        LinearLayout cw = card(col, "網頁主機");
        final TextView tvWebStatus = text("", 13.5f, INK2, true);
        tvWebStatus.setPadding(0, 0, 0, dp(10));
        tvWebStatus.setTextIsSelectable(true);
        cw.addView(tvWebStatus);

        final LinearLayout webLoginBox = new LinearLayout(this);
        webLoginBox.setOrientation(LinearLayout.VERTICAL);
        webLoginBox.setBackground(round(ACCENT_BG, 10, ACCENT_BORDER));
        webLoginBox.setPadding(dp(14), dp(12), dp(14), dp(12));
        final TextView tvWebLoginTitle = text("", 15, ACCENT, true);
        final TextView tvWebLoginSub = text("", 12.5f, INK2, false);
        tvWebLoginSub.setPadding(0, dp(4), 0, 0);
        webLoginBox.addView(tvWebLoginTitle);
        webLoginBox.addView(tvWebLoginSub);
        webLoginBox.setVisibility(View.GONE);
        webLoginBox.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            final List<AppCore.PendingWebLogin> pends = core.getPendingWebLogins();
            if (pends.isEmpty()) {
                toast("目前沒有等待登入的網頁請求");
                if (webHostCardRefresher != null) webHostCardRefresher.run();
            } else if (pends.size() == 1) {
                showWebVerify(pends.get(0));
            } else {
                String[] labels = new String[pends.size()];
                for (int i = 0; i < pends.size(); i++) {
                    AppCore.PendingWebLogin p = pends.get(i);
                    labels[i] = "驗證碼 " + p.code + (p.clientIp.length() > 0 ? (" · " + p.clientIp) : "");
                }
                trackDialog(new AlertDialog.Builder(MainActivity.this)
                        .setTitle("選擇要核准的網頁登入請求（" + pends.size() + " 筆）")
                        .setItems(labels, new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int which) {
                                if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
                                showWebVerify(pends.get(which));
                            }
                        }).setNegativeButton("取消", null).create()).show();
            }
        }});
        cw.addView(webLoginBox, mlp(-1, -2, 0, 0, 0, dp(10)));

        final LinearLayout webSessRow = new LinearLayout(this);
        webSessRow.setGravity(Gravity.CENTER_VERTICAL);
        webSessRow.setBackground(round(SOFT, 8, BORDER));
        webSessRow.setPadding(dp(10), dp(6), dp(10), dp(6));
        final TextView tvWebSess = text("", 13, ACCENT, true);
        final Button bWebKick = secondaryButton("登出");
        bWebKick.setTextSize(12.5f); bWebKick.setTextColor(DANGER);
        webSessRow.addView(tvWebSess, new LinearLayout.LayoutParams(0, -2, 1));
        webSessRow.addView(bWebKick, new LinearLayout.LayoutParams(-2, dp(34)));
        webSessRow.setVisibility(View.GONE);
        cw.addView(webSessRow, mlp(-1, -2, 0, 0, 0, dp(8)));

        LinearLayout webActRow = new LinearLayout(this);
        final Button bWebToggle = secondaryButton("");
        final Button bWebRefresh = secondaryButton("重偵測 IP");
        bWebToggle.setSingleLine(true);
        bWebRefresh.setSingleLine(true);
        webActRow.addView(bWebToggle, mlp(0, dp(42), 0, 0, 0, dp(8), 1));
        webActRow.addView(bWebRefresh, mlp(0, dp(42), dp(8), 0, 0, dp(8), 1));
        cw.addView(webActRow);

        final Button bWebTls = secondaryButton("");
        bWebTls.setTextSize(13f);
        cw.addView(bWebTls, mlp(-1, dp(40), 0, 0, 0, dp(8)));

        final LinearLayout tlsBox = new LinearLayout(this);
        tlsBox.setOrientation(LinearLayout.VERTICAL);
        tlsBox.setBackground(round(SOFT, 10, BORDER));
        tlsBox.setPadding(dp(11), dp(9), dp(11), dp(9));
        tlsBox.addView(text("HTTPS 憑證 SHA-256 指紋（供 Pinning 核對）", 11.5f, INK2, true));
        final TextView tvTlsFp = text("產生中…", 11f, INK, false);
        tvTlsFp.setTypeface(Typeface.MONOSPACE);
        tvTlsFp.setTextIsSelectable(true);
        tvTlsFp.setPadding(0, dp(4), 0, dp(6));
        tlsBox.addView(tvTlsFp);
        final TextView tvTlsSanWarn = text("⚠ 目前 Wi-Fi IP 尚未寫入憑證 SAN，建議點「更新憑證」", 11.5f, WARN, true);
        tvTlsSanWarn.setBackground(round(WARN_BG, 6, 0));
        tvTlsSanWarn.setPadding(dp(8), dp(5), dp(8), dp(5));
        tvTlsSanWarn.setVisibility(View.GONE);
        tlsBox.addView(tvTlsSanWarn, mlp(-1, -2, 0, 0, 0, dp(6)));
        LinearLayout tlsBtns = new LinearLayout(this);
        final Button bTlsPem = secondaryButton("匯出 .pem");
        final Button bTlsCopyFp = secondaryButton("複製指紋");
        final Button bTlsRegen = secondaryButton("更新憑證");
        bTlsPem.setSingleLine(true); bTlsCopyFp.setSingleLine(true); bTlsRegen.setSingleLine(true);
        bTlsPem.setTextSize(12f); bTlsCopyFp.setTextSize(12f); bTlsRegen.setTextSize(12f);
        tlsBtns.addView(bTlsPem, mlp(0, dp(36), 0, 0, dp(4), 0, 1));
        tlsBtns.addView(bTlsCopyFp, mlp(0, dp(36), dp(4), 0, dp(4), 0, 1));
        tlsBtns.addView(bTlsRegen, mlp(0, dp(36), dp(4), 0, 0, 0, 1));
        tlsBox.addView(tlsBtns);
        cw.addView(tlsBox, mlp(-1, -2, 0, 0, 0, dp(4)));

        TextView tvPinLabel = text("網頁 PIN（PBKDF2 雜湊保存）", 12.5f, INK2, true);
        tvPinLabel.setPadding(0, dp(8), 0, dp(5));
        cw.addView(tvPinLabel);
        LinearLayout pinRow = new LinearLayout(this);
        pinRow.setGravity(Gravity.CENTER_VERTICAL);
        final EditText etWebPin = field(pinRow, null,
                core.hasWebPin() ? "已設定（留空維持不變）" : "未設定（選填）",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        etWebPin.setLayoutParams(new LinearLayout.LayoutParams(0, dp(44), 1));
        final Button bClearPin = secondaryButton("清除 PIN");
        bClearPin.setTextSize(13f);
        bClearPin.setTextColor(DANGER);
        bClearPin.setPadding(dp(10), 0, dp(10), 0);
        bClearPin.setVisibility(core.hasWebPin() ? View.VISIBLE : View.GONE);
        pinRow.addView(bClearPin, mlp(-2, dp(44), dp(8), 0, 0, 0));
        cw.addView(pinRow);

        final EditText etWebAllow = field(cw, "網頁 IP 白名單（選填，支援 CIDR）", "留空不限，例：192.168.1.20（USB 本機永遠允許）", InputType.TYPE_CLASS_TEXT);
        etWebAllow.setTypeface(Typeface.MONOSPACE);
        etWebAllow.setTextSize(13.5f);
        etWebAllow.setText(core.webIpAllowlist());

        final TextView tvHotspotWarn = text("", 12, WARN, true);
        tvHotspotWarn.setBackground(round(WARN_BG, 8, 0));
        tvHotspotWarn.setPadding(dp(10), dp(7), dp(10), dp(7));
        tvHotspotWarn.setVisibility(View.GONE);
        cw.addView(tvHotspotWarn, mlp(-1, -2, 0, dp(8), 0, 0));

        final Runnable refreshWebUi = new Runnable() { public void run() {
            boolean up = core.isWebRunning();
            boolean tlsOn = core.webTlsEnabled();
            boolean tlsActive = core.isWebTlsActive();
            List<String> urls = core.getLanUrls();
            if (up) {
                StringBuilder sb = new StringBuilder(tlsActive ? "● HTTPS 運作中（TLS）\n" : "● HTTP 運作中\n");
                if (urls.isEmpty()) sb.append("尚未連上 Wi-Fi / 熱點（埠 ").append(core.getWebPort()).append("）");
                else { for (int i = 0; i < urls.size(); i++) { if (i > 0) sb.append('\n'); sb.append(urls.get(i)); } }
                tvWebStatus.setText(sb.toString()); tvWebStatus.setTextColor(ACCENT);
                bWebToggle.setText("停止網頁主機");
                bWebToggle.setTextColor(DANGER);
                bWebToggle.setBackground(round(DANGER_BG, 10, BORDER));
                bWebRefresh.setVisibility(View.VISIBLE);
            } else {
                String err = core.getWebError();
                tvWebStatus.setText(err.length() > 0 ? ("已關閉（錯誤：" + err + "）") : "已關閉");
                tvWebStatus.setTextColor(err.length() > 0 ? DANGER : INK3);
                bWebToggle.setText("啟動網頁主機");
                bWebToggle.setTextColor(Color.WHITE);
                bWebToggle.setBackground(round(INK, 10, 0));
                bWebRefresh.setVisibility(View.GONE);
            }
            if (tlsOn) {
                bWebTls.setText("連線協定：內建 HTTPS（建議）");
                bWebTls.setTextColor(ACCENT);
                bWebTls.setBackground(round(ACCENT_BG, 10, ACCENT_BORDER));
                tlsBox.setVisibility(View.VISIBLE);
                String fp = core.getTlsFingerprintColon();
                tvTlsFp.setText(fp.length() > 0 ? formatTlsFingerprint(fp) : "啟動或更新憑證後顯示");
                tvTlsSanWarn.setVisibility(core.tlsCertMissingCurrentLanIp() ? View.VISIBLE : View.GONE);
            } else {
                bWebTls.setText("連線協定：明文 HTTP（僅限獨立熱點）");
                bWebTls.setTextColor(WARN);
                bWebTls.setBackground(round(WARN_BG, 10, BORDER));
                tlsBox.setVisibility(View.GONE);
            }
            List<AppCore.PendingWebLogin> pends = core.getPendingWebLogins();
            if (up && !pends.isEmpty()) {
                if (pends.size() == 1) {
                    AppCore.PendingWebLogin pend = pends.get(0);
                    tvWebLoginTitle.setText("網頁登入請求（驗證碼 " + pend.code + "）");
                    tvWebLoginSub.setText((pend.clientIp.length() > 0 ? ("來源 " + pend.clientIp + " · ") : "") + "點此感應卡片或核准");
                } else {
                    AppCore.PendingWebLogin latest = pends.get(0);
                    tvWebLoginTitle.setText("有 " + pends.size() + " 筆網頁登入請求（最新 " + latest.code + "）");
                    tvWebLoginSub.setText("點此選擇要核准或拒絕的來源裝置");
                }
                webLoginBox.setVisibility(View.VISIBLE);
            } else webLoginBox.setVisibility(View.GONE);

            List<AppCore.WebSession> sess = core.getActiveWebSessions();
            if (up && !sess.isEmpty()) {
                AppCore.WebSession latest = sess.get(sess.size() - 1);
                String ipTag = latest.clientIp.length() > 0 ? (" (" + latest.clientIp + ")") : "";
                tvWebSess.setText("網頁值班：" + latest.name + ipTag + (sess.size() > 1 ? " 等 " + sess.size() + " 個連線" : ""));
                webSessRow.setVisibility(View.VISIBLE);
            } else webSessRow.setVisibility(View.GONE);

            boolean hasPin = core.hasWebPin();
            boolean hasWebAllow = core.webIpAllowlist().length() > 0;
            etWebPin.setHint(hasPin ? "已設定（留空維持不變）" : "未設定（選填）");
            bClearPin.setVisibility(hasPin ? View.VISIBLE : View.GONE);
            if (up && !tlsActive) {
                tvHotspotWarn.setText("⚠ 目前為明文 HTTP，請切換 HTTPS 或僅用於獨立熱點");
                tvHotspotWarn.setVisibility(View.VISIBLE);
            } else if (up && !hasPin && !hasWebAllow) {
                tvHotspotWarn.setText("⚠ 尚未設定 PIN 與網頁 IP 白名單，共用 Wi-Fi 下強烈建議至少設定其一");
                tvHotspotWarn.setVisibility(View.VISIBLE);
            } else if (up && !hasPin) {
                tvHotspotWarn.setText("⚠ 建議設定網頁 PIN 碼以強化共用 Wi-Fi 防護");
                tvHotspotWarn.setVisibility(View.VISIBLE);
            } else {
                tvHotspotWarn.setVisibility(View.GONE);
            }
        }};
        webHostCardRefresher = refreshWebUi;
        bWebTls.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
            if (core.webTlsEnabled()) {
                trackDialog(new AlertDialog.Builder(MainActivity.this)
                        .setTitle("切換為明文 HTTP？")
                        .setMessage("關閉 HTTPS 後，同 Wi-Fi 的其他裝置可能竊聽封包。僅建議於獨立熱點或 USB 連線時停用。")
                        .setPositiveButton("切換 HTTP", new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                            if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
                            core.setWebTlsEnabled(false, staffName(), "NB55");
                            WebHostService.restartIfRunning(MainActivity.this);
                            toast("已切換為 HTTP");
                            tvWebStatus.postDelayed(webHostCardRefresher, 350);
                        }})
                        .setNegativeButton("保持 HTTPS", null).create()).show();
            } else {
                core.setWebTlsEnabled(true, staffName(), "NB55");
                WebHostService.restartIfRunning(MainActivity.this);
                toast("已啟用內建 HTTPS（TLS 1.2/1.3）");
                tvWebStatus.postDelayed(webHostCardRefresher, 350);
            }
        }});
        bTlsPem.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            try {
                String pem = core.getTlsPem();
                String fn = "SITCON2027_POS_TLS.pem";
                if (writeDownload(fn, "application/x-pem-file", pem)) {
                    alert("已匯出 HTTPS 憑證", "檔案：Download/" + fn + "\n\nSHA-256 指紋：\n" + core.getTlsFingerprintColon());
                }
            } catch (Exception e) { toast("匯出失敗：" + e.getMessage()); }
        }});
        bTlsCopyFp.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            String fp = core.getTlsFingerprintHex();
            if (fp.length() == 0) { toast("尚無憑證指紋"); return; }
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("SITCON TLS SHA-256", fp));
                toast("已複製 SHA-256 指紋（Hex）");
            }
        }});
        bTlsRegen.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
            trackDialog(new AlertDialog.Builder(MainActivity.this)
                    .setTitle("更新本機 HTTPS 憑證？")
                    .setMessage("將納入目前 Wi-Fi / 區網 IP 至憑證 SAN 並產生新金鑰；已做 Certificate Pinning 的外部系統須更新指紋或 .pem 檔。")
                    .setPositiveButton("更新憑證", new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                        if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
                        try {
                            core.regenerateTlsCert(staffName(), "NB55");
                            WebHostService.restartIfRunning(MainActivity.this);
                            toast("已更新 HTTPS 憑證");
                            tvWebStatus.postDelayed(webHostCardRefresher, 350);
                        } catch (Exception e) { toast("更新失敗：" + e.getMessage()); }
                    }})
                    .setNegativeButton("取消", null).create()).show();
        }});
        bClearPin.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
            trackDialog(new AlertDialog.Builder(MainActivity.this)
                    .setTitle("清除網頁 PIN？")
                    .setMessage("清除後將同時登出所有網頁連線。")
                    .setPositiveButton("清除", new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                        if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
                        core.setWebPin("");
                        core.audit(staffName(), "NB55", "PIN_CHANGE", "清除網頁 PIN");
                        etWebPin.setText("");
                        toast("已清除網頁 PIN");
                        refreshWebUi.run();
                    }})
                    .setNegativeButton("取消", null).create()).show();
        }});
        bWebKick.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            core.logoutAllWebSessions();
            core.audit(staffName(), "NB55", "LOGOUT", "強制登出所有網頁連線");
            toast("已登出所有網頁端");
            refreshWebUi.run();
        }});
        bWebRefresh.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            if (core.isWebRunning()) WebHostService.start(MainActivity.this);
            if (webHostCardRefresher != null) webHostCardRefresher.run();
        }});
        refreshWebUi.run();

        // 3.5. 外部系統整合 API（/api/v1，僅限實體 NB55 管理，預設關閉）
        LinearLayout cExt = card(col, "外部整合 API（/api/v1）");
        final TextView tvExtStatus = text("", 13.5f, INK3, true);
        tvExtStatus.setPadding(0, 0, 0, dp(10));
        cExt.addView(tvExtStatus);

        final Button bExtToggle = secondaryButton("");
        cExt.addView(bExtToggle, mlp(-1, dp(42), 0, 0, 0, dp(8)));

        final Button bExtAuthMode = secondaryButton("");
        bExtAuthMode.setTextSize(13f);
        cExt.addView(bExtAuthMode, mlp(-1, dp(40), 0, 0, 0, dp(8)));

        final Button bExtGameBridge = secondaryButton("");
        bExtGameBridge.setTextSize(13f);
        cExt.addView(bExtGameBridge, mlp(-1, dp(40), 0, 0, 0, dp(8)));

        LinearLayout extScopeRow = new LinearLayout(this);
        final Button bScopeInv = secondaryButton("");
        final Button bScopeCp = secondaryButton("");
        bScopeInv.setSingleLine(true); bScopeCp.setSingleLine(true);
        bScopeInv.setTextSize(13f); bScopeCp.setTextSize(13f);
        extScopeRow.addView(bScopeInv, mlp(0, dp(40), 0, 0, dp(5), dp(8), 1));
        extScopeRow.addView(bScopeCp, mlp(0, dp(40), dp(5), 0, 0, dp(8), 1));
        cExt.addView(extScopeRow);

        LinearLayout extKeyRow = new LinearLayout(this);
        final Button bExtRotate = secondaryButton("產生金鑰");
        final Button bExtRevoke = secondaryButton("撤銷金鑰");
        bExtRotate.setSingleLine(true); bExtRevoke.setSingleLine(true);
        bExtRotate.setTextSize(13f); bExtRevoke.setTextSize(13f);
        bExtRevoke.setTextColor(DANGER);
        extKeyRow.addView(bExtRotate, mlp(0, dp(40), 0, 0, 0, dp(4), 1));
        extKeyRow.addView(bExtRevoke, mlp(0, dp(40), dp(8), 0, 0, dp(4), 1));
        cExt.addView(extKeyRow);

        final EditText etExtAllow = field(cExt, "IP 白名單（選填，支援 CIDR）", "留空不限，例：192.168.1.50, 10.0.0.0/24", InputType.TYPE_CLASS_TEXT);
        etExtAllow.setTypeface(Typeface.MONOSPACE);
        etExtAllow.setTextSize(13.5f);
        etExtAllow.setText(core.extApiAllowlist());

        final Runnable refreshExtUi = new Runnable() { public void run() {
            boolean on = core.extApiEnabled();
            boolean hasKey = core.hasExtApiKey();
            if (on) {
                String msg = "● 已啟用 · " + core.extApiKeyPrefix();
                if (core.extApiRequireHmac() && !core.hasExtHmacSecret()) {
                    msg += "\n（舊版金鑰不支援 HMAC，請點「輪替金鑰」）";
                } else if (!core.isWebRunning()) {
                    msg += "\n（須啟動上方「網頁主機」才會對外開放）";
                }
                tvExtStatus.setText(msg);
                tvExtStatus.setTextColor(ACCENT);
                bExtToggle.setText("停用外部 API");
                bExtToggle.setTextColor(DANGER);
                bExtToggle.setBackground(round(DANGER_BG, 10, BORDER));
            } else {
                tvExtStatus.setText(hasKey ? ("已停用（已建金鑰 " + core.extApiKeyPrefix() + "）") : "已關閉（僅限庫存與折扣碼整合）");
                tvExtStatus.setTextColor(INK3);
                bExtToggle.setText("啟用外部 API");
                bExtToggle.setTextColor(Color.WHITE);
                bExtToggle.setBackground(round(INK, 10, 0));
            }
            boolean reqHmac = core.extApiRequireHmac();
            bExtAuthMode.setText(reqHmac ? "驗證：強制 HMAC-SHA256 防重放（建議）" : "驗證：HMAC 或 Bearer（降級模式）");
            bExtAuthMode.setTextColor(reqHmac ? ACCENT : WARN);
            bExtAuthMode.setBackground(round(reqHmac ? ACCENT_BG : WARN_BG, 10, reqHmac ? ACCENT_BORDER : BORDER));
            boolean gbOn = core.extApiGameBridgeEnabled();
            bExtGameBridge.setText(gbOn ? "大地遊戲 NTAG 橋接：開啟（事件附明文 UID）" : "大地遊戲 NTAG 橋接：關閉（僅附去識別雜湊）");
            bExtGameBridge.setTextColor(gbOn ? ACCENT : INK2);
            bExtGameBridge.setBackground(round(gbOn ? ACCENT_BG : SOFT, 10, gbOn ? ACCENT_BORDER : BORDER));
            String invS = core.extInvScope();
            String cpS = core.extCouponScope();
            bScopeInv.setText("庫存：" + extScopeLabel(invS));
            bScopeInv.setTextColor(AppCore.EXT_SCOPE_NONE.equals(invS) ? INK3 : ACCENT);
            bScopeInv.setBackground(round(AppCore.EXT_SCOPE_NONE.equals(invS) ? SOFT : ACCENT_BG, 10, AppCore.EXT_SCOPE_NONE.equals(invS) ? BORDER : ACCENT_BORDER));
            bScopeCp.setText("折扣碼：" + extScopeLabel(cpS));
            bScopeCp.setTextColor(AppCore.EXT_SCOPE_NONE.equals(cpS) ? INK3 : ACCENT);
            bScopeCp.setBackground(round(AppCore.EXT_SCOPE_NONE.equals(cpS) ? SOFT : ACCENT_BG, 10, AppCore.EXT_SCOPE_NONE.equals(cpS) ? BORDER : ACCENT_BORDER));
            bExtRotate.setText(hasKey ? "輪替金鑰" : "產生金鑰");
            bExtRevoke.setVisibility(hasKey ? View.VISIBLE : View.GONE);
        }};
        webHostCardRefresher = new Runnable() { public void run() { refreshWebUi.run(); refreshExtUi.run(); } };
        bWebToggle.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            if (core.isWebRunning()) {
                WebHostService.stopHost(MainActivity.this);
                toast("已停止網頁主機");
            } else {
                WebHostService.start(MainActivity.this);
                if (!core.hasWebPin() && core.webIpAllowlist().length() == 0) {
                    toast("啟動網頁主機中…（共用 Wi-Fi 建議設定 PIN 或 IP 白名單）");
                } else {
                    toast("啟動網頁主機中…");
                }
            }
            tvWebStatus.postDelayed(webHostCardRefresher, 350);
        }});
        bExtToggle.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            if (core.extApiEnabled()) {
                core.setExtApiEnabled(false, staffName(), "NB55");
                toast("已停用外部 API");
                refreshExtUi.run();
            } else if (!core.hasExtApiKey()) {
                String k = core.rotateExtApiKey(staffName(), "NB55");
                refreshExtUi.run();
                showExtApiKeyDialog(k);
            } else {
                core.setExtApiEnabled(true, staffName(), "NB55");
                toast("已啟用外部 API");
                refreshExtUi.run();
            }
        }});
        bExtAuthMode.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
            if (core.extApiRequireHmac()) {
                trackDialog(new AlertDialog.Builder(MainActivity.this)
                        .setTitle("停用強制 HMAC 簽章？")
                        .setMessage("允許明文 Bearer 金鑰僅建議於測試或獨立內網使用。公開 Wi-Fi 請務必維持強制 HMAC 簽章。")
                        .setPositiveButton("允許 Bearer", new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                            if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
                            core.setExtApiRequireHmac(false, staffName(), "NB55");
                            refreshExtUi.run();
                        }})
                        .setNegativeButton("維持強制 HMAC", null).create()).show();
            } else {
                core.setExtApiRequireHmac(true, staffName(), "NB55");
                toast("已啟用強制 HMAC-SHA256 簽章");
                refreshExtUi.run();
            }
        }});
        bExtGameBridge.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
            if (core.extApiGameBridgeEnabled()) {
                core.setExtApiGameBridgeEnabled(false, staffName(), "NB55");
                toast("已關閉大地遊戲 NTAG 橋接");
                refreshExtUi.run();
            } else {
                trackDialog(new AlertDialog.Builder(MainActivity.this)
                        .setTitle("開啟 SITCON 2027 大地遊戲橋接？")
                        .setMessage("開啟後，感應會眾 7-byte NTAG 名牌結帳時，/api/v1/events 的 ORDER_CREATED 事件將附帶明文 badgeUid（供 game_bridge.mjs 串接 2027-game 發放卡包／攤位任務）。\n\n請確認已設定外部 API IP 白名單與強制 HMAC。")
                        .setPositiveButton("確認開啟", new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                            if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
                            core.setExtApiGameBridgeEnabled(true, staffName(), "NB55");
                            toast("已開啟大地遊戲 NTAG 橋接");
                            refreshExtUi.run();
                        }})
                        .setNegativeButton("維持關閉", null).create()).show();
            }
        }});
        bScopeInv.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            String next = nextExtScope(core.extInvScope());
            core.setExtScopes(next, core.extCouponScope(), staffName(), "NB55");
            refreshExtUi.run();
        }});
        bScopeCp.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            String next = nextExtScope(core.extCouponScope());
            core.setExtScopes(core.extInvScope(), next, staffName(), "NB55");
            refreshExtUi.run();
        }});
        bExtRotate.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
            if (core.hasExtApiKey()) {
                trackDialog(new AlertDialog.Builder(MainActivity.this)
                        .setTitle("輪替外部 API 金鑰？")
                        .setMessage("產生新金鑰後，舊金鑰將立即失效。")
                        .setPositiveButton("產生新金鑰", new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                            if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
                            String k = core.rotateExtApiKey(staffName(), "NB55");
                            refreshExtUi.run();
                            showExtApiKeyDialog(k);
                        }})
                        .setNegativeButton("取消", null).show());
            } else {
                String k = core.rotateExtApiKey(staffName(), "NB55");
                refreshExtUi.run();
                showExtApiKeyDialog(k);
            }
        }});
        bExtRevoke.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
            trackDialog(new AlertDialog.Builder(MainActivity.this)
                    .setTitle("撤銷外部 API 金鑰？")
                    .setMessage("撤銷後外部系統將無法呼叫 /api/v1，並同時關閉外部 API。")
                    .setPositiveButton("撤銷", new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                        if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
                        core.revokeExtApiKey(staffName(), "NB55");
                        toast("已撤銷外部 API 金鑰");
                        refreshExtUi.run();
                    }})
                    .setNegativeButton("取消", null).show());
        }});
        refreshExtUi.run();

        // 4. 商品、折扣碼、單號與工作人員設定
        LinearLayout c1 = card(col, "基本設定");
        final EditText etPrefix = field(c1, "單號前綴", "S27", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        etPrefix.setText(core.prefix());
        final EditText etTerminal = field(c1, "本機收銀台名稱", "NB55-主機", InputType.TYPE_CLASS_TEXT);
        etTerminal.setText(core.nb55TerminalName());
        final EditText etShifts = field(c1, "班別清單（每行一個，交班自動無限延伸）", "班A\n班B\n班C", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etShifts.setMinLines(3); etShifts.setGravity(Gravity.TOP);
        etShifts.setText(core.shiftsRaw());

        LinearLayout cCp = card(col, "折扣碼");
        cCp.addView(text("折扣碼,折抵值[,說明[,上限]]（如 42 或 10%）", 12, INK3, false), mlp(-1, -2, 0, 0, 0, dp(8)));
        final EditText etCoupons = field(cCp, null, "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etCoupons.setMinLines(4); etCoupons.setGravity(Gravity.TOP); etCoupons.setTypeface(Typeface.MONOSPACE);
        etCoupons.setText(core.couponsRaw());

        LinearLayout cCat = card(col, null);
        LinearLayout cCatHead = new LinearLayout(this);
        cCatHead.setGravity(Gravity.CENTER_VERTICAL);
        cCatHead.addView(text("商品目錄與庫存", 15, INK, true), new LinearLayout.LayoutParams(0, -2, 1));
        Button bCatVisual = flatButton("表格編輯");
        bCatVisual.setTextSize(12.5f);
        bCatVisual.setTextColor(ACCENT);
        bCatVisual.setBackground(round(ACCENT_BG, 8, ACCENT_BORDER));
        bCatVisual.setPadding(dp(10), 0, dp(10), 0);
        cCatHead.addView(bCatVisual, mlp(-2, dp(32), 0, 0, dp(6), 0));
        Button bRestock = flatButton("＋ 快速補貨");
        bRestock.setTextSize(12.5f);
        bRestock.setTextColor(INK2);
        bRestock.setBackground(round(SOFT, 8, BORDER));
        bRestock.setPadding(dp(10), 0, dp(10), 0);
        cCatHead.addView(bRestock, new LinearLayout.LayoutParams(-2, dp(32)));
        cCat.addView(cCatHead, mlp(-1, -2, 0, 0, 0, dp(6)));
        cCat.addView(text("[分類] 與 品名,單價[,庫存[,每人限領[,SKU]]]（固定 SKU 防改名錯帳）", 12, INK3, false), mlp(-1, -2, 0, 0, 0, dp(8)));
        final EditText etCatalog = field(cCat, null, "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etCatalog.setMinLines(7); etCatalog.setGravity(Gravity.TOP); etCatalog.setTypeface(Typeface.MONOSPACE);
        etCatalog.setText(core.catalogRaw());
        bCatVisual.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { showVisualCatalogEditor(etCatalog); } });
        bRestock.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { showRestockDialog(etCatalog); } });

        LinearLayout cSt = card(col, "授權人員");
        if (db.adminCardCount() == 1) {
            TextView tvOneAdmin = text("⚠ 目前僅綁定 1 張管理員卡，建議再綁 1 張備用卡", 12, WARN, true);
            tvOneAdmin.setBackground(round(WARN_BG, 8, 0));
            tvOneAdmin.setPadding(dp(10), dp(7), dp(10), dp(7));
            cSt.addView(tvOneAdmin, mlp(-1, -2, 0, 0, 0, dp(8)));
        }
        cSt.addView(text("每行一個代號（已綁卡後僅限名單內卡片登入）", 12, INK3, false), mlp(-1, -2, 0, 0, 0, dp(8)));
        final EditText etStaff = field(cSt, null, "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        etStaff.setMinLines(2); etStaff.setGravity(Gravity.TOP);
        etStaff.setText(sp.getString("staff_list", ""));
        LinearLayout stBtns = new LinearLayout(this);
        Button bStImp = secondaryButton("匯入 CSV");
        Button bStMgr = secondaryButton("管理卡片");
        Button bStBind = primaryButton("快速綁卡");
        bStImp.setSingleLine(true); bStMgr.setSingleLine(true); bStBind.setSingleLine(true);
        bStImp.setTextSize(13f); bStMgr.setTextSize(13f); bStBind.setTextSize(13f);
        stBtns.addView(bStImp, mlp(0, dp(42), 0, dp(10), dp(4), 0, 1));
        stBtns.addView(bStMgr, mlp(0, dp(42), dp(4), dp(10), dp(4), 0, 1));
        stBtns.addView(bStBind, mlp(0, dp(42), dp(4), dp(10), 0, 0, 1));
        cSt.addView(stBtns);
        bStImp.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            Intent it = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            it.addCategory(Intent.CATEGORY_OPENABLE);
            it.setType("*/*");
            startActivityForResult(it, REQ_IMPORT);
        }});
        bStMgr.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { showCardManagerDialog(); } });
        bStBind.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { showBind(); } });

        // 5. 備份還原與稽核紀錄卡片
        LinearLayout cBk = card(col, "備份與稽核");
        final TextView tvAutoBk = text(core.autoBackupStatusSummary(), 12.5f, INK2, false);
        tvAutoBk.setPadding(0, 0, 0, dp(8));
        cBk.addView(tvAutoBk);
        final Button bAutoBk = secondaryButton("");
        bAutoBk.setTextSize(13f);
        final Runnable refreshAutoBk = new Runnable() { public void run() {
            boolean on = core.autoBackupEnabled();
            bAutoBk.setText(on ? "自動滾動備份：開啟（每 10 筆／15 分鐘）" : "自動滾動備份：關閉");
            bAutoBk.setTextColor(on ? ACCENT : INK2);
            bAutoBk.setBackground(round(on ? ACCENT_BG : SOFT, 10, on ? ACCENT_BORDER : BORDER));
            tvAutoBk.setText(core.autoBackupStatusSummary());
        }};
        refreshAutoBk.run();
        bAutoBk.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            boolean next = !core.autoBackupEnabled();
            core.setAutoBackupEnabled(next, staffName(), "NB55");
            if (next) core.maybeTriggerAutoBackup(true);
            refreshAutoBk.run();
            toast(next ? "已開啟自動滾動備份" : "已關閉自動滾動備份");
        }});
        cBk.addView(bAutoBk, mlp(-1, dp(40), 0, 0, 0, dp(8)));
        LinearLayout bkBtns = new LinearLayout(this);
        Button bBkExp = secondaryButton("匯出備份");
        Button bBkImp = secondaryButton("還原備份");
        Button bAudit = secondaryButton("稽核紀錄");
        bBkExp.setSingleLine(true); bBkImp.setSingleLine(true); bAudit.setSingleLine(true);
        bBkExp.setTextSize(13f); bBkImp.setTextSize(13f); bAudit.setTextSize(13f);
        bkBtns.addView(bBkExp, mlp(0, dp(42), 0, 0, dp(4), 0, 1));
        bkBtns.addView(bBkImp, mlp(0, dp(42), dp(4), 0, dp(4), 0, 1));
        bkBtns.addView(bAudit, mlp(0, dp(42), dp(4), 0, 0, 0, 1));
        cBk.addView(bkBtns);
        bBkExp.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            try {
                String fn = "SITCON2027_完整備份_" + new SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(new Date()) + ".json";
                String body = core.exportFullBackupJson(staffName(), "NB55");
                if (writeDownload(fn, "application/json", body)) alert("已匯出完整備份", "檔案：Download/" + fn);
            } catch (Exception e) { toast("備份失敗：" + e.getMessage()); }
        }});
        bBkImp.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            Intent it = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            it.addCategory(Intent.CATEGORY_OPENABLE);
            it.setType("*/*");
            startActivityForResult(it, REQ_RESTORE);
        }});
        bAudit.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { showAuditDialog(); } });

        Button save = primaryButton("儲存設定");
        save.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            String rawPref = etPrefix.getText().toString().trim().toUpperCase(Locale.US);
            LinkedHashSet<String> mustKeep = new LinkedHashSet<String>();
            if (etStaff.getText().toString().trim().length() == 0 && currentStaff != null && db.boundCardCount() > 0) {
                mustKeep.add(currentStaff.sid);
            }
            String msg;
            try {
                msg = core.saveSettingsAtomic(
                        rawPref,
                        etCatalog.getText().toString(),
                        etCoupons.getText().toString(),
                        etFooter.getText().toString(),
                        stub[0],
                        wmTest[0],
                        etStaff.getText().toString(),
                        etShifts.getText().toString(),
                        etTerminal.getText().toString(),
                        mustKeep,
                        staffName(),
                        "NB55");
            } catch (IllegalArgumentException ie) {
                toast(ie.getMessage() != null ? ie.getMessage() : "設定格式錯誤");
                return;
            }
            etStaff.setText(sp.getString("staff_list", ""));
            String newPin = etWebPin.getText().toString().trim();
            if (newPin.length() > 0) {
                core.setWebPin(newPin);
                core.audit(staffName(), "NB55", "PIN_CHANGE", "已更新網頁 PIN");
                etWebPin.setText("");
            }
            core.setWebIpAllowlist(etWebAllow.getText().toString());
            core.setExtApiAllowlist(etExtAllow.getText().toString());
            reloadCatalogAndStock();
            qty.clear(); extras.clear(); curCat = 0;
            appliedCouponCode = ""; appliedCouponLabel = ""; appliedDiscount = 0;
            pendingAttendeeBadgeUid = "";
            refreshWebUi.run();
            refreshExtUi.run();
            toast(msg);
        }});
        settingsSyncRefresher = new Runnable() { public void run() {
            stub[0] = core.stubEnabled();
            wmTest[0] = core.testWatermarkEnabled();
            rs.run();
            rwm.run();
            refreshPrtUi.run();
            if (webHostCardRefresher != null) webHostCardRefresher.run();
            if (!etPrefix.hasFocus() && !etPrefix.getText().toString().equals(core.prefix())) {
                etPrefix.setText(core.prefix());
            }
            if (!etTerminal.hasFocus() && !etTerminal.getText().toString().equals(core.nb55TerminalName())) {
                etTerminal.setText(core.nb55TerminalName());
            }
            if (!etShifts.hasFocus() && !etShifts.getText().toString().equals(core.shiftsRaw())) {
                etShifts.setText(core.shiftsRaw());
            }
            if (!etFooter.hasFocus() && !etFooter.getText().toString().equals(core.footer())) {
                etFooter.setText(core.footer());
            }
            if (!etCoupons.hasFocus() && !etCoupons.getText().toString().equals(core.couponsRaw())) {
                etCoupons.setText(core.couponsRaw());
            }
            if (!etCatalog.hasFocus() && !etCatalog.getText().toString().equals(core.catalogRaw())) {
                etCatalog.setText(core.catalogRaw());
            }
            String stRaw = sp.getString("staff_list", "");
            if (!etStaff.hasFocus() && !etStaff.getText().toString().equals(stRaw)) {
                etStaff.setText(stRaw);
            }
        }};
        col.addView(save, mlp(-1, dp(50), 0, dp(2), 0, dp(16)));
        return sv;
    }

    static String extScopeLabel(String s) {
        if (AppCore.EXT_SCOPE_READ.equals(s)) return "唯讀";
        if (AppCore.EXT_SCOPE_NONE.equals(s)) return "關閉";
        return "讀寫";
    }

    static String nextExtScope(String cur) {
        if (AppCore.EXT_SCOPE_RW.equals(cur)) return AppCore.EXT_SCOPE_READ;
        if (AppCore.EXT_SCOPE_READ.equals(cur)) return AppCore.EXT_SCOPE_NONE;
        return AppCore.EXT_SCOPE_RW;
    }

    void showExtApiKeyDialog(final String fullKey) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));
        box.addView(text("請立即複製保存，此金鑰只會顯示這一次（本機以 AndroidKeyStore AES-GCM 加密保存）。", 13, DANGER, true),
                mlp(-1, -2, 0, 0, 0, dp(10)));
        TextView tvKey = text(fullKey, 13, INK, true);
        tvKey.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tvKey.setBackground(round(SOFT, 8, BORDER_STRONG));
        tvKey.setPadding(dp(12), dp(10), dp(12), dp(10));
        tvKey.setTextIsSelectable(true);
        box.addView(tvKey, mlp(-1, -2, 0, 0, 0, dp(8)));
        box.addView(text("驗證方式：以此金鑰簽署 X-Timestamp / X-Nonce / X-Signature（HMAC-SHA256，詳見 API.md）", 12, INK2, false));
        trackDialog(new AlertDialog.Builder(this)
                .setTitle("外部系統 API 金鑰")
                .setView(box)
                .setCancelable(false)
                .setPositiveButton("複製金鑰", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
                        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        if (cm != null) {
                            ClipData clip = ClipData.newPlainText("SITCON API Key", fullKey);
                            if (Build.VERSION.SDK_INT >= 33) {
                                android.os.PersistableBundle extras = new android.os.PersistableBundle();
                                extras.putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true);
                                clip.getDescription().setExtras(extras);
                            }
                            cm.setPrimaryClip(clip);
                            toast("已複製 API 金鑰（已標記敏感）");
                        }
                    }
                })
                .setNegativeButton("已妥善保存", null)
                .create()).show();
    }

    static String formatTlsFingerprint(String fp) {
        if (fp == null || fp.length() == 0) return "";
        String[] parts = fp.trim().split(":");
        if (parts.length <= 16) return fp.trim();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append(i % 16 == 0 ? '\n' : ':');
            sb.append(parts[i]);
        }
        return sb.toString();
    }

    void showVisualCatalogEditor(final EditText targetCatalogEdit) {
        final List<String[]> rows = new ArrayList<String[]>();
        String raw = targetCatalogEdit.getText().toString();
        String curCat = "紀念品";
        for (String line : raw.split("\\r?\\n")) {
            String t = line.trim().replace('，', ',').replace('［', '[').replace('］', ']');
            if (t.isEmpty() || t.startsWith("#")) continue;
            if (t.startsWith("[") && t.endsWith("]")) {
                String c = t.substring(1, t.length() - 1).trim();
                curCat = c.isEmpty() ? "紀念品" : c;
                continue;
            }
            String[] p = t.split(",", -1);
            if (p.length < 2) continue;
            String name = p[0].trim();
            if (name.isEmpty()) continue;
            String price = p[1].trim();
            String stock = p.length > 2 ? p[2].trim() : "";
            String perBadge = p.length > 3 ? p[3].trim() : "";
            String sku = p.length > 4 ? p[4].trim().toUpperCase(Locale.US) : "";
            rows.add(new String[]{curCat, name, price.isEmpty() ? "0" : price, stock, perBadge, sku});
        }

        ScrollView sv = new ScrollView(this);
        final LinearLayout listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        listBox.setPadding(dp(14), dp(10), dp(14), dp(10));
        sv.addView(listBox);

        final Runnable[] rebuild = new Runnable[1];
        rebuild[0] = new Runnable() {
            @Override public void run() {
                listBox.removeAllViews();
                for (int i = 0; i < rows.size(); i++) {
                    final int idx = i;
                    final String[] r = rows.get(i);
                    LinearLayout rowCard = card(listBox, null);
                    LinearLayout hd = new LinearLayout(MainActivity.this);
                    hd.setGravity(Gravity.CENTER_VERTICAL);
                    hd.addView(text("[" + (r[0].isEmpty() ? "紀念品" : r[0]) + "] " + r[1] + " ($" + r[2] + ")", 13f, INK, true), new LinearLayout.LayoutParams(0, -2, 1));
                    Button bEdit = secondaryButton("編輯");
                    bEdit.setTextSize(12f);
                    bEdit.setPadding(dp(10), 0, dp(10), 0);
                    bEdit.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { showSingleCatalogRowDialog(r, rebuild[0]); } });
                    Button bDel = secondaryButton("刪除");
                    bDel.setTextSize(12f);
                    bDel.setTextColor(DANGER);
                    bDel.setBackground(round(DANGER_BG, 8, BORDER));
                    bDel.setPadding(dp(10), 0, dp(10), 0);
                    bDel.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { rows.remove(idx); rebuild[0].run(); } });
                    hd.addView(bEdit, mlp(-2, dp(32), dp(8), 0, 0, 0));
                    hd.addView(bDel, mlp(-2, dp(32), dp(4), 0, 0, 0));
                    rowCard.addView(hd);
                    rowCard.addView(text("庫存：" + (r[3].isEmpty() ? "不限" : r[3]) + " · 限領：" + (r[4].isEmpty() ? "不限" : r[4]) + (r[5].isEmpty() ? "" : (" · SKU:" + r[5])), 11.5f, INK3, false), mlp(-1, -2, 0, dp(4), 0, 0));
                }
                Button bAdd = primaryButton("＋ 新增一筆商品");
                bAdd.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                    String lastCat = rows.isEmpty() ? "服飾" : rows.get(rows.size() - 1)[0];
                    final String[] nr = new String[]{lastCat, "", "100", "", "", ""};
                    showSingleCatalogRowDialog(nr, new Runnable() {
                        @Override public void run() {
                            if (!nr[1].trim().isEmpty()) rows.add(nr);
                            rebuild[0].run();
                        }
                    });
                }});
                listBox.addView(bAdd, mlp(-1, dp(44), 0, dp(6), 0, 0));
            }
        };
        rebuild[0].run();

        trackDialog(new AlertDialog.Builder(this)
                .setTitle("商品目錄表格編輯器")
                .setView(sv)
                .setPositiveButton("套用到目錄（記得按儲存）", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
                        LinkedHashMap<String, List<String>> groups = new LinkedHashMap<String, List<String>>();
                        for (String[] r : rows) {
                            String name = r[1] == null ? "" : r[1].trim().replace(",", " ");
                            if (name.isEmpty()) continue;
                            String cat = r[0] == null ? "" : r[0].trim().replace("[", "").replace("]", "");
                            if (cat.isEmpty()) cat = "紀念品";
                            int priceNum = Math.max(0, AppCore.toInt(r[2]));
                            String stock = r[3] == null ? "" : r[3].trim();
                            String perBadge = r[4] == null ? "" : r[4].trim();
                            String sku = r[5] == null ? "" : r[5].trim().replace(",", "").toUpperCase(Locale.US);
                            StringBuilder ln = new StringBuilder();
                            ln.append(name).append(',').append(priceNum);
                            if (!sku.isEmpty()) ln.append(',').append(stock).append(',').append(perBadge).append(',').append(sku);
                            else if (!perBadge.isEmpty()) ln.append(',').append(stock).append(',').append(perBadge);
                            else if (!stock.isEmpty()) ln.append(',').append(stock);
                            List<String> list = groups.get(cat);
                            if (list == null) { list = new ArrayList<String>(); groups.put(cat, list); }
                            list.add(ln.toString());
                        }
                        StringBuilder sb = new StringBuilder();
                        for (Map.Entry<String, List<String>> entry : groups.entrySet()) {
                            if (sb.length() > 0) sb.append("\n\n");
                            sb.append('[').append(entry.getKey()).append(']');
                            for (String itemLine : entry.getValue()) sb.append('\n').append(itemLine);
                        }
                        targetCatalogEdit.setText(sb.toString());
                        toast("已更新目錄文字，請按「儲存設定」生效");
                    }
                })
                .setNegativeButton("取消", null)
                .create()).show();
    }

    void showSingleCatalogRowDialog(final String[] row, final Runnable onDone) {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(8), dp(18), dp(10));
        sv.addView(box);
        final EditText eCat = field(box, "分類", "例：服飾", InputType.TYPE_CLASS_TEXT);
        eCat.setText(row[0]);
        final EditText eName = field(box, "品名", "", InputType.TYPE_CLASS_TEXT);
        eName.setText(row[1]);
        final EditText ePrice = field(box, "單價", "0", InputType.TYPE_CLASS_NUMBER);
        ePrice.setText(row[2]);
        final EditText eStock = field(box, "庫存上限（留空不限）", "", InputType.TYPE_CLASS_NUMBER);
        eStock.setText(row[3]);
        final EditText eLimit = field(box, "每人限領（留空不限）", "", InputType.TYPE_CLASS_NUMBER);
        eLimit.setText(row[4]);
        final EditText eSku = field(box, "SKU（選填）", "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        eSku.setText(row[5]);
        trackDialog(new AlertDialog.Builder(this)
                .setTitle(row[1].isEmpty() ? "新增商品" : ("編輯：" + row[1]))
                .setView(sv)
                .setPositiveButton("確定", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
                        row[0] = eCat.getText().toString().trim().replace("[", "").replace("]", "");
                        row[1] = eName.getText().toString().trim().replace(",", " ");
                        row[2] = ePrice.getText().toString().trim();
                        row[3] = eStock.getText().toString().trim();
                        row[4] = eLimit.getText().toString().trim();
                        row[5] = eSku.getText().toString().trim().replace(",", "").toUpperCase(Locale.US);
                        if (onDone != null) onDone.run();
                    }
                })
                .setNegativeButton("取消", null)
                .create()).show();
    }

    void showRestockDialog(final EditText etCatalogRef) {
        if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
        reloadCatalogAndStock();
        final List<Db.Line> flat = new ArrayList<Db.Line>();
        final List<String> labels = new ArrayList<String>();
        for (AppCore.Category c : categories) {
            for (Db.Line it : c.items) {
                flat.add(it);
                Integer rem = remStock.get(it.key());
                String stStr = it.stockLimit >= 0 ? ("剩 " + (rem == null ? 0 : rem.intValue()) + " / " + it.stockLimit) : "不限庫存";
                labels.add("[" + c.name + "] " + it.name + "（" + stStr + "）");
            }
        }
        if (flat.isEmpty()) { toast("尚無商品"); return; }
        trackDialog(new AlertDialog.Builder(this).setTitle("選擇要補貨的商品")
                .setItems(labels.toArray(new String[0]), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
                        final Db.Line picked = flat.get(which);
                        LinearLayout box = new LinearLayout(MainActivity.this);
                        box.setOrientation(LinearLayout.VERTICAL);
                        box.setPadding(dp(20), dp(8), dp(20), 0);
                        final EditText etDelta = field(box, "補貨數量（輸入負數可扣減）", "10", InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED);
                        etDelta.setText("10");
                        trackDialog(new AlertDialog.Builder(MainActivity.this)
                                .setTitle("快速補貨：" + picked.name)
                                .setView(box)
                                .setPositiveButton("確定補貨", new DialogInterface.OnClickListener() {
                                    public void onClick(DialogInterface d2, int w2) {
                                        if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
                                        int delta = AppCore.toInt(etDelta.getText().toString());
                                        if (delta == 0) { toast("數量不可為 0"); return; }
                                        try {
                                            String summary = core.restockItem(picked.cat, picked.name, delta, staffName(), "NB55");
                                            reloadCatalogAndStock();
                                            if (etCatalogRef != null) etCatalogRef.setText(core.catalogRaw());
                                            toast("已補貨：" + summary);
                                        } catch (Exception e) { toast(e.getMessage() != null ? e.getMessage() : "補貨失敗"); }
                                    }
                                }).setNegativeButton("取消", null).create()).show();
                    }
                }).setNegativeButton("關閉", null).create()).show();
    }

    void showCardManagerDialog() {
        final List<Db.Staff> all = db.allStaff();
        if (all.isEmpty()) { toast("尚無工作人員資料"); return; }
        String[] labels = new String[all.size()];
        for (int i = 0; i < all.size(); i++) {
            Db.Staff s = all.get(i);
            boolean bound = s.card != null && s.card.length() > 0;
            labels[i] = s.sid + " " + (s.name != null ? s.name : "")
                    + "　〔" + roleLabel(s.role) + " · " + (bound ? "已綁 NFC" : "未綁卡") + "〕";
        }
        trackDialog(new AlertDialog.Builder(this).setTitle("人員、角色與 NFC 卡片管理（管理員卡 " + db.adminCardCount() + " 張）")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
                        final Db.Staff s = all.get(which);
                        final boolean hasCard = s.card != null && s.card.length() > 0;
                        final String nextRole = s.isAdmin() ? Db.ROLE_CASHIER : Db.ROLE_ADMIN;
                        String roleAct = "切換角色為：" + roleLabel(nextRole);
                        String[] acts = hasCard
                                ? new String[]{roleAct, "解除此卡綁定（卡片遺失）", "移除此人員"}
                                : new String[]{roleAct, "移除此人員"};
                        trackDialog(new AlertDialog.Builder(MainActivity.this).setTitle(s.sid + " " + s.name + "（" + roleLabel(s.role) + "）")
                                .setItems(acts, new DialogInterface.OnClickListener() {
                                    public void onClick(DialogInterface d2, int w2) {
                                        if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
                                        if (w2 == 0) {
                                            try {
                                                core.updateStaffRole(s.sid, nextRole, staffName(), "NB55");
                                                if (currentStaff != null && s.sid.equalsIgnoreCase(currentStaff.sid)) {
                                                    tvStaff.setText("● " + currentStaff.name + (currentStaff.isAdmin() ? "" : " · 收銀員"));
                                                }
                                                toast("已將 " + s.name + " 切換為" + roleLabel(nextRole));
                                                if (curTab == 2) show(2);
                                            } catch (Exception ex) {
                                                alert("無法切換角色", ex.getMessage() != null ? ex.getMessage() : "切換失敗");
                                            }
                                            return;
                                        }
                                        if (hasCard && w2 == 1) {
                                            if (db.boundCardCount() <= 1 || (s.isAdmin() && db.adminCardCount() <= 1)) {
                                                alert("無法解除最後一張管理員卡", "為防止鎖死系統，請先至「快速綁卡」新增另一張備用管理員卡片後，再解除這張卡。");
                                                return;
                                            }
                                            db.unbindStaffCard(s.sid);
                                            core.revokeWebSessionsForStaff(s.sid);
                                            core.audit(staffName(), "NB55", "CARD_UNBIND", "解除綁卡並撤銷既有網頁連線：" + s.sid + " " + s.name);
                                            core.notifyDataChanged(AppCore.REV_STAFF);
                                            toast("已解除 " + s.name + " 的卡片綁定（已登出既有網頁連線）");
                                            if (curTab == 2) show(2);
                                        } else {
                                            if (currentStaff != null && s.sid.equals(currentStaff.sid)) {
                                                toast("無法移除目前正在值班的帳號");
                                                return;
                                            }
                                            if (hasCard && (db.boundCardCount() <= 1 || (s.isAdmin() && db.adminCardCount() <= 1))) {
                                                alert("無法移除最後一位管理員", "請先綁定另一張備用管理員卡片。");
                                                return;
                                            }
                                            db.deleteStaff(s.sid);
                                            core.revokeWebSessionsForStaff(s.sid);
                                            LinkedHashSet<String> set = core.staffList();
                                            set.remove(s.sid);
                                            core.saveStaffList(set);
                                            core.audit(staffName(), "NB55", "STAFF_DELETE", "移除人員：" + s.sid + " " + s.name);
                                            toast("已移除 " + s.name);
                                            if (curTab == 2) show(2);
                                        }
                                    }
                                }).setNegativeButton("取消", null).show());
                    }
                }).setNegativeButton("關閉", null).show());
    }

    void showAuditDialog() {
        showLogListDialog("近期稽核紀錄", db.recentAudits(80), true);
    }

    void showSecurityLogDialog() {
        showLogListDialog("安全存取事件紀錄", db.recentSecurityLogs(80), false);
    }

    void showLogListDialog(String title, List<Db.AuditEntry> list, boolean offerSecuritySwitch) {
        if (list.isEmpty()) {
            AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle(title).setMessage("尚無紀錄").setPositiveButton("關閉", null);
            if (offerSecuritySwitch) {
                b.setNeutralButton("查看安全事件", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        if (currentStaff == null || !isAdminStaff()) return;
                        showSecurityLogDialog();
                    }
                });
            }
            trackDialog(b.create()).show();
            return;
        }
        SimpleDateFormat f = new SimpleDateFormat("MM/dd HH:mm", Locale.TAIWAN);
        StringBuilder sb = new StringBuilder();
        for (Db.AuditEntry a : list) {
            sb.append(f.format(new Date(a.ts)))
                    .append(" [").append(a.action).append("] ")
                    .append(a.actor.length() > 0 ? a.actor : "-")
                    .append(a.source.length() > 0 ? ("@" + a.source) : "")
                    .append('\n').append("  ").append(a.detail).append("\n\n");
        }
        ScrollView sv = new ScrollView(this);
        TextView tv = text(sb.toString().trim(), 12.5f, INK2, false);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setPadding(dp(18), dp(12), dp(18), dp(12));
        tv.setTextIsSelectable(true);
        sv.addView(tv);
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(title + "（" + list.size() + " 筆）")
                .setView(sv)
                .setPositiveButton("關閉", null);
        if (offerSecuritySwitch) {
            b.setNeutralButton("查看安全事件", new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface d, int w) {
                    if (currentStaff == null || !isAdminStaff()) return;
                    showSecurityLogDialog();
                }
            });
        } else {
            b.setNeutralButton("返回稽核紀錄", new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface d, int w) {
                    if (currentStaff == null || !isAdminStaff()) return;
                    showAuditDialog();
                }
            });
        }
        trackDialog(b.create()).show();
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        long now = System.currentTimeMillis();
        if (currentStaff == null || !isAdminStaff()
                || (pausedAt > 0 && now - pausedAt > RELOCK_MS)
                || (now - lastTouchAt > RELOCK_MS)) {
            toast("閒置已自動鎖定或權限不足，請重新感應管理員卡片");
            showLogin();
            return;
        }
        if (req == REQ_IMPORT) {
            try {
                InputStream in = getContentResolver().openInputStream(data.getData());
                String msg = core.importStaff(in);
                in.close();
                core.audit(staffName(), "NB55", "STAFF_IMPORT", msg);
                alert("匯入工作人員名單", msg);
                if (curTab == 2) show(2);
            } catch (Exception e) { alert("匯入失敗", String.valueOf(e.getMessage())); }
        } else if (req == REQ_RESTORE) {
            try {
                InputStream in = getContentResolver().openInputStream(data.getData());
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bo.write(buf, 0, n);
                    if (bo.size() > 4 * 1024 * 1024) { in.close(); throw new IllegalArgumentException("備份檔過大（上限 4 MB）"); }
                }
                in.close();
                final String rawJson = new String(bo.toByteArray(), "UTF-8");
                trackDialog(new AlertDialog.Builder(this)
                        .setTitle("確認還原完整備份？")
                        .setMessage("將以備份檔內容覆蓋商品目錄、折扣碼、訂單紀錄、班別、單號前綴、頁尾、零用金與人員角色，並強制登出所有網頁端（本機已綁定之 NFC 卡片與 PIN 會保留）。")
                        .setPositiveButton("確認還原", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                if (currentStaff == null || !isAdminStaff()) { toast("權限不足或已鎖定，請重新感應管理員卡片"); return; }
                                final String actorSnap = staffName();
                                final AlertDialog prog = trackDialog(new AlertDialog.Builder(MainActivity.this)
                                        .setTitle("還原完整備份")
                                        .setMessage("正在寫入資料庫並重建快取，請勿關閉 App…")
                                        .setCancelable(false)
                                        .create());
                                prog.show();
                                dbExec.submit(new Runnable() {
                                    @Override public void run() {
                                        try {
                                            final String msg = core.restoreFullBackupJson(rawJson, actorSnap, "NB55");
                                            runOnUiThread(new Runnable() {
                                                @Override public void run() {
                                                    try { if (prog.isShowing()) prog.dismiss(); } catch (Exception ignored) {}
                                                    if (isFinishing() || isDestroyed()) return;
                                                    reloadCatalogAndStock();
                                                    qty.clear(); extras.clear(); curCat = 0;
                                                    appliedCouponCode = ""; appliedCouponLabel = ""; appliedDiscount = 0;
                                                    pendingAttendeeBadgeUid = "";
                                                    alert("還原完成", msg);
                                                    if (curTab == 2) show(2);
                                                }
                                            });
                                        } catch (final Exception ex) {
                                            runOnUiThread(new Runnable() {
                                                @Override public void run() {
                                                    try { if (prog.isShowing()) prog.dismiss(); } catch (Exception ignored) {}
                                                    if (isFinishing() || isDestroyed()) return;
                                                    alert("還原失敗", String.valueOf(ex.getMessage()));
                                                }
                                            });
                                        }
                                    }
                                });
                            }
                        }).setNegativeButton("取消", null).show());
            } catch (Exception e) { alert("讀取備份失敗", String.valueOf(e.getMessage())); }
        }
    }

    boolean writeDownload(String fname, String body) {
        return writeDownload(fname, "text/csv", body);
    }

    boolean writeDownload(String fname, String mime, String body) {
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, fname);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/");
            Uri u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            OutputStream os = getContentResolver().openOutputStream(u);
            os.write(body.getBytes("UTF-8"));
            os.close();
            return true;
        } catch (Exception e) { toast("匯出失敗：" + e.getMessage()); return false; }
    }

    // ======================= UI Helpers =======================

    static int sumOrders(List<Db.Order> l) { int s = 0; for (Db.Order o : l) if (!o.voided) s += o.total; return s; }
    static int sumCash(List<Db.Order> l) { int s = 0; for (Db.Order o : l) if (!o.voided && "現金".equals(o.method)) s += o.total; return s; }
    static int countOrders(List<Db.Order> l) { int s = 0; for (Db.Order o : l) if (!o.voided) s++; return s; }

    View statCard(String title, int amount, String sub, boolean highlight) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(round(highlight ? ACCENT_BG : SURFACE, 14, highlight ? ACCENT_BORDER : BORDER));
        c.setPadding(dp(14), dp(12), dp(14), dp(12));
        c.addView(text(title, 12, highlight ? ACCENT : INK2, true));
        TextView val = text("$" + ReceiptRenderer.fmt(amount), 22, highlight ? ACCENT : INK, true);
        val.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        c.addView(val, mlp(-1, -2, 0, dp(2), 0, dp(2)));
        c.addView(text(sub, 12, INK2, false));
        return c;
    }

    View row3(String a, String b, String c, boolean bold) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setBaselineAligned(false);
        r.setPadding(0, dp(5), 0, dp(5));
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.addView(text(a, 14f, bold ? INK : INK2, bold));
        if (b != null && b.length() > 0) {
            left.addView(text(b, 12f, INK3, false), mlp(-1, -2, 0, dp(2), 0, 0));
        }
        r.addView(left, mlp(0, -2, 0, 0, dp(10), 0, 1));
        TextView tvC = text(c, 14f, bold ? ACCENT : INK, true);
        tvC.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tvC.setSingleLine(true);
        r.addView(tvC);
        return r;
    }

    abstract static class SimpleWatcher implements TextWatcher {
        public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
        public void onTextChanged(CharSequence s, int a, int b, int c) {}
        public void afterTextChanged(Editable e) { changed(); }
        abstract void changed();
    }

    View divider() { View v = new View(this); v.setBackgroundColor(BORDER); return v; }

    LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(14), dp(14), dp(14), dp(14));
        return l;
    }

    LinearLayout card(LinearLayout parent, String title) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(round(SURFACE, 14, BORDER));
        c.setPadding(dp(16), dp(14), dp(16), dp(15));
        if (title != null) {
            TextView t = text(title, 15, INK, true);
            t.setPadding(0, 0, 0, dp(8));
            c.addView(t);
        }
        parent.addView(c, mlp(-1, -2, 0, 0, 0, dp(12)));
        return c;
    }

    EditText field(LinearLayout parent, String label, String hint, int type) {
        if (label != null) {
            TextView t = text(label, 12.5f, INK2, true);
            int topPad = parent.getChildCount() <= 1 ? dp(2) : dp(10);
            t.setPadding(0, topPad, 0, dp(5));
            parent.addView(t);
        }
        EditText e = new EditText(this);
        e.setInputType(type);
        e.setHint(hint);
        e.setHintTextColor(INK3);
        e.setTextColor(INK);
        e.setTextSize(15f);
        e.setBackground(round(INPUT_BG, 10, BORDER_STRONG));
        e.setPadding(dp(12), dp(8), dp(12), dp(8));
        if ((type & InputType.TYPE_TEXT_FLAG_MULTI_LINE) == 0) {
            e.setSingleLine(true);
            e.setMinHeight(dp(44));
            e.setGravity(Gravity.CENTER_VERTICAL);
        }
        parent.addView(e, new LinearLayout.LayoutParams(-1, -2));
        return e;
    }

    TextView text(String s, float size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(size); t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    TextView pill(String s, int bg, int fg, int stroke) {
        TextView t = text(s, 11.5f, fg, true);
        t.setBackground(round(bg, 999, stroke));
        t.setPadding(dp(8), dp(2), dp(8), dp(2));
        return t;
    }

    Button primaryButton(String s) {
        Button b = new Button(this);
        b.setText(s); b.setTextColor(Color.WHITE); b.setTextSize(15f); b.setAllCaps(false);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(round(INK, 10, 0));
        b.setMinWidth(0); b.setMinimumWidth(0);
        b.setMinHeight(0); b.setMinimumHeight(0);
        b.setPadding(dp(12), dp(6), dp(12), dp(6));
        b.setStateListAnimator(null);
        return b;
    }

    Button secondaryButton(String s) {
        Button b = new Button(this);
        b.setText(s); b.setTextColor(INK); b.setTextSize(14f); b.setAllCaps(false);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(round(SOFT, 10, BORDER));
        b.setMinWidth(0); b.setMinimumWidth(0);
        b.setMinHeight(0); b.setMinimumHeight(0);
        b.setPadding(dp(12), dp(6), dp(12), dp(6));
        b.setStateListAnimator(null);
        return b;
    }

    Button flatButton(String s) {
        Button b = new Button(this);
        b.setText(s); b.setAllCaps(false); b.setTextSize(14f);
        b.setMinWidth(0); b.setMinimumWidth(0);
        b.setMinHeight(0); b.setMinimumHeight(0);
        b.setPadding(dp(8), dp(4), dp(8), dp(4));
        b.setStateListAnimator(null);
        return b;
    }

    Button stepBtn(String s, boolean filled) {
        Button b = new Button(this);
        b.setText(s); b.setTextSize(17); b.setPadding(0, 0, 0, 0);
        b.setTextColor(filled ? Color.WHITE : INK);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(round(filled ? INK : SURFACE, 10, filled ? 0 : BORDER_STRONG));
        b.setStateListAnimator(null);
        return b;
    }

    GradientDrawable round(int color, int radiusDp, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        if (stroke != 0) g.setStroke(dp(1), stroke);
        return g;
    }

    LinearLayout.LayoutParams mlp(int w, int h, int l, int t, int r, int b) { return mlp(w, h, l, t, r, b, 0); }
    LinearLayout.LayoutParams mlp(int w, int h, int l, int t, int r, int b, float weight) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h, weight);
        p.setMargins(l, t, r, b);
        return p;
    }

    void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
    void alert(String title, String msg) {
        if (isFinishing() || isDestroyed()) return;
        trackDialog(new AlertDialog.Builder(this).setTitle(title).setMessage(msg).setPositiveButton("好", null).create()).show();
    }
    int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
