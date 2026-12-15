"use strict";

const fs = require("node:fs");
const path = require("node:path");

/**
 * Atomic disk-backed key-value store for week-long offline POS resilience.
 * Writes go to a temporary file and are atomically renamed into place so
 * sudden power cuts or Windows restarts never corrupt queued orders,
 * cached offline PIN verifiers, or local daily shift records.
 */
class DiskOfflineStore {
  constructor(baseDir) {
    this.baseDir = baseDir;
    fs.mkdirSync(this.baseDir, { recursive: true });
  }

  _safePath(key) {
    const clean = String(key).replace(/[^a-zA-Z0-9._-]/g, "_").slice(0, 120);
    if (!clean) throw new Error("Invalid store key");
    return path.join(this.baseDir, `${clean}.json`);
  }

  read(key) {
    const filePath = this._safePath(key);
    try {
      return fs.readFileSync(filePath, "utf8");
    } catch (err) {
      if (err && err.code === "ENOENT") return null;
      throw err;
    }
  }

  write(key, value) {
    const filePath = this._safePath(key);
    const tmpPath = `${filePath}.${process.pid}.${Date.now()}.tmp`;
    const serialized = typeof value === "string" ? value : JSON.stringify(value);
    fs.writeFileSync(tmpPath, serialized, "utf8");
    fs.renameSync(tmpPath, filePath);
  }

  readJson(key, fallback = null) {
    const raw = this.read(key);
    if (raw == null) return fallback;
    try {
      return JSON.parse(raw);
    } catch {
      return fallback;
    }
  }

  writeJson(key, obj) {
    this.write(key, JSON.stringify(obj, null, 2));
  }
}

module.exports = { DiskOfflineStore };
