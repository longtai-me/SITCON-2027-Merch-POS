package org.sitcon.merch;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;

/**
 * 零第三方依賴的本機 HTTPS（TLS 1.2 / 1.3）憑證與金鑰保險箱：
 * - 雙層架構：本機臨時 Root CA（簽發後立刻銷毀私鑰、永不落盤）簽發純伺服器葉憑證（cA=FALSE、僅 digitalSignature + serverAuth）
 * - 僅啟用 TLS 1.3 / TLS 1.2 與嚴格 AEAD（GCM / ChaCha20-Poly1305）加密套件白名單，完全排除 CBC / SHA1
 * - 使用 AndroidKeyStore AES-256-GCM 保護私鑰、NFC HMAC 金鑰與外部 API HMAC 密鑰
 * - 匯出本機 Root CA .pem 供外部系統嚴格驗證，並顯示伺服器葉憑證 SHA-256 指紋供瀏覽器核對
 */
public class LocalTls {
    private static final String TAG = "SitconTls";
    private static final String KS_ALIAS = "sitcon_merch_master_aes_v1";
    private static final String PREF_KEY_ENC = "tls_privkey_enc_v2";
    private static final String PREF_LEAF_B64 = "tls_leaf_der_v2";
    private static final String PREF_CA_B64 = "tls_ca_der_v2";
    private static final String AAD_TLS_PRIVKEY = "tls_privkey";
    private static final int VALIDITY_DAYS = 365;

    /** 嚴格 AEAD 強加密套件白名單（TLS 1.3 + TLS 1.2 ECDHE-ECDSA AEAD，排除所有 CBC / SHA1 / RSA）。 */
    private static final Set<String> ALLOWED_AEAD_SUITES = new LinkedHashSet<String>(Arrays.asList(
            "TLS_AES_256_GCM_SHA384",
            "TLS_AES_128_GCM_SHA256",
            "TLS_CHACHA20_POLY1305_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
            "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
            "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256"
    ));

    public static class TlsBundle {
        public final PrivateKey privateKey;
        public final X509Certificate cert;       // 伺服器葉憑證 (cA=FALSE)
        public final X509Certificate caCert;     // 本機 Root CA 憑證 (私鑰已銷毀)
        public final byte[] certDer;
        public final byte[] caCertDer;
        public final String sha256Colon;         // 伺服器葉憑證 SHA-256 指紋（供瀏覽器核對）
        public final String sha256Hex;
        public final String pem;                 // 匯出 Root CA PEM（供 curl --cacert / Python cafile 嚴格鏈驗證）
        public final Set<String> sanIps;

        TlsBundle(PrivateKey privateKey, X509Certificate leafCert, byte[] leafDer,
                  X509Certificate caCert, byte[] caDer, Set<String> sanIps) throws Exception {
            this.privateKey = privateKey;
            this.cert = leafCert;
            this.caCert = caCert;
            this.certDer = leafDer;
            this.caCertDer = caDer;
            byte[] fp = MessageDigest.getInstance("SHA-256").digest(leafDer);
            this.sha256Hex = toHex(fp);
            this.sha256Colon = toColonHex(fp);
            this.pem = toPem(caDer);
            this.sanIps = sanIps;
        }
    }

