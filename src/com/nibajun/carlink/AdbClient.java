package com.nibajun.carlink;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.net.Uri;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.cert.X509Certificate;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/**
 * 极简 ADB 客户端：支持 TCP 无线直连和 USB OTG 有线直连（Android USB Host）。
 */
public class AdbClient {

    public interface Logger { void log(String line); }
    public interface Progress { void onProgress(int percent); }

    public static final class ShellResult {
        public final int exitCode;
        public final String output;
        public ShellResult(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }

    private static final int CMD_CNXN = 0x4e584e43; // CNXN
    private static final int CMD_AUTH = 0x48545541; // AUTH
    private static final int CMD_OPEN = 0x4e45504f; // OPEN
    private static final int CMD_OKAY = 0x59414b4f; // OKAY
    private static final int CMD_CLSE = 0x45534c43; // CLSE
    private static final int CMD_WRTE = 0x45545257; // WRTE
    private static final int CMD_STLS = 0x534c5453; // STLS

    private static final int AUTH_TOKEN = 1;
    private static final int AUTH_SIGNATURE = 2;
    private static final int AUTH_RSAPUBLICKEY = 3;

    private Transport transport;
    private int maxData = 256 * 1024;
    private final AtomicInteger nextId = new AtomicInteger(1);
    private final Context ctx;
    private volatile boolean closed = false;
    private volatile boolean tlsUsed = false;

    /** 本次连接是否走了 ADB TLS（Android 11+ 无线调试随机端口） */
    public boolean isTlsUsed() { return tlsUsed; }

    /** 传输层抽象：TCP socket 或 USB bulk */
    private interface Transport {
        void write(byte[] data, int off, int len) throws IOException;
        void readFully(byte[] buf, int off, int len) throws IOException;
        int getTimeout();
        void setTimeout(int ms);
        boolean isAlive();
        void close();
    }

    private static final class TcpTransport implements Transport {
        final Socket socket;
        final String host;
        final int port;
        volatile InputStream in;
        volatile OutputStream out;
        volatile SSLSocket sslSocket;
        volatile int timeout;

        TcpTransport(String host, int port, int timeoutMs) throws IOException {
            this.host = host;
            this.port = port;
            socket = new Socket();
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            timeout = Math.max(timeoutMs, 10000);
            socket.setSoTimeout(timeout);
            socket.setTcpNoDelay(true);
            in = socket.getInputStream();
            out = socket.getOutputStream();
        }

        /** 收到车机 STLS 后，在同一 TCP 连接上升级为 TLS 1.3（本机 ADB 密钥作为客户端证书） */
        void upgradeTls(SSLContext sslContext) throws IOException {
            SSLSocket ssl = (SSLSocket) sslContext.getSocketFactory()
                    .createSocket(socket, host, port, true);
            ssl.setSoTimeout(timeout);
            ssl.setTcpNoDelay(true);
            ssl.startHandshake();
            sslSocket = ssl;
            in = ssl.getInputStream();
            out = ssl.getOutputStream();
        }

        @Override public void write(byte[] data, int off, int len) throws IOException {
            out.write(data, off, len);
            out.flush();
        }

        @Override public void readFully(byte[] buf, int off, int len) throws IOException {
            InputStream cur = in;
            int done = 0;
            while (done < len) {
                int n = cur.read(buf, off + done, len - done);
                if (n < 0) throw new EOFException("ADB连接已断开");
                done += n;
            }
        }

        @Override public int getTimeout() { return timeout; }
        @Override public void setTimeout(int ms) {
            timeout = ms;
            try { socket.setSoTimeout(ms); } catch (Throwable ignored) {}
            SSLSocket s = sslSocket;
            if (s != null) { try { s.setSoTimeout(ms); } catch (Throwable ignored) {} }
        }
        @Override public boolean isAlive() {
            SSLSocket s = sslSocket;
            if (s != null) return s.isConnected() && !s.isClosed() && socket.isConnected() && !socket.isClosed();
            return socket != null && socket.isConnected() && !socket.isClosed();
        }
        @Override public void close() {
            SSLSocket s = sslSocket;
            if (s != null) { try { s.close(); } catch (Throwable ignored) {} }
            try { socket.close(); } catch (Throwable ignored) {}
        }
    }

