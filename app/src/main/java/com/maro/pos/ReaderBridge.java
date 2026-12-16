package com.maro.pos;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import com.creditcall.chipdnamobile.ChipDnaMobile;
import com.creditcall.chipdnamobile.Parameter;
import com.creditcall.chipdnamobile.Parameters;

import org.json.JSONObject;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Thin bridge between the POS web app and NMI's Payment Device SDK (ChipDNA Mobile).
 * The web app decides what to send; this class only passes named values in and results/events out.
 * Card data never passes through here: the reader encrypts it and the SDK sends it to NMI.
 */
public class ReaderBridge {
    public static final int PERM_REQUEST = 7301;
    private static final Set<String> METHODS = new HashSet<>(Arrays.asList(
            "setProperties", "getAvailablePinPads", "getStatus", "connectAndConfigure", "startTransaction",
            "confirmTransaction", "voidTransaction", "linkedRefundTransaction", "terminateTransaction",
            "getTransactionInformation", "requestTmsUpdate", "disconnect",
            "continueSignatureVerification", "continueApplicationSelection", "continuePartialApproval",
            "continueVoiceReferral", "continueForceAcceptance", "continueIdVerification",
            "continueDeferredAuthorization", "continueSignatureCapture"));
    private static final Set<String> MAIN = new HashSet<>(Arrays.asList("getAvailablePinPads", "connectAndConfigure", "startTransaction", "getStatus"));
    private final Activity act;
    private final WebView web;
    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private final ExecutorService quick = Executors.newCachedThreadPool();
    private boolean listening = false;

    public ReaderBridge(Activity a, WebView w) { act = a; web = w; }

    private void js(String fn, String a, String jsonText) {
        final String b64 = Base64.encodeToString(jsonText.getBytes(java.nio.charset.StandardCharsets.UTF_8), Base64.NO_WRAP);
        final String safe = a.replaceAll("[^A-Za-z0-9_.-]", "");
        act.runOnUiThread(() -> web.evaluateJavascript("window." + fn + "&&window." + fn + "('" + safe + "','" + b64 + "')", null));
    }

    private static String toJson(Parameters p) {
        JSONObject o = new JSONObject();
        try {
            if (p != null) for (Parameter x : p.toList()) o.put(x.getKey(), x.getValue() == null ? JSONObject.NULL : x.getValue());
        } catch (Throwable ignored) { }
        return o.toString();
    }

    private static Parameters fromJson(String json) throws Exception {
        Parameters p = new Parameters();
        if (json == null || json.isEmpty()) return p;
        JSONObject o = new JSONObject(json);
        for (Iterator<String> it = o.keys(); it.hasNext(); ) { String k = it.next(); p.add(k, o.isNull(k) ? null : o.getString(k)); }
        return p;
    }

    private static String err(Throwable e) {
        Throwable c = e.getCause() != null ? e.getCause() : e;
        JSONObject o = new JSONObject();
        try { o.put("RESULT", "False"); o.put("ERRORS", "BridgeError"); o.put("ERROR_DESCRIPTION", String.valueOf(c)); } catch (Throwable ignored) { }
        return o.toString();
    }

    /** Android version, so the web app can tell whether the reader can be used on this device (needs Android 10+). */
    @JavascriptInterface
    public int sdkInt() { return Build.VERSION.SDK_INT; }

