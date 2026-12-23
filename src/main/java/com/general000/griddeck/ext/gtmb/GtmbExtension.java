package com.general000.griddeck.ext.gtmb;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.ext.gtmb.bridge.GtmbBridge;
import com.general000.griddeck.ext.gtmb.bridge.GtmbReflectBridge;
import com.general000.griddeck.ext.gtmb.service.GtmbService;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * {@code ext.gtmb} — GT-Miao-Blueprint (喵蓝图服务器蓝图库门户) optional extension for GridDeck.
 * <p>
 * Auto-activates only when Forge mod {@code gtmb} is present; sleeps silently in {@code WAITING_DEP}
 * on pure vanilla GTNH 2.9.0. Uses 100% reflection under {@code ext/gtmb/bridge/} and never triggers
 * blind world placement from the Web UI.
 */
public final class GtmbExtension implements GridDeckExtension {

    private final GtmbBridge injectedBridge;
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
        return "1.0.0";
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
        return Collections.singleton(GtmbService.CONTRACT_AE_STORAGE_QUERY);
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
        this.bridge = injectedBridge != null ? injectedBridge : GtmbReflectBridge.create(ctx.logger());
        ctx.reportBridgeHealth(
            "gtmb",
            bridge.getHealthStatus(),
            bridge.getDetectedVersion(),
            bridge.getHealthDetail());
        this.service = new GtmbService(ctx, bridge);

        // ext.gtmb.library -> { query? }
        ctx.registerHandler("library", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String query = str(obj, "query");
            return service.getLibrary(query);
        });

        // ext.gtmb.blueprint.detail -> { id, layerY?, bridgeId? }
        ctx.registerHandler("blueprint.detail", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String id = str(obj, "id");
            Integer layerY = optInt(obj, "layerY");
            String bridgeId = str(obj, "bridgeId");
            return service.getBlueprintDetail(id, layerY, bridgeId);
        });

        // ext.gtmb.jobs -> active placement/demolition/AE crafting orders + runtime metrics
        ctx.registerHandler("jobs", (sid, user, op, payload) -> service.getJobs());

        // ext.gtmb.recovery -> OP-only crash-recovery receipts
        ctx.registerHandler("recovery", (sid, user, op, payload) -> service.getRecovery(user, op));

        // ext.gtmb.config.set -> OP-only { uploadKiB, downloadKiB, quota }
        ctx.registerHandler("config.set", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            Integer uploadKiB = optInt(obj, "uploadKiB");
            Integer downloadKiB = optInt(obj, "downloadKiB");
            Integer quota = optInt(obj, "quota");
            if (uploadKiB == null || downloadKiB == null || quota == null) {
                throw new IllegalArgumentException("config.set 必须提供 uploadKiB、downloadKiB 和 quota");
            }
            return service.setLibraryConfig(
                uploadKiB.intValue(),
                downloadKiB.intValue(),
                quota.intValue(),
                user,
                op);
        });
    }

    @Override
    public void onDisable() {
        this.service = null;
        this.bridge = null;
    }

    // ---- JSON helpers ----

    private static JsonObject asObj(JsonElement el) {
        return (el != null && el.isJsonObject()) ? el.getAsJsonObject() : new JsonObject();
    }

    private static String str(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        return obj.get(key).getAsString();
    }

    private static Integer optInt(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        try {
            return Integer.valueOf(obj.get(key).getAsInt());
        } catch (Exception e) {
            return null;
        }
    }
}
