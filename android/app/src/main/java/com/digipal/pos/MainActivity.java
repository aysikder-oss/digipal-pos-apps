package com.digipal.pos;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import org.json.JSONObject;

import java.io.File;

/**
 * Main entry activity for Digipal POS & KDS on Android tablets, handhelds, and Android TVs.
 * Provides first-run role setup (POS Register vs Kitchen Display), full-screen WebView with
 * `window.DigipalPosBridge`, automatic NSD/mDNS local Wi-Fi failover in KDS mode, and
 * automatic cloud recovery when internet returns.
 */
public class MainActivity extends AppCompatActivity implements PosBridge.HostProvider {
    private static final String PREFS = "digipal_pos_prefs";
    private static final String DEFAULT_SERVER_URL = "https://digipalsignage.com";

    private SharedPreferences prefs;
    private DiskOfflineStore store;
    private LocalKdsRelayServer localRelay;
    private NsdRelayDiscovery discovery;
    private WebView webView;
    private FrameLayout rootContainer;
    private ConnectivityManager.NetworkCallback networkCallback;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private boolean currentlyOnLocalFallback = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        store = new DiskOfflineStore(new File(getFilesDir(), "offline-store"));

        rootContainer = new FrameLayout(this);
        rootContainer.setBackgroundColor(Color.parseColor("#0F172A"));
        setContentView(rootContainer);

