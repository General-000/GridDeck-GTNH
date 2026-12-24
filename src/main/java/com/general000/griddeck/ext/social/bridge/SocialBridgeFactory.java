package com.general000.griddeck.ext.social.bridge;

import java.lang.reflect.Constructor;

import org.apache.logging.log4j.Logger;

/**
 * Pure-Java reflective bridge factory that probes for a live Minecraft/Forge server
 * without eagerly linking Minecraft or Forge classes in headless JUnit tests.
 */
public final class SocialBridgeFactory {

    private SocialBridgeFactory() {}

    public static SocialChatBridge createBridge(Logger log) {
        try {
            Class.forName("net.minecraftforge.common.MinecraftForge");
            Class.forName("cpw.mods.fml.common.FMLCommonHandler");
            Class<?> bridgeCls = Class.forName(
                "com.general000.griddeck.ext.social.bridge.McSocialChatBridge");
            Constructor<?> ctor = bridgeCls.getConstructor(Logger.class);
            SocialChatBridge candidate = (SocialChatBridge) ctor.newInstance(log);
            if (!candidate.isLiveMinecraft()) {
                if (log != null) {
                    log.debug("[ext.social] No running MinecraftServer detected; using FallbackSocialChatBridge");
                }
                return new FallbackSocialChatBridge();
            }
            if (log != null) {
                log.info("[ext.social] Live McSocialChatBridge initialized (Forge ServerChatEvent + FML player events).");
            }
            return candidate;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) {
                log.info("[ext.social] Falling back to FallbackSocialChatBridge ({})", t.getMessage());
            }
            return new FallbackSocialChatBridge();
        }
    }
}
