package com.general000.griddeck.ext.social.bridge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;

import com.general000.griddeck.ext.social.model.OnlinePlayerInfo;

/**
 * Pure-Java in-memory fallback {@link SocialChatBridge} used in headless unit tests
 * and non-Minecraft runtimes. Zero Minecraft/Forge imports.
 */
public final class FallbackSocialChatBridge implements SocialChatBridge {

    private final List<OnlinePlayerInfo> onlinePlayers = new ArrayList<OnlinePlayerInfo>();
    private final List<String> broadcastedMessages = new ArrayList<String>();
    private volatile ChatListener listener;
    private volatile boolean started = false;
    private volatile int maxPlayers = 20;

    @Override
    public synchronized void start(ChatListener listener) {
        this.listener = listener;
        this.started = true;
    }

    @Override
    public synchronized void stop() {
        this.started = false;
        this.listener = null;
    }

    @Override
    public synchronized void broadcastToGame(String formattedText) {
        if (formattedText != null && !formattedText.isEmpty()) {
            broadcastedMessages.add(formattedText);
        }
    }

    @Override
    public synchronized List<OnlinePlayerInfo> listOnlinePlayers() {
        List<OnlinePlayerInfo> out = new ArrayList<OnlinePlayerInfo>(onlinePlayers.size());
        for (int i = 0; i < onlinePlayers.size(); i++) {
            out.add(onlinePlayers.get(i).copy());
        }
        Collections.sort(out, new Comparator<OnlinePlayerInfo>() {
            @Override
            public int compare(OnlinePlayerInfo a, OnlinePlayerInfo b) {
                return a.name.compareToIgnoreCase(b.name);
            }
        });
        return out;
    }

    @Override
    public int getMaxPlayers() {
        return maxPlayers;
    }

    @Override
    public boolean isLiveMinecraft() {
        return false;
    }

    // ---- Test / Simulation Helpers ----

    public boolean isStarted() {
        return started;
    }

    public void setMaxPlayers(int maxPlayers) {
        this.maxPlayers = Math.max(1, maxPlayers);
    }

    public synchronized void addOnlinePlayer(OnlinePlayerInfo player) {
        if (player == null || player.name == null || player.name.trim().isEmpty()) {
            return;
        }
        removePlayerLocked(player.name);
        onlinePlayers.add(player.copy());
    }

    public synchronized void removeOnlinePlayer(String playerName) {
        removePlayerLocked(playerName);
    }

    public synchronized void clearOnlinePlayers() {
        onlinePlayers.clear();
    }

    public synchronized List<String> getBroadcastedMessages() {
        return new ArrayList<String>(broadcastedMessages);
    }

    public synchronized void clearBroadcastedMessages() {
        broadcastedMessages.clear();
    }

    public void simulateGameChat(String sender, String text, boolean op) {
        ChatListener l = this.listener;
        if (started && l != null) {
            l.onGameChat(sender, text, op);
        }
    }

    public void simulatePlayerJoin(OnlinePlayerInfo player) {
        if (player == null) {
            return;
        }
        addOnlinePlayer(player);
        ChatListener l = this.listener;
        if (started && l != null) {
            l.onPlayerJoin(player.name);
        }
    }

    public void simulatePlayerLeave(String playerName) {
        removeOnlinePlayer(playerName);
        ChatListener l = this.listener;
        if (started && l != null) {
            l.onPlayerLeave(playerName);
        }
    }

    private void removePlayerLocked(String playerName) {
        if (playerName == null) {
            return;
        }
        Iterator<OnlinePlayerInfo> it = onlinePlayers.iterator();
        while (it.hasNext()) {
            OnlinePlayerInfo p = it.next();
            if (p.name != null && p.name.equalsIgnoreCase(playerName)) {
                it.remove();
            }
        }
    }
}
