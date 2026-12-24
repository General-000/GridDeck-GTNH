package com.general000.griddeck.ext.social.bridge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.management.ServerConfigurationManager;
import net.minecraft.util.ChatComponentText;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.ServerChatEvent;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.ext.social.model.OnlinePlayerInfo;
import com.mojang.authlib.GameProfile;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.eventhandler.EventPriority;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.PlayerEvent;

/**
 * Live Forge 1.7.10 / vanilla GTNH 2.9.0 implementation of {@link SocialChatBridge}.
 * <ul>
 *   <li>Listens to {@link ServerChatEvent} on {@code MinecraftForge.EVENT_BUS}.</li>
 *   <li>Listens to {@link PlayerEvent.PlayerLoggedInEvent} and {@link PlayerEvent.PlayerLoggedOutEvent}
 *       on {@code FMLCommonHandler.instance().bus()}.</li>
 *   <li>Safely unregisters both event listeners in {@link #stop()} with zero leak.</li>
 *   <li>Broadcasts messages via vanilla {@link ChatComponentText} and enumerates {@link EntityPlayerMP}.</li>
 * </ul>
 */
public final class McSocialChatBridge implements SocialChatBridge {

    private final Logger log;
    private final ForgeChatListener forgeListener;
    private final FmlPlayerListener fmlListener;
    private volatile ChatListener listener;
    private volatile boolean registered = false;

    public McSocialChatBridge(Logger log) {
        this.log = log;
        this.forgeListener = new ForgeChatListener(this);
        this.fmlListener = new FmlPlayerListener(this);
    }

    @Override
    public synchronized void start(ChatListener listener) {
        this.listener = listener;
        if (!registered) {
            try {
                MinecraftForge.EVENT_BUS.register(forgeListener);
                FMLCommonHandler.instance().bus().register(fmlListener);
                registered = true;
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                safeUnregister();
                if (log != null) {
                    log.warn("[ext.social] Failed to register Forge/FML chat event listeners: {}", t.getMessage());
                }
            }
        }
    }

    @Override
    public synchronized void stop() {
        this.listener = null;
        if (registered) {
            safeUnregister();
            registered = false;
        }
    }

