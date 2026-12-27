package com.ashdelivery.ciupgradetest;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.net.ConnectivityManager;
import android.os.Build;
import android.os.Bundle;
import android.webkit.ConsoleMessage;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** CI only. No activities, remote pages, app credentials or externally supplied HTML/JS. */
public final class Probe extends Instrumentation {
    private static final String APP = "com.ashdelivery.driver.diagnostic";
    private static final String ORIGIN = "https://ash-driver.vercel.app/";
    private final CountDownLatch done = new CountDownLatch(1);
    private String step;
    private volatile String outcome = "FAIL_timeout";
    private WebView view;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        step = args == null ? "" : args.getString("step", "");
        start();
    }

    private boolean offline(Context app) {
        ConnectivityManager manager = app.getSystemService(ConnectivityManager.class);
        return manager != null && manager.getActiveNetwork() == null;
    }

    @Override public void onStart() {
        try {
            Context target = getTargetContext();
            PackageInfo pkg = target.getPackageManager().getPackageInfo(APP, 0);
            boolean after = "after".equals(step);
            if (!APP.equals(target.getPackageName()) || Build.VERSION.SDK_INT != 36
                    || !("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE))
                    || !Arrays.asList(Build.SUPPORTED_ABIS).contains("x86_64")
                    || (!after && !"write".equals(step) && !"before".equals(step))
                    || pkg.getLongVersionCode() != (after ? 8L : 6L)
                    || !(after ? "4.3.0" : "4.1.0").equals(pkg.versionName) || !offline(target)) {
                outcome = "FAIL_preconditions";
            } else {
                ByteArrayOutputStream html = new ByteArrayOutputStream();
                try (InputStream input = getContext().getAssets().open("probe.html")) {
                    byte[] data = new byte[4096];
                    for (int n; (n = input.read(data)) != -1;) html.write(data, 0, n);
                }
                String document = new String(html.toByteArray(), StandardCharsets.UTF_8).replace("__MODE__",step);
                runOnMainSync(() -> startOfflineWebView(document));
                if (done.await(45, TimeUnit.SECONDS) && "write".equals(step)) {
                    // Let Chromium persist the localStorage journal before this process exits.
                    Thread.sleep(4000);
                }
                runOnMainSync(() -> { if (view != null) view.destroy(); });
                if (!offline(target)) outcome = "FAIL_network";
            }
        } catch (Throwable problem) {
            outcome = "FAIL_" + problem.getClass().getSimpleName();
        }
        Bundle result = new Bundle();
        result.putString("ash_result", outcome);
        finish(("OK_" + step).equals(outcome) ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
    }

    private void startOfflineWebView(String html) {
        try {
            // Use the target app's default browser profile, matching Capacitor's WebView.
            // Never launch the app activity. HTML arrives in-memory; the URL supplies only the origin.
            view = new WebView(getTargetContext().getApplicationContext());
            WebSettings settings = view.getSettings();
            settings.setBlockNetworkLoads(true);
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);
            settings.setDomStorageEnabled(true);
            settings.setJavaScriptEnabled(true);
            view.setNetworkAvailable(false);
            view.setWebViewClient(new WebViewClient() {
                @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                    if (r.isForMainFrame() && ORIGIN.equals(r.getUrl().toString())) {
                        return new WebResourceResponse("text/html", "utf-8",
                                new ByteArrayInputStream(html.getBytes(StandardCharsets.UTF_8)));
                    }
                    return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
                }
            });
            view.setWebChromeClient(new WebChromeClient() {
                @Override public boolean onConsoleMessage(ConsoleMessage msg) {
                    String value = msg.message();
                    if (value != null && value.matches("ASH_UPGRADE_(OK|FAIL)_[A-Za-z_]+")) {
                        outcome = value.substring("ASH_UPGRADE_".length());
                        done.countDown();
                    }
                    return true;
                }
            });
            view.loadDataWithBaseURL(ORIGIN, html, "text/html", "UTF-8", ORIGIN);
        } catch (Throwable error) {
            outcome = "FAIL_" + error.getClass().getSimpleName();
            done.countDown();
        }
    }
}
