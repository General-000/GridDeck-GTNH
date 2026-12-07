package com.general000.griddeck.icon;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

import com.general000.griddeck.GridDeckMod;

/**
 * Server-side (and singleplayer shared) PNG icon cache backed by config/griddeck-icons/.
 * Missing icons requested by the Web UI are queued and fulfilled on-demand by any connected client.
 */
public final class IconCache {

    private static final int MAX_PNG_BYTES = 16384;
    private static final long RETRY_COOLDOWN_MS = 60_000L;

    public static final class IconDescriptor {
        public final String key;
        public final String kind; // "item" or "fluid"
        public final String regName;
        public final int meta;

        public IconDescriptor(String key, String kind, String regName, int meta) {
            this.key = key;
            this.kind = kind;
            this.regName = regName;
            this.meta = meta;
        }
    }

    private static final Map<String, byte[]> MEMORY_CACHE = new ConcurrentHashMap<String, byte[]>();
    private static final Map<String, IconDescriptor> DESCRIPTORS = new ConcurrentHashMap<String, IconDescriptor>();
    private static final Map<String, Long> REQUESTED_AT = new ConcurrentHashMap<String, Long>();
    private static final ConcurrentLinkedQueue<IconDescriptor> PENDING_QUEUE = new ConcurrentLinkedQueue<IconDescriptor>();

    private static File cacheDir;

    private IconCache() {}

    public static synchronized void init(File configDir) {
        cacheDir = new File(configDir, "griddeck-icons");
        if (!cacheDir.exists()) {
            cacheDir.mkdirs();
        }
    }

    public static void registerDescriptor(String key, String kind, String regName, int meta) {
        if (key == null || key.isEmpty() || regName == null || regName.isEmpty()) {
            return;
        }
        if (!DESCRIPTORS.containsKey(key)) {
            DESCRIPTORS.put(key, new IconDescriptor(key, kind, regName, meta));
        }
    }

    /**
     * Returns PNG bytes if available in memory or disk; otherwise queues an on-demand client render request.
     */
    public static byte[] getOrRequest(String key) {
        if (key == null || key.isEmpty()) {
            return null;
        }
        byte[] cached = MEMORY_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        File disk = fileForKey(key);
        if (disk != null && disk.isFile() && disk.length() > 8 && disk.length() <= MAX_PNG_BYTES) {
            try (FileInputStream fis = new FileInputStream(disk)) {
                byte[] bytes = new byte[(int) disk.length()];
                int off = 0;
                while (off < bytes.length) {
                    int n = fis.read(bytes, off, bytes.length - off);
                    if (n < 0) break;
                    off += n;
                }
                if (isValidPng(bytes)) {
                    MEMORY_CACHE.put(key, bytes);
                    return bytes;
                }
            } catch (Exception ignored) {}
        }

        // Queue render request with cooldown
        IconDescriptor desc = DESCRIPTORS.get(key);
        if (desc == null) {
            desc = parseFallbackDescriptor(key);
        }
        if (desc != null) {
            long now = System.currentTimeMillis();
            Long prev = REQUESTED_AT.get(key);
            if (prev == null || (now - prev.longValue()) > RETRY_COOLDOWN_MS) {
                REQUESTED_AT.put(key, Long.valueOf(now));
                PENDING_QUEUE.add(desc);
            }
        }
        return null;
    }

    public static List<IconDescriptor> pollPending(int maxBatch) {
        List<IconDescriptor> out = new ArrayList<IconDescriptor>(maxBatch);
        while (out.size() < maxBatch) {
            IconDescriptor d = PENDING_QUEUE.poll();
            if (d == null) {
                break;
            }
            if (!MEMORY_CACHE.containsKey(d.key)) {
                out.add(d);
            }
        }
        return out;
    }

    public static boolean storePng(String key, byte[] pngBytes) {
        if (key == null || key.isEmpty() || !isValidPng(pngBytes) || pngBytes.length > MAX_PNG_BYTES) {
            return false;
        }
        MEMORY_CACHE.put(key, pngBytes);
        File disk = fileForKey(key);
        if (disk != null) {
            try {
                if (cacheDir != null && !cacheDir.exists()) {
                    cacheDir.mkdirs();
                }
                try (FileOutputStream fos = new FileOutputStream(disk)) {
                    fos.write(pngBytes);
                }
            } catch (Exception e) {
                GridDeckMod.LOG.debug("Failed to persist icon " + key, e);
            }
        }
        return true;
    }

    private static IconDescriptor parseFallbackDescriptor(String key) {
        String base = key;
        int hash = base.indexOf('#');
        if (hash >= 0) {
            base = base.substring(0, hash);
        }
        if (base.startsWith("item:")) {
            String rest = base.substring(5);
            int at = rest.lastIndexOf('@');
            if (at > 0) {
                String reg = rest.substring(0, at);
                try {
                    int meta = Integer.parseInt(rest.substring(at + 1));
                    return new IconDescriptor(key, "item", reg, meta);
                } catch (NumberFormatException ignored) {}
            }
        } else if (base.startsWith("fluid:")) {
            String reg = base.substring(6);
            if (!reg.isEmpty()) {
                return new IconDescriptor(key, "fluid", reg, 0);
            }
        }
        return null;
    }

    private static File fileForKey(String key) {
        if (cacheDir == null) {
            return null;
        }
        return new File(cacheDir, sha256Short(key) + ".png");
    }

    private static boolean isValidPng(byte[] b) {
        return b != null && b.length > 16
            && (b[0] & 0xff) == 0x89 && b[1] == 0x50 && b[2] == 0x4E && b[3] == 0x47;
    }

    private static String sha256Short(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(20);
            for (int i = 0; i < 10; i++) {
                sb.append(String.format("%02x", d[i] & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
