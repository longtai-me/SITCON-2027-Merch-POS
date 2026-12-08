package org.sitcon.merch.b1;

import android.graphics.Bitmap;

import java.io.ByteArrayOutputStream;

/**
 * 384 dots（58mm）黑白點陣圖 → 標準商業 ESC/POS（GS v 0 逐帶），NB55 主機端與 Android 收銀端共用。
 * 逐 256 列處理以壓低記憶體（超長總報表不 OOM）。核心 {@link #encode(int, int, RowSource)} 為純 Java，可於 JVM 單元測試。
 */
public final class EscPosRaster {
    private EscPosRaster() {}

    public static final int HEAD_DOTS = 384;
    public static final int ROW_BYTES = HEAD_DOTS / 8; // 48
    public static final int BAND_ROWS = 256;
    /** BLE 直連 B1 用的點陣帶高度：B1 的 BLE 沒有流量控制，收銀端每送完一帶就以 DLE EOT 等回覆（實機驗證 24 列 = 1152 B）。 */
    public static final int BLE_BAND_ROWS = 24;

    /** 依序提供 ARGB 像素列：將第 y0 列起共 rows 列寫入 dst（每列寬 w）。 */
    public interface RowSource {
        void getRows(int[] dst, int y0, int rows);
    }

    public static byte[] encode(final Bitmap bmp) {
        return encode(bmp, BAND_ROWS);
    }

    public static byte[] encode(final Bitmap bmp, int bandRows) {
        final int w = bmp.getWidth();
        return encode(w, bmp.getHeight(), bandRows, new RowSource() {
            @Override public void getRows(int[] dst, int y0, int rows) {
                bmp.getPixels(dst, 0, w, 0, y0, w, rows);
            }
        });
    }

    /** B1 蜂鳴（ESC B）不在此附加：須連線後確認對方是 B1 才送，見 {@link B1Protocol#escBeepOnce()}。 */
    public static byte[] encode(int w, int h, RowSource src) {
        return encode(w, h, BAND_ROWS, src);
    }

    public static byte[] encode(int w, int h, int bandRows, RowSource src) {
        if (bandRows < 1 || bandRows > BAND_ROWS) throw new IllegalArgumentException("bandRows");
        int xOff = (w - HEAD_DOTS) / 2;
        ByteArrayOutputStream bo = new ByteArrayOutputStream(h * ROW_BYTES + 128);
        // ESC @（初始化；B1 ESC/POS 韌體同時切換為連續收據紙模式）＋ ESC a 1（置中）
        bo.write(0x1B); bo.write('@');
        bo.write(0x1B); bo.write('a'); bo.write(1);

        int[] strip = new int[w * bandRows];
        byte[] band = new byte[bandRows * ROW_BYTES];
        int y0 = 0;
        while (y0 < h) {
            int bh = Math.min(bandRows, h - y0);
            src.getRows(strip, y0, bh);
            for (int row = 0; row < bh; row++) {
                int rowStart = row * w;
                int outRow = row * ROW_BYTES;
                for (int bx = 0; bx < ROW_BYTES; bx++) {
                    int bits = 0;
                    for (int bit = 0; bit < 8; bit++) {
                        int sx = bx * 8 + bit + xOff;
                        if (sx >= 0 && sx < w) {
                            int px = strip[rowStart + sx];
                            int lum = (((px >> 16) & 0xFF) * 299 + ((px >> 8) & 0xFF) * 587 + (px & 0xFF) * 114) / 1000;
                            if (lum < 128) bits |= (0x80 >> bit);
                        }
                    }
                    band[outRow + bx] = (byte) bits;
                }
            }
            bo.write(0x1D); bo.write('v'); bo.write('0'); bo.write(0);
            bo.write(ROW_BYTES & 0xFF); bo.write((ROW_BYTES >> 8) & 0xFF);
            bo.write(bh & 0xFF); bo.write((bh >> 8) & 0xFF);
            bo.write(band, 0, bh * ROW_BYTES);
            y0 += bh;
        }

        // 標準商用結尾：ESC d 4（B1 會吸收）＋ GS V 66 0（裁切／送出列印）
        bo.write(0x1B); bo.write('d'); bo.write(4);
        bo.write(0x1D); bo.write('V'); bo.write(66); bo.write(0);
        return bo.toByteArray();
    }

    /** B1 韌體 ESC J 的待送空白上限（pending_blank 最多 600 點，超過會被截掉）。 */
    static final int MAX_FEED_RUN = 600;

    public static byte[] encodeForBle(final Bitmap bmp) {
        final int w = bmp.getWidth();
        return encodeForBle(w, bmp.getHeight(), new RowSource() {
            @Override public void getRows(int[] dst, int y0, int rows) {
                bmp.getPixels(dst, 0, w, 0, y0, w, rows);
            }
        });
    }

