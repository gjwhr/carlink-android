package com.nibajun.carlink;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 手机端 CarLink Toolkit 后端：把原 PC 工具的前端 API 映射到内置 ADB 直连。
 */
public class CarApi {

    private static final String PREFS = "carlink";
    private static final String K_HOST = "last_host";
    private static final String K_PORT = "last_port";
    private static final String K_LAST_TLS = "last_tls_port";
    private static final String K_TRANSPORT = "last_transport";
    private static final int TLS_SCAN_FROM = 30000;
    private static final int TLS_SCAN_TO = 65000;
    private static final int TLS_SCAN_WORKERS = 256;
    private static final String USB_PERM_ACTION = "com.nibajun.carlink.USB_PERMISSION";

    private final Context ctx;
    private final SharedPreferences sp;
    private final Object adbLock = new Object();
    private AdbClient adb;
    private String host;
    private int port = 5555;
    private boolean connected = false;
    private String model = "";
    private String mode = "tcp"; // tcp = 无线，usb = 有线 OTG
    private UsbManager usbManager;
    private UsbDevice usbDevice;
    private String usbSerial = "";
    private BroadcastReceiver usbReceiver;
    private BroadcastReceiver autoWakeReceiver;
    private ConnectivityManager.NetworkCallback netCallback;
    private final AtomicBoolean autoConnecting = new AtomicBoolean(false);
    private final AtomicBoolean retryLoopRunning = new AtomicBoolean(false);
    private final AtomicBoolean wakeScheduled = new AtomicBoolean(false);
    private volatile boolean userDisconnected = false;
    private volatile boolean destroyed = false;

    // ---------------- shell 密码闸门（移植自安装器的四形式下发 + JDWP 取回） ----------------
    private static final String K_GATE_PWD = "gate_pwd";
    private static final String K_GATE_FORM = "gate_form";
    private static final String K_GATE_CANDS = "gate_candidates";
    private static final String[] BUILTIN_GATE_PASSWORDS = new String[] { "#x$h0wN1GpDH", "adb36987" };
    private static final String[] GATE_PROP_NAMES = new String[] {
            "ro.adb.shell_password", "persist.adb.shell_password", "ro.adb.shellverify.password",
            "sys.adb.shell_password", "ro.adb.shell.passwd" };
    private static final String[] GATE_FORMS = new String[] { "cmd", "cmd_t", "quoted", "stdin" };
    private static final String GATE_PROMPT = "Please enter password";
    private static final String[] PREFERRED_JUMP_PROCESSES = new String[] {
            "com.mega.launcher", "com.android.systemui", "systemui", "idps", "caridps", "com.mega.car",
            "system_server", "com.android.settings", "com.mega.assist.vui", "com.mega.weather",
            "com.mega.controller", "com.mega.map", "com.mega.dvr", "com.mega.carsettings",
            "com.mega.local.scene", "com.mega.user", "com.mega.cadence", "com.mega.message.center",
            "com.mega.ota", "com.mega.oob", "com.chenchen.yipai", "com.tananaev.adblib" };

    private volatile boolean gateChecked = false;   // 本次连接是否已探测过闸门
    private volatile boolean gateLocked = false;    // true = shell 被密码拦住且尚未解开
    private volatile String gateForm = "";          // 当前生效的下发形式 cmd/cmd_t/quoted/stdin，空 = 无闸门
    private volatile String gatePassword = "";      // 当前生效的 shell 密码

    private final File uploadDir;
    private final File exportDir;

    private final Map<String, Job> jobs = new HashMap<String, Job>();
    private final AtomicInteger jobSeq = new AtomicInteger(1);

    private final List<JSONObject> opLogs = new ArrayList<JSONObject>();
    private int logSeq = 0;

    private volatile boolean logcatRunning = false;
    private final LinkedHashSet<String> logSeen = new LinkedHashSet<String>();

