package com.digipal.pos;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.nfc.NfcAdapter;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.stripe.stripeterminal.Terminal;
import com.stripe.stripeterminal.external.callable.Callback;
import com.stripe.stripeterminal.external.callable.Cancelable;
import com.stripe.stripeterminal.external.callable.DiscoveryListener;
import com.stripe.stripeterminal.external.callable.ReaderCallback;
import com.stripe.stripeterminal.external.callable.TapToPayReaderListener;
import com.stripe.stripeterminal.external.models.ConnectionConfiguration;
import com.stripe.stripeterminal.external.models.DiscoveryConfiguration;
import com.stripe.stripeterminal.external.models.Reader;
import com.stripe.stripeterminal.external.models.TerminalException;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Phone/tablet flavor helper: Stripe Terminal Tap to Pay on Android.
 */
final class StripeTerminalReaderHelper {
    private static final int LOCATION_PERM_REQ = 4401;

    interface ConnectCallback {
        void onConnected(@NonNull Reader reader);
        void onError(@NonNull String errorMessage);
    }

    static boolean isSupported(Activity activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false;
        try {
            NfcAdapter adapter = NfcAdapter.getDefaultAdapter(activity);
            return adapter != null;
        } catch (Throwable t) {
            return false;
        }
    }

    static String preflightError(Activity activity) {
        if (!isSupported(activity)) {
            return "Tap to Pay requires an Android 11+ device with NFC.";
        }
        NfcAdapter nfc = NfcAdapter.getDefaultAdapter(activity);
        if (nfc == null || !nfc.isEnabled()) {
            return "Please turn on NFC in Android Settings to use Tap to Pay.";
        }
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(
                activity,
                new String[]{ Manifest.permission.ACCESS_FINE_LOCATION },
                LOCATION_PERM_REQ
            );
            return "Location permission is required for Tap to Pay — please allow Location and tap Charge again.";
        }
        return null;
    }

    static boolean requiresLocationId() {
        return true;
    }

    static Cancelable discoverAndConnect(
        String locationId,
        boolean simulated,
        ConnectCallback cb
    ) {
        DiscoveryConfiguration config = new DiscoveryConfiguration.TapToPayDiscoveryConfiguration(simulated);
        final AtomicBoolean readerPicked = new AtomicBoolean(false);
        return Terminal.getInstance().discoverReaders(
            config,
            new DiscoveryListener() {
                @Override
                public void onUpdateDiscoveredReaders(@NonNull List<Reader> readers) {
                    if (readers.isEmpty() || !readerPicked.compareAndSet(false, true)) return;
                    Reader reader = readers.get(0);
                    ConnectionConfiguration.TapToPayConnectionConfiguration connCfg =
                        new ConnectionConfiguration.TapToPayConnectionConfiguration(
                            locationId,
                            true,
                            new TapToPayReaderListener() {}
                        );
                    Terminal.getInstance().connectReader(reader, connCfg, new ReaderCallback() {
                        @Override
                        public void onSuccess(@NonNull Reader r) {
                            cb.onConnected(r);
                        }
                        @Override
                        public void onFailure(@NonNull TerminalException e) {
                            cb.onError(e.getErrorMessage());
                        }
                    });
                }
            },
            new Callback() {
                @Override public void onSuccess() {}
                @Override
                public void onFailure(@NonNull TerminalException e) {
                    if (!readerPicked.get()) {
                        cb.onError(e.getErrorMessage());
                    }
                }
            }
        );
    }
}
