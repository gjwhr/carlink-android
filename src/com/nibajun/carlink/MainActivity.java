package com.nibajun.carlink;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.view.View;
import android.webkit.DownloadListener;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class MainActivity extends Activity {

    private static final int REQ_FILE = 1001;
    private WebView web;
    private LocalServer server;
    private CarApi api;
    private ValueCallback<Uri[]> fileCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT < 29) {
            try { requestPermissions(new String[] { android.Manifest.permission.WRITE_EXTERNAL_STORAGE }, 2001); } catch (Throwable ignored) {}
        }
        api = new CarApi(this);
        server = new LocalServer(this, api);
        try {
            server.start();
        } catch (Throwable e) {
            Toast.makeText(this, "启动本地服务失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        web = new WebView(this);
        web.setBackgroundColor(0xFFF4F6F9);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setTextZoom(100);
        s.setUseWideViewPort(false);
        s.setLoadWithOverviewMode(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        if (Build.VERSION.SDK_INT >= 21) {
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }

        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return false;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) {
                    try { fileCallback.onReceiveValue(null); } catch (Throwable ignored) {}
                }
                fileCallback = callback;
                try {
                    showFileManagerPicker();
                    return true;
                } catch (Throwable e) {
                    cancelFileChooser();
                    return false;
                }
            }
        });

        web.setDownloadListener(new DownloadListener() {
            @Override public void onDownloadStart(String url, String userAgent, String contentDisposition, String mimetype, long contentLength) {
                handleDownload(url);
            }
        });

        setContentView(web);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setHorizontalScrollBarEnabled(false);
        web.loadUrl("http://127.0.0.1:" + server.getPort() + "/");
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_FILE) {
            if (fileCallback == null) return;
            Uri[] results = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int n = data.getClipData().getItemCount();
                    results = new Uri[n];
                    for (int i = 0; i < n; i++) results[i] = data.getClipData().getItemAt(i).getUri();
                } else if (data.getData() != null) {
                    results = new Uri[] { data.getData() };
                }
            }
            fileCallback.onReceiveValue(results);
            fileCallback = null;
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    private static class PickTarget {
        String label;
        Intent intent;
    }

    private Intent basePickIntent(String action) {
        Intent i = new Intent(action);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        return i;
    }

    private void addPickTargets(PackageManager pm, Intent base, Set<String> seen, List<PickTarget> list) {
        List<ResolveInfo> ris;
        try {
            ris = pm.queryIntentActivities(base, PackageManager.MATCH_DEFAULT_ONLY);
        } catch (Throwable e) {
            return;
        }
        if (ris == null) return;
        for (ResolveInfo ri : ris) {
            if (ri == null || ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (pkg == null || pkg.equals(getPackageName())) continue;
            if (!seen.add(pkg)) continue;
            String label = "";
            try { label = String.valueOf(ri.loadLabel(pm)); } catch (Throwable ignored) {}
            if (label == null || label.trim().length() == 0 || "null".equals(label)) label = pkg;
            Intent i = new Intent(base);
            i.setPackage(pkg);
            i.setClassName(pkg, ri.activityInfo.name);
            PickTarget t = new PickTarget();
            t.label = label;
            t.intent = i;
            list.add(t);
        }
    }

    /** 弹出文件管理应用选择：系统文件选择器、文件管理等支持取文件的应用都会列出 */
    private void showFileManagerPicker() {
        if (fileCallback == null) return;
        final List<PickTarget> list = new ArrayList<PickTarget>();
        Set<String> seen = new HashSet<String>();
        PackageManager pm = getPackageManager();
        addPickTargets(pm, basePickIntent(Intent.ACTION_GET_CONTENT), seen, list);
        addPickTargets(pm, basePickIntent(Intent.ACTION_OPEN_DOCUMENT), seen, list);

        if (list.isEmpty()) {
            Intent fallback = Intent.createChooser(basePickIntent(Intent.ACTION_GET_CONTENT), "选择文件");
            startActivityForResult(fallback, REQ_FILE);
            return;
        }
        if (list.size() == 1) {
            startActivityForResult(list.get(0).intent, REQ_FILE);
            return;
        }
        final String[] labels = new String[list.size()];
        for (int i = 0; i < list.size(); i++) labels[i] = list.get(i).label;
        new AlertDialog.Builder(this)
                .setTitle("选择文件管理应用")
                .setItems(labels, new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface dialog, int which) {
                        try {
                            startActivityForResult(list.get(which).intent, REQ_FILE);
                        } catch (Throwable e) {
                            cancelFileChooser();
                        }
                    }
                })
                .setNegativeButton("取消", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface dialog, int which) {
                        cancelFileChooser();
                    }
                })
                .setOnCancelListener(new android.content.DialogInterface.OnCancelListener() {
                    @Override public void onCancel(android.content.DialogInterface dialog) {
                        cancelFileChooser();
                    }
                })
                .show();
    }

    private void cancelFileChooser() {
        if (fileCallback != null) {
            try { fileCallback.onReceiveValue(null); } catch (Throwable ignored) {}
            fileCallback = null;
        }
    }

    private void handleDownload(String url) {
        try {
            String name = url.substring(url.lastIndexOf('/') + 1);
            int qi = name.indexOf('?');
            if (qi >= 0) name = name.substring(0, qi);
            name = URLDecoder.decode(name, "UTF-8");
            File src = new File(api.getExportDir(), name);
            if (!src.exists()) {
                toast("下载失败：文件不存在");
                return;
            }
            String mime = name.toLowerCase().endsWith(".png") ? "image/png" : "application/octet-stream";
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                cv.put(MediaStore.Downloads.MIME_TYPE, mime);
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/车机工具箱");
                ContentResolver cr = getContentResolver();
                Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) { toast("保存失败：无法创建文件"); return; }
                OutputStream os = cr.openOutputStream(uri);
                copy(new FileInputStream(src), os);
                toast("已保存到手机 Download/车机工具箱/" + name);
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "车机工具箱");
                if (!dir.exists()) dir.mkdirs();
                File dst = new File(dir, name);
                copy(new FileInputStream(src), new FileOutputStream(dst));
                try {
                    sendBroadcast(new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, Uri.fromFile(dst)));
                } catch (Throwable ignored) {}
                toast("已保存到手机 Download/车机工具箱/" + name);
            }
        } catch (Throwable e) {
            toast("保存失败：" + e.getMessage());
        }
    }

    private static void copy(InputStream in, OutputStream out) throws Exception {
        try {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
            try { out.close(); } catch (Throwable ignored) {}
        }
    }

    private void toast(final String msg) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
            }
        });
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        try { if (server != null) server.stop(); } catch (Throwable ignored) {}
        try { if (api != null) api.destroy(); } catch (Throwable ignored) {}
        try { if (web != null) web.destroy(); } catch (Throwable ignored) {}
        super.onDestroy();
    }
}