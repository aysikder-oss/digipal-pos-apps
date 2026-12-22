"use strict";

const path = require("node:path");
const { app, BrowserWindow, ipcMain, Menu, net, session } = require("electron");
const WebSocket = require("ws");
const { DiskOfflineStore } = require("./store");
const { OfflineShellCache, SPA_SHELL_KEY } = require("./shellCache");
const { LocalWifiKdsRelay } = require("./relayServer");
const { LocalStoreHubServer, DEFAULT_STORE_HUB_PORT } = require("./storeHubServer");
const {
  buildEscPosReceipt,
  buildEscPosKitchenSlip,
  buildCashDrawerKick,
  sendTcpEscPos,
  sendWindowsRawEscPos,
} = require("./escposPrinter");

const DEFAULT_SERVER_URL = "https://digipalsignage.com";
const DEFAULT_RELAY_PORT = 4123;

let mainWindow = null;
let store = null;
let shellCache = null;
let relay = null;
let storeHub = null;
let discoveredRelay = null;
let kdsWs = null;
let kdsBonjour = null;

function getConfig() {
  return (
    store.readJson("app-config", null) || {
      configured: false,
      role: "pos",
      serverUrl: DEFAULT_SERVER_URL,
      relayPort: DEFAULT_RELAY_PORT,
      printerHost: "",
      printerPort: 9100,
      usbPrinterName: "",
    }
  );
}

function getConfiguredHost() {
  try {
    const u = new URL(getConfig().serverUrl || DEFAULT_SERVER_URL);
    return OfflineShellCache.normalizeHost(u.host);
  } catch {
    return "digipalsignage.com";
  }
}

    function getCustomerStartUrl(cfg) {
    const base = String((cfg && cfg.serverUrl) || DEFAULT_SERVER_URL).replace(/\/$/, "");
    return `${base}/customer`;
    }

    function isBlockedMarketingUrl(urlStr) {
    try {
      const u = new URL(urlStr);
      if (OfflineShellCache.normalizeHost(u.host) !== getConfiguredHost()) return false;
      const p = u.pathname || "/";
      if (p === "/" || p === "") return true;
      return p === "/pricing" || p === "/features" || p === "/contact"
        || p === "/demo" || p.startsWith("/blog") || p.startsWith("/industries");
    } catch {
      return false;
    }
    }

let offlineFastPathUntilMs = 0;

/**
 * Intercepts HTTPS GET requests to the Digipal cloud host so the HTML shell,
 * Vite JS/CSS/font bundles, and read-only bootstrap/menu GET APIs are saved
 * permanently on disk and served automatically when Windows boots offline.
 */