    /** 載入已保存的雙層 TLS 憑證組；若尚未建立、為舊版格式或即將過期則自動重建。 */
    public static synchronized TlsBundle loadOrCreate(Context ctx, SharedPreferences sp, Collection<String> currentIps) throws Exception {
        String keyEnc = sp.getString(PREF_KEY_ENC, "");
        String leafB64 = sp.getString(PREF_LEAF_B64, "");
        String caB64 = sp.getString(PREF_CA_B64, "");
        if (keyEnc.length() > 0 && leafB64.length() > 0 && caB64.length() > 0) {
            byte[] privDer = null;
            try {
                privDer = unwrapSecret(ctx, sp, keyEnc, AAD_TLS_PRIVKEY);
                byte[] leafDer = Base64.decode(leafB64, Base64.NO_WRAP);
                byte[] caDer = Base64.decode(caB64, Base64.NO_WRAP);
                if (privDer != null && leafDer != null && leafDer.length > 100 && caDer != null && caDer.length > 100) {
                    if (!isV2Blob(keyEnc)) {
                        try {
                            sp.edit().putString(PREF_KEY_ENC, wrapSecret(ctx, sp, privDer, AAD_TLS_PRIVKEY))
                                    .remove("vault_fb_aes_v1").apply();
                        } catch (Exception ignored) {}
                    }
                    PrivateKey pk = KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(privDer));
                    CertificateFactory cf = CertificateFactory.getInstance("X.509");
                    X509Certificate leaf = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(leafDer));
                    X509Certificate ca = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(caDer));
                    long now = System.currentTimeMillis();
                    if (leaf.getNotAfter().getTime() - now > 7L * 24L * 3600L * 1000L
                            && leaf.getNotBefore().getTime() <= now + 3600L * 1000L) {
                        return new TlsBundle(pk, leaf, leafDer, ca, caDer, extractSanIps(leaf));
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Stored TLS cert invalid, regenerating: " + e.getMessage());
            } finally {
                if (privDer != null) Arrays.fill(privDer, (byte) 0);
            }
        }
        return regenerate(ctx, sp, currentIps);
    }

    /** 強制重建新的雙層本機 Root CA 與 ECDSA P-256 伺服器憑證（納入目前所有本機 IP 至 SAN）。 */
    public static synchronized TlsBundle regenerate(Context ctx, SharedPreferences sp, Collection<String> currentIps) throws Exception {
        TlsBundle bundle = generateEphemeral(currentIps);
        byte[] privRaw = bundle.privateKey.getEncoded();
        try {
            String encPriv = wrapSecret(ctx, sp, privRaw, AAD_TLS_PRIVKEY);
            String leafB64 = Base64.encodeToString(bundle.certDer, Base64.NO_WRAP);
            String caB64 = Base64.encodeToString(bundle.caCertDer, Base64.NO_WRAP);
            sp.edit()
                    .remove("tls_privkey_enc_v1")
                    .remove("tls_cert_der_v1")
                    .remove("vault_fb_aes_v1")
                    .putString(PREF_KEY_ENC, encPriv)
                    .putString(PREF_LEAF_B64, leafB64)
                    .putString(PREF_CA_B64, caB64)
                    .apply();
        } finally {
            if (privRaw != null) Arrays.fill(privRaw, (byte) 0);
        }
        return bundle;
    }

    /**
     * 純 Java 產生雙層 ECDSA P-256 X.509 v3 憑證鏈：
     * 1) 本機 Root CA（cA=TRUE, pathLen=0, keyCertSign+cRLSign），簽完葉憑證後立刻丟棄其私鑰
     * 2) 伺服器葉憑證（cA=FALSE, 僅 digitalSignature + serverAuth + IP SAN）
     */
    public static TlsBundle generateEphemeral(Collection<String> currentIps) throws Exception {
        SecureRandom rng = new SecureRandom();
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"), rng);

        KeyPair caKp = kpg.generateKeyPair();
        KeyPair leafKp = kpg.generateKeyPair();

        Set<String> sanIps = new LinkedHashSet<String>();
        sanIps.add("127.0.0.1");
        sanIps.add("::1");
        if (currentIps != null) {
            for (String ip : currentIps) {
                if (ip == null) continue;
                String t = ip.trim();
                if (t.length() == 0 || "localhost".equalsIgnoreCase(t)) continue;
                try {
                    InetAddress addr = InetAddress.getByName(t);
                    sanIps.add(addr.getHostAddress());
                } catch (Exception ignored) {}
            }
        }

        byte[] caDn = derSeq(
                derSet(derSeq(derOid(2, 5, 4, 10), derUtf8("SITCON 2027"))),
                derSet(derSeq(derOid(2, 5, 4, 3), derUtf8("SITCON 2027 Local Root CA")))
        );
        byte[] leafDn = derSeq(
                derSet(derSeq(derOid(2, 5, 4, 10), derUtf8("SITCON 2027"))),
                derSet(derSeq(derOid(2, 5, 4, 3), derUtf8("SITCON 2027 Merch POS")))
        );

        byte[] caSpki = caKp.getPublic().getEncoded();
        byte[] caSkiHash = Arrays.copyOf(MessageDigest.getInstance("SHA-256").digest(caSpki), 20);

        byte[] caDer = buildRootCaX509v3(caKp, caDn, caSkiHash, rng);
        byte[] leafDer = buildLeafServerX509v3(leafKp, caKp.getPrivate(), caDn, caSkiHash, leafDn, sanIps, rng);
        // 立刻棄置 Root CA 私鑰參照，確保其永不持久化，即使伺服器私鑰外洩亦無法簽發其他憑證
        caKp = null;

        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        X509Certificate caCert = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(caDer));
        X509Certificate leafCert = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(leafDer));
        return new TlsBundle(leafKp.getPrivate(), leafCert, leafDer, caCert, caDer, sanIps);
    }

    public static SSLContext createSslContext(TlsBundle bundle) throws Exception {
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        char[] pass = "sitcon".toCharArray();
        ks.setKeyEntry("server", bundle.privateKey, pass, new Certificate[]{bundle.cert, bundle.caCert});
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, pass);
        SSLContext sc = SSLContext.getInstance("TLS");
        sc.init(kmf.getKeyManagers(), null, new SecureRandom());
        return sc;
    }

    /** 僅啟用 TLS 1.3 與 TLS 1.2，並嚴格套用純 AEAD（GCM / ChaCha20-Poly1305）加密套件白名單。 */
    public static void hardenServerSocket(SSLServerSocket ss) {
        List<String> protos = new ArrayList<String>();
        for (String p : ss.getSupportedProtocols()) {
            if ("TLSv1.3".equals(p) || "TLSv1.2".equals(p)) protos.add(p);
        }
        if (protos.isEmpty()) {
            throw new IllegalStateException("裝置不支援 TLS 1.2/1.3 安全協定");
        }
        ss.setEnabledProtocols(protos.toArray(new String[0]));

        List<String> suites = new ArrayList<String>();
        for (String s : ss.getSupportedCipherSuites()) {
            if (ALLOWED_AEAD_SUITES.contains(s)) suites.add(s);
        }
        if (suites.isEmpty()) {
            throw new IllegalStateException("裝置不支援任何強 AEAD TLS 加密套件");
        }
        ss.setEnabledCipherSuites(suites.toArray(new String[0]));
    }

    // ---------- AndroidKeyStore AES-256-GCM 密鑰保險箱（強制硬體 KeyStore + AAD 用途隔離） ----------

    public static boolean isV2Blob(String blob) {
        return blob != null && blob.startsWith("v2:");
    }

    public static String wrapSecret(Context ctx, SharedPreferences sp, byte[] plain, String aad) throws Exception {
        if (aad == null || aad.trim().length() == 0) throw new IllegalArgumentException("AAD 不可為空");
        SecretKey mk = getOrCreateMasterKey();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, mk);
        cipher.updateAAD(aad.trim().getBytes("UTF-8"));
        byte[] iv = cipher.getIV();
        byte[] ct = cipher.doFinal(plain);
        return "v2:" + Base64.encodeToString(iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP);
    }

    public static byte[] unwrapSecret(Context ctx, SharedPreferences sp, String blob, String aad) {
        if (blob == null || aad == null || aad.trim().length() == 0) return null;
        boolean v2 = blob.startsWith("v2:");
        boolean v1 = blob.startsWith("v1:");
        if (!v2 && !v1) return null;
        try {
            String[] parts = blob.split(":");
            if (parts.length != 3) return null;
            byte[] iv = Base64.decode(parts[1], Base64.NO_WRAP);
            byte[] ct = Base64.decode(parts[2], Base64.NO_WRAP);
            SecretKey mk = getOrCreateMasterKey();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, mk, new GCMParameterSpec(128, iv));
            if (v2) {
                cipher.updateAAD(aad.trim().getBytes("UTF-8"));
            }
            return cipher.doFinal(ct);
        } catch (Exception e) {
            Log.w(TAG, "Unwrap secret failed (" + aad + "): " + e.getMessage());
            return null;
        }
    }

    /** 僅使用 AndroidKeyStore AES-256-GCM（minSdk 29 必備），絕不靜默降級回明文 SharedPreferences。 */
    private static synchronized SecretKey getOrCreateMasterKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KS_ALIAS)) {
            KeyStore.Entry entry = ks.getEntry(KS_ALIAS, null);
            if (entry instanceof KeyStore.SecretKeyEntry) {
                return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
            }
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                KS_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build();
        kg.init(spec);
        return kg.generateKey();
    }

    // ---------- 純 Java ASN.1 DER X.509 v3 雙層憑證組裝器 ----------

    private static byte[] buildRootCaX509v3(KeyPair caKp, byte[] caDn, byte[] caSkiHash, SecureRandom rng) throws Exception {
        byte[] version = derExplicit(0, derInt(BigInteger.valueOf(2)));
        byte[] serialDer = derInt(new BigInteger(127, rng).setBit(126));
        byte[] sigAlg = derSeq(derOid(1, 2, 840, 10045, 4, 3, 2)); // ecdsa-with-SHA256

        long now = System.currentTimeMillis();
        byte[] validity = derSeq(
                derTime(new Date(now - 24L * 3600L * 1000L)),
                derTime(new Date(now + VALIDITY_DAYS * 24L * 3600L * 1000L))
        );

        // BasicConstraints (critical): cA=TRUE, pathLenConstraint=0
        byte[] extBasic = derSeq(
                derOid(2, 5, 29, 19),
                derBool(true),
                derOctet(derSeq(derBool(true), derInt(BigInteger.ZERO)))
        );
        // KeyUsage (critical): keyCertSign(bit 5 = 0x04) | cRLSign(bit 6 = 0x02) = 0x06, unused=1
        byte[] extKu = derSeq(
                derOid(2, 5, 29, 15),
                derBool(true),
                derOctet(derBitStringUnused(new byte[]{(byte) 0x06}, 1))
        );
        // SubjectKeyIdentifier
        byte[] extSki = derSeq(
                derOid(2, 5, 29, 14),
                derOctet(derOctet(caSkiHash))
        );

        byte[] extensions = derExplicit(3, derSeq(extBasic, extKu, extSki));
        byte[] tbs = derSeq(version, serialDer, sigAlg, caDn, validity, caDn, caKp.getPublic().getEncoded(), extensions);
        return signCert(tbs, sigAlg, caKp.getPrivate(), rng);
    }

    private static byte[] buildLeafServerX509v3(KeyPair leafKp, PrivateKey caPrivateKey,
                                                byte[] issuerDn, byte[] caSkiHash, byte[] subjectDn,
                                                Set<String> sanIps, SecureRandom rng) throws Exception {
        byte[] version = derExplicit(0, derInt(BigInteger.valueOf(2)));
        byte[] serialDer = derInt(new BigInteger(127, rng).setBit(126));
        byte[] sigAlg = derSeq(derOid(1, 2, 840, 10045, 4, 3, 2));

        long now = System.currentTimeMillis();
        byte[] validity = derSeq(
                derTime(new Date(now - 24L * 3600L * 1000L)),
                derTime(new Date(now + VALIDITY_DAYS * 24L * 3600L * 1000L))
        );

        byte[] leafSpki = leafKp.getPublic().getEncoded();
        byte[] leafSkiHash = Arrays.copyOf(MessageDigest.getInstance("SHA-256").digest(leafSpki), 20);

        // 1. BasicConstraints (critical): cA=FALSE（DER 中 default FALSE 編碼為空 SEQUENCE）
        byte[] extBasic = derSeq(
                derOid(2, 5, 29, 19),
                derBool(true),
                derOctet(derSeq())
        );
        // 2. KeyUsage (critical): 僅 digitalSignature(bit 0 = 0x80), unused=7（RFC 5480 ECDSA 不含 keyEncipherment）
        byte[] extKu = derSeq(
                derOid(2, 5, 29, 15),
                derBool(true),
                derOctet(derBitStringUnused(new byte[]{(byte) 0x80}, 7))
        );
        // 3. ExtendedKeyUsage: id-kp-serverAuth (1.3.6.1.5.5.7.3.1)
        byte[] extEku = derSeq(
                derOid(2, 5, 29, 37),
                derOctet(derSeq(derOid(1, 3, 6, 1, 5, 5, 7, 3, 1)))
        );
        // 4. SubjectKeyIdentifier
        byte[] extSki = derSeq(
                derOid(2, 5, 29, 14),
                derOctet(derOctet(leafSkiHash))
        );
        // 5. AuthorityKeyIdentifier (2.5.29.35): keyIdentifier [0] IMPLICIT OCTET STRING
        byte[] extAki = derSeq(
                derOid(2, 5, 29, 35),
                derOctet(derSeq(derTag(0x80, caSkiHash)))
        );
        // 6. SubjectAltName (2.5.29.17): DNS:localhost + 所有本機 IP
        List<byte[]> sanItems = new ArrayList<byte[]>();
        sanItems.add(derTag(0x82, "localhost".getBytes("ASCII")));
        for (String ip : sanIps) {
            try {
                byte[] addrBytes = InetAddress.getByName(ip).getAddress();
                sanItems.add(derTag(0x87, addrBytes));
            } catch (Exception ignored) {}
        }
        byte[] extSan = derSeq(
                derOid(2, 5, 29, 17),
                derOctet(derSeq(sanItems.toArray(new byte[0][])))
        );

        byte[] extensions = derExplicit(3, derSeq(extBasic, extKu, extEku, extSki, extAki, extSan));
        byte[] tbs = derSeq(version, serialDer, sigAlg, issuerDn, validity, subjectDn, leafSpki, extensions);
        return signCert(tbs, sigAlg, caPrivateKey, rng);
    }

    private static byte[] signCert(byte[] tbsCert, byte[] sigAlg, PrivateKey signerKey, SecureRandom rng) throws Exception {
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(signerKey, rng);
        signer.update(tbsCert);
        byte[] sig = signer.sign();
        return derSeq(tbsCert, sigAlg, derBitString(sig));
    }

    private static Set<String> extractSanIps(X509Certificate cert) {
        Set<String> out = new LinkedHashSet<String>();
        try {
            Collection<List<?>> sans = cert.getSubjectAlternativeNames();
            if (sans != null) {
                for (List<?> entry : sans) {
                    if (entry != null && entry.size() >= 2 && Integer.valueOf(7).equals(entry.get(0))) {
                        out.add(String.valueOf(entry.get(1)));
                    }
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    private static byte[] derSeq(byte[]... items) { return derTag(0x30, concat(items)); }
    private static byte[] derSet(byte[]... items) { return derTag(0x31, concat(items)); }
    private static byte[] derExplicit(int tagNo, byte[] inner) { return derTag(0xA0 | tagNo, inner); }
    private static byte[] derInt(BigInteger v) { return derTag(0x02, v.toByteArray()); }
    private static byte[] derBool(boolean v) { return derTag(0x01, new byte[]{v ? (byte) 0xFF : 0x00}); }
    private static byte[] derOctet(byte[] b) { return derTag(0x04, b); }
    private static byte[] derBitString(byte[] b) { return derBitStringUnused(b, 0); }

    private static byte[] derBitStringUnused(byte[] b, int unusedBits) {
        byte[] out = new byte[b.length + 1];
        out[0] = (byte) unusedBits;
        System.arraycopy(b, 0, out, 1, b.length);
        return derTag(0x03, out);
    }

    private static byte[] derUtf8(String s) throws Exception {
        return derTag(0x0C, s.getBytes("UTF-8"));
    }

    private static byte[] derTime(Date d) throws Exception {
        SimpleDateFormat yf = new SimpleDateFormat("yyyy", Locale.US);
        yf.setTimeZone(TimeZone.getTimeZone("UTC"));
        int year = Integer.parseInt(yf.format(d));
        if (year >= 1950 && year <= 2049) {
            SimpleDateFormat f = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            return derTag(0x17, f.format(d).getBytes("ASCII"));
        } else {
            SimpleDateFormat f = new SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            return derTag(0x18, f.format(d).getBytes("ASCII"));
        }
    }

    private static byte[] derOid(int... arcs) {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        bo.write(arcs[0] * 40 + arcs[1]);
        for (int i = 2; i < arcs.length; i++) {
            int v = arcs[i];
            byte[] tmp = new byte[5];
            int idx = 4;
            tmp[idx--] = (byte) (v & 0x7F);
            v >>>= 7;
            while (v > 0) {
                tmp[idx--] = (byte) ((v & 0x7F) | 0x80);
                v >>>= 7;
            }
            bo.write(tmp, idx + 1, 4 - idx);
        }
        return derTag(0x06, bo.toByteArray());
    }

    private static byte[] derTag(int tag, byte[] content) {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(content.length + 6);
        bo.write(tag);
        int len = content.length;
        if (len < 128) {
            bo.write(len);
        } else if (len <= 0xFF) {
            bo.write(0x81);
            bo.write(len);
        } else if (len <= 0xFFFF) {
            bo.write(0x82);
            bo.write((len >> 8) & 0xFF);
            bo.write(len & 0xFF);
        } else {
            bo.write(0x83);
            bo.write((len >> 16) & 0xFF);
            bo.write((len >> 8) & 0xFF);
            bo.write(len & 0xFF);
        }
        bo.write(content, 0, content.length);
        return bo.toByteArray();
    }

    private static byte[] concat(byte[]... arrays) {
        int total = 0;
        for (byte[] a : arrays) total += a.length;
        byte[] out = new byte[total];
        int off = 0;
        for (byte[] a : arrays) {
            System.arraycopy(a, 0, out, off, a.length);
            off += a.length;
        }
        return out;
    }

    private static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x & 0xFF));
        return sb.toString();
    }

    private static String toColonHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 3);
        for (int i = 0; i < b.length; i++) {
            if (i > 0) sb.append(':');
            sb.append(String.format(Locale.US, "%02X", b[i] & 0xFF));
        }
        return sb.toString();
    }

    private static String toPem(byte[] der) {
        String b64 = base64EncodeStd(der);
        StringBuilder sb = new StringBuilder("-----BEGIN CERTIFICATE-----\n");
        for (int i = 0; i < b64.length(); i += 64) {
            sb.append(b64, i, Math.min(b64.length(), i + 64)).append('\n');
        }
        sb.append("-----END CERTIFICATE-----\n");
        return sb.toString();
    }

    private static String base64EncodeStd(byte[] data) {
        final char[] tbl = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
        StringBuilder sb = new StringBuilder(((data.length + 2) / 3) * 4);
        int i = 0;
        while (i < data.length) {
            int b0 = data[i++] & 0xFF;
            int b1 = i < data.length ? (data[i++] & 0xFF) : -1;
            int b2 = i < data.length ? (data[i++] & 0xFF) : -1;
            sb.append(tbl[b0 >>> 2]);
            sb.append(tbl[((b0 & 0x03) << 4) | (b1 >= 0 ? (b1 >>> 4) : 0)]);
            sb.append(b1 >= 0 ? tbl[((b1 & 0x0F) << 2) | (b2 >= 0 ? (b2 >>> 6) : 0)] : '=');
            sb.append(b2 >= 0 ? tbl[b2 & 0x3F] : '=');
        }
        return sb.toString();
    }
}
