package com.general000.griddeck.core.spi;

import net.minecraft.block.Block;
import net.minecraft.item.Item;
import net.minecraft.item.ItemBlock;
import net.minecraft.tileentity.TileEntity;

/**
 * Safe registration handle exposed to extensions exclusively during Forge {@code FMLPreInitializationEvent}.
 * Core retains registered blocks/items even when an extension is disabled or tripped so worlds never lose blocks.
 */
public interface RegistrationContext {

    String extensionId();

    void registerBlock(Block block, String name);

    void registerBlock(Block block, Class<? extends ItemBlock> itemBlockClass, String name);

    void registerItem(Item item, String name);

    void registerTileEntity(Class<? extends TileEntity> tileClass, String id);

    /** Returns true if the owning extension is currently ENABLED or DEGRADED (false if DISABLED/TRIPPED/WAITING_DEP). */
    boolean isOwnerActive();

    /** True when compat.serverOnlyMode is enabled and Forge block/item/entity registration is suppressed. */
    default boolean isServerOnlyMode() {
        return false;
    }
}