    private List<String> wanted() {
        List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) { need.add(Manifest.permission.BLUETOOTH_SCAN); need.add(Manifest.permission.BLUETOOTH_CONNECT); }
        need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        return need;
    }

    @JavascriptInterface
    public boolean hasPerms() {
        if (Build.VERSION.SDK_INT < 23) return true;
        for (String s : wanted()) if (act.checkSelfPermission(s) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    /** Ask for Bluetooth + location (Android requires location to find Bluetooth readers). Answer arrives as readerEv('perms'). */
    @JavascriptInterface
    public void askPerms() {
        if (Build.VERSION.SDK_INT < 23 || hasPerms()) { permsResult(); return; }
        act.runOnUiThread(() -> act.requestPermissions(wanted().toArray(new String[0]), PERM_REQUEST));
    }

    public void permsResult() { js("readerEv", "perms", "{\"granted\":" + hasPerms() + "}"); }

    private String dbPassword() {
        SharedPreferences sp = act.getSharedPreferences("maro.reader", Context.MODE_PRIVATE);
        String pw = sp.getString("dbpw", null);
        if (pw == null) {
            byte[] b = new byte[24]; new SecureRandom().nextBytes(b);
            pw = Base64.encodeToString(b, Base64.NO_WRAP | Base64.URL_SAFE | Base64.NO_PADDING);
            sp.edit().putString("dbpw", pw).apply();
        }
        return pw;
    }

    /** Start NMI's SDK once per app run and hook up its events. Answer arrives as readerCb(id). */
    @JavascriptInterface
    public void init(final String id) {
        pool.execute(() -> {
            try {
                if (Build.VERSION.SDK_INT < 29) throw new IllegalStateException("The card reader needs Android 10 or newer");
                String out = "{\"RESULT\":\"True\"}";
                if (!ChipDnaMobile.isInitialized()) {
                    Parameters p = new Parameters();
                    p.add("PASSWORD", dbPassword());
                    out = toJson(ChipDnaMobile.initialize(act.getApplicationContext(), p));
                }
                if (ChipDnaMobile.isInitialized() && !listening) { listen(); listening = true; }
                js("readerCb", id, out);
            } catch (Throwable e) { js("readerCb", id, err(e)); }
        });
    }

    /** Every SDK event is forwarded to the web app as readerEv(listenerMethodName, values). */
    private void listen() throws Exception {
        final ChipDnaMobile sdk = ChipDnaMobile.getInstance();
        for (Method m : ChipDnaMobile.class.getMethods()) {
            String n = m.getName();
            Class<?>[] pt = m.getParameterTypes();
            if (!n.startsWith("add") || !n.endsWith("Listener") || pt.length != 1 || !pt[0].isInterface()) continue;
            if (n.equals("addRequestActivityListener")) continue; // Tap to Pay on the phone only
            final String who = pt[0].getSimpleName();
            Object proxy = Proxy.newProxyInstance(pt[0].getClassLoader(), new Class<?>[]{pt[0]}, new InvocationHandler() {
                @Override public Object invoke(Object self, Method call, Object[] args) {
                    String cn = call.getName();
                    if (cn.equals("hashCode")) return System.identityHashCode(self);
                    if (cn.equals("equals")) return self == args[0];
                    if (cn.equals("toString")) return "MaroReader:" + who;
                    try {
                        Parameters p = (args != null && args.length > 0 && args[0] instanceof Parameters) ? (Parameters) args[0] : null;
                        js("readerEv", cn, toJson(p));
                    } catch (Throwable ignored) { }
                    return null;
                }
            });
            m.invoke(sdk, proxy);
        }
    }

    /** Call one SDK method by name with named values. Answer arrives as readerCb(id). */
    @JavascriptInterface
    public void call(final String id, final String method, final String json) {
        if (!METHODS.contains(method)) { js("readerCb", id, err(new IllegalArgumentException("Not allowed: " + method))); return; }
        final Runnable work = () -> {
            try {
                if (!ChipDnaMobile.isInitialized()) throw new IllegalStateException("Reader software is not started");
                Method m = ChipDnaMobile.class.getMethod(method, Parameters.class);
                Object r = m.invoke(ChipDnaMobile.getInstance(), fromJson(json));
                js("readerCb", id, toJson((Parameters) r));
            } catch (Throwable e) { js("readerCb", id, err(e)); }
        };
        // These return straight away and report progress through events; NMI's sample app calls them on the main thread.
        if (MAIN.contains(method)) { act.runOnUiThread(work); return; }
        // Answers to prompts and cancel must not wait behind a slow call such as confirm or void.
        (method.startsWith("continue") || method.equals("terminateTransaction") ? quick : pool).execute(work);
    }
}