    private static final class UsbTransport implements Transport {
        final UsbDeviceConnection conn;
        final UsbInterface intf;
        final UsbEndpoint epIn;
        final UsbEndpoint epOut;
        volatile int timeout = 15000;
        volatile boolean closed = false;

        UsbTransport(UsbDeviceConnection conn, UsbInterface intf, UsbEndpoint epIn, UsbEndpoint epOut) {
            this.conn = conn;
            this.intf = intf;
            this.epIn = epIn;
            this.epOut = epOut;
        }

        @Override public void write(byte[] data, int off, int len) throws IOException {
            int done = 0;
            final int chunkMax = 16 * 1024;
            while (done < len) {
                int n = Math.min(chunkMax, len - done);
                int r = conn.bulkTransfer(epOut, data, off + done, n, 8000);
                if (r <= 0) throw new IOException("USB ADB 写入失败(" + r + ")");
                done += r;
            }
        }

        @Override public void readFully(byte[] buf, int off, int len) throws IOException {
            int done = 0;
            while (done < len) {
                if (closed) throw new IOException("USB ADB 已断开");
                int r = conn.bulkTransfer(epIn, buf, off + done, len - done, timeout);
                if (r < 0) throw new IOException("USB ADB 读取超时或设备断开");
                if (r == 0) continue;
                done += r;
            }
        }

        @Override public int getTimeout() { return timeout; }
        @Override public void setTimeout(int ms) { timeout = ms; }
        @Override public boolean isAlive() { return !closed; }
        @Override public void close() {
            closed = true;
            try { conn.releaseInterface(intf); } catch (Throwable ignored) {}
            try { conn.close(); } catch (Throwable ignored) {}
        }
    }

    public AdbClient(Context context) {
        this.ctx = context.getApplicationContext();
    }

    public boolean isAlive() {
        Transport t = transport;
        return !closed && t != null && t.isAlive();
    }

    public void close() {
        closed = true;
        Transport t = transport;
        transport = null;
        if (t != null) { try { t.close(); } catch (Throwable ignored) {} }
    }

    private static final class Packet {
        int cmd, arg0, arg1;
        byte[] data;
    }

    private static int getLe32(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16) | ((b[off + 3] & 0xff) << 24);
    }