    private void safeUnregister() {
        try {
            MinecraftForge.EVENT_BUS.unregister(forgeListener);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) log.debug("[ext.social] Forge EVENT_BUS unregister warning: {}", t.getMessage());
        }
        try {
            FMLCommonHandler.instance().bus().unregister(fmlListener);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) log.debug("[ext.social] FML bus unregister warning: {}", t.getMessage());
        }
    }

    @Override
    public void broadcastToGame(String formattedText) {
        if (formattedText == null || formattedText.isEmpty()) {
            return;
        }
        try {
            MinecraftServer server = MinecraftServer.getServer();
            if (server == null || server.getConfigurationManager() == null) {
                return;
            }
            String colored = applyVanillaFormatting(formattedText);
            server.getConfigurationManager().sendChatMsg(new ChatComponentText(colored));
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) {
                log.warn("[ext.social] Failed to broadcast chat message to game: {}", t.getMessage());
            }
        }
    }

    @Override
    public List<OnlinePlayerInfo> listOnlinePlayers() {
        try {
            MinecraftServer server = MinecraftServer.getServer();
            if (server == null || server.getConfigurationManager() == null) {
                return Collections.emptyList();
            }
            ServerConfigurationManager cfg = server.getConfigurationManager();
            List<?> rawList = cfg.playerEntityList;
            if (rawList == null || rawList.isEmpty()) {
                return Collections.emptyList();
            }
            List<Object> snapshot = new ArrayList<Object>(rawList);
            List<OnlinePlayerInfo> out = new ArrayList<OnlinePlayerInfo>(snapshot.size());
            for (int i = 0; i < snapshot.size(); i++) {
                Object obj = snapshot.get(i);
                if (!(obj instanceof EntityPlayerMP)) {
                    continue;
                }
                EntityPlayerMP p = (EntityPlayerMP) obj;
                GameProfile profile = p.getGameProfile();
                String name = (profile != null && profile.getName() != null)
                    ? profile.getName()
                    : p.getCommandSenderName();
                UUID uid = (profile != null && profile.getId() != null) ? profile.getId() : p.getUniqueID();
                String uuid = uid != null ? uid.toString() : "";
                boolean op = isPlayerOp(server, cfg, p, profile);
                String gameMode = "survival";
                if (p.theItemInWorldManager != null && p.theItemInWorldManager.getGameType() != null) {
                    String gm = p.theItemInWorldManager.getGameType().getName();
                    if (gm != null && !gm.isEmpty()) {
                        gameMode = gm;
                    }
                }
                int x = (int) Math.floor(p.posX);
                int y = (int) Math.floor(p.posY);
                int z = (int) Math.floor(p.posZ);
                out.add(new OnlinePlayerInfo(name, uuid, p.dimension, p.ping, op, gameMode, x, y, z, true));
            }
            Collections.sort(out, new Comparator<OnlinePlayerInfo>() {
                @Override
                public int compare(OnlinePlayerInfo a, OnlinePlayerInfo b) {
                    return a.name.compareToIgnoreCase(b.name);
                }
            });
            return out;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) {
                log.debug("[ext.social] Failed to enumerate online players: {}", t.getMessage());
            }
            return Collections.emptyList();
        }
    }

    @Override
    public int getMaxPlayers() {
        try {
            MinecraftServer server = MinecraftServer.getServer();
            if (server != null && server.getConfigurationManager() != null) {
                return Math.max(1, server.getConfigurationManager().getMaxPlayers());
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) log.debug("[ext.social] getMaxPlayers fallback: {}", t.getMessage());
        }
        return 20;
    }

    @Override
    public boolean isLiveMinecraft() {
        try {
            return MinecraftServer.getServer() != null;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return false;
        }
    }

    void handleServerChat(ServerChatEvent event) {
        if (event == null || event.isCanceled()) {
            return;
        }
        ChatListener l = this.listener;
        if (l == null) {
            return;
        }
        try {
            String sender = event.username;
            if ((sender == null || sender.trim().isEmpty()) && event.player != null) {
                sender = event.player.getCommandSenderName();
            }
            if (sender == null || sender.trim().isEmpty()) {
                sender = "Unknown";
            }
            boolean op = false;
            if (event.player != null) {
                MinecraftServer server = MinecraftServer.getServer();
                ServerConfigurationManager cfg = server != null ? server.getConfigurationManager() : null;
                op = isPlayerOp(server, cfg, event.player, event.player.getGameProfile());
            }
            l.onGameChat(sender, event.message != null ? event.message : "", op);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) {
                log.debug("[ext.social] Error forwarding ServerChatEvent: {}", t.getMessage());
            }
        }
    }

    void handlePlayerJoin(EntityPlayer player) {
        ChatListener l = this.listener;
        if (l == null || player == null) {
            return;
        }
        try {
            String name = player.getCommandSenderName();
            if (name != null && !name.trim().isEmpty()) {
                l.onPlayerJoin(name);
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) {
                log.debug("[ext.social] Error forwarding PlayerLoggedInEvent: {}", t.getMessage());
            }
        }
    }

    void handlePlayerLeave(EntityPlayer player) {
        ChatListener l = this.listener;
        if (l == null || player == null) {
            return;
        }
        try {
            String name = player.getCommandSenderName();
            if (name != null && !name.trim().isEmpty()) {
                l.onPlayerLeave(name);
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) {
                log.debug("[ext.social] Error forwarding PlayerLoggedOutEvent: {}", t.getMessage());
            }
        }
    }

    private static boolean isPlayerOp(MinecraftServer server, ServerConfigurationManager cfg,
        EntityPlayer player, GameProfile profile) {
        try {
            if (cfg != null && profile != null && cfg.func_152596_g(profile)) {
                return true;
            }
            if (server != null && !server.isDedicatedServer() && server.getServerOwner() != null
                && player != null && server.getServerOwner().equalsIgnoreCase(player.getCommandSenderName())) {
                return true;
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        return false;
    }

    private static String applyVanillaFormatting(String text) {
        if (text.startsWith("[Web] ")) {
            return "\u00A7b[Web]\u00A7r " + text.substring(6);
        }
        if (text.startsWith("[Alert] ") || text.startsWith("[告警] ")) {
            int sep = text.indexOf(' ');
            return "\u00A7c" + text.substring(0, sep) + "\u00A7r" + text.substring(sep);
        }
        if (text.startsWith("[GridDeck] ") || text.startsWith("[System] ")) {
            int sep = text.indexOf(' ');
            return "\u00A7e" + text.substring(0, sep) + "\u00A7r" + text.substring(sep);
        }
        return text;
    }

    /** Public listener registered strictly on {@code MinecraftForge.EVENT_BUS}. */
    public static final class ForgeChatListener {

        private final McSocialChatBridge owner;

        public ForgeChatListener(McSocialChatBridge owner) {
            this.owner = owner;
        }

        @SubscribeEvent(priority = EventPriority.LOWEST)
        public void onServerChat(ServerChatEvent event) {
            owner.handleServerChat(event);
        }
    }

    /** Public listener registered strictly on {@code FMLCommonHandler.instance().bus()}. */
    public static final class FmlPlayerListener {

        private final McSocialChatBridge owner;

        public FmlPlayerListener(McSocialChatBridge owner) {
            this.owner = owner;
        }

        @SubscribeEvent
        public void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
            if (event != null) {
                owner.handlePlayerJoin(event.player);
            }
        }

        @SubscribeEvent
        public void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
            if (event != null) {
                owner.handlePlayerLeave(event.player);
            }
        }
    }
}
