package com.general000.griddeck.client.icon;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.Language;
import net.minecraft.client.resources.LanguageManager;

import com.general000.griddeck.GridDeckMod;
import com.general000.griddeck.core.asset.IconSyncNetwork;
import com.general000.griddeck.core.asset.LangTranslationService;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Client-side background harvester & chunked uploader for GTNH {@code zh_CN} translations.
 *
 * <p>Collects translations without ever stalling the render thread:
 * <ol>
 *   <li>Active Minecraft client {@code Locale} properties map (when client language is Chinese)</li>
 *   <li>Client {@code GregTech.lang} (Forge config {@code S:key=value} entries)</li>
 *   <li>Client {@code config/txloader/forceload/**&#47;zh_CN.lang} (all 278 GTNH 2.9.0 Chinese packs,
 *       including all 4,085 BetterQuesting quests, GT5U recipe maps, fluids, AE2, Thaumcraft)</li>
 * </ol>
 *
 * <p>Compresses the merged UTF-8 table with GZIP (~1.5 MB), checks its SHA-256 fingerprint against the
 * server's persisted copy, and streams 22 KiB chunks smoothly (4 chunks per client tick) only when needed.
 */
@SideOnly(Side.CLIENT)
public final class ClientLangSyncer {

    private static final int CHUNK_BYTES = 22_000;
    private static final int MAX_CHUNKS_PER_TICK = 4;

    public static final ClientLangSyncer INSTANCE = new ClientLangSyncer();

    private final AtomicBoolean building = new AtomicBoolean(false);
    private final AtomicInteger transferCounter = new AtomicInteger(1);
    private final ConcurrentLinkedQueue<IconSyncNetwork.PacketUploadLangChunk> outgoingChunks =
        new ConcurrentLinkedQueue<IconSyncNetwork.PacketUploadLangChunk>();

    private volatile byte[] cachedBundleGz;
    private volatile String cachedFingerprint = "";

    private ClientLangSyncer() {}

    public void onServerCheck(final String serverFingerprint, final boolean force) {
        if (!building.compareAndSet(false, true)) {
            return;
        }
        final Minecraft mc = Minecraft.getMinecraft();
        final File mcDataDir = (mc != null && mc.mcDataDir != null) ? mc.mcDataDir : new File(".");
        final Map<String, String> liveLocaleCopy = captureLiveChineseLocaleSnapshot(mc);

        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    buildAndQueue(mcDataDir, liveLocaleCopy, serverFingerprint, force);
                } catch (Throwable t) {
                    GridDeckMod.LOG.warn("[GridDeck] Client zh_CN lang sync failed: {}", t.getMessage());
                } finally {
                    building.set(false);
                }
            }
        }, "GridDeck-ClientLangSync");
        worker.setDaemon(true);
        worker.start();
    }

    public void resetOnDisconnect() {
        outgoingChunks.clear();
    }

    public void drainOutgoingChunks() {
        if (outgoingChunks.isEmpty()) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.theWorld == null || mc.thePlayer == null) {
            outgoingChunks.clear();
            return;
        }
        int sent = 0;
        while (sent < MAX_CHUNKS_PER_TICK) {
            IconSyncNetwork.PacketUploadLangChunk pkt = outgoingChunks.poll();
            if (pkt == null) {
                break;
            }
            IconSyncNetwork.CHANNEL.sendToServer(pkt);
            sent++;
        }
    }

    private void buildAndQueue(File mcDataDir, Map<String, String> liveLocaleCopy,
        String serverFingerprint, boolean force) throws Exception {
        byte[] gz = cachedBundleGz;
        String fp = cachedFingerprint;

        if (gz == null || force) {
            TreeMap<String, String> merged = new TreeMap<String, String>();
            // 1. Live MC Locale snapshot (lowest priority among client sources)
            if (liveLocaleCopy != null && !liveLocaleCopy.isEmpty()) {
                merged.putAll(liveLocaleCopy);
            }
            // 2. Client GregTech.lang (only entries that contain non-ASCII or useful keys not already localized)
            File gtLang = new File(mcDataDir, "GregTech.lang");
            if (gtLang.isFile()) {
                parseGregTechLang(gtLang, merged);
            }
            // 3. Client txloader zh_CN.lang packs (highest priority — full GTNH 2.9.0 Chinese localization)
            File txRoot = new File(mcDataDir, "config/txloader/forceload");
            int txFiles = collectTxLoaderZh(txRoot, merged);
            File txCustom = new File(mcDataDir, "config/txloader/load");
            txFiles += collectTxLoaderZh(txCustom, merged);

            if (merged.isEmpty()) {
                GridDeckMod.LOG.info("[GridDeck] No zh_CN translations found on client to upload.");
                return;
            }

            ByteArrayOutputStream bos = new ByteArrayOutputStream(512 * 1024);
            try (GZIPOutputStream gos = new GZIPOutputStream(bos)) {
                StringBuilder sb = new StringBuilder(65536);
                for (Map.Entry<String, String> e : merged.entrySet()) {
                    String k = e.getKey();
                    String v = e.getValue();
                    if (k == null || k.isEmpty() || v == null || v.isEmpty()) continue;
                    // Normalize embedded newlines so each entry stays single-line
                    if (v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0) {
                        v = v.replace("\r\n", "%n").replace('\n', ' ').replace('\r', ' ');
                    }
                    sb.append(k).append('=').append(v).append('\n');
                    if (sb.length() >= 32768) {
                        gos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                        sb.setLength(0);
                    }
                }
                if (sb.length() > 0) {
                    gos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                }
                gos.finish();
            }

            gz = bos.toByteArray();
            fp = LangTranslationService.sha256Hex(gz);
            cachedBundleGz = gz;
            cachedFingerprint = fp;
            GridDeckMod.LOG.info("[GridDeck] Prepared client zh_CN bundle: {} entries ({} txloader files), {} KiB gzipped, fp={}",
                Integer.valueOf(merged.size()), Integer.valueOf(txFiles),
                Integer.valueOf(gz.length / 1024), fp.substring(0, Math.min(10, fp.length())));
        }

        if (!force && serverFingerprint != null && serverFingerprint.equals(fp)) {
            GridDeckMod.LOG.info("[GridDeck] Dedicated server zh_CN bundle already matches client ({}), skipping upload.",
                fp.substring(0, Math.min(10, fp.length())));
            return;
        }

        if (gz.length > LangTranslationService.MAX_UPLOAD_COMPRESSED_BYTES) {
            GridDeckMod.LOG.warn("[GridDeck] Compressed zh_CN bundle ({} bytes) exceeds cap, skipping upload.",
                Integer.valueOf(gz.length));
            return;
        }

        int totalChunks = (gz.length + CHUNK_BYTES - 1) / CHUNK_BYTES;
        if (totalChunks <= 0 || totalChunks > LangTranslationService.MAX_UPLOAD_CHUNKS) {
            return;
        }
        int tid = transferCounter.getAndIncrement();
        outgoingChunks.clear();
        for (int i = 0; i < totalChunks; i++) {
            int off = i * CHUNK_BYTES;
            int len = Math.min(CHUNK_BYTES, gz.length - off);
            byte[] slice = new byte[len];
            System.arraycopy(gz, off, slice, 0, len);
            outgoingChunks.add(new IconSyncNetwork.PacketUploadLangChunk(tid, fp, i, totalChunks, slice));
        }
        GridDeckMod.LOG.info("[GridDeck] Queued {} chunks ({} KiB) of zh_CN dictionary to upload to server.",
            Integer.valueOf(totalChunks), Integer.valueOf(gz.length / 1024));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> captureLiveChineseLocaleSnapshot(Minecraft mc) {
        Map<String, String> out = new TreeMap<String, String>();
        if (mc == null) {
            return out;
        }
        try {
            LanguageManager lm = mc.getLanguageManager();
            if (lm == null) {
                return out;
            }
            Language cur = lm.getCurrentLanguage();
            String code = cur != null ? cur.getLanguageCode() : "";
            if (code == null || !code.toLowerCase(Locale.ROOT).startsWith("zh")) {
                return out;
            }
            Object localeObj = null;
            for (Field f : LanguageManager.class.getDeclaredFields()) {
                if ("net.minecraft.client.resources.Locale".equals(f.getType().getName())) {
                    f.setAccessible(true);
                    localeObj = f.get(lm);
                    if (localeObj != null) break;
                }
            }
            if (localeObj == null) {
                return out;
            }
            for (Field f : localeObj.getClass().getDeclaredFields()) {
                if (Map.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    Object mapObj = f.get(localeObj);
                    if (mapObj instanceof Map) {
                        Map<?, ?> raw = (Map<?, ?>) mapObj;
                        for (Map.Entry<?, ?> e : raw.entrySet()) {
                            if (e.getKey() instanceof String && e.getValue() instanceof String) {
                                String k = (String) e.getKey();
                                String v = (String) e.getValue();
                                if (!k.isEmpty() && !v.isEmpty()) {
                                    out.put(k, v);
                                }
                            }
                        }
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            GridDeckMod.LOG.debug("[GridDeck] Live locale reflection skipped: {}", t.getMessage());
        }
        return out;
    }

    private static int collectTxLoaderZh(File dir, Map<String, String> out) {
        if (dir == null || !dir.isDirectory()) {
            return 0;
        }
        List<File> found = new ArrayList<File>();
        scanZhFiles(dir, found);
        int parsed = 0;
        for (File f : found) {
            try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                String line;
                boolean first = true;
                while ((line = br.readLine()) != null) {
                    if (first) {
                        first = false;
                        if (line.length() > 0 && line.charAt(0) == '\uFEFF') {
                            line = line.substring(1);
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
                        out.put(k, v);
                    }
                }
                parsed++;
            } catch (Exception ignored) {}
        }
        return parsed;
    }

    private static void scanZhFiles(File dir, List<File> found) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File f : children) {
            if (f.isDirectory()) {
                scanZhFiles(f, found);
            } else if (f.isFile() && "zh_cn.lang".equalsIgnoreCase(f.getName())) {
                found.add(f);
            }
        }
    }

    private static void parseGregTechLang(File file, Map<String, String> out) {
        try (BufferedReader br = new BufferedReader(
            new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                String trimmed = line.trim();
                if (!trimmed.startsWith("S:")) continue;
                int eq = trimmed.indexOf('=');
                if (eq <= 2 || eq >= trimmed.length() - 1) continue;
                String k = trimmed.substring(2, eq).trim();
                if (k.length() >= 2 && k.charAt(0) == '"' && k.charAt(k.length() - 1) == '"') {
                    k = k.substring(1, k.length() - 1);
                }
                String v = trimmed.substring(eq + 1);
                if (!k.isEmpty() && !v.isEmpty() && !out.containsKey(k)) {
                    out.put(k, v);
                }
            }
        } catch (Exception ignored) {}
    }
}
