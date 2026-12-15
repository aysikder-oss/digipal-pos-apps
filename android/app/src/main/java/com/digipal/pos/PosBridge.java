package com.digipal.pos;

import android.webkit.JavascriptInterface;

import org.json.JSONObject;

/**
 * Native Android JavascriptInterface backing `window.DigipalPosBridge`.
 * Paired with the thin async JS shim injected by MainActivity so the Digipal
 * cloud POS & KDS web app gets the exact same Promise-based API on Windows and Android.
 */
public class PosBridge {
    public interface HostProvider {
        String getRole();
        String getPrinterHost();
        int getPrinterPort();
        LocalKdsRelayServer getLocalRelay();
        NsdRelayDiscovery getDiscovery();
    }

    private final DiskOfflineStore store;
    private final HostProvider host;

    public PosBridge(DiskOfflineStore store, HostProvider host) {
        this.store = store;
        this.host = host;
    }

    @JavascriptInterface
    public String getPlatform() {
        return "android";
    }

    @JavascriptInterface
    public String getRole() {
        return host.getRole();
    }

    @JavascriptInterface
    public String getVersion() {
        return "1.0.0";
    }

    @JavascriptInterface
    public String readStore(String key) {
        return store.read(key);
    }

    @JavascriptInterface
    public boolean writeStore(String key, String value) {
        return store.write(key, value);
    }

    @JavascriptInterface
    public boolean pushKdsTicket(String ticketJson) {
        LocalKdsRelayServer relay = host.getLocalRelay();
        if (relay == null) return false;
        try {
            relay.pushTicket(new JSONObject(ticketJson));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @JavascriptInterface
    public String listKdsTickets(int locationId) {
        Integer loc = locationId > 0 ? locationId : null;
        LocalKdsRelayServer relay = host.getLocalRelay();
        if (relay != null) {
            return relay.listTickets(loc).toString();
        }
        NsdRelayDiscovery discovery = host.getDiscovery();
        if (discovery != null && discovery.hasRelay()) {
            return discovery.fetchTicketsJson(loc);
        }
        return "[]";
    }

    @JavascriptInterface
    public boolean bumpKdsTicket(String ticketId) {
        LocalKdsRelayServer relay = host.getLocalRelay();
        if (relay != null) {
            return relay.bumpTicket(ticketId) != null;
        }
        NsdRelayDiscovery discovery = host.getDiscovery();
        if (discovery != null && discovery.hasRelay()) {
            return discovery.bumpRemoteTicket(ticketId);
        }
        return false;
    }

    @JavascriptInterface
    public void setLocalEightySix(int locationId, int itemId, boolean eightySixed) {
        LocalKdsRelayServer relay = host.getLocalRelay();
        if (relay != null) {
            relay.setLocalEightySix(locationId, itemId, eightySixed);
        }
    }

    @JavascriptInterface
    public String getRelayStatusJson() {
        try {
            JSONObject obj = new JSONObject();
            LocalKdsRelayServer relay = host.getLocalRelay();
            if (relay != null && relay.isAlive()) {
                obj.put("active", true);
                obj.put("host", LocalKdsRelayServer.getLanIpv4());
                obj.put("port", relay.getListeningPort());
                obj.put("connectedPeers", 0);
                return obj.toString();
            }
            NsdRelayDiscovery discovery = host.getDiscovery();
            if (discovery != null && discovery.hasRelay()) {
                obj.put("active", true);
                obj.put("host", discovery.getRelayHost());
                obj.put("port", discovery.getRelayPort());
                obj.put("connectedPeers", 1);
                return obj.toString();
            }
            obj.put("active", false);
            return obj.toString();
        } catch (Exception e) {
            return "{\"active\":false}";
        }
    }

    @JavascriptInterface
    public boolean printReceipt(String payloadJson) {
        try {
            byte[] bytes = EscPosPrinter.buildReceipt(new JSONObject(payloadJson));
            return EscPosPrinter.sendTcp(host.getPrinterHost(), host.getPrinterPort(), bytes);
        } catch (Exception e) {
            return false;
        }
    }

    @JavascriptInterface
    public boolean printKitchenSlip(String payloadJson) {
        try {
            byte[] bytes = EscPosPrinter.buildKitchenSlip(new JSONObject(payloadJson));
            return EscPosPrinter.sendTcp(host.getPrinterHost(), host.getPrinterPort(), bytes);
        } catch (Exception e) {
            return false;
        }
    }

    @JavascriptInterface
    public boolean openCashDrawer() {
        return EscPosPrinter.sendTcp(host.getPrinterHost(), host.getPrinterPort(), EscPosPrinter.buildCashDrawerKick());
    }

    public static final String JS_BRIDGE_SHIM =
        "(function(){" +
        "if(window.DigipalPosBridge||!window.__DigipalAndroidNative)return;" +
        "const n=window.__DigipalAndroidNative;" +
        "const listeners=new Set();" +
        "window.__digipalEmitKdsEvent=function(ev){listeners.forEach(function(cb){try{cb(ev);}catch(e){}});};" +
        "window.DigipalPosBridge={" +
        "  platform:'android'," +
        "  role:n.getRole()," +
        "  version:n.getVersion()," +
        "  readStore:function(k){return Promise.resolve(n.readStore(String(k)));}," +
        "  writeStore:function(k,v){n.writeStore(String(k),String(v));return Promise.resolve();}," +
        "  pushKdsTicket:function(t){return Promise.resolve(Boolean(n.pushKdsTicket(JSON.stringify(t))));}," +
        "  listKdsTickets:function(loc){try{return Promise.resolve(JSON.parse(n.listKdsTickets(loc?Number(loc):0)||'[]'));}catch(e){return Promise.resolve([]);}}," +
        "  bumpKdsTicket:function(id){return Promise.resolve(Boolean(n.bumpKdsTicket(String(id))));}," +
        "  getRelayStatus:function(){try{return Promise.resolve(JSON.parse(n.getRelayStatusJson()));}catch(e){return Promise.resolve({active:false});}}," +
        "  setLocalEightySix:function(loc,item,val){n.setLocalEightySix(Number(loc),Number(item),Boolean(val));return Promise.resolve();}," +
        "  onKdsEvent:function(cb){if(typeof cb==='function')listeners.add(cb);return function(){listeners.delete(cb);};}," +
        "  printReceipt:function(p){return Promise.resolve(Boolean(n.printReceipt(JSON.stringify(p))));}," +
        "  printKitchenSlip:function(p){return Promise.resolve(Boolean(n.printKitchenSlip(JSON.stringify(p))));}," +
        "  openCashDrawer:function(){return Promise.resolve(Boolean(n.openCashDrawer()));}" +
        "};" +
        "})();";
}
