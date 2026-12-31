package com.senlink.app;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.net.VpnService;
import org.json.JSONObject;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import android.graphics.Color;
import android.view.View;
import android.view.Window;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;

public class MainActivity extends Activity {
    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private static final int REQ_FILE = 1001;
    private static final int REQ_VPN = 1002;
    private static MainActivity instance;
    private String pendingConfig;
    private String pendingName;

    @Override protected void onCreate(Bundle s) {
        super.onCreate(s);
        instance = this;
        web = new WebView(this);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new NativeBridge(), "SenLinkNative");

        // File picker for <input type=file> (subscription file import)
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> cb,
                    FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                Intent intent = params.createIntent();
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                try {
                    startActivityForResult(intent, REQ_FILE);
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        // Downloads: http(s) via DownloadManager; data:/blob: (export) saved to Downloads
        web.setDownloadListener(new DownloadListener() {
            @Override public void onDownloadStart(String url, String userAgent,
                    String contentDisposition, String mimeType, long contentLength) {
                String name = URLUtil.guessFileName(url, contentDisposition, mimeType);
                if (url.startsWith("data:")) {
                    saveDataUri(url, name, mimeType);
                } else if (url.startsWith("blob:")) {
                    String js = "fetch('" + url + "').then(r=>r.blob()).then(b=>{"
                        + "var fr=new FileReader();fr.onloadend=function(){"
                        + "SenLinkNative.saveBase64('" + name + "','" + mimeType + "',"
                        + "fr.result.split(',')[1]);};fr.readAsDataURL(b);});";
                    web.evaluateJavascript(js, null);
                } else {
                    DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
                    req.setMimeType(mimeType);
                    req.addRequestHeader("User-Agent", userAgent);
                    req.setNotificationVisibility(
                        DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                    req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
                    DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
                    if (dm != null) dm.enqueue(req);
                    toast("开始下载：" + name);
                }
            }
        });

        setContentView(web);
        applyTheme(isSystemLight());
        // No query string: file:// localStorage origin must stay identical
        // across versions or subscriptions vanish. Theme via bridge getter.
        web.loadUrl("file:///android_asset/index.html");
    }

    private boolean isSystemLight() {
        return (getResources().getConfiguration().uiMode
            & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
            != android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }

    @Override public void onConfigurationChanged(
            android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        boolean light = (newConfig.uiMode
            & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
            != android.content.res.Configuration.UI_MODE_NIGHT_YES;
        if (web != null) web.evaluateJavascript(
            "window.__senlinkSetSystemTheme && window.__senlinkSetSystemTheme('"
                + (light ? "light" : "dark") + "')", null);
    }

    private void saveDataUri(String url, String name, String mimeType) {
        try {
            int comma = url.indexOf(',');
            String meta = url.substring(0, comma);
            String data = url.substring(comma + 1);
            byte[] bytes = meta.contains("base64")
                ? Base64.decode(data, Base64.DEFAULT)
                : Uri.decode(data).getBytes("UTF-8");
            saveBytes(name, mimeType, bytes);
        } catch (Exception e) {
            toast("导出失败");
        }
    }

    private void saveBytes(String name, String mimeType, byte[] bytes) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                cv.put(MediaStore.Downloads.MIME_TYPE, mimeType);
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) throw new Exception("insert failed");
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    out.write(bytes);
                }
            } else {
                File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                try (FileOutputStream out = new FileOutputStream(new File(dir, name))) {
                    out.write(bytes);
                }
            }
            toast("已保存到 Downloads：" + name);
        } catch (Exception e) {
            toast("保存失败");
        }
    }

    private void toast(final String msg) {
        runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show());
    }

    public static void sendNativeEvent(final String json) {
        final MainActivity activity = instance;
        if (activity == null || activity.web == null) return;
        activity.runOnUiThread(() -> activity.web.evaluateJavascript(
            "window.__senlinkNativeEvent && window.__senlinkNativeEvent("
                + JSONObject.quote(json) + ")", null));
    }

    private void startVpnService(String config, String name) {
        Intent intent = new Intent(this, SenLinkVpnService.class);
        intent.setAction(SenLinkVpnService.ACTION_START);
        intent.putExtra(SenLinkVpnService.EXTRA_CONFIG, config);
        intent.putExtra(SenLinkVpnService.EXTRA_NAME, name);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent);
        else startService(intent);
    }

    private void applyTheme(final boolean light) {
        runOnUiThread(() -> {
            Window w = getWindow();
            int bg = light ? Color.parseColor("#F5F5F7") : Color.BLACK;
            w.setStatusBarColor(bg);
            w.setNavigationBarColor(bg);
            int flags = w.getDecorView().getSystemUiVisibility();
            if (light) flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            else flags &= ~(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            w.getDecorView().setSystemUiVisibility(flags);
            if (web != null) web.setBackgroundColor(bg);
        });
    }

    public class NativeBridge {
        @JavascriptInterface public void setTheme(boolean light) { applyTheme(light); }
        @JavascriptInterface public boolean isSystemLight() {
            return MainActivity.this.isSystemLight();
        }
        @JavascriptInterface public void saveState(String json) {
            getSharedPreferences("senlink_state", MODE_PRIVATE).edit()
                .putString("senlink-v3", json).apply();
        }
        @JavascriptInterface public String loadState() {
            return getSharedPreferences("senlink_state", MODE_PRIVATE)
                .getString("senlink-v3", null);
        }
        @JavascriptInterface public void clearState() {
            getSharedPreferences("senlink_state", MODE_PRIVATE).edit()
                .remove("senlink-v3").apply();
        }
        @JavascriptInterface public String getSystemTheme() {
            return MainActivity.this.isSystemLight() ? "light" : "dark";
        }
        @JavascriptInterface public void startVpn(String config, String name) {
            runOnUiThread(() -> {
                Intent prepare = VpnService.prepare(MainActivity.this);
                if (prepare != null) {
                    pendingConfig = config;
                    pendingName = name;
                    startActivityForResult(prepare, REQ_VPN);
                } else {
                    startVpnService(config, name);
                }
            });
        }

        // Node latency via temporary sing-box core (see SenLinkLatency).
        // reqJson carries node credentials; never log it.
        @JavascriptInterface public void measureLatency(String reqJson,
                final String callbackId) {
            SenLinkLatency.submit(MainActivity.this, reqJson, callbackId,
                (id, json) -> runOnUiThread(() -> {
                    if (web != null) web.evaluateJavascript(
                        "window.__senlinkLatencyResult && window.__senlinkLatencyResult("
                            + JSONObject.quote(id) + ","
                            + JSONObject.quote(json) + ")", null);
                }));
        }

        @JavascriptInterface public void stopVpn() {
            Intent intent = new Intent(MainActivity.this, SenLinkVpnService.class);
            intent.setAction(SenLinkVpnService.ACTION_STOP);
            startService(intent);
        }


        // Subscription fetch via native HTTP: bypasses WebView CORS.
        // System certificate validation stays on (no trust-all / hostname
        // bypass) because subscription URLs carry tokens.
        @JavascriptInterface public void fetchUrl(final String url,
                final String userAgent, final String callbackId) {
            new Thread(() -> {
                JSONObject result = new JSONObject();
                try {
                    String current = url;
                    HttpURLConnection conn = null;
                    int status = 0;
                    for (int hop = 0; hop < 6; hop++) {
                        URL u = new URL(current);
                        String proto = u.getProtocol();
                        if (!"http".equals(proto) && !"https".equals(proto))
                            throw new IllegalArgumentException("only http/https");
                        conn = (HttpURLConnection) u.openConnection();
                        conn.setConnectTimeout(15000);
                        conn.setReadTimeout(15000);
                        conn.setInstanceFollowRedirects(false);
                        conn.setRequestMethod("GET");
                        if (userAgent != null && !userAgent.isEmpty())
                            conn.setRequestProperty("User-Agent", userAgent);
                        conn.setRequestProperty("Accept", "*/*");
                        status = conn.getResponseCode();
                        if (status >= 300 && status < 400) {
                            String loc = conn.getHeaderField("Location");
                            conn.disconnect();
                            if (loc == null || loc.isEmpty())
                                throw new java.io.IOException("redirect without Location");
                            current = new URL(u, loc).toString();
                            if (hop == 5) throw new java.io.IOException("too many redirects");
                            continue;
                        }
                        break;
                    }
                    InputStream in = status >= 400 ? conn.getErrorStream()
                        : conn.getInputStream();
                    ByteArrayOutputStream buf = new ByteArrayOutputStream();
                    if (in != null) {
                        byte[] chunk = new byte[16384];
                        int n;
                        while ((n = in.read(chunk)) != -1) {
                            buf.write(chunk, 0, n);
                            if (buf.size() > 10 * 1024 * 1024)
                                throw new java.io.IOException("response too large");
                        }
                        in.close();
                    }
                    String charset = "UTF-8";
                    String ctype = conn.getContentType();
                    if (ctype != null) {
                        for (String part : ctype.split(";")) {
                            part = part.trim();
                            if (part.toLowerCase().startsWith("charset=")) {
                                String cs = part.substring(8).replace("\"", "").trim();
                                try { charset = Charset.forName(cs).name(); }
                                catch (Exception ignored) { }
                            }
                        }
                    }
                    JSONObject headers = new JSONObject();
                    String userinfo = conn.getHeaderField("subscription-userinfo");
                    if (userinfo != null) headers.put("subscription-userinfo", userinfo);
                    String disposition = conn.getHeaderField("content-disposition");
                    if (disposition != null) headers.put("content-disposition", disposition);
                    conn.disconnect();
                    result.put("ok", status >= 200 && status < 300);
                    result.put("status", status);
                    result.put("body", new String(buf.toByteArray(), charset));
                    result.put("headers", headers);
                    if (status < 200 || status >= 300)
                        result.put("error", "HTTP " + status);
                } catch (Exception e) {
                    try {
                        result.put("ok", false);
                        result.put("error", e.getClass().getSimpleName() + ": "
                            + String.valueOf(e.getMessage()));
                    } catch (Exception ignored) { }
                }
                final String json = result.toString();
                runOnUiThread(() -> {
                    if (web != null) web.evaluateJavascript(
                        "window.__senlinkFetchResult && window.__senlinkFetchResult("
                            + JSONObject.quote(callbackId) + ","
                            + JSONObject.quote(json) + ")", null);
                });
            }).start();
        }

        @JavascriptInterface public void saveBase64(String name, String mimeType, String b64) {
            try {
                saveBytes(name, mimeType, Base64.decode(b64, Base64.DEFAULT));
            } catch (Exception e) {
                toast("导出失败");
            }
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK && pendingConfig != null) {
                startVpnService(pendingConfig, pendingName);
            } else {
                sendNativeEvent("{\"type\":\"error\",\"message\":\"未授权 VPN\"}");
            }
            pendingConfig = null;
            pendingName = null;
            return;
        }
        if (requestCode == REQ_FILE && fileCallback != null) {
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int n = data.getClipData().getItemCount();
                    result = new Uri[n];
                    for (int i = 0; i < n; i++) result[i] = data.getClipData().getItemAt(i).getUri();
                } else if (data.getData() != null) {
                    result = new Uri[]{data.getData()};
                }
            }
            fileCallback.onReceiveValue(result);
            fileCallback = null;
        }
    }

    @Override public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack(); else super.onBackPressed();
    }
}
