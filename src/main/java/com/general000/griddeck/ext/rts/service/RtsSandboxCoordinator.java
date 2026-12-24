package com.general000.griddeck.ext.rts.service;

import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.TickSliceJob;
import com.general000.griddeck.ext.rts.bridge.RtsWorldBridge;
import com.general000.griddeck.ext.rts.model.RtsAnchorInfo;
import com.general000.griddeck.ext.rts.model.RtsBlockInspect;
import com.general000.griddeck.ext.rts.model.RtsChunkSnapshot;
import com.general000.griddeck.ext.rts.model.RtsEntityMarker;
import com.general000.griddeck.ext.rts.model.RtsMachineInfo;
import com.general000.griddeck.ext.rts.model.RtsPaletteEntry;

/**
 * Core coordinator for {@code ext.rts} (D1-A, D3-B, D4-A, R3, R6, R7, R9):
 * <ul>
 *   <li>Issues one high-entropy random sub-topic {@code view:<randomViewId>:world} per viewing session.</li>
 *   <li>Shares underlying chunk surface scans across concurrent viewers on the same anchor while strictly clipping
 *       voxels, machines, entities, and unloaded indicators to each session's own {@code effectiveRadius} &amp; {@code showPipes}.</li>
 *   <li>Runs cooperative main-thread {@link TickSliceJob} strictly within {@code 0.75 * budgetNanos} (capped at 0.75 ms)
 *       and drains per-session binary queues serially on Core's async pool under per-session bandwidth budget.</li>
 *   <li>Hibernates completely (0 scans, 0 frames) and releases on-demand Forge chunk tickets 5 seconds after the last
 *       viewer leaves an anchor.</li>
 * </ul>
 */
public final class RtsSandboxCoordinator implements RtsWorldBridge.WorldDirtyListener, RtsAnchorRegistry.ChangeListener {

    private static final String TASK_SCAN_JOB = "rts_surface_scan";
    private static final String TASK_ASYNC_PUMP = "rts_async_pump";
    private static final String TASK_MOBILE_REAPER = "rts_mobile_reaper";

    private static final long IDLE_TICKET_RELEASE_NANOS = 5_000_000_000L; // 5s zero-subscriber delay (R6)
    private static final long UNSUBSCRIBED_VIEW_GRACE_MS = 12_000L;
    private static final long SLICE_MIN_INTERVAL_MS = 250L;
    private static final long SCALE_REPORT_INTERVAL_MS = 5_000L;
    private static final int MAX_ENTITIES_PER_PUSH = 256;

    private static final SecureRandom RNG = new SecureRandom();

    private static final class OutboundFrame {
        final byte op;
        final byte[] payload;
        final boolean compress;
        final boolean isLastChunk;

        OutboundFrame(byte op, byte[] payload, boolean compress, boolean isLastChunk) {
            this.op = op;
            this.payload = payload;
            this.compress = compress;
            this.isLastChunk = isLastChunk;
        }
    }

    private static final class PendingSliceJob {
        final String viewId;
        final int epoch;
        final int sliceSeq;
        final int yMin;
        final int yMax;
        final List<RtsGeometry.ChunkCoord> remainingChunks;
        int cursor = 0;

        PendingSliceJob(String viewId, int epoch, int sliceSeq, int yMin, int yMax,
            List<RtsGeometry.ChunkCoord> chunks) {
            this.viewId = viewId;
            this.epoch = epoch;
            this.sliceSeq = sliceSeq;
            this.yMin = yMin;
            this.yMax = yMax;
            this.remainingChunks = chunks;
        }
    }

    private static final class ViewSession {
        final String viewId;
        final String sessionId;
        final String username;
        final boolean isOp;
        final String anchorId;
        final int epoch;
        final String subTopic;
        final String fullTopic;
        final long openedAtMs;

        volatile boolean subscribed;
        volatile boolean closed;

        // Cached tier parameters (updated via onSessionTierChanged)
        volatile int tierMaxVisibleRadius = 32;
        volatile int tierVoxelRefreshMs = 2500;
        volatile int tierEntityHz = 2;
        volatile boolean tierShowPipes = true;
        volatile String tierRenderQuality = "medium";
        volatile int effectiveRadius = 16;

        // Per-session sync state (ConcurrentHashMap prevents unsynchronized cross-thread races)
        volatile int sentPaletteRev = 0;
        final ConcurrentHashMap<String, Integer> sentChunkRevs = new ConcurrentHashMap<String, Integer>();
        volatile int lastUnloadedHash = 0;
        int unloadedStateRev = 0;
        int entityTickSeq = 0;
        volatile long lastEntityPushMs = 0L;
        int sliceSeqCounter = 0;
        long lastSliceRequestMs = 0L;

        // Per-session token-bucket bandwidth governor (bytes)
        double budgetTokens;
        long lastBudgetRefillNanos;
        final ConcurrentLinkedDeque<OutboundFrame> outboundQueue = new ConcurrentLinkedDeque<OutboundFrame>();

        ViewSession(String viewId, String sessionId, String username, boolean isOp, String anchorId, int epoch,
            int initialBudgetBytes) {
            this.viewId = viewId;
            this.sessionId = sessionId;
            this.username = username;
            this.isOp = isOp;
            this.anchorId = anchorId;
            this.epoch = epoch;
            this.subTopic = "view:" + viewId + ":world";
            this.fullTopic = "ext.rts:" + this.subTopic;
            this.openedAtMs = System.currentTimeMillis();
            this.budgetTokens = initialBudgetBytes;
            this.lastBudgetRefillNanos = System.nanoTime();
        }
    }

    private static final class AnchorScanState {
        final String anchorId;
        RtsAnchorInfo lastInfo;
        final RtsPaletteManager palette = new RtsPaletteManager();
        final Map<String, RtsChunkSnapshot> chunks = new ConcurrentHashMap<String, RtsChunkSnapshot>();
        final LinkedHashSet<String> dirtyChunkKeys = new LinkedHashSet<String>();
        List<RtsGeometry.ChunkCoord> orderedChunks = Collections.emptyList();
        RtsGeometry.ChunkCoord inProgressChunk = null;
        boolean entityScanInProgress = false;
        int rollingCursor = 0;
        long lastRollingCheckMs = 0L;
        volatile List<RtsEntityMarker> latestEntities = Collections.emptyList();
        long lastEntityScanMs = 0L;
        int activeMaxRadius = 0;
        int leasedRadius = 0;
        boolean allowWorldgen = false;
        long idleSinceNanos = 0L; // 0 when active viewers > 0

        AnchorScanState(String anchorId, RtsAnchorInfo info) {
            this.anchorId = anchorId;
            this.lastInfo = info;
        }
    }

    private final GridDeckContext ctx;
    private final RtsWorldBridge worldBridge;
    private final RtsSettingsStore settingsStore;
    private final RtsAnchorRegistry anchorRegistry;
    private final RtsScaleProfiler scaleProfiler = new RtsScaleProfiler();

    private final Object stateLock = new Object();
    private final Map<String, ViewSession> viewsById = new HashMap<String, ViewSession>();
    private final Map<String, String> activeViewBySession = new HashMap<String, String>();
    private final Map<String, AnchorScanState> anchorStates = new HashMap<String, AnchorScanState>();
    private final Deque<PendingSliceJob> pendingSlices = new ArrayDeque<PendingSliceJob>();

