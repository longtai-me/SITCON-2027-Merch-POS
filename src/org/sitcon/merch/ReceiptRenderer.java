package org.sitcon.merch;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Typeface;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** SITCON 2027 紀念品攤位 58mm（384 dots）熱感紙收據與結帳報表繪製器。 */
public class ReceiptRenderer {
    static final int W = 384, M = 8, INDENT = M + 12;

    final Canvas c;
    final Bitmap bmp;
    int y = 0;
    final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    /**
     * 文件（報表）模式：細體字加假粗體。熱感紙上 1 點寬的筆畫加熱不足會印得很淡，
     * 報表細項（17–19 px 細體）因此越往後越不清楚（NB55 與 B1 皆然）。
     */
    boolean docMode = false;

    private ReceiptRenderer() { this(2400); }

    private ReceiptRenderer(int maxH) {
        this(maxH, false);
    }

    private ReceiptRenderer(int maxH, boolean measureOnly) {
        if (measureOnly) {
            bmp = null;
            c = null;
        } else {
            bmp = Bitmap.createBitmap(W, Math.max(1, maxH), Bitmap.Config.ARGB_8888);
            bmp.eraseColor(Color.WHITE);
            c = new Canvas(bmp);
        }
        p.setColor(Color.BLACK);
    }

    public static Bitmap render(Db.Order o, String copyLabel, String title, String footer, Bitmap logo, boolean testWatermark) {
        return render(o, copyLabel, title, footer, logo, testWatermark, Printer.DEFAULT_DENSITY);
    }

    public static Bitmap render(Db.Order o, String copyLabel, String title, String footer, Bitmap logo, boolean testWatermark, int density) {
        return render(o, copyLabel, title, footer, logo, testWatermark, density, null);
    }

