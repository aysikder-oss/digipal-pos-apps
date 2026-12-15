package com.digipal.pos;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import fi.iki.elonen.NanoHTTPD;

/**
 * Lightweight embedded local Wi-Fi HTTP KDS relay for Android POS Register mode.
 * Stores tickets on disk, advertises `_digipal-pos._tcp.` via Android NSD/mDNS,
 * and serves both the JSON API and a zero-dependency `/kds` fallback HTML page.
 */
public class LocalKdsRelayServer extends NanoHTTPD {
    public static final int DEFAULT_PORT = 4123;
    public static final String NSD_SERVICE_TYPE = "_digipal-pos._tcp.";

    public interface EventListener {
        void onRelayEvent(JSONObject event);
    }

    private final DiskOfflineStore store;
    private final EventListener listener;
    private final NsdManager nsdManager;
    private NsdManager.RegistrationListener registrationListener;
    private JSONArray tickets;
    private JSONObject eightySix;

    public LocalKdsRelayServer(Context context, DiskOfflineStore store, int port, EventListener listener) {
        super(port);
        this.store = store;
        this.listener = listener;
        this.nsdManager = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
        this.tickets = loadTickets();
        this.eightySix = loadEightySix();
    }

    private JSONArray loadTickets() {
        try {
            String raw = store.read("local-kds-tickets");
            return raw != null ? new JSONArray(raw) : new JSONArray();
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private JSONObject loadEightySix() {
        try {
            String raw = store.read("local-kds-86");
            return raw != null ? new JSONObject(raw) : new JSONObject();
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private synchronized void persist() {
        store.write("local-kds-tickets", tickets.toString());
        store.write("local-kds-86", eightySix.toString());
    }

    private void emit(JSONObject ev) {
        if (listener != null) listener.onRelayEvent(ev);
    }

    public synchronized JSONObject pushTicket(JSONObject ticket) {
        try {
            if (!ticket.has("id") || ticket.optString("id").isEmpty()) {
                ticket.put("id", "kds-" + System.currentTimeMillis());
            }
            if (!ticket.has("status") || ticket.optString("status").isEmpty()) {
                ticket.put("status", "active");
            }
            String id = ticket.optString("id");
            JSONArray next = new JSONArray();
            for (int i = 0; i < tickets.length(); i++) {
                JSONObject existing = tickets.optJSONObject(i);
                if (existing != null && !id.equals(existing.optString("id"))) {
                    next.put(existing);
                }
            }
            next.put(ticket);
            tickets = next;
            persist();
            JSONObject ev = new JSONObject();
            ev.put("type", "ticket_created");
            ev.put("ticket", ticket);
            emit(ev);
        } catch (Exception ignored) {
        }
        return ticket;
    }

    public synchronized JSONArray listTickets(Integer locationId) {
        if (locationId == null) return tickets;
        JSONArray out = new JSONArray();
        for (int i = 0; i < tickets.length(); i++) {
            JSONObject t = tickets.optJSONObject(i);
            if (t != null && t.optInt("locationId", -1) == locationId) {
                out.put(t);
            }
        }
        return out;
    }

    public synchronized JSONObject bumpTicket(String ticketId) {
        try {
            for (int i = 0; i < tickets.length(); i++) {
                JSONObject t = tickets.optJSONObject(i);
                if (t != null && ticketId.equals(t.optString("id"))) {
                    t.put("status", "bumped");
                    persist();
                    JSONObject ev = new JSONObject();
                    ev.put("type", "ticket_bumped");
                    ev.put("ticketId", ticketId);
                    ev.put("ticket", t);
                    emit(ev);
                    return t;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public synchronized void setLocalEightySix(int locationId, int itemId, boolean value) {
        try {
            eightySix.put(locationId + ":" + itemId, value);
            persist();
            JSONObject ev = new JSONObject();
            ev.put("type", "eighty_six_changed");
            ev.put("itemId", itemId);
            ev.put("eightySixed", value);
            emit(ev);
        } catch (Exception ignored) {
        }
    }

    public void startWithNsd() throws IOException {
        start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
        registerNsd();
    }

    private void registerNsd() {
        if (nsdManager == null) return;
        try {
            NsdServiceInfo info = new NsdServiceInfo();
            info.setServiceName("Digipal-POS-Relay");
            info.setServiceType(NSD_SERVICE_TYPE);
            info.setPort(getListeningPort());
            registrationListener = new NsdManager.RegistrationListener() {
                @Override public void onServiceRegistered(NsdServiceInfo serviceInfo) {}
                @Override public void onRegistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {}
                @Override public void onServiceUnregistered(NsdServiceInfo serviceInfo) {}
                @Override public void onUnregistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {}
            };
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, registrationListener);
        } catch (Exception ignored) {
        }
    }

    public void stopWithNsd() {
        try {
            if (nsdManager != null && registrationListener != null) {
                nsdManager.unregisterService(registrationListener);
                registrationListener = null;
            }
        } catch (Exception ignored) {
        }
        stop();
    }

    public static String getLanIpv4() {
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (!addr.isLoopbackAddress() && addr instanceof Inet4Address) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "127.0.0.1";
    }

    private Response jsonResponse(Response.Status status, String json) {
        Response r = newFixedLengthResponse(status, "application/json", json);
        r.addHeader("Access-Control-Allow-Origin", "*");
        r.addHeader("Access-Control-Allow-Methods", "GET,POST,OPTIONS");
        r.addHeader("Access-Control-Allow-Headers", "Content-Type");
        return r;
    }

    @Override
    public Response serve(IHTTPSession session) {
        if (Method.OPTIONS.equals(session.getMethod())) {
            return jsonResponse(Response.Status.NO_CONTENT, "");
        }
        String uri = session.getUri();
        if (Method.GET.equals(session.getMethod()) && "/health".equals(uri)) {
            return jsonResponse(Response.Status.OK, "{\"ok\":true,\"host\":\"" + getLanIpv4() + "\",\"port\":" + getListeningPort() + "}");
        }
        if (Method.GET.equals(session.getMethod()) && ("/".equals(uri) || "/kds".equals(uri))) {
            return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", FALLBACK_KDS_HTML);
        }
        if (Method.GET.equals(session.getMethod()) && "/api/tickets".equals(uri)) {
            String locStr = session.getParms().get("locationId");
            Integer locId = null;
            try { if (locStr != null) locId = Integer.parseInt(locStr); } catch (Exception ignored) {}
            return jsonResponse(Response.Status.OK, listTickets(locId).toString());
        }
        if (Method.POST.equals(session.getMethod()) && "/api/tickets".equals(uri)) {
            try {
                Map<String, String> files = new HashMap<>();
                session.parseBody(files);
                JSONObject body = new JSONObject(files.getOrDefault("postData", "{}"));
                return jsonResponse(Response.Status.CREATED, pushTicket(body).toString());
            } catch (Exception e) {
                return jsonResponse(Response.Status.BAD_REQUEST, "{\"error\":\"Invalid ticket\"}");
            }
        }
        if (Method.POST.equals(session.getMethod()) && uri.startsWith("/api/tickets/") && uri.endsWith("/bump")) {
            String id = uri.substring("/api/tickets/".length(), uri.length() - "/bump".length());
            JSONObject updated = bumpTicket(id);
            if (updated == null) return jsonResponse(Response.Status.NOT_FOUND, "{\"error\":\"Not found\"}");
            return jsonResponse(Response.Status.OK, updated.toString());
        }
        return jsonResponse(Response.Status.NOT_FOUND, "{\"error\":\"Not found\"}");
    }

    private static final String FALLBACK_KDS_HTML =
        "<!doctype html><html><head><meta charset='utf-8'/><meta name='viewport' content='width=device-width,initial-scale=1'/>" +
        "<title>Digipal Local Wi-Fi KDS</title><style>body{font-family:sans-serif;margin:0;background:#0f172a;color:#f8fafc}" +
        "header{padding:14px 18px;background:#1e293b;border-bottom:2px solid #f59e0b;display:flex;justify-content:space-between}" +
        "#g{display:grid;grid-template-columns:repeat(auto-fill,minmax(260px,1fr));gap:14px;padding:16px}" +
        ".c{background:#1e293b;border:2px solid #f59e0b;border-radius:12px;padding:14px}" +
        "button{width:100%;padding:10px;border:none;border-radius:8px;background:#10b981;color:#fff;font-weight:700;margin-top:10px}" +
        "</style></head><body><header><strong>Digipal Kitchen Display</strong><span>Local Wi-Fi Offline Mode</span></header>" +
        "<div id='g'></div><script>async function load(){const r=await fetch('/api/tickets');const list=(await r.json()).filter(t=>t.status==='active');" +
        "document.getElementById('g').innerHTML=list.length?list.map(t=>'<div class=c><h3>#'+t.orderNumber+'</h3>'+((t.items||[]).map(i=>'<div>'+i.qty+'x '+i.name+'</div>').join(''))+" +
        "'<button onclick=\"bump(\\''+t.id+'\\')\">Bump / Ready</button></div>').join(''):'<p style=\"padding:24px;color:#94a3b8\">Waiting for local tickets…</p>';}" +
        "async function bump(id){await fetch('/api/tickets/'+encodeURIComponent(id)+'/bump',{method:'POST'});load();}load();setInterval(load,2000);</script></body></html>";
}
