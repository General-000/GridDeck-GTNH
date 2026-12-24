package com.general000.griddeck.core.asset;

import java.io.File;
import java.io.FileInputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.NetworkManager;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.core.util.AtomicJsonStore;
import com.general000.griddeck.core.util.CoreCryptoUtil;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

/**
 * Server-side bounded 32x32 PNG icon cache & localized display-name registry persisted under
 * {@code config/griddeck-icons/} with O(1) stats, ETag support, and pending-request upload verification.
 */
public final class AssetCacheService implements AssetRegistry {

    private static final int MAX_PNG_BYTES = 16384;
    private static final long RETRY_COOLDOWN_MS = 15_000L;
    public static final int MAX_MEMORY_ICONS = 4096;
    public static final int MAX_PENDING_REQUESTS = 4096;
    public static final int MAX_DESCRIPTORS = 65536;
    public static final int MAX_LOCALIZED_NAMES = 65536;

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
    /** True bounded LRU map (max 4,096 entries). */
    private final Map<String, CachedIcon> memoryCache = Collections.synchronizedMap(
        new LinkedHashMap<String, CachedIcon>(256, 0.75F, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<String, CachedIcon> eldest) {
                return size() > MAX_MEMORY_ICONS;
            }
        });
    private final Map<String, IconDescriptor> descriptors = new ConcurrentHashMap<String, IconDescriptor>();
    private final Map<String, Long> requestedAt = new ConcurrentHashMap<String, Long>();
    private final Set<String> pendingIconKeys = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<IconDescriptor> pendingQueue = new ConcurrentLinkedQueue<IconDescriptor>();
    private final AtomicInteger pendingQueueSize = new AtomicInteger(0);

    private final Map<String, String> localizedNames = new ConcurrentHashMap<String, String>();
    private final Map<String, Long> nameRequestedAt = new ConcurrentHashMap<String, Long>();
    private final Set<String> pendingNameKeys = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<IconDescriptor> pendingNameQueue = new ConcurrentLinkedQueue<IconDescriptor>();
    private final AtomicInteger pendingNameQueueSize = new AtomicInteger(0);

    private final ConcurrentLinkedQueue<String> newlyReadyIcons = new ConcurrentLinkedQueue<String>();
    private final AtomicInteger newlyReadyIconsSize = new AtomicInteger(0);
    private final ConcurrentLinkedQueue<String> newlyReadyNames = new ConcurrentLinkedQueue<String>();
    private final AtomicInteger newlyReadyNamesSize = new AtomicInteger(0);

    private final AtomicInteger diskIconCount = new AtomicInteger(0);
    private final AtomicLong diskIconBytes = new AtomicLong(0L);
    private final Object diskCounterLock = new Object();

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
        if (configDir == null) {
            return;
        }
        this.cacheDir = new File(configDir, "griddeck-icons");
        if (!this.cacheDir.exists()) {
            this.cacheDir.mkdirs();
        }
        initializeDiskCounters();
        this.namesFile = new File(configDir, "griddeck-names.json");
        loadNames();
        this.langService.init(configDir);
    }

    private void initializeDiskCounters() {
        int count = 0;
        long bytes = 0L;
        if (cacheDir != null && cacheDir.isDirectory()) {
            File[] files = cacheDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.isFile() && f.getName().endsWith(".png")) {
                        count++;
                        bytes += f.length();
                    }
                }
            }
        }
        diskIconCount.set(count);
        diskIconBytes.set(bytes);
    }

    public int localizedNameCount() {
        return localizedNames.size();
    }

    public int memoryIconCount() {
        synchronized (memoryCache) {
            return memoryCache.size();
        }
    }

    public boolean isIconPending(String key) {
        return key != null && pendingIconKeys.contains(key);
    }

    public boolean isNamePending(String key) {
        return key != null && pendingNameKeys.contains(key);
    }

    public boolean isDescriptorRegistered(String key) {
        return key != null && descriptors.containsKey(key);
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
            newlyReadyIconsSize.decrementAndGet();
            out.add(k);
        }
        return out;
    }

    public List<String> drainNewlyReadyNames(int maxBatch) {
        List<String> out = new ArrayList<String>(Math.min(maxBatch, 128));
        while (out.size() < maxBatch) {
            String k = newlyReadyNames.poll();
            if (k == null) break;
            newlyReadyNamesSize.decrementAndGet();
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
        if (localizedNames.containsKey(key) || localizedNames.size() >= MAX_LOCALIZED_NAMES) {
            return;
        }
        if (pendingNameQueueSize.get() >= MAX_PENDING_REQUESTS) {
            return;
        }
        long now = System.currentTimeMillis();
        pruneTimestampMapIfFull(nameRequestedAt, now);
        Long prev = nameRequestedAt.get(key);
        if (prev == null || (now - prev.longValue()) > RETRY_COOLDOWN_MS) {
            nameRequestedAt.put(key, Long.valueOf(now));
            if (pendingNameKeys.size() < MAX_PENDING_REQUESTS) {
                pendingNameKeys.add(key);
            }
            pendingNameQueueSize.incrementAndGet();
            pendingNameQueue.add(new IconDescriptor(key, kind, regName, meta));
        }
    }

    public List<IconDescriptor> pollPendingNames(int maxBatch) {
        List<IconDescriptor> out = new ArrayList<IconDescriptor>(maxBatch);
        while (out.size() < maxBatch) {
            IconDescriptor d = pendingNameQueue.poll();
            if (d == null) break;
            pendingNameQueueSize.decrementAndGet();
            if (!localizedNames.containsKey(d.key)) {
                out.add(d);
            } else {
                pendingNameKeys.remove(d.key);
            }
        }
        return out;
    }

    /**
     * Accepts client-uploaded localized names ONLY for keys explicitly requested by the server.
     */
    public void storeLocalizedNamesFromClient(Map<String, String> incoming) {
        if (incoming == null || incoming.isEmpty()) {
            return;
        }
        Map<String, String> accepted = new LinkedHashMap<String, String>();
        for (Map.Entry<String, String> e : incoming.entrySet()) {
            String k = e.getKey();
            String v = e.getValue();
            if (k != null && isNamePending(k) && v != null && !v.trim().isEmpty()) {
                pendingNameKeys.remove(k);
                accepted.put(k, v);
            }
        }
        if (!accepted.isEmpty()) {
            storeLocalizedNames(accepted);
        }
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
                if (!localizedNames.containsKey(k) && localizedNames.size() >= MAX_LOCALIZED_NAMES) {
                    continue;
                }
                String clean = v.trim();
                if (clean.length() > 256) {
                    clean = clean.substring(0, 256);
                }
                String prev = localizedNames.put(k, clean);
                pendingNameKeys.remove(k);
                if (!clean.equals(prev)) {
                    changed = true;
                    if (newlyReadyNamesSize.get() < MAX_PENDING_REQUESTS) {
                        newlyReadyNamesSize.incrementAndGet();
                        newlyReadyNames.add(k);
                    }
                }
            }
        }
        if (changed) {
            saveNames();
        }
    }

    private void loadNames() {
        localizedNames.clear();
        if (namesFile == null) {
            return;
        }
        try {
            Map<String, String> loaded = AtomicJsonStore.readJsonWithFallback(
                namesFile,
                new TypeToken<Map<String, String>>() {}.getType(),
                GSON);
            if (loaded != null) {
                int count = 0;
                for (Map.Entry<String, String> e : loaded.entrySet()) {
                    if (count >= MAX_LOCALIZED_NAMES) break;
                    if (e.getKey() != null && e.getValue() != null) {
                        localizedNames.put(e.getKey(), e.getValue());
                        count++;
                    }
                }
            }
        } catch (Exception e) {
            if (log != null) {
                log.debug("Failed to load griddeck-names.json", e);
            }
        }
    }

    private synchronized void saveNames() {
        if (namesFile == null) return;
        try {
            AtomicJsonStore.writeJsonAtomic(namesFile, new HashMap<String, String>(localizedNames), GSON, true);
        } catch (Exception e) {
            if (log != null) {
                log.debug("Failed to save griddeck-names.json", e);
            }
        }
    }

    @Override
    public void registerIconDescriptor(String key, String kind, String regName, int meta) {
        if (key == null || key.isEmpty() || regName == null || regName.isEmpty()) {
            return;
        }
        if (!descriptors.containsKey(key) && descriptors.size() < MAX_DESCRIPTORS) {
            descriptors.put(key, new IconDescriptor(key, kind, regName, meta));
        }
    }

    @Override
    public boolean hasCachedIcon(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        synchronized (memoryCache) {
            if (memoryCache.containsKey(key)) {
                return true;
            }
        }
        File disk = fileForKey(key);
        return disk != null && disk.isFile() && disk.length() > 16;
    }

    /**
     * Returns cached PNG for {@code key}, or enqueues a client render request ONLY if {@code key}
     * was previously registered in {@code descriptors} (never enqueues arbitrary forged keys).
     */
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
                    CachedIcon loaded = new CachedIcon(bytes, "\"" + CoreCryptoUtil.sha256Short(bytes) + "\"");
                    memoryCache.put(key, loaded);
                    return loaded;
                }
            } catch (Exception ignored) {}
        }

        // Strict descriptor-only enqueue: reject arbitrary client-forged keys
        IconDescriptor desc = descriptors.get(key);
        if (desc != null && pendingQueueSize.get() < MAX_PENDING_REQUESTS) {
            long now = System.currentTimeMillis();
            pruneTimestampMapIfFull(requestedAt, now);
            Long prev = requestedAt.get(key);
            if (prev == null || (now - prev.longValue()) > RETRY_COOLDOWN_MS) {
                requestedAt.put(key, Long.valueOf(now));
                if (pendingIconKeys.size() < MAX_PENDING_REQUESTS) {
                    pendingIconKeys.add(key);
                }
                pendingQueueSize.incrementAndGet();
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
            pendingQueueSize.decrementAndGet();
            if (memoryCache.get(d.key) == null) {
                out.add(d);
            } else {
                pendingIconKeys.remove(d.key);
            }
        }
        return out;
    }

    /**
     * Accepts a client-uploaded PNG ONLY if the key was previously requested by the server.
     */
    public boolean storePngFromClient(String key, byte[] pngBytes) {
        if (!isIconPending(key)) {
            return false;
        }
        pendingIconKeys.remove(key);
        return storePng(key, pngBytes);
    }

    public boolean storePng(String key, byte[] pngBytes) {
        if (key == null || key.isEmpty() || !isValidPng(pngBytes) || pngBytes.length > MAX_PNG_BYTES) {
            return false;
        }
        CachedIcon icon = new CachedIcon(pngBytes, "\"" + CoreCryptoUtil.sha256Short(pngBytes) + "\"");
        memoryCache.put(key, icon);
        pendingIconKeys.remove(key);
        if (newlyReadyIconsSize.get() < MAX_PENDING_REQUESTS) {
            newlyReadyIconsSize.incrementAndGet();
            newlyReadyIcons.add(key);
        }
        File disk = fileForKey(key);
        if (disk != null) {
            synchronized (diskCounterLock) {
                try {
                    boolean existed = disk.isFile();
                    long prevLen = existed ? disk.length() : 0L;
                    AtomicJsonStore.writeBytesAtomic(disk, pngBytes, false);
                    if (!existed) {
                        diskIconCount.incrementAndGet();
                        diskIconBytes.addAndGet(pngBytes.length);
                    } else {
                        diskIconBytes.addAndGet(pngBytes.length - prevLen);
                    }
                } catch (Exception e) {
                    if (log != null) {
                        log.debug("Failed to persist icon " + key, e);
                    }
                }
            }
        }
        return true;
    }

    private File fileForKey(String key) {
        if (cacheDir == null) {
            return null;
        }
        return new File(cacheDir, CoreCryptoUtil.sha256Short(key.getBytes(StandardCharsets.UTF_8)) + ".png");
    }

    /**
     * O(1) cache telemetry snapshot (zero filesystem directory scans).
     */
    public Map<String, Object> getStats() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("memoryIcons", Integer.valueOf(memoryIconCount()));
        m.put("diskIcons", Integer.valueOf(Math.max(0, diskIconCount.get())));
        m.put("diskBytes", Long.valueOf(Math.max(0L, diskIconBytes.get())));
        m.put("registeredDescriptors", Integer.valueOf(descriptors.size()));
        m.put("localizedNames", Integer.valueOf(localizedNameCount()));
        m.put("langTranslations", Integer.valueOf(langService.size()));
        m.put("langFingerprint", langService.getSyncedFingerprint());
        m.put("pendingIconQueue", Integer.valueOf(Math.max(0, pendingQueueSize.get())));
        m.put("pendingNameQueue", Integer.valueOf(Math.max(0, pendingNameQueueSize.get())));
        m.put("cacheDir", cacheDir != null ? cacheDir.getAbsolutePath() : "");
        return m;
    }

    public synchronized int clearIconCache() {
        int removed = memoryIconCount();
        memoryCache.clear();
        requestedAt.clear();
        pendingIconKeys.clear();
        pendingQueue.clear();
        pendingQueueSize.set(0);
        int diskRemoved = 0;
        synchronized (diskCounterLock) {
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
            diskIconCount.set(0);
            diskIconBytes.set(0L);
        }
        return Math.max(removed, diskRemoved);
    }

    public synchronized int clearNameCache() {
        int removed = localizedNames.size();
        localizedNames.clear();
        nameRequestedAt.clear();
        pendingNameKeys.clear();
        pendingNameQueue.clear();
        pendingNameQueueSize.set(0);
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
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return false;
        }
    }

    private static void pruneTimestampMapIfFull(Map<String, Long> map, long now) {
        if (map.size() < MAX_PENDING_REQUESTS) {
            return;
        }
        Iterator<Map.Entry<String, Long>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            Long ts = it.next().getValue();
            if (ts == null || (now - ts.longValue()) > RETRY_COOLDOWN_MS) {
                it.remove();
            }
        }
        if (map.size() >= MAX_PENDING_REQUESTS) {
            map.clear();
        }
    }

    private static boolean isValidPng(byte[] b) {
        return b != null && b.length > 16
            && (b[0] & 0xff) == 0x89 && b[1] == 0x50 && b[2] == 0x4E && b[3] == 0x47;
    }
}