function installOfflineShellProtocol() {
  session.defaultSession.protocol.handle("https", async (request) => {
    const urlObj = new URL(request.url);
    const isTargetHost = OfflineShellCache.normalizeHost(urlObj.host) === getConfiguredHost();
    if (request.method !== "GET" || !isTargetHost || !OfflineShellCache.isCacheablePath(urlObj.pathname)) {
      return net.fetch(request, { bypassCustomProtocolHandlers: true });
    }

    const isSpaHtml =
      request.mode === "navigate" &&
      !urlObj.pathname.startsWith("/api/") &&
      !urlObj.pathname.startsWith("/assets/");

    const serveFromCache = () => {
      let cached = shellCache.get(request.url);
      if (!cached && isSpaHtml) cached = shellCache.get(SPA_SHELL_KEY);
      if (cached) {
        return new Response(cached.body, {
          status: 200,
          headers: { "Content-Type": cached.contentType, "X-Digipal-Offline-Cache": "HIT" },
        });
      }
      if (urlObj.pathname.startsWith("/api/")) {
        return new Response(JSON.stringify({ error: "Offline" }), {
          status: 503,
          headers: { "Content-Type": "application/json; charset=utf-8" },
        });
      }
      return new Response("Offline — connect to internet once to cache Digipal POS.", {
        status: 503,
        headers: { "Content-Type": "text/plain; charset=utf-8" },
      });
    };

    if (OfflineShellCache.isImmutableAsset(urlObj.pathname)) {
      const cached = shellCache.get(request.url);
      if (cached) {
        return new Response(cached.body, {
          status: 200,
          headers: { "Content-Type": cached.contentType, "X-Digipal-Offline-Cache": "HIT" },
        });
      }
    }

    if (Date.now() < offlineFastPathUntilMs) {
      return serveFromCache();
    }

    try {
      const liveRes = await net.fetch(request, {
        bypassCustomProtocolHandlers: true,
        signal: typeof AbortSignal !== "undefined" && AbortSignal.timeout ? AbortSignal.timeout(4000) : undefined,
      });
      offlineFastPathUntilMs = 0;
      const contentType = liveRes.headers.get("content-type") || "application/octet-stream";
      if (liveRes.status === 200) {
        const buf = Buffer.from(await liveRes.arrayBuffer());
        if (buf.length > 0) {
          shellCache.put(request.url, buf, contentType);
          if (isSpaHtml && contentType.includes("text/html")) {
            shellCache.put(SPA_SHELL_KEY, buf, contentType);
          }
        }
        const headers = new Headers(liveRes.headers);
        headers.delete("content-encoding");
        headers.delete("content-length");
        return new Response(buf, { status: liveRes.status, statusText: liveRes.statusText, headers });
      }
      return liveRes;
    } catch {
      offlineFastPathUntilMs = Date.now() + 10_000;
      return serveFromCache();
    }
  });
}

async function silentPrintHtml(html, deviceName) {
  const win = new BrowserWindow({ show: false, webPreferences: { sandbox: true } });
  try {
    await win.loadURL(`data:text/html;charset=utf-8,${encodeURIComponent(html)}`);
    return await new Promise((resolve) => {
      win.webContents.print(
        { silent: true, printBackground: false, deviceName: deviceName || undefined },
        (success) => resolve(Boolean(success)),
      );
    });
  } catch {
    return false;
  } finally {
    if (!win.isDestroyed()) win.close();
  }
}

function sendKdsEventToRenderer(event) {
  if (mainWindow && !mainWindow.isDestroyed()) {
    mainWindow.webContents.send("digipal:kds-event", event);
  }
}

function sendStoreHubEventToRenderer(event) {
  if (mainWindow && !mainWindow.isDestroyed()) {
    mainWindow.webContents.send("digipal:store-hub-event", event);
  }
}

async function startPosRelay(cfg) {
  if (storeHub) await storeHub.stop();
  if (relay) await relay.stop();
  relay = new LocalWifiKdsRelay({
    store,
    port: Number(cfg.relayPort || DEFAULT_RELAY_PORT),
    enableMdns: true,
    onEvent: (ev) => sendKdsEventToRenderer(ev),
  });
  await relay.start();
}

function startKdsDiscovery() {
  stopKdsDiscovery();
  try {
    const { Bonjour } = require("bonjour-service");
    kdsBonjour = new Bonjour();
    const browser = kdsBonjour.find({ type: "digipal-pos" }, (service) => {
      const host = (service.addresses || []).find((a) => /^\d+\.\d+\.\d+\.\d+$/.test(a)) || service.host;
      if (!host) return;
      discoveredRelay = { host, port: service.port || DEFAULT_RELAY_PORT };
      connectKdsRelayWs();
    });
    browser.start();
  } catch {
    // mDNS optional
  }
}

function connectKdsRelayWs() {
  if (!discoveredRelay) return;
  if (kdsWs) { try { kdsWs.close(); } catch {} kdsWs = null; }
  const wsUrl = `ws://${discoveredRelay.host}:${discoveredRelay.port}`;
  try {
    kdsWs = new WebSocket(wsUrl);
    kdsWs.on("message", (raw) => {
      try { sendKdsEventToRenderer(JSON.parse(String(raw))); } catch {}
    });
    kdsWs.on("close", () => {
      setTimeout(() => { if (discoveredRelay) connectKdsRelayWs(); }, 3000);
    });
    kdsWs.on("error", () => {});
  } catch {}
}

