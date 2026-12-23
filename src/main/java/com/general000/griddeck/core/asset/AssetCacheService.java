package com.general000.griddeck.core.asset;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.NetworkManager;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

/**
 * Server-side 32x32 PNG icon cache persisted under {@code config/griddeck-icons/} with ETag support.
 */
public final class AssetCacheService implements AssetRegistry {

    private static final int MAX_PNG_BYTES = 16384;
    private static final long RETRY_COOLDOWN_MS = 15_000L;

    public static final class IconDescriptor {
        public final String key;
        public final String kind;
        public final String regName;
        public final int meta;

        public IconDescriptor(String key, String kind, String regName, int meta) {
            this.key = key;
            this.kind = kind;
            this.regName = regName;
            this.meta = meta;
        }
    }

    public static final class CachedIcon {
        public final byte[] png;
        public final String etag;

        public CachedIcon(byte[] png, String etag) {
            this.png = png;
            this.etag = etag;
        }
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private final Logger log;
    private final Map<String, CachedIcon> memoryCache = new ConcurrentHashMap<String, CachedIcon>();
    private final Map<String, IconDescriptor> descriptors = new ConcurrentHashMap<String, IconDescriptor>();
    private final Map<String, Long> requestedAt = new ConcurrentHashMap<String, Long>();
    private final ConcurrentLinkedQueue<IconDescriptor> pendingQueue = new ConcurrentLinkedQueue<IconDescriptor>();

    private final Map<String, String> localizedNames = new ConcurrentHashMap<String, String>();
    private final Map<String, Long> nameRequestedAt = new ConcurrentHashMap<String, Long>();
    private final ConcurrentLinkedQueue<IconDescriptor> pendingNameQueue = new ConcurrentLinkedQueue<IconDescriptor>();
    private final ConcurrentLinkedQueue<String> newlyReadyIcons = new ConcurrentLinkedQueue<String>();
    private final ConcurrentLinkedQueue<String> newlyReadyNames = new ConcurrentLinkedQueue<String>();
    private final LangTranslationService langService;

    private File cacheDir;
    private File namesFile;

    public AssetCacheService(Logger log) {
        this.log = log;
        this.langService = new LangTranslationService(log);
    }

    public LangTranslationService getLangService() {
        return langService;
    }

    public synchronized void init(File configDir) {
        this.cacheDir = new File(configDir, "griddeck-icons");
        if (!this.cacheDir.exists()) {
            this.cacheDir.mkdirs();
        }
        this.namesFile = new File(configDir, "griddeck-names.json");
        loadNames();
        this.langService.init(configDir);
    }

    @Override
    public String translate(String langKey) {
        return langService.translate(langKey);
    }

    @Override
    public int translationCount() {
        return langService.size();
    }

    @Override
    public String translationFingerprint() {
        return langService.getSyncedFingerprint();
    }

    public void resetRequestCooldowns() {
        requestedAt.clear();
        nameRequestedAt.clear();
    }

    public List<String> drainNewlyReadyIcons(int maxBatch) {
        List<String> out = new ArrayList<String>(Math.min(maxBatch, 64));
        while (out.size() < maxBatch) {
            String k = newlyReadyIcons.poll();
            if (k == null) break;
            out.add(k);
        }
        return out;
    }

    public List<String> drainNewlyReadyNames(int maxBatch) {
        List<String> out = new ArrayList<String>(Math.min(maxBatch, 128));
        while (out.size() < maxBatch) {
            String k = newlyReadyNames.poll();
            if (k == null) break;
            out.add(k);
        }
        return out;
    }

    @Override
    public String getLocalizedName(String key) {
        return key == null ? null : localizedNames.get(key);
    }

    @Override
    public void requestLocalizedName(String key, String kind, String regName, int meta) {
        if (key == null || key.isEmpty() || regName == null || regName.isEmpty()) {
            return;
        }
        if (localizedNames.containsKey(key)) {
            return;
        }
        long now = System.currentTimeMillis();
        Long prev = nameRequestedAt.get(key);
        if (prev == null || (now - prev.longValue()) > RETRY_COOLDOWN_MS) {
            nameRequestedAt.put(key, Long.valueOf(now));
            pendingNameQueue.add(new IconDescriptor(key, kind, regName, meta));
        }
    }