    public CarApi(Context context) {
        this.ctx = context.getApplicationContext();
        this.sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.uploadDir = new File(ctx.getFilesDir(), "uploads");
        this.exportDir = new File(ctx.getFilesDir(), "exports");
        if (!uploadDir.exists()) uploadDir.mkdirs();
        if (!exportDir.exists()) exportDir.mkdirs();
        this.host = sp.getString(K_HOST, null);
        this.port = sp.getInt(K_PORT, 5555);
        this.mode = sp.getString(K_TRANSPORT, "tcp");
        try { this.usbManager = (UsbManager) ctx.getSystemService(Context.USB_SERVICE); } catch (Throwable ignored) {}
        registerUsbReceiver();
        registerAutoWake();
        if ("usb".equals(this.mode)) {
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        UsbDevice d = findAdbDevice(usbManager);
                        if (d != null && usbManager != null && usbManager.hasPermission(d)) {
                            connectUsbInternal(d, false);
                        }
                    } catch (Throwable ignored) {}
                }
            }, "auto-usb-connect");
            t.setDaemon(true);
            t.start();
        } else {
            startAutoConnect();
        }
    }

    /**
     * 启动时自动连接：上次地址/TLS 端口 → mDNS → ARP 邻居 → 局域网活跃主机 + 无线调试端口兜底扫描。
     * 借鉴车机巡检脚本的“复用上次端口、邻居/活跃主机找 IP、并发扫随机端口、失败后复查”思路，
     * 但全部在普通 App 权限内完成，不依赖 root 或预置的第三方 adbkey。
     */
    private void startAutoConnect() {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(500); } catch (InterruptedException ignored) {}
                if (!"tcp".equals(mode) || userDisconnected || destroyed) return;
                if (autoConnectAttempt(true, "启动")) return;
                if (!userDisconnected && !destroyed) startRetryLoop();
            }
        }, "auto-adb-connect");
        t.setDaemon(true);
        t.start();
    }

    private void registerAutoWake() {
        try {
            IntentFilter f = new IntentFilter(Intent.ACTION_POWER_CONNECTED);
            autoWakeReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    if (intent != null && Intent.ACTION_POWER_CONNECTED.equals(intent.getAction())) {
                        // 插车充后给车机留出启动 adbd 的时间，再自动复查
                        scheduleAutoWake("检测到充电/车机供电", 120000L);
                    }
                }
            };
            ctx.registerReceiver(autoWakeReceiver, f);
        } catch (Throwable ignored) {}
        try {
            final ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build();
            netCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    scheduleAutoWake("WiFi/热点网络已就绪", 1500L);
                }
            };
            cm.registerNetworkCallback(req, netCallback);
        } catch (Throwable ignored) {}
    }

    private void scheduleAutoWake(final String why, final long delayMs) {
        if (destroyed || userDisconnected || "usb".equals(mode) || isAdbAlive()) return;
        if (!wakeScheduled.compareAndSet(false, true)) return;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(Math.max(0L, delayMs)); } catch (InterruptedException ignored) {}
                wakeScheduled.set(false);
                if (destroyed || userDisconnected || !"tcp".equals(mode) || isAdbAlive()) return;
                addLogLine("info", why + "，自动重连无线 ADB…");
                if (!autoConnectAttempt(true, why)) startRetryLoop();
            }
        }, "auto-adb-wake");
        t.setDaemon(true);
        t.start();
    }

    private void startRetryLoop() {
        if (destroyed || userDisconnected || !"tcp".equals(mode)) return;
        if (!retryLoopRunning.compareAndSet(false, true)) return;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                final long[] delays = new long[] { 12000L, 25000L, 45000L, 90000L, 180000L };
                try {
                    for (int i = 0; i < delays.length; i++) {
                        try { Thread.sleep(delays[i]); } catch (InterruptedException ignored) {}
                        if (destroyed || userDisconnected || !"tcp".equals(mode)) return;
                        if (isAdbAlive()) return;
                        addLogLine("info", "自动复查无线 ADB（第 " + (i + 1) + " 次）…");
                        if (autoConnectAttempt(true, "自动复查")) return;
                    }
                } finally {
                    retryLoopRunning.set(false);
                }
            }
        }, "auto-adb-retry");
        t.setDaemon(true);
        t.start();
    }

    private boolean isAdbAlive() {
        synchronized (adbLock) { return connected && adb != null && adb.isAlive(); }
    }

    private boolean tryEndpoint(String ip, int pt, String source, Set<String> tried,
                                List<String> pairMiss, int timeoutMs) {
        if (!isIpv4(ip) || pt <= 0 || ip.startsWith("127.")) return false;
        String key = ip + ":" + pt;
        if (tried != null && !tried.add(key)) return false;
        if (isAdbAlive()) return true;
        try {
            connectInternal(ip, pt, timeoutMs, true);
            addLogLine("info", "自动连接成功 " + key + "（" + source + "）");
            return true;
        } catch (AdbTls.PairingRequiredException pe) {
            if (pairMiss != null && !pairMiss.contains(key)) pairMiss.add(key);
            addLogLine("warn", "发现车机无线调试 " + key + "（" + source + "），但本机密钥未配对："
                    + "请在车机打开“无线调试 → 使用配对码配对设备”，输入 6 位配对码后点“配对并连接”");
        } catch (Throwable e) {
            String m = e.getMessage() == null ? e.toString() : e.getMessage();
            if (!"mDNS".equals(source)) addLogLine("warn", source + " " + key + " 连接失败: " + m);
        }
        return false;
    }

    private boolean autoConnectAttempt(boolean deepScan, String reason) {
        if (destroyed || userDisconnected || !"tcp".equals(mode)) return false;
        if (isAdbAlive()) return true;
        if (!autoConnecting.compareAndSet(false, true)) return false;
        try {
            LinkedHashSet<String> tried = new LinkedHashSet<String>();
            List<String> pairMiss = new ArrayList<String>();

            String savedHost = host != null && host.length() > 0 ? host : sp.getString(K_HOST, "");
            int savedPort = port > 0 ? port : sp.getInt(K_PORT, 5555);
            int lastTls = sp.getInt(K_LAST_TLS, 0);

            // 1) 上次地址 / 上次 TLS 端口 / 5555（先秒连，避免每次都跑扫描）
            if (isIpv4(savedHost)) {
                if (tryEndpoint(savedHost, savedPort, "上次地址", tried, pairMiss, 5000)) return true;
                if (lastTls > 0 && lastTls != savedPort
                        && tryEndpoint(savedHost, lastTls, "上次 TLS 端口", tried, pairMiss, 5000)) return true;
                if (savedPort != 5555
                        && tryEndpoint(savedHost, 5555, "车机 5555", tried, pairMiss, 3500)) return true;
            }

            if (!deepScan) return false;

            // 2) mDNS（车机广播 _adb-tls-connect._tcp / _adb._tcp 时最省事）
            List<JSONObject> cands = new ArrayList<JSONObject>();
            cands.addAll(discoverMdnsService("_adb-tls-connect._tcp.", 3500));
            cands.addAll(discoverMdnsService("_adb._tcp.", 1500));
            if (!cands.isEmpty()) addLogLine("info", "mDNS 发现 " + cands.size() + " 个无线 ADB 候选，尝试连接…");
            for (int i = 0; i < cands.size(); i++) {
                JSONObject f = cands.get(i);
                String ip = f.optString("ip", "");
                int pt = f.optInt("port", 0);
                if (tryEndpoint(ip, pt, "mDNS", tried, pairMiss, 6500)) return true;
            }
            if (!pairMiss.isEmpty()) return false;

            // 3) /proc/net/arp（Android 10+ 可能被 SELinux 拦，失败会改用 ip neigh 和网段探测）
            List<String> arpIps = readArpNeighbors();
            if (!arpIps.isEmpty()) {
                addLogLine("info", "局域网邻居 " + arpIps.size() + " 个，先探 5555…");
                for (int i = 0; i < arpIps.size(); i++) {
                    String ip = arpIps.get(i);
                    String key = ip + ":5555";
                    if (tried.contains(key)) continue;
                    if (isAdbAlive()) return true;
                    if (testAdbPort(ip, 5555)) {
                        if (tryEndpoint(ip, 5555, "ARP/邻居 5555", tried, pairMiss, 3500)) return true;
                    }
                }
            }

            // 4) 扫 WiFi/热点网段里的活跃主机（连接 5555 被拒也说明主机在线），
            //    再对这些 IP 并发扫 30000-65000 的无线调试随机端口，不依赖 root 和 mDNS。
            LinkedHashSet<String> scanIps = new LinkedHashSet<String>();
            if (isIpv4(savedHost)) scanIps.add(savedHost);
            scanIps.addAll(arpIps);
            List<String> liveIps = findLiveHostsOnWifi(scanIps);
            scanIps.addAll(liveIps);

            // 活跃主机上如果 5555 开着（可能 ARP 没读到），也顺手试一下
            for (int i = 0; i < liveIps.size(); i++) {
                String ip = liveIps.get(i);
                String key = ip + ":5555";
                if (tried.contains(key)) continue;
                if (testAdbPort(ip, 5555)) {
                    if (tryEndpoint(ip, 5555, "活跃主机 5555", tried, pairMiss, 3500)) return true;
                }
            }

            int triedScan = 0;
            for (String ip : scanIps) {
                if (triedScan++ >= 12) break;
                if (isAdbAlive()) return true;
                addLogLine("info", "扫描 " + ip + " 的无线调试端口（" + TLS_SCAN_FROM + "-" + TLS_SCAN_TO + "）…");
                int pt = scanAdbPortOnHost(ip, TLS_SCAN_FROM, TLS_SCAN_TO, null, 0, 1);
                if (pt <= 0) continue;
                if (tryEndpoint(ip, pt, "端口扫描", tried, pairMiss, 7000)) return true;
                if (!pairMiss.isEmpty()) return false;
            }

            if (pairMiss.isEmpty()) {
                addLogLine("warn", "自动查找无线 ADB 未成功：已尝试上次地址、mDNS、局域网邻居/活跃主机及随机端口扫描；"
                        + "请确认车机已开启无线调试、手机与车机在同一 WiFi/热点，或手动填写车机 IP 后点“自动找无线端口”");
            }
            return false;
        } catch (Throwable e) {
            addLogLine("warn", "自动连接异常: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
            return false;
        } finally {
            autoConnecting.set(false);
        }
    }

    private void registerUsbReceiver() {
        if (usbManager == null) return;
        usbReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (intent == null) return;
                String act = intent.getAction();
                if (USB_PERM_ACTION.equals(act)) {
                    UsbDevice dev = null;
                    try { dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE); } catch (Throwable ignored) {}
                    boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                    if (granted && dev != null) {
                        addLogLine("info", "USB 权限已允许，正在连接...");
                        final UsbDevice fdev = dev;
                        Thread t = new Thread(new Runnable() {
                            @Override public void run() {
                                try { connectUsbInternal(fdev, false); addLogLine("info", "USB ADB 已连接"); }
                                catch (Throwable e) { addLogLine("error", "USB 连接失败: " + e.getMessage()); }
                            }
                        }, "usb-connect");
                        t.setDaemon(true);
                        t.start();
                    } else {
                        addLogLine("warn", "USB 权限被拒绝");
                    }
                } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(act)) {
                    UsbDevice dev = null;
                    try { dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE); } catch (Throwable ignored) {}
                    if ("usb".equals(mode) && (dev == null || dev.equals(usbDevice))) {
                        synchronized (adbLock) { hardClose(); }
                        addLogLine("warn", "USB 设备已拔出");
                    }
                } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(act)) {
                    UsbDevice dev = null;
                    try { dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE); } catch (Throwable ignored) {}
                    if ("usb".equals(mode) && dev != null && usbManager != null && usbManager.hasPermission(dev)) {
                        final UsbDevice fdev = dev;
                        Thread t = new Thread(new Runnable() {
                            @Override public void run() {
                                try { connectUsbInternal(fdev, false); } catch (Throwable ignored) {}
                            }
                        }, "usb-attached");
                        t.setDaemon(true);
                        t.start();
                    }
                }
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(USB_PERM_ACTION);
        f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        try { ctx.registerReceiver(usbReceiver, f); } catch (Throwable ignored) {}
    }

    public void destroy() {
        destroyed = true;
        try { if (usbReceiver != null) ctx.unregisterReceiver(usbReceiver); } catch (Throwable ignored) {}
        try { if (autoWakeReceiver != null) ctx.unregisterReceiver(autoWakeReceiver); } catch (Throwable ignored) {}
        try {
            if (netCallback != null) {
                ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(netCallback);
            }
        } catch (Throwable ignored) {}
        synchronized (adbLock) { hardClose(); }
    }

    public File getUploadDir() { return uploadDir; }
    public File getExportDir() { return exportDir; }

    private static void P(JSONObject o, String k, Object v) {
        try { o.put(k, v); } catch (Throwable ignored) {}
    }

    private static String q(String s) {
        return "'" + (s == null ? "" : s.replace("'", "'\\''")) + "'";
    }

    private static String baseName(String p) {
        if (p == null) return "";
        int i = Math.max(p.lastIndexOf('/'), p.lastIndexOf('\\'));
        return i >= 0 ? p.substring(i + 1) : p;
    }

    private static String safeName(String s) {
        String n = baseName(s).replaceAll("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]", "_");
        if (n.length() == 0) n = "file.apk";
        if (n.length() > 80) n = n.substring(n.length() - 80);
        return n;
    }

    private static String now() {
        return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
    }

    // ------------------------------------------------------------------ jobs

    public static class Job {
        String id, type, state = "running", error = "";
        int pct = 0;
        JSONArray results = new JSONArray();
        JSONArray log = new JSONArray();
        JSONArray found = new JSONArray();
        volatile boolean cancelled = false;
        final Object lock = new Object();

        synchronized void addLog(String m) {
            JSONObject o = new JSONObject();
            P(o, "t", now());
            P(o, "m", m);
            log.put(o);
            if (log.length() > 400) log.remove(0);
        }

        synchronized void setPct(int p) { pct = Math.max(0, Math.min(100, p)); }

        synchronized JSONObject toJson() {
            JSONObject o = new JSONObject();
            P(o, "id", id);
            P(o, "type", type);
            P(o, "state", state);
            P(o, "pct", pct);
            P(o, "error", error);
            P(o, "results", results);
            P(o, "log", log);
            P(o, "found", found);
            return o;
        }
    }

    private Job newJob(String type) {
        Job j = new Job();
        j.id = type + "_" + jobSeq.getAndIncrement();
        j.type = type;
        synchronized (jobs) { jobs.put(j.id, j); }
        return j;
    }

    private Job getJob(String id) {
        synchronized (jobs) { return jobs.get(id); }
    }

    // ------------------------------------------------------------------ ADB connection

    private String serial() {
        if ("usb".equals(mode)) {
            String s = (usbSerial == null || usbSerial.length() == 0) ? "adb" : usbSerial;
            return "usb:" + s;
        }
        return (host == null ? "car" : host) + ":" + port;
    }

    private void hardClose() {
        connected = false;
        if (adb != null) { try { adb.close(); } catch (Throwable ignored) {} }
        adb = null;
        resetGateState();
    }

    private void resetGateState() {
        gateChecked = false;
        gateLocked = false;
        gateForm = "";
        gatePassword = "";
    }

    private void connectInternal(String ip, int p, int timeoutMs, boolean save) throws Exception {
        synchronized (adbLock) {
            if (adb != null) { try { adb.close(); } catch (Throwable ignored) {} }
            adb = null;
            connected = false;
            resetGateState();
            AdbClient c = new AdbClient(ctx);
            final String[] log = new String[] { "" };
            c.connect(ip, p, timeoutMs, new AdbClient.Logger() {
                @Override public void log(String line) { log[0] = line; }
            });
            adb = c;
            host = ip;
            port = p;
            mode = "tcp";
            connected = true;
            if (save) {
                SharedPreferences.Editor ed = sp.edit()
                        .putString(K_HOST, ip).putInt(K_PORT, p).putString(K_TRANSPORT, "tcp");
                if (c.isTlsUsed() && p != 5555) ed.putInt(K_LAST_TLS, p);
                ed.apply();
            }
            model = quickModel(c);
        }
    }

    // ---------------- USB 有线 ADB（手机 USB Host / OTG） ----------------

    private static boolean isAdbInterface(UsbInterface intf) {
        if (intf == null) return false;
        if (intf.getInterfaceClass() == 255 && intf.getInterfaceSubclass() == 66) return true;
        // 少数车机/设备把 ADB 接口的 protocol 做成 0，也兜底识别
        if (intf.getInterfaceClass() == 255 && intf.getInterfaceSubclass() == 255) {
            for (int i = 0; i < intf.getEndpointCount(); i++) {
                if (intf.getEndpoint(i).getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) return true;
            }
        }
        return false;
    }

    private static UsbDevice findAdbDevice(UsbManager um) {
        if (um == null) return null;
        try {
            for (UsbDevice d : um.getDeviceList().values()) {
                for (int i = 0; i < d.getInterfaceCount(); i++) {
                    if (isAdbInterface(d.getInterface(i))) return d;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static final class UsbEnds {
        UsbInterface intf;
        UsbEndpoint in, out;
    }

    private static UsbEnds findAdbEnds(UsbDevice dev) {
        if (dev == null) return null;
        for (int pass = 0; pass < 3; pass++) {
            for (int i = 0; i < dev.getInterfaceCount(); i++) {
                UsbInterface intf = dev.getInterface(i);
                boolean match;
                if (pass == 0) match = intf.getInterfaceClass() == 255 && intf.getInterfaceSubclass() == 66;
                else if (pass == 1) match = intf.getInterfaceClass() == 255;
                else match = intf.getInterfaceClass() == 0xfe || intf.getInterfaceClass() == 0x0a;
                if (!match) continue;
                UsbEndpoint in = null, out = null;
                for (int j = 0; j < intf.getEndpointCount(); j++) {
                    UsbEndpoint ep = intf.getEndpoint(j);
                    if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
                    if (ep.getDirection() == UsbConstants.USB_DIR_IN && in == null) in = ep;
                    else if (ep.getDirection() == UsbConstants.USB_DIR_OUT && out == null) out = ep;
                }
                if (in != null && out != null) {
                    UsbEnds e = new UsbEnds();
                    e.intf = intf; e.in = in; e.out = out;
                    return e;
                }
            }
        }
        return null;
    }

    private static String safeUsbStr(Object o) {
        try { return o == null ? "" : String.valueOf(o); } catch (Throwable e) { return ""; }
    }

    private String usbDiag() {
        StringBuilder sb = new StringBuilder();
        boolean hasHost = false;
        try { hasHost = ctx.getPackageManager().hasSystemFeature(PackageManager.FEATURE_USB_HOST); } catch (Throwable ignored) {}
        sb.append("USB Host支持: ").append(hasHost ? "是" : "否");
        if (usbManager == null) { sb.append("\nUsbManager 不可用"); return sb.toString(); }
        int total = 0;
        try {
            Map<String, UsbDevice> map = usbManager.getDeviceList();
            total = map == null ? 0 : map.size();
            sb.append("\n系统枚举到 USB 设备: ").append(total).append(" 个（未授权也能看到数量）");
            if (map != null) {
                int idx = 1;
                for (UsbDevice d : map.values()) {
                    sb.append("\n[").append(idx++).append("] ")
                            .append(String.format(Locale.US, "%04x:%04x", d.getVendorId(), d.getProductId()));
                    String prod = safeUsbStr(d.getProductName());
                    String man = safeUsbStr(d.getManufacturerName());
                    if (prod.length() > 0) sb.append(" 产品=").append(prod);
                    if (man.length() > 0) sb.append(" 厂商=").append(man);
                    int n = d.getInterfaceCount();
                    sb.append(" 接口数=").append(n);
                    for (int i = 0; i < n; i++) {
                        UsbInterface it = d.getInterface(i);
                        sb.append("\n    接口").append(i)
                                .append(" class=").append(it.getInterfaceClass())
                                .append(" sub=").append(it.getInterfaceSubclass())
                                .append(" proto=").append(it.getInterfaceProtocol())
                                .append(" 端点数=").append(it.getEndpointCount());
                        for (int j = 0; j < it.getEndpointCount(); j++) {
                            UsbEndpoint ep = it.getEndpoint(j);
                            String type = ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK ? "BULK"
                                    : ep.getType() == UsbConstants.USB_ENDPOINT_XFER_INT ? "INT"
                                    : ep.getType() == UsbConstants.USB_ENDPOINT_XFER_ISOC ? "ISOC" : "CTRL";
                            sb.append(" [").append(type)
                                    .append(ep.getDirection() == UsbConstants.USB_DIR_IN ? "/IN" : "/OUT").append("]");
                        }
                    }
                }
            }
        } catch (Throwable e) {
            sb.append("\n枚举异常: ").append(e.getMessage() == null ? e.toString() : e.getMessage());
        }
        if (total == 0) {
            sb.append("\n结论：手机完全没枚举到车机 USB 设备。请检查 OTG 转接头是否插在手机端、车机是否插在支持数据的 USB/ADB 口，并确认手机支持 OTG。");
        }
        return sb.toString();
    }

    private PendingIntent usbPermIntent() {
        Intent i = new Intent(USB_PERM_ACTION);
        i.setPackage(ctx.getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
        return PendingIntent.getBroadcast(ctx, 100, i, flags);
    }

    private void connectUsbInternal(UsbDevice dev, boolean requestIfMissing) throws Exception {
        synchronized (adbLock) {
            if (usbManager == null) throw new IOException("此手机不支持 USB Host（OTG）");
            if (dev == null) dev = findAdbDevice(usbManager);
            if (dev == null) throw new IOException("未检测到 USB ADB 设备：请用 OTG 线连接车机的 USB/ADB 口，并确认车机已开启 USB 调试");
            if (!usbManager.hasPermission(dev)) {
                if (requestIfMissing) {
                    usbManager.requestPermission(dev, usbPermIntent());
                    throw new IOException("USB 未授权，请在手机上点“允许”USB 访问");
                }
                throw new IOException("USB 未授权：请点设备页的“USB 有线连接”并在手机上允许 USB 访问");
            }
            UsbEnds ends = findAdbEnds(dev);
            if (ends == null) throw new IOException("这个 USB 设备没有可用的 ADB 接口（class 255/66/255）\n" + usbDiag());
            UsbDeviceConnection conn = usbManager.openDevice(dev);
            if (conn == null) throw new IOException("打开 USB 设备失败（可能被其他应用占用，或 OTG 供电不足）");
            if (!conn.claimInterface(ends.intf, true)) {
                try { conn.close(); } catch (Throwable ignored) {}
                throw new IOException("占用 USB ADB 接口失败");
            }
            if (adb != null) { try { adb.close(); } catch (Throwable ignored) {} }
            adb = null;
            connected = false;
            resetGateState();
            AdbClient c = new AdbClient(ctx);
            final String[] log = new String[] { "" };
            c.connectUsb(conn, ends.intf, ends.in, ends.out, new AdbClient.Logger() {
                @Override public void log(String line) { log[0] = line; }
            });
            adb = c;
            usbDevice = dev;
            String sn = "";
            try { sn = dev.getSerialNumber(); } catch (Throwable ignored) {}
            if (sn == null || sn.length() == 0) {
                try { sn = dev.getProductName(); } catch (Throwable ignored) {}
            }
            if (sn == null || sn.length() == 0) sn = String.format(Locale.US, "%04x:%04x", dev.getVendorId(), dev.getProductId());
            usbSerial = sn;
            mode = "usb";
            connected = true;
            sp.edit().putString(K_TRANSPORT, "usb").apply();
            model = quickModel(c);
        }
    }

    // ---------------- 车机 ADB 模式控制（打开 5555 / 锁定有线 ADB / 切回 USB 模式） ----------------

    private static String firstWlanIp(String shellText) {
        if (shellText == null) return "";
        Matcher m = Pattern.compile("inet\\s+(\\d{1,3}(?:\\.\\d{1,3}){3})").matcher(shellText);
        while (m.find()) {
            String ip = m.group(1);
            if (!ip.startsWith("127.")) return ip;
        }
        return "";
    }

    /** adbd 重启后按当前 transport 重连，最多等待 waitMs 毫秒 */
    private boolean reconnectAfterAdbdRestart(long waitMs) {
        long end = System.currentTimeMillis() + Math.max(1000, waitMs);
        while (System.currentTimeMillis() < end) {
            try {
                synchronized (adbLock) { hardClose(); }
                try { ensureConnection(); } catch (Throwable ignored) { }
                if (connected && adb != null && adb.isAlive()) return true;
            } catch (Throwable ignored) { }
            try { Thread.sleep(600); } catch (InterruptedException ignored) { break; }
        }
        return false;
    }

    private String carFilteredProp(String name, String fallback) {
        try {
            AdbClient.ShellResult r = sh("getprop " + name, 5000);
            String out = (r == null || r.output == null) ? "" : r.output.trim();
            String[] lines = out.split("\n");
            for (int i = lines.length - 1; i >= 0; i--) {
                String ln = lines[i].trim();
                if (ln.length() > 0) return ln;
            }
        } catch (Throwable ignored) { }
        return fallback;
    }

    private JSONObject apiCarAdbCtl(JSONObject p) {
        String action = p.optString("action", "");
        JSONObject o = new JSONObject();
        if ("lockUsb".equals(action)) {
            boolean sent = false;
            try {
                sh("setprop sys.usb.device_mode enable_persist", 8000);
                sent = true;
            } catch (Throwable e) {
                addLogLine("warn", "锁定有线 ADB 下发时连接瞬断（可能已生效）: " + e.getMessage());
            }
            try { Thread.sleep(900); } catch (InterruptedException ignored) { }
            String val = carFilteredProp("sys.usb.device_mode", "");
            String usbMode = carFilteredProp("persist.vendor.usb.mode", "");
            String usbCfg = carFilteredProp("sys.usb.config", "");
            boolean ok = "enable_persist".equals(val);
            P(o, "ok", ok);
            P(o, "value", val);
            P(o, "usb_mode", usbMode);
            P(o, "usb_config", usbCfg);
            P(o, "msg", ok
                    ? ("已锁定有线 ADB（sys.usb.device_mode=" + val + "，persist.vendor.usb.mode=" + usbMode + "）")
                    : (sent ? ("写入未确认：sys.usb.device_mode=" + val) : "连接已断开，请稍后重读属性确认"));
            addLogLine(ok ? "info" : "warn", "锁定有线 ADB: " + val + " / " + usbMode + " / " + usbCfg);
            return o;
        }
        if ("usbMode".equals(action)) {
            String prevMode = mode;
            boolean sent = false;
            try {
                AdbClient c = ensureAdbClient();
                AdbClient.Tunnel t = c.openTunnel("usb:", 3000);
                sent = true;
                try { t.close(); } catch (Throwable ignored) { }
            } catch (Throwable e) {
                addLogLine("warn", "adb usb 下发: " + e.getMessage());
            }
            try { Thread.sleep(1200); } catch (InterruptedException ignored) { }
            boolean back = false;
            if ("usb".equals(prevMode)) {
                back = reconnectAfterAdbdRestart(10000);
            } else {
                // 原来走无线 5555：adb usb 后车机不再监听 TCP，本机没有 USB 线可自动重连
                synchronized (adbLock) { hardClose(); }
                mode = "usb";
            }
            String svc = back ? carFilteredProp("service.adb.tcp.port", "") : "";
            P(o, "ok", sent);
            P(o, "reconnected", back);
            P(o, "msg", sent
                    ? (back ? ("已切回 USB 模式（5555 已关闭" + (svc.length() > 0 ? "，service.adb.tcp.port=" + svc : "") + "）")
                            : "已发送切回 USB 模式（5555 已关闭）；当前连接已断开，请插 OTG 线后点“USB 有线连接”")
                    : "切回 USB 模式失败：当前未连接车机");
            addLogLine(sent ? "info" : "error", "切回 USB 模式: " + o.optString("msg"));
            return o;
        }
        if ("open5555".equals(action)) {
            String prevMode = mode;
            String fallbackHost = host == null ? "" : host;
            String carIp = "";
            try {
                AdbClient.ShellResult r = sh("ip -4 addr show wlan0 2>/dev/null | grep 'inet '", 6000);
                carIp = firstWlanIp(r == null ? null : r.output);
            } catch (Throwable ignored) { }
            if (carIp.length() == 0 && "tcp".equals(prevMode)) carIp = fallbackHost;

            try {
                sh("setprop persist.adb.tcp.port 5555; setprop vendor.adbd.disable_tcp false", 12000);
            } catch (Throwable e) {
                addLogLine("warn", "写入 5555 属性时连接瞬断（属正常，随后重连继续）: " + e.getMessage());
            }
            try { Thread.sleep(1500); } catch (InterruptedException ignored) { }
            boolean back = reconnectAfterAdbdRestart(12000);

            boolean tcpSent = false;
            if (back) {
                try {
                    AdbClient c = adb;
                    if (c != null) {
                        AdbClient.Tunnel t = c.openTunnel("tcpip:5555", 4000);
                        tcpSent = true;
                        try { t.close(); } catch (Throwable ignored) { }
                    }
                } catch (Throwable e) {
                    addLogLine("warn", "adb tcpip 5555 下发: " + e.getMessage());
                }
            }
            try { Thread.sleep(1500); } catch (InterruptedException ignored) { }
            if (tcpSent || "usb".equals(prevMode)) back = reconnectAfterAdbdRestart(10000);

            String svc = back ? carFilteredProp("service.adb.tcp.port", "") : "";
            String persistPort = back ? carFilteredProp("persist.adb.tcp.port", "") : "";
            String disableTcp = back ? carFilteredProp("vendor.adbd.disable_tcp", "") : "";
            boolean ok = tcpSent && (!back || "5555".equals(svc));
            P(o, "ok", ok);
            P(o, "tcpip_sent", tcpSent);
            P(o, "reconnected", back);
            P(o, "ip", carIp);
            P(o, "port", 5555);
            P(o, "service_port", svc);
            P(o, "persist_port", persistPort);
            P(o, "disable_tcp", disableTcp);
            String addr = carIp.length() > 0 ? (carIp + ":5555") : "车机 wlan0 IP:5555";
            String msg;
            if (ok && back) {
                msg = "5555 端口已打开（" + addr + "，service.adb.tcp.port=" + svc + "）";
            } else if (ok) {
                msg = "已下发打开 5555 指令（" + addr + "）；连接暂未恢复，稍等后可点“USB 有线连接”或在无线页扫描 " + addr;
            } else if (!back) {
                msg = "属性已写入，但连接暂未恢复，无法下发 tcpip:5555；请稍后点“USB 有线连接”重试";
            } else {
                msg = "打开 5555 未成功（service.adb.tcp.port=" + svc + "，disable_tcp=" + disableTcp + "）";
            }
            P(o, "msg", msg);
            addLogLine(ok ? "info" : "error", "打开 5555 端口: " + msg);
            return o;
        }
        P(o, "ok", false);
        P(o, "msg", "未知操作: " + action);
        return o;
    }

    private JSONObject apiUsbConnect() {
        JSONObject o = new JSONObject();
        try {
            if (usbManager == null) {
                String diag = usbDiag();
                P(o, "ok", false); P(o, "msg", "此手机不支持 USB Host（OTG）"); P(o, "diag", diag);
                addLogLine("error", "USB: " + diag);
                return o;
            }
            UsbDevice dev = findAdbDevice(usbManager);
            if (dev == null) {
                String diag = usbDiag();
                boolean any = false;
                try { any = usbManager.getDeviceList() != null && !usbManager.getDeviceList().isEmpty(); } catch (Throwable ignored) {}
                String msg = any
                        ? "检测到了 USB 设备，但没有发现 ADB 接口（class 255/66/255）。请看下方 USB 诊断信息。"
                        : "未检测到 USB ADB 设备：手机没有枚举到车机 USB 设备。请看下方 USB 诊断信息。";
                P(o, "ok", false);
                P(o, "msg", msg);
                P(o, "diag", diag);
                addLogLine("error", "USB 未发现ADB设备: " + diag.replace("\n", " | "));
                return o;
            }
            if (!usbManager.hasPermission(dev)) {
                usbManager.requestPermission(dev, usbPermIntent());
                P(o, "ok", false);
                P(o, "pending", true);
                P(o, "msg", "已申请 USB 权限，请在手机上点“允许”，允许后会自动连接");
                return o;
            }
            connectUsbInternal(dev, false);
            P(o, "ok", true);
            P(o, "serial", serial());
            P(o, "model", model);
            addLogLine("info", "已通过 USB 有线连接车机: " + serial());
        } catch (Throwable e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            P(o, "ok", false);
            P(o, "msg", msg);
            P(o, "diag", usbDiag());
            addLogLine("error", "USB 连接失败: " + msg);
        }
        return o;
    }

    private void ensureConnection() throws Exception {
        synchronized (adbLock) {
            if (adb != null && connected && adb.isAlive()) return;
            if ("usb".equals(mode)) {
                connectUsbInternal(null, false);
                return;
            }
            if (host == null) throw new IOException("未连接车机：无线请在设备页扫描/输入 IP:5555；有线请用 OTG 线连接后点“USB 有线连接”");
            connectInternal(host, port, 8000, false);
        }
    }

    private AdbClient ensureAdbClient() throws Exception {
        ensureConnection();
        synchronized (adbLock) { return adb; }
    }

    private static String quickModel(AdbClient c) {
        try {
            String out = c.shellRaw("getprop ro.product.model", 5000, null, GATE_PROMPT);
            if (out != null) {
                for (String line : out.split("\n")) {
                    String ln = line.trim();
                    if (ln.length() > 0 && !looksLikePrompt(ln)) return ln;
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    // ------------------------------------------------------------------ shell 密码闸门

    private static boolean looksLikePrompt(String out) {
        if (out == null) return false;
        String s = out.toLowerCase(Locale.US);
        if (s.contains("please enter password")) return true;
        return s.contains("password") && (s.contains("enter") || s.contains("please") || s.contains("require"));
    }

    private static String gateFormLabel(String form) {
        if ("cmd".equals(form)) return "命令形式";
        if ("cmd_t".equals(form)) return "命令形式(pty)";
        if ("quoted".equals(form)) return "命令形式(引号)";
        if ("stdin".equals(form)) return "stdin 管道";
        return form == null ? "" : form;
    }

    /** 解析带 __CL_EXIT_:$? 标记的 shell 输出 */
    private static AdbClient.ShellResult parseMarkedShell(String out) {
        String text = out == null ? "" : out;
        String marker = "__CL_EXIT_:";
        int idx = text.lastIndexOf(marker);
        if (idx < 0) return new AdbClient.ShellResult(-1, text.trim());
        int exit = -1;
        String tail = text.substring(idx + marker.length());
        Matcher m = Pattern.compile("^(\\d+)").matcher(tail);
        if (m.find()) { try { exit = Integer.parseInt(m.group(1)); } catch (Throwable ignored) {} }
        String body = text.substring(0, idx);
        int ls = body.lastIndexOf('\n');
        if (ls >= 0) body = body.substring(0, ls);
        return new AdbClient.ShellResult(exit, body.trim());
    }

    private List<String> customCandidates() {
        List<String> out = new ArrayList<String>();
        try {
            JSONArray a = new JSONArray(sp.getString(K_GATE_CANDS, "[]"));
            for (int i = 0; i < a.length(); i++) {
                String s = a.optString(i, "");
                if (s.length() > 0 && !out.contains(s)) out.add(s);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private List<String> allCandidates() {
        List<String> out = new ArrayList<String>();
        for (String s : BUILTIN_GATE_PASSWORDS) if (s != null && s.length() > 0 && !out.contains(s)) out.add(s);
        for (String s : customCandidates()) if (!out.contains(s)) out.add(s);
        return out;
    }

    private void saveGate(String pwd, String form) {
        try { sp.edit().putString(K_GATE_PWD, pwd).putString(K_GATE_FORM, form).apply(); } catch (Throwable ignored) {}
    }

    private void applyUnlocked(String pwd, String form) {
        gatePassword = pwd == null ? "" : pwd;
        gateForm = form == null ? "" : form;
        gateLocked = false;
        gateChecked = true;
        if (!"stdin".equals(gateForm) && gateForm.length() > 0) {
            // 解锁后直接跑一次原始 shell 确认命令真的畅通；若新开流仍被拦，则改用 stdin 管道形式
            if (!gateTokenWorks()) {
                if (gateVerify(gatePassword, "stdin")) gateForm = "stdin";
            }
        }
    }

    private boolean gateTokenWorks() {
        try {
            String out = adb.shellRaw("echo __carlink_ok__", 6000, null, "__carlink_ok__", GATE_PROMPT);
            return out != null && out.contains("__carlink_ok__");
        } catch (Throwable e) {
            return false;
        }
    }

    /** 实测密码在指定下发形式下是否能过闸门（安装器同款四形式判定） */
    private boolean gateVerify(String pwd, String form) {
        if (pwd == null || pwd.length() == 0) return false;
        if (pwd.indexOf('\n') >= 0 || pwd.indexOf('\r') >= 0 || pwd.indexOf('\0') >= 0) return false;
        try {
            if ("stdin".equals(form)) {
                String out = adb.shellRaw("echo __carlink_ok__", 8000, pwd, "__carlink_ok__", GATE_PROMPT);
                return out != null && out.contains("__carlink_ok__");
            }
            String p = "quoted".equals(form) ? ("'" + pwd.replace("'", "'\\''") + "'") : pwd;
            String out = adb.shellRaw(p, 8000, null, GATE_PROMPT);
            return out != null && !looksLikePrompt(out);
        } catch (Throwable e) {
            return false;
        }
    }

    /** 硬校验：宽松判定通过且后续命令真的可用（stdin 形式自带 echo 校验） */
    private boolean gateHardConfirm(String pwd, String form) {
        if (!gateVerify(pwd, form)) return false;
        if ("stdin".equals(form)) return true;
        return gateTokenWorks();
    }

    /** 探测闸门状态；已探测过直接返回缓存结果（重连时 hardClose 会清掉） */
    private void probeGateState() {
        if (gateChecked) return;
        try {
            String out = adb.shellRaw("echo __carlink_ok__", 5000, null, "__carlink_ok__", GATE_PROMPT);
            if (out != null && out.contains("__carlink_ok__")) {
                gateLocked = false;
                gateForm = "";
                gatePassword = "";
                gateChecked = true;
                return;
            }
        } catch (Throwable ignored) {}
        gateLocked = true;
        gateChecked = true;
        gateForm = "";
        gatePassword = "";
        String saved = sp.getString(K_GATE_PWD, "");
        String form = sp.getString(K_GATE_FORM, "");
        if (saved != null && saved.length() > 0) {
            if (form == null || form.length() == 0) {
                for (String f : GATE_FORMS) {
                    if (gateHardConfirm(saved, f)) { applyUnlocked(saved, f); break; }
                }
            } else if (gateHardConfirm(saved, form)) {
                applyUnlocked(saved, form);
            }
        }
    }

    /** 确保闸门状态已探测；首次遇到闸门时静默跑一遍解锁链（缓存→候选→JDWP） */
    private void ensureGateReady(boolean force) {
        if (force) gateChecked = false;
        if (gateChecked) return;
        probeGateState();
        if (!gateLocked) return;
        JSONArray steps = new JSONArray();
        try {
            String src = gateUnlockChain(true, true, true, steps);
            if (src != null) addLogLine("info", "shell 闸门已解锁（来源：" + src + "，形式：" + gateFormLabel(gateForm) + "）");
            else addLogLine("warn", "shell 被密码闸门拦截，自动解锁未成功，可在闸门弹窗手工输入密码");
        } catch (Throwable ignored) {}
    }

    /**
     * 解锁链：已保存密码 → 内置/自定义候选表 → JDWP 反射读系统属性取密码。
     * 返回命中的来源（cache / candidate / jdwp），失败返回 null。
     */
    private String gateUnlockChain(boolean useCache, boolean useCand, boolean useJdwp, JSONArray steps) {
        String softPwd = null, softForm = null, softSrc = null;
        String savedForm = sp.getString(K_GATE_FORM, "");
        if (useCache) {
            String pwd = sp.getString(K_GATE_PWD, "");
            if (pwd != null && pwd.length() > 0) {
                List<String> forms = new ArrayList<String>();
                if (savedForm != null && savedForm.length() > 0) forms.add(savedForm);
                for (String f : GATE_FORMS) if (!forms.contains(f)) forms.add(f);
                for (String f : forms) {
                    if (gateHardConfirm(pwd, f)) {
                        applyUnlocked(pwd, f); saveGate(pwd, gateForm);
                        if (steps != null) steps.put("本机缓存密码通过（" + gateFormLabel(gateForm) + "）");
                        return "cache";
                    }
                    if (softPwd == null && gateVerify(pwd, f)) { softPwd = pwd; softForm = f; softSrc = "cache"; }
                }
                if (steps != null) steps.put("本机缓存密码未通过校验");
            } else if (steps != null) {
                steps.put("本机没有缓存密码");
            }
        }
        if (useCand) {
            List<String> cands = allCandidates();
            if (steps != null) steps.put("尝试候选密码表（" + cands.size() + " 个）");
            for (String pwd : cands) {
                for (String f : GATE_FORMS) {
                    if (gateHardConfirm(pwd, f)) {
                        applyUnlocked(pwd, f); saveGate(pwd, gateForm);
                        if (steps != null) steps.put("候选密码通过（" + gateFormLabel(gateForm) + "）");
                        return "candidate";
                    }
                    if (softPwd == null && gateVerify(pwd, f)) { softPwd = pwd; softForm = f; softSrc = "candidate"; }
                }
            }
            if (steps != null) steps.put("候选密码表都未通过");
        }
        if (useJdwp) {
            String pwd = recoverPasswordViaJdwp(steps);
            if (pwd != null && pwd.length() > 0) {
                for (String f : GATE_FORMS) {
                    if (gateHardConfirm(pwd, f)) {
                        applyUnlocked(pwd, f); saveGate(pwd, gateForm);
                        if (steps != null) steps.put("JDWP 取回的密码通过（" + gateFormLabel(gateForm) + "）");
                        return "jdwp";
                    }
                    if (softPwd == null && gateVerify(pwd, f)) { softPwd = pwd; softForm = f; softSrc = "jdwp"; }
                }
                if (steps != null) steps.put("JDWP 取回的密码未通过校验");
            }
        }
        if (softPwd != null) {
            // 只通过“不弹密码提示”的宽松判定：按安装器做法先启用，后续命令若仍被拦会自动改走 stdin
            applyUnlocked(softPwd, softForm);
            saveGate(softPwd, gateForm);
            if (steps != null) steps.put("按宽松规则启用（" + gateFormLabel(gateForm) + "）");
            return softSrc;
        }
        return null;
    }

    /** 在已挂起的跳板进程里反射 SystemProperties.get，把 shell 密码读回来 */
    private String recoverPasswordViaJdwp(JSONArray steps) {
        List<Integer> pids = listJdwpPids();
        if (steps != null) steps.put("adb jdwp 可调试进程: " + (pids.isEmpty() ? "无" : pids.toString()));
        if (pids.isEmpty()) return null;
        int tried = 0;
        int limit = Math.min(12, pids.size());
        for (int pid : pids) {
            if (tried++ >= limit) break;
            AdbClient.Tunnel tun = null;
            JdwpClient j = null;
            try {
                tun = adb.openTunnel("jdwp:" + pid, 8000);
                j = new JdwpClient(adb, tun);
                j.open();
                long[] threads = j.getAllThreads();
                if (threads.length == 0) throw new IOException("没有线程");
                boolean suspended = false;
                try { j.vmSuspend(); suspended = true; } catch (Throwable ignored) {}
                long tid = threads[0];
                for (String prop : GATE_PROP_NAMES) {
                    try {
                        String v = j.getProperty(prop, tid);
                        if (v != null && v.length() >= 4 && v.length() <= 64
                                && !v.startsWith("[") && v.indexOf(' ') < 0 && v.indexOf('\n') < 0) {
                            if (steps != null) steps.put("JDWP 从进程 " + pid + " 读到 " + prop);
                            if (suspended) { try { j.vmResume(); } catch (Throwable ignored) {} }
                            try { j.vmDispose(); } catch (Throwable ignored) {}
                            j.close();
                            return v;
                        }
                    } catch (Throwable ignored) {}
                }
                if (suspended) { try { j.vmResume(); } catch (Throwable ignored) {} }
                try { j.vmDispose(); } catch (Throwable ignored) {}
                j.close();
            } catch (Throwable e) {
                if (j != null) { try { j.vmResume(); } catch (Throwable ignored) {} try { j.vmDispose(); } catch (Throwable ignored) {} try { j.close(); } catch (Throwable ignored) {} }
                else if (tun != null) { try { tun.close(); } catch (Throwable ignored) {} }
            }
        }
        if (steps != null) steps.put("JDWP 反射读取系统属性未得到 shell 密码");
        return null;
    }

    private AdbClient.ShellResult sh(String cmd, int timeoutMs) throws Exception {
        synchronized (adbLock) {
            Exception last = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    ensureConnection();
                    return shLocked(cmd, timeoutMs);
                } catch (IOException e) {
                    last = e;
                    hardClose();
                    if (host == null && !"usb".equals(mode)) throw e;
                }
            }
            if (last instanceof Exception) throw last;
            throw new IOException("ADB 执行失败");
        }
    }

    /** 执行 shell（调用方需持有 adbLock）：按闸门状态选择原始 shell / stdin 管道 / 只读探测 */
    private AdbClient.ShellResult shLocked(String cmd, int timeoutMs) throws IOException {
        ensureGateReady(false);
        if (!gateLocked) {
            if ("stdin".equals(gateForm) && gatePassword != null && gatePassword.length() > 0) {
                String full = cmd + " 2>&1; echo __CL_EXIT_:$?";
                String out = adb.shellRaw(full, timeoutMs, gatePassword);
                return parseMarkedShell(out);
            }
            return adb.shell(cmd, timeoutMs);
        }
        // 有闸门但未解锁：遇到密码提示立即退出，避免卡到超时
        String full = cmd + " 2>&1; echo __CL_EXIT_:$?";
        String out = adb.shellRaw(full, timeoutMs, null, GATE_PROMPT, "__CL_EXIT_:");
        return parseMarkedShell(out);
    }

    private boolean push(File local, String remote, AdbClient.Progress progress) throws Exception {
        synchronized (adbLock) {
            Exception last = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    ensureConnection();
                    adb.pushFile(local, remote, progress);
                    return true;
                } catch (IOException e) {
                    last = e;
                    hardClose();
                    if (host == null && !"usb".equals(mode)) throw e;
                }
            }
            if (last != null) throw last;
            return false;
        }
    }

    private boolean pull(String remote, File local) throws Exception {
        synchronized (adbLock) {
            Exception last = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    ensureConnection();
                    adb.pullFile(remote, local, null);
                    return true;
                } catch (IOException e) {
                    last = e;
                    hardClose();
                    if (host == null && !"usb".equals(mode)) throw e;
                }
            }
            if (last != null) throw last;
            return false;
        }
    }

    // ------------------------------------------------------------------ dispatcher

    public JSONObject handle(String name, JSONObject p) {
        if (p == null) p = new JSONObject();
        if (!isPollName(name)) addOpLog(name, p);
        try {
            return dispatch(name, p);
        } catch (Throwable e) {
            JSONObject err = new JSONObject();
            P(err, "ok", false);
            P(err, "error", e.getMessage() == null ? e.toString() : e.getMessage());
            P(err, "msg", e.getMessage() == null ? e.toString() : e.getMessage());
            if ("state".equals(name)) {
                P(err, "adb_path", "内置 ADB（手机直连）");
                P(err, "adb_version", "内置 ADB");
                P(err, "adb_ok", true);
                P(err, "devices", new JSONArray());
                P(err, "serial", "");
            }
            return err;
        }
    }

    private boolean isPollName(String n) {
        return "state".equals(n) || "job".equals(n) || "logs".equals(n) || "gate.probe".equals(n)
                || "gate.candidates".equals(n);
    }

    private void addOpLog(String name, JSONObject p) {
        synchronized (opLogs) {
            JSONObject o = new JSONObject();
            logSeq++;
            P(o, "i", logSeq);
            P(o, "t", now());
            P(o, "k", "op");
            P(o, "lvl", "info");
            String ps = p == null ? "" : p.toString();
            if (ps.length() > 140) ps = ps.substring(0, 140) + "…";
            P(o, "m", name + (ps.equals("{}") ? "" : " " + ps));
            opLogs.add(o);
            if (opLogs.size() > 500) opLogs.remove(0);
        }
    }

    private JSONObject dispatch(String name, JSONObject p) throws Exception {
        if ("state".equals(name)) return apiState();
        if ("adb.set".equals(name)) {
            JSONObject o = new JSONObject();
            P(o, "ok", true); P(o, "version", "内置 ADB · 手机直连");
            return o;
        }
        if ("device.connect".equals(name)) return apiConnect(p);
        if ("device.pair".equals(name)) return apiPair(p);
        if ("device.usb".equals(name)) return apiUsbConnect();
        if ("device.adbctl".equals(name)) return apiCarAdbCtl(p);
        if ("device.disconnect".equals(name)) {
            userDisconnected = true;
            synchronized (adbLock) { hardClose(); }
            JSONObject o = new JSONObject(); P(o, "ok", true); return o;
        }
        if ("device.select".equals(name)) {
            JSONObject o = new JSONObject(); P(o, "ok", true); return o;
        }
        if ("device.switch".equals(name)) {
            if ("usb".equals(p.optString("mode"))) return apiUsbConnect();
            JSONObject o = new JSONObject();
            if ("wireless".equals(p.optString("mode"))) {
                P(o, "ok", true); P(o, "ip", host == null ? phoneIp() : host);
            } else {
                P(o, "ok", false); P(o, "msg", "不支持的切换模式");
            }
            return o;
        }
        if ("device.info".equals(name)) return apiDeviceInfo();
        if ("discover.nets".equals(name)) return apiNets();
        if ("discover.mdns".equals(name)) return apiMdnsDiscover();
        if ("discover.scan".equals(name)) return apiScan(p);
        if ("discover.adbport".equals(name)) return apiFindAdbPort(p);
        if ("discover.arp".equals(name)) return apiArp();
        if ("job".equals(name)) {
            JSONObject o = new JSONObject();
            Job j = getJob(p.optString("id"));
            if (j == null) P(o, "job", JSONObject.NULL);
            else P(o, "job", j.toJson());
            return o;
        }
        if ("job.cancel".equals(name)) {
            Job j = getJob(p.optString("id"));
            if (j != null) { j.cancelled = true; synchronized (j) { j.state = "cancelled"; } }
            JSONObject o = new JSONObject(); P(o, "ok", true); return o;
        }
        if ("install.start".equals(name)) return apiInstall(p);
        if ("analyze".equals(name)) return apiAnalyze(p);
        if ("local.list".equals(name)) {
            JSONObject o = new JSONObject();
            P(o, "path", "/sdcard");
            JSONArray rows = new JSONArray();
            JSONObject r = new JSONObject();
            P(r, "name", "Download"); P(r, "dir", true); P(r, "path", "/sdcard/Download");
            rows.put(r);
            P(o, "rows", rows);
            return o;
        }
        if ("dev.apks".equals(name)) return apiDevApks(p);
        if ("apps.start".equals(name)) return apiAppsStart(p);
        if ("app.action".equals(name)) return apiAppAction(p);
        if ("app.export".equals(name)) return apiAppExport(p);
        if ("app.backup".equals(name)) return apiAppBackup(p);
        if ("app.background".equals(name)) return apiAppBackground(p);
        if ("procs".equals(name)) return apiProcs(p);
        if ("proc.kill".equals(name)) {
            AdbClient.ShellResult r = sh("kill -9 " + (int) p.optDouble("pid", 0), 8000);
            JSONObject o = new JSONObject(); P(o, "ok", r.exitCode == 0); P(o, "out", r.output); return o;
        }
        if ("perf.all".equals(name)) return apiPerf();
        if ("boot.items".equals(name)) return apiBootItems(p);
        if ("boot.set".equals(name)) return apiBootSet(p);
        if ("files".equals(name)) return apiFiles(p);
        if ("file.op".equals(name)) return apiFileOp(p);
        if ("file.upload".equals(name)) return apiFileUpload(p);
        if ("file.download".equals(name)) return apiFileDownload(p);
        if ("screenshot".equals(name)) return apiScreenshot();
        if ("logcat.start".equals(name)) {
            logcatRunning = true;
            synchronized (logSeen) { logSeen.clear(); }
            JSONObject o = new JSONObject(); P(o, "ok", true); return o;
        }
        if ("logcat.stop".equals(name)) {
            logcatRunning = false;
            JSONObject o = new JSONObject(); P(o, "ok", true); return o;
        }
        if ("logcat.tail".equals(name)) return apiLogcatTail();
        if ("logcat.snapshot".equals(name)) return apiLogcatSnapshot(p);
        if ("logcat.clear".equals(name)) {
            sh("logcat -c", 8000);
            synchronized (logSeen) { logSeen.clear(); }
            JSONObject o = new JSONObject(); P(o, "ok", true); return o;
        }
        if ("common_ops".equals(name)) return apiCommonOps();
        if ("shell".equals(name)) return apiShell(p);
        if ("props".equals(name)) return apiProps(p);
        if ("prop.set".equals(name)) {
            AdbClient.ShellResult r = sh("setprop " + q(p.optString("key")) + " " + q(p.optString("value")), 8000);
            JSONObject o = new JSONObject(); P(o, "ok", r.exitCode == 0); P(o, "out", r.output); return o;
        }
        if ("logs".equals(name)) return apiLogs(null);
        if ("logs.clear".equals(name)) {
            synchronized (opLogs) { opLogs.clear(); }
            JSONObject o = new JSONObject(); P(o, "ok", true); return o;
        }
        if (name.startsWith("gate.")) return apiGate(name, p);
        if ("quit".equals(name)) {
            JSONObject o = new JSONObject(); P(o, "ok", true); return o;
        }
        JSONObject o = new JSONObject();
        P(o, "ok", false); P(o, "error", "未知接口: " + name);
        return o;
    }

    // ------------------------------------------------------------------ state / device

    private JSONObject apiState() {
        JSONObject o = new JSONObject();
        P(o, "adb_path", "内置 ADB（手机直连 · USB/TCP）");
        P(o, "adb_version", "内置 ADB · Android");
        P(o, "adb_ok", true);
        P(o, "transport", mode);
        JSONArray devs = new JSONArray();
        boolean alive = connected && adb != null && adb.isAlive();
        if (alive) {
            JSONObject d = new JSONObject();
            P(d, "serial", serial());
            P(d, "state", "device");
            P(d, "model", model);
            devs.put(d);
            P(o, "serial", serial());
        } else {
            P(o, "serial", "");
        }
        P(o, "devices", devs);
        P(o, "host", host == null ? "" : host);
        P(o, "port", port);
        P(o, "connected", alive);
        return o;
    }

    private JSONObject apiConnect(JSONObject p) {
        JSONObject o = new JSONObject();
        String ip = p.optString("ip", "").trim();
        int pt = p.optInt("port", 5555);
        if (ip.length() == 0) { P(o, "ok", false); P(o, "msg", "请输入车机 IP"); return o; }
        try {
            userDisconnected = false;
            connectInternal(ip, pt, 8000, true);
            P(o, "ok", true); P(o, "msg", "已连接");
            addLogLine("info", "已连接车机 " + ip + ":" + pt);
        } catch (Throwable e) {
            P(o, "ok", false);
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            P(o, "msg", msg);
            if (e instanceof AdbTls.PairingRequiredException) {
                P(o, "need_pair", true);
                P(o, "pair_hint", "该端口是车机无线调试（TLS）端口：请在车机打开“无线调试 → 使用配对码配对设备”，把 6 位配对码填到“无线调试配对码”里点“配对并连接”");
                addLogLine("warn", "连接 " + ip + ":" + pt + " 需要配对：" + msg);
            } else {
                addLogLine("error", "连接 " + ip + ":" + pt + " 失败: " + msg);
            }
        }
        return o;
    }

    /** 用 6 位配对码完成无线调试配对，成功后自动通过 mDNS 连接车机无线调试端口 */
    private JSONObject apiPair(JSONObject p) {
        final Job job = newJob("pair");
        final String code = p.optString("code", "").trim();
        final String wantIp = p.optString("ip", "").trim();
        final int manualPairPort = p.optInt("pair_port", 0);
        JSONObject o = new JSONObject();
        if (!code.matches("\\d{4,8}")) {
            synchronized (job) { job.error = "请输入车机上显示的配对码（一般为 6 位数字）"; job.state = "done"; }
            P(o, "job", job.toJson());
            return o;
        }
        Thread th = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    userDisconnected = false;
                    job.addLog("正在搜索车机的无线调试配对端口（_adb-tls-pairing._tcp）…");
                    List<JSONObject> pairingCands = new ArrayList<JSONObject>();
                    if (manualPairPort > 0 && wantIp.length() > 0) {
                        JSONObject f = new JSONObject();
                        P(f, "ip", wantIp); P(f, "port", manualPairPort); P(f, "type", "pairing");
                        pairingCands.add(f);
                    } else {
                        pairingCands = discoverMdnsService("_adb-tls-pairing._tcp.", 4000);
                    }
                    if (pairingCands.isEmpty()) {
                        throw new IOException("没有发现配对端口：请确认车机已打开“无线调试 → 使用配对码配对设备”页面（保持显示），并且手机和车机在同一局域网");
                    }
                    // 填了车机 IP 时优先配对同 IP 的车机
                    if (wantIp.length() > 0) {
                        List<JSONObject> preferred = new ArrayList<JSONObject>();
                        for (int i = 0; i < pairingCands.size(); i++) {
                            if (wantIp.equals(pairingCands.get(i).optString("ip"))) preferred.add(pairingCands.get(i));
                        }
                        if (!preferred.isEmpty()) pairingCands = preferred;
                    }
                    PrivateKey key = AdbTls.getOrCreatePrivateKey(ctx);
                    X509Certificate cert = AdbTls.getOrCreateCertificate(ctx, key);
                    String pairedIp = "";
                    String lastErr = "";
                    for (int i = 0; i < pairingCands.size(); i++) {
                        JSONObject f = pairingCands.get(i);
                        String ip = f.optString("ip", "");
                        int pt = f.optInt("port", 0);
                        if (ip.length() == 0 || pt <= 0) continue;
                        job.addLog("尝试配对 " + ip + ":" + pt + "…");
                        try {
                            AdbPairing.pair(ip, pt, code, key, cert, AdbTls.DEVICE_NAME);
                            pairedIp = ip;
                            job.addLog("配对成功（" + ip + ":" + pt + "）");
                            break;
                        } catch (Throwable e) {
                            lastErr = e.getMessage() == null ? e.toString() : e.getMessage();
                            job.addLog("配对 " + ip + ":" + pt + " 失败: " + lastErr);
                        }
                    }
                    if (pairedIp.length() == 0) throw new IOException("配对失败：" + lastErr);

                    job.addLog("配对成功，正在查找车机无线调试连接端口（_adb-tls-connect._tcp）…");
                    String connErr = "";
                    // 配对成功后车机 adbd 会重载密钥并重启无线调试端口，这里多轮重试，端口变化时重新 mDNS 发现
                    for (int round = 0; round < 6; round++) {
                        if (round > 0) Thread.sleep(1200); else Thread.sleep(666);
                        List<JSONObject> connCands = discoverMdnsService("_adb-tls-connect._tcp.", 3000);
                        List<JSONObject> tryList = new ArrayList<JSONObject>();
                        for (int i = 0; i < connCands.size(); i++) {
                            JSONObject f = connCands.get(i);
                            if (pairedIp.equals(f.optString("ip")) || wantIp.length() == 0) tryList.add(f);
                        }
                        if (tryList.isEmpty()) tryList = connCands;
                        for (int i = 0; i < tryList.size(); i++) {
                            JSONObject f = tryList.get(i);
                            String ip = f.optString("ip", "");
                            int pt = f.optInt("port", 0);
                            if (ip.length() == 0 || pt <= 0) continue;
                            try {
                                connectInternal(ip, pt, 8000, true);
                                JSONObject r = new JSONObject();
                                P(r, "ip", ip); P(r, "port", pt); P(r, "adb", true); P(r, "msg", "已配对连接"); P(r, "name", f.optString("name")); P(r, "type", "tls");
                                synchronized (job) { job.found.put(r); }
                                job.addLog("已连接车机 " + ip + ":" + pt);
                                return;
                            } catch (Throwable e) {
                                connErr = e.getMessage() == null ? e.toString() : e.getMessage();
                                if (round == 0) job.addLog("连接 " + ip + ":" + pt + " 失败: " + connErr + "，等待车机重新开放端口后重试…");
                            }
                        }
                    }

                    // mDNS 被拦/车机不广播时，配对其实已经成功：直接并发扫配对 IP 的无线调试随机端口兜底
                    job.addLog("mDNS 没找到已配对连接端口，改为扫描 " + pairedIp + " 的无线调试端口（"
                            + TLS_SCAN_FROM + "-" + TLS_SCAN_TO + "）…");
                    int scanPort = scanAdbPortOnHost(pairedIp, TLS_SCAN_FROM, TLS_SCAN_TO, job, 0, 1);
                    if (scanPort > 0) {
                        job.addLog("扫描发现无线调试端口 " + pairedIp + ":" + scanPort + "，尝试连接…");
                        try {
                            connectInternal(pairedIp, scanPort, 8000, true);
                            JSONObject r = new JSONObject();
                            P(r, "ip", pairedIp); P(r, "port", scanPort); P(r, "adb", true);
                            P(r, "msg", "扫描发现并连接"); P(r, "name", ""); P(r, "type", "tls");
                            synchronized (job) { job.found.put(r); }
                            job.addLog("已连接车机 " + pairedIp + ":" + scanPort);
                            return;
                        } catch (Throwable e) {
                            connErr = e.getMessage() == null ? e.toString() : e.getMessage();
                        }
                    }
                    throw new IOException("配对成功，但没连上无线调试端口：" + connErr
                            + "（已尝试 mDNS 和端口扫描；可重新打开车机无线调试后再点配对）");
                } catch (Throwable e) {
                    synchronized (job) { job.error = e.getMessage() == null ? e.toString() : e.getMessage(); }
                    addLogLine("warn", "无线调试配对失败: " + job.error);
                } finally {
                    synchronized (job) { job.setPct(100); job.state = "done"; }
                }
            }
        }, "adb-pair");
        th.setDaemon(true);
        th.start();
        P(o, "job", job.toJson());
        return o;
    }

    private String phoneIp() {
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (ni.isLoopback() || !ni.isUp()) continue;
                Enumeration<InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    InetAddress a = as.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        String s = a.getHostAddress();
                        if (s != null && !s.startsWith("169.254.")) return s;
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                int ip = wm.getConnectionInfo().getIpAddress();
                if (ip != 0) {
                    return String.format(Locale.US, "%d.%d.%d.%d", ip & 255, (ip >> 8) & 255, (ip >> 16) & 255, (ip >> 24) & 255);
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private JSONObject apiDeviceInfo() throws Exception {
        String script =
                "echo K_model=$(getprop ro.product.model);" +
                "echo K_brand=$(getprop ro.product.brand);" +
                "echo K_manufacturer=$(getprop ro.product.manufacturer);" +
                "echo K_board=$(getprop ro.product.board);" +
                "echo K_device=$(getprop ro.product.device);" +
                "echo K_serial=$(getprop ro.serialno);" +
                "echo K_android=$(getprop ro.build.version.release);" +
                "echo K_sdk=$(getprop ro.build.version.sdk);" +
                "echo K_build=$(getprop ro.build.display.id);" +
                "echo K_abi=$(getprop ro.product.cpu.abi);" +
                "echo K_resolution=$(wm size 2>/dev/null | tr '\\n' ' ');" +
                "echo K_density=$(wm density 2>/dev/null | tr '\\n' ' ');" +
                "echo K_ip=$(ip -4 addr show wlan0 2>/dev/null | grep -m1 'inet ' | awk '{print $2}');" +
                "echo K_cpu=$(grep -m1 'model name' /proc/cpuinfo 2>/dev/null | cut -d: -f2-);" +
                "echo K_shell_user=$(id -un 2>/dev/null);" +
                "echo K_root=$(which su 2>/dev/null | head -n 1);" +
                "echo K_fingerprint=$(getprop ro.build.fingerprint)";
        AdbClient.ShellResult r = sh(script, 15000);
        Map<String, String> m = new HashMap<String, String>();
        for (String line : r.output.split("\n")) {
            if (!line.startsWith("K_")) continue;
            int eq = line.indexOf('=');
            if (eq < 0) continue;
            m.put(line.substring(2, eq), line.substring(eq + 1).trim());
        }
        JSONObject info = new JSONObject();
        P(info, "model", get(m, "model"));
        P(info, "brand", get(m, "brand"));
        P(info, "manufacturer", get(m, "manufacturer"));
        P(info, "board", get(m, "board"));
        P(info, "device", get(m, "device"));
        P(info, "serial", get(m, "serial"));
        P(info, "android", get(m, "android"));
        P(info, "sdk", get(m, "sdk"));
        P(info, "build", get(m, "build"));
        P(info, "abi", get(m, "abi"));
        String res = get(m, "resolution").replace("\n", " ").trim();
        if (res.contains(":")) res = res.substring(res.indexOf(':') + 1).trim();
        P(info, "resolution", res);
        String den = get(m, "density").replace("\n", " ").trim();
        if (den.contains(":")) den = den.substring(den.indexOf(':') + 1).trim();
        P(info, "density", den);
        String ip = get(m, "ip");
        P(info, "ip", ip.contains("/") ? ip.substring(0, ip.indexOf('/')) : ip);
        String cpu = get(m, "cpu");
        P(info, "cpu", cpu);
        String user = get(m, "shell_user");
        P(info, "shell_user", user);
        String root = get(m, "root");
        boolean hasRoot = root.length() > 0;
        P(info, "root", hasRoot);
        String fp = get(m, "fingerprint");
        P(info, "fingerprint", fp);
        String all = (get(m, "model") + " " + get(m, "board") + " " + get(m, "device") + " " + fp).toLowerCase(Locale.US);
        boolean is8155 = all.contains("8155") || all.contains("sa8155") || all.contains("altay");
        P(info, "is8155", is8155);

        JSONObject o = new JSONObject();
        P(o, "ok", true);
        P(o, "info", info);
        return o;
    }

    private static String get(Map<String, String> m, String k) {
        String v = m.get(k);
        return v == null ? "" : v;
    }

    // ------------------------------------------------------------------ discovery

    private static boolean isIpv4(String s) {
        if (s == null) return false;
        String[] p = s.trim().split("\\.");
        if (p.length != 4) return false;
        try {
            for (String x : p) {
                if (x.length() == 0) return false;
                int v = Integer.parseInt(x);
                if (v < 0 || v > 255) return false;
            }
            return true;
        } catch (Throwable ignored) { return false; }
    }

    private static boolean isConnectionRefused(Throwable e) {
        if (!(e instanceof java.net.ConnectException)) return false;
        String m = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.US);
        return m.contains("refused") || m.contains("econnrefused");
    }

    private Set<String> localOwnIps() {
        Set<String> out = new HashSet<String>();
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (ni.isLoopback() || !ni.isUp()) continue;
                Enumeration<InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    InetAddress a = as.nextElement();
                    if (a instanceof Inet4Address) {
                        String s = a.getHostAddress();
                        if (s != null) out.add(s);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    /** 读取本机 ARP/邻居表；/proc/net/arp 被 Android 10+ SELinux 拦截时退回 ip neigh。 */
    private List<String> readArpNeighbors() {
        LinkedHashSet<String> out = new LinkedHashSet<String>();
        Set<String> own = localOwnIps();
        try {
            BufferedReader br = new BufferedReader(new FileReader("/proc/net/arp"));
            String line;
            boolean first = true;
            try {
                while ((line = br.readLine()) != null) {
                    if (first) { first = false; continue; }
                    String[] t = line.trim().split("\\s+");
                    if (t.length < 4) continue;
                    if ("0x0".equals(t[2]) || "00:00:00:00:00:00".equals(t[3])) continue;
                    if (!isIpv4(t[0]) || own.contains(t[0])) continue;
                    out.add(t[0]);
                }
            } finally {
                try { br.close(); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        if (out.isEmpty()) {
            BufferedReader br = null;
            try {
                Process p = Runtime.getRuntime().exec(new String[] { "/system/bin/ip", "neigh", "show" });
                br = new BufferedReader(new java.io.InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
                String line;
                while ((line = br.readLine()) != null) {
                    String ln = line.trim();
                    if (ln.length() == 0) continue;
                    String up = ln.toUpperCase(Locale.US);
                    if (up.contains("FAILED") || up.contains("INCOMPLETE")) continue;
                    String[] t = ln.split("\\s+");
                    if (t.length < 1) continue;
                    if (!isIpv4(t[0]) || own.contains(t[0])) continue;
                    out.add(t[0]);
                }
                try { p.waitFor(); } catch (Throwable ignored) {}
            } catch (Throwable ignored) {
            } finally {
                try { if (br != null) br.close(); } catch (Throwable ignored) {}
            }
        }
        return new ArrayList<String>(out);
    }

    /** 当前 WiFi/热点的 /24 网段前缀（跳过蜂窝、VPN、tun 等接口） */
    private List<String> localWifiSubnetPrefixes(String seededHost) {
        LinkedHashSet<String> out = new LinkedHashSet<String>();
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (ni.isLoopback() || !ni.isUp()) continue;
                String name = ni.getName() == null ? "" : ni.getName().toLowerCase(Locale.US);
                if (name.startsWith("rmnet") || name.contains("rmnet") || name.startsWith("ccmni")
                        || name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("dummy")) continue;
                Enumeration<InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    InetAddress a = as.nextElement();
                    if (!(a instanceof Inet4Address)) continue;
                    String s = a.getHostAddress();
                    if (s == null || s.startsWith("127.") || s.startsWith("169.254.")) continue;
                    String[] p = s.split("\\.");
                    if (p.length == 4) out.add(p[0] + "." + p[1] + "." + p[2] + ".");
                }
            }
        } catch (Throwable ignored) {}
        if (isIpv4(seededHost)) {
            String[] p = seededHost.trim().split("\\.");
            if (p.length == 4) out.add(p[0] + "." + p[1] + "." + p[2] + ".");
        }
        List<String> list = new ArrayList<String>(out);
        if (list.size() > 3) list = new ArrayList<String>(list.subList(0, 3));
        return list;
    }

    /**
     * 在 WiFi/热点 /24 网段里探测活跃主机：连接 5555 成功或明确 ECONNREFUSED 都说明主机在线。
     * 手机上 /proc/net/arp 常被系统限制读取，这一步是不依赖 root 的替代兜底。
     */
    private List<String> findLiveHostsOnWifi(Set<String> seeded) {
        final LinkedHashSet<String> live = new LinkedHashSet<String>();
        List<String> prefixes = localWifiSubnetPrefixes(seeded == null || seeded.isEmpty() ? "" : seeded.iterator().next());
        if (prefixes.isEmpty()) return new ArrayList<String>(live);
        Set<String> own = localOwnIps();
        final List<String> targets = new ArrayList<String>();
        for (String prefix : prefixes) {
            for (int i = 1; i <= 254; i++) {
                String ip = prefix + i;
                if (own.contains(ip)) continue;
                targets.add(ip);
            }
        }
        if (targets.isEmpty()) return new ArrayList<String>(live);
        ExecutorService pool = Executors.newFixedThreadPool(96);
        try {
            for (final String ip : targets) {
                pool.submit(new Runnable() {
                    @Override public void run() {
                        Socket s = new Socket();
                        boolean alive = false;
                        try {
                            s.connect(new InetSocketAddress(ip, 5555), 180);
                            alive = true;
                        } catch (Throwable e) {
                            if (isConnectionRefused(e)) alive = true;
                        } finally {
                            try { s.close(); } catch (Throwable ignored) {}
                        }
                        if (alive) synchronized (live) { live.add(ip); }
                    }
                });
            }
            pool.shutdown();
            pool.awaitTermination(12, TimeUnit.SECONDS);
        } catch (Throwable ignored) {
        } finally {
            try { pool.shutdownNow(); } catch (Throwable ignored) {}
        }
        // TCP 探测过程中内核会顺便完成 ARP 解析；再读一次邻居表，能捞到“端口被 drop 但主机在线”的车机
        List<String> postArp = readArpNeighbors();
        synchronized (live) {
            live.addAll(postArp);
            return new ArrayList<String>(live);
        }
    }

    /** 对单个 IP 并发扫描一段端口，用 ADB CNXN 探测找到真正的 ADB/TLS 端口；未找到返回 0 */
    private int scanAdbPortOnHost(final String ip, final int from, final int to,
                                  final Job job, final int ipIndex, final int ipTotal) {
        final AtomicInteger next = new AtomicInteger(from);
        final AtomicInteger hit = new AtomicInteger(0);
        final AtomicInteger done = new AtomicInteger(0);
        final AtomicBoolean stop = new AtomicBoolean(false);
        final int span = Math.max(1, to - from + 1);
        ExecutorService pool = Executors.newFixedThreadPool(TLS_SCAN_WORKERS);
        try {
            for (int i = 0; i < TLS_SCAN_WORKERS; i++) {
                pool.submit(new Runnable() {
                    @Override public void run() {
                        while (!stop.get() && !(job != null && job.cancelled)) {
                            int pt = next.getAndIncrement();
                            if (pt > to) break;
                            if (testAdbPort(ip, pt)) {
                                if (hit.compareAndSet(0, pt)) stop.set(true);
                                break;
                            }
                            int d = done.incrementAndGet();
                            if (job != null && (d & 1023) == 0) {
                                int part = (int) (((long) d * 100L) / span);
                                int pct = ipTotal <= 1 ? Math.min(99, part)
                                        : Math.min(99, (ipIndex * 100 / ipTotal) + part / ipTotal);
                                job.setPct(pct);
                            }
                        }
                    }
                });
            }
            pool.shutdown();
            while (!pool.awaitTermination(500, TimeUnit.MILLISECONDS)) {
                if (job != null && job.cancelled) {
                    stop.set(true);
                    pool.shutdownNow();
                    break;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try { pool.shutdownNow(); } catch (Throwable ignored) {}
        }
        return hit.get();
    }

    private JSONObject apiNets() {
        LinkedHashSet<String> set = new LinkedHashSet<String>();
        if (host != null && host.contains(".")) {
            String[] p = host.split("\\.");
            if (p.length == 4) set.add(p[0] + "." + p[1] + "." + p[2] + ".0/24");
        }
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (ni.isLoopback() || !ni.isUp()) continue;
                Enumeration<InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    InetAddress a = as.nextElement();
                    if (!(a instanceof Inet4Address)) continue;
                    String s = a.getHostAddress();
                    if (s == null || s.startsWith("127.") || s.startsWith("169.254.")) continue;
                    String[] p = s.split("\\.");
                    if (p.length == 4) set.add(p[0] + "." + p[1] + "." + p[2] + ".0/24");
                }
            }
        } catch (Throwable ignored) {}
        JSONArray arr = new JSONArray();
        for (String s : set) arr.put(s);
        JSONObject o = new JSONObject();
        P(o, "nets", arr);
        return o;
    }

    /** 用 NsdManager 搜索一类服务，返回 [{ip, port, name, type, service}]；需在子线程调用 */
    private List<JSONObject> discoverMdnsService(final String type, int waitMs) {
        final List<JSONObject> out = Collections.synchronizedList(new ArrayList<JSONObject>());
        final Set<String> seen = Collections.synchronizedSet(new HashSet<String>());
        final NsdManager nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
        if (nsd == null) return new ArrayList<JSONObject>();
        WifiManager.MulticastLock mlock = null;
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                mlock = wm.createMulticastLock("carlink-mdns");
                mlock.setReferenceCounted(false);
                mlock.acquire();
            }
        } catch (Throwable ignored) {}
        final Handler main = new Handler(Looper.getMainLooper());
        final NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
            @Override public void onDiscoveryStarted(String regType) {}
            @Override public void onServiceFound(final NsdServiceInfo info) {
                try {
                    nsd.resolveService(info, new NsdManager.ResolveListener() {
                        @Override public void onServiceResolved(NsdServiceInfo si) {
                            String ip = "";
                            try { if (si.getHost() != null) ip = si.getHost().getHostAddress(); } catch (Throwable ignored) {}
                            int pt = si.getPort();
                            if (ip == null || ip.length() == 0 || ip.startsWith("127.") || pt <= 0) return;
                            String key = ip + ":" + pt;
                            if (!seen.add(key)) return;
                            try {
                                JSONObject f = new JSONObject();
                                P(f, "ip", ip);
                                P(f, "port", pt);
                                P(f, "name", si.getServiceName() == null ? "" : si.getServiceName());
                                P(f, "type", type.indexOf("tls") >= 0 ? "tls" : "tcp");
                                P(f, "service", type);
                                P(f, "adb", false);
                                P(f, "msg", "mDNS 发现");
                                out.add(f);
                            } catch (Throwable ignored) {}
                        }
                        @Override public void onResolveFailed(NsdServiceInfo si, int err) {}
                    });
                } catch (Throwable ignored) {}
            }
            @Override public void onServiceLost(NsdServiceInfo info) {}
            @Override public void onDiscoveryStopped(String regType) {}
            @Override public void onStartDiscoveryFailed(String regType, int err) {}
            @Override public void onStopDiscoveryFailed(String regType, int err) {}
        };
        main.post(new Runnable() {
            @Override public void run() {
                try { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, dl); } catch (Throwable ignored) {}
            }
        });
        try { Thread.sleep(Math.max(300, waitMs)); } catch (InterruptedException ignored) {}
        main.post(new Runnable() {
            @Override public void run() {
                try { nsd.stopServiceDiscovery(dl); } catch (Throwable ignored) {}
            }
        });
        try { Thread.sleep(150); } catch (InterruptedException ignored) {}
        try { if (mlock != null && mlock.isHeld()) mlock.release(); } catch (Throwable ignored) {}
        synchronized (out) { return new ArrayList<JSONObject>(out); }
    }

    private JSONObject apiMdnsDiscover() {
        JSONObject o = new JSONObject();
        final Job job = newJob("mdns");
        Thread th = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    if (ctx.getSystemService(Context.NSD_SERVICE) == null) {
                        synchronized (job) { job.error = "此手机不支持 mDNS（NsdManager 不可用）"; job.state = "done"; }
                        return;
                    }
                    List<JSONObject> all = new ArrayList<JSONObject>();
                    // 先找无线调试 TLS 服务（Android 11+，端口随机），再找传统 adb tcpip 服务
                    all.addAll(discoverMdnsService("_adb-tls-connect._tcp.", 3000));
                    all.addAll(discoverMdnsService("_adb._tcp.", 1500));
                    LinkedHashSet<String> seen = new LinkedHashSet<String>();
                    for (int i = 0; i < all.size(); i++) {
                        JSONObject f = all.get(i);
                        String key = f.optString("ip") + ":" + f.optInt("port");
                        if (!seen.add(key)) continue;
                        synchronized (job) {
                            job.found.put(f);
                            job.setPct(Math.min(90, 20 + job.found.length() * 15));
                            job.addLog("mDNS 发现无线 ADB " + key + "（" + ("tls".equals(f.optString("type")) ? "_adb-tls-connect._tcp" : "_adb._tcp") + "）");
                        }
                    }
                    synchronized (job) {
                        job.setPct(100);
                        if (job.found.length() == 0) job.error = "mDNS 未发现无线 ADB（请填写车机 IP 后扫描端口，或确认手机和车机在同一局域网）";
                        job.state = "done";
                    }
                } catch (Throwable e) {
                    synchronized (job) {
                        job.error = e.getMessage() == null ? e.toString() : e.getMessage();
                        job.pct = 100;
                        job.state = "done";
                    }
                }
            }
        }, "mdns-discover");
        th.setDaemon(true);
        th.start();
        P(o, "job", job.toJson());
        return o;
    }

    private JSONObject apiScan(JSONObject p) {
        final Job job = newJob("scan");
        final List<String> nets = new ArrayList<String>();
        JSONArray na = p.optJSONArray("nets");
        if (na != null) for (int i = 0; i < na.length(); i++) nets.add(na.optString(i));
        String one = p.optString("net", "");
        if (one.length() > 0 && !nets.contains(one)) nets.add(one);
        if (nets.isEmpty()) {
            JSONObject n = apiNets();
            JSONArray nn = n.optJSONArray("nets");
            if (nn != null) for (int i = 0; i < nn.length(); i++) nets.add(nn.optString(i));
        }
        final List<Integer> ports = new ArrayList<Integer>();
        JSONArray pa = p.optJSONArray("ports");
        if (pa != null) for (int i = 0; i < pa.length(); i++) { int v = pa.optInt(i, 0); if (v > 0) ports.add(v); }
        if (ports.isEmpty()) ports.add(5555);

        final List<String> targets = new ArrayList<String>();
        for (String net : nets) {
            String prefix;
            String s = net.trim();
            if (s.endsWith("/24")) s = s.substring(0, s.length() - 3);
            if (s.endsWith(".0")) s = s.substring(0, s.length() - 2);
            int slash = s.indexOf('/');
            if (slash > 0) s = s.substring(0, slash);
            String[] parts = s.split("\\.");
            if (parts.length == 4) prefix = parts[0] + "." + parts[1] + "." + parts[2] + ".";
            else if (parts.length == 3) prefix = parts[0] + "." + parts[1] + "." + parts[2] + ".";
            else continue;
            for (int i = 1; i <= 254; i++) targets.add(prefix + i);
        }
        final int total = Math.max(1, targets.size() * ports.size());
        final AtomicInteger done = new AtomicInteger(0);
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                ExecutorService pool = Executors.newFixedThreadPool(64);
                try {
                    for (final String ip : targets) {
                        if (job.cancelled) break;
                        for (final int pt : ports) {
                            if (job.cancelled) break;
                            pool.submit(new Runnable() {
                                @Override public void run() {
                                    if (job.cancelled) return;
                                    Socket s = new Socket();
                                    try {
                                        s.connect(new InetSocketAddress(ip, pt), 260);
                                        JSONObject f = new JSONObject();
                                        P(f, "ip", ip); P(f, "port", pt); P(f, "model", "");
                                        P(f, "adb", false); P(f, "msg", "端口开放");
                                        synchronized (job) { job.found.put(f); }
                                    } catch (Throwable ignored) {
                                    } finally {
                                        try { s.close(); } catch (Throwable ignored) {}
                                        int d = done.incrementAndGet();
                                        job.setPct(d * 100 / total);
                                    }
                                }
                            });
                        }
                    }
                    pool.shutdown();
                    pool.awaitTermination(120, TimeUnit.SECONDS);
                } catch (Throwable e) {
                    synchronized (job) { job.error = String.valueOf(e.getMessage()); }
                }
                synchronized (job) { job.pct = 100; job.state = job.cancelled ? "cancelled" : "done"; }
            }
        }, "lan-scan");
        t.setDaemon(true);
        t.start();
        JSONObject o = new JSONObject();
        P(o, "job", job.toJson());
        return o;
    }

    private static boolean testAdbPort(String ip, int port) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(ip, port), 180);
            s.setSoTimeout(550);
            byte[] payload = "host::features=shell_v2,cmd\0".getBytes(StandardCharsets.UTF_8);
            byte[] h = new byte[24];
            int cmd = 0x4e584e43; // CNXN
            putLe32b(h, 0, cmd);
            putLe32b(h, 4, 0x01000000);
            putLe32b(h, 8, 256 * 1024);
            putLe32b(h, 12, payload.length);
            int sum = 0;
            for (byte b : payload) sum += (b & 0xff);
            putLe32b(h, 16, sum);
            putLe32b(h, 20, cmd ^ 0xffffffff);
            OutputStream os = s.getOutputStream();
            os.write(h);
            os.write(payload);
            os.flush();
            InputStream is = s.getInputStream();
            byte[] rh = new byte[24];
            int done = 0;
            while (done < 24) {
                int n = is.read(rh, done, 24 - done);
                if (n < 0) break;
                done += n;
            }
            if (done < 4) return false;
            int rcmd = (rh[0] & 0xff) | ((rh[1] & 0xff) << 8) | ((rh[2] & 0xff) << 16) | ((rh[3] & 0xff) << 24);
            return rcmd == 0x4e584e43 || rcmd == 0x48545541 || rcmd == 0x534c5453; // CNXN / AUTH / STLS（无线调试TLS端口）
        } catch (Throwable ignored) {
            return false;
        } finally {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private static void putLe32b(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xff);
        b[off + 1] = (byte) ((v >>> 8) & 0xff);
        b[off + 2] = (byte) ((v >>> 16) & 0xff);
        b[off + 3] = (byte) ((v >>> 24) & 0xff);
    }

    private JSONObject apiFindAdbPort(JSONObject p) {
        JSONObject o = new JSONObject();
        final Job job = newJob("findport");
        final String reqIp = p.optString("ip", "").trim();
        final int from = Math.max(1, p.optInt("start", 1));
        final int to = Math.min(65535, p.optInt("end", 65535));
        final List<String> ips = new ArrayList<String>();
        if (isIpv4(reqIp)) ips.add(reqIp);
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    if (ips.isEmpty()) {
                        job.addLog("未填车机 IP，先把上次地址、局域网邻居/活跃主机作为候选…");
                        LinkedHashSet<String> cands = new LinkedHashSet<String>();
                        String sh = host != null && host.length() > 0 ? host : sp.getString(K_HOST, "");
                        if (isIpv4(sh)) cands.add(sh);
                        List<String> arp = readArpNeighbors();
                        if (!arp.isEmpty()) {
                            cands.addAll(arp);
                            job.addLog("邻居/ARP 候选 " + arp.size() + " 个: " + arp);
                        } else {
                            job.addLog("读不到 ARP 表（系统限制），改用网段活跃主机探测…");
                        }
                        List<String> live = findLiveHostsOnWifi(cands);
                        if (!live.isEmpty()) {
                            cands.addAll(live);
                            job.addLog("活跃主机 " + live.size() + " 个: " + live);
                        }
                        if (cands.isEmpty()) {
                            throw new IOException("没有找到局域网候选 IP：请确认手机已连车机 WiFi/热点，或手动填写车机 IP");
                        }
                        ips.addAll(cands);
                    }
                    if (ips.size() == 1) {
                        job.addLog("扫描 " + ips.get(0) + " 端口 " + from + "-" + to + " 查找无线 ADB...");
                    } else {
                        job.addLog("候选 IP " + ips.size() + " 个，逐个扫描端口 " + from + "-" + to + " 查找无线 ADB...");
                    }
                    for (int idx = 0; idx < ips.size(); idx++) {
                        if (job.cancelled) break;
                        String cur = ips.get(idx);
                        if (ips.size() > 1) job.addLog("扫描 " + cur + " 的端口…");
                        int pt = scanAdbPortOnHost(cur, from, to, job, idx, ips.size());
                        if (pt > 0) {
                            JSONObject f = new JSONObject();
                            P(f, "ip", cur); P(f, "port", pt); P(f, "model", "");
                            P(f, "adb", true); P(f, "msg", "ADB 端口");
                            synchronized (job) {
                                job.found.put(f);
                                job.addLog("发现 ADB 端口: " + cur + ":" + pt);
                                job.setPct(100);
                                job.state = "done";
                            }
                            return;
                        }
                    }
                    synchronized (job) {
                        if (job.error.length() == 0) {
                            job.error = "没有找到 ADB 端口（已尝试 " + ips.size() + " 个候选 IP）";
                        }
                    }
                } catch (Throwable e) {
                    synchronized (job) {
                        job.error = e.getMessage() == null ? e.toString() : e.getMessage();
                    }
                } finally {
                    synchronized (job) {
                        job.setPct(100);
                        if ("running".equals(job.state)) job.state = job.cancelled ? "cancelled" : "done";
                    }
                }
            }
        }, "find-adb-port");
        t.setDaemon(true);
        t.start();
        P(o, "job", job.toJson());
        return o;
    }

    private JSONObject apiArp() {
        JSONArray found = new JSONArray();
        List<String> arp = readArpNeighbors();
        for (String ip : arp) {
            JSONObject f = new JSONObject();
            P(f, "ip", ip); P(f, "port", 5555);
            found.put(f);
        }
        JSONObject o = new JSONObject();
        P(o, "ok", true);
        P(o, "found", found);
        return o;
    }

    // ------------------------------------------------------------------ install

