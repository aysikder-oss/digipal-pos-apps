package com.digipal.pos;

    import org.json.JSONArray;
    import org.json.JSONObject;
    import org.junit.Test;

    import java.io.ByteArrayOutputStream;
    import java.io.InputStream;
    import java.io.OutputStream;
    import java.net.HttpURLConnection;
    import java.net.URL;
    import java.nio.charset.StandardCharsets;
    import java.util.ArrayList;
    import java.util.List;

    import static org.junit.Assert.*;

    public class StoreHubTest {
      private static String readAll(InputStream in) throws Exception {
          if (in == null) return "";
          try (InputStream s = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
              byte[] buf = new byte[4096];
              int n;
              while ((n = s.read(buf)) >= 0) if (n > 0) out.write(buf, 0, n);
              return out.toString(StandardCharsets.UTF_8.name());
          }
      }

      @Test
      public void storeHubEnforcesPinAndLocationAndDeduplicatesRelays() throws Exception {
          List<JSONObject> events = new ArrayList<>();
          LocalStoreHubServer hub = new LocalStoreHubServer(42, "654321", 0, events::add);
          hub.start();
          String base = "http://127.0.0.1:" + hub.getListeningPort();
          try {
              HttpURLConnection badPin = (HttpURLConnection) new URL(base + "/api/store-hub/status?locationId=42").openConnection();
              badPin.setRequestProperty("X-Store-Hub-Pin", "000000");
              assertEquals(401, badPin.getResponseCode());

              HttpURLConnection badLoc = (HttpURLConnection) new URL(base + "/api/store-hub/status?locationId=99").openConnection();
              badLoc.setRequestProperty("X-Store-Hub-Pin", "654321");
              assertEquals(403, badLoc.getResponseCode());

              HttpURLConnection ok = (HttpURLConnection) new URL(base + "/api/store-hub/status?locationId=42&deviceId=tab-1&deviceName=Patio").openConnection();
              ok.setRequestProperty("X-Store-Hub-Pin", "654321");
              assertEquals(200, ok.getResponseCode());
              JSONObject st = new JSONObject(readAll(ok.getInputStream()));
              assertEquals(1, st.getJSONArray("connectedPeers").length());

              JSONObject payload = new JSONObject();
              payload.put("locationId", 42);
              payload.put("pairingPin", "654321");
              payload.put("sourceDeviceId", "tab-1");
              JSONArray ops = new JSONArray();
              JSONObject op = new JSONObject();
              op.put("kind", "table_status");
              op.put("clientSyncId", "sync-and-1");
              ops.put(op);
              payload.put("operations", ops);

              HttpURLConnection r1 = (HttpURLConnection) new URL(base + "/api/store-hub/relay").openConnection();
              r1.setRequestMethod("POST");
              r1.setDoOutput(true);
              r1.setRequestProperty("Content-Type", "application/json");
              r1.setRequestProperty("X-Store-Hub-Pin", "654321");
              try (OutputStream os = r1.getOutputStream()) { os.write(payload.toString().getBytes(StandardCharsets.UTF_8)); }
              assertEquals(200, r1.getResponseCode());
              JSONObject j1 = new JSONObject(readAll(r1.getInputStream()));
              assertEquals(1, j1.getJSONArray("accepted").length());
              assertEquals(0, j1.getJSONArray("deduplicated").length());

              HttpURLConnection r2 = (HttpURLConnection) new URL(base + "/api/store-hub/relay").openConnection();
              r2.setRequestMethod("POST");
              r2.setDoOutput(true);
              r2.setRequestProperty("Content-Type", "application/json");
              r2.setRequestProperty("X-Store-Hub-Pin", "654321");
              try (OutputStream os = r2.getOutputStream()) { os.write(payload.toString().getBytes(StandardCharsets.UTF_8)); }
              assertEquals(200, r2.getResponseCode());
              JSONObject j2 = new JSONObject(readAll(r2.getInputStream()));
              assertEquals(0, j2.getJSONArray("accepted").length());
              assertEquals(1, j2.getJSONArray("deduplicated").length());

              hub.publishSnapshot(42, "floor:42", "{\"tables\":[]}");
              HttpURLConnection snap = (HttpURLConnection) new URL(base + "/api/store-hub/snapshot?locationId=42").openConnection();
              snap.setRequestProperty("X-Store-Hub-Pin", "654321");
              assertEquals(200, snap.getResponseCode());
              JSONObject snapJson = new JSONObject(readAll(snap.getInputStream()));
              assertTrue(snapJson.getJSONObject("snapshots").has("floor:42"));
          } finally {
              hub.stop();
          }
      }
    }
    