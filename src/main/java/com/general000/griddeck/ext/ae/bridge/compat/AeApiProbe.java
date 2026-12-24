package com.general000.griddeck.ext.ae.bridge.compat;

import java.util.Map;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.ext.ae.bridge.AeBridge;
import com.general000.griddeck.ext.ae.bridge.AeCraftBridge;
import com.general000.griddeck.ext.ae.bridge.AeTopologyBridge;
import com.general000.griddeck.ext.ae.bridge.AeWorkbenchBridge;
import com.general000.griddeck.ext.ae.bridge.impl.Ae2_9x_Bridge;
import com.general000.griddeck.ext.ae.bridge.impl.Ae2_9x_CraftBridge;
import com.general000.griddeck.ext.ae.bridge.impl.Ae2_9x_TopologyBridge;
import com.general000.griddeck.ext.ae.bridge.impl.Ae2_9x_WorkbenchBridge;
import com.general000.griddeck.ext.ae.service.AeGuard;

import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.ModContainer;

/**
 * Runtime API probe verifying GTNH 2.9.x / 2.10 modern {@code IAEStack}, crafting, CPU control,
 * and {@code IInterfaceViewable} methods before activating {@link Ae2_9x_Bridge} / {@link Ae2_9x_CraftBridge}.
 * Falls back cleanly to fallback bridges if AE2 is missing or incompatible.
 */
public final class AeApiProbe {

    private AeApiProbe() {}

    public static String detectAe2ModVersion() {
        try {
            Loader loader = Loader.instance();
            if (loader != null) {
                Map<String, ModContainer> mods = loader.getIndexedModList();
                if (mods != null) {
                    ModContainer mc = mods.get("appliedenergistics2");
                    if (mc != null && mc.getVersion() != null && !mc.getVersion().trim().isEmpty()) {
                        return mc.getVersion().trim();
                    }
                }
            }
        } catch (Throwable t) {
            AeGuard.rethrowIfFatal(t);
        }
        try {
            return Loader.isModLoaded("appliedenergistics2") ? "unknown" : "not_loaded";
        } catch (Throwable t) {
            AeGuard.rethrowIfFatal(t);
            return "unknown";
        }
    }

    public static AeBridge createBridge(Logger log) {
        if (!Loader.isModLoaded("appliedenergistics2")) {
            log.info("[ext.ae] appliedenergistics2 not loaded; using FallbackAeBridge.");
            return new FallbackAeBridge();
        }
        try {
            Class<?> regCls = Class.forName("appeng.api.storage.data.AEStackTypeRegistry");
            regCls.getMethod("getSortedTypes");
            Class<?> monCls = Class.forName("appeng.api.storage.IStorageMonitorable");
            Class<?> typeCls = Class.forName("appeng.api.storage.data.IAEStackType");
            monCls.getMethod("getMEMonitor", typeCls);
            Class<?> meMonCls = Class.forName("appeng.api.storage.IMEMonitor");
            meMonCls.getMethod("getStorageList");
            log.info("[ext.ae] Probed modern IAEStack/AEStackTypeRegistry APIs successfully (GTNH 2.9.x/2.10 compatible).");
            return new Ae2_9x_Bridge();
        } catch (Throwable t) {
            AeGuard.rethrowIfFatal(t);
            log.warn("[ext.ae] AE2 API probe failed ({}); falling back to FallbackAeBridge.", t.getMessage());
            return new FallbackAeBridge();
        }
    }