function stopKdsDiscovery() {
  if (kdsWs) { try { kdsWs.close(); } catch {} kdsWs = null; }
  if (kdsBonjour) { try { kdsBonjour.destroy(); } catch {} kdsBonjour = null; }
  discoveredRelay = null;
}

async function loadRolePage(cfg) {
  process.env.DIGIPAL_POS_ROLE = cfg.role === "kds" ? "kds" : "pos";
  process.env.DIGIPAL_POS_VERSION = app.getVersion();

  if (cfg.role === "kds") {
    if (relay) { await relay.stop(); relay = null; }
    startKdsDiscovery();
  } else {
    stopKdsDiscovery();
    await startPosRelay(cfg);
  }

  const targetUrl = getCustomerStartUrl(cfg);
    try {
      await mainWindow.loadURL(targetUrl);
    } catch {
      if (cfg.role === "kds" && discoveredRelay) {
        await mainWindow.loadURL(`http://${discoveredRelay.host}:${discoveredRelay.port}/kds`);
      }
    }
}

function registerIpc() {
  ipcMain.handle("digipal:get-config", () => ({
    ...getConfig(),
    relayStatus: relay ? relay.getStatus() : { active: false },
  }));

  ipcMain.handle("digipal:save-config", async (_e, nextCfg) => {
    const merged = { ...getConfig(), ...nextCfg, configured: true };
    store.writeJson("app-config", merged);
    await loadRolePage(merged);
    return merged;
  });

  ipcMain.handle("digipal:store-read", (_e, key) => store.read(key));
  ipcMain.handle("digipal:store-write", (_e, key, value) => { store.write(key, value); });

  ipcMain.handle("digipal:kds-push", async (_e, ticket) => {
    if (relay) { relay.pushTicket(ticket); return true; }
    return false;
  });

  ipcMain.handle("digipal:kds-list", async (_e, locationId) => {
    if (relay) return relay.listTickets(locationId);
    if (discoveredRelay) {
      try {
        const url = `http://${discoveredRelay.host}:${discoveredRelay.port}/api/tickets${locationId ? `?locationId=${encodeURIComponent(locationId)}` : ""}`;
        const res = await fetch(url);
        if (res.ok) return await res.json();
      } catch {}
    }
    return [];
  });

  ipcMain.handle("digipal:kds-bump", async (_e, ticketId) => {
    if (relay) return Boolean(relay.bumpTicket(ticketId));
    if (discoveredRelay) {
      try {
        const res = await fetch(`http://${discoveredRelay.host}:${discoveredRelay.port}/api/tickets/${encodeURIComponent(ticketId)}/bump`, { method: "POST" });
        return res.ok;
      } catch {}
    }
    return false;
  });

  ipcMain.handle("digipal:kds-status", () => {
    if (relay) return relay.getStatus();
    return {
      active: Boolean(discoveredRelay),
      host: discoveredRelay ? discoveredRelay.host : null,
      port: discoveredRelay ? discoveredRelay.port : null,
      connectedPeers: discoveredRelay ? 1 : 0,
    };
  });

  ipcMain.handle("digipal:kds-86", (_e, { locationId, itemId, eightySixed }) => {
    if (relay) relay.setLocalEightySix(locationId, itemId, eightySixed);
  });

  ipcMain.handle("digipal:print-receipt", async (_e, payload) => {
    const cfg = getConfig();
    if (cfg.printerHost) {
      const buf = buildEscPosReceipt(payload);
      return sendTcpEscPos(cfg.printerHost, cfg.printerPort || 9100, buf);
    }
    if (cfg.usbPrinterName) {
      const rawOk = await sendWindowsRawEscPos(cfg.usbPrinterName, buildEscPosReceipt(payload));
      if (rawOk) return true;
      const rows = (payload.items || []).map((it) => `<div>${it.qty}x ${it.name} — ${(it.lineTotalCents / 100).toFixed(2)}</div>`).join("");
      return silentPrintHtml(`<body style="font-family:monospace;width:280px"><h3>${payload.restaurantName || "Receipt"}</h3><div>Order #${payload.orderNumber}</div><hr/>${rows}<hr/><strong>Total: ${((payload.totalCents || 0) / 100).toFixed(2)}</strong></body>`, cfg.usbPrinterName);
    }
    return false;
  });

  ipcMain.handle("digipal:print-kitchen", async (_e, payload) => {
    const cfg = getConfig();
    if (cfg.printerHost) {
      const buf = buildEscPosKitchenSlip(payload);
      return sendTcpEscPos(cfg.printerHost, cfg.printerPort || 9100, buf);
    }
    if (cfg.usbPrinterName) {
      const rawOk = await sendWindowsRawEscPos(cfg.usbPrinterName, buildEscPosKitchenSlip(payload));
      if (rawOk) return true;
      const rows = (payload.items || []).map((it) => `<div><strong>${it.qty}x ${it.name}</strong>${it.notes ? ` (${it.notes})` : ""}</div>`).join("");
      return silentPrintHtml(`<body style="font-family:monospace;width:280px"><h3>KITCHEN #${payload.orderNumber}</h3><hr/>${rows}</body>`, cfg.usbPrinterName);
    }
    return false;
  });

  ipcMain.handle("digipal:store-hub-start", async (_e, opts) => {
      const locationId = Number(opts && opts.locationId) || 0;
      const pairingPin = String((opts && opts.pairingPin) || "");
      const port = Number((opts && opts.port) || DEFAULT_STORE_HUB_PORT);
      if (storeHub) {
        await storeHub.stop();
        storeHub = null;
      }
      storeHub = new LocalStoreHubServer({
        locationId,
        pairingPin,
        port,
        onEvent: (ev) => sendStoreHubEventToRenderer(ev),
      });
      return await storeHub.start();
    });

    ipcMain.handle("digipal:store-hub-stop", async () => {
      if (!storeHub) return true;
      const s = storeHub;
      storeHub = null;
      return await s.stop();
    });

    ipcMain.handle("digipal:store-hub-status", () => {
      if (storeHub) return storeHub.getStatus();
      return {
        active: false,
        role: "standalone",
        locationId: null,
        hubUrl: null,
        pairingPin: null,
        connectedPeers: [],
        pendingCloudOps: 0,
        reachable: false,
        nativeHostSupported: true,
        hubSeq: 0,
      };
    });

    ipcMain.handle("digipal:store-hub-publish-snapshot", (_e, { locationId, key, valueJson }) => {
      if (storeHub) storeHub.publishSnapshot(locationId, key, valueJson);
    });

  ipcMain.handle("digipal:open-drawer", async () => {
    const cfg = getConfig();
    if (cfg.printerHost) {
      return sendTcpEscPos(cfg.printerHost, cfg.printerPort || 9100, buildCashDrawerKick());
    }
    if (cfg.usbPrinterName) {
      return sendWindowsRawEscPos(cfg.usbPrinterName, buildCashDrawerKick());
    }
    return false;
  });

  ipcMain.handle("digipal:list-printers", async () => {
    if (!mainWindow || mainWindow.isDestroyed()) return [];
    try {
      const list = await mainWindow.webContents.getPrintersAsync();
      return (list || []).map((p) => ({
        name: p.name,
        displayName: p.displayName || p.name,
        description: p.description || "",
        isDefault: Boolean(p.isDefault),
        status: Number(p.status || 0),
      }));
    } catch {
      return [];
    }
  });

  ipcMain.handle("digipal:get-printer-config", () => {
    const cfg = getConfig();
    return {
      usbPrinterName: cfg.usbPrinterName || "",
      printerHost: cfg.printerHost || "",
      printerPort: Number(cfg.printerPort) || 9100,
    };
  });

  ipcMain.handle("digipal:set-printer-config", (_e, next) => {
    const current = getConfig();
    const updated = {
      ...current,
      usbPrinterName: next && typeof next.usbPrinterName === "string" ? next.usbPrinterName.trim() : (current.usbPrinterName || ""),
      printerHost: next && typeof next.printerHost === "string" ? next.printerHost.trim() : (current.printerHost || ""),
      printerPort: next && next.printerPort ? Number(next.printerPort) : (Number(current.printerPort) || 9100),
    };
    store.writeJson("app-config", updated);
    return {
      usbPrinterName: updated.usbPrinterName,
      printerHost: updated.printerHost,
      printerPort: updated.printerPort,
    };
  });

  ipcMain.handle("digipal:test-print", async () => {
    const cfg = getConfig();
    const testPayload = {
      restaurantName: "Digipal POS",
      locationName: "Printer Test",
      orderNumber: 0,
      createdAt: new Date().toISOString(),
      items: [{ name: "USB / Thermal Printer OK", qty: 1, lineTotalCents: 0 }],
      subtotalCents: 0,
      serviceChargeCents: 0,
      taxCents: 0,
      tipCents: 0,
      totalCents: 0,
      paymentLabel: "TEST",
    };
    if (cfg.printerHost) {
      return sendTcpEscPos(cfg.printerHost, cfg.printerPort || 9100, buildEscPosReceipt(testPayload));
    }
    if (cfg.usbPrinterName) {
      const rawOk = await sendWindowsRawEscPos(cfg.usbPrinterName, buildEscPosReceipt(testPayload));
      if (rawOk) return true;
      return silentPrintHtml(
        '<body style="font-family:monospace;width:280px"><h3>Digipal POS</h3><div>Printer Test OK</div><hr/><div>Printer: ' + cfg.usbPrinterName + '</div><div>' + new Date().toLocaleString() + '</div></body>',
        cfg.usbPrinterName
      );
    }
    return false;
  });
}

