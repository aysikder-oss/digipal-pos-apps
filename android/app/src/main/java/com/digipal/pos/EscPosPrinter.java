package com.digipal.pos;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Pure-Java ESC/POS binary encoder and LAN TCP (port 9100) thermal printer sender.
 */
public class EscPosPrinter {
    private static final int LINE_WIDTH = 42;
    private static final byte ESC = 0x1B;
    private static final byte GS = 0x1D;

    private static String fmtCents(long cents) {
        return String.format(Locale.US, "$%.2f", cents / 100.0);
    }

    private static String padLine(String left, String right) {
        return padLine(left, right, LINE_WIDTH);
    }

    private static String padLine(String left, String right, int width) {
        String l = left == null ? "" : left;
        String r = right == null ? "" : right;
        int maxLeft = Math.max(1, width - r.length() - 1);
        if (l.length() > maxLeft) l = l.substring(0, maxLeft);
        int spaces = Math.max(1, width - l.length() - r.length());
        StringBuilder sb = new StringBuilder(width + 1);
        sb.append(l);
        for (int i = 0; i < spaces; i++) sb.append(' ');
        sb.append(r).append('\n');
        return sb.toString();
    }

    private static String repeat(char c, int count) {
        StringBuilder sb = new StringBuilder(count);
        for (int i = 0; i < count; i++) sb.append(c);
        return sb.toString();
    }

