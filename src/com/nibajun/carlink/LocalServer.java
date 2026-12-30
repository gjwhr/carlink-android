package com.nibajun.carlink;

import android.content.Context;
import android.content.res.AssetManager;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 手机内嵌的本地 HTTP 服务：给 WebView 提供原版网页界面 + /api/* 后端。
 */
public class LocalServer {

    private final Context ctx;
    private final CarApi api;
    private ServerSocket server;
    private Thread acceptThread;
    private int port;

    public LocalServer(Context context, CarApi api) {
        this.ctx = context.getApplicationContext();
        this.api = api;
    }

    public int getPort() { return port; }

    public void start() throws IOException {
        server = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
        port = server.getLocalPort();
        acceptThread = new Thread(new Runnable() {
            @Override public void run() {
                while (!server.isClosed()) {
                    try {
                        final Socket s = server.accept();
                        Thread t = new Thread(new Runnable() {
                            @Override public void run() { handleConn(s); }
                        }, "http-conn");
                        t.setDaemon(true);
                        t.start();
                    } catch (Throwable ignored) {
                        if (server.isClosed()) break;
                    }
                }
            }
        }, "http-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public void stop() {
        try { if (server != null) server.close(); } catch (Throwable ignored) {}
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 8192) break;
        }
        if (c < 0 && b.size() == 0) return null;
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    private void handleConn(Socket sock) {
        try {
            sock.setSoTimeout(120000);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();
            String reqLine = readLine(in);
            if (reqLine == null || reqLine.trim().isEmpty()) { sock.close(); return; }
            String[] parts = reqLine.split(" ");
            String method = parts.length > 0 ? parts[0] : "GET";
            String target = parts.length > 1 ? parts[1] : "/";
            Map<String, String> headers = new HashMap<String, String>();
            String line;
            while ((line = readLine(in)) != null && line.length() > 0) {
                int idx = line.indexOf(':');
                if (idx > 0) headers.put(line.substring(0, idx).trim().toLowerCase(Locale.US), line.substring(idx + 1).trim());
            }
            long contentLength = -1;
            String cl = headers.get("content-length");
            if (cl != null) {
                try { contentLength = Long.parseLong(cl.trim()); } catch (Throwable ignored) {}
            }
            String path = target;
            String query = "";
            int qi = target.indexOf('?');
            if (qi >= 0) { path = target.substring(0, qi); query = target.substring(qi + 1); }
            path = URLDecoder.decode(path, "UTF-8");

            if (path.startsWith("/api/upload")) {
                String name = queryParam(query, "name");
                long size = saveUpload(in, contentLength, name);
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("name", name);
                o.put("size", size);
                o.put("temp", lastUploadPath);
                respond(out, 200, "application/json; charset=utf-8", o.toString().getBytes(StandardCharsets.UTF_8));
                return;
            }

            if (path.startsWith("/api/")) {
                String name = path.substring(5);
                JSONObject params = new JSONObject();
                if ("logs".equals(name)) {
                    drain(in, contentLength);
                    JSONObject r = api.apiLogs(queryParam(query, "since"));
                    respondJson(out, r);
                    return;
                }
                if ("POST".equals(method)) {
                    byte[] body = readBody(in, contentLength);
                    if (body.length > 0) {
                        try { params = new JSONObject(new String(body, StandardCharsets.UTF_8)); } catch (Throwable ignored) {}
                    }
                } else {
                    drain(in, contentLength);
                }
                // 同时把 query 参数合并进去
                if (query.length() > 0) {
                    for (String kv : query.split("&")) {
                        int eq = kv.indexOf('=');
                        if (eq > 0) {
                            try { params.put(URLDecoder.decode(kv.substring(0, eq), "UTF-8"), URLDecoder.decode(kv.substring(eq + 1), "UTF-8")); } catch (Throwable ignored) {}
                        }
                    }
                }
                JSONObject r = api.handle(name, params);
                respondJson(out, r);
                return;
            }

            if (path.startsWith("/download/")) {
                String name = path.substring("/download/".length());
                File f = new File(api.getExportDir(), name);
                if (!f.exists() || !f.isFile()) {
                    respondText(out, 404, "not found");
                    return;
                }
                byte[] data = readFile(f);
                Map<String, String> extra = new HashMap<String, String>();
                extra.put("Content-Disposition", "attachment; filename=\"" + name.replace("\"", "") + "\"");
                respond(out, 200, guessType(name), data, extra);
                return;
            }

            // 静态资源
            String asset = "index.html";
            String ctype = "text/html; charset=utf-8";
            if (path.equals("/") || path.equals("/index.html")) {
                asset = "index.html";
            } else if (path.startsWith("/static/")) {
                asset = path.substring("/static/".length());
                ctype = guessType(asset);
            } else if (path.equals("/favicon.ico")) {
                asset = "favicon.png";
                ctype = "image/png";
            } else {
                respondText(out, 404, "not found");
                return;
            }
            try {
                AssetManager am = ctx.getAssets();
                InputStream is = am.open("web/" + asset);
                byte[] data = readAll(is);
                is.close();
                respond(out, 200, ctype, data);
            } catch (Throwable e) {
                respondText(out, 404, "asset not found: " + asset);
            }
        } catch (Throwable ignored) {
        } finally {
            try { sock.close(); } catch (Throwable ignored) {}
        }
    }

