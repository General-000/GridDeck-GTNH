package com.general000.griddeck.core.asset;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.apache.logging.log4j.Logger;

/**
 * Server-side persisted {@code zh_CN} localization dictionary for Dedicated Servers.
 *
 * <p>Layered priority (lowest to highest):
 * <ol>
 *   <li>Server {@code mods/*.jar} embedded {@code assets/&#42;/lang/zh_CN.lang} (instant baseline before any player joins)</li>
 *   <li>Server {@code config/txloader/**&#47;zh_CN.lang} (if present)</li>
 *   <li>Server {@code config/griddeck/lang/*.lang} (admin drop-in overrides)</li>
 *   <li>Persisted client-synced bundle {@code config/griddeck-lang-zh_cn.gz} (full GTNH txloader + BQ 4,085 quests + GT5U)</li>
 * </ol>
 *
 * <p>Strictly pure JDK + Log4j (zero mod/client imports) so {@code verifyCoreBoundary} remains clean.
 */
public final class LangTranslationService {

    public static final int MAX_UPLOAD_CHUNKS = 384;
    public static final int MAX_UPLOAD_COMPRESSED_BYTES = 8 * 1024 * 1024;
    private static final int MAX_JAR_LANG_BYTES = 8 * 1024 * 1024;
    private static final String HEADER_PREFIX = "#griddeck-sha256=";

    private static final class PendingUpload {
        final int transferId;
        final String fingerprint;
        final int totalChunks;
        final byte[][] chunks;
        int receivedCount;
        int totalBytes;
        long lastUpdatedMs;

        PendingUpload(int transferId, String fingerprint, int totalChunks) {
            this.transferId = transferId;
            this.fingerprint = fingerprint;
            this.totalChunks = totalChunks;
            this.chunks = new byte[totalChunks][];
            this.lastUpdatedMs = System.currentTimeMillis();
        }
    }

    private final Logger log;
    private final Map<String, String> translations = new ConcurrentHashMap<String, String>();
    private final Map<String, PendingUpload> uploads = new ConcurrentHashMap<String, PendingUpload>();

    private File configDir;
    private File bundleFile;
    private volatile String syncedFingerprint = "";
    private volatile Runnable onUpdatedListener;

    public LangTranslationService(Logger log) {
        this.log = log;
    }

    public void setOnUpdatedListener(Runnable listener) {
        this.onUpdatedListener = listener;
    }

    public synchronized void init(File configDir) {
        this.configDir = configDir;
        this.bundleFile = new File(configDir, "griddeck-lang-zh_cn.gz");
        translations.clear();
        syncedFingerprint = "";

        long t0 = System.currentTimeMillis();
        int fromMods = loadFromServerMods(configDir);
        int fromTx = loadFromDirectoryRecursive(new File(configDir, "txloader"), false);
        int fromCustom = loadFromDirectoryRecursive(new File(configDir, "griddeck/lang"), true);
        int fromBundle = loadPersistedBundle();

        long elapsed = System.currentTimeMillis() - t0;
        log.info("[GridDeck] zh_CN lang dictionary initialized in {}ms: total={} (mods={}, txloader={}, custom={}, syncedBundle={}, fp={})",
            Long.valueOf(elapsed), Integer.valueOf(translations.size()),
            Integer.valueOf(fromMods), Integer.valueOf(fromTx),
            Integer.valueOf(fromCustom), Integer.valueOf(fromBundle),
            syncedFingerprint.isEmpty() ? "none" : syncedFingerprint.substring(0, Math.min(10, syncedFingerprint.length())));
    }

    public String translate(String key) {
        if (key == null || key.isEmpty()) {
            return null;
        }
        return translations.get(key);
    }

    public int size() {
        return translations.size();
    }

    public String getSyncedFingerprint() {
        return syncedFingerprint;
    }

    public synchronized void putAllForTest(Map<String, String> entries, String fingerprint) {
        if (entries != null) {
            for (Map.Entry<String, String> e : entries.entrySet()) {
                if (e.getKey() != null && !e.getKey().isEmpty() && e.getValue() != null && !e.getValue().isEmpty()) {
                    translations.put(e.getKey(), e.getValue());
                }
            }
        }
        if (fingerprint != null) {
            syncedFingerprint = fingerprint;
        }
    }

