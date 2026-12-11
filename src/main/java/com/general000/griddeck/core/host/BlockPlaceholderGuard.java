package com.general000.griddeck.core.host;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;

import net.minecraft.block.Block;
import net.minecraft.item.Item;
import net.minecraft.item.ItemBlock;
import net.minecraft.tileentity.TileEntity;

import com.general000.griddeck.core.spi.RegistrationContext;

import cpw.mods.fml.common.registry.GameRegistry;

/**
 * Forge preInit registration wrapper ensuring blocks/items/TileEntities remain registered even if their
 * owning extension is disabled or tripped, protecting world saves from missing-block corruption.
 */
public final class BlockPlaceholderGuard implements RegistrationContext {

    private final String extId;
    private final BooleanSupplier ownerActiveCheck;
    private final List<String> registeredBlocks = new ArrayList<String>();
    private final List<String> registeredItems = new ArrayList<String>();
    private boolean sealed = false;

    public BlockPlaceholderGuard(String extId, BooleanSupplier ownerActiveCheck) {
        this.extId = extId;
        this.ownerActiveCheck = ownerActiveCheck;
    }

    public void seal() {
        this.sealed = true;
    }

    @Override
    public String extensionId() {
        return extId;
    }

    @Override
    public void registerBlock(Block block, String name) {
        ensurePreInit();
        GameRegistry.registerBlock(block, name);
        registeredBlocks.add(name);
    }

    @Override
    public void registerBlock(Block block, Class<? extends ItemBlock> itemBlockClass, String name) {
        ensurePreInit();
        GameRegistry.registerBlock(block, itemBlockClass, name);
        registeredBlocks.add(name);
    }

    @Override
    public void registerItem(Item item, String name) {
        ensurePreInit();
        GameRegistry.registerItem(item, name);
        registeredItems.add(name);
    }

    @Override
    public void registerTileEntity(Class<? extends TileEntity> tileClass, String id) {
        ensurePreInit();
        GameRegistry.registerTileEntity(tileClass, id);
    }

    @Override
    public boolean isOwnerActive() {
        return ownerActiveCheck.getAsBoolean();
    }

    public List<String> getRegisteredBlocks() {
        return Collections.unmodifiableList(registeredBlocks);
    }

    public List<String> getRegisteredItems() {
        return Collections.unmodifiableList(registeredItems);
    }

    private void ensurePreInit() {
        if (sealed) {
            throw new IllegalStateException(
                "Extension '" + extId + "' attempted Forge block/item registration outside FMLPreInitializationEvent");
        }
    }
}
