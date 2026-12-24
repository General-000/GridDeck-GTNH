package com.general000.griddeck.core.host;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;

import net.minecraft.block.Block;
import net.minecraft.item.Item;
import net.minecraft.item.ItemBlock;
import net.minecraft.tileentity.TileEntity;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.spi.RegistrationContext;

import cpw.mods.fml.common.registry.GameRegistry;

/**
 * Forge preInit registration wrapper ensuring blocks/items/TileEntities remain registered even if their
 * owning extension is disabled or tripped, protecting world saves from missing-block corruption.
 * When {@code compat.serverOnlyMode} is enabled, Forge registrations are safely skipped so vanilla clients
 * without GridDeck can join without missing-block errors.
 */
public final class BlockPlaceholderGuard implements RegistrationContext {

    private static volatile boolean globalServerOnlyMode = false;

    private final String extId;
    private final BooleanSupplier ownerActiveCheck;
    private final Logger log;
    private final List<String> registeredBlocks = new ArrayList<String>();
    private final List<String> registeredItems = new ArrayList<String>();
    private boolean sealed = false;
    private boolean serverOnlyMode;
    private boolean loggedServerOnlySkip = false;

    public BlockPlaceholderGuard(String extId, BooleanSupplier ownerActiveCheck) {
        this(extId, ownerActiveCheck, LogManager.getLogger("GridDeck:Guard"));
    }

    public BlockPlaceholderGuard(String extId, BooleanSupplier ownerActiveCheck, Logger log) {
        this.extId = extId;
        this.ownerActiveCheck = ownerActiveCheck;
        this.log = log;
        this.serverOnlyMode = globalServerOnlyMode;
    }

    public static void setGlobalServerOnlyMode(boolean enabled) {
        globalServerOnlyMode = enabled;
    }

    public static boolean isGlobalServerOnlyMode() {
        return globalServerOnlyMode;
    }

    public void setServerOnlyMode(boolean enabled) {
        this.serverOnlyMode = enabled;
    }

    @Override
    public boolean isServerOnlyMode() {
        return serverOnlyMode;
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
        if (serverOnlyMode) {
            logServerOnlySkipOnce("block:" + name);
            return;
        }
        GameRegistry.registerBlock(block, name);
        registeredBlocks.add(name);
    }

    @Override
    public void registerBlock(Block block, Class<? extends ItemBlock> itemBlockClass, String name) {
        ensurePreInit();
        if (serverOnlyMode) {
            logServerOnlySkipOnce("block:" + name);
            return;
        }
        GameRegistry.registerBlock(block, itemBlockClass, name);
        registeredBlocks.add(name);
    }

    @Override
    public void registerItem(Item item, String name) {
        ensurePreInit();
        if (serverOnlyMode) {
            logServerOnlySkipOnce("item:" + name);
            return;
        }
        GameRegistry.registerItem(item, name);
        registeredItems.add(name);
    }

    @Override
    public void registerTileEntity(Class<? extends TileEntity> tileClass, String id) {
        ensurePreInit();
        if (serverOnlyMode) {
            logServerOnlySkipOnce("tile:" + id);
            return;
        }
        GameRegistry.registerTileEntity(tileClass, id);
    }

    private void logServerOnlySkipOnce(String sample) {
        if (!loggedServerOnlySkip) {
            loggedServerOnlySkip = true;
            if (log != null) {
                log.info(
                    "[GridDeck] compat.serverOnlyMode=true: skipping Forge registration for extension '{}' (first skipped: {})",
                    extId, sample);
            }
        }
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
