package com.general000.griddeck.ext.social.bridge;

import java.util.List;

import com.general000.griddeck.ext.social.model.OnlinePlayerInfo;

/**
 * Abstraction bridging {@code ext.social} to Minecraft server chat events, chat broadcasts,
 * and online player enumeration.
 */
public interface SocialChatBridge {

    /**
     * Listener invoked by the bridge whenever in-game chat or player join/leave events occur.
     */
    interface ChatListener {

        void onGameChat(String sender, String text, boolean op);

        void onPlayerJoin(String playerName);

        void onPlayerLeave(String playerName);
    }

    /** Registers event listeners and begins forwarding in-game chat and player lifecycle events. */
    void start(ChatListener listener);

    /** Safely unregisters all event listeners and detaches the callback (zero leak on disable). */
    void stop();

    /**
     * Broadcasts a formatted text line to all online in-game players.
     * Callers MUST execute this on the Minecraft server main thread when {@link #isLiveMinecraft()} is true.
     */
    void broadcastToGame(String formattedText);

    /**
     * Enumerates currently online players.
     * Callers MUST execute this on the Minecraft server main thread when {@link #isLiveMinecraft()} is true.
     */
    List<OnlinePlayerInfo> listOnlinePlayers();

    /** Returns the configured maximum player slot count on the server. */
    int getMaxPlayers();

    /** Returns {@code true} when attached to a live Minecraft server instance. */
    boolean isLiveMinecraft();
}