private void putInstallResult(Job job, boolean ok, String stage, String msg) {
        try {
            JSONObject r = new JSONObject();
            P(r, "ok", ok);
            P(r, "stage", stage);
            P(r, "message", msg);
            job.results.put(r);
        } catch (Throwable ignored) {}
        job.setPct(100);
    }

    private JSONObject apiInstall(final JSONObject p) {
        final Job job = newJob("install");
        final JSONArray files = p.optJSONArray("files");
        final String pkgHint = p.optString("package", "").trim();
        final boolean grant = p.optBoolean("grant", true);
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    if (files == null || files.length() == 0) {
                        putInstallResult(job, false, "input", "没有选择 APK 文件");
                        return;
                    }
                    String path = files.optString(0);
                    job.addLog("准备安装: " + path);
                    File local = new File(path);
                    String filesDir = ctx.getFilesDir().getAbsolutePath();
                    boolean isLocal = path.startsWith(filesDir + File.separator) || path.startsWith(ctx.getCacheDir().getAbsolutePath() + File.separator);
                    if (!isLocal) {
                        if (!path.startsWith("/")) throw new IOException("不支持的 APK 路径: " + path);
                        File tmp = new File(uploadDir, "dev_" + System.currentTimeMillis() + "_" + safeName(path));
                        job.addLog("先把车机上的 APK 拉回手机: " + path);
                        job.setPct(3);
                        pull(path, tmp);
                        local = tmp;
                    }
                    if (!local.exists()) throw new IOException("APK 文件不存在: " + path);
                    long size = local.length();
                    if (size <= 0) throw new IOException("APK 文件为空");
                    job.addLog("APK 大小: " + String.format(Locale.US, "%.2f MB", size / 1024.0 / 1024.0));

                    PackageManager pm = ctx.getPackageManager();
                    PackageInfo pi = null;
                    try { pi = pm.getPackageArchiveInfo(local.getAbsolutePath(), PackageManager.GET_PERMISSIONS); } catch (Throwable ignored) {}
                    String pkg = pkgHint;
                    if (pkg.length() == 0 && pi != null && pi.packageName != null) pkg = pi.packageName;
                    if (pkg == null || pkg.length() == 0) throw new IOException("无法从 APK 解析包名（JDWP 会话安装需要包名提示）");
                    String[] perms = pi != null ? pi.requestedPermissions : null;
                    job.addLog("目标包名: " + pkg);
                    job.addLog("安装方式: JDWP 跳板进程反射调 PackageInstaller 会话（与安装器一致，不走 pm install）");

                    int code = installViaJdwp(job, local, pkg);
                    if (code < 0) {
                        putInstallResult(job, false, "JDWP", "JDWP 安装失败");
                        return;
                    }
                    job.setPct(96);
                    if (grant) {
                        job.addLog("安装完成，补充授权中（pm grant / appops）…");
                        try { grantAll(job, pkg, perms); } catch (Throwable e) { job.addLog("授权步骤异常: " + e.getMessage()); }
                    }
                    putInstallResult(job, true, "JDWP", code == 1 ? "安装完成" : "安装请求已提交（30 秒内未读到新的 lastUpdateTime，请留意车机安装结果）");
                } catch (Throwable e) {
                    job.addLog("✘ 安装异常: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
                    putInstallResult(job, false, "error", e.getMessage() == null ? e.toString() : e.getMessage());
                } finally {
                    synchronized (job) { job.state = job.cancelled ? "cancelled" : "done"; }
                }
            }
        }, "install-job");
        t.setDaemon(true);
        t.start();
        JSONObject o = new JSONObject();
        P(o, "job", job.toJson());
        return o;
    }

    // ------------------------------------------------------------------ JDWP 跳板安装（移植自安装器）

    private static final class Proc {
        int pid;
        int uid = -1;
        String name = "";
    }

    private static int parseIntSafe(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Throwable e) { return -1; }
    }

    private List<Integer> listJdwpPids() {
        List<Integer> out = new ArrayList<Integer>();
        AdbClient.Tunnel t = null;
        try {
            t = adb.openTunnel("jdwp", 6000);
            byte[] data = t.readAll();
            String s = new String(data, StandardCharsets.UTF_8);
            for (String line : s.split("\\r?\\n")) {
                String ln = line.trim();
                if (ln.length() == 0) continue;
                try { out.add(Integer.valueOf(Integer.parseInt(ln))); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {
        } finally {
            if (t != null) { try { t.close(); } catch (Throwable ignored) {} }
        }
        return out;
    }

    private List<Proc> listProcesses() {
        List<Proc> list = new ArrayList<Proc>();
        AdbClient.ShellResult r = null;
        try { r = sh("ps -A -o PID,UID,NAME", 8000); } catch (Throwable ignored) {}
        if (r != null && r.output != null) parsePs(r.output, list, true);
        if (list.isEmpty()) {
            try { r = sh("ps -A", 8000); } catch (Throwable ignored) {}
            if (r != null && r.output != null) parsePs(r.output, list, false);
        }
        return list;
    }

    private static void parsePs(String out, List<Proc> list, boolean withUid) {
        for (String line : out.split("\\r?\\n")) {
            String[] p = line.trim().split("\\s+");
            if (p.length < 3) continue;
            try {
                Proc pr = new Proc();
                if (withUid) {
                    if (!p[0].matches("\\d+")) continue;
                    pr.pid = Integer.parseInt(p[0]);
                    pr.uid = parseIntSafe(p[1]);
                    pr.name = p[2];
                } else {
                    if (!p[1].matches("\\d+")) continue; // USER PID ...
                    pr.pid = Integer.parseInt(p[1]);
                    pr.name = p[p.length - 1];
                }
                if (pr.name != null && pr.name.length() > 0) list.add(pr);
            } catch (Throwable ignored) {}
        }
    }

    private static boolean nameMatches(String name, String pref) {
        if (name == null || pref == null) return false;
        if (name.equals(pref)) return true;
        // ps 输出的进程名可能被截断（15 字符），允许前缀匹配
        return name.length() >= 6 && pref.startsWith(name);
    }

    /** 按安装器规则排序跳板候选：①首选名且 uid=1000 → ②所有 uid=1000 → ③首选名 → ④其余；只使用 adb jdwp 中仍存活的进程，最多 40 个 */
    private List<Proc> orderJumpCandidates(List<Integer> jdwpPids, List<Proc> procs) {
        List<Proc> out = new ArrayList<Proc>();
        if (jdwpPids == null || jdwpPids.isEmpty()) return out;
        Map<Integer, Proc> byPid = new HashMap<Integer, Proc>();
        for (Proc p : procs) {
            if (p == null || p.name == null) continue;
            if (p.name.contains("engineeringmode")) continue;
            byPid.put(p.pid, p);
        }
        List<Integer> alive = new ArrayList<Integer>();
        for (int pid : jdwpPids) {
            if (procs != null && !procs.isEmpty() && !byPid.containsKey(pid)) continue;
            alive.add(pid);
        }
        LinkedHashSet<Integer> order = new LinkedHashSet<Integer>();
        for (String pref : PREFERRED_JUMP_PROCESSES) {
            for (int pid : alive) {
                Proc p = byPid.get(pid);
                if (p != null && p.uid == 1000 && nameMatches(p.name, pref)) { order.add(pid); break; }
            }
        }
        for (int pid : alive) {
            Proc p = byPid.get(pid);
            if (p != null && p.uid == 1000) order.add(pid);
        }
        for (String pref : PREFERRED_JUMP_PROCESSES) {
            for (int pid : alive) {
                Proc p = byPid.get(pid);
                if (p != null && nameMatches(p.name, pref)) { order.add(pid); break; }
            }
        }
        order.addAll(alive);
        for (int pid : order) {
            Proc p = byPid.get(pid);
            if (p == null) { p = new Proc(); p.pid = pid; p.name = "(未在 ps 中找到)"; }
            out.add(p);
            if (out.size() >= 40) break;
        }
        return out;
    }

    private static String describeProcs(List<Proc> list, int max) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size() && i < max; i++) {
            if (sb.length() > 0) sb.append(", ");
            Proc p = list.get(i);
            sb.append(p.pid).append(":").append(p.name);
        }
        if (list.size() > max) sb.append(" …共").append(list.size()).append("个");
        return sb.toString();
    }

    private String dumpsysLastUpdate(String pkg) {
        try {
            AdbClient.ShellResult r = sh("dumpsys package " + q(pkg) + " 2>/dev/null | grep lastUpdateTime | head -1", 8000);
            String out = r.output == null ? "" : r.output.trim();
            if (out.length() == 0 || looksLikePrompt(out)) return null;
            int nl = out.indexOf('\n');
            if (nl >= 0) out = out.substring(0, nl).trim();
            return out.length() == 0 ? null : out;
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * 主流程：加锁后依次 门禁 → 列 jdwp 进程 → 排跳板 → 唤醒 → attach → 建 PackageInstaller 会话写 APK → commit → lastUpdateTime 确认。
     * 返回 1 = 已确认安装，0 = 已提交但未确认。
     */
    private int installViaJdwp(final Job job, File apk, final String pkg) throws Exception {
        synchronized (adbLock) {
            ensureConnection();
            ensureGateReady(false);
            if (gateLocked) {
                job.addLog("shell 仍被密码闸门拦截，安装流程内再次尝试解锁…");
                JSONArray steps = new JSONArray();
                String src = gateUnlockChain(true, true, true, steps);
                if (src != null) job.addLog("闸门已解锁（" + src + " · " + gateFormLabel(gateForm) + "）");
                else job.addLog("警告: 闸门未解锁，ps/dumpsys 校验可能不可用，继续尝试 JDWP 安装");
            } else if (gateForm.length() > 0) {
                job.addLog("shell 闸门已解锁（" + gateFormLabel(gateForm) + "）");
            } else {
                job.addLog("shell 无密码闸门");
            }

            String before = dumpsysLastUpdate(pkg);
            job.addLog("安装前 lastUpdateTime: " + (before == null ? "（空）" : before));

            List<Integer> jdwpPids = listJdwpPids();
            job.addLog("adb jdwp 可调试进程: " + (jdwpPids.isEmpty() ? "无" : jdwpPids.toString()));
            if (jdwpPids.isEmpty()) {
                // 静默模式：不启动工程模式、不切前台，只做短暂重试，避免 adbd 响应慢造成误判
                for (int attempt = 0; attempt < 2 && jdwpPids.isEmpty(); attempt++) {
                    try { Thread.sleep(600); } catch (InterruptedException ignored) {}
                    jdwpPids = listJdwpPids();
                }
                job.addLog("静默模式不启动工程模式；adb jdwp 重试结果: " + (jdwpPids.isEmpty() ? "仍为空" : jdwpPids.toString()));
            }
            List<Proc> procs = listProcesses();
            if (procs.isEmpty()) job.addLog("ps 未取到进程表（闸门影响），按 adb jdwp 原始顺序尝试");
            List<Proc> candidates = orderJumpCandidates(jdwpPids, procs);
            if (candidates.isEmpty()) {
                throw new IOException("车机上没有可用的可调试进程（adb jdwp 为空），无法静默安装；请确认车机已有可调试进程在运行后重试");
            }
            job.addLog("跳板候选: " + describeProcs(candidates, 8));

            int limit = Math.min(40, candidates.size());
            int tried = 0;
            StringBuilder errs = new StringBuilder();
            for (Proc c : candidates) {
                if (tried >= limit) break;
                if (job.cancelled) throw new IOException("已取消");
                tried++;
                job.addLog("—— 尝试跳板 [" + tried + "/" + limit + "] pid=" + c.pid + " " + c.name);
                AdbClient.Tunnel tunnel = null;
                JdwpClient j = null;
                long thread = 0;
                try {
                    tunnel = adb.openTunnel("jdwp:" + c.pid, 8000);
                    j = new JdwpClient(adb, tunnel);
                    j.open();
                    job.addLog("JDWP 已握手，正在挂起跳板…");
                    thread = j.findThreadForInstall(12000);
                    job.addLog("跳板已挂起，开始 PackageInstaller 会话安装");
                    job.setPct(8);
                    doPackageInstallerInstall(j, thread, job, apk, pkg);
                    job.setPct(91);
                    j.cleanup(thread);
                    j.close();
                    j = null;
                    tunnel = null;
                    boolean confirmed = waitInstallConfirmed(job, pkg, before, 30000);
                    if (confirmed) {
                        job.addLog("✔ lastUpdateTime 已变化，安装已确认");
                        return 1;
                    }
                    job.addLog("安装请求已提交，30 秒内未观察到 lastUpdateTime 变化");
                    return 0;
                } catch (Throwable e) {
                    String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                    job.addLog("跳板 pid=" + c.pid + " 失败: " + msg);
                    if (errs.length() > 0) errs.append("；");
                    errs.append(c.pid).append(":").append(msg);
                    if (j != null) {
                        try { j.cleanup(thread); } catch (Throwable ignored) {}
                        try { j.close(); } catch (Throwable ignored) {}
                    } else if (tunnel != null) {
                        try { tunnel.close(); } catch (Throwable ignored) {}
                    }
                    try { Thread.sleep(300); } catch (InterruptedException ignored) {}
                }
            }
            throw new IOException("所有跳板进程都失败（共尝试 " + tried + " 个）：" + errs);
        }
    }

    private static long needObj(JdwpClient.InvokeResult r, String what) throws IOException {
        if (r == null || !r.ok) throw new IOException(what + " 失败: " + (r == null ? "无返回" : r.error));
        if (r.value == null || !r.value.isObject() || r.value.num == 0) throw new IOException(what + " 返回空对象");
        return r.value.num;
    }

    private static void checkVoid(JdwpClient.InvokeResult r, String what) throws IOException {
        if (r == null || !r.ok) throw new IOException(what + " 失败: " + (r == null ? "无返回" : r.error));
    }

    private void doPackageInstallerInstall(JdwpClient j, long thread, Job job, File apk, final String pkg) throws Exception {
        final int T = 15000;
        List<JdwpClient.Value> none = Collections.<JdwpClient.Value>emptyList();

        long clsAT = j.getClassId("Landroid/app/ActivityThread;");
        long mCurrentApp = j.findMethod(clsAT, "currentApplication", "()Landroid/app/Application;");
        long app = needObj(j.invokeStatic(clsAT, thread, mCurrentApp, none, T), "ActivityThread.currentApplication");
        j.disableCollection(app);

        long clsCtx = j.getClassId("Landroid/content/Context;");
        long mGetPm = j.findMethod(clsCtx, "getPackageManager", "()Landroid/content/pm/PackageManager;");
        long pm = needObj(j.invokeMethod(app, thread, clsCtx, mGetPm, none, T), "Context.getPackageManager");
        j.disableCollection(pm);

        long clsPm = j.getClassId("Landroid/content/pm/PackageManager;");
        long mGetPi = j.findMethod(clsPm, "getPackageInstaller", "()Landroid/content/pm/PackageInstaller;");
        long pi = needObj(j.invokeMethod(pm, thread, clsPm, mGetPi, none, T), "PackageManager.getPackageInstaller");
        j.disableCollection(pi);

        long clsSP = j.getClassId("Landroid/content/pm/PackageInstaller$SessionParams;");
        long ctorSP = j.findMethod(clsSP, "<init>", "(I)V");
        long sp = needObj(j.newInstance(clsSP, thread, ctorSP, Collections.singletonList(JdwpClient.intVal(1)), T), "new SessionParams(1)");
        j.disableCollection(sp);

        long mSetPkg = j.findMethod(clsSP, "setAppPackageName", "(Ljava/lang/String;)V");
        checkVoid(j.invokeMethod(sp, thread, clsSP, mSetPkg, Collections.singletonList(JdwpClient.strVal(j.createString(pkg))), T), "SessionParams.setAppPackageName");

        long mSetSize = j.findMethod(clsSP, "setSize", "(J)V");
        checkVoid(j.invokeMethod(sp, thread, clsSP, mSetSize, Collections.singletonList(JdwpClient.longVal(apk.length())), T), "SessionParams.setSize");

        long mSetInst = j.findMethod(clsSP, "setInstallerPackageName", "(Ljava/lang/String;)V");
        checkVoid(j.invokeMethod(sp, thread, clsSP, mSetInst, Collections.singletonList(JdwpClient.strVal(j.createString("com.android.packageinstaller"))), T), "SessionParams.setInstallerPackageName");

        long clsPI = j.getClassId("Landroid/content/pm/PackageInstaller;");
        long mCreate = j.findMethod(clsPI, "createSession", "(Landroid/content/pm/PackageInstaller$SessionParams;)I");
        JdwpClient.InvokeResult cr = j.invokeMethod(pi, thread, clsPI, mCreate, Collections.singletonList(JdwpClient.objVal(sp)), T);
        if (!cr.ok || cr.value == null) throw new IOException("createSession 失败: " + cr.error);
        int sessionId = (int) cr.value.num;
        job.addLog("PackageInstaller 会话已创建 sessionId=" + sessionId);

        long mOpen = j.findMethod(clsPI, "openSession", "(I)Landroid/content/pm/PackageInstaller$Session;");
        long session = needObj(j.invokeMethod(pi, thread, clsPI, mOpen, Collections.singletonList(JdwpClient.intVal(sessionId)), T), "openSession");
        j.disableCollection(session);

        long clsSession = j.getClassId("Landroid/content/pm/PackageInstaller$Session;");
        long mOpenWrite = j.findMethod(clsSession, "openWrite", "(Ljava/lang/String;JJ)Ljava/io/OutputStream;");
        List<JdwpClient.Value> owArgs = new ArrayList<JdwpClient.Value>();
        owArgs.add(JdwpClient.strVal(j.createString("base.apk")));
        owArgs.add(JdwpClient.longVal(0L));
        owArgs.add(JdwpClient.longVal(apk.length()));
        long out = needObj(j.invokeMethod(session, thread, clsSession, mOpenWrite, owArgs, T), "session.openWrite");
        j.disableCollection(out);

        transferApk(j, thread, out, apk, job);

        long clsOS = j.getClassId("Ljava/io/OutputStream;");
        long mCloseOut = j.findMethod(clsOS, "close", "()V");
        checkVoid(j.invokeMethod(out, thread, clsOS, mCloseOut, none, T), "OutputStream.close");

        // 结果回执：PendingIntent.getBroadcast(app, 0, new Intent("com.sa8155.poc.INSTALL_RESULT"), 0x0A000000)
        long clsIntent = j.getClassId("Landroid/content/Intent;");
        long ctorIntent = j.findMethod(clsIntent, "<init>", "(Ljava/lang/String;)V");
        long intent = needObj(j.newInstance(clsIntent, thread, ctorIntent, Collections.singletonList(JdwpClient.strVal(j.createString("com.sa8155.poc.INSTALL_RESULT"))), T), "new Intent");
        long clsPending = j.getClassId("Landroid/app/PendingIntent;");
        long mGetBroadcast = j.findMethod(clsPending, "getBroadcast", "(Landroid/content/Context;ILandroid/content/Intent;I)Landroid/app/PendingIntent;");
        List<JdwpClient.Value> gbArgs = new ArrayList<JdwpClient.Value>();
        gbArgs.add(JdwpClient.objVal(app));
        gbArgs.add(JdwpClient.intVal(0));
        gbArgs.add(JdwpClient.objVal(intent));
        gbArgs.add(JdwpClient.intVal(0x0A000000));
        long pending = needObj(j.invokeStatic(clsPending, thread, mGetBroadcast, gbArgs, T), "PendingIntent.getBroadcast");
        long mGetSender = j.findMethod(clsPending, "getIntentSender", "()Landroid/content/IntentSender;");
        long sender = needObj(j.invokeMethod(pending, thread, clsPending, mGetSender, none, T), "PendingIntent.getIntentSender");

        long mCommit = j.findMethod(clsSession, "commit", "(Landroid/content/IntentSender;)V");
        checkVoid(j.invokeMethod(session, thread, clsSession, mCommit, Collections.singletonList(JdwpClient.objVal(sender)), T), "session.commit");
        job.addLog("已调用 commit()，等待系统安装");
    }

    private void transferApk(JdwpClient j, long thread, long outObj, File apk, Job job) throws Exception {
        long clsOS = j.getClassId("Ljava/io/OutputStream;");
        long mWrite = j.findMethod(clsOS, "write", "([BII)V");
        long total = apk.length();
        int[] sizes = new int[] { 32768, 16384, 8192, 4096 };
        boolean done = false;
        long sent = 0;
        int chosen = 0;
        String lastErr = "";
        for (int si = 0; si < sizes.length && !done; si++) {
            int chunk = sizes[si];
            FileInputStream fis = null;
            boolean wroteAny = false;
            try {
                fis = new FileInputStream(apk);
                byte[] buf = new byte[chunk];
                sent = 0;
                int lastPct = -1;
                while (true) {
                    if (job.cancelled) throw new IOException("已取消");
                    int n = fis.read(buf);
                    if (n <= 0) break;
                    byte[] data = (n == buf.length) ? buf : Arrays.copyOf(buf, n);
                    int timeout = wroteAny ? 30000 : 8000;
                    long arr = j.newByteArray(n);
                    j.setByteArray(arr, data, n, timeout);
                    JdwpClient.InvokeResult wr = j.invokeMethod(outObj, thread, clsOS, mWrite,
                            Arrays.asList(JdwpClient.arrVal(arr), JdwpClient.intVal(0), JdwpClient.intVal(n)), timeout);
                    if (!wr.ok) throw new IOException("OutputStream.write 失败: " + wr.error);
                    wroteAny = true;
                    sent += n;
                    int pct = (int) (10 + sent * 80 / Math.max(1L, total));
                    if (pct != lastPct) {
                        lastPct = pct;
                        job.setPct(pct);
                        if (pct / 10 != (int) ((10 + (sent - n) * 80 / Math.max(1L, total))) / 10) {
                            job.addLog("写入 APK: " + pct + "%（" + (sent / 1024) + " KB）");
                        }
                    }
                }
                done = true;
                chosen = chunk;
            } catch (Throwable e) {
                lastErr = e.getMessage() == null ? e.toString() : e.getMessage();
                if (wroteAny) throw new IOException("APK 传输中断（已写入 " + sent + " 字节）: " + lastErr);
                job.addLog("块大小 " + chunk + " 不可用（" + lastErr + "），尝试更小的块");
            } finally {
                try { if (fis != null) fis.close(); } catch (Throwable ignored) {}
            }
        }
        if (!done) throw new IOException("APK 写入会话失败（块大小自适应都失败）: " + lastErr);
        if (sent < total) throw new IOException("APK 写入不完整: " + sent + "/" + total);
        job.setPct(90);
        job.addLog("APK 已写入会话（" + sent + " 字节，块大小 " + chosen + "）");
    }

    private boolean waitInstallConfirmed(Job job, String pkg, String before, long maxMs) {
        long deadline = System.currentTimeMillis() + maxMs;
        int i = 0;
        while (System.currentTimeMillis() < deadline) {
            if (job.cancelled) break;
            try { Thread.sleep(2000); } catch (InterruptedException ie) { break; }
            i++;
            String cur = dumpsysLastUpdate(pkg);
            if (cur != null && (before == null || !cur.equals(before))) {
                job.addLog("lastUpdateTime: " + cur);
                return true;
            }
            if (i == 1 || i % 5 == 0) job.addLog("等待系统安装结果…（" + (i * 2) + "s）");
        }
        return false;
    }

    /** 安装成功后按安装器做法补授权：pm grant + appops allow */
    private void grantAll(Job job, String pkg, String[] requested) {
        LinkedHashSet<String> set = new LinkedHashSet<String>();
        if (requested != null) {
            for (String p : requested) if (p != null && p.length() > 0) set.add(p);
        }
        String[] extras = new String[] {
                "android.permission.READ_LOGS", "android.permission.WRITE_SECURE_SETTINGS",
                "android.permission.WRITE_SETTINGS", "android.permission.DUMP",
                "android.permission.PACKAGE_USAGE_STATS", "android.permission.BATTERY_STATS",
                "android.permission.SYSTEM_ALERT_WINDOW", "android.permission.REQUEST_INSTALL_PACKAGES" };
        for (String e : extras) set.add(e);
        int ok = 0, total = 0;
        for (String perm : set) {
            if (total >= 40) break;
            total++;
            try {
                AdbClient.ShellResult r = sh("pm grant " + q(pkg) + " " + perm + " 2>&1; echo RC=$?", 8000);
                if (r.output != null && r.output.contains("RC=0")) ok++;
            } catch (Throwable ignored) {}
        }
        String[] appops = new String[] { "POST_NOTIFICATIONS", "SYSTEM_ALERT_WINDOW", "REQUEST_INSTALL_PACKAGES", "RUN_IN_BACKGROUND", "READ_LOGS" };
        int aok = 0;
        for (String op : appops) {
            try {
                AdbClient.ShellResult r = sh("appops set " + q(pkg) + " " + op + " allow 2>&1; echo RC=$?", 8000);
                if (r.output != null && r.output.contains("RC=0")) aok++;
            } catch (Throwable ignored) {}
        }
        job.addLog("补充授权完成: pm grant " + ok + "/" + total + "，appops allow " + aok + "/" + appops.length);
    }

    private JSONObject apiAnalyze(JSONObject p) {
        JSONObject o = new JSONObject();
        JSONArray rows = new JSONArray();
        JSONArray files = p.optJSONArray("files");
        if (files != null) {
            for (int i = 0; i < files.length(); i++) {
                String path = files.optString(i);
                File f = new File(path);
                JSONObject r = new JSONObject();
                P(r, "path", path);
                P(r, "temp", path);
                P(r, "size", f.exists() ? f.length() : 0);
                String pkg = "";
                if (f.exists() && f.isFile()) {
                    try {
                        PackageManager pm = ctx.getPackageManager();
                        PackageInfo pi = pm.getPackageArchiveInfo(path, 0);
                        if (pi != null) pkg = pi.packageName;
                    } catch (Throwable ignored) {}
                }
                P(r, "package", pkg);
                rows.put(r);
            }
        }
        P(o, "ok", true);
        P(o, "rows", rows);
        return o;
    }

    private JSONObject apiDevApks(JSONObject p) throws Exception {
        String dir = p.optString("dir", "/sdcard/Download").trim();
        if (dir.length() == 0) dir = "/sdcard/Download";
        JSONObject o = new JSONObject();
        JSONArray rows = new JSONArray();
        AdbClient.ShellResult r = sh("ls -la " + q(dir), 10000);
        if (r.exitCode != 0) {
            P(o, "rows", rows);
            P(o, "error", r.output == null ? "打不开目录" : r.output.trim());
            return o;
        }
        Pattern pat = FILE_LINE;
        for (String line : r.output.split("\n")) {
            Matcher m = pat.matcher(line);
            if (!m.find()) continue;
            String name = m.group(4);
            if (name.contains(" -> ")) name = name.substring(0, name.indexOf(" -> "));
            if (!name.toLowerCase(Locale.US).endsWith(".apk")) continue;
            JSONObject row = new JSONObject();
            P(row, "name", name);
            P(row, "path", dir.endsWith("/") ? dir + name : dir + "/" + name);
            long size = 0;
            try { size = Long.parseLong(m.group(3)); } catch (Throwable ignored) {}
            P(row, "size", size);
            rows.put(row);
        }
        P(o, "rows", rows);
        return o;
    }

    private static final Pattern FILE_LINE = Pattern.compile(
            "^(\\S+)\\s+\\d+\\s+\\S+\\s+\\S+\\s+(\\d+)\\s+(\\d{4}-\\d{2}-\\d{2})\\s+(\\d{2}:\\d{2}(?::\\d{2})?)\\s+(.*)$");

    // ------------------------------------------------------------------ apps

    private JSONObject apiAppsStart(final JSONObject p) {
        final Job job = newJob("apps");
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    boolean sys = p.optBoolean("system", false);
                    boolean ver = p.optBoolean("version", true);
                    AdbClient.ShellResult pr = sh("pm list packages -f", 60000);
                    String pout = pr.output == null ? "" : pr.output;
                    List<String[]> list = new ArrayList<String[]>(); // pkg, path, system
                    for (String line : pout.split("\n")) {
                        line = line.trim();
                        if (!line.startsWith("package:")) continue;
                        String body = line.substring(8);
                        int eq = body.lastIndexOf('=');
                        if (eq <= 0) continue;
                        String path = body.substring(0, eq);
                        String pkg = body.substring(eq + 1);
                        boolean isSys = path.startsWith("/system") || path.startsWith("/product")
                                || path.startsWith("/vendor") || path.startsWith("/apex")
                                || path.startsWith("/odm") || path.startsWith("/system_ext");
                        if (!sys && isSys) continue;
                        list.add(new String[] { pkg, path, isSys ? "1" : "0" });
                    }
                    Map<String, String[]> meta = new HashMap<String, String[]>();
                    if (ver) {
                        AdbClient.ShellResult ds = sh("dumpsys package", 90000);
                        String dout = ds.output == null ? "" : ds.output;
                        String cur = null;
                        for (String line : dout.split("\n")) {
                            String tr = line.trim();
                            if (tr.startsWith("Package [")) {
                                int a = tr.indexOf('[');
                                int b = tr.indexOf(']');
                                cur = (a >= 0 && b > a) ? tr.substring(a + 1, b) : null;
                            } else if (cur != null) {
                                String[] mm = meta.get(cur);
                                if (mm == null) { mm = new String[] { "", "" }; meta.put(cur, mm); }
                                if (tr.startsWith("versionName=")) mm[0] = tr.substring(12).trim();
                                else if (tr.startsWith("enabled=")) mm[1] = tr.substring(8).trim();
                            }
                        }
                    }
                    int n = list.size();
                    for (int i = 0; i < n; i++) {
                        if (job.cancelled) break;
                        String[] it = list.get(i);
                        JSONObject row = new JSONObject();
                        P(row, "package", it[0]);
                        P(row, "apk", it[1]);
                        P(row, "system", "1".equals(it[2]));
                        String[] mm = meta.get(it[0]);
                        P(row, "version", mm == null ? "" : mm[0]);
                        String en = mm == null ? "" : mm[1];
                        boolean disabled = "2".equals(en) || "3".equals(en) || "4".equals(en);
                        P(row, "disabled", disabled);
                        P(row, "label", "");
                        job.results.put(row);
                        if (n > 0) job.setPct((i + 1) * 100 / n);
                    }
                } catch (Throwable e) {
                    job.error = e.getMessage() == null ? e.toString() : e.getMessage();
                } finally {
                    synchronized (job) { job.state = job.cancelled ? "cancelled" : "done"; job.pct = 100; }
                }
            }
        }, "apps-job");
        t.setDaemon(true);
        t.start();
        JSONObject o = new JSONObject();
        P(o, "job", job.toJson());
        return o;
    }

    private JSONObject apiAppAction(JSONObject p) throws Exception {
        String act = p.optString("action");
        String pkg = p.optString("package");
        String cmd;
        if ("start".equals(act)) {
            AdbClient.ShellResult rr = sh("cmd package resolve-activity --brief -c android.intent.category.LAUNCHER " + q(pkg) + " | tail -n 1", 10000);
            String comp = rr.output == null ? "" : rr.output.trim();
            if (comp.contains("/")) cmd = "am start -n " + q(comp);
            else cmd = "monkey -p " + q(pkg) + " -c android.intent.category.LAUNCHER 1";
        } else if ("stop".equals(act)) cmd = "am force-stop " + q(pkg);
        else if ("clear".equals(act)) cmd = "pm clear " + q(pkg);
        else if ("disable".equals(act)) cmd = "pm disable-user --user 0 " + q(pkg);
        else if ("enable".equals(act)) cmd = "pm enable " + q(pkg);
        else if ("uninstall".equals(act)) cmd = "pm uninstall --user 0 " + q(pkg) + " || pm uninstall " + q(pkg);
        else {
            JSONObject o = new JSONObject(); P(o, "ok", false); P(o, "out", "不支持的操作: " + act); return o;
        }
        AdbClient.ShellResult r = sh(cmd, 30000);
        String out = r.output == null ? "" : r.output.trim();
        boolean ok = r.exitCode == 0 && !out.contains("Exception") && !out.contains("Failure") && !out.contains("Error:");
        JSONObject o = new JSONObject();
        P(o, "ok", ok);
        P(o, "out", out);
        return o;
    }

    private JSONObject apiAppExport(JSONObject p) throws Exception {
        String pkg = p.optString("package");
        JSONObject o = new JSONObject();
        AdbClient.ShellResult pr = sh("pm path " + q(pkg), 10000);
        String line = "";
        for (String l : (pr.output == null ? "" : pr.output).split("\n")) {
            l = l.trim();
            if (l.startsWith("package:")) { line = l.substring(8); break; }
        }
        if (line.length() == 0) { P(o, "ok", false); P(o, "out", "找不到 APK 路径"); return o; }
        String name = safeName(pkg + ".apk");
        File out = new File(exportDir, name);
        pull(line, out);
        P(o, "ok", true);
        P(o, "file", name);
        P(o, "size", out.length());
        return o;
    }

    private JSONObject apiAppBackup(JSONObject p) throws Exception {
        String pkg = p.optString("package");
        JSONObject o = new JSONObject();
        AdbClient.ShellResult pr = sh("pm path " + q(pkg), 10000);
        String line = "";
        for (String l : (pr.output == null ? "" : pr.output).split("\n")) {
            l = l.trim();
            if (l.startsWith("package:")) { line = l.substring(8); break; }
        }
        if (line.length() == 0) { P(o, "ok", false); P(o, "out", "找不到 APK 路径"); return o; }
        String dir = "/sdcard/Download/carlink_backup";
        String dst = dir + "/" + safeName(pkg + ".apk");
        AdbClient.ShellResult r = sh("mkdir -p " + q(dir) + " && cp " + q(line) + " " + q(dst), 20000);
        if (r.exitCode != 0) { P(o, "ok", false); P(o, "out", r.output); return o; }
        AdbClient.ShellResult st = sh("stat -c %s " + q(dst), 8000);
        long size = 0;
        try { size = Long.parseLong((st.output == null ? "0" : st.output).trim()); } catch (Throwable ignored) {}
        P(o, "ok", true);
        P(o, "path", dst);
        P(o, "size", size);
        return o;
    }

    private JSONObject apiAppBackground(JSONObject p) throws Exception {
        String pkg = q(p.optString("package"));
        boolean on = p.optBoolean("on", true);
        String mode = on ? "ignore" : "allow";
        AdbClient.ShellResult r1 = sh("cmd appops set " + pkg + " RUN_IN_BACKGROUND " + mode, 10000);
        sh("cmd appops set " + pkg + " RUN_ANY_IN_BACKGROUND " + mode, 10000);
        JSONObject o = new JSONObject();
        P(o, "ok", r1.exitCode == 0);
        P(o, "out", r1.output);
        return o;
    }

    // ------------------------------------------------------------------ processes / perf

    private JSONObject apiProcs(JSONObject p) throws Exception {
        boolean hide = p.optBoolean("hide", false);
        AdbClient.ShellResult r = sh("ps -A -o PID,PPID,USER,RSS,NAME", 12000);
        String out = r.output == null ? "" : r.output;
        JSONArray rows = new JSONArray();
        if (r.exitCode != 0 || out.trim().length() == 0) {
            // 兜底：老式 ps -A
            r = sh("ps -A", 12000);
            out = r.output == null ? "" : r.output;
        }
        String[] lines = out.split("\n");
        for (String line : lines) {
            line = line.trim();
            if (line.length() == 0) continue;
            if (line.startsWith("PID")) continue;
            String[] t = line.split("\\s+");
            if (t.length < 5) continue;
            String name = t[t.length - 1];
            if (hide && (name.startsWith("[") || name.equals("ps") || name.equals("sh"))) continue;
            JSONObject row = new JSONObject();
            long pid = 0, ppid = 0, rss = 0;
            try { pid = Long.parseLong(t[0]); } catch (Throwable ignored) {}
            try { ppid = Long.parseLong(t[1]); } catch (Throwable ignored) {}
            try { rss = Long.parseLong(t[3]); } catch (Throwable ignored) {}
            if (pid == 0) continue;
            P(row, "pid", pid);
            P(row, "ppid", ppid);
            P(row, "user", t[2]);
            P(row, "rss", rss);
            P(row, "name", name);
            rows.put(row);
        }
        JSONObject o = new JSONObject();
        P(o, "rows", rows);
        return o;
    }

    private JSONObject apiPerf() throws Exception {
        JSONObject o = new JSONObject();
        JSONObject mem = new JSONObject();
        JSONArray mrows = new JSONArray();
        try {
            AdbClient.ShellResult r = sh("cat /proc/meminfo", 8000);
            long totalKb = 0, availKb = 0, freeKb = 0;
            for (String line : (r.output == null ? "" : r.output).split("\n")) {
                String[] t = line.trim().split("\\s+");
                if (t.length < 2) continue;
                long v = 0;
                try { v = Long.parseLong(t[1]); } catch (Throwable ignored) {}
                if (t[0].startsWith("MemTotal")) totalKb = v;
                else if (t[0].startsWith("MemAvailable")) availKb = v;
                else if (t[0].startsWith("MemFree")) freeKb = v;
            }
            if (availKb == 0) availKb = freeKb;
            long usedKb = Math.max(0, totalKb - availKb);
            int pct = totalKb > 0 ? (int) (usedKb * 100 / totalKb) : 0;
            P(mem, "used_pct", pct);
            JSONObject r1 = new JSONObject();
            P(r1, "name", "总内存"); P(r1, "value", fmtKb(totalKb)); P(r1, "note", "");
            JSONObject r2 = new JSONObject();
            P(r2, "name", "已用"); P(r2, "value", fmtKb(usedKb)); P(r2, "note", pct + "%");
            JSONObject r3 = new JSONObject();
            P(r3, "name", "可用"); P(r3, "value", fmtKb(availKb)); P(r3, "note", "");
            mrows.put(r1); mrows.put(r2); mrows.put(r3);
        } catch (Throwable e) {
            P(mem, "error", e.getMessage());
        }
        P(mem, "rows", mrows);
        P(o, "mem", mem);

        JSONObject cpu = new JSONObject();
        JSONArray crows = new JSONArray();
        try {
            AdbClient.ShellResult r = sh("top -b -n 1 -m 15", 12000);
            String out = r.output == null ? "" : r.output;
            if (r.exitCode != 0 || !out.contains("%CPU")) {
                r = sh("top -n 1 -b", 12000);
                out = r.output == null ? "" : r.output;
            }
            String[] lines = out.split("\n");
            String[] header = null;
            int pidIdx = 0, cpuIdx = 8, userIdx = 1, argsIdx = 10;
            for (String line : lines) {
                String tr = line.trim();
                if (tr.isEmpty()) continue;
                if (tr.contains("PID") && tr.contains("%CPU") && header == null) {
                    header = tr.split("\\s+");
                    for (int i = 0; i < header.length; i++) {
                        String h = header[i];
                        if (h.equals("PID")) pidIdx = i;
                        else if (h.contains("%CPU")) cpuIdx = i;
                        else if (h.equals("USER")) userIdx = i;
                        else if (h.contains("ARGS") || h.equals("NAME") || h.equals("CMD")) argsIdx = i;
                    }
                    continue;
                }
                if (header == null) continue;
                String[] t = tr.split("\\s+");
                if (t.length <= cpuIdx || t.length <= pidIdx) continue;
                if (!t[pidIdx].matches("\\d+")) continue;
                StringBuilder proc = new StringBuilder();
                for (int i = Math.min(argsIdx, t.length - 1); i < t.length; i++) {
                    if (proc.length() > 0) proc.append(' ');
                    proc.append(t[i]);
                }
                JSONObject row = new JSONObject();
                String load = t[cpuIdx];
                P(row, "load", load.endsWith("%") ? load : load + "%");
                P(row, "proc", proc.toString());
                P(row, "detail", "PID " + t[pidIdx] + " · " + (userIdx < t.length ? t[userIdx] : ""));
                crows.put(row);
                if (crows.length() >= 15) break;
            }
            if (crows.length() == 0) {
                String tail = out.length() > 200 ? out.substring(out.length() - 200) : out;
                P(cpu, "error", "解析不到 CPU 占用" + (tail.trim().isEmpty() ? "" : ": " + tail.trim().replace("\n", " ")));
            }
        } catch (Throwable e) {
            P(cpu, "error", e.getMessage() == null ? e.toString() : e.getMessage());
        }
        P(cpu, "rows", crows);
        P(o, "cpu", cpu);
        return o;
    }

    private static String fmtKb(long kb) {
        double mb = kb / 1024.0;
        if (mb >= 1024) return String.format(Locale.US, "%.1f GB", mb / 1024.0);
        return String.format(Locale.US, "%.0f MB", mb);
    }

    // ------------------------------------------------------------------ files

    private JSONObject apiFiles(JSONObject p) throws Exception {
        String path = p.optString("path", "/sdcard").trim();
        if (path.length() == 0) path = "/sdcard";
        JSONObject o = new JSONObject();
        JSONArray rows = new JSONArray();
        AdbClient.ShellResult r = sh("ls -la " + q(path), 12000);
        String out = r.output == null ? "" : r.output;
        if (r.exitCode != 0) {
            P(o, "path", path);
            P(o, "rows", rows);
            P(o, "error", out.trim().isEmpty() ? "读取目录失败" : out.trim());
            return o;
        }
        Matcher m;
        for (String line : out.split("\n")) {
            m = FILE_LINE.matcher(line);
            if (!m.find()) continue;
            String mode = m.group(1);
            String size = m.group(2);
            String date = m.group(3);
            String time = m.group(4);
            String name = m.group(5);
            String target = "";
            if (name.contains(" -> ")) {
                int i = name.indexOf(" -> ");
                target = name.substring(i + 4);
                name = name.substring(0, i);
            }
            if (name.equals(".") || name.equals("..")) continue;
            JSONObject row = new JSONObject();
            boolean dir = mode.startsWith("d");
            P(row, "name", name);
            P(row, "dir", dir);
            P(row, "size", dir ? "" : size);
            P(row, "mode", mode);
            P(row, "date", date);
            P(row, "time", time);
            if (target.length() > 0) P(row, "target", target);
            rows.put(row);
        }
        P(o, "path", path);
        P(o, "rows", rows);
        return o;
    }

    private JSONObject apiFileOp(JSONObject p) throws Exception {
        String op = p.optString("op");
        String path = p.optString("path");
        String arg = p.optString("arg");
        String cmd;
        if ("rm".equals(op)) cmd = "rm -rf " + q(path);
        else if ("mkdir".equals(op)) cmd = "mkdir -p " + q(path);
        else if ("rename".equals(op)) cmd = "mv " + q(path) + " " + q(arg);
        else {
            JSONObject o = new JSONObject(); P(o, "ok", false); P(o, "out", "不支持: " + op); return o;
        }
        AdbClient.ShellResult r = sh(cmd, 15000);
        JSONObject o = new JSONObject();
        P(o, "ok", r.exitCode == 0);
        P(o, "out", r.output);
        return o;
    }

    private JSONObject apiFileUpload(JSONObject p) throws Exception {
        String temp = p.optString("temp");
        String name = safeName(p.optString("name"));
        String dest = p.optString("dest", "/sdcard/Download");
        File local = new File(temp);
        JSONObject o = new JSONObject();
        if (!local.exists()) { P(o, "ok", false); P(o, "error", "上传缓存文件不存在"); return o; }
        String remote = (dest.endsWith("/") ? dest : dest + "/") + name;
        sh("mkdir -p " + q(dest), 8000);
        push(local, remote, null);
        P(o, "ok", true);
        P(o, "path", remote);
        P(o, "size", local.length());
        return o;
    }

    private JSONObject apiFileDownload(JSONObject p) throws Exception {
        String remote = p.optString("remote");
        JSONObject o = new JSONObject();
        String name = safeName(remote);
        File out = new File(exportDir, name);
        pull(remote, out);
        P(o, "ok", true);
        P(o, "file", name);
        P(o, "size", out.length());
        return o;
    }

    private JSONObject apiScreenshot() throws Exception {
        String remote = "/sdcard/Download/cl_shot_" + System.currentTimeMillis() + ".png";
        JSONObject o = new JSONObject();
        AdbClient.ShellResult r = sh("screencap -p " + q(remote), 20000);
        if (r.exitCode != 0) { P(o, "ok", false); P(o, "error", r.output); return o; }
        String name = baseName(remote);
        File out = new File(exportDir, name);
        pull(remote, out);
        sh("rm -f " + q(remote), 5000);
        P(o, "ok", true);
        P(o, "file", name);
        return o;
    }

    // ------------------------------------------------------------------ boot items

    private JSONObject apiBootItems(JSONObject p) throws Exception {
        boolean sys = p.optBoolean("system", false);
        AdbClient.ShellResult r = sh("cmd package query-intent-receivers --components -a android.intent.action.BOOT_COMPLETED", 30000);
        String out = r.output == null ? "" : r.output;
        JSONObject o = new JSONObject();
        JSONArray rows = new JSONArray();
        if (r.exitCode != 0 || out.contains("Unknown command") || out.contains("Can't find service") || out.contains("Error:")) {
            P(o, "supported", false);
            P(o, "rows", rows);
            P(o, "error", out.trim().isEmpty() ? "这台设备不支持 query-intent-receivers" : out.trim());
            return o;
        }
        Set<String> seen = new HashSet<String>();
        Pattern compPat = Pattern.compile("([A-Za-z0-9_.]+)/([A-Za-z0-9_.$]+)");
        Matcher m = compPat.matcher(out);
        while (m.find()) {
            String pkg = m.group(1);
            String comp = m.group(0);
            if (!seen.add(comp)) continue;
            boolean isSys = pkg.startsWith("android") || pkg.startsWith("com.android") || pkg.startsWith("com.google");
            if (!sys && isSys) continue;
            JSONObject row = new JSONObject();
            P(row, "package", pkg);
            P(row, "component", comp);
            P(row, "action", "android.intent.action.BOOT_COMPLETED");
            P(row, "enabled", true);
            rows.put(row);
        }
        P(o, "supported", true);
        P(o, "rows", rows);
        return o;
    }

    private JSONObject apiBootSet(JSONObject p) throws Exception {
        String comp = p.optString("component");
        boolean enable = p.optBoolean("enable", true);
        AdbClient.ShellResult r = sh((enable ? "pm enable " : "pm disable-user --user 0 ") + q(comp), 15000);
        JSONObject o = new JSONObject();
        P(o, "ok", r.exitCode == 0);
        P(o, "out", r.output);
        return o;
    }

    // ------------------------------------------------------------------ logcat / shell / props

    private JSONObject apiLogcatTail() throws Exception {
        JSONObject o = new JSONObject();
        JSONArray lines = new JSONArray();
        if (!logcatRunning) { P(o, "lines", lines); return o; }
        AdbClient.ShellResult r = sh("logcat -d -v time -t 150", 12000);
        String out = r.output == null ? "" : r.output;
        synchronized (logSeen) {
            for (String l : out.split("\n")) {
                if (l.trim().isEmpty()) continue;
                if (logSeen.add(l)) {
                    lines.put(l);
                    if (logSeen.size() > 6000) logSeen.clear();
                }
            }
        }
        P(o, "lines", lines);
        return o;
    }

    private JSONObject apiLogcatSnapshot(JSONObject p) throws Exception {
        int count = Math.max(1, Math.min(5000, p.optInt("count", 800)));
        AdbClient.ShellResult r = sh("logcat -d -v time -t " + count, 15000);
        JSONArray lines = new JSONArray();
        for (String l : (r.output == null ? "" : r.output).split("\n")) if (!l.trim().isEmpty()) lines.put(l);
        JSONObject o = new JSONObject();
        P(o, "lines", lines);
        return o;
    }

    private JSONObject apiCommonOps() {
        JSONObject ops = new JSONObject();
        P(ops, "设备型号", "getprop ro.product.model");
        P(ops, "Android 版本", "getprop ro.build.version.release");
        P(ops, "屏幕尺寸", "wm size");
        P(ops, "屏幕密度", "wm density");
        P(ops, "内存信息", "cat /proc/meminfo | head -n 8");
        P(ops, "存储空间", "df -h /data /sdcard");
        P(ops, "无线 IP", "ip -4 addr show wlan0 | grep inet");
        P(ops, "当前 Activity", "dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity'");
        P(ops, "电池状态", "dumpsys battery");
        P(ops, "第三方应用", "pm list packages -3");
        P(ops, "系统时间", "date");
        P(ops, "内核版本", "uname -a");
        JSONObject o = new JSONObject();
        P(o, "ops", ops);
        return o;
    }

    private JSONObject apiShell(JSONObject p) throws Exception {
        String cmd = p.optString("cmd", "");
        JSONObject o = new JSONObject();
        if (cmd.trim().length() == 0) { P(o, "out", ""); P(o, "err", ""); P(o, "rc", 0); return o; }
        AdbClient.ShellResult r = sh(cmd, 30000);
        P(o, "out", r.output == null ? "" : r.output);
        P(o, "err", "");
        P(o, "rc", r.exitCode);
        return o;
    }

    private JSONObject apiProps(JSONObject p) throws Exception {
        String filter = p.optString("filter", "").trim().toLowerCase(Locale.US);
        AdbClient.ShellResult r = sh("getprop", 10000);
        JSONArray rows = new JSONArray();
        Pattern pat = Pattern.compile("^\\[(.*)\\]\\s*:\\s*\\[(.*)\\]$");
        for (String line : (r.output == null ? "" : r.output).split("\n")) {
            Matcher m = pat.matcher(line.trim());
            if (!m.matches()) continue;
            String k = m.group(1), v = m.group(2);
            if (filter.length() > 0 && !(k.toLowerCase(Locale.US).contains(filter) || v.toLowerCase(Locale.US).contains(filter))) continue;
            JSONObject row = new JSONObject();
            P(row, "k", k); P(row, "v", v);
            rows.put(row);
        }
        JSONObject o = new JSONObject();
        P(o, "rows", rows);
        return o;
    }