    private final AtomicInteger epochSeq = new AtomicInteger(0);
    private final AtomicBoolean tasksRunning = new AtomicBoolean(false);
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);

    private int anchorRoundRobinIdx = 0;
    private long lastScaleReportMs = 0L;
    private volatile Runnable periodicCleanupHook;

    public RtsSandboxCoordinator(GridDeckContext ctx, RtsWorldBridge worldBridge,
        RtsSettingsStore settingsStore, RtsAnchorRegistry anchorRegistry) {
        this.ctx = ctx;
        this.worldBridge = worldBridge;
        this.settingsStore = settingsStore;
        this.anchorRegistry = anchorRegistry;
    }

    public void setPeriodicCleanupHook(Runnable hook) {
        this.periodicCleanupHook = hook;
    }

    public void start() {
        shuttingDown.set(false);
        worldBridge.attach(this);
        anchorRegistry.setChangeListener(this);

        // Listen for session tier/custom override updates (H14: cache params per session)
        ctx.tiers().onSessionTierChanged((sid, vals) -> onSessionTierChanged(sid));

        // Listen for per-view topic subscribe/unsubscribe transitions (D1-A + R6)
        ctx.onTopicActivity("view:", (subTopic, count, active) -> onViewTopicActivity(subTopic, count, active));

        // Low-frequency 5s mobile anchor reaper runs even at 0 subscribers (H16)
        ctx.scheduleAsync(TASK_MOBILE_REAPER, () -> {
            if (!shuttingDown.get()) {
                anchorRegistry.reapExpired();
                checkIdleAnchorsForDelayedRelease();
                Runnable hook = periodicCleanupHook;
                if (hook != null) {
                    hook.run();
                }
            }
        }, 5_000L);

        // Rebuild validated persistent chunk-loader tickets on server main thread
        ctx.runOnMainThread(() -> {
            worldBridge.rebuildPersistentTickets();
            return Boolean.TRUE;
        });
    }

    public void onServerStopping() {
        shuttingDown.set(true);
        stopActiveTasks();
        synchronized (stateLock) {
            for (ViewSession v : viewsById.values()) {
                v.closed = true;
            }
            viewsById.clear();
            activeViewBySession.clear();
            pendingSlices.clear();
            anchorStates.clear();
        }
        worldBridge.onServerStopping();
    }

    public void shutdown() {
        shuttingDown.set(true);
        ctx.cancelTask(TASK_MOBILE_REAPER);
        stopActiveTasks();
        synchronized (stateLock) {
            viewsById.clear();
            activeViewBySession.clear();
            pendingSlices.clear();
            anchorStates.clear();
        }
        anchorRegistry.setChangeListener(null);
        anchorRegistry.clearMobileLeases();
        worldBridge.detach();
    }

    // ---- RPC Handlers ----

    public Map<String, Object> handleNodesList(String sessionId, String username, boolean isOp, int page, int pageSize) {
        String role = RtsAnchorRegistry.resolveRole(ctx, sessionId, isOp);
        String guestOwner = RtsAnchorRegistry.resolveGuestOwner(ctx, sessionId);
        List<RtsAnchorInfo> raw = anchorRegistry.listAllAnchors();
        List<RtsAnchorInfo> all = new ArrayList<RtsAnchorInfo>(raw.size());
        synchronized (stateLock) {
            for (RtsAnchorInfo a : raw) {
                if (!RtsAnchorRegistry.canAccessAnchor(a, username, isOp, role, guestOwner, false)) {
                    continue;
                }
                enrichAnchorMetricsLocked(a);
                all.add(a);
            }
        }
        int total = all.size();
        List<RtsAnchorInfo> slice = all;
        if (pageSize > 0 && total > pageSize) {
            int p = Math.max(1, page);
            int from = Math.min(total, (p - 1) * pageSize);
            int to = Math.min(total, from + pageSize);
            slice = all.subList(from, to);
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("gtAvailable", Boolean.valueOf(worldBridge.isGtAvailable()));
        out.put("total", Integer.valueOf(total));
        out.put("anchors", slice);
        return out;
    }

    public Map<String, Object> handleNodeRename(String anchorId, String newName, String user, boolean isOp) {
        if (anchorId == null || !anchorId.startsWith(RtsAnchorRegistry.FIXED_PREFIX)) {
            throw new IllegalArgumentException("仅支持重命名固定 RTS 指挥节点 (fixed:...)");
        }
        if (newName == null || newName.trim().isEmpty()) {
            throw new IllegalArgumentException("节点名称不能为空");
        }
        final String trimmed = newName.trim().length() > 48 ? newName.trim().substring(0, 48) : newName.trim();
        Boolean renamed = runMainSync(() -> Boolean.valueOf(worldBridge.renameFixedNode(anchorId, trimmed, user, isOp)));
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("renamed", Boolean.valueOf(Boolean.TRUE.equals(renamed)));
        return out;
    }

    public Map<String, Object> handleVirtualNodeCreate(
        String name, int dim, int x, int y, int z, int tier, String user, boolean isOp) {
        if (!ctx.isServerOnlyMode() && !isOp) {
            throw new SecurityException("双端模式下仅 OP 可手动创建虚拟坐标节点（请优先放置 RTS 指挥节点方块）");
        }
        if (!RtsGeometry.isValidWorldCoord(x, z)) {
            throw new IllegalArgumentException(
                "虚拟节点坐标超出 Minecraft 世界边界 (±" + RtsGeometry.MAX_WORLD_COORD + ")");
        }
        if (y < RtsGeometry.MIN_Y || y > RtsGeometry.MAX_Y) {
            throw new IllegalArgumentException("Y 坐标必须在 0..255 之间");
        }
        final int safeTier = Math.max(1, Math.min(3, tier > 0 ? tier : 2));
        final int maxR = settingsStore.snapshot().maxRadius;
        RtsAnchorInfo created = runMainSync(() -> {
            if (!isOp && !worldBridge.isDimensionLoaded(dim)) {
                throw new IllegalArgumentException("目标维度 D" + dim + " 未加载，非 OP 无法跨未加载维度创建虚拟节点");
            }
            return worldBridge.createVirtualAnchor(name, dim, x, y, z, safeTier, user, isOp, maxR);
        });
        ctx.recordAudit(
            "rts",
            user,
            "nodes.create",
            created != null ? created.anchorId : ("D" + dim + "(" + x + "," + y + "," + z + ")"),
            "virtual=true, dim=" + dim + ", pos=" + x + "," + y + "," + z + ", tier=" + safeTier);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("anchor", created);
        return out;
    }

    public Map<String, Object> handleVirtualNodeDelete(String anchorId, String user, boolean isOp) {
        if (anchorId == null || !anchorId.startsWith(RtsAnchorRegistry.FIXED_PREFIX)) {
            throw new IllegalArgumentException("无效的虚拟节点 anchorId");
        }
        Boolean deleted = runMainSync(() -> Boolean.valueOf(worldBridge.deleteVirtualAnchor(anchorId, user, isOp)));
        boolean ok = Boolean.TRUE.equals(deleted);
        if (ok) {
            ctx.recordAudit("rts", user, "nodes.delete", anchorId, "virtual=true, deleted=true");
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.valueOf(ok));
        out.put("deleted", Boolean.valueOf(ok));
        return out;
    }

    public Map<String, Object> handleViewOpen(String sessionId, String username, boolean isOp, String anchorId) {
        if (anchorId == null || anchorId.trim().isEmpty()) {
            return businessError("bad_request", "缺少 anchorId");
        }
        final String targetId = anchorId.trim();
        String role = RtsAnchorRegistry.resolveRole(ctx, sessionId, isOp);
        String guestOwner = RtsAnchorRegistry.resolveGuestOwner(ctx, sessionId);

        RtsAnchorInfo anchor = anchorRegistry.findAnchor(targetId);
        if (anchor == null) {
            return businessError("not_found", "未找到指定 RTS 节点或移动锚点: " + targetId);
        }
        if (!RtsAnchorRegistry.canAccessAnchor(anchor, username, isOp, role, guestOwner, false)) {
            return businessError("forbidden", "无权打开该 RTS 节点视图（仅节点所有者、授权访客或 OP 可查看）");
        }

        // Restore offline fixed node center chunk & verify real TE if needed (D5-B), respecting anti-worldgen guard
        if ("fixed".equals(anchor.kind) && !anchor.loaded) {
            final boolean allowOpWorldgen = isOp && !"GUEST".equalsIgnoreCase(role);
            RtsAnchorInfo verified = runMainSync(() ->
                worldBridge.restoreAndVerifyFixedNode(targetId, settingsStore.snapshot().maxRadius, allowOpWorldgen));
            if (verified == null) {
                return businessError("not_found", "节点已失效、目标区块尚未生成或加载受配额限制");
            }
            anchor = verified;
        }

        // Close any previous view held by this session first
        closeSessionCurrentView(sessionId);

        String viewId = randomViewId();
        int epoch = epochSeq.incrementAndGet();
        RtsSettingsStore.Data cfg = settingsStore.snapshot();
        ViewSession view = new ViewSession(
            viewId, sessionId, username, isOp, anchor.anchorId, epoch,
            Math.max(32_768, cfg.sessionBinaryBudgetBytesPerSec));
        refreshViewTierParams(view, anchor, cfg);

        final RtsAnchorInfo finalAnchor = anchor;
        final boolean viewerAllowsWorldgen = !finalAnchor.virtual || (isOp && !"GUEST".equalsIgnoreCase(role));
        synchronized (stateLock) {
            viewsById.put(viewId, view);
            activeViewBySession.put(sessionId, viewId);

            AnchorScanState scan = anchorStates.get(anchor.anchorId);
            if (scan == null) {
                scan = new AnchorScanState(anchor.anchorId, anchor);
                anchorStates.put(anchor.anchorId, scan);
            } else {
                scan.lastInfo = anchor;
            }
            scan.allowWorldgen = scan.allowWorldgen || viewerAllowsWorldgen;
            scan.idleSinceNanos = 0L;
            recomputeAnchorCoverageLocked(scan, finalAnchor);
            enrichAnchorMetricsLocked(finalAnchor);
        }

        ensureActiveTasksRunning();
        requestChunkLeaseUpdateAsync(anchor.anchorId);

        Map<String, Object> tierMap = new LinkedHashMap<String, Object>();
        tierMap.put("maxVisibleRadius", Integer.valueOf(view.tierMaxVisibleRadius));
        tierMap.put("voxelRefreshMs", Integer.valueOf(view.tierVoxelRefreshMs));
        tierMap.put("entityHz", Integer.valueOf(view.tierEntityHz));
        tierMap.put("showPipes", Boolean.valueOf(view.tierShowPipes));
        tierMap.put("renderQuality", view.tierRenderQuality);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("viewId", viewId);
        out.put("epoch", Integer.valueOf(epoch));
        out.put("topic", view.fullTopic);
        out.put("anchor", finalAnchor);
        out.put("effectiveRadius", Integer.valueOf(view.effectiveRadius));
        out.put("tierParams", tierMap);
        return out;
    }

    public Map<String, Object> handleViewClose(String sessionId, String viewId) {
        boolean closed = false;
        synchronized (stateLock) {
            String targetId = (viewId != null && !viewId.isEmpty()) ? viewId : activeViewBySession.get(sessionId);
            if (targetId != null) {
                ViewSession v = viewsById.get(targetId);
                if (v != null && sessionId.equals(v.sessionId)) {
                    closeViewLocked(v);
                    closed = true;
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("closed", Boolean.valueOf(closed));
        return out;
    }

    public Map<String, Object> handleNodeSync(String sessionId, String viewId, int epoch,
        int knownPaletteRev, Map<String, Integer> knownChunks) {

        synchronized (stateLock) {
            ViewSession v = viewsById.get(viewId);
            if (v == null || v.closed || !sessionId.equals(v.sessionId) || v.epoch != epoch) {
                return businessError("stale_view", "视图会话已失效或 epoch 不匹配，请重新打开视图");
            }
            AnchorScanState scan = anchorStates.get(v.anchorId);
            if (scan == null) {
                return businessError("stale_view", "锚点扫描状态已释放");
            }

            // Force palette delta/full resend if client lags behind
            v.sentPaletteRev = Math.min(v.sentPaletteRev, Math.max(0, knownPaletteRev));
            if (knownPaletteRev <= 0) {
                v.sentPaletteRev = 0;
            }

            // Reconcile known chunks strictly against server's current revisions
            v.sentChunkRevs.clear();
            if (knownChunks != null) {
                for (Map.Entry<String, Integer> e : knownChunks.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        v.sentChunkRevs.put(e.getKey(), e.getValue());
                    }
                }
            }
            // Force authoritative OP_CHUNK_UNLOADED refresh and re-mark missing chunks
            v.lastUnloadedHash = 0;
            v.lastEntityPushMs = 0L;

            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("synced", Boolean.TRUE);
            out.put("currentPaletteRev", Integer.valueOf(scan.palette.currentRevision()));
            out.put("effectiveRadius", Integer.valueOf(v.effectiveRadius));
            return out;
        }
    }

    public Map<String, Object> handleViewSlice(String sessionId, String viewId, int epoch, int yMin, int yMax) {
        int clampedMin = Math.max(RtsGeometry.MIN_Y, Math.min(RtsGeometry.MAX_Y, yMin));
        int clampedMax = Math.max(clampedMin, Math.min(RtsGeometry.MAX_Y, yMax));

        synchronized (stateLock) {
            ViewSession v = viewsById.get(viewId);
            if (v == null || v.closed || !sessionId.equals(v.sessionId) || v.epoch != epoch) {
                return businessError("stale_view", "视图会话已失效，无法执行 Y 剖面扫描");
            }
            AnchorScanState scan = anchorStates.get(v.anchorId);
            if (scan == null || scan.lastInfo == null) {
                return businessError("stale_view", "锚点不可用");
            }

            long now = System.currentTimeMillis();
            if (now - v.lastSliceRequestMs < SLICE_MIN_INTERVAL_MS) {
                // Replace any pending slice job for this view with the latest requested Y band
                removePendingSlicesForViewLocked(viewId);
            }
            v.lastSliceRequestMs = now;
            int seq = ++v.sliceSeqCounter;

            List<RtsGeometry.ChunkCoord> chunks = RtsGeometry.chunksInCylinderSorted(
                scan.lastInfo.x, scan.lastInfo.z, v.effectiveRadius);
            removePendingSlicesForViewLocked(viewId);
            pendingSlices.addLast(new PendingSliceJob(viewId, epoch, seq, clampedMin, clampedMax, chunks));

            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("sliceSeq", Integer.valueOf(seq));
            out.put("yMin", Integer.valueOf(clampedMin));
            out.put("yMax", Integer.valueOf(clampedMax));
            return out;
        }
    }

    /**
     * Strictly enforces anchor read ACL + D3-B horizontal cylinder bounds and returns business-error payloads
     * ({@code ok: false, code: "forbidden" | "out_of_bounds" | "unloaded"}) WITHOUT throwing exceptions (H17 / R7).
     */
    public Map<String, Object> handleInspectBlock(String sessionId, String anchorId, String viewId,
        int dim, int x, int y, int z) {
        String user = ctx.sessions() != null ? ctx.sessions().getUsername(sessionId) : "";
        boolean op = ctx.sessions() != null && ctx.sessions().isOp(sessionId);
        return handleInspectBlock(sessionId, user, op, anchorId, viewId, dim, x, y, z);
    }

    public Map<String, Object> handleInspectBlock(String sessionId, String username, boolean isOp,
        String anchorId, String viewId, int dim, int x, int y, int z) {

        RtsAnchorInfo anchor = null;
        int effRadius = 0;

        synchronized (stateLock) {
            ViewSession v = null;
            if (viewId != null && !viewId.isEmpty()) {
                v = viewsById.get(viewId);
                if (v != null && (!sessionId.equals(v.sessionId) || v.closed)) {
                    v = null;
                }
            }
            if (v == null) {
                String activeId = activeViewBySession.get(sessionId);
                if (activeId != null) {
                    ViewSession cur = viewsById.get(activeId);
                    if (cur != null && !cur.closed && (anchorId == null || anchorId.isEmpty() || anchorId.equals(cur.anchorId))) {
                        v = cur;
                    }
                }
            }
            if (v != null) {
                AnchorScanState scan = anchorStates.get(v.anchorId);
                anchor = scan != null ? scan.lastInfo : anchorRegistry.findAnchor(v.anchorId);
                effRadius = v.effectiveRadius;
            }
        }

        if (anchor == null && anchorId != null && !anchorId.isEmpty()) {
            anchor = anchorRegistry.findAnchor(anchorId);
            if (anchor != null) {
                int sessionCap = readTierInt(sessionId, "maxVisibleRadius", 32);
                effRadius = Math.min(anchor.radius, Math.min(sessionCap, settingsStore.snapshot().maxRadius));
            }
        }

        if (anchor == null) {
            return businessError("not_found", "未找到对应的 RTS 节点或锚点");
        }

        String role = RtsAnchorRegistry.resolveRole(ctx, sessionId, isOp);
        String guestOwner = RtsAnchorRegistry.resolveGuestOwner(ctx, sessionId);
        if (!RtsAnchorRegistry.canAccessAnchor(anchor, username, isOp, role, guestOwner, false)) {
            return businessError("forbidden", "无权检视该 RTS 节点区域");
        }

        if (!RtsGeometry.isBlockInsideCylinder(anchor.dim, anchor.x, anchor.z, effRadius, dim, x, y, z)) {
            return businessError("out_of_bounds", "目标坐标超出 RTS 节点水平圆柱范围 (r=" + effRadius + ")");
        }

        RtsBlockInspect block = runMainSync(() -> worldBridge.inspectLoadedBlock(dim, x, y, z));
        if (block == null) {
            return businessError("unloaded", "目标坐标所在区块未加载");
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("block", block);
        return out;
    }

    public Map<String, Object> handleMachinesList(String sessionId, String username, boolean isOp,
        String anchorId, String viewId, String statusFilter, int page, int pageSize) {

        List<RtsMachineInfo> matched = new ArrayList<RtsMachineInfo>();
        int totalMachines = 0;
        int faultCount = 0;

        String role = RtsAnchorRegistry.resolveRole(ctx, sessionId, isOp);
        String guestOwner = RtsAnchorRegistry.resolveGuestOwner(ctx, sessionId);

        synchronized (stateLock) {
            ViewSession v = (viewId != null && !viewId.isEmpty()) ? viewsById.get(viewId) : null;
            if (v != null && (!sessionId.equals(v.sessionId) || v.closed)) {
                v = null;
            }
            if (v == null) {
                String activeId = activeViewBySession.get(sessionId);
                if (activeId != null) v = viewsById.get(activeId);
            }
            String targetAnchorId = (anchorId != null && !anchorId.isEmpty()) ? anchorId : (v != null ? v.anchorId : null);
            AnchorScanState scan = targetAnchorId != null ? anchorStates.get(targetAnchorId) : null;

            if (scan != null && scan.lastInfo != null) {
                RtsAnchorInfo anchor = scan.lastInfo;
                if (!RtsAnchorRegistry.canAccessAnchor(anchor, username, isOp, role, guestOwner, false)) {
                    return businessError("forbidden", "无权查看该 RTS 节点机器列表");
                }
                int effRadius = (v != null && v.anchorId.equals(targetAnchorId))
                    ? v.effectiveRadius
                    : Math.min(anchor.radius, Math.min(readTierInt(sessionId, "maxVisibleRadius", 32), settingsStore.snapshot().maxRadius));
                boolean showPipes = (v != null && v.anchorId.equals(targetAnchorId))
                    ? v.tierShowPipes
                    : readTierBool(sessionId, "showPipes", true);

                for (RtsChunkSnapshot snap : scan.chunks.values()) {
                    if (snap == null || snap.machines == null) continue;
                    for (RtsMachineInfo m : snap.machines) {
                        if (!RtsGeometry.isBlockInsideCylinder(anchor.dim, anchor.x, anchor.z, effRadius, anchor.dim, m.x, m.y, m.z)) {
                            continue;
                        }
                        if (!showPipes && "pipe".equals(m.kind)) {
                            continue;
                        }
                        totalMachines++;
                        if ("warning".equals(m.status) || "error".equals(m.status)) {
                            faultCount++;
                        }
                        if (statusFilter != null && !statusFilter.isEmpty() && !"all".equalsIgnoreCase(statusFilter)) {
                            if ("fault".equalsIgnoreCase(statusFilter)) {
                                if (!"warning".equals(m.status) && !"error".equals(m.status)) continue;
                            } else if (!statusFilter.equalsIgnoreCase(m.status) && !statusFilter.equalsIgnoreCase(m.kind)) {
                                continue;
                            }
                        }
                        matched.add(m);
                    }
                }
            } else if (targetAnchorId != null) {
                RtsAnchorInfo targetAnchor = anchorRegistry.findAnchor(targetAnchorId);
                if (targetAnchor != null
                    && !RtsAnchorRegistry.canAccessAnchor(targetAnchor, username, isOp, role, guestOwner, false)) {
                    return businessError("forbidden", "无权查看该 RTS 节点机器列表");
                }
            }
        }

        int p = Math.max(1, page);
        int ps = Math.max(1, Math.min(200, pageSize <= 0 ? 50 : pageSize));
        int totalFiltered = matched.size();
        int from = Math.min(totalFiltered, (p - 1) * ps);
        int to = Math.min(totalFiltered, from + ps);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("total", Integer.valueOf(totalMachines));
        out.put("filtered", Integer.valueOf(totalFiltered));
        out.put("faultCount", Integer.valueOf(faultCount));
        out.put("page", Integer.valueOf(p));
        out.put("pageSize", Integer.valueOf(ps));
        out.put("machines", matched.subList(from, to));
        return out;
    }

    public Map<String, Object> handleSettingsGet() {
        return settingsStore.toMap();
    }

    public Map<String, Object> handleSettingsSet(boolean isOp, Integer maxRadius, Integer maxForcedPerNode,
        Integer maxForcedGlobal, Boolean allowPersistent, Integer sessionBudgetBps,
        Boolean requireModules, Boolean allowRemoteFix, Integer maxBatchControl) {
        if (!isOp) {
            throw new SecurityException("仅服务器 OP 可修改 ext.rts 全局配额配置");
        }
        settingsStore.update(maxRadius, maxForcedPerNode, maxForcedGlobal, allowPersistent, sessionBudgetBps,
            requireModules, allowRemoteFix, maxBatchControl);
        // Immediately release excess/persistent Forge chunk tickets on main thread
        runMainSync(() -> {
            worldBridge.reconcileAllLeases();
            return Boolean.TRUE;
        });
        synchronized (stateLock) {
            for (AnchorScanState scan : anchorStates.values()) {
                scan.leasedRadius = 0;
            }
        }
        // Re-apply caps to all active views and leases
        onAnchorsChanged();
        return settingsStore.toMap();
    }

    // ---- World & Anchor Listeners ----

    @Override
    public void onFixedNodesChanged() {
        onAnchorsChanged();
    }

    @Override
    public void onAnchorsChanged() {
        List<RtsAnchorInfo> latest = anchorRegistry.listAllAnchors();
        Map<String, RtsAnchorInfo> byId = new HashMap<String, RtsAnchorInfo>(latest.size());
        for (RtsAnchorInfo a : latest) {
            byId.put(a.anchorId, a);
        }

        RtsSettingsStore.Data cfg = settingsStore.snapshot();
        List<String> leasesToRefresh = new ArrayList<String>();
        synchronized (stateLock) {
            // Update active views when anchor moved/upgraded/expired
            for (ViewSession v : new ArrayList<ViewSession>(viewsById.values())) {
                RtsAnchorInfo updated = byId.get(v.anchorId);
                if (updated == null) {
                    closeViewLocked(v);
                    continue;
                }
                int oldEff = v.effectiveRadius;
                refreshViewTierParams(v, updated, cfg);
                if (v.effectiveRadius != oldEff) {
                    v.sentChunkRevs.clear();
                    v.lastUnloadedHash = 0;
                }
            }

            // Update AnchorScanStates (handle radius change or mobile anchor movement)
            for (AnchorScanState scan : new ArrayList<AnchorScanState>(anchorStates.values())) {
                RtsAnchorInfo updated = byId.get(scan.anchorId);
                if (updated == null) {
                    anchorStates.remove(scan.anchorId);
                    continue;
                }
                boolean moved = scan.lastInfo == null
                    || scan.lastInfo.dim != updated.dim
                    || scan.lastInfo.x != updated.x
                    || scan.lastInfo.y != updated.y
                    || scan.lastInfo.z != updated.z
                    || scan.lastInfo.radius != updated.radius;
                scan.lastInfo = updated;
                if (moved) {
                    recomputeAnchorCoverageLocked(scan, updated);
                    for (ViewSession v : viewsById.values()) {
                        if (scan.anchorId.equals(v.anchorId)) {
                            v.sentChunkRevs.clear();
                            v.lastUnloadedHash = 0;
                        }
                    }
                    if ("fixed".equals(updated.kind)) {
                        leasesToRefresh.add(scan.anchorId);
                    }
                } else if ("fixed".equals(updated.kind) && scan.leasedRadius == 0 && scan.activeMaxRadius > 0) {
                    leasesToRefresh.add(scan.anchorId);
                }
            }
        }
        for (String aid : leasesToRefresh) {
            requestChunkLeaseUpdateAsync(aid);
        }
    }

    @Override
    public void onChunkDirty(int dim, int cx, int cz) {
        String key = RtsChunkSnapshot.chunkKey(cx, cz);
        synchronized (stateLock) {
            for (AnchorScanState scan : anchorStates.values()) {
                if (scan.lastInfo == null || scan.lastInfo.dim != dim || scan.activeMaxRadius <= 0) continue;
                if (RtsGeometry.chunkIntersectsCylinder(scan.lastInfo.x, scan.lastInfo.z, scan.activeMaxRadius, cx, cz)) {
                    scan.dirtyChunkKeys.add(key);
                }
            }
        }
    }

    // ---- Cooperative Main-Thread TickSliceJob (Strictly <= 0.75 * budgetNanos) ----

    private boolean runMainThreadScanSlice(long budgetNanos) {
        if (shuttingDown.get()) return false;
        long sliceBudget = Math.min(Math.max(120_000L, budgetNanos / 2L), 450_000L);
        long deadline = System.nanoTime() + sliceBudget;

        boolean hasActiveWork = false;

        // 1. Process pending D4-A on-demand Y-slice jobs (one chunk at a time within budget)
        while (System.nanoTime() < deadline) {
            PendingSliceJob job;
            RtsAnchorInfo anchor;
            RtsPaletteManager palette;
            int effRadius;
            boolean showPipes;
            synchronized (stateLock) {
                job = pendingSlices.peekFirst();
                if (job == null) break;
                ViewSession v = viewsById.get(job.viewId);
                if (v == null || v.closed || v.epoch != job.epoch) {
                    pendingSlices.pollFirst();
                    continue;
                }
                AnchorScanState scan = anchorStates.get(v.anchorId);
                if (scan == null || scan.lastInfo == null || job.cursor >= job.remainingChunks.size()) {
                    pendingSlices.pollFirst();
                    continue;
                }
                anchor = scan.lastInfo;
                palette = scan.palette;
                effRadius = v.effectiveRadius;
                showPipes = v.tierShowPipes;
            }
            hasActiveWork = true;

            RtsGeometry.ChunkCoord cc = job.remainingChunks.get(job.cursor++);
            if (worldBridge.isChunkLoaded(anchor.dim, cc.cx, cc.cz)) {
                byte[] sliceVoxels = worldBridge.scanLoadedChunkYSlice(
                    anchor.dim, cc.cx, cc.cz, anchor.x, anchor.z, effRadius, job.yMin, job.yMax, palette);
                if (!showPipes && sliceVoxels.length > 0) {
                    sliceVoxels = RtsBinaryCodec.filterVoxelsForSession(
                        sliceVoxels, anchor.dim, cc.cx, cc.cz, anchor.x, anchor.z, effRadius, false, palette);
                }
                if (sliceVoxels.length > 0) {
                    int reqPalRev = palette.currentRevision();
                    List<byte[]> parts = RtsBinaryCodec.encodeSliceVoxelsSplit(
                        job.epoch, job.sliceSeq, job.yMin, job.yMax, cc.cx, cc.cz, reqPalRev, sliceVoxels);
                    synchronized (stateLock) {
                        ViewSession v = viewsById.get(job.viewId);
                        if (v != null && !v.closed && v.epoch == job.epoch) {
                            for (int i = 0; i < parts.size(); i++) {
                                v.outboundQueue.addLast(new OutboundFrame(
                                    RtsBinaryCodec.OP_SLICE_VOXELS, parts.get(i), true, i == parts.size() - 1));
                            }
                        }
                    }
                }
            }
            if (job.cursor >= job.remainingChunks.size()) {
                synchronized (stateLock) {
                    pendingSlices.remove(job);
                }
            }
        }

        // 2. Round-robin surface chunk scan across active anchors (high-priority dirty queue first, then rolling refresh)
        List<AnchorScanState> activeList = new ArrayList<AnchorScanState>();
        long nowMs = System.currentTimeMillis();
        synchronized (stateLock) {
            if (viewsById.isEmpty()) {
                return false; // Zero-subscriber hibernation: unschedule TickSliceJob!
            }
            for (AnchorScanState s : anchorStates.values()) {
                if (s.activeMaxRadius > 0 && s.lastInfo != null && s.idleSinceNanos == 0L) {
                    activeList.add(s);
                }
            }
        }
        if (activeList.isEmpty()) {
            return hasActiveWork;
        }

        int scannedThisTick = 0;
        int maxChunksPerTick = 2;
        while (System.nanoTime() < deadline && scannedThisTick < maxChunksPerTick && !activeList.isEmpty()) {
            AnchorScanState scan = activeList.get(Math.abs(anchorRoundRobinIdx++) % activeList.size());
            RtsAnchorInfo anchor = scan.lastInfo;
            int scanRadius = scan.activeMaxRadius;
            if (anchor == null || scanRadius <= 0) break;

            // Entity refresh sliced cooperatively across ticks (up to every 180ms)
            if (scan.entityScanInProgress || (nowMs - scan.lastEntityScanMs >= 180L)) {
                List<RtsEntityMarker> finishedEntities = worldBridge.scanEntitiesInCylinderBudgeted(
                    scan.anchorId, anchor.dim, anchor.x, anchor.z, scanRadius, MAX_ENTITIES_PER_PUSH, deadline);
                if (finishedEntities != null) {
                    scan.latestEntities = finishedEntities;
                    scan.lastEntityScanMs = nowMs;
                    scan.entityScanInProgress = false;
                } else {
                    scan.entityScanInProgress = true;
                    break;
                }
            }

            if (System.nanoTime() >= deadline) {
                break;
            }

            // Resume any mid-chunk partial surface scan first; else pick next chunk (dirty queue first, then rolling)
            RtsGeometry.ChunkCoord target;
            synchronized (stateLock) {
                target = scan.inProgressChunk;
            }
            if (target == null) {
                target = popNextChunkToScan(scan, nowMs);
            }
            if (target == null) {
                break;
            }

            String ck = target.key();
            if (!worldBridge.isChunkLoaded(anchor.dim, target.cx, target.cz)) {
                synchronized (stateLock) {
                    scan.inProgressChunk = null;
                }
                worldBridge.cancelPartialScans(scan.anchorId);
                scan.chunks.remove(ck);
                scannedThisTick++;
                continue;
            }

            RtsChunkSnapshot prev = scan.chunks.get(ck);
            int prevRev = prev != null ? prev.rev : 0;
            long prevHash = prev != null ? prev.contentHash : 0L;

            RtsWorldBridge.SurfaceScanStep step = worldBridge.scanLoadedChunkSurfaceStep(
                scan.anchorId, anchor.dim, target.cx, target.cz,
                anchor.x, anchor.z, scanRadius,
                prevRev, prevHash, scan.palette, deadline);
            if (!step.completed) {
                synchronized (stateLock) {
                    scan.inProgressChunk = target;
                }
                break; // Budget reached mid-chunk: resume from next 16-block section on next tick
            }
            synchronized (stateLock) {
                scan.inProgressChunk = null;
            }
            if (step.snapshot != null) {
                scan.chunks.put(ck, step.snapshot);
            } else {
                scan.chunks.remove(ck);
            }
            scannedThisTick++;
        }

        return true;
    }

    private RtsGeometry.ChunkCoord popNextChunkToScan(AnchorScanState scan, long nowMs) {
        synchronized (stateLock) {
            if (!scan.dirtyChunkKeys.isEmpty()) {
                Iterator<String> it = scan.dirtyChunkKeys.iterator();
                String key = it.next();
                it.remove();
                for (RtsGeometry.ChunkCoord cc : scan.orderedChunks) {
                    if (key.equals(cc.key())) {
                        return cc;
                    }
                }
            }
            if (scan.orderedChunks.isEmpty()) {
                return null;
            }
            int minRefreshMs = computeMinRefreshMsForAnchorLocked(scan.anchorId);
            int count = scan.orderedChunks.size();
            long perChunkIntervalMs = Math.max(80L, minRefreshMs / Math.max(1, count));
            if (nowMs - scan.lastRollingCheckMs < perChunkIntervalMs) {
                return null;
            }
            scan.lastRollingCheckMs = nowMs;
            RtsGeometry.ChunkCoord cc = scan.orderedChunks.get(scan.rollingCursor % count);
            scan.rollingCursor = (scan.rollingCursor + 1) % count;
            return cc;
        }
    }

    // ---- Async Serial Binary Pump (Runs on Core Async Pool — NEVER Main Thread) ----

    private void runAsyncPump() {
        if (shuttingDown.get()) return;
        long nowMs = System.currentTimeMillis();
        long nowNanos = System.nanoTime();
        RtsSettingsStore.Data cfg = settingsStore.snapshot();

        List<ViewSession> activeViews;
        synchronized (stateLock) {
            // Reap disconnected or hijacked views
            for (ViewSession v : new ArrayList<ViewSession>(viewsById.values())) {
                if (v.closed || !ctx.sessions().isSessionConnected(v.sessionId)) {
                    closeViewLocked(v);
                    continue;
                }
                Collection<String> subs = ctx.sessions().getSubscribers(v.subTopic);
                if (subs == null || subs.isEmpty()) {
                    if (v.subscribed || (nowMs - v.openedAtMs > UNSUBSCRIBED_VIEW_GRACE_MS)) {
                        closeViewLocked(v);
                    }
                    continue;
                }
                // D1-A strict single-session topic binding verification
                if (subs.size() > 1 || !subs.contains(v.sessionId)) {
                    closeViewLocked(v);
                    continue;
                }
                v.subscribed = true;
            }
            activeViews = new ArrayList<ViewSession>(viewsById.values());
        }

        if (activeViews.isEmpty()) {
            checkIdleAnchorsForDelayedRelease();
            return;
        }

        // Refill bandwidth budgets & pump frames serially per viewing session
        for (ViewSession v : activeViews) {
            if (v.closed || !v.subscribed) continue;
            pumpSingleView(v, cfg, nowMs, nowNanos);
        }

        // Report sanitized aggregate scale metrics periodically
        if (nowMs - lastScaleReportMs >= SCALE_REPORT_INTERVAL_MS) {
            lastScaleReportMs = nowMs;
            reportAggregateScale();
        }
    }

    private void pumpSingleView(ViewSession v, RtsSettingsStore.Data cfg, long nowMs, long nowNanos) {
        AnchorScanState scan;
        RtsAnchorInfo anchor;
        synchronized (stateLock) {
            scan = anchorStates.get(v.anchorId);
            if (scan == null || scan.lastInfo == null || v.closed) return;
            anchor = scan.lastInfo;
        }

        // Refill per-session token bucket (default 80 KiB/s, burst 1.5s)
        double elapsedSec = Math.max(0.0D, (nowNanos - v.lastBudgetRefillNanos) / 1_000_000_000.0D);
        v.lastBudgetRefillNanos = nowNanos;
        double rate = Math.max(16_384.0D, cfg.sessionBinaryBudgetBytesPerSec);
        v.budgetTokens = Math.min(rate * 1.5D, v.budgetTokens + elapsedSec * rate);

        // 1. Always push missing palette updates BEFORE any chunk referencing requiredPaletteRev
        int curPalRev = scan.palette.currentRevision();
        if (curPalRev > v.sentPaletteRev) {
            boolean fullReset = (v.sentPaletteRev <= 0);
            List<RtsPaletteEntry> delta = fullReset
                ? scan.palette.allEntries()
                : scan.palette.entriesSince(v.sentPaletteRev);
            if (!delta.isEmpty()) {
                byte[] palFrame = RtsBinaryCodec.encodePalette(v.epoch, curPalRev, fullReset, delta);
                publishWithBudget(v, RtsBinaryCodec.OP_PALETTE, palFrame, true, true);
            }
            v.sentPaletteRev = curPalRev;
        }

        // 2. Drain queued Y-slice frames (D4-A) first for responsive slider feedback
        while (v.budgetTokens > 0) {
            OutboundFrame frame = v.outboundQueue.pollFirst();
            if (frame == null) break;
            publishWithBudget(v, frame.op, frame.payload, frame.compress, frame.isLastChunk);
        }

        // 3. Diff loaded chunks strictly inside THIS session's effectiveRadius (D1-A + D3-B)
        List<RtsGeometry.ChunkCoord> viewChunks = RtsGeometry.chunksInCylinderSorted(
            anchor.x, anchor.z, v.effectiveRadius);
        List<RtsBinaryCodec.UnloadedChunkEntry> unloadedList = new ArrayList<RtsBinaryCodec.UnloadedChunkEntry>();
        List<RtsMachineInfo> viewMachines = new ArrayList<RtsMachineInfo>();

        int chunksSentThisCycle = 0;
        for (RtsGeometry.ChunkCoord cc : viewChunks) {
            String ck = cc.key();
            RtsChunkSnapshot snap = scan.chunks.get(ck);
            if (snap == null) {
                int reason = worldBridge.getUnloadedChunkReason(anchor.anchorId, anchor.dim, cc.cx, cc.cz);
                unloadedList.add(new RtsBinaryCodec.UnloadedChunkEntry(cc.cx, cc.cz, reason));
                v.sentChunkRevs.remove(ck);
                continue;
            }
            // Collect machines strictly clipped to this session's cylinder & showPipes
            for (RtsMachineInfo m : snap.machines) {
                if (!RtsGeometry.isBlockInsideCylinder(anchor.dim, anchor.x, anchor.z, v.effectiveRadius, anchor.dim, m.x, m.y, m.z)) {
                    continue;
                }
                if (!v.tierShowPipes && "pipe".equals(m.kind)) {
                    continue;
                }
                viewMachines.add(m);
            }

            Integer sentRev = v.sentChunkRevs.get(ck);
            if (sentRev != null && sentRev.intValue() == snap.rev) {
                continue;
            }
            if (v.budgetTokens <= 0 || chunksSentThisCycle >= 6) {
                continue;
            }

            // Strictly filter voxels if session radius < scan radius OR showPipes == false
            byte[] voxelsToSend = snap.packedVoxels;
            if (v.effectiveRadius < scan.activeMaxRadius || !v.tierShowPipes) {
                voxelsToSend = RtsBinaryCodec.filterVoxelsForSession(
                    snap.packedVoxels, anchor.dim, cc.cx, cc.cz,
                    anchor.x, anchor.z, v.effectiveRadius, v.tierShowPipes, scan.palette);
            }

            List<byte[]> parts = RtsBinaryCodec.encodeChunkVoxelsSplit(
                v.epoch, cc.cx, cc.cz, snap.rev, v.sentPaletteRev, voxelsToSend);
            for (int i = 0; i < parts.size(); i++) {
                publishWithBudget(v, RtsBinaryCodec.OP_CHUNK_VOXELS, parts.get(i), true, i == parts.size() - 1);
            }
            v.sentChunkRevs.put(ck, Integer.valueOf(snap.rev));
            chunksSentThisCycle++;
        }

        // 4. Authoritative unloaded chunks list (OP_CHUNK_UNLOADED, Raw) whenever changed
        int unloadedHash = computeUnloadedHash(unloadedList);
        if (unloadedHash != v.lastUnloadedHash) {
            v.lastUnloadedHash = unloadedHash;
            v.unloadedStateRev++;
            byte[] raw = RtsBinaryCodec.encodeChunkUnloaded(v.epoch, v.unloadedStateRev, unloadedList);
            publishWithBudget(v, RtsBinaryCodec.OP_CHUNK_UNLOADED, raw, false, true);
        }

        // 5. Entities & live machine status overlay at session's entityHz (clipped to session effectiveRadius)
        long entityPeriodMs = Math.max(100L, 1000L / Math.max(1, v.tierEntityHz));
        if (nowMs - v.lastEntityPushMs >= entityPeriodMs && v.budgetTokens > 0) {
            v.lastEntityPushMs = nowMs;
            v.entityTickSeq++;
            List<RtsEntityMarker> clippedEntities = new ArrayList<RtsEntityMarker>();
            List<RtsEntityMarker> rawEntities = scan.latestEntities;
            if (rawEntities != null) {
                for (RtsEntityMarker e : rawEntities) {
                    if (RtsGeometry.isEntityInsideCylinder(
                        anchor.dim, anchor.x, anchor.z, v.effectiveRadius,
                        anchor.dim, e.worldX, e.worldY, e.worldZ)) {
                        clippedEntities.add(e);
                    }
                }
            }
            byte[] entFrame = RtsBinaryCodec.encodeEntities(
                v.epoch, v.entityTickSeq, anchor.x, anchor.y, anchor.z, clippedEntities, viewMachines);
            publishWithBudget(v, RtsBinaryCodec.OP_ENTITIES, entFrame, true, true);
        }
    }

    private void publishWithBudget(ViewSession v, byte op, byte[] payload, boolean compress, boolean isLastChunk) {
        // Estimate compressed wire cost conservatively so default sessions stay strictly < 80 KiB/s
        int estimatedWire = compress ? Math.max(24, payload.length / 3) : (payload.length + 12);
        v.budgetTokens -= estimatedWire;
        ctx.publishBinary(v.subTopic, op, payload, compress, isLastChunk);
    }

    // ---- Internal Lifecycle Helpers ----

    private void onViewTopicActivity(String subTopic, int count, boolean active) {
        if (subTopic == null || !subTopic.startsWith("view:") || !subTopic.endsWith(":world")) {
            return;
        }
        String viewId = subTopic.substring("view:".length(), subTopic.length() - ":world".length());
        synchronized (stateLock) {
            ViewSession v = viewsById.get(viewId);
            if (v == null) return;
            if (active && count > 0) {
                v.subscribed = true;
            } else if (!active || count <= 0) {
                closeViewLocked(v);
            }
        }
    }

    private void onSessionTierChanged(String sessionId) {
        String affectedAnchorId = null;
        RtsSettingsStore.Data cfg = settingsStore.snapshot();
        synchronized (stateLock) {
            String viewId = activeViewBySession.get(sessionId);
            if (viewId == null) return;
            ViewSession v = viewsById.get(viewId);
            if (v == null || v.closed) return;
            AnchorScanState scan = anchorStates.get(v.anchorId);
            RtsAnchorInfo anchor = scan != null ? scan.lastInfo : anchorRegistry.findAnchor(v.anchorId);
            if (anchor == null) return;

            int oldEff = v.effectiveRadius;
            boolean oldPipes = v.tierShowPipes;
            refreshViewTierParams(v, anchor, cfg);
            if (v.effectiveRadius != oldEff || v.tierShowPipes != oldPipes) {
                v.sentChunkRevs.clear();
                v.lastUnloadedHash = 0;
                if (scan != null) {
                    recomputeAnchorCoverageLocked(scan, anchor);
                    affectedAnchorId = scan.anchorId;
                }
            }
        }
        if (affectedAnchorId != null) {
            requestChunkLeaseUpdateAsync(affectedAnchorId);
        }
    }

    private void closeSessionCurrentView(String sessionId) {
        synchronized (stateLock) {
            String prevId = activeViewBySession.get(sessionId);
            if (prevId != null) {
                ViewSession prev = viewsById.get(prevId);
                if (prev != null) {
                    closeViewLocked(prev);
                }
            }
        }
    }

    private void closeViewLocked(ViewSession v) {
        if (v.closed) return;
        v.closed = true;
        v.subscribed = false;
        viewsById.remove(v.viewId);
        if (v.viewId.equals(activeViewBySession.get(v.sessionId))) {
            activeViewBySession.remove(v.sessionId);
        }
        removePendingSlicesForViewLocked(v.viewId);

        AnchorScanState scan = anchorStates.get(v.anchorId);
        if (scan != null) {
            int remaining = countViewersForAnchorLocked(v.anchorId);
            if (remaining <= 0) {
                scan.idleSinceNanos = System.nanoTime();
                scan.activeMaxRadius = 0;
            } else if (scan.lastInfo != null) {
                recomputeAnchorCoverageLocked(scan, scan.lastInfo);
            }
        }
    }

    private void checkIdleAnchorsForDelayedRelease() {
        long nowNanos = System.nanoTime();
        List<String> anchorsToRelease = new ArrayList<String>();
        boolean allEmpty = false;
        synchronized (stateLock) {
            Iterator<Map.Entry<String, AnchorScanState>> it = anchorStates.entrySet().iterator();
            while (it.hasNext()) {
                AnchorScanState scan = it.next().getValue();
                if (scan.idleSinceNanos > 0L && countViewersForAnchorLocked(scan.anchorId) == 0) {
                    if (nowNanos - scan.idleSinceNanos >= IDLE_TICKET_RELEASE_NANOS) {
                        anchorsToRelease.add(scan.anchorId);
                        it.remove();
                    }
                }
            }
            allEmpty = viewsById.isEmpty() && anchorStates.isEmpty();
        }
        for (final String aid : anchorsToRelease) {
            if (aid.startsWith(RtsAnchorRegistry.FIXED_PREFIX)) {
                ctx.runOnMainThread(() -> {
                    worldBridge.releaseOnDemandLease(aid);
                    return Boolean.TRUE;
                });
            }
        }
        if (allEmpty) {
            stopActiveTasks();
        }
    }

    private void requestChunkLeaseUpdateAsync(final String anchorId) {
        if (anchorId == null || !anchorId.startsWith(RtsAnchorRegistry.FIXED_PREFIX)) {
            return; // Mobile anchors NEVER force-load chunks!
        }
        final RtsAnchorInfo anchor;
        final int targetRadius;
        final boolean allowWorldgen;
        synchronized (stateLock) {
            AnchorScanState scan = anchorStates.get(anchorId);
            if (scan == null || scan.lastInfo == null) return;
            anchor = scan.lastInfo;
            targetRadius = scan.activeMaxRadius;
            allowWorldgen = !anchor.virtual || scan.allowWorldgen;
            if (targetRadius <= 0 || targetRadius == scan.leasedRadius) {
                return;
            }
            scan.leasedRadius = targetRadius;
        }
        ctx.runOnMainThread(() -> {
            boolean persistent = !anchor.virtual && anchor.hasChunkLoader
                && settingsStore.snapshot().allowPersistentChunkLoading;
            int leaseR = persistent ? Math.max(targetRadius, anchor.radius) : targetRadius;
            worldBridge.updateFixedNodeChunkLease(
                anchor.anchorId, anchor.dim, anchor.x, anchor.z, leaseR, persistent, allowWorldgen);
            return Boolean.TRUE;
        });
    }

    private void ensureActiveTasksRunning() {
        if (shuttingDown.get()) return;
        if (tasksRunning.compareAndSet(false, true)) {
            ctx.scheduleTickSliced(TASK_SCAN_JOB, new TickSliceJob() {
                @Override
                public boolean runSlice(long budgetNanos) {
                    boolean keep = runMainThreadScanSlice(budgetNanos);
                    if (!keep) {
                        tasksRunning.set(false);
                    }
                    return keep;
                }
            });
            ctx.scheduleAsync(TASK_ASYNC_PUMP, this::runAsyncPump, 100L);
        }
    }

    private void stopActiveTasks() {
        tasksRunning.set(false);
        ctx.cancelTask(TASK_SCAN_JOB);
        ctx.cancelTask(TASK_ASYNC_PUMP);
    }

    private void recomputeAnchorCoverageLocked(AnchorScanState scan, RtsAnchorInfo anchor) {
        int maxR = 0;
        for (ViewSession v : viewsById.values()) {
            if (!v.closed && scan.anchorId.equals(v.anchorId)) {
                maxR = Math.max(maxR, v.effectiveRadius);
            }
        }
        boolean radiusChanged = (maxR != scan.activeMaxRadius);
        scan.activeMaxRadius = maxR;
        scan.orderedChunks = maxR > 0
            ? RtsGeometry.chunksInCylinderSorted(anchor.x, anchor.z, maxR)
            : Collections.<RtsGeometry.ChunkCoord>emptyList();

        // Drop snapshots outside current coverage and mark newly exposed chunks dirty
        Set<String> validKeys = new HashSet<String>(scan.orderedChunks.size());
        for (RtsGeometry.ChunkCoord cc : scan.orderedChunks) {
            String ck = cc.key();
            validKeys.add(ck);
            if (radiusChanged || !scan.chunks.containsKey(ck)) {
                scan.dirtyChunkKeys.add(ck);
            }
        }
        scan.chunks.keySet().retainAll(validKeys);
        scan.dirtyChunkKeys.retainAll(validKeys);
        if (radiusChanged) {
            scan.inProgressChunk = null;
            scan.entityScanInProgress = false;
        }
    }

    private void refreshViewTierParams(ViewSession v, RtsAnchorInfo anchor, RtsSettingsStore.Data cfg) {
        v.tierMaxVisibleRadius = readTierInt(v.sessionId, "maxVisibleRadius", 32);
        v.tierVoxelRefreshMs = readTierInt(v.sessionId, "voxelRefreshMs", 2500);
        v.tierEntityHz = readTierInt(v.sessionId, "entityHz", 2);
        v.tierShowPipes = readTierBool(v.sessionId, "showPipes", true);
        v.tierRenderQuality = readTierStr(v.sessionId, "renderQuality", "medium");
        v.effectiveRadius = Math.max(1, Math.min(anchor.radius, Math.min(v.tierMaxVisibleRadius, cfg.maxRadius)));
    }

    private int readTierInt(String sessionId, String key, int def) {
        Integer v = ctx.tiers().getEffectiveValue(sessionId, key, Integer.class);
        return v != null ? v.intValue() : def;
    }

    private boolean readTierBool(String sessionId, String key, boolean def) {
        Boolean v = ctx.tiers().getEffectiveValue(sessionId, key, Boolean.class);
        return v != null ? v.booleanValue() : def;
    }

    private String readTierStr(String sessionId, String key, String def) {
        String v = ctx.tiers().getEffectiveValue(sessionId, key, String.class);
        return (v != null && !v.isEmpty()) ? v : def;
    }

    private int countViewersForAnchorLocked(String anchorId) {
        int c = 0;
        for (ViewSession v : viewsById.values()) {
            if (!v.closed && anchorId.equals(v.anchorId)) c++;
        }
        return c;
    }

    private int computeMinRefreshMsForAnchorLocked(String anchorId) {
        int minMs = 6000;
        for (ViewSession v : viewsById.values()) {
            if (!v.closed && anchorId.equals(v.anchorId)) {
                minMs = Math.min(minMs, Math.max(500, v.tierVoxelRefreshMs));
            }
        }
        return minMs;
    }

    private void removePendingSlicesForViewLocked(String viewId) {
        Iterator<PendingSliceJob> it = pendingSlices.iterator();
        while (it.hasNext()) {
            if (viewId.equals(it.next().viewId)) {
                it.remove();
            }
        }
    }

    private void enrichAnchorMetricsLocked(RtsAnchorInfo a) {
        AnchorScanState scan = anchorStates.get(a.anchorId);
        if (scan == null) return;
        int loaded = scan.chunks.size();
        int totalExpected = scan.orderedChunks.size();
        int voxels = 0;
        int machines = 0;
        int faults = 0;
        for (RtsChunkSnapshot s : scan.chunks.values()) {
            voxels += s.voxelCount;
            if (s.machines != null) {
                for (RtsMachineInfo m : s.machines) {
                    machines++;
                    if ("warning".equals(m.status) || "error".equals(m.status)) faults++;
                }
            }
        }
        a.loadedChunks = loaded;
        a.unloadedChunks = Math.max(0, totalExpected - loaded);
        a.forcedChunks = worldBridge.getForcedChunkCount(a.anchorId);
        a.voxelCount = voxels;
        a.machineCount = machines;
        a.faultCount = faults;
    }

    private void reportAggregateScale() {
        int chunks = 0;
        int voxels = 0;
        int machines = 0;
        int activeViews = 0;
        synchronized (stateLock) {
            activeViews = viewsById.size();
            for (AnchorScanState scan : anchorStates.values()) {
                chunks += scan.chunks.size();
                for (RtsChunkSnapshot s : scan.chunks.values()) {
                    voxels += s.voxelCount;
                    machines += s.machines != null ? s.machines.size() : 0;
                }
            }
        }
        RtsScaleProfiler.ProfileResult pr = scaleProfiler.evaluate(chunks, voxels, machines);
        Map<String, Object> metrics = new LinkedHashMap<String, Object>();
        metrics.put("activeViews", Integer.valueOf(activeViews));
        metrics.put("loadedChunks", Integer.valueOf(chunks));
        metrics.put("surfaceVoxels", Integer.valueOf(voxels));
        metrics.put("gtMachines", Integer.valueOf(machines));
        // Sanitized aggregate target (never leaks coordinates or usernames)
        ctx.reportScale("rts:active", pr.level, pr.recommendedTier, metrics);
    }

    private <T> T runMainSync(java.util.concurrent.Callable<T> task) {
        try {
            return ctx.runOnMainThread(task).get(3, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof SecurityException) throw (SecurityException) cause;
            if (cause instanceof IllegalArgumentException) throw (IllegalArgumentException) cause;
            throw new RuntimeException("主线程执行失败: " + (cause != null ? cause.getMessage() : ee.getMessage()), cause);
        } catch (Exception e) {
            throw new RuntimeException("主线程执行超时或中断: " + e.getMessage(), e);
        }
    }

    private static Map<String, Object> businessError(String code, String message) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.FALSE);
        out.put("code", code);
        out.put("message", message);
        return out;
    }

    private static int computeUnloadedHash(List<RtsBinaryCodec.UnloadedChunkEntry> list) {
        int h = 17;
        for (RtsBinaryCodec.UnloadedChunkEntry u : list) {
            h = 31 * h + u.cx;
            h = 31 * h + u.cz;
            h = 31 * h + u.reasonCode;
        }
        return h;
    }

    private static String randomViewId() {
        byte[] b = new byte[16];
        RNG.nextBytes(b);
        StringBuilder sb = new StringBuilder(32);
        for (byte v : b) {
            int iv = v & 0xFF;
            if (iv < 16) sb.append('0');
            sb.append(Integer.toHexString(iv));
        }
        return sb.toString();
    }

    // ---- Package-private inspection helpers for unit tests ----

    int activeViewCountForTest() {
        synchronized (stateLock) {
            return viewsById.size();
        }
    }

    void triggerScanSliceForTest(long budgetNanos) {
        runMainThreadScanSlice(budgetNanos);
    }

    void triggerAsyncPumpForTest() {
        runAsyncPump();
    }

    void markViewSubscribedForTest(String viewId) {
        synchronized (stateLock) {
            ViewSession v = viewsById.get(viewId);
            if (v != null) v.subscribed = true;
        }
    }
}
