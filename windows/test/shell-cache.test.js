"use strict";

const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const { OfflineShellCache } = require("../src/shellCache");

test("OfflineShellCache persists HTML and API responses across Windows restarts", () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "digipal-win-shell-"));
  try {
    const c1 = new OfflineShellCache(dir);
    assert.equal(OfflineShellCache.isCacheablePath("/restaurant/pos"), true);
    assert.equal(OfflineShellCache.isCacheablePath("/customer"), true);
    assert.equal(OfflineShellCache.isCacheablePath("/assets/app-123.js"), true);
    assert.equal(OfflineShellCache.isCacheablePath("/api/restaurant/context"), true);
    assert.equal(OfflineShellCache.isCacheablePath("/api/health"), false);
    assert.equal(OfflineShellCache.isCacheablePath("/api/restaurant/locations/1/kds/stream"), false);
    assert.equal(OfflineShellCache.isCacheablePath("/ws"), false);
    assert.equal(OfflineShellCache.normalizeHost("www.DigipalSignage.com"), "digipalsignage.com");
    assert.equal(OfflineShellCache.normalizeHost("digipalsignage.com"), "digipalsignage.com");

    c1.put("https://digipalsignage.com/restaurant/pos", Buffer.from("<html>POS</html>"), "text/html; charset=utf-8");

    const c2 = new OfflineShellCache(dir);
    const hit = c2.get("https://digipalsignage.com/restaurant/pos");
    assert.ok(hit);
    assert.equal(hit.contentType, "text/html; charset=utf-8");
    assert.equal(hit.body.toString("utf8"), "<html>POS</html>");
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
