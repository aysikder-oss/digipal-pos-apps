package com.digipal.pos;

import android.app.Application;
import com.stripe.stripeterminal.TerminalApplicationDelegate;

public class DigipalPosApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        try {
            TerminalApplicationDelegate.onCreate(this);
        } catch (Throwable ignored) {
            // Keep non-NFC/older devices resilient if Terminal delegate init throws
        }
    }
}
