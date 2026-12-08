package org.sitcon.merch;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;

import org.sitcon.merch.b1.B1Protocol;
import org.sitcon.merch.b1.EscPosRaster;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * 標準商業 58mm ESC/POS 經典藍牙（RFCOMM SPP）印表機驅動（純 Android SDK，無第三方依賴）。
 * 支援刷有 ESC/POS 韌體的 NIIMBOT B1，以及任何標準 58mm 經典藍牙 ESC/POS 出單機。
 */
@SuppressLint("MissingPermission")
public class EscPosBtPrinter {
    private static final String TAG = "EscPosBtPrinter";
    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    public static final int HEAD_DOTS = EscPosRaster.HEAD_DOTS;
    private static final int TX_CHUNK = 240;

    public interface StatusListener {
        void onStatus(String msg);
    }

    public static class PairedDevice {
        public final String name;
        public final String address;
        public PairedDevice(String name, String address) {
            this.name = (name == null || name.trim().length() == 0) ? address : name.trim();
            this.address = address;
        }
    }

    private final Context ctx;
    private static final long CONNECT_TIMEOUT_MS = 5000L;
    private static final java.util.concurrent.ScheduledExecutorService connectWatchdog =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(new java.util.concurrent.ThreadFactory() {
                @Override public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "BtConnectWatchdog");
                    t.setDaemon(true);
                    return t;
                }
            });
    private final Object ioLock = new Object();
    private final Object closeLock = new Object();
    private volatile BluetoothSocket socket;
    private volatile BluetoothSocket connectingSocket;
    private volatile InputStream in;
    private volatile OutputStream out;
    private volatile boolean connected;
    private volatile boolean printing;
    private volatile boolean pendingDisconnect;
    private volatile boolean disconnectRequested;
    private volatile String deviceName = "";
    private volatile String deviceAddr = "";
    /** 相容舊版 B1 receipt 韌體（c48e19dc）：不在末段送完當下發 ESC h 0（會搶在 state 2 倒退前把 118 清零），改於下一筆開始前清零。 */
    private volatile boolean pendingContReset = false;

    public EscPosBtPrinter(Context context) {
        this.ctx = context.getApplicationContext();
    }

    public boolean isConnected() {
        return connected && socket != null && socket.isConnected() && out != null;
    }

    public String getDeviceName() { return deviceName; }
    public String getDeviceAddress() { return deviceAddr; }

    private BluetoothAdapter getAdapter() throws IOException {
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm != null ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) throw new IOException("此裝置不支援藍牙");
        if (!adapter.isEnabled()) throw new IOException("請先開啟藍牙");
        return adapter;
    }

    /** 列出系統已配對的經典藍牙裝置（B1 與常見出單機優先排在前面）。 */
    public List<PairedDevice> listPairedDevices() throws IOException {
        BluetoothAdapter adapter = getAdapter();
        Set<BluetoothDevice> bonded = adapter.getBondedDevices();
        List<PairedDevice> list = new ArrayList<PairedDevice>();
        if (bonded != null) {
            for (BluetoothDevice d : bonded) {
                if (d.getType() == BluetoothDevice.DEVICE_TYPE_LE) continue;
                list.add(new PairedDevice(d.getName(), d.getAddress()));
            }
        }
        Collections.sort(list, new Comparator<PairedDevice>() {
            @Override public int compare(PairedDevice a, PairedDevice b) {
                int pa = printerScore(a.name), pb = printerScore(b.name);
                if (pa != pb) return pb - pa;
                return a.name.compareToIgnoreCase(b.name);
            }
        });
        return list;
    }

    public static int printerScore(String name) {
        return B1Protocol.printerScore(name);
    }

    /** 非阻塞斷線：若正在嘗試連線則立即關閉 connectingSocket 中止阻塞；若正在列印中則延後至本張收據印完再斷線。 */
    public void disconnect() {
        disconnectRequested = true;
        BluetoothSocket cs = this.connectingSocket;
        if (cs != null) closeQuiet(cs);
        if (printing) {
            pendingDisconnect = true;
            return;
        }
        closeActiveQuiet();
    }

    public void forceDisconnect() {
        disconnectRequested = true;
        pendingDisconnect = false;
        BluetoothSocket cs = this.connectingSocket;
        if (cs != null) closeQuiet(cs);
        closeActiveQuiet();
    }

    private void closeActiveQuiet() {
        synchronized (closeLock) {
            connected = false;
            sentDensity = -1;
            pendingContReset = false;
            InputStream i = this.in; this.in = null;
            OutputStream o = this.out; this.out = null;
            BluetoothSocket s = this.socket; this.socket = null;
            if (i != null) { try { i.close(); } catch (Exception ignored) {} }
            if (o != null) { try { o.close(); } catch (Exception ignored) {} }
            if (s != null) { try { s.close(); } catch (Exception ignored) {} }
        }
    }

    public boolean isBondedAddress(String addr) {
        if (addr == null || addr.trim().length() == 0) return false;
        String want = addr.trim().toUpperCase(Locale.US).replace('-', ':');
        try {
            BluetoothAdapter adapter = getAdapter();
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded == null) return false;
            for (BluetoothDevice d : bonded) {
                if (want.equals(d.getAddress().toUpperCase(Locale.US))) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    /**
     * 連線至指定的已配對經典藍牙印表機；若 savedAddress 為空則自動尋找 B1-* 或常見印表機。
     * 安全限制：嚴格禁止連線任何未於系統藍牙配對的任意 MAC 位址。
     */
    public void connect(String savedAddress, StatusListener cb) throws IOException {
        synchronized (ioLock) {
            closeActiveQuiet();
            disconnectRequested = false;
            pendingDisconnect = false;
            BluetoothAdapter adapter = getAdapter();
            try { adapter.cancelDiscovery(); } catch (Exception ignored) {}

            BluetoothDevice target = null;
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();

            if (savedAddress != null && savedAddress.trim().length() > 0) {
                String want = savedAddress.trim().toUpperCase(Locale.US).replace('-', ':');
                if (bonded != null) {
                    for (BluetoothDevice d : bonded) {
                        if (want.equals(d.getAddress().toUpperCase(Locale.US))) {
                            target = d;
                            break;
                        }
                    }
                }
                if (target == null) {
                    throw new IOException("指定的藍牙裝置（" + want + "）尚未於 NB55 系統藍牙配對，已拒絕連線");
                }
            }

            if (target == null && bonded != null) {
                int bestScore = 0;
                for (BluetoothDevice d : bonded) {
                    if (d.getType() == BluetoothDevice.DEVICE_TYPE_LE) continue;
                    int sc = printerScore(d.getName());
                    if (sc > bestScore) {
                        bestScore = sc;
                        target = d;
                    }
                }
            }

            if (target == null) {
                throw new IOException("找不到已配對的藍牙印表機（請先在 Android 系統「藍牙設定」配對 B1-*，再到本頁選擇印表機）");
            }

            connectDevice(adapter, target, cb);
        }
    }

    private void connectSocketWithTimeout(final BluetoothSocket sock) throws IOException {
        connectingSocket = sock;
        final java.util.concurrent.atomic.AtomicBoolean timedOut = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.ScheduledFuture<?> wd = connectWatchdog.schedule(new Runnable() {
            @Override public void run() {
                timedOut.set(true);
                closeQuiet(sock);
            }
        }, CONNECT_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        try {
            sock.connect();
        } catch (IOException e) {
            if (timedOut.get()) throw new IOException("藍牙連線逾時（5 秒）", e);
            throw e;
        } finally {
            wd.cancel(false);
            if (connectingSocket == sock) connectingSocket = null;
        }
    }

    private void connectDevice(BluetoothAdapter adapter, BluetoothDevice dev, StatusListener cb) throws IOException {
        String name = dev.getName();
        deviceName = (name != null && name.trim().length() > 0) ? name.trim() : dev.getAddress();
        deviceAddr = dev.getAddress();
        if (cb != null) cb.onStatus("正在以經典藍牙 SPP 連線 " + deviceName + "…");

        try { adapter.cancelDiscovery(); } catch (Exception ignored) {}

        BluetoothSocket sock = null;
        IOException lastErr = null;

        // 1. Standard secure RFCOMM SPP (UUID 00001101)
        if (!disconnectRequested) {
            try {
                sock = dev.createRfcommSocketToServiceRecord(SPP_UUID);
                connectSocketWithTimeout(sock);
            } catch (IOException e) {
                lastErr = e;
                closeQuiet(sock);
                sock = null;
            }
        }

        // 2. Fallback: insecure RFCOMM SPP (needed by some POS/Chinese SPP stacks)
        if (sock == null && !disconnectRequested) {
            try {
                sock = dev.createInsecureRfcommSocketToServiceRecord(SPP_UUID);
                connectSocketWithTimeout(sock);
            } catch (IOException e) {
                lastErr = e;
                closeQuiet(sock);
                sock = null;
            }
        }

        // 3. Fallback: direct RFCOMM Channel 1 via reflection (standard Android workaround)
        if (sock == null && !disconnectRequested) {
            try {
                Method m = dev.getClass().getMethod("createRfcommSocket", int.class);
                sock = (BluetoothSocket) m.invoke(dev, 1);
                if (sock != null) connectSocketWithTimeout(sock);
            } catch (Exception e) {
                closeQuiet(sock);
                sock = null;
                if (lastErr == null) lastErr = new IOException(e.getMessage(), e);
            }
        }

        if (disconnectRequested) {
            closeQuiet(sock);
            throw new IOException("藍牙連線已取消");
        }

        if (sock == null) {
            throw new IOException("藍牙 RFCOMM 連線失敗（" + deviceName + "），請確認印表機已開機且在附近"
                    + (lastErr != null && lastErr.getMessage() != null ? "：" + lastErr.getMessage() : ""));
        }

        try {
            InputStream newIn = sock.getInputStream();
            OutputStream newOut = sock.getOutputStream();
            synchronized (closeLock) {
                if (disconnectRequested) {
                    closeQuiet(sock);
                    throw new IOException("藍牙連線已取消");
                }
                this.socket = sock;
                this.in = newIn;
                this.out = newOut;
                this.connected = true;
            }
        } catch (IOException e) {
            closeQuiet(sock);
            throw e;
        }

        // Short settle so B1 firmware marks SPP_CONNECTED=1 before first DLE EOT
        sleepQuiet(80);
        drainInput();

        if (cb != null) cb.onStatus("藍牙 ESC/POS 已連線：" + deviceName);
    }

    private static void closeQuiet(BluetoothSocket s) {
        if (s != null) { try { s.close(); } catch (Exception ignored) {} }
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private void drainInput() {
        if (in == null) return;
        try {
            byte[] tmp = new byte[64];
            while (in.available() > 0) {
                if (in.read(tmp, 0, Math.min(tmp.length, in.available())) <= 0) break;
            }
        } catch (Exception ignored) {}
    }

    /**
     * Bounded-timeout read on Android BluetoothSocket using InputStream.available() polling
     * (Android BluetoothSocket ignores SO_TIMEOUT on blocking read()).
     */
    private byte[] readReply(long timeoutMs) throws IOException {
        if (in == null) return new byte[0];
        long deadline = System.currentTimeMillis() + timeoutMs;
        byte[] tmp = new byte[64];
        while (System.currentTimeMillis() < deadline) {
            if (!connected) throw new IOException("藍牙已斷線");
            int avail = in.available();
            if (avail > 0) {
                int n = in.read(tmp, 0, Math.min(tmp.length, avail));
                if (n > 0) {
                    byte[] res = new byte[n];
                    System.arraycopy(tmp, 0, res, 0, n);
                    return res;
                }
            }
            sleepQuiet(15);
        }
        return new byte[0];
    }

    private byte[] queryDleEot(int n, long timeoutMs) throws IOException {
        drainInput();
        out.write(new byte[]{0x10, 0x04, (byte) n});
        out.flush();
        return readReply(timeoutMs);
    }

    /** 即時狀態查詢（DLE EOT 1 & 4），回傳人類可讀摘要，並驗證連線存活。 */
    public String queryStatus() throws IOException {
        synchronized (ioLock) {
            if (!isConnected()) throw new IOException("藍牙印表機未連線");
            byte[] r1 = queryDleEot(1, 600);
            byte[] r4 = queryDleEot(4, 600);
            if (r1.length == 0 && r4.length == 0) {
                return "已連線（此印表機未回傳 DLE EOT 狀態）";
            }
            StringBuilder sb = new StringBuilder();
            if (r1.length > 0) {
                int b1 = r1[0] & 0xFF;
                if ((b1 & 0x93) == 0x12 && (b1 & 0x08) == 0) sb.append("線上就緒");
                else if ((b1 & 0x93) == 0x12) sb.append("離線/上蓋異常");
                else sb.append(String.format(Locale.US, "狀態 0x%02X", b1));
            }
            if (r4.length > 0) {
                int b4 = r4[0] & 0xFF;
                if (sb.length() > 0) sb.append("・");
                if ((b4 & 0x93) == 0x12 && (b4 & 0x60) == 0) sb.append("紙張正常");
                else if ((b4 & 0x93) == 0x12 && (b4 & 0x60) == 0x60) sb.append("缺紙");
                else sb.append(String.format(Locale.US, "紙張 0x%02X", b4));
            }
            return sb.toString();
        }
    }

    /** 判斷已連線裝置是否為 NIIMBOT B1（支援空閒時透過 SPP 接收原生 0x55 0x55 SetDensity 指令）。 */
    private boolean isNiimbotB1() {
        return B1Protocol.isB1Name(deviceName);
    }

    private volatile int sentDensity = -1;

    private int queryEscPosByte(byte[] cmd, long timeoutMs) throws IOException {
        drainInput();
        out.write(cmd);
        out.flush();
        byte[] r = readReply(timeoutMs);
        return r.length > 0 ? (r[0] & 0xFF) : -1;
    }

    private void waitUntilB1Idle(boolean fastFw, int prevRows) throws IOException {
        if (!fastFw) {
            sleepQuiet(2500L + Math.max(0, prevRows) * 4L);
            return;
        }
        long deadline = System.currentTimeMillis() + 60000L;
        while (System.currentTimeMillis() < deadline) {
            sleepQuiet(400L);
            if (!isConnected()) throw new IOException("藍牙已斷線");
            int r = queryEscPosByte(new byte[]{0x1B, 0x68, 0x01}, 1000L);
            if (r == 0x31) {
                queryEscPosByte(new byte[]{0x1B, 0x68, 0x00}, 1000L);
                return;
            }
        }
        throw new IOException("B1 一直沒有印完上一段");
    }

    /** 透過 B1 原生封包設定硬體熱感頭濃度（1..5），必須在 ESC @ 之前單獨傳送；同連線快取避免重複等 210ms。 */
    private void sendB1HardwareDensity(int density) {
        if (!isConnected() || !isNiimbotB1()) return;
        int d = Math.max(1, Math.min(5, density));
        if (sentDensity == d) return;
        byte[] pkt = B1Protocol.densityFrame(d);
        try {
            drainInput();
            out.write(pkt);
            out.flush();
            // 等待 B1 原生解譯器回傳 0x31 ACK 後清空，避免後續與 DLE EOT 混雜
            readReply(180);
            sleepQuiet(30);
            drainInput();
            sentDensity = d;
        } catch (Exception e) {
            Log.w(TAG, "B1 SetDensity ignored: " + e.getMessage());
        }
    }

    /** 透過經典藍牙 SPP 傳送標準 ESC/POS 點陣圖；若連線已失效會自動重連一次。 */
    public void printBitmap(Bitmap bmp, String savedAddress, StatusListener cb) throws IOException {
        printBitmap(bmp, savedAddress, Printer.DEFAULT_DENSITY, cb);
    }

    /** 透過經典藍牙 SPP 傳送標準 ESC/POS 點陣圖（支援 B1 1..5 級硬體濃度）。 */
    public void printBitmap(Bitmap bmp, String savedAddress, int density, StatusListener cb) throws IOException {
        printBitmap(bmp, savedAddress, density, false, cb);
    }

    /**
     * @param b1Beep 連線對象確認為 B1 時，於收據資料後附加 ESC B 1 1（新版 receipt 韌體收到整張收據即響一聲）。
     *               非 B1 出單機一律不送，避免通用機或舊韌體印出參數亂碼。
     */
    public void printBitmap(Bitmap bmp, String savedAddress, int density, boolean b1Beep, StatusListener cb) throws IOException {
        synchronized (ioLock) {
            byte[] payload = EscPosRaster.encode(bmp);
            IOException firstErr = null;
            printing = true;
            try {
                String wantAddr = savedAddress == null ? "" : savedAddress.trim().toUpperCase(Locale.US).replace('-', ':');
                for (int attempt = 0; attempt < 2; attempt++) {
                    boolean wasAlreadyConnected = false;
                    try {
                        boolean addrMismatch = wantAddr.length() > 0 && !wantAddr.equalsIgnoreCase(deviceAddr);
                        if (!isConnected() || addrMismatch) {
                            connect(savedAddress, cb);
                        } else {
                            wasAlreadyConnected = true;
                        }
                        sendB1HardwareDensity(density);
                        if (isNiimbotB1() && bmp != null && bmp.getHeight() > EscPosRaster.B1_JOB_ROWS) {
                            byte[] rows = EscPosRaster.packRows(bmp);
                            List<int[]> segs = EscPosRaster.splitForB1(rows, bmp.getHeight());
                            if (segs.size() > 1) {
                                int h0 = queryEscPosByte(new byte[]{0x1B, 0x68, 0x00}, 800L);
                                pendingContReset = false;
                                boolean fastFw = (h0 >= 0);
                                boolean sentCont = false;
                                try {
                                    for (int si = 0; si < segs.size(); si++) {
                                        if (si > 0) {
                                            int prevRows = segs.get(si - 1)[1] - segs.get(si - 1)[0];
                                            waitUntilB1Idle(fastFw, prevRows);
                                            if (fastFw) {
                                                queryEscPosByte(new byte[]{0x1B, 0x68, (byte) 118}, 1000L);
                                                sentCont = true;
                                            }
                                        }
                                        byte[] chunk = EscPosRaster.encodeRowsForBle(rows, segs.get(si)[0], segs.get(si)[1], EscPosRaster.PART_FULL, false);
                                        byte[] tail = (si == segs.size() - 1 && b1Beep) ? B1Protocol.escBeepOnce() : null;
                                        sendEscPosPayload(chunk, tail, cb);
                                    }
                                    // 不在此立刻送 ESC h 0：末段 GS V 66 0 後馬達可能尚未進 state 2 讀取 cont_extra=118；
                                    // 新版韌體（dde18ea3）會單次自動歸零，舊版（c48e19dc）則留待下一筆開始前清零。
                                    if (sentCont && fastFw) pendingContReset = true;
                                } catch (IOException se) {
                                    if (sentCont && fastFw) pendingContReset = true;
                                    throw se;
                                }
                                return;
                            }
                        }
                        if (pendingContReset && isNiimbotB1()) {
                            queryEscPosByte(new byte[]{0x1B, 0x68, 0x00}, 800L);
                            pendingContReset = false;
                        }
                        sendEscPosPayload(payload, (b1Beep && isNiimbotB1()) ? B1Protocol.escBeepOnce() : null, cb);
                        return;
                    } catch (IOException e) {
                        firstErr = e;
                        // Don't retry paper/cover hardware errors or fresh connect failures (prevents 36-72s lockups)
                        if (!wasAlreadyConnected || (e.getMessage() != null && (e.getMessage().contains("缺紙") || e.getMessage().contains("上蓋")))) {
                            closeActiveQuiet();
                            throw e;
                        }
                        Log.w(TAG, "BT SPP print attempt " + (attempt + 1) + " failed on stale socket: " + e.getMessage());
                        closeActiveQuiet();
                        if (attempt == 0) {
                            if (cb != null) cb.onStatus("連線中斷，重新連線藍牙印表機…");
                            sleepQuiet(150);
                        }
                    }
                }
                throw firstErr != null ? firstErr : new IOException("藍牙列印失敗");
            } finally {
                printing = false;
                if (pendingDisconnect) {
                    pendingDisconnect = false;
                    closeActiveQuiet();
                }
            }
        }
    }

    /**
     * 測試 B1 蜂鳴器（不出紙）：連線指定（或已儲存）的出單機，確認是 B1 後送出 ESC B 1 1，並以 DLE EOT 1 確認仍在線。
     * 需新版 B1 receipt 韌體；舊版 SITCON 韌體會在下一張收據開頭印出參數亂碼。
     */
    public void testB1Beep(String savedAddress, StatusListener cb) throws IOException {
        synchronized (ioLock) {
            printing = true;
            IOException firstErr = null;
            try {
                String wantAddr = savedAddress == null ? "" : savedAddress.trim().toUpperCase(Locale.US).replace('-', ':');
                for (int attempt = 0; attempt < 2; attempt++) {
                    boolean wasAlreadyConnected = false;
                    try {
                        boolean addrMismatch = wantAddr.length() > 0 && !wantAddr.equalsIgnoreCase(deviceAddr);
                        if (!isConnected() || addrMismatch) connect(savedAddress, cb);
                        else wasAlreadyConnected = true;
                        if (!isNiimbotB1()) {
                            throw new IOException("「" + deviceName + "」不是 NIIMBOT B1，無法控制蜂鳴器");
                        }
                        drainInput();
                        out.write(B1Protocol.escBeepOnce());
                        out.flush();
                        if (queryDleEot(1, 1500).length == 0) {
                            throw new IOException("已送出蜂鳴指令，但 B1 未回應狀態查詢");
                        }
                        return;
                    } catch (IOException e) {
                        firstErr = e;
                        closeActiveQuiet();
                        if (!wasAlreadyConnected || (e.getMessage() != null && e.getMessage().contains("不是 NIIMBOT B1"))) {
                            throw e;
                        }
                        if (attempt == 0) sleepQuiet(150);
                    }
                }
                throw firstErr != null ? firstErr : new IOException("測試蜂鳴器失敗");
            } finally {
                printing = false;
                if (pendingDisconnect) {
                    pendingDisconnect = false;
                    closeActiveQuiet();
                }
            }
        }
    }

    private void sendEscPosPayload(byte[] payload, byte[] tail, StatusListener cb) throws IOException {
        if (!isConnected()) throw new IOException("藍牙印表機未連線");

        // 1. Pre-print real-time status check (DLE EOT 1 & 4)
        byte[] r1 = queryDleEot(1, 550);
        byte[] r4 = queryDleEot(4, 550);
        boolean hasStatus = (r1.length > 0 || r4.length > 0);
        if (r1.length > 0) {
            int b1 = r1[0] & 0xFF;
            if ((b1 & 0x93) == 0x12 && (b1 & 0x08) != 0) {
                throw new IOException("印表機離線或上蓋開啟（狀態 0x" + String.format(Locale.US, "%02X", b1) + "）");
            }
        }
        if (r4.length > 0) {
            int b4 = r4[0] & 0xFF;
            if ((b4 & 0x93) == 0x12 && (b4 & 0x60) == 0x60) {
                throw new IOException("印表機缺紙，請裝入 58mm 感熱紙");
            }
        }

        // 2. Stream standard ESC/POS bytes in 240-byte RFCOMM chunks
        if (cb != null) cb.onStatus("傳送 ESC/POS 資料中…");
        int off = 0;
        while (off < payload.length) {
            int n = Math.min(TX_CHUNK, payload.length - off);
            out.write(payload, off, n);
            off += n;
            if ((off % (TX_CHUNK * 4)) == 0 || off >= payload.length) {
                out.flush();
            }
        }
        if (tail != null && tail.length > 0) out.write(tail);
        out.flush();

        // 3. End-to-end delivery barrier via trailing DLE EOT 1
        if (cb != null) cb.onStatus("等待印表機確認接收…");
        if (hasStatus) {
            byte[] ack = queryDleEot(1, 5000);
            if (ack.length == 0) {
                sleepQuiet(400);
            }
        } else {
            sleepQuiet(600);
        }
    }
}
