package org.sitcon.merch;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.util.Log;

import java.io.ByteArrayOutputStream;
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

    public static final int HEAD_DOTS = 384;
    public static final int ROW_BYTES = HEAD_DOTS / 8; // 48
    private static final int BAND_MAX_ROWS = 400;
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
        if (name == null) return 0;
        String u = name.toUpperCase(Locale.US);
        if (u.startsWith("B1-") || u.equals("B1")) return 100;
        if (u.contains("B1") || u.contains("NIIMBOT")) return 80;
        if (u.contains("PRINTER") || u.contains("POS") || u.contains("MTP")
                || u.contains("RPP") || u.contains("XP-") || u.contains("GP-")
                || u.contains("58") || u.contains("ESC")) return 50;
        return 0;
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
        String u = deviceName == null ? "" : deviceName.toUpperCase(Locale.US);
        return u.startsWith("B1-") || u.equals("B1") || u.contains("NIIMBOT");
    }

    /** 透過 B1 原生封包設定硬體熱感頭濃度（1..5），必須在 ESC @ 之前單獨傳送。 */
    private void sendB1HardwareDensity(int density) {
        if (!isConnected() || !isNiimbotB1()) return;
        int d = Math.max(1, Math.min(5, density));
        int chk = 0x21 ^ 0x01 ^ d;
        byte[] pkt = new byte[]{0x55, 0x55, 0x21, 0x01, (byte) d, (byte) chk, (byte) 0xAA, (byte) 0xAA};
        try {
            drainInput();
            out.write(pkt);
            out.flush();
            // 等待 B1 原生解譯器回傳 0x31 ACK 後清空，避免後續與 DLE EOT 混雜
            readReply(180);
            sleepQuiet(30);
            drainInput();
        } catch (Exception e) {
            Log.w(TAG, "B1 SetDensity ignored: " + e.getMessage());
        }
    }

    /** 將 384px 寬黑白圖轉成標準商業 58mm ESC/POS（逐帶處理降低記憶體占用，避免超長報表 OOM）。 */
    public static byte[] encodeEscPosBitmap(Bitmap bmp) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int xOff = (w - HEAD_DOTS) / 2;

        ByteArrayOutputStream bo = new ByteArrayOutputStream(h * ROW_BYTES + 128);
        // ESC @ (Init; on B1 ESC/POS firmware also selects continuous receipt mode)
        bo.write(0x1B); bo.write('@');
        // ESC a 1 (Center)
        bo.write(0x1B); bo.write('a'); bo.write(1);

        final int stripRows = Math.min(BAND_MAX_ROWS, 256);
        int[] stripPixels = new int[w * stripRows];
        byte[] bandBuf = new byte[stripRows * ROW_BYTES];

        int y0 = 0;
        while (y0 < h) {
            int bh = Math.min(stripRows, h - y0);
            bmp.getPixels(stripPixels, 0, w, 0, y0, w, bh);
            for (int row = 0; row < bh; row++) {
                int rowStart = row * w;
                int outRow = row * ROW_BYTES;
                for (int bx = 0; bx < ROW_BYTES; bx++) {
                    int bits = 0;
                    for (int bit = 0; bit < 8; bit++) {
                        int sx = bx * 8 + bit + xOff;
                        if (sx >= 0 && sx < w) {
                            int px = stripPixels[rowStart + sx];
                            int lum = (Color.red(px) * 299 + Color.green(px) * 587 + Color.blue(px) * 114) / 1000;
                            if (lum < 128) bits |= (0x80 >> bit);
                        }
                    }
                    bandBuf[outRow + bx] = (byte) bits;
                }
            }
            bo.write(0x1D); bo.write('v'); bo.write('0'); bo.write(0);
            bo.write(ROW_BYTES & 0xFF); bo.write((ROW_BYTES >> 8) & 0xFF);
            bo.write(bh & 0xFF); bo.write((bh >> 8) & 0xFF);
            bo.write(bandBuf, 0, bh * ROW_BYTES);
            y0 += bh;
        }

        // Standard commercial ending: ESC d 4 (absorbed cleanly by B1) + GS V 66 0 (cut / flush & print)
        bo.write(0x1B); bo.write('d'); bo.write(4);
        bo.write(0x1D); bo.write('V'); bo.write(66); bo.write(0);
        return bo.toByteArray();
    }

    /** 透過經典藍牙 SPP 傳送標準 ESC/POS 點陣圖；若連線已失效會自動重連一次。 */
    public void printBitmap(Bitmap bmp, String savedAddress, StatusListener cb) throws IOException {
        printBitmap(bmp, savedAddress, Printer.DEFAULT_DENSITY, cb);
    }

    /** 透過經典藍牙 SPP 傳送標準 ESC/POS 點陣圖（支援 B1 1..5 級硬體濃度）。 */
    public void printBitmap(Bitmap bmp, String savedAddress, int density, StatusListener cb) throws IOException {
        synchronized (ioLock) {
            byte[] payload = encodeEscPosBitmap(bmp);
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
                        sendEscPosPayload(payload, cb);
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

    private void sendEscPosPayload(byte[] payload, StatusListener cb) throws IOException {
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
