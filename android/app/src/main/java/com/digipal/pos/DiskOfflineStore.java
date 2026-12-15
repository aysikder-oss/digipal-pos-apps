package com.digipal.pos;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Atomic disk-backed key-value store for week-long offline POS operation.
 * Writes go to a temporary file and rename into place so power cuts or
 * tablet reboots never corrupt queued orders, offline PIN verifiers, or shifts.
 */
public class DiskOfflineStore {
    private final File baseDir;

    public DiskOfflineStore(File baseDir) {
        this.baseDir = baseDir;
        if (!baseDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            baseDir.mkdirs();
        }
    }

    private File safeFile(String key) {
        String clean = key == null ? "" : key.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (clean.length() > 120) clean = clean.substring(0, 120);
        if (clean.isEmpty()) throw new IllegalArgumentException("Invalid store key");
        return new File(baseDir, clean + ".json");
    }

    public synchronized String read(String key) {
        File f = safeFile(key);
        if (!f.exists()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int offset = 0;
            while (offset < buf.length) {
                int r = in.read(buf, offset, buf.length - offset);
                if (r < 0) break;
                offset += r;
            }
            return new String(buf, 0, offset, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    public synchronized boolean write(String key, String value) {
        File target = safeFile(key);
        File tmp = new File(baseDir, target.getName() + "." + System.nanoTime() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
        if (!tmp.renameTo(target)) {
            // Fallback for filesystems where renameTo does not overwrite
            //noinspection ResultOfMethodCallIgnored
            target.delete();
            if (!tmp.renameTo(target)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return false;
            }
        }
        return true;
    }
}