    /**
     * BLE 直連 B1 用：{@link #BLE_BAND_ROWS} 列一帶，且中間的整段空白列（後面還有內容）改成 ESC J n 走紙。
     * B1 韌體把 ESC J 累積成待送空白、在下一個 GS v 0 之前補上，與送出等量空白點陣完全相同；
     * 收據底部的空白仍以點陣送出（韌體收尾會吸收一部分走紙，改指令會讓底部留白變短）。實機測試收據少 33% 資料量。
     */
    public static byte[] encodeForBle(int w, int h, RowSource src) {
        return encodeRowsForBle(pack(w, h, src), 0, h, PART_FULL, false);
    }

    /** {@link #encodeRowsForBle} 的分段：整張收據、只有收據頭（預先暫存在 B1）、收據頭以下的本體。 */
    public static final int PART_FULL = 0, PART_HEAD = 1, PART_BODY = 2;

    /** Bitmap 轉成 1-bit 列資料（每列 48 bytes），供 {@link #encodeRowsForBle} 與 {@link #headHash} 使用。 */
    public static byte[] packRows(final Bitmap bmp) {
        final int w = bmp.getWidth();
        return pack(w, bmp.getHeight(), new RowSource() {
            @Override public void getRows(int[] dst, int y0, int rows) {
                bmp.getPixels(dst, 0, w, 0, y0, w, rows);
            }
        });
    }

    public static byte[] packRows(int w, int h, RowSource src) {
        return pack(w, h, src);
    }

    /** B1 BLE 直連一次送出的列數上限：B1 列緩衝 800 列、滿 720 列會提早開印（實機會整張重印），每段留足餘裕。 */
    public static final int B1_JOB_ROWS = 600;

    /**
     * 把超過 {@link #B1_JOB_ROWS} 的文件（報表）切成多段 [y0, y1)，每段各自是一張完整工作、印完再送下一段。
     * 切點落在後半段「最長的整列空白」：前一段只留 1 列空白，其餘空白放在下一段開頭——接續段開印前倒退走紙，
     * 齒輪回差讓頭幾列紙還沒前進，若一開頭就是字，字的上緣會被疊掉。找不到空白才硬切。
     */
    public static java.util.List<int[]> splitForB1(byte[] rows, int h) {
        java.util.List<int[]> out = new java.util.ArrayList<int[]>();
        int y0 = 0;
        while (y0 < h) {
            int end = Math.min(h, y0 + B1_JOB_ROWS);
            if (end < h) {
                int lo = y0 + B1_JOB_ROWS / 2;
                int best = -1, bestLen = 0;
                for (int r = lo; r < end; ) {
                    if (!isBlank(rows, r)) { r++; continue; }
                    int a = r;
                    while (r < h && isBlank(rows, r)) r++;   // 空白可延伸到下一段
                    if (r - a > bestLen) { bestLen = r - a; best = a; }
                }
                if (best >= 0) end = best + 1;
            }
            out.add(new int[] {y0, end});
            y0 = end;
        }
        while (out.size() > 1) {
            int[] last = out.get(out.size() - 1);
            boolean allBlank = true;
            for (int r = last[0]; r < last[1]; r++) {
                if (!isBlank(rows, r)) { allBlank = false; break; }
            }
            if (allBlank) out.remove(out.size() - 1);
            else break;
        }
        return out;
    }

    /** 收據頭（前 headRows 列）的識別碼：B1 暫存的頭與這張收據的頭逐點相同時才只送本體。 */
    public static String headHash(byte[] rows, int headRows) {
        java.util.zip.CRC32 c = new java.util.zip.CRC32();
        c.update(rows, 0, headRows * ROW_BYTES);
        return headRows + "-" + Long.toHexString(c.getValue());
    }