    /**
     * headOut[0] 收到「收據頭」高度：Logo／標題／聯別，與訂單內容無關（單號以上）。
     * B1 BLE 直連可在結帳前先把這段送進 B1 暫存（ESC h），結帳後只送其下的本體。
     */
    public static Bitmap render(Db.Order o, String copyLabel, String title, String footer, Bitmap logo, boolean testWatermark, int density, int[] headOut) {
        int footerLines = (footer != null && footer.length() > 0) ? (footer.split("\n").length + 2) : 1;
        int estH = Math.max(1200, Math.min(16000, o.lines.size() * 84 + footerLines * 32 + 760));
        ReceiptRenderer x = new ReceiptRenderer(estH);
        Bitmap out = null;
        try {
            x.y = 0;
            if (logo != null) {
                x.c.drawBitmap(logo, (W - logo.getWidth()) / 2f, x.y, null);
                x.y += logo.getHeight() + 6;
            } else if (title != null && title.length() > 0) {
                x.center(title, 26, true);
                x.y += 4;
            }
            x.center("紀念品購買明細", 32, true);
            if (copyLabel != null && copyLabel.length() > 0) x.center("（" + copyLabel + "）", 20, false);
            x.y += 4;
            if (headOut != null) headOut[0] = x.y;
            x.kv("單號", o.no, 22, true);
            x.kv("時間", new SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.TAIWAN).format(new Date(o.ts)), 20, false);
            x.dash();

            String lastCat = null;
            int totalQty = 0;
            for (Db.Line l : o.lines) {
                totalQty += l.qty;
                if (l.cat.length() > 0 && !l.cat.equals(lastCat)) {
                    if (lastCat != null) x.y += 6;
                    x.leftAt(M, "【" + l.cat + "】", 19, true);
                    x.y += 2;
                }
                lastCat = l.cat;
                int itemX = l.cat.length() > 0 ? INDENT : M;
                x.kvAt(itemX, l.name, "$" + fmt(l.amount()), 23, false);
                if (l.qty != 1) {
                    x.y -= 2;
                    x.leftAt(itemX, "$" + fmt(l.price) + " × " + l.qty, 19, false);
                }
                x.y += 3;
            }

            x.solid();
            if (o.discount > 0 || (o.couponCode != null && o.couponCode.length() > 0)) {
                x.kvAt(M, "小計（共 " + totalQty + " 件）", "$" + fmt(o.subtotal), 21, false);
                String dLbl = (o.couponCode != null && o.couponCode.length() > 0)
                        ? ("折扣碼 " + o.couponCode)
                        : "折扣優惠";
                x.kvAt(M, dLbl, "-$" + fmt(o.discount), 21, false);
            } else {
                x.kvAt(M, "商品件數", "共 " + totalQty + " 件", 20, false);
            }
            x.kvFit("合計", "NT$ " + fmt(o.total), 32, 22, true);
            x.kvAt(M, "付款方式", o.method, 22, false);
            if ("現金".equals(o.method) && o.paid > 0) {
                x.kvAt(M, "實收金額", "$" + fmt(o.paid), 21, false);
                x.kvAt(M, "找零", "$" + fmt(o.changeAmt), 23, true);
            } else if ("轉帳".equals(o.method) && o.transferAccount != null && o.transferAccount.length() > 0) {
                x.kvAt(M, "轉帳帳戶", o.transferAccount, 20, false);
            } else if ("LINE Pay".equals(o.method) && o.transferAccount != null && o.transferAccount.length() > 0) {
                x.kvAt(M, "交易編號", o.transferAccount, 20, false);
            }
            if (o.cashier.length() > 0) x.kvAt(M, "攤位人員", o.cashier, 20, false);
            if (o.note.length() > 0) x.wrap("備註：" + o.note, 20);
            x.dash();
            if (footer != null && footer.length() > 0) x.wrapCenter(footer, 18);
            if (o.voided) {
                x.y += 8;
                x.box("作　廢", 44);
                if (o.voidReason.length() > 0) x.center("原因：" + o.voidReason, 20, false);
                if (o.voidBy != null && o.voidBy.length() > 0) x.center("作廢人員：" + o.voidBy, 18, false);
            }
            x.y += 4;
            int outH = Math.max(1, Math.min(x.y, x.bmp.getHeight()));
            out = Bitmap.createBitmap(x.bmp, 0, 0, W, outH);
            applyInkDensity(out, density);
            if (testWatermark) applyWatermark(out, "測試");
            return out;
        } finally {
            if (x.bmp != out && !x.bmp.isRecycled()) x.bmp.recycle();
        }
    }

    public static Bitmap renderDoc(java.util.List<Object[]> ops, Bitmap logo, boolean testWatermark) {
        return renderDoc(ops, logo, testWatermark, Printer.DEFAULT_DENSITY);
    }

    private static void drawDocOps(ReceiptRenderer x, java.util.List<Object[]> ops, Bitmap logo, int maxHeightLimit) {
        x.y = 0;
        if (logo != null) {
            if (x.c != null) x.c.drawBitmap(logo, (W - logo.getWidth()) / 2f, x.y, null);
            x.y += logo.getHeight() + 6;
        }
        int lastSolidIdx = -1;
        for (int i = ops.size() - 1; i >= 0; i--) {
            if ("solid".equals(ops.get(i)[0])) { lastSolidIdx = i; break; }
        }
        boolean truncated = false;
        for (int i = 0; i < ops.size(); i++) {
            if (!truncated && lastSolidIdx > i && x.y > maxHeightLimit - 420) {
                x.wrap("（細項過多已截斷，完整明細請匯出 CSV）", 18);
                truncated = true;
                i = lastSolidIdx - 1;
                continue;
            }
            Object[] o = ops.get(i);
            String k = (String) o[0];
            if (k.equals("center")) x.center((String) o[1], docSize(o[2]), (Boolean) o[3]);
            else if (k.equals("left")) x.left((String) o[1], docSize(o[2]));
            else if (k.equals("kv")) x.kv((String) o[1], (String) o[2], docSize(o[3]), (Boolean) o[4]);
            else if (k.equals("wrap")) x.wrap((String) o[1], docSize(o[2]));
            else if (k.equals("dash")) x.dash();
            else if (k.equals("solid")) x.solid();
            else if (k.equals("gap")) x.y += ((Number) o[1]).intValue();
            if (x.y > maxHeightLimit - 40) break;
        }
        x.y += 4;
    }

    /** 文件最小字級：17→19、18/19→20，其餘不變（量測與繪製一致）。 */
    static float docSize(Object n) {
        float s = ((Number) n).floatValue();
        return s < 20f ? Math.min(20f, s + 2f) : s;
    }

    public static Bitmap renderDoc(java.util.List<Object[]> ops, Bitmap logo, boolean testWatermark, int density) {
        final int MAX_DOC_H = 24000;
        // 兩階段零複製渲染：先無點陣圖量測精確高度，再單次配置目標 Bitmap（消除 37MB×2 雙份峰值）
        ReceiptRenderer m = new ReceiptRenderer(0, true);
        m.docMode = true;
        drawDocOps(m, ops, logo, MAX_DOC_H);
        int exactH = Math.max(1, Math.min(m.y, MAX_DOC_H));

        ReceiptRenderer x = new ReceiptRenderer(exactH, false);
        x.docMode = true;
        try {
            drawDocOps(x, ops, logo, MAX_DOC_H);
            applyInkDensity(x.bmp, density);
            if (testWatermark) applyWatermark(x.bmp, "測試");
            return x.bmp;
        } catch (RuntimeException e) {
            if (x.bmp != null && !x.bmp.isRecycled()) x.bmp.recycle();
            throw e;
        }
    }

    /**
     * 依 1..5 級墨水濃度將抗鋸齒灰階收據轉為純 1-bit 黑白點陣：
     * - 低濃度（1/2）收緊二值化門檻，消除抗鋸齒肥邊，並僅對粗筆畫內部（非細筆畫邊緣）減熱防糊，讓中文字極度銳利。
     * - 標準（3）維持清晰實心筆畫；高濃度（4/5）放寬門檻加粗筆畫，適合淡色熱感紙。
     */
    public static void applyInkDensity(Bitmap bmp, int density) {
        if (bmp == null) return;
        int d = Math.max(1, Math.min(5, density));
        int w = bmp.getWidth(), h = bmp.getHeight();
        if (w <= 0 || h <= 0) return;

        int threshold;
        switch (d) {
            case 1: threshold = 58; break;   // 極淡銳利（僅留筆畫核心，不肥邊）
            case 2: threshold = 88; break;   // 偏淡清晰（推薦熱感紙預設）
            case 3: threshold = 118; break;  // 標準
            case 4: threshold = 158; break;  // 偏濃
            default: threshold = 202; break; // 極濃
        }

        final int STRIP = 256;
        int[] px = new int[w * (STRIP + 2)];
        boolean[] blk = new boolean[w * (STRIP + 2)];
        int[] outPx = new int[w * STRIP];
        int[] savedTopRow = new int[w];
        boolean hasSavedTop = false;

        for (int y0 = 0; y0 < h; y0 += STRIP) {
            int stripH = Math.min(STRIP, h - y0);
            int srcTop = Math.max(0, y0 - 1);
            int srcBot = Math.min(h, y0 + stripH + 1);
            int srcH = srcBot - srcTop;
            int offY = y0 - srcTop;

            bmp.getPixels(px, 0, w, 0, srcTop, w, srcH);
            if (hasSavedTop && offY == 1) {
                System.arraycopy(savedTopRow, 0, px, 0, w);
            }
            if (y0 + stripH < h) {
                System.arraycopy(px, (offY + stripH - 1) * w, savedTopRow, 0, w);
                hasSavedTop = true;
            }
            int nPix = w * srcH;
            for (int i = 0; i < nPix; i++) {
                int c = px[i];
                int lum = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000;
                blk[i] = lum < threshold;
            }

            for (int sy = 0; sy < stripH; sy++) {
                int gy = y0 + sy;
                int srcRow = (sy + offY) * w;
                int dstRow = sy * w;
                for (int x = 0; x < w; x++) {
                    int si = srcRow + x;
                    boolean isBlk = blk[si];
                    if (d <= 2) {
                        if (isBlk && gy > 0 && gy < h - 1 && x > 0 && x < w - 1) {
                            if (blk[si - 1] && blk[si + 1] && blk[si - w] && blk[si + w]) {
                                boolean lighten = (d == 1)
                                        ? (((x + gy) & 1) == 1)
                                        : ((x & 1) == 1 && (gy & 1) == 1);
                                if (lighten) isBlk = false;
                            }
                        }
                    } else if (d == 5) {
                        if (!isBlk && x > 0 && blk[si - 1]) {
                            int c = px[si];
                            int lum = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000;
                            if (lum < 230) isBlk = true;
                        }
                    }
                    outPx[dstRow + x] = isBlk ? Color.BLACK : Color.WHITE;
                }
            }
            bmp.setPixels(outPx, 0, w, 0, y0, w, stripH);
        }
    }

    public static void applyWatermark(Bitmap bmp, String label) {
        if (bmp == null || label == null || label.length() == 0) return;
        int w = bmp.getWidth(), h = bmp.getHeight();
        if (w <= 0 || h <= 0) return;

        Paint mp = new Paint(Paint.ANTI_ALIAS_FLAG);
        mp.setColor(Color.BLACK);
        mp.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        mp.setTextSize(128f);
        mp.setTextAlign(Paint.Align.CENTER);
        mp.setLetterSpacing(0.12f);

        Paint.FontMetrics fm = mp.getFontMetrics();
        float yOff = -(fm.ascent + fm.descent) / 2f;

        int stepY = 270;
        int startY = h < 320 ? (h / 2) : 175;
        final int STRIP = 256;
        final int PAD = 2;
        int maxSrcH = STRIP + PAD * 2;
        Bitmap mask = Bitmap.createBitmap(w, maxSrcH, Bitmap.Config.ALPHA_8);
        Canvas mc = new Canvas(mask);
        java.nio.ByteBuffer mBuf = java.nio.ByteBuffer.allocate(w * maxSrcH);
        int[] px = new int[w * maxSrcH];
        boolean[] fg = new boolean[w * maxSrcH];
        int[] outPx = new int[w * STRIP];
        int[] savedTopRows = new int[w * PAD];
        int savedTopCount = 0;

        try {
            for (int y0 = 0; y0 < h; y0 += STRIP) {
                int stripH = Math.min(STRIP, h - y0);
                int srcTop = Math.max(0, y0 - PAD);
                int srcBot = Math.min(h, y0 + stripH + PAD);
                int srcH = srcBot - srcTop;
                int offY = y0 - srcTop;

                mask.eraseColor(Color.TRANSPARENT);
                for (int cy = startY; cy < h - 40 || cy == startY; cy += stepY) {
                    if (cy + 200 >= srcTop && cy - 200 <= srcBot) {
                        mc.save();
                        mc.translate(w / 2f, cy - srcTop);
                        mc.rotate(-28f);
                        mc.drawText(label, 0, yOff, mp);
                        mc.restore();
                    }
                    if (h < 320) break;
                }
                mBuf.clear();
                mask.copyPixelsToBuffer(mBuf);
                byte[] mBytes = mBuf.array();

                bmp.getPixels(px, 0, w, 0, srcTop, w, srcH);
                if (savedTopCount > 0 && offY > 0) {
                    int restoreRows = Math.min(savedTopCount, offY);
                    int srcOffset = (savedTopCount - restoreRows) * w;
                    int dstOffset = (offY - restoreRows) * w;
                    System.arraycopy(savedTopRows, srcOffset, px, dstOffset, restoreRows * w);
                }
                if (y0 + stripH < h) {
                    int keepRows = Math.min(PAD, stripH);
                    System.arraycopy(px, (offY + stripH - keepRows) * w, savedTopRows, 0, keepRows * w);
                    savedTopCount = keepRows;
                }
                int nPix = w * srcH;
                for (int i = 0; i < nPix; i++) {
                    int c = px[i];
                    int lum = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000;
                    fg[i] = lum < 210;
                }

                for (int sy = 0; sy < stripH; sy++) {
                    int gy = y0 + sy;
                    int srcRow = (sy + offY) * w;
                    int dstRow = sy * w;
                    for (int x = 0; x < w; x++) {
                        int idx = srcRow + x;
                        int outColor = px[idx];
                        if ((mBytes[idx] & 0xFF) >= 128) {
                            boolean nearFg = fg[idx]
                                    || (x > 0 && fg[idx - 1]) || (x + 1 < w && fg[idx + 1])
                                    || (gy > 0 && fg[idx - w]) || (gy + 1 < h && fg[idx + w]);
                            if (!nearFg) {
                                boolean edge = (x < 2 || x >= w - 2 || gy < 2 || gy >= h - 2)
                                        || (mBytes[idx - 2] & 0xFF) < 128 || (mBytes[idx + 2] & 0xFF) < 128
                                        || (mBytes[idx - 2 * w] & 0xFF) < 128 || (mBytes[idx + 2 * w] & 0xFF) < 128;
                                boolean dot = edge ? (((x + gy) & 1) == 0) : ((x & 1) == 0 && (gy & 1) == 0);
                                if (dot) outColor = Color.BLACK;
                            }
                        }
                        outPx[dstRow + x] = outColor;
                    }
                }
                bmp.setPixels(outPx, 0, w, 0, y0, w, stripH);
            }
        } finally {
            mask.recycle();
        }
    }

    static String fmt(int n) { return String.format(Locale.US, "%,d", n); }

    void font(float size, boolean bold) {
        p.setTextSize(size);
        p.setTypeface(Typeface.create(Typeface.SANS_SERIF, bold ? Typeface.BOLD : Typeface.NORMAL));
        p.setFakeBoldText(docMode && !bold);
    }

    float base(float size) { Paint.FontMetrics fm = p.getFontMetrics(); return -fm.ascent + (size * 1.3f - (fm.descent - fm.ascent)) / 2f; }

    void center(String s, float size, boolean bold) {
        font(size, bold); p.setTextAlign(Paint.Align.CENTER);
        if (c != null) c.drawText(fit(s, W - 2 * M), W / 2f, y + base(size), p);
        y += Math.round(size * 1.3f);
    }

    /** 補償全形左括號（如【、（、「）字型內建左側留白，讓視覺墨水邊緣精準貼齊目標欄位。 */
    float opticalLeftX(String s, float targetX) {
        if (s == null || s.length() == 0) return targetX;
        char ch = s.charAt(0);
        if (ch == '【' || ch == '（' || ch == '「' || ch == '『' || ch == '〔') {
            android.graphics.Rect r = new android.graphics.Rect();
            p.getTextBounds(s, 0, 1, r);
            if (r.left > 0) return Math.max(0f, targetX - r.left);
        }
        return targetX;
    }

    void left(String s, float size) {
        if (s != null && s.startsWith("  ")) {
            leftAt(INDENT, s.trim(), size, false);
        } else {
            leftAt(M, s == null ? "" : s, size, false);
        }
    }

    void leftAt(float xPos, String s, float size, boolean bold) {
        font(size, bold); p.setTextAlign(Paint.Align.LEFT);
        if (c != null) {
            float drawX = opticalLeftX(s, xPos);
            c.drawText(fit(s, W - M - drawX), drawX, y + base(size), p);
        }
        y += Math.round(size * 1.3f);
    }

    void kv(String k, String v, float size, boolean bold) {
        if (k != null && k.startsWith("  ")) {
            kvAt(INDENT, k.trim(), v, size, bold);
        } else {
            kvAt(M, k == null ? "" : k, v, size, bold);
        }
    }

    void kvAt(float xPos, String k, String v, float size, boolean bold) {
        font(size, bold);
        if (c != null) {
            float vw = p.measureText(v);
            p.setTextAlign(Paint.Align.RIGHT);
            c.drawText(v, W - M, y + base(size), p);
            p.setTextAlign(Paint.Align.LEFT);
            float drawX = opticalLeftX(k, xPos);
            c.drawText(fit(k, Math.max(20f, W - M - drawX - vw - 12f)), drawX, y + base(size), p);
        }
        y += Math.round(size * 1.3f);
    }

    /** 左右對齊且自動微調字級，確保重要欄位（如合計金額）絕不被截斷成「…」。 */
    void kvFit(String k, String v, float size, float minSize, boolean bold) {
        float s = size;
        float maxW = W - 2 * M;
        while (s > minSize) {
            font(s, bold);
            if (p.measureText(k) + 12f + p.measureText(v) <= maxW) break;
            s -= 2f;
        }
        kvAt(M, k, v, s, bold);
    }

    void wrap(String s, float size) {
        font(size, false); p.setTextAlign(Paint.Align.LEFT);
        for (String para : s.split("\n")) {
            int st = 0;
            while (st < para.length()) {
                int n = p.breakText(para, st, para.length(), true, W - 2 * M, null);
                if (n <= 0) n = 1;
                if (c != null) c.drawText(para, st, st + n, M, y + base(size), p);
                y += Math.round(size * 1.3f);
                st += n;
            }
        }
    }

    void wrapCenter(String s, float size) {
        font(size, false); p.setTextAlign(Paint.Align.CENTER);
        for (String para : s.split("\n")) {
            int st = 0;
            while (st < para.length()) {
                int n = p.breakText(para, st, para.length(), true, W - 2 * M, null);
                if (n <= 0) n = 1;
                if (c != null) c.drawText(para, st, st + n, W / 2f, y + base(size), p);
                y += Math.round(size * 1.3f);
                st += n;
            }
        }
    }

    String fit(String s, float w) {
        if (p.measureText(s) <= w) return s;
        int n = p.breakText(s, true, w - p.measureText("…"), null);
        return s.substring(0, Math.max(0, n)) + "…";
    }

    void dash() {
        y += 6;
        if (c != null) {
            Paint d = new Paint(); d.setColor(Color.BLACK); d.setStrokeWidth(2);
            d.setPathEffect(new DashPathEffect(new float[]{8, 6}, 0));
            c.drawLine(M, y, W - M, y, d);
        }
        y += 10;
    }

    void solid() {
        y += 6;
        if (c != null) {
            Paint d = new Paint(); d.setColor(Color.BLACK); d.setStrokeWidth(3);
            c.drawLine(M, y, W - M, y, d);
        }
        y += 10;
    }

    void box(String s, float size) {
        font(size, true); p.setTextAlign(Paint.Align.CENTER);
        float h = size * 1.5f;
        if (c != null) {
            float tw = p.measureText(s) + 40;
            Paint d = new Paint(); d.setColor(Color.BLACK); d.setStyle(Paint.Style.STROKE); d.setStrokeWidth(4);
            c.drawRect((W - tw) / 2f, y, (W + tw) / 2f, y + h, d);
            Paint.FontMetrics fm = p.getFontMetrics();
            c.drawText(s, W / 2f, y + h / 2f - (fm.ascent + fm.descent) / 2f, p);
        }
        y += Math.round(h) + 6;
    }
}
