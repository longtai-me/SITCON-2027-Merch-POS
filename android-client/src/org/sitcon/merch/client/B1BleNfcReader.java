package org.sitcon.merch.client;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;

import org.sitcon.merch.b1.B1Protocol;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reads 7-byte ISO 14443-A (NTAG213/215/216) attendee badge UIDs via NIIMBOT B1's built-in NFC coil.
 * Two sources: BLE (default), or — when the same B1 is this device's local SPP receipt printer — the printer's own
 * SPP link ({@link #setSppSource}). B1's radio refuses classic connections while BLE is connected, so with a local B1
 * printer one SPP link both prints and reads badges and BLE stays off.
 * Supports continuous auto-listen while on Checkout, automatic reconnect, and audio beep feedback.
 */
public final class B1BleNfcReader {
    public static final UUID SERVICE_UUID = UUID.fromString(B1Protocol.BLE_SERVICE_UUID);
    private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final byte[] POLL_PACKET = B1Protocol.nfcPollFrame();
    private static final long POLL_INTERVAL_MS = 420L;
    private static final long CONNECT_TIMEOUT_MS = 10000L;
    private static final long AUTO_RECONNECT_BACKOFF_MS = 8000L;
    private static final long SCAN_UI_THROTTLE_MS = 600L;

    public static final class DiscoveredB1 {
        public final String address;
        public final String name;
        public final int rssi;
        public DiscoveredB1(String address, String name, int rssi) {
            this.address = address;
            this.name = name;
            this.rssi = rssi;
        }
    }

    public interface Listener {
        void onB1StateChanged();
        void onB1UidScanned(String uidHex14, String deviceName);
        void onB1Message(String msg, boolean isError);
    }

    private final Context ctx;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Listener listener;

    private volatile BluetoothGatt gatt;
    private volatile BluetoothGattCharacteristic txRxChar;
    private BluetoothLeScanner scanner;
    private volatile boolean scanningDevices = false;
    private volatile boolean pollingBadge = false;
    private volatile boolean connecting = false;
    private volatile boolean autoListenEnabled = true;
    private volatile boolean shouldListenNow = false;
    /** 名牌感應事件判斷（共用 B1Protocol：會眾名牌感應到即帶入，非會眾卡只提示一次）。 */
    private final B1Protocol.BadgeDebouncer debouncer = new B1Protocol.BadgeDebouncer();
    private volatile String connectedAddr = "";
    private volatile String connectedName = "";
    private long lastAutoConnectAttemptMs = 0L;
    private long lastScanUiNotifyMs = 0L;
    private boolean scanUiNotifyPending = false;
    private ToneGenerator activeTone;

    private final B1Protocol.FrameParser rxParser = new B1Protocol.FrameParser();

    /** 由本機 SPP 出單連線代為讀卡（單一連線）。 */
    public interface SppBadgeLink {
        boolean isLinkUp();
        /** 讀一次卡號；null = 無回覆。連不上時拋例外。於背景執行緒呼叫。 */
        B1Protocol.NfcReading pollBadge() throws Exception;
    }

    private volatile SppBadgeLink sppLink;
    private volatile String sppName = "";
    private final AtomicBoolean sppInFlight = new AtomicBoolean(false);
    private volatile long sppRetryAfterMs = 0L;
    private volatile int sppFailCount = 0;
    private static final long SPP_RETRY_BACKOFF_MS = 4000L;
    private static final long SPP_RETRY_MAX_MS = 15000L;
    private final ExecutorService sppExec = Executors.newSingleThreadExecutor();

    private final Map<String, DiscoveredB1> discoveredMap = new LinkedHashMap<String, DiscoveredB1>();

    private final Runnable pollTick = new Runnable() {
        @Override public void run() {
            if (!pollingBadge) return;
            sendPollOnce();
            ui.postDelayed(this, POLL_INTERVAL_MS);
        }
    };

    private final Runnable stopScanTimeout = new Runnable() {
        @Override public void run() {
            stopDiscovery();
        }
    };

    private final Runnable connectTimeoutTick = new Runnable() {
        @Override public void run() {
            if (connecting) {
                closeInternal();
                if (listener != null) listener.onB1Message("連線 B1 逾時，請確認 B1 已開機且在附近", true);
                notifyState();
            }
        }
    };

    private final Runnable scanUiNotifyTick = new Runnable() {
        @Override public void run() {
            scanUiNotifyPending = false;
            lastScanUiNotifyMs = System.currentTimeMillis();
            notifyState();
        }
    };

    private final ScanCallback scanCb = new ScanCallback() {
        @Override public void onScanResult(int callbackType, ScanResult result) {
            if (result == null || result.getDevice() == null) return;
            BluetoothDevice d = result.getDevice();
            String addr = d.getAddress();
            if (addr == null || addr.isEmpty()) return;
            String name = null;
            if (result.getScanRecord() != null) name = result.getScanRecord().getDeviceName();
            if (name == null || name.isEmpty()) {
                try { name = d.getName(); } catch (SecurityException ignored) {}
            }
            if (name == null || name.isEmpty()) name = "NIIMBOT B1";
            boolean hasService = false;
            if (result.getScanRecord() != null && result.getScanRecord().getServiceUuids() != null) {
                for (ParcelUuid pu : result.getScanRecord().getServiceUuids()) {
                    if (pu != null && SERVICE_UUID.equals(pu.getUuid())) {
                        hasService = true;
                        break;
                    }
                }
            }
            if (!hasService && !name.toUpperCase(Locale.US).startsWith("B1")) return;
            final DiscoveredB1 item = new DiscoveredB1(addr, name, result.getRssi());
            ui.post(new Runnable() {
                @Override public void run() {
                    boolean isNew = !discoveredMap.containsKey(item.address);
                    discoveredMap.put(item.address, item);
                    long now = System.currentTimeMillis();
                    if (isNew || now - lastScanUiNotifyMs >= SCAN_UI_THROTTLE_MS) {
                        ui.removeCallbacks(scanUiNotifyTick);
                        scanUiNotifyPending = false;
                        lastScanUiNotifyMs = now;
                        notifyState();
                    } else if (!scanUiNotifyPending) {
                        scanUiNotifyPending = true;
                        ui.postDelayed(scanUiNotifyTick, SCAN_UI_THROTTLE_MS);
                    }
                }
            });
        }

        @Override public void onScanFailed(final int errorCode) {
            ui.post(new Runnable() {
                @Override public void run() {
                    scanningDevices = false;
                    ui.removeCallbacks(stopScanTimeout);
                    if (listener != null) listener.onB1Message("BLE 掃描失敗（錯誤碼 " + errorCode + "），請確認藍牙與定位服務已開啟", true);
                    notifyState();
                }
            });
        }
    };

    private final BluetoothGattCallback gattCb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(final BluetoothGatt g, final int status, final int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (g != gatt) {
                            try { g.disconnect(); } catch (Exception ignored) {}
                            try { g.close(); } catch (Exception ignored) {}
                            return;
                        }
                        try {
                            if (!g.discoverServices()) {
                                closeInternal();
                                if (listener != null) listener.onB1Message("探索 B1 BLE 服務失敗", true);
                            }
                        } catch (SecurityException e) {
                            closeInternal();
                            if (listener != null) listener.onB1Message("缺少藍牙權限", true);
                        }
                        notifyState();
                    }
                });
            } else {
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (g != gatt) {
                            try { g.close(); } catch (Exception ignored) {}
                            return;
                        }
                        closeInternal();
                        notifyState();
                    }
                });
            }
        }

        @Override public void onServicesDiscovered(final BluetoothGatt g, final int status) {
            ui.post(new Runnable() {
                @Override public void run() {
                    if (g != gatt) return;
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        closeInternal();
                        if (listener != null) listener.onB1Message("探索 B1 BLE 服務失敗（狀態 " + status + "）", true);
                        notifyState();
                        return;
                    }
                    BluetoothGattService svc = g.getService(SERVICE_UUID);
                    if (svc == null) {
                        if (listener != null) listener.onB1Message("此藍牙裝置不是 NIIMBOT B1", true);
                        closeInternal();
                        notifyState();
                        return;
                    }
                    BluetoothGattCharacteristic found = null;
                    for (BluetoothGattCharacteristic ch : svc.getCharacteristics()) {
                        int props = ch.getProperties();
                        boolean canNotify = (props & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0;
                        boolean canWrite = (props & (BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE | BluetoothGattCharacteristic.PROPERTY_WRITE)) != 0;
                        if (canNotify && canWrite) {
                            found = ch;
                            break;
                        }
                    }
                    if (found == null) {
                        if (listener != null) listener.onB1Message("找不到 B1 通訊特徵值", true);
                        closeInternal();
                        notifyState();
                        return;
                    }
                    ui.removeCallbacks(connectTimeoutTick);
                    connecting = false;
                    txRxChar = found;
                    boolean wroteDesc = false;
                    try {
                        g.setCharacteristicNotification(found, true);
                        BluetoothGattDescriptor cccd = found.getDescriptor(CCCD_UUID);
                        if (cccd != null) {
                            if (Build.VERSION.SDK_INT >= 33) {
                                wroteDesc = (g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS);
                            } else {
                                wroteDesc = writeDescriptorLegacy(g, cccd);
                            }
                        }
                    } catch (SecurityException ignored) {}
                    notifyState();
                    if (!wroteDesc) {
                        ui.postDelayed(new Runnable() {
                            @Override public void run() {
                                if (g == gatt) syncPollingState();
                            }
                        }, 180);
                    } else {
                        ui.postDelayed(new Runnable() {
                            @Override public void run() {
                                if (g == gatt && !pollingBadge) syncPollingState();
                            }
                        }, 600);
                    }
                }
            });
        }

        @Override public void onDescriptorWrite(final BluetoothGatt g, BluetoothGattDescriptor descriptor, int status) {
            ui.post(new Runnable() {
                @Override public void run() {
                    if (g != gatt) return;
                    syncPollingState();
                }
            });
        }

        @SuppressWarnings("deprecation")
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
            if (Build.VERSION.SDK_INT < 33) {
                byte[] val = ch.getValue();
                if (val != null && val.length > 0) handleRxBytes(Arrays.copyOf(val, val.length));
            }
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value) {
            if (value != null && value.length > 0) handleRxBytes(Arrays.copyOf(value, value.length));
        }
    };

    public B1BleNfcReader(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
    }

    @SuppressWarnings("deprecation")
    private boolean writeDescriptorLegacy(BluetoothGatt g, BluetoothGattDescriptor d) {
        try {
            d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            return g.writeDescriptor(d);
        } catch (SecurityException ignored) {
            return false;
        }
    }

    private BluetoothAdapter adapter() {
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        return bm != null ? bm.getAdapter() : null;
    }

    public boolean isConnected() {
        SppBadgeLink link = sppLink;
        if (link != null) return link.isLinkUp();
        return gatt != null && txRxChar != null && !connectedAddr.isEmpty();
    }

    public boolean isConnecting() {
        if (sppLink != null) return sppInFlight.get() && !sppLink.isLinkUp();
        return connecting;
    }

    public boolean isPolling() {
        return pollingBadge && isConnected();
    }

    public boolean isAutoListenEnabled() {
        return autoListenEnabled;
    }

    public void setAutoListenEnabled(boolean enabled) {
        autoListenEnabled = enabled;
        syncPollingState();
        notifyState();
    }

    public void updateListenContext(boolean active, boolean currentBadgeEmpty) {
        shouldListenNow = active && currentBadgeEmpty;
        syncPollingState();
    }

    public void clearLiftOffHold() {
        debouncer.clear();
    }

    public boolean isScanningDevices() {
        return scanningDevices;
    }

    public String getConnectedName() {
        if (sppLink != null) return sppName.isEmpty() ? "B1" : sppName;
        return connectedName;
    }

    public String getConnectedAddr() {
        return connectedAddr;
    }

    public List<DiscoveredB1> getDiscovered() {
        List<DiscoveredB1> out = new ArrayList<DiscoveredB1>(discoveredMap.values());
        Collections.sort(out, new Comparator<DiscoveredB1>() {
            @Override public int compare(DiscoveredB1 a, DiscoveredB1 b) {
                return Integer.compare(b.rssi, a.rssi);
            }
        });
        return out;
    }

    public void startDiscovery() {
        BluetoothAdapter ad = adapter();
        if (ad == null || !ad.isEnabled()) {
            if (listener != null) listener.onB1Message("請先開啟藍牙", true);
            return;
        }
        BluetoothLeScanner sc = ad.getBluetoothLeScanner();
        if (sc == null) {
            if (listener != null) listener.onB1Message("此裝置不支援 BLE 掃描", true);
            return;
        }
        stopDiscovery();
        discoveredMap.clear();
        scanner = sc;
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();
        try {
            sc.startScan(null, settings, scanCb);
            scanningDevices = true;
            ui.removeCallbacks(stopScanTimeout);
            ui.postDelayed(stopScanTimeout, 12000);
            notifyState();
        } catch (SecurityException e) {
            if (listener != null) listener.onB1Message("請允許「鄰近裝置／藍牙掃描」權限", true);
        }
    }

    public void stopDiscovery() {
        ui.removeCallbacks(stopScanTimeout);
        if (scanningDevices && scanner != null) {
            try { scanner.stopScan(scanCb); } catch (Exception ignored) {}
        }
        scanningDevices = false;
        notifyState();
    }

    public void connect(String address, String name) {
        connectInternal(address, name, false);
    }

    public void autoConnectWithBackoff(String address, String name) {
        connectInternal(address, name, true);
    }

    private void connectInternal(String address, String name, boolean isAuto) {
        if (address == null || address.isEmpty()) return;
        if (sppLink != null) { syncPollingState(); return; }
        stopDiscovery();
        if (address.equalsIgnoreCase(connectedAddr) && (isConnected() || connecting)) {
            syncPollingState();
            return;
        }
        long now = System.currentTimeMillis();
        if (isAuto && (now - lastAutoConnectAttemptMs < AUTO_RECONNECT_BACKOFF_MS)) {
            return;
        }
        lastAutoConnectAttemptMs = now;
        BluetoothAdapter ad = adapter();
        if (ad == null || !ad.isEnabled()) return;
        closeInternal();
        try {
            BluetoothDevice dev = ad.getRemoteDevice(address);
            connectedAddr = address;
            connectedName = (name != null && !name.isEmpty()) ? name : "NIIMBOT B1";
            connecting = true;
            gatt = dev.connectGatt(ctx, false, gattCb, BluetoothDevice.TRANSPORT_LE);
            if (gatt == null) {
                closeInternal();
            } else {
                ui.removeCallbacks(connectTimeoutTick);
                ui.postDelayed(connectTimeoutTick, CONNECT_TIMEOUT_MS);
            }
            notifyState();
        } catch (Exception e) {
            closeInternal();
            if (!isAuto && listener != null) listener.onB1Message("連線 B1 失敗：" + e.getMessage(), true);
            notifyState();
        }
    }

    private void syncPollingState() {
        boolean wantPoll = (sppLink != null || isConnected()) && autoListenEnabled && shouldListenNow;
        if (wantPoll && !pollingBadge) {
            rxParser.reset();
            pollingBadge = true;
            notifyState();
            ui.removeCallbacks(pollTick);
            ui.post(pollTick);
        } else if (!wantPoll && pollingBadge) {
            ui.removeCallbacks(pollTick);
            pollingBadge = false;
            notifyState();
        }
    }

    public void stopPollingBadge() {
        ui.removeCallbacks(pollTick);
        if (pollingBadge) {
            pollingBadge = false;
            notifyState();
        }
    }

    public void disconnect() {
        stopDiscovery();
        closeInternal();
        notifyState();
    }

    public void close() {
        sppLink = null;
        sppExec.shutdownNow();
        disconnect();
        releaseTone();
        ui.removeCallbacksAndMessages(null);
    }

    private void closeInternal() {
        ui.removeCallbacks(pollTick);
        ui.removeCallbacks(connectTimeoutTick);
        pollingBadge = false;
        connecting = false;
        txRxChar = null;
        rxParser.reset();
        BluetoothGatt g = gatt;
        gatt = null;
        connectedAddr = "";
        connectedName = "";
        if (g != null) {
            try { g.disconnect(); } catch (Exception ignored) {}
            try { g.close(); } catch (Exception ignored) {}
        }
    }

    private void releaseTone() {
        ToneGenerator tg = activeTone;
        activeTone = null;
        if (tg != null) {
            try { tg.release(); } catch (Exception ignored) {}
        }
    }

    private void playBeep() {
        try {
            releaseTone();
            final ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85);
            activeTone = tg;
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 95);
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    if (activeTone == tg) activeTone = null;
                    try { tg.release(); } catch (Exception ignored) {}
                }
            }, 220);
        } catch (Exception ignored) {}
    }

    /**
     * 切換讀卡來源：link 非 null 時改走本機 SPP 出單連線並關閉 BLE；null 時回到 BLE。可重複呼叫。
     */
    public void setSppSource(SppBadgeLink link, String name) {
        boolean wasSpp = sppLink != null;
        sppLink = link;
        sppName = name == null ? "" : name.trim();
        if (link != null && !wasSpp) {
            stopDiscovery();
            closeInternal();
            sppRetryAfterMs = 0L;
            sppFailCount = 0;
            notifyState();
        } else if (link == null && wasSpp) {
            ui.removeCallbacks(pollTick);
            pollingBadge = false;
            sppFailCount = 0;
            notifyState();
        }
        syncPollingState();
    }

    public boolean isSppMode() {
        return sppLink != null;
    }

    private void sendPollSpp(final SppBadgeLink link) {
        if (System.currentTimeMillis() < sppRetryAfterMs) return;
        if (!sppInFlight.compareAndSet(false, true)) return;
        final boolean wasUp = link.isLinkUp();
        if (!wasUp) notifyState();
        sppExec.execute(new Runnable() {
            @Override public void run() {
                B1Protocol.NfcReading r = null;
                boolean failed = false;
                try {
                    r = link.pollBadge();
                    sppFailCount = 0;
                } catch (Exception e) {
                    failed = true;
                    sppFailCount = Math.min(4, sppFailCount + 1);
                    long delay = Math.min(SPP_RETRY_MAX_MS, SPP_RETRY_BACKOFF_MS << (sppFailCount - 1));
                    sppRetryAfterMs = System.currentTimeMillis() + delay;
                } finally {
                    sppInFlight.set(false);
                }
                final B1Protocol.NfcReading fr = r;
                final boolean ff = failed;
                final boolean nowUp = link.isLinkUp();
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (sppLink != link) return;
                        if (fr != null && pollingBadge) handleReading(fr, sppName.isEmpty() ? "B1" : sppName);
                        if (ff || wasUp != nowUp) notifyState();
                    }
                });
            }
        });
    }

    @SuppressWarnings("deprecation")
    private void sendPollOnce() {
        SppBadgeLink link = sppLink;
        if (link != null) {
            sendPollSpp(link);
            return;
        }
        BluetoothGatt g = gatt;
        BluetoothGattCharacteristic ch = txRxChar;
        if (g == null || ch == null) {
            stopPollingBadge();
            return;
        }
        int writeType = ((ch.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
                ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(ch, POLL_PACKET, writeType);
            } else {
                ch.setWriteType(writeType);
                ch.setValue(POLL_PACKET);
                g.writeCharacteristic(ch);
            }
        } catch (SecurityException e) {
            stopPollingBadge();
        }
    }

    private void handleRxBytes(final byte[] chunk) {
        ui.post(new Runnable() {
            @Override public void run() {
                if (!pollingBadge) return;
                for (B1Protocol.Frame f : rxParser.feed(chunk)) {
                    if (handleFrame(f)) return;
                }
            }
        });
    }

    /** @return true 表示已讀到名牌並停止輪詢，同批次後續封包丟棄。 */
    private boolean handleFrame(B1Protocol.Frame f) {
        B1Protocol.NfcReading r = B1Protocol.parseNfcReply(f);
        if (r == null) return false;
        return handleReading(r, !connectedName.isEmpty() ? connectedName : "B1");
    }

    /** BLE 與 SPP 共用的讀卡結果處理（於 UI 執行緒）。@return true 表示已帶入名牌並停止輪詢。 */
    private boolean handleReading(B1Protocol.NfcReading r, String devName) {
        int evt = debouncer.onReading(r);
        if (evt == B1Protocol.BadgeDebouncer.EVT_BADGE) {
            playBeep();
            shouldListenNow = false;
            stopPollingBadge();
            rxParser.reset();
            if (listener != null) listener.onB1UidScanned(r.uidHex, devName);
            return true;
        }
        if (evt == B1Protocol.BadgeDebouncer.EVT_WRONG_CARD && listener != null) {
            listener.onB1Message("偵測到 " + r.uidLen + "-byte 卡片，請改刷 SITCON 7-byte 會眾名牌", true);
        }
        return false;
    }

    private void notifyState() {
        if (listener != null) listener.onB1StateChanged();
    }
}
