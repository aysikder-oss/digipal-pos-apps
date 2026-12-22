package com.digipal.pos;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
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

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Main entry activity for Digipal POS & KDS on Android tablets, handhelds, and Android TVs.
 * Includes a persistent disk-backed OfflineShellCache so cold-booting in Airplane Mode or
 * during week-long internet outages serves the full Digipal POS UI from local disk.
 */
public class MainActivity extends AppCompatActivity implements PosBridge.HostProvider {
    private static final String PREFS = "digipal_pos_prefs";
    private static final String DEFAULT_SERVER_URL = "https://digipalsignage.com";
    private static final String SPA_SHELL_KEY = "__spa_html_shell__";

    private SharedPreferences prefs;
    private DiskOfflineStore store;
    private OfflineShellCache shellCache;
    private LocalKdsRelayServer localRelay;
    private LocalStoreHubServer storeHub;
    private NsdRelayDiscovery discovery;
    private StripeTapToPayManager tapToPay;
    private WebView webView;
    private FrameLayout rootContainer;
    private ConnectivityManager.NetworkCallback networkCallback;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private boolean currentlyOnLocalFallback = false;
    private volatile long offlineFastPathUntilMs = 0L;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        store = new DiskOfflineStore(new File(getFilesDir(), "offline-store"));
        shellCache = new OfflineShellCache(new File(getFilesDir(), "offline-shell-cache"));
        tapToPay = new StripeTapToPayManager(this);

