package org.sitcon.merch.client;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.util.Log;

import org.sitcon.merch.b1.B1Protocol;
import org.sitcon.merch.b1.EscPosRaster;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * 收銀端本機經典藍牙（RFCOMM SPP）58mm ESC/POS 出單機驅動。
 * 讓每台 Android 手機／平板直接連線並出紙到自己身邊的藍牙出單機（支援 NIIMBOT B1 ESC/POS 與通用 58mm 出單機），
 * 不佔用 NB55 主機藍牙，多台同時出單免排隊。
 */
@SuppressLint("MissingPermission")
public class LocalBtPrinter {
    private static final String TAG = "LocalBtPrinter";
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
                    Thread t = new Thread(r, "LocalBtConnectWatchdog");
                    t.setDaemon(true);
                    return t;
                }
            });
    private final Object closeLock = new Object();
    private volatile BluetoothSocket socket;
    private volatile BluetoothSocket connectingSocket;
    private volatile InputStream in;
    private volatile OutputStream out;
    private volatile boolean connected;
    private volatile boolean printing;
    private volatile boolean polling;
    private volatile boolean pendingDisconnect;
    private volatile int sentDensity = -1;
    /** 相容舊版 B1 receipt 韌體（c48e19dc）：不在末段送完當下發 ESC h 0，改於下一筆開始前清零。 */
    private volatile boolean pendingContReset = false;
    private volatile String deviceName = "";
    private volatile String deviceAddr = "";

    public LocalBtPrinter(Context context) {
        this.ctx = context.getApplicationContext();
    }

    public boolean isConnected() {
        BluetoothSocket s = this.socket;
        OutputStream o = this.out;
        return connected && s != null && s.isConnected() && o != null;
    }

    public String getDeviceName() { return deviceName; }
    public String getDeviceAddress() { return deviceAddr; }

    private BluetoothAdapter getAdapter() throws IOException {
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm != null ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) throw new IOException("此裝置不支援藍牙");
        if (!adapter.isEnabled()) throw new IOException("請先開啟本機藍牙");
        return adapter;
    }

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

    private void closeActiveStreams() {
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

    /** 溫和中斷連線：立即中止尚未完成的 connect()；若正在印出收據或讀卡，待完成後自動斷線，避免截斷紙張或 NPE。 */
    public void disconnect() {
        pendingDisconnect = true;
        BluetoothSocket cs = this.connectingSocket;
        if (cs != null) closeQuiet(cs);
        if (!printing && !polling) {
            closeActiveStreams();
        }
    }

    /** 強制立即中斷（供 Activity onDestroy 使用）。 */
    public void forceDisconnect() {
        pendingDisconnect = true;
        BluetoothSocket cs = this.connectingSocket;
        if (cs != null) closeQuiet(cs);
        closeActiveStreams();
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

    public synchronized void connect(String savedAddress, StatusListener cb) throws IOException {
        pendingDisconnect = false;
        connectInternal(savedAddress, cb);
    }

    private void connectInternal(String savedAddress, StatusListener cb) throws IOException {
        if (pendingDisconnect) throw new IOException("藍牙連線已取消");
        closeActiveStreams();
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
                throw new IOException("指定的藍牙出單機（" + want + "）尚未在本機系統藍牙配對");
            }
        }
        if (target == null && bonded != null) {
            int best = 0;
            for (BluetoothDevice d : bonded) {
                if (d.getType() == BluetoothDevice.DEVICE_TYPE_LE) continue;
                int s = printerScore(d.getName());
                if (s > best) { best = s; target = d; }
            }
        }
        if (target == null) {
            throw new IOException("請先點「選擇本機藍牙」指定要連線的出單機（未偵測到預設印表機名稱）");
        }

        deviceName = (target.getName() != null && target.getName().trim().length() > 0) ? target.getName().trim() : target.getAddress();
        deviceAddr = target.getAddress();
        if (cb != null) cb.onStatus("連線本機藍牙：" + deviceName + "…");

        BluetoothSocket sock = null;
        IOException lastErr = null;
        for (int mode = 0; mode < 3 && sock == null; mode++) {
            if (pendingDisconnect) throw new IOException("藍牙連線已取消");
            try {
                if (mode == 0) {
                    // 優先使用標準加密 RFCOMM SPP，與 NB55 主機端一致
                    sock = target.createRfcommSocketToServiceRecord(SPP_UUID);
                } else if (mode == 1) {
                    sock = target.createInsecureRfcommSocketToServiceRecord(SPP_UUID);
                } else {
                    Method m = target.getClass().getMethod("createInsecureRfcommSocket", int.class);
                    sock = (BluetoothSocket) m.invoke(target, 1);
                }
                if (sock != null) connectSocketWithTimeout(sock);
            } catch (Exception e) {
                closeQuiet(sock);
                sock = null;
                if (lastErr == null) lastErr = new IOException(e.getMessage(), e);
            }
        }

        if (sock == null) {
            throw new IOException("本機藍牙連線失敗（" + deviceName + "），請確認出單機已開機且在附近"
                    + (lastErr != null && lastErr.getMessage() != null ? "：" + lastErr.getMessage() : ""));
        }

        try {
            InputStream newIn = sock.getInputStream();
            OutputStream newOut = sock.getOutputStream();
            this.socket = sock;
            this.in = newIn;
            this.out = newOut;
            this.connected = true;
        } catch (IOException e) {
            closeQuiet(sock);
            throw e;
        }
        sleepQuiet(80);
        drainInput();
        if (cb != null) cb.onStatus("已連線：" + deviceName);
    }

    private static void closeQuiet(BluetoothSocket s) {
        if (s != null) { try { s.close(); } catch (Exception ignored) {} }
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private void drainInput() {
        InputStream is = this.in;
        if (is == null) return;
        try {
            byte[] tmp = new byte[64];
            while (is.available() > 0) {
                if (is.read(tmp, 0, Math.min(tmp.length, is.available())) <= 0) break;
            }
        } catch (Exception ignored) {}
    }

    private byte[] readReply(long timeoutMs) throws IOException {
        InputStream is = this.in;
        if (is == null) return new byte[0];
        long deadline = System.currentTimeMillis() + timeoutMs;
        byte[] tmp = new byte[64];
        while (System.currentTimeMillis() < deadline) {
            if (!connected) throw new IOException("本機藍牙已斷線");
            int avail = is.available();
            if (avail > 0) {
                int n = is.read(tmp, 0, Math.min(tmp.length, avail));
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

    private final B1Protocol.FrameParser badgeParser = new B1Protocol.FrameParser();

    /**
     * 經同一條 SPP 連線讀一次 B1 的 NFC 卡號（單一連線同時出單與讀名牌）。
     * B1 receipt 韌體的 ESC/POS 引擎閒置時會把原生 55 55 封包交給原廠處理，回覆同樣從 SPP 回來；
     * 列印中韌體回「無卡」。與出單共用同一把鎖，所以輪詢與出單不會交錯。
     * @return 讀卡結果；對象不是 B1 或逾時沒有回覆時為 null。連不上時拋出 IOException。
     */
    public synchronized B1Protocol.NfcReading pollB1Badge(String savedAddress) throws IOException {
        if (pendingDisconnect) return null;
        polling = true;
        try {
            String wantAddr = savedAddress == null ? "" : savedAddress.trim().toUpperCase(Locale.US).replace('-', ':');
            boolean addrMismatch = wantAddr.length() > 0 && !wantAddr.equalsIgnoreCase(deviceAddr);
            if (!isConnected() || addrMismatch) connectInternal(savedAddress, null);
            if (!isNiimbotB1()) return null;
            OutputStream o = this.out;
            if (o == null) return null;
            drainInput();
            badgeParser.reset();
            o.write(B1Protocol.nfcPollFrame());
            o.flush();
            long deadline = System.currentTimeMillis() + 600L;
            while (System.currentTimeMillis() < deadline) {
                byte[] chunk = readReply(deadline - System.currentTimeMillis());
                if (chunk.length == 0) break;
                for (B1Protocol.Frame f : badgeParser.feed(chunk)) {
                    B1Protocol.NfcReading r = B1Protocol.parseNfcReply(f);
                    if (r != null) return r;
                }
            }
            return null;
        } catch (IOException e) {
            closeActiveStreams();
            throw e;
        } finally {
            polling = false;
            if (pendingDisconnect) {
                pendingDisconnect = false;
                closeActiveStreams();
            }
        }
    }

    /**
     * 送出單 byte 回覆的 ESC/POS 指令（DLE EOT n / ESC h n），自動略過遲到的 B1 原生 55 55 ... AA AA 封包
     * （避免 55 55 1B 01 00 1A AA AA 中的 0x1A 校驗碼誤觸「上蓋開啟」）。
     */
    private int queryEscPosByte(byte[] cmd, long timeoutMs) throws IOException {
        OutputStream o = this.out;
        if (o == null) throw new IOException("本機藍牙印表機未連線");
        drainInput();
        o.write(cmd);
        o.flush();
        long deadline = System.currentTimeMillis() + timeoutMs;
        byte[] buf = new byte[128];
        int len = 0;
        while (System.currentTimeMillis() < deadline) {
            byte[] chunk = readReply(Math.max(15L, deadline - System.currentTimeMillis()));
            if (chunk.length == 0) break;
            if (len + chunk.length > buf.length) len = 0;
            System.arraycopy(chunk, 0, buf, len, chunk.length);
            len += chunk.length;
            int pos = 0;
            while (pos < len) {
                int b = buf[pos] & 0xFF;
                if (b == 0x55) {
                    if (pos + 1 >= len) break; // 等待下一 byte 確認是否為 55 55 原生封包
                    if ((buf[pos + 1] & 0xFF) == 0x55) {
                        if (pos + 4 > len) break;
                        int dlen = buf[pos + 3] & 0xFF;
                        int total = 7 + dlen;
                        if (total > 128) { pos++; continue; }
                        if (pos + total > len) break; // 等待完整原生封包
                        if ((buf[pos + total - 2] & 0xFF) == 0xAA && (buf[pos + total - 1] & 0xFF) == 0xAA) {
                            pos += total;
                            continue;
                        }
                        pos++;
                        continue;
                    }
                }
                return b;
            }
            if (pos > 0) {
                System.arraycopy(buf, pos, buf, 0, len - pos);
                len -= pos;
            }
        }
        return -1;
    }

    private byte[] queryDleEot(int n, long timeoutMs) throws IOException {
        int b = queryEscPosByte(new byte[]{0x10, 0x04, (byte) n}, timeoutMs);
        return b >= 0 ? new byte[]{(byte) b} : new byte[0];
    }

    private boolean isNiimbotB1() {
        return B1Protocol.isB1Name(deviceName);
    }

    private void sendB1HardwareDensity(int density) {
        if (!isConnected() || !isNiimbotB1()) return;
        int d = Math.max(1, Math.min(5, density));
        if (sentDensity == d) return;
        byte[] pkt = B1Protocol.densityFrame(d);
        try {
            OutputStream o = this.out;
            if (o == null) return;
            drainInput();
            o.write(pkt);
            o.flush();
            readReply(180);
            sleepQuiet(30);
            drainInput();
            sentDensity = d;
        } catch (Exception e) {
            Log.w(TAG, "B1 SetDensity ignored: " + e.getMessage());
        }
    }

    private void waitUntilB1Idle(boolean fastFw, int prevRows) throws IOException {
        if (!fastFw) {
            sleepQuiet(2500L + Math.max(0, prevRows) * 4L);
            return;
        }
        long deadline = System.currentTimeMillis() + 60000L;
        while (System.currentTimeMillis() < deadline) {
            sleepQuiet(400L);
            if (!isConnected()) throw new IOException("本機藍牙已斷線");
            int r = queryEscPosByte(new byte[]{0x1B, 0x68, 0x01}, 1000L);
            if (r == 0x31) {
                queryEscPosByte(new byte[]{0x1B, 0x68, 0x00}, 1000L);
                return;
            }
        }
        throw new IOException("B1 一直沒有印完上一段");
    }

    /** 分段列印長文件（報表或超長收據），避免超過 B1 720 列提早開印門檻。 */
    public synchronized void printEscPosChunks(List<byte[]> chunks, String savedAddress, int density, StatusListener cb) throws IOException {
        if (chunks == null || chunks.isEmpty()) throw new IOException("空白列印資料");
        String wantAddr = savedAddress == null ? "" : savedAddress.trim().toUpperCase(Locale.US).replace('-', ':');
        printing = true;
        pendingDisconnect = false;
        boolean sentCont = false;
        boolean fastFw = false;
        try {
            boolean addrMismatch = wantAddr.length() > 0 && !wantAddr.equalsIgnoreCase(deviceAddr);
            if (!isConnected() || addrMismatch) connectInternal(savedAddress, cb);
            sendB1HardwareDensity(density);
            if (isNiimbotB1()) {
                int r = queryEscPosByte(new byte[]{0x1B, 0x68, 0x00}, 800L);
                pendingContReset = false;
                fastFw = (r >= 0);
            }
            for (int i = 0; i < chunks.size(); i++) {
                if (i > 0) {
                    waitUntilB1Idle(fastFw, chunks.get(i - 1).length / 16);
                    if (fastFw) {
                        queryEscPosByte(new byte[]{0x1B, 0x68, (byte) 118}, 1000L);
                        sentCont = true;
                    }
                }
                sendEscPosPayload(chunks.get(i), null, cb);
            }
            // 不在此立刻送 ESC h 0：末段 GS V 66 0 後馬達可能尚未進 state 2 讀取 cont_extra=118；
            // 新版韌體（dde18ea3）會單次自動歸零，舊版（c48e19dc）則留待下一筆開始前清零。
            if (sentCont && fastFw) pendingContReset = true;
        } catch (IOException e) {
            if (sentCont && fastFw) pendingContReset = true;
            closeActiveStreams();
            throw e;
        } finally {
            printing = false;
            if (pendingDisconnect) {
                pendingDisconnect = false;
                closeActiveStreams();
            }
        }
    }

    public synchronized void printBitmap(Bitmap bmp, String savedAddress, int density, StatusListener cb) throws IOException {
        printBitmap(bmp, savedAddress, density, false, cb);
    }

    /**
     * @param b1Beep 連線對象確認為 B1 時，於收據資料後附加 ESC B 1 1（新版 receipt 韌體收到整張收據即響一聲）；非 B1 一律不送。
     */
    public synchronized void printBitmap(Bitmap bmp, String savedAddress, int density, boolean b1Beep, StatusListener cb) throws IOException {
        byte[] payload = EscPosRaster.encode(bmp);
        IOException firstErr = null;
        String wantAddr = savedAddress == null ? "" : savedAddress.trim().toUpperCase(Locale.US).replace('-', ':');

        printing = true;
        pendingDisconnect = false;
        try {
            for (int attempt = 0; attempt < 2; attempt++) {
                boolean wasAlreadyConnected = false;
                try {
                    boolean addrMismatch = wantAddr.length() > 0 && !wantAddr.equalsIgnoreCase(deviceAddr);
                    if (!isConnected() || addrMismatch) {
                        connectInternal(savedAddress, cb);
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
                    if (pendingDisconnect || !wasAlreadyConnected || (e.getMessage() != null && (e.getMessage().contains("缺紙") || e.getMessage().contains("上蓋")))) {
                        closeActiveStreams();
                        throw e;
                    }
                    closeActiveStreams();
                    if (attempt == 0) {
                        if (cb != null) cb.onStatus("重新連線本機藍牙出單機…");
                        sleepQuiet(150);
                    }
                }
            }
            throw firstErr != null ? firstErr : new IOException("本機藍牙列印失敗");
        } finally {
            printing = false;
            if (pendingDisconnect) {
                pendingDisconnect = false;
                closeActiveStreams();
            }
        }
    }

    /** 測試本機直連 B1 的蜂鳴器（不出紙）；非 B1 出單機會拒絕。需新版 B1 receipt 韌體。 */
    public synchronized void testB1Beep(String savedAddress, StatusListener cb) throws IOException {
        String wantAddr = savedAddress == null ? "" : savedAddress.trim().toUpperCase(Locale.US).replace('-', ':');
        printing = true;
        pendingDisconnect = false;
        try {
            boolean addrMismatch = wantAddr.length() > 0 && !wantAddr.equalsIgnoreCase(deviceAddr);
            if (!isConnected() || addrMismatch) connectInternal(savedAddress, cb);
            if (!isNiimbotB1()) {
                throw new IOException("「" + deviceName + "」不是 NIIMBOT B1，無法控制蜂鳴器");
            }
            drainInput();
            out.write(B1Protocol.escBeepOnce());
            out.flush();
            if (queryDleEot(1, 1500).length == 0) {
                throw new IOException("已送出蜂鳴指令，但 B1 未回應狀態查詢");
            }
        } catch (IOException e) {
            closeActiveStreams();
            throw e;
        } finally {
            printing = false;
            if (pendingDisconnect) {
                pendingDisconnect = false;
                closeActiveStreams();
            }
        }
    }

    private void sendEscPosPayload(byte[] payload, byte[] tail, StatusListener cb) throws IOException {
        if (!isConnected()) throw new IOException("本機藍牙印表機未連線");
        byte[] r1 = queryDleEot(1, 550);
        byte[] r4 = queryDleEot(4, 550);
        boolean hasStatus = (r1.length > 0 || r4.length > 0);
        if (r1.length > 0) {
            int b1 = r1[0] & 0xFF;
            if ((b1 & 0x93) == 0x12 && (b1 & 0x08) != 0) {
                throw new IOException("本機出單機離線或上蓋開啟");
            }
        }
        if (r4.length > 0) {
            int b4 = r4[0] & 0xFF;
            if ((b4 & 0x93) == 0x12 && (b4 & 0x60) == 0x60) {
                throw new IOException("本機出單機缺紙，請裝入 58mm 感熱紙");
            }
        }
        if (cb != null) cb.onStatus("傳送收據至本機出單機…");
        int off = 0;
        while (off < payload.length) {
            int n = Math.min(TX_CHUNK, payload.length - off);
            out.write(payload, off, n);
            off += n;
            if ((off % (TX_CHUNK * 4)) == 0 || off >= payload.length) out.flush();
        }
        if (tail != null && tail.length > 0) out.write(tail);
        out.flush();
        if (hasStatus) {
            byte[] ack = queryDleEot(1, 4500);
            if (ack.length == 0) sleepQuiet(400);
        } else {
            sleepQuiet(500);
        }
    }

    /** 產生 384px 寬本機藍牙測試頁點陣圖。 */
    public static Bitmap buildTestBitmap(String terminalName, String printerName) {
        Bitmap bmp = Bitmap.createBitmap(HEAD_DOTS, 240, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawColor(Color.WHITE);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.BLACK);
        p.setTextAlign(Paint.Align.CENTER);
        p.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        p.setTextSize(28f);
        c.drawText("SITCON 2027 紀念品 POS", HEAD_DOTS / 2f, 44f, p);
        p.setTextSize(22f);
        c.drawText("本機藍牙直連測試頁", HEAD_DOTS / 2f, 82f, p);
        p.setStrokeWidth(2f);
        c.drawLine(16f, 100f, HEAD_DOTS - 16f, 100f, p);
        p.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL));
        p.setTextSize(20f);
        p.setTextAlign(Paint.Align.LEFT);
        c.drawText("收銀台：" + (terminalName == null ? "--" : terminalName), 18f, 134f, p);
        c.drawText("出單機：" + (printerName == null || printerName.isEmpty() ? "自動配對" : printerName), 18f, 168f, p);
        String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
        c.drawText("時間：" + ts, 18f, 202f, p);
        return bmp;
    }
}
