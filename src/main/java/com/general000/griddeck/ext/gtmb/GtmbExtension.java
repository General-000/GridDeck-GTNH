package com.general000.griddeck.ext.gtmb;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

import com.general000.griddeck.core.spi.AccessMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.util.JsonParams;
import com.general000.griddeck.ext.gtmb.bridge.GtmbBridge;
import com.general000.griddeck.ext.gtmb.bridge.GtmbReflectBridge;
import com.general000.griddeck.ext.gtmb.service.GtmbService;
import com.google.gson.JsonObject;

/**
 * {@code ext.gtmb} — GT-Miao-Blueprint (喵蓝图服务器蓝图库门户) optional extension for GridDeck.
 * <p>
 * Auto-activates only when Forge mod {@code gtmb} is present; sleeps silently in {@code WAITING_DEP}
 * on pure vanilla GTNH 2.9.0. Uses 100% reflection under {@code ext/gtmb/bridge/} and never triggers
 * blind world placement from the Web UI.
 */
public final class GtmbExtension implements GridDeckExtension {

    public static final String LIBRARY_WARM_TASK_ID = "gtmb_library_warm";
    public static final long LIBRARY_WARM_PERIOD_MS = 30_000L;

    private final GtmbBridge injectedBridge;
    private GridDeckContext ctx;
    private GtmbBridge bridge;
    private GtmbService service;

    public GtmbExtension() {
        this(null);
    }

    /** Package-private constructor for pure-Java unit testing with a mock bridge. */
    GtmbExtension(GtmbBridge injectedBridge) {
        this.injectedBridge = injectedBridge;
    }

    @Override
    public String id() {
        return "gtmb";
    }

    @Override
    public String displayName() {
        return "喵蓝图库 (GTMB)";
    }

    @Override
    public String version() {
        return "2.6.0";
    }

    @Override
    public int minCoreApi() {
        return 3;
    }

    @Override
    public Set<String> requiredMods() {
        return Collections.singleton("gtmb");
    }

    @Override
    public Set<String> optional() {
        Set<String> opt = new LinkedHashSet<String>();
        opt.add(GtmbService.CONTRACT_AE_STORAGE_QUERY_BATCH);
        opt.add(GtmbService.CONTRACT_AE_STORAGE_QUERY);
        return Collections.unmodifiableSet(opt);
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.singleton("gtmb.library");
    }

    @Override
    public Set<String> capabilities() {
        Set<String> caps = new LinkedHashSet<String>();
        caps.add("ext.gtmb.library");
        caps.add("ext.gtmb.bom");
        caps.add("ext.gtmb.jobs");
        caps.add("ext.gtmb.recovery");
        return Collections.unmodifiableSet(caps);
    }

    @Override
    public void onEnable(GridDeckContext ctx) {
        this.ctx = ctx;
        this.bridge = injectedBridge != null
            ? injectedBridge
            : GtmbReflectBridge.create(ctx.logger(), ctx.assets());
        ctx.reportBridgeHealth(
            "gtmb",
            bridge.getHealthStatus(),
            bridge.getDetectedVersion(),
            bridge.getHealthDetail());
        this.service = new GtmbService(ctx, bridge);

        long warmPeriodMs = Math.max(LIBRARY_WARM_PERIOD_MS, ctx.scanCadenceMs());
        ctx.scheduleAsync(LIBRARY_WARM_TASK_ID, () -> {
            GtmbService svc = this.service;
            if (svc != null && !ctx.isScanningPaused()) {
                svc.warmLibraryCacheAsync();
            }
        }, warmPeriodMs);

        // ext.gtmb.library -> { query? }
        ctx.registerHandler("library", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String query = JsonParams.str(obj, "query");
            return service.getLibrary(query);
        });

        // ext.gtmb.blueprint.detail -> { id, layerY?, bridgeId? }
        ctx.registerHandler("blueprint.detail", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String id = JsonParams.str(obj, "id");
            Integer layerY = JsonParams.optInt(obj, "layerY");
            String bridgeId = JsonParams.str(obj, "bridgeId");
            return service.getBlueprintDetail(sid, user, op, id, layerY, bridgeId);
        });

        // ext.gtmb.jobs -> active placement/demolition/AE crafting orders + runtime metrics
        ctx.registerHandler("jobs", AccessMode.READ_ONLY,
            (sid, user, op, payload) -> service.getJobs(sid, user, op));

        // ext.gtmb.recovery -> OP-only crash-recovery receipts
        ctx.registerHandler("recovery", AccessMode.ADMIN_OP,
            (sid, user, op, payload) -> service.getRecovery(sid, user, op));

        // ext.gtmb.config.set -> OP-only { uploadKiB, downloadKiB, quota }
        ctx.registerHandler("config.set", AccessMode.ADMIN_OP, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            Integer uploadKiB = JsonParams.optInt(obj, "uploadKiB");
            Integer downloadKiB = JsonParams.optInt(obj, "downloadKiB");
            Integer quota = JsonParams.optInt(obj, "quota");
            if (uploadKiB == null || downloadKiB == null || quota == null) {
                throw new IllegalArgumentException("config.set 必须提供 uploadKiB、downloadKiB 和 quota");
            }
            return service.setLibraryConfig(
                sid,
                uploadKiB.intValue(),
                downloadKiB.intValue(),
                quota.intValue(),
                user,
                op);
        });
    }

    @Override
    public void onDisable() {
        if (this.ctx != null) {
            this.ctx.cancelTask(LIBRARY_WARM_TASK_ID);
            this.ctx = null;
        }
        this.service = null;
        this.bridge = null;
    }
}
