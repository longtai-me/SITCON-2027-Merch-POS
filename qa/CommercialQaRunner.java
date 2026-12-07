package org.sitcon.merch;

import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import org.sitcon.merch.b1.B1Protocol;
import org.sitcon.merch.b1.EscPosRaster;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

public class CommercialQaRunner {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("QA FAILED: " + msg);
    }

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        if ("unit".equals(mode)) {
            runUnitSuite();
        } else if ("tls-server".equals(mode)) {
            runTlsEchoServer(args[1], args[2], args[3], Integer.parseInt(args[4]));
        } else {
            throw new IllegalArgumentException("Unknown mode: " + mode);
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(Locale.US, "%02X", x & 0xFF));
        return sb.toString();
    }

    private static byte[] unhex(String h) {
        byte[] o = new byte[h.length() / 2];
        for (int i = 0; i < o.length; i++) o[i] = (byte) Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16);
        return o;
    }

    /** NIIMBOT B1 receipt 韌體協定（NB55 與 Android 收銀端共用 org.sitcon.merch.b1）。 */
    private static void runB1ProtocolSuite() {
        int n = 0;
        // 封包編碼：與韌體 test_nfc_tap.py / 實機抓包一致
        check("55551A01554EAAAA".equals(hex(B1Protocol.nfcPollFrame())), "B1 NFC poll frame mismatch"); n++;
        check("5555210103 23AAAA".replace(" ", "").equals(hex(B1Protocol.densityFrame(3))), "B1 density frame mismatch"); n++;
        check(hex(B1Protocol.densityFrame(0)).equals(hex(B1Protocol.densityFrame(1)))
                && hex(B1Protocol.densityFrame(9)).equals(hex(B1Protocol.densityFrame(5))), "B1 density must clamp to 1..5"); n++;
        check("1B420101".equals(hex(B1Protocol.escBeepOnce())), "B1 ESC B beep bytes mismatch"); n++;
        check(B1Protocol.isB1Name("B1-SITCON-1") && B1Protocol.isB1Name("b1") && B1Protocol.isB1Name("NIIMBOT B1")
                && !B1Protocol.isB1Name("XP-58") && !B1Protocol.isB1Name("B12") && !B1Protocol.isB1Name(null), "B1 name detection failed"); n++;
        check(B1Protocol.printerScore("B1-SITCON-1") == 100 && B1Protocol.printerScore("XP-58IIH") == 50
                && B1Protocol.printerScore("AirPods") == 0, "printerScore ranking changed"); n++;

        // 串流解析：雜訊、BLE 分段、壞校驗
        B1Protocol.FrameParser fp = new B1Protocol.FrameParser();
        byte[] uid7 = unhex("55551B080704A1B2C3D4E5F6" + "00" + "AAAA");
        int cs = 0; for (int i = 2; i < 12; i++) cs ^= uid7[i] & 0xFF; uid7[12] = (byte) cs;
        List<B1Protocol.Frame> fr = fp.feed(unhex("00FF55"));
        fr.addAll(fp.feed(java.util.Arrays.copyOfRange(uid7, 0, 5)));
        fr.addAll(fp.feed(java.util.Arrays.copyOfRange(uid7, 5, uid7.length)));
        check(fr.size() == 1 && fr.get(0).cmd == 0x1B, "FrameParser must reassemble split frame after noise"); n++;
        byte[] bad = uid7.clone(); bad[12] ^= 1;
        fr = fp.feed(bad);
        fr.addAll(fp.feed(unhex("55551B01001AAAAA")));
        check(fr.size() == 1 && fr.get(0).data.length == 1, "FrameParser must drop bad checksum and resync"); n++;

        // 0x1B 回覆解讀
        B1Protocol.NfcReading rd = B1Protocol.parseNfcReply(new B1Protocol.FrameParser().feed(uid7).get(0));
        check(rd.kind == B1Protocol.NfcReading.BADGE && "04A1B2C3D4E5F6".equals(rd.uidHex), "7-byte badge parse failed"); n++;
        B1Protocol.NfcReading empty = B1Protocol.parseNfcReply(new B1Protocol.FrameParser().feed(unhex("55551B01001AAAAA")).get(0));
        check(empty.kind == B1Protocol.NfcReading.EMPTY, "empty reply parse failed"); n++;
        B1Protocol.NfcReading card4 = B1Protocol.parseNfcReply(new B1Protocol.FrameParser().feed(B1Protocol.frame(0x1B, unhex("04898A9952"))).get(0));
        check(card4.kind == B1Protocol.NfcReading.OTHER_CARD && card4.uidLen == 4 && "898A9952".equals(card4.uidHex), "4-byte card parse failed"); n++;

        // 名牌感應：會眾名牌感應到即帶入（同一張也照樣帶入）；非會眾卡同長度只提示一次
        B1Protocol.BadgeDebouncer db = new B1Protocol.BadgeDebouncer();
        check(db.onReading(rd) == B1Protocol.BadgeDebouncer.EVT_BADGE, "first badge read must fire"); n++;
        check(db.onReading(rd) == B1Protocol.BadgeDebouncer.EVT_BADGE, "same badge must fire again (no hold)"); n++;
        db.onReading(empty);
        check(db.onReading(rd) == B1Protocol.BadgeDebouncer.EVT_BADGE, "badge after empty poll must fire"); n++;
        check(db.onReading(card4) == B1Protocol.BadgeDebouncer.EVT_WRONG_CARD
                && db.onReading(card4) == B1Protocol.BadgeDebouncer.EVT_NONE, "wrong-card warning must fire once"); n++;
        check(db.onReading(rd) == B1Protocol.BadgeDebouncer.EVT_BADGE
                && db.onReading(card4) == B1Protocol.BadgeDebouncer.EVT_WRONG_CARD, "badge resets wrong-card warning"); n++;
        db.onReading(empty);
        check(db.onReading(card4) == B1Protocol.BadgeDebouncer.EVT_WRONG_CARD, "empty poll resets wrong-card warning"); n++;
        check(db.onReading(null) == B1Protocol.BadgeDebouncer.EVT_NONE, "null reading ignored"); n++;

        // ESC/POS 點陣圖編碼（384 dots，256 列一帶）
        final int w = EscPosRaster.HEAD_DOTS, h = 300;
        byte[] esc = EscPosRaster.encode(w, h, new EscPosRaster.RowSource() {
            @Override public void getRows(int[] dst, int y0, int rows) {
                for (int r = 0; r < rows; r++) for (int x = 0; x < w; x++) dst[r * w + x] = (x < 8) ? 0xFF000000 : 0xFFFFFFFF;
            }
        });
        check(esc.length == 5 + (8 + 256 * 48) + (8 + 44 * 48) + 7, "EscPosRaster length mismatch: " + esc.length); n++;
        check("1B401B6101".equals(hex(java.util.Arrays.copyOfRange(esc, 0, 5)))
                && "1D76300030000001".equals(hex(java.util.Arrays.copyOfRange(esc, 5, 13)))
                && (esc[13] & 0xFF) == 0xFF && esc[14] == 0
                && "1B64041D564200".equals(hex(java.util.Arrays.copyOfRange(esc, esc.length - 7, esc.length))), "EscPosRaster structure mismatch"); n++;
        // BLE 直連：24 列一帶（收銀端每帶以 DLE EOT 等回覆；帶中間不可插入查詢）
        byte[] ble = EscPosRaster.encode(w, h, EscPosRaster.BLE_BAND_ROWS, new EscPosRaster.RowSource() {
            @Override public void getRows(int[] dst, int y0, int rows) {
                for (int r = 0; r < rows; r++) for (int x = 0; x < w; x++) dst[r * w + x] = ((y0 + r) % 2 == 0) ? 0xFF000000 : 0xFFFFFFFF;
            }
        });
        check(ble.length == 5 + 12 * (8 + 24 * 48) + (8 + 12 * 48) + 7, "BLE band length mismatch: " + ble.length); n++;
        int bands = 0, rowsSeen = 0, off = 5;
        while (off + 8 <= ble.length && (ble[off] & 0xFF) == 0x1D && ble[off + 1] == 'v' && ble[off + 2] == '0') {
            int bw = (ble[off + 4] & 0xFF) | ((ble[off + 5] & 0xFF) << 8), bh = (ble[off + 6] & 0xFF) | ((ble[off + 7] & 0xFF) << 8);
            check(bw == 48 && bh <= EscPosRaster.BLE_BAND_ROWS, "BLE band header wrong"); 
            if ((rowsSeen % 2) == 0) check((ble[off + 8] & 0xFF) == 0xFF, "BLE band row parity lost");
            rowsSeen += bh; bands++; off += 8 + bw * bh;
        }
        check(bands == 13 && rowsSeen == h && off == ble.length - 7, "BLE band walk mismatch"); n++;
        boolean badArg = false;
        try { EscPosRaster.encode(w, 1, 0, null); } catch (IllegalArgumentException e) { badArg = true; }
        check(badArg, "bandRows=0 must be rejected"); n++;
        // BLE 版：中間整段空白改 ESC J，展開後必須與原圖逐列相同（底部空白保留點陣、單列空白不壓縮、超過 600 列的空白只壓 600）
        final int hb = 900;
        final boolean[] ink = new boolean[hb];
        for (int y = 0; y < hb; y++) ink[y] = (y < 30) || y == 31 || (y >= 100 && y < 130) || (y >= 800 && y < 820);
        byte[] fb = EscPosRaster.encodeForBle(w, hb, new EscPosRaster.RowSource() {
            @Override public void getRows(int[] dst, int y0, int rows) {
                for (int r = 0; r < rows; r++) for (int x = 0; x < w; x++)
                    dst[r * w + x] = (ink[y0 + r] && ((x + y0 + r) % 3 == 0)) ? 0xFF000000 : 0xFFFFFFFF;
            }
        });
        java.util.List<Boolean> replay = new java.util.ArrayList<Boolean>();
        int fo = 5, feeds = 0, pend = 0;
        while (fo < fb.length - 7) {
            if ((fb[fo] & 0xFF) == 0x1B && fb[fo + 1] == 'J') { pend = Math.min(600, pend + (fb[fo + 2] & 0xFF)); feeds++; fo += 3; continue; }
            check((fb[fo] & 0xFF) == 0x1D && fb[fo + 1] == 'v', "encodeForBle: unexpected byte at " + fo);
            for (; pend > 0; pend--) replay.add(Boolean.FALSE);
            int bh = (fb[fo + 6] & 0xFF) | ((fb[fo + 7] & 0xFF) << 8);
            check(bh <= EscPosRaster.BLE_BAND_ROWS, "encodeForBle band too tall");
            for (int r = 0; r < bh; r++) {
                boolean any = false;
                for (int k = 0; k < 48; k++) any |= fb[fo + 8 + r * 48 + k] != 0;
                replay.add(any);
            }
            fo += 8 + bh * 48;
        }
        check(pend == 0 && replay.size() == hb, "encodeForBle replay rows " + replay.size()); n++;
        boolean same = true;
        for (int y = 0; y < hb; y++) same &= replay.get(y) == ink[y];
        check(same && feeds >= 3, "encodeForBle must replay to the original rows"); n++;
        check(fb.length < 5 + hb * 48 / 2, "encodeForBle should shrink blank-heavy receipts: " + fb.length); n++;
        // GS ( Z 壓縮與收據頭／本體分段：依 B1 韌體規則重播（ESC J 待送空白、XOR 零值游程），必須與整張未壓縮逐點相同
        final int hz = 300;
        EscPosRaster.RowSource zsrc = new EscPosRaster.RowSource() {
            @Override public void getRows(int[] dst, int y0, int rows) {
                for (int r = 0; r < rows; r++) for (int x = 0; x < w; x++) {
                    int y = y0 + r;
                    boolean on = (y >= 10 && y < 60 && ((x * 7 + y * 3) % 11) < 5) || (y >= 90 && y < 200 && y % 24 < 20 && ((x / 6 + y / 3) % 4 == 0))
                            || (y == 250 && x > 20 && x < 360);
                    dst[r * w + x] = on ? 0xFF000000 : 0xFFFFFFFF;
                }
            }
        };
        byte[] zrows = EscPosRaster.packRows(w, hz, zsrc);
        java.util.List<byte[]> ref = b1Replay(EscPosRaster.encodeRowsForBle(zrows, 0, hz, EscPosRaster.PART_FULL, false));
        byte[] zfull = EscPosRaster.encodeRowsForBle(zrows, 0, hz, EscPosRaster.PART_FULL, true);
        check(sameRows(ref, b1Replay(zfull)), "GS ( Z full replay differs"); n++;
        for (int headRows : new int[] {5, 70, 89}) {
            byte[] hd = EscPosRaster.encodeRowsForBle(zrows, 0, headRows, EscPosRaster.PART_HEAD, true);
            byte[] bd = EscPosRaster.encodeRowsForBle(zrows, headRows, hz, EscPosRaster.PART_BODY, true);
            byte[] both = new byte[hd.length + bd.length];
            System.arraycopy(hd, 0, both, 0, hd.length);
            System.arraycopy(bd, 0, both, hd.length, bd.length);
            check(sameRows(ref, b1Replay(both)), "head(" + headRows + ") + body replay differs");
            check(hd[hd.length - 1] != 0 || hd[hd.length - 4] != 0x1D, "head must not cut");
        }
        n++;
        check(EscPosRaster.headHash(zrows, 70).equals(EscPosRaster.headHash(EscPosRaster.packRows(w, hz, zsrc), 70))
                && !EscPosRaster.headHash(zrows, 70).equals(EscPosRaster.headHash(zrows, 71)), "headHash"); n++;
        // 報表分段：每段 ≤ 600 列、首尾相接涵蓋全部列，切點落在空白列（不切到字）
        final int hr = 1700;
        byte[] rrows = EscPosRaster.packRows(w, hr, new EscPosRaster.RowSource() {
            @Override public void getRows(int[] dst, int y0, int rows) {
                for (int r = 0; r < rows; r++) for (int x = 0; x < w; x++)
                    dst[r * w + x] = ((y0 + r) % 30 < 24 && x % 5 == 0) ? 0xFF000000 : 0xFFFFFFFF;
            }
        });
        java.util.List<int[]> parts = EscPosRaster.splitForB1(rrows, hr);
        int expect = 0;
        boolean partsOk = parts.size() >= 3;
        for (int[] c : parts) {
            partsOk &= c[0] == expect && c[1] - c[0] <= EscPosRaster.B1_JOB_ROWS && c[1] > c[0];
            // 切在空白帶的第 1 列之後：前段結尾 1 列空白，下一段開頭其餘 5 列空白（吸收倒退後的齒輪回差）
            if (c[1] < hr) partsOk &= (c[1] - 1) % 30 == 24;
            expect = c[1];
        }
        check(partsOk && expect == hr, "splitForB1 parts"); n++;
        byte[] plain = EscPosRaster.encodeRowsForBle(zrows, 0, hz, EscPosRaster.PART_FULL, false);
        check(zfull.length * 10 < plain.length * 7, "GS ( Z should save >30%: " + zfull.length + " vs " + plain.length); n++;
        System.out.println("B1_QA=PASS");
        System.out.println("B1_CHECKS=" + n);
    }

    /** 依 B1 receipt 韌體規則把 BLE 點陣工作重播成列（ESC J 累積待送空白並在下一帶前補上，上限 600；尾端空白不印）。 */
    private static java.util.List<byte[]> b1Replay(byte[] b) {
        java.util.List<byte[]> out = new java.util.ArrayList<byte[]>();
        int i = 0, pend = 0;
        while (i < b.length) {
            int c0 = b[i] & 0xFF, c1 = i + 1 < b.length ? b[i + 1] & 0xFF : -1;
            if (c0 == 0x1B && c1 == '@') { i += 2; continue; }
            if (c0 == 0x1B && (c1 == 'a' || c1 == 'd')) { i += 3; continue; }
            if (c0 == 0x1B && c1 == 'J') { pend = Math.min(600, pend + (b[i + 2] & 0xFF)); i += 3; continue; }
            if (c0 == 0x1D && c1 == 'V') { i += 4; continue; }
            for (; pend > 0; pend--) out.add(new byte[48]);
            if (c0 == 0x1D && c1 == 'v') {
                int bw = (b[i + 4] & 0xFF) | ((b[i + 5] & 0xFF) << 8), bh = (b[i + 6] & 0xFF) | ((b[i + 7] & 0xFF) << 8);
                for (int r = 0; r < bh; r++) out.add(java.util.Arrays.copyOfRange(b, i + 8 + r * bw, i + 8 + r * bw + 48));
                i += 8 + bw * bh;
                continue;
            }
            check(c0 == 0x1D && c1 == '(' && b[i + 2] == 'Z', "replay: unexpected byte " + c0 + " at " + i);
            int plen = (b[i + 3] & 0xFF) | ((b[i + 4] & 0xFF) << 8), k = i + 5, end = k + plen, col = 0, lit = 0;
            byte[] row = new byte[48];
            while (k < end) {
                int v = b[k++] & 0xFF, adv = 1;
                if (lit == 0) {
                    if ((v & 0x80) != 0) adv = (v & 0x7F) + 1; else { lit = v + 1; adv = 0; }
                } else { row[col] ^= (byte) v; lit--; }
                while (adv-- > 0) if (++col == 48) { col = 0; out.add(row.clone()); }
            }
            i = end;
        }
        return out;
    }

    private static boolean sameRows(java.util.List<byte[]> a, java.util.List<byte[]> b) {
        if (a.size() != b.size()) return false;
        for (int y = 0; y < a.size(); y++) if (!java.util.Arrays.equals(a.get(y), b.get(y))) return false;
        return true;
    }

    private static void runUnitSuite() throws Exception {
        // 1. Two-tier X.509 v3 certificate & AEAD suite whitelist
        LocalTls.TlsBundle b = LocalTls.generateEphemeral(Arrays.asList("192.168.1.108", "10.0.0.5"));
        b.cert.verify(b.caCert.getPublicKey());
        b.caCert.verify(b.caCert.getPublicKey());
        check(b.caCert.getBasicConstraints() == 0, "Root CA must have cA=TRUE, pathLen=0");
        check(b.cert.getBasicConstraints() == -1, "Server Leaf must have cA=FALSE");
        boolean[] ku = b.cert.getKeyUsage();
        check(ku != null && ku[0] && !ku[2], "Leaf KeyUsage must be digitalSignature=true, keyEncipherment=false");
        check(b.cert.getExtendedKeyUsage() != null && b.cert.getExtendedKeyUsage().contains("1.3.6.1.5.5.7.3.1"),
                "Leaf EKU must include serverAuth");
        check(b.sanIps.contains("127.0.0.1") && b.sanIps.contains("192.168.1.108") && b.sanIps.contains("10.0.0.5"),
                "SAN IPs missing expected addresses");
        check(b.sha256Hex.length() == 64 && b.pem.contains("BEGIN CERTIFICATE"), "Fingerprint/PEM malformed");

        // 2. IPv4 / IPv6 / IPv4-mapped / CIDR / wildcard rejection / hostname rejection
        check(AppCore.matchIpAllowlist("", "203.0.113.5"), "Empty allowlist should allow");
        check(AppCore.matchIpAllowlist("192.168.1.50, 10.0.0.0/24", "10.0.0.99"), "IPv4 CIDR match failed");
        check(!AppCore.matchIpAllowlist("192.168.1.50, 10.0.0.0/24", "10.0.1.99"), "IPv4 CIDR miss failed");
        check(AppCore.matchIpAllowlist("192.168.1.50", "::ffff:192.168.1.50"), "IPv4-mapped IPv6 match failed");
        check(AppCore.matchIpAllowlist("fe80::/64", "fe80::1a2b:3c4d%wlan0"), "IPv6 CIDR with zone match failed");
        check(!AppCore.matchIpAllowlist("fe80::/64", "fd00::1"), "IPv6 CIDR miss failed");
        check(AppCore.matchIpAllowlist("127.0.0.1, ::1", "0:0:0:0:0:0:0:1"), "IPv6 loopback match failed");
        check(!AppCore.matchIpAllowlist("0.0.0.0/0", "192.168.1.50"), "IPv4 /0 wildcard MUST be rejected");
        check(!AppCore.matchIpAllowlist("::/0", "fe80::1"), "IPv6 /0 wildcard MUST be rejected");
        check(!AppCore.matchIpAllowlist("10.0.0.0/33", "10.0.0.1"), "Invalid IPv4 prefix >32 MUST be rejected");
        check(!AppCore.matchIpAllowlist("fe80::/129", "fe80::1"), "Invalid IPv6 prefix >128 MUST be rejected");
        check(!AppCore.matchIpAllowlist("localhost, evil.example.com", "127.0.0.1"), "Hostnames MUST be rejected");

        // 3. Prefix sanitization, receipt label allowlist, formatting & Line math
        check("S27".equals(Db.sanitizePrefix("s27")), "Prefix uppercase failed");
        check("S27-POS_1".equals(Db.sanitizePrefix("s27-pos_1;!")), "Prefix sanitize special chars failed");
        String longSan = Db.sanitizePrefix("s27-pos_1; DROP TABLE");
        check(longSan.length() == 12 && longSan.matches("[A-Z0-9_-]{12}"), "Prefix max-length & charset failed: " + longSan);
        check("S27".equals(Db.sanitizePrefix("!!!")), "Empty fallback prefix failed");
        check("收執聯".equals(AppCore.normalizeReceiptLabel("收執聯", "收執聯")), "Valid receipt label failed");
        check("存根聯".equals(AppCore.normalizeReceiptLabel("存根聯", "收執聯")), "Valid stub label failed");
        check("收執聯".equals(AppCore.normalizeReceiptLabel("偽造免費兌換券", "收執聯")), "Spoofed receipt label MUST fall back");
        check(AppCore.isStubLabel("存根聯") && !AppCore.isStubLabel("收執聯"), "isStubLabel failed");
        Db.Line line = new Db.Line("服飾", "紀念T", 500, 3, 50, 2, "t27-m");
        check(line.amount() == 1500 && "sku:T27-M".equals(line.key()) && "服飾\u0001紀念T".equals(line.legacyKey()) && line.perBadgeLimit == 2,
                "Db.Line SKU/key calculation failed");
        Db.Line noSkuLine = new Db.Line("服飾", "紀念T", 500, 1, 50, 0, "");
        check("服飾\u0001紀念T".equals(noSkuLine.key()), "Db.Line legacy key fallback failed");
        check("T27-M_1".equals(Db.sanitizeSku("t27-m_1;!")), "Db.sanitizeSku failed");
        Map<String, Integer> soldSample = new HashMap<String, Integer>();
        soldSample.put("sku:T27-M", 4);
        soldSample.put("服飾\u0001紀念T", 2);
        check(AppCore.soldForItem(soldSample, line) == 6, "AppCore.soldForItem must merge SKU + legacy counts");
        check(AppCore.soldForItem(soldSample, noSkuLine) == 2, "AppCore.soldForItem non-SKU count failed");

        java.io.File tmpBk = java.nio.file.Files.createTempDirectory("sitcon-bk-qa").toFile();
        try {
            for (int i = 1; i <= 13; i++) {
                new java.io.File(tmpBk, String.format(Locale.US, "auto_backup_20270313_10%02d00.json", i)).createNewFile();
            }
            AppCore.pruneAutoBackups(tmpBk, 10);
            String[] left = tmpBk.list();
            check(left != null && left.length == 10, "pruneAutoBackups must retain exactly 10 snapshots");
            check(!new java.io.File(tmpBk, "auto_backup_20270313_100100.json").exists(), "Oldest backup must be pruned");
            check(new java.io.File(tmpBk, "auto_backup_20270313_101300.json").exists(), "Newest backup must be retained");
        } finally {
            java.io.File[] fs = tmpBk.listFiles();
            if (fs != null) for (java.io.File f : fs) f.delete();
            tmpBk.delete();
        }

        Db.Line negPb = new Db.Line("兌換", "貼紙", 0, 1, -1, -5);
        check(negPb.perBadgeLimit == 0, "Db.Line negative perBadgeLimit must clamp to 0");
        check("12,500".equals(ReceiptRenderer.fmt(12500)), "ReceiptRenderer.fmt failed");
        check("2.7.2".equals(AppCore.APP_VERSION) && "v1".equals(AppCore.API_VERSION), "Version constants mismatch");
        check("B".equals(AppCore.incrementAlphaSuffix("A")), "Alpha A->B failed");
        check("D".equals(AppCore.incrementAlphaSuffix("C")), "Alpha C->D failed");
        check("AA".equals(AppCore.incrementAlphaSuffix("Z")), "Alpha Z->AA failed");
        check("AB".equals(AppCore.incrementAlphaSuffix("AA")), "Alpha AA->AB failed");
        check("BA".equals(AppCore.incrementAlphaSuffix("AZ")), "Alpha AZ->BA failed");

        // 3.5. SITCON 2027 v2.1.0 NTAG 7-byte UID, RBAC role normalization, errorCode & sha256Hex
        check("04A1B2C3D4E5F6".equals(AppCore.normalizeNtagUid("04:a1:b2:c3:d4:e5:f6")), "NTAG colon normalization failed");
        check("04A1B2C3D4E5F6".equals(AppCore.normalizeNtagUid("04-a1 b2-c3 d4 e5 f6")), "NTAG space/dash normalization failed");
        check(AppCore.isValidNtagUid("04A1B2C3D4E5F6"), "Valid 7-byte NTAG failed");
        check(!AppCore.isValidNtagUid("01020304"), "4-byte UID must be rejected for NTAG213/215/216");
        check(!AppCore.isValidNtagUid("04A1B2C3D4E5GG"), "Non-hex UID must be rejected");
        check(!AppCore.isValidNtagUid(""), "Empty UID must be rejected");

        check(Db.ROLE_ADMIN.equals(Db.normalizeRole("admin", Db.ROLE_CASHIER)), "Role admin failed");
        check(Db.ROLE_ADMIN.equals(Db.normalizeRole("組長", Db.ROLE_CASHIER)), "Role zh admin failed");
        check(Db.ROLE_CASHIER.equals(Db.normalizeRole("cashier", Db.ROLE_ADMIN)), "Role cashier failed");
        check(Db.ROLE_CASHIER.equals(Db.normalizeRole("booth", Db.ROLE_ADMIN)), "Role booth->cashier failed");
        check(Db.ROLE_CASHIER.equals(Db.normalizeRole("unknown", Db.ROLE_CASHIER)), "Role fallback cashier failed");
        check(Db.ROLE_ADMIN.equals(Db.normalizeRole("unknown", Db.ROLE_ADMIN)), "Role fallback admin failed");

        AppCore.CheckoutException ce = new AppCore.CheckoutException("self scan", "OPERATOR_SELF_SCAN");
        check("OPERATOR_SELF_SCAN".equals(ce.errorCode), "CheckoutException errorCode failed");
        AppCore.CheckoutException ceNoEff = new AppCore.CheckoutException("zero discount", "COUPON_NO_EFFECT");
        check("COUPON_NO_EFFECT".equals(ceNoEff.errorCode), "CheckoutException COUPON_NO_EFFECT errorCode failed");
        AppCore.ApiConflictException ace = new AppCore.ApiConflictException("mismatch", "CONFLICT_STOCK_MISMATCH", line);
        check("CONFLICT_STOCK_MISMATCH".equals(ace.errorCode) && ace.currentItem == line, "ApiConflictException failed");
        check("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855".equals(AppCore.sha256Hex(new byte[0])),
                "AppCore.sha256Hex empty mismatch");

        // 3.6. Behavioral unit tests for bindStaffCard admin guard, CSV import rollback/revocation, and batch adjust dedup
        // (a) validateBindAdminGuard across all 7 single/dual-admin transition scenarios
        check(AppCore.validateBindAdminGuard(0, false, false, Db.ROLE_ADMIN) == 1, "First admin bind must succeed (0->1)");
        check(AppCore.validateBindAdminGuard(2, true, false, Db.ROLE_CASHIER) == 1, "Demote 1 of 2 admins must succeed (2->1)");
        check(AppCore.validateBindAdminGuard(2, false, true, Db.ROLE_CASHIER) == 1, "Reassign 1 of 2 admin cards must succeed (2->1)");
        check(AppCore.validateBindAdminGuard(1, true, false, Db.ROLE_ADMIN) == 1, "Rebind sole admin keeping admin must succeed");
        boolean threw;
        threw = false;
        try { AppCore.validateBindAdminGuard(1, true, false, Db.ROLE_CASHIER); } catch (IllegalStateException ex) { threw = true; }
        check(threw, "Demoting sole bound admin MUST throw");
        threw = false;
        try { AppCore.validateBindAdminGuard(1, false, true, Db.ROLE_CASHIER); } catch (IllegalStateException ex) { threw = true; }
        check(threw, "Stealing sole bound admin card to cashier MUST throw");
        threw = false;
        try { AppCore.validateBindAdminGuard(1, false, true, Db.ROLE_ADMIN); } catch (IllegalStateException ex) { threw = true; }
        check(threw, "Stealing sole bound admin card to another admin MUST throw");
        threw = false;
        try { AppCore.validateBindAdminGuard(2, true, true, Db.ROLE_CASHIER); } catch (IllegalStateException ex) { threw = true; }
        check(threw, "Simultaneous takeover + demotion dropping 2 admins to 0 MUST throw");

        // (b) validateStaffImportAdminInvariant + collectStaffSidsToRevoke
        AppCore.validateStaffImportAdminInvariant(0, 0);
        AppCore.validateStaffImportAdminInvariant(3, 1);
        threw = false;
        try { AppCore.validateStaffImportAdminInvariant(1, 0); } catch (IllegalStateException ex) { threw = true; }
        check(threw, "CSV import with boundCardCount=1, adminCardCount=0 MUST throw");
        threw = false;
        try { AppCore.validateStaffImportAdminInvariant(4, 0); } catch (IllegalStateException ex) { threw = true; }
        check(threw, "CSV import with boundCardCount=4, adminCardCount=0 MUST throw");

        Map<String, Db.Staff> beforeStaff = new HashMap<String, Db.Staff>();
        Map<String, Db.Staff> afterStaff = new HashMap<String, Db.Staff>();
        Db.Staff a0 = new Db.Staff(); a0.sid = "ALICE"; a0.role = Db.ROLE_ADMIN; a0.card = "h1:cardA";
        Db.Staff b0 = new Db.Staff(); b0.sid = "BOB"; b0.role = Db.ROLE_ADMIN; b0.card = "h1:cardB";
        Db.Staff c0 = new Db.Staff(); c0.sid = "CAROL"; c0.role = Db.ROLE_CASHIER; c0.card = "h1:cardC";
        beforeStaff.put("ALICE", a0); beforeStaff.put("BOB", b0); beforeStaff.put("CAROL", c0);
        Db.Staff a1 = new Db.Staff(); a1.sid = "ALICE"; a1.role = Db.ROLE_ADMIN; a1.card = "h1:cardA";      // unchanged
        Db.Staff b1 = new Db.Staff(); b1.sid = "BOB"; b1.role = Db.ROLE_CASHIER; b1.card = "h1:cardB";      // demoted
        Db.Staff c1 = new Db.Staff(); c1.sid = "CAROL"; c1.role = Db.ROLE_CASHIER; c1.card = null;          // card stripped
        afterStaff.put("ALICE", a1); afterStaff.put("BOB", b1); afterStaff.put("CAROL", c1);
        java.util.Set<String> revSids = AppCore.collectStaffSidsToRevoke(beforeStaff, afterStaff);
        check(!revSids.contains("ALICE") && revSids.contains("BOB") && revSids.contains("CAROL"),
                "collectStaffSidsToRevoke must target demoted & card-stripped staff only: " + revSids);

        // (c) validateAndPlanAdjustBatch: duplicate rejection, >1M rejection, optimistic-lock 409, and valid multi-item plan
        Db.Line itemA = new Db.Line("服飾", "紀念T-M", 350, 0, 50, 0, "T27-M");
        Db.Line itemB = new Db.Line("小物", "貼紙", 50, 0, 30, 0, "STK-1");
        Map<String, Integer> qaSold = new HashMap<String, Integer>();
        qaSold.put("sku:T27-M", 10);
        qaSold.put("sku:STK-1", 5);
        java.util.List<Integer> planned = AppCore.validateAndPlanAdjustBatch(
                Arrays.asList(itemA, itemB),
                Arrays.asList(new AppCore.StockAdjustment("服飾", "紀念T-M", "T27-M", 10, Integer.valueOf(40), null),
                        new AppCore.StockAdjustment("小物", "貼紙", "STK-1", -2, null, Integer.valueOf(30))),
                qaSold);
        check(planned.size() == 2 && planned.get(0).intValue() == 60 && planned.get(1).intValue() == 28,
                "Valid batch plan mismatch: " + planned);

        threw = false;
        try {
            AppCore.validateAndPlanAdjustBatch(
                    Arrays.asList(itemA, itemA),
                    Arrays.asList(new AppCore.StockAdjustment("服飾", "紀念T-M", "T27-M", 10, null, null),
                            new AppCore.StockAdjustment("服飾", "紀念T-M", "T27-M", 5, null, null)),
                    qaSold);
        } catch (IllegalArgumentException ex) {
            threw = ex.getMessage() != null && ex.getMessage().contains("同一批次不可重複調整相同商品");
        }
        check(threw, "Duplicate item in same adjust batch MUST throw IllegalArgumentException");

        threw = false;
        try {
            Db.Line hugeItem = new Db.Line("服飾", "超大庫存", 100, 0, 999995, 0, "HUGE-1");
            AppCore.validateAndPlanAdjustBatch(
                    Arrays.asList(hugeItem),
                    Arrays.asList(new AppCore.StockAdjustment("服飾", "超大庫存", "HUGE-1", 10, null, null)),
                    qaSold);
        } catch (IllegalArgumentException ex) {
            threw = ex.getMessage() != null && ex.getMessage().contains("1,000,000");
        }
        check(threw, "Stock limit exceeding 1,000,000 MUST throw IllegalArgumentException");

        threw = false;
        try {
            AppCore.validateAndPlanAdjustBatch(
                    Arrays.asList(itemA),
                    Arrays.asList(new AppCore.StockAdjustment("服飾", "紀念T-M", "T27-M", 5, Integer.valueOf(99), null)),
                    qaSold);
        } catch (AppCore.ApiConflictException ex) {
            threw = "CONFLICT_STOCK_MISMATCH".equals(ex.errorCode) && ex.currentItem == itemA;
        }
        check(threw, "Optimistic lock mismatch MUST throw ApiConflictException(CONFLICT_STOCK_MISMATCH)");

        // 4. Cross-language HMAC-SHA256 vectors printed for Python verification
        byte[] key = "sitcon_0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef".getBytes("UTF-8");
        String[][] vecs = {
                {"GET", "/api/v1/health", ""},
                {"GET", "/api/v1/events?sinceId=42&limit=100", ""},
                {"POST", "/api/v1/inventory/adjust", "{\"cat\":\"服飾\",\"name\":\"SITCON 2027 紀念 T (M)\",\"delta\":15}"},
                {"DELETE", "/api/v1/coupons/VIP2027", ""}
        };
        for (int i = 0; i < vecs.length; i++) {
            String h = AppCore.computeExtHmacHex(key, vecs[i][0], vecs[i][1], "1796245000", "a1b2c3d4e5f60718293a4b5c6d7e8f90", vecs[i][2].getBytes("UTF-8"));
            System.out.println("VEC_" + i + "=" + h);
        }
        runB1ProtocolSuite();
        System.out.println("UNIT_QA=PASS");
    }

    private static void runTlsEchoServer(String caPemPath, String leafDerPath, String apiKey, int maxConns) throws Exception {
        LocalTls.TlsBundle b = LocalTls.generateEphemeral(Arrays.asList("192.168.1.108", "10.0.0.5"));
        try (FileOutputStream fos = new FileOutputStream(caPemPath)) {
            fos.write(b.pem.getBytes("UTF-8"));
        }
        try (FileOutputStream fos = new FileOutputStream(leafDerPath)) {
            fos.write(b.certDer);
        }
        SSLContext sc = LocalTls.createSslContext(b);
        SSLServerSocket ss = (SSLServerSocket) sc.getServerSocketFactory()
                .createServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        LocalTls.hardenServerSocket(ss);

        System.out.println("PORT=" + ss.getLocalPort());
        System.out.println("FP_HEX=" + b.sha256Hex);
        System.out.println("PROTOS=" + Arrays.toString(ss.getEnabledProtocols()));
        System.out.println("SUITES=" + Arrays.toString(ss.getEnabledCipherSuites()));
        System.out.flush();

        byte[] keyBytes = apiKey.getBytes("UTF-8");
        for (int i = 0; i < maxConns; i++) {
            try (SSLSocket s = (SSLSocket) ss.accept()) {
                s.setSoTimeout(5000);
                s.startHandshake();
                BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), "ISO-8859-1"));
                String reqLine = br.readLine();
                if (reqLine == null) continue;
                String[] parts = reqLine.split(" ");
                String method = parts.length >= 1 ? parts[0] : "GET";
                String target = parts.length >= 2 ? parts[1] : "/";
                Map<String, String> hdrs = new HashMap<String, String>();
                String ln;
                while ((ln = br.readLine()) != null && ln.length() > 0) {
                    int c = ln.indexOf(':');
                    if (c > 0) hdrs.put(ln.substring(0, c).trim().toLowerCase(Locale.US), ln.substring(c + 1).trim());
                }
                int cl = hdrs.containsKey("content-length") ? Integer.parseInt(hdrs.get("content-length")) : 0;
                char[] cb = new char[cl];
                int got = 0;
                while (got < cl) {
                    int n = br.read(cb, got, cl - got);
                    if (n < 0) break;
                    got += n;
                }
                byte[] bodyBytes = new String(cb, 0, got).getBytes("ISO-8859-1");
                String xTs = hdrs.getOrDefault("x-timestamp", "");
                String xNonce = hdrs.getOrDefault("x-nonce", "");
                String xSig = hdrs.getOrDefault("x-signature", "");
                boolean hmacOk = false;
                if (xSig.length() == 64 && xTs.length() > 0 && xNonce.length() >= 16) {
                    String expected = AppCore.computeExtHmacHex(keyBytes, method, target, xTs, xNonce, bodyBytes);
                    hmacOk = expected.equalsIgnoreCase(xSig);
                }
                String body = "{\"ok\":true,\"hmacOk\":" + hmacOk
                        + ",\"tls\":\"" + s.getSession().getProtocol()
                        + "\",\"cipher\":\"" + s.getSession().getCipherSuite()
                        + "\",\"target\":\"" + target + "\"}";
                byte[] outBytes = body.getBytes("UTF-8");
                String resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: "
                        + outBytes.length + "\r\nConnection: close\r\n\r\n";
                s.getOutputStream().write(resp.getBytes("ISO-8859-1"));
                s.getOutputStream().write(outBytes);
                s.getOutputStream().flush();
            } catch (Exception ignored) {
                // Negative pin-mismatch tests intentionally abort TLS connection right after handshake
            }
        }
        ss.close();
    }
}