// ------------------------------------------------------------------ gate（真实 shell 密码闸门）

    private void ensureGateProbedForApi() throws Exception {
        ensureConnection();
        ensureGateReady(false);
    }

    private JSONObject apiGate(String name, JSONObject p) {
        JSONObject o = new JSONObject();
        synchronized (adbLock) {
            try {
                if ("gate.candidates".equals(name)) {
                    JSONArray builtin = new JSONArray();
                    for (String b : BUILTIN_GATE_PASSWORDS) builtin.put(b);
                    JSONArray all = new JSONArray();
                    for (String s : allCandidates()) all.put(s);
                    P(o, "all", all);
                    P(o, "builtin", builtin);
                    return o;
                }
                if ("gate.add_candidate".equals(name)) {
                    String pwd = p.optString("password", "");
                    if (pwd.length() > 0 && pwd.indexOf('\n') < 0 && pwd.indexOf('\r') < 0) {
                        List<String> list = customCandidates();
                        if (!list.contains(pwd)) list.add(pwd);
                        JSONArray arr = new JSONArray();
                        for (String s : list) arr.put(s);
                        sp.edit().putString(K_GATE_CANDS, arr.toString()).apply();
                    }
                    P(o, "ok", true);
                    JSONArray builtin = new JSONArray();
                    for (String b : BUILTIN_GATE_PASSWORDS) builtin.put(b);
                    JSONArray all = new JSONArray();
                    for (String s : allCandidates()) all.put(s);
                    P(o, "all", all);
                    P(o, "builtin", builtin);
                    return o;
                }
                if ("gate.del_candidate".equals(name)) {
                    String pwd = p.optString("password", "");
                    List<String> list = customCandidates();
                    list.remove(pwd);
                    JSONArray arr = new JSONArray();
                    for (String s : list) arr.put(s);
                    sp.edit().putString(K_GATE_CANDS, arr.toString()).apply();
                    P(o, "ok", true);
                    return o;
                }
                if ("gate.probe".equals(name)) {
                    boolean alive = false;
                    try { alive = (adb != null && connected && adb.isAlive()); } catch (Throwable ignored) {}
                    if (!alive) {
                        P(o, "ready", false);
                        P(o, "locked", false);
                        P(o, "form", "");
                        P(o, "form_label", "");
                        return o;
                    }
                    ensureGateReady(false);
                    P(o, "ready", true);
                    P(o, "locked", gateLocked);
                    if (gateForm != null && gateForm.length() > 0) {
                        P(o, "form", gateForm);
                        P(o, "form_label", gateFormLabel(gateForm));
                    } else {
                        P(o, "form", "");
                        P(o, "form_label", "");
                    }
                    return o;
                }
                if ("gate.unlock".equals(name)) {
                    boolean useCache = p.optBoolean("use_cache", true);
                    boolean useCand = p.optBoolean("use_candidates", true);
                    boolean useJdwp = p.optBoolean("use_jdwp", true);
                    JSONArray steps = new JSONArray();
                    ensureConnection();
                    ensureGateReady(false);
                    if (!gateLocked) {
                        P(o, "ok", true);
                        P(o, "locked", false);
                        P(o, "source", "none");
                        if (gateForm.length() > 0) { P(o, "form", gateForm); P(o, "form_label", gateFormLabel(gateForm)); }
                        P(o, "steps", steps);
                        return o;
                    }
                    String src = gateUnlockChain(useCache, useCand, useJdwp, steps);
                    P(o, "steps", steps);
                    if (src != null && !gateLocked) {
                        P(o, "ok", true);
                        P(o, "locked", false);
                        P(o, "source", src);
                        P(o, "form", gateForm);
                        P(o, "form_label", gateFormLabel(gateForm));
                        addLogLine("info", "shell 闸门已解锁（" + src + " · " + gateFormLabel(gateForm) + "）");
                    } else {
                        P(o, "ok", false);
                        P(o, "locked", true);
                    }
                    return o;
                }
                if ("gate.set_password".equals(name)) {
                    String pwd = p.optString("password", "");
                    ensureConnection();
                    ensureGateReady(false);
                    if (pwd.length() == 0) {
                        sp.edit().remove(K_GATE_PWD).remove(K_GATE_FORM).apply();
                        gateChecked = false;
                        gateLocked = false;
                        gateForm = "";
                        gatePassword = "";
                        P(o, "ok", true);
                        P(o, "locked", false);
                        return o;
                    }
                    if (!gateLocked) {
                        // 本来就没闸门（或已解锁）：直接认可
                        P(o, "ok", true);
                        P(o, "locked", false);
                        if (gateForm.length() > 0) { P(o, "form", gateForm); P(o, "form_label", gateFormLabel(gateForm)); }
                        return o;
                    }
                    String hit = null;
                    for (String f : GATE_FORMS) {
                        if (gateHardConfirm(pwd, f)) { hit = f; break; }
                    }
                    if (hit == null) {
                        for (String f : GATE_FORMS) {
                            if (gateVerify(pwd, f)) { hit = f; break; }
                        }
                    }
                    if (hit == null) {
                        P(o, "ok", false);
                        P(o, "locked", true);
                        P(o, "msg", "密码未通过校验");
                        return o;
                    }
                    applyUnlocked(pwd, hit);
                    saveGate(pwd, gateForm);
                    addLogLine("info", "shell 闸门密码已手工验证通过（" + gateFormLabel(gateForm) + "）");
                    P(o, "ok", true);
                    P(o, "locked", false);
                    P(o, "source", "manual");
                    P(o, "form", gateForm);
                    P(o, "form_label", gateFormLabel(gateForm));
                    return o;
                }
                if ("gate.recover".equals(name)) {
                    JSONArray steps = new JSONArray();
                    ensureConnection();
                    String pwd = recoverPasswordViaJdwp(steps);
                    P(o, "steps", steps);
                    if (pwd != null && pwd.length() > 0) {
                        P(o, "ok", true);
                        P(o, "password", pwd);
                    } else {
                        P(o, "ok", false);
                    }
                    return o;
                }
                P(o, "ok", false);
                P(o, "msg", "未知 gate 操作: " + name);
            } catch (Throwable e) {
                P(o, "ok", false);
                P(o, "ready", false);
                P(o, "locked", true);
                P(o, "error", e.getMessage() == null ? e.toString() : e.getMessage());
            }
        }
        return o;
    }

    // ------------------------------------------------------------------ logs

    private void addLogLine(String lvl, String msg) {
        synchronized (opLogs) {
            JSONObject o = new JSONObject();
            logSeq++;
            P(o, "i", logSeq);
            P(o, "t", now());
            P(o, "k", "sys");
            P(o, "lvl", lvl);
            P(o, "m", msg);
            opLogs.add(o);
            if (opLogs.size() > 500) opLogs.remove(0);
        }
    }

    public JSONObject apiLogs(String sinceStr) {
        long since = 0;
        try { if (sinceStr != null) since = Long.parseLong(sinceStr); } catch (Throwable ignored) {}
        JSONArray lines = new JSONArray();
        synchronized (opLogs) {
            for (JSONObject o : opLogs) {
                if (o.optLong("i", 0) > since) lines.put(o);
            }
        }
        JSONObject o = new JSONObject();
        P(o, "lines", lines);
        return o;
    }
}