    private static void putLe32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xff);
        b[off + 1] = (byte) ((v >>> 8) & 0xff);
        b[off + 2] = (byte) ((v >>> 16) & 0xff);
        b[off + 3] = (byte) ((v >>> 24) & 0xff);
    }

    private synchronized void sendPacket(int cmd, int arg0, int arg1, byte[] data, int off, int len) throws IOException {
        Transport t = transport;
        if (t == null) throw new IOException("ADB未连接");
        byte[] h = new byte[24];
        putLe32(h, 0, cmd);
        putLe32(h, 4, arg0);
        putLe32(h, 8, arg1);
        putLe32(h, 12, len);
        int sum = 0;
        if (data != null) {
            for (int i = 0; i < len; i++) sum += (data[off + i] & 0xff);
        }
        putLe32(h, 16, sum);
        putLe32(h, 20, cmd ^ 0xffffffff);
        t.write(h, 0, 24);
        if (data != null && len > 0) t.write(data, off, len);
    }

    private synchronized void sendPacket(int cmd, int arg0, int arg1, byte[] data) throws IOException {
        sendPacket(cmd, arg0, arg1, data, 0, data == null ? 0 : data.length);
    }

    private Packet readPacket() throws IOException {
        Transport t = transport;
        if (t == null) throw new IOException("ADB未连接");
        byte[] h = new byte[24];
        t.readFully(h, 0, 24);
        Packet p = new Packet();
        p.cmd = getLe32(h, 0);
        p.arg0 = getLe32(h, 4);
        p.arg1 = getLe32(h, 8);
        int len = getLe32(h, 12);
        int magic = getLe32(h, 20);
        if (magic != (p.cmd ^ 0xffffffff)) throw new IOException("ADB协议校验失败");
        if (len < 0 || len > 8 * 1024 * 1024) throw new IOException("ADB数据包长度异常: " + len);
        p.data = len == 0 ? new byte[0] : new byte[len];
        if (len > 0) t.readFully(p.data, 0, len);
        return p;
    }

    private void doHandshake(Logger logger) throws Exception {
        Transport t = transport;
        tlsUsed = false;
        t.setTimeout(30000);
        sendPacket(CMD_CNXN, 0x01000000, 256 * 1024,
                "host::features=shell_v2,cmd\0".getBytes(StandardCharsets.UTF_8));

        boolean tls = false;
        int authStage = 0;
        while (true) {
            Packet p;
            try {
                p = readPacket();
            } catch (Exception e) {
                if (tls) {
                    // TLS 已建立但车机拒绝/断开：通常是本机密钥还没有和车机配对授权
                    throw new AdbTls.PairingRequiredException(
                            "车机未信任本机 ADB 密钥（TLS 连接被拒绝），请先用配对码完成无线调试配对", e);
                }
                throw e;
            }
            if (p.cmd == CMD_CNXN) {
                if (p.arg1 > 4096) maxData = Math.min(256 * 1024, p.arg1);
                if (logger != null) {
                    String banner = new String(p.data, StandardCharsets.UTF_8);
                    int i = banner.indexOf("ro.product.model=");
                    if (i >= 0) {
                        int e = banner.indexOf(';', i);
                        if (e < 0) e = banner.length();
                        logger.log("ADB设备: " + banner.substring(i + 17, e));
                    }
                }
                t.setTimeout(10000);
                return;
            } else if (p.cmd == CMD_STLS) {
                if (tls) throw new IOException("车机重复请求 STLS");
                if (!(t instanceof TcpTransport)) throw new IOException("USB ADB 不支持 TLS 升级");
                if (android.os.Build.VERSION.SDK_INT < 29) {
                    throw new IOException("该车机要求 ADB TLS 加密（Android 11+ 无线调试），需要手机 Android 10 及以上系统");
                }
                if (logger != null) logger.log("车机要求 ADB TLS 加密，正在切换加密通道…");
                sendPacket(CMD_STLS, 0x01000000, 0, null);
                // 在同一 TCP 连接上升级 TLS
                try {
                    PrivateKey key = AdbTls.getOrCreatePrivateKey(ctx);
                    X509Certificate cert = AdbTls.getOrCreateCertificate(ctx, key);
                    SSLContext sc = AdbTls.createSslContext(key, cert);
                    ((TcpTransport) t).upgradeTls(sc);
                } catch (Exception e) {
                    throw new AdbTls.PairingRequiredException(
                            "该端口是无线调试 TLS 端口，需要先配对（或本机密钥未被车机信任）: " + e.getMessage(), e);
                }
                tls = true;
                tlsUsed = true;
                t.setTimeout(30000);
                if (logger != null) logger.log("ADB TLS 加密通道已建立");
            } else if (p.cmd == CMD_AUTH) {
                if (tls) {
                    throw new AdbTls.PairingRequiredException("车机未授权本机 ADB 密钥，请用配对码完成无线调试配对");
                }
                if (p.arg0 == AUTH_TOKEN) {
                    if (authStage == 0) {
                        byte[] sig = signToken(p.data);
                        sendPacket(CMD_AUTH, AUTH_SIGNATURE, 0, sig);
                        if (logger != null) logger.log("已发送ADB授权签名");
                        authStage = 1;
                    } else {
                        if (authStage == 1) {
                            if (logger != null) logger.log("收到车机ADB授权请求，正在发送本机公钥…");
                            t.setTimeout(120000);
                        } else {
                            try { Thread.sleep(500); } catch (InterruptedException ignored) {}
                        }
                        byte[] pub = adbPublicKey();
                        sendPacket(CMD_AUTH, AUTH_RSAPUBLICKEY, 0, pub);
                        if (authStage == 1 && logger != null) logger.log("已在车机屏幕弹出ADB授权请求，请点“允许 USB 调试”（最多等120秒）");
                        authStage = 2;
                    }
                } else {
                    throw new IOException("ADB认证方式异常: " + p.arg0);
                }
            }
        }
    }

    /** 连接无线 ADB（TCP） */
    public void connect(String host, int port, int timeoutMs, Logger logger) throws Exception {
        close();
        closed = false;
        transport = new TcpTransport(host, port, timeoutMs);
        try {
            doHandshake(logger);
        } catch (Exception e) {
            close();
            throw e;
        }
    }

    /** 连接 USB 有线 ADB（Android USB Host） */
    public void connectUsb(UsbDeviceConnection conn, UsbInterface intf, UsbEndpoint epIn, UsbEndpoint epOut, Logger logger) throws Exception {
        close();
        closed = false;
        transport = new UsbTransport(conn, intf, epIn, epOut);
        try {
            doHandshake(logger);
        } catch (Exception e) {
            close();
            throw e;
        }
    }

    // ---------------- RSA 密钥与 ADB 公钥格式 ----------------

    private PrivateKey getOrCreateKey() throws Exception {
        return AdbTls.getOrCreatePrivateKey(ctx);
    }

    private PrivateKey currentKey;

    private byte[] signToken(byte[] token) throws Exception {
        if (currentKey == null) currentKey = getOrCreateKey();
        Signature sig = Signature.getInstance("SHA1withRSA");
        sig.initSign(currentKey);
        sig.update(token);
        return sig.sign();
    }

    private byte[] adbPublicKey() throws Exception {
        if (currentKey == null) currentKey = getOrCreateKey();
        return AdbTls.adbPublicKeyBytes(currentKey, AdbTls.DEVICE_NAME);
    }

    // ---------------- 流 ----------------

    final class AdbStream {
        final int localId;
        final int remoteId;
        final ByteArrayOutputStream pending = new ByteArrayOutputStream();
        boolean remoteClosed = false;

        AdbStream(int localId, int remoteId) {
            this.localId = localId;
            this.remoteId = remoteId;
        }

        void write(byte[] data) throws IOException { write(data, 0, data.length); }

        void write(byte[] data, int off, int len) throws IOException {
            int chunk = Math.max(1024, Math.min(maxData, 64 * 1024));
            int done = 0;
            while (done < len) {
                int n = Math.min(chunk, len - done);
                sendPacket(CMD_WRTE, localId, remoteId, data, off + done, n);
                waitOkay();
                done += n;
            }
        }

        private void waitOkay() throws IOException {
            while (true) {
                Packet p = readPacket();
                if (p.arg1 == localId) {
                    if (p.cmd == CMD_OKAY) return;
                    if (p.cmd == CMD_CLSE) { remoteClosed = true; throw new IOException("ADB流已关闭"); }
                    if (p.cmd == CMD_WRTE) {
                        pending.write(p.data);
                        sendPacket(CMD_OKAY, localId, remoteId, null);
                    }
                }
            }
        }

        private boolean pumpOnce() throws IOException {
            Packet p = readPacket();
            if (p.arg1 != localId) return false;
            if (p.cmd == CMD_WRTE) {
                pending.write(p.data);
                sendPacket(CMD_OKAY, localId, remoteId, null);
                return true;
            } else if (p.cmd == CMD_CLSE) {
                remoteClosed = true;
                return false;
            }
            return true;
        }

        byte[] readAll() throws IOException {
            while (!remoteClosed) pumpOnce();
            return pending.toByteArray();
        }

        byte[] readExactly(int n) throws IOException {
            while (pending.size() < n && !remoteClosed) pumpOnce();
            byte[] all = pending.toByteArray();
            if (all.length < n) throw new EOFException("ADB流提前结束");
            byte[] outBytes = new byte[n];
            System.arraycopy(all, 0, outBytes, 0, n);
            pending.reset();
            if (all.length > n) pending.write(all, n, all.length - n);
            return outBytes;
        }

        void close() {
            try { sendPacket(CMD_CLSE, localId, remoteId, null); } catch (Throwable ignored) {}
        }
    }

    private AdbStream openService(String dest) throws IOException {
        int localId = nextId.getAndIncrement();
        sendPacket(CMD_OPEN, localId, 0, (dest + "\0").getBytes(StandardCharsets.UTF_8));
        while (true) {
            Packet p = readPacket();
            if (p.arg1 != localId) continue;
            if (p.cmd == CMD_OKAY) return new AdbStream(localId, p.arg0);
            if (p.cmd == CMD_CLSE) throw new IOException("设备拒绝打开服务: " + dest);
        }
    }

    /** 调整底层传输超时（JDWP / 原始流用） */
    public void setTimeout(int ms) {
        Transport t = transport;
        if (t != null) {
            try { t.setTimeout(ms); } catch (Throwable ignored) {}
        }
    }

    /** 原始字节流隧道：jdwp / jdwp:<pid> / sync: / shell: 等 adb service 都走这里 */
    public final class Tunnel {
        private final AdbStream s;
        Tunnel(AdbStream s) { this.s = s; }

        public void write(byte[] data, int off, int len) throws IOException { s.write(data, off, len); }
        public void write(byte[] data) throws IOException { s.write(data, 0, data.length); }

        public void readFully(byte[] buf, int off, int len) throws IOException {
            byte[] got = s.readExactly(len);
            System.arraycopy(got, 0, buf, off, len);
        }

        public byte[] readAll() throws IOException { return s.readAll(); }
        public void close() { s.close(); }
    }

    /** 打开一个 adb service 隧道，并把传输超时设置为 timeoutMs */
    public Tunnel openTunnel(String dest, int timeoutMs) throws IOException {
        Transport t = transport;
        if (t == null) throw new IOException("ADB未连接");
        t.setTimeout(Math.max(1000, timeoutMs));
        return new Tunnel(openService(dest));
    }

    /**
     * 原始 shell 服务：直接发 "shell:<cmd>"。
     * stdinLine != null 时先向 shell 标准输入写入一行（用于车机 shell 密码闸门）。
     * stopToken != null 时，输出一旦包含该标记立刻停止读取并关闭（避免闸门等输入时卡死）。
     * 返回合并后的输出文本；读取超时/断开时返回已读到的内容。
     */
    public String shellRaw(String cmd, int timeoutMs, String stdinLine, String... stopTokens) throws IOException {
        Transport t = transport;
        if (t == null) throw new IOException("ADB未连接");
        long deadline = System.currentTimeMillis() + Math.max(100, timeoutMs);
        AdbStream s = openService("shell:" + cmd);
        try {
            if (stdinLine != null) {
                s.write((stdinLine + "\n").getBytes(StandardCharsets.UTF_8));
            }
            while (!s.remoteClosed) {
                if (stopTokens != null && stopTokens.length > 0) {
                    String cur = new String(s.pending.toByteArray(), StandardCharsets.UTF_8);
                    boolean hit = false;
                    for (String st : stopTokens) {
                        if (st != null && st.length() > 0 && cur.contains(st)) { hit = true; break; }
                    }
                    if (hit) break;
                }
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) break;
                try {
                    t.setTimeout((int) Math.min(remain, 20000));
                    s.pumpOnce();
                } catch (java.net.SocketTimeoutException ste) {
                    break;
                } catch (IOException e) {
                    // USB 超时也走这里；保留已读内容
                    break;
                }
            }
            return new String(s.pending.toByteArray(), StandardCharsets.UTF_8)
                    .replace("\r\n", "\n").replace("\r", "\n");
        } finally {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    /** 执行 shell 命令（legacy shell，合并 stderr，末尾用标记取退出码） */
    public ShellResult shell(String cmd, int timeoutMs) throws IOException {
        Transport t = transport;
        if (t == null) throw new IOException("ADB未连接");
        int oldTimeout = t.getTimeout();
        try {
            t.setTimeout(timeoutMs);
            String marker = "__CL_EXIT_";
            String full = cmd + " 2>&1; echo " + marker + ":$?";
            AdbStream s = openService("shell:" + full);
            byte[] data = s.readAll();
            s.close();
            String text = new String(data, StandardCharsets.UTF_8).replace("\r\n", "\n").replace("\r", "\n");
            int exit = -1;
            int idx = text.lastIndexOf(marker + ":");
            if (idx >= 0) {
                String tail = text.substring(idx + marker.length() + 1).trim();
                int nl = tail.indexOf('\n');
                if (nl >= 0) tail = tail.substring(0, nl).trim();
                try { exit = Integer.parseInt(tail); } catch (Throwable ignored) {}
                int lineStart = text.lastIndexOf('\n', idx);
                text = text.substring(0, lineStart < 0 ? idx : lineStart);
            }
            return new ShellResult(exit, text.trim());
        } finally {
            try { t.setTimeout(oldTimeout); } catch (Throwable ignored) {}
        }
    }

    /** 通过 sync 协议把本地文件推到设备指定路径 */
    public long pushFile(File local, String remotePath, Progress progress) throws IOException {
        InputStream is = new FileInputStream(local);
        Transport t = transport;
        if (t == null) { try { is.close(); } catch (Throwable ignored) {} throw new IOException("ADB未连接"); }
        int oldTimeout = t.getTimeout();
        try {
            t.setTimeout(30000);
            AdbStream s = openService("sync:\0");
            // sync v1 的 SEND 报文中，长度字段必须覆盖“路径,mode”整体（Android 11+ adbd 会校验逗号，否则回 FAIL: missing , in ID_SEND_V1）
            byte[] pathBytes = (remotePath + ",0644").getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            head.write("SEND".getBytes(StandardCharsets.US_ASCII));
            writeLe(head, pathBytes.length);
            head.write(pathBytes);
            byte[] hb = head.toByteArray();
            s.write(hb, 0, hb.length);

            byte[] buf = new byte[64 * 1024];
            byte[] dataHeader = new byte[8];
            long total = 0;
            long knownSize = local.length();
            int lastPct = -1;
            int n;
            while ((n = is.read(buf)) > 0) {
                System.arraycopy("DATA".getBytes(StandardCharsets.US_ASCII), 0, dataHeader, 0, 4);
                putLe32(dataHeader, 4, n);
                s.write(dataHeader, 0, 8);
                s.write(buf, 0, n);
                total += n;
                if (progress != null && knownSize > 0) {
                    int pct = (int) Math.min(100, total * 100 / knownSize);
                    if (pct != lastPct) { lastPct = pct; progress.onProgress(pct); }
                }
            }
            byte[] done = new byte[8];
            System.arraycopy("DONE".getBytes(StandardCharsets.US_ASCII), 0, done, 0, 4);
            putLe32(done, 4, (int) (System.currentTimeMillis() / 1000));
            s.write(done, 0, 8);

            byte[] st = s.readExactly(8);
            String tag = new String(st, 0, 4, StandardCharsets.US_ASCII);
            int len = getLe32(st, 4);
            if (len > 0 && len < 1024 * 1024) {
                byte[] msg = s.readExactly(len);
                if (!"OKAY".equals(tag)) throw new IOException("推送失败: " + new String(msg, StandardCharsets.UTF_8));
            } else if (!"OKAY".equals(tag)) {
                throw new IOException("推送失败: " + tag);
            }
            s.close();
            if (progress != null) progress.onProgress(100);
            return total;
        } finally {
            try { is.close(); } catch (Throwable ignored) {}
            try { t.setTimeout(oldTimeout); } catch (Throwable ignored) {}
        }
    }

    /** 通过 sync 协议把设备文件拉回手机 */
    public long pullFile(String remotePath, File local, Progress progress) throws IOException {
        File parent = local.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        Transport t = transport;
        if (t == null) throw new IOException("ADB未连接");
        int oldTimeout = t.getTimeout();
        FileOutputStream fos = new FileOutputStream(local);
        try {
            t.setTimeout(30000);
            AdbStream s = openService("sync:\0");
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            head.write("RECV".getBytes(StandardCharsets.US_ASCII));
            byte[] pb = remotePath.getBytes(StandardCharsets.UTF_8);
            writeLe(head, pb.length);
            head.write(pb);
            byte[] hb = head.toByteArray();
            s.write(hb, 0, hb.length);

            long total = 0;
            while (true) {
                byte[] hdr = s.readExactly(8);
                String tag = new String(hdr, 0, 4, StandardCharsets.US_ASCII);
                int len = getLe32(hdr, 4);
                if ("DATA".equals(tag)) {
                    if (len < 0 || len > 8 * 1024 * 1024) throw new IOException("拉取数据长度异常");
                    byte[] chunk = s.readExactly(len);
                    fos.write(chunk);
                    total += len;
                    if (progress != null) progress.onProgress((int) Math.min(99, total / 1024));
                } else if ("DONE".equals(tag)) {
                    break;
                } else if ("FAIL".equals(tag)) {
                    byte[] msg = len > 0 && len < 1024 * 1024 ? s.readExactly(len) : new byte[0];
                    throw new IOException("拉取失败: " + new String(msg, StandardCharsets.UTF_8));
                } else {
                    throw new IOException("sync 未知响应: " + tag);
                }
            }
            s.close();
            fos.flush();
            if (progress != null) progress.onProgress(100);
            return total;
        } finally {
            try { fos.close(); } catch (Throwable ignored) {}
            try { t.setTimeout(oldTimeout); } catch (Throwable ignored) {}
        }
    }

    private static void writeLe(ByteArrayOutputStream out, int v) {
        out.write(v & 0xff);
        out.write((v >>> 8) & 0xff);
        out.write((v >>> 16) & 0xff);
        out.write((v >>> 24) & 0xff);
    }
}