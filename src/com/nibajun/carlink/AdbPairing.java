package com.nibajun.carlink;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

import io.github.muntashirakon.crypto.spake2.Spake2Context;

/**
 * ADB 无线调试配对客户端（Android 11+ 的“使用配对码配对设备”）：
 * 1. 连接车机 mDNS 广播的 _adb-tls-pairing._tcp 端口，先做 TLS 1.3 握手
 * 2. 取 TLS exporter（label=adb-label），与 6 位配对码拼成 SPAKE2 口令
 * 3. 用 SPAKE2 协商出 AES-128-GCM 会话密钥，加密交换本机 ADB 公钥
 * 4. 配对成功后车机把本机公钥写入 adb_keys，之后即可用同一把密钥走 TLS 连接
 */
public final class AdbPairing {

    private static final int PKT_TYPE_SPAKE2_MSG = 0;
    private static final int PKT_TYPE_PEER_INFO = 1;
    private static final String EXPORTED_KEY_LABEL = "adb-label\u0000";
    private static final int EXPORT_KEY_SIZE = 64;
    private static final int PEER_INFO_SIZE = 8192;
    private static final byte[] CLIENT_NAME = "adb pair client\u0000".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SERVER_NAME = "adb pair server\u0000".getBytes(StandardCharsets.UTF_8);
    private static final byte[] HKDF_INFO = "adb pairing_auth aes-128-gcm key".getBytes(StandardCharsets.UTF_8);

    private AdbPairing() {}

    public static void pair(String host, int port, String code,
                            PrivateKey key, X509Certificate cert, String deviceName) throws Exception {
        if (code == null || code.trim().length() == 0) throw new IOException("配对码为空");
        SSLContext ssl = AdbTls.createSslContext(key, cert);
        Socket raw = new Socket();
        SSLSocket sslSocket = null;
        Spake2Context spake = null;
        try {
            raw.connect(new InetSocketAddress(host, port), 6000);
            raw.setTcpNoDelay(true);
            raw.setSoTimeout(15000);
            sslSocket = (SSLSocket) ssl.getSocketFactory().createSocket(raw, host, port, true);
            sslSocket.setSoTimeout(15000);
            sslSocket.setTcpNoDelay(true);
            sslSocket.startHandshake();

            DataInputStream in = new DataInputStream(sslSocket.getInputStream());
            OutputStream out = sslSocket.getOutputStream();

            byte[] ekm = exportKeyingMaterial(sslSocket, EXPORTED_KEY_LABEL, EXPORT_KEY_SIZE);
            byte[] pswd = code.trim().getBytes(StandardCharsets.UTF_8);
            byte[] material = new byte[pswd.length + ekm.length];
            System.arraycopy(pswd, 0, material, 0, pswd.length);
            System.arraycopy(ekm, 0, material, pswd.length, ekm.length);

            spake = new Spake2Context(1, CLIENT_NAME, SERVER_NAME);
            byte[] msg = spake.a(material);
            writePacket(out, PKT_TYPE_SPAKE2_MSG, msg);
            byte[] peerMsg = readPacket(in, PKT_TYPE_SPAKE2_MSG);
            byte[] shared = spake.b(peerMsg);
            byte[] aesKey = hkdfSha256(shared, null, HKDF_INFO, 16);

            // PeerInfo: type(0=ADB_RSA_PUB_KEY) + 8191 字节（ADB 公钥文本，尾部补 0）
            byte[] pub = AdbTls.adbPublicKeyBytes(key, deviceName);
            byte[] info = new byte[PEER_INFO_SIZE];
            info[0] = 0;
            System.arraycopy(pub, 0, info, 1, Math.min(pub.length, PEER_INFO_SIZE - 1));

            byte[] encrypted = aesGcm(true, aesKey, gcmIv(0), info);
            writePacket(out, PKT_TYPE_PEER_INFO, encrypted);

            byte[] peerEncrypted = readPacket(in, PKT_TYPE_PEER_INFO);
            byte[] peerInfo;
            try {
                peerInfo = aesGcm(false, aesKey, gcmIv(0), peerEncrypted);
            } catch (Throwable e) {
                throw new IOException("配对失败：配对码不正确或已过期", e);
            }
            if (peerInfo == null || peerInfo.length != PEER_INFO_SIZE) {
                throw new IOException("配对失败：车机返回信息校验不通过");
            }
            Arrays.fill(aesKey, (byte) 0);
        } finally {
            if (spake != null) { try { spake.destroy(); } catch (Throwable ignored) {} }
            if (sslSocket != null) { try { sslSocket.close(); } catch (Throwable ignored) {} }
            try { raw.close(); } catch (Throwable ignored) {}
        }
    }

