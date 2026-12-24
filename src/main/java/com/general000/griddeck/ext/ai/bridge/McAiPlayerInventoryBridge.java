package com.general000.griddeck.ext.ai.bridge;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.management.ServerConfigurationManager;

import org.apache.logging.log4j.Logger;

import com.mojang.authlib.GameProfile;

import cpw.mods.fml.common.registry.GameRegistry;

/**
 * Live Minecraft 1.7.10 / Forge implementation of {@link AiPlayerInventoryBridge}.
 * <p>
 * Uses compiled SRG-safe Minecraft/Forge references strictly isolated under {@code ext/ai/bridge/}.
 * Never reflects obfuscated method names; never triggers chunk loading; always returns exact
 * inserted item counts so the caller can atomically refund any uninserted overflow back to AE2.
 */
public final class McAiPlayerInventoryBridge implements AiPlayerInventoryBridge {

    private final Logger log;

    public McAiPlayerInventoryBridge(Logger log) {
        this.log = log;
    }

    @Override
    public boolean isPlayerOnline(String username) {
        return findOnlinePlayer(username) != null;
    }

    @Override
    public int insertItemStackFromNbt(String username, String itemKey, int count, String nbtBase64) {
        if (count <= 0 || username == null || username.trim().isEmpty()) {
            return 0;
        }
        try {
            EntityPlayerMP player = findOnlinePlayer(username);
            if (player == null || player.inventory == null) {
                return 0;
            }
            ItemStack template = buildItemStackTemplate(itemKey, nbtBase64);
            if (template == null || template.getItem() == null) {
                return 0;
            }

            int maxStack = Math.max(1, template.getMaxStackSize());
            int remaining = count;
            int inserted = 0;

            while (remaining > 0) {
                int chunk = Math.min(remaining, maxStack);
                ItemStack toAdd = template.copy();
                toAdd.stackSize = chunk;
                player.inventory.addItemStackToInventory(toAdd);
                int leftover = Math.max(0, toAdd.stackSize);
                int addedNow = chunk - leftover;
                if (addedNow <= 0) {
                    break;
                }
                inserted += addedNow;
                remaining -= addedNow;
                if (leftover > 0) {
                    // Inventory has no more room for this item stack
                    break;
                }
            }

            if (inserted > 0) {
                player.inventory.markDirty();
                if (player.inventoryContainer != null) {
                    player.inventoryContainer.detectAndSendChanges();
                }
            }
            return inserted;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) {
                log.warn("[ext.ai] Failed inserting withdrawn item '{}' for player '{}': {}",
                    itemKey, username, t.getMessage());
            }
            return 0;
        }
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

    private EntityPlayerMP findOnlinePlayer(String username) {
        if (username == null || username.trim().isEmpty()) {
            return null;
        }
        String wanted = username.trim();
        try {
            MinecraftServer server = MinecraftServer.getServer();
            if (server == null) {
                return null;
            }
            ServerConfigurationManager cfg = server.getConfigurationManager();
            if (cfg == null || cfg.playerEntityList == null || cfg.playerEntityList.isEmpty()) {
                return null;
            }
            List<Object> snapshot = new ArrayList<Object>(cfg.playerEntityList);
            for (int i = 0; i < snapshot.size(); i++) {
                Object obj = snapshot.get(i);
                if (!(obj instanceof EntityPlayerMP)) {
                    continue;
                }
                EntityPlayerMP p = (EntityPlayerMP) obj;
                GameProfile profile = p.getGameProfile();
                String profileName = profile != null ? profile.getName() : null;
                String cmdName = p.getCommandSenderName();
                if ((profileName != null && profileName.equalsIgnoreCase(wanted))
                    || (cmdName != null && cmdName.equalsIgnoreCase(wanted))) {
                    return p;
                }
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) {
                log.debug("[ext.ai] Error locating online player '{}': {}", wanted, t.getMessage());
            }
        }
        return null;
    }

    private ItemStack buildItemStackTemplate(String itemKey, String nbtBase64) {
        // 1. Prefer exact NBT-serialized ItemStack from ae.storage.transfer.v1
        if (nbtBase64 != null && !nbtBase64.trim().isEmpty()) {
            try {
                byte[] bytes = Base64.getDecoder().decode(nbtBase64.trim());
                NBTTagCompound tag = CompressedStreamTools.readCompressed(new ByteArrayInputStream(bytes));
                if (tag != null) {
                    ItemStack exact = ItemStack.loadItemStackFromNBT(tag);
                    if (exact != null && exact.getItem() != null) {
                        exact.stackSize = 1;
                        return exact;
                    }
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                if (log != null) {
                    log.debug("[ext.ai] Failed to deserialize nbtBase64 for '{}', falling back to itemKey: {}",
                        itemKey, t.getMessage());
                }
            }
        }

        // 2. Fallback: reconstruct from GridDeck item key ("item:modid:name@meta#hash" or "modid:name@meta")
        if (itemKey == null || itemKey.trim().isEmpty()) {
            return null;
        }
        String body = itemKey.trim();
        if (body.startsWith("item:")) {
            body = body.substring("item:".length());
        }
        int hash = body.indexOf('#');
        if (hash >= 0) {
            body = body.substring(0, hash);
        }
        int meta = 0;
        int at = body.lastIndexOf('@');
        String regName = body;
        if (at > 0) {
            regName = body.substring(0, at);
            if (at + 1 < body.length()) {
                try {
                    meta = Integer.parseInt(body.substring(at + 1));
                } catch (NumberFormatException ignored) {
                    meta = 0;
                }
            }
        }

        Item item = null;
        int colon = regName.indexOf(':');
        if (colon > 0 && colon + 1 < regName.length()) {
            item = GameRegistry.findItem(regName.substring(0, colon), regName.substring(colon + 1));
        }
        if (item == null) {
            Object raw = Item.itemRegistry.getObject(regName);
            if (raw instanceof Item) {
                item = (Item) raw;
            }
        }
        if (item == null) {
            return null;
        }
        return new ItemStack(item, 1, Math.max(0, meta));
    }
}