    private volatile String lastUploadPath = "";

    private long saveUpload(InputStream in, long contentLength, String name) throws IOException {
        String safe = name == null ? "file.apk" : name;
        int slash = Math.max(safe.lastIndexOf('/'), safe.lastIndexOf('\\'));
        if (slash >= 0) safe = safe.substring(slash + 1);
        safe = safe.replaceAll("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]", "_");
        if (safe.length() == 0) safe = "file.apk";
        File f = new File(api.getUploadDir(), System.currentTimeMillis() + "_" + safe);
        FileOutputStream fos = new FileOutputStream(f);
        try {
            byte[] buf = new byte[64 * 1024];
            long left = contentLength;
            long total = 0;
            if (contentLength >= 0) {
                while (left > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n < 0) break;
                    fos.write(buf, 0, n);
                    left -= n;
                    total += n;
                }
            } else {
                int n;
                while ((n = in.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    total += n;
                }
            }
            fos.flush();
            lastUploadPath = f.getAbsolutePath();
            return total;
        } finally {
            try { fos.close(); } catch (Throwable ignored) {}
        }
    }

    private static void drain(InputStream in, long len) {
        if (len <= 0) return;
        byte[] buf = new byte[4096];
        long left = len;
        try {
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) break;
                left -= n;
            }
        } catch (Throwable ignored) {}
    }

    private static byte[] readBody(InputStream in, long len) throws IOException {
        if (len <= 0) return new byte[0];
        if (len > 20 * 1024 * 1024) throw new IOException("请求过大");
        byte[] b = new byte[(int) len];
        int done = 0;
        while (done < b.length) {
            int n = in.read(b, done, b.length - done);
            if (n < 0) break;
            done += n;
        }
        return b;
    }

    private static byte[] readAll(InputStream is) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = is.read(buf)) > 0) b.write(buf, 0, n);
        return b.toByteArray();
    }

    private static byte[] readFile(File f) throws IOException {
        FileInputStream fis = new FileInputStream(f);
        try { return readAll(fis); } finally { try { fis.close(); } catch (Throwable ignored) {} }
    }

    private static String queryParam(String query, String key) {
        if (query == null) return "";
        for (String kv : query.split("&")) {
            int eq = kv.indexOf('=');
            if (eq > 0) {
                try {
                    if (URLDecoder.decode(kv.substring(0, eq), "UTF-8").equals(key))
                        return URLDecoder.decode(kv.substring(eq + 1), "UTF-8");
                } catch (Throwable ignored) {}
            }
        }
        return "";
    }

    private static String guessType(String name) {
        String n = name.toLowerCase(Locale.US);
        if (n.endsWith(".html") || n.endsWith(".htm")) return "text/html; charset=utf-8";
        if (n.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (n.endsWith(".css")) return "text/css; charset=utf-8";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".apk")) return "application/vnd.android.package-archive";
        return "application/octet-stream";
    }

    private static void respondJson(OutputStream out, JSONObject o) throws IOException {
        byte[] data = o.toString().getBytes(StandardCharsets.UTF_8);
        respond(out, 200, "application/json; charset=utf-8", data);
    }

    private static void respondText(OutputStream out, int code, String text) throws IOException {
        respond(out, code, "text/plain; charset=utf-8", text.getBytes(StandardCharsets.UTF_8));
    }

    private static void respond(OutputStream out, int code, String type, byte[] data) throws IOException {
        respond(out, code, type, data, null);
    }

    private static void respond(OutputStream out, int code, String type, byte[] data, Map<String, String> extra) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(code == 200 ? " OK" : " ERR").append("\r\n");
        sb.append("Content-Type: ").append(type).append("\r\n");
        sb.append("Content-Length: ").append(data.length).append("\r\n");
        sb.append("Cache-Control: no-store\r\n");
        sb.append("Connection: close\r\n");
        if (extra != null) {
            for (Map.Entry<String, String> e : extra.entrySet()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
        if (data.length > 0) out.write(data);
        out.flush();
    }
}