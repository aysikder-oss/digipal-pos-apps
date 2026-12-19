package com.digipal.pos;

    import android.app.PendingIntent;
    import android.content.Context;
    import android.content.Intent;
    import android.hardware.usb.UsbConstants;
    import android.hardware.usb.UsbDevice;
    import android.hardware.usb.UsbDeviceConnection;
    import android.hardware.usb.UsbEndpoint;
    import android.hardware.usb.UsbInterface;
    import android.hardware.usb.UsbManager;
    import android.os.Build;

    import org.json.JSONArray;
    import org.json.JSONObject;

    import java.util.HashMap;

    /**
    * Discovers USB thermal printers attached to an Android POS tablet/terminal
    * and sends raw ESC/POS bytes (receipts, kitchen slips, cash drawer kicks)
    * over USB bulk OUT endpoints.
    */
    public class UsbEscPosHelper {
      public static final String ACTION_USB_PERMISSION = "com.digipal.pos.USB_PRINTER_PERMISSION";

      private static UsbInterface findPrinterInterface(UsbDevice device) {
          if (device == null) return null;
          for (int i = 0; i < device.getInterfaceCount(); i++) {
              UsbInterface intf = device.getInterface(i);
              if (intf.getInterfaceClass() == UsbConstants.USB_CLASS_PRINTER) {
                  return intf;
              }
          }
          for (int i = 0; i < device.getInterfaceCount(); i++) {
              UsbInterface intf = device.getInterface(i);
              for (int e = 0; e < intf.getEndpointCount(); e++) {
                  UsbEndpoint ep = intf.getEndpoint(e);
                  if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK
                          && ep.getDirection() == UsbConstants.USB_DIR_OUT) {
                      return intf;
                  }
              }
          }
          return null;
      }

      public static String deviceKey(UsbDevice d) {
          String prod = d.getProductName();
          String base = (prod != null && !prod.trim().isEmpty())
                  ? prod.trim()
                  : String.format("USB-%04X:%04X", d.getVendorId(), d.getProductId());
          return base + " (" + d.getDeviceName() + ")";
      }

      public static JSONArray listPrinters(Context ctx) {
          JSONArray arr = new JSONArray();
          try {
              UsbManager mgr = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
              if (mgr == null) return arr;
              HashMap<String, UsbDevice> devices = mgr.getDeviceList();
              for (UsbDevice d : devices.values()) {
                  UsbInterface intf = findPrinterInterface(d);
                  if (intf == null) continue;
                  JSONObject o = new JSONObject();
                  String key = deviceKey(d);
                  String mfg = d.getManufacturerName();
                  String prod = d.getProductName();
                  String display = (prod != null && !prod.trim().isEmpty()) ? prod.trim() : key;
                  String desc = (mfg != null && !mfg.trim().isEmpty() ? mfg.trim() + " · " : "")
                          + String.format("USB %04X:%04X", d.getVendorId(), d.getProductId());
                  o.put("name", key);
                  o.put("displayName", display);
                  o.put("description", desc);
                  o.put("isDefault", false);
                  o.put("status", 0);
                  arr.put(o);
              }
          } catch (Exception ignored) {
          }
          return arr;
      }

      public static void requestPermissionIfNeeded(Context ctx, String selectedKey) {
          if (selectedKey == null || selectedKey.trim().isEmpty()) return;
          try {
              UsbManager mgr = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
              if (mgr == null) return;
              for (UsbDevice d : mgr.getDeviceList().values()) {
                  if (deviceKey(d).equals(selectedKey) || d.getDeviceName().equals(selectedKey)) {
                      if (!mgr.hasPermission(d)) {
                          int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                                  ? PendingIntent.FLAG_MUTABLE
                                  : 0;
                          PendingIntent pi = PendingIntent.getBroadcast(
                                  ctx, 0, new Intent(ACTION_USB_PERMISSION), flags);
                          mgr.requestPermission(d, pi);
                      }
                      return;
                  }
              }
          } catch (Exception ignored) {
          }
      }

      public static boolean sendRaw(Context ctx, String selectedKey, byte[] data) {
          if (selectedKey == null || selectedKey.trim().isEmpty() || data == null || data.length == 0) {
              return false;
          }
          try {
              UsbManager mgr = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
              if (mgr == null) return false;
              UsbDevice target = null;
              for (UsbDevice d : mgr.getDeviceList().values()) {
                  if (deviceKey(d).equals(selectedKey) || d.getDeviceName().equals(selectedKey)) {
                      target = d;
                      break;
                  }
              }
              if (target == null) return false;
              if (!mgr.hasPermission(target)) {
                  requestPermissionIfNeeded(ctx, selectedKey);
                  return false;
              }
              UsbInterface intf = findPrinterInterface(target);
              if (intf == null) return false;
              UsbEndpoint outEp = null;
              for (int e = 0; e < intf.getEndpointCount(); e++) {
                  UsbEndpoint ep = intf.getEndpoint(e);
                  if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK
                          && ep.getDirection() == UsbConstants.USB_DIR_OUT) {
                      outEp = ep;
                      break;
                  }
              }
              if (outEp == null) return false;
              UsbDeviceConnection conn = mgr.openDevice(target);
              if (conn == null) return false;
              try {
                  if (!conn.claimInterface(intf, true)) return false;
                  try {
                      int sent = conn.bulkTransfer(outEp, data, data.length, 4000);
                      return sent >= 0;
                  } finally {
                      conn.releaseInterface(intf);
                  }
              } finally {
                  conn.close();
              }
          } catch (Exception e) {
              return false;
          }
      }
    }
    