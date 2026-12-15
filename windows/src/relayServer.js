"use strict";

const http = require("node:http");
const os = require("node:os");
const { WebSocketServer } = require("ws");

function getLanIpv4() {
  const nets = os.networkInterfaces();
  for (const name of Object.keys(nets)) {
    for (const iface of nets[name] || []) {
      if (iface.family === "IPv4" && !iface.internal) return iface.address;
    }
  }
  return "127.0.0.1";
}

function renderFallbackKdsHtml() {
  return `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1" />
  <title>Digipal Local Wi-Fi KDS</title>
  <style>
    body{font-family:system-ui,-apple-system,sans-serif;margin:0;background:#0f172a;color:#f8fafc}
    header{display:flex;justify-content:space-between;align-items:center;padding:14px 20px;background:#1e293b;border-bottom:2px solid #f59e0b}
    .badge{background:#f59e0b;color:#111827;font-weight:700;padding:4px 10px;border-radius:999px;font-size:12px}
    #grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(270px,1fr));gap:14px;padding:18px}
    .card{background:#1e293b;border:2px solid #f59e0b;border-radius:12px;padding:14px;display:flex;flex-direction:column;justify-content:space-between;gap:12px}
    .top{display:flex;justify-content:space-between;align-items:center;font-weight:700;font-size:18px}
    ul{list-style:none;padding:0;margin:8px 0 0;border-top:1px solid #334155;padding-top:8px}
    li{margin:6px 0;font-size:15px}
    .mod{padding-left:14px;font-size:13px;color:#cbd5e1}
    .note{padding-left:14px;font-size:13px;color:#fbbf24;font-weight:700}
    button{width:100%;padding:10px;border:none;border-radius:8px;background:#10b981;color:#fff;font-weight:700;font-size:15px;cursor:pointer}
    button:hover{background:#059669}
    .empty{grid-column:1/-1;text-align:center;color:#94a3b8;padding:48px 16px}
  </style>
</head>
<body>
  <header>
    <div><strong>Digipal Kitchen Display</strong> <span class="badge">Local Wi-Fi Offline Mode</span></div>
    <div id="status" style="font-size:13px;color:#cbd5e1">Connecting…</div>
  </header>
  <main id="grid"></main>
  <script>
    const grid = document.getElementById("grid");
    const statusEl = document.getElementById("status");
    let tickets = [];
    function esc(s){return String(s||"").replace(/[&<>"']/g,c=>({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"}[c]))}
    function render(){
      const active = tickets.filter(t => t.status === "active");
      if(!active.length){ grid.innerHTML = '<div class="empty">Connected over local Wi-Fi. Waiting for kitchen tickets…</div>'; return; }
      grid.innerHTML = active.map(t => {
        const items = (t.items||[]).map(it => {
          const mods = (it.modifiers||[]).map(m => '<div class="mod">+ ' + esc(m.name) + '</div>').join("");
          const note = it.notes ? '<div class="note">** ' + esc(it.notes) + ' **</div>' : "";
          return '<li><strong>' + esc(it.qty) + 'x ' + esc(it.name) + '</strong>' + mods + note + '</li>';
        }).join("");
        return '<div class="card"><div><div class="top"><span>#' + esc(t.orderNumber) + '</span><span>' + esc(t.tableCode ? 'Table ' + t.tableCode : t.orderType) + '</span></div><ul>' + items + '</ul></div><button onclick="bump(\\'' + esc(t.id) + '\\')">Bump / Ready</button></div>';
      }).join("");
    }
    async function load(){
      const r = await fetch("/api/tickets");
      tickets = await r.json();
      render();
    }
    async function bump(id){
      await fetch("/api/tickets/" + encodeURIComponent(id) + "/bump", { method: "POST" });
      await load();
    }
    function connectWs(){
      const proto = location.protocol === "https:" ? "wss:" : "ws:";
      const ws = new WebSocket(proto + "//" + location.host);
      ws.onopen = () => { statusEl.textContent = "Live on Local Wi-Fi"; load(); };
      ws.onmessage = () => load();
      ws.onclose = () => { statusEl.textContent = "Reconnecting…"; setTimeout(connectWs, 2000); };
    }
    connectWs();
  </script>
</body>
</html>`;
}

/**
 * Lightweight local Wi-Fi HTTP + WebSocket KDS Relay embedded inside
 * the Windows POS Register app. Persists tickets via DiskOfflineStore
 * and optionally advertises `_digipal-pos._tcp` over mDNS.
 */
class LocalWifiKdsRelay {
  constructor({ store, port = 4123, enableMdns = true, onEvent = null }) {
    this.store = store;
    this.port = port;
    this.enableMdns = enableMdns;
    this.onEvent = onEvent;
    this.server = null;
    this.wss = null;
    this.bonjour = null;
    this.mdnsService = null;
    this.tickets = this.store.readJson("local-kds-tickets", []) || [];
    this.eightySix = this.store.readJson("local-kds-86", {}) || {};
  }

  _persist() {
    this.store.writeJson("local-kds-tickets", this.tickets.slice(-200));
    this.store.writeJson("local-kds-86", this.eightySix);
  }

  _broadcast(event) {
    const payload = JSON.stringify(event);
    if (this.wss) {
      for (const client of this.wss.clients) {
        if (client.readyState === 1) client.send(payload);
      }
    }
    if (typeof this.onEvent === "function") this.onEvent(event);
  }

