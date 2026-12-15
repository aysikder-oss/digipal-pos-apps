package com.digipal.pos;

    import org.json.JSONArray;
    import org.json.JSONObject;

    import java.net.Inet4Address;
    import java.net.InetAddress;
    import java.net.NetworkInterface;
    import java.text.SimpleDateFormat;
    import java.util.Date;
    import java.util.Enumeration;
    import java.util.HashMap;
    import java.util.Locale;
    import java.util.Map;
    import java.util.Set;
    import java.util.TimeZone;
    import java.util.concurrent.ConcurrentHashMap;
    import java.util.concurrent.atomic.AtomicInteger;

    import fi.iki.elonen.NanoHTTPD;

    /**
    * Stage 2 Local Wi-Fi POS Store Hub HTTP Server for Android.
    * Mirrors the shared Digipal Store Hub LAN protocol so peer tablets and handhelds
    * can pair with a 6-digit PIN, relay offline operations, and pull snapshots over Wi-Fi.
    */
    public class LocalStoreHubServer extends NanoHTTPD {
      public static final int DEFAULT_PORT = 4850;

      public interface EventListener {
          void onStoreHubEvent(JSONObject event);
      }

      private final int locationId;
      private final String pairingPin;
      private final EventListener listener;
      private final AtomicInteger hubSeq = new AtomicInteger(0);
      private final Set<String> seenSyncIds = ConcurrentHashMap.newKeySet();
      private final ConcurrentHashMap<String, JSONObject> peers = new ConcurrentHashMap<>();
      private final ConcurrentHashMap<String, Object> snapshots = new ConcurrentHashMap<>();

      public LocalStoreHubServer(int locationId, String pairingPin, int port, EventListener listener) {
          super(port);
          this.locationId = locationId;
          this.pairingPin = pairingPin != null ? pairingPin : "";
          this.listener = listener;
      }

      private static String nowIsoUtc() {
          SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
          sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
          return sdf.format(new Date());
      }

      public static String getLanIpv4() {
          try {
              Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
              while (ifaces != null && ifaces.hasMoreElements()) {
                  NetworkInterface iface = ifaces.nextElement();
                  if (iface.isLoopback() || !iface.isUp()) continue;
                  Enumeration<InetAddress> addrs = iface.getInetAddresses();
                  while (addrs.hasMoreElements()) {
                      InetAddress addr = addrs.nextElement();
                      if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                          return addr.getHostAddress();
                      }
                  }
              }
          } catch (Exception ignored) {
          }
          return "127.0.0.1";
      }

      public String getHubUrl() {
          int port = getListeningPort() > 0 ? getListeningPort() : DEFAULT_PORT;
          return "http://" + getLanIpv4() + ":" + port;
      }

      public void publishSnapshot(int locId, String key, String valueJson) {
          if (locId != this.locationId || key == null || key.isEmpty() || valueJson == null) return;
          try {
              String trimmed = valueJson.trim();
              Object parsed = trimmed.startsWith("[") ? new JSONArray(trimmed)
                  : trimmed.startsWith("{") ? new JSONObject(trimmed) : trimmed;
              snapshots.put(key, parsed);
              hubSeq.incrementAndGet();
          } catch (Exception ignored) {
          }
      }

      public JSONObject getStatusJson() {
          JSONObject obj = new JSONObject();
          try {
              boolean alive = isAlive();
              obj.put("active", alive);
              obj.put("role", alive ? "hub" : "standalone");
              obj.put("locationId", locationId);
              obj.put("hubUrl", alive ? getHubUrl() : JSONObject.NULL);
              obj.put("pairingPin", alive ? pairingPin : JSONObject.NULL);
              JSONArray peerArr = new JSONArray();
              for (JSONObject p : peers.values()) peerArr.put(p);
              obj.put("connectedPeers", peerArr);
              obj.put("pendingCloudOps", 0);
              obj.put("reachable", alive);
              obj.put("nativeHostSupported", true);
              obj.put("hubSeq", hubSeq.get());
          } catch (Exception ignored) {
          }
          return obj;
      }

      private void emit(JSONObject ev) {
          if (listener != null) {
              try { listener.onStoreHubEvent(ev); } catch (Exception ignored) {}
          }
      }

      private void touchPeer(String deviceId, String deviceName, String role, String ip) {
          if (deviceId == null || deviceId.isEmpty()) return;
          String safeRole = ("kds".equals(role) || "handheld".equals(role)) ? role : "pos";
          String safeName = (deviceName != null && !deviceName.isEmpty()) ? deviceName : "POS Peer";
          boolean isNew = !peers.containsKey(deviceId);
          try {
              JSONObject peer = new JSONObject();
              peer.put("deviceId", deviceId);
              peer.put("deviceName", safeName);
              peer.put("role", safeRole);
              peer.put("lastSeenAt", nowIsoUtc());
              peer.put("ip", ip != null ? ip : JSONObject.NULL);
              peers.put(deviceId, peer);
              if (isNew) {
                  JSONObject ev = new JSONObject();
                  ev.put("type", "peer_changed");
                  ev.put("locationId", locationId);
                  JSONArray arr = new JSONArray();
                  for (JSONObject p : peers.values()) arr.put(p);
                  ev.put("connectedPeers", arr);
                  emit(ev);
              }
          } catch (Exception ignored) {
          }
      }

      private static String errorJson(String msg) {
        try { return new JSONObject().put("message", msg).toString(); } catch (Exception e) { return "{}"; }
    }

    private Response jsonResponse(Response.IStatus status, String body) {
          Response res = newFixedLengthResponse(status, "application/json; charset=utf-8", body);
          res.addHeader("Access-Control-Allow-Origin", "*");
          res.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
          res.addHeader("Access-Control-Allow-Headers", "Content-Type, X-Store-Hub-Pin");
          return res;
      }

      private Response verifyAuth(String pin, int reqLocId) {
          if (pin == null || !pin.equals(pairingPin)) {
              return jsonResponse(Response.Status.UNAUTHORIZED, errorJson("Invalid Store Hub pairing PIN"));
          }
          if (reqLocId != locationId) {
              return jsonResponse(Response.Status.FORBIDDEN, errorJson("Location mismatch"));
          }
          return null;
      }

      @Override
      public Response serve(IHTTPSession session) {
          Method method = session.getMethod();
          if (Method.OPTIONS.equals(method)) {
              return jsonResponse(Response.Status.NO_CONTENT, "");
          }

          String uri = session.getUri();
          Map<String, String> headers = session.getHeaders();
          String headerPin = headers != null ? headers.get("x-store-hub-pin") : null;
          String remoteIp = session.getRemoteIpAddress();
          Map<String, String> params = session.getParms();

          if (Method.GET.equals(method) && "/api/store-hub/status".equals(uri)) {
              int reqLoc = parseIntSafe(params.get("locationId"), -1);
              Response err = verifyAuth(headerPin, reqLoc);
              if (err != null) return err;
              String deviceId = params.get("deviceId");
              if (deviceId != null && !deviceId.isEmpty()) {
                  touchPeer(deviceId, params.get("deviceName"), params.get("role"), remoteIp);
              }
              return jsonResponse(Response.Status.OK, getStatusJson().toString());
          }

          if (Method.GET.equals(method) && "/api/store-hub/snapshot".equals(uri)) {
              int reqLoc = parseIntSafe(params.get("locationId"), -1);
              Response err = verifyAuth(headerPin, reqLoc);
              if (err != null) return err;
              try {
                  JSONObject out = new JSONObject();
                  out.put("locationId", locationId);
                  out.put("hubSeq", hubSeq.get());
                  out.put("updatedAt", nowIsoUtc());
                  JSONObject snapObj = new JSONObject();
                  String keysParam = params.get("keys");
                  if (keysParam != null && !keysParam.isEmpty()) {
                      for (String k : keysParam.split(",")) {
                          if (snapshots.containsKey(k)) snapObj.put(k, snapshots.get(k));
                      }
                  } else {
                      for (Map.Entry<String, Object> e : snapshots.entrySet()) {
                          snapObj.put(e.getKey(), e.getValue());
                      }
                  }
                  out.put("snapshots", snapObj);
                  return jsonResponse(Response.Status.OK, out.toString());
              } catch (Exception e) {
                  return jsonResponse(Response.Status.INTERNAL_ERROR, errorJson("Snapshot error"));
              }
          }

          if (Method.POST.equals(method) && "/api/store-hub/relay".equals(uri)) {
              try {
                  Map<String, String> files = new HashMap<>();
                  session.parseBody(files);
                  String rawBody = files.get("postData");
                  JSONObject body = new JSONObject(rawBody != null ? rawBody : "{}");
                  String pin = (headerPin != null && !headerPin.isEmpty()) ? headerPin : body.optString("pairingPin", "");
                  int reqLoc = body.optInt("locationId", -1);
                  Response err = verifyAuth(pin, reqLoc);
                  if (err != null) return err;

                  String sourceDeviceId = body.optString("sourceDeviceId", "");
                  JSONArray ops = body.optJSONArray("operations");
                  if (sourceDeviceId.isEmpty() || ops == null) {
                      return jsonResponse(Response.Status.BAD_REQUEST, errorJson("Invalid relay payload"));
                  }

                  touchPeer(sourceDeviceId, body.optString("sourceDeviceName", "POS Peer"), body.optString("sourceRole", "pos"), remoteIp);

                  JSONArray accepted = new JSONArray();
                  JSONArray deduplicated = new JSONArray();
                  for (int i = 0; i < ops.length(); i++) {
                      JSONObject op = ops.optJSONObject(i);
                      if (op == null) continue;
                      String syncId = op.optString("clientSyncId", "");
                      if (syncId.isEmpty()) continue;
                      if (!seenSyncIds.add(syncId)) {
                          deduplicated.put(syncId);
                          continue;
                      }
                      accepted.put(syncId);
                      hubSeq.incrementAndGet();
                      JSONObject ev = new JSONObject();
                      ev.put("type", "op_relayed");
                      ev.put("locationId", locationId);
                      ev.put("sourceDeviceId", sourceDeviceId);
                      ev.put("operation", op);
                      emit(ev);
                  }

                  JSONObject resp = new JSONObject();
                  resp.put("accepted", accepted);
                  resp.put("deduplicated", deduplicated);
                  resp.put("rejected", new JSONArray());
                  resp.put("hubSeq", hubSeq.get());
                  return jsonResponse(Response.Status.OK, resp.toString());
              } catch (Exception e) {
                  return jsonResponse(Response.Status.BAD_REQUEST, errorJson("Invalid JSON body"));
              }
          }

          return jsonResponse(Response.Status.NOT_FOUND, errorJson("Not found"));
      }

      private static int parseIntSafe(String raw, int fallback) {
          if (raw == null) return fallback;
          try { return Integer.parseInt(raw.trim()); } catch (Exception e) { return fallback; }
      }
    }
    