    /**
     * Reassembles a chunked GZIP UTF-8 {@code .lang} upload from a connected Minecraft client.
     * Returns {@code true} if the full bundle completed and updated the server dictionary.
     */
    public synchronized boolean receiveChunk(String senderKey, int transferId, String fingerprint,
        int chunkIndex, int totalChunks, byte[] data) {
        if (senderKey == null || senderKey.isEmpty() || data == null) {
            return false;
        }
        if (totalChunks <= 0 || totalChunks > MAX_UPLOAD_CHUNKS || chunkIndex < 0 || chunkIndex >= totalChunks) {
            return false;
        }
        if (data.length > 32768) {
            return false;
        }
        String fp = fingerprint == null ? "" : fingerprint.trim();
        if (!fp.isEmpty() && fp.equals(syncedFingerprint) && !translations.isEmpty()) {
            return false;
        }

        PendingUpload pending = uploads.get(senderKey);
        if (pending == null || pending.transferId != transferId || pending.totalChunks != totalChunks) {
            pending = new PendingUpload(transferId, fp, totalChunks);
            uploads.put(senderKey, pending);
        }
        if (pending.chunks[chunkIndex] == null) {
            if (pending.totalBytes + data.length > MAX_UPLOAD_COMPRESSED_BYTES) {
                uploads.remove(senderKey);
                log.warn("[GridDeck] Rejected oversized client lang upload from {}", senderKey);
                return false;
            }
            pending.chunks[chunkIndex] = data;
            pending.receivedCount++;
            pending.totalBytes += data.length;
        }
        pending.lastUpdatedMs = System.currentTimeMillis();

        if (pending.receivedCount < pending.totalChunks) {
            return false;
        }

        uploads.remove(senderKey);
        ByteArrayOutputStream combined = new ByteArrayOutputStream(pending.totalBytes);
        for (int i = 0; i < pending.totalChunks; i++) {
            if (pending.chunks[i] == null) {
                return false;
            }
            combined.write(pending.chunks[i], 0, pending.chunks[i].length);
        }
        byte[] gzBytes = combined.toByteArray();
        return applyClientBundle(gzBytes, fp);
    }

