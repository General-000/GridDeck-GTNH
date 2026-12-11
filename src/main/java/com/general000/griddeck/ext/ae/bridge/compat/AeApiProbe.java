package com.general000.griddeck.ext.ae.bridge.compat;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.ext.ae.bridge.AeBridge;
import com.general000.griddeck.ext.ae.bridge.impl.Ae2_9x_Bridge;

import cpw.mods.fml.common.Loader;

/**
 * Runtime API probe verifying GTNH 2.9.x / 2.10 modern IAEStack methods before activating {@link Ae2_9x_Bridge}.
 * Falls back cleanly to {@link FallbackAeBridge} if AE2 is missing or incompatible.
 */
public final class AeApiProbe {

    private AeApiProbe() {}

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
            log.warn("[ext.ae] AE2 API probe failed ({}); falling back to FallbackAeBridge.", t.getMessage());
            return new FallbackAeBridge();
        }
    }
}