  pushTicket(ticket) {
    const normalized = {
      ...ticket,
      id: String(ticket.id || `kds-${Date.now()}`),
      status: ticket.status || "active",
      createdAt: ticket.createdAt || new Date().toISOString(),
    };
    this.tickets = [...this.tickets.filter((t) => t.id !== normalized.id), normalized];
    this._persist();
    this._broadcast({ type: "ticket_created", ticket: normalized });
    return normalized;
  }

  listTickets(locationId = null) {
    if (locationId == null) return this.tickets;
    return this.tickets.filter((t) => Number(t.locationId) === Number(locationId));
  }

  bumpTicket(ticketId) {
    const idx = this.tickets.findIndex((t) => t.id === String(ticketId));
    if (idx === -1) return null;
    const updated = { ...this.tickets[idx], status: "bumped", bumpedAt: new Date().toISOString() };
    this.tickets[idx] = updated;
    this._persist();
    this._broadcast({ type: "ticket_bumped", ticketId: updated.id, ticket: updated });
    return updated;
  }

  setLocalEightySix(locationId, itemId, eightySixed) {
    const key = `${locationId}:${itemId}`;
    this.eightySix[key] = Boolean(eightySixed);
    this._persist();
    this._broadcast({ type: "eighty_six_changed", itemId: Number(itemId), eightySixed: Boolean(eightySixed) });
  }

  getStatus() {
    const addr = this.server ? this.server.address() : null;
    return {
      active: Boolean(this.server && this.server.listening),
      host: getLanIpv4(),
      port: addr && typeof addr === "object" ? addr.port : this.port,
      connectedPeers: this.wss ? this.wss.clients.size : 0,
    };
  }

  _readJsonBody(req) {
    return new Promise((resolve) => {
      let body = "";
      req.on("data", (chunk) => { body += chunk; if (body.length > 512_000) req.destroy(); });
      req.on("end", () => {
        try { resolve(body ? JSON.parse(body) : {}); } catch { resolve({}); }
      });
    });
  }

  async start() {
    if (this.server && this.server.listening) return this.getStatus();
    this.server = http.createServer(async (req, res) => {
      res.setHeader("Access-Control-Allow-Origin", "*");
      res.setHeader("Access-Control-Allow-Methods", "GET,POST,OPTIONS");
      res.setHeader("Access-Control-Allow-Headers", "Content-Type");
      if (req.method === "OPTIONS") { res.writeHead(204); return res.end(); }

      const parsedUrl = new URL(req.url || "/", "http://127.0.0.1");
      if (req.method === "GET" && parsedUrl.pathname === "/health") {
        res.writeHead(200, { "Content-Type": "application/json" });
        return res.end(JSON.stringify({ ok: true, ...this.getStatus() }));
      }
      if (req.method === "GET" && (parsedUrl.pathname === "/" || parsedUrl.pathname === "/kds")) {
        res.writeHead(200, { "Content-Type": "text/html; charset=utf-8" });
        return res.end(renderFallbackKdsHtml());
      }
      if (req.method === "GET" && parsedUrl.pathname === "/api/tickets") {
        const locParam = parsedUrl.searchParams.get("locationId");
        const list = this.listTickets(locParam ? Number(locParam) : null);
        res.writeHead(200, { "Content-Type": "application/json" });
        return res.end(JSON.stringify(list));
      }
      if (req.method === "POST" && parsedUrl.pathname === "/api/tickets") {
        const data = await this._readJsonBody(req);
        const created = this.pushTicket(data);
        res.writeHead(201, { "Content-Type": "application/json" });
        return res.end(JSON.stringify(created));
      }
      const bumpMatch = parsedUrl.pathname.match(/^\/api\/tickets\/([^/]+)\/bump$/);
      if (req.method === "POST" && bumpMatch) {
        const updated = this.bumpTicket(decodeURIComponent(bumpMatch[1]));
        if (!updated) { res.writeHead(404); return res.end(JSON.stringify({ error: "Not found" })); }
        res.writeHead(200, { "Content-Type": "application/json" });
        return res.end(JSON.stringify(updated));
      }
      if (req.method === "POST" && parsedUrl.pathname === "/api/eighty-six") {
        const data = await this._readJsonBody(req);
        this.setLocalEightySix(data.locationId, data.itemId, data.eightySixed);
        res.writeHead(200, { "Content-Type": "application/json" });
        return res.end(JSON.stringify({ ok: true }));
      }
      res.writeHead(404, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ error: "Not found" }));
    });

    this.wss = new WebSocketServer({ server: this.server });
    this.wss.on("connection", () => {
      this._broadcast({ type: "relay_status", connectedPeers: this.wss.clients.size });
    });

    await new Promise((resolve, reject) => {
      this.server.once("error", reject);
      this.server.listen(this.port, "0.0.0.0", resolve);
    });

    if (this.enableMdns) {
      try {
        const { Bonjour } = require("bonjour-service");
        this.bonjour = new Bonjour();
        this.mdnsService = this.bonjour.publish({
          name: `Digipal POS Relay (${os.hostname()})`,
          type: "digipal-pos",
          port: this.getStatus().port,
          txt: { version: "1.0.0" },
        });
      } catch {
        // mDNS advertisement optional if LAN multicast is restricted
      }
    }

    return this.getStatus();
  }

  async stop() {
    try { if (this.mdnsService) this.mdnsService.stop(); } catch {}
    try { if (this.bonjour) this.bonjour.destroy(); } catch {}
    if (this.wss) {
      for (const c of this.wss.clients) c.terminate();
      await new Promise((r) => this.wss.close(r));
      this.wss = null;
    }
    if (this.server) {
      await new Promise((r) => this.server.close(r));
      this.server = null;
    }
  }
}

module.exports = { LocalWifiKdsRelay, getLanIpv4 };
