package com.digipal.pos;

import android.app.Activity;

import androidx.annotation.NonNull;

import com.stripe.stripeterminal.Terminal;
import com.stripe.stripeterminal.external.callable.AppsOnDevicesListener;
import com.stripe.stripeterminal.external.callable.Callback;
import com.stripe.stripeterminal.external.callable.Cancelable;
import com.stripe.stripeterminal.external.callable.DiscoveryListener;
import com.stripe.stripeterminal.external.callable.ReaderCallback;
import com.stripe.stripeterminal.external.models.ConnectionConfiguration;
import com.stripe.stripeterminal.external.models.DiscoveryConfiguration;
import com.stripe.stripeterminal.external.models.Reader;
import com.stripe.stripeterminal.external.models.TerminalException;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Stripe Reader S700 / S710 / T600 flavor helper: Stripe Terminal Apps on Devices (handoff mode).
 * Hands off card/chip/PIN/tap collection to the built-in Stripe Reader app and returns to Digipal POS.
 */
final class StripeTerminalReaderHelper {
    interface ConnectCallback {
        void onConnected(@NonNull Reader reader);
        void onError(@NonNull String errorMessage);
    }

    static boolean isSupported(Activity activity) {
        return true;
    }

    static String preflightError(Activity activity) {
        return null;
    }

    static boolean requiresLocationId() {
        return false;
    }

    static Cancelable discoverAndConnect(
        String locationId,
        boolean simulated,
        ConnectCallback cb
    ) {
        DiscoveryConfiguration config = new DiscoveryConfiguration.AppsOnDevicesDiscoveryConfiguration();
        final AtomicBoolean readerPicked = new AtomicBoolean(false);
        return Terminal.getInstance().discoverReaders(
            config,
            new DiscoveryListener() {
                @Override
                public void onUpdateDiscoveredReaders(@NonNull List<Reader> readers) {
                    if (readers.isEmpty() || !readerPicked.compareAndSet(false, true)) return;
                    Reader reader = readers.get(0);
                    ConnectionConfiguration.AppsOnDevicesConnectionConfiguration connCfg =
                        new ConnectionConfiguration.AppsOnDevicesConnectionConfiguration(
                            new AppsOnDevicesListener() {}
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
