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
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.view.View;
import android.view.ViewGroup;
import android.graphics.Color;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

public class MainActivity extends Activity {
    private static final String POS_URL = "file:///android_asset/index.html";
    private WebView web;
    private LinearLayout uberBox;
    private static final String UBER_URL = "https://merchants.ubereats.com/orders";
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
        web.addJavascriptInterface(new UberBridge(), "UberBridge");
        web.addJavascriptInterface(new Watcher(), "AndroidWatch");
        if (Build.VERSION.SDK_INT >= 26) web.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        FrameLayout root = new FrameLayout(this);
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));
        setupUber(root);
        setContentView(root);
        web.loadUrl(POS_URL);
        if (getSharedPreferences("maro", 0).getBoolean("watch", true)) startWatch();
        tick.postDelayed(ticker, 10000);
    }

    // Background mode: poke the page every 10 s so online orders keep printing even if Android slows its timers.
    private final android.os.Handler tick = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            try { if (getSharedPreferences("maro", 0).getBoolean("watch", true)) web.evaluateJavascript("window.bgTick&&window.bgTick()", null); } catch (Exception ignored) { }
            tick.postDelayed(this, 10000);
        }
    };

    private void startWatch() {
        try {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED)
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 7);
            WatchService.start(this);
        } catch (Exception ignored) { }
    }

    /** Background mode: keeps the POS running with the screen off so online orders still print. */
    public class Watcher {
        @JavascriptInterface public boolean on() { return getSharedPreferences("maro", 0).getBoolean("watch", true); }
        @JavascriptInterface public void set(boolean on) {
            getSharedPreferences("maro", 0).edit().putBoolean("watch", on).apply();
            runOnUiThread(() -> { if (on) startWatch(); else WatchService.stop(MainActivity.this); });
        }
        @JavascriptInterface public boolean batteryOk() {
            if (Build.VERSION.SDK_INT < 23) return true;
            return ((android.os.PowerManager) getSystemService(POWER_SERVICE)).isIgnoringBatteryOptimizations(getPackageName());
        }
        @JavascriptInterface public void askBattery() {
            runOnUiThread(() -> {
                try { startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName()))); }
                catch (Exception e) { try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); } catch (Exception ignored) { } }
            });
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (pendingApk != null && canInstall()) { Uri u = pendingApk; pendingApk = null; launchInstall(u); }
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(onDownloaded); } catch (Exception ignored) {}
        tick.removeCallbacks(ticker);
        if (isFinishing()) WatchService.stop(this);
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


    /** Delivery-platform pages (Uber Eats, DoorDash) in their own views: the owner logs in once; the POS reads new orders from them. */
    private final java.util.HashMap<String, WebView> portals = new java.util.HashMap<>();
    private String shown = null;
    private FrameLayout portalHolder;

    private static String portalUrl(String key) {
        if ("DoorDash".equals(key)) return "https://merchant-portal.doordash.com/";
        return UBER_URL;
    }

    private void setupUber(FrameLayout root) {
        CookieManager.getInstance().setAcceptCookie(true);
        uberBox = new LinearLayout(this);
        uberBox.setOrientation(LinearLayout.VERTICAL);
        uberBox.setBackgroundColor(Color.BLACK);
        Button back = new Button(this);
        back.setText("\u2190 Back to Maro POS");
        back.setOnClickListener(v -> portalShow(null));
        uberBox.addView(back, new LinearLayout.LayoutParams(-1, -2));
        portalHolder = new FrameLayout(this);
        uberBox.addView(portalHolder, new LinearLayout.LayoutParams(-1, 0, 1f));
        uberBox.setVisibility(View.INVISIBLE);
        root.addView(uberBox, new FrameLayout.LayoutParams(-1, -1));
        for (String k : new String[]{"Uber Eats", "DoorDash"})
            if (getSharedPreferences("maro", 0).getBoolean("on:" + k, k.equals("Uber Eats") && getSharedPreferences("maro", 0).getBoolean("uberOn", false)))
                portal(k).loadUrl(portalUrl(k));
    }

    private WebView portal(String key) {
        WebView w = portals.get(key);
        if (w != null) return w;
        w = new WebView(this);
        WebSettings u = w.getSettings();
        u.setJavaScriptEnabled(true);
        u.setDomStorageEnabled(true);
        u.setDatabaseEnabled(true);
        u.setUserAgentString(u.getUserAgentString().replace("; wv", "").replaceAll("Version/[0-9.]+ ", ""));
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true);
        w.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView v, String url) { CookieManager.getInstance().flush(); }
        });
        w.setWebChromeClient(new android.webkit.WebChromeClient());
        w.setVisibility(View.INVISIBLE);
        portalHolder.addView(w, new FrameLayout.LayoutParams(-1, -1));
        portals.put(key, w);
        return w;
    }

    private void portalShow(String key) {
        runOnUiThread(() -> {
            shown = key;
            for (java.util.Map.Entry<String, WebView> e : portals.entrySet())
                e.getValue().setVisibility(e.getKey().equals(key) ? View.VISIBLE : View.INVISIBLE);
            uberBox.setVisibility(key != null ? View.VISIBLE : View.INVISIBLE);
            if (key != null) uberBox.bringToFront(); else web.bringToFront();
            CookieManager.getInstance().flush();
        });
    }

    public class UberBridge {
        private boolean isOn(String k) { return getSharedPreferences("maro", 0).getBoolean("on:" + k, k.equals("Uber Eats") && getSharedPreferences("maro", 0).getBoolean("uberOn", false)); }
        @JavascriptInterface public void open() { openP("Uber Eats"); }
        @JavascriptInterface public boolean on() { return isOn("Uber Eats"); }
        @JavascriptInterface public void disconnect() { disconnectP("Uber Eats"); }
        @JavascriptInterface public void snapshot() { snapshotP("Uber Eats"); }
        @JavascriptInterface public void close() { portalShow(null); }
        @JavascriptInterface public boolean onP(String k) { return isOn(k); }
        @JavascriptInterface
        public void openP(String k) {
            getSharedPreferences("maro", 0).edit().putBoolean("on:" + k, true).apply();
            runOnUiThread(() -> { WebView w = portal(k); String cur = w.getUrl(); if (cur == null || cur.equals("about:blank")) w.loadUrl(portalUrl(k)); portalShow(k); });
        }
        /** Logs out by clearing this site's cookies only; the other platform stays logged in. */
        @JavascriptInterface
        public void disconnectP(String k) {
            getSharedPreferences("maro", 0).edit().putBoolean("on:" + k, false).putBoolean(k.equals("Uber Eats") ? "uberOn" : "x", false).apply();
            runOnUiThread(() -> {
                CookieManager cm = CookieManager.getInstance();
                String[] hosts = k.equals("DoorDash") ? new String[]{"https://merchant-portal.doordash.com", "https://www.doordash.com", "https://identity.doordash.com", "https://doordash.com"}
                                                      : new String[]{"https://merchants.ubereats.com", "https://auth.uber.com", "https://www.uber.com", "https://ubereats.com"};
                for (String h : hosts) {
                    String c = cm.getCookie(h);
                    if (c == null) continue;
                    String dom = Uri.parse(h).getHost();
                    for (String part : c.split(";")) {
                        String name = part.split("=")[0].trim();
                        cm.setCookie(h, name + "=; Max-Age=0; Path=/");
                        cm.setCookie(h, name + "=; Max-Age=0; Path=/; Domain=." + dom.replaceFirst("^(www|auth|identity|merchant-portal|merchants)\\.", ""));
                    }
                }
                cm.flush();
                WebView w = portals.get(k); if (w != null) w.loadUrl("about:blank");
            });
        }
        /** Runs a script in the platform page and hands the (string) result to window.portalEval(key, base64) in the POS. */
        @JavascriptInterface
        public void evalP(String k, String script) {
            runOnUiThread(() -> {
                WebView w = portals.get(k);
                if (w == null) return;
                w.evaluateJavascript(script, res -> {
                    try {
                        Object v = new org.json.JSONTokener(res == null ? "null" : res).nextValue();
                        String str = v == null || v == org.json.JSONObject.NULL ? "" : v.toString();
                        String b64 = Base64.encodeToString(str.getBytes("UTF-8"), Base64.NO_WRAP);
                        web.evaluateJavascript("window.portalEval&&window.portalEval('" + k + "','" + b64 + "')", null);
                    } catch (Exception ignored) { }
                });
            });
        }
        /** Reads the page (url, visible text, html) and hands it to window.uberSnap(base64 json, key) in the POS. */
        @JavascriptInterface
        public void snapshotP(String k) {
            runOnUiThread(() -> {
                WebView w = portals.get(k);
                if (w == null) { web.evaluateJavascript("window.uberSnap&&window.uberSnap('','" + k + "')", null); return; }
                w.evaluateJavascript(
                "(function(){try{return JSON.stringify({url:location.href,title:document.title,text:(document.body?document.body.innerText:'').slice(0,60000),html:document.documentElement.outerHTML.slice(0,400000)})}catch(e){return JSON.stringify({err:String(e)})}})()",
                res -> {
                    try {
                        String json = new org.json.JSONTokener(res).nextValue().toString();
                        String b64 = Base64.encodeToString(json.getBytes("UTF-8"), Base64.NO_WRAP);
                        web.evaluateJavascript("window.uberSnap&&window.uberSnap('" + b64 + "','" + k + "')", null);
                    } catch (Exception e) {
                        web.evaluateJavascript("window.uberSnap&&window.uberSnap('','" + k + "')", null);
                    }
                });
            });
        }
    }

    @Override
    public void onBackPressed() {
        if (shown != null) { WebView w = portals.get(shown); if (w != null && w.canGoBack()) w.goBack(); else portalShow(null); return; }
        // The POS steps back one screen at a time; at the floor or lock screen it answers false and the app goes to the background.
        web.evaluateJavascript("(window.appBack?window.appBack():false)", r -> { if (!"true".equals(r)) moveTaskToBack(true); });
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