        if (prefs.getBoolean("configured", false)) {
            launchConfiguredRole();
        } else {
            showSetupScreen();
        }
    }

    @Override public String getRole() { return prefs.getString("role", "pos"); }
    @Override public String getPrinterHost() { return prefs.getString("printerHost", ""); }
    @Override public int getPrinterPort() { return prefs.getInt("printerPort", 9100); }
    @Override public LocalKdsRelayServer getLocalRelay() { return localRelay; }
    @Override public NsdRelayDiscovery getDiscovery() { return discovery; }

    private void showSetupScreen() {
        stopLocalServices();
        rootContainer.removeAllViews();

        ScrollView scroll = new ScrollView(this);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(48, 64, 48, 64);
        layout.setGravity(Gravity.CENTER_HORIZONTAL);

        TextView title = new TextView(this);
        title.setText("Digipal POS for Android");
        title.setTextColor(Color.WHITE);
        title.setTextSize(24f);
        layout.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Choose how this device will be used. Long-press the top-right Settings dot anytime to change.");
        sub.setTextColor(Color.parseColor("#94A3B8"));
        sub.setPadding(0, 12, 0, 28);
        layout.addView(sub);

        final String[] chosenRole = { getRole() };

        Button posBtn = new Button(this);
        posBtn.setText("POS Register (Cashier / Counter)");
        Button kdsBtn = new Button(this);
        kdsBtn.setText("Kitchen Display (KDS — Auto Local Wi-Fi Failover)");

        Runnable styleRoleButtons = () -> {
            posBtn.setBackgroundColor("pos".equals(chosenRole[0]) ? Color.parseColor("#2563EB") : Color.parseColor("#1E293B"));
            posBtn.setTextColor(Color.WHITE);
            kdsBtn.setBackgroundColor("kds".equals(chosenRole[0]) ? Color.parseColor("#2563EB") : Color.parseColor("#1E293B"));
            kdsBtn.setTextColor(Color.WHITE);
        };
        posBtn.setOnClickListener(v -> { chosenRole[0] = "pos"; styleRoleButtons.run(); });
        kdsBtn.setOnClickListener(v -> { chosenRole[0] = "kds"; styleRoleButtons.run(); });
        styleRoleButtons.run();
        layout.addView(posBtn);
        layout.addView(kdsBtn);

        EditText serverInput = new EditText(this);
        serverInput.setHint("Digipal Cloud URL");
        serverInput.setText(prefs.getString("serverUrl", DEFAULT_SERVER_URL));
        serverInput.setTextColor(Color.WHITE);
        serverInput.setHintTextColor(Color.parseColor("#64748B"));
        layout.addView(serverInput);

        EditText printerIpInput = new EditText(this);
        printerIpInput.setHint("LAN Thermal Printer IP (optional, e.g. 192.168.1.90)");
        printerIpInput.setText(getPrinterHost());
        printerIpInput.setTextColor(Color.WHITE);
        printerIpInput.setHintTextColor(Color.parseColor("#64748B"));
        layout.addView(printerIpInput);

        CheckBox hostRelayCheck = new CheckBox(this);
        hostRelayCheck.setText("Host Local Wi-Fi KDS Relay on this Android POS (port 4123)");
        hostRelayCheck.setTextColor(Color.WHITE);
        hostRelayCheck.setChecked(prefs.getBoolean("hostLocalRelay", true));
        layout.addView(hostRelayCheck);

        Button launchBtn = new Button(this);
        launchBtn.setText("Save & Launch");
        launchBtn.setBackgroundColor(Color.parseColor("#10B981"));
        launchBtn.setTextColor(Color.WHITE);
        launchBtn.setOnClickListener(v -> {
            prefs.edit()
                .putBoolean("configured", true)
                .putString("role", chosenRole[0])
                .putString("serverUrl", serverInput.getText().toString().trim().isEmpty() ? DEFAULT_SERVER_URL : serverInput.getText().toString().trim())
                .putString("printerHost", printerIpInput.getText().toString().trim())
                .putBoolean("hostLocalRelay", hostRelayCheck.isChecked())
                .apply();
            launchConfiguredRole();
        });
        layout.addView(launchBtn);

        scroll.addView(layout);
        rootContainer.addView(scroll);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void launchConfiguredRole() {
        stopLocalServices();
        rootContainer.removeAllViews();
        currentlyOnLocalFallback = false;

        String role = getRole();
        if ("pos".equals(role) && prefs.getBoolean("hostLocalRelay", true)) {
            localRelay = new LocalKdsRelayServer(this, store, LocalKdsRelayServer.DEFAULT_PORT, this::emitKdsEventToWebView);
            try {
                localRelay.startWithNsd();
            } catch (Exception ignored) {
            }
        } else if ("kds".equals(role)) {
            discovery = new NsdRelayDiscovery(this, (host, port) -> mainHandler.post(() -> {
                if (currentlyOnLocalFallback && webView != null) {
                    webView.loadUrl("http://" + host + ":" + port + "/kds");
                }
            }));
            discovery.start();
        }

        webView = new WebView(this);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setMediaPlaybackRequiresUserGesture(false);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);

        webView.addJavascriptInterface(new PosBridge(store, this), "__DigipalAndroidNative");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                view.evaluateJavascript(PosBridge.JS_BRIDGE_SHIM, null);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                view.evaluateJavascript(PosBridge.JS_BRIDGE_SHIM, null);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request != null && request.isForMainFrame() && "kds".equals(getRole())) {
                    switchKdsToLocalWifiFallback();
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                // Prevent Android OS from silently killing the Activity on WebView renderer crash
                mainHandler.post(MainActivity.this::launchConfiguredRole);
                return true;
            }
        });

        rootContainer.addView(webView, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Discreet long-press settings trigger in top-right corner
        View settingsDot = new View(this);
        settingsDot.setBackgroundColor(Color.parseColor("#33FFFFFF"));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(40, 40, Gravity.TOP | Gravity.END);
        lp.setMargins(0, 12, 12, 0);
        settingsDot.setOnLongClickListener(v -> { showSetupScreen(); return true; });
        rootContainer.addView(settingsDot, lp);

        registerConnectivityWatcher();
        webView.loadUrl(getCloudTargetUrl());
    }

    private String getCloudTargetUrl() {
        String base = prefs.getString("serverUrl", DEFAULT_SERVER_URL);
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return "kds".equals(getRole()) ? base + "/restaurant/kds" : base + "/restaurant/pos";
    }

    private void switchKdsToLocalWifiFallback() {
        if (currentlyOnLocalFallback) return;
        currentlyOnLocalFallback = true;
        if (discovery != null && discovery.hasRelay() && webView != null) {
            webView.loadUrl("http://" + discovery.getRelayHost() + ":" + discovery.getRelayPort() + "/kds");
        }
    }

    private void registerConnectivityWatcher() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                // When internet returns on a KDS screen running local fallback, smoothly return to cloud KDS
                if (currentlyOnLocalFallback && "kds".equals(getRole())) {
                    mainHandler.postDelayed(() -> {
                        currentlyOnLocalFallback = false;
                        if (webView != null) webView.loadUrl(getCloudTargetUrl());
                    }, 1500);
                }
            }
        };
        try {
            cm.registerDefaultNetworkCallback(networkCallback);
        } catch (Exception ignored) {
        }
    }

    private void emitKdsEventToWebView(JSONObject event) {
        if (webView == null) return;
        final String js = "window.__digipalEmitKdsEvent && window.__digipalEmitKdsEvent(" + event.toString() + ");";
        mainHandler.post(() -> {
            if (webView != null) webView.evaluateJavascript(js, null);
        });
    }

    private void stopLocalServices() {
        if (networkCallback != null) {
            try {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(networkCallback);
            } catch (Exception ignored) {}
            networkCallback = null;
        }
        if (localRelay != null) {
            localRelay.stopWithNsd();
            localRelay = null;
        }
        if (discovery != null) {
            discovery.stop();
            discovery = null;
        }
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
    }

    @Override
    protected void onDestroy() {
        stopLocalServices();
        super.onDestroy();
    }
}
