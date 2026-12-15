package com.digipal.pos;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Discovers the counter Digipal POS local Wi-Fi KDS relay (`_digipal-pos._tcp.`)
 * automatically using Android NSD/mDNS so KDS tablets and Android TVs fail over
 * with zero manual IP configuration when internet drops.
 */
public class NsdRelayDiscovery {
    public interface OnRelayFoundListener {
        void onRelayChanged(String host, int port);
    }

    private final NsdManager nsdManager;
    private final WifiManager wifiManager;
    private final OnRelayFoundListener listener;
    private WifiManager.MulticastLock multicastLock;
    private NsdManager.DiscoveryListener discoveryListener;
    private volatile String relayHost = null;
    private volatile int relayPort = LocalKdsRelayServer.DEFAULT_PORT;

    public NsdRelayDiscovery(Context context, OnRelayFoundListener listener) {
        this.nsdManager = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
        this.wifiManager = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        this.listener = listener;
    }

    public String getRelayHost() { return relayHost; }
    public int getRelayPort() { return relayPort; }
    public boolean hasRelay() { return relayHost != null && !relayHost.isEmpty(); }

    public void start() {
        stop();
        try {
            if (wifiManager != null) {
                multicastLock = wifiManager.createMulticastLock("digipal-pos-mdns");
                multicastLock.setReferenceCounted(true);
                multicastLock.acquire();
            }
        } catch (Exception ignored) {
        }
        if (nsdManager == null) return;
        discoveryListener = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String serviceType, int errorCode) {}
            @Override public void onStopDiscoveryFailed(String serviceType, int errorCode) {}
            @Override public void onDiscoveryStarted(String regType) {}
            @Override public void onDiscoveryStopped(String serviceType) {}
            @Override public void onServiceLost(NsdServiceInfo serviceInfo) {}

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                try {
                    nsdManager.resolveService(serviceInfo, new NsdManager.ResolveListener() {
                        @Override public void onResolveFailed(NsdServiceInfo info, int errorCode) {}
                        @Override
                        public void onServiceResolved(NsdServiceInfo info) {
                            if (info.getHost() != null) {
                                relayHost = info.getHost().getHostAddress();
                                relayPort = info.getPort() > 0 ? info.getPort() : LocalKdsRelayServer.DEFAULT_PORT;
                                if (listener != null) listener.onRelayChanged(relayHost, relayPort);
                            }
                        }
                    });
                } catch (Exception ignored) {
                }
            }
        };
        try {
            nsdManager.discoverServices(LocalKdsRelayServer.NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener);
        } catch (Exception ignored) {
        }
    }

    public void stop() {
        try {
            if (nsdManager != null && discoveryListener != null) {
                nsdManager.stopServiceDiscovery(discoveryListener);
                discoveryListener = null;
            }
        } catch (Exception ignored) {
        }
        try {
            if (multicastLock != null && multicastLock.isHeld()) {
                multicastLock.release();
                multicastLock = null;
            }
        } catch (Exception ignored) {
        }
    }

    public String fetchTicketsJson(Integer locationId) {
        if (!hasRelay()) return "[]";
        try {
            String query = locationId != null ? "?locationId=" + locationId : "";
            URL url = new URL("http://" + relayHost + ":" + relayPort + "/api/tickets" + query);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(2500);
            conn.setReadTimeout(2500);
            if (conn.getResponseCode() == 200) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                    return sb.toString();
                }
            }
        } catch (Exception ignored) {
        }
        return "[]";
    }

    public boolean bumpRemoteTicket(String ticketId) {
        if (!hasRelay()) return false;
        try {
            URL url = new URL("http://" + relayHost + ":" + relayPort + "/api/tickets/" + ticketId + "/bump");
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(2500);
            conn.setReadTimeout(2500);
            return conn.getResponseCode() >= 200 && conn.getResponseCode() < 300;
        } catch (Exception ignored) {
            return false;
        }
    }
}
