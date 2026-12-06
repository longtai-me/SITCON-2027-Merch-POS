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
}
