package com.nibajun.carlink;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 极简 JDWP 客户端（大端协议），挂到车机可调试进程上后：
 *  - 反射调用静态/实例方法（SystemProperties / ActivityThread / PackageInstaller 等）
 *  - 生成字符串、字节数组并通过 OutputStream.write 把 APK 写进 PackageInstaller 会话
 *  - 通过单步事件（SINGLE_STEP, SUSPEND_ALL）让目标进程挂起并拿到可用线程 ID
 */
public class JdwpClient {

    public static class JdwpError extends Exception {
        public final int code;
        public JdwpError(String msg) { super(msg); this.code = -1; }
        public JdwpError(String msg, int code) { super(msg + "（JDWP 错误码 " + code + "）"); this.code = code; }
    }

    public static final class Value {
        public final int tag;   // 0 = void
        public final long num;  // 基本类型数值或对象 ID
        public Value(int tag, long num) { this.tag = tag; this.num = num; }
        public boolean isObject() {
            return tag == 'L' || tag == '[' || tag == 's' || tag == 't' || tag == 'c' || tag == 'g';
        }
    }

    public static final class InvokeResult {
        public boolean ok;
        public Value value;
        public long exception;
        public String error = "";
    }

    public static final class MethodInfo {
        public long id;
        public String name;
        public String sig;
    }

    private static final class Packet {
        boolean reply;
        int id;
        int error;
        byte[] body;
    }

    private static final class Buf {
        final byte[] d;
        int p;
        Buf(byte[] d) { this.d = d; }
        int remain() { return d.length - p; }
        int u8() { return d[p++] & 0xff; }
        int i32() { int v = beInt(d, p); p += 4; return v; }
        long i64() {
            long v = 0;
            for (int i = 0; i < 8; i++) v = (v << 8) | (d[p++] & 0xff);
            return v;
        }
        long id(int size) {
            long v = 0;
            for (int i = 0; i < size; i++) v = (v << 8) | (d[p++] & 0xff);
            return v;
        }
        String str() {
            int n = i32();
            if (n < 0 || p + n > d.length) throw new IllegalStateException("JDWP 字符串长度异常");
            String s = new String(d, p, n, StandardCharsets.UTF_8);
            p += n;
            return s;
        }
    }

    private final AdbClient adb;
    private final AdbClient.Tunnel tun;
    public int fieldSize = 8, methodSize = 8, objIdSize = 8, refTypeSize = 8, frameSize = 8;

    private int nextId = 1;
    private int readTimeoutMs = 15000;
    private int lastError = 0;

    /** 最近一次从事件里拿到的 SINGLE_STEP 线程 ID（0 表示还没有） */
    public volatile long stepThreadId = 0;

    private final Map<String, Long> classCache = new HashMap<String, Long>();

    public JdwpClient(AdbClient adb, AdbClient.Tunnel tunnel) {
        this.adb = adb;
        this.tun = tunnel;
    }

    // ------------------------------------------------------------------ 基础收发

    private static int beInt(byte[] d, int p) {
        return ((d[p] & 0xff) << 24) | ((d[p + 1] & 0xff) << 16) | ((d[p + 2] & 0xff) << 8) | (d[p + 3] & 0xff);
    }

    private static void writeBe(ByteArrayOutputStream o, long v, int n) {
        for (int i = n - 1; i >= 0; i--) o.write((int) ((v >> (8 * i)) & 0xff));
    }

    private static void writeId(ByteArrayOutputStream o, long id, int size) {
        if (size == 8) {
            writeBe(o, id, 8);
        } else {
            // 4 字节
            writeBe(o, id, 4);
        }
    }

    private void handleEvent(byte[] body) {
        try {
            if (body == null || body.length < 5) return;
            int count = beInt(body, 1);
            int pos = 5;
            for (int i = 0; i < count && pos < body.length; i++) {
                int kind = body[pos] & 0xff;
                pos += 1;
                pos += 4; // requestID
                if (kind == 1) { // SINGLE_STEP
                    long tid = 0;
                    for (int k = 0; k < objIdSize && pos < body.length; k++) tid = (tid << 8) | (body[pos++] & 0xff);
                    stepThreadId = tid;
                    pos += 1 + refTypeSize + methodSize + 8; // location
                } else {
                    break;
                }
            }
        } catch (Throwable ignored) {}
    }

