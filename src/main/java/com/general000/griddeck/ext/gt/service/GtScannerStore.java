package com.general000.griddeck.ext.gt.service;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.util.AtomicJsonStore;
import com.general000.griddeck.ext.gt.bridge.GtWorldBridge;
import com.general000.griddeck.ext.gt.model.GtActionResult;
import com.general000.griddeck.ext.gt.model.GtBlockInspectResult;
import com.general000.griddeck.ext.gt.model.ScannerBookmark;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * Thread-safe persistent bookmark store for {@code griddeck:link_scanner} and Web scanner RPCs.
 * Stores up to {@value #MAX_BOOKMARKS} entries in {@code <worldSaveDataDir>/griddeck_scanner.json}
 * (falling back to {@code ctx.dataDir()} when no world save directory is available).
 */
public final class GtScannerStore {

    public static final int MAX_BOOKMARKS = 500;
    public static final String FILE_NAME = "griddeck_scanner.json";
    private static final int MAX_LIVE_OVERLAY = 200;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static final class FilePayload {
        int schemaVersion = 1;
        List<ScannerBookmark> bookmarks = new ArrayList<ScannerBookmark>();
    }

    /**
     * Pure-Java result returned by {@link #recordInGameScan(String, int, int, int, int)}.
     */
    public static final class InGameScanResult {
        public final boolean ok;
        public final boolean updated;
        public final ScannerBookmark bookmark;
        public final String message;

        public InGameScanResult(boolean ok, boolean updated, ScannerBookmark bookmark, String message) {
            this.ok = ok;
            this.updated = updated;
            this.bookmark = bookmark;
            this.message = message;
        }
    }

    private final GridDeckContext ctx;
    private final GtWorldBridge bridge;
    private final Map<String, ScannerBookmark> bookmarks = new LinkedHashMap<String, ScannerBookmark>();
    private final AtomicBoolean dirty = new AtomicBoolean(false);

    private File resolvedDir;
    private File file;

    public GtScannerStore(GridDeckContext ctx, GtWorldBridge bridge) {
        this.ctx = ctx;
        this.bridge = bridge;
        ensureLoaded();
    }

    /**
     * Records a block scanned in-game via {@code ItemLinkScanner.onItemUse}.
     * MUST be called on the Minecraft server main thread (calls {@link GtWorldBridge#inspectBlock} directly).
     */
    public InGameScanResult recordInGameScan(String playerName, int dim, int x, int y, int z) {
        GtBlockInspectResult inspected = bridge.inspectBlock(dim, x, y, z);
        if (inspected == null) {
            inspected = GtBlockInspectResult.unloaded(dim, x, y, z);
        }
        String cat = normalizeCategory(inspected.category);
        String blockName = notBlank(inspected.displayName)
            ? inspected.displayName.trim()
            : ("Block (" + x + ", " + y + ", " + z + ")");
        String owner = notBlank(playerName) ? playerName.trim() : "";

        synchronized (this) {
            ensureLoaded();
            ScannerBookmark existing = findByCoordLocked(dim, x, y, z);
            long now = System.currentTimeMillis();
            if (existing != null) {
                if (notBlank(existing.owner) && (!notBlank(owner) || !existing.owner.equalsIgnoreCase(owner))) {
                    return new InGameScanResult(false, false, null,
                        "该坐标已被玩家 " + existing.owner + " 收藏，仅所有者或 OP 可更新");
                }
                boolean labelMatchedOldBlock = !notBlank(existing.label)
                    || existing.label.equals(existing.blockName);
                existing.category = cat;
                existing.blockName = blockName;
                if (labelMatchedOldBlock) {
                    existing.label = truncate(blockName, 64);
                }
                if (notBlank(inspected.iconKey)) {
                    existing.iconKey = inspected.iconKey;
                }
                existing.updatedAt = now;
                // Mark dirty for async flush (never perform synchronous disk I/O on main thread during ItemLinkScanner.onItemUse)
                dirty.set(true);
                return new InGameScanResult(true, true, existing.copy(), "已更新书签");
            }

            if (bookmarks.size() >= MAX_BOOKMARKS) {
                return new InGameScanResult(false, false, null,
                    "书签数量已达上限 (" + MAX_BOOKMARKS + ")");
            }

            ScannerBookmark created = new ScannerBookmark();
            created.id = newBookmarkId();
            created.label = truncate(blockName, 64);
            created.category = cat;
            created.dim = dim;
            created.x = x;
            created.y = y;
            created.z = z;
            created.blockName = blockName;
            created.iconKey = inspected.iconKey != null ? inspected.iconKey : "";
            created.owner = owner;
            created.createdAt = now;
            created.updatedAt = now;

            bookmarks.put(created.id, created);
            // Defer disk persistence to async dirty flush so server tick never blocks on disk I/O
            dirty.set(true);
            ctx.recordCacheCount("scanner_bookmarks", bookmarks.size());
            return new InGameScanResult(true, false, created.copy(), "已收藏书签");
        }
    }

    public boolean isDirty() {
        return dirty.get();
    }

    public void flushIfDirty() {
        if (!dirty.compareAndSet(true, false)) {
            return;
        }
        synchronized (this) {
            ensureLoaded();
            saveLocked();
        }
    }

    public synchronized int countForOwner(String playerName) {
        ensureLoaded();
        if (!notBlank(playerName)) return 0;
        int c = 0;
        for (ScannerBookmark bm : bookmarks.values()) {
            if (bm.owner != null && bm.owner.equalsIgnoreCase(playerName.trim())) {
                c++;
            }
        }
        return c;
    }

    public synchronized int totalCount() {
        ensureLoaded();
        return bookmarks.size();
    }

    public synchronized void flush() {
        ensureLoaded();
        dirty.set(false);
        saveLocked();
    }

    public Map<String, Object> listBookmarks(String categoryFilter, String query, Integer dimFilter,
        boolean includeLive) throws Exception {
        return listBookmarks(categoryFilter, query, dimFilter, includeLive, null, true, "OP", "");
    }

    public Map<String, Object> listBookmarks(String categoryFilter, String query, Integer dimFilter,
        boolean includeLive, String actor, boolean isOp, String role, String guestOwner) throws Exception {
        List<ScannerBookmark> matched;
        int totalVisible = 0;
        int lscCount = 0;
        int gtCount = 0;
        int aeCount = 0;
        int otherCount = 0;

        String effectiveOwner = resolveEffectiveOwner(actor, isOp, role, guestOwner);
        String normCat = normalizeCategoryFilter(categoryFilter);
        String q = notBlank(query) ? query.trim().toLowerCase(Locale.ROOT) : null;

        synchronized (this) {
            ensureLoaded();
            matched = new ArrayList<ScannerBookmark>();
            for (ScannerBookmark bm : bookmarks.values()) {
                if (!canAccessBookmark(bm, effectiveOwner, isOp)) {
                    continue;
                }
                totalVisible++;
                String cat = normalizeCategory(bm.category);
                if ("lsc".equals(cat)) lscCount++;
                else if ("gt_machine".equals(cat)) gtCount++;
                else if ("ae_node".equals(cat)) aeCount++;
                else otherCount++;

                if (!"all".equals(normCat) && !normCat.equals(cat)) continue;
                if (dimFilter != null && bm.dim != dimFilter.intValue()) continue;
                if (q != null && !matchesBookmarkQuery(bm, q)) continue;
                matched.add(bm.copy());
            }
        }

        // Batch live loaded/active inspection on server main thread (never loads chunks)
        Map<String, GtBlockInspectResult> liveById = new LinkedHashMap<String, GtBlockInspectResult>();
        if (includeLive && !matched.isEmpty()) {
            final int limit = Math.min(matched.size(), MAX_LIVE_OVERLAY);
            final List<ScannerBookmark> inspectList = matched.subList(0, limit);
            Map<String, GtBlockInspectResult> inspectedMap = ctx.runOnMainThread(() -> {
                Map<String, GtBlockInspectResult> map = new LinkedHashMap<String, GtBlockInspectResult>();
                for (int i = 0; i < inspectList.size(); i++) {
                    ScannerBookmark bm = inspectList.get(i);
                    GtBlockInspectResult ir = bridge.inspectBlock(bm.dim, bm.x, bm.y, bm.z);
                    if (ir != null) {
                        map.put(bm.id, ir);
                    }
                }
                return map;
            }).get(4, TimeUnit.SECONDS);
            if (inspectedMap != null) {
                liveById.putAll(inspectedMap);
            }
        }

        List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>(matched.size());
        for (int i = 0; i < matched.size(); i++) {
            ScannerBookmark bm = matched.get(i);
            GtBlockInspectResult live = liveById.get(bm.id);
            rows.add(toBookmarkMap(bm, live));
        }

        Map<String, Object> counts = new LinkedHashMap<String, Object>();
        counts.put("all", Integer.valueOf(totalVisible));
        counts.put("lsc", Integer.valueOf(lscCount));
        counts.put("gt_machine", Integer.valueOf(gtCount));
        counts.put("ae_node", Integer.valueOf(aeCount));
        counts.put("other", Integer.valueOf(otherCount));

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("total", Integer.valueOf(totalVisible));
        out.put("filtered", Integer.valueOf(rows.size()));
        out.put("maxBookmarks", Integer.valueOf(MAX_BOOKMARKS));
        out.put("counts", counts);
        out.put("bookmarks", rows);
        return out;
    }

    public Map<String, Object> addBookmark(int dim, int x, int y, int z, String label, String category,
        String actor) throws Exception {
        return addBookmark(dim, x, y, z, label, category, actor, false);
    }

    public Map<String, Object> addBookmark(int dim, int x, int y, int z, String label, String category,
        String actor, boolean isOp) throws Exception {
        if (y < 0 || y > 255) {
            throw new IllegalArgumentException("Y 坐标必须在 0..255 范围内");
        }
        GtBlockInspectResult inspected = ctx.runOnMainThread(() -> bridge.inspectBlock(dim, x, y, z))
            .get(4, TimeUnit.SECONDS);
        if (inspected == null) {
            inspected = GtBlockInspectResult.unloaded(dim, x, y, z);
        }

        String finalCat = isExplicitCategory(category)
            ? normalizeCategory(category)
            : normalizeCategory(inspected.category);
        String blockName = notBlank(inspected.displayName)
            ? inspected.displayName.trim()
            : ("坐标 (" + x + ", " + y + ", " + z + ")");
        String finalLabel = notBlank(label) ? truncate(label.trim(), 64) : truncate(blockName, 64);

        ScannerBookmark saved;
        boolean updated;
        synchronized (this) {
            ensureLoaded();
            ScannerBookmark existing = findByCoordLocked(dim, x, y, z);
            long now = System.currentTimeMillis();
            if (existing != null) {
                checkModifyPermission(existing, actor, isOp, "更新");
                existing.label = finalLabel;
                existing.category = finalCat;
                if (inspected.loaded && notBlank(inspected.displayName)) {
                    existing.blockName = inspected.displayName.trim();
                }
                if (notBlank(inspected.iconKey)) {
                    existing.iconKey = inspected.iconKey;
                }
                existing.updatedAt = now;
                saveLocked();
                saved = existing.copy();
                updated = true;
            } else {
                if (bookmarks.size() >= MAX_BOOKMARKS) {
                    throw new IllegalArgumentException("书签数量已达上限 (" + MAX_BOOKMARKS + ")");
                }
                ScannerBookmark created = new ScannerBookmark();
                created.id = newBookmarkId();
                created.label = finalLabel;
                created.category = finalCat;
                created.dim = dim;
                created.x = x;
                created.y = y;
                created.z = z;
                created.blockName = blockName;
                created.iconKey = inspected.iconKey != null ? inspected.iconKey : "";
                created.owner = notBlank(actor) ? actor.trim() : "";
                created.createdAt = now;
                created.updatedAt = now;
                bookmarks.put(created.id, created);
                saveLocked();
                ctx.recordCacheCount("scanner_bookmarks", bookmarks.size());
                saved = created.copy();
                updated = false;
            }
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("updated", Boolean.valueOf(updated));
        out.put("bookmark", toBookmarkMap(saved, inspected));
        return out;
    }

    public synchronized Map<String, Object> renameBookmark(String id, String newLabel, String actor, boolean isOp) {
        if (!notBlank(id)) {
            throw new IllegalArgumentException("缺少书签 id");
        }
        if (!notBlank(newLabel)) {
            throw new IllegalArgumentException("书签名称不能为空");
        }
        ensureLoaded();
        ScannerBookmark bm = bookmarks.get(id.trim());
        if (bm == null) {
            throw new IllegalArgumentException("未找到指定书签: " + id);
        }
        checkModifyPermission(bm, actor, isOp, "重命名");

        bm.label = truncate(newLabel.trim(), 64);
        bm.updatedAt = System.currentTimeMillis();
        saveLocked();

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("bookmark", toBookmarkMap(bm.copy(), null));
        return out;
    }

    public synchronized Map<String, Object> deleteBookmark(String id, String actor, boolean isOp) {
        if (!notBlank(id)) {
            throw new IllegalArgumentException("缺少书签 id");
        }
        ensureLoaded();
        String key = id.trim();
        ScannerBookmark bm = bookmarks.get(key);
        if (bm == null) {
            throw new IllegalArgumentException("未找到指定书签: " + id);
        }
        checkModifyPermission(bm, actor, isOp, "删除");

        bookmarks.remove(key);
        saveLocked();
        ctx.recordCacheCount("scanner_bookmarks", bookmarks.size());

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("deleted", Boolean.TRUE);
        out.put("id", key);
        return out;
    }

    public Map<String, Object> teleportToBookmark(String id, Integer dim, Integer x, Integer y, Integer z,
        String actor, boolean isOp) throws Exception {
        if (!isOp) {
            throw new SecurityException("仅 OP 管理员允许使用扫描书签传送功能");
        }
        if (!notBlank(actor)) {
            throw new IllegalArgumentException("缺少当前玩家用户名");
        }

        final int targetDim;
        final int targetX;
        final int targetY;
        final int targetZ;

        if (notBlank(id)) {
            ScannerBookmark bm;
            synchronized (this) {
                ensureLoaded();
                bm = bookmarks.get(id.trim());
            }
            if (bm == null) {
                throw new IllegalArgumentException("未找到指定书签: " + id);
            }
            targetDim = bm.dim;
            targetX = bm.x;
            targetY = bm.y;
            targetZ = bm.z;
        } else {
            if (dim == null || x == null || y == null || z == null) {
                throw new IllegalArgumentException("传送必须提供 id 或完整的 dim/x/y/z 坐标");
            }
            targetDim = dim.intValue();
            targetX = x.intValue();
            targetY = y.intValue();
            targetZ = z.intValue();
        }

        GtActionResult res = ctx.runOnMainThread(
            () -> bridge.teleportPlayer(actor.trim(), targetDim, targetX, targetY, targetZ)).get(4, TimeUnit.SECONDS);
        if (res == null) {
            res = GtActionResult.error("internal_error", "传送执行无返回结果");
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.valueOf(res.ok));
        out.put("code", res.code != null ? res.code : (res.ok ? "ok" : "error"));
        out.put("message", res.message != null ? res.message : "");
        out.put("player", actor.trim());
        out.put("dim", Integer.valueOf(targetDim));
        out.put("x", Integer.valueOf(targetX));
        out.put("y", Integer.valueOf(targetY));
        out.put("z", Integer.valueOf(targetZ));
        return out;
    }

    // ---- Persistence ----

    private synchronized void ensureLoaded() {
        File targetDir = resolveStorageDir();
        if (targetDir == null) return;
        if (file != null && targetDir.equals(resolvedDir)) {
            return;
        }
        this.resolvedDir = targetDir;
        this.file = new File(targetDir, FILE_NAME);
        loadLocked();
    }

    private File resolveStorageDir() {
        File worldDir = bridge != null ? bridge.getWorldSaveDataDir() : null;
        if (worldDir != null) return worldDir;
        return ctx != null ? ctx.dataDir() : null;
    }

    private void loadLocked() {
        bookmarks.clear();
        if (file == null) return;
        try {
            FilePayload fp = AtomicJsonStore.readJsonWithFallback(file, FilePayload.class, GSON);
            if (fp != null && fp.bookmarks != null) {
                for (int i = 0; i < fp.bookmarks.size() && bookmarks.size() < MAX_BOOKMARKS; i++) {
                    ScannerBookmark bm = fp.bookmarks.get(i);
                    if (bm != null && notBlank(bm.id)) {
                        bm.category = normalizeCategory(bm.category);
                        bookmarks.put(bm.id.trim(), bm);
                    }
                }
            }
        } catch (Exception e) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.gt] Failed to load scanner bookmarks from {}: {}",
                    file.getAbsolutePath(), e.getMessage());
            }
        }
    }

    private void saveLocked() {
        if (file == null) return;
        FilePayload fp = new FilePayload();
        fp.bookmarks = new ArrayList<ScannerBookmark>(bookmarks.values());
        try {
            AtomicJsonStore.writeJsonAtomic(file, fp, GSON);
            dirty.set(false);
        } catch (Exception e) {
            dirty.set(true);
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.gt] Failed to write scanner file: {}", e.getMessage());
            }
        }
    }

    // ---- Helpers ----

    private ScannerBookmark findByCoordLocked(int dim, int x, int y, int z) {
        for (ScannerBookmark bm : bookmarks.values()) {
            if (bm.dim == dim && bm.x == x && bm.y == y && bm.z == z) {
                return bm;
            }
        }
        return null;
    }

    private static String resolveEffectiveOwner(String actor, boolean isOp, String role, String guestOwner) {
        if (isOp) {
            return "";
        }
        if ("GUEST".equalsIgnoreCase(role != null ? role.trim() : "")) {
            return guestOwner != null ? guestOwner.trim() : "";
        }
        return actor != null ? actor.trim() : "";
    }

    private static boolean canAccessBookmark(ScannerBookmark bm, String effectiveOwner, boolean isOp) {
        if (isOp) {
            return true;
        }
        return bm != null && notBlank(bm.owner) && notBlank(effectiveOwner)
            && bm.owner.trim().equalsIgnoreCase(effectiveOwner.trim());
    }

    private static void checkModifyPermission(ScannerBookmark bm, String actor, boolean isOp, String actionLabel) {
        if (isOp) return;
        if (!notBlank(bm.owner) || !notBlank(actor) || !bm.owner.equalsIgnoreCase(actor.trim())) {
            throw new SecurityException("仅书签创建者或 OP 可" + actionLabel + "此书签");
        }
    }

    private static Map<String, Object> toBookmarkMap(ScannerBookmark bm, GtBlockInspectResult live) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", bm.id);
        m.put("label", bm.label != null ? bm.label : "");
        m.put("category", normalizeCategory(bm.category));
        m.put("dim", Integer.valueOf(bm.dim));
        m.put("x", Integer.valueOf(bm.x));
        m.put("y", Integer.valueOf(bm.y));
        m.put("z", Integer.valueOf(bm.z));
        m.put("blockName", bm.blockName != null ? bm.blockName : "");
        m.put("iconKey", bm.iconKey != null ? bm.iconKey : "");
        m.put("owner", bm.owner != null ? bm.owner : "");
        m.put("createdAt", Long.valueOf(bm.createdAt));
        m.put("updatedAt", Long.valueOf(bm.updatedAt));
        if (live != null) {
            m.put("loaded", Boolean.valueOf(live.loaded));
            m.put("active", Boolean.valueOf(live.active));
        }
        return m;
    }

    private static boolean matchesBookmarkQuery(ScannerBookmark bm, String q) {
        if (contains(bm.label, q)) return true;
        if (contains(bm.blockName, q)) return true;
        if (contains(bm.owner, q)) return true;
        if (contains(bm.category, q)) return true;
        if (contains(bm.id, q)) return true;
        String coords = bm.x + "," + bm.y + "," + bm.z;
        return coords.contains(q);
    }

    private static boolean contains(String s, String q) {
        return s != null && s.toLowerCase(Locale.ROOT).contains(q);
    }

    private static boolean isExplicitCategory(String cat) {
        if (!notBlank(cat)) return false;
        String s = cat.trim().toLowerCase(Locale.ROOT);
        return "lsc".equals(s) || "gt_machine".equals(s) || "ae_node".equals(s) || "other".equals(s);
    }

    private static String normalizeCategory(String cat) {
        if (!notBlank(cat)) return "other";
        String s = cat.trim().toLowerCase(Locale.ROOT);
        if ("lsc".equals(s) || "gt_machine".equals(s) || "ae_node".equals(s) || "other".equals(s)) {
            return s;
        }
        return "other";
    }

    private static String normalizeCategoryFilter(String cat) {
        if (!notBlank(cat)) return "all";
        String s = cat.trim().toLowerCase(Locale.ROOT);
        if ("lsc".equals(s) || "gt_machine".equals(s) || "ae_node".equals(s) || "other".equals(s)) {
            return s;
        }
        return "all";
    }

    private static String newBookmarkId() {
        return "bm_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }
}
