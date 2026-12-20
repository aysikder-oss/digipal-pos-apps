package com.digipal.pos;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.nfc.NfcAdapter;
import android.os.Build;
import android.webkit.CookieManager;

import androidx.annotation.NonNull;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.stripe.stripeterminal.Terminal;
import com.stripe.stripeterminal.external.callable.Callback;
import com.stripe.stripeterminal.external.callable.Cancelable;
import com.stripe.stripeterminal.external.callable.ConnectionTokenCallback;
import com.stripe.stripeterminal.external.callable.ConnectionTokenProvider;
import com.stripe.stripeterminal.external.callable.DiscoveryListener;
import com.stripe.stripeterminal.external.callable.PaymentIntentCallback;
import com.stripe.stripeterminal.external.callable.ReaderCallback;
import com.stripe.stripeterminal.external.callable.TapToPayReaderListener;
import com.stripe.stripeterminal.external.callable.TerminalListener;
import com.stripe.stripeterminal.external.models.ConnectionConfiguration;
import com.stripe.stripeterminal.external.models.ConnectionTokenException;
import com.stripe.stripeterminal.external.models.DiscoveryConfiguration;
import com.stripe.stripeterminal.external.models.PaymentIntent;
import com.stripe.stripeterminal.external.models.Reader;
import com.stripe.stripeterminal.external.models.TerminalException;
import com.stripe.stripeterminal.log.LogLevel;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Manages Stripe Terminal Tap to Pay on Android for Digipal POS.
 * Uses the store's own connected Stripe account via the backend connection-token endpoint.
 */
public class StripeTapToPayManager {
    public interface ResultCallback {
        void onResult(boolean ok, String paymentIntentId, String error);
    }

    private static final int LOCATION_PERM_REQ = 4401;
    private final Activity activity;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private volatile String activeTokenUrl = "";
    private volatile String lastResolvedLocationId = "";
    private volatile Cancelable activeCancelable = null;

    public StripeTapToPayManager(Activity activity) {
        this.activity = activity;
    }

