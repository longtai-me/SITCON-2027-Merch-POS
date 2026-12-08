package org.sitcon.merch.client;

import org.sitcon.merch.b1.B1Protocol;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.net.Uri;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.os.Build;
import android.os.Bundle;
import android.os.CountDownTimer;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.text.NumberFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * SITCON 2027 紀念品 POS — 通用 Android 手機／平板副收銀端（非 NB55 專用）：
 * - 透過區網 HTTPS + TLS SHA-256 指紋綁定連線至 NB55 主機
 * - 內建三層極速區網探索（<0.5 秒自動找到 NB55）
 * - 支援 Android 原生 NFC 感應 7-byte NTAG 會眾名牌
 * - 支援各收銀台獨立指定出單機（NB55 內建／特定已配對藍牙出單機／跟隨主機／不出單）
 */
public class ClientMainActivity extends Activity {
    private static final int C_BG = 0xFFF5F7F5;
    private static final int C_CARD = 0xFFFFFFFF;
    private static final int C_ACCENT = 0xFF4B8B3B;
    private static final int C_ACCENT_SOFT = 0xFFEAF4E7;
    private static final int C_TEXT = 0xFF1F2421;
    private static final int C_MUTED = 0xFF6B7280;
    private static final int C_BORDER = 0xFFE2E6E2;
    private static final int C_RED = 0xFFDC2626;
    private static final int C_ORANGE = 0xFFD97706;

    private static final int TAB_CHECKOUT = 0;
    private static final int TAB_ORDERS = 1;
    private static final int TAB_REPORT = 2;
    private static final int TAB_SETTINGS = 3;
    private static final int REQ_EXPORT_FILE = 4001;

    private static class CartLine {
        final String key, cat, name, sku;
        final int price, stockLimit, perBadgeLimit, remaining;
        int qty;

        CartLine(String key, String cat, String name, String sku, int price, int qty, int stockLimit, int perBadgeLimit, int remaining) {
            this.key = key; this.cat = cat; this.name = name; this.sku = sku;
            this.price = price; this.qty = qty;
            this.stockLimit = stockLimit; this.perBadgeLimit = perBadgeLimit; this.remaining = remaining;
        }
        int amount() { return price * qty; }
    }

    private SharedPreferences sp;
    private final PosApiClient api = new PosApiClient();
    private LanHostDiscovery discovery;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService netExec = Executors.newCachedThreadPool();
    private final NumberFormat nf = NumberFormat.getIntegerInstance(Locale.US);

    // Auth & Connection state
    private String serverUrl;
    private String pinnedFp;
    private String terminalName;
    private String printerTarget;
    private boolean keepAwake;
    private volatile boolean authenticated = false;
    private volatile boolean offline = false;
    private int activeTab = TAB_CHECKOUT;
    private JSONObject infoJson;
    private volatile long lastSyncRev = 0L;
    private long lastOkTs = 0L;
    private int pingFails = 0;
    private Bitmap cachedLogoBmp;
    private volatile boolean localBtPrinting = false;

    private final AtomicBoolean bgRunning = new AtomicBoolean(false);
    private final AtomicBoolean approvalPolling = new AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicInteger sessionGen = new java.util.concurrent.atomic.AtomicInteger(0);
    private Thread heartbeatThread;
    private Thread syncThread;

    // Checkout state
    private final List<CartLine> cart = new ArrayList<CartLine>();
    private String selectedCategory = "";
    private String paymentMethod = "現金";
    private String cashPaidText = "";
    private String paymentRef = "";
    private String orderNote = "";
    private String badgeUid = "";
    private String couponCode = "";
    private String couponLabel = "";
    private int couponDiscount = 0;
    private String activeClientOrderId = "";
    private boolean checkoutOutcomeUncertain = false;
    private boolean submittingCheckout = false;
    private TextView liveBadgeTextInDialog;
    private EditText liveBadgeEditInDialog;
    private LinearLayout discoveredHostsContainer;
    private int checkoutScrollY = 0;
    private ScrollView checkoutScrollView;
    private long couponCheckSeq = 0L;
    private boolean tlsDialogShowing = false;
    private boolean pinDialogShowing = false;
    private byte[] pendingExportBytes;
    private String pendingExportFilename;

    // Orders & Report state
    private JSONObject ordersJson;
    private String orderSearchQuery = "";
    private JSONObject reportJson;
    private String repMode = "shift";
    private String repShift = "";
    private String repTerminal = "";
    private String repCountedText = "";

    // Discovery list
    private List<LanHostDiscovery.DiscoveredHost> discoveredHosts = new ArrayList<LanHostDiscovery.DiscoveredHost>();
    private boolean discoveryScanning = false;

    // Root container
    private LinearLayout rootLayout;
    private NfcAdapter nfcAdapter;
    private LocalBtPrinter localBtPrinter;
    private String localBtAddr = "";
    private String localBtName = "";
    private B1BleNfcReader b1BleNfc;
    private String b1NfcAddr = "";
    private String b1NfcName = "";
    private Button liveB1ScanBtn;
    private TextView liveB1StatusTv;
    private AlertDialog b1NfcPickerDialog;
    private LinearLayout b1NfcPickerListBox;
    private static final int REQ_BT_PERM = 1002;
    private Runnable pendingLocalBtAction;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        sp = getSharedPreferences("sitcon_android_client", MODE_PRIVATE);
        serverUrl = sp.getString("server_url", "https://192.168.1.100:8081");
        pinnedFp = loadPinnedFpForUrl(serverUrl);
        String defTerm = "Android-" + (Build.MODEL != null && Build.MODEL.length() > 0 ? Build.MODEL.replaceAll("[^A-Za-z0-9\\-_]", "") : "POS");
        if (defTerm.length() > 18) defTerm = defTerm.substring(0, 18);
        terminalName = sp.getString("terminal_name", defTerm);
        printerTarget = sp.getString("printer_target", "default");
        localBtAddr = sp.getString("local_bt_addr", "");
        localBtName = sp.getString("local_bt_name", "");
        b1NfcAddr = sp.getString("b1_ble_nfc_addr", "");
        b1NfcName = sp.getString("b1_ble_nfc_name", "");
        keepAwake = sp.getBoolean("keep_awake", true);

        discovery = new LanHostDiscovery(this);
        nfcAdapter = NfcAdapter.getDefaultAdapter(this);
        localBtPrinter = new LocalBtPrinter(this);
        b1BleNfc = new B1BleNfcReader(this, new B1BleNfcReader.Listener() {
            @Override public void onB1StateChanged() {
                if (isUiDead()) return;
                if (b1BleNfc.isConnected() && !b1BleNfc.getConnectedAddr().isEmpty()) {
                    b1NfcAddr = b1BleNfc.getConnectedAddr();
                    b1NfcName = b1BleNfc.getConnectedName();
                    sp.edit().putString("b1_ble_nfc_addr", b1NfcAddr).putString("b1_ble_nfc_name", b1NfcName).apply();
                }
                refreshB1BadgeUi();
                refreshB1PickerList();
            }

            @Override public void onB1UidScanned(String uidHex14, String deviceName) {
                if (isUiDead()) return;
                badgeUid = uidHex14;
                if (liveBadgeEditInDialog != null) {
                    liveBadgeEditInDialog.setText(uidHex14);
                    liveBadgeEditInDialog.setSelection(uidHex14.length());
                    liveBadgeEditInDialog.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                }
                refreshB1BadgeUi();
                toast("✓ 已透過 " + deviceName + " 感應名牌（尾碼 ****" + uidHex14.substring(10) + "）");
            }

            @Override public void onB1Message(String msg, boolean isError) {
                if (!isUiDead()) toast(msg);
            }
        });
        b1BleNfc.setAutoListenEnabled(sp.getBoolean("b1_ble_nfc_auto_listen", true));