    public List<IconDescriptor> pollPendingNames(int maxBatch) {
        List<IconDescriptor> out = new ArrayList<IconDescriptor>(maxBatch);
        while (out.size() < maxBatch) {
            IconDescriptor d = pendingNameQueue.poll();
            if (d == null) break;
            if (!localizedNames.containsKey(d.key)) {
                out.add(d);
            }
        }
        return out;
    }

    public synchronized void storeLocalizedNames(Map<String, String> incoming) {
        if (incoming == null || incoming.isEmpty()) {
            return;
        }
        boolean changed = false;
        for (Map.Entry<String, String> e : incoming.entrySet()) {
            String k = e.getKey();
            String v = e.getValue();
            if (k != null && !k.isEmpty() && v != null && !v.trim().isEmpty()) {
                String clean = v.trim();
                String prev = localizedNames.put(k, clean);
                if (!clean.equals(prev)) {
                    changed = true;
                    newlyReadyNames.add(k);
                }
            }
        }
        if (changed) {
            saveNames();
        }
    }

    private void loadNames() {
        localizedNames.clear();
        if (namesFile == null || !namesFile.isFile()) {
            return;
        }
        try (InputStreamReader r = new InputStreamReader(new FileInputStream(namesFile), StandardCharsets.UTF_8)) {
            Map<String, String> loaded = GSON.fromJson(r, new TypeToken<Map<String, String>>() {}.getType());
            if (loaded != null) {
                localizedNames.putAll(loaded);
            }
        } catch (Exception e) {
            log.debug("Failed to load griddeck-names.json", e);
        }
    }

    private synchronized void saveNames() {
        if (namesFile == null) return;
        try {
            File parent = namesFile.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            try (OutputStreamWriter w = new OutputStreamWriter(new FileOutputStream(namesFile), StandardCharsets.UTF_8)) {
                GSON.toJson(new HashMap<String, String>(localizedNames), w);
            }
        } catch (Exception e) {
            log.debug("Failed to save griddeck-names.json", e);
        }
    }

    @Override
    public void registerIconDescriptor(String key, String kind, String regName, int meta) {
        if (key == null || key.isEmpty() || regName == null || regName.isEmpty()) {
            return;
        }
        if (!descriptors.containsKey(key)) {
            descriptors.put(key, new IconDescriptor(key, kind, regName, meta));
        }
    }

    @Override
    public boolean hasCachedIcon(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        if (memoryCache.containsKey(key)) {
            return true;
        }
        File disk = fileForKey(key);
        return disk != null && disk.isFile() && disk.length() > 16;
    }

    public CachedIcon getOrRequest(String key) {
        if (key == null || key.isEmpty()) {
            return null;
        }
        CachedIcon cached = memoryCache.get(key);
        if (cached != null) {
            return cached;
        }
        File disk = fileForKey(key);
        if (disk != null && disk.isFile() && disk.length() > 16 && disk.length() <= MAX_PNG_BYTES) {
            try (FileInputStream fis = new FileInputStream(disk)) {
                byte[] bytes = new byte[(int) disk.length()];
                int off = 0;
                while (off < bytes.length) {
                    int n = fis.read(bytes, off, bytes.length - off);
                    if (n < 0) break;
                    off += n;
                }
                if (isValidPng(bytes)) {
                    CachedIcon loaded = new CachedIcon(bytes, "\"" + sha256Short(bytes) + "\"");
                    memoryCache.put(key, loaded);
                    return loaded;
                }
            } catch (Exception ignored) {}
        }

        IconDescriptor desc = descriptors.get(key);
        if (desc == null) {
            desc = parseFallbackDescriptor(key);
        }
        if (desc != null) {
            long now = System.currentTimeMillis();
            Long prev = requestedAt.get(key);
            if (prev == null || (now - prev.longValue()) > RETRY_COOLDOWN_MS) {
                requestedAt.put(key, Long.valueOf(now));
                pendingQueue.add(desc);
            }
        }
        return null;
    }

    public List<IconDescriptor> pollPending(int maxBatch) {
        List<IconDescriptor> out = new ArrayList<IconDescriptor>(maxBatch);
        while (out.size() < maxBatch) {
            IconDescriptor d = pendingQueue.poll();
            if (d == null) {
                break;
            }
            if (!memoryCache.containsKey(d.key)) {
                out.add(d);
            }
        }
        return out;
    }

