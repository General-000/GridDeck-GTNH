package com.general000.griddeck.core.network;

import java.io.File;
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

import com.general000.griddeck.core.util.AtomicJsonStore;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

/**
 * Core-owned multi-network & player ACL directory with permanent strict multiplayer isolation.
 *
 * <p>Isolation rules:
 * <ul>
 *   <li>OP actors can read/write all networks.</li>
 *   <li>Unowned networks ({@code owner} empty) are OP-only until explicitly assigned.</li>
 *   <li>OWNER actors can access only networks where {@code effOwner.equalsIgnoreCase(username)}.</li>
 *   <li>GUEST actors are strictly read-only ({@code writeAccess == false}) and can read only networks
 *       owned by their {@code guestOwner} or explicitly listing their canonical namespaced identity
 *       ({@code guest:<owner>:<alias>} or {@code <owner>:<alias>}). Bare aliases and un-authorized
 *       wildcards are never matched across owners.</li>
 * </ul>
 */
public final class NetworkRegistry {

    private static final long STALE_AFTER_MS = 30_000L;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static final class NetworkConfigRecord {
        public String alias;
        public String owner;
        public List<String> allowedGuests = new ArrayList<String>();
        public boolean allowWildcardGuest = false;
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
        if (configDir == null) {
            return;
        }
        File gdDir = new File(configDir, "griddeck");
        if (!gdDir.exists()) {
            gdDir.mkdirs();
        }
        this.configFile = new File(gdDir, "networks.json");
        loadConfig();
    }

    public void resetLiveEntries() {
        liveEntries.clear();
    }

    public boolean hasNetwork(String networkId) {
        if (networkId == null || networkId.trim().isEmpty()) {
            return false;
        }
        String id = networkId.trim();
        return liveEntries.containsKey(id) || persistedConfig.containsKey(id);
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

    public synchronized void setAllowWildcardGuest(String networkId, boolean allow) {
        if (networkId == null || networkId.trim().isEmpty()) {
            throw new IllegalArgumentException("networkId 不能为空");
        }
        String id = networkId.trim();
        NetworkConfigRecord rec = persistedConfig.computeIfAbsent(id, k -> new NetworkConfigRecord());
        rec.allowWildcardGuest = allow;
        saveConfig();
    }

    public int activeNetworkCount() {
        return liveEntries.size();
    }

    public boolean canAccess(String networkId, String username, boolean isOp, String role, String guestOwner) {
        return canAccess(networkId, username, isOp, role, guestOwner, false);
    }

    public boolean canAccess(String networkId, String username, boolean isOp, String role, String guestOwner,
        boolean writeAccess) {
        if (isOp) {
            return true;
        }
        if (username == null || username.trim().isEmpty() || networkId == null || networkId.trim().isEmpty()) {
            return false;
        }
        String id = networkId.trim();
        String actor = username.trim();
        NetworkEntry entry = liveEntries.get(id);
        NetworkConfigRecord cfg = persistedConfig.get(id);
        String effOwner = resolveEffectiveOwner(entry, cfg);
        // Permanent strict isolation: unowned networks are OP-only until assigned
        if (effOwner.isEmpty()) {
            return false;
        }

        if ("GUEST".equalsIgnoreCase(role)) {
            if (writeAccess) {
                return false;
            }
            if (guestOwner != null && !guestOwner.trim().isEmpty() && guestOwner.trim().equalsIgnoreCase(effOwner)) {
                return true;
            }
            if (cfg != null) {
                if (cfg.allowWildcardGuest) {
                    return true;
                }
                if (cfg.allowedGuests != null && !cfg.allowedGuests.isEmpty()) {
                    String ownerAliasForm = actor.regionMatches(true, 0, "guest:", 0, 6)
                        ? actor.substring(6) : null;
                    for (String allowed : cfg.allowedGuests) {
                        if (allowed == null) continue;
                        String g = allowed.trim();
                        if (g.isEmpty() || "*".equals(g)) {
                            // Wildcard "*" requires explicit OP allowWildcardGuest flag
                            continue;
                        }
                        // Require namespaced identity (guest:<owner>:<alias> or <owner>:<alias>) so bare aliases
                        // cannot collide across owners.
                        if (g.indexOf(':') < 0) {
                            continue;
                        }
                        if (g.equalsIgnoreCase(actor)) {
                            return true;
                        }
                        if (ownerAliasForm != null && g.equalsIgnoreCase(ownerAliasForm)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }

        // OWNER: strictly own networks only
        return effOwner.equalsIgnoreCase(actor);
    }

    public Set<String> listAccessibleNetworkIds(String username, boolean isOp, String role, String guestOwner) {
        Set<String> out = new LinkedHashSet<String>();
        for (String id : liveEntries.keySet()) {
            if (canAccess(id, username, isOp, role, guestOwner, false)) {
                out.add(id);
            }
        }
        return Collections.unmodifiableSet(out);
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
            if (!canAccess(e.networkId, username, isOp, role, guestOwner, false)) {
                continue;
            }
            NetworkConfigRecord cfg = persistedConfig.get(e.networkId);
            String display = (cfg != null && cfg.alias != null && !cfg.alias.isEmpty()) ? cfg.alias : e.label;
            String effOwner = resolveEffectiveOwner(e, cfg);
            long ageMs = Math.max(0L, now - e.lastCheckedAt);
            boolean stale = ageMs > STALE_AFTER_MS;
            String effectiveStatus = stale ? "unknown" : e.rawStatus;

            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("networkId", e.networkId);
            m.put("sourceExt", e.sourceExt);
            m.put("name", display);
            m.put("owner", effOwner);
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

    private static String resolveEffectiveOwner(NetworkEntry entry, NetworkConfigRecord cfg) {
        if (cfg != null && cfg.owner != null && !cfg.owner.trim().isEmpty()) {
            return cfg.owner.trim();
        }
        if (entry != null && entry.owner != null && !entry.owner.trim().isEmpty()) {
            return entry.owner.trim();
        }
        return "";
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
        if (configFile == null) {
            return;
        }
        try {
            Map<String, NetworkConfigRecord> loaded = AtomicJsonStore.readJsonWithFallback(
                configFile,
                new TypeToken<Map<String, NetworkConfigRecord>>() {}.getType(),
                GSON);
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
            AtomicJsonStore.writeJsonAtomic(
                configFile,
                new LinkedHashMap<String, NetworkConfigRecord>(persistedConfig),
                GSON,
                true);
        } catch (Exception e) {
            if (log != null) {
                log.warn("[GridDeck] Failed to save networks.json", e);
            }
        }
    }
}
