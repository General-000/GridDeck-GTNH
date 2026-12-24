package com.general000.griddeck.core.asset;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.util.AtomicJsonStore;
import com.general000.griddeck.core.util.CoreCryptoUtil;

/**
 * Server-side persisted {@code zh_CN} localization dictionary for Dedicated Servers.
 *
 * <p>Decompression safety: every {@link GZIPInputStream} and JAR entry is wrapped in a strict
 * {@link BoundedInputStream} (max 16 MiB decompressed, max 250,000 entries, max 4 KiB per line),
 * abandoned uploads expire after 60s, and disk persistence uses {@link AtomicJsonStore}.
 */
public final class LangTranslationService {

    public static final int MAX_UPLOAD_CHUNKS = 384;
    public static final int MAX_UPLOAD_COMPRESSED_BYTES = 8 * 1024 * 1024;
    public static final int MAX_DECOMPRESSED_BYTES = 16 * 1024 * 1024;
    public static final int MAX_ENTRIES = 250_000;
    public static final int MAX_LINE_LENGTH = 4096;
    private static final int MAX_JAR_LANG_BYTES = 8 * 1024 * 1024;
    private static final long UPLOAD_STALE_MS = 60_000L;
    private static final long SYNC_AUTH_TTL_MS = 120_000L;
    private static final int MAX_CONCURRENT_UPLOADS = 32;
    private static final String HEADER_PREFIX = "#griddeck-sha256=";

    /**
     * Streaming byte-cap wrapper defending against GZIP / ZIP decompression bombs.
     */
    static final class BoundedInputStream extends FilterInputStream {
        private final long maxBytes;
        private long totalRead;

