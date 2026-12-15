"use strict";

const crypto = require("node:crypto");
const fs = require("node:fs");
const path = require("node:path");

const SPA_SHELL_KEY = "__spa_html_shell__";

/**
 * Persistent disk-backed HTTP cache for the Digipal POS web shell (HTML, JS, CSS, fonts)
 * and read-only bootstrap/menu GET API responses. Survives Windows PC reboots and
 * week-long internet outages so cold-booting offline never shows a disconnect error.
 */
class OfflineShellCache {
  constructor(cacheDir) {
    this.cacheDir = cacheDir;
    fs.mkdirSync(this.cacheDir, { recursive: true });
  }

  static isCacheablePath(pathname) {
    if (!pathname) return false;
    if (pathname.includes("/stream") || pathname.startsWith("/ws") || pathname === "/api/health") return false;
    if (
      pathname === "/" ||
      pathname.startsWith("/restaurant") ||
      pathname.startsWith("/customer") ||
      pathname.startsWith("/login") ||
      pathname.startsWith("/assets/") ||
      pathname.startsWith("/favicon") ||
      pathname.startsWith("/manifest") ||
      pathname.startsWith("/images/") ||
      pathname.startsWith("/icons/") ||
      pathname.startsWith("/fonts/")
    ) {
      return true;
    }
    if (pathname.startsWith("/api/")) return true;
    return false;
  }

  static normalizeHost(host) {
    if (!host) return "";
    const h = String(host).trim().toLowerCase();
    return h.startsWith("www.") ? h.slice(4) : h;
  }

  static isImmutableAsset(pathname) {
    return Boolean(pathname && pathname.startsWith("/assets/"));
  }

  _hashKey(key) {
    return crypto.createHash("sha256").update(String(key)).digest("hex");
  }

  put(key, bodyBuffer, contentType) {
    if (!key || !bodyBuffer) return;
    const id = this._hashKey(key);
    const bodyPath = path.join(this.cacheDir, `${id}.bin`);
    const metaPath = path.join(this.cacheDir, `${id}.meta.json`);
    const tmpBody = `${bodyPath}.${process.pid}.${Date.now()}.tmp`;
    const tmpMeta = `${metaPath}.${process.pid}.${Date.now()}.tmp`;
    try {
      fs.writeFileSync(tmpBody, bodyBuffer);
      fs.renameSync(tmpBody, bodyPath);
      fs.writeFileSync(tmpMeta, JSON.stringify({ contentType: contentType || "application/octet-stream" }), "utf8");
      fs.renameSync(tmpMeta, metaPath);
    } catch {
      try { fs.rmSync(tmpBody, { force: true }); } catch {}
      try { fs.rmSync(tmpMeta, { force: true }); } catch {}
    }
  }

  get(key) {
    if (!key) return null;
    const id = this._hashKey(key);
    const bodyPath = path.join(this.cacheDir, `${id}.bin`);
    const metaPath = path.join(this.cacheDir, `${id}.meta.json`);
    if (!fs.existsSync(bodyPath) || !fs.existsSync(metaPath)) return null;
    try {
      const meta = JSON.parse(fs.readFileSync(metaPath, "utf8"));
      const body = fs.readFileSync(bodyPath);
      return { body, contentType: meta.contentType || "application/octet-stream" };
    } catch {
      return null;
    }
  }
}

module.exports = { OfflineShellCache, SPA_SHELL_KEY };