    public static byte[] buildReceipt(JSONObject payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            JSONObject cfg = payload.optJSONObject("receiptConfig");
            int width = (cfg != null && "58mm".equals(cfg.optString("paperWidth", "80mm"))) ? 32 : LINE_WIDTH;
            String bizName = (cfg != null && !cfg.optString("businessName", "").isEmpty()) ? cfg.optString("businessName") : payload.optString("restaurantName", "Digipal POS");
            out.write(new byte[]{ESC, 0x40});       // Init
            out.write(new byte[]{ESC, 0x61, 0x01}); // Center
            out.write(new byte[]{ESC, 0x45, 0x01}); // Bold ON
            out.write((bizName + "\n").getBytes(StandardCharsets.UTF_8));
            out.write(new byte[]{ESC, 0x45, 0x00}); // Bold OFF
            if (cfg != null) {
                if (!cfg.optString("tagline", "").isEmpty()) out.write((cfg.optString("tagline") + "\n").getBytes(StandardCharsets.UTF_8));
                if (!cfg.optString("address", "").isEmpty()) out.write((cfg.optString("address") + "\n").getBytes(StandardCharsets.UTF_8));
                if (!cfg.optString("phone", "").isEmpty()) out.write((cfg.optString("phone") + "\n").getBytes(StandardCharsets.UTF_8));
                if (!cfg.optString("taxIdLabel", "").isEmpty()) out.write((cfg.optString("taxIdLabel") + "\n").getBytes(StandardCharsets.UTF_8));
                if (!cfg.optString("headerNote", "").isEmpty()) out.write((cfg.optString("headerNote") + "\n").getBytes(StandardCharsets.UTF_8));
            } else {
                String loc = payload.optString("locationName", "");
                if (!loc.isEmpty()) out.write((loc + "\n").getBytes(StandardCharsets.UTF_8));
            }
            if (cfg == null || cfg.optBoolean("showOrderNumber", true)) {
                String table = payload.optString("tableCode", "");
                boolean showTable = cfg == null || cfg.optBoolean("showTableOrChannel", true);
                String meta = "Order #" + payload.optInt("orderNumber", 0) + (showTable && !table.isEmpty() ? "  Table " + table : "");
                out.write((meta + "\n").getBytes(StandardCharsets.UTF_8));
            }
            out.write((repeat('-', width) + "\n").getBytes(StandardCharsets.UTF_8));

            out.write(new byte[]{ESC, 0x61, 0x00}); // Left
            JSONArray items = payload.optJSONArray("items");
            boolean showMods = cfg == null || cfg.optBoolean("showItemModifiers", true);
            if (items != null) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject it = items.optJSONObject(i);
                    if (it == null) continue;
                    String label = it.optInt("qty", 1) + "x " + it.optString("name", "Item");
                    out.write(padLine(label, fmtCents(it.optLong("lineTotalCents", 0)), width).getBytes(StandardCharsets.UTF_8));
                    if (showMods) {
                        JSONArray mods = it.optJSONArray("modifiers");
                        if (mods != null) {
                            for (int m = 0; m < mods.length(); m++) {
                                out.write(("   + " + mods.optString(m) + "\n").getBytes(StandardCharsets.UTF_8));
                            }
                        }
                    }
                }
            }
            out.write((repeat('-', width) + "\n").getBytes(StandardCharsets.UTF_8));
            if (cfg == null || cfg.optBoolean("showTaxBreakdown", true)) {
                out.write(padLine("Subtotal", fmtCents(payload.optLong("subtotalCents", 0)), width).getBytes(StandardCharsets.UTF_8));
                long svc = payload.optLong("serviceChargeCents", 0);
                if (svc > 0) out.write(padLine("Service", fmtCents(svc), width).getBytes(StandardCharsets.UTF_8));
                out.write(padLine("Tax", fmtCents(payload.optLong("taxCents", 0)), width).getBytes(StandardCharsets.UTF_8));
                long tip = payload.optLong("tipCents", 0);
                if (tip > 0) out.write(padLine("Tip", fmtCents(tip), width).getBytes(StandardCharsets.UTF_8));
            }
            out.write(new byte[]{ESC, 0x45, 0x01});
            out.write(padLine("TOTAL", fmtCents(payload.optLong("totalCents", 0)), width).getBytes(StandardCharsets.UTF_8));
            out.write(new byte[]{ESC, 0x45, 0x00});
            if (cfg == null || cfg.optBoolean("showPaymentDetails", true)) {
                if (payload.has("tenderedCents") && !payload.isNull("tenderedCents")) {
                    out.write(padLine("Tendered", fmtCents(payload.optLong("tenderedCents", 0)), width).getBytes(StandardCharsets.UTF_8));
                }
                long chg = payload.optLong("changeDueCents", 0);
                if (chg > 0) out.write(padLine("Change Due", fmtCents(chg), width).getBytes(StandardCharsets.UTF_8));
                out.write(padLine("Status", payload.optString("paymentLabel", "PAID"), width).getBytes(StandardCharsets.UTF_8));
            }
            if (cfg != null && cfg.optBoolean("showTipLine", false)) {
                out.write((repeat('-', width) + "\n").getBytes(StandardCharsets.UTF_8));
                out.write(padLine("Tip:", "___________", width).getBytes(StandardCharsets.UTF_8));
                out.write(padLine("Total:", "___________", width).getBytes(StandardCharsets.UTF_8));
                out.write("\nSignature: _____________________\n".getBytes(StandardCharsets.UTF_8));
            }
            if (cfg != null && !cfg.optString("footerNote", "").isEmpty()) {
                out.write((repeat('-', width) + "\n").getBytes(StandardCharsets.UTF_8));
                out.write(new byte[]{ESC, 0x61, 0x01});
                out.write((cfg.optString("footerNote") + "\n").getBytes(StandardCharsets.UTF_8));
                out.write(new byte[]{ESC, 0x61, 0x00});
            }
            out.write("\n\n\n".getBytes(StandardCharsets.UTF_8));
            if (cfg == null || cfg.optBoolean("autoCut", true)) {
                out.write(new byte[]{GS, 0x56, 0x41, 0x03}); // Partial cut
            }
        } catch (Exception ignored) {
        }
        return out.toByteArray();
    }

    public static byte[] buildKitchenSlip(JSONObject payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            out.write(new byte[]{ESC, 0x40});
            out.write(new byte[]{ESC, 0x61, 0x01});
            out.write(new byte[]{ESC, 0x45, 0x01});
            out.write("KITCHEN TICKET (OFFLINE)\n".getBytes(StandardCharsets.UTF_8));
            String table = payload.optString("tableCode", "");
            out.write(("Order #" + payload.optInt("orderNumber", 0) + (table.isEmpty() ? "" : "  Table " + table) + "\n").getBytes(StandardCharsets.UTF_8));
            out.write(new byte[]{ESC, 0x45, 0x00});
            out.write((repeat('=', LINE_WIDTH) + "\n").getBytes(StandardCharsets.UTF_8));
            out.write(new byte[]{ESC, 0x61, 0x00});
            JSONArray items = payload.optJSONArray("items");
            if (items != null) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject it = items.optJSONObject(i);
                    if (it == null) continue;
                    out.write(new byte[]{ESC, 0x45, 0x01});
                    out.write((it.optInt("qty", 1) + "x " + it.optString("name", "Item") + "\n").getBytes(StandardCharsets.UTF_8));
                    out.write(new byte[]{ESC, 0x45, 0x00});
                    String notes = it.optString("notes", "");
                    if (!notes.isEmpty()) {
                        out.write(("   ** " + notes + " **\n").getBytes(StandardCharsets.UTF_8));
                    }
                }
            }
            out.write((repeat('=', LINE_WIDTH) + "\n\n\n").getBytes(StandardCharsets.UTF_8));
            out.write(new byte[]{GS, 0x56, 0x41, 0x03});
        } catch (Exception ignored) {
        }
        return out.toByteArray();
    }

    public static byte[] buildCashDrawerKick() {
        return new byte[]{ESC, 0x70, 0x00, 0x19, (byte) 0xFA, ESC, 0x70, 0x01, 0x19, (byte) 0xFA};
    }

    public static boolean sendTcp(String host, int port, byte[] data) {
        if (host == null || host.trim().isEmpty()) return false;
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host.trim(), port > 0 ? port : 9100), 4000);
            OutputStream os = socket.getOutputStream();
            os.write(data);
            os.flush();
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