    private Packet readPacket() throws IOException {
        adb.setTimeout(readTimeoutMs);
        byte[] h = new byte[11];
        tun.readFully(h, 0, 11);
        int len = beInt(h, 0);
        if (len < 11 || len > 32 * 1024 * 1024) throw new IOException("JDWP 包长度异常: " + len);
        int id = beInt(h, 4);
        Packet p = new Packet();
        p.reply = (h[8] & 0x80) != 0;
        p.id = id;
        if (p.reply) p.error = ((h[9] & 0xff) << 8) | (h[10] & 0xff);
        p.body = new byte[len - 11];
        if (p.body.length > 0) {
            adb.setTimeout(readTimeoutMs);
            tun.readFully(p.body, 0, p.body.length);
        }
        return p;
    }

    /** 发送一条 JDWP 命令，等到对应 reply 返回；事件包穿插到达时先做解析。出错(非0)时返回 null 并设置 lastError */
    private byte[] command(int cs, int cmd, byte[] payload, int timeoutMs) throws IOException {
        int id = nextId++;
        if (nextId <= 0) nextId = 1;
        ByteArrayOutputStream pkt = new ByteArrayOutputStream(11 + payload.length);
        writeBe(pkt, 11 + payload.length, 4);
        writeBe(pkt, id, 4);
        pkt.write(0); // flags
        pkt.write(cs & 0xff);
        pkt.write(cmd & 0xff);
        pkt.write(payload, 0, payload.length);
        adb.setTimeout(Math.max(1000, timeoutMs));
        tun.write(pkt.toByteArray());
        readTimeoutMs = Math.max(1000, timeoutMs);
        lastError = 0;
        while (true) {
            Packet p = readPacket();
            if (p.reply) {
                if (p.id != id) continue; // 旧应答丢弃
                if (p.error != 0) {
                    lastError = p.error;
                    return null;
                }
                return p.body;
            }
            handleEvent(p.body);
        }
    }

    // ------------------------------------------------------------------ 握手 / 命令

    /** 握手 + IDSizes。失败抛 IOException */
    public void open() throws IOException {
        byte[] hs = "JDWP-Handshake".getBytes(StandardCharsets.US_ASCII);
        adb.setTimeout(6000);
        tun.write(hs);
        readTimeoutMs = 6000;
        byte[] got = new byte[14];
        tun.readFully(got, 0, 14);
        String reply = new String(got, StandardCharsets.US_ASCII);
        if (!reply.startsWith("JDWP-Handshake")) throw new IOException("JDWP 握手被拒绝");
        byte[] r = command(1, 7, new byte[0], 6000);
        if (r == null || r.length < 20) throw new IOException("读取 JDWP IDSizes 失败" + (r == null ? "（错误 " + lastError + "）" : ""));
        fieldSize = beInt(r, 0);
        methodSize = beInt(r, 4);
        objIdSize = beInt(r, 8);
        refTypeSize = beInt(r, 12);
        frameSize = beInt(r, 16);
        if (objIdSize != 4 && objIdSize != 8) throw new IOException("JDWP 对象 ID 宽度异常: " + objIdSize);
        if (methodSize != 4 && methodSize != 8) methodSize = 8;
        if (refTypeSize != 4 && refTypeSize != 8) refTypeSize = 8;
    }

    public long[] getAllThreads() throws Exception {
        byte[] r = command(1, 4, new byte[0], 8000);
        if (r == null) throw new JdwpError("AllThreads 失败", lastError);
        Buf b = new Buf(r);
        int n = b.i32();
        if (n < 0 || n > 100000) throw new JdwpError("AllThreads 数量异常 " + n);
        long[] ids = new long[n];
        for (int i = 0; i < n; i++) {
            if (b.remain() < objIdSize) throw new JdwpError("AllThreads 数据截断");
            ids[i] = b.id(objIdSize);
        }
        return ids;
    }

