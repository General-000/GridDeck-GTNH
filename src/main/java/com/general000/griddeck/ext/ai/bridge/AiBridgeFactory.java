package com.general000.griddeck.ext.ai.bridge;

import java.lang.reflect.Constructor;

import org.apache.logging.log4j.Logger;

/**
 * Pure-Java reflective bridge factory that probes for a live Minecraft/Forge server
 * without eagerly linking Minecraft classes in headless JUnit tests.
 */
public final class AiBridgeFactory {

    private AiBridgeFactory() {}

    public static AiPlayerInventoryBridge createPlayerInventoryBridge(Logger log) {
        try {
            Class.forName("net.minecraft.server.MinecraftServer");
            Class.forName("cpw.mods.fml.common.registry.GameRegistry");
            Class<?> bridgeCls = Class.forName(
                "com.general000.griddeck.ext.ai.bridge.McAiPlayerInventoryBridge");
            Constructor<?> ctor = bridgeCls.getConstructor(Logger.class);
            AiPlayerInventoryBridge candidate = (AiPlayerInventoryBridge) ctor.newInstance(log);
            if (!candidate.isLiveMinecraft()) {
                if (log != null) {
                    log.debug("[ext.ai] No running MinecraftServer detected; using FallbackAiPlayerInventoryBridge");
                }
                return new FallbackAiPlayerInventoryBridge();
            }
            if (log != null) {
                log.info("[ext.ai] Live McAiPlayerInventoryBridge initialized.");
            }
            return candidate;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) {
                log.info("[ext.ai] Falling back to FallbackAiPlayerInventoryBridge ({})", t.getMessage());
            }
            return new FallbackAiPlayerInventoryBridge();
        }
    }
}
