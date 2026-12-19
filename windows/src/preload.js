"use strict";

const { contextBridge, ipcRenderer } = require("electron");

const kdsListeners = new Set();
    const storeHubListeners = new Set();

    ipcRenderer.on("digipal:store-hub-event", (_event, payload) => {
    for (const cb of storeHubListeners) {
      try { cb(payload); } catch {}
    }
    });

ipcRenderer.on("digipal:kds-event", (_event, payload) => {
  for (const cb of kdsListeners) {
    try { cb(payload); } catch {}
  }
});

const role = process.env.DIGIPAL_POS_ROLE === "kds" ? "kds" : "pos";
const version = process.env.DIGIPAL_POS_VERSION || "1.0.0";

// Expose the exact `window.DigipalPosBridge` contract consumed by Digipal cloud POS & KDS
contextBridge.exposeInMainWorld("DigipalPosBridge", {
  platform: "windows",
  role,
  version,

  readStore: (key) => ipcRenderer.invoke("digipal:store-read", key),
  writeStore: (key, value) => ipcRenderer.invoke("digipal:store-write", key, value),

  pushKdsTicket: (ticket) => ipcRenderer.invoke("digipal:kds-push", ticket),
  listKdsTickets: (locationId) => ipcRenderer.invoke("digipal:kds-list", locationId),
  bumpKdsTicket: (ticketId) => ipcRenderer.invoke("digipal:kds-bump", ticketId),
  getRelayStatus: () => ipcRenderer.invoke("digipal:kds-status"),
  setLocalEightySix: (locationId, itemId, eightySixed) =>
    ipcRenderer.invoke("digipal:kds-86", { locationId, itemId, eightySixed }),

  onKdsEvent: (cb) => {
    if (typeof cb !== "function") return () => {};
    kdsListeners.add(cb);
    return () => { kdsListeners.delete(cb); };
  },

  printReceipt: (payload) => ipcRenderer.invoke("digipal:print-receipt", payload),
  printKitchenSlip: (payload) => ipcRenderer.invoke("digipal:print-kitchen", payload),
  openCashDrawer: () => ipcRenderer.invoke("digipal:open-drawer"),
  listPrinters: () => ipcRenderer.invoke("digipal:list-printers"),
  getPrinterConfig: () => ipcRenderer.invoke("digipal:get-printer-config"),
  setPrinterConfig: (cfg) => ipcRenderer.invoke("digipal:set-printer-config", cfg),
  testPrint: () => ipcRenderer.invoke("digipal:test-print"),

    startStoreHub: (opts) => ipcRenderer.invoke("digipal:store-hub-start", opts),
    stopStoreHub: () => ipcRenderer.invoke("digipal:store-hub-stop"),
    getStoreHubStatus: () => ipcRenderer.invoke("digipal:store-hub-status"),
    publishStoreHubSnapshot: (locationId, key, valueJson) =>
      ipcRenderer.invoke("digipal:store-hub-publish-snapshot", { locationId, key, valueJson }),
    onStoreHubEvent: (cb) => {
      if (typeof cb !== "function") return () => {};
      storeHubListeners.add(cb);
      return () => { storeHubListeners.delete(cb); };
    },
    });

// Setup screen helper (used only by local setup.html)
contextBridge.exposeInMainWorld("DigipalSetup", {
  getConfig: () => ipcRenderer.invoke("digipal:get-config"),
  saveConfig: (cfg) => ipcRenderer.invoke("digipal:save-config", cfg),
  listPrinters: () => ipcRenderer.invoke("digipal:list-printers"),
});
