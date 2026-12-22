package com.general000.griddeck.core.network;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.logging.log4j.Logger;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

/**
 * Core-owned multi-network & player ACL directory.
 * Extensions report discovered networks (AE bridges, RTS command nodes, etc.) strictly through SPI.
 * Enforces conservative health semantics: {@code healthy}, {@code degraded}, {@code failed}, {@code unknown}.
 */
public final class NetworkRegistry {

    private static final long STALE_AFTER_MS = 30_000L;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static final class NetworkConfigRecord {
        public String alias;
        public String owner;
        public List<String> allowedGuests = new ArrayList<String>();
    }

    public static final class NetworkEntry {
        public final String networkId;
        public final String sourceExt;
        public volatile String label;
        public volatile String owner;
        public volatile String rawStatus;
        public volatile long lastCheckedAt;
        public volatile Map<String, Object> evidence = Collections.emptyMap();

        NetworkEntry(String networkId, String sourceExt, String label, String owner) {
            this.networkId = networkId;
            this.sourceExt = sourceExt;
            this.label = label;
            this.owner = owner;
            this.rawStatus = "unknown";
            this.lastCheckedAt = System.currentTimeMillis();
        }
    }

    private final Logger log;
    private final Map<String, NetworkEntry> liveEntries = new ConcurrentHashMap<String, NetworkEntry>();
    private final Map<String, NetworkConfigRecord> persistedConfig = new ConcurrentHashMap<String, NetworkConfigRecord>();
    private File configFile;

    public NetworkRegistry(Logger log) {
        this.log = log;
    }

    public synchronized void init(File configDir) {
        File gdDir = new File(configDir, "griddeck");
        if (!gdDir.exists()) {
            gdDir.mkdirs();
        }
        this.configFile = new File(gdDir, "networks.json");
        loadConfig();
    }

    public void reportNetwork(String sourceExt, String networkId, String label, String owner,
        String status, Map<String, Object> evidence) {
        if (networkId == null || networkId.trim().isEmpty()) {
            return;
        }
        String id = networkId.trim();
        NetworkEntry entry = liveEntries.computeIfAbsent(id, k ->
            new NetworkEntry(k, sourceExt == null ? "core" : sourceExt, label != null ? label : k, owner != null ? owner : ""));
        if (label != null && !label.trim().isEmpty()) {
            entry.label = label.trim();
        }
        if (owner != null && !owner.trim().isEmpty()) {
            entry.owner = owner.trim();
        }
        entry.rawStatus = normalizeStatus(status);
        entry.lastCheckedAt = System.currentTimeMillis();
        entry.evidence = evidence != null
            ? new LinkedHashMap<String, Object>(evidence)
            : Collections.<String, Object>emptyMap();
    }

    public void removeNetwork(String networkId) {
        if (networkId != null) {
            liveEntries.remove(networkId.trim());
        }
    }

    public synchronized void setAlias(String networkId, String alias) {
        if (networkId == null || networkId.trim().isEmpty()) {
            throw new IllegalArgumentException("networkId 不能为空");
        }
        String id = networkId.trim();
        NetworkConfigRecord rec = persistedConfig.computeIfAbsent(id, k -> new NetworkConfigRecord());
        rec.alias = alias == null ? "" : alias.trim();
        NetworkEntry live = liveEntries.get(id);
        if (live != null && !rec.alias.isEmpty()) {
            live.label = rec.alias;
        }
        saveConfig();
    }

    public synchronized void setOwner(String networkId, String owner) {
        if (networkId == null || networkId.trim().isEmpty()) {
            throw new IllegalArgumentException("networkId 不能为空");
        }
        String id = networkId.trim();
        NetworkConfigRecord rec = persistedConfig.computeIfAbsent(id, k -> new NetworkConfigRecord());
        rec.owner = owner == null ? "" : owner.trim();
        NetworkEntry live = liveEntries.get(id);
        if (live != null) {
            live.owner = rec.owner;
        }
        saveConfig();
    }

    public synchronized void setAllowedGuests(String networkId, List<String> guests) {
        if (networkId == null || networkId.trim().isEmpty()) {
            throw new IllegalArgumentException("networkId 不能为空");
        }
        String id = networkId.trim();
        NetworkConfigRecord rec = persistedConfig.computeIfAbsent(id, k -> new NetworkConfigRecord());
        Set<String> cleaned = new LinkedHashSet<String>();
        if (guests != null) {
            for (String g : guests) {
                if (g != null && !g.trim().isEmpty()) {
                    cleaned.add(g.trim());
                }
            }
        }
        rec.allowedGuests = new ArrayList<String>(cleaned);
        saveConfig();
    }

