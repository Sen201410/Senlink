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

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;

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

        @JavascriptInterface public void stopVpn() {
            Intent intent = new Intent(MainActivity.this, SenLinkVpnService.class);
            intent.setAction(SenLinkVpnService.ACTION_STOP);
            startService(intent);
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
