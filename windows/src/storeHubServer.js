"use strict";

    const http = require("node:http");
    const os = require("node:os");

    const DEFAULT_STORE_HUB_PORT = 4850;

    function getLanIpv4() {
    const ifaces = os.networkInterfaces();
    for (const list of Object.values(ifaces)) {
      for (const addr of list || []) {
        if (addr.family === "IPv4" && !addr.internal) return addr.address;
      }
    }
    return "127.0.0.1";
    }

    function setCorsHeaders(res) {
    res.setHeader("Access-Control-Allow-Origin", "*");
    res.setHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
    res.setHeader("Access-Control-Allow-Headers", "Content-Type, X-Store-Hub-Pin");
    }

    function sendJson(res, status, obj) {
    setCorsHeaders(res);
    res.writeHead(status, { "Content-Type": "application/json; charset=utf-8" });
    res.end(JSON.stringify(obj));
    }

    function readJsonBody(req, maxBytes = 4 * 1024 * 1024) {
    return new Promise((resolve, reject) => {
      const chunks = [];
      let total = 0;
      req.on("data", (c) => {
        total += c.length;
        if (total > maxBytes) {
          reject(new Error("Payload too large"));
          req.destroy();
          return;
        }
        chunks.push(c);
      });
      req.on("end", () => {
        try {
          const raw = Buffer.concat(chunks).toString("utf8");
          resolve(raw ? JSON.parse(raw) : {});
        } catch (err) {
          reject(err);
        }
      });
      req.on("error", reject);
    });
    }

    class LocalStoreHubServer {
    constructor({ locationId, pairingPin, port = DEFAULT_STORE_HUB_PORT, onEvent } = {}) {
      this.locationId = Number(locationId) || 0;
      this.pairingPin = String(pairingPin || "");
      this.port = Number(port) || DEFAULT_STORE_HUB_PORT;
      this.onEvent = typeof onEvent === "function" ? onEvent : () => {};
      this.server = null;
      this.active = false;
      this.hubSeq = 0;
      this.seenSyncIds = new Set();
      this.peers = new Map();
      this.snapshots = new Map();
    }

    getHubUrl() {
      const boundPort = this.server && this.server.address() ? this.server.address().port : this.port;
      return `http://${getLanIpv4()}:${boundPort}`;
    }

    getStatus() {
      return {
        active: this.active,
        role: this.active ? "hub" : "standalone",
        locationId: this.locationId || null,
        hubUrl: this.active ? this.getHubUrl() : null,
        pairingPin: this.active ? this.pairingPin : null,
        connectedPeers: Array.from(this.peers.values()),
        pendingCloudOps: 0,
        reachable: this.active,
        nativeHostSupported: true,
        hubSeq: this.hubSeq,
      };
    }

    publishSnapshot(locationId, key, valueJson) {
      if (Number(locationId) !== this.locationId || !key) return;
      try {
        this.snapshots.set(String(key), JSON.parse(String(valueJson)));
        this.hubSeq += 1;
      } catch {
        // ignore invalid JSON
      }
    }

    _verifyAuth(pin, locationId) {
      if (!pin || String(pin) !== this.pairingPin) {
        return { ok: false, status: 401, message: "Invalid Store Hub pairing PIN" };
      }
      if (Number(locationId) !== this.locationId) {
        return { ok: false, status: 403, message: "Location mismatch" };
      }
      return { ok: true };
    }

    _touchPeer({ deviceId, deviceName, role, ip }) {
      if (!deviceId) return;
      const prev = this.peers.get(deviceId);
      const next = {
        deviceId: String(deviceId),
        deviceName: String(deviceName || "POS Peer"),
        role: role === "kds" || role === "handheld" ? role : "pos",
        lastSeenAt: new Date().toISOString(),
        ip: ip || null,
      };
      this.peers.set(deviceId, next);
      if (!prev || prev.deviceName !== next.deviceName || prev.role !== next.role) {
        this.onEvent({
          type: "peer_changed",
          locationId: this.locationId,
          connectedPeers: Array.from(this.peers.values()),
        });
      }
    }

    async _handleRequest(req, res) {
      if (req.method === "OPTIONS") {
        setCorsHeaders(res);
        res.writeHead(204);
        res.end();
        return;
      }

      const urlObj = new URL(req.url || "/", "http://127.0.0.1");
      const pathname = urlObj.pathname;
      const headerPin = req.headers["x-store-hub-pin"];
      const remoteIp = req.socket ? req.socket.remoteAddress : null;

      if (req.method === "GET" && pathname === "/api/store-hub/status") {
        const auth = this._verifyAuth(headerPin, urlObj.searchParams.get("locationId"));
        if (!auth.ok) return sendJson(res, auth.status, { message: auth.message });
        const deviceId = urlObj.searchParams.get("deviceId");
        if (deviceId) {
          this._touchPeer({
            deviceId,
            deviceName: urlObj.searchParams.get("deviceName") || "POS Peer",
            role: urlObj.searchParams.get("role") || "pos",
            ip: remoteIp,
          });
        }
        return sendJson(res, 200, this.getStatus());
      }

      if (req.method === "GET" && pathname === "/api/store-hub/snapshot") {
        const auth = this._verifyAuth(headerPin, urlObj.searchParams.get("locationId"));
        if (!auth.ok) return sendJson(res, auth.status, { message: auth.message });
        const keysParam = urlObj.searchParams.get("keys");
        const keys = keysParam ? keysParam.split(",").filter(Boolean) : null;
        const snapshots = {};
        if (keys && keys.length > 0) {
          for (const k of keys) {
            if (this.snapshots.has(k)) snapshots[k] = this.snapshots.get(k);
          }
        } else {
          for (const [k, v] of this.snapshots.entries()) snapshots[k] = v;
        }
        return sendJson(res, 200, {
          locationId: this.locationId,
          hubSeq: this.hubSeq,
          updatedAt: new Date().toISOString(),
          snapshots,
        });
      }

      if (req.method === "POST" && pathname === "/api/store-hub/relay") {
        let body;
        try {
          body = await readJsonBody(req);
        } catch {
          return sendJson(res, 400, { message: "Invalid JSON body" });
        }
        const pin = headerPin || body.pairingPin;
        const auth = this._verifyAuth(pin, body.locationId);
        if (!auth.ok) return sendJson(res, auth.status, { message: auth.message });

        if (!body.sourceDeviceId || !Array.isArray(body.operations)) {
          return sendJson(res, 400, { message: "Invalid relay payload" });
        }

        this._touchPeer({
          deviceId: body.sourceDeviceId,
          deviceName: body.sourceDeviceName,
          role: body.sourceRole,
          ip: remoteIp,
        });

        const accepted = [];
        const deduplicated = [];
        for (const op of body.operations) {
          if (!op || typeof op.clientSyncId !== "string" || !op.clientSyncId) continue;
          if (this.seenSyncIds.has(op.clientSyncId)) {
            deduplicated.push(op.clientSyncId);
            continue;
          }
          this.seenSyncIds.add(op.clientSyncId);
          accepted.push(op.clientSyncId);
          this.hubSeq += 1;
          this.onEvent({
            type: "op_relayed",
            locationId: this.locationId,
            sourceDeviceId: String(body.sourceDeviceId),
            operation: op,
          });
        }

        return sendJson(res, 200, {
          accepted,
          deduplicated,
          rejected: [],
          hubSeq: this.hubSeq,
        });
      }

      return sendJson(res, 404, { message: "Not found" });
    }

    start() {
      return new Promise((resolve, reject) => {
        if (this.server) return resolve(this.getStatus());
        this.server = http.createServer((req, res) => {
          void this._handleRequest(req, res);
        });
        this.server.on("error", reject);
        this.server.listen(this.port, "0.0.0.0", () => {
          this.active = true;
          const st = this.getStatus();
          this.onEvent({ type: "hub_status", active: true, hubUrl: st.hubUrl });
          resolve(st);
        });
      });
    }

    stop() {
      return new Promise((resolve) => {
        if (!this.server) {
          this.active = false;
          return resolve(true);
        }
        const srv = this.server;
        this.server = null;
        this.active = false;
        srv.close(() => {
          this.onEvent({ type: "hub_status", active: false, hubUrl: null });
          resolve(true);
        });
      });
    }
    }

    module.exports = { LocalStoreHubServer, DEFAULT_STORE_HUB_PORT };
    