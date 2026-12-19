"use strict";

const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const WebSocket = require("ws");
const { DiskOfflineStore } = require("../src/store");
const { LocalWifiKdsRelay } = require("../src/relayServer");
const {
  buildEscPosReceipt,
  buildEscPosKitchenSlip,
  buildCashDrawerKick,
} = require("../src/escposPrinter");

test("DiskOfflineStore persists JSON atomically across restarts", () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "digipal-pos-store-"));
  try {
    const store1 = new DiskOfflineStore(dir);
    assert.equal(store1.read("missing"), null);
    store1.writeJson("pos-queue-5", [{ clientSyncId: "ord-1", totalCents: 1299 }]);

    const store2 = new DiskOfflineStore(dir);
    const loaded = store2.readJson("pos-queue-5");
    assert.deepEqual(loaded, [{ clientSyncId: "ord-1", totalCents: 1299 }]);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("LocalWifiKdsRelay pushes tickets, broadcasts over WebSocket, bumps, and serves /kds fallback HTML", async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "digipal-pos-relay-"));
  const store = new DiskOfflineStore(dir);
  const relay = new LocalWifiKdsRelay({ store, port: 0, enableMdns: false });
  const status = await relay.start();
  const baseUrl = `http://127.0.0.1:${status.port}`;

  try {
    const ws = new WebSocket(`ws://127.0.0.1:${status.port}`);
    const received = [];
    await new Promise((resolve) => ws.once("open", resolve));
    ws.on("message", (msg) => received.push(JSON.parse(String(msg))));

    const ticket = relay.pushTicket({
      id: "t-101",
      locationId: 5,
      orderNumber: 42,
      orderType: "dine_in",
      tableCode: "T4",
      items: [{ id: 1, name: "Burger", qty: 2 }],
    });
    assert.equal(ticket.status, "active");

    const listRes = await fetch(`${baseUrl}/api/tickets?locationId=5`);
    assert.equal(listRes.status, 200);
    const list = await listRes.json();
    assert.equal(list.length, 1);
    assert.equal(list[0].orderNumber, 42);

    const bumpRes = await fetch(`${baseUrl}/api/tickets/t-101/bump`, { method: "POST" });
    assert.equal(bumpRes.status, 200);
    const bumped = await bumpRes.json();
    assert.equal(bumped.status, "bumped");

    const kdsHtmlRes = await fetch(`${baseUrl}/kds`);
    assert.equal(kdsHtmlRes.status, 200);
    const html = await kdsHtmlRes.text();
    assert.ok(html.includes("Local Wi-Fi Offline Mode"));

    await new Promise((r) => setTimeout(r, 80));
    assert.ok(received.some((e) => e.type === "ticket_created"));
    assert.ok(received.some((e) => e.type === "ticket_bumped"));

    ws.close();
  } finally {
    await relay.stop();
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("ESC/POS encoder builds receipt, kitchen slip, and cash drawer kick bytes", () => {
  const receipt = buildEscPosReceipt({
    restaurantName: "Digipal Cafe",
    orderNumber: 12,
    items: [{ name: "Latte", qty: 2, lineTotalCents: 950 }],
    subtotalCents: 950,
    serviceChargeCents: 0,
    taxCents: 124,
    tipCents: 0,
    totalCents: 1074,
    paymentLabel: "PAID (CASH)",
  });
  assert.ok(Buffer.isBuffer(receipt));
  assert.ok(receipt.toString("utf8").includes("Digipal Cafe"));
  assert.ok(receipt.toString("utf8").includes("$10.74"));

  const slip = buildEscPosKitchenSlip({
    orderNumber: 12,
    orderType: "dine_in",
    tableCode: "A2",
    items: [{ name: "Latte", qty: 2, notes: "Oat milk" }],
  });
  assert.ok(slip.toString("utf8").includes("KITCHEN TICKET"));
  assert.ok(slip.toString("utf8").includes("Oat milk"));

  const kick = buildCashDrawerKick();
  assert.deepEqual([...kick], [0x1b, 0x70, 0x00, 0x19, 0xfa, 0x1b, 0x70, 0x01, 0x19, 0xfa]);
});

test("Windows raw ESC/POS C# helper compiles cleanly on win32", (t) => {
  if (process.platform !== "win32") {
    t.skip("Windows-only test");
    return;
  }
  const { execFileSync } = require("node:child_process");
  const { buildWindowsRawPsScript } = require("../src/escposPrinter");
  const ps = buildWindowsRawPsScript("NON_EXISTENT_TEST_PRINTER", "G3AA");
  // Compile only (do not call SendBytes on a fake printer)
  const compileOnly = ps.split("\r\n").slice(0, -3).join("\r\n") + "\r\n[DigipalRawPrinter].FullName";
  const encoded = Buffer.from(compileOnly, "utf16le").toString("base64");
  const out = execFileSync("powershell.exe", ["-NoProfile", "-NonInteractive", "-EncodedCommand", encoded], { encoding: "utf8" });
  assert.ok(out.includes("DigipalRawPrinter"));
});