    public boolean storePng(String key, byte[] pngBytes) {
        if (key == null || key.isEmpty() || !isValidPng(pngBytes) || pngBytes.length > MAX_PNG_BYTES) {
            return false;
        }
        CachedIcon icon = new CachedIcon(pngBytes, "\"" + sha256Short(pngBytes) + "\"");
        memoryCache.put(key, icon);
        newlyReadyIcons.add(key);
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
                log.debug("Failed to persist icon " + key, e);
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
        } else if (base.startsWith("bface:")) {
            String rest = base.substring(6);
            int at = rest.lastIndexOf('@');
            if (at > 0) {
                String reg = rest.substring(0, at);
                try {
                    int meta = Integer.parseInt(rest.substring(at + 1));
                    return new IconDescriptor(key, "block_face", reg, meta);
                } catch (NumberFormatException ignored) {}
            }
        }
        return null;
    }

    private File fileForKey(String key) {
        if (cacheDir == null) {
            return null;
        }
        return new File(cacheDir, sha256Short(key.getBytes(StandardCharsets.UTF_8)) + ".png");
    }

    public Map<String, Object> getStats() {
        int diskFiles = 0;
        long diskBytes = 0L;
        if (cacheDir != null && cacheDir.isDirectory()) {
            File[] files = cacheDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.isFile() && f.getName().endsWith(".png")) {
                        diskFiles++;
                        diskBytes += f.length();
                    }
                }
            }
        }
        Map<String, Object> m = new java.util.LinkedHashMap<String, Object>();
        m.put("memoryIcons", Integer.valueOf(memoryCache.size()));
        m.put("diskIcons", Integer.valueOf(diskFiles));
        m.put("diskBytes", Long.valueOf(diskBytes));
        m.put("registeredDescriptors", Integer.valueOf(descriptors.size()));
        m.put("localizedNames", Integer.valueOf(localizedNames.size()));
        m.put("langTranslations", Integer.valueOf(langService.size()));
        m.put("langFingerprint", langService.getSyncedFingerprint());
        m.put("pendingIconQueue", Integer.valueOf(pendingQueue.size()));
        m.put("pendingNameQueue", Integer.valueOf(pendingNameQueue.size()));
        m.put("cacheDir", cacheDir != null ? cacheDir.getAbsolutePath() : "");
        return m;
    }

    public synchronized int clearIconCache() {
        int removed = memoryCache.size();
        memoryCache.clear();
        requestedAt.clear();
        pendingQueue.clear();
        int diskRemoved = 0;
        if (cacheDir != null && cacheDir.isDirectory()) {
            File[] files = cacheDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.isFile() && f.getName().endsWith(".png") && f.delete()) {
                        diskRemoved++;
                    }
                }
            }
        }
        return Math.max(removed, diskRemoved);
    }

    public synchronized int clearNameCache() {
        int removed = localizedNames.size();
        localizedNames.clear();
        nameRequestedAt.clear();
        pendingNameQueue.clear();
        saveNames();
        return removed;
    }

    /**
     * Returns {@code true} only if the target player's client advertised the {@code griddeck} mod
     * in FML's handshake mod list. Safely returns {@code false} for vanilla/non-GridDeck clients
     * or null/mocked players so server logs stay clean in server-only mode.
     */
    public static boolean hasGridDeckClientMod(EntityPlayerMP player) {
        if (player == null || player.playerNetServerHandler == null) {
            return false;
        }
        try {
            NetworkManager netManager = player.playerNetServerHandler.netManager;
            if (netManager == null) {
                return false;
            }
            Class<?> ndClass = Class.forName("cpw.mods.fml.common.network.handshake.NetworkDispatcher");
            Method getMethod = ndClass.getMethod("get", NetworkManager.class);
            Object dispatcher = getMethod.invoke(null, netManager);
            if (dispatcher == null) {
                return netManager.isLocalChannel();
            }
            Method getModList = ndClass.getMethod("getModList");
            Object modListObj = getModList.invoke(dispatcher);
            if (modListObj instanceof Map) {
                return ((Map<?, ?>) modListObj).containsKey("griddeck");
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isValidPng(byte[] b) {
        return b != null && b.length > 16
            && (b[0] & 0xff) == 0x89 && b[1] == 0x50 && b[2] == 0x4E && b[3] == 0x47;
    }

    private static String sha256Short(byte[] input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(input);
            StringBuilder sb = new StringBuilder(20);
            for (int i = 0; i < 10; i++) {
                sb.append(String.format("%02x", d[i] & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(java.util.Arrays.hashCode(input));
        }
    }
}