    public long getClassId(String sig) throws Exception {
        Long c = classCache.get(sig);
        if (c != null) return c;
        byte[] desc = sig.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream o = new ByteArrayOutputStream(4 + desc.length);
        writeBe(o, desc.length, 4);
        o.write(desc, 0, desc.length);
        byte[] r = command(1, 2, o.toByteArray(), 8000);
        if (r == null) throw new JdwpError("找不到类 " + sig, lastError);
        Buf b = new Buf(r);
        int n = b.i32();
        if (n <= 0) throw new JdwpError("车机进程中找不到类 " + sig);
        int tag = b.u8(); // refTypeTag
        long id = b.id(refTypeSize);
        classCache.put(sig, id);
        return id;
    }

    public List<MethodInfo> getMethods(long refTypeId) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream(8);
        writeId(o, refTypeId, refTypeSize);
        byte[] r = command(2, 5, o.toByteArray(), 8000);
        if (r == null) throw new JdwpError("取方法列表失败", lastError);
        Buf b = new Buf(r);
        int n = b.i32();
        List<MethodInfo> list = new ArrayList<MethodInfo>();
        for (int i = 0; i < n && b.remain() > 0; i++) {
            MethodInfo m = new MethodInfo();
            m.id = b.id(methodSize);
            m.name = b.str();
            m.sig = b.str();
            int modBits = b.i32();
            list.add(m);
        }
        return list;
    }

    public long findMethod(long refTypeId, String name, String sig) throws Exception {
        for (MethodInfo m : getMethods(refTypeId)) {
            if (m.name.equals(name) && m.sig.equals(sig)) return m.id;
        }
        throw new JdwpError("找不到方法 " + name + sig);
    }

    public long createString(String s) throws Exception {
        byte[] data = s.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream o = new ByteArrayOutputStream(4 + data.length);
        writeBe(o, data.length, 4);
        o.write(data, 0, data.length);
        byte[] r = command(1, 11, o.toByteArray(), 8000);
        if (r == null) throw new JdwpError("CreateString 失败", lastError);
        return new Buf(r).id(objIdSize);
    }

    public String getString(long stringId) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream(8);
        writeId(o, stringId, objIdSize);
        byte[] r = command(10, 1, o.toByteArray(), 8000);
        if (r == null) throw new JdwpError("读取字符串失败", lastError);
        return new Buf(r).str();
    }

    // ------------------------------------------------------------------ 调用

    private void writeArgs(ByteArrayOutputStream o, List<Value> args) {
        writeBe(o, args == null ? 0 : args.size(), 4);
        if (args == null) return;
        for (Value v : args) {
            o.write(v.tag & 0xff);
            switch (v.tag) {
                case 'Z': case 'B': writeBe(o, v.num, 1); break;
                case 'C': case 'S': writeBe(o, v.num, 2); break;
                case 'I': case 'F': writeBe(o, v.num, 4); break;
                case 'J': case 'D': writeBe(o, v.num, 8); break;
                default: writeId(o, v.num, objIdSize); break; // 对象 / 数组 / String
            }
        }
    }

    private Value readValue(Buf b) {
        int tag = b.u8();
        switch (tag) {
            case 'V': return new Value(0, 0);
            case 'Z': case 'B': return new Value(tag, b.u8());
            case 'C': case 'S': {
                long v = ((b.u8() << 8) | b.u8()) & 0xffff;
                return new Value(tag, v);
            }
            case 'I': case 'F': return new Value(tag, b.i32() & 0xffffffffL);
            case 'J': case 'D': return new Value(tag, b.i64());
            default: return new Value(tag, b.id(objIdSize));
        }
    }

    private InvokeResult parseInvoke(byte[] r) {
        InvokeResult res = new InvokeResult();
        if (r == null) {
            res.ok = false;
            res.error = "JDWP 调用失败（错误 " + lastError + "）";
            return res;
        }
        Buf b = new Buf(r);
        if (b.remain() < 1) {
            res.error = "JDWP 返回空";
            return res;
        }
        try {
            res.value = readValue(b);
            if (b.remain() >= 1) {
                int exTag = b.u8();
                if (isObjTag(exTag) && b.remain() >= objIdSize) {
                    res.exception = b.id(objIdSize);
                }
            }
        } catch (Throwable t) {
            res.error = "解析返回值失败: " + t.getMessage();
            return res;
        }
        res.ok = res.exception == 0;
        if (!res.ok) res.error = "目标方法抛出异常";
        return res;
    }

    private static boolean isObjTag(int t) {
        return t == 'L' || t == '[' || t == 's' || t == 't' || t == 'c' || t == 'g';
    }

    public static Value intVal(int v) { return new Value('I', v & 0xffffffffL); }
    public static Value longVal(long v) { return new Value('J', v); }
    public static Value objVal(long id) { return new Value('L', id); }
    public static Value strVal(long id) { return new Value('s', id); }
    public static Value arrVal(long id) { return new Value('[', id); }

    public InvokeResult invokeStatic(long classId, long threadId, long methodId, List<Value> args, int timeoutMs) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        writeId(o, classId, refTypeSize);
        writeId(o, threadId, objIdSize);
        writeId(o, methodId, methodSize);
        writeArgs(o, args);
        writeBe(o, 0, 4); // options
        byte[] r = command(3, 3, o.toByteArray(), timeoutMs);
        return parseInvoke(r);
    }

    public InvokeResult invokeMethod(long objId, long threadId, long classId, long methodId, List<Value> args, int timeoutMs) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        writeId(o, objId, objIdSize);
        writeId(o, threadId, objIdSize);
        writeId(o, classId, refTypeSize);
        writeId(o, methodId, methodSize);
        writeArgs(o, args);
        writeBe(o, 0, 4); // options
        byte[] r = command(9, 6, o.toByteArray(), timeoutMs);
        return parseInvoke(r);
    }

    public InvokeResult newInstance(long classId, long threadId, long methodId, List<Value> args, int timeoutMs) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        writeId(o, classId, refTypeSize);
        writeId(o, threadId, objIdSize);
        writeId(o, methodId, methodSize);
        writeArgs(o, args);
        writeBe(o, 0, 4); // options
        byte[] r = command(3, 4, o.toByteArray(), timeoutMs);
        return parseInvoke(r);
    }

    public long newByteArray(int len) throws Exception {
        long byteArrayCls = getClassId("[B");
        ByteArrayOutputStream o = new ByteArrayOutputStream(12);
        writeId(o, byteArrayCls, refTypeSize);
        writeBe(o, len, 4);
        byte[] r = command(4, 1, o.toByteArray(), 8000);
        if (r == null) throw new JdwpError("分配 byte[] 失败", lastError);
        Buf b = new Buf(r);
        int tag = b.u8(); // ArrayReference.NewInstance 返回 tagged-objectID，先跳过 tag 字节
        return b.id(objIdSize);
    }

    public void setByteArray(long arrayId, byte[] data, int len, int timeoutMs) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream(16 + len);
        writeId(o, arrayId, objIdSize);
        writeBe(o, 0, 4);   // firstIndex
        writeBe(o, len, 4); // count
        o.write(data, 0, len);
        byte[] r = command(13, 3, o.toByteArray(), timeoutMs);
        if (r == null) throw new IOException("写入 byte[] 失败（错误 " + lastError + "）");
    }

    // ------------------------------------------------------------------ 线程挂起 / 恢复 / 杂项

    /**
     * 安装器同款做法：对前 80 个线程逐个下 SINGLE_STEP（suspendPolicy=SUSPEND_ALL, count=2, STEP_MIN/STEP_INTO）请求，
     * 收到第一个 SINGLE_STEP 事件即返回事件里的线程 ID，此时整个进程的所有线程已被挂起。
     */
    public long findThreadForInstall(long waitMs) throws Exception {
        stepThreadId = 0;
        long[] threads = getAllThreads();
        if (threads.length == 0) throw new JdwpError("目标进程没有线程");
        int n = Math.min(80, threads.length);
        for (int i = 0; i < n; i++) {
            if (stepThreadId != 0) break;
            ByteArrayOutputStream o = new ByteArrayOutputStream(64);
            o.write(1);                 // suspendPolicy = SUSPEND_ALL
            o.write(1);                 // eventKind = SINGLE_STEP
            writeBe(o, 2, 4);           // requestID
            o.write(1);                 // modKind = Count
            writeBe(o, 2, 4);           // count = 2
            o.write(10);                // modKind = Step
            writeId(o, threads[i], objIdSize);
            writeBe(o, 1, 4);           // size = STEP_MIN
            writeBe(o, 0, 4);           // depth = STEP_INTO
            try {
                command(15, 1, o.toByteArray(), 8000);
            } catch (IOException e) {
                // 个别线程请求失败不影响整体
            }
        }
        long deadline = System.currentTimeMillis() + waitMs;
        while (stepThreadId == 0) {
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) break;
            readTimeoutMs = (int) Math.min(remain, 4000);
            Packet p;
            try {
                p = readPacket();
            } catch (java.net.SocketTimeoutException ste) {
                continue;
            } catch (IOException e) {
                // 读取超时（USB 也会走这里）：窗口内继续等，超过 deadline 放弃
                if (System.currentTimeMillis() >= deadline) break;
                if (!(e instanceof java.net.SocketTimeoutException) && !isTimeoutMessage(e)) throw e;
                continue;
            }
            if (!p.reply) handleEvent(p.body);
        }
        if (stepThreadId == 0) throw new JdwpError("等待跳板进程挂起超时");
        return stepThreadId;
    }

    private static boolean isTimeoutMessage(IOException e) {
        String m = e.getMessage();
        if (m == null) return false;
        String s = m.toLowerCase();
        return s.contains("超时") || s.contains("timeout");
    }

    public void vmSuspend() throws IOException { command(1, 8, new byte[0], 6000); }
    public void vmResume() throws IOException { command(1, 9, new byte[0], 6000); }
    public void vmDispose() throws IOException { command(1, 6, new byte[0], 6000); }
    public void resumeThread(long threadId) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream(8);
        writeId(o, threadId, objIdSize);
        command(11, 3, o.toByteArray(), 6000);
    }
    public void clearAllEvents() throws IOException { command(15, 3, new byte[0], 6000); }

    public void disableCollection(long objId) {
        try {
            ByteArrayOutputStream o = new ByteArrayOutputStream(8);
            writeId(o, objId, objIdSize);
            command(9, 7, o.toByteArray(), 5000);
        } catch (Throwable ignored) {}
    }

    public void enableCollection(long objId) {
        try {
            ByteArrayOutputStream o = new ByteArrayOutputStream(8);
            writeId(o, objId, objIdSize);
            command(9, 8, o.toByteArray(), 5000);
        } catch (Throwable ignored) {}
    }

    /** 反射读系统属性：SystemProperties.get(name) */
    public String getProperty(String name, long threadId) throws Exception {
        long cls = getClassId("Landroid/os/SystemProperties;");
        long m = findMethod(cls, "get", "(Ljava/lang/String;)Ljava/lang/String;");
        long s = createString(name);
        InvokeResult r = invokeStatic(cls, threadId, m, java.util.Arrays.asList(strVal(s)), 8000);
        if (!r.ok || r.value == null || !r.value.isObject() || r.value.num == 0) return null;
        return getString(r.value.num);
    }

    /** 收尾：清事件 → 恢复线程 → 恢复虚拟机 → 断开 JDWP。每步容错 */
    public void cleanup(long threadId) {
        try { clearAllEvents(); } catch (Throwable ignored) {}
        if (threadId != 0) { try { resumeThread(threadId); } catch (Throwable ignored) {} }
        try { vmResume(); } catch (Throwable ignored) {}
        try { vmDispose(); } catch (Throwable ignored) {}
    }

    public void close() {
        try { tun.close(); } catch (Throwable ignored) {}
    }
}