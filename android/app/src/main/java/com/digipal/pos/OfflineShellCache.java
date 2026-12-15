package com.digipal.pos;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Persistent disk-backed HTTP cache for the Digipal POS web shell (HTML, JS, CSS, fonts)
 * and read-only bootstrap/menu API responses. Survives app restarts, Airplane Mode,
 * and week-long outages so cold-booting offline never shows ERR_INTERNET_DISCONNECTED.
 */
public class OfflineShellCache {
    public static class CachedEntry {
        public final byte[] body;
        public final String mimeType;
        public final String encoding;

        public CachedEntry(byte[] body, String mimeType, String encoding) {
            this.body = body;
            this.mimeType = mimeType;
            this.encoding = encoding;
        }
    }

    private final File cacheDir;

    public OfflineShellCache(File cacheDir) {
        this.cacheDir = cacheDir;
        if (!cacheDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            cacheDir.mkdirs();
        }
    }

    public static boolean isCacheablePath(String path) {
        if (path == null) return false;
        // Never cache live streaming/WebSocket or live cloud health probe endpoints
        if (path.contains("/stream") || path.startsWith("/ws") || path.equals("/api/health")) return false;
        // Static Vite assets, icons, fonts, images, and SPA HTML routes
        if (path.equals("/")
            || path.startsWith("/restaurant")
            || path.startsWith("/customer")
            || path.startsWith("/login")
            || path.startsWith("/assets/")
            || path.startsWith("/favicon")
            || path.startsWith("/manifest")
            || path.startsWith("/images/")
            || path.startsWith("/icons/")
            || path.startsWith("/fonts/")) {
            return true;
        }
        // Read-only bootstrap & menu GET endpoints needed to cold-boot POS/KDS offline
        if (path.startsWith("/api/")) {
            return true;
        }
        return false;
    }

    public static String normalizeHost(String host) {
        if (host == null) return "";
        String h = host.trim().toLowerCase();
        return h.startsWith("www.") ? h.substring(4) : h;
    }

    public static boolean isImmutableAsset(String path) {
        return path != null && path.startsWith("/assets/");
    }

    private String hashKey(String url) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(url.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(url.hashCode());
        }
    }

    public synchronized void put(String key, byte[] body, String mimeType, String encoding) {
        if (key == null || body == null) return;
        String id = hashKey(key);
        File bodyFile = new File(cacheDir, id + ".bin");
        File metaFile = new File(cacheDir, id + ".meta");
        File tmpBody = new File(cacheDir, id + ".bin.tmp");
        File tmpMeta = new File(cacheDir, id + ".meta.tmp");
        try {
            try (FileOutputStream fos = new FileOutputStream(tmpBody)) {
                fos.write(body);
                fos.getFD().sync();
            }
            String meta = (mimeType == null ? "application/octet-stream" : mimeType) + "\n" + (encoding == null ? "utf-8" : encoding);
            try (FileOutputStream fos = new FileOutputStream(tmpMeta)) {
                fos.write(meta.getBytes(StandardCharsets.UTF_8));
                fos.getFD().sync();
            }
            if (!tmpBody.renameTo(bodyFile)) {
                //noinspection ResultOfMethodCallIgnored
                bodyFile.delete();
                //noinspection ResultOfMethodCallIgnored
                tmpBody.renameTo(bodyFile);
            }
            if (!tmpMeta.renameTo(metaFile)) {
                //noinspection ResultOfMethodCallIgnored
                metaFile.delete();
                //noinspection ResultOfMethodCallIgnored
                tmpMeta.renameTo(metaFile);
            }
        } catch (IOException ignored) {
            //noinspection ResultOfMethodCallIgnored
            tmpBody.delete();
            //noinspection ResultOfMethodCallIgnored
            tmpMeta.delete();
        }
    }

    public synchronized CachedEntry get(String key) {
        if (key == null) return null;
        String id = hashKey(key);
        File bodyFile = new File(cacheDir, id + ".bin");
        File metaFile = new File(cacheDir, id + ".meta");
        if (!bodyFile.exists() || !metaFile.exists()) return null;
        try {
            byte[] metaBytes = readAll(metaFile);
            String[] parts = new String(metaBytes, StandardCharsets.UTF_8).split("\n", 2);
            String mime = parts.length > 0 && !parts[0].isEmpty() ? parts[0].trim() : "application/octet-stream";
            String enc = parts.length > 1 && !parts[1].isEmpty() ? parts[1].trim() : "utf-8";
            byte[] body = readAll(bodyFile);
            return new CachedEntry(body, mime, enc);
        } catch (IOException e) {
            return null;
        }
    }

    private static byte[] readAll(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }
}