function buildAppMenu() {
    const menu = Menu.buildFromTemplate([
      {
        label: "Digipal POS",
        submenu: [
          { role: "reload" },
          { type: "separator" },
          { role: "quit" },
        ],
      },
    ]);
    Menu.setApplicationMenu(menu);
    }

app.whenReady().then(async () => {
  store = new DiskOfflineStore(path.join(app.getPath("userData"), "offline-store"));
  shellCache = new OfflineShellCache(path.join(app.getPath("userData"), "offline-shell-cache"));
  installOfflineShellProtocol();

  const cfg = getConfig();
  process.env.DIGIPAL_POS_ROLE = cfg.role === "kds" ? "kds" : "pos";
  process.env.DIGIPAL_POS_VERSION = app.getVersion();

  registerIpc();
  buildAppMenu();

  mainWindow = new BrowserWindow({
    width: 1366,
    height: 820,
    title: "Digipal POS",
    webPreferences: {
      preload: path.join(__dirname, "preload.js"),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: false,
    },
  });

  mainWindow.webContents.on("will-navigate", (event, url) => {
      if (isBlockedMarketingUrl(url)) {
        event.preventDefault();
        void mainWindow.loadURL(getCustomerStartUrl(getConfig()));
      }
    });
    mainWindow.webContents.on("did-navigate-in-page", (_event, url) => {
      if (isBlockedMarketingUrl(url)) {
        void mainWindow.loadURL(getCustomerStartUrl(getConfig()));
      }
    });

    await loadRolePage(cfg);
});

app.on("window-all-closed", async () => {
  stopKdsDiscovery();
  if (relay) await relay.stop();
  app.quit();
});
