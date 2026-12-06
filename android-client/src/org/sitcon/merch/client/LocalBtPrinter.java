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

import java.io.ByteArrayOutputStream;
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

    public static final int HEAD_DOTS = 384;
    public static final int ROW_BYTES = HEAD_DOTS / 8; // 48
    private static final int BAND_MAX_ROWS = 256;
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
    private volatile BluetoothSocket socket;
    private volatile BluetoothSocket connectingSocket;
    private volatile InputStream in;
    private volatile OutputStream out;
    private volatile boolean connected;
    private volatile boolean printing;
    private volatile boolean pendingDisconnect;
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
        if (name == null) return 0;
        String u = name.toUpperCase(Locale.US);
        if (u.startsWith("B1-") || u.equals("B1")) return 100;
        if (u.contains("B1") || u.contains("NIIMBOT")) return 80;
        if (u.contains("PRINTER") || u.contains("POS") || u.contains("MTP")
                || u.contains("RPP") || u.contains("XP-") || u.contains("GP-")
                || u.contains("58") || u.contains("ESC")) return 50;
        return 0;
    }

    private void closeActiveStreams() {
        connected = false;
        InputStream i = this.in; this.in = null;
        OutputStream o = this.out; this.out = null;
        BluetoothSocket s = this.socket; this.socket = null;
        if (i != null) { try { i.close(); } catch (Exception ignored) {} }
        if (o != null) { try { o.close(); } catch (Exception ignored) {} }
        if (s != null) { try { s.close(); } catch (Exception ignored) {} }
    }

    /** 溫和中斷連線：立即中止尚未完成的 connect()；若正在印出收據，則待本張收據送完後自動斷線，避免截斷紙張且不阻塞 UI。 */
    public void disconnect() {
        pendingDisconnect = true;
        BluetoothSocket cs = this.connectingSocket;
        if (cs != null) closeQuiet(cs);
        if (!printing) {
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
        if (in == null) return;
        try {
            byte[] tmp = new byte[64];
            while (in.available() > 0) {
                if (in.read(tmp, 0, Math.min(tmp.length, in.available())) <= 0) break;
            }
        } catch (Exception ignored) {}
    }

    private byte[] readReply(long timeoutMs) throws IOException {
        if (in == null) return new byte[0];
        long deadline = System.currentTimeMillis() + timeoutMs;
        byte[] tmp = new byte[64];
        while (System.currentTimeMillis() < deadline) {
            if (!connected) throw new IOException("本機藍牙已斷線");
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

    private boolean isNiimbotB1() {
        String u = deviceName == null ? "" : deviceName.toUpperCase(Locale.US);
        return u.startsWith("B1-") || u.equals("B1") || u.contains("NIIMBOT");
    }

    private void sendB1HardwareDensity(int density) {
        if (!isConnected() || !isNiimbotB1()) return;
        int d = Math.max(1, Math.min(5, density));
        int chk = 0x21 ^ 0x01 ^ d;
        byte[] pkt = new byte[]{0x55, 0x55, 0x21, 0x01, (byte) d, (byte) chk, (byte) 0xAA, (byte) 0xAA};
        try {
            drainInput();
            out.write(pkt);
            out.flush();
            readReply(180);
            sleepQuiet(30);
            drainInput();
        } catch (Exception e) {
            Log.w(TAG, "B1 SetDensity ignored: " + e.getMessage());
        }
    }

    public static byte[] encodeEscPosBitmap(Bitmap bmp) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int xOff = (w - HEAD_DOTS) / 2;

        ByteArrayOutputStream bo = new ByteArrayOutputStream(h * ROW_BYTES + 128);
        bo.write(0x1B); bo.write('@');
        bo.write(0x1B); bo.write('a'); bo.write(1);

        int[] stripPixels = new int[w * BAND_MAX_ROWS];
        byte[] bandBuf = new byte[BAND_MAX_ROWS * ROW_BYTES];

        int y0 = 0;
        while (y0 < h) {
            int bh = Math.min(BAND_MAX_ROWS, h - y0);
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

        bo.write(0x1B); bo.write('d'); bo.write(4);
        bo.write(0x1D); bo.write('V'); bo.write(66); bo.write(0);
        return bo.toByteArray();
    }

    public synchronized void printBitmap(Bitmap bmp, String savedAddress, int density, StatusListener cb) throws IOException {
        byte[] payload = encodeEscPosBitmap(bmp);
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
                        connect(savedAddress, cb);
                    } else {
                        wasAlreadyConnected = true;
                    }
                    sendB1HardwareDensity(density);
                    sendEscPosPayload(payload, cb);
                    return;
                } catch (IOException e) {
                    firstErr = e;
                    if (!wasAlreadyConnected || (e.getMessage() != null && (e.getMessage().contains("缺紙") || e.getMessage().contains("上蓋")))) {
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
                closeActiveStreams();
            }
        }
    }

    private void sendEscPosPayload(byte[] payload, StatusListener cb) throws IOException {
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
