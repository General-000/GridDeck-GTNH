package com.general000.griddeck.ext.planner.service;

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
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.util.AtomicJsonStore;
import com.general000.griddeck.ext.planner.model.PlanEntry;
import com.general000.griddeck.ext.planner.model.PlanTarget;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * Pure-Java base production planner &amp; stage checklist service.
 * <ul>
 *   <li>Persists up to {@value #MAX_PLANS} plans in {@code ctx.dataDir()/plans.json}.</li>
 *   <li>Optionally enriches every {@link PlanTarget} with live AE2 stock via {@code ae.storage.query.v1}.</li>
 *   <li>Handles {@code planner.manage.v1} cross-extension contract actions ({@code list|create|complete|delete}).</li>
 * </ul>
 */
public final class PlannerService {

    public static final int MAX_PLANS = 200;
    public static final int MAX_TARGETS_PER_PLAN = 50;
    public static final String FILE_NAME = "plans.json";
    public static final String CONTRACT_AE_STORAGE = "ae.storage.query.v1";
    public static final String CONTRACT_AE_STORAGE_BATCH = "ae.storage.query_batch.v1";
    public static final String DEFAULT_GROUP = "默认分组";

    private static final long AE_QUERY_TIMEOUT_MS = 1500L;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static final class FilePayload {
        int schemaVersion = 1;
        List<PlanEntry> plans = new ArrayList<PlanEntry>();
    }

    private static final class StockSnapshot {
        final boolean available;
        final boolean found;
        final long count;
        final boolean craftable;
        final String displayName;

        StockSnapshot(boolean available, boolean found, long count, boolean craftable, String displayName) {
            this.available = available;
            this.found = found;
            this.count = Math.max(0L, count);
            this.craftable = craftable;
            this.displayName = displayName != null ? displayName : "";
        }

        static StockSnapshot unavailable() {
            return new StockSnapshot(false, false, 0L, false, "");
        }
    }

    private final GridDeckContext ctx;
    private final LongSupplier clockMs;
    private final File file;
    private final Map<String, PlanEntry> plans = new LinkedHashMap<String, PlanEntry>();

    public PlannerService(GridDeckContext ctx) {
        this(ctx, System::currentTimeMillis);
    }

    public PlannerService(GridDeckContext ctx, LongSupplier clockMs) {
        this.ctx = ctx;
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
        File dir = ctx != null ? ctx.dataDir() : null;
        this.file = dir != null ? new File(dir, FILE_NAME) : null;
        loadLocked();
        recordCacheCount(plans.size());
    }

    public Map<String, Object> listPlans(String bridgeId, String groupFilter, String query) {
        return listPlans(bridgeId, groupFilter, query, null, true, "OP", "");
    }

    public Map<String, Object> listPlans(String bridgeId, String groupFilter, String query,
        String actor, boolean isOp, String role, String guestOwner) {
        long t0 = System.nanoTime();
        String normBridge = notBlank(bridgeId) ? bridgeId.trim() : null;
        String normGroup = normalizeGroupFilter(groupFilter);
        String q = notBlank(query) ? query.trim().toLowerCase(Locale.ROOT) : null;
        String effectiveReadOwner = resolveEffectiveReadOwner(actor, isOp, role, guestOwner);

        List<PlanEntry> matched = new ArrayList<PlanEntry>();
        Set<String> allGroups = new LinkedHashSet<String>();
        int totalVisible = 0;
        int doneCount = 0;
        int activeCount = 0;

        synchronized (this) {
            for (PlanEntry p : plans.values()) {
                if (!canAccessPlan(p, effectiveReadOwner, isOp)) {
                    continue;
                }
                totalVisible++;
                String g = normalizeGroup(p.group);
                allGroups.add(g);
                if (p.done) {
                    doneCount++;
                } else {
                    activeCount++;
                }
                if (normGroup != null && !g.equalsIgnoreCase(normGroup)) {
                    continue;
                }
                if (q != null && !matchesQuery(p, q)) {
                    continue;
                }
                matched.add(p.copy());
            }
        }

        Collections.sort(matched, new Comparator<PlanEntry>() {
            @Override
            public int compare(PlanEntry a, PlanEntry b) {
                if (a.done != b.done) {
                    return a.done ? 1 : -1;
                }
                int pa = priorityRank(a.priority);
                int pb = priorityRank(b.priority);
                if (pa != pb) {
                    return Integer.compare(pb, pa);
                }
                int u = Long.compare(b.updatedAt, a.updatedAt);
                if (u != 0) {
                    return u;
                }
                return safeStr(a.id).compareTo(safeStr(b.id));
            }
        });

        boolean aeAvailable = isAeStorageAvailable();
        Map<String, StockSnapshot> stockCache = new LinkedHashMap<String, StockSnapshot>();
        if (aeAvailable && !matched.isEmpty()) {
            populateStockCache(matched, normBridge, actor, isOp, role, guestOwner, stockCache);
        }

        List<Map<String, Object>> planRows = new ArrayList<Map<String, Object>>(matched.size());
        for (int i = 0; i < matched.size(); i++) {
            planRows.add(toPlanMap(matched.get(i), stockCache, aeAvailable));
        }

        List<String> groupList = new ArrayList<String>(allGroups);
        Collections.sort(groupList, String.CASE_INSENSITIVE_ORDER);

        recordStageTiming("snapshot", "planner.list", System.nanoTime() - t0);
        recordCacheCount(totalCount());

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("aeAvailable", Boolean.valueOf(aeAvailable));
        out.put("bridgeId", normBridge != null ? normBridge : "");
        out.put("total", Integer.valueOf(totalVisible));
        out.put("filtered", Integer.valueOf(planRows.size()));
        out.put("doneCount", Integer.valueOf(doneCount));
        out.put("activeCount", Integer.valueOf(activeCount));
        out.put("maxPlans", Integer.valueOf(MAX_PLANS));
        out.put("groups", groupList);
        out.put("plans", planRows);
        return out;
    }

    public synchronized Map<String, Object> createPlan(String title, String group, String notes, String priority,
        List<PlanTarget> initialTargets, String owner) {
        if (!notBlank(title)) {
            throw new IllegalArgumentException("计划标题不能为空");
        }
        if (plans.size() >= MAX_PLANS) {
            throw new IllegalArgumentException("生产计划数量已达上限 (" + MAX_PLANS + ")");
        }

        long now = clockMs.getAsLong();
        PlanEntry entry = new PlanEntry();
        entry.id = newPlanId();
        entry.title = truncate(title.trim(), 120);
        entry.group = normalizeGroup(group);
        entry.notes = notes != null ? truncate(notes.trim(), 1000) : "";
        entry.owner = notBlank(owner) ? truncate(owner.trim(), 48) : "";
        entry.done = false;
        entry.priority = normalizePriority(priority);
        entry.createdAt = now;
        entry.updatedAt = now;
        entry.targets = sanitizeTargets(initialTargets);

        plans.put(entry.id, entry);
        saveLocked();
        recordCacheCount(plans.size());

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("plan", toPlanMap(entry.copy(), null, false));
        return out;
    }

    public synchronized Map<String, Object> updatePlan(String id, String title, String group, String notes,
        String priority, Boolean done, List<PlanTarget> replaceTargets, String actor, boolean isOp) {
        if (!notBlank(id)) {
            throw new IllegalArgumentException("缺少计划 id");
        }
        PlanEntry entry = plans.get(id.trim());
        if (entry == null) {
            throw new IllegalArgumentException("未找到指定计划: " + id);
        }
        if (!canAccessPlan(entry, actor, isOp)) {
            throw new SecurityException("仅计划创建者或 OP 可修改此计划");
        }
        if (title != null) {
            if (!notBlank(title)) {
                throw new IllegalArgumentException("计划标题不能为空");
            }
            entry.title = truncate(title.trim(), 120);
        }
        if (group != null) {
            entry.group = normalizeGroup(group);
        }
        if (notes != null) {
            entry.notes = truncate(notes.trim(), 1000);
        }
        if (priority != null) {
            entry.priority = normalizePriority(priority);
        }
        if (done != null) {
            entry.done = done.booleanValue();
        }
        if (replaceTargets != null) {
            entry.targets = sanitizeTargets(replaceTargets);
        }
        entry.updatedAt = clockMs.getAsLong();
        saveLocked();

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("plan", toPlanMap(entry.copy(), null, false));
        return out;
    }

    public synchronized Map<String, Object> togglePlan(String id, Boolean doneOverride) {
        return togglePlan(id, doneOverride, null, true);
    }

    public synchronized Map<String, Object> togglePlan(String id, Boolean doneOverride, String actor, boolean isOp) {
        if (!notBlank(id)) {
            throw new IllegalArgumentException("缺少计划 id");
        }
        PlanEntry entry = plans.get(id.trim());
        if (entry == null) {
            throw new IllegalArgumentException("未找到指定计划: " + id);
        }
        if (!canAccessPlan(entry, actor, isOp)) {
            throw new SecurityException("仅计划创建者或 OP 可切换此计划状态");
        }
        entry.done = doneOverride != null ? doneOverride.booleanValue() : !entry.done;
        entry.updatedAt = clockMs.getAsLong();
        saveLocked();

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("id", entry.id);
        out.put("done", Boolean.valueOf(entry.done));
        out.put("plan", toPlanMap(entry.copy(), null, false));
        return out;
    }

    public Map<String, Object> deletePlan(String id) {
        return deletePlan(id, null, true);
    }

    public synchronized Map<String, Object> deletePlan(String id, String actor, boolean isOp) {
        if (!notBlank(id)) {
            throw new IllegalArgumentException("缺少计划 id");
        }
        String key = id.trim();
        PlanEntry entry = plans.get(key);
        if (entry == null) {
            throw new IllegalArgumentException("未找到指定计划: " + id);
        }
        if (!canAccessPlan(entry, actor, isOp)) {
            throw new SecurityException("仅计划创建者或 OP 可删除此计划");
        }
        plans.remove(key);
        saveLocked();
        recordCacheCount(plans.size());

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("deleted", Boolean.TRUE);
        out.put("id", key);
        return out;
    }

    public synchronized Map<String, Object> addTarget(String planId, String key, String name, long targetAmount,
        boolean fluid) {
        return addTarget(planId, key, name, "", targetAmount, fluid, null, true);
    }

    public synchronized Map<String, Object> addTarget(String planId, String key, String name, String iconKey,
        long targetAmount, boolean fluid) {
        return addTarget(planId, key, name, iconKey, targetAmount, fluid, null, true);
    }

    public synchronized Map<String, Object> addTarget(String planId, String key, String name, String iconKey,
        long targetAmount, boolean fluid, String actor, boolean isOp) {
        if (!notBlank(planId)) {
            throw new IllegalArgumentException("缺少计划 planId");
        }
        if (!notBlank(key)) {
            throw new IllegalArgumentException("目标物品/流体 key 不能为空");
        }
        if (targetAmount <= 0L) {
            throw new IllegalArgumentException("目标数量 targetAmount 必须大于 0");
        }
        PlanEntry entry = plans.get(planId.trim());
        if (entry == null) {
            throw new IllegalArgumentException("未找到指定计划: " + planId);
        }
        if (!canAccessPlan(entry, actor, isOp)) {
            throw new SecurityException("仅计划创建者或 OP 可添加计划目标");
        }
        if (entry.targets == null) {
            entry.targets = new ArrayList<PlanTarget>();
        }
        if (entry.targets.size() >= MAX_TARGETS_PER_PLAN) {
            throw new IllegalArgumentException("单个计划目标数量已达上限 (" + MAX_TARGETS_PER_PLAN + ")");
        }

        String trimmedKey = truncate(key.trim(), 160);
        String trimmedName = notBlank(name) ? truncate(name.trim(), 120) : trimmedKey;
        String trimmedIcon = notBlank(iconKey) ? truncate(iconKey.trim(), 160) : "";
        PlanTarget target = new PlanTarget(newTargetId(), trimmedKey, trimmedName, trimmedIcon, targetAmount, fluid);
        entry.targets.add(target);
        entry.updatedAt = clockMs.getAsLong();
        saveLocked();

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("planId", entry.id);
        out.put("target", toTargetMap(target, null, false));
        out.put("plan", toPlanMap(entry.copy(), null, false));
        return out;
    }

    public synchronized Map<String, Object> removeTarget(String planId, String targetId) {
        return removeTarget(planId, targetId, null, true);
    }

    public synchronized Map<String, Object> removeTarget(String planId, String targetId, String actor, boolean isOp) {
        if (!notBlank(planId)) {
            throw new IllegalArgumentException("缺少计划 planId");
        }
        if (!notBlank(targetId)) {
            throw new IllegalArgumentException("缺少目标 targetId");
        }
        PlanEntry entry = plans.get(planId.trim());
        if (entry == null) {
            throw new IllegalArgumentException("未找到指定计划: " + planId);
        }
        if (!canAccessPlan(entry, actor, isOp)) {
            throw new SecurityException("仅计划创建者或 OP 可移除计划目标");
        }
        String tid = targetId.trim();
        boolean removed = false;
        if (entry.targets != null) {
            for (int i = 0; i < entry.targets.size(); i++) {
                PlanTarget t = entry.targets.get(i);
                if (t != null && tid.equals(t.id)) {
                    entry.targets.remove(i);
                    removed = true;
                    break;
                }
            }
            if (!removed) {
                for (int i = 0; i < entry.targets.size(); i++) {
                    PlanTarget t = entry.targets.get(i);
                    if (t != null && tid.equals(t.key)) {
                        entry.targets.remove(i);
                        removed = true;
                        break;
                    }
                }
            }
        }
        if (!removed) {
            throw new IllegalArgumentException("未找到指定目标: " + targetId);
        }
        entry.updatedAt = clockMs.getAsLong();
        saveLocked();

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("removed", Boolean.TRUE);
        out.put("planId", entry.id);
        out.put("targetId", tid);
        out.put("plan", toPlanMap(entry.copy(), null, false));
        return out;
    }

    public synchronized int totalCount() {
        return plans.size();
    }

    public synchronized Map<String, Object> refreshFromDisk() {
        if (file != null && file.isFile()) {
            loadLocked();
        }
        int done = 0;
        for (PlanEntry p : plans.values()) {
            if (p.done) done++;
        }
        int total = plans.size();
        recordCacheCount(total);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("plans", Integer.valueOf(total));
        out.put("done", Integer.valueOf(done));
        out.put("active", Integer.valueOf(total - done));
        out.put("aeAvailable", Boolean.valueOf(isAeStorageAvailable()));
        return out;
    }

    public synchronized void flush() {
        saveLocked();
    }

    /**
     * Cross-extension contract handler for {@code planner.manage.v1}.
     * Supports {@code action}: {@code "list"}, {@code "create"}, {@code "complete"}, {@code "delete"}.
     */
    public ContractResult handleManageContract(Object payload) {
        if (!(payload instanceof Map)) {
            return ContractResult.error("invalid_payload", "Expected Map payload for planner.manage.v1");
        }
        Map<?, ?> mp = (Map<?, ?>) payload;
        String action = mapStr(mp, "action");
        if (!notBlank(action)) {
            return ContractResult.error("invalid_payload", "Missing action (expected list|create|complete|delete)");
        }
        String normAction = action.trim().toLowerCase(Locale.ROOT);
        String actor = mapStr(mp, "actor");
        if (!notBlank(actor)) actor = mapStr(mp, "owner");
        if (!notBlank(actor)) actor = mapStr(mp, "username");
        Boolean opFlag = mapOptBool(mp, "op");
        boolean isOp = Boolean.TRUE.equals(opFlag);
        String role = mapStr(mp, "role");
        if (!notBlank(role)) {
            role = isOp ? "OP" : "OWNER";
        }
        String guestOwner = mapStr(mp, "guestOwner");
        boolean isGuest = !isOp && "GUEST".equalsIgnoreCase(role.trim());

        try {
            if ("list".equals(normAction)) {
                String bridgeId = mapStr(mp, "bridgeId");
                String group = mapStr(mp, "group");
                if (group == null) group = mapStr(mp, "groupFilter");
                String query = mapStr(mp, "query");
                return ContractResult.ok(listPlans(bridgeId, group, query, actor, isOp, role, guestOwner));
            }
            if ("create".equals(normAction)) {
                if (isGuest) {
                    throw new SecurityException("访客会话不允许创建生产计划");
                }
                String title = mapStr(mp, "title");
                String group = mapStr(mp, "group");
                String notes = mapStr(mp, "notes");
                String priority = mapStr(mp, "priority");
                String owner = mapStr(mp, "owner");
                if (!notBlank(owner)) owner = actor;
                if (!isOp && notBlank(actor)) {
                    owner = actor;
                }
                List<PlanTarget> targets = parseTargetsFromObject(mp.get("targets"));
                return ContractResult.ok(createPlan(title, group, notes, priority, targets, owner));
            }
            if ("complete".equals(normAction)) {
                if (isGuest) {
                    throw new SecurityException("访客会话不允许修改生产计划");
                }
                String id = mapStr(mp, "id");
                if (id == null) id = mapStr(mp, "planId");
                Boolean done = mapOptBool(mp, "done");
                return ContractResult.ok(togglePlan(id, done != null ? done : Boolean.TRUE, actor, isOp));
            }
            if ("delete".equals(normAction)) {
                if (isGuest) {
                    throw new SecurityException("访客会话不允许删除生产计划");
                }
                String id = mapStr(mp, "id");
                if (id == null) id = mapStr(mp, "planId");
                return ContractResult.ok(deletePlan(id, actor, isOp));
            }
            return ContractResult.error("invalid_payload",
                "Unsupported planner.manage.v1 action: " + action + " (expected list|create|complete|delete)");
        } catch (IllegalArgumentException iae) {
            return ContractResult.error("invalid_payload", iae.getMessage());
        } catch (SecurityException se) {
            return ContractResult.error("forbidden", se.getMessage());
        } catch (Exception e) {
            return ContractResult.error("internal_error",
                e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    // ---- Optional AE2 Storage Contract (Batch-First with Single-Key Fallback) ----

    private boolean isAeStorageAvailable() {
        return ctx != null && ctx.contracts() != null
            && (ctx.contracts().isAvailable(CONTRACT_AE_STORAGE_BATCH)
                || ctx.contracts().isAvailable(CONTRACT_AE_STORAGE));
    }

    private boolean isAeStorageBatchAvailable() {
        return ctx != null && ctx.contracts() != null && ctx.contracts().isAvailable(CONTRACT_AE_STORAGE_BATCH);
    }

    private static final int MAX_AE_BATCH_QUERY_KEYS = 512;

    private void populateStockCache(List<PlanEntry> matched, String bridgeId, String actor, boolean isOp,
        String role, String guestOwner, Map<String, StockSnapshot> stockCache) {
        Map<String, PlanTarget> uniqueTargets = new LinkedHashMap<String, PlanTarget>();
        Set<String> queryKeys = new LinkedHashSet<String>();
        for (int i = 0; i < matched.size(); i++) {
            PlanEntry p = matched.get(i);
            if (p.targets == null) continue;
            for (int j = 0; j < p.targets.size(); j++) {
                PlanTarget t = p.targets.get(j);
                if (t == null || !notBlank(t.key)) continue;
                String ck = targetCacheKey(t.key, t.fluid);
                if (!uniqueTargets.containsKey(ck)) {
                    uniqueTargets.put(ck, t);
                    String k = t.key.trim();
                    queryKeys.add(k);
                    if (t.fluid && !k.contains(":")) {
                        queryKeys.add("fluid:" + k);
                    }
                }
            }
        }
        if (uniqueTargets.isEmpty()) {
            return;
        }

        if (isAeStorageBatchAvailable()) {
            List<String> allKeys = new ArrayList<String>(queryKeys);
            Map<String, StockSnapshot> mergedBatchMap = new LinkedHashMap<String, StockSnapshot>();
            boolean anyBatchSucceeded = false;
            for (int start = 0; start < allKeys.size(); start += MAX_AE_BATCH_QUERY_KEYS) {
                int end = Math.min(allKeys.size(), start + MAX_AE_BATCH_QUERY_KEYS);
                List<String> chunk = new ArrayList<String>(allKeys.subList(start, end));
                Map<String, StockSnapshot> chunkRes = invokeAeStorageQueryBatch(
                    bridgeId, chunk, actor, isOp, role, guestOwner);
                if (chunkRes != null) {
                    anyBatchSucceeded = true;
                    mergedBatchMap.putAll(chunkRes);
                }
            }
            if (anyBatchSucceeded) {
                for (Map.Entry<String, PlanTarget> e : uniqueTargets.entrySet()) {
                    PlanTarget t = e.getValue();
                    String k = t.key.trim();
                    StockSnapshot snap = mergedBatchMap.get(k);
                    if ((snap == null || !snap.available || !snap.found) && t.fluid && !k.contains(":")) {
                        StockSnapshot prefixed = mergedBatchMap.get("fluid:" + k);
                        if (prefixed != null && prefixed.available
                            && (prefixed.found || snap == null || !snap.available)) {
                            snap = prefixed;
                        }
                    }
                    stockCache.put(e.getKey(), snap != null ? snap : StockSnapshot.unavailable());
                }
                return;
            }
        }

        for (Map.Entry<String, PlanTarget> e : uniqueTargets.entrySet()) {
            PlanTarget t = e.getValue();
            stockCache.put(e.getKey(), queryAeStock(bridgeId, t.key.trim(), t.fluid, actor, isOp, role, guestOwner));
        }
    }

    private Map<String, StockSnapshot> invokeAeStorageQueryBatch(String bridgeId, List<String> keys,
        String actor, boolean isOp, String role, String guestOwner) {
        if (!isAeStorageBatchAvailable() || keys.isEmpty()) {
            return null;
        }
        try {
            Map<String, Object> req = new LinkedHashMap<String, Object>();
            if (notBlank(bridgeId)) {
                req.put("bridgeId", bridgeId.trim());
            }
            req.put("keys", keys);
            attachActorIdentity(req, actor, isOp, role, guestOwner);
            ContractResult cr = ctx.contracts().call(CONTRACT_AE_STORAGE_BATCH, req, AE_QUERY_TIMEOUT_MS)
                .get(2, TimeUnit.SECONDS);
            if (cr == null || !cr.isOk() || !(cr.getData() instanceof Map)) {
                return null;
            }
            Map<?, ?> data = (Map<?, ?>) cr.getData();
            return parseBatchResponse(data);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().debug("[ext.planner] Optional ae.storage.query_batch.v1 degraded: {}", t.getMessage());
            }
            return null;
        }
    }

    private static Map<String, StockSnapshot> parseBatchResponse(Map<?, ?> data) {
        Map<String, StockSnapshot> out = new LinkedHashMap<String, StockSnapshot>();
        Object resultsObj = data.containsKey("results") ? data.get("results")
            : (data.containsKey("items") ? data.get("items") : data.get("counts"));
        if (resultsObj instanceof Map) {
            Map<?, ?> resMap = (Map<?, ?>) resultsObj;
            for (Map.Entry<?, ?> entry : resMap.entrySet()) {
                if (entry.getKey() == null) continue;
                String k = String.valueOf(entry.getKey());
                out.put(k, parseSingleBatchValue(entry.getValue()));
            }
            return out;
        }
        if (resultsObj instanceof List) {
            List<?> list = (List<?>) resultsObj;
            for (int i = 0; i < list.size(); i++) {
                Object item = list.get(i);
                if (!(item instanceof Map)) continue;
                Map<?, ?> m = (Map<?, ?>) item;
                String k = mapStr(m, "key");
                if (notBlank(k)) {
                    out.put(k.trim(), parseSingleBatchValue(m));
                }
            }
            return out;
        }
        return out;
    }

    private static StockSnapshot parseSingleBatchValue(Object val) {
        if (val == null) {
            return StockSnapshot.unavailable();
        }
        if (val instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) val;
            if (Boolean.FALSE.equals(m.get("known"))
                || Boolean.FALSE.equals(m.get("complete"))
                || "unknown".equals(m.get("stockStatus"))) {
                return StockSnapshot.unavailable();
            }
            boolean found = Boolean.TRUE.equals(m.get("found"));
            long count = m.get("count") instanceof Number ? ((Number) m.get("count")).longValue() : 0L;
            if (!m.containsKey("found") && count > 0L) {
                found = true;
            }
            boolean craftable = Boolean.TRUE.equals(m.get("craftable"));
            String displayName = m.get("displayName") != null ? String.valueOf(m.get("displayName")) : "";
            return new StockSnapshot(true, found, count, craftable, displayName);
        }
        if (val instanceof Number) {
            long c = ((Number) val).longValue();
            return new StockSnapshot(true, c > 0L, c, false, "");
        }
        return StockSnapshot.unavailable();
    }

    private StockSnapshot queryAeStock(String bridgeId, String key, boolean fluid,
        String actor, boolean isOp, String role, String guestOwner) {
        StockSnapshot primary = invokeAeStorageQuery(bridgeId, key, actor, isOp, role, guestOwner);
        if (primary.found || !fluid || key.contains(":")) {
            return primary;
        }
        StockSnapshot prefixed = invokeAeStorageQuery(bridgeId, "fluid:" + key, actor, isOp, role, guestOwner);
        return prefixed.found ? prefixed : primary;
    }

    private StockSnapshot invokeAeStorageQuery(String bridgeId, String key,
        String actor, boolean isOp, String role, String guestOwner) {
        if (ctx == null || ctx.contracts() == null || !ctx.contracts().isAvailable(CONTRACT_AE_STORAGE)) {
            return StockSnapshot.unavailable();
        }
        try {
            Map<String, Object> req = new LinkedHashMap<String, Object>();
            if (notBlank(bridgeId)) {
                req.put("bridgeId", bridgeId.trim());
            }
            req.put("key", key);
            attachActorIdentity(req, actor, isOp, role, guestOwner);
            ContractResult cr = ctx.contracts().call(CONTRACT_AE_STORAGE, req, AE_QUERY_TIMEOUT_MS)
                .get(2, TimeUnit.SECONDS);
            if (cr == null || !cr.isOk() || !(cr.getData() instanceof Map)) {
                return StockSnapshot.unavailable();
            }
            Map<?, ?> data = (Map<?, ?>) cr.getData();
            if (Boolean.FALSE.equals(data.get("known"))
                || Boolean.FALSE.equals(data.get("complete"))
                || "unknown".equals(data.get("stockStatus"))) {
                return StockSnapshot.unavailable();
            }
            boolean found = Boolean.TRUE.equals(data.get("found"));
            long count = data.get("count") instanceof Number ? ((Number) data.get("count")).longValue() : 0L;
            boolean craftable = Boolean.TRUE.equals(data.get("craftable"));
            String displayName = data.get("displayName") != null ? String.valueOf(data.get("displayName")) : "";
            return new StockSnapshot(true, found, count, craftable, displayName);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().debug("[ext.planner] Optional ae.storage.query.v1 degraded for key '{}': {}",
                    key, t.getMessage());
            }
            return StockSnapshot.unavailable();
        }
    }

    private static void attachActorIdentity(Map<String, Object> req, String actor, boolean isOp,
        String role, String guestOwner) {
        if (notBlank(actor)) {
            req.put("actor", actor.trim());
        }
        req.put("op", Boolean.valueOf(isOp));
        if (notBlank(role)) {
            req.put("role", role.trim());
        } else {
            req.put("role", isOp ? "OP" : "OWNER");
        }
        if (notBlank(guestOwner)) {
            req.put("guestOwner", guestOwner.trim());
        }
    }

    private static String resolveEffectiveReadOwner(String actor, boolean isOp, String role, String guestOwner) {
        if (isOp) {
            return "";
        }
        if ("GUEST".equalsIgnoreCase(safeStr(role).trim())) {
            return safeStr(guestOwner).trim();
        }
        return safeStr(actor).trim();
    }

    private static boolean canAccessPlan(PlanEntry entry, String effectiveActor, boolean isOp) {
        if (isOp) {
            return true;
        }
        return entry != null && notBlank(entry.owner) && notBlank(effectiveActor)
            && entry.owner.equalsIgnoreCase(effectiveActor.trim());
    }

    // ---- Serialization & View Mapping ----

    private static Map<String, Object> toPlanMap(PlanEntry p, Map<String, StockSnapshot> stockCache,
        boolean aeAvailable) {
        List<Map<String, Object>> targetMaps = new ArrayList<Map<String, Object>>();
        int targetsTotal = 0;
        int targetsMet = 0;
        double pctSum = 0.0D;

        if (p.targets != null) {
            for (int i = 0; i < p.targets.size(); i++) {
                PlanTarget t = p.targets.get(i);
                if (t == null) continue;
                StockSnapshot stock = stockCache != null
                    ? stockCache.get(targetCacheKey(t.key, t.fluid))
                    : null;
                Map<String, Object> tm = toTargetMap(t, stock, aeAvailable);
                targetMaps.add(tm);
                targetsTotal++;
                long deficit = ((Number) tm.get("deficit")).longValue();
                if (Boolean.TRUE.equals(tm.get("aeAvailable")) && deficit == 0L) {
                    targetsMet++;
                }
                pctSum += ((Number) tm.get("progressPct")).doubleValue();
            }
        }

        double planProgressPct;
        if (targetsTotal > 0) {
            planProgressPct = round2(clampPct(pctSum / (double) targetsTotal));
        } else {
            planProgressPct = p.done ? 100.0D : 0.0D;
        }

        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", safeStr(p.id));
        m.put("title", safeStr(p.title));
        m.put("group", normalizeGroup(p.group));
        m.put("notes", safeStr(p.notes));
        m.put("owner", safeStr(p.owner));
        m.put("done", Boolean.valueOf(p.done));
        m.put("priority", normalizePriority(p.priority));
        m.put("createdAt", Long.valueOf(p.createdAt));
        m.put("updatedAt", Long.valueOf(p.updatedAt));
        m.put("targetsTotal", Integer.valueOf(targetsTotal));
        m.put("targetsMet", Integer.valueOf(targetsMet));
        m.put("progressPct", Double.valueOf(planProgressPct));
        m.put("targets", targetMaps);
        return m;
    }

    private static Map<String, Object> toTargetMap(PlanTarget t, StockSnapshot stock, boolean aeAvailable) {
        long targetAmount = Math.max(1L, t.targetAmount);
        long have = (stock != null && stock.available) ? Math.max(0L, stock.count) : 0L;
        long deficit = Math.max(0L, targetAmount - have);
        double progressPct = computeProgressPct(have, targetAmount);
        boolean craftable = stock != null && stock.craftable;
        String displayName = notBlank(t.name)
            ? t.name
            : (stock != null && notBlank(stock.displayName) ? stock.displayName : safeStr(t.key));

        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", safeStr(t.id));
        m.put("key", safeStr(t.key));
        m.put("name", displayName);
        m.put("iconKey", safeStr(t.iconKey));
        m.put("targetAmount", Long.valueOf(targetAmount));
        m.put("fluid", Boolean.valueOf(t.fluid));
        m.put("stackType", t.fluid ? "fluid" : "item");
        m.put("unit", t.fluid ? "mB" : "");
        m.put("have", Long.valueOf(have));
        m.put("aeStock", Long.valueOf(have));
        m.put("deficit", Long.valueOf(deficit));
        m.put("progressPct", Double.valueOf(progressPct));
        m.put("craftable", Boolean.valueOf(craftable));
        boolean targetAvailable = aeAvailable && stock != null && stock.available;
        m.put("aeAvailable", Boolean.valueOf(targetAvailable));
        m.put("stockStatus", targetAvailable ? "known" : "unknown");
        return m;
    }

    public static double computeProgressPct(long have, long targetAmount) {
        if (targetAmount <= 0L || have <= 0L) {
            return 0.0D;
        }
        if (have >= targetAmount) {
            return 100.0D;
        }
        double raw = ((double) have * 100.0D) / (double) targetAmount;
        return round2(clampPct(raw));
    }

    // ---- Disk Persistence ----

    private void loadLocked() {
        plans.clear();
        if (file == null) {
            return;
        }
        try {
            FilePayload fp = AtomicJsonStore.readJsonWithFallback(file, FilePayload.class, GSON);
            if (fp != null && fp.plans != null) {
                for (int i = 0; i < fp.plans.size() && plans.size() < MAX_PLANS; i++) {
                    PlanEntry p = fp.plans.get(i);
                    if (p == null || !notBlank(p.id) || !notBlank(p.title)) continue;
                    p.id = p.id.trim();
                    p.title = truncate(p.title.trim(), 120);
                    p.group = normalizeGroup(p.group);
                    p.notes = p.notes != null ? truncate(p.notes, 1000) : "";
                    p.owner = p.owner != null ? truncate(p.owner.trim(), 48) : "";
                    p.priority = normalizePriority(p.priority);
                    p.targets = sanitizeTargets(p.targets);
                    plans.put(p.id, p);
                }
            }
        } catch (Exception e) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.planner] Failed to load plans from {}: {}",
                    file.getAbsolutePath(), e.getMessage());
            }
        }
    }

    private void saveLocked() {
        if (file == null) return;
        FilePayload fp = new FilePayload();
        fp.plans = new ArrayList<PlanEntry>(plans.values());
        try {
            AtomicJsonStore.writeJsonAtomic(file, fp, GSON);
        } catch (Exception e) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.planner] Failed to write plans file: {}", e.getMessage());
            }
        }
    }

    // ---- Helpers ----

    private void recordCacheCount(int count) {
        if (ctx != null) {
            ctx.recordCacheCount("plans", count);
        }
    }

    private void recordStageTiming(String category, String stage, long elapsedNs) {
        if (ctx != null) {
            ctx.recordStageTiming(category, stage, elapsedNs);
        }
    }

    private static List<PlanTarget> sanitizeTargets(List<PlanTarget> raw) {
        List<PlanTarget> out = new ArrayList<PlanTarget>();
        if (raw == null) return out;
        for (int i = 0; i < raw.size() && out.size() < MAX_TARGETS_PER_PLAN; i++) {
            PlanTarget t = raw.get(i);
            if (t == null || !notBlank(t.key)) continue;
            String id = notBlank(t.id) ? t.id.trim() : newTargetId();
            String key = truncate(t.key.trim(), 160);
            String name = notBlank(t.name) ? truncate(t.name.trim(), 120) : key;
            String iconKey = notBlank(t.iconKey) ? truncate(t.iconKey.trim(), 160) : "";
            long amt = t.targetAmount > 0L ? t.targetAmount : 1L;
            out.add(new PlanTarget(id, key, name, iconKey, amt, t.fluid));
        }
        return out;
    }

    private static List<PlanTarget> parseTargetsFromObject(Object rawObj) {
        if (!(rawObj instanceof List)) return Collections.emptyList();
        List<?> list = (List<?>) rawObj;
        List<PlanTarget> out = new ArrayList<PlanTarget>(list.size());
        for (int i = 0; i < list.size() && out.size() < MAX_TARGETS_PER_PLAN; i++) {
            Object item = list.get(i);
            if (!(item instanceof Map)) continue;
            Map<?, ?> m = (Map<?, ?>) item;
            String key = mapStr(m, "key");
            if (!notBlank(key)) continue;
            String id = mapStr(m, "id");
            String name = mapStr(m, "name");
            long amount = mapLong(m, "targetAmount", mapLong(m, "amount", 1L));
            if (amount <= 0L) amount = 1L;
            boolean fluid = Boolean.TRUE.equals(mapOptBool(m, "fluid"));
            out.add(new PlanTarget(notBlank(id) ? id.trim() : newTargetId(), key.trim(),
                notBlank(name) ? name.trim() : key.trim(), amount, fluid));
        }
        return out;
    }

    private static boolean matchesQuery(PlanEntry p, String q) {
        if (contains(p.id, q)) return true;
        if (contains(p.title, q)) return true;
        if (contains(p.group, q)) return true;
        if (contains(p.notes, q)) return true;
        if (contains(p.owner, q)) return true;
        if (contains(p.priority, q)) return true;
        if (p.targets != null) {
            for (int i = 0; i < p.targets.size(); i++) {
                PlanTarget t = p.targets.get(i);
                if (t == null) continue;
                if (contains(t.key, q) || contains(t.name, q)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean contains(String s, String q) {
        return s != null && s.toLowerCase(Locale.ROOT).contains(q);
    }

    private static String targetCacheKey(String key, boolean fluid) {
        return (fluid ? "F|" : "I|") + (key == null ? "" : key.trim());
    }

    private static String normalizeGroup(String group) {
        if (!notBlank(group)) return DEFAULT_GROUP;
        return truncate(group.trim(), 48);
    }

    private static String normalizeGroupFilter(String groupFilter) {
        if (!notBlank(groupFilter)) return null;
        String g = groupFilter.trim();
        if ("all".equalsIgnoreCase(g) || "全部".equals(g)) return null;
        return g;
    }

    private static String normalizePriority(String priority) {
        if (!notBlank(priority)) return "normal";
        String p = priority.trim().toLowerCase(Locale.ROOT);
        if ("low".equals(p) || "normal".equals(p) || "high".equals(p) || "critical".equals(p)) {
            return p;
        }
        return "normal";
    }

    private static int priorityRank(String priority) {
        if ("critical".equals(priority)) return 4;
        if ("high".equals(priority)) return 3;
        if ("low".equals(priority)) return 1;
        return 2;
    }

    private static String newPlanId() {
        return "plan_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    private static String newTargetId() {
        return "tgt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private static double clampPct(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v) || v <= 0.0D) return 0.0D;
        return Math.min(100.0D, v);
    }

    private static double round2(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return 0.0D;
        return Math.round(v * 100.0D) / 100.0D;
    }

    private static String mapStr(Map<?, ?> m, String key) {
        Object v = m.get(key);
        return v != null ? String.valueOf(v) : null;
    }

    private static long mapLong(Map<?, ?> m, String key, long def) {
        Object v = m.get(key);
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof String) {
            try {
                return Long.parseLong(((String) v).trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    private static Boolean mapOptBool(Map<?, ?> m, String key) {
        Object v = m.get(key);
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof String) {
            String s = ((String) v).trim().toLowerCase(Locale.ROOT);
            if ("true".equals(s)) return Boolean.TRUE;
            if ("false".equals(s)) return Boolean.FALSE;
        }
        return null;
    }

    private static String safeStr(String s) {
        return s != null ? s : "";
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }
}
