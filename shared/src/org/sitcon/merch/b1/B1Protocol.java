package org.sitcon.merch.b1;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * NIIMBOT B1（receipt 韌體）協定單一來源：NB55 主機端與通用 Android 收銀端共用，純 Java（無 Android 依賴，可於 JVM 單元測試）。
 *
 * <p>對應 niimbot-b1 {@code firmware/build_b1.py receipt}：
 * <ul>
 *   <li>經典藍牙 SPP：標準 58mm ESC/POS；閒置時亦接受原生 {@code 55 55 … AA AA} 封包（例如 0x21 SetDensity）。</li>
 *   <li>BLE（服務 {@link #BLE_SERVICE_UUID}）：原生封包；{@code 0x1A} 資料 {@code 0x55} = 讀 NFC 卡號（不寫卡、不做原廠認證）。</li>
 *   <li>ESC/POS 蜂鳴器：{@code ESC B n t}（n&gt;0 響一聲原廠提示音，n=0 靜音），僅新版 receipt 韌體支援；舊版 SITCON 韌體會把參數印成亂碼。</li>
 * </ul>
 * 韌體只有 SPP 會進 ESC/POS 解譯器，BLE 名牌感應通道無法控制蜂鳴器。
 */
public final class B1Protocol {
    private B1Protocol() {}

    public static final String BLE_SERVICE_UUID = "e7810a71-73ae-499d-8c15-faa9aef0c3f2";

    public static final int CMD_GET_RFID = 0x1A;
    public static final int RSP_GET_RFID = 0x1B;
    public static final int CMD_SET_DENSITY = 0x21;
    /** 0x1A 的私有資料位元組：要求回傳 NFC 卡號，而非原廠標籤資訊。 */
    public static final int RFID_UID_REQUEST = 0x55;

    public static final int MIN_DENSITY = 1;
    public static final int MAX_DENSITY = 5;

    /** 單一原生封包上限（B1 回覆 dlen 最大 ~0x2D；超過即視為雜訊並重新同步）。 */
    public static final int MAX_FRAME_DATA = 120;

    /** ESC B 1 1：響一聲（新版 receipt 韌體）。 */
    private static final byte[] ESC_BEEP_ONCE = new byte[]{0x1B, 'B', 1, 1};

    /** 名稱判斷：B1、B1-*（例如 B1-SITCON-1），或含 NIIMBOT。 */
    public static boolean isB1Name(String name) {
        if (name == null) return false;
        String u = name.trim().toUpperCase(Locale.US);
        return u.equals("B1") || u.startsWith("B1-") || u.contains("NIIMBOT");
    }

    /** 已配對裝置排序分數：B1 優先，其次為常見 58mm 出單機名稱；0 = 不像出單機。 */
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

    /** 組原生封包：55 55 cmd len data… xor(cmd,len,data) AA AA。 */
    public static byte[] frame(int cmd, byte... data) {
        int n = data == null ? 0 : data.length;
        if (n > 255) throw new IllegalArgumentException("frame data too long");
        byte[] out = new byte[n + 7];
        out[0] = 0x55; out[1] = 0x55;
        out[2] = (byte) cmd; out[3] = (byte) n;
        int cs = (cmd ^ n) & 0xFF;
        for (int i = 0; i < n; i++) {
            out[4 + i] = data[i];
            cs ^= data[i] & 0xFF;
        }
        out[4 + n] = (byte) cs;
        out[5 + n] = (byte) 0xAA; out[6 + n] = (byte) 0xAA;
        return out;
    }

    public static int clampDensity(int density) {
        return Math.max(MIN_DENSITY, Math.min(MAX_DENSITY, density));
    }

    /** 0x21 SetDensity（1..5）；須在 ESC @ 之前、SPP 閒置時單獨送出。 */
    public static byte[] densityFrame(int density) {
        return frame(CMD_SET_DENSITY, (byte) clampDensity(density));
    }

    /** BLE NFC 卡號輪詢封包：55 55 1A 01 55 4E AA AA。 */
    public static byte[] nfcPollFrame() {
        return frame(CMD_GET_RFID, (byte) RFID_UID_REQUEST);
    }

    /** ESC/POS 蜂鳴一聲（僅新版 B1 receipt 韌體）。 */
    public static byte[] escBeepOnce() {
        return ESC_BEEP_ONCE.clone();
    }

    /** 一個已通過 AA AA 尾碼與 XOR 校驗的原生封包。 */
    public static final class Frame {
        public final int cmd;
        public final byte[] data;
        Frame(int cmd, byte[] data) { this.cmd = cmd; this.data = data; }
    }

    /** 串流式原生封包解析器：容忍 BLE 分段、前置雜訊與錯誤封包（框架錯誤時只丟 1 byte 重新同步，多出來的 0x55 不會吃掉後面真正的封包頭）。 */
    public static final class FrameParser {
        private final byte[] buf = new byte[512];
        private int len = 0;

        public void reset() { len = 0; }

        public List<Frame> feed(byte[] chunk) {
            List<Frame> out = new ArrayList<Frame>();
            if (chunk == null) return out;
            int off = 0;
            while (off < chunk.length) {
                int n = Math.min(chunk.length - off, buf.length - len);
                if (n == 0) { // 緩衝已滿仍無完整封包：只保留最後 1 byte 重新同步
                    buf[0] = buf[len - 1];
                    len = 1;
                    continue;
                }
                System.arraycopy(chunk, off, buf, len, n);
                len += n;
                off += n;
                drain(out);
            }
            return out;
        }

        private void drain(List<Frame> out) {
            while (true) {
                int head = -1;
                for (int i = 0; i + 1 < len; i++) {
                    if (buf[i] == 0x55 && buf[i + 1] == 0x55) { head = i; break; }
                }
                if (head < 0) {
                    if (len > 1) { buf[0] = buf[len - 1]; len = 1; }
                    return;
                }
                if (head > 0) consume(head);
                if (len < 7) return;
                int cmd = buf[2] & 0xFF;
                int dlen = buf[3] & 0xFF;
                // 55 55 55…：多出的 0x55（B1 不會以 0x55 當指令碼），往後對齊一格
                if (cmd == 0x55 || dlen > MAX_FRAME_DATA) { consume(1); continue; }
                int total = dlen + 7;
                if (len < total) return;
                if ((buf[total - 2] & 0xFF) != 0xAA || (buf[total - 1] & 0xFF) != 0xAA) { consume(1); continue; }
                int cs = cmd ^ dlen;
                for (int i = 0; i < dlen; i++) cs ^= buf[4 + i] & 0xFF;
                boolean ok = (cs & 0xFF) == (buf[4 + dlen] & 0xFF);
                byte[] data = new byte[dlen];
                System.arraycopy(buf, 4, data, 0, dlen);
                consume(total);
                if (ok) out.add(new Frame(cmd, data));
            }
        }

        private void consume(int n) {
            System.arraycopy(buf, n, buf, 0, len - n);
            len -= n;
        }
    }

    /** NFC 卡號回覆解讀結果。 */
    public static final class NfcReading {
        public static final int EMPTY = 0;      // 無卡（或 B1 正在列印，韌體同樣回 00）
        public static final int BADGE = 1;      // 7-byte NTAG 會眾名牌
        public static final int OTHER_CARD = 2; // 其他長度（悠遊卡 4-byte 等）
        public final int kind;
        public final String uidHex;
        public final int uidLen;
        NfcReading(int kind, String uidHex, int uidLen) { this.kind = kind; this.uidHex = uidHex; this.uidLen = uidLen; }
    }

    /** 解讀 0x1B 回覆：data = uidLen uid…；非 0x1B 或格式錯誤回傳 null。 */
    public static NfcReading parseNfcReply(Frame f) {
        if (f == null || f.cmd != RSP_GET_RFID || f.data.length < 1) return null;
        int uidLen = f.data[0] & 0xFF;
        if (uidLen == 0) return new NfcReading(NfcReading.EMPTY, "", 0);
        if (f.data.length < 1 + uidLen) return null;
        StringBuilder sb = new StringBuilder(uidLen * 2);
        for (int i = 0; i < uidLen; i++) sb.append(String.format(Locale.US, "%02X", f.data[1 + i] & 0xFF));
        return new NfcReading(uidLen == 7 ? NfcReading.BADGE : NfcReading.OTHER_CARD, sb.toString(), uidLen);
    }

    /**
     * 名牌抬起去抖。B1 列印中韌體一律回「無卡」，所以單次 00 不能當作抬起，否則結帳後留在 B1 上的名牌，
     * 會在收據印完後被誤帶入下一位會眾。同一張卡須同時滿足以下兩點才解除鎖定：
     * 連續 {@link #LIFT_OFF_EMPTY_POLLS} 次無卡，且距離上次讀到該卡至少 {@link #MIN_HOLD_MS} 毫秒（涵蓋一張收據的列印時間）。
     * 「重刷」按鈕呼叫 {@link #clear()} 可立即解除。
     */
    public static final class BadgeDebouncer {
        public static final int LIFT_OFF_EMPTY_POLLS = 3;
        public static final long MIN_HOLD_MS = 10000L;
        public static final int EVT_NONE = 0;
        public static final int EVT_BADGE = 1;
        public static final int EVT_WRONG_CARD = 2;

        private String hold;
        private long holdSeenAt;
        private int emptyStreak;
        private String lastEventUid = "";
        private int lastEventLen;

        public void markConsumed(String uidHex, long nowMs) {
            if (uidHex != null && uidHex.length() > 0) {
                hold = uidHex.toUpperCase(Locale.US);
                holdSeenAt = nowMs;
                emptyStreak = 0;
            }
        }

        public void clear() { hold = null; emptyStreak = 0; }

        public String held() { return hold; }

        public String lastUid() { return lastEventUid; }

        public int lastLen() { return lastEventLen; }

        public int onReading(NfcReading r, long nowMs) {
            if (r == null) return EVT_NONE;
            if (r.kind == NfcReading.EMPTY) {
                if (hold != null && ++emptyStreak >= LIFT_OFF_EMPTY_POLLS && nowMs - holdSeenAt >= MIN_HOLD_MS) {
                    hold = null;
                    emptyStreak = 0;
                }
                return EVT_NONE;
            }
            emptyStreak = 0;
            String key = r.kind == NfcReading.BADGE ? r.uidHex : ("NON7_" + r.uidLen);
            if (key.equals(hold)) { holdSeenAt = nowMs; return EVT_NONE; }
            hold = key;
            holdSeenAt = nowMs;
            lastEventUid = r.uidHex;
            lastEventLen = r.uidLen;
            return r.kind == NfcReading.BADGE ? EVT_BADGE : EVT_WRONG_CARD;
        }
    }
}