    /**
     * 將 [y0, y1) 列編成 BLE 直連 B1 的 ESC/POS。
     * part = PART_HEAD：不切紙、尾端空白也改成 ESC J（後面會接本體）；B1 以 ESC h 1 暫存，結帳後只送本體。
     * z = true：點陣帶改用 B1 receipt 韌體的 GS ( Z（與上一列 XOR 後的零值游程），文字收據約剩 40%；舊韌體不認得，
     * 收銀端須先以 ESC h 2 確認韌體有回覆才可使用。
     */
    public static byte[] encodeRowsForBle(byte[] rows, int y0, int y1, int part, boolean z) {
        int h = y1;
        ByteArrayOutputStream bo = new ByteArrayOutputStream((y1 - y0) * ROW_BYTES / 2 + 128);
        bo.write(0x1B); bo.write('@');
        bo.write(0x1B); bo.write('a'); bo.write(1);
        int y = y0, bandStart = -1;
        int forceRasterUntil = y0;
        while (y < h) {
            if (y >= forceRasterUntil && isBlank(rows, y)) {
                int end = y;
                while (end < h && isBlank(rows, end)) end++;
                if ((end < h || part == PART_HEAD) && end - y >= 2) {
                    if (bandStart >= 0) { writeBand(bo, rows, bandStart, y - bandStart, z); bandStart = -1; }
                    int n = Math.min(end - y, MAX_FEED_RUN);
                    for (int k = n; k > 0; k -= 255) { bo.write(0x1B); bo.write('J'); bo.write(Math.min(k, 255)); }
                    y += n;
                    forceRasterUntil = end; // 超過上限的剩餘空白照送點陣
                    continue;
                }
            }
            if (bandStart < 0) bandStart = y;
            y++;
            if (y - bandStart == BLE_BAND_ROWS) { writeBand(bo, rows, bandStart, BLE_BAND_ROWS, z); bandStart = -1; }
        }
        if (bandStart >= 0) writeBand(bo, rows, bandStart, h - bandStart, z);
        if (part != PART_HEAD) {
            bo.write(0x1B); bo.write('d'); bo.write(4);
            bo.write(0x1D); bo.write('V'); bo.write(66); bo.write(0);
        }
        return bo.toByteArray();
    }

    private static boolean isBlank(byte[] rows, int y) {
        for (int i = y * ROW_BYTES, e = i + ROW_BYTES; i < e; i++) if (rows[i] != 0) return false;
        return true;
    }

    private static void writeBand(ByteArrayOutputStream bo, byte[] rows, int y0, int bh, boolean z) {
        if (z) { writeZBand(bo, rows, y0, bh); return; }
        writeBand(bo, rows, y0, bh);
    }

    /** GS ( Z pL pH：每列與上一列 XOR（帶內第一列與 0），再編成 0x80|n = n+1 個 0、n = 其後 n+1 個原樣位元組。 */
    static void writeZBand(ByteArrayOutputStream bo, byte[] rows, int y0, int bh) {
        int n = bh * ROW_BYTES, base = y0 * ROW_BYTES;
        byte[] d = new byte[n];
        for (int i = 0; i < n; i++) d[i] = (byte) (rows[base + i] ^ (i >= ROW_BYTES ? rows[base + i - ROW_BYTES] : 0));
        ByteArrayOutputStream zb = new ByteArrayOutputStream(n / 2 + 16);
        for (int k = 0; k < n; ) {
            int e = k;
            if (d[k] == 0) {
                while (e < n && d[e] == 0 && e - k < 128) e++;
                zb.write(0x80 | (e - k - 1));
            } else {
                while (e < n && e - k < 128 && !(d[e] == 0 && e + 1 < n && d[e + 1] == 0)) e++;
                zb.write(e - k - 1);
                zb.write(d, k, e - k);
            }
            k = e;
        }
        int plen = zb.size();
        if (5 + plen >= 8 + n) {
            writeBand(bo, rows, y0, bh);
            return;
        }
        bo.write(0x1D); bo.write('('); bo.write('Z'); bo.write(plen & 0xFF); bo.write((plen >> 8) & 0xFF);
        bo.write(zb.toByteArray(), 0, plen);
    }

    private static void writeBand(ByteArrayOutputStream bo, byte[] rows, int y0, int bh) {
        bo.write(0x1D); bo.write('v'); bo.write('0'); bo.write(0);
        bo.write(ROW_BYTES); bo.write(0);
        bo.write(bh & 0xFF); bo.write((bh >> 8) & 0xFF);
        bo.write(rows, y0 * ROW_BYTES, bh * ROW_BYTES);
    }

    /** 整張圖轉成 1-bit 列資料（每列 48 bytes，置中裁切 384 dots）。 */
    private static byte[] pack(int w, int h, RowSource src) {
        int xOff = (w - HEAD_DOTS) / 2;
        byte[] out = new byte[h * ROW_BYTES];
        int[] strip = new int[w * BAND_ROWS];
        for (int y0 = 0; y0 < h; y0 += BAND_ROWS) {
            int bh = Math.min(BAND_ROWS, h - y0);
            src.getRows(strip, y0, bh);
            for (int row = 0; row < bh; row++) {
                int rowStart = row * w, outRow = (y0 + row) * ROW_BYTES;
                for (int bx = 0; bx < ROW_BYTES; bx++) {
                    int bits = 0;
                    for (int bit = 0; bit < 8; bit++) {
                        int sx = bx * 8 + bit + xOff;
                        if (sx >= 0 && sx < w) {
                            int px = strip[rowStart + sx];
                            int lum = (((px >> 16) & 0xFF) * 299 + ((px >> 8) & 0xFF) * 587 + (px & 0xFF) * 114) / 1000;
                            if (lum < 128) bits |= (0x80 >> bit);
                        }
                    }
                    out[outRow + bx] = (byte) bits;
                }
            }
        }
        return out;
    }
}