        rootLayout = new LinearLayout(this);
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        rootLayout.setBackgroundColor(C_BG);
        if (Build.VERSION.SDK_INT >= 30) {
            rootLayout.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                    v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                    return WindowInsets.CONSUMED;
                }
            });
        }
        setContentView(rootLayout);
        applyLightSystemBars();

        renderConnectScreen();
        startDiscovery();
    }

    @SuppressWarnings("deprecation")
    private void applyLightSystemBars() {
        Window win = getWindow();
        if (win == null) return;
        win.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        win.setStatusBarColor(C_CARD);
        win.setNavigationBarColor(C_CARD);
        if (Build.VERSION.SDK_INT >= 30) {
            View decor = win.getDecorView();
            if (decor != null) {
                WindowInsetsController ctrl = decor.getWindowInsetsController();
                if (ctrl != null) {
                    int flags = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    ctrl.setSystemBarsAppearance(flags, flags);
                }
            }
        } else {
            View decor = win.getDecorView();
            if (decor != null) {
                decor.setSystemUiVisibility(decor.getSystemUiVisibility()
                        | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                        | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateKeepScreenOn();
        enableNfcReader();
        if (authenticated) {
            reconnectNow(true);
            syncB1NfcContext();
        } else if (!approvalPolling.get()) {
            startDiscovery();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        disableNfcReader();
        if (b1BleNfc != null) {
            b1BleNfc.updateListenContext(false, false);
            b1BleNfc.stopDiscovery();
        }
        stopBackgroundLoops();
        discovery.stop();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private String hostFpKey(String urlStr) {
        try {
            java.net.URL u = new java.net.URL(PosApiClient.normalizeBaseUrl(urlStr));
            String h = u.getHost();
            if (h != null && !h.isEmpty()) return "pinned_fp_" + h.toLowerCase(Locale.US);
        } catch (Exception ignored) {}
        return "pinned_fp";
    }

    private String loadPinnedFpForUrl(String urlStr) {
        String key = hostFpKey(urlStr);
        if (sp.contains(key)) return sp.getString(key, "");
        String savedUrl = sp.getString("server_url", "");
        if (!savedUrl.isEmpty() && hostFpKey(savedUrl).equals(key)) {
            return sp.getString("pinned_fp", "");
        }
        return "";
    }

    private void savePinnedFpForUrl(String urlStr, String fp) {
        sp.edit().putString(hostFpKey(urlStr), fp).putString("pinned_fp", fp).apply();
    }

    private boolean isEditingSettingsDraft() {
        return activeTab == TAB_SETTINGS && (getCurrentFocus() instanceof EditText);
    }

    @Override
    protected void onDestroy() {
        approvalPolling.set(false);
        stopBackgroundLoops();
        discovery.stop();
        if (localBtPrinter != null) localBtPrinter.forceDisconnect();
        if (b1BleNfc != null) b1BleNfc.close();
        ui.removeCallbacksAndMessages(null);
        netExec.shutdownNow();
        super.onDestroy();
    }

    private boolean hasBtPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED;
        }
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    /** 本機直連出單機是 B1 時，名牌改由同一條 SPP 連線讀取（B1 在 BLE 連線期間不接受 SPP，不能兩條同時連）。 */
    private final B1BleNfcReader.SppBadgeLink sppBadgeLink = new B1BleNfcReader.SppBadgeLink() {
        @Override public boolean isLinkUp() { return localBtPrinter != null && localBtPrinter.isConnected(); }
        @Override public B1Protocol.NfcReading pollBadge() throws Exception {
            return localBtPrinter.pollB1Badge(localBtAddr);
        }
    };

    private boolean useSppBadgeLink() {
        return "local_bt".equals(printerTarget) && !localBtAddr.isEmpty() && B1Protocol.isB1Name(localBtName);
    }

    private void syncB1NfcContext() {
        if (b1BleNfc == null) return;
        boolean spp = useSppBadgeLink() && hasBtPermissions();
        b1BleNfc.setSppSource(spp ? sppBadgeLink : null, localBtName);
        boolean active = authenticated && activeTab == TAB_CHECKOUT && !submittingCheckout && !localBtPrinting && !isUiDead();
        boolean badgeEmpty = (liveBadgeEditInDialog != null)
                ? liveBadgeEditInDialog.getText().toString().trim().isEmpty()
                : badgeUid.isEmpty();
        if (!spp && active && b1BleNfc.isAutoListenEnabled() && !b1BleNfc.isConnected() && !b1BleNfc.isConnecting()
                && !b1NfcAddr.isEmpty() && hasBtPermissions()) {
            b1BleNfc.autoConnectWithBackoff(b1NfcAddr, b1NfcName);
        }
        b1BleNfc.updateListenContext(active, badgeEmpty);
    }

    private void withLocalBtPermission(Runnable action) {
        if (!hasBtPermissions()) {
            pendingLocalBtAction = action;
            if (Build.VERSION.SDK_INT >= 31) {
                requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN}, REQ_BT_PERM);
            } else {
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_BT_PERM);
            }
            return;
        }
        action.run();
    }

    private void refreshB1BadgeUi() {
        if (b1BleNfc == null) return;
        boolean badgeFilled = !badgeUid.isEmpty();
        if (liveB1ScanBtn != null) {
            if (b1BleNfc.isPolling()) {
                liveB1ScanBtn.setText("待命中");
                liveB1ScanBtn.setBackground(roundBg(C_ACCENT, 8, C_ACCENT));
                liveB1ScanBtn.setTextColor(Color.WHITE);
            } else if (b1BleNfc.isConnected() && badgeFilled) {
                liveB1ScanBtn.setText("重刷");
                liveB1ScanBtn.setBackground(roundBg(C_ACCENT_SOFT, 8, C_ACCENT));
                liveB1ScanBtn.setTextColor(C_ACCENT);
            } else if (b1BleNfc.isConnecting()) {
                liveB1ScanBtn.setText("連線中…");
                liveB1ScanBtn.setBackground(roundBg(C_ORANGE, 8, C_ORANGE));
                liveB1ScanBtn.setTextColor(Color.WHITE);
            } else {
                liveB1ScanBtn.setText("B1 感應");
                liveB1ScanBtn.setBackground(roundBg(C_ACCENT, 8, C_ACCENT));
                liveB1ScanBtn.setTextColor(Color.WHITE);
            }
        }
        if (liveB1StatusTv != null) {
            if (b1BleNfc.isPolling()) {
                String n = !b1BleNfc.getConnectedName().isEmpty() ? b1BleNfc.getConnectedName() : "B1";
                liveB1StatusTv.setText("● " + n + " 自動感應中（直接放上名牌即可）");
                liveB1StatusTv.setTextColor(C_ACCENT);
            } else if (b1BleNfc.isConnecting()) {
                liveB1StatusTv.setText("正在連線 " + (!b1NfcName.isEmpty() ? b1NfcName : "B1") + "…");
                liveB1StatusTv.setTextColor(C_ORANGE);
            } else if (b1BleNfc.isConnected()) {
                if (!b1BleNfc.isAutoListenEnabled()) {
                    liveB1StatusTv.setText("已暫停 " + b1BleNfc.getConnectedName() + " 自動感應");
                    liveB1StatusTv.setTextColor(C_MUTED);
                } else {
                    liveB1StatusTv.setText("已連線 " + b1BleNfc.getConnectedName() + "（清空或結帳後自動續掃）");
                    liveB1StatusTv.setTextColor(C_MUTED);
                }
            } else if (!b1NfcName.isEmpty()) {
                liveB1StatusTv.setText("上次感應器：" + b1NfcName + "（點「B1 感應」重連）");
                liveB1StatusTv.setTextColor(C_MUTED);
            } else {
                liveB1StatusTv.setText("無 NFC 平板／手機可連線 B1 自動感應名牌");
                liveB1StatusTv.setTextColor(C_MUTED);
            }
        }
    }

    private void refreshB1PickerList() {
        if (b1NfcPickerListBox == null || b1BleNfc == null) return;
        b1NfcPickerListBox.removeAllViews();
        List<B1BleNfcReader.DiscoveredB1> list = b1BleNfc.getDiscovered();
        if (list.isEmpty()) {
            TextView empty = tv(b1BleNfc.isScanningDevices()
                    ? "正在搜尋附近的 NIIMBOT B1（B1-SITCON-*）…"
                    : "尚未搜尋到 B1，請確認 B1 已開機後點「重新掃描」", 13, C_MUTED, false);
            empty.setPadding(0, dp(8), 0, dp(8));
            b1NfcPickerListBox.addView(empty);
            return;
        }
        for (final B1BleNfcReader.DiscoveredB1 d : list) {
            LinearLayout row = hRow();
            row.setPadding(dp(12), dp(11), dp(12), dp(11));
            row.setBackground(roundBg(C_BG, 10, C_BORDER));
            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);
            info.addView(tv(d.name, 14, C_TEXT, true));
            info.addView(tv(d.address + "  ·  " + d.rssi + " dBm", 11, C_MUTED, false));
            row.addView(info, lpWeight(1));
            Button btnUse = smallBtn("連線感應", C_ACCENT, Color.WHITE);
            btnUse.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (b1NfcPickerDialog != null) b1NfcPickerDialog.dismiss();
                    b1BleNfc.setAutoListenEnabled(true);
                    sp.edit().putBoolean("b1_ble_nfc_auto_listen", true).apply();
                    b1BleNfc.clearLiftOffHold();
                    b1BleNfc.connect(d.address, d.name);
                    syncB1NfcContext();
                }
            });
            row.addView(btnUse);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = dp(8);
            b1NfcPickerListBox.addView(row, rlp);
        }
    }

    private void showB1NfcPickerDialog() {
        withLocalBtPermission(new Runnable() {
            @Override public void run() {
                LinearLayout box = new LinearLayout(ClientMainActivity.this);
                box.setOrientation(LinearLayout.VERTICAL);
                box.setPadding(dp(18), dp(12), dp(18), dp(8));
                if (b1BleNfc.isConnected()) {
                    TextView cur = tv("目前連線：" + b1BleNfc.getConnectedName(), 13, C_ACCENT, true);
                    cur.setPadding(0, 0, 0, dp(8));
                    box.addView(cur);
                }
                b1NfcPickerListBox = new LinearLayout(ClientMainActivity.this);
                b1NfcPickerListBox.setOrientation(LinearLayout.VERTICAL);
                box.addView(b1NfcPickerListBox);
                TextView tip = tv(useSppBadgeLink()
                        ? "本機已直連 B1 出單：名牌直接由同一條藍牙出單連線讀取，不需要另外連線（B1 無法同時接受兩種藍牙連線）。"
                        : "連線後點「B1 感應」並將會眾名牌貼近 B1 機身感應區。", 12, C_MUTED, false);
                tip.setPadding(0, dp(10), 0, 0);
                box.addView(tip);

                ScrollView svPicker = new ScrollView(ClientMainActivity.this);
                svPicker.addView(box);
                AlertDialog.Builder b = new AlertDialog.Builder(ClientMainActivity.this)
                        .setTitle("選擇 B1 名牌感應器")
                        .setView(svPicker)
                        .setNeutralButton("重新掃描", null)
                        .setNegativeButton("關閉", null);
                if (b1BleNfc.isConnected() || !b1NfcAddr.isEmpty()) {
                    b.setPositiveButton("中斷並清除記憶", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) {
                            b1BleNfc.disconnect();
                            b1NfcAddr = "";
                            b1NfcName = "";
                            sp.edit().remove("b1_ble_nfc_addr").remove("b1_ble_nfc_name").apply();
                            refreshB1BadgeUi();
                            toast("已中斷 B1 感應器");
                        }
                    });
                }
                b1NfcPickerDialog = b.create();
                b1NfcPickerDialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
                    @Override public void onDismiss(DialogInterface d) {
                        if (b1BleNfc != null) b1BleNfc.stopDiscovery();
                        b1NfcPickerListBox = null;
                        b1NfcPickerDialog = null;
                    }
                });
                b1NfcPickerDialog.show();
                Button btnRescan = b1NfcPickerDialog.getButton(DialogInterface.BUTTON_NEUTRAL);
                if (btnRescan != null) {
                    btnRescan.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            b1BleNfc.startDiscovery();
                            refreshB1PickerList();
                        }
                    });
                }
                b1BleNfc.startDiscovery();
                refreshB1PickerList();
            }
        });
    }

    private void onTapB1ScanBadge() {
        withLocalBtPermission(new Runnable() {
            @Override public void run() {
                if (b1BleNfc.isPolling()) {
                    b1BleNfc.setAutoListenEnabled(false);
                    sp.edit().putBoolean("b1_ble_nfc_auto_listen", false).apply();
                    toast("已暫停 B1 自動感應（再按一下恢復）");
                    return;
                }
                b1BleNfc.clearLiftOffHold();
                b1BleNfc.setAutoListenEnabled(true);
                sp.edit().putBoolean("b1_ble_nfc_auto_listen", true).apply();
                if (!badgeUid.isEmpty() && liveBadgeEditInDialog != null) {
                    badgeUid = "";
                    liveBadgeEditInDialog.setText("");
                }
                if (b1BleNfc.isSppMode() || b1BleNfc.isConnected()) {
                    syncB1NfcContext();
                } else if (!b1NfcAddr.isEmpty()) {
                    b1BleNfc.connect(b1NfcAddr, b1NfcName);
                    syncB1NfcContext();
                } else {
                    showB1NfcPickerDialog();
                }
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_BT_PERM) {
            boolean ok = grantResults != null && grantResults.length > 0;
            if (ok) {
                for (int r : grantResults) {
                    if (r != PackageManager.PERMISSION_GRANTED) { ok = false; break; }
                }
            }
            Runnable act = pendingLocalBtAction;
            pendingLocalBtAction = null;
            if (ok && act != null) act.run();
            else toast("需要完整藍牙（及舊版定位）權限才能連線 B1 感應器與出單機");
        }
    }

    private int currentHostDensity() {
        JSONObject pObj = infoJson != null ? infoJson.optJSONObject("printer") : null;
        return pObj != null ? pObj.optInt("density", 3) : 3;
    }

    /** 主機「B1 出單提示音」設定（本機直連 B1 同樣遵循）。 */
    private boolean currentHostB1Beep() {
        JSONObject pObj = infoJson != null ? infoJson.optJSONObject("printer") : null;
        return pObj != null && pObj.optBoolean("b1Beep", false);
    }

    private void printOrderViaLocalBt(final long orderId, final String label) {
        withLocalBtPermission(new Runnable() {
            @Override public void run() {
                localBtPrinting = true;
                syncB1NfcContext();
                toast("本機藍牙列印中（" + label + "）…");
                final String addr = localBtAddr;
                final int density = currentHostDensity();
                final boolean b1Beep = currentHostB1Beep();
                netExec.execute(new Runnable() {
                    @Override public void run() {
                        Bitmap bmp = null;
                        try {
                            byte[] png = api.fetchOrderPreviewPng(orderId, label);
                            bmp = BitmapFactory.decodeByteArray(png, 0, png.length);
                            if (bmp == null) throw new Exception("無法解析收據影像");
                            localBtPrinter.printBitmap(bmp, addr, density, b1Beep, null);
                            final String devName = localBtPrinter.getDeviceName();
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (!isUiDead()) toast("✓ 本機藍牙已印出：" + label + (devName.isEmpty() ? "" : "（" + devName + "）"));
                                }
                            });
                        } catch (final Exception e) {
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (!isUiDead()) toast("本機藍牙列印失敗：" + e.getMessage());
                                }
                            });
                        } finally {
                            if (bmp != null && !bmp.isRecycled()) bmp.recycle();
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    localBtPrinting = false;
                                    syncB1NfcContext();
                                }
                            });
                        }
                    }
                });
            }
        });
    }

    private void showLocalBtPickerDialog() {
        withLocalBtPermission(new Runnable() {
            @Override public void run() {
                try {
                    final List<LocalBtPrinter.PairedDevice> list = localBtPrinter.listPairedDevices();
                    if (list.isEmpty()) {
                        toast("本機尚未配對任何藍牙出單機，請先至 Android「設定 → 藍牙」配對");
                        return;
                    }
                    String[] labels = new String[list.size()];
                    for (int i = 0; i < list.size(); i++) {
                        labels[i] = list.get(i).name + "\n" + list.get(i).address;
                    }
                    new AlertDialog.Builder(ClientMainActivity.this)
                            .setTitle("選擇本機藍牙出單機")
                            .setItems(labels, new DialogInterface.OnClickListener() {
                                @Override public void onClick(DialogInterface d, int which) {
                                    final LocalBtPrinter.PairedDevice chosen = list.get(which);
                                    localBtAddr = chosen.address;
                                    localBtName = chosen.name;
                                    printerTarget = "local_bt";
                                    sp.edit()
                                            .putString("local_bt_addr", localBtAddr)
                                            .putString("local_bt_name", localBtName)
                                            .putString("printer_target", "local_bt")
                                            .apply();
                                    toast("正在連線本機藍牙：" + localBtName + "…");
                                    final boolean hadBle = b1BleNfc != null && (b1BleNfc.isConnected() || b1BleNfc.isConnecting()) && !b1BleNfc.isSppMode();
                                    if (hadBle) b1BleNfc.disconnect();
                                    netExec.execute(new Runnable() {
                                        @Override public void run() {
                                            try {
                                                if (hadBle) { try { Thread.sleep(320L); } catch (InterruptedException ignored) {} }
                                                localBtPrinter.connect(localBtAddr, null);
                                                ui.post(new Runnable() {
                                                    @Override public void run() {
                                                        if (isUiDead()) return;
                                                        toast("✓ 已連線本機藍牙：" + localBtName);
                                                        renderMainScreen();
                                                    }
                                                });
                                            } catch (final Exception e) {
                                                ui.post(new Runnable() {
                                                    @Override public void run() {
                                                        if (isUiDead()) return;
                                                        toast("本機藍牙連線失敗：" + e.getMessage());
                                                        renderMainScreen();
                                                    }
                                                });
                                            }
                                        }
                                    });
                                }
                            })
                            .setNegativeButton("取消", null)
                            .show();
                } catch (Exception e) {
                    toast("無法讀取本機藍牙裝置：" + e.getMessage());
                }
            }
        });
    }

    private int screenWidthDp() {
        return getResources().getConfiguration().screenWidthDp;
    }

    private boolean isTabletWide() {
        Configuration cfg = getResources().getConfiguration();
        return cfg.screenWidthDp >= 720 && cfg.smallestScreenWidthDp >= 580;
    }

    private int productGridColumns() {
        return screenWidthDp() >= 1000 ? 3 : 2;
    }

    private LinearLayout makeCenteredScrollBody(LinearLayout parent, int maxWidthDp, int padH, int padTop, int padBot) {
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(padH), dp(padTop), dp(padH), dp(padBot));
        if (screenWidthDp() > maxWidthDp) {
            LinearLayout centerWrap = new LinearLayout(this);
            centerWrap.setOrientation(LinearLayout.VERTICAL);
            centerWrap.setGravity(Gravity.CENTER_HORIZONTAL);
            centerWrap.addView(body, new LinearLayout.LayoutParams(dp(maxWidthDp), ViewGroup.LayoutParams.WRAP_CONTENT));
            sv.addView(centerWrap);
        } else {
            sv.addView(body);
        }
        parent.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return body;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (isUiDead()) return;
        if (authenticated) {
            if (!isEditingSettingsDraft()) renderMainScreen();
        } else if (!approvalPolling.get()) {
            renderConnectScreen();
        }
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (submittingCheckout) return;
        if (authenticated && activeTab != TAB_CHECKOUT) {
            activeTab = TAB_CHECKOUT;
            renderMainScreen();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_EXPORT_FILE && resultCode == RESULT_OK && data != null && data.getData() != null && pendingExportBytes != null) {
            final Uri uri = data.getData();
            final byte[] bytes = pendingExportBytes;
            final String fname = pendingExportFilename;
            pendingExportBytes = null;
            netExec.execute(new Runnable() {
                @Override public void run() {
                    try {
                        OutputStream os = getContentResolver().openOutputStream(uri);
                        if (os != null) {
                            os.write(bytes);
                            os.flush();
                            os.close();
                        }
                        ui.post(new Runnable() { @Override public void run() { toast("已匯出檔案：" + fname); } });
                    } catch (final Exception e) {
                        ui.post(new Runnable() { @Override public void run() { toast("儲存檔案失敗：" + e.getMessage()); } });
                    }
                }
            });
        }
    }

    private void launchFileExport(String filename, String mime, byte[] bytes) {
        pendingExportBytes = bytes;
        pendingExportFilename = filename;
        Intent it = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        it.addCategory(Intent.CATEGORY_OPENABLE);
        it.setType(mime);
        it.putExtra(Intent.EXTRA_TITLE, filename);
        try {
            startActivityForResult(it, REQ_EXPORT_FILE);
        } catch (Exception e) {
            pendingExportBytes = null;
            toast("此裝置無法開啟檔案儲存視窗");
        }
    }

    private void updateKeepScreenOn() {
        if (authenticated && keepAwake) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    // ---------- Android Native NFC NTAG Reader ----------

    private void enableNfcReader() {
        if (nfcAdapter == null || !nfcAdapter.isEnabled()) return;
        try {
            int flags = NfcAdapter.FLAG_READER_NFC_A | NfcAdapter.FLAG_READER_NFC_B
                    | NfcAdapter.FLAG_READER_NFC_F | NfcAdapter.FLAG_READER_NFC_V
                    | NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK;
            nfcAdapter.enableReaderMode(this, new NfcAdapter.ReaderCallback() {
                @Override public void onTagDiscovered(Tag tag) {
                    if (tag == null || tag.getId() == null || tag.getId().length != 7) {
                        ui.post(new Runnable() {
                            @Override public void run() { toast("非 SITCON 7-byte NTAG 名牌，請確認卡片類型"); }
                        });
                        return;
                    }
                    final String hex = toHex(tag.getId());
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (isUiDead() || !authenticated) return;
                            badgeUid = hex;
                            String masked = hex.length() >= 4 ? ("****" + hex.substring(hex.length() - 4)) : hex;
                            if (liveBadgeTextInDialog != null) {
                                liveBadgeTextInDialog.setText("✓ 已感應名牌：" + masked);
                                liveBadgeTextInDialog.setTextColor(C_ACCENT);
                            }
                            if (liveBadgeEditInDialog != null) {
                                liveBadgeEditInDialog.setText(hex);
                            }
                            toast("已感應會眾名牌：" + masked);
                            if (activeTab == TAB_CHECKOUT && !submittingCheckout) renderMainScreen();
                        }
                    });
                }
            }, flags, null);
        } catch (Exception ignored) {}
    }

    private void disableNfcReader() {
        if (nfcAdapter != null) {
            try { nfcAdapter.disableReaderMode(this); } catch (Exception ignored) {}
        }
    }

    private static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.US, "%02X", x & 0xFF));
        return sb.toString();
    }

    // ---------- Discovery ----------

    private void startDiscovery() {
        discovery.start(serverUrl, new LanHostDiscovery.Listener() {
            @Override public void onHostsUpdated(List<LanHostDiscovery.DiscoveredHost> hosts, boolean scanning) {
                discoveredHosts = hosts;
                discoveryScanning = scanning;
                if (!authenticated && !approvalPolling.get()) {
                    if (discoveredHostsContainer != null) {
                        populateDiscoveredHosts(discoveredHostsContainer);
                    } else {
                        renderConnectScreen();
                    }
                }
            }
        });
    }

    // ---------- Connect & Auth Flow ----------

    private void renderConnectScreen() {
        rootLayout.removeAllViews();
        LinearLayout body = makeCenteredScrollBody(rootLayout, 560, 18, 24, 32);

        // Title
        TextView title = tv("SITCON 2027 紀念品 POS", 22, C_TEXT, true);
        title.setGravity(Gravity.CENTER);
        body.addView(title);
        TextView sub = tv("Android 收銀端 · 支援原生 NFC 名牌感應與 TLS 指紋綁定", 12, C_MUTED, false);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, dp(4), 0, dp(18));
        body.addView(sub);

        // Auto-discovered hosts card
        LinearLayout discCard = card();
        LinearLayout discHd = hRow();
        discHd.addView(tv("自動偵測現場 NB55 主機", 15, C_TEXT, true), lpWeight(1));
        Button btnRescan = smallBtn("重新掃描", C_ACCENT_SOFT, C_ACCENT);
        btnRescan.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startDiscovery(); }
        });
        discHd.addView(btnRescan);
        discCard.addView(discHd);
        discoveredHostsContainer = new LinearLayout(this);
        discoveredHostsContainer.setOrientation(LinearLayout.VERTICAL);
        populateDiscoveredHosts(discoveredHostsContainer);
        discCard.addView(discoveredHostsContainer);
        body.addView(discCard);

        // Manual connect card
        LinearLayout connCard = card();
        connCard.addView(tv("手動連線至 NB55 主機", 15, C_TEXT, true));
        connCard.addView(fieldLabel("NB55 HTTPS 網址（僅填 IP 會自動補上 :8081）"));
        final EditText etUrl = inputField("https://192.168.1.100:8081", serverUrl, InputType.TYPE_TEXT_VARIATION_URI);
        connCard.addView(etUrl);

        connCard.addView(fieldLabel("本機收銀台名稱"));
        final EditText etTerm = inputField("例如：Android-A台", terminalName, InputType.TYPE_CLASS_TEXT);
        connCard.addView(etTerm);

        connCard.addView(fieldLabel("TLS SHA-256 指紋（選填，留空將於首次連線時核對）"));
        final EditText etFp = inputField("AA:BB:CC:...", pinnedFp, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        etFp.setTextSize(11);
        connCard.addView(etFp);

        Button btnConn = primaryBtn("連線至 NB55");
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(14);
        btnConn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                serverUrl = PosApiClient.normalizeBaseUrl(etUrl.getText().toString());
                String tName = etTerm.getText().toString().trim();
                if (!tName.isEmpty()) terminalName = tName;
                String fpInput = etFp.getText().toString().trim();
                pinnedFp = fpInput.isEmpty() ? loadPinnedFpForUrl(serverUrl) : fpInput;
                sp.edit()
                        .putString("server_url", serverUrl)
                        .putString("terminal_name", terminalName)
                        .apply();
                if (!fpInput.isEmpty()) savePinnedFpForUrl(serverUrl, pinnedFp);
                connectToHost();
            }
        });
        connCard.addView(btnConn, blp);
        body.addView(connCard);
    }

    private void populateDiscoveredHosts(LinearLayout container) {
        container.removeAllViews();
        if (discoveredHosts.isEmpty()) {
            TextView st = tv(discoveryScanning ? "極速掃描同 Wi-Fi 主機中…" : "未偵測到主機，請確認連上攤位 Wi-Fi 或於下方手動輸入 IP", 12, C_MUTED, false);
            st.setPadding(0, dp(8), 0, 0);
            container.addView(st);
        } else {
            for (final LanHostDiscovery.DiscoveredHost h : discoveredHosts) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(12), dp(10), dp(12), dp(10));
                row.setBackground(roundBg(C_BG, 10, C_BORDER));
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.topMargin = dp(8);
                LinearLayout left = new LinearLayout(this);
                left.setOrientation(LinearLayout.VERTICAL);
                left.addView(tv(h.name, 14, C_TEXT, true));
                left.addView(tv(h.urlString() + (h.version.isEmpty() ? "" : " · v" + h.version), 12, C_MUTED, false));
                row.addView(left, lpWeight(1));
                row.addView(tv("連線 ›", 14, C_ACCENT, true));
                row.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        serverUrl = h.urlString();
                        pinnedFp = loadPinnedFpForUrl(serverUrl);
                        sp.edit().putString("server_url", serverUrl).apply();
                        connectToHost();
                    }
                });
                container.addView(row, rlp);
            }
        }
    }

    private void connectToHost() {
        toast("連線中：" + serverUrl);
        netExec.execute(new Runnable() {
            @Override public void run() {
                try {
                    api.configure(serverUrl, pinnedFp);
                    final JSONObject info = api.fetchInfo(6000);
                    lastOkTs = System.currentTimeMillis();
                    ui.post(new Runnable() {
                        @Override public void run() {
                            handleInfoAfterConnect(info);
                        }
                    });
                } catch (final PosApiClient.UntrustedCertException uce) {
                    ui.post(new Runnable() {
                        @Override public void run() { showTlsConfirmDialog(uce); }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        @Override public void run() { toast("連線失敗：" + e.getMessage()); }
                    });
                }
            }
        });
    }

    private void showTlsConfirmDialog(final PosApiClient.UntrustedCertException uce) {
        if (isUiDead() || tlsDialogShowing) return;
        tlsDialogShowing = true;
        StringBuilder msg = new StringBuilder();
        msg.append("主機：").append(uce.host).append("\n\n");
        msg.append("請核對 NB55 螢幕上的 TLS SHA-256 指紋：\n").append(uce.fingerprint);
        if (uce.isMismatch && uce.expectedFingerprint != null) {
            msg.append("\n\n⚠️ 先前已綁定指紋：\n").append(uce.expectedFingerprint);
        }
        final boolean[] trusted = {false};
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(uce.isMismatch ? "警告：主機憑證指紋已變更" : "首次連線 HTTPS 憑證核對")
                .setMessage(msg.toString())
                .setPositiveButton("指紋一致，信任並連線", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        trusted[0] = true;
                        pinnedFp = uce.fingerprint;
                        String hostKey = (uce.host != null && !uce.host.isEmpty()) ? ("https://" + uce.host) : serverUrl;
                        savePinnedFpForUrl(hostKey, pinnedFp);
                        if (authenticated) reconnectNow(false);
                        else connectToHost();
                    }
                })
                .setNegativeButton("取消", null)
                .create();
        dlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface d) {
                tlsDialogShowing = false;
                if (!trusted[0] && authenticated && !isUiDead()) {
                    offline = true;
                    toast("尚未信任主機憑證，請點上方「立即重連」重新核對");
                    renderMainScreen();
                }
            }
        });
        dlg.show();
    }

    private void handleInfoAfterConnect(JSONObject info) {
        applyInfo(info);
        if (info.optBoolean("needPin", false)) {
            showPinDialog();
        } else if (info.optBoolean("needWebLogin", false)) {
            beginWebLoginApproval();
        } else {
            enterAuthenticated();
        }
    }

    private void showPinDialog() {
        if (pinDialogShowing) return;
        pinDialogShowing = true;
        final EditText etPin = inputField("請輸入網頁存取碼（支援英數）", "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        LinearLayout wrap = new LinearLayout(this);
        wrap.setPadding(dp(20), dp(12), dp(20), dp(4));
        wrap.addView(etPin, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("輸入網頁存取碼")
                .setView(wrap)
                .setCancelable(false)
                .setPositiveButton("驗證", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        final String pin = etPin.getText().toString().trim();
                        netExec.execute(new Runnable() {
                            @Override public void run() {
                                try {
                                    JSONObject res = api.submitPin(pin);
                                    if (!res.optBoolean("ok", false)) throw new Exception(res.optString("error", "存取碼錯誤"));
                                    final JSONObject info = api.fetchInfo(6000);
                                    ui.post(new Runnable() {
                                        @Override public void run() { handleInfoAfterConnect(info); }
                                    });
                                } catch (final Exception e) {
                                    ui.post(new Runnable() {
                                        @Override public void run() {
                                            toast(e.getMessage());
                                            showPinDialog();
                                        }
                                    });
                                }
                            }
                        });
                    }
                })
                .setNegativeButton("取消", null)
                .create();
        dlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface d) { pinDialogShowing = false; }
        });
        dlg.show();
    }

    private void beginWebLoginApproval() {
        approvalPolling.set(true);
        discovery.stop();
        netExec.execute(new Runnable() {
            @Override public void run() {
                try {
                    final JSONObject req = api.requestWebLogin();
                    if (!req.optBoolean("ok", false)) throw new Exception(req.optString("error", "無法發起登入申請"));
                    final String reqId = req.optString("reqId", "");
                    final String code = req.optString("code", "");
                    final String cip = req.optString("clientIp", "");
                    ui.post(new Runnable() {
                        @Override public void run() { renderApprovalScreen(code, cip); }
                    });
                    pollApprovalLoop(reqId);
                } catch (final Exception e) {
                    approvalPolling.set(false);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            toast("登入申請失敗：" + e.getMessage());
                            renderConnectScreen();
                        }
                    });
                }
            }
        });
    }

    private void renderApprovalScreen(String code, String clientIp) {
        discoveredHostsContainer = null;
        rootLayout.removeAllViews();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(24), dp(48), dp(24), dp(24));

        LinearLayout c = card();
        c.setGravity(Gravity.CENTER_HORIZONTAL);
        c.addView(tv("等待 NB55 實體機核准", 18, C_TEXT, true));
        TextView hint = tv("請持授權工作人員卡於 NB55 核對以下 4 位數驗證碼並點選「核准登入」：", 13, C_MUTED, false);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, dp(10), 0, dp(16));
        c.addView(hint);

        TextView codeTv = tv(code, 38, C_ACCENT, true);
        codeTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        codeTv.setPadding(dp(24), dp(14), dp(24), dp(14));
        codeTv.setBackground(roundBg(C_ACCENT_SOFT, 14, 0));
        c.addView(codeTv);

        if (!clientIp.isEmpty()) {
            TextView ipTv = tv("本機來源 IP：" + clientIp, 12, C_MUTED, false);
            ipTv.setPadding(0, dp(10), 0, 0);
            c.addView(ipTv);
        }

        TextView waitTv = tv("自動輪詢核准狀態中…", 12, C_MUTED, false);
        waitTv.setPadding(0, dp(14), 0, dp(16));
        c.addView(waitTv);

        Button btnCancel = smallBtn("取消返回", 0xFFFEE2E2, C_RED);
        btnCancel.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                approvalPolling.set(false);
                renderConnectScreen();
                startDiscovery();
            }
        });
        c.addView(btnCancel);
        box.addView(c, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        rootLayout.addView(box, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void pollApprovalLoop(String reqId) {
        int errors = 0;
        while (approvalPolling.get()) {
            try { Thread.sleep(1500L); } catch (InterruptedException ie) { return; }
            if (!approvalPolling.get()) return;
            try {
                JSONObject st = api.pollWebLoginStatus(reqId);
                errors = 0;
                String status = st.optString("status", "");
                if ("approved".equals(status)) {
                    approvalPolling.set(false);
                    JSONObject fetched = null;
                    for (int i = 0; i < 3; i++) {
                        if (i > 0) try { Thread.sleep(500L); } catch (InterruptedException ignored) {}
                        try { fetched = api.fetchInfo(6000); break; } catch (Exception ignored) {}
                    }
                    final JSONObject finalInfo = fetched;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (finalInfo == null || finalInfo.optBoolean("needWebLogin", false)) {
                                toast("核准後載入資料失敗，請重新連線");
                                renderConnectScreen();
                                return;
                            }
                            applyInfo(finalInfo);
                            enterAuthenticated();
                            toast("已登入：" + staffName());
                        }
                    });
                    return;
                } else if ("cancelled".equals(status) || "rejected".equals(status)) {
                    approvalPolling.set(false);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            toast("NB55 已拒絕此登入申請");
                            renderConnectScreen();
                            startDiscovery();
                        }
                    });
                    return;
                } else if ("expired".equals(status)) {
                    approvalPolling.set(false);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            toast("驗證碼已逾期，請重新申請");
                            renderConnectScreen();
                            startDiscovery();
                        }
                    });
                    return;
                }
            } catch (final PosApiClient.ApiHttpException ahe) {
                if (ahe.status == 401 || ahe.status == 403 || ahe.needPin) {
                    approvalPolling.set(false);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            toast(ahe.getMessage());
                            renderConnectScreen();
                        }
                    });
                    return;
                }
                if (++errors >= 3) {
                    approvalPolling.set(false);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            toast("輪詢失敗：" + ahe.getMessage());
                            renderConnectScreen();
                        }
                    });
                    return;
                }
            } catch (final Exception e) {
                if (++errors >= 3) {
                    approvalPolling.set(false);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            toast("等待核准時斷線：" + e.getMessage());
                            renderConnectScreen();
                        }
                    });
                    return;
                }
            }
        }
    }

    private void enterAuthenticated() {
        authenticated = true;
        offline = false;
        pingFails = 0;
        discovery.stop();
        updateKeepScreenOn();
        startBackgroundLoops();
        renderMainScreen();
    }

    // ---------- Background Heartbeat & Sync Loops ----------

    private void startBackgroundLoops() {
        stopBackgroundLoops();
        bgRunning.set(true);

        final int hbGen = sessionGen.get();
        heartbeatThread = new Thread(new Runnable() {
            @Override public void run() {
                while (bgRunning.get() && hbGen == sessionGen.get()) {
                    try { Thread.sleep(3000L); } catch (InterruptedException ie) { return; }
                    if (!bgRunning.get() || hbGen != sessionGen.get()) return;
                    if (!offline && (System.currentTimeMillis() - lastOkTs) < 3000L) continue;
                    try {
                        api.ping();
                        if (hbGen != sessionGen.get()) return;
                        lastOkTs = System.currentTimeMillis();
                        pingFails = 0;
                        if (offline) {
                            offline = false;
                            refreshInfoBg();
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (isUiDead() || !authenticated || hbGen != sessionGen.get()) return;
                                    toast("已恢復與 NB55 主機連線");
                                    if (!submittingCheckout && !isEditingSettingsDraft()) renderMainScreen();
                                }
                            });
                        }
                    } catch (final PosApiClient.UntrustedCertException uce) {
                        if (hbGen != sessionGen.get()) return;
                        offline = true;
                        bgRunning.set(false);
                        ui.post(new Runnable() {
                            @Override public void run() {
                                if (isUiDead() || hbGen != sessionGen.get()) return;
                                showTlsConfirmDialog(uce);
                            }
                        });
                        return;
                    } catch (final PosApiClient.ApiHttpException ahe) {
                        if (hbGen != sessionGen.get()) return;
                        if (ahe.needPin || ahe.needWebLogin) {
                            handleSessionExpired(ahe.needPin, ahe.getMessage());
                            return;
                        }
                    } catch (Exception e) {
                        if (hbGen != sessionGen.get()) return;
                        if (++pingFails >= 2 && !offline) {
                            offline = true;
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (!isUiDead() && authenticated && hbGen == sessionGen.get() && !submittingCheckout && !isEditingSettingsDraft()) renderMainScreen();
                                }
                            });
                        }
                    }
                }
            }
        }, "ClientHeartbeat");
        heartbeatThread.start();

        syncThread = new Thread(new Runnable() {
            @Override public void run() {
                long backoff = 1000L;
                while (bgRunning.get()) {
                    try {
                        JSONObject r = api.syncLongPoll(lastSyncRev, 12);
                        backoff = 1000L;
                        lastOkTs = System.currentTimeMillis();
                        long rev = r.optLong("rev", lastSyncRev);
                        if (rev > 0L) lastSyncRev = rev;
                        if (r.optBoolean("changed", false) && r.has("info")) {
                            final JSONObject updated = r.optJSONObject("info");
                            final int flags = r.optInt("flags", 0);
                            final int snapGen = sessionGen.get();
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (isUiDead() || !authenticated || snapGen != sessionGen.get()) return;
                                    boolean typing = (getCurrentFocus() instanceof EditText);
                                    if (updated != null) {
                                        applyInfo(updated);
                                        if (activeTab == TAB_CHECKOUT && !submittingCheckout && !typing) {
                                            renderMainScreen();
                                        }
                                    }
                                    if ((flags & 19) != 0 && !typing) {
                                        if (activeTab == TAB_ORDERS) loadOrdersBg();
                                        else if (activeTab == TAB_REPORT) loadReportBg();
                                    }
                                }
                            });
                        }
                        int pause = Math.max(150, r.optInt("retryMs", 150));
                        Thread.sleep(pause);
                    } catch (InterruptedException ie) {
                        return;
                    } catch (final PosApiClient.UntrustedCertException uce) {
                        offline = true;
                        bgRunning.set(false);
                        ui.post(new Runnable() {
                            @Override public void run() { showTlsConfirmDialog(uce); }
                        });
                        return;
                    } catch (final PosApiClient.ApiHttpException ahe) {
                        if (ahe.needPin || ahe.needWebLogin) {
                            handleSessionExpired(ahe.needPin, ahe.getMessage());
                            return;
                        }
                        try { Thread.sleep(backoff); } catch (InterruptedException ie) { return; }
                        backoff = Math.min(4000L, backoff * 2L);
                    } catch (Exception e) {
                        try { Thread.sleep(backoff); } catch (InterruptedException ie) { return; }
                        backoff = Math.min(4000L, backoff * 2L);
                    }
                }
            }
        }, "ClientSync");
        syncThread.start();
    }

    private void stopBackgroundLoops() {
        bgRunning.set(false);
        if (heartbeatThread != null) { heartbeatThread.interrupt(); heartbeatThread = null; }
        if (syncThread != null) { syncThread.interrupt(); syncThread = null; }
    }

    private void handleSessionExpired(final boolean needPin, final String msg) {
        sessionGen.incrementAndGet();
        stopBackgroundLoops();
        authenticated = false;
        ui.post(new Runnable() {
            @Override public void run() {
                if (b1BleNfc != null) b1BleNfc.stopPollingBadge();
                updateKeepScreenOn();
                toast(msg != null && !msg.isEmpty() ? msg : "連線已登出，請重新登入");
                renderConnectScreen();
                if (needPin) showPinDialog();
            }
        });
    }

    private void reconnectNow(final boolean silent) {
        stopBackgroundLoops();
        netExec.execute(new Runnable() {
            @Override public void run() {
                try {
                    api.configure(serverUrl, pinnedFp);
                    final JSONObject info = api.fetchInfo(6000);
                    if (info.optBoolean("needPin", false) || info.optBoolean("needWebLogin", false)) {
                        handleSessionExpired(info.optBoolean("needPin", false), "連線已登出，請重新登入");
                        return;
                    }
                    lastOkTs = System.currentTimeMillis();
                    pingFails = 0;
                    offline = false;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (isUiDead()) return;
                            applyInfo(info);
                            startBackgroundLoops();
                            if (!submittingCheckout && (!silent || !isEditingSettingsDraft())) renderMainScreen();
                            if (!silent) toast("已重新連線並同步最新狀態");
                        }
                    });
                } catch (final PosApiClient.UntrustedCertException uce) {
                    offline = true;
                    ui.post(new Runnable() {
                        @Override public void run() { showTlsConfirmDialog(uce); }
                    });
                } catch (final Exception e) {
                    offline = true;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (isUiDead()) return;
                            if (!silent) toast("重連失敗：" + e.getMessage());
                            startBackgroundLoops();
                            if (!submittingCheckout && (!silent || !isEditingSettingsDraft())) renderMainScreen();
                        }
                    });
                }
            }
        });
    }

    private void refreshInfoBg() {
        final int snapGen = sessionGen.get();
        netExec.execute(new Runnable() {
            @Override public void run() {
                try {
                    final JSONObject info = api.fetchInfo(6000);
                    if (snapGen != sessionGen.get()) return;
                    lastOkTs = System.currentTimeMillis();
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (isUiDead() || !authenticated || snapGen != sessionGen.get()) return;
                            applyInfo(info);
                            if (!submittingCheckout && !isEditingSettingsDraft()) renderMainScreen();
                        }
                    });
                } catch (Exception ignored) {}
            }
        });
    }

    // ---------- Info & Cart Logic ----------

    private void applyInfo(JSONObject info) {
        this.infoJson = info;
        long rev = info.optLong("rev", 0L);
        if (rev > 0L) lastSyncRev = rev;
        JSONArray cats = info.optJSONArray("catalog");
        if (cats != null && cats.length() > 0) {
            boolean found = false;
            for (int i = 0; i < cats.length(); i++) {
                if (selectedCategory.equals(cats.optJSONObject(i).optString("name", ""))) { found = true; break; }
            }
            if (!found) selectedCategory = cats.optJSONObject(0).optString("name", "");
        }
        JSONObject pObj = info.optJSONObject("printer");
        JSONArray av = pObj != null ? pObj.optJSONArray("availableTargets") : null;
        if (av != null && av.length() > 0) {
            boolean matched = "local_bt".equals(printerTarget);
            for (int i = 0; !matched && i < av.length(); i++) {
                if (printerTarget.equals(av.optJSONObject(i).optString("id", ""))) { matched = true; break; }
            }
            if (!matched) {
                printerTarget = "default";
                sp.edit().putString("printer_target", "default").apply();
            }
        }
        reconcileCartStock();
    }

    private boolean isAdmin() {
        JSONObject ws = infoJson != null ? infoJson.optJSONObject("webStaff") : null;
        return ws != null && ws.optBoolean("isAdmin", false);
    }

    private String staffName() {
        JSONObject ws = infoJson != null ? infoJson.optJSONObject("webStaff") : null;
        return ws != null ? ws.optString("name", "收銀員") : "收銀員";
    }

    private String currentShift() {
        String s = infoJson != null ? infoJson.optString("currentShift", "班A").trim() : "班A";
        return s.isEmpty() ? "班A" : s;
    }

    private int cartSubtotal() {
        int sum = 0;
        for (CartLine l : cart) sum += l.amount();
        return sum;
    }

    private int cartDiscount() {
        return Math.min(cartSubtotal(), Math.max(0, couponDiscount));
    }

    private int cartTotal() {
        return Math.max(0, cartSubtotal() - cartDiscount());
    }

    private int cartCount() {
        int c = 0;
        for (CartLine l : cart) c += l.qty;
        return c;
    }

    private boolean cartRequiresBadge() {
        for (CartLine l : cart) if (l.perBadgeLimit > 0) return true;
        return false;
    }

    private void handleActionError(final Exception e, final String prefix) {
        ui.post(new Runnable() {
            @Override public void run() {
                if (e instanceof PosApiClient.UntrustedCertException) {
                    showTlsConfirmDialog((PosApiClient.UntrustedCertException) e);
                } else if (e instanceof PosApiClient.ApiHttpException) {
                    PosApiClient.ApiHttpException ahe = (PosApiClient.ApiHttpException) e;
                    if (ahe.needPin || ahe.needWebLogin) {
                        handleSessionExpired(ahe.needPin, ahe.getMessage());
                    } else {
                        toast((prefix != null && !prefix.isEmpty() ? (prefix + "：") : "") + ahe.getMessage());
                    }
                } else {
                    toast((prefix != null && !prefix.isEmpty() ? (prefix + "：") : "") + (e.getMessage() != null ? e.getMessage() : "未知錯誤"));
                }
            }
        });
    }

    private void revalidateCouponIfNeeded(final Runnable afterUpdate) {
        if (couponCode == null || couponCode.isEmpty()) return;
        final int sub = cartSubtotal();
        if (sub <= 0) {
            couponCode = ""; couponLabel = ""; couponDiscount = 0;
            if (afterUpdate != null) afterUpdate.run();
            return;
        }
        final String code = couponCode;
        final long seq = ++couponCheckSeq;
        netExec.execute(new Runnable() {
            @Override public void run() {
                try {
                    final JSONObject r = api.checkCoupon(code, sub);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (seq != couponCheckSeq) return;
                            int disc = r.optInt("discount", 0);
                            if (r.optBoolean("ok", false) && disc > 0) {
                                couponDiscount = disc;
                            } else {
                                couponCode = ""; couponLabel = ""; couponDiscount = 0;
                            }
                            if (afterUpdate != null) afterUpdate.run();
                            if (isUiDead()) return;
                            if (activeTab == TAB_CHECKOUT && !submittingCheckout) renderMainScreen();
                        }
                    });
                } catch (final PosApiClient.ApiHttpException ahe) {
                    if (ahe.status == 400 || ahe.status == 404) {
                        ui.post(new Runnable() {
                            @Override public void run() {
                                if (seq != couponCheckSeq) return;
                                couponCode = ""; couponLabel = ""; couponDiscount = 0;
                                if (afterUpdate != null) afterUpdate.run();
                                if (isUiDead()) return;
                                if (activeTab == TAB_CHECKOUT && !submittingCheckout) renderMainScreen();
                            }
                        });
                    }
                } catch (Exception ignored) {}
            }
        });
    }

    private void addToCart(JSONObject it) {
        String cat = it.optString("cat", "");
        String name = it.optString("name", "");
        String sku = it.optString("sku", "");
        int price = it.optInt("price", 0);
        int stockLimit = it.optInt("stockLimit", -1);
        int perBadge = it.optInt("perBadgeLimit", 0);
        int rem = it.optInt("remaining", -1);
        if (stockLimit >= 0 && rem <= 0) {
            toast("「" + name + "」已售完");
            return;
        }
        String key = sku.isEmpty() ? (cat + "|" + name) : sku;
        for (CartLine l : cart) {
            if (l.key.equals(key)) {
                int next = l.qty + 1;
                if (stockLimit >= 0 && next > rem) { toast("「" + name + "」庫存僅剩 " + rem); return; }
                if (perBadge > 0 && next > perBadge) { toast("「" + name + "」每人限領 " + perBadge + " 件"); return; }
                l.qty = next;
                resetOrderKeyOnCartChange();
                revalidateCouponIfNeeded(null);
                renderMainScreen();
                return;
            }
        }
        cart.add(new CartLine(key, cat, name, sku, price, 1, stockLimit, perBadge, rem));
        resetOrderKeyOnCartChange();
        revalidateCouponIfNeeded(null);
        renderMainScreen();
    }

    private void resetOrderKeyOnCartChange() {
        if (checkoutOutcomeUncertain) {
            checkoutOutcomeUncertain = false;
            toast("⚠ 已變更購物車並重設交易序號，請先確認「紀錄」避免重複入帳");
        }
        activeClientOrderId = "";
    }

    private void updateCartQty(String key, int delta) {
        for (int i = 0; i < cart.size(); i++) {
            CartLine l = cart.get(i);
            if (!l.key.equals(key)) continue;
            int next = l.qty + delta;
            if (next <= 0) {
                cart.remove(i);
            } else {
                if (l.stockLimit >= 0 && next > l.remaining) { toast("庫存僅剩 " + l.remaining); return; }
                if (l.perBadgeLimit > 0 && next > l.perBadgeLimit) { toast("每人限領 " + l.perBadgeLimit + " 件"); return; }
                l.qty = next;
            }
            resetOrderKeyOnCartChange();
            if (cart.isEmpty()) { couponCheckSeq++; couponCode = ""; couponLabel = ""; couponDiscount = 0; }
            else revalidateCouponIfNeeded(null);
            renderMainScreen();
            return;
        }
    }

    private void removeCartLine(String key) {
        removeCartLine(key, null);
    }

    private void removeCartLine(String key, Runnable afterCoupon) {
        for (int i = 0; i < cart.size(); i++) {
            if (cart.get(i).key.equals(key)) {
                cart.remove(i);
                resetOrderKeyOnCartChange();
                if (cart.isEmpty()) { couponCheckSeq++; couponCode = ""; couponLabel = ""; couponDiscount = 0; }
                else revalidateCouponIfNeeded(afterCoupon);
                renderMainScreen();
                return;
            }
        }
    }

    private void clearCart() {
        couponCheckSeq++;
        cart.clear();
        couponCode = ""; couponLabel = ""; couponDiscount = 0;
        cashPaidText = ""; paymentRef = ""; orderNote = ""; badgeUid = "";
        activeClientOrderId = "";
        checkoutOutcomeUncertain = false;
        if (authenticated) renderMainScreen();
    }

    private void reconcileCartStock() {
        if (infoJson == null || cart.isEmpty()) return;
        JSONArray cats = infoJson.optJSONArray("catalog");
        if (cats == null) return;
        Map<String, JSONObject> map = new LinkedHashMap<String, JSONObject>();
        for (int i = 0; i < cats.length(); i++) {
            JSONArray items = cats.optJSONObject(i).optJSONArray("items");
            if (items == null) continue;
            for (int j = 0; j < items.length(); j++) {
                JSONObject it = items.optJSONObject(j);
                String sku = it.optString("sku", "");
                String key = sku.isEmpty() ? (it.optString("cat", "") + "|" + it.optString("name", "")) : sku;
                map.put(key, it);
            }
        }
        List<CartLine> next = new ArrayList<CartLine>();
        StringBuilder warn = new StringBuilder();
        for (CartLine l : cart) {
            JSONObject fresh = map.get(l.key);
            if (fresh == null) { next.add(l); continue; }
            int sl = fresh.optInt("stockLimit", -1);
            int rem = fresh.optInt("remaining", -1);
            int pbl = fresh.optInt("perBadgeLimit", 0);
            int q = l.qty;
            if (sl >= 0 && rem <= 0) {
                warn.append("「").append(l.name).append("」已售完已移除；");
                continue;
            }
            if (sl >= 0 && q > rem) {
                q = rem;
                warn.append("「").append(l.name).append("」庫存剩 ").append(rem).append("；");
            }
            next.add(new CartLine(l.key, l.cat, l.name, l.sku, fresh.optInt("price", l.price), q, sl, pbl, rem));
        }
        cart.clear();
        cart.addAll(next);
        if (warn.length() > 0) {
            if (cart.isEmpty()) { couponCheckSeq++; couponCode = ""; couponLabel = ""; couponDiscount = 0; }
            else revalidateCouponIfNeeded(null);
            toast(warn.toString());
        }
    }

    // ---------- Main Shell (Topbar + Active Tab + Bottom Nav) ----------

    private void renderMainScreen() {
        if (isUiDead()) return;
        discoveredHostsContainer = null;
        if (activeTab != TAB_CHECKOUT) {
            liveBadgeEditInDialog = null;
            liveBadgeTextInDialog = null;
            liveB1ScanBtn = null;
            liveB1StatusTv = null;
            syncB1NfcContext();
        }
        if (activeTab == TAB_CHECKOUT && checkoutScrollView != null) {
            checkoutScrollY = checkoutScrollView.getScrollY();
        }
        checkoutScrollView = null;
        liveBadgeTextInDialog = null;
        liveBadgeEditInDialog = null;
        rootLayout.removeAllViews();

        // Top Bar (matching NB55 header: SITCON logo + 收銀端 pill + shift pill + clickable staff pill)
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setBackgroundColor(C_CARD);
        top.setPadding(dp(16), dp(12), dp(14), dp(12));

        ImageView logo = new ImageView(this);
        if (cachedLogoBmp == null || cachedLogoBmp.isRecycled()) {
            try {
                java.io.InputStream is = getAssets().open("logo.png");
                cachedLogoBmp = BitmapFactory.decodeStream(is);
                is.close();
            } catch (Exception ignored) {}
        }
        if (cachedLogoBmp != null) logo.setImageBitmap(cachedLogoBmp);
        logo.setAdjustViewBounds(true);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        top.addView(logo, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(18)));

        TextView rolePill = tv("收銀端", 11f, C_MUTED, true);
        rolePill.setSingleLine(true);
        rolePill.setBackground(roundBg(C_BG, 999, 0));
        rolePill.setPadding(dp(7), dp(3), dp(7), dp(3));
        LinearLayout.LayoutParams roleLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        roleLp.leftMargin = dp(6);
        top.addView(rolePill, roleLp);

        TextView shiftPill = tv(currentShift(), 11f, C_ACCENT, true);
        shiftPill.setSingleLine(true);
        shiftPill.setBackground(roundBg(C_ACCENT_SOFT, 999, C_ACCENT));
        shiftPill.setPadding(dp(7), dp(3), dp(7), dp(3));
        LinearLayout.LayoutParams shLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        shLp.leftMargin = dp(5);
        top.addView(shiftPill, shLp);

        View spacer = new View(this);
        top.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        TextView staffPill = tv("● " + staffName() + (isAdmin() ? "" : " · 收銀員"), 12f, offline ? C_RED : C_TEXT, true);
        staffPill.setBackground(roundBg(C_BG, 999, C_BORDER));
        staffPill.setPadding(dp(9), dp(5), dp(9), dp(5));
        staffPill.setSingleLine(true);
        staffPill.setEllipsize(TextUtils.TruncateAt.END);
        staffPill.setMaxWidth(isTabletWide() ? dp(240) : dp(136));
        staffPill.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                new AlertDialog.Builder(ClientMainActivity.this)
                        .setTitle("登出 / 切換人員？")
                        .setMessage("目前登入：" + staffName() + " · " + terminalName + "（登出不影響主機班別）")
                        .setPositiveButton("登出", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) { performLogout(); }
                        })
                        .setNegativeButton("取消", null)
                        .show();
            }
        });
        top.addView(staffPill);
        rootLayout.addView(top);
        rootLayout.addView(divider());

        // Offline Banner
        if (offline) {
            LinearLayout ob = new LinearLayout(this);
            ob.setOrientation(LinearLayout.HORIZONTAL);
            ob.setGravity(Gravity.CENTER_VERTICAL);
            ob.setBackgroundColor(C_RED);
            ob.setPadding(dp(14), dp(8), dp(14), dp(8));
            ob.addView(tv("與 NB55 主機離線，已鎖定結帳", 12, Color.WHITE, true), lpWeight(1));
            Button btnRe = smallBtn("立即重連", 0x33FFFFFF, Color.WHITE);
            btnRe.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { reconnectNow(false); }
            });
            ob.addView(btnRe);
            rootLayout.addView(ob);
        }

        // Body Area
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        if (activeTab == TAB_CHECKOUT) buildCheckoutTab(content);
        else if (activeTab == TAB_ORDERS) buildOrdersTab(content);
        else if (activeTab == TAB_REPORT) buildReportTab(content);
        else buildSettingsTab(content);
        rootLayout.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom Navigation
        rootLayout.addView(divider());
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setBackgroundColor(C_CARD);
        String[] labels = {"結帳", "紀錄", "報表", "設定"};
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            TextView item = tv(labels[i], 14, activeTab == i ? C_ACCENT : C_MUTED, activeTab == i);
            item.setGravity(Gravity.CENTER);
            item.setPadding(0, dp(12), 0, dp(12));
            item.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (submittingCheckout) return;
                    activeTab = idx;
                    renderMainScreen();
                    if (idx == TAB_ORDERS) loadOrdersBg();
                    else if (idx == TAB_REPORT) loadReportBg();
                }
            });
            nav.addView(item, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        rootLayout.addView(nav);
    }

    // ---------- Tab 0: Checkout ----------

    private void buildCheckoutTab(LinearLayout parent) {
        final boolean wide = isTabletWide();
        final LinearLayout leftPane;
        final LinearLayout rightPane;
        final LinearLayout checkoutFormHost;

        if (wide) {
            LinearLayout split = new LinearLayout(this);
            split.setOrientation(LinearLayout.HORIZONTAL);
            leftPane = new LinearLayout(this);
            leftPane.setOrientation(LinearLayout.VERTICAL);
            rightPane = new LinearLayout(this);
            rightPane.setOrientation(LinearLayout.VERTICAL);
            rightPane.setBackgroundColor(C_BG);

            View vDiv = new View(this);
            vDiv.setBackgroundColor(C_BORDER);
            split.addView(leftPane, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.22f));
            split.addView(vDiv, new LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT));
            split.addView(rightPane, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            parent.addView(split, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            ScrollView rightSv = new ScrollView(this);
            LinearLayout rBody = new LinearLayout(this);
            rBody.setOrientation(LinearLayout.VERTICAL);
            rBody.setPadding(dp(14), dp(10), dp(14), dp(12));
            rightSv.addView(rBody);
            rightPane.addView(rightSv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            checkoutFormHost = rBody;
        } else {
            leftPane = parent;
            rightPane = parent;
            checkoutFormHost = null;
        }

        // Category bar
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout catRow = new LinearLayout(this);
        catRow.setOrientation(LinearLayout.HORIZONTAL);
        catRow.setPadding(dp(12), dp(8), dp(12), dp(8));
        JSONArray cats = infoJson != null ? infoJson.optJSONArray("catalog") : null;
        if (cats != null) {
            for (int i = 0; i < cats.length(); i++) {
                final String cname = cats.optJSONObject(i).optString("name", "");
                boolean sel = cname.equals(selectedCategory);
                TextView chip = tv(cname, 13, sel ? Color.WHITE : C_TEXT, sel);
                chip.setPadding(dp(14), dp(7), dp(14), dp(7));
                chip.setBackground(roundBg(sel ? C_ACCENT : C_CARD, 20, sel ? 0 : C_BORDER));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.rightMargin = dp(8);
                chip.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { if (submittingCheckout) return; selectedCategory = cname; checkoutScrollY = 0; renderMainScreen(); }
                });
                catRow.addView(chip, lp);
            }
        }
        TextView customChip = tv("＋ 其他", 13, C_ACCENT, true);
        customChip.setPadding(dp(14), dp(7), dp(14), dp(7));
        customChip.setBackground(roundBg(C_CARD, 20, C_ACCENT));
        customChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (submittingCheckout) return; showCustomItemDialog(); }
        });
        catRow.addView(customChip);
        hsv.addView(catRow);
        leftPane.addView(hsv);

        // Product grid (2-col on phone/portrait, 3-col on landscape tablet)
        final ScrollView sv = new ScrollView(this);
        checkoutScrollView = sv;
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setPadding(dp(12), dp(4), dp(12), dp(12));
        final LinearLayout formHost = wide ? checkoutFormHost : grid;

        JSONArray activeItems = null;
        if (cats != null) {
            for (int i = 0; i < cats.length(); i++) {
                JSONObject c = cats.optJSONObject(i);
                if (selectedCategory.equals(c.optString("name", ""))) {
                    activeItems = c.optJSONArray("items");
                    break;
                }
            }
        }
        int cols = productGridColumns();
        if (activeItems != null) {
            for (int i = 0; i < activeItems.length(); i += cols) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setBaselineAligned(false);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.bottomMargin = dp(10);
                for (int c = 0; c < cols; c++) {
                    if (c > 0) row.addView(new View(this), new LinearLayout.LayoutParams(dp(10), dp(1)));
                    if (i + c < activeItems.length()) {
                        row.addView(buildProductCard(activeItems.optJSONObject(i + c)), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                    } else {
                        row.addView(new View(this), new LinearLayout.LayoutParams(0, dp(1), 1f));
                    }
                }
                grid.addView(row, rlp);
            }
        }

        // Inline Selected Summary (NB55 style, shows cross-category / custom items cleanly)
        if (!cart.isEmpty()) {
            LinearLayout selCard = card();
            selCard.addView(tv("已選商品（" + cartCount() + " 件）", 14, C_TEXT, true));
            for (final CartLine l : cart) {
                LinearLayout row = hRow();
                row.setPadding(0, dp(6), 0, dp(2));
                row.addView(tv(l.name + " (" + money(l.amount()) + ")", 13, C_TEXT, false), lpWeight(1));
                Button bMin = smallBtn("−", C_BG, C_TEXT);
                bMin.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (submittingCheckout) return;
                        updateCartQty(l.key, -1);
                    }
                });
                TextView qTv = tv(" " + l.qty + " ", 13, C_TEXT, true);
                Button bPls = smallBtn("+", C_ACCENT_SOFT, C_ACCENT);
                bPls.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (submittingCheckout) return;
                        updateCartQty(l.key, 1);
                    }
                });
                Button del = smallBtn("✕", 0xFFFEE2E2, C_RED);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                dlp.leftMargin = dp(8);
                del.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (submittingCheckout) return;
                        removeCartLine(l.key, null);
                    }
                });
                row.addView(bMin);
                row.addView(qTv);
                row.addView(bPls);
                row.addView(del, dlp);
                selCard.addView(row);
            }
            formHost.addView(selCard);
        }

        // Inline Coupon Card (NB55 style, Pixel 10 green theme)
        LinearLayout cpCard = card();
        cpCard.addView(tv("折扣碼", 15, C_TEXT, true));
        LinearLayout cpRow = hRow();
        LinearLayout.LayoutParams cpRowLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cpRowLp.topMargin = dp(8);
        final EditText etCoupon = inputField("輸入折扣碼", couponCode, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        cpRow.addView(etCoupon, lpWeight(1));
        Button btnCpApply = smallBtn("套用", C_ACCENT, Color.WHITE);
        btnCpApply.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams cpApplyLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cpApplyLp.leftMargin = dp(8);
        Button btnCpClear = smallBtn("清除", C_BG, C_TEXT);
        btnCpClear.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams cpClearLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cpClearLp.leftMargin = dp(6);
        cpRow.addView(btnCpApply, cpApplyLp);
        cpRow.addView(btnCpClear, cpClearLp);
        cpCard.addView(cpRow, cpRowLp);
        if (!couponCode.isEmpty() && cartDiscount() > 0) {
            TextView cpStat = tv("✓ " + couponCode + (couponLabel.isEmpty() ? "" : ("（" + couponLabel + "）")) + " 折抵 -" + money(cartDiscount()), 12, C_ACCENT, true);
            cpStat.setBackground(roundBg(C_ACCENT_SOFT, 8, C_ACCENT));
            cpStat.setPadding(dp(10), dp(7), dp(10), dp(7));
            LinearLayout.LayoutParams cslp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cslp.topMargin = dp(8);
            cpCard.addView(cpStat, cslp);
        }
        btnCpApply.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (submittingCheckout) return;
                final String code = etCoupon.getText().toString().trim().toUpperCase(Locale.US);
                final long seq = ++couponCheckSeq;
                if (code.isEmpty()) {
                    couponCode = ""; couponLabel = ""; couponDiscount = 0;
                    renderMainScreen();
                    toast("已清除折扣碼");
                    return;
                }
                final int snapSub = cartSubtotal();
                netExec.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            final JSONObject r = api.checkCoupon(code, snapSub);
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (isUiDead() || seq != couponCheckSeq) return;
                                    if (r.optBoolean("ok", false)) {
                                        couponCode = r.optString("code", code);
                                        couponLabel = r.optString("label", couponCode);
                                        couponDiscount = r.optInt("discount", 0);
                                        renderMainScreen();
                                        toast("已套用 " + couponLabel + "（折 " + money(couponDiscount) + "）");
                                    } else {
                                        couponCode = ""; couponLabel = ""; couponDiscount = 0;
                                        renderMainScreen();
                                        toast(r.optString("error", "折扣碼無效"));
                                    }
                                }
                            });
                        } catch (final Exception e) {
                            handleActionError(e, "折扣碼驗證失敗");
                        }
                    }
                });
            }
        });
        btnCpClear.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (submittingCheckout) return;
                couponCode = ""; couponLabel = ""; couponDiscount = 0;
                renderMainScreen();
                toast("已清除折扣碼");
            }
        });
        formHost.addView(cpCard);

        // Inline Attendee NFC Badge Card (NB55 style, Pixel 10 green theme + manual entry)
        LinearLayout badgeCard = card();
        badgeCard.addView(tv("會眾名牌（選填，限領商品必掃）", 15, C_TEXT, true));
        LinearLayout badgeRow = hRow();
        LinearLayout.LayoutParams bRowLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bRowLp.topMargin = dp(8);
        liveBadgeTextInDialog = tv("", 12, C_MUTED, true);
        liveBadgeTextInDialog.setPadding(dp(10), dp(9), dp(10), dp(9));
        badgeRow.addView(liveBadgeTextInDialog, lpWeight(1));
        Button btnB1Scan = smallBtn("B1 感應", C_ACCENT, Color.WHITE);
        btnB1Scan.setPadding(dp(12), dp(9), dp(12), dp(9));
        LinearLayout.LayoutParams bB1Lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bB1Lp.leftMargin = dp(8);
        badgeRow.addView(btnB1Scan, bB1Lp);
        liveB1ScanBtn = btnB1Scan;
        Button btnClrBadge = smallBtn("清除", C_BG, C_TEXT);
        btnClrBadge.setPadding(dp(12), dp(9), dp(12), dp(9));
        LinearLayout.LayoutParams bClrLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bClrLp.leftMargin = dp(6);
        badgeRow.addView(btnClrBadge, bClrLp);
        badgeCard.addView(badgeRow, bRowLp);

        final EditText etBadge = inputField(nfcAdapter != null ? "靠背面 NFC / 點「B1 感應」，或輸入 14 碼 UID" : "點「B1 感應」刷名牌，或手動輸入 14 碼 UID", badgeUid, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        liveBadgeEditInDialog = etBadge;
        LinearLayout.LayoutParams bEditLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bEditLp.topMargin = dp(8);
        badgeCard.addView(etBadge, bEditLp);

        LinearLayout b1InfoRow = hRow();
        LinearLayout.LayoutParams b1InfoLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        b1InfoLp.topMargin = dp(6);
        liveB1StatusTv = tv("", 11.5f, C_MUTED, false);
        b1InfoRow.addView(liveB1StatusTv, lpWeight(1));
        TextView btnPickB1 = tv("選擇 B1", 12, C_ACCENT, true);
        btnPickB1.setPadding(dp(8), dp(2), dp(2), dp(2));
        btnPickB1.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!submittingCheckout) showB1NfcPickerDialog();
            }
        });
        b1InfoRow.addView(btnPickB1);
        badgeCard.addView(b1InfoRow, b1InfoLp);

        btnB1Scan.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!submittingCheckout) onTapB1ScanBadge();
            }
        });
        syncB1NfcContext();
        refreshB1BadgeUi();

        final Runnable updateInlineBadge = new Runnable() {
            @Override public void run() {
                if (liveBadgeTextInDialog == null) return;
                String raw = etBadge.getText().toString().trim();
                String norm = raw.replaceAll("[\\s:-]", "").toUpperCase(Locale.US);
                boolean valid = norm.matches("[0-9A-F]{14}");
                if (valid) {
                    badgeUid = norm;
                    liveBadgeTextInDialog.setText("✓ 有效名牌（尾碼 ****" + norm.substring(10) + "）");
                    liveBadgeTextInDialog.setTextColor(C_ACCENT);
                    liveBadgeTextInDialog.setBackground(roundBg(C_ACCENT_SOFT, 8, C_ACCENT));
                } else if (!raw.isEmpty()) {
                    badgeUid = "";
                    liveBadgeTextInDialog.setText("⚠️ 請輸入 14 位十六進位 UID");
                    liveBadgeTextInDialog.setTextColor(C_ORANGE);
                    liveBadgeTextInDialog.setBackground(roundBg(0xFFFEF3C7, 8, C_ORANGE));
                } else if (cartRequiresBadge()) {
                    badgeUid = "";
                    liveBadgeTextInDialog.setText(nfcAdapter != null ? "⚠️ 含限領商品，請靠手機背面或 B1 感應名牌" : "⚠️ 含限領商品，請用 B1 感應器或手動輸入名牌");
                    liveBadgeTextInDialog.setTextColor(C_ORANGE);
                    liveBadgeTextInDialog.setBackground(roundBg(0xFFFEF3C7, 8, C_ORANGE));
                } else {
                    badgeUid = "";
                    liveBadgeTextInDialog.setText("尚未感應（選填）");
                    liveBadgeTextInDialog.setTextColor(C_MUTED);
                    liveBadgeTextInDialog.setBackground(roundBg(C_BG, 8, C_BORDER));
                }
                syncB1NfcContext();
                refreshB1BadgeUi();
            }
        };
        updateInlineBadge.run();
        etBadge.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                updateInlineBadge.run();
            }
        });
        btnClrBadge.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (submittingCheckout) return;
                badgeUid = "";
                etBadge.setText("");
                updateInlineBadge.run();
            }
        });
        formHost.addView(badgeCard);

        // Inline Payment Method, Cash Quick Chips, Transfer Ref & Note Card (NB55 style, Pixel 10 green theme)
        LinearLayout payCard = card();
        payCard.addView(tv("付款方式", 15, C_TEXT, true));
        final List<String> methods = new ArrayList<String>();
        JSONArray mArr = infoJson != null ? infoJson.optJSONArray("methods") : null;
        if (mArr != null && mArr.length() > 0) {
            for (int i = 0; i < mArr.length(); i++) methods.add(mArr.optString(i));
        } else {
            methods.add("現金"); methods.add("轉帳"); methods.add("LINE Pay"); methods.add("其他");
        }
        if (!methods.contains(paymentMethod) && !methods.isEmpty()) paymentMethod = methods.get(0);

        LinearLayout segTrack = hRow();
        segTrack.setBackground(roundBg(C_BG, 10, C_BORDER));
        segTrack.setPadding(dp(3), dp(3), dp(3), dp(3));
        LinearLayout.LayoutParams segLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        segLp.topMargin = dp(8);
        final Button[] mBtns = new Button[methods.size()];

        final LinearLayout cashBox = new LinearLayout(this);
        cashBox.setOrientation(LinearLayout.VERTICAL);
        cashBox.addView(fieldLabel("實收金額"));
        final EditText etPaid = inputField("留空＝剛剛好", cashPaidText, InputType.TYPE_CLASS_NUMBER);
        etPaid.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        cashBox.addView(etPaid);

        LinearLayout quickCashRow = hRow();
        quickCashRow.setPadding(0, dp(8), 0, 0);
        String[] chipLabels = {"剛好", "+$100", "+$500", "+$1000"};
        final int[] chipVals = {0, 100, 500, 1000};
        for (int ci = 0; ci < chipLabels.length; ci++) {
            final int addV = chipVals[ci];
            Button cb = smallBtn(chipLabels[ci], C_BG, C_TEXT);
            cb.setSingleLine(true);
            cb.setEllipsize(TextUtils.TruncateAt.END);
            cb.setTextSize(12);
            cb.setPadding(dp(4), dp(8), dp(4), dp(8));
            cb.setBackground(roundBg(C_BG, 8, C_BORDER));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (ci > 0) clp.leftMargin = dp(6);
            cb.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (submittingCheckout) return;
                    if (addV == 0) {
                        etPaid.setText("");
                    } else {
                        int cur = parseInt(etPaid.getText().toString(), 0);
                        etPaid.setText(String.valueOf(cur + addV));
                    }
                }
            });
            quickCashRow.addView(cb, clp);
        }
        cashBox.addView(quickCashRow);

        final TextView changeTv = tv("", 13, C_ACCENT, true);
        changeTv.setPadding(0, dp(8), 0, 0);
        cashBox.addView(changeTv);

        final Runnable updateInlineChange = new Runnable() {
            @Override public void run() {
                if (!"現金".equals(paymentMethod)) {
                    changeTv.setVisibility(View.GONE);
                    return;
                }
                String raw = etPaid.getText().toString().trim();
                int tot = cartTotal();
                if (raw.isEmpty()) {
                    if (tot > 0) {
                        changeTv.setText("實收剛好 " + money(tot) + " · 找零 $0");
                        changeTv.setTextColor(C_ACCENT);
                        changeTv.setVisibility(View.VISIBLE);
                    } else {
                        changeTv.setVisibility(View.GONE);
                    }
                } else {
                    int p = parseInt(raw, -1);
                    int ch = p - tot;
                    changeTv.setVisibility(View.VISIBLE);
                    if (ch >= 0) {
                        changeTv.setText("找零：" + money(ch));
                        changeTv.setTextColor(C_ACCENT);
                    } else {
                        changeTv.setText("尚缺：" + money(-ch));
                        changeTv.setTextColor(C_RED);
                    }
                }
            }
        };
        etPaid.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                cashPaidText = s == null ? "" : s.toString().trim();
                updateInlineChange.run();
            }
        });

        final LinearLayout refBox = new LinearLayout(this);
        refBox.setOrientation(LinearLayout.VERTICAL);
        final TextView refLabel = fieldLabel("轉帳帳戶／後五碼（選填）");
        refBox.addView(refLabel);
        final EditText etRef = inputField("例：王小明 12345（選填）", paymentRef, InputType.TYPE_CLASS_TEXT);
        etRef.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { paymentRef = s == null ? "" : s.toString().trim(); }
        });
        refBox.addView(etRef);

        final Runnable stylePayMethods = new Runnable() {
            @Override public void run() {
                for (int i = 0; i < mBtns.length; i++) {
                    boolean on = methods.get(i).equals(paymentMethod);
                    mBtns[i].setBackground(roundBg(on ? C_CARD : Color.TRANSPARENT, 8, on ? C_ACCENT : 0));
                    mBtns[i].setTextColor(on ? C_ACCENT : C_MUTED);
                    mBtns[i].setTypeface(null, on ? Typeface.BOLD : Typeface.NORMAL);
                }
                cashBox.setVisibility("現金".equals(paymentMethod) ? View.VISIBLE : View.GONE);
                boolean isTransfer = "轉帳".equals(paymentMethod);
                boolean isLinePay = "LINE Pay".equals(paymentMethod);
                refBox.setVisibility((isTransfer || isLinePay) ? View.VISIBLE : View.GONE);
                if (isTransfer) {
                    refLabel.setText("轉帳帳戶／後五碼（選填）");
                    etRef.setHint("例：王小明 12345（選填）");
                } else if (isLinePay) {
                    refLabel.setText("LINE Pay 交易編號（選填）");
                    etRef.setHint("例：2027031300123456（選填）");
                }
                updateInlineChange.run();
            }
        };

        for (int i = 0; i < methods.size(); i++) {
            final String m = methods.get(i);
            Button mb = smallBtn(m, Color.TRANSPARENT, C_MUTED);
            mb.setSingleLine(true);
            mb.setEllipsize(TextUtils.TruncateAt.END);
            mb.setTextSize(13);
            mb.setPadding(dp(2), dp(9), dp(2), dp(9));
            mb.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (submittingCheckout) return;
                    paymentMethod = m;
                    stylePayMethods.run();
                }
            });
            mBtns[i] = mb;
            segTrack.addView(mb, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        payCard.addView(segTrack, segLp);
        payCard.addView(cashBox);
        payCard.addView(refBox);
        stylePayMethods.run();

        payCard.addView(fieldLabel("備註（選填）"));
        final EditText etNote = inputField("輸入訂單備註", orderNote, InputType.TYPE_CLASS_TEXT);
        etNote.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { orderNote = s == null ? "" : s.toString().trim(); }
        });
        payCard.addView(etNote);
        formHost.addView(payCard);

        sv.addView(grid);
        if (checkoutScrollY > 0) {
            final int targetY = checkoutScrollY;
            sv.post(new Runnable() {
                @Override public void run() { sv.scrollTo(0, targetY); }
            });
        }
        leftPane.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom Checkout Bar (NB55 style, Pixel 10 green theme — pinned in right pane on tablet)
        rightPane.addView(divider());
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(C_CARD);
        bar.setPadding(dp(14), dp(10), dp(14), dp(10));

        LinearLayout sumCol = new LinearLayout(this);
        sumCol.setOrientation(LinearLayout.VERTICAL);
        String badgeInfo = cartRequiresBadge() ? (badgeUid.isEmpty() ? " · 需感應名牌" : " · 已掃名牌") : "";
        String discInfo = cartDiscount() > 0 ? (" · 折 -" + money(cartDiscount())) : "";
        sumCol.addView(tv((cart.isEmpty() ? "合計" : ("共 " + cartCount() + " 件" + discInfo)) + badgeInfo, 12,
                cartRequiresBadge() && badgeUid.isEmpty() ? C_ORANGE : (cartDiscount() > 0 ? C_ACCENT : C_MUTED), cartDiscount() > 0));
        TextView barTotal = tv(money(cartTotal()), 21, C_ACCENT, true);
        barTotal.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        sumCol.addView(barTotal);
        bar.addView(sumCol, lpWeight(1));

        final Button btnClear;
        if (!cart.isEmpty()) {
            btnClear = smallBtn("清空", 0xFFFEE2E2, C_RED);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.rightMargin = dp(8);
            btnClear.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { if (!submittingCheckout) clearCart(); }
            });
            bar.addView(btnClear, clp);
        } else {
            btnClear = null;
        }

        final String submitLabel = "none".equals(printerTarget) ? "確認結帳（不出單）" : "結帳並列印";
        boolean canSubmit = !cart.isEmpty() && !offline;
        final Button btnGo = smallBtn(submitLabel, canSubmit ? C_ACCENT : C_BORDER, canSubmit ? Color.WHITE : C_MUTED);
        btnGo.setTextSize(14);
        btnGo.setPadding(dp(18), dp(12), dp(18), dp(12));
        btnGo.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (submittingCheckout) return;
                if (offline) { toast("主機離線，已鎖定結帳"); return; }
                if (cart.isEmpty()) { toast("請先選擇紀念品項目"); return; }
                cashPaidText = etPaid.getText().toString().trim();
                paymentRef = etRef.getText().toString().trim();
                orderNote = etNote.getText().toString().trim();
                badgeUid = etBadge.getText().toString().trim().toUpperCase(Locale.US).replace(":", "").replace(" ", "").replace("-", "");
                if (!badgeUid.isEmpty() && !badgeUid.matches("[0-9A-F]{14}")) {
                    toast("名牌 UID 格式無效（須為 14 碼十六進位 HEX）");
                    return;
                }
                if (cartRequiresBadge() && badgeUid.isEmpty()) {
                    toast("購物車含限領商品，請先感應或輸入會眾名牌 UID");
                    return;
                }
                if ("現金".equals(paymentMethod) && !cashPaidText.isEmpty() && parseInt(cashPaidText, -1) < cartTotal()) {
                    toast("實收現金不足（應收 " + money(cartTotal()) + "）");
                    return;
                }
                btnGo.setEnabled(false);
                btnGo.setText("送出中…");
                if (btnClear != null) btnClear.setEnabled(false);
                submitCheckout(null, btnGo, btnClear, submitLabel);
            }
        });
        bar.addView(btnGo);
        rightPane.addView(bar);
    }

    private View buildProductCard(final JSONObject it) {
        String cat = it.optString("cat", "");
        String name = it.optString("name", "");
        String sku = it.optString("sku", "");
        int price = it.optInt("price", 0);
        int stockLimit = it.optInt("stockLimit", -1);
        int perBadge = it.optInt("perBadgeLimit", 0);
        int rem = it.optInt("remaining", -1);
        boolean soldOut = (stockLimit >= 0 && rem <= 0);
        final String key = sku.isEmpty() ? (cat + "|" + name) : sku;
        int inQty = 0;
        for (CartLine l : cart) if (l.key.equals(key)) { inQty = l.qty; break; }

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setMinimumHeight(dp(96));
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        card.setBackground(roundBg(C_CARD, 14, inQty > 0 ? C_ACCENT : C_BORDER));
        card.setAlpha(soldOut ? 0.5f : 1f);

        LinearLayout tapArea = new LinearLayout(this);
        tapArea.setOrientation(LinearLayout.VERTICAL);
        tapArea.addView(tv(name, 14, C_TEXT, true));
        LinearLayout priceRow = hRow();
        priceRow.setPadding(0, dp(6), 0, 0);
        priceRow.addView(tv(money(price), 15, C_ACCENT, true), lpWeight(1));
        if (stockLimit >= 0) {
            priceRow.addView(tv(soldOut ? "已售完" : ("剩 " + rem), 11, soldOut ? C_RED : (rem <= 5 ? C_ORANGE : C_MUTED), true));
        }
        tapArea.addView(priceRow);
        if (perBadge > 0) {
            TextView limTv = tv("限領 " + perBadge + "（需名牌）", 11, C_ORANGE, false);
            limTv.setPadding(0, dp(3), 0, 0);
            tapArea.addView(limTv);
        }
        if (!soldOut) {
            tapArea.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { if (!submittingCheckout) addToCart(it); }
            });
        }
        card.addView(tapArea, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Inline decrement / remove / add stepper when in cart
        if (inQty > 0) {
            LinearLayout step = new LinearLayout(this);
            step.setOrientation(LinearLayout.HORIZONTAL);
            step.setGravity(Gravity.CENTER_VERTICAL);
            step.setBackground(roundBg(C_BG, 8, 0));
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = dp(8);

            TextView minus = tv(inQty == 1 ? "✕" : "−", 14, inQty == 1 ? C_RED : C_TEXT, true);
            minus.setGravity(Gravity.CENTER);
            minus.setMinHeight(dp(34));
            minus.setPadding(0, dp(6), 0, dp(6));
            minus.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { if (!submittingCheckout) updateCartQty(key, -1); }
            });

            TextView qtyTv = tv(String.valueOf(inQty), 13, C_TEXT, true);
            qtyTv.setGravity(Gravity.CENTER);

            TextView plus = tv("+", 14, C_ACCENT, true);
            plus.setGravity(Gravity.CENTER);
            plus.setMinHeight(dp(34));
            plus.setPadding(0, dp(6), 0, dp(6));
            plus.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { if (!submittingCheckout) addToCart(it); }
            });

            step.addView(minus, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            step.addView(qtyTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            step.addView(plus, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            card.addView(step, slp);
        }
        return card;
    }

    private void showCustomItemDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));
        final EditText etName = inputField("品名（例如：加購紙袋）", "", InputType.TYPE_CLASS_TEXT);
        final EditText etPrice = inputField("單價（整數）", "", InputType.TYPE_CLASS_NUMBER);
        box.addView(etName);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.topMargin = dp(8);
        box.addView(etPrice, plp);
        new AlertDialog.Builder(this)
                .setTitle("新增自訂商品（其他）")
                .setView(box)
                .setPositiveButton("加入購物車", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        String nm = etName.getText().toString().trim();
                        int pr = parseInt(etPrice.getText().toString(), -1);
                        if (nm.isEmpty() || pr < 0) { toast("請輸入有效品名與金額"); return; }
                        String key = "其他|" + nm + "|" + pr;
                        for (CartLine l : cart) {
                            if (l.key.equals(key)) {
                                l.qty++;
                                activeClientOrderId = "";
                                revalidateCouponIfNeeded(null);
                                renderMainScreen();
                                return;
                            }
                        }
                        cart.add(new CartLine(key, "其他", nm, "", pr, 1, -1, 0, -1));
                        activeClientOrderId = "";
                        revalidateCouponIfNeeded(null);
                        renderMainScreen();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showCheckoutDialog() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(12), dp(18), dp(12));
        sv.addView(box);

        final TextView cartTitleTv = tv("已選商品（" + cartCount() + " 件）", 14, C_TEXT, true);
        box.addView(cartTitleTv);
        final LinearLayout cartLinesBox = new LinearLayout(this);
        cartLinesBox.setOrientation(LinearLayout.VERTICAL);
        box.addView(cartLinesBox);

        final TextView totalTv = tv("", 18, C_ACCENT, true);
        totalTv.setPadding(0, dp(12), 0, 0);

        final Runnable[] refreshHolder = new Runnable[1];
        final Runnable[] updateChangeHolder = new Runnable[1];
        final Runnable[] updateBadgeHintHolder = new Runnable[1];
        final Runnable refreshDialogCart = new Runnable() {
            @Override public void run() {
                cartTitleTv.setText("已選商品（" + cartCount() + " 件）");
                cartLinesBox.removeAllViews();
                if (cart.isEmpty()) {
                    cartLinesBox.addView(tv("購物車已清空", 13, C_MUTED, false));
                } else {
                    for (final CartLine l : cart) {
                        LinearLayout row = hRow();
                        row.setPadding(0, dp(5), 0, dp(5));
                        row.addView(tv(l.name + " (" + money(l.amount()) + ")", 13, C_TEXT, false), lpWeight(1));
                        Button bMin = smallBtn("−", C_BG, C_TEXT);
                        bMin.setOnClickListener(new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                if (submittingCheckout) return;
                                updateCartQty(l.key, -1);
                                revalidateCouponIfNeeded(new Runnable() {
                                    @Override public void run() {
                                        if (liveBadgeTextInDialog != null && refreshHolder[0] != null) refreshHolder[0].run();
                                    }
                                });
                                if (refreshHolder[0] != null) refreshHolder[0].run();
                            }
                        });
                        TextView qTv = tv(" " + l.qty + " ", 13, C_TEXT, true);
                        Button bPls = smallBtn("＋", C_ACCENT_SOFT, C_ACCENT);
                        bPls.setOnClickListener(new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                if (submittingCheckout) return;
                                updateCartQty(l.key, 1);
                                revalidateCouponIfNeeded(new Runnable() {
                                    @Override public void run() {
                                        if (liveBadgeTextInDialog != null && refreshHolder[0] != null) refreshHolder[0].run();
                                    }
                                });
                                if (refreshHolder[0] != null) refreshHolder[0].run();
                            }
                        });
                        Button del = smallBtn("✕", 0xFFFEE2E2, C_RED);
                        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        dlp.leftMargin = dp(4);
                        del.setOnClickListener(new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                if (submittingCheckout) return;
                                removeCartLine(l.key, new Runnable() {
                                    @Override public void run() {
                                        if (liveBadgeTextInDialog != null && refreshHolder[0] != null) refreshHolder[0].run();
                                    }
                                });
                                if (refreshHolder[0] != null) refreshHolder[0].run();
                            }
                        });
                        row.addView(bMin);
                        row.addView(qTv);
                        row.addView(bPls);
                        row.addView(del, dlp);
                        cartLinesBox.addView(row);
                    }
                }
                totalTv.setText("應收總計：" + money(cartTotal()) + (cartDiscount() > 0 ? "（已折 " + money(cartDiscount()) + "）" : ""));
                if (updateChangeHolder[0] != null) updateChangeHolder[0].run();
                if (updateBadgeHintHolder[0] != null) updateBadgeHintHolder[0].run();
            }
        };
        refreshHolder[0] = refreshDialogCart;
        refreshDialogCart.run();

        // Coupon
        box.addView(fieldLabel("折扣碼（選填）"));
        LinearLayout cpRow = hRow();
        final EditText etCoupon = inputField("輸入折扣碼", couponCode, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        cpRow.addView(etCoupon, lpWeight(1));
        Button btnCp = smallBtn("套用", C_ACCENT_SOFT, C_ACCENT);
        btnCp.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (submittingCheckout) return;
                final String code = etCoupon.getText().toString().trim().toUpperCase(Locale.US);
                final long seq = ++couponCheckSeq;
                if (code.isEmpty()) {
                    couponCode = ""; couponLabel = ""; couponDiscount = 0;
                    refreshDialogCart.run();
                    renderMainScreen();
                    toast("已清除折扣碼");
                    return;
                }
                final int snapSub = cartSubtotal();
                netExec.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            final JSONObject r = api.checkCoupon(code, snapSub);
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (isUiDead() || seq != couponCheckSeq) return;
                                    if (r.optBoolean("ok", false)) {
                                        couponCode = r.optString("code", code);
                                        couponLabel = r.optString("label", couponCode);
                                        couponDiscount = r.optInt("discount", 0);
                                        refreshDialogCart.run();
                                        renderMainScreen();
                                        toast("已套用 " + couponLabel + "（折 " + money(couponDiscount) + "）");
                                    } else {
                                        couponCode = ""; couponLabel = ""; couponDiscount = 0;
                                        refreshDialogCart.run();
                                        toast(r.optString("error", "折扣碼無效"));
                                    }
                                }
                            });
                        } catch (final Exception e) {
                            handleActionError(e, "折扣碼驗證失敗");
                        }
                    }
                });
            }
        });
        LinearLayout.LayoutParams cpBtnLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cpBtnLp.leftMargin = dp(8);
        cpRow.addView(btnCp, cpBtnLp);
        box.addView(cpRow);

        // NFC Attendee Badge
        box.addView(fieldLabel("會眾名牌（直接靠手機背面 NFC 感應，或手動輸入）"));
        liveBadgeTextInDialog = tv("", 12, C_MUTED, true);
        box.addView(liveBadgeTextInDialog);
        final EditText etBadge = inputField("手動輸入 14 碼 UID（可留空直接逼卡）", badgeUid, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        liveBadgeEditInDialog = etBadge;
        box.addView(etBadge);
        updateBadgeHintHolder[0] = new Runnable() {
            @Override public void run() {
                if (liveBadgeTextInDialog == null) return;
                String curBadge = etBadge.getText().toString().trim();
                if (!curBadge.isEmpty()) {
                    liveBadgeTextInDialog.setText("已感應／輸入名牌：" + curBadge);
                    liveBadgeTextInDialog.setTextColor(C_ACCENT);
                } else if (cartRequiresBadge()) {
                    liveBadgeTextInDialog.setText(nfcAdapter != null ? "⚠️ 含限領商品，請靠手機背面或 B1 感應名牌" : "⚠️ 含限領商品，請用 B1 感應器或手動輸入名牌");
                    liveBadgeTextInDialog.setTextColor(C_ORANGE);
                } else {
                    liveBadgeTextInDialog.setText("尚未感應（選填）");
                    liveBadgeTextInDialog.setTextColor(C_MUTED);
                }
            }
        };
        updateBadgeHintHolder[0].run();
        etBadge.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (updateBadgeHintHolder[0] != null) updateBadgeHintHolder[0].run();
            }
        });

        // Payment Method
        box.addView(fieldLabel("付款方式"));
        final List<String> methods = new ArrayList<String>();
        JSONArray mArr = infoJson != null ? infoJson.optJSONArray("methods") : null;
        if (mArr != null && mArr.length() > 0) {
            for (int i = 0; i < mArr.length(); i++) methods.add(mArr.optString(i));
        } else {
            methods.add("現金"); methods.add("轉帳"); methods.add("LINE Pay"); methods.add("其他");
        }
        final Spinner spMethod = new Spinner(this);
        spMethod.setAdapter(new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, methods));
        int mIdx = methods.indexOf(paymentMethod);
        if (mIdx >= 0) spMethod.setSelection(mIdx);
        box.addView(spMethod);

        // Cash panel (dynamic visibility)
        final LinearLayout cashBox = new LinearLayout(this);
        cashBox.setOrientation(LinearLayout.VERTICAL);
        final TextView changeTv = tv("找零：$0（留空代表剛好）", 12, C_ACCENT, true);
        changeTv.setPadding(0, dp(6), 0, dp(4));
        cashBox.addView(changeTv);
        final EditText etPaid = inputField("實收現金（留空代表剛好）", cashPaidText, InputType.TYPE_CLASS_NUMBER);
        cashBox.addView(etPaid);
        final Runnable updateChange = new Runnable() {
            @Override public void run() {
                String raw = etPaid.getText().toString().trim();
                int tot = cartTotal();
                if (raw.isEmpty()) {
                    changeTv.setText("實收剛好 " + money(tot) + " · 找零 $0");
                    changeTv.setTextColor(C_ACCENT);
                } else {
                    int p = parseInt(raw, -1);
                    int ch = p - tot;
                    if (ch >= 0) {
                        changeTv.setText("找零：" + money(ch));
                        changeTv.setTextColor(C_ACCENT);
                    } else {
                        changeTv.setText("尚缺：" + money(-ch));
                        changeTv.setTextColor(C_RED);
                    }
                }
            }
        };
        updateChangeHolder[0] = updateChange;
        etPaid.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { updateChange.run(); }
        });
        LinearLayout quickCashRow = hRow();
        quickCashRow.setPadding(0, dp(6), 0, 0);
        String[] chipLabels = {"剛好", "+$100", "+$500", "+$1000"};
        final int[] chipVals = {0, 100, 500, 1000};
        for (int ci = 0; ci < chipLabels.length; ci++) {
            final int addV = chipVals[ci];
            Button cb = smallBtn(chipLabels[ci], C_BG, C_TEXT);
            cb.setSingleLine(true);
            cb.setEllipsize(TextUtils.TruncateAt.END);
            cb.setTextSize(11);
            cb.setPadding(dp(4), dp(7), dp(4), dp(7));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (ci > 0) clp.leftMargin = dp(4);
            cb.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (addV == 0) {
                        etPaid.setText("");
                    } else {
                        int cur = parseInt(etPaid.getText().toString(), 0);
                        etPaid.setText(String.valueOf(cur + addV));
                    }
                }
            });
            quickCashRow.addView(cb, clp);
        }
        cashBox.addView(quickCashRow);
        box.addView(cashBox);

        // Transfer / LINE Pay ref panel (dynamic visibility)
        final LinearLayout refBox = new LinearLayout(this);
        refBox.setOrientation(LinearLayout.VERTICAL);
        final TextView refLabel = fieldLabel("轉帳帳戶後五碼 / 交易編號（選填）");
        refBox.addView(refLabel);
        final EditText etRef = inputField("例如：郵局 12345 或交易編號", paymentRef, InputType.TYPE_CLASS_TEXT);
        refBox.addView(etRef);
        box.addView(refBox);

        spMethod.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                String m = methods.get(pos);
                cashBox.setVisibility("現金".equals(m) ? View.VISIBLE : View.GONE);
                boolean showRef = "轉帳".equals(m) || "LINE Pay".equals(m);
                refBox.setVisibility(showRef ? View.VISIBLE : View.GONE);
                if ("轉帳".equals(m)) {
                    refLabel.setText("轉帳帳戶 / 後五碼（選填）");
                    etRef.setHint("例如：郵局 12345");
                } else if ("LINE Pay".equals(m)) {
                    refLabel.setText("LINE Pay 交易編號（選填）");
                    etRef.setHint("輸入交易編號供對帳");
                }
                updateChange.run();
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        updateChange.run();

        box.addView(fieldLabel("備註（選填）"));
        final EditText etNote = inputField("輸入訂單備註", orderNote, InputType.TYPE_CLASS_TEXT);
        box.addView(etNote);

        box.addView(totalTv);

        final String submitLabel = "none".equals(printerTarget) ? "確認結帳（不出單）" : "結帳並送出列印";
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("確認結帳")
                .setView(sv)
                .setPositiveButton(submitLabel, null)
                .setNegativeButton("返回修改", null)
                .create();
        dlg.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override public void onShow(DialogInterface d) {
                final Button btnPos = dlg.getButton(DialogInterface.BUTTON_POSITIVE);
                final Button btnNeg = dlg.getButton(DialogInterface.BUTTON_NEGATIVE);
                btnPos.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (submittingCheckout) return;
                        if (offline) { toast("主機離線，已鎖定結帳"); return; }
                        if (cart.isEmpty()) { toast("購物車為空"); dlg.dismiss(); return; }
                        paymentMethod = String.valueOf(spMethod.getSelectedItem());
                        cashPaidText = etPaid.getText().toString().trim();
                        paymentRef = etRef.getText().toString().trim();
                        orderNote = etNote.getText().toString().trim();
                        badgeUid = etBadge.getText().toString().trim().toUpperCase(Locale.US).replace(":", "").replace(" ", "").replace("-", "");
                        if (!badgeUid.isEmpty() && !badgeUid.matches("[0-9A-F]{14}")) {
                            toast("名牌 UID 格式無效（須為 14 碼十六進位 HEX）");
                            return;
                        }
                        if (cartRequiresBadge() && badgeUid.isEmpty()) {
                            toast("購物車含限領商品，請先感應或輸入會眾名牌 UID");
                            return;
                        }
                        if ("現金".equals(paymentMethod) && !cashPaidText.isEmpty() && parseInt(cashPaidText, -1) < cartTotal()) {
                            toast("實收現金不足（應收 " + money(cartTotal()) + "）");
                            return;
                        }
                        dlg.setCancelable(false);
                        dlg.setCanceledOnTouchOutside(false);
                        btnPos.setEnabled(false);
                        btnPos.setText("送出中…");
                        if (btnNeg != null) btnNeg.setEnabled(false);
                        submitCheckout(dlg, btnPos, btnNeg, submitLabel);
                    }
                });
            }
        });
        dlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface d) {
                liveBadgeTextInDialog = null;
                liveBadgeEditInDialog = null;
            }
        });
        dlg.show();
    }

    private void submitCheckout(final AlertDialog dlg, final Button btnPos, final Button btnNeg, final String submitLabel) {
        final Runnable restoreBtn = new Runnable() {
            @Override public void run() {
                submittingCheckout = false;
                syncB1NfcContext();
                if (dlg != null && dlg.isShowing()) {
                    dlg.setCancelable(true);
                    dlg.setCanceledOnTouchOutside(true);
                }
                if (btnPos != null) { btnPos.setEnabled(true); btnPos.setText(submitLabel); }
                if (btnNeg != null) btnNeg.setEnabled(true);
            }
        };
        if (submittingCheckout) return;
        if (offline) { toast("主機離線，已鎖定結帳"); restoreBtn.run(); return; }
        if (cart.isEmpty()) { toast("購物車為空"); restoreBtn.run(); return; }
        if (cartRequiresBadge() && badgeUid.trim().isEmpty()) {
            toast("購物車含限領商品，請先感應或輸入會眾名牌 UID");
            restoreBtn.run();
            return;
        }
        final int total = cartTotal();
        final int paid = "現金".equals(paymentMethod)
                ? (cashPaidText.isEmpty() ? total : parseInt(cashPaidText, -1))
                : total;
        if ("現金".equals(paymentMethod) && paid < total) {
            toast("實收現金不足（應收 " + money(total) + "）");
            restoreBtn.run();
            return;
        }
        if (activeClientOrderId.isEmpty()) {
            activeClientOrderId = "AND-" + UUID.randomUUID().toString().substring(0, 12);
        }
        final String snapOrderId = activeClientOrderId;
        final String snapMethod = paymentMethod;
        final String snapCoupon = couponCode;
        final String snapNote = orderNote;
        final String snapBadge = badgeUid;
        final String snapTerminal = terminalName;
        final String snapPrinter = printerTarget;
        final boolean useLocalBt = "local_bt".equals(snapPrinter);
        final String remotePrinter = useLocalBt ? "none" : snapPrinter;
        final String snapRef = paymentRef;
        final JSONArray linesArr = new JSONArray();
        try {
            for (CartLine l : cart) {
                linesArr.put(new JSONObject()
                        .put("cat", l.cat).put("name", l.name).put("sku", l.sku)
                        .put("price", l.price).put("qty", l.qty));
            }
        } catch (Exception ignored) {}

        submittingCheckout = true;
        syncB1NfcContext();
        toast("結帳送出中…");
        netExec.execute(new Runnable() {
            @Override public void run() {
                try {
                    final JSONObject res = api.checkout(
                            linesArr, snapMethod, snapCoupon, paid, snapNote,
                            snapOrderId, snapBadge, snapTerminal, remotePrinter, snapRef);
                    lastOkTs = System.currentTimeMillis();
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (!res.optBoolean("ok", false)) {
                                restoreBtn.run();
                                toast("結帳失敗：" + res.optString("error", ""));
                                return;
                            }
                            submittingCheckout = false;
                            if (dlg != null && dlg.isShowing()) dlg.dismiss();
                            JSONObject ord = res.optJSONObject("order");
                            String no = ord != null ? ord.optString("no", "") : "";
                            int chAmt = ord != null ? ord.optInt("changeAmt", 0) : 0;
                            String chMsg = (ord != null && "現金".equals(ord.optString("method", "")) && chAmt > 0) ? (" · 找零 " + money(chAmt)) : "";
                            String perr = res.optString("printError", "");
                            String serr = res.optString("stubError", "");
                            String fnote = useLocalBt ? "" : res.optString("failoverNote", "");
                            if (res.optBoolean("deduplicated", false)) {
                                toast("已還原先前結帳單 " + no);
                            } else if (!perr.isEmpty()) {
                                toast("已完成 " + no + chMsg + "（列印警告：" + perr + "）");
                            } else if (!serr.isEmpty()) {
                                toast("已完成 " + no + chMsg + "（存根聯警告：" + serr + "）");
                            } else if (res.optBoolean("stubAutoPrinted", false)) {
                                toast("已完成 " + no + chMsg + "（已分機印出收執聯＋存根聯）");
                            } else {
                                toast("已完成 " + no + chMsg + fnote);
                            }
                            clearCart();
                            if (useLocalBt && ord != null && !res.optBoolean("deduplicated", false)) {
                                long oid = ord.optLong("id", 0);
                                if (oid > 0) printOrderViaLocalBt(oid, "收執聯");
                                if (infoJson != null && infoJson.optBoolean("stub", false)) {
                                    showStubCountdownDialog(oid, no);
                                }
                            } else if (res.optBoolean("stub", false) && ord != null) {
                                showStubCountdownDialog(ord.optLong("id", 0), no);
                            }
                            refreshInfoBg();
                        }
                    });
                } catch (final PosApiClient.UntrustedCertException uce) {
                    ui.post(new Runnable() {
                        @Override public void run() { restoreBtn.run(); showTlsConfirmDialog(uce); }
                    });
                } catch (final PosApiClient.ApiHttpException ahe) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            restoreBtn.run();
                            if (isUiDead()) return;
                            if (ahe.needPin || ahe.needWebLogin) {
                                if (dlg != null && dlg.isShowing()) dlg.dismiss();
                                handleSessionExpired(ahe.needPin, ahe.getMessage());
                            } else if ("OPERATOR_SELF_SCAN".equals(ahe.errorCode) || "INVALID_NTAG_UID".equals(ahe.errorCode)) {
                                badgeUid = "";
                                if (liveBadgeEditInDialog != null) liveBadgeEditInDialog.setText("");
                                new AlertDialog.Builder(ClientMainActivity.this)
                                        .setTitle("名牌無效")
                                        .setMessage(ahe.getMessage())
                                        .setPositiveButton("重新感應", null)
                                        .show();
                            } else if ("COUPON_NO_EFFECT".equals(ahe.errorCode) || "COUPON_INVALID".equals(ahe.errorCode)) {
                                couponCode = ""; couponLabel = ""; couponDiscount = 0;
                                if (dlg != null && dlg.isShowing()) dlg.dismiss();
                                renderMainScreen();
                                toast("折扣碼無效：" + ahe.getMessage());
                            } else {
                                toast("結帳失敗：" + ahe.getMessage());
                            }
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            restoreBtn.run();
                            if (isUiDead()) return;
                            checkoutOutcomeUncertain = true;
                            new AlertDialog.Builder(ClientMainActivity.this)
                                    .setTitle("無法確認結帳結果")
                                    .setMessage("連線中斷或逾時（" + e.getMessage() + "），主機可能已完成入帳。\n\n"
                                            + "請先到「紀錄」確認是否已建立訂單；若尚未入帳，請保持購物車不變直接重按結帳（原交易序號已保留，不會重複扣款）。")
                                    .setPositiveButton("前往紀錄確認", new DialogInterface.OnClickListener() {
                                        @Override public void onClick(DialogInterface d, int w) {
                                            activeTab = TAB_ORDERS;
                                            renderMainScreen();
                                            loadOrdersBg();
                                        }
                                    })
                                    .setNegativeButton("留在結帳頁", null)
                                    .show();
                        }
                    });
                }
            }
        });
    }

    private void showStubCountdownDialog(final long orderId, final String orderNo) {
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("列印存根聯")
                .setMessage("單號 " + orderNo + "\n撕下收執聯後，10 秒後將自動列印存根聯。")
                .setPositiveButton("立即列印存根聯 (10)", null)
                .setNegativeButton("略過不印", null)
                .create();
        final CountDownTimer timer = new CountDownTimer(10000L, 1000L) {
            @Override public void onTick(long ms) {
                Button b = dlg.getButton(DialogInterface.BUTTON_POSITIVE);
                if (b != null) b.setText("立即列印存根聯 (" + Math.max(1, (int) (ms / 1000L)) + ")");
            }
            @Override public void onFinish() {
                if (dlg.isShowing()) {
                    dlg.dismiss();
                    triggerRemotePrintOrder(orderId, "存根聯");
                }
            }
        };
        dlg.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override public void onShow(DialogInterface d) {
                dlg.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        timer.cancel();
                        dlg.dismiss();
                        triggerRemotePrintOrder(orderId, "存根聯");
                    }
                });
                dlg.getButton(DialogInterface.BUTTON_NEGATIVE).setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        timer.cancel();
                        dlg.dismiss();
                    }
                });
                timer.start();
            }
        });
        dlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface d) { timer.cancel(); }
        });
        dlg.show();
    }

    private void triggerRemotePrintOrder(final long orderId, final String label) {
        if ("local_bt".equals(printerTarget)) {
            printOrderViaLocalBt(orderId, label);
            return;
        }
        netExec.execute(new Runnable() {
            @Override public void run() {
                try {
                    final JSONObject r = api.printOrder(orderId, label, printerTarget);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            toast(r.optBoolean("ok", false) ? r.optString("message", "已送出列印") : r.optString("error", "列印失敗"));
                        }
                    });
                } catch (final Exception e) {
                    handleActionError(e, "列印失敗");
                }
            }
        });
    }

    // ---------- Tab 1: Orders ----------

    private void loadOrdersBg() {
        final int snapGen = sessionGen.get();
        netExec.execute(new Runnable() {
            @Override public void run() {
                try {
                    final JSONObject r = api.fetchOrders(orderSearchQuery, 300);
                    if (snapGen != sessionGen.get()) return;
                    lastOkTs = System.currentTimeMillis();
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (isUiDead() || !authenticated || snapGen != sessionGen.get()) return;
                            ordersJson = r;
                            if (activeTab == TAB_ORDERS) renderMainScreen();
                        }
                    });
                } catch (final Exception e) {
                    if (snapGen == sessionGen.get()) handleActionError(e, "載入紀錄失敗");
                }
            }
        });
    }

    private void buildOrdersTab(LinearLayout parent) {
        LinearLayout body = makeCenteredScrollBody(parent, 980, 14, 12, 24);

        if (ordersJson != null) {
            JSONObject ss = ordersJson.optJSONObject("shiftStats");
            JSONObject as = ordersJson.optJSONObject("allStats");
            String sh = ordersJson.optString("currentShift", currentShift());

            // 1. 頂部 2 張並排 KPI 卡片（比照 NB55，Pixel 10 綠色配色）
            LinearLayout statsRow = hRow();
            LinearLayout.LayoutParams statsLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            statsLp.bottomMargin = dp(12);
            LinearLayout s1 = makeStatCard(sh + " 營業", ss != null ? ss.optInt("total", 0) : 0,
                    (ss != null ? ss.optInt("count", 0) : 0) + " 筆 · 現金 " + money(ss != null ? ss.optInt("cash", 0) : 0), true);
            LinearLayout s2 = makeStatCard("全場累計", as != null ? as.optInt("total", 0) : 0,
                    (as != null ? as.optInt("count", 0) : 0) + " 筆", false);
            LinearLayout.LayoutParams s1Lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            s1Lp.rightMargin = dp(5);
            LinearLayout.LayoutParams s2Lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            s2Lp.leftMargin = dp(5);
            statsRow.addView(s1, s1Lp);
            statsRow.addView(s2, s2Lp);
            body.addView(statsRow, statsLp);

            // 2. 搜尋卡片（比照 NB55：輸入框＋下方並排「搜尋」與「匯出 CSV」）
            LinearLayout searchCard = card();
            final EditText etQ = inputField("搜尋單號、品名、折扣碼、收銀員、帳戶、備註", orderSearchQuery, InputType.TYPE_CLASS_TEXT);
            searchCard.addView(etQ);
            LinearLayout btnRow = hRow();
            LinearLayout.LayoutParams brLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            brLp.topMargin = dp(8);
            Button btnS = smallBtn("搜尋", C_BG, C_TEXT);
            btnS.setBackground(roundBg(C_BG, 10, C_BORDER));
            btnS.setPadding(dp(10), dp(10), dp(10), dp(10));
            btnS.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    orderSearchQuery = etQ.getText().toString().trim();
                    loadOrdersBg();
                }
            });
            LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (isAdmin()) sLp.rightMargin = dp(5);
            btnRow.addView(btnS, sLp);
            if (isAdmin()) {
                Button btnCsv = smallBtn("匯出 CSV", C_BG, C_TEXT);
                btnCsv.setBackground(roundBg(C_BG, 10, C_BORDER));
                btnCsv.setPadding(dp(10), dp(10), dp(10), dp(10));
                btnCsv.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        toast("下載訂單 CSV 中…");
                        netExec.execute(new Runnable() {
                            @Override public void run() {
                                try {
                                    final byte[] csv = api.exportOrdersCsv();
                                    final String fn = "SITCON2027_orders_" + new SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(new Date()) + ".csv";
                                    ui.post(new Runnable() { @Override public void run() { launchFileExport(fn, "text/csv", csv); } });
                                } catch (Exception e) { handleActionError(e, "匯出 CSV 失敗"); }
                            }
                        });
                    }
                });
                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                cLp.leftMargin = dp(5);
                btnRow.addView(btnCsv, cLp);
            }
            searchCard.addView(btnRow, brLp);
            body.addView(searchCard);

            // 3. 訂單列表（NB55 卡片風格：左邊單號＋膠囊＋品項＋資訊，右邊等寬金額；點擊後開 Pixel 10 明細與收據預覽）
            JSONArray arr = ordersJson.optJSONArray("orders");
            if (arr == null || arr.length() == 0) {
                LinearLayout emptyCard = card();
                TextView emptyTv = tv(orderSearchQuery.isEmpty() ? "尚無訂單紀錄" : ("查無符合「" + orderSearchQuery + "」的訂單"), 13, C_MUTED, false);
                emptyTv.setGravity(Gravity.CENTER);
                emptyTv.setPadding(0, dp(16), 0, dp(16));
                emptyCard.addView(emptyTv);
                body.addView(emptyCard);
            } else {
                for (int i = 0; i < arr.length(); i++) {
                    final JSONObject o = arr.optJSONObject(i);
                    boolean v = o.optBoolean("voided", false);
                    LinearLayout row = hRow();
                    row.setBackground(roundBg(v ? 0xFFFEE2E2 : C_CARD, 12, C_BORDER));
                    row.setPadding(dp(14), dp(11), dp(14), dp(11));
                    LinearLayout left = new LinearLayout(this);
                    left.setOrientation(LinearLayout.VERTICAL);

                    LinearLayout topLine = hRow();
                    TextView tvNo = tv(o.optString("no", ""), 14, v ? C_MUTED : C_TEXT, true);
                    tvNo.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                    topLine.addView(tvNo);
                    String cp = o.optString("couponCode", "");
                    if (!cp.isEmpty()) {
                        TextView cpPill = tv(cp + " -$" + o.optInt("discount", 0), 10.5f, C_ACCENT, true);
                        cpPill.setBackground(roundBg(C_ACCENT_SOFT, 999, 0));
                        cpPill.setPadding(dp(7), dp(2), dp(7), dp(2));
                        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        plp.leftMargin = dp(6);
                        topLine.addView(cpPill, plp);
                    }
                    if (o.optBoolean("hasBadge", false)) {
                        TextView bgPill = tv("名牌", 10.5f, C_MUTED, true);
                        bgPill.setBackground(roundBg(C_BG, 999, 0));
                        bgPill.setPadding(dp(7), dp(2), dp(7), dp(2));
                        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        blp.leftMargin = dp(6);
                        topLine.addView(bgPill, blp);
                    }
                    left.addView(topLine);

                    StringBuilder items = new StringBuilder();
                    JSONArray ls = o.optJSONArray("lines");
                    if (ls != null) {
                        for (int k = 0; k < ls.length(); k++) {
                            if (k > 0) items.append("、");
                            JSONObject li = ls.optJSONObject(k);
                            items.append(li.optString("name", "")).append(li.optInt("qty", 0) > 1 ? ("×" + li.optInt("qty", 0)) : "");
                        }
                    }
                    TextView itTv = tv(items.toString(), 12.5f, C_TEXT, false);
                    itTv.setPadding(0, dp(3), 0, 0);
                    left.addView(itTv);

                    String meta = o.optString("timeStr", "") + " · " + o.optString("method", "")
                            + (o.optString("paymentRef", "").isEmpty() ? "" : ("(" + o.optString("paymentRef", "") + ")"))
                            + (o.optString("cashier", "").isEmpty() ? "" : (" · " + o.optString("cashier", "")))
                            + (o.optString("shift", "").isEmpty() ? "" : (" · " + o.optString("shift", "")))
                            + (o.optString("terminal", "").isEmpty() ? "" : ("@" + o.optString("terminal", "")));
                    if (v) meta += " · 作廢：" + o.optString("voidBy", "管理員");
                    TextView metaTv = tv(meta, 11.5f, C_MUTED, false);
                    metaTv.setPadding(0, dp(2), 0, 0);
                    left.addView(metaTv);
                    row.addView(left, lpWeight(1));

                    TextView amtTv = tv(v ? "作廢" : money(o.optInt("total", 0)), 16.5f, v ? C_RED : C_ACCENT, true);
                    amtTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                    LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    aLp.leftMargin = dp(8);
                    row.addView(amtTv, aLp);
                    row.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View view) { showOrderDetailDialog(o); }
                    });
                    LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    rLp.bottomMargin = dp(8);
                    body.addView(row, rLp);
                }
            }
        } else {
            body.addView(tv("載入訂單中…", 13, C_MUTED, false));
        }
    }

    private void showOrderDetailDialog(final JSONObject o) {
        final long id = o.optLong("id", 0);
        final boolean voided = o.optBoolean("voided", false);
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(12), dp(18), dp(12));
        sv.addView(box);

        box.addView(tv("單號：" + o.optString("no", "") + " · " + money(o.optInt("total", 0)), 15, C_TEXT, true));
        box.addView(tv("時間：" + o.optString("timeStr", "") + " · " + o.optString("method", ""), 12, C_MUTED, false));
        if (!o.optString("paymentRef", "").isEmpty()) {
            box.addView(tv("交易資訊：" + o.optString("paymentRef", ""), 12, C_MUTED, false));
        }
        box.addView(tv("班別／收銀台：" + o.optString("shift", "") + " · " + o.optString("terminal", ""), 12, C_MUTED, false));
        box.addView(tv("收銀員：" + o.optString("cashier", ""), 12, C_MUTED, false));

        if (!voided) {
            Button btnStub = smallBtn("補印存根聯", C_ACCENT_SOFT, C_ACCENT);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = dp(8);
            slp.bottomMargin = dp(6);
            btnStub.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { triggerRemotePrintOrder(id, "存根聯"); }
            });
            box.addView(btnStub, slp);
        }

        final ImageView iv = new ImageView(this);
        iv.setAdjustViewBounds(true);
        iv.setBackgroundColor(Color.WHITE);
        iv.setPadding(dp(8), dp(8), dp(8), dp(8));
        box.addView(iv);

        final boolean[] dismissed = {false};
        final Bitmap[] bmpHolder = {null};
        netExec.execute(new Runnable() {
            @Override public void run() {
                try {
                    byte[] png = api.fetchOrderPreviewPng(id, voided ? "作廢單" : "收執聯");
                    final Bitmap bmp = BitmapFactory.decodeByteArray(png, 0, png.length);
                    if (bmp != null) {
                        ui.post(new Runnable() {
                            @Override public void run() {
                                if (dismissed[0] || isUiDead()) {
                                    if (!bmp.isRecycled()) bmp.recycle();
                                    return;
                                }
                                bmpHolder[0] = bmp;
                                iv.setImageBitmap(bmp);
                            }
                        });
                    }
                } catch (Exception ignored) {}
            }
        });

        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("訂單明細與收據預覽")
                .setView(sv)
                .setPositiveButton(voided ? "補印作廢單" : "補印收執聯", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        triggerRemotePrintOrder(id, voided ? "作廢單" : "收執聯・補印");
                    }
                })
                .setNegativeButton("關閉", null);
        if (isAdmin() && !voided) {
            b.setNeutralButton("作廢訂單", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int w) { showVoidDialog(id, o.optString("no", "")); }
            });
        }
        AlertDialog dlg = b.create();
        dlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface d) {
                dismissed[0] = true;
                iv.setImageDrawable(null);
                if (bmpHolder[0] != null && !bmpHolder[0].isRecycled()) {
                    bmpHolder[0].recycle();
                    bmpHolder[0] = null;
                }
            }
        });
        dlg.show();
    }

    private void showVoidDialog(final long id, String no) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));
        final EditText etReason = inputField("作廢原因（選填）", "", InputType.TYPE_CLASS_TEXT);
        final CheckBox cbPrint = new CheckBox(this);
        cbPrint.setText("同時列印作廢單");
        cbPrint.setChecked(!"none".equals(printerTarget));
        box.addView(etReason);
        box.addView(cbPrint);
        new AlertDialog.Builder(this)
                .setTitle("確認作廢 " + no + "？")
                .setMessage("作廢後將自動歸還商品庫存與折扣碼額度，此動作無法復原。")
                .setView(box)
                .setPositiveButton("確認作廢", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        final String reasonStr = etReason.getText().toString().trim();
                        final boolean wantPrint = cbPrint.isChecked();
                        final boolean useLocalBt = "local_bt".equals(printerTarget);
                        final String remoteTarget = useLocalBt ? "none" : printerTarget;
                        netExec.execute(new Runnable() {
                            @Override public void run() {
                                try {
                                    final JSONObject r = api.voidOrder(id, reasonStr, wantPrint && !useLocalBt, remoteTarget);
                                    ui.post(new Runnable() {
                                        @Override public void run() {
                                            if (isUiDead()) return;
                                            boolean ok = r.optBoolean("ok", false);
                                            toast(ok ? r.optString("message", "已作廢") : r.optString("error", "作廢失敗"));
                                            if (ok && wantPrint && useLocalBt) {
                                                printOrderViaLocalBt(id, "作廢單");
                                            }
                                            loadOrdersBg();
                                            refreshInfoBg();
                                        }
                                    });
                                } catch (final Exception e) {
                                    handleActionError(e, "作廢失敗");
                                }
                            }
                        });
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------- Tab 2: Reports ----------

    private void loadReportBg() {
        if (repShift.isEmpty()) repShift = currentShift();
        final int snapGen = sessionGen.get();
        netExec.execute(new Runnable() {
            @Override public void run() {
                try {
                    final JSONObject r = api.fetchReport(repMode, repShift, repTerminal);
                    if (snapGen != sessionGen.get()) return;
                    lastOkTs = System.currentTimeMillis();
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (isUiDead() || !authenticated || snapGen != sessionGen.get()) return;
                            reportJson = r;
                            if (activeTab == TAB_REPORT) renderMainScreen();
                        }
                    });
                } catch (final Exception e) {
                    if (snapGen == sessionGen.get()) handleActionError(e, "載入報表失敗");
                }
            }
        });
    }

    private void buildReportTab(LinearLayout parent) {
        LinearLayout body = makeCenteredScrollBody(parent, 980, 14, 12, 24);

        // 1. 頂部分段列（依班別 / 全場總表 — NB55 風格，Pixel 10 綠色配色）
        LinearLayout modeTrack = hRow();
        modeTrack.setBackground(roundBg(C_CARD, 10, C_BORDER));
        modeTrack.setPadding(dp(3), dp(3), dp(3), dp(3));
        Button bShift = smallBtn("依班別", "shift".equals(repMode) ? C_ACCENT_SOFT : Color.TRANSPARENT, "shift".equals(repMode) ? C_ACCENT : C_MUTED);
        if ("shift".equals(repMode)) bShift.setBackground(roundBg(C_ACCENT_SOFT, 8, C_ACCENT));
        bShift.setPadding(dp(6), dp(9), dp(6), dp(9));
        Button bAll = smallBtn("全場總表", "all".equals(repMode) ? C_ACCENT_SOFT : Color.TRANSPARENT, "all".equals(repMode) ? C_ACCENT : C_MUTED);
        if ("all".equals(repMode)) bAll.setBackground(roundBg(C_ACCENT_SOFT, 8, C_ACCENT));
        bAll.setPadding(dp(6), dp(9), dp(6), dp(9));
        bShift.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (!"shift".equals(repMode)) { repMode = "shift"; repCountedText = ""; loadReportBg(); } }
        });
        bAll.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (!"all".equals(repMode)) { repMode = "all"; repCountedText = ""; loadReportBg(); } }
        });
        modeTrack.addView(bShift, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        modeTrack.addView(bAll, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams mtLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mtLp.bottomMargin = dp(10);
        body.addView(modeTrack, mtLp);

        // 2. 班別膠囊橫列（NB55 風格）
        if ("shift".equals(repMode)) {
            HorizontalScrollView shScroll = new HorizontalScrollView(this);
            shScroll.setHorizontalScrollBarEnabled(false);
            LinearLayout shRow = hRow();
            List<String> shifts = jsonStringList(reportJson != null ? reportJson.optJSONArray("availableShifts") : null, currentShift());
            String activeSh = repShift.isEmpty() ? currentShift() : repShift;
            for (final String sh : shifts) {
                boolean on = sh.equals(activeSh);
                TextView sb = tv(sh, 13, on ? Color.WHITE : C_TEXT, on);
                sb.setBackground(roundBg(on ? C_ACCENT : C_CARD, 999, on ? 0 : C_BORDER));
                sb.setPadding(dp(14), dp(6), dp(14), dp(6));
                sb.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { if (!sh.equals(repShift)) { repShift = sh; repCountedText = ""; loadReportBg(); } }
                });
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                slp.rightMargin = dp(6);
                shRow.addView(sb, slp);
            }
            shScroll.addView(shRow);
            LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            scLp.bottomMargin = dp(8);
            body.addView(shScroll, scLp);
        }

        // 3. 收銀台膠囊橫列（NB55 風格）
        HorizontalScrollView tmScroll = new HorizontalScrollView(this);
        tmScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout tmRow = hRow();
        final List<String> terms = new ArrayList<String>();
        terms.add("");
        JSONArray tArr = reportJson != null ? reportJson.optJSONArray("availableTerminals") : null;
        if (tArr != null) for (int i = 0; i < tArr.length(); i++) terms.add(tArr.optString(i));
        for (final String tm : terms) {
            boolean on = tm.equals(repTerminal == null ? "" : repTerminal);
            TextView tb = tv(tm.isEmpty() ? "全部收銀台" : tm, 12.5f, on ? Color.WHITE : C_TEXT, on);
            tb.setBackground(roundBg(on ? C_ACCENT : C_CARD, 999, on ? 0 : C_BORDER));
            tb.setPadding(dp(12), dp(6), dp(12), dp(6));
            tb.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { if (!tm.equals(repTerminal)) { repTerminal = tm; repCountedText = ""; loadReportBg(); } }
            });
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.rightMargin = dp(6);
            tmRow.addView(tb, tlp);
        }
        tmScroll.addView(tmRow);
        LinearLayout.LayoutParams tmLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tmLp.bottomMargin = dp(8);
        body.addView(tmScroll, tmLp);

        if (reportJson != null) {
            String firstNo = reportJson.optString("firstNo", "");
            String lastNo = reportJson.optString("lastNo", "");
            int discTot = reportJson.optInt("totalDiscount", 0);
            int voidCnt = reportJson.optInt("voidCount", 0);
            String rangeHint = !firstNo.isEmpty() ? ("單號：" + firstNo + " ～ " + lastNo) : "尚無訂單";
            if (discTot > 0 || voidCnt > 0) rangeHint += " · 折抵 -" + money(discTot) + " · 作廢 " + voidCnt + " 筆";
            TextView perTv = tv(rangeHint, 12, C_MUTED, false);
            perTv.setPadding(dp(2), 0, 0, dp(8));
            body.addView(perTv);

            // 4. 2 張並排 KPI 卡片（營業淨額 / 現金應收 — NB55 風格）
            final int cashFloat = reportJson.optInt("cashFloat", 0);
            final int cashTotal = reportJson.optInt("cashTotal", 0);
            LinearLayout statsRow = hRow();
            LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            stLp.bottomMargin = dp(12);
            LinearLayout st1 = makeStatCard("營業淨額", reportJson.optInt("total", 0),
                    reportJson.optInt("validCount", 0) + " 筆 · " + reportJson.optInt("totalQty", 0) + " 件", false);
            LinearLayout st2 = makeStatCard("現金應收", cashTotal, "現金應收總計", true);
            LinearLayout.LayoutParams st1Lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            st1Lp.rightMargin = dp(5);
            LinearLayout.LayoutParams st2Lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            st2Lp.leftMargin = dp(5);
            statsRow.addView(st1, st1Lp);
            statsRow.addView(st2, st2Lp);
            body.addView(statsRow, stLp);

            // 5. 錢箱盤點卡片（NB55 風格：左右並排開攤零用金與實點現金＋底色結果橫幅）
            LinearLayout drCard = card();
            drCard.addView(tv("錢箱盤點", 15, C_TEXT, true));
            LinearLayout drRow = hRow();
            LinearLayout flCol = new LinearLayout(this); flCol.setOrientation(LinearLayout.VERTICAL);
            LinearLayout ctCol = new LinearLayout(this); ctCol.setOrientation(LinearLayout.VERTICAL);
            flCol.addView(fieldLabel("開攤零用金"));
            final EditText etFloat = inputField("0", cashFloat > 0 ? String.valueOf(cashFloat) : "", InputType.TYPE_CLASS_NUMBER);
            etFloat.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            if (!isAdmin()) { etFloat.setEnabled(false); etFloat.setFocusable(false); }
            flCol.addView(etFloat);
            ctCol.addView(fieldLabel("實點現金"));
            final EditText etCounted = inputField("選填", repCountedText, InputType.TYPE_CLASS_NUMBER);
            etCounted.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            ctCol.addView(etCounted);
            LinearLayout.LayoutParams fColLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            fColLp.rightMargin = dp(5);
            LinearLayout.LayoutParams cColLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            cColLp.leftMargin = dp(5);
            drRow.addView(flCol, fColLp);
            drRow.addView(ctCol, cColLp);
            drCard.addView(drRow);

            if (isAdmin()) {
                Button btnSaveFl = smallBtn("儲存開攤零用金", C_BG, C_TEXT);
                btnSaveFl.setBackground(roundBg(C_BG, 10, C_BORDER));
                btnSaveFl.setPadding(dp(12), dp(8), dp(12), dp(8));
                LinearLayout.LayoutParams sflLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                sflLp.topMargin = dp(8);
                btnSaveFl.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        final int newFl = Math.max(0, parseInt(etFloat.getText().toString(), 0));
                        netExec.execute(new Runnable() {
                            @Override public void run() {
                                try {
                                    final JSONObject r = api.updateCashFloat(newFl);
                                    ui.post(new Runnable() {
                                        @Override public void run() {
                                            if (r.optBoolean("ok", false)) {
                                                toast("開攤零用金已儲存：" + money(newFl));
                                                loadReportBg();
                                            } else toast(r.optString("error", "更新失敗"));
                                        }
                                    });
                                } catch (final Exception e) { handleActionError(e, "更新失敗"); }
                            }
                        });
                    }
                });
                drCard.addView(btnSaveFl, sflLp);
            }

            final TextView diffTv = tv("", 13, C_TEXT, true);
            diffTv.setPadding(dp(10), dp(8), dp(10), dp(8));
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dLp.topMargin = dp(10);
            final Runnable updateDiff = new Runnable() {
                @Override public void run() {
                    int fl = Math.max(0, parseInt(etFloat.getText().toString(), 0));
                    int expected = fl + cashTotal;
                    String raw = repCountedText == null ? "" : repCountedText.trim();
                    if (raw.isEmpty()) {
                        diffTv.setText("錢箱應有現金：" + money(expected));
                        diffTv.setTextColor(C_TEXT);
                        diffTv.setBackground(roundBg(C_BG, 8, 0));
                        return;
                    }
                    int cVal = Math.max(0, parseInt(raw, 0));
                    int diff = cVal - expected;
                    if (diff == 0) {
                        diffTv.setText("應有 " + money(expected) + " · ✓ 帳實相符 ($0)");
                        diffTv.setTextColor(C_ACCENT);
                        diffTv.setBackground(roundBg(C_ACCENT_SOFT, 8, C_ACCENT));
                    } else if (diff > 0) {
                        diffTv.setText("應有 " + money(expected) + " · 溢款 +" + money(diff));
                        diffTv.setTextColor(C_ORANGE);
                        diffTv.setBackground(roundBg(0xFFFEF3C7, 8, 0));
                    } else {
                        diffTv.setText("應有 " + money(expected) + " · 短款 " + money(diff));
                        diffTv.setTextColor(C_RED);
                        diffTv.setBackground(roundBg(0xFFFEE2E2, 8, 0));
                    }
                }
            };
            etFloat.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) { updateDiff.run(); }
            });
            etCounted.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) {
                    repCountedText = s == null ? "" : s.toString().trim();
                    updateDiff.run();
                }
            });
            updateDiff.run();
            drCard.addView(diffTv, dLp);
            body.addView(drCard);

            // 6. 各彙總卡片（維持既有完整資料）
            addBreakdownCard(body, "付款方式", reportJson.optJSONArray("byMethod"), false);
            addBreakdownCard(body, "各收銀台彙總", reportJson.optJSONArray("byTerminal"), true);
            addBreakdownCard(body, "各收銀員彙總", reportJson.optJSONArray("byCashier"), true);
            if ("all".equals(repMode)) addBreakdownCard(body, "各班別彙總", reportJson.optJSONArray("byShift"), true);
            JSONArray cpArr = reportJson.optJSONArray("byCoupon");
            if (cpArr != null && cpArr.length() > 0) {
                LinearLayout cc = card();
                cc.addView(tv("折扣碼", 14, C_TEXT, true));
                for (int i = 0; i < cpArr.length(); i++) {
                    JSONObject r = cpArr.optJSONObject(i);
                    LinearLayout row = hRow();
                    row.setPadding(0, dp(4), 0, dp(4));
                    row.addView(tv(r.optString("code", "") + "（" + r.optInt("count", 0) + " 次）", 12, C_TEXT, false), lpWeight(1));
                    row.addView(tv("折 " + money(r.optInt("discount", 0)), 13, C_ACCENT, true));
                    cc.addView(row);
                }
                body.addView(cc);
            }
            JSONArray catArr = reportJson.optJSONArray("byCategory");
            if (catArr != null && catArr.length() > 0) {
                LinearLayout catCard = card();
                catCard.addView(tv("商品銷量與庫存", 14, C_TEXT, true));
                for (int i = 0; i < catArr.length(); i++) {
                    JSONObject c = catArr.optJSONObject(i);
                    LinearLayout ch = hRow();
                    ch.setPadding(0, dp(6), 0, dp(2));
                    ch.addView(tv(c.optString("name", ""), 13, C_TEXT, true), lpWeight(1));
                    ch.addView(tv(money(c.optInt("total", 0)), 13, C_ACCENT, true));
                    catCard.addView(ch);
                    JSONArray items = c.optJSONArray("items");
                    if (items != null) {
                        for (int k = 0; k < items.length(); k++) {
                            JSONObject it = items.optJSONObject(k);
                            LinearLayout ir = hRow();
                            ir.setPadding(dp(8), dp(2), 0, dp(2));
                            ir.addView(tv(it.optString("name", ""), 11, C_MUTED, false), lpWeight(1));
                            ir.addView(tv("×" + it.optInt("qty", 0) + " · " + money(it.optInt("total", 0)), 11, C_MUTED, false));
                            catCard.addView(ir);
                        }
                    }
                }
                body.addView(catCard);
            }
            JSONArray sdArr = reportJson.optJSONArray("shiftDetails");
            if (sdArr != null && sdArr.length() > 0) {
                LinearLayout sdc = card();
                sdc.addView(tv("各班別結帳細項（依人員 → 時間）", 14, C_TEXT, true));
                for (int i = 0; i < sdArr.length(); i++) {
                    JSONObject shObj = sdArr.optJSONObject(i);
                    LinearLayout shHd = hRow();
                    shHd.setPadding(0, dp(8), 0, dp(3));
                    shHd.addView(tv(shObj.optString("shift", "") + "（" + shObj.optInt("count", 0) + " 筆）", 13, C_ACCENT, true), lpWeight(1));
                    shHd.addView(tv(money(shObj.optInt("total", 0)), 13, C_ACCENT, true));
                    sdc.addView(shHd);
                    JSONArray ords = shObj.optJSONArray("orders");
                    if (ords != null) {
                        for (int k = 0; k < ords.length(); k++) {
                            JSONObject o = ords.optJSONObject(k);
                            String ref = o.optString("paymentRef", "");
                            String note = o.optString("note", "");
                            String extra = (ref.isEmpty() ? "" : (" · " + ref)) + (note.isEmpty() ? "" : (" · " + note));
                            sdc.addView(tv(o.optString("timeStr", "") + " " + o.optString("cashier", "")
                                    + " [" + o.optString("method", "") + "] " + money(o.optInt("total", 0))
                                    + (o.optString("terminal", "").isEmpty() ? "" : (" (" + o.optString("terminal", "") + ")"))
                                    + extra, 11, C_TEXT, false));
                        }
                    }
                }
                body.addView(sdc);
            }
            JSONArray voidArr = reportJson.optJSONArray("voided");
            if (voidArr != null && voidArr.length() > 0) {
                LinearLayout vc = card();
                vc.addView(tv("作廢訂單（" + voidArr.length() + " 筆）", 14, C_RED, true));
                for (int i = 0; i < voidArr.length(); i++) {
                    JSONObject v = voidArr.optJSONObject(i);
                    String by = v.optString("voidBy", "");
                    String rs = v.optString("voidReason", "");
                    vc.addView(tv(v.optString("no", "") + " · " + money(v.optInt("total", 0))
                            + " · 作廢人員：" + (by.isEmpty() ? "管理員" : by) + (rs.isEmpty() ? "" : ("（" + rs + "）")), 12, C_TEXT, false));
                }
                body.addView(vc);
            }

            // 7. 底部並排按鈕（NB55 風格：列印報表 ＋ 管理員匯出 CSV）
            LinearLayout actRow = hRow();
            boolean isNonePrinter = "none".equals(printerTarget);
            final Button btnPrint = primaryBtn(isNonePrinter ? "本機設為不出單" : "列印報表");
            btnPrint.setEnabled(!offline && !isNonePrinter && !localBtPrinting);
            if (isNonePrinter) btnPrint.setAlpha(0.55f);
            btnPrint.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (!btnPrint.isEnabled()) return;
                    repCountedText = etCounted.getText().toString().trim();
                    final Integer counted = repCountedText.isEmpty() ? null : Integer.valueOf(parseInt(repCountedText, 0));
                    final String effShift = repShift.isEmpty() ? currentShift() : repShift;
                    final String rawFloat = etFloat.getText().toString().trim();
                    final int effFloat = rawFloat.isEmpty() ? 0 : Math.max(0, parseInt(rawFloat, 0));
                    final boolean useLocalBt = "local_bt".equals(printerTarget);
                    final Runnable runPrint = new Runnable() {
                        @Override public void run() {
                            btnPrint.setEnabled(false);
                            if (useLocalBt) {
                                localBtPrinting = true;
                                syncB1NfcContext();
                            }
                            final boolean hadBle = useLocalBt && b1BleNfc != null && (b1BleNfc.isConnected() || b1BleNfc.isConnecting()) && !b1BleNfc.isSppMode();
                            if (hadBle) b1BleNfc.disconnect();
                            final String addr = localBtAddr;
                            final int density = currentHostDensity();
                            toast(useLocalBt ? "本機藍牙列印報表中…" : "送出報表列印中…");
                            netExec.execute(new Runnable() {
                                @Override public void run() {
                                    try {
                                        if (hadBle) { try { Thread.sleep(320L); } catch (InterruptedException ignored) {} }
                                        final JSONObject r = api.printReport(repMode, effShift, repTerminal,
                                                isAdmin() ? Integer.valueOf(effFloat) : null, counted,
                                                useLocalBt ? "none" : printerTarget, useLocalBt);
                                        if (!r.optBoolean("ok", false)) {
                                            ui.post(new Runnable() {
                                                @Override public void run() {
                                                    if (!isUiDead()) toast(r.optString("error", "列印失敗"));
                                                }
                                            });
                                            return;
                                        }
                                        if (useLocalBt) {
                                            JSONArray arr = r.optJSONArray("chunks");
                                            if (arr == null || arr.length() == 0) {
                                                throw new Exception("主機版本過舊，無法以本機藍牙列印報表");
                                            }
                                            List<byte[]> chunks = new ArrayList<byte[]>(arr.length());
                                            for (int i = 0; i < arr.length(); i++) {
                                                chunks.add(android.util.Base64.decode(arr.optString(i, ""), android.util.Base64.DEFAULT));
                                            }
                                            localBtPrinter.printEscPosChunks(chunks, addr, density, null);
                                        }
                                        ui.post(new Runnable() {
                                            @Override public void run() {
                                                if (isUiDead()) return;
                                                toast(useLocalBt ? "✓ 本機藍牙已印出報表" : r.optString("message", "報表已列印"));
                                                String curSh = r.optString("currentShift", currentShift());
                                                String nextSh = r.optString("nextShift", "");
                                                if (isAdmin() && !"all".equals(repMode) && effShift.equals(curSh) && repTerminal.isEmpty() && !nextSh.isEmpty()) {
                                                    showHandoverDialog(curSh, nextSh);
                                                }
                                            }
                                        });
                                    } catch (final Exception e) {
                                        handleActionError(e, "列印失敗");
                                    } finally {
                                        ui.post(new Runnable() {
                                            @Override public void run() {
                                                if (useLocalBt) {
                                                    localBtPrinting = false;
                                                    syncB1NfcContext();
                                                }
                                                if (!isUiDead()) btnPrint.setEnabled(!offline && !"none".equals(printerTarget));
                                            }
                                        });
                                    }
                                }
                            });
                        }
                    };
                    if (useLocalBt) withLocalBtPermission(runPrint);
                    else runPrint.run();
                }
            });
            LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            if (isAdmin()) pLp.rightMargin = dp(6);
            actRow.addView(btnPrint, pLp);
            if (isAdmin()) {
                Button btnRepCsv = smallBtn("匯出 CSV", C_CARD, C_TEXT);
                btnRepCsv.setBackground(roundBg(C_CARD, 12, C_BORDER));
                btnRepCsv.setTextSize(15);
                btnRepCsv.setPadding(dp(16), dp(12), dp(16), dp(12));
                btnRepCsv.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        final String effShift = repShift.isEmpty() ? currentShift() : repShift;
                        toast("下載報表 CSV 中…");
                        netExec.execute(new Runnable() {
                            @Override public void run() {
                                try {
                                    final byte[] csv = api.exportReportCsv(repMode, effShift, repTerminal);
                                    final String tag = ("all".equals(repMode) ? "ALL" : effShift) + (repTerminal.isEmpty() ? "" : ("_" + repTerminal));
                                    final String fn = "SITCON2027_report_" + tag + ".csv";
                                    ui.post(new Runnable() { @Override public void run() { launchFileExport(fn, "text/csv", csv); } });
                                } catch (Exception e) { handleActionError(e, "匯出報表失敗"); }
                            }
                        });
                    }
                });
                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                cLp.leftMargin = dp(6);
                actRow.addView(btnRepCsv, cLp);
            }
            body.addView(actRow);
        } else {
            body.addView(tv("載入報表中…", 13, C_MUTED, false));
        }
    }

    private LinearLayout makeStatCard(String label, int amount, String sub, boolean accent) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(roundBg(accent ? C_ACCENT_SOFT : C_CARD, 14, accent ? C_ACCENT : C_BORDER));
        c.setPadding(dp(14), dp(12), dp(14), dp(12));
        c.addView(tv(label, 12, accent ? C_ACCENT : C_MUTED, true));
        TextView amtTv = tv(money(amount), 20, accent ? C_ACCENT : C_TEXT, true);
        amtTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        amtTv.setPadding(0, dp(3), 0, dp(2));
        c.addView(amtTv);
        c.addView(tv(sub, 11, C_MUTED, false));
        return c;
    }

    private void addBreakdownCard(LinearLayout parent, String title, JSONArray arr, boolean showCash) {
        if (arr == null || arr.length() == 0) return;
        LinearLayout c = card();
        c.addView(tv(title, 14, C_TEXT, true));
        for (int i = 0; i < arr.length(); i++) {
            JSONObject r = arr.optJSONObject(i);
            LinearLayout row = hRow();
            row.setPadding(0, dp(4), 0, dp(4));
            String sub = r.optInt("count", 0) + " 筆" + (showCash ? (" · 現金 " + money(r.optInt("cash", 0))) : "");
            row.addView(tv(r.optString("name", "") + "（" + sub + "）", 12, C_TEXT, false), lpWeight(1));
            row.addView(tv(money(r.optInt("total", 0)), 13, C_ACCENT, true));
            c.addView(row);
        }
        parent.addView(c);
    }

    private void showHandoverDialog(String prev, String next) {
        new AlertDialog.Builder(this)
                .setTitle("列印完成，是否立即交班？")
                .setMessage("確認將目前班別由「" + prev + "」切換至「" + next + "」？")
                .setPositiveButton("立即交班（→ " + next + "）", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        netExec.execute(new Runnable() {
                            @Override public void run() {
                                try {
                                    final JSONObject r = api.handoverShift();
                                    ui.post(new Runnable() {
                                        @Override public void run() {
                                            if (r.optBoolean("ok", false)) {
                                                if (r.has("info")) applyInfo(r.optJSONObject("info"));
                                                toast(r.optString("message", "已完成交班"));
                                                repShift = currentShift();
                                                loadReportBg();
                                            } else {
                                                toast(r.optString("error", "交班失敗"));
                                            }
                                        }
                                    });
                                } catch (final Exception e) {
                                    handleActionError(e, "交班失敗");
                                }
                            }
                        });
                    }
                })
                .setNegativeButton("暫不交班", null)
                .show();
    }

    // ---------- Tab 3: Settings ----------

    private void buildSettingsTab(LinearLayout parent) {
        final boolean adm = isAdmin() && infoJson != null;
        final boolean twoColSettings = adm && screenWidthDp() >= 900 && isTabletWide();
        LinearLayout body = makeCenteredScrollBody(parent, twoColSettings ? 1180 : 760, 14, 12, 24);
        final LinearLayout leftCol;
        final LinearLayout rightCol;
        if (twoColSettings) {
            LinearLayout colsRow = new LinearLayout(this);
            colsRow.setOrientation(LinearLayout.HORIZONTAL);
            colsRow.setBaselineAligned(false);
            leftCol = new LinearLayout(this);
            leftCol.setOrientation(LinearLayout.VERTICAL);
            rightCol = new LinearLayout(this);
            rightCol.setOrientation(LinearLayout.VERTICAL);
            colsRow.addView(leftCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            colsRow.addView(new View(this), new LinearLayout.LayoutParams(dp(14), dp(1)));
            colsRow.addView(rightCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            body.addView(colsRow);
        } else {
            leftCol = body;
            rightCol = body;
        }

        JSONObject pObj = infoJson != null ? infoJson.optJSONObject("printer") : null;

        // 1. 印表機與濃度（對齊 NB55 順序 #1）
        LinearLayout prCard = card();
        prCard.addView(tv("印表機與濃度", 15, C_TEXT, true));
        if (pObj != null) {
            TextView stTv = tv(pObj.optString("status", "--"), 12, C_MUTED, false);
            stTv.setPadding(0, dp(4), 0, dp(4));
            prCard.addView(stTv);
        }
        prCard.addView(fieldLabel("本機指定出單機（各台獨立設定）"));
        final List<String> tIds = new ArrayList<String>();
        final List<String> tLabels = new ArrayList<String>();
        JSONArray av = pObj != null ? pObj.optJSONArray("availableTargets") : null;
        if (av != null && av.length() > 0) {
            for (int i = 0; i < av.length(); i++) {
                JSONObject o = av.optJSONObject(i);
                tIds.add(o.optString("id", "default"));
                tLabels.add(o.optString("label", o.optString("id", "")));
            }
        } else {
            tIds.add("default"); tLabels.add("跟隨主機預設");
            tIds.add("nb55"); tLabels.add("NB55 內建熱感印表機");
            tIds.add("b1"); tLabels.add("主機預設藍牙出單機");
            tIds.add("none"); tLabels.add("不出單（僅記帳）");
        }
        tIds.add("local_bt");
        tLabels.add("本機藍牙直連（" + (localBtName.isEmpty() ? "點下方選擇裝置" : localBtName) + "）");
        Spinner spPr = new Spinner(this);
        spPr.setAdapter(new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, tLabels));
        int pIdx = tIds.indexOf(printerTarget);
        if (pIdx >= 0) spPr.setSelection(pIdx);
        spPr.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                String sel = tIds.get(pos);
                if (!sel.equals(printerTarget)) {
                    boolean wasLocalBt = "local_bt".equals(printerTarget);
                    printerTarget = sel;
                    sp.edit().putString("printer_target", sel).apply();
                    if (wasLocalBt && !"local_bt".equals(sel)) {
                        localBtPrinter.disconnect();
                    }
                    syncB1NfcContext();
                    toast("本機出單機：" + tLabels.get(pos));
                    renderMainScreen();
                }
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        prCard.addView(spPr);

        if ("local_bt".equals(printerTarget)) {
            LinearLayout lbtBox = new LinearLayout(this);
            lbtBox.setOrientation(LinearLayout.VERTICAL);
            lbtBox.setBackground(roundBg(C_ACCENT_SOFT, 10, C_ACCENT));
            lbtBox.setPadding(dp(10), dp(8), dp(10), dp(10));
            String lbtSt = localBtPrinter.isConnected()
                    ? ("已連線：" + localBtPrinter.getDeviceName())
                    : (localBtName.isEmpty() ? "尚未選擇本機藍牙出單機" : ("未連線（上次：" + localBtName + "）"));
            lbtBox.addView(tv("本機藍牙直連：" + lbtSt, 12, C_ACCENT, true));
            LinearLayout lbtRow = hRow();
            lbtRow.setPadding(0, dp(8), 0, 0);
            Button bLPick = smallBtn("選擇本機藍牙", C_ACCENT, Color.WHITE);
            bLPick.setSingleLine(true);
            bLPick.setPadding(dp(8), dp(8), dp(8), dp(8));
            bLPick.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { showLocalBtPickerDialog(); }
            });
            Button bLConn = smallBtn("連線", C_CARD, C_TEXT);
            bLConn.setBackground(roundBg(C_CARD, 8, C_BORDER));
            bLConn.setSingleLine(true);
            bLConn.setPadding(dp(8), dp(8), dp(8), dp(8));
            bLConn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    withLocalBtPermission(new Runnable() {
                        @Override public void run() {
                            toast("連線本機藍牙中…");
                            final boolean hadBle = b1BleNfc != null && (b1BleNfc.isConnected() || b1BleNfc.isConnecting()) && !b1BleNfc.isSppMode();
                            if (hadBle) b1BleNfc.disconnect();
                            final String targetAddr = localBtAddr;
                            netExec.execute(new Runnable() {
                                @Override public void run() {
                                    try {
                                        if (hadBle) { try { Thread.sleep(320L); } catch (InterruptedException ignored) {} }
                                        localBtPrinter.connect(targetAddr, null);
                                        final String newAddr = localBtPrinter.getDeviceAddress();
                                        final String newName = localBtPrinter.getDeviceName();
                                        ui.post(new Runnable() {
                                            @Override public void run() {
                                                localBtAddr = newAddr;
                                                localBtName = newName;
                                                sp.edit().putString("local_bt_addr", localBtAddr).putString("local_bt_name", localBtName).apply();
                                                if (!isUiDead()) { toast("✓ 已連線：" + localBtName); renderMainScreen(); }
                                            }
                                        });
                                    } catch (final Exception e) {
                                        ui.post(new Runnable() {
                                            @Override public void run() { if (!isUiDead()) toast("本機藍牙連線失敗：" + e.getMessage()); }
                                        });
                                    }
                                }
                            });
                        }
                    });
                }
            });
            Button bLDisc = smallBtn("中斷", 0xFFFEE2E2, C_RED);
            bLDisc.setSingleLine(true);
            bLDisc.setPadding(dp(8), dp(8), dp(8), dp(8));
            bLDisc.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    localBtPrinter.disconnect();
                    toast("已中斷本機藍牙");
                    renderMainScreen();
                }
            });
            LinearLayout.LayoutParams l1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f);
            LinearLayout.LayoutParams l2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f);
            l2.leftMargin = dp(6);
            LinearLayout.LayoutParams l3 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f);
            l3.leftMargin = dp(6);
            lbtRow.addView(bLPick, l1);
            lbtRow.addView(bLConn, l2);
            lbtRow.addView(bLDisc, l3);
            lbtBox.addView(lbtRow);
            LinearLayout.LayoutParams lbtLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lbtLp.topMargin = dp(8);
            prCard.addView(lbtBox, lbtLp);
        }

        if (adm) {
            // 主機收執聯預設（NB55 分段列樣式，Pixel 10 綠色高亮）
            prCard.addView(fieldLabel("主機收執聯預設"));
            final String[] rModes = {"auto", "b1", "nb55"};
            final String[] rLabels = {"自動(藍牙)", "藍牙", "NB55 內建"};
            String curMode = pObj != null ? pObj.optString("mode", "auto") : "auto";
            LinearLayout rTrack = hRow();
            rTrack.setBackground(roundBg(C_BG, 10, C_BORDER));
            rTrack.setPadding(dp(3), dp(3), dp(3), dp(3));
            for (int i = 0; i < rModes.length; i++) {
                final String m = rModes[i];
                final String lbl = rLabels[i];
                boolean sel = m.equals(curMode);
                Button b = smallBtn(lbl, sel ? C_CARD : Color.TRANSPARENT, sel ? C_ACCENT : C_MUTED);
                if (sel) b.setBackground(roundBg(C_CARD, 8, C_ACCENT));
                b.setSingleLine(true);
                b.setEllipsize(TextUtils.TruncateAt.END);
                b.setPadding(dp(4), dp(8), dp(4), dp(8));
                b.setMinHeight(dp(36));
                b.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { sendPrinterConfig("mode", m, "收執聯：" + lbl); }
                });
                rTrack.addView(b, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            }
            prCard.addView(rTrack);

            // 主機存根聯預設
            prCard.addView(fieldLabel("主機存根聯預設"));
            final String[] sModes = {"same", "nb55", "b1", "auto"};
            final String[] sLabels = {"同收執聯", "NB55", "藍牙", "自動"};
            String curStub = pObj != null ? pObj.optString("stubMode", "same") : "same";
            LinearLayout sTrack = hRow();
            sTrack.setBackground(roundBg(C_BG, 10, C_BORDER));
            sTrack.setPadding(dp(3), dp(3), dp(3), dp(3));
            for (int i = 0; i < sModes.length; i++) {
                final String m = sModes[i];
                final String lbl = sLabels[i];
                boolean sel = m.equals(curStub);
                Button b = smallBtn(lbl, sel ? C_CARD : Color.TRANSPARENT, sel ? C_ACCENT : C_MUTED);
                if (sel) b.setBackground(roundBg(C_CARD, 8, C_ACCENT));
                b.setSingleLine(true);
                b.setEllipsize(TextUtils.TruncateAt.END);
                b.setPadding(dp(4), dp(8), dp(4), dp(8));
                b.setMinHeight(dp(36));
                b.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { sendPrinterConfig("stubMode", m, "存根聯：" + lbl); }
                });
                sTrack.addView(b, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            }
            prCard.addView(sTrack);

            // 墨水濃度 1..5
            prCard.addView(fieldLabel("墨水濃度"));
            int curD = pObj != null ? pObj.optInt("density", 3) : 3;
            final String[] dLabels = {"1 極淡", "2 偏淡", "3 標準", "4 偏濃", "5 極濃"};
            LinearLayout dTrack = hRow();
            dTrack.setBackground(roundBg(C_BG, 10, C_BORDER));
            dTrack.setPadding(dp(3), dp(3), dp(3), dp(3));
            for (int i = 0; i < 5; i++) {
                final int dVal = i + 1;
                final String lbl = dLabels[i];
                boolean sel = (dVal == curD);
                Button b = smallBtn(String.valueOf(dVal), sel ? C_CARD : Color.TRANSPARENT, sel ? C_ACCENT : C_MUTED);
                if (sel) b.setBackground(roundBg(C_CARD, 8, C_ACCENT));
                b.setSingleLine(true);
                b.setPadding(dp(4), dp(8), dp(4), dp(8));
                b.setMinHeight(dp(36));
                b.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { sendPrinterConfig("density", Integer.valueOf(dVal), "濃度：" + lbl); }
                });
                dTrack.addView(b, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            }
            prCard.addView(dTrack);

            // B1 出單提示音（ESC B；需新版 B1 receipt 韌體，只對 B1 藍牙出單機生效）＋ 測試蜂鳴器
            final boolean beepOn = pObj != null && pObj.optBoolean("b1Beep", false);
            LinearLayout beepRow = hRow();
            beepRow.setPadding(0, dp(10), 0, 0);
            Button btnBeep = smallBtn(beepOn ? "B1 出單提示音：開啟" : "B1 出單提示音：關閉",
                    beepOn ? C_ACCENT_SOFT : C_BG, beepOn ? C_ACCENT : C_TEXT);
            btnBeep.setBackground(roundBg(beepOn ? C_ACCENT_SOFT : C_BG, 10, beepOn ? C_ACCENT : C_BORDER));
            btnBeep.setSingleLine(true);
            btnBeep.setPadding(dp(6), dp(9), dp(6), dp(9));
            btnBeep.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    sendPrinterConfig("b1Beep", Boolean.valueOf(!beepOn), !beepOn ? "已開啟 B1 出單提示音" : "已關閉 B1 出單提示音");
                }
            });
            Button btnBeepTest = smallBtn("測試蜂鳴器", C_BG, C_TEXT);
            btnBeepTest.setBackground(roundBg(C_BG, 10, C_BORDER));
            btnBeepTest.setSingleLine(true);
            btnBeepTest.setPadding(dp(6), dp(9), dp(6), dp(9));
            btnBeepTest.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { triggerTestBeep(); }
            });
            LinearLayout.LayoutParams beepLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f);
            LinearLayout.LayoutParams beepTestLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            beepTestLp.leftMargin = dp(6);
            beepRow.addView(btnBeep, beepLp);
            beepRow.addView(btnBeepTest, beepTestLp);
            prCard.addView(beepRow);
            prCard.addView(tv("B1 收到整張收據時嗶一聲（約開始出紙時），需新版 B1 receipt 韌體；本機直連 B1 同樣適用。", 11.5f, C_MUTED, false));

            // 藍牙三鍵列（連線藍牙 / 中斷藍牙 / 選擇藍牙 — 對齊 NB55）
            LinearLayout btRow = hRow();
            btRow.setPadding(0, dp(10), 0, 0);
            Button btnConn = smallBtn("連線藍牙", C_BG, C_TEXT);
            btnConn.setBackground(roundBg(C_BG, 10, C_BORDER));
            btnConn.setSingleLine(true);
            btnConn.setPadding(dp(6), dp(9), dp(6), dp(9));
            btnConn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { sendPrinterConfig("connect", Boolean.TRUE, "已送出藍牙連線"); }
            });
            Button btnDisc = smallBtn("中斷藍牙", 0xFFFEE2E2, C_RED);
            btnDisc.setBackground(roundBg(0xFFFEE2E2, 10, C_BORDER));
            btnDisc.setSingleLine(true);
            btnDisc.setPadding(dp(6), dp(9), dp(6), dp(9));
            btnDisc.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { sendPrinterConfig("disconnect", Boolean.TRUE, "已中斷藍牙"); }
            });
            Button btnPick = smallBtn("選擇藍牙", C_ACCENT_SOFT, C_ACCENT);
            btnPick.setBackground(roundBg(C_ACCENT_SOFT, 10, C_ACCENT));
            btnPick.setSingleLine(true);
            btnPick.setPadding(dp(6), dp(9), dp(6), dp(9));
            btnPick.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { showBtDevicePickerDialog(); }
            });
            LinearLayout.LayoutParams b1Lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            LinearLayout.LayoutParams b2Lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            b2Lp.leftMargin = dp(6);
            LinearLayout.LayoutParams b3Lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            b3Lp.leftMargin = dp(6);
            btRow.addView(btnConn, b1Lp);
            btRow.addView(btnDisc, b2Lp);
            btRow.addView(btnPick, b3Lp);
            prCard.addView(btRow);
        } else {
            Button btnTestC = smallBtn("測試列印", C_ACCENT_SOFT, C_ACCENT);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.topMargin = dp(10);
            btnTestC.setPadding(dp(12), dp(10), dp(12), dp(10));
            btnTestC.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { triggerTestPrint(); }
            });
            prCard.addView(btnTestC, tlp);
            Button btnBeepC = smallBtn("測試蜂鳴器", C_BG, C_TEXT);
            btnBeepC.setBackground(roundBg(C_BG, 10, C_BORDER));
            btnBeepC.setPadding(dp(12), dp(10), dp(12), dp(10));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.topMargin = dp(8);
            btnBeepC.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { triggerTestBeep(); }
            });
            prCard.addView(btnBeepC, blp);
        }
        leftCol.addView(prCard);

        // 2. 收據選項（管理員，對齊 NB55 順序 #2）
        final boolean[] stubState = {adm && infoJson.optBoolean("stub", false)};
        final boolean[] wmState = {adm && infoJson.optBoolean("testWatermark", false)};
        final EditText[] etFooterRef = new EditText[1];
        if (adm) {
            LinearLayout rcCard = card();
            rcCard.addView(tv("收據選項", 15, C_TEXT, true));

            final Button bStub = smallBtn("", C_BG, C_TEXT);
            bStub.setTextSize(13);
            bStub.setPadding(dp(12), dp(11), dp(12), dp(11));
            final Runnable refreshStubBtn = new Runnable() {
                @Override public void run() {
                    bStub.setText(stubState[0] ? "雙聯出單：收執聯＋存根聯" : "單聯出單：僅收執聯");
                    bStub.setTextColor(stubState[0] ? C_ACCENT : C_TEXT);
                    bStub.setBackground(roundBg(stubState[0] ? C_ACCENT_SOFT : C_BG, 10, stubState[0] ? C_ACCENT : C_BORDER));
                }
            };
            refreshStubBtn.run();
            bStub.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { stubState[0] = !stubState[0]; refreshStubBtn.run(); }
            });
            LinearLayout.LayoutParams stubLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            stubLp.topMargin = dp(10);
            rcCard.addView(bStub, stubLp);

            final Button bWm = smallBtn("", C_BG, C_TEXT);
            bWm.setTextSize(13);
            bWm.setPadding(dp(12), dp(11), dp(12), dp(11));
            final Runnable refreshWmBtn = new Runnable() {
                @Override public void run() {
                    bWm.setText(wmState[0] ? "測試浮水印：開啟" : "測試浮水印：關閉");
                    bWm.setTextColor(wmState[0] ? C_RED : C_TEXT);
                    bWm.setBackground(roundBg(wmState[0] ? 0xFFFEE2E2 : C_BG, 10, C_BORDER));
                }
            };
            refreshWmBtn.run();
            bWm.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { wmState[0] = !wmState[0]; refreshWmBtn.run(); }
            });
            LinearLayout.LayoutParams wmLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            wmLp.topMargin = dp(8);
            rcCard.addView(bWm, wmLp);

            rcCard.addView(fieldLabel("收據頁尾"));
            EditText etFooter = inputField("收據頁尾文字", infoJson.optString("footer", ""), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            etFooter.setMinLines(2);
            etFooter.setMaxLines(Integer.MAX_VALUE);
            etFooter.setVerticalScrollBarEnabled(false);
            etFooterRef[0] = etFooter;
            rcCard.addView(etFooter);

            Button btnTest = smallBtn("測試列印", C_BG, C_TEXT);
            btnTest.setBackground(roundBg(C_BG, 10, C_BORDER));
            btnTest.setTextSize(13);
            btnTest.setPadding(dp(12), dp(11), dp(12), dp(11));
            LinearLayout.LayoutParams testLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            testLp.topMargin = dp(10);
            btnTest.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { triggerTestPrint(); }
            });
            rcCard.addView(btnTest, testLp);
            leftCol.addView(rcCard);
        }

        // 3. 收銀端與主機連線（對齊 NB55 順序 #3「網頁主機」位置）
        LinearLayout connCard = card();
        connCard.addView(tv("收銀端與主機連線", 15, C_TEXT, true));
        String hostMeta = "主機：" + serverUrl + "\n登入身分：" + staffName() + "（" + (isAdmin() ? "管理員" : "收銀員") + "）· 班別：" + currentShift();
        if (infoJson != null) {
            hostMeta += "\nHTTPS：" + (infoJson.optBoolean("webTlsActive", false) ? "已啟用" : "停用")
                    + " · PIN：" + (infoJson.optBoolean("pinEnabled", false) ? "已啟用" : "未設")
                    + " · 外部 API：" + (infoJson.optBoolean("extApiEnabled", false) ? "已啟用" : "關閉");
        }
        TextView hostTv = tv(hostMeta, 12, C_MUTED, false);
        hostTv.setPadding(0, dp(4), 0, 0);
        connCard.addView(hostTv);

        connCard.addView(fieldLabel("本機收銀台名稱"));
        LinearLayout tRow = hRow();
        final EditText etTerm = inputField("例如：Android-A台", terminalName, InputType.TYPE_CLASS_TEXT);
        tRow.addView(etTerm, lpWeight(1));
        Button btnSaveT = smallBtn("儲存", C_ACCENT, Color.WHITE);
        btnSaveT.setPadding(dp(14), dp(10), dp(14), dp(10));
        btnSaveT.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String val = etTerm.getText().toString().trim();
                if (val.isEmpty() || val.length() > 24 || val.contains("/") || val.contains("\\") || val.contains("..")) {
                    toast("收銀台名稱無效（1～24 字且不可含 / \\ ..）");
                    return;
                }
                String nb55 = infoJson != null ? infoJson.optString("nb55Terminal", "") : "";
                if (!nb55.isEmpty() && nb55.equals(val)) {
                    toast("不可與 NB55 主機名稱重複");
                    return;
                }
                terminalName = val;
                sp.edit().putString("terminal_name", val).apply();
                toast("已更新收銀台名稱：" + val);
                renderMainScreen();
            }
        });
        LinearLayout.LayoutParams tBtnLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tBtnLp.leftMargin = dp(8);
        tRow.addView(btnSaveT, tBtnLp);
        connCard.addView(tRow);

        final Button bAwake = smallBtn("", C_BG, C_TEXT);
        bAwake.setTextSize(13);
        bAwake.setPadding(dp(12), dp(10), dp(12), dp(10));
        final Runnable refreshAwakeBtn = new Runnable() {
            @Override public void run() {
                bAwake.setText(keepAwake ? "收銀時保持螢幕常亮：開啟" : "收銀時保持螢幕常亮：關閉");
                bAwake.setTextColor(keepAwake ? C_ACCENT : C_TEXT);
                bAwake.setBackground(roundBg(keepAwake ? C_ACCENT_SOFT : C_BG, 10, keepAwake ? C_ACCENT : C_BORDER));
            }
        };
        refreshAwakeBtn.run();
        bAwake.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                keepAwake = !keepAwake;
                sp.edit().putBoolean("keep_awake", keepAwake).apply();
                updateKeepScreenOn();
                refreshAwakeBtn.run();
            }
        });
        LinearLayout.LayoutParams awLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        awLp.topMargin = dp(10);
        connCard.addView(bAwake, awLp);

        TextView nfcTv = tv("本機 NFC：" + (nfcAdapter == null ? "裝置不支援 NFC" : (nfcAdapter.isEnabled() ? "已開啟（直接靠背面感應名牌）" : "未開啟（請至系統設定開啟 NFC）")), 12, C_MUTED, false);
        nfcTv.setPadding(0, dp(8), 0, 0);
        connCard.addView(nfcTv);

        if (!pinnedFp.isEmpty()) {
            LinearLayout tlsBox = new LinearLayout(this);
            tlsBox.setOrientation(LinearLayout.VERTICAL);
            tlsBox.setBackground(roundBg(C_BG, 10, C_BORDER));
            tlsBox.setPadding(dp(10), dp(8), dp(10), dp(8));
            tlsBox.addView(tv("HTTPS 憑證 SHA-256 指紋", 11, C_MUTED, true));
            TextView fpTv = tv(formatTlsFp(pinnedFp), 11, C_TEXT, false);
            fpTv.setTypeface(Typeface.MONOSPACE);
            fpTv.setPadding(0, dp(4), 0, dp(6));
            tlsBox.addView(fpTv);
            Button btnClrFp = smallBtn("清除憑證綁定", 0xFFFEE2E2, C_RED);
            btnClrFp.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    pinnedFp = "";
                    savePinnedFpForUrl(serverUrl, "");
                    try { api.configure(serverUrl, ""); } catch (Exception ignored) {}
                    toast("已清除綁定指紋，下次連線將重新核對");
                    renderMainScreen();
                }
            });
            tlsBox.addView(btnClrFp, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams tlsLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlsLp.topMargin = dp(8);
            connCard.addView(tlsBox, tlsLp);
        }

        LinearLayout actRow = hRow();
        actRow.setPadding(0, dp(10), 0, 0);
        Button btnRe = smallBtn("立即重連", C_ACCENT_SOFT, C_ACCENT);
        btnRe.setBackground(roundBg(C_ACCENT_SOFT, 10, C_ACCENT));
        btnRe.setPadding(dp(10), dp(10), dp(10), dp(10));
        btnRe.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { reconnectNow(false); }
        });
        Button btnLogout = smallBtn("登出 / 切換人員", 0xFFFEE2E2, C_RED);
        btnLogout.setBackground(roundBg(0xFFFEE2E2, 10, C_BORDER));
        btnLogout.setPadding(dp(10), dp(10), dp(10), dp(10));
        btnLogout.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { performLogout(); }
        });
        LinearLayout.LayoutParams reLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams loLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        loLp.leftMargin = dp(8);
        actRow.addView(btnRe, reLp);
        actRow.addView(btnLogout, loLp);
        connCard.addView(actRow);
        leftCol.addView(connCard);

        if (!adm) return;

        // 4. 基本設定（對齊 NB55 順序 #4）
        LinearLayout baseCard = card();
        baseCard.addView(tv("基本設定", 15, C_TEXT, true));
        baseCard.addView(fieldLabel("單號前綴"));
        final EditText etPrefix = inputField("S27", infoJson.optString("prefix", "S27"), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        baseCard.addView(etPrefix);
        baseCard.addView(fieldLabel("NB55 主機收銀台名稱"));
        final EditText etNb55Term = inputField("NB55-主機", infoJson.optString("nb55Terminal", "NB55-主機"), InputType.TYPE_CLASS_TEXT);
        baseCard.addView(etNb55Term);
        baseCard.addView(fieldLabel("班別清單（每行一個）"));
        final EditText etShifts = inputField("班A\n班B\n班C", infoJson.optString("shiftsRaw", ""), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etShifts.setMinLines(2);
        etShifts.setMaxLines(Integer.MAX_VALUE);
        etShifts.setVerticalScrollBarEnabled(false);
        baseCard.addView(etShifts);
        rightCol.addView(baseCard);

        // 5. 折扣碼（對齊 NB55 順序 #5）
        LinearLayout cpCard = card();
        cpCard.addView(tv("折扣碼", 15, C_TEXT, true));
        TextView cpHint = tv("折扣碼,折抵值[,說明[,上限]]（如 42 或 10%）", 12, C_MUTED, false);
        cpHint.setPadding(0, dp(4), 0, dp(8));
        cpCard.addView(cpHint);
        final EditText etCoupons = inputField("SITCON42,42,大會折抵", infoJson.optString("couponsRaw", ""), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etCoupons.setMinLines(3);
        etCoupons.setMaxLines(Integer.MAX_VALUE);
        etCoupons.setVerticalScrollBarEnabled(false);
        etCoupons.setTypeface(Typeface.MONOSPACE);
        etCoupons.setTextSize(12);
        cpCard.addView(etCoupons);
        rightCol.addView(cpCard);

        // 6. 商品目錄與庫存（對齊 NB55 順序 #6：標題列含「表格編輯」＋「＋ 快速補貨」）
        LinearLayout catCard = card();
        LinearLayout catHd = hRow();
        catHd.addView(tv("商品目錄與庫存", 15, C_TEXT, true), lpWeight(1));
        final EditText etCatalog = inputField("[服飾]\n品名,單價[,庫存[,限領[,SKU]]]", infoJson.optString("catalogRaw", ""), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etCatalog.setMinLines(5);
        etCatalog.setMaxLines(Integer.MAX_VALUE);
        etCatalog.setVerticalScrollBarEnabled(false);
        etCatalog.setTypeface(Typeface.MONOSPACE);
        etCatalog.setTextSize(12);
        Button btnCatVisual = smallBtn("表格編輯", C_ACCENT_SOFT, C_ACCENT);
        btnCatVisual.setBackground(roundBg(C_ACCENT_SOFT, 8, C_ACCENT));
        btnCatVisual.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showVisualCatalogEditor(etCatalog); }
        });
        Button btnRestock = smallBtn("＋ 快速補貨", C_BG, C_TEXT);
        btnRestock.setBackground(roundBg(C_BG, 8, C_BORDER));
        LinearLayout.LayoutParams rsLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rsLp.leftMargin = dp(6);
        btnRestock.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showRestockDialog(); }
        });
        catHd.addView(btnCatVisual);
        catHd.addView(btnRestock, rsLp);
        catCard.addView(catHd);
        TextView catHint = tv("[分類] 與 品名,單價[,庫存[,每人限領[,SKU]]]（固定 SKU 防改名錯帳）", 12, C_MUTED, false);
        catHint.setPadding(0, dp(6), 0, dp(8));
        catCard.addView(catHint);
        catCard.addView(etCatalog);
        rightCol.addView(catCard);

        // 7. 授權人員（對齊 NB55 順序 #7）
        LinearLayout stCard = card();
        stCard.addView(tv("授權人員", 15, C_TEXT, true));
        TextView stHint = tv("每行一個工號（已綁卡後僅限名單內卡片登入，留空不限制）", 12, C_MUTED, false);
        stHint.setPadding(0, dp(4), 0, dp(8));
        stCard.addView(stHint);
        final EditText etStaff = inputField("例如：\nS01\nS02", infoJson.optString("staffRaw", ""), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        etStaff.setMinLines(2);
        etStaff.setMaxLines(Integer.MAX_VALUE);
        etStaff.setVerticalScrollBarEnabled(false);
        etStaff.setTextSize(12);
        stCard.addView(etStaff);
        Button btnStaffCsv = smallBtn("匯出人員 CSV", C_BG, C_TEXT);
        btnStaffCsv.setBackground(roundBg(C_BG, 10, C_BORDER));
        btnStaffCsv.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scLp.topMargin = dp(10);
        btnStaffCsv.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                toast("下載工作人員 CSV…");
                netExec.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            final byte[] csv = api.exportStaffCsv();
                            ui.post(new Runnable() { @Override public void run() { launchFileExport("SITCON2027_staff.csv", "text/csv", csv); } });
                        } catch (Exception e) { handleActionError(e, "匯出人員失敗"); }
                    }
                });
            }
        });
        stCard.addView(btnStaffCsv, scLp);
        rightCol.addView(stCard);

        // 8. 備份與稽核（對齊 NB55 順序 #8）
        LinearLayout bkCard = card();
        bkCard.addView(tv("備份與稽核", 15, C_TEXT, true));
        LinearLayout bkRow = hRow();
        bkRow.setPadding(0, dp(10), 0, 0);
        Button btnBk = smallBtn("匯出備份", C_BG, C_TEXT);
        btnBk.setBackground(roundBg(C_BG, 10, C_BORDER));
        btnBk.setPadding(dp(10), dp(10), dp(10), dp(10));
        btnBk.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                toast("下載完整備份 JSON…");
                netExec.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            final byte[] json = api.exportBackupJson();
                            final String fn = "SITCON2027_backup_" + new SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(new Date()) + ".json";
                            ui.post(new Runnable() { @Override public void run() { launchFileExport(fn, "application/json", json); } });
                        } catch (Exception e) { handleActionError(e, "匯出備份失敗"); }
                    }
                });
            }
        });
        Button btnAud = smallBtn("稽核紀錄", C_BG, C_TEXT);
        btnAud.setBackground(roundBg(C_BG, 10, C_BORDER));
        btnAud.setPadding(dp(10), dp(10), dp(10), dp(10));
        btnAud.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showAuditsDialog(); }
        });
        LinearLayout.LayoutParams bk1Lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams bk2Lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        bk2Lp.leftMargin = dp(8);
        bkRow.addView(btnBk, bk1Lp);
        bkRow.addView(btnAud, bk2Lp);
        bkCard.addView(bkRow);
        leftCol.addView(bkCard);

        // 底部「儲存設定」主按鈕（對齊 NB55 底部位置）
        Button btnSaveAll = primaryBtn("儲存設定");
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(4);
        btnSaveAll.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                final String snapPrefix = etPrefix.getText().toString().trim();
                final String snapNb55 = etNb55Term.getText().toString().trim();
                final String snapFooter = etFooterRef[0] != null ? etFooterRef[0].getText().toString() : infoJson.optString("footer", "");
                final String snapShifts = etShifts.getText().toString();
                final String snapCoupons = etCoupons.getText().toString();
                final String snapCatalog = etCatalog.getText().toString();
                final String snapStaff = etStaff.getText().toString();
                final boolean snapStub = stubState[0];
                final boolean snapWm = wmState[0];
                toast("儲存設定中…");
                netExec.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            JSONObject payload = new JSONObject()
                                    .put("prefix", snapPrefix)
                                    .put("nb55Terminal", snapNb55)
                                    .put("footer", snapFooter)
                                    .put("shiftsRaw", snapShifts)
                                    .put("coupons", snapCoupons)
                                    .put("catalog", snapCatalog)
                                    .put("staffRaw", snapStaff)
                                    .put("stub", snapStub)
                                    .put("testWatermark", snapWm);
                            final JSONObject res = api.saveSettings(payload);
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (isUiDead()) return;
                                    if (!res.optBoolean("ok", false)) { toast(res.optString("error", "儲存失敗")); return; }
                                    if (res.has("info")) applyInfo(res.optJSONObject("info"));
                                    toast(res.optString("message", "已儲存全部設定"));
                                    renderMainScreen();
                                }
                            });
                        } catch (Exception e) { handleActionError(e, "儲存設定失敗"); }
                    }
                });
            }
        });
        body.addView(btnSaveAll, slp);
    }

    private void triggerTestPrint() {
        if ("local_bt".equals(printerTarget)) {
            withLocalBtPermission(new Runnable() {
                @Override public void run() {
                    toast("本機藍牙列印測試頁中…");
                    final String addr = localBtAddr;
                    final int density = currentHostDensity();
                    final boolean b1Beep = currentHostB1Beep();
                    netExec.execute(new Runnable() {
                        @Override public void run() {
                            Bitmap bmp = null;
                            try {
                                bmp = LocalBtPrinter.buildTestBitmap(terminalName, localBtName);
                                localBtPrinter.printBitmap(bmp, addr, density, b1Beep, null);
                                final String devName = localBtPrinter.getDeviceName();
                                ui.post(new Runnable() {
                                    @Override public void run() { if (!isUiDead()) toast("✓ 本機藍牙測試頁已印出（" + devName + "）"); }
                                });
                            } catch (final Exception e) {
                                ui.post(new Runnable() {
                                    @Override public void run() { if (!isUiDead()) toast("本機藍牙測試列印失敗：" + e.getMessage()); }
                                });
                            } finally {
                                if (bmp != null && !bmp.isRecycled()) bmp.recycle();
                            }
                        }
                    });
                }
            });
            return;
        }
        netExec.execute(new Runnable() {
            @Override public void run() {
                try {
                    final JSONObject r = api.testPrint("收執聯", printerTarget);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            toast(r.optBoolean("ok", false) ? r.optString("message", "已送出測試頁") : r.optString("error", "測試列印失敗"));
                        }
                    });
                } catch (final Exception e) {
                    handleActionError(e, "測試列印失敗");
                }
            }
        });
    }

    /** 測試 B1 蜂鳴器：本機直連時直接對身邊的 B1 送 ESC B，否則由 NB55 對此收銀台的出單路由送出。 */
    private void triggerTestBeep() {
        if ("none".equals(printerTarget)) { toast("此收銀台設為「不出單」，沒有可測試的出單機"); return; }
        if ("local_bt".equals(printerTarget)) {
            withLocalBtPermission(new Runnable() {
                @Override public void run() {
                    final String addr = localBtAddr;
                    netExec.execute(new Runnable() {
                        @Override public void run() {
                            String msg;
                            try {
                                localBtPrinter.testB1Beep(addr, null);
                                msg = "已讓 " + localBtPrinter.getDeviceName() + " 響一聲（沒聽到請確認 B1 為新版 receipt 韌體）";
                            } catch (Exception e) {
                                msg = "測試蜂鳴器失敗：" + e.getMessage();
                            }
                            final String fm = msg;
                            ui.post(new Runnable() {
                                @Override public void run() { if (!isUiDead()) toast(fm); }
                            });
                        }
                    });
                }
            });
            return;
        }
        netExec.execute(new Runnable() {
            @Override public void run() {
                try {
                    final JSONObject r = api.testBeep(printerTarget);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (!isUiDead()) toast(r.optBoolean("ok", false) ? r.optString("message", "已送出蜂鳴") : r.optString("error", "測試蜂鳴器失敗"));
                        }
                    });
                } catch (final Exception e) {
                    handleActionError(e, "測試蜂鳴器失敗");
                }
            }
        });
    }

    private static String formatTlsFp(String fp) {
        if (fp == null || fp.isEmpty()) return "";
        String[] parts = fp.trim().split(":");
        if (parts.length <= 16) return fp.trim();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append(i % 16 == 0 ? '\n' : ':');
            sb.append(parts[i]);
        }
        return sb.toString();
    }

    private void sendPrinterConfig(final String key, final Object val, final String okMsg) {
        netExec.execute(new Runnable() {
            @Override public void run() {
                try {
                    JSONObject body = new JSONObject().put(key, val);
                    final JSONObject r = api.updatePrinterConfig(body);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (!r.optBoolean("ok", false)) { toast(r.optString("error", "設定失敗")); return; }
                            if (infoJson != null && r.has("printer")) {
                                try { infoJson.put("printer", r.optJSONObject("printer")); } catch (Exception ignored) {}
                            }
                            toast(okMsg);
                            renderMainScreen();
                        }
                    });
                } catch (Exception e) { handleActionError(e, "印表機設定失敗"); }
            }
        });
    }

    private void showBtDevicePickerDialog() {
        toast("讀取 NB55 已配對藍牙清單…");
        netExec.execute(new Runnable() {
            @Override public void run() {
                try {
                    final JSONObject r = api.fetchBtDevices();
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (!r.optBoolean("ok", false)) { toast(r.optString("error", "讀取失敗")); return; }
                            final JSONArray devs = r.optJSONArray("devices");
                            if (devs == null || devs.length() == 0) {
                                toast("NB55 尚無已配對藍牙裝置");
                                return;
                            }
                            String[] items = new String[devs.length()];
                            for (int i = 0; i < devs.length(); i++) {
                                JSONObject d = devs.optJSONObject(i);
                                items[i] = d.optString("name", "未命名") + " (" + d.optString("address", "") + ")";
                            }
                            new AlertDialog.Builder(ClientMainActivity.this)
                                    .setTitle("選擇 NB55 預設藍牙印表機")
                                    .setItems(items, new DialogInterface.OnClickListener() {
                                        @Override public void onClick(DialogInterface dlg, int which) {
                                            final JSONObject dev = devs.optJSONObject(which);
                                            toast("連線 " + dev.optString("name", "") + "…");
                                            netExec.execute(new Runnable() {
                                                @Override public void run() {
                                                    try {
                                                        JSONObject body = new JSONObject()
                                                                .put("btAddr", dev.optString("address", ""))
                                                                .put("btName", dev.optString("name", ""))
                                                                .put("connect", true);
                                                        final JSONObject res = api.updatePrinterConfig(body);
                                                        ui.post(new Runnable() {
                                                            @Override public void run() {
                                                                if (infoJson != null && res.has("printer")) {
                                                                    try { infoJson.put("printer", res.optJSONObject("printer")); } catch (Exception ignored) {}
                                                                }
                                                                toast(res.optBoolean("ok", false) ? ("已選擇並嘗試連線 " + dev.optString("name", "")) : res.optString("error", "連線失敗"));
                                                                renderMainScreen();
                                                            }
                                                        });
                                                    } catch (Exception e) { handleActionError(e, "藍牙連線失敗"); }
                                                }
                                            });
                                        }
                                    })
                                    .setNegativeButton("取消", null)
                                    .show();
                        }
                    });
                } catch (Exception e) { handleActionError(e, "讀取藍牙失敗"); }
            }
        });
    }

    private void buildAdminBackupAuditCard(LinearLayout body) {
        LinearLayout c = card();
        c.addView(tv("備份、稽核與人員匯出（管理員）", 15, C_TEXT, true));
        c.addView(tv("HTTPS：" + (infoJson.optBoolean("webTlsActive", false) ? "已啟用" : "停用")
                + " · 網頁 PIN：" + (infoJson.optBoolean("pinEnabled", false) ? "已啟用" : "未設")
                + " · 外部 API：" + (infoJson.optBoolean("extApiEnabled", false) ? "已啟用" : "關閉"), 11, C_MUTED, false));
        LinearLayout row = hRow();
        row.setPadding(0, dp(8), 0, 0);
        Button btnBk = smallBtn("匯出完整備份", C_ACCENT_SOFT, C_ACCENT);
        btnBk.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                toast("下載完整備份 JSON…");
                netExec.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            final byte[] json = api.exportBackupJson();
                            final String fn = "SITCON2027_backup_" + new SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(new Date()) + ".json";
                            ui.post(new Runnable() { @Override public void run() { launchFileExport(fn, "application/json", json); } });
                        } catch (Exception e) { handleActionError(e, "匯出備份失敗"); }
                    }
                });
            }
        });
        Button btnAud = smallBtn("稽核紀錄", C_ACCENT_SOFT, C_ACCENT);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.leftMargin = dp(6);
        btnAud.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showAuditsDialog(); }
        });
        Button btnStaffCsv = smallBtn("匯出人員 CSV", C_ACCENT_SOFT, C_ACCENT);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = dp(6);
        btnStaffCsv.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                toast("下載工作人員 CSV…");
                netExec.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            final byte[] csv = api.exportStaffCsv();
                            ui.post(new Runnable() { @Override public void run() { launchFileExport("SITCON2027_staff.csv", "text/csv", csv); } });
                        } catch (Exception e) { handleActionError(e, "匯出人員失敗"); }
                    }
                });
            }
        });
        row.addView(btnBk);
        row.addView(btnAud, alp);
        row.addView(btnStaffCsv, slp);
        c.addView(row);
        body.addView(c);
    }

    private void showAuditsDialog() {
        toast("載入稽核紀錄…");
        netExec.execute(new Runnable() {
            @Override public void run() {
                try {
                    final JSONObject r = api.fetchAudits(120);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            JSONArray arr = r.optJSONArray("audits");
                            ScrollView sv = new ScrollView(ClientMainActivity.this);
                            LinearLayout box = new LinearLayout(ClientMainActivity.this);
                            box.setOrientation(LinearLayout.VERTICAL);
                            box.setPadding(dp(16), dp(10), dp(16), dp(10));
                            if (arr == null || arr.length() == 0) {
                                box.addView(tv("尚無稽核紀錄", 13, C_MUTED, false));
                            } else {
                                for (int i = 0; i < arr.length(); i++) {
                                    JSONObject a = arr.optJSONObject(i);
                                    box.addView(tv(a.optString("timeStr", "") + " [" + a.optString("action", "") + "] "
                                            + a.optString("actor", "") + " (" + a.optString("source", "") + ")", 11, C_ACCENT, true));
                                    TextView dt = tv(a.optString("detail", ""), 11, C_TEXT, false);
                                    dt.setPadding(0, 0, 0, dp(6));
                                    box.addView(dt);
                                }
                            }
                            sv.addView(box);
                            new AlertDialog.Builder(ClientMainActivity.this)
                                    .setTitle("近期稽核紀錄（最新 120 筆）")
                                    .setView(sv)
                                    .setPositiveButton("關閉", null)
                                    .show();
                        }
                    });
                } catch (Exception e) { handleActionError(e, "載入稽核紀錄失敗"); }
            }
        });
    }

    private void buildAdminSystemSettingsCard(LinearLayout body) {
        LinearLayout c = card();
        c.addView(tv("商品目錄、折扣碼與收據設定（管理員）", 15, C_TEXT, true));

        final Switch swStub = styledSwitch("雙聯出單（收執聯＋存根聯）", infoJson.optBoolean("stub", false));
        c.addView(swStub);

        final Switch swWm = styledSwitch("測試浮水印", infoJson.optBoolean("testWatermark", false));
        c.addView(swWm);

        c.addView(fieldLabel("單號前綴"));
        final EditText etPrefix = inputField("S27", infoJson.optString("prefix", "S27"), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        c.addView(etPrefix);

        c.addView(fieldLabel("NB55 本機收銀台名稱"));
        final EditText etNb55Term = inputField("NB55-主機", infoJson.optString("nb55Terminal", "NB55-主機"), InputType.TYPE_CLASS_TEXT);
        c.addView(etNb55Term);

        c.addView(fieldLabel("收據頁尾"));
        final EditText etFooter = inputField("收據頁尾文字", infoJson.optString("footer", ""), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etFooter.setMinLines(2);
        etFooter.setMaxLines(Integer.MAX_VALUE);
        etFooter.setVerticalScrollBarEnabled(false);
        c.addView(etFooter);

        c.addView(fieldLabel("班別清單（每行一個）"));
        final EditText etShifts = inputField("班A\n班B\n班C", infoJson.optString("shiftsRaw", ""), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etShifts.setMinLines(2);
        etShifts.setMaxLines(Integer.MAX_VALUE);
        etShifts.setVerticalScrollBarEnabled(false);
        c.addView(etShifts);

        c.addView(fieldLabel("折扣碼規則（折扣碼,折抵值[,說明[,上限]]）"));
        final EditText etCoupons = inputField("SITCON42,42,大會折抵", infoJson.optString("couponsRaw", ""), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etCoupons.setMinLines(3);
        etCoupons.setMaxLines(Integer.MAX_VALUE);
        etCoupons.setVerticalScrollBarEnabled(false);
        c.addView(etCoupons);

        LinearLayout catHd = hRow();
        catHd.setPadding(0, dp(10), 0, dp(4));
        catHd.addView(tv("商品目錄與庫存（[分類] + 品名,單價,庫存,限領,SKU）", 12, C_MUTED, true), lpWeight(1));
        final EditText etCatalog = inputField("[服飾]\n品名,單價[,庫存[,限領[,SKU]]]", infoJson.optString("catalogRaw", ""), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etCatalog.setMinLines(5);
        etCatalog.setMaxLines(Integer.MAX_VALUE);
        etCatalog.setVerticalScrollBarEnabled(false);
        etCatalog.setTextSize(12);
        Button btnCatVisual = smallBtn("表格化新增／編輯", C_ACCENT_SOFT, C_ACCENT);
        LinearLayout.LayoutParams catBtnLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        catBtnLp.leftMargin = dp(8);
        btnCatVisual.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showVisualCatalogEditor(etCatalog); }
        });
        catHd.addView(btnCatVisual, catBtnLp);
        c.addView(catHd);
        c.addView(etCatalog);

        c.addView(fieldLabel("授權工作人員工號清單（每行一個工號，留空不限制）"));
        final EditText etStaff = inputField("例如：\nS01\nS02", infoJson.optString("staffRaw", ""), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etStaff.setMinLines(3);
        etStaff.setMaxLines(Integer.MAX_VALUE);
        etStaff.setVerticalScrollBarEnabled(false);
        etStaff.setTextSize(12);
        c.addView(etStaff);

        Button btnSaveAll = primaryBtn("儲存全部主機設定");
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(12);
        btnSaveAll.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                toast("儲存設定中…");
                netExec.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            JSONObject payload = new JSONObject()
                                    .put("prefix", etPrefix.getText().toString().trim())
                                    .put("nb55Terminal", etNb55Term.getText().toString().trim())
                                    .put("footer", etFooter.getText().toString())
                                    .put("shiftsRaw", etShifts.getText().toString())
                                    .put("coupons", etCoupons.getText().toString())
                                    .put("catalog", etCatalog.getText().toString())
                                    .put("staffRaw", etStaff.getText().toString())
                                    .put("stub", swStub.isChecked())
                                    .put("testWatermark", swWm.isChecked());
                            final JSONObject res = api.saveSettings(payload);
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (!res.optBoolean("ok", false)) { toast(res.optString("error", "儲存失敗")); return; }
                                    if (res.has("info")) applyInfo(res.optJSONObject("info"));
                                    toast(res.optString("message", "已儲存全部設定"));
                                    renderMainScreen();
                                }
                            });
                        } catch (Exception e) { handleActionError(e, "儲存設定失敗"); }
                    }
                });
            }
        });
        c.addView(btnSaveAll, slp);
        body.addView(c);
    }

    private void showVisualCatalogEditor(final EditText targetCatalogEdit) {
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
                    LinearLayout rowCard = card();
                    LinearLayout hd = hRow();
                    hd.addView(tv("[" + (r[0].isEmpty() ? "紀念品" : r[0]) + "] " + r[1] + " ($" + r[2] + ")", 13, C_TEXT, true), lpWeight(1));
                    Button bEdit = smallBtn("編輯", C_ACCENT_SOFT, C_ACCENT);
                    LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    elp.leftMargin = dp(8);
                    bEdit.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) { showSingleCatalogRowDialog(r, rebuild[0]); }
                    });
                    Button bDel = smallBtn("刪除", 0xFFFEE2E2, C_RED);
                    LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    dlp.leftMargin = dp(4);
                    bDel.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) { rows.remove(idx); rebuild[0].run(); }
                    });
                    hd.addView(bEdit, elp);
                    hd.addView(bDel, dlp);
                    rowCard.addView(hd);
                    rowCard.addView(tv("庫存：" + (r[3].isEmpty() ? "不限" : r[3]) + " · 限領：" + (r[4].isEmpty() ? "不限" : r[4]) + (r[5].isEmpty() ? "" : (" · SKU:" + r[5])), 11, C_MUTED, false));
                    listBox.addView(rowCard);
                }
                Button bAdd = primaryBtn("＋ 新增一筆商品");
                bAdd.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        String lastCat = rows.isEmpty() ? "服飾" : rows.get(rows.size() - 1)[0];
                        final String[] nr = new String[]{lastCat, "", "100", "", "", ""};
                        showSingleCatalogRowDialog(nr, new Runnable() {
                            @Override public void run() {
                                if (!nr[1].trim().isEmpty()) rows.add(nr);
                                rebuild[0].run();
                            }
                        });
                    }
                });
                listBox.addView(bAdd);
            }
        };
        rebuild[0].run();

        new AlertDialog.Builder(this)
                .setTitle("商品目錄表格編輯器")
                .setView(sv)
                .setPositiveButton("套用到目錄（記得按儲存）", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        LinkedHashMap<String, List<String>> groups = new LinkedHashMap<String, List<String>>();
                        for (String[] r : rows) {
                            String name = r[1] == null ? "" : r[1].trim().replace(",", " ");
                            if (name.isEmpty()) continue;
                            String cat = r[0] == null ? "" : r[0].trim().replace("[", "").replace("]", "");
                            if (cat.isEmpty()) cat = "紀念品";
                            int priceNum = Math.max(0, parseInt(r[2], 0));
                            String stock = r[3] == null ? "" : r[3].trim();
                            String perBadge = r[4] == null ? "" : r[4].trim();
                            String sku = r[5] == null ? "" : r[5].trim().replace(",", "").toUpperCase(Locale.US);
                            StringBuilder ln = new StringBuilder();
                            ln.append(name).append(',').append(priceNum);
                            if (!sku.isEmpty()) {
                                ln.append(',').append(stock).append(',').append(perBadge).append(',').append(sku);
                            } else if (!perBadge.isEmpty()) {
                                ln.append(',').append(stock).append(',').append(perBadge);
                            } else if (!stock.isEmpty()) {
                                ln.append(',').append(stock);
                            }
                            List<String> list = groups.get(cat);
                            if (list == null) {
                                list = new ArrayList<String>();
                                groups.put(cat, list);
                            }
                            list.add(ln.toString());
                        }
                        StringBuilder sb = new StringBuilder();
                        for (Map.Entry<String, List<String>> entry : groups.entrySet()) {
                            if (sb.length() > 0) sb.append("\n\n");
                            sb.append('[').append(entry.getKey()).append(']');
                            for (String itemLine : entry.getValue()) {
                                sb.append('\n').append(itemLine);
                            }
                        }
                        targetCatalogEdit.setText(sb.toString());
                        toast("已更新目錄文字，請按「儲存全部主機設定」生效");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showSingleCatalogRowDialog(final String[] row, final Runnable onDone) {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(10), dp(18), dp(12));
        sv.addView(box);
        final EditText eCat = inputField("分類（例：服飾）", row[0], InputType.TYPE_CLASS_TEXT);
        final EditText eName = inputField("品名", row[1], InputType.TYPE_CLASS_TEXT);
        final EditText ePrice = inputField("單價", row[2], InputType.TYPE_CLASS_NUMBER);
        final EditText eStock = inputField("庫存上限（留空不限）", row[3], InputType.TYPE_CLASS_NUMBER);
        final EditText eLimit = inputField("每人限領（留空不限）", row[4], InputType.TYPE_CLASS_NUMBER);
        final EditText eSku = inputField("SKU（選填）", row[5], InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        box.addView(fieldLabel("分類")); box.addView(eCat);
        box.addView(fieldLabel("品名")); box.addView(eName);
        box.addView(fieldLabel("單價")); box.addView(ePrice);
        box.addView(fieldLabel("庫存上限")); box.addView(eStock);
        box.addView(fieldLabel("每人限領")); box.addView(eLimit);
        box.addView(fieldLabel("SKU")); box.addView(eSku);
        new AlertDialog.Builder(this)
                .setTitle(row[1].isEmpty() ? "新增商品" : ("編輯：" + row[1]))
                .setView(sv)
                .setPositiveButton("確定", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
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
                .show();
    }

    private void showRestockDialog() {
        final List<JSONObject> limited = new ArrayList<JSONObject>();
        final List<String> names = new ArrayList<String>();
        JSONArray cats = infoJson != null ? infoJson.optJSONArray("catalog") : null;
        if (cats != null) {
            for (int i = 0; i < cats.length(); i++) {
                JSONArray items = cats.optJSONObject(i).optJSONArray("items");
                if (items == null) continue;
                for (int j = 0; j < items.length(); j++) {
                    JSONObject it = items.optJSONObject(j);
                    if (it.optInt("stockLimit", -1) >= 0) {
                        limited.add(it);
                        names.add(it.optString("name", "") + "（剩 " + it.optInt("remaining", 0) + " / 上限 " + it.optInt("stockLimit", 0) + "）");
                    }
                }
            }
        }
        if (limited.isEmpty()) { toast("目前沒有設定限量庫存的商品"); return; }
        new AlertDialog.Builder(this)
                .setTitle("選擇要補貨的商品")
                .setItems(names.toArray(new String[0]), new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        final JSONObject it = limited.get(which);
                        final EditText etDelta = inputField("輸入增減數量（例如 10 或 -5）", "10", InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED);
                        new AlertDialog.Builder(ClientMainActivity.this)
                                .setTitle("調整庫存：" + it.optString("name", ""))
                                .setView(etDelta)
                                .setPositiveButton("更新", new DialogInterface.OnClickListener() {
                                    @Override public void onClick(DialogInterface d2, int w2) {
                                        final int delta = parseInt(etDelta.getText().toString(), 0);
                                        if (delta == 0) return;
                                        netExec.execute(new Runnable() {
                                            @Override public void run() {
                                                try {
                                                    final JSONObject r = api.restockItem(it.optString("cat", ""), it.optString("name", ""), delta);
                                                    ui.post(new Runnable() {
                                                        @Override public void run() {
                                                            if (r.optBoolean("ok", false)) {
                                                                if (r.has("info")) applyInfo(r.optJSONObject("info"));
                                                                toast(r.optString("message", "已更新庫存"));
                                                                renderMainScreen();
                                                            } else toast(r.optString("error", "補貨失敗"));
                                                        }
                                                    });
                                                } catch (final Exception e) {
                                                    handleActionError(e, "補貨失敗");
                                                }
                                            }
                                        });
                                    }
                                })
                                .setNegativeButton("取消", null)
                                .show();
                    }
                })
                .show();
    }

    private void performLogout() {
        sessionGen.incrementAndGet();
        stopBackgroundLoops();
        netExec.execute(new Runnable() {
            @Override public void run() {
                try { api.logout(); } catch (Exception ignored) {}
                api.clearCookies();
                ui.post(new Runnable() {
                    @Override public void run() {
                        authenticated = false;
                        if (b1BleNfc != null) b1BleNfc.stopPollingBadge();
                        infoJson = null;
                        ordersJson = null;
                        reportJson = null;
                        clearCart();
                        updateKeepScreenOn();
                        renderConnectScreen();
                        startDiscovery();
                        toast("已登出");
                    }
                });
            }
        });
    }

    // ---------- UI Helpers ----------

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private String money(int v) {
        return (v < 0 ? "-$" : "$") + nf.format(Math.abs(v));
    }

    private int parseInt(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }

    private List<String> jsonStringList(JSONArray arr, String fallback) {
        List<String> out = new ArrayList<String>();
        if (arr != null) for (int i = 0; i < arr.length(); i++) out.add(arr.optString(i));
        if (out.isEmpty() && fallback != null && !fallback.isEmpty()) out.add(fallback);
        return out;
    }

    private boolean isUiDead() {
        return isFinishing() || isDestroyed();
    }

    private void toast(String msg) {
        if (isUiDead()) return;
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private TextView tv(String text, float spSize, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(spSize);
        t.setTextColor(color);
        if (bold) t.setTypeface(null, Typeface.BOLD);
        return t;
    }

    private TextView fieldLabel(String text) {
        TextView t = tv(text, 12, C_MUTED, true);
        t.setPadding(0, dp(10), 0, dp(4));
        return t;
    }

    private EditText inputField(String hint, String value, int inputType) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value);
        e.setInputType(inputType);
        e.setTextSize(14);
        e.setPadding(dp(12), dp(10), dp(12), dp(10));
        e.setBackground(roundBg(C_BG, 10, C_BORDER));
        return e;
    }

    private Button primaryBtn(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(15);
        b.setTypeface(null, Typeface.BOLD);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        b.setBackground(roundBg(C_ACCENT, 12, 0));
        b.setPadding(dp(16), dp(12), dp(16), dp(12));
        return b;
    }

    private Button smallBtn(String text, int bg, int fg) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(fg);
        b.setTextSize(12);
        b.setTypeface(null, Typeface.BOLD);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        b.setMinimumHeight(0);
        b.setMinHeight(0);
        b.setMinimumWidth(0);
        b.setMinWidth(0);
        b.setBackground(roundBg(bg, 10, 0));
        b.setPadding(dp(12), dp(7), dp(12), dp(7));
        return b;
    }

    private Switch styledSwitch(String text, boolean checked) {
        Switch sw = new Switch(this);
        sw.setText(text);
        sw.setTextColor(C_TEXT);
        sw.setTextSize(14);
        sw.setChecked(checked);
        sw.setPadding(0, dp(8), 0, dp(8));
        int[][] states = new int[][]{
                new int[]{android.R.attr.state_checked},
                new int[]{}
        };
        sw.setThumbTintList(new ColorStateList(states, new int[]{C_ACCENT, 0xFFF3F4F6}));
        sw.setTrackTintList(new ColorStateList(states, new int[]{0xFFA7D39C, 0xFFD1D5DB}));
        return sw;
    }

    private LinearLayout card() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackground(roundBg(C_CARD, 14, C_BORDER));
        l.setPadding(dp(14), dp(14), dp(14), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        l.setLayoutParams(lp);
        return l;
    }

    private LinearLayout hRow() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        l.setBaselineAligned(false);
        return l;
    }

    private LinearLayout.LayoutParams lpWeight(float w) {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(C_BORDER);
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        return v;
    }

    private GradientDrawable roundBg(int fill, int radiusDp, int strokeColor) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fill);
        gd.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) gd.setStroke(dp(1), strokeColor);
        return gd;
    }
}
