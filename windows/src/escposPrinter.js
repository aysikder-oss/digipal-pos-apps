"use strict";

const net = require("node:net");

const ESC = 0x1b;
const GS = 0x1d;
const LINE_WIDTH = 42;

function formatCents(cents) {
  const value = Number(cents || 0) / 100;
  return `$${value.toFixed(2)}`;
}

function padLine(left, right) {
  const l = String(left || "");
  const r = String(right || "");
  const space = Math.max(1, LINE_WIDTH - l.length - r.length);
  return `${l.slice(0, Math.max(1, LINE_WIDTH - r.length - 1))}${" ".repeat(space)}${r}\n`;
}

function buildEscPosReceipt(payload) {
  const chunks = [];
  chunks.push(Buffer.from([ESC, 0x40])); // Initialize printer
  chunks.push(Buffer.from([ESC, 0x61, 0x01])); // Center align
  chunks.push(Buffer.from([ESC, 0x45, 0x01])); // Bold ON
  chunks.push(Buffer.from(`${payload.restaurantName || "Digipal POS"}\n`, "utf8"));
  chunks.push(Buffer.from([ESC, 0x45, 0x00])); // Bold OFF
  if (payload.locationName) chunks.push(Buffer.from(`${payload.locationName}\n`, "utf8"));
  const headerMeta = `Order #${payload.orderNumber}${payload.tableCode ? `  Table ${payload.tableCode}` : ""}`;
  chunks.push(Buffer.from(`${headerMeta}\n`, "utf8"));
  chunks.push(Buffer.from(`${new Date(payload.createdAt || Date.now()).toLocaleString()}\n`, "utf8"));
  chunks.push(Buffer.from(`${"-".repeat(LINE_WIDTH)}\n`, "utf8"));

  chunks.push(Buffer.from([ESC, 0x61, 0x00])); // Left align
  for (const it of payload.items || []) {
    chunks.push(Buffer.from(padLine(`${it.qty}x ${it.name}`, formatCents(it.lineTotalCents)), "utf8"));
    for (const mod of it.modifiers || []) {
      chunks.push(Buffer.from(`   + ${mod}\n`, "utf8"));
    }
  }

  chunks.push(Buffer.from(`${"-".repeat(LINE_WIDTH)}\n`, "utf8"));
  chunks.push(Buffer.from(padLine("Subtotal", formatCents(payload.subtotalCents)), "utf8"));
  if (payload.serviceChargeCents > 0) {
    chunks.push(Buffer.from(padLine("Service", formatCents(payload.serviceChargeCents)), "utf8"));
  }
  chunks.push(Buffer.from(padLine("Tax", formatCents(payload.taxCents)), "utf8"));
  if (payload.tipCents > 0) {
    chunks.push(Buffer.from(padLine("Tip", formatCents(payload.tipCents)), "utf8"));
  }
  chunks.push(Buffer.from([ESC, 0x45, 0x01]));
  chunks.push(Buffer.from(padLine("TOTAL", formatCents(payload.totalCents)), "utf8"));
  chunks.push(Buffer.from([ESC, 0x45, 0x00]));
  if (payload.tenderedCents != null) {
    chunks.push(Buffer.from(padLine("Tendered", formatCents(payload.tenderedCents)), "utf8"));
  }
  if (payload.changeDueCents != null && payload.changeDueCents > 0) {
    chunks.push(Buffer.from(padLine("Change Due", formatCents(payload.changeDueCents)), "utf8"));
  }
  chunks.push(Buffer.from(padLine("Status", payload.paymentLabel || "PAID"), "utf8"));
  chunks.push(Buffer.from("\n\n\n", "utf8"));
  chunks.push(Buffer.from([GS, 0x56, 0x41, 0x03])); // Partial cut
  return Buffer.concat(chunks);
}

function buildEscPosKitchenSlip(payload) {
  const chunks = [];
  chunks.push(Buffer.from([ESC, 0x40]));
  chunks.push(Buffer.from([ESC, 0x61, 0x01]));
  chunks.push(Buffer.from([ESC, 0x45, 0x01]));
  chunks.push(Buffer.from("KITCHEN TICKET (OFFLINE)\n", "utf8"));
  if (payload.locationName) chunks.push(Buffer.from(`${payload.locationName}\n`, "utf8"));
  chunks.push(Buffer.from(`Order #${payload.orderNumber}${payload.tableCode ? `  Table ${payload.tableCode}` : ""}\n`, "utf8"));
  chunks.push(Buffer.from([ESC, 0x45, 0x00]));
  chunks.push(Buffer.from(`${String(payload.orderType || "order").replace(/_/g, " ")}${payload.guestName ? ` - ${payload.guestName}` : ""}\n`, "utf8"));
  chunks.push(Buffer.from(`${new Date(payload.createdAt || Date.now()).toLocaleTimeString()}\n`, "utf8"));
  chunks.push(Buffer.from(`${"=".repeat(LINE_WIDTH)}\n`, "utf8"));

  chunks.push(Buffer.from([ESC, 0x61, 0x00]));
  for (const it of payload.items || []) {
    chunks.push(Buffer.from([ESC, 0x45, 0x01]));
    const seat = it.seatNumber ? ` [Seat ${it.seatNumber}]` : "";
    chunks.push(Buffer.from(`${it.qty}x ${it.name}${seat}\n`, "utf8"));
    chunks.push(Buffer.from([ESC, 0x45, 0x00]));
    for (const mod of it.modifiers || []) {
      chunks.push(Buffer.from(`   + ${mod}\n`, "utf8"));
    }
    if (it.notes) {
      chunks.push(Buffer.from(`   ** ${it.notes} **\n`, "utf8"));
    }
  }
  chunks.push(Buffer.from(`${"=".repeat(LINE_WIDTH)}\n\n\n`, "utf8"));
  chunks.push(Buffer.from([GS, 0x56, 0x41, 0x03]));
  return Buffer.concat(chunks);
}

function buildCashDrawerKick() {
  // Standard ESC/POS drawer kick pulse on pin 2
  return Buffer.from([ESC, 0x70, 0x00, 0x19, 0xfa]);
}

function sendTcpEscPos(host, port, buffer, timeoutMs = 4000) {
  return new Promise((resolve) => {
    if (!host) return resolve(false);
    const socket = new net.Socket();
    let settled = false;
    const done = (ok) => {
      if (settled) return;
      settled = true;
      socket.destroy();
      resolve(ok);
    };
    socket.setTimeout(timeoutMs);
    socket.on("timeout", () => done(false));
    socket.on("error", () => done(false));
    socket.connect(Number(port || 9100), host, () => {
      socket.write(buffer, (err) => {
        if (err) return done(false);
        socket.end(() => done(true));
      });
    });
  });
}

module.exports = {
  buildEscPosReceipt,
  buildEscPosKitchenSlip,
  buildCashDrawerKick,
  sendTcpEscPos,
};