    public int activeNetworkCount() {
        return liveEntries.size();
    }

    public boolean canAccess(String networkId, String username, boolean isOp, String role, String guestOwner) {
        if (isOp) {
            return true;
        }
        NetworkEntry entry = liveEntries.get(networkId);
        NetworkConfigRecord cfg = persistedConfig.get(networkId);
        String effOwner = (cfg != null && cfg.owner != null && !cfg.owner.isEmpty())
            ? cfg.owner : (entry != null ? entry.owner : "");

        if ("GUEST".equalsIgnoreCase(role)) {
            if (cfg != null && cfg.allowedGuests != null) {
                for (String g : cfg.allowedGuests) {
                    if ("*".equals(g) || g.equalsIgnoreCase(username)) {
                        return true;
                    }
                }
            }
            if (guestOwner != null && !guestOwner.isEmpty() && guestOwner.equalsIgnoreCase(effOwner)) {
                return true;
            }
            return effOwner == null || effOwner.isEmpty();
        }

        // Standard owner / authenticated player: access own or unowned shared networks
        if (effOwner == null || effOwner.isEmpty()) {
            return true;
        }
        return effOwner.equalsIgnoreCase(username);
    }

    public List<Map<String, Object>> listNetworksFor(String username, boolean isOp, String role, String guestOwner,
        int maxCount) {
        long now = System.currentTimeMillis();
        List<NetworkEntry> sorted = new ArrayList<NetworkEntry>(liveEntries.values());
        Collections.sort(sorted, new Comparator<NetworkEntry>() {
            @Override
            public int compare(NetworkEntry a, NetworkEntry b) {
                return a.networkId.compareTo(b.networkId);
            }
        });

        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        int limit = maxCount > 0 ? maxCount : 64;
        for (NetworkEntry e : sorted) {
            if (!canAccess(e.networkId, username, isOp, role, guestOwner)) {
                continue;
            }
            NetworkConfigRecord cfg = persistedConfig.get(e.networkId);
            String display = (cfg != null && cfg.alias != null && !cfg.alias.isEmpty()) ? cfg.alias : e.label;
            String effOwner = (cfg != null && cfg.owner != null && !cfg.owner.isEmpty()) ? cfg.owner : e.owner;
            long ageMs = Math.max(0L, now - e.lastCheckedAt);
            boolean stale = ageMs > STALE_AFTER_MS;
            String effectiveStatus = stale ? "unknown" : e.rawStatus;

            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("networkId", e.networkId);
            m.put("sourceExt", e.sourceExt);
            m.put("name", display);
            m.put("owner", effOwner == null ? "" : effOwner);
            m.put("status", effectiveStatus);
            m.put("stale", Boolean.valueOf(stale));
            m.put("lastCheckedAt", Long.valueOf(e.lastCheckedAt));
            m.put("sampleAgeMs", Long.valueOf(ageMs));
            m.put("allowedGuests", cfg != null && cfg.allowedGuests != null
                ? new ArrayList<String>(cfg.allowedGuests) : Collections.<String>emptyList());
            m.put("evidence", e.evidence);
            out.add(m);
            if (out.size() >= limit) {
                break;
            }
        }
        return out;
    }

    private static String normalizeStatus(String raw) {
        if (raw == null) {
            return "unknown";
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if ("healthy".equals(s) || "degraded".equals(s) || "failed".equals(s) || "unknown".equals(s)) {
            return s;
        }
        return "unknown";
    }

    private void loadConfig() {
        persistedConfig.clear();
        if (configFile == null || !configFile.isFile()) {
            return;
        }
        try (InputStreamReader r = new InputStreamReader(new FileInputStream(configFile), StandardCharsets.UTF_8)) {
            Map<String, NetworkConfigRecord> loaded = GSON.fromJson(
                r, new TypeToken<Map<String, NetworkConfigRecord>>() {}.getType());
            if (loaded != null) {
                persistedConfig.putAll(loaded);
            }
        } catch (Exception e) {
            if (log != null) {
                log.warn("[GridDeck] Failed to load networks.json", e);
            }
        }
    }

    private void saveConfig() {
        if (configFile == null) {
            return;
        }
        try {
            File parent = configFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            try (OutputStreamWriter w = new OutputStreamWriter(
                new FileOutputStream(configFile), StandardCharsets.UTF_8)) {
                GSON.toJson(new LinkedHashMap<String, NetworkConfigRecord>(persistedConfig), w);
            }
        } catch (Exception e) {
            if (log != null) {
                log.warn("[GridDeck] Failed to save networks.json", e);
            }
        }
    }
}