        BoundedInputStream(InputStream in, long maxBytes) {
            super(in);
            this.maxBytes = Math.max(1L, maxBytes);
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) {
                totalRead++;
                if (totalRead > maxBytes) {
                    throw new IOException("Decompressed stream exceeds safety cap (" + maxBytes + " bytes)");
                }
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) {
                totalRead += n;
                if (totalRead > maxBytes) {
                    throw new IOException("Decompressed stream exceeds safety cap (" + maxBytes + " bytes)");
                }
            }
            return n;
        }
    }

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
    private final Map<String, Long> authorizedUploaders = new ConcurrentHashMap<String, Long>();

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

    /**
     * Authorizes a specific player to upload a {@code zh_CN} dictionary following a server-initiated
     * {@code PacketLangSyncCheck} handshake (valid for 120s).
     */
    public void authorizeLangUpload(String playerName) {
        if (playerName == null || playerName.trim().isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (authorizedUploaders.size() > 256) {
            Iterator<Map.Entry<String, Long>> it = authorizedUploaders.entrySet().iterator();
            while (it.hasNext()) {
                if (now > it.next().getValue().longValue()) {
                    it.remove();
                }
            }
        }
        authorizedUploaders.put(playerName.trim().toLowerCase(Locale.ROOT), Long.valueOf(now + SYNC_AUTH_TTL_MS));
    }

    public boolean isLangUploadAuthorized(String playerName) {
        if (playerName == null || playerName.trim().isEmpty()) {
            return false;
        }
        String key = playerName.trim().toLowerCase(Locale.ROOT);
        Long expires = authorizedUploaders.get(key);
        if (expires == null) {
            return false;
        }
        if (System.currentTimeMillis() > expires.longValue()) {
            authorizedUploaders.remove(key, expires);
            return false;
        }
        return true;
    }

    public synchronized void init(File configDir) {
        this.configDir = configDir;
        this.bundleFile = new File(configDir, "griddeck-lang-zh_cn.gz");
        translations.clear();
        uploads.clear();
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

    public int activePendingUploads() {
        evictStaleUploads(System.currentTimeMillis());
        return uploads.size();
    }

    public synchronized void putAllForTest(Map<String, String> entries, String fingerprint) {
        if (entries != null) {
            for (Map.Entry<String, String> e : entries.entrySet()) {
                if (translations.size() >= MAX_ENTRIES) break;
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
     * Evicts abandoned uploads older than 60s and returns {@code true} if the full bundle updated the dictionary.
     */
    public synchronized boolean receiveChunk(String senderKey, int transferId, String fingerprint,
        int chunkIndex, int totalChunks, byte[] data) {
        long now = System.currentTimeMillis();
        evictStaleUploads(now);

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
            if (pending == null && uploads.size() >= MAX_CONCURRENT_UPLOADS) {
                return false;
            }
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
        pending.lastUpdatedMs = now;

        if (pending.receivedCount < pending.totalChunks) {
            return false;
        }

        uploads.remove(senderKey);
        authorizedUploaders.remove(senderKey.trim().toLowerCase(Locale.ROOT));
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
        Map<String, String> staged = new java.util.LinkedHashMap<String, String>();
        int loaded;
        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(gzBytes));
             InputStream bounded = new BoundedInputStream(gis, MAX_DECOMPRESSED_BYTES)) {
            loaded = parseLangStream(bounded, staged, false, true);
        } catch (Exception e) {
            log.warn("[GridDeck] Rejected invalid/oversized client zh_CN lang bundle: {}", e.getMessage());
            return false;
        }
        if (loaded <= 0 || staged.isEmpty()) {
            return false;
        }
        for (Map.Entry<String, String> e : staged.entrySet()) {
            if (!translations.containsKey(e.getKey()) && translations.size() >= MAX_ENTRIES) {
                break;
            }
            translations.put(e.getKey(), e.getValue());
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
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
        }
        return true;
    }

    private void evictStaleUploads(long now) {
        Iterator<Map.Entry<String, PendingUpload>> it = uploads.entrySet().iterator();
        while (it.hasNext()) {
            PendingUpload u = it.next().getValue();
            if (u == null || (now - u.lastUpdatedMs) > UPLOAD_STALE_MS) {
                it.remove();
            }
        }
    }

    private void persistBundle(byte[] rawGzBytes, String fingerprint) {
        if (bundleFile == null) {
            return;
        }
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(rawGzBytes.length + 128, MAX_UPLOAD_COMPRESSED_BYTES));
            try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(rawGzBytes));
                 InputStream bounded = new BoundedInputStream(gis, MAX_DECOMPRESSED_BYTES);
                 GZIPOutputStream gos = new GZIPOutputStream(bos)) {
                byte[] header = (HEADER_PREFIX + fingerprint + "\n").getBytes(StandardCharsets.UTF_8);
                gos.write(header);
                byte[] buf = new byte[8192];
                int n;
                while ((n = bounded.read(buf)) >= 0) {
                    gos.write(buf, 0, n);
                }
                gos.finish();
            }
            AtomicJsonStore.writeBytesAtomic(bundleFile, bos.toByteArray(), false);
        } catch (Exception e) {
            log.warn("[GridDeck] Failed to persist griddeck-lang-zh_cn.gz: {}", e.getMessage());
        }
    }

    private int loadPersistedBundle() {
        if (bundleFile == null || !bundleFile.isFile() || bundleFile.length() < 8) {
            return 0;
        }
        try (GZIPInputStream gis = new GZIPInputStream(new FileInputStream(bundleFile));
             InputStream bounded = new BoundedInputStream(gis, MAX_DECOMPRESSED_BYTES)) {
            return parseLangStream(bounded, translations, true);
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
                    try (InputStream is = new BoundedInputStream(zf.getInputStream(entry), MAX_DECOMPRESSED_BYTES)) {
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
                    try (InputStream fis = new BoundedInputStream(new FileInputStream(child), MAX_DECOMPRESSED_BYTES)) {
                        total += parseLangStream(fis, translations, false);
                    } catch (Exception ignored) {}
                }
            }
        }
        return total;
    }

    private int parseLangStream(InputStream is, Map<String, String> target, boolean captureHeaderFingerprint)
        throws IOException {
        return parseLangStream(is, target, captureHeaderFingerprint, false);
    }

    /**
     * Parses a UTF-8 {@code .lang} stream with strict per-line length cap ({@value #MAX_LINE_LENGTH} chars)
     * and maximum entry count ({@value #MAX_ENTRIES}) to defend against unbounded line or key-table OOMs.
     */
    private int parseLangStream(InputStream is, Map<String, String> target, boolean captureHeaderFingerprint,
        boolean strictRejectOnEntryOverflow) throws IOException {
        int count = 0;
        InputStreamReader reader = new InputStreamReader(is, StandardCharsets.UTF_8);
        StringBuilder lineBuf = new StringBuilder(256);
        boolean firstLine = true;
        boolean skipRestOfLongLine = false;
        int ch;
        while ((ch = reader.read()) != -1) {
            if (ch == '\r') {
                continue;
            }
            if (ch == '\n') {
                if (!skipRestOfLongLine) {
                    if (processParsedLine(lineBuf.toString(), target, captureHeaderFingerprint, firstLine)) {
                        count++;
                        if (count > MAX_ENTRIES || target.size() > MAX_ENTRIES) {
                            if (strictRejectOnEntryOverflow) {
                                throw new IOException("Lang stream exceeds maximum entry cap (" + MAX_ENTRIES + ")");
                            }
                            return count;
                        }
                        if (!strictRejectOnEntryOverflow && (count >= MAX_ENTRIES || target.size() >= MAX_ENTRIES)) {
                            return count;
                        }
                    }
                }
                firstLine = false;
                lineBuf.setLength(0);
                skipRestOfLongLine = false;
                continue;
            }
            if (!skipRestOfLongLine) {
                if (lineBuf.length() >= MAX_LINE_LENGTH) {
                    skipRestOfLongLine = true;
                    lineBuf.setLength(0);
                } else {
                    lineBuf.append((char) ch);
                }
            }
        }
        if (!skipRestOfLongLine && lineBuf.length() > 0) {
            if (processParsedLine(lineBuf.toString(), target, captureHeaderFingerprint, firstLine)) {
                count++;
                if (strictRejectOnEntryOverflow && (count > MAX_ENTRIES || target.size() > MAX_ENTRIES)) {
                    throw new IOException("Lang stream exceeds maximum entry cap (" + MAX_ENTRIES + ")");
                }
            }
        }
        return count;
    }

    private boolean processParsedLine(String line, Map<String, String> target,
        boolean captureHeaderFingerprint, boolean firstLine) {
        if (firstLine) {
            if (line.length() > 0 && line.charAt(0) == '\uFEFF') {
                line = line.substring(1);
            }
            if (captureHeaderFingerprint && line.startsWith(HEADER_PREFIX)) {
                syncedFingerprint = line.substring(HEADER_PREFIX.length()).trim();
                return false;
            }
        }
        if (line.isEmpty()) {
            return false;
        }
        char c0 = line.charAt(0);
        if (c0 == '#' || c0 == '/') {
            return false;
        }
        int eq = line.indexOf('=');
        if (eq <= 0 || eq >= line.length() - 1) {
            return false;
        }
        String k = line.substring(0, eq).trim();
        String v = line.substring(eq + 1);
        if (k.isEmpty() || v.isEmpty()) {
            return false;
        }
        if (!target.containsKey(k) && target.size() >= MAX_ENTRIES) {
            return false;
        }
        target.put(k, v);
        return true;
    }

    public static String sha256Hex(byte[] data) {
        return CoreCryptoUtil.sha256Hex(data);
    }
}
