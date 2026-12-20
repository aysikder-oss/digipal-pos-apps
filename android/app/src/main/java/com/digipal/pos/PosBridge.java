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
          String getUsbPrinterName();
          String listPrintersJson();
          String setPrinterConfigJson(String usbPrinterName, String printerHost, int printerPort);
          boolean sendUsbRaw(byte[] bytes);
          LocalKdsRelayServer getLocalRelay();
          NsdRelayDiscovery getDiscovery();
          String startStoreHub(int locationId, String pairingPin, int port);
          boolean stopStoreHub();
          String getStoreHubStatusJson();
          void publishStoreHubSnapshot(int locationId, String key, String valueJson);
            boolean isTapToPaySupported();
            void startTapToPay(String requestId, String clientSecret, String connectionTokenUrl, String stripeLocationId, boolean simulated);
            boolean cancelTapToPay();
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
          return "1.1.6";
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

      private boolean sendEscPos(byte[] bytes) {
          String ip = host.getPrinterHost();
          if (ip != null && !ip.trim().isEmpty()) {
              if (EscPosPrinter.sendTcp(ip, host.getPrinterPort(), bytes)) return true;
          }
          String usb = host.getUsbPrinterName();
          if (usb != null && !usb.trim().isEmpty()) {
              return host.sendUsbRaw(bytes);
          }
          return false;
      }

      @JavascriptInterface
      public boolean printReceipt(String payloadJson) {
          try {
              byte[] bytes = EscPosPrinter.buildReceipt(new JSONObject(payloadJson));
              return sendEscPos(bytes);
          } catch (Exception e) {
              return false;
          }
      }

      @JavascriptInterface
      public boolean printKitchenSlip(String payloadJson) {
          try {
              byte[] bytes = EscPosPrinter.buildKitchenSlip(new JSONObject(payloadJson));
              return sendEscPos(bytes);
          } catch (Exception e) {
              return false;
          }
      }

      @JavascriptInterface
      public boolean openCashDrawer() {
          return sendEscPos(EscPosPrinter.buildCashDrawerKick());
      }

      @JavascriptInterface
      public String listPrintersJson() {
          return host.listPrintersJson();
      }

      @JavascriptInterface
      public String getPrinterConfigJson() {
          try {
              JSONObject o = new JSONObject();
              o.put("usbPrinterName", host.getUsbPrinterName());
              o.put("printerHost", host.getPrinterHost());
              o.put("printerPort", host.getPrinterPort());
              return o.toString();
          } catch (Exception e) {
              return "{\"usbPrinterName\":\"\",\"printerHost\":\"\",\"printerPort\":9100}";
          }
      }

      @JavascriptInterface
      public String setPrinterConfigJson(String cfgJson) {
          try {
              JSONObject in = new JSONObject(cfgJson);
              String usb = in.has("usbPrinterName") ? in.optString("usbPrinterName", "") : host.getUsbPrinterName();
              String ip = in.has("printerHost") ? in.optString("printerHost", "") : host.getPrinterHost();
              int port = in.has("printerPort") ? in.optInt("printerPort", host.getPrinterPort()) : host.getPrinterPort();
              return host.setPrinterConfigJson(usb, ip, port);
          } catch (Exception e) {
              return getPrinterConfigJson();
          }
      }

      @JavascriptInterface
      public boolean testPrint() {
          try {
              JSONObject p = new JSONObject();
              p.put("restaurantName", "Digipal POS");
              p.put("locationName", "Android Printer Test");
              p.put("orderNumber", 0);
              p.put("subtotalCents", 0);
              p.put("serviceChargeCents", 0);
              p.put("taxCents", 0);
              p.put("tipCents", 0);
              p.put("totalCents", 0);
              p.put("paymentLabel", "TEST OK");
              org.json.JSONArray items = new org.json.JSONArray();
              JSONObject it = new JSONObject();
              it.put("qty", 1);
              it.put("name", "Printer Connected");
              it.put("lineTotalCents", 0);
              items.put(it);
              p.put("items", items);
              return sendEscPos(EscPosPrinter.buildReceipt(p));
          } catch (Exception e) {
              return false;
          }
      }

      @JavascriptInterface
      public String startStoreHub(int locationId, String pairingPin, int port) {
          return host.startStoreHub(locationId, pairingPin, port);
      }

      @JavascriptInterface
      public boolean stopStoreHub() {
          return host.stopStoreHub();
      }

      @JavascriptInterface
      public String getStoreHubStatusJson() {
          return host.getStoreHubStatusJson();
      }

      @JavascriptInterface
      public void publishStoreHubSnapshot(int locationId, String key, String valueJson) {
          host.publishStoreHubSnapshot(locationId, key, valueJson);
      }

      @JavascriptInterface
        public boolean isTapToPaySupported() {
            return host.isTapToPaySupported();
        }

        @JavascriptInterface
        public void startTapToPay(String requestId, String optsJson) {
            try {
                JSONObject o = new JSONObject(optsJson);
                host.startTapToPay(
                    requestId,
                    o.optString("clientSecret", ""),
                    o.optString("connectionTokenUrl", ""),
                    o.optString("stripeLocationId", ""),
                    o.optBoolean("simulated", false)
                );
            } catch (Exception e) {
                // Handled on JS side
            }
        }

        @JavascriptInterface
        public boolean cancelTapToPay() {
            return host.cancelTapToPay();
        }

        public static final String JS_BRIDGE_SHIM =
          "(function(){" +
          "if(window.DigipalPosBridge||!window.__DigipalAndroidNative)return;" +
          "const n=window.__DigipalAndroidNative;" +
          "const listeners=new Set();" +
          "const hubListeners=new Set();" +
          "const ttpPending=new Map();var ttpSeq=0;" +
          "window.__digipalResolveTapToPay=function(id,res){var r=ttpPending.get(id);if(r){ttpPending.delete(id);r(res);}};" +
          "window.__digipalEmitKdsEvent=function(ev){listeners.forEach(function(cb){try{cb(ev);}catch(e){}});};" +
          "window.__digipalEmitStoreHubEvent=function(ev){hubListeners.forEach(function(cb){try{cb(ev);}catch(e){}});};" +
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
          "  openCashDrawer:function(){return Promise.resolve(Boolean(n.openCashDrawer()));}," +
          "  listPrinters:function(){try{return Promise.resolve(JSON.parse(n.listPrintersJson()||'[]'));}catch(e){return Promise.resolve([]);}}," +
          "  getPrinterConfig:function(){try{return Promise.resolve(JSON.parse(n.getPrinterConfigJson()||'{}'));}catch(e){return Promise.resolve({usbPrinterName:'',printerHost:'',printerPort:9100});}}," +
          "  setPrinterConfig:function(c){try{return Promise.resolve(JSON.parse(n.setPrinterConfigJson(JSON.stringify(c||{}))));}catch(e){return Promise.resolve({usbPrinterName:'',printerHost:'',printerPort:9100});}}," +
          "  testPrint:function(){return Promise.resolve(Boolean(n.testPrint()));}," +
          "  startStoreHub:function(opts){try{return Promise.resolve(JSON.parse(n.startStoreHub(Number(opts.locationId||0),String(opts.pairingPin||''),Number(opts.port||4850))));}catch(e){return Promise.resolve({active:false,role:'standalone',locationId:null,hubUrl:null,pairingPin:null,connectedPeers:[],pendingCloudOps:0,reachable:false,nativeHostSupported:true,hubSeq:0});}}," +
          "  stopStoreHub:function(){return Promise.resolve(Boolean(n.stopStoreHub()));}," +
          "  getStoreHubStatus:function(){try{return Promise.resolve(JSON.parse(n.getStoreHubStatusJson()));}catch(e){return Promise.resolve({active:false,role:'standalone',locationId:null,hubUrl:null,pairingPin:null,connectedPeers:[],pendingCloudOps:0,reachable:false,nativeHostSupported:true,hubSeq:0});}}," +
          "  publishStoreHubSnapshot:function(loc,k,v){n.publishStoreHubSnapshot(Number(loc),String(k),String(v));return Promise.resolve();}," +
          "  onStoreHubEvent:function(cb){if(typeof cb==='function')hubListeners.add(cb);return function(){hubListeners.delete(cb);};}," +
          "  isTapToPaySupported:function(){try{return Promise.resolve(Boolean(n.isTapToPaySupported()));}catch(e){return Promise.resolve(false);}}," +
          "  collectTapToPay:function(opts){return new Promise(function(resolve){var id='ttp_'+(++ttpSeq);ttpPending.set(id,resolve);try{n.startTapToPay(id,JSON.stringify(opts||{}));}catch(e){ttpPending.delete(id);resolve({ok:false,error:String(e)});}});}," +
          "  cancelTapToPay:function(){try{return Promise.resolve(Boolean(n.cancelTapToPay()));}catch(e){return Promise.resolve(false);}}" +
          "};" +
          "})();";
    }
    