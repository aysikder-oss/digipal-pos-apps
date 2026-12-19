"use strict";

const net = require("node:net");
const { execFile } = require("node:child_process");

const ESC = 0x1b;
const GS = 0x1d;
const LINE_WIDTH = 42;

function formatCents(cents) {
  const value = Number(cents || 0) / 100;
  return `$${value.toFixed(2)}`;
}

function padLine(left, right, width = LINE_WIDTH) {
  const l = String(left || "");
  const r = String(right || "");
  const space = Math.max(1, width - l.length - r.length);
  return `${l.slice(0, Math.max(1, width - r.length - 1))}${" ".repeat(space)}${r}\n`;
}

function buildEscPosReceipt(payload) {
  const cfg = (payload && payload.receiptConfig) || {};
  const width = cfg.paperWidth === "58mm" ? 32 : LINE_WIDTH;
  const chunks = [];
  chunks.push(Buffer.from([ESC, 0x40])); // Initialize printer
  chunks.push(Buffer.from([ESC, 0x61, 0x01])); // Center align
  chunks.push(Buffer.from([ESC, 0x45, 0x01])); // Bold ON
  chunks.push(Buffer.from(`${cfg.businessName || payload.restaurantName || "Digipal POS"}\n`, "utf8"));
  chunks.push(Buffer.from([ESC, 0x45, 0x00])); // Bold OFF
  if (cfg.tagline) chunks.push(Buffer.from(`${cfg.tagline}\n`, "utf8"));
  if (cfg.address) chunks.push(Buffer.from(`${cfg.address}\n`, "utf8"));
  if (cfg.phone) chunks.push(Buffer.from(`${cfg.phone}\n`, "utf8"));
  if (cfg.taxIdLabel) chunks.push(Buffer.from(`${cfg.taxIdLabel}\n`, "utf8"));
  if (!cfg.businessName && payload.locationName && payload.locationName !== payload.restaurantName) {
    chunks.push(Buffer.from(`${payload.locationName}\n`, "utf8"));
  }
  if (cfg.headerNote) chunks.push(Buffer.from(`${cfg.headerNote}\n`, "utf8"));
  if (cfg.showOrderNumber !== false) {
    const headerMeta = `Order #${payload.orderNumber}${cfg.showTableOrChannel !== false && payload.tableCode ? `  Table ${payload.tableCode}` : ""}`;
    chunks.push(Buffer.from(`${headerMeta}\n`, "utf8"));
  }
  if (cfg.showDateTime !== false) {
    chunks.push(Buffer.from(`${new Date(payload.createdAt || Date.now()).toLocaleString()}\n`, "utf8"));
  }
  chunks.push(Buffer.from(`${"-".repeat(width)}\n`, "utf8"));

  chunks.push(Buffer.from([ESC, 0x61, 0x00])); // Left align
  for (const it of payload.items || []) {
    chunks.push(Buffer.from(padLine(`${it.qty}x ${it.name}`, formatCents(it.lineTotalCents), width), "utf8"));
    if (cfg.showItemModifiers !== false) {
      for (const mod of it.modifiers || []) {
        chunks.push(Buffer.from(`   + ${mod}\n`, "utf8"));
      }
    }
  }

  chunks.push(Buffer.from(`${"-".repeat(width)}\n`, "utf8"));
  if (cfg.showTaxBreakdown !== false) {
    chunks.push(Buffer.from(padLine("Subtotal", formatCents(payload.subtotalCents), width), "utf8"));
    if (payload.serviceChargeCents > 0) {
      chunks.push(Buffer.from(padLine("Service", formatCents(payload.serviceChargeCents), width), "utf8"));
    }
    chunks.push(Buffer.from(padLine("Tax", formatCents(payload.taxCents), width), "utf8"));
    if (payload.tipCents > 0) {
      chunks.push(Buffer.from(padLine("Tip", formatCents(payload.tipCents), width), "utf8"));
    }
  }
  chunks.push(Buffer.from([ESC, 0x45, 0x01]));
  chunks.push(Buffer.from(padLine("TOTAL", formatCents(payload.totalCents), width), "utf8"));
  chunks.push(Buffer.from([ESC, 0x45, 0x00]));
  if (cfg.showPaymentDetails !== false) {
    if (payload.tenderedCents != null) {
      chunks.push(Buffer.from(padLine("Tendered", formatCents(payload.tenderedCents), width), "utf8"));
    }
    if (payload.changeDueCents != null && payload.changeDueCents > 0) {
      chunks.push(Buffer.from(padLine("Change Due", formatCents(payload.changeDueCents), width), "utf8"));
    }
    chunks.push(Buffer.from(padLine("Status", payload.paymentLabel || "PAID", width), "utf8"));
  }
  if (cfg.showTipLine) {
    chunks.push(Buffer.from(`${"-".repeat(width)}\n`, "utf8"));
    chunks.push(Buffer.from(padLine("Tip:", "___________", width), "utf8"));
    chunks.push(Buffer.from(padLine("Total:", "___________", width), "utf8"));
    chunks.push(Buffer.from("\nSignature: _____________________\n", "utf8"));
  }
  if (cfg.footerNote) {
    chunks.push(Buffer.from(`${"-".repeat(width)}\n`, "utf8"));
    chunks.push(Buffer.from([ESC, 0x61, 0x01]));
    chunks.push(Buffer.from(`${cfg.footerNote}\n`, "utf8"));
    chunks.push(Buffer.from([ESC, 0x61, 0x00]));
  }
  chunks.push(Buffer.from("\n\n\n", "utf8"));
  if (cfg.autoCut !== false) {
    chunks.push(Buffer.from([GS, 0x56, 0x41, 0x03])); // Partial cut
  }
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
  // Standard ESC/POS drawer kick pulse on both pin 2 and pin 5
  return Buffer.from([ESC, 0x70, 0x00, 0x19, 0xfa, ESC, 0x70, 0x01, 0x19, 0xfa]);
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

const WIN_RAW_PRINTER_CS = `
    using System;
    using System.Runtime.InteropServices;

    public class DigipalRawPrinter {
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Ansi)]
    public class DOCINFOA {
      [MarshalAs(UnmanagedType.LPStr)] public string pDocName;
      [MarshalAs(UnmanagedType.LPStr)] public string pOutputFile;
      [MarshalAs(UnmanagedType.LPStr)] public string pDataType;
    }

    [DllImport("winspool.Drv", EntryPoint = "OpenPrinterA", SetLastError = true, CharSet = CharSet.Ansi, ExactSpelling = true, CallingConvention = CallingConvention.StdCall)]
    public static extern bool OpenPrinter([MarshalAs(UnmanagedType.LPStr)] string szPrinter, out IntPtr hPrinter, IntPtr pd);

    [DllImport("winspool.Drv", EntryPoint = "ClosePrinter", SetLastError = true, ExactSpelling = true, CallingConvention = CallingConvention.StdCall)]
    public static extern bool ClosePrinter(IntPtr hPrinter);

    [DllImport("winspool.Drv", EntryPoint = "StartDocPrinterA", SetLastError = true, CharSet = CharSet.Ansi, ExactSpelling = true, CallingConvention = CallingConvention.StdCall)]
    public static extern bool StartDocPrinter(IntPtr hPrinter, Int32 level, [In, MarshalAs(UnmanagedType.LPStruct)] DOCINFOA di);

    [DllImport("winspool.Drv", EntryPoint = "EndDocPrinter", SetLastError = true, ExactSpelling = true, CallingConvention = CallingConvention.StdCall)]
    public static extern bool EndDocPrinter(IntPtr hPrinter);

    [DllImport("winspool.Drv", EntryPoint = "StartPagePrinter", SetLastError = true, ExactSpelling = true, CallingConvention = CallingConvention.StdCall)]
    public static extern bool StartPagePrinter(IntPtr hPrinter);

    [DllImport("winspool.Drv", EntryPoint = "EndPagePrinter", SetLastError = true, ExactSpelling = true, CallingConvention = CallingConvention.StdCall)]
    public static extern bool EndPagePrinter(IntPtr hPrinter);

    [DllImport("winspool.Drv", EntryPoint = "WritePrinter", SetLastError = true, ExactSpelling = true, CallingConvention = CallingConvention.StdCall)]
    public static extern bool WritePrinter(IntPtr hPrinter, IntPtr pBytes, Int32 dwCount, out Int32 dwWritten);

    public static bool SendBytes(string printerName, byte[] bytes) {
      IntPtr hPrinter = IntPtr.Zero;
      if (!OpenPrinter(printerName.Normalize(), out hPrinter, IntPtr.Zero)) return false;
      try {
        DOCINFOA di = new DOCINFOA();
        di.pDocName = "Digipal POS";
        di.pDataType = "RAW";
        if (!StartDocPrinter(hPrinter, 1, di)) return false;
        try {
          if (!StartPagePrinter(hPrinter)) return false;
          IntPtr pUnmanaged = Marshal.AllocCoTaskMem(bytes.Length);
          try {
            Marshal.Copy(bytes, 0, pUnmanaged, bytes.Length);
            Int32 written = 0;
            bool ok = WritePrinter(hPrinter, pUnmanaged, bytes.Length, out written);
            EndPagePrinter(hPrinter);
            return ok && written > 0;
          } finally {
            Marshal.FreeCoTaskMem(pUnmanaged);
          }
        } finally {
          EndDocPrinter(hPrinter);
        }
      } finally {
        ClosePrinter(hPrinter);
      }
    }
    }
    `;

    function buildWindowsRawPsScript(printerName, b64) {
    const safeName = String(printerName).replace(/'/g, "''");
    return [
      "$ErrorActionPreference = 'Stop'",
      "$code = @'",
      WIN_RAW_PRINTER_CS.trim(),
      "'@",
      "Add-Type -TypeDefinition $code -Language CSharp",
      "$bytes = [Convert]::FromBase64String('" + b64 + "')",
      "$ok = [DigipalRawPrinter]::SendBytes('" + safeName + "', $bytes)",
      "if (-not $ok) { exit 1 }",
    ].join("\r\n");
    }

    function sendWindowsRawEscPos(printerName, buffer, timeoutMs = 8000) {
    return new Promise((resolve) => {
      if (process.platform !== "win32" || !printerName || !buffer || !buffer.length) {
        return resolve(false);
      }
      const b64 = Buffer.from(buffer).toString("base64");
      const ps = buildWindowsRawPsScript(printerName, b64);
      const encoded = Buffer.from(ps, "utf16le").toString("base64");
      execFile(
        "powershell.exe",
        ["-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-EncodedCommand", encoded],
        { timeout: timeoutMs, windowsHide: true },
        (err, _stdout, stderr) => {
          if (err) {
            console.error("[escpos] Windows raw print failed:", err.message, stderr || "");
            return resolve(false);
          }
          return resolve(true);
        }
      );
    });
    }

    module.exports = {
  buildEscPosReceipt,
  buildEscPosKitchenSlip,
  buildCashDrawerKick,
  sendTcpEscPos,
  sendWindowsRawEscPos,
  buildWindowsRawPsScript,
};