        rootContainer = new FrameLayout(this);
        rootContainer.setBackgroundColor(Color.parseColor("#0F172A"));
        setContentView(rootContainer);

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
              @Override
              public void handleOnBackPressed() {
                  handleSafeBackNavigation();
              }
          });
          launchConfiguredRole();
    }

    @Override public String getRole() { return prefs.getString("role", "pos"); }
    @Override public String getPrinterHost() { return prefs.getString("printerHost", ""); }
    @Override public int getPrinterPort() { return prefs.getInt("printerPort", 9100); }
    @Override public String getUsbPrinterName() { return prefs.getString("usbPrinterName", ""); }
    @Override public String listPrintersJson() { return UsbEscPosHelper.listPrinters(this).toString(); }
    @Override public String setPrinterConfigJson(String usbPrinterName, String printerHost, int printerPort) {
        String cleanUsb = usbPrinterName == null ? "" : usbPrinterName.trim();
        String cleanIp = printerHost == null ? "" : printerHost.trim();
        int cleanPort = printerPort > 0 ? printerPort : 9100;
        prefs.edit().putString("usbPrinterName", cleanUsb).putString("printerHost", cleanIp).putInt("printerPort", cleanPort).apply();
        if (!cleanUsb.isEmpty()) UsbEscPosHelper.requestPermissionIfNeeded(this, cleanUsb);
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("usbPrinterName", cleanUsb);
            o.put("printerHost", cleanIp);
            o.put("printerPort", cleanPort);
            return o.toString();
        } catch (Exception e) {
            return "{\"usbPrinterName\":\"\",\"printerHost\":\"\",\"printerPort\":9100}";
        }
    }
    @Override public boolean sendUsbRaw(byte[] bytes) {
        return UsbEscPosHelper.sendRaw(this, getUsbPrinterName(), bytes);
    }
    @Override public boolean isTapToPaySupported() { return tapToPay != null && tapToPay.isSupported(); }
      @Override public void startTapToPay(String requestId, String clientSecret, String connectionTokenUrl, String stripeLocationId, boolean simulated) {
          if (tapToPay == null) {
              emitTapToPayResultToWebView(requestId, false, null, "Tap to Pay unavailable");
              return;
          }
          tapToPay.collectPayment(clientSecret, connectionTokenUrl, stripeLocationId, simulated, (ok, piId, err) ->
              emitTapToPayResultToWebView(requestId, ok, piId, err)
          );
      }
      @Override public boolean cancelTapToPay() {
          if (tapToPay != null) tapToPay.cancel();
          return true;
      }
      private void emitTapToPayResultToWebView(String requestId, boolean ok, String paymentIntentId, String error) {
          if (webView == null) return;
          try {
              JSONObject obj = new JSONObject();
              obj.put("ok", ok);
              if (paymentIntentId != null) obj.put("paymentIntentId", paymentIntentId);
              if (error != null) obj.put("error", error);
              final String js = "window.__digipalResolveTapToPay && window.__digipalResolveTapToPay(" + JSONObject.quote(requestId) + "," + obj.toString() + ");";
              mainHandler.post(() -> { if (webView != null) webView.evaluateJavascript(js, null); });
          } catch (Exception ignored) {}
      }
      @Override public LocalKdsRelayServer getLocalRelay() { return localRelay; }
    @Override public NsdRelayDiscovery getDiscovery() { return discovery; }

      @Override
      public synchronized String startStoreHub(int locationId, String pairingPin, int port) {
          stopStoreHub();
          int targetPort = port >= 1024 && port <= 65535 ? port : LocalStoreHubServer.DEFAULT_PORT;
          storeHub = new LocalStoreHubServer(locationId, pairingPin, targetPort, this::emitStoreHubEventToWebView);
          try {
              storeHub.start();
          } catch (Exception ignored) {
          }
          return storeHub.getStatusJson().toString();
      }

      @Override
      public synchronized boolean stopStoreHub() {
          if (storeHub != null) {
              try { storeHub.stop(); } catch (Exception ignored) {}
              storeHub = null;
          }
          return true;
      }

      @Override
      public synchronized String getStoreHubStatusJson() {
          if (storeHub != null) return storeHub.getStatusJson().toString();
          return "{\"active\":false,\"role\":\"standalone\",\"locationId\":null,\"hubUrl\":null,\"pairingPin\":null,\"connectedPeers\":[],\"pendingCloudOps\":0,\"reachable\":false,\"nativeHostSupported\":true,\"hubSeq\":0}";
      }

      @Override
      public synchronized void publishStoreHubSnapshot(int locationId, String key, String valueJson) {
          if (storeHub != null) {
              storeHub.publishSnapshot(locationId, key, valueJson);
          }
      }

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

    private String getConfiguredHost() {
        try {
            Uri u = Uri.parse(prefs.getString("serverUrl", DEFAULT_SERVER_URL));
            return OfflineShellCache.normalizeHost(u.getHost() != null ? u.getHost() : "digipalsignage.com");
        } catch (Exception e) {
            return "digipalsignage.com";
        }
    }

    private boolean isDeviceOfflineFast() {
        if (System.currentTimeMillis() < offlineFastPathUntilMs) return true;
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network active = cm.getActiveNetwork();
            if (active == null) return true;
            NetworkCapabilities caps = cm.getNetworkCapabilities(active);
            if (caps == null) return true;
            return !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) {
            return false;
        }
    }

    private WebResourceResponse serveFromCacheOrOfflineError(String fullUrl, String path, boolean isSpaHtmlRoute) {
        OfflineShellCache.CachedEntry cached = shellCache.get(fullUrl);
        if (cached == null && isSpaHtmlRoute) {
            cached = shellCache.get(SPA_SHELL_KEY);
        }
        if (cached != null) {
            return toWebResponse(cached);
        }
        if (path != null && path.startsWith("/api/")) {
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-store");
            byte[] body = "{\"error\":\"Offline\"}".getBytes(StandardCharsets.UTF_8);
            return new WebResourceResponse("application/json", "utf-8", 503, "Service Unavailable", headers, new ByteArrayInputStream(body));
        }
        return null;
    }

    /**
     * Intercepts GET requests to the configured Digipal cloud host so the HTML shell,
     * Vite JS/CSS/font bundles, and read-only bootstrap/menu APIs are persisted to disk
     * when online and served seamlessly from disk when offline (Airplane Mode / outage).
     */
    private WebResourceResponse handleCacheableGet(WebResourceRequest request) {
        if (request == null || !"GET".equalsIgnoreCase(request.getMethod())) return null;
        Uri uri = request.getUrl();
        if (uri == null) return null;
        String host = OfflineShellCache.normalizeHost(uri.getHost());
        if (host.isEmpty() || !host.equals(getConfiguredHost())) return null;

        String path = uri.getPath();
        if (!OfflineShellCache.isCacheablePath(path)) return null;

        String fullUrl = uri.toString();
        boolean isSpaHtmlRoute = request.isForMainFrame() && !path.startsWith("/api/") && !path.startsWith("/assets/");

        // Fast path 1: hashed Vite /assets/* bundles are immutable — serve from disk immediately if cached
        if (OfflineShellCache.isImmutableAsset(path)) {
            OfflineShellCache.CachedEntry cached = shellCache.get(fullUrl);
            if (cached != null) {
                return toWebResponse(cached);
            }
        }

        // Fast path 2: when Airplane Mode / no network / recent outage, serve straight from disk in <5ms
        if (isDeviceOfflineFast()) {
            return serveFromCacheOrOfflineError(fullUrl, path, isSpaHtmlRoute);
        }

        // Network-first when online; fall back to disk cache immediately on any network error
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(fullUrl).openConnection();
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(3500);
            conn.setReadTimeout(6000);

            String cookies = CookieManager.getInstance().getCookie(fullUrl);
            if (cookies != null && !cookies.isEmpty()) {
                conn.setRequestProperty("Cookie", cookies);
            }
            Map<String, String> reqHeaders = request.getRequestHeaders();
            if (reqHeaders != null) {
                String accept = reqHeaders.get("Accept");
                if (accept != null) conn.setRequestProperty("Accept", accept);
                String ua = reqHeaders.get("User-Agent");
                if (ua != null) conn.setRequestProperty("User-Agent", ua);
            }

            int status = conn.getResponseCode();
            offlineFastPathUntilMs = 0L;

            // Sync Set-Cookie headers back into WebView's CookieManager and flush to disk
            Map<String, List<String>> respHeaders = conn.getHeaderFields();
            boolean cookieUpdated = false;
            if (respHeaders != null) {
                for (Map.Entry<String, List<String>> entry : respHeaders.entrySet()) {
                    if (entry.getKey() != null && entry.getKey().equalsIgnoreCase("Set-Cookie") && entry.getValue() != null) {
                        for (String cookieVal : entry.getValue()) {
                            CookieManager.getInstance().setCookie(fullUrl, cookieVal);
                            cookieUpdated = true;
                        }
                    }
                }
            }
            if (cookieUpdated) {
                CookieManager.getInstance().flush();
            }

            InputStream stream = status >= 200 && status < 400 ? conn.getInputStream() : conn.getErrorStream();
            byte[] body = stream != null ? readStream(stream) : new byte[0];
            String contentType = conn.getContentType();
            String mime = parseMime(contentType, path);
            String encoding = parseEncoding(contentType);

            if (status == 200 && body.length > 0) {
                shellCache.put(fullUrl, body, mime, encoding);
                if (isSpaHtmlRoute && mime.contains("text/html")) {
                    shellCache.put(SPA_SHELL_KEY, body, mime, encoding);
                }
            }

            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-cache");
            return new WebResourceResponse(mime, encoding, status, status == 200 ? "OK" : "HTTP " + status, headers, new ByteArrayInputStream(body));
        } catch (Exception offlineErr) {
            // Trip 10-second fast-fail circuit breaker so subsequent resources load instantly from disk
            offlineFastPathUntilMs = System.currentTimeMillis() + 10_000L;
            return serveFromCacheOrOfflineError(fullUrl, path, isSpaHtmlRoute);
        }
    }

    private WebResourceResponse toWebResponse(OfflineShellCache.CachedEntry entry) {
        Map<String, String> headers = new HashMap<>();
        headers.put("X-Digipal-Offline-Cache", "HIT");
        return new WebResourceResponse(
            entry.mimeType,
            entry.encoding,
            200,
            "OK",
            headers,
            new ByteArrayInputStream(entry.body)
        );
    }

    private static byte[] readStream(InputStream in) throws Exception {
        try (InputStream s = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = s.read(buf)) >= 0) {
                if (n > 0) out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static String parseMime(String contentType, String path) {
        if (contentType != null && !contentType.isEmpty()) {
            int semi = contentType.indexOf(';');
            return (semi > 0 ? contentType.substring(0, semi) : contentType).trim();
        }
        if (path != null) {
            if (path.endsWith(".js") || path.endsWith(".mjs")) return "application/javascript";
            if (path.endsWith(".css")) return "text/css";
            if (path.endsWith(".json")) return "application/json";
            if (path.endsWith(".svg")) return "image/svg+xml";
            if (path.endsWith(".png")) return "image/png";
            if (path.endsWith(".woff2")) return "font/woff2";
        }
        return "text/html";
    }

    private static String parseEncoding(String contentType) {
        if (contentType != null) {
            String lower = contentType.toLowerCase();
            int idx = lower.indexOf("charset=");
            if (idx >= 0) {
                String cs = contentType.substring(idx + 8).trim();
                int semi = cs.indexOf(';');
                return (semi > 0 ? cs.substring(0, semi) : cs).trim();
            }
        }
        return "utf-8";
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
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                WebResourceResponse cachedOrLive = handleCacheableGet(request);
                if (cachedOrLive != null) return cachedOrLive;
                return super.shouldInterceptRequest(view, request);
            }

            @Override
              public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                  if (request != null && request.getUrl() != null && isBlockedMarketingUrl(request.getUrl())) {
                      view.loadUrl(getCloudTargetUrl());
                      return true;
                  }
                  return false;
              }

              @Override
              public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                  super.doUpdateVisitedHistory(view, url, isReload);
                  if (url != null && isBlockedMarketingUrl(Uri.parse(url))) {
                      view.loadUrl(getCloudTargetUrl());
                  }
              }

              @Override
              public void onPageStarted(WebView view, String url, Bitmap favicon) {
                  if (url != null && isBlockedMarketingUrl(Uri.parse(url))) {
                      view.loadUrl(getCloudTargetUrl());
                      return;
                  }
                  view.evaluateJavascript(PosBridge.JS_BRIDGE_SHIM, null);
              }

            @Override
            public void onPageFinished(WebView view, String url) {
                view.evaluateJavascript(PosBridge.JS_BRIDGE_SHIM, null);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request != null && request.isForMainFrame()) {
                    if ("kds".equals(getRole())) {
                        switchKdsToLocalWifiFallback();
                    } else {
                        String html = "<!doctype html><html><body style='font-family:sans-serif;background:#0f172a;color:#f8fafc;display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0;padding:24px;text-align:center'>" +
                            "<div style='max-width:420px'><h2>Offline Setup Required</h2><p style='color:#94a3b8'>Connect to Wi-Fi once and open Digipal POS so your app shell and menu can be saved for offline use.</p>" +
                            "<button onclick='location.reload()' style='padding:12px 24px;border:none;border-radius:8px;background:#2563eb;color:#fff;font-weight:700;font-size:15px'>Retry</button></div></body></html>";
                        view.loadDataWithBaseURL(getCloudTargetUrl(), html, "text/html", StandardCharsets.UTF_8.name(), null);
                    }
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                mainHandler.post(MainActivity.this::launchConfiguredRole);
                return true;
            }
        });

        rootContainer.addView(webView, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Terminal experience (POS / Tableside / Express / KDS) is managed from the Digipal Dashboard.

        registerConnectivityWatcher();
        webView.loadUrl(getCloudTargetUrl());
    }

    private String getCloudTargetUrl() {
          String base = prefs.getString("serverUrl", DEFAULT_SERVER_URL);
          if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
          return base + "/customer";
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
                offlineFastPathUntilMs = 0L;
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

    private void emitStoreHubEventToWebView(JSONObject event) {
          if (webView == null) return;
          final String js = "window.__digipalEmitStoreHubEvent && window.__digipalEmitStoreHubEvent(" + event.toString() + ");";
          mainHandler.post(() -> {
              if (webView != null) webView.evaluateJavascript(js, null);
          });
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
        stopStoreHub();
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

    private boolean isBlockedMarketingUrl(Uri uri) {
          if (uri == null) return false;
          String host = OfflineShellCache.normalizeHost(uri.getHost());
          if (host.isEmpty() || !host.equals(getConfiguredHost())) return false;
          String path = uri.getPath();
          if (path == null || path.isEmpty() || "/".equals(path)) return true;
          return path.equals("/pricing") || path.equals("/features") || path.equals("/contact")
              || path.equals("/demo") || path.startsWith("/blog") || path.startsWith("/industries");
      }

      private void handleSafeBackNavigation() {
          if (webView != null && webView.canGoBack()) {
              android.webkit.WebBackForwardList history = webView.copyBackForwardList();
              int prevIdx = history.getCurrentIndex() - 1;
              if (prevIdx >= 0) {
                  String prevUrl = history.getItemAtIndex(prevIdx).getUrl();
                  if (prevUrl != null && (prevUrl.contains("/restaurant") || prevUrl.contains("/pos"))) {
                      webView.goBack();
                      return;
                  }
              }
          }
          // Stay inside POS — never back out to public Digipal marketing homepage
      }

      @Override
      protected void onPause() {
        super.onPause();
        try {
            CookieManager.getInstance().flush();
        } catch (Exception ignored) {}
    }

    @Override
    protected void onDestroy() {
        try {
            CookieManager.getInstance().flush();
        } catch (Exception ignored) {}
        stopLocalServices();
        super.onDestroy();
    }
}
