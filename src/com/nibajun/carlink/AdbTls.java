package com.nibajun.carlink;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Base64;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;

/**
 * ADB 无线调试的 TLS 支持：
 * - 复用 ADB 自身的 RSA 密钥（与明文 ADB 授权是同一把 key，不借用其他 App 的密钥）
 * - 在本地为该密钥生成一张自签名 X.509 证书，供 TLS 1.3 双向认证使用
 * - 提供 TLSv1.3 SSLContext（信任车机证书，客户端证书用本机 ADB 密钥）
 */
public final class AdbTls {

    public static final String DEVICE_NAME = "carlink@android";
    private static final String PREF = "adb_key";
    private static final String K_PKCS8 = "pkcs8";
    private static final String K_CERT = "cert_der_v2";

    private AdbTls() {}

    /** 与车机通信需要配对时抛出，UI 据此引导用户输入无线调试配对码 */
    public static class PairingRequiredException extends IOException {
        public PairingRequiredException(String msg) { super(msg); }
        public PairingRequiredException(String msg, Throwable cause) { super(msg, cause); }
    }

    public static synchronized PrivateKey getOrCreatePrivateKey(Context ctx) throws Exception {
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String saved = sp.getString(K_PKCS8, null);
        if (saved != null) {
            try {
                byte[] der = Base64.decode(saved, Base64.NO_WRAP);
                return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
            } catch (Throwable ignored) {}
        }
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        java.security.KeyPair kp = gen.generateKeyPair();
        PrivateKey priv = kp.getPrivate();
        sp.edit().putString(K_PKCS8, Base64.encodeToString(priv.getEncoded(), Base64.NO_WRAP)).apply();
        return priv;
    }

    public static synchronized X509Certificate getOrCreateCertificate(Context ctx, PrivateKey key) throws Exception {
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String saved = sp.getString(K_CERT, null);
        if (saved != null) {
            try {
                X509Certificate cert = parseCert(Base64.decode(saved, Base64.NO_WRAP));
                if (cert != null && keyMatches(cert, key)) return cert;
            } catch (Throwable ignored) {}
        }
        byte[] der = buildSelfSignedCert(key);
        X509Certificate cert = parseCert(der);
        if (cert == null) throw new IOException("生成 ADB TLS 证书失败");
        sp.edit().putString(K_CERT, Base64.encodeToString(der, Base64.NO_WRAP)).apply();
        return cert;
    }

