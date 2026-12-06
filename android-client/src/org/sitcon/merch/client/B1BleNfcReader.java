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

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Reads 7-byte ISO 14443-A (NTAG213/215/216) attendee badge UIDs via NIIMBOT B1's built-in NFC coil over BLE.
 * Supports continuous auto-listen while on Checkout, automatic reconnect, lift-off debounce, and audio beep feedback.
 */
public final class B1BleNfcReader {
    public static final UUID SERVICE_UUID = UUID.fromString("e7810a71-73ae-499d-8c15-faa9aef0c3f2");
    private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final byte[] POLL_PACKET = new byte[]{
            0x55, 0x55, 0x1A, 0x01, 0x55, 0x4E, (byte) 0xAA, (byte) 0xAA
    };
    private static final long POLL_INTERVAL_MS = 420L;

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

    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic txRxChar;
    private BluetoothLeScanner scanner;
    private boolean scanningDevices = false;
    private boolean pollingBadge = false;
    private boolean connecting = false;
    private boolean autoListenEnabled = true;
    private boolean shouldListenNow = false;
    private String holdUidUntilLiftOff = null;
    private String connectedAddr = "";
    private String connectedName = "";

    private final byte[] rxBuf = new byte[256];
    private int rxLen = 0;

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
                    discoveredMap.put(item.address, item);
                    notifyState();
                }
            });
        }
    };

    private final BluetoothGattCallback gattCb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(final BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (g != gatt) return;
                        connecting = false;
                        try {
                            g.discoverServices();
                        } catch (SecurityException e) {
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

        @Override public void onServicesDiscovered(final BluetoothGatt g, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) return;
            BluetoothGattService svc = g.getService(SERVICE_UUID);
            if (svc == null) {
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (listener != null) listener.onB1Message("此藍牙裝置不是 NIIMBOT B1", true);
                        closeInternal();
                        notifyState();
                    }
                });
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
            if (found == null) return;
            final BluetoothGattCharacteristic targetChar = found;
            txRxChar = targetChar;
            boolean wroteDesc = false;
            try {
                g.setCharacteristicNotification(targetChar, true);
                BluetoothGattDescriptor cccd = targetChar.getDescriptor(CCCD_UUID);
                if (cccd != null) {
                    if (Build.VERSION.SDK_INT >= 33) {
                        wroteDesc = (g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS);
                    } else {
                        wroteDesc = writeDescriptorLegacy(g, cccd);
                    }
                }
            } catch (SecurityException ignored) {}
            final boolean waitDesc = wroteDesc;
            ui.post(new Runnable() {
                @Override public void run() {
                    if (g != gatt) return;
                    txRxChar = targetChar;
                    notifyState();
                    if (!waitDesc) {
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
                if (val != null && val.length > 0) handleRxBytes(val);
            }
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value) {
            if (value != null && value.length > 0) handleRxBytes(value);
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
        return gatt != null && txRxChar != null && !connectedAddr.isEmpty();
    }

    public boolean isConnecting() {
        return connecting;
    }

    public boolean isPolling() {
        return pollingBadge;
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

    public void markBadgeConsumed(String uid) {
        if (uid != null && !uid.isEmpty()) {
            holdUidUntilLiftOff = uid.toUpperCase(Locale.US);
        }
    }

    public void clearLiftOffHold() {
        holdUidUntilLiftOff = null;
    }

    public boolean isScanningDevices() {
        return scanningDevices;
    }

    public String getConnectedName() {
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
        if (address == null || address.isEmpty()) return;
        stopDiscovery();
        if (address.equalsIgnoreCase(connectedAddr) && (isConnected() || connecting)) {
            syncPollingState();
            return;
        }
        BluetoothAdapter ad = adapter();
        if (ad == null || !ad.isEnabled()) return;
        closeInternal();
        try {
            BluetoothDevice dev = ad.getRemoteDevice(address);
            connectedAddr = address;
            connectedName = (name != null && !name.isEmpty()) ? name : "NIIMBOT B1";
            connecting = true;
            gatt = dev.connectGatt(ctx, false, gattCb, BluetoothDevice.TRANSPORT_LE);
            notifyState();
        } catch (Exception e) {
            closeInternal();
            if (listener != null) listener.onB1Message("連線 B1 失敗：" + e.getMessage(), true);
            notifyState();
        }
    }

    private void syncPollingState() {
        boolean wantPoll = isConnected() && autoListenEnabled && shouldListenNow;
        if (wantPoll && !pollingBadge) {
            rxLen = 0;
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
        disconnect();
        ui.removeCallbacksAndMessages(null);
    }

    private void closeInternal() {
        ui.removeCallbacks(pollTick);
        pollingBadge = false;
        connecting = false;
        txRxChar = null;
        rxLen = 0;
        BluetoothGatt g = gatt;
        gatt = null;
        connectedAddr = "";
        connectedName = "";
        if (g != null) {
            try { g.disconnect(); } catch (Exception ignored) {}
            try { g.close(); } catch (Exception ignored) {}
        }
    }

    private void playBeep() {
        try {
            final ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85);
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 95);
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    try { tg.release(); } catch (Exception ignored) {}
                }
            }, 220);
        } catch (Exception ignored) {}
    }

    @SuppressWarnings("deprecation")
    private void sendPollOnce() {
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
                if (rxLen + chunk.length > rxBuf.length) {
                    rxLen = 0;
                }
                if (chunk.length <= rxBuf.length) {
                    System.arraycopy(chunk, 0, rxBuf, rxLen, chunk.length);
                    rxLen += chunk.length;
                    parseRxBuffer();
                }
            }
        });
    }

    private void parseRxBuffer() {
        while (true) {
            int head = -1;
            for (int i = 0; i + 1 < rxLen; i++) {
                if (rxBuf[i] == 0x55 && rxBuf[i + 1] == 0x55) {
                    head = i;
                    break;
                }
            }
            if (head < 0) {
                if (rxLen > 1) {
                    rxBuf[0] = rxBuf[rxLen - 1];
                    rxLen = 1;
                }
                return;
            }
            if (head > 0) {
                System.arraycopy(rxBuf, head, rxBuf, 0, rxLen - head);
                rxLen -= head;
            }
            if (rxLen < 7) return;
            int cmd = rxBuf[2] & 0xFF;
            int dlen = rxBuf[3] & 0xFF;
            int total = 2 + 1 + 1 + dlen + 1 + 2;
            if (total > rxBuf.length) {
                System.arraycopy(rxBuf, 2, rxBuf, 0, rxLen - 2);
                rxLen -= 2;
                continue;
            }
            if (rxLen < total) return;
            if ((rxBuf[total - 2] & 0xFF) != 0xAA || (rxBuf[total - 1] & 0xFF) != 0xAA) {
                System.arraycopy(rxBuf, 2, rxBuf, 0, rxLen - 2);
                rxLen -= 2;
                continue;
            }
            int cs = cmd ^ dlen;
            for (int i = 0; i < dlen; i++) cs ^= (rxBuf[4 + i] & 0xFF);
            boolean csOk = (cs == (rxBuf[4 + dlen] & 0xFF));
            byte[] payload = new byte[dlen];
            System.arraycopy(rxBuf, 4, payload, 0, dlen);
            System.arraycopy(rxBuf, total, rxBuf, 0, rxLen - total);
            rxLen -= total;
            if (!csOk) continue;

            if (cmd == 0x1B && dlen >= 1) {
                int uidLen = payload[0] & 0xFF;
                if (uidLen == 0) {
                    holdUidUntilLiftOff = null;
                    continue;
                }
                if (uidLen == 7 && dlen >= 8) {
                    StringBuilder sb = new StringBuilder(14);
                    for (int i = 0; i < 7; i++) {
                        sb.append(String.format(Locale.US, "%02X", payload[1 + i] & 0xFF));
                    }
                    String hex = sb.toString();
                    if (hex.equals(holdUidUntilLiftOff)) continue;
                    holdUidUntilLiftOff = hex;
                    String devName = !connectedName.isEmpty() ? connectedName : "B1";
                    playBeep();
                    shouldListenNow = false;
                    stopPollingBadge();
                    if (listener != null) listener.onB1UidScanned(hex, devName);
                    return;
                } else if (uidLen != 7 && dlen >= 1 + uidLen) {
                    String key = "NON7_" + uidLen;
                    if (!key.equals(holdUidUntilLiftOff)) {
                        holdUidUntilLiftOff = key;
                        if (listener != null) {
                            listener.onB1Message("偵測到 " + uidLen + "-byte 卡片，請改刷 SITCON 7-byte 會眾名牌", true);
                        }
                    }
                }
            }
        }
    }

    private void notifyState() {
        if (listener != null) listener.onB1StateChanged();
    }
}