    public synchronized boolean applyClientBundle(byte[] gzBytes, String fingerprint) {
        if (gzBytes == null || gzBytes.length < 4 || gzBytes.length > MAX_UPLOAD_COMPRESSED_BYTES) {
            return false;
        }
        int loaded = 0;
        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(gzBytes))) {
            loaded = parseLangStream(gis, translations, false);
        } catch (Exception e) {
            log.warn("[GridDeck] Failed to decompress client zh_CN lang bundle: {}", e.getMessage());
            return false;
        }
        if (loaded <= 0) {
            return false;
        }
        String effectiveFp = (fingerprint != null && !fingerprint.isEmpty())
            ? fingerprint : sha256Hex(gzBytes);
        syncedFingerprint = effectiveFp;
        persistBundle(gzBytes, effectiveFp);
        log.info("[GridDeck] Applied client zh_CN lang bundle: +{} entries (total={}, fp={})",
            Integer.valueOf(loaded), Integer.valueOf(translations.size()),
            effectiveFp.substring(0, Math.min(10, effectiveFp.length())));
        Runnable listener = onUpdatedListener;
        if (listener != null) {
            try {
                listener.run();
            } catch (Throwable ignored) {}
        }
        return true;
    }

    private void persistBundle(byte[] rawGzBytes, String fingerprint) {
        if (bundleFile == null) {
            return;
        }
        File parent = bundleFile.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        File tmp = new File(bundleFile.getParentFile(), bundleFile.getName() + ".tmp");
        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(rawGzBytes));
             GZIPOutputStream gos = new GZIPOutputStream(new FileOutputStream(tmp))) {
            byte[] header = (HEADER_PREFIX + fingerprint + "\n").getBytes(StandardCharsets.UTF_8);
            gos.write(header);
            byte[] buf = new byte[8192];
            int n;
            while ((n = gis.read(buf)) >= 0) {
                gos.write(buf, 0, n);
            }
            gos.finish();
        } catch (Exception e) {
            log.warn("[GridDeck] Failed to persist griddeck-lang-zh_cn.gz: {}", e.getMessage());
            tmp.delete();
            return;
        }
        if (bundleFile.exists()) {
            bundleFile.delete();
        }
        if (!tmp.renameTo(bundleFile)) {
            tmp.delete();
        }
    }

    private int loadPersistedBundle() {
        if (bundleFile == null || !bundleFile.isFile() || bundleFile.length() < 8) {
            return 0;
        }
        try (GZIPInputStream gis = new GZIPInputStream(new FileInputStream(bundleFile))) {
            return parseLangStream(gis, translations, true);
        } catch (Exception e) {
            log.warn("[GridDeck] Failed to load persisted griddeck-lang-zh_cn.gz: {}", e.getMessage());
            return 0;
        }
    }

    private int loadFromServerMods(File cfgDir) {
        if (cfgDir == null) {
            return 0;
        }
        File serverRoot = cfgDir.getParentFile();
        if (serverRoot == null) {
            return 0;
        }
        File modsDir = new File(serverRoot, "mods");
        if (!modsDir.isDirectory()) {
            return 0;
        }
        File[] files = modsDir.listFiles();
        if (files == null) {
            return 0;
        }
        int total = 0;
        for (File f : files) {
            if (!f.isFile()) continue;
            String lower = f.getName().toLowerCase(Locale.ROOT);
            if (!lower.endsWith(".jar") && !lower.endsWith(".zip")) continue;
            total += loadZhFromJar(f);
        }
        return total;
    }

    private int loadZhFromJar(File jarFile) {
        int count = 0;
        ZipFile zf = null;
        try {
            zf = new ZipFile(jarFile, StandardCharsets.UTF_8);
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String name = entry.getName().toLowerCase(Locale.ROOT);
                if (name.startsWith("assets/") && (name.endsWith("/lang/zh_cn.lang") || name.endsWith("/lang/zh_cn.properties"))) {
                    if (entry.getSize() > MAX_JAR_LANG_BYTES) continue;
                    try (InputStream is = zf.getInputStream(entry)) {
                        count += parseLangStream(is, translations, false);
                    } catch (Exception ignored) {}
                }
            }
        } catch (Exception ignored) {
            // Skip malformed jars silently
        } finally {
            if (zf != null) {
                try { zf.close(); } catch (IOException ignored) {}
            }
        }
        return count;
    }

    private int loadFromDirectoryRecursive(File dir, boolean acceptAnyLangFile) {
        if (dir == null || !dir.isDirectory()) {
            return 0;
        }
        int total = 0;
        File[] children = dir.listFiles();
        if (children == null) {
            return 0;
        }
        for (File child : children) {
            if (child.isDirectory()) {
                total += loadFromDirectoryRecursive(child, acceptAnyLangFile);
            } else if (child.isFile()) {
                String lower = child.getName().toLowerCase(Locale.ROOT);
                boolean match = acceptAnyLangFile
                    ? lower.endsWith(".lang")
                    : ("zh_cn.lang".equals(lower));
                if (match && child.length() <= MAX_JAR_LANG_BYTES) {
                    try (FileInputStream fis = new FileInputStream(child)) {
                        total += parseLangStream(fis, translations, false);
                    } catch (Exception ignored) {}
                }
            }
        }
        return total;
    }

    private int parseLangStream(InputStream is, Map<String, String> target, boolean captureHeaderFingerprint)
        throws IOException {
        int count = 0;
        BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
        String line;
        boolean firstLine = true;
        while ((line = br.readLine()) != null) {
            if (firstLine) {
                firstLine = false;
                if (line.length() > 0 && line.charAt(0) == '\uFEFF') {
                    line = line.substring(1);
                }
                if (captureHeaderFingerprint && line.startsWith(HEADER_PREFIX)) {
                    syncedFingerprint = line.substring(HEADER_PREFIX.length()).trim();
                    continue;
                }
            }
            if (line.isEmpty()) continue;
            char c0 = line.charAt(0);
            if (c0 == '#' || c0 == '/') continue;
            int eq = line.indexOf('=');
            if (eq <= 0 || eq >= line.length() - 1) continue;
            String k = line.substring(0, eq).trim();
            String v = line.substring(eq + 1);
            if (!k.isEmpty() && !v.isEmpty()) {
                target.put(k, v);
                count++;
            }
        }
        return count;
    }

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(64);
            for (int i = 0; i < d.length; i++) {
                sb.append(String.format("%02x", d[i] & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(java.util.Arrays.hashCode(data));
        }
    }
}
