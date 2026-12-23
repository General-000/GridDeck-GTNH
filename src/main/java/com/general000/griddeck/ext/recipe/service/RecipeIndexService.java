package com.general000.griddeck.ext.recipe.service;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.ext.recipe.bridge.RecipeCollectorBridge;
import com.general000.griddeck.ext.recipe.model.RecipeCategoryL10n;
import com.general000.griddeck.ext.recipe.model.RecipeIndexMeta;
import com.general000.griddeck.ext.recipe.model.RecipeRecord;
import com.general000.griddeck.ext.recipe.model.RecipeStackRef;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * Memory-safe, disk-backed chunked recipe index service.
 * <p>
 * Stores normalized recipes in {@code <dataDir>/chunks/chunk_<idx>.json} ({@value #DEFAULT_CHUNK_SIZE}
 * recipes per chunk) plus {@code chunks/meta.json}, keeping at most {@value #LRU_CAPACITY} chunks
 * cached in JVM heap so tens of thousands of GTNH recipes never pin server memory.
 */
public final class RecipeIndexService {

    public static final int DEFAULT_CHUNK_SIZE = 400;
    public static final int LRU_CAPACITY = 8;
    public static final int DEFAULT_SEARCH_LIMIT = 60;
    public static final int MAX_SEARCH_LIMIT = 200;
    public static final int MIN_MAX_RECIPES = 100;
    public static final int MAX_MAX_RECIPES = 250_000;
    private static final int MAX_PAGE_ASSET_REQUESTS = 120;

    private static final String CHUNKS_DIR_NAME = "chunks";
    private static final String META_FILE_NAME = "meta.json";
    private static final String CHUNK_PREFIX = "chunk_";
    private static final String CHUNK_SUFFIX = ".json";

    private static final Gson COMPACT_GSON = new Gson();
    private static final Gson META_GSON = new GsonBuilder().setPrettyPrinting().create();

    /** Wire &amp; on-disk JSON envelope for a single chunk file ({@code chunk_<idx>.json}). */
    public static final class RecipeChunkData {
        public int index;
        public int chunkCount;
        public long revision;
        public List<RecipeRecord> recipes = new ArrayList<RecipeRecord>();

        public RecipeChunkData() {}

        public RecipeChunkData(int index, int chunkCount, long revision, List<RecipeRecord> recipes) {
            this.index = index;
            this.chunkCount = chunkCount;
            this.revision = revision;
            this.recipes = recipes != null ? recipes : new ArrayList<RecipeRecord>();
        }
    }

    private final GridDeckContext ctx;
    private final RecipeCollectorBridge bridge;
    private final File chunksDir;
    private final int chunkSize;
    private final int defaultMaxRecipes;

    private final ReentrantReadWriteLock rwLock = new ReentrantReadWriteLock();
    private final AtomicBoolean building = new AtomicBoolean(false);
    private final Object cacheLock = new Object();

    // Bounded 8-chunk access-ordered LRU cache (never exceeds 8 * chunkSize recipes in heap)
    private final LinkedHashMap<Integer, List<RecipeRecord>> chunkLru =
        new LinkedHashMap<Integer, List<RecipeRecord>>(16, 0.75F, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<Integer, List<RecipeRecord>> eldest) {
                return size() > LRU_CAPACITY;
            }
        };
    private long cachedRevision = -1L;

    private volatile RecipeIndexMeta meta;

    public RecipeIndexService(GridDeckContext ctx, RecipeCollectorBridge bridge) {
        this(ctx, bridge, DEFAULT_CHUNK_SIZE, RecipeCollectorBridge.DEFAULT_MAX_RECIPES);
    }

    public RecipeIndexService(GridDeckContext ctx, RecipeCollectorBridge bridge, int chunkSize, int defaultMaxRecipes) {
        this.ctx = ctx;
        this.bridge = bridge;
        this.chunkSize = Math.max(1, chunkSize);
        this.defaultMaxRecipes = Math.max(1, defaultMaxRecipes);
        File baseDir = ctx != null && ctx.dataDir() != null ? ctx.dataDir() : new File("griddeck-recipe");
        this.chunksDir = new File(baseDir, CHUNKS_DIR_NAME);
        this.meta = loadMetaFromDisk();
    }

    /** Returns current index metadata snapshot without blocking on rebuilds (with live zh_CN overlay). */
    public Map<String, Object> getMeta() {
        RecipeIndexMeta snap = this.meta.copy();
        snap.available = bridge != null && bridge.isAvailable();
        snap.gtAvailable = bridge != null && bridge.isGtAvailable();
        if (building.get()) {
            snap.status = "building";
        }
        overlayMeta(snap, getAssets());
        return toMetaMap(snap);
    }

    /** Triggers a full recipe collection and disk chunk rebuild using the default cap. */
    public Map<String, Object> rebuildIndex() throws Exception {
        return rebuildIndex(defaultMaxRecipes, false);
    }

    /** Triggers a full recipe collection and disk chunk rebuild with an explicit recipe cap. */
    public Map<String, Object> rebuildIndex(int maxRecipes) throws Exception {
        return rebuildIndex(maxRecipes, false);
    }

    /**
     * Collects recipes via {@code ctx.runOnMainThread(...)} and writes chunks off the main thread.
     *
     * @param maxRecipes recipe cap (clamped to {@code [100, 250000]}; {@code <= 0} uses default)
     * @param async if {@code true}, starts the rebuild asynchronously and returns {@code status="building"} immediately
     */
    public Map<String, Object> rebuildIndex(int maxRecipes, boolean async) throws Exception {
        final int cap = maxRecipes > 0
            ? Math.max(MIN_MAX_RECIPES, Math.min(MAX_MAX_RECIPES, maxRecipes))
            : defaultMaxRecipes;

        if (!building.compareAndSet(false, true)) {
            Map<String, Object> busy = getMeta();
            busy.put("alreadyBuilding", Boolean.TRUE);
            return busy;
        }

        if (async) {
            CompletableFuture.runAsync(new Runnable() {
                @Override
                public void run() {
                    try {
                        executeRebuildInternal(cap);
                    } catch (Throwable t) {
                        recordRebuildError(t);
                    } finally {
                        building.set(false);
                    }
                }
            });
            Map<String, Object> started = getMeta();
            started.put("status", "building");
            started.put("async", Boolean.TRUE);
            return started;
        }

        try {
            return executeRebuildInternal(cap);
        } catch (Exception e) {
            recordRebuildError(e);
            throw e;
        } catch (Throwable t) {
            recordRebuildError(t);
            throw new RuntimeException("Recipe index rebuild failed: " + t.getMessage(), t);
        } finally {
            building.set(false);
        }
    }

    private Map<String, Object> executeRebuildInternal(final int cap) throws Exception {
        long t0 = System.nanoTime();
        if (bridge == null || !bridge.isAvailable()) {
            RecipeIndexMeta prev = this.meta;
            RecipeIndexMeta empty = newEmptyMeta(prev != null ? prev.revision : 0L);
            empty.available = false;
            empty.gtAvailable = false;
            empty.lastError = "Recipe collector bridge unavailable";
            this.meta = empty;
            Map<String, Object> out = toMetaMap(empty);
            out.put("elapsedMs", Double.valueOf(round2((System.nanoTime() - t0) / 1_000_000.0D)));
            return out;
        }

        // 1. Collect recipes safely on the server main thread
        RecipeCollectorBridge.CollectionResult collected = ctx.runOnMainThread(
            () -> bridge.collect(cap)).get(20, TimeUnit.SECONDS);
        if (collected == null) {
            collected = new RecipeCollectorBridge.CollectionResult(
                Collections.<RecipeRecord>emptyList(), bridge.isGtAvailable(), false, 0);
        }

        // 2. Write chunks to disk asynchronously (guaranteed off the Minecraft main thread)
        final RecipeCollectorBridge.CollectionResult finalCollected = collected;
        RecipeIndexMeta committed = CompletableFuture.supplyAsync(() -> {
            try {
                return persistChunksAndCommit(finalCollected);
            } catch (IOException ioe) {
                throw new RuntimeException(ioe);
            }
        }).get(30, TimeUnit.SECONDS);

        long elapsedNs = System.nanoTime() - t0;
        ctx.recordStageTiming("snapshot", "recipe.index", elapsedNs);
        ctx.recordCacheCount("recipes", committed.totalRecipes);
        ctx.reportBridgeHealth(
            "gt_recipes",
            committed.gtAvailable ? "ACTIVE" : "FALLBACK",
            bridge.getDetectedVersion(),
            "indexed=" + committed.totalRecipes
                + ", gtRecipeMap=" + committed.gtAvailable
                + ", vanilla=" + bridge.isAvailable()
                + ", status=" + committed.status);

        RecipeIndexMeta view = committed.copy();
        overlayMeta(view, getAssets());
        Map<String, Object> out = toMetaMap(view);
        out.put("elapsedMs", Double.valueOf(round2(elapsedNs / 1_000_000.0D)));

        try {
            ctx.publishText("index", "meta", out);
        } catch (Throwable ignored) {}

        return out;
    }

    private RecipeIndexMeta persistChunksAndCommit(RecipeCollectorBridge.CollectionResult collected) throws IOException {
        if (!chunksDir.exists() && !chunksDir.mkdirs()) {
            throw new IOException("Failed to create recipe chunks directory: " + chunksDir.getAbsolutePath());
        }

        List<RecipeRecord> recipes = collected.recipes;
        int total = recipes.size();
        int newChunkCount = total == 0 ? 0 : ((total + chunkSize - 1) / chunkSize);
        long prevRev = this.meta != null ? this.meta.revision : 0L;
        long newRevision = prevRev + 1L;

        // Normalize compatibility fields (category/categoryName/specialValue/stackType) before writing
        for (int i = 0; i < total; i++) {
            normalizeRecordAliases(recipes.get(i));
        }

        // Build sorted category summary
        List<RecipeIndexMeta.CategorySummary> categories = aggregateCategories(recipes, getAssets());

        // Stage new chunk files as *.tmp BEFORE acquiring writeLock so readers aren't blocked during serialization
        List<File> stagedFiles = new ArrayList<File>(newChunkCount);
        try {
            for (int ci = 0; ci < newChunkCount; ci++) {
                int from = ci * chunkSize;
                int to = Math.min(total, from + chunkSize);
                List<RecipeRecord> slice = new ArrayList<RecipeRecord>(to - from);
                for (int j = from; j < to; j++) {
                    slice.add(recipes.get(j));
                }
                RecipeChunkData chunkData = new RecipeChunkData(ci, newChunkCount, newRevision, slice);
                File tmpChunk = new File(chunksDir, chunkFileName(ci) + ".tmp");
                writeJsonFile(tmpChunk, chunkData, COMPACT_GSON);
                stagedFiles.add(tmpChunk);
            }
        } catch (IOException e) {
            for (int i = 0; i < stagedFiles.size(); i++) {
                stagedFiles.get(i).delete();
            }
            throw e;
        }

        RecipeIndexMeta nextMeta = new RecipeIndexMeta();
        nextMeta.available = bridge.isAvailable();
        nextMeta.gtAvailable = collected.gtAvailable;
        nextMeta.status = total > 0 ? "ready" : "empty";
        nextMeta.revision = newRevision;
        nextMeta.totalRecipes = total;
        nextMeta.chunkCount = newChunkCount;
        nextMeta.chunkSize = this.chunkSize;
        nextMeta.builtAt = System.currentTimeMillis();
        nextMeta.truncated = collected.truncated;
        nextMeta.lastError = "";
        nextMeta.categories = categories;

        // Atomic commit under writeLock: swap chunks, prune stale chunks, persist meta.json, clear LRU
        rwLock.writeLock().lock();
        try {
            long totalDiskBytes = 0L;
            for (int ci = 0; ci < newChunkCount; ci++) {
                File tmpChunk = stagedFiles.get(ci);
                File dest = chunkFile(ci);
                moveReplace(tmpChunk, dest);
                totalDiskBytes += dest.length();
            }

            // Delete any stale chunks with index >= newChunkCount
            pruneStaleChunkFiles(newChunkCount);

            // Persist meta.json (two quick passes so stored diskBytes includes meta.json's own size)
            File metaFile = new File(chunksDir, META_FILE_NAME);
            File tmpMeta = new File(chunksDir, META_FILE_NAME + ".tmp");
            nextMeta.diskBytes = totalDiskBytes;
            writeJsonFile(tmpMeta, nextMeta, META_GSON);
            long metaSize = tmpMeta.length();
            nextMeta.diskBytes = totalDiskBytes + metaSize;
            writeJsonFile(tmpMeta, nextMeta, META_GSON);
            moveReplace(tmpMeta, metaFile);
            nextMeta.diskBytes = totalDiskBytes + metaFile.length();

            this.meta = nextMeta;
            synchronized (cacheLock) {
                chunkLru.clear();
                cachedRevision = nextMeta.revision;
            }
        } finally {
            rwLock.writeLock().unlock();
        }

        return nextMeta;
    }

    /**
     * Reads a single chunk from disk (backed by a bounded 8-entry LRU cache).
     * Returns {@code { ok, index, chunkCount, revision, recipes }}.
     */
    public Map<String, Object> getChunk(int index) throws IOException {
        rwLock.readLock().lock();
        try {
            RecipeIndexMeta m = this.meta;
            if (m == null || m.chunkCount <= 0 || !"ready".equals(m.status)) {
                throw new IllegalArgumentException("Recipe index is empty; trigger ext.recipe.rebuild first");
            }
            if (index < 0 || index >= m.chunkCount) {
                throw new IllegalArgumentException(
                    "Chunk index out of bounds: " + index + " (chunkCount=" + m.chunkCount + ")");
            }

            List<RecipeRecord> rawRecipes = loadChunkRecipesLocked(index, m.revision, true);
            List<RecipeRecord> recipes = overlayRecipes(rawRecipes, getAssets());
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("index", Integer.valueOf(index));
            out.put("chunkCount", Integer.valueOf(m.chunkCount));
            out.put("revision", Long.valueOf(m.revision));
            out.put("recipes", recipes);
            return out;
        } finally {
            rwLock.readLock().unlock();
        }
    }

    /** Deletes all chunk files and {@code meta.json}, clears the LRU cache, and resets state to {@code empty}. */
    public Map<String, Object> clearCache() {
        if (building.get()) {
            throw new IllegalStateException("Cannot clear recipe cache while index rebuild is in progress");
        }
        int deleted = 0;
        RecipeIndexMeta empty;
        rwLock.writeLock().lock();
        try {
            if (chunksDir.isDirectory()) {
                File[] files = chunksDir.listFiles();
                if (files != null) {
                    for (int i = 0; i < files.length; i++) {
                        File f = files[i];
                        if (!f.isFile()) continue;
                        String name = f.getName();
                        if (META_FILE_NAME.equals(name)
                            || (name.startsWith(CHUNK_PREFIX) && name.endsWith(CHUNK_SUFFIX))
                            || name.endsWith(".tmp")) {
                            if (f.delete()) {
                                deleted++;
                            }
                        }
                    }
                }
            }
            synchronized (cacheLock) {
                chunkLru.clear();
                cachedRevision = -1L;
            }
            empty = newEmptyMeta(0L);
            this.meta = empty;
        } finally {
            rwLock.writeLock().unlock();
        }

        if (ctx != null) {
            ctx.recordCacheCount("recipes", 0);
        }
        Map<String, Object> out = toMetaMap(empty);
        out.put("deletedFiles", Integer.valueOf(deleted));
        return out;
    }

    /**
     * Streams chunk files cleanly to match {@code query} and {@code category} up to {@code limit}
     * (default {@value #DEFAULT_SEARCH_LIMIT}), enabling AI/Planner/Web search prior to full IndexedDB sync.
     */
    public Map<String, Object> searchServerFallback(String query, String category, int limit) {
        return searchServerFallback(query, category, limit, "all");
    }

    /**
     * Streams chunk files cleanly with optional {@code mode} ({@code "all"} | {@code "output"} | {@code "input"}).
     */
    public Map<String, Object> searchServerFallback(String query, String category, int limit, String mode) {
        String cleanCat = normalizeCategoryFilter(category);
        List<String> cats = cleanCat.isEmpty()
            ? Collections.<String>emptyList()
            : Collections.singletonList(cleanCat);
        return searchServerFallback(query, cats, limit, 0, mode);
    }

    /**
     * Streams chunk files cleanly with multi-category filter, pagination {@code offset}, and {@code mode}.
     */
    public Map<String, Object> searchServerFallback(String query, List<String> categories, int limit, int offset, String mode) {
        int safeLimit = limit <= 0 ? DEFAULT_SEARCH_LIMIT : Math.min(MAX_SEARCH_LIMIT, limit);
        int safeOffset = Math.max(0, offset);
        String cleanQuery = query != null ? query.trim() : "";
        String[] tokens = tokenizeQuery(cleanQuery);
        List<String> cleanCats = normalizeCategoryFilters(categories);
        String primaryCat = cleanCats.size() == 1 ? cleanCats.get(0) : "";
        String cleanMode = normalizeSearchMode(mode);
        AssetRegistry assets = getAssets();

        rwLock.readLock().lock();
        try {
            RecipeIndexMeta m = this.meta;
            List<RecipeRecord> rawMatches = new ArrayList<RecipeRecord>(Math.min(safeLimit, 64));
            int scannedChunks = 0;
            int matchedTotal = 0;
            boolean truncated = false;

            if (m != null && "ready".equals(m.status) && m.chunkCount > 0) {
                // Fast short-circuit if none of the requested categories exist in index
                boolean anyCategoryExists = cleanCats.isEmpty() || hasAnyCategory(m, cleanCats);
                if (anyCategoryExists) {
                    boolean cacheOnMiss = m.chunkCount <= LRU_CAPACITY;
                    outer:
                    for (int ci = 0; ci < m.chunkCount; ci++) {
                        List<RecipeRecord> chunkRecipes;
                        try {
                            chunkRecipes = loadChunkRecipesLocked(ci, m.revision, cacheOnMiss);
                        } catch (IOException ignored) {
                            continue;
                        }
                        scannedChunks++;
                        for (int ri = 0; ri < chunkRecipes.size(); ri++) {
                            RecipeRecord rec = chunkRecipes.get(ri);
                            if (rec == null) continue;
                            if (!matchesCategories(rec, cleanCats)) continue;
                            if (!matchesTokens(rec, tokens, cleanMode, assets)) continue;

                            if (matchedTotal < safeOffset) {
                                matchedTotal++;
                                continue;
                            }
                            if (rawMatches.size() < safeLimit) {
                                rawMatches.add(rec);
                                matchedTotal++;
                            } else {
                                truncated = true;
                                break outer;
                            }
                        }
                    }
                }
            }

            List<RecipeRecord> matches = overlayRecipes(rawMatches, assets);
            queuePageAssets(matches, assets);

            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("status", building.get() ? "building" : (m != null ? m.status : "empty"));
            out.put("revision", Long.valueOf(m != null ? m.revision : 0L));
            out.put("query", cleanQuery);
            out.put("category", primaryCat);
            out.put("categories", cleanCats);
            out.put("mode", cleanMode);
            out.put("limit", Integer.valueOf(safeLimit));
            out.put("offset", Integer.valueOf(safeOffset));
            out.put("scannedChunks", Integer.valueOf(scannedChunks));
            out.put("totalChunks", Integer.valueOf(m != null ? m.chunkCount : 0));
            out.put("truncated", Boolean.valueOf(truncated));
            out.put("count", Integer.valueOf(matches.size()));
            out.put("total", Integer.valueOf(matchedTotal));
            out.put("recipes", matches);
            return out;
        } finally {
            rwLock.readLock().unlock();
        }
    }

    /**
     * Exact NEI {@code R} ({@code mode="output"}) and {@code U} ({@code mode="input"}) lookup.
     * <p>
     * Scans indexed chunks matching exact {@code itemKey} (or wildcard meta {@code @32767}/{@code @-1}/{@code @*})
     * and/or fuzzy {@code query}, aggregates {@code categoryCounts} across ALL matching categories
     * (sorted by {@link RecipeCategoryL10n#priorityRank(String)} + count), and returns a paginated,
     * dynamically localized page filtered by optional {@code category}.
     */
    public Map<String, Object> lookupByItem(String itemKey, String query, String mode,
        String category, int limit, int offset) {
        int safeLimit = limit <= 0 ? DEFAULT_SEARCH_LIMIT : Math.min(MAX_SEARCH_LIMIT, limit);
        int safeOffset = Math.max(0, offset);
        String cleanItemKey = itemKey != null ? itemKey.trim() : "";
        String cleanQuery = query != null ? query.trim() : "";
        ItemKeyMatcher keyMatcher = ItemKeyMatcher.parse(cleanItemKey);
        String[] tokens = tokenizeQuery(cleanQuery);
        String cleanMode = normalizeSearchMode(mode);
        String cleanCat = normalizeCategoryFilter(category);
        AssetRegistry assets = getAssets();

        rwLock.readLock().lock();
        try {
            RecipeIndexMeta m = this.meta;
            List<RecipeRecord> rawMatches = new ArrayList<RecipeRecord>(Math.min(safeLimit, 64));
            Map<String, CategoryAccumulator> catAcc = new LinkedHashMap<String, CategoryAccumulator>();
            int scannedChunks = 0;
            int totalMatchedAll = 0;
            int matchedInCategory = 0;
            boolean truncated = false;

            if (m != null && "ready".equals(m.status) && m.chunkCount > 0) {
                boolean cacheOnMiss = m.chunkCount <= LRU_CAPACITY;
                for (int ci = 0; ci < m.chunkCount; ci++) {
                    List<RecipeRecord> chunkRecipes;
                    try {
                        chunkRecipes = loadChunkRecipesLocked(ci, m.revision, cacheOnMiss);
                    } catch (IOException ignored) {
                        continue;
                    }
                    scannedChunks++;
                    for (int ri = 0; ri < chunkRecipes.size(); ri++) {
                        RecipeRecord rec = chunkRecipes.get(ri);
                        if (rec == null) continue;
                        if (keyMatcher != null && !matchesItemKey(rec, keyMatcher, cleanMode)) continue;
                        if (tokens.length > 0 && !matchesTokens(rec, tokens, cleanMode, assets)) continue;

                        totalMatchedAll++;
                        String catId = (rec.cat != null && !rec.cat.trim().isEmpty()) ? rec.cat.trim() : "unknown";
                        CategoryAccumulator acc = catAcc.get(catId);
                        if (acc == null) {
                            String enLbl = (rec.catEnLabel != null && !rec.catEnLabel.trim().isEmpty())
                                ? rec.catEnLabel.trim()
                                : ((rec.catLabel != null && !rec.catLabel.trim().isEmpty()) ? rec.catLabel.trim() : catId);
                            acc = new CategoryAccumulator(catId, enLbl);
                            catAcc.put(catId, acc);
                        }
                        acc.count++;

                        if (cleanCat.isEmpty() || catId.equalsIgnoreCase(cleanCat)) {
                            if (matchedInCategory < safeOffset) {
                                matchedInCategory++;
                            } else if (rawMatches.size() < safeLimit) {
                                rawMatches.add(rec);
                                matchedInCategory++;
                            } else {
                                matchedInCategory++;
                                truncated = true;
                            }
                        }
                    }
                }
            }

            List<RecipeIndexMeta.CategorySummary> categoryCounts =
                new ArrayList<RecipeIndexMeta.CategorySummary>(catAcc.size());
            for (CategoryAccumulator acc : catAcc.values()) {
                String resolvedLabel = RecipeCategoryL10n.resolveLabel(acc.id, acc.enLabel, assets);
                boolean core = RecipeCategoryL10n.isCoreCategory(acc.id);
                categoryCounts.add(new RecipeIndexMeta.CategorySummary(acc.id, resolvedLabel, acc.enLabel, core, acc.count));
            }
            sortCategorySummaries(categoryCounts);

            List<RecipeRecord> matches = overlayRecipes(rawMatches, assets);
            queuePageAssets(matches, assets);

            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("status", building.get() ? "building" : (m != null ? m.status : "empty"));
            out.put("revision", Long.valueOf(m != null ? m.revision : 0L));
            out.put("itemKey", cleanItemKey);
            out.put("query", cleanQuery);
            out.put("mode", cleanMode);
            out.put("category", cleanCat);
            out.put("limit", Integer.valueOf(safeLimit));
            out.put("offset", Integer.valueOf(safeOffset));
            out.put("scannedChunks", Integer.valueOf(scannedChunks));
            out.put("totalChunks", Integer.valueOf(m != null ? m.chunkCount : 0));
            out.put("truncated", Boolean.valueOf(truncated));
            out.put("count", Integer.valueOf(matches.size()));
            out.put("total", Integer.valueOf(matchedInCategory));
            out.put("totalMatched", Integer.valueOf(totalMatchedAll));
            out.put("categoryCounts", categoryCounts);
            out.put("recipes", matches);
            return out;
        } finally {
            rwLock.readLock().unlock();
        }
    }

    /** Clears in-memory LRU entries on extension disable (leaves persisted chunks intact on disk). */
    public void shutdown() {
        synchronized (cacheLock) {
            chunkLru.clear();
            cachedRevision = -1L;
        }
    }

    /** Returns current count of chunks pinned in the in-memory LRU cache (always {@code <= 8}). */
    public int getLruCacheSize() {
        synchronized (cacheLock) {
            return chunkLru.size();
        }
    }

    public File getChunksDir() {
        return chunksDir;
    }

    // ---- Disk I/O & LRU internals ----

    private List<RecipeRecord> loadChunkRecipesLocked(int index, long expectedRev, boolean storeInLru) throws IOException {
        Integer key = Integer.valueOf(index);
        synchronized (cacheLock) {
            if (cachedRevision == expectedRev) {
                List<RecipeRecord> cached = chunkLru.get(key);
                if (cached != null) {
                    return cached;
                }
            } else {
                chunkLru.clear();
                cachedRevision = expectedRev;
            }
        }

        File file = chunkFile(index);
        if (!file.isFile()) {
            throw new IOException("Recipe chunk file missing: " + file.getName());
        }

        RecipeChunkData parsed;
        try (BufferedReader reader = new BufferedReader(
            new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            parsed = COMPACT_GSON.fromJson(reader, RecipeChunkData.class);
        } catch (Exception e) {
            throw new IOException("Corrupted recipe chunk file: " + file.getName(), e);
        }

        List<RecipeRecord> recipes = (parsed != null && parsed.recipes != null)
            ? Collections.unmodifiableList(parsed.recipes)
            : Collections.<RecipeRecord>emptyList();

        if (storeInLru) {
            synchronized (cacheLock) {
                if (cachedRevision == expectedRev) {
                    chunkLru.put(key, recipes);
                }
            }
        }
        return recipes;
    }

    private RecipeIndexMeta loadMetaFromDisk() {
        File metaFile = new File(chunksDir, META_FILE_NAME);
        if (!metaFile.isFile()) {
            return newEmptyMeta(0L);
        }
        try (BufferedReader reader = new BufferedReader(
            new InputStreamReader(new FileInputStream(metaFile), StandardCharsets.UTF_8))) {
            RecipeIndexMeta loaded = META_GSON.fromJson(reader, RecipeIndexMeta.class);
            if (loaded == null) {
                return newEmptyMeta(0L);
            }
            loaded.available = bridge != null && bridge.isAvailable();
            loaded.gtAvailable = bridge != null && bridge.isGtAvailable();
            if (loaded.chunkSize <= 0) {
                loaded.chunkSize = this.chunkSize;
            }
            if (loaded.categories == null) {
                loaded.categories = new ArrayList<RecipeIndexMeta.CategorySummary>();
            }
            if ("ready".equals(loaded.status) && loaded.chunkCount > 0) {
                // Verify first and last chunk files exist on disk
                if (!chunkFile(0).isFile() || !chunkFile(loaded.chunkCount - 1).isFile()) {
                    if (ctx != null && ctx.logger() != null) {
                        ctx.logger().warn("[ext.recipe] Persisted recipe chunks incomplete on disk; resetting status to empty");
                    }
                    return newEmptyMeta(loaded.revision);
                }
                if (loaded.diskBytes <= 0L) {
                    loaded.diskBytes = computeDiskBytes(loaded.chunkCount);
                }
                synchronized (cacheLock) {
                    cachedRevision = loaded.revision;
                }
                if (ctx != null) {
                    ctx.recordCacheCount("recipes", loaded.totalRecipes);
                }
                return loaded;
            }
            // Any non-ready (e.g. crashed while building) resets cleanly to empty while retaining revision
            return newEmptyMeta(loaded.revision);
        } catch (Exception e) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.recipe] Failed to read chunks/meta.json; starting with empty recipe index", e);
            }
            return newEmptyMeta(0L);
        }
    }

    private RecipeIndexMeta newEmptyMeta(long revision) {
        RecipeIndexMeta m = new RecipeIndexMeta();
        m.available = bridge != null && bridge.isAvailable();
        m.gtAvailable = bridge != null && bridge.isGtAvailable();
        m.status = "empty";
        m.revision = Math.max(0L, revision);
        m.totalRecipes = 0;
        m.chunkCount = 0;
        m.chunkSize = this.chunkSize;
        m.diskBytes = 0L;
        m.builtAt = 0L;
        m.truncated = false;
        m.lastError = "";
        m.categories = new ArrayList<RecipeIndexMeta.CategorySummary>();
        return m;
    }

    private void recordRebuildError(Throwable t) {
        String msg = t != null && t.getMessage() != null ? t.getMessage()
            : (t != null ? t.getClass().getSimpleName() : "unknown error");
        RecipeIndexMeta cur = this.meta.copy();
        cur.lastError = msg;
        if ("building".equals(cur.status)) {
            cur.status = cur.chunkCount > 0 ? "ready" : "empty";
        }
        this.meta = cur;
        if (ctx != null && ctx.logger() != null) {
            ctx.logger().warn("[ext.recipe] Recipe index rebuild failed: {}", msg, t);
        }
    }

    private void pruneStaleChunkFiles(int newChunkCount) {
        if (!chunksDir.isDirectory()) return;
        File[] files = chunksDir.listFiles();
        if (files == null) return;
        for (int i = 0; i < files.length; i++) {
            File f = files[i];
            if (!f.isFile()) continue;
            String name = f.getName();
            if (name.endsWith(".tmp")) {
                f.delete();
                continue;
            }
            if (name.startsWith(CHUNK_PREFIX) && name.endsWith(CHUNK_SUFFIX)) {
                String numPart = name.substring(CHUNK_PREFIX.length(), name.length() - CHUNK_SUFFIX.length());
                try {
                    int idx = Integer.parseInt(numPart);
                    if (idx < 0 || idx >= newChunkCount) {
                        f.delete();
                    }
                } catch (NumberFormatException ignored) {}
            }
        }
    }

    private long computeDiskBytes(int chunkCount) {
        long bytes = 0L;
        File metaFile = new File(chunksDir, META_FILE_NAME);
        if (metaFile.isFile()) {
            bytes += metaFile.length();
        }
        for (int i = 0; i < chunkCount; i++) {
            File cf = chunkFile(i);
            if (cf.isFile()) {
                bytes += cf.length();
            }
        }
        return bytes;
    }

    private File chunkFile(int index) {
        return new File(chunksDir, chunkFileName(index));
    }

    private static String chunkFileName(int index) {
        return CHUNK_PREFIX + index + CHUNK_SUFFIX;
    }

    private static void writeJsonFile(File file, Object obj, Gson gson) throws IOException {
        try (BufferedWriter writer = new BufferedWriter(
            new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8))) {
            gson.toJson(obj, writer);
        }
    }

    private static void moveReplace(File src, File dest) throws IOException {
        try {
            Files.move(src.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ex) {
            if (dest.exists() && !dest.delete()) {
                throw ex;
            }
            Files.move(src.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    // ---- Dynamic zh_CN localization overlay & asset queueing ----

    private AssetRegistry getAssets() {
        return ctx != null ? ctx.assets() : null;
    }

    private static void overlayMeta(RecipeIndexMeta snap, AssetRegistry assets) {
        if (snap == null || snap.categories == null) return;
        for (int i = 0; i < snap.categories.size(); i++) {
            RecipeIndexMeta.CategorySummary cs = snap.categories.get(i);
            if (cs == null) continue;
            String enFallback = (cs.enLabel != null && !cs.enLabel.trim().isEmpty())
                ? cs.enLabel.trim()
                : cs.label;
            if (cs.enLabel == null || cs.enLabel.trim().isEmpty()) {
                cs.enLabel = enFallback;
            }
            cs.label = RecipeCategoryL10n.resolveLabel(cs.id, enFallback, assets);
            cs.core = RecipeCategoryL10n.isCoreCategory(cs.id);
        }
        sortCategorySummaries(snap.categories);
    }

    private static List<RecipeRecord> overlayRecipes(List<RecipeRecord> source, AssetRegistry assets) {
        if (source == null || source.isEmpty()) {
            return Collections.emptyList();
        }
        List<RecipeRecord> out = new ArrayList<RecipeRecord>(source.size());
        for (int i = 0; i < source.size(); i++) {
            RecipeRecord raw = source.get(i);
            if (raw != null) {
                out.add(overlayRecipe(raw, assets));
            }
        }
        return out;
    }

    private static RecipeRecord overlayRecipe(RecipeRecord raw, AssetRegistry assets) {
        RecipeRecord r = raw.copy();
        if (r.category == null || r.category.isEmpty()) {
            r.category = r.cat;
        }
        if (r.amps <= 0) {
            r.amps = 1;
        }
        if (r.special != 0 && r.specialValue == null) {
            r.specialValue = Integer.valueOf(r.special);
        }
        String enCat = (r.catEnLabel != null && !r.catEnLabel.trim().isEmpty())
            ? r.catEnLabel.trim()
            : ((r.catLabel != null && !r.catLabel.trim().isEmpty()) ? r.catLabel.trim() : r.cat);
        r.catEnLabel = enCat;
        String resolvedCat = RecipeCategoryL10n.resolveLabel(r.cat, enCat, assets);
        r.catLabel = resolvedCat;
        r.categoryName = resolvedCat;

        overlayStackList(r.inputs, true, assets);
        overlayStackList(r.outputs, false, assets);
        return r;
    }

    private static void overlayStackList(List<RecipeStackRef> stacks, boolean isInput, AssetRegistry assets) {
        if (stacks == null) return;
        for (int i = 0; i < stacks.size(); i++) {
            RecipeStackRef s = stacks.get(i);
            if (s == null) continue;
            if (s.stackType == null || s.stackType.isEmpty()) {
                s.stackType = s.fluid ? "fluid" : "item";
            }
            if (s.chance <= 0) {
                s.chance = 10000;
            }
            if (s.enName == null || s.enName.trim().isEmpty()) {
                s.enName = s.name;
            }
            if (isInput && !s.catalyst && !s.fluid
                && (s.amount == 0 || (s.regName != null && s.regName.contains("integrated_circuit")))) {
                s.catalyst = true;
            }
            String iconKey = (s.iconKey != null && !s.iconKey.isEmpty()) ? s.iconKey : s.key;
            String unloc = effectiveUnlocName(s);
            String baseName = (s.name != null && !s.name.trim().isEmpty()) ? s.name : s.enName;
            String resolved = RecipeCategoryL10n.resolveStackName(iconKey, unloc, baseName, assets);
            if (resolved != null && !resolved.isEmpty()) {
                s.name = resolved;
            }
        }
    }

    private static String effectiveUnlocName(RecipeStackRef s) {
        if (s.unlocName != null && !s.unlocName.trim().isEmpty()) {
            return s.unlocName.trim();
        }
        if (s.fluid && s.regName != null && !s.regName.trim().isEmpty()) {
            return "fluid." + s.regName.trim();
        }
        return null;
    }

    private static void queuePageAssets(List<RecipeRecord> page, AssetRegistry assets) {
        if (assets == null || page == null || page.isEmpty()) {
            return;
        }
        Set<String> seen = new HashSet<String>(64);
        for (int i = 0; i < page.size() && seen.size() < MAX_PAGE_ASSET_REQUESTS; i++) {
            RecipeRecord rec = page.get(i);
            if (rec == null) continue;
            queueStackAssets(rec.outputs, assets, seen);
            if (seen.size() >= MAX_PAGE_ASSET_REQUESTS) break;
            queueStackAssets(rec.inputs, assets, seen);
        }
    }

    private static void queueStackAssets(List<RecipeStackRef> stacks, AssetRegistry assets, Set<String> seen) {
        if (stacks == null) return;
        for (int i = 0; i < stacks.size() && seen.size() < MAX_PAGE_ASSET_REQUESTS; i++) {
            RecipeStackRef ref = stacks.get(i);
            if (ref == null) continue;
            String iconKey = (ref.iconKey != null && !ref.iconKey.isEmpty()) ? ref.iconKey : ref.key;
            if (iconKey == null || iconKey.isEmpty()) continue;
            if (!seen.add(iconKey)) continue;
            if (ref.regName == null || ref.regName.isEmpty()) continue;
            String kind = ref.fluid ? "fluid" : "item";
            assets.registerIconDescriptor(iconKey, kind, ref.regName, ref.meta);
            if (assets.getLocalizedName(iconKey) == null) {
                assets.requestLocalizedName(iconKey, kind, ref.regName, ref.meta);
            }
        }
    }

    // ---- Search & aggregation helpers ----

    private static final class CategoryAccumulator {
        final String id;
        final String enLabel;
        int count;

        CategoryAccumulator(String id, String enLabel) {
            this.id = id;
            this.enLabel = enLabel;
        }
    }

    private static final class ItemKeyMatcher {
        final String rawLower;
        final boolean isFluid;
        final boolean wildcardMeta;
        final String regNameLower;
        final int meta;

        private ItemKeyMatcher(String rawLower, boolean isFluid, boolean wildcardMeta, String regNameLower, int meta) {
            this.rawLower = rawLower;
            this.isFluid = isFluid;
            this.wildcardMeta = wildcardMeta;
            this.regNameLower = regNameLower;
            this.meta = meta;
        }

        static ItemKeyMatcher parse(String raw) {
            if (raw == null) return null;
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) return null;
            String lower = trimmed.toLowerCase(Locale.ROOT);
            if (lower.startsWith("fluid:")) {
                String rest = lower.substring("fluid:".length()).trim();
                int at = rest.lastIndexOf('@');
                if (at >= 0) {
                    rest = rest.substring(0, at).trim();
                }
                if (rest.isEmpty()) return null;
                return new ItemKeyMatcher("fluid:" + rest, true, true, rest, 0);
            }
            String rest = lower.startsWith("item:") ? lower.substring("item:".length()).trim() : lower;
            if (rest.isEmpty()) return null;
            int at = rest.lastIndexOf('@');
            if (at < 0) {
                return new ItemKeyMatcher("item:" + rest, false, true, rest, 0);
            }
            String reg = rest.substring(0, at).trim();
            String metaPart = rest.substring(at + 1).trim();
            if (reg.isEmpty()) return null;
            if (metaPart.isEmpty() || "*".equals(metaPart)) {
                return new ItemKeyMatcher("item:" + reg + "@*", false, true, reg, 0);
            }
            try {
                int parsedMeta = Integer.parseInt(metaPart);
                boolean wild = (parsedMeta == 32767 || parsedMeta < 0);
                return new ItemKeyMatcher("item:" + reg + "@" + parsedMeta, false, wild, reg, parsedMeta);
            } catch (NumberFormatException e) {
                return new ItemKeyMatcher(lower, false, true, reg, 0);
            }
        }

        boolean matches(RecipeStackRef s) {
            if (s == null) return false;
            if (!wildcardMeta) {
                if (s.key != null && s.key.equalsIgnoreCase(rawLower)) return true;
                if (s.iconKey != null && s.iconKey.equalsIgnoreCase(rawLower)) return true;
            }
            if (isFluid) {
                if (!s.fluid) return false;
                if (s.regName != null && s.regName.equalsIgnoreCase(regNameLower)) return true;
                String fKey = "fluid:" + regNameLower;
                return (s.key != null && s.key.equalsIgnoreCase(fKey))
                    || (s.iconKey != null && s.iconKey.equalsIgnoreCase(fKey));
            }
            if (s.fluid) return false;
            boolean regMatches = (s.regName != null && s.regName.equalsIgnoreCase(regNameLower));
            if (!regMatches && s.key != null) {
                String kLower = s.key.toLowerCase(Locale.ROOT);
                regMatches = kLower.equals("item:" + regNameLower)
                    || kLower.startsWith("item:" + regNameLower + "@");
            }
            if (!regMatches) return false;
            return wildcardMeta || s.meta == meta || s.meta == 32767 || s.meta < 0;
        }
    }

    private static boolean matchesItemKey(RecipeRecord rec, ItemKeyMatcher matcher, String mode) {
        if ("output".equals(mode)) {
            return stacksMatchItemKey(rec.outputs, matcher);
        }
        if ("input".equals(mode)) {
            return stacksMatchItemKey(rec.inputs, matcher);
        }
        return stacksMatchItemKey(rec.outputs, matcher) || stacksMatchItemKey(rec.inputs, matcher);
    }

    private static boolean stacksMatchItemKey(List<RecipeStackRef> stacks, ItemKeyMatcher matcher) {
        if (stacks == null) return false;
        for (int i = 0; i < stacks.size(); i++) {
            if (matcher.matches(stacks.get(i))) {
                return true;
            }
        }
        return false;
    }

    private static List<RecipeIndexMeta.CategorySummary> aggregateCategories(List<RecipeRecord> recipes, AssetRegistry assets) {
        Map<String, RecipeIndexMeta.CategorySummary> byCat =
            new LinkedHashMap<String, RecipeIndexMeta.CategorySummary>();
        for (int i = 0; i < recipes.size(); i++) {
            RecipeRecord r = recipes.get(i);
            if (r == null) continue;
            String cat = (r.cat != null && !r.cat.trim().isEmpty()) ? r.cat.trim() : "unknown";
            RecipeIndexMeta.CategorySummary cs = byCat.get(cat);
            if (cs == null) {
                String enLabel = (r.catEnLabel != null && !r.catEnLabel.trim().isEmpty())
                    ? r.catEnLabel.trim()
                    : ((r.catLabel != null && !r.catLabel.trim().isEmpty()) ? r.catLabel.trim() : cat);
                String label = RecipeCategoryL10n.resolveLabel(cat, enLabel, assets);
                boolean core = RecipeCategoryL10n.isCoreCategory(cat);
                cs = new RecipeIndexMeta.CategorySummary(cat, label, enLabel, core, 0);
                byCat.put(cat, cs);
            }
            cs.count++;
        }
        List<RecipeIndexMeta.CategorySummary> list =
            new ArrayList<RecipeIndexMeta.CategorySummary>(byCat.values());
        sortCategorySummaries(list);
        return list;
    }

    private static void sortCategorySummaries(List<RecipeIndexMeta.CategorySummary> list) {
        Collections.sort(list, new Comparator<RecipeIndexMeta.CategorySummary>() {
            @Override
            public int compare(RecipeIndexMeta.CategorySummary a, RecipeIndexMeta.CategorySummary b) {
                int pa = RecipeCategoryL10n.priorityRank(a.id);
                int pb = RecipeCategoryL10n.priorityRank(b.id);
                if (pa != pb) return Integer.compare(pa, pb);
                if (a.count != b.count) return Integer.compare(b.count, a.count);
                return a.id.compareToIgnoreCase(b.id);
            }
        });
    }

    private static void normalizeRecordAliases(RecipeRecord r) {
        if (r == null) return;
        if (r.category == null || r.category.isEmpty()) {
            r.category = r.cat;
        }
        if (r.catEnLabel == null || r.catEnLabel.trim().isEmpty()) {
            r.catEnLabel = (r.catLabel != null && !r.catLabel.trim().isEmpty()) ? r.catLabel.trim() : r.cat;
        }
        if (r.categoryName == null || r.categoryName.isEmpty()) {
            r.categoryName = (r.catLabel != null && !r.catLabel.isEmpty()) ? r.catLabel : r.cat;
        }
        if (r.amps <= 0) {
            r.amps = 1;
        }
        if (r.special != 0 && r.specialValue == null) {
            r.specialValue = Integer.valueOf(r.special);
        }
        normalizeStackList(r.inputs, true);
        normalizeStackList(r.outputs, false);
    }

    private static void normalizeStackList(List<RecipeStackRef> stacks, boolean isInput) {
        if (stacks == null) return;
        for (int i = 0; i < stacks.size(); i++) {
            RecipeStackRef s = stacks.get(i);
            if (s == null) continue;
            if (s.stackType == null || s.stackType.isEmpty()) {
                s.stackType = s.fluid ? "fluid" : "item";
            }
            if (s.chance <= 0) {
                s.chance = 10000;
            }
            if (s.enName == null || s.enName.trim().isEmpty()) {
                s.enName = s.name;
            }
            if (isInput && !s.catalyst && !s.fluid
                && (s.amount == 0 || (s.regName != null && s.regName.contains("integrated_circuit")))) {
                s.catalyst = true;
            }
        }
    }

    private static boolean hasAnyCategory(RecipeIndexMeta m, List<String> cleanCats) {
        if (m.categories == null) return true;
        for (int i = 0; i < cleanCats.size(); i++) {
            String target = cleanCats.get(i);
            for (int j = 0; j < m.categories.size(); j++) {
                RecipeIndexMeta.CategorySummary cs = m.categories.get(j);
                if (cs != null && cs.id != null && cs.id.equalsIgnoreCase(target) && cs.count > 0) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean matchesCategories(RecipeRecord rec, List<String> cleanCats) {
        if (cleanCats.isEmpty()) return true;
        if (rec.cat == null) return false;
        for (int i = 0; i < cleanCats.size(); i++) {
            if (rec.cat.equalsIgnoreCase(cleanCats.get(i))) {
                return true;
            }
        }
        return false;
    }

    private static List<String> normalizeCategoryFilters(List<String> categories) {
        if (categories == null || categories.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<String>(categories.size());
        for (int i = 0; i < categories.size(); i++) {
            String c = normalizeCategoryFilter(categories.get(i));
            if (!c.isEmpty() && !out.contains(c)) {
                out.add(c);
            }
        }
        return out;
    }

    private static boolean matchesTokens(RecipeRecord rec, String[] tokens, String mode, AssetRegistry assets) {
        if (tokens.length == 0) return true;
        for (int i = 0; i < tokens.length; i++) {
            if (!matchesSingleToken(rec, tokens[i], mode, assets)) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesSingleToken(RecipeRecord rec, String tok, String mode, AssetRegistry assets) {
        if ("output".equals(mode)) {
            return stacksMatchToken(rec.outputs, tok, assets);
        }
        if ("input".equals(mode)) {
            return stacksMatchToken(rec.inputs, tok, assets);
        }
        // mode == "all": outputs, inputs, category id/label (EN + live zh_CN), recipe id
        if (stacksMatchToken(rec.outputs, tok, assets)) return true;
        if (stacksMatchToken(rec.inputs, tok, assets)) return true;
        if (containsLower(rec.cat, tok)) return true;
        if (containsLower(rec.catLabel, tok)) return true;
        if (containsLower(rec.catEnLabel, tok)) return true;
        String resolvedCat = RecipeCategoryL10n.resolveLabel(
            rec.cat, rec.catEnLabel != null ? rec.catEnLabel : rec.catLabel, assets);
        if (containsLower(resolvedCat, tok)) return true;
        return containsLower(rec.id, tok);
    }

    private static boolean stacksMatchToken(List<RecipeStackRef> stacks, String tok, AssetRegistry assets) {
        if (stacks == null) return false;
        for (int i = 0; i < stacks.size(); i++) {
            RecipeStackRef s = stacks.get(i);
            if (s == null) continue;
            if (containsLower(s.name, tok)
                || containsLower(s.enName, tok)
                || containsLower(s.regName, tok)
                || containsLower(s.key, tok)
                || containsLower(s.unlocName, tok)) {
                return true;
            }
            if (assets != null) {
                String iconKey = (s.iconKey != null && !s.iconKey.isEmpty()) ? s.iconKey : s.key;
                String dynamicZh = RecipeCategoryL10n.resolveStackName(iconKey, effectiveUnlocName(s), null, assets);
                if (containsLower(dynamicZh, tok)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean containsLower(String value, String lowerNeedle) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(lowerNeedle);
    }

    private static String[] tokenizeQuery(String query) {
        if (query == null || query.trim().isEmpty()) {
            return new String[0];
        }
        String[] raw = query.trim().toLowerCase(Locale.ROOT).split("\\s+");
        List<String> nonEmpty = new ArrayList<String>(raw.length);
        for (int i = 0; i < raw.length; i++) {
            if (raw[i] != null && !raw[i].isEmpty()) {
                nonEmpty.add(raw[i]);
            }
        }
        return nonEmpty.toArray(new String[nonEmpty.size()]);
    }

    private static String normalizeCategoryFilter(String category) {
        if (category == null) return "";
        String trimmed = category.trim();
        if (trimmed.isEmpty() || "all".equalsIgnoreCase(trimmed)) {
            return "";
        }
        return trimmed;
    }

    private static String normalizeSearchMode(String mode) {
        if (mode == null) return "all";
        String lower = mode.trim().toLowerCase(Locale.ROOT);
        if ("output".equals(lower) || "outputs".equals(lower) || "produces".equals(lower)
            || "r".equals(lower) || "recipe".equals(lower) || "recipes".equals(lower)) {
            return "output";
        }
        if ("input".equals(lower) || "inputs".equals(lower) || "uses".equals(lower)
            || "u".equals(lower) || "usage".equals(lower) || "usages".equals(lower)) {
            return "input";
        }
        return "all";
    }

    private static Map<String, Object> toMetaMap(RecipeIndexMeta m) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("available", Boolean.valueOf(m.available));
        out.put("gtAvailable", Boolean.valueOf(m.gtAvailable));
        out.put("status", m.status != null ? m.status : "empty");
        out.put("building", Boolean.valueOf("building".equals(m.status)));
        out.put("revision", Long.valueOf(m.revision));
        out.put("totalRecipes", Integer.valueOf(m.totalRecipes));
        out.put("chunkCount", Integer.valueOf(m.chunkCount));
        out.put("chunkSize", Integer.valueOf(m.chunkSize));
        out.put("diskBytes", Long.valueOf(m.diskBytes));
        out.put("diskSizeBytes", Long.valueOf(m.diskBytes));
        out.put("builtAt", Long.valueOf(m.builtAt));
        out.put("truncated", Boolean.valueOf(m.truncated));
        out.put("categories", m.categories != null ? m.categories : Collections.<RecipeIndexMeta.CategorySummary>emptyList());
        if (m.lastError != null && !m.lastError.isEmpty()) {
            out.put("lastError", m.lastError);
        }
        return out;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0D) / 100.0D;
    }
}
