"use strict";

    const test = require("node:test");
    const assert = require("node:assert/strict");
    const { LocalStoreHubServer } = require("../src/storeHubServer");

    test("LocalStoreHubServer enforces PIN/location auth, deduplicates relays, and serves snapshots", async () => {
    const events = [];
    const hub = new LocalStoreHubServer({
      locationId: 42,
      pairingPin: "654321",
      port: 0,
      onEvent: (ev) => events.push(ev),
    });
    const st = await hub.start();
    const base = `http://127.0.0.1:${hub.server.address().port}`;
    try {
      assert.equal(st.active, true);
      assert.equal(st.role, "hub");

      const badPin = await fetch(`${base}/api/store-hub/status?locationId=42`, {
        headers: { "X-Store-Hub-Pin": "000000" },
      });
      assert.equal(badPin.status, 401);

      const badLoc = await fetch(`${base}/api/store-hub/status?locationId=99`, {
        headers: { "X-Store-Hub-Pin": "654321" },
      });
      assert.equal(badLoc.status, 403);

      const okStatus = await fetch(`${base}/api/store-hub/status?locationId=42&deviceId=tab-1&deviceName=Patio+1`, {
        headers: { "X-Store-Hub-Pin": "654321" },
      });
      assert.equal(okStatus.status, 200);
      const statusJson = await okStatus.json();
      assert.equal(statusJson.connectedPeers.length, 1);
      assert.equal(statusJson.connectedPeers[0].deviceName, "Patio 1");

      const op = { kind: "table_status", clientSyncId: "sync-1", createdAt: "2026-12-15T12:00:00.000Z", tableId: 7, status: "seated" };
      const r1 = await fetch(`${base}/api/store-hub/relay`, {
        method: "POST",
        headers: { "Content-Type": "application/json", "X-Store-Hub-Pin": "654321" },
        body: JSON.stringify({ locationId: 42, pairingPin: "654321", sourceDeviceId: "tab-1", operations: [op] }),
      });
      assert.equal(r1.status, 200);
      const j1 = await r1.json();
      assert.deepEqual(j1.accepted, ["sync-1"]);
      assert.deepEqual(j1.deduplicated, []);

      const r2 = await fetch(`${base}/api/store-hub/relay`, {
        method: "POST",
        headers: { "Content-Type": "application/json", "X-Store-Hub-Pin": "654321" },
        body: JSON.stringify({ locationId: 42, pairingPin: "654321", sourceDeviceId: "tab-1", operations: [op] }),
      });
      const j2 = await r2.json();
      assert.deepEqual(j2.accepted, []);
      assert.deepEqual(j2.deduplicated, ["sync-1"]);
      assert.equal(events.filter((e) => e.type === "op_relayed").length, 1);

      hub.publishSnapshot(42, "floor:42", JSON.stringify({ tables: [{ id: 7, status: "seated" }] }));
      const snapRes = await fetch(`${base}/api/store-hub/snapshot?locationId=42`, {
        headers: { "X-Store-Hub-Pin": "654321" },
      });
      assert.equal(snapRes.status, 200);
      const snapJson = await snapRes.json();
      assert.deepEqual(snapJson.snapshots["floor:42"], { tables: [{ id: 7, status: "seated" }] });
    } finally {
      await hub.stop();
    }
    });
    