    public boolean isSupported() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false;
        try {
            NfcAdapter adapter = NfcAdapter.getDefaultAdapter(activity);
            return adapter != null;
        } catch (Throwable t) {
            return false;
        }
    }

    public void cancel() {
        Cancelable c = activeCancelable;
        activeCancelable = null;
        if (c != null && !c.isCompleted()) {
            c.cancel(new Callback() {
                @Override public void onSuccess() {}
                @Override public void onFailure(@NonNull TerminalException e) {}
            });
        }
    }

    public void collectPayment(
        final String clientSecret,
        final String connectionTokenUrl,
        final String explicitLocationId,
        final boolean simulated,
        final ResultCallback cb
    ) {
        if (!isSupported()) {
            cb.onResult(false, null, "Tap to Pay requires an Android 11+ device with NFC.");
            return;
        }
        NfcAdapter nfc = NfcAdapter.getDefaultAdapter(activity);
        if (nfc == null || !nfc.isEnabled()) {
            cb.onResult(false, null, "Please turn on NFC in Android Settings to use Tap to Pay.");
            return;
        }
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(
                activity,
                new String[]{ Manifest.permission.ACCESS_FINE_LOCATION },
                LOCATION_PERM_REQ
            );
            cb.onResult(false, null, "Location permission is required for Tap to Pay — please allow Location and tap Charge again.");
            return;
        }

        this.activeTokenUrl = connectionTokenUrl;
        final AtomicBoolean done = new AtomicBoolean(false);
        final ResultCallback finish = (ok, piId, err) -> {
            if (done.compareAndSet(false, true)) {
                activeCancelable = null;
                cb.onResult(ok, piId, err);
            }
        };

        executor.execute(() -> {
            try {
                // Pre-fetch token + auto-resolved stripeLocationId from our backend
                JSONObject tokenResp = fetchTokenPayload(connectionTokenUrl);
                String locId = (explicitLocationId != null && !explicitLocationId.trim().isEmpty())
                    ? explicitLocationId.trim()
                    : tokenResp.optString("stripeLocationId", "").trim();
                if (!locId.isEmpty()) {
                    lastResolvedLocationId = locId;
                }
                if (lastResolvedLocationId.isEmpty()) {
                    finish.onResult(false, null, "Missing Stripe Terminal Location ID for this store.");
                    return;
                }

                ensureTerminalInitialized();

                Reader connected = Terminal.getInstance().getConnectedReader();
                if (connected != null) {
                    runCollectFlow(clientSecret, finish);
                    return;
                }

                DiscoveryConfiguration config = new DiscoveryConfiguration.TapToPayDiscoveryConfiguration(simulated);
                final AtomicBoolean readerPicked = new AtomicBoolean(false);
                activeCancelable = Terminal.getInstance().discoverReaders(
                    config,
                    new DiscoveryListener() {
                        @Override
                        public void onUpdateDiscoveredReaders(@NonNull List<Reader> readers) {
                            if (readers.isEmpty() || !readerPicked.compareAndSet(false, true)) return;
                            Reader reader = readers.get(0);
                            ConnectionConfiguration.TapToPayConnectionConfiguration connCfg =
                                new ConnectionConfiguration.TapToPayConnectionConfiguration(
                                    lastResolvedLocationId,
                                    true,
                                    new TapToPayReaderListener() {}
                                );
                            Terminal.getInstance().connectReader(reader, connCfg, new ReaderCallback() {
                                @Override
                                public void onSuccess(@NonNull Reader r) {
                                    runCollectFlow(clientSecret, finish);
                                }
                                @Override
                                public void onFailure(@NonNull TerminalException e) {
                                    finish.onResult(false, null, e.getErrorMessage());
                                }
                            });
                        }
                    },
                    new Callback() {
                        @Override public void onSuccess() {}
                        @Override
                        public void onFailure(@NonNull TerminalException e) {
                            if (!readerPicked.get()) {
                                finish.onResult(false, null, e.getErrorMessage());
                            }
                        }
                    }
                );
            } catch (Exception ex) {
                finish.onResult(false, null, ex.getMessage() != null ? ex.getMessage() : "Tap to Pay initialization failed");
            }
        });
    }

    private void runCollectFlow(String clientSecret, ResultCallback finish) {
        Terminal.getInstance().retrievePaymentIntent(clientSecret, new PaymentIntentCallback() {
            @Override
            public void onSuccess(@NonNull PaymentIntent intent) {
                activeCancelable = Terminal.getInstance().collectPaymentMethod(intent, new PaymentIntentCallback() {
                    @Override
                    public void onSuccess(@NonNull PaymentIntent collected) {
                        Terminal.getInstance().confirmPaymentIntent(collected, new PaymentIntentCallback() {
                            @Override
                            public void onSuccess(@NonNull PaymentIntent confirmed) {
                                finish.onResult(true, confirmed.getId(), null);
                            }
                            @Override
                            public void onFailure(@NonNull TerminalException e) {
                                finish.onResult(false, null, e.getErrorMessage());
                            }
                        });
                    }
                    @Override
                    public void onFailure(@NonNull TerminalException e) {
                        finish.onResult(false, null, e.getErrorMessage());
                    }
                });
            }
            @Override
            public void onFailure(@NonNull TerminalException e) {
                finish.onResult(false, null, e.getErrorMessage());
            }
        });
    }

    private synchronized void ensureTerminalInitialized() throws TerminalException {
        if (Terminal.isInitialized()) return;
        ConnectionTokenProvider provider = new ConnectionTokenProvider() {
            @Override
            public void fetchConnectionToken(@NonNull ConnectionTokenCallback callback) {
                executor.execute(() -> {
                    try {
                        JSONObject json = fetchTokenPayload(activeTokenUrl);
                        String secret = json.optString("secret", "");
                        if (secret.isEmpty()) {
                            callback.onFailure(new ConnectionTokenException("Empty connection token from server"));
                            return;
                        }
                        String loc = json.optString("stripeLocationId", "").trim();
                        if (!loc.isEmpty()) lastResolvedLocationId = loc;
                        callback.onSuccess(secret);
                    } catch (Exception e) {
                        callback.onFailure(new ConnectionTokenException(
                            e.getMessage() != null ? e.getMessage() : "Failed to fetch connection token", e));
                    }
                });
            }
        };
        Terminal.initTerminal(
            activity.getApplicationContext(),
            LogLevel.NONE,
            provider,
            new TerminalListener() {}
        );
    }

    private JSONObject fetchTokenPayload(String urlStr) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(10_000);
        conn.setReadTimeout(15_000);
        conn.setRequestProperty("Content-Type", "application/json");
        String cookies = CookieManager.getInstance().getCookie(urlStr);
        if (cookies != null && !cookies.isEmpty()) {
            conn.setRequestProperty("Cookie", cookies);
        }
        conn.getOutputStream().write("{}".getBytes(StandardCharsets.UTF_8));
        int status = conn.getResponseCode();
        InputStream in = status >= 200 && status < 400 ? conn.getInputStream() : conn.getErrorStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (in != null) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
            in.close();
        }
        String body = out.toString(StandardCharsets.UTF_8.name());
        JSONObject json = body.isEmpty() ? new JSONObject() : new JSONObject(body);
        if (status < 200 || status >= 300) {
            throw new Exception(json.optString("message", "Server returned HTTP " + status));
        }
        return json;
    }
}
