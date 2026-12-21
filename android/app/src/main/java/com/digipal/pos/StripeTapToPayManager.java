package com.digipal.pos;

import android.app.Activity;
import android.webkit.CookieManager;

import androidx.annotation.NonNull;

import com.stripe.stripeterminal.Terminal;
import com.stripe.stripeterminal.external.callable.Callback;
import com.stripe.stripeterminal.external.callable.Cancelable;
import com.stripe.stripeterminal.external.callable.ConnectionTokenCallback;
import com.stripe.stripeterminal.external.callable.ConnectionTokenProvider;
import com.stripe.stripeterminal.external.callable.PaymentIntentCallback;
import com.stripe.stripeterminal.external.callable.TerminalListener;
import com.stripe.stripeterminal.external.models.ConnectionTokenException;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Manages Stripe Terminal payment collection for Digipal POS across both flavors:
 * - phone flavor: Tap to Pay on Android (built-in phone NFC)
 * - s700 flavor: Stripe Terminal Apps on Devices (S700 / S710 / T600 handoff mode)
 * Always uses the store's own connected Stripe account via the backend connection-token endpoint.
 */
public class StripeTapToPayManager {
    public interface ResultCallback {
        void onResult(boolean ok, String paymentIntentId, String error);
    }

    private final Activity activity;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private volatile String activeTokenUrl = "";
    private volatile String lastResolvedLocationId = "";
    private volatile Cancelable activeCancelable = null;

    public StripeTapToPayManager(Activity activity) {
        this.activity = activity;
    }

    public boolean isSupported() {
        return StripeTerminalReaderHelper.isSupported(activity);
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
        String preflightErr = StripeTerminalReaderHelper.preflightError(activity);
        if (preflightErr != null) {
            cb.onResult(false, null, preflightErr);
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
                if (StripeTerminalReaderHelper.requiresLocationId() && lastResolvedLocationId.isEmpty()) {
                    finish.onResult(false, null, "Missing Stripe Terminal Location ID for this store.");
                    return;
                }

                ensureTerminalInitialized();

                Reader connected = Terminal.getInstance().getConnectedReader();
                if (connected != null) {
                    runCollectFlow(clientSecret, finish);
                    return;
                }

                activeCancelable = StripeTerminalReaderHelper.discoverAndConnect(
                    lastResolvedLocationId,
                    simulated,
                    new StripeTerminalReaderHelper.ConnectCallback() {
                        @Override
                        public void onConnected(@NonNull Reader reader) {
                            runCollectFlow(clientSecret, finish);
                        }
                        @Override
                        public void onError(@NonNull String errorMessage) {
                            finish.onResult(false, null, errorMessage);
                        }
                    }
                );
            } catch (Exception ex) {
                finish.onResult(false, null, ex.getMessage() != null ? ex.getMessage() : "Stripe Terminal initialization failed");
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
