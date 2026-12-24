package com.general000.griddeck.ext.addons.bridge;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.ChunkCoordIntPair;
import net.minecraftforge.common.util.ForgeDirection;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.util.LoadedChunkTeScanner;

/**
 * Pure-reflection telemetry bridge for ProgrammableHatches ({@code reobf.proghatches.*}).
 * <p>
 * Uses {@link LoadedChunkTeScanner} ({@code ChunkProviderServer.loadedChunks -> chunk.chunkTileEntityMap.values()})
 * with fair per-dimension budgeting (discovering non-ticking AE2 {@code TileCableBus} hosting
 * {@code PartAmountMaintainer} without starving Personal Dimensions or loading unloaded chunks).
 */
public final class ProgHatchesBridge implements ProgHatchesGateway {

    public static final String MOD_ID = "programmablehatches";
    private static final int MAX_ANCHORS = 128;
    private static final int MAX_DIAGNOSTICS = 256;
    private static final int MAX_UNLOADED_PER_ANCHOR = 32;

    private final boolean modLoaded;
    private final String detectedVersion;
    private final String healthStatus;
    private final String healthDetail;
    private final Logger log;

    private final Class<?> clsTileAnchorAlert;
    private final Class<?> clsChunkTrackingCache;
    private final Class<?> clsBufferedDualInput;
    private final Class<?> clsCyclicPatternDualInput;
    private final Class<?> clsTileChanceController;
    private final Class<?> clsPartAmountMaintainer;
    private final Class<?> clsTileCyclicSubmitter;

    private final Map<Class<?>, Field[]> declaredFieldsCache = new ConcurrentHashMap<Class<?>, Field[]>();

    private ProgHatchesBridge(Logger log) {
        this.log = log;
        this.modLoaded = AddonReflectUtil.isModLoaded(MOD_ID);
        this.detectedVersion = AddonReflectUtil.detectModVersion(MOD_ID);

        if (!modLoaded) {
            this.clsTileAnchorAlert = null;
            this.clsChunkTrackingCache = null;
            this.clsBufferedDualInput = null;
            this.clsCyclicPatternDualInput = null;
            this.clsTileChanceController = null;
            this.clsPartAmountMaintainer = null;
            this.clsTileCyclicSubmitter = null;
            this.healthStatus = "SKIPPED";
            this.healthDetail = "programmablehatches not loaded";
            return;
        }

        this.clsTileAnchorAlert = AddonReflectUtil.loadClass(
            "reobf.proghatches.ae.TileAnchorAlert",
            "reobf.proghatches.block.TileAnchorAlert",
            "reobf.proghatches.ae.block.TileAnchorAlert");
        this.clsChunkTrackingCache = AddonReflectUtil.loadClass(
            "reobf.proghatches.ae.ChunkTrackingGridCahce",
            "reobf.proghatches.ae.grid.ChunkTrackingGridCahce",
            "reobf.proghatches.ae.ChunkTrackingGridCache");
        this.clsBufferedDualInput = AddonReflectUtil.loadClass(
            "reobf.proghatches.gt.metatileentity.BufferedDualInputHatch",
            "reobf.proghatches.gt.metatileentity.BufferedDualInputMEHatch");
        this.clsCyclicPatternDualInput = AddonReflectUtil.loadClass(
            "reobf.proghatches.gt.metatileentity.CyclicPatternDualInputHatch",
            "reobf.proghatches.gt.metatileentity.CyclicPatternDualInputMEHatch");
        this.clsTileChanceController = AddonReflectUtil.loadClass(
            "reobf.proghatches.block.TileChanceController",
            "reobf.proghatches.ae.TileChanceController");
        this.clsPartAmountMaintainer = AddonReflectUtil.loadClass(
            "reobf.proghatches.ae.part2.PartAmountMaintainer",
            "reobf.proghatches.ae.PartAmountMaintainer",
            "reobf.proghatches.ae.part.PartAmountMaintainer");
        this.clsTileCyclicSubmitter = AddonReflectUtil.loadClass(
            "reobf.proghatches.ae.TileCyclicPatternSubmitter",
            "reobf.proghatches.block.TileCyclicPatternSubmitter");

        int resolved = countNonNull(
            clsTileAnchorAlert, clsChunkTrackingCache, clsBufferedDualInput, clsCyclicPatternDualInput,
            clsTileChanceController, clsPartAmountMaintainer, clsTileCyclicSubmitter);

        if (resolved >= 2) {
            this.healthStatus = "ACTIVE";
            this.healthDetail = "Resolved " + resolved + "/7 ProgrammableHatches classes (anchor="
                + (clsTileAnchorAlert != null) + ", chunkTrack=" + (clsChunkTrackingCache != null) + ")";
        } else {
            this.healthStatus = "FALLBACK";
            this.healthDetail = "Loaded mod detected (resolved=" + resolved
                + "/7 statically); dynamic reobf.proghatches.* class-name scanning active";
        }
        if (this.log != null) {
            this.log.info("[ext.addons] ProgHatchesBridge: status={}, version={}, detail={}",
                healthStatus, detectedVersion, healthDetail);
        }
    }

    public static ProgHatchesBridge create(Logger log) {
        return new ProgHatchesBridge(log);
    }

    @Override
    public boolean isModLoaded() {
        return modLoaded;
    }

    @Override
    public String getHealthStatus() {
        return healthStatus;
    }

    @Override
    public String getDetectedVersion() {
        return detectedVersion;
    }

    @Override
    public String getHealthDetail() {
        return healthDetail;
    }

    @Override
    public Map<String, Object> scan() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("available", Boolean.valueOf(modLoaded));
        out.put("modVersion", detectedVersion);
        out.put("timestamp", Long.valueOf(System.currentTimeMillis()));