    public static AeCraftBridge createCraftBridge(Logger log) {
        if (!Loader.isModLoaded("appliedenergistics2")) {
            return new FallbackAeCraftBridge();
        }
        try {
            // Core modern crafting grid methods (present & non-deprecated in both 2.9.0 and 2.10)
            Class<?> cgCls = Class.forName("appeng.api.networking.crafting.ICraftingGrid");
            Class<?> worldCls = Class.forName("net.minecraft.world.World");
            Class<?> gridCls = Class.forName("appeng.api.networking.IGrid");
            Class<?> srcCls = Class.forName("appeng.api.networking.security.BaseActionSource");
            Class<?> stackCls = Class.forName("appeng.api.storage.data.IAEStack");
            Class<?> cbCls = Class.forName("appeng.api.networking.crafting.ICraftingCallback");
            cgCls.getMethod("beginCraftingJob", worldCls, gridCls, srcCls, stackCls, cbCls);
            cgCls.getMethod("getCpus");
            cgCls.getMethod("getCraftingMultiPatterns");

            boolean hasIgnoreMissing = false;
            try {
                Class<?> cacheCls = Class.forName("appeng.me.cache.CraftingGridCache");
                Class<?> modeCls = Class.forName("appeng.api.config.CraftingMode");
                cacheCls.getMethod("beginCraftingJob", worldCls, gridCls, srcCls, stackCls, modeCls, boolean.class, cbCls);
                hasIgnoreMissing = true;
            } catch (Throwable t) {
                AeGuard.warnOnce(log, "probe.ignoreMissing", "Optional CraftingGridCache ignoreMissing/lite API unavailable", t);
            }

            boolean hasCpuControl = false;
            try {
                Class<?> clusterCls = Class.forName("appeng.me.cluster.implementations.CraftingCPUCluster");
                clusterCls.getMethod("cancel");
                clusterCls.getMethod("setSuspended", boolean.class);
                hasCpuControl = true;
            } catch (Throwable t) {
                AeGuard.warnOnce(log, "probe.cpuControl", "Optional CraftingCPUCluster control API unavailable", t);
            }

            boolean hasInterfaces = false;
            try {
                Class<?> ivCls = Class.forName("appeng.api.util.IInterfaceViewable");
                ivCls.getMethod("getPatterns");
                ivCls.getMethod("getName");
                hasInterfaces = true;
            } catch (Throwable t) {
                AeGuard.warnOnce(log, "probe.interfaces", "Optional IInterfaceViewable API unavailable", t);
            }

            log.info("[ext.ae] Probed AE2 crafting bridge (ignoreMissing/lite={}, cpuControl={}, interfaces={}).",
                Boolean.valueOf(hasIgnoreMissing), Boolean.valueOf(hasCpuControl), Boolean.valueOf(hasInterfaces));
            return new Ae2_9x_CraftBridge(hasIgnoreMissing, hasCpuControl, hasInterfaces);
        } catch (Throwable t) {
            AeGuard.rethrowIfFatal(t);
            log.warn("[ext.ae] AE2 crafting API probe failed ({}); falling back to FallbackAeCraftBridge.", t.getMessage());
            return new FallbackAeCraftBridge();
        }
    }

    public static AeWorkbenchBridge createWorkbenchBridge(Logger log) {
        if (!Loader.isModLoaded("appliedenergistics2")) {
            return new FallbackAeWorkbenchBridge();
        }
        try {
            Class<?> itemsCls = Class.forName("appeng.api.definitions.IItems");
            itemsCls.getMethod("encodedPattern");
            Class<?> matsCls = Class.forName("appeng.api.definitions.IMaterials");
            matsCls.getMethod("blankPattern");

            boolean hasUltimatePattern = false;
            try {
                itemsCls.getMethod("encodedUltimatePattern");
                hasUltimatePattern = true;
            } catch (Throwable t) {
                AeGuard.warnOnce(log, "probe.ultimatePattern", "Optional encodedUltimatePattern API unavailable", t);
            }

            boolean hasInterfaces = false;
            try {
                Class<?> ivCls = Class.forName("appeng.api.util.IInterfaceViewable");
                ivCls.getMethod("getPatterns");
                hasInterfaces = true;
            } catch (Throwable t) {
                AeGuard.warnOnce(log, "probe.wbInterfaces", "Optional IInterfaceViewable API unavailable for workbench", t);
            }

            log.info("[ext.ae] Probed AE2 workbench/pattern bridge (ultimatePattern={}, interfaces={}).",
                Boolean.valueOf(hasUltimatePattern), Boolean.valueOf(hasInterfaces));
            return new Ae2_9x_WorkbenchBridge(hasUltimatePattern, hasInterfaces, log);
        } catch (Throwable t) {
            AeGuard.rethrowIfFatal(t);
            log.warn("[ext.ae] AE2 workbench/pattern probe failed ({}); falling back to FallbackAeWorkbenchBridge.",
                t.getMessage());
            return new FallbackAeWorkbenchBridge();
        }
    }

    public static AeTopologyBridge createTopologyBridge(Logger log) {
        if (!Loader.isModLoaded("appliedenergistics2")) {
            return new FallbackAeTopologyBridge();
        }
        try {
            Class<?> gridCls = Class.forName("appeng.api.networking.IGrid");
            gridCls.getMethod("getNodes");
            Class<?> pathCls = Class.forName("appeng.api.networking.pathing.IPathingGrid");
            pathCls.getMethod("getControllerState");
            pathCls.getMethod("isNetworkBooting");
            Class<?> nodeCls = Class.forName("appeng.api.networking.IGridNode");
            nodeCls.getMethod("meetsChannelRequirements");
            log.info("[ext.ae] Probed AE2 network topology APIs successfully.");
            return new Ae2_9x_TopologyBridge();
        } catch (Throwable t) {
            AeGuard.rethrowIfFatal(t);
            log.warn("[ext.ae] AE2 topology probe failed ({}); falling back to FallbackAeTopologyBridge.",
                t.getMessage());
            return new FallbackAeTopologyBridge();
        }
    }
}