    private static boolean sHiddenApiExempted = false;

    private static synchronized void exemptHiddenApi() {
        if (sHiddenApiExempted) return;
        sHiddenApiExempted = true;
        if (android.os.Build.VERSION.SDK_INT < 28) return;
        boolean ok = false;
        try {
            Class<?> vm = Class.forName("dalvik.system.VMRuntime");
            java.lang.reflect.Method getRuntime = vm.getDeclaredMethod("getRuntime");
            Object rt = getRuntime.invoke(null);
            java.lang.reflect.Method setEx = vm.getDeclaredMethod("setHiddenApiExemptions", String[].class);
            setEx.invoke(rt, (Object) new String[] { "L" });
            ok = true;
            android.util.Log.i("CarlinkAdb", "hidden api exempt by VMRuntime reflection: OK");
        } catch (Throwable t) {
            android.util.Log.w("CarlinkAdb", "direct VMRuntime reflection failed", t);
        }
        if (!ok) {
            try {
                boolean r = org.lsposed.hiddenapibypass.j.b("L");
                android.util.Log.i("CarlinkAdb", "hidden api exempt by HiddenApiBypass: " + r);
            } catch (Throwable t) {
                android.util.Log.w("CarlinkAdb", "HiddenApiBypass failed", t);
            }
        }
    }

    private static byte[] exportKeyingMaterial(SSLSocket socket, String label, int length) throws Exception {
        exemptHiddenApi();
        Class<?> cls = Class.forName("com.android.org.conscrypt.Conscrypt");
        return (byte[]) cls.getMethod("exportKeyingMaterial", SSLSocket.class, String.class, byte[].class, Integer.TYPE)
                .invoke(null, socket, label, null, Integer.valueOf(length));
    }

    private static byte[] hkdfSha256(byte[] ikm, byte[] salt, byte[] info, int length) throws Exception {
        if (salt == null) salt = new byte[32];
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(salt, "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        mac.init(new SecretKeySpec(prk, "HmacSHA256"));
        mac.update(info);
        mac.update((byte) 1);
        byte[] t = mac.doFinal();
        return Arrays.copyOf(t, Math.min(length, t.length));
    }

    private static byte[] gcmIv(long counter) {
        return ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putLong(counter).array();
    }

    private static byte[] aesGcm(boolean encrypt, byte[] key, byte[] iv, byte[] data) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE,
                new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        return c.doFinal(data);
    }

    private static void writePacket(OutputStream out, int type, byte[] payload) throws IOException {
        ByteBuffer bb = ByteBuffer.allocate(6 + payload.length).order(ByteOrder.BIG_ENDIAN);
        bb.put((byte) 1);
        bb.put((byte) type);
        bb.putInt(payload.length);
        bb.put(payload);
        out.write(bb.array());
        out.flush();
    }

    private static byte[] readPacket(DataInputStream in, int expectedType) throws IOException {
        byte[] header = new byte[6];
        in.readFully(header);
        int version = header[0] & 0xff;
        int type = header[1] & 0xff;
        int len = ByteBuffer.wrap(header, 2, 4).order(ByteOrder.BIG_ENDIAN).getInt();
        if (version != 1) throw new IOException("配对协议版本异常: " + version);
        if (type != expectedType) throw new IOException("配对响应类型异常: " + type);
        if (len <= 0 || len > 16384) throw new IOException("配对响应长度异常: " + len);
        byte[] payload = new byte[len];
        in.readFully(payload);
        return payload;
    }
}