        if (!modLoaded) {
            out.put("scannedTileEntities", Integer.valueOf(0));
            out.put("truncated", Boolean.FALSE);
            out.put("anchorAlertCount", Integer.valueOf(0));
            out.put("warningAnchorCount", Integer.valueOf(0));
            out.put("diagnosticCount", Integer.valueOf(0));
            out.put("issueCount", Integer.valueOf(0));
            out.put("anchorAlerts", Collections.emptyList());
            out.put("hatchDiagnostics", Collections.emptyList());
            return out;
        }

        List<Map<String, Object>> anchorAlerts = new ArrayList<Map<String, Object>>();
        List<Map<String, Object>> diagnostics = new ArrayList<Map<String, Object>>();
        IdentityHashMap<Object, List<Map<String, Object>>> gridUnloadedCache =
            new IdentityHashMap<Object, List<Map<String, Object>>>();

        final AddonReflectUtil.GtTileReflect gt = AddonReflectUtil.gt();
        final AddonReflectUtil.AeHostReflect ae = AddonReflectUtil.ae();
        MinecraftServer server = AddonReflectUtil.getServerSafe();

        LoadedChunkTeScanner.ScanResult scan = LoadedChunkTeScanner.scan(
            server,
            AddonReflectUtil.MAX_SCAN_TES,
            new Predicate<TileEntity>() {
                @Override
                public boolean test(TileEntity te) {
                    if (te == null || te.isInvalid()) {
                        return false;
                    }
                    if (isAnchorAlert(te) || isChanceController(te) || isCyclicSubmitter(te)) {
                        return true;
                    }
                    if (gt.isAvailable() && gt.clsIGregTechTE.isInstance(te)) {
                        return true;
                    }
                    return ae.clsPartHost != null && ae.mGetPart != null && ae.clsPartHost.isInstance(te);
                }
            });

        int scanned = scan.scannedCount;
        boolean truncated = scan.truncated;

        for (int i = 0; i < scan.tiles.size(); i++) {
            TileEntity te = scan.tiles.get(i);
            if (te == null || te.isInvalid()) {
                continue;
            }
            int dim = AddonReflectUtil.getTileDim(te);

            // 1. Direct PH TileEntities (TileAnchorAlert / TileChanceController / TileCyclicPatternSubmitter)
            if (isAnchorAlert(te)) {
                if (anchorAlerts.size() < MAX_ANCHORS) {
                    anchorAlerts.add(readAnchorAlert(dim, te, ae, gridUnloadedCache));
                } else {
                    truncated = true;
                }
                continue;
            }
            if (isChanceController(te)) {
                if (diagnostics.size() < MAX_DIAGNOSTICS) {
                    diagnostics.add(readChanceController(dim, te));
                } else {
                    truncated = true;
                }
                continue;
            }
            if (isCyclicSubmitter(te)) {
                if (diagnostics.size() < MAX_DIAGNOSTICS) {
                    diagnostics.add(readCyclicSubmitter(dim, te));
                } else {
                    truncated = true;
                }
                continue;
            }

            // 2. GT5U IGregTechTileEntity wrapping PH MetaTileEntities
            if (gt.isAvailable() && gt.clsIGregTechTE.isInstance(te)) {
                Object mte = AddonReflectUtil.invoke(gt.mGetMetaTileEntity, te);
                if (mte != null) {
                    if (isCyclicPatternDualInput(mte)) {
                        if (diagnostics.size() < MAX_DIAGNOSTICS) {
                            diagnostics.add(readCyclicDualInput(dim, te, mte, gt));
                        } else {
                            truncated = true;
                        }
                    } else if (isBufferedDualInput(mte)) {
                        if (diagnostics.size() < MAX_DIAGNOSTICS) {
                            diagnostics.add(readBufferedDualInput(dim, te, mte, gt));
                        } else {
                            truncated = true;
                        }
                    }
                }
                continue;
            }

            // 3. AE2 IPartHost cable bus (non-ticking TileCableBus) hosting PartAmountMaintainer
            if (ae.clsPartHost != null && ae.mGetPart != null && ae.clsPartHost.isInstance(te)) {
                for (int di = 0; di < ForgeDirection.VALID_DIRECTIONS.length; di++) {
                    ForgeDirection dir = ForgeDirection.VALID_DIRECTIONS[di];
                    Object part = AddonReflectUtil.invoke(ae.mGetPart, te, dir);
                    if (part != null && isPartAmountMaintainer(part)) {
                        if (diagnostics.size() < MAX_DIAGNOSTICS) {
                            diagnostics.add(readPartAmountMaintainer(dim, te, dir.ordinal(), part));
                        } else {
                            truncated = true;
                        }
                    }
                }
            }
        }

        int warningAnchors = 0;
        for (int i = 0; i < anchorAlerts.size(); i++) {
            if (Boolean.TRUE.equals(anchorAlerts.get(i).get("hasWarning"))) {
                warningAnchors++;
            }
        }
        int issueCount = 0;
        for (int i = 0; i < diagnostics.size(); i++) {
            if (Boolean.TRUE.equals(diagnostics.get(i).get("hasIssue"))) {
                issueCount++;
            }
        }

        out.put("scannedTileEntities", Integer.valueOf(scanned));
        out.put("truncated", Boolean.valueOf(truncated));
        out.put("anchorAlertCount", Integer.valueOf(anchorAlerts.size()));
        out.put("warningAnchorCount", Integer.valueOf(warningAnchors));
        out.put("diagnosticCount", Integer.valueOf(diagnostics.size()));
        out.put("issueCount", Integer.valueOf(issueCount));
        out.put("anchorAlerts", anchorAlerts);
        out.put("hatchDiagnostics", diagnostics);
        return out;
    }

    // ---- Type Matchers (Static Class + Safe Dynamic Package Prefix Fallback) ----

    private boolean isAnchorAlert(Object te) {
        if (clsTileAnchorAlert != null && clsTileAnchorAlert.isInstance(te)) {
            return true;
        }
        String cn = te.getClass().getName();
        return cn.startsWith("reobf.proghatches.") && cn.contains("TileAnchorAlert");
    }

    private boolean isBufferedDualInput(Object mte) {
        if (clsBufferedDualInput != null && clsBufferedDualInput.isInstance(mte)) {
            return true;
        }
        String cn = mte.getClass().getName();
        return cn.startsWith("reobf.proghatches.") && cn.contains("BufferedDualInput");
    }

    private boolean isCyclicPatternDualInput(Object mte) {
        if (clsCyclicPatternDualInput != null && clsCyclicPatternDualInput.isInstance(mte)) {
            return true;
        }
        String cn = mte.getClass().getName();
        return cn.startsWith("reobf.proghatches.") && cn.contains("CyclicPatternDualInput");
    }

    private boolean isChanceController(Object te) {
        if (clsTileChanceController != null && clsTileChanceController.isInstance(te)) {
            return true;
        }
        String cn = te.getClass().getName();
        return cn.startsWith("reobf.proghatches.") && cn.contains("TileChanceController");
    }

    private boolean isPartAmountMaintainer(Object part) {
        if (clsPartAmountMaintainer != null && clsPartAmountMaintainer.isInstance(part)) {
            return true;
        }
        String cn = part.getClass().getName();
        return cn.startsWith("reobf.proghatches.") && cn.contains("PartAmountMaintainer");
    }

    private boolean isCyclicSubmitter(Object te) {
        if (clsTileCyclicSubmitter != null && clsTileCyclicSubmitter.isInstance(te)) {
            return true;
        }
        String cn = te.getClass().getName();
        return cn.startsWith("reobf.proghatches.") && cn.contains("TileCyclicPatternSubmitter");
    }

    // ---- Readers ----

    private Map<String, Object> readAnchorAlert(int dim, TileEntity te, AddonReflectUtil.AeHostReflect ae,
        IdentityHashMap<Object, List<Map<String, Object>>> gridUnloadedCache) {
        Map<String, Object> entry = new LinkedHashMap<String, Object>();
        entry.put("id", "ph_anchor:" + dim + ":" + te.xCoord + ":" + te.yCoord + ":" + te.zCoord);
        entry.put("name", readCustomOrDefaultName(te, "TileAnchorAlert"));
        entry.put("dim", Integer.valueOf(dim));
        entry.put("x", Integer.valueOf(te.xCoord));
        entry.put("y", Integer.valueOf(te.yCoord));
        entry.put("z", Integer.valueOf(te.zCoord));

        Object rawMode = readMember(te, new String[] { "getMode", "mode" }, new String[] { "mode", "alertMode" });
        String mode = normalizeAnchorMode(rawMode);
        entry.put("mode", mode);

        String owner = AddonReflectUtil.asStr(
            readMember(te, new String[] { "getOwner", "getOwnerName" }, new String[] { "owner", "ownerName" }),
            "");
        if (owner.isEmpty()) {
            owner = AddonReflectUtil.readTileOwner(te, null);
        }
        entry.put("owner", owner);

        Object activeObj = readMember(te, new String[] { "isActive", "isPowered" }, new String[] { "isActive", "active" });
        boolean active = AddonReflectUtil.asBool(activeObj, true);
        entry.put("active", Boolean.valueOf(active));

        List<Map<String, Object>> unloaded = new ArrayList<Map<String, Object>>();
        Object grid = resolveAeGrid(te, ae);
        if (grid != null) {
            List<Map<String, Object>> cached = gridUnloadedCache.get(grid);
            if (cached == null) {
                cached = readChunkTrackingUnloaded(grid, ae);
                gridUnloadedCache.put(grid, cached);
            }
            unloaded.addAll(filterUnloadedChunksForMode(cached, mode, dim, owner, MAX_UNLOADED_PER_ANCHOR));
        }

        // Also check tile-local warning/unloaded indicators
        if (unloaded.isEmpty()) {
            Object localUnloaded = readMember(
                te,
                new String[] { "getUnloadedChunks", "getAlerts", "getWarnings" },
                new String[] { "unloadedChunks", "unloaded", "alerts", "warnings", "missingChunks" });
            List<Map<String, Object>> localList = new ArrayList<Map<String, Object>>();
            collectUnloadedChunks(localUnloaded, dim, localList);
            if ("DIM".equals(mode) || "OWNER".equals(mode)) {
                unloaded.addAll(filterUnloadedChunksForMode(localList, mode, dim, owner, MAX_UNLOADED_PER_ANCHOR));
            } else {
                for (int i = 0; i < localList.size() && unloaded.size() < MAX_UNLOADED_PER_ANCHOR; i++) {
                    unloaded.add(localList.get(i));
                }
            }
        }

        boolean tileAlertFlag = AddonReflectUtil.asBool(
            readMember(te, new String[] { "isAlerting", "hasWarning", "isTriggered" },
                new String[] { "alerting", "triggered", "warning", "unloaded", "hasUnloaded" }),
            false);
        boolean hasWarning = tileAlertFlag || !unloaded.isEmpty();

        entry.put("hasWarning", Boolean.valueOf(hasWarning));
        entry.put("unloadedCount", Integer.valueOf(unloaded.size()));
        entry.put("unloadedChunks", unloaded);
        entry.put("detail", hasWarning
            ? ("ME 网络检测到 " + Math.max(1, unloaded.size()) + " 个未加载区块告警 (" + mode + ")")
            : ("监控中 (" + mode + ")，所有已追踪区块正常加载"));
        return entry;
    }

    private Map<String, Object> readBufferedDualInput(int dim, TileEntity te, Object mte,
        AddonReflectUtil.GtTileReflect gt) {
        Map<String, Object> entry = baseDiagnostic(dim, te, -1, "buffered_dual_input", "BufferedDualInputHatch",
            AddonReflectUtil.readMteDisplayName(mte, "Buffered Dual Input Hatch"),
            AddonReflectUtil.readTileOwner(te, mte));
        Map<String, Object> details = new LinkedHashMap<String, Object>();

        boolean sleep = AddonReflectUtil.asBool(
            readMember(mte, new String[] { "isSleep", "isSleeping" }, new String[] { "sleep", "sleeping" }), false);
        boolean allFull = AddonReflectUtil.asBool(
            readMember(mte, new String[] { "isAllFull", "allFull" }, new String[] { "allFull", "full" }), false);
        int[] bufStats = inspectBufferSlots(mte);
        int bufferCount = bufStats[0];
        int lockedBuffers = bufStats[1];
        boolean allowed = AddonReflectUtil.asBool(AddonReflectUtil.invoke(gt.mIsAllowedToWork, te), true);

        details.put("sleep", Boolean.valueOf(sleep));
        details.put("allFull", Boolean.valueOf(allFull));
        details.put("bufferCount", Integer.valueOf(bufferCount));
        details.put("lockedBuffers", Integer.valueOf(lockedBuffers));
        details.put("allowedToWork", Boolean.valueOf(allowed));

        boolean hasIssue = allFull;
        String status = allFull ? "warn" : (sleep ? "sleep" : "ok");
        String summary = allFull
            ? ("所有缓冲槽已满 (" + lockedBuffers + "/" + bufferCount + " 锁定)")
            : (sleep
                ? ("休眠中 · 缓冲 " + lockedBuffers + "/" + bufferCount + " 锁定")
                : ("正常 · 缓冲 " + lockedBuffers + "/" + bufferCount + " 锁定"));

        entry.put("status", status);
        entry.put("hasIssue", Boolean.valueOf(hasIssue));
        entry.put("summary", summary);
        entry.put("details", details);
        return entry;
    }

    private Map<String, Object> readCyclicDualInput(int dim, TileEntity te, Object mte,
        AddonReflectUtil.GtTileReflect gt) {
        Map<String, Object> entry = baseDiagnostic(dim, te, -1, "cyclic_pattern_dual_input",
            "CyclicPatternDualInputHatch",
            AddonReflectUtil.readMteDisplayName(mte, "Cyclic Pattern Dual Input Hatch"),
            AddonReflectUtil.readTileOwner(te, mte));
        Map<String, Object> details = new LinkedHashMap<String, Object>();

        boolean sleep = AddonReflectUtil.asBool(
            readMember(mte, new String[] { "isSleep", "isSleeping" }, new String[] { "sleep" }), false);
        boolean allFull = AddonReflectUtil.asBool(
            readMember(mte, new String[] { "isAllFull" }, new String[] { "allFull" }), false);
        int[] bufStats = inspectBufferSlots(mte);

        Object rawWarn = readMember(
            mte,
            new String[] { "getCycleWarning", "hasCycleWarning", "getWarning", "getLpWarning" },
            new String[] { "cycleWarning", "CycleWarning", "warning", "warnings", "lastWarning", "lpWarning" });
        String cycleWarning = formatWarningValue(rawWarn);

        Object rawStuck = readMember(
            mte,
            new String[] { "getStuckDoses", "getPendingDoses", "getStuckCount" },
            new String[] { "stuckDoses", "stuck", "pendingDoses", "stuckDose", "failCount", "blockedDoses", "doses" });
        int stuckDoses = countOrInt(rawStuck);
        boolean allowed = AddonReflectUtil.asBool(AddonReflectUtil.invoke(gt.mIsAllowedToWork, te), true);

        details.put("sleep", Boolean.valueOf(sleep));
        details.put("allFull", Boolean.valueOf(allFull));
        details.put("bufferCount", Integer.valueOf(bufStats[0]));
        details.put("lockedBuffers", Integer.valueOf(bufStats[1]));
        details.put("cycleWarning", cycleWarning);
        details.put("stuckDoses", Integer.valueOf(stuckDoses));
        details.put("allowedToWork", Boolean.valueOf(allowed));

        boolean hasWarn = !cycleWarning.isEmpty();
        boolean hasIssue = hasWarn || stuckDoses > 0 || allFull;
        String status = hasWarn ? "error" : ((stuckDoses > 0 || allFull) ? "warn" : (sleep ? "sleep" : "ok"));
        String summary;
        if (hasWarn) {
            summary = "LP 求解循环警告: " + cycleWarning + (stuckDoses > 0 ? (" (卡料剂量=" + stuckDoses + ")") : "");
        } else if (stuckDoses > 0) {
            summary = "检测到卡料剂量: " + stuckDoses;
        } else if (allFull) {
            summary = "缓冲槽已满";
        } else {
            summary = sleep ? "休眠中 · LP 求解正常" : "运行正常 · 无循环警告";
        }

        entry.put("status", status);
        entry.put("hasIssue", Boolean.valueOf(hasIssue));
        entry.put("summary", summary);
        entry.put("details", details);
        return entry;
    }

    private Map<String, Object> readChanceController(int dim, TileEntity te) {
        Map<String, Object> entry = baseDiagnostic(dim, te, -1, "chance_controller", "TileChanceController",
            readCustomOrDefaultName(te, "Chance Controller"),
            AddonReflectUtil.readTileOwner(te, null));
        Map<String, Object> details = new LinkedHashMap<String, Object>();

        String mode = AddonReflectUtil.asStr(
            readMember(te, new String[] { "getMode" }, new String[] { "mode", "controlMode" }), "UNKNOWN");
        int pendingCount = countOrInt(readMember(
            te,
            new String[] { "getPendingCount", "getPending" },
            new String[] { "pending", "pendingCount", "pendingItems", "queue", "surplus" }));
        int heldCount = countOrInt(readMember(
            te,
            new String[] { "getHeldCount", "getHeld" },
            new String[] { "held", "heldCount", "heldItems", "buffer", "cache", "storage" }));

        details.put("mode", mode);
        details.put("pendingCount", Integer.valueOf(pendingCount));
        details.put("heldCount", Integer.valueOf(heldCount));

        boolean hasIssue = pendingCount > 64 || heldCount > 64;
        String status = hasIssue ? "warn" : "ok";
        String summary = "模式 " + mode + " · 待处理=" + pendingCount + " · 暂存=" + heldCount;

        entry.put("status", status);
        entry.put("hasIssue", Boolean.valueOf(hasIssue));
        entry.put("summary", summary);
        entry.put("details", details);
        return entry;
    }

    private Map<String, Object> readPartAmountMaintainer(int dim, TileEntity te, int side, Object part) {
        Map<String, Object> entry = baseDiagnostic(dim, te, side, "amount_maintainer", "PartAmountMaintainer",
            readCustomOrDefaultName(part, "Amount Maintainer"),
            AddonReflectUtil.readTileOwner(te, part));
        Map<String, Object> details = new LinkedHashMap<String, Object>();

        Object reqObj = readMember(
            part,
            new String[] { "getRequestedAmount", "getRequestAmount" },
            new String[] { "requestedAmount", "requestAmount", "targetAmount", "request", "amount", "requested" });
        long requestedAmount = sumOrLong(reqObj);
        boolean isOn = AddonReflectUtil.asBool(
            readMember(part, new String[] { "isOn", "isActive", "isPowered" }, new String[] { "isOn", "on", "enabled" }),
            false);

        details.put("requestedAmount", Long.valueOf(requestedAmount));
        details.put("isOn", Boolean.valueOf(isOn));
        details.put("side", Integer.valueOf(side));

        boolean hasIssue = !isOn;
        String status = isOn ? "ok" : "warn";
        String summary = (isOn ? "运行中" : "已离线/关闭") + " · 目标维持量=" + requestedAmount;

        entry.put("status", status);
        entry.put("hasIssue", Boolean.valueOf(hasIssue));
        entry.put("summary", summary);
        entry.put("details", details);
        return entry;
    }

    private Map<String, Object> readCyclicSubmitter(int dim, TileEntity te) {
        Map<String, Object> entry = baseDiagnostic(dim, te, -1, "cyclic_pattern_submitter",
            "TileCyclicPatternSubmitter", readCustomOrDefaultName(te, "Cyclic Pattern Submitter"),
            AddonReflectUtil.readTileOwner(te, null));
        Map<String, Object> details = new LinkedHashMap<String, Object>();

        String state = AddonReflectUtil.asStr(
            readMember(te, new String[] { "getState", "getStatus" }, new String[] { "state", "status", "phase" }),
            "IDLE");
        Object failObj = readMember(
            te,
            new String[] { "isSubmitFail", "getSubmitFail", "getFailReason" },
            new String[] { "submitfail", "submitFail", "failed", "failReason", "lastError", "error" });
        boolean submitFail = isTruthyFailure(failObj);
        String failDetail = failObj instanceof String ? ((String) failObj).trim() : "";

        details.put("state", state);
        details.put("submitFail", Boolean.valueOf(submitFail));
        if (!failDetail.isEmpty()) {
            details.put("failDetail", failDetail);
        }

        String status = submitFail ? "error" : "ok";
        String summary = submitFail
            ? ("样板提交失败 (" + state + ")" + (failDetail.isEmpty() ? "" : ": " + failDetail))
            : ("状态: " + state);

        entry.put("status", status);
        entry.put("hasIssue", Boolean.valueOf(submitFail));
        entry.put("summary", summary);
        entry.put("details", details);
        return entry;
    }

    // ---- AE Grid & ChunkTrackingGridCahce Introspection ----

    private Object resolveAeGrid(Object host, AddonReflectUtil.AeHostReflect ae) {
        Object proxy = AddonReflectUtil.invoke(AddonReflectUtil.findAnyMethod(host.getClass(), "getProxy"), host);
        if (proxy != null) {
            Object grid = AddonReflectUtil.invoke(AddonReflectUtil.findAnyMethod(proxy.getClass(), "getGrid"), proxy);
            if (grid != null) {
                return grid;
            }
        }
        if (ae.clsGridHost != null && ae.mGetGridNode != null && ae.clsGridHost.isInstance(host)) {
            Object node = AddonReflectUtil.invoke(ae.mGetGridNode, host, ForgeDirection.UNKNOWN);
            if (node == null) {
                for (int i = 0; i < ForgeDirection.VALID_DIRECTIONS.length; i++) {
                    node = AddonReflectUtil.invoke(ae.mGetGridNode, host, ForgeDirection.VALID_DIRECTIONS[i]);
                    if (node != null) {
                        break;
                    }
                }
            }
            if (node != null && ae.mGetGrid != null) {
                return AddonReflectUtil.invoke(ae.mGetGrid, node);
            }
        }
        return null;
    }

    private List<Map<String, Object>> readChunkTrackingUnloaded(Object grid, AddonReflectUtil.AeHostReflect ae) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        Object cache = null;
        if (clsChunkTrackingCache != null && ae.mGetCache != null) {
            cache = AddonReflectUtil.invoke(ae.mGetCache, grid, clsChunkTrackingCache);
        }
        if (cache == null && ae.fGridCaches != null) {
            Object cachesObj = AddonReflectUtil.getField(ae.fGridCaches, grid);
            if (cachesObj instanceof Map) {
                Map<?, ?> cachesMap = (Map<?, ?>) cachesObj;
                for (Map.Entry<?, ?> e : cachesMap.entrySet()) {
                    Object val = e.getValue();
                    if (val == null) {
                        continue;
                    }
                    String cn = val.getClass().getName();
                    if (cn.contains("ChunkTrackingGridCahce") || cn.contains("ChunkTrackingGridCache")) {
                        cache = val;
                        break;
                    }
                }
            }
        }
        if (cache == null) {
            return out;
        }

        // Try well-known getter/field names on ChunkTrackingGridCahce first
        Object candidate = readMember(
            cache,
            new String[] { "getUnloadedChunks", "getUnloaded", "getAlerts", "getMissingChunks" },
            new String[] { "unloadedChunks", "unloaded", "alerts", "missingChunks", "trackedUnloaded" });
        collectUnloadedChunks(candidate, 0, out);

        // Fallback: inspect declared fields looking for Map/Collection of unloaded chunk entries
        if (out.isEmpty()) {
            Field[] fields = getAllFields(cache.getClass());
            for (int i = 0; i < fields.length && out.size() < MAX_UNLOADED_PER_ANCHOR; i++) {
                String fn = fields[i].getName().toLowerCase(Locale.ROOT);
                if (fn.contains("unload") || fn.contains("alert") || fn.contains("miss") || fn.contains("warn")) {
                    collectUnloadedChunks(AddonReflectUtil.getField(fields[i], cache), 0, out);
                }
            }
        }
        return out;
    }

    /**
     * Collects unloaded chunk entries from ProgrammableHatches {@code ChunkTrackingGridCahce} or
     * tile-local structures. For {@code Map<ChunkCoordIntPair, Boolean>} maps, {@code Boolean.FALSE}
     * denotes an unloaded chunk while {@code Boolean.TRUE} denotes a loaded chunk (skipped).
     */
    public static void collectUnloadedChunks(Object raw, int defaultDim, List<Map<String, Object>> out) {
        if (raw == null || out == null || out.size() >= MAX_UNLOADED_PER_ANCHOR) {
            return;
        }
        if (raw instanceof ChunkCoordIntPair) {
            ChunkCoordIntPair pair = (ChunkCoordIntPair) raw;
            addUnloadedChunk(out, defaultDim, pair.chunkXPos, pair.chunkZPos, null, "");
            return;
        }
        if (raw instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) raw;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (out.size() >= MAX_UNLOADED_PER_ANCHOR) {
                    break;
                }
                Object k = e.getKey();
                Object v = e.getValue();
                if (k instanceof Integer && (v instanceof Collection || v instanceof Map || v instanceof ChunkCoordIntPair)) {
                    collectUnloadedChunks(v, ((Integer) k).intValue(), out);
                } else if (k instanceof ChunkCoordIntPair) {
                    // Boolean value: Boolean.FALSE means chunk is UNLOADED; Boolean.TRUE means loaded (skip!)
                    if (!(v instanceof Boolean) || Boolean.FALSE.equals(v)) {
                        ChunkCoordIntPair p = (ChunkCoordIntPair) k;
                        addUnloadedChunk(out, defaultDim, p.chunkXPos, p.chunkZPos, null, extractChunkOwner(v));
                    }
                } else if (v instanceof ChunkCoordIntPair) {
                    ChunkCoordIntPair p = (ChunkCoordIntPair) v;
                    String owner = (k instanceof String) ? ((String) k).trim() : extractChunkOwner(k);
                    addUnloadedChunk(out, defaultDim, p.chunkXPos, p.chunkZPos, null, owner);
                } else if (k instanceof String && (v instanceof Collection || v instanceof Map)) {
                    List<Map<String, Object>> sub = new ArrayList<Map<String, Object>>();
                    collectUnloadedChunks(v, defaultDim, sub);
                    String ownerKey = ((String) k).trim();
                    for (int si = 0; si < sub.size() && out.size() < MAX_UNLOADED_PER_ANCHOR; si++) {
                        Map<String, Object> item = sub.get(si);
                        if (!ownerKey.isEmpty() && AddonReflectUtil.asStr(item.get("owner"), "").isEmpty()) {
                            item.put("owner", ownerKey);
                        }
                        out.add(item);
                    }
                } else {
                    if (v instanceof Boolean && Boolean.TRUE.equals(v)) {
                        continue;
                    }
                    tryAddGenericChunkObj(k, defaultDim, out, extractChunkOwner(v));
                }
            }
            return;
        }
        if (raw instanceof Collection) {
            for (Object item : (Collection<?>) raw) {
                if (out.size() >= MAX_UNLOADED_PER_ANCHOR) {
                    break;
                }
                collectUnloadedChunks(item, defaultDim, out);
            }
            return;
        }
        if (raw.getClass().isArray()) {
            int len = Array.getLength(raw);
            for (int i = 0; i < len && out.size() < MAX_UNLOADED_PER_ANCHOR; i++) {
                collectUnloadedChunks(Array.get(raw, i), defaultDim, out);
            }
            return;
        }
        tryAddGenericChunkObj(raw, defaultDim, out, "");
    }

    /**
     * Filters collected unloaded chunk warnings according to anchor alert mode ({@code ALL},
     * {@code DIM}, or {@code OWNER}).
     */
    public static List<Map<String, Object>> filterUnloadedChunksForMode(
        List<Map<String, Object>> cached, String mode, int anchorDim, String anchorOwner, int maxResults) {
        if (cached == null || cached.isEmpty() || maxResults <= 0) {
            return Collections.emptyList();
        }
        String normMode = normalizeAnchorMode(mode);
        String normOwner = anchorOwner == null ? "" : anchorOwner.trim();
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < cached.size() && out.size() < maxResults; i++) {
            Map<String, Object> c = cached.get(i);
            if (c == null) {
                continue;
            }
            if ("DIM".equals(normMode)) {
                int cDim = AddonReflectUtil.asInt(c.get("dim"), anchorDim);
                if (cDim != anchorDim) {
                    continue;
                }
            } else if ("OWNER".equals(normMode)) {
                if (normOwner.isEmpty()) {
                    continue;
                }
                String cOwner = AddonReflectUtil.asStr(c.get("owner"), "");
                if (cOwner.isEmpty() || !cOwner.equalsIgnoreCase(normOwner)) {
                    continue;
                }
            }
            out.add(c);
        }
        return out;
    }

    private static String extractChunkOwner(Object obj) {
        if (obj == null || obj instanceof Boolean || obj instanceof Number) {
            return "";
        }
        if (obj instanceof String) {
            return ((String) obj).trim();
        }
        return AddonReflectUtil.asStr(
            readMember(obj, new String[] { "getOwnerName", "getOwner", "getPlayerName", "getPlayer" },
                new String[] { "ownerName", "owner", "playerName", "player" }),
            "");
    }

    private static void tryAddGenericChunkObj(Object item, int defaultDim, List<Map<String, Object>> out,
        String fallbackOwner) {
        if (item == null || out.size() >= MAX_UNLOADED_PER_ANCHOR) {
            return;
        }
        if (item instanceof String) {
            String s = ((String) item).trim();
            if (!s.isEmpty()) {
                addUnloadedChunk(out, defaultDim, 0, 0, s, fallbackOwner);
            }
            return;
        }
        if (item instanceof Long) {
            long packed = ((Long) item).longValue();
            int cx = (int) packed;
            int cz = (int) (packed >> 32);
            addUnloadedChunk(out, defaultDim, cx, cz, null, fallbackOwner);
            return;
        }
        // Try DimensionalCoord / custom chunk key object with chunkX/chunkZ or x/z/dim
        Object dimObj = readMember(item, new String[] { "getDimension", "dim" }, new String[] { "dim", "dimension", "d" });
        Object xObj = readMember(item, new String[] { "getChunkX" }, new String[] { "chunkXPos", "chunkX", "x" });
        Object zObj = readMember(item, new String[] { "getChunkZ" }, new String[] { "chunkZPos", "chunkZ", "z" });
        String owner = extractChunkOwner(item);
        if (owner.isEmpty()) {
            owner = fallbackOwner != null ? fallbackOwner : "";
        }
        if (xObj instanceof Number && zObj instanceof Number) {
            int d = dimObj instanceof Number ? ((Number) dimObj).intValue() : defaultDim;
            addUnloadedChunk(out, d, ((Number) xObj).intValue(), ((Number) zObj).intValue(), null, owner);
        }
    }

    private static void addUnloadedChunk(List<Map<String, Object>> out, int dim, int chunkX, int chunkZ,
        String label, String owner) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("dim", Integer.valueOf(dim));
        m.put("chunkX", Integer.valueOf(chunkX));
        m.put("chunkZ", Integer.valueOf(chunkZ));
        m.put("x", Integer.valueOf(chunkX << 4));
        m.put("z", Integer.valueOf(chunkZ << 4));
        m.put("label", (label != null && !label.isEmpty())
            ? label
            : ("D" + dim + " [" + chunkX + ", " + chunkZ + "]"));
        if (owner != null && !owner.trim().isEmpty()) {
            m.put("owner", owner.trim());
        }
        out.add(m);
    }

    // ---- Reflection Helpers ----

    private int[] inspectBufferSlots(Object mte) {
        int total = 0;
        int locked = 0;
        Object bufObj = readMember(
            mte,
            new String[] { "getBuffers", "getInventory" },
            new String[] { "inv0", "buffers", "buffer", "mBuffers" });
        if (bufObj == null) {
            Object countObj = readMember(mte, new String[] { "getBufferCount", "bufferNum" },
                new String[] { "bufferNum", "bufferCount" });
            total = AddonReflectUtil.asInt(countObj, 0);
            return new int[] { total, locked };
        }
        if (bufObj instanceof Collection) {
            Collection<?> col = (Collection<?>) bufObj;
            total = col.size();
            for (Object slot : col) {
                if (isBufferSlotLocked(slot)) {
                    locked++;
                }
            }
        } else if (bufObj.getClass().isArray()) {
            total = Array.getLength(bufObj);
            for (int i = 0; i < total; i++) {
                if (isBufferSlotLocked(Array.get(bufObj, i))) {
                    locked++;
                }
            }
        }
        return new int[] { total, locked };
    }

    private boolean isBufferSlotLocked(Object slot) {
        if (slot == null) {
            return false;
        }
        Object v = readMember(
            slot,
            new String[] { "isLocked", "isLock" },
            new String[] { "lock", "locked", "mLocked", "itemLock", "fluidLock", "lockFluid" });
        if (v instanceof Boolean) {
            return ((Boolean) v).booleanValue();
        }
        return false;
    }

    private static Object readMember(Object target, String[] methodNames, String[] fieldNames) {
        if (target == null) {
            return null;
        }
        Class<?> cls = target.getClass();
        if (methodNames != null) {
            Method m = AddonReflectUtil.findAnyMethod(cls, methodNames);
            if (m != null) {
                Object val = AddonReflectUtil.invoke(m, target);
                if (val != null) {
                    return val;
                }
            }
        }
        if (fieldNames != null) {
            Field f = AddonReflectUtil.findField(cls, fieldNames);
            if (f != null) {
                return AddonReflectUtil.getField(f, target);
            }
        }
        return null;
    }

    private Field[] getAllFields(Class<?> cls) {
        Field[] cached = declaredFieldsCache.get(cls);
        if (cached != null) {
            return cached;
        }
        List<Field> list = new ArrayList<Field>();
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Field[] fs = cur.getDeclaredFields();
                for (int i = 0; i < fs.length; i++) {
                    fs[i].setAccessible(true);
                    list.add(fs[i]);
                }
            } catch (Throwable ignored) {}
            cur = cur.getSuperclass();
        }
        Field[] arr = list.toArray(new Field[list.size()]);
        declaredFieldsCache.put(cls, arr);
        return arr;
    }

    private static Map<String, Object> baseDiagnostic(int dim, TileEntity te, int side, String kind,
        String typeName, String name, String owner) {
        Map<String, Object> entry = new LinkedHashMap<String, Object>();
        entry.put("id", "ph_diag:" + dim + ":" + te.xCoord + ":" + te.yCoord + ":" + te.zCoord
            + (side >= 0 ? (":s" + side) : "") + ":" + kind);
        entry.put("kind", kind);
        entry.put("typeName", typeName);
        entry.put("name", name);
        entry.put("owner", owner != null ? owner : "");
        entry.put("dim", Integer.valueOf(dim));
        entry.put("x", Integer.valueOf(te.xCoord));
        entry.put("y", Integer.valueOf(te.yCoord));
        entry.put("z", Integer.valueOf(te.zCoord));
        entry.put("side", Integer.valueOf(side));
        return entry;
    }

    private String readCustomOrDefaultName(Object obj, String def) {
        Object v = readMember(obj, new String[] { "getCustomName", "getDisplayName", "getName" },
            new String[] { "customName", "name" });
        String s = AddonReflectUtil.asStr(v, "");
        return s.isEmpty() ? def : s;
    }

    private static String normalizeAnchorMode(Object rawMode) {
        if (rawMode == null) {
            return "ALL";
        }
        if (rawMode instanceof Number) {
            int n = ((Number) rawMode).intValue();
            if (n == 1) {
                return "DIM";
            }
            if (n == 2) {
                return "OWNER";
            }
            return "ALL";
        }
        String s = String.valueOf(rawMode).trim().toUpperCase(Locale.ROOT);
        if (s.contains("OWNER")) {
            return "OWNER";
        }
        if (s.contains("DIM")) {
            return "DIM";
        }
        if (s.contains("ALL")) {
            return "ALL";
        }
        return s.isEmpty() ? "ALL" : s;
    }

    private static String formatWarningValue(Object raw) {
        if (raw == null) {
            return "";
        }
        if (raw instanceof Boolean) {
            return ((Boolean) raw).booleanValue() ? "CycleWarning" : "";
        }
        if (raw instanceof Collection) {
            Collection<?> c = (Collection<?>) raw;
            if (c.isEmpty()) {
                return "";
            }
            return c.size() + " warning(s): " + String.valueOf(c.iterator().next());
        }
        String s = String.valueOf(raw).trim();
        if (s.isEmpty() || "none".equalsIgnoreCase(s) || "ok".equalsIgnoreCase(s) || "false".equalsIgnoreCase(s)) {
            return "";
        }
        return s;
    }

    private static int countOrInt(Object raw) {
        if (raw == null) {
            return 0;
        }
        if (raw instanceof Number) {
            return Math.max(0, ((Number) raw).intValue());
        }
        if (raw instanceof Boolean) {
            return ((Boolean) raw).booleanValue() ? 1 : 0;
        }
        if (raw instanceof Collection) {
            return ((Collection<?>) raw).size();
        }
        if (raw instanceof Map) {
            return ((Map<?, ?>) raw).size();
        }
        if (raw.getClass().isArray()) {
            return Array.getLength(raw);
        }
        return 0;
    }

    private static long sumOrLong(Object raw) {
        if (raw == null) {
            return 0L;
        }
        if (raw instanceof Number) {
            return ((Number) raw).longValue();
        }
        if (raw instanceof Collection) {
            long sum = 0L;
            for (Object o : (Collection<?>) raw) {
                sum += AddonReflectUtil.asLong(o, 0L);
            }
            return sum;
        }
        if (raw.getClass().isArray()) {
            long sum = 0L;
            int len = Array.getLength(raw);
            for (int i = 0; i < len; i++) {
                sum += AddonReflectUtil.asLong(Array.get(raw, i), 0L);
            }
            return sum;
        }
        return AddonReflectUtil.asLong(raw, 0L);
    }

    private static boolean isTruthyFailure(Object raw) {
        if (raw == null) {
            return false;
        }
        if (raw instanceof Boolean) {
            return ((Boolean) raw).booleanValue();
        }
        if (raw instanceof Number) {
            return ((Number) raw).intValue() > 0;
        }
        String s = String.valueOf(raw).trim();
        return !s.isEmpty() && !"false".equalsIgnoreCase(s) && !"0".equals(s) && !"none".equalsIgnoreCase(s);
    }

    private static int countNonNull(Object... objs) {
        int n = 0;
        for (int i = 0; i < objs.length; i++) {
            if (objs[i] != null) {
                n++;
            }
        }
        return n;
    }
}