    private static X509Certificate parseCert(byte[] der) {
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            java.security.cert.Certificate c = cf.generateCertificate(new ByteArrayInputStream(der));
            return (X509Certificate) c;
        } catch (Throwable e) {
            return null;
        }
    }

    private static boolean keyMatches(X509Certificate cert, PrivateKey key) {
        try {
            if (!(cert.getPublicKey() instanceof RSAPublicKey)) return false;
            RSAPublicKey pub = (RSAPublicKey) cert.getPublicKey();
            if (!(key instanceof RSAPrivateKey)) return false;
            RSAPrivateKey priv = (RSAPrivateKey) key;
            return pub.getModulus().equals(priv.getModulus());
        } catch (Throwable e) {
            return false;
        }
    }

    /** 供明文 ADB AUTH 和无线调试配对使用的 ADB 公钥（base64 + 空格 + 名称 + 0） */
    public static byte[] adbPublicKeyBytes(PrivateKey priv, String name) throws Exception {
        if (!(priv instanceof RSAPrivateKey)) throw new IOException("ADB 密钥类型异常");
        RSAPrivateKey rp = (RSAPrivateKey) priv;
        RSAPublicKey pub = (RSAPublicKey) KeyFactory.getInstance("RSA")
                .generatePublic(new RSAPublicKeySpec(rp.getModulus(), BigInteger.valueOf(65537)));
        BigInteger n = pub.getModulus();
        BigInteger e = pub.getPublicExponent();
        int words = (n.bitLength() + 31) / 32;
        byte[] key = new byte[4 + 4 + words * 4 + words * 4 + 4];
        putLe32(key, 0, words);
        BigInteger mod32 = BigInteger.ONE.shiftLeft(32);
        BigInteger inv = n.mod(mod32).modInverse(mod32);
        int n0inv = mod32.subtract(inv).intValue();
        putLe32(key, 4, n0inv);
        int off = 8;
        for (int i = 0; i < words; i++) {
            int w = n.shiftRight(32 * i).and(BigInteger.valueOf(0xffffffffL)).intValue();
            putLe32(key, off + i * 4, w);
        }
        off += words * 4;
        BigInteger rr = BigInteger.ONE.shiftLeft(32 * words * 2).mod(n);
        for (int i = 0; i < words; i++) {
            int w = rr.shiftRight(32 * i).and(BigInteger.valueOf(0xffffffffL)).intValue();
            putLe32(key, off + i * 4, w);
        }
        off += words * 4;
        putLe32(key, off, e.intValue());
        String b64 = Base64.encodeToString(key, Base64.NO_WRAP);
        String text = b64 + " " + name + "\u0000";
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static void putLe32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xff);
        b[off + 1] = (byte) ((v >>> 8) & 0xff);
        b[off + 2] = (byte) ((v >>> 16) & 0xff);
        b[off + 3] = (byte) ((v >>> 24) & 0xff);
    }

    public static SSLContext createSslContext(final PrivateKey key, final X509Certificate cert) throws Exception {
        if (Build.VERSION.SDK_INT < 29) {
            throw new IOException("手机系统低于 Android 10，不支持 ADB TLS 1.3 无线调试");
        }
        SSLContext sc = SSLContext.getInstance("TLSv1.3");
        X509TrustManager trustAll = new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
        X509ExtendedKeyManager km = new X509ExtendedKeyManager() {
            private final String alias = "adbkey";
            @Override public String chooseClientAlias(String[] keyTypes, Principal[] issuers, java.net.Socket socket) {
                if (keyTypes == null) return alias;
                for (String kt : keyTypes) {
                    if (kt != null && kt.toUpperCase(Locale.US).contains("RSA")) return alias;
                }
                return alias;
            }
            @Override public String chooseEngineClientAlias(String[] keyTypes, Principal[] issuers, javax.net.ssl.SSLEngine engine) {
                return alias;
            }
            @Override public String chooseServerAlias(String keyType, Principal[] issuers, java.net.Socket socket) { return null; }
            @Override public X509Certificate[] getCertificateChain(String a) {
                return alias.equals(a) ? new X509Certificate[] { cert } : null;
            }
            @Override public String[] getClientAliases(String keyType, Principal[] issuers) { return new String[] { alias }; }
            @Override public PrivateKey getPrivateKey(String a) { return alias.equals(a) ? key : null; }
            @Override public String[] getServerAliases(String keyType, Principal[] issuers) { return null; }
        };
        sc.init(new KeyManager[] { km }, new X509TrustManager[] { trustAll }, new SecureRandom());
        return sc;
    }

    // ---------------- 极简 DER 自签名证书（X.509 v3, SHA256withRSA） ----------------

    private static final byte[] OID_SHA256_RSA = new byte[] {
            0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x0b };
    private static final byte[] OID_RSA = new byte[] {
            0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01 };
    private static final byte[] VAL_NULL = new byte[] { 0x05, 0x00 };
    private static final byte[] OID_CN = new byte[] { 0x06, 0x03, 0x55, 0x04, 0x03 };

    private static byte[] buildSelfSignedCert(PrivateKey key) throws Exception {
        if (!(key instanceof RSAPrivateKey)) throw new IOException("需要 RSA 私钥");
        RSAPrivateKey priv = (RSAPrivateKey) key;
        RSAPublicKey pub = (RSAPublicKey) KeyFactory.getInstance("RSA")
                .generatePublic(new RSAPublicKeySpec(priv.getModulus(), BigInteger.valueOf(65537)));

        byte[] algId = seq(OID_SHA256_RSA, VAL_NULL);
        byte[] name = seq(set(seq(OID_CN, tlv(0x0c, "carlink".getBytes(StandardCharsets.UTF_8)))));

        long now = System.currentTimeMillis();
        SimpleDateFormat fmt = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        byte[] notBefore = tlv(0x17, fmt.format(new Date(now - 86400000L)).getBytes(StandardCharsets.US_ASCII));
        byte[] notAfter = tlv(0x17, fmt.format(new Date(now + 3650L * 86400000L)).getBytes(StandardCharsets.US_ASCII));
        byte[] validity = seq(notBefore, notAfter);

        byte[] rsaPub = seq(
                unsignedInteger(pub.getModulus()),
                unsignedInteger(pub.getPublicExponent()));
        byte[] spki = seq(seq(OID_RSA, VAL_NULL), tlv(0x03, concat(new byte[] { 0x00 }, rsaPub)));

        byte[] serial = unsignedInteger(new BigInteger(62, new SecureRandom()).add(BigInteger.ONE));
        byte[] version = tlv(0xa0, tlv(0x02, new byte[] { 0x02 }));

        byte[] tbs = seq(version, serial, algId, name, validity, name, spki);

        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(priv);
        sig.update(tbs);
        byte[] signature = sig.sign();
        return seq(tbs, algId, tlv(0x03, concat(new byte[] { 0x00 }, signature)));
    }

    private static byte[] unsignedInteger(BigInteger v) {
        if (v.signum() < 0) throw new IllegalArgumentException("negative");
        // BigInteger.toByteArray() 本身已是 DER 的补码最简编码：正数最高位为 1 时会自动带 0x00 前缀
        return tlv(0x02, v.toByteArray());
    }

    private static byte[] seq(byte[]... items) {
        byte[] body = concat(items);
        return tlv(0x30, body);
    }

    private static byte[] set(byte[]... items) {
        return tlv(0x31, concat(items));
    }

    private static byte[] concat(byte[]... arrs) {
        int total = 0;
        for (byte[] a : arrs) total += a.length;
        byte[] out = new byte[total];
        int off = 0;
        for (byte[] a : arrs) {
            System.arraycopy(a, 0, out, off, a.length);
            off += a.length;
        }
        return out;
    }

    private static byte[] tlv(int tag, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        int len = content.length;
        if (len < 128) {
            out.write(len);
        } else if (len < 256) {
            out.write(0x81);
            out.write(len);
        } else if (len < 65536) {
            out.write(0x82);
            out.write((len >> 8) & 0xff);
            out.write(len & 0xff);
        } else {
            out.write(0x83);
            out.write((len >> 16) & 0xff);
            out.write((len >> 8) & 0xff);
            out.write(len & 0xff);
        }
        out.write(content, 0, content.length);
        return out.toByteArray();
    }
}