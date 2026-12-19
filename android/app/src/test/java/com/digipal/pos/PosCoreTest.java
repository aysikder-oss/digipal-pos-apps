package com.digipal.pos;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.*;

public class PosCoreTest {
    @Test
    public void diskOfflineStorePersistsAtomically() throws Exception {
        File dir = Files.createTempDirectory("digipal-android-store-").toFile();
        try {
            DiskOfflineStore s1 = new DiskOfflineStore(dir);
            assertNull(s1.read("missing-key"));
            assertTrue(s1.write("pos-queue-7", "[{\"clientSyncId\":\"ord-1\"}]"));

            DiskOfflineStore s2 = new DiskOfflineStore(dir);
            assertEquals("[{\"clientSyncId\":\"ord-1\"}]", s2.read("pos-queue-7"));
        } finally {
            for (File f : dir.listFiles() != null ? dir.listFiles() : new File[0]) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
            //noinspection ResultOfMethodCallIgnored
            dir.delete();
        }
    }

    @Test
    public void offlineShellCachePersistsHtmlAndApiResponsesAcrossRestarts() throws Exception {
        File dir = Files.createTempDirectory("digipal-android-shell-").toFile();
        try {
            OfflineShellCache c1 = new OfflineShellCache(dir);
            assertTrue(OfflineShellCache.isCacheablePath("/restaurant/pos"));
            assertTrue(OfflineShellCache.isCacheablePath("/customer"));
            assertTrue(OfflineShellCache.isCacheablePath("/assets/index-abc123.js"));
            assertTrue(OfflineShellCache.isCacheablePath("/api/restaurant/context"));
            assertFalse(OfflineShellCache.isCacheablePath("/api/health"));
            assertFalse(OfflineShellCache.isCacheablePath("/api/restaurant/locations/1/kds/stream"));
            assertFalse(OfflineShellCache.isCacheablePath("/ws"));
            assertEquals("digipalsignage.com", OfflineShellCache.normalizeHost("www.DigipalSignage.com"));
            assertEquals("digipalsignage.com", OfflineShellCache.normalizeHost("digipalsignage.com"));

            c1.put("https://digipalsignage.com/restaurant/pos", "<html>POS</html>".getBytes(StandardCharsets.UTF_8), "text/html", "utf-8");

            OfflineShellCache c2 = new OfflineShellCache(dir);
            OfflineShellCache.CachedEntry entry = c2.get("https://digipalsignage.com/restaurant/pos");
            assertNotNull(entry);
            assertEquals("text/html", entry.mimeType);
            assertEquals("<html>POS</html>", new String(entry.body, StandardCharsets.UTF_8));
        } finally {
            for (File f : dir.listFiles() != null ? dir.listFiles() : new File[0]) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
            //noinspection ResultOfMethodCallIgnored
            dir.delete();
        }
    }

    @Test
    public void escPosBuildsReceiptKitchenSlipAndDrawerKick() throws Exception {
        JSONObject receipt = new JSONObject()
            .put("restaurantName", "Digipal Bistro")
            .put("orderNumber", 88)
            .put("items", new JSONArray().put(new JSONObject().put("name", "Coffee").put("qty", 2).put("lineTotalCents", 800)))
            .put("subtotalCents", 800)
            .put("taxCents", 104)
            .put("totalCents", 904)
            .put("paymentLabel", "PAID (CASH)");
        byte[] bytes = EscPosPrinter.buildReceipt(receipt);
        String text = new String(bytes, StandardCharsets.UTF_8);
        assertTrue(text.contains("Digipal Bistro"));
        assertTrue(text.contains("$9.04"));

        JSONObject slip = new JSONObject()
            .put("orderNumber", 88)
            .put("tableCode", "T3")
            .put("items", new JSONArray().put(new JSONObject().put("name", "Coffee").put("qty", 2).put("notes", "Extra hot")));
        String slipText = new String(EscPosPrinter.buildKitchenSlip(slip), StandardCharsets.UTF_8);
        assertTrue(slipText.contains("KITCHEN TICKET"));
        assertTrue(slipText.contains("Extra hot"));

        byte[] kick = EscPosPrinter.buildCashDrawerKick();
        assertArrayEquals(new byte[]{0x1B, 0x70, 0x00, 0x19, (byte) 0xFA, 0x1B, 0x70, 0x01, 0x19, (byte) 0xFA}, kick);
    }
}
