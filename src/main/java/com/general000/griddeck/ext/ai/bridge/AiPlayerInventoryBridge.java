package com.general000.griddeck.ext.ai.bridge;

/**
 * Pure-Java boundary isolating Minecraft {@code EntityPlayerMP} / {@code ItemStack} inventory
 * insertion for confirmation-gated {@code ae_withdraw} operations.
 */
public interface AiPlayerInventoryBridge {

    /**
     * Checks whether the specified player is currently online on the Minecraft server.
     * Callers should invoke this on the server main thread when running against a live server.
     */
    boolean isPlayerOnline(String username);

    /**
     * Inserts up to {@code count} items into the online player's inventory in {@code maxStackSize}
     * chunks on the server main thread, syncing {@code inventoryContainer} immediately.
     *
     * @param username player username (case-insensitive)
     * @param itemKey canonical GridDeck item key (e.g. {@code item:minecraft:iron_ingot@0} or {@code minecraft:iron_ingot})
     * @param count requested item count (&gt; 0)
     * @param nbtBase64 optional GZIP-compressed Base64 ItemStack NBT from {@code ae.storage.transfer.v1}
     * @return exact number of items inserted ({@code 0..count}); caller MUST refund {@code extracted - inserted} back to AE
     */
    int insertItemStackFromNbt(String username, String itemKey, int count, String nbtBase64);

    /**
     * Returns {@code true} only when backed by a live running {@code MinecraftServer}.
     */
    boolean isLiveMinecraft();
}
