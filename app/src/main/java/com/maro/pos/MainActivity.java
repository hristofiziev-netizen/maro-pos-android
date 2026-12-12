package com.maro.pos;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.util.Base64;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

public class MainActivity extends Activity {
    private static final String POS_URL = "file:///android_asset/index.html";
    private WebView web;
    private long updateId = -1;
    private Uri pendingApk = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Printer(), "AndroidPrinter");
        web.addJavascriptInterface(new Sharer(), "AndroidShare");
        web.addJavascriptInterface(new Updater(), "AndroidUpdater");
        IntentFilter f = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(onDownloaded, f, Context.RECEIVER_EXPORTED);
        else registerReceiver(onDownloaded, f);
        setContentView(web);
        web.loadUrl(POS_URL);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (pendingApk != null && canInstall()) { Uri u = pendingApk; pendingApk = null; launchInstall(u); }
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(onDownloaded); } catch (Exception ignored) {}
        super.onDestroy();
    }

    private void js(String fn, String msg) {
        String safe = msg.replace("\\", "\\\\").replace("'", "\\'");
        runOnUiThread(() -> web.evaluateJavascript(fn + "('" + safe + "')", null));
    }

    private boolean canInstall() {
        return Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls();
    }

    private void launchInstall(Uri apk) {
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(apk, "application/vnd.android.package-archive");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        try { startActivity(i); js("updStatus", "installing"); }
        catch (Exception e) { js("updStatus", "error:" + e.getClass().getSimpleName()); }
    }

    private final BroadcastReceiver onDownloaded = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1);
            if (id != updateId) return;
            DownloadManager dm = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
            Uri apk = dm.getUriForDownloadedFile(id);
            if (apk == null) { js("updStatus", "error:download failed"); return; }
            if (canInstall()) { launchInstall(apk); return; }
            pendingApk = apk;
            js("updStatus", "permission");
            Intent s = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName()));
            startActivity(s);
        }
    };

    /** Called from the web page: app version and in-app update. */
    public class Updater {
        @JavascriptInterface
        public int version() {
            try { return (int) getPackageManager().getPackageInfo(getPackageName(), 0).versionCode; }
            catch (Exception e) { return 0; }
        }

        @JavascriptInterface
        public void install(String url) {
            runOnUiThread(() -> {
                try {
                    DownloadManager dm = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
                    DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
                    r.setTitle("Maro POS update");
                    r.setMimeType("application/vnd.android.package-archive");
                    r.setDestinationInExternalFilesDir(MainActivity.this, Environment.DIRECTORY_DOWNLOADS, "MaroPOS-" + System.currentTimeMillis() + ".apk");
                    r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE);
                    updateId = dm.enqueue(r);
                    js("updStatus", "downloading");
                } catch (Exception e) {
                    js("updStatus", "error:" + e.getClass().getSimpleName());
                }
            });
        }
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack(); else super.onBackPressed();
    }

    /** Called from the web page: opens Android's share sheet with the given text. */
    public class Sharer {
        @JavascriptInterface
        public void share(String text) {
            runOnUiThread(() -> {
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("text/plain");
                send.putExtra(Intent.EXTRA_TEXT, text);
                startActivity(Intent.createChooser(send, "Share Maro POS"));
            });
        }
    }

    /** Called from the web page: sends raw printer bytes to ip:port over TCP. */
    public static class Printer {
        @JavascriptInterface
        public String print(String ip, int port, String base64) {
            byte[] data;
            try {
                data = Base64.decode(base64, Base64.DEFAULT);
            } catch (IllegalArgumentException e) {
                return "Bad print data";
            }
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(ip, port), 5000);
                socket.setSoTimeout(5000);
                OutputStream out = socket.getOutputStream();
                java.io.InputStream in = socket.getInputStream();
                // Send in chunks so large jobs (logo images) are not cut off by the printer's buffer
                int off = 0;
                while (off < data.length) {
                    int n = Math.min(1024, data.length - off);
                    out.write(data, off, n);
                    out.flush();
                    off += n;
                    // throw away any status bytes the printer sends back, so closing the socket does not reset it
                    while (in.available() > 0) in.read(new byte[in.available()]);
                }
                // Close gently: tell the printer we're done sending, then wait for it to finish reading
                socket.shutdownOutput();
                socket.setSoTimeout(4000);
                byte[] buf = new byte[256];
                long until = System.currentTimeMillis() + 4000;
                try {
                    while (System.currentTimeMillis() < until && in.read(buf) != -1) { /* drain */ }
                } catch (java.net.SocketTimeoutException ignored) { }
                return "ok";
            } catch (Exception e) {
                return "Cannot reach printer at " + ip + " (" + e.getClass().getSimpleName() + ")";
            }
        }
    }
}
