# Digipal POS & KDS Apps

Standalone **Windows** and **Android** apps for the unified Digipal POS platform (Restaurant, Retail, Quick-Service, Charity, and Supermarket) and Kitchen Display System (KDS).

> **Digital Signage Players are completely separate.**
> All Digital Signage Player apps remain untouched in `aysikder-oss/digipal-players`. This repository contains only dedicated POS Register and Kitchen Display (KDS) apps.

## Repository Structure

- `windows/` — Electron desktop app for Windows POS registers and Windows KDS screens.
  - Role picker on first launch: **POS Register** or **Kitchen Display (KDS)**
  - Loads live cloud POS/KDS when online
  - Disk-backed atomic offline storage for week-long outages (cached menu, queued orders, salted offline staff PIN verifiers, local daily shifts, and local 86 toggles)
  - Embedded local Wi-Fi HTTP + WebSocket KDS relay with automatic mDNS (`_digipal-pos._tcp`) discovery
  - Built-in local fallback KDS page (`/kds`) for plain Chrome/Safari tablets during outages
  - Silent USB and LAN (ESC/POS TCP 9100) thermal receipt/kitchen printing + cash-drawer kick
- `android/` — Native Android app for tablets, POS terminals, and Android TV kitchen displays (added in the Android build milestone).

## Native Bridge Contract (`window.DigipalPosBridge`)

Both the Windows and Android apps expose `window.DigipalPosBridge` to the Digipal cloud web app so the same web UI automatically unlocks:
- Disk-backed offline persistence (`readStore` / `writeStore`)
- Two-way local Wi-Fi KDS ticket relay (`pushKdsTicket`, `listKdsTickets`, `bumpKdsTicket`, `onKdsEvent`, `getRelayStatus`, `setLocalEightySix`)
- Silent thermal printing and cash drawer kick (`printReceipt`, `printKitchenSlip`, `openCashDrawer`)

## Releasing

- Push a tag matching `windows-pos-v*` (for example `windows-pos-v1.0.0`) to trigger `.github/workflows/build-windows-pos.yml` and publish the Windows NSIS installer (`.exe`) to GitHub Releases.
