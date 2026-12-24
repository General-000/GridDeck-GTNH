package com.general000.griddeck.ext.ae.bridge.block;

import net.minecraft.world.World;

import appeng.api.networking.IGrid;
import appeng.api.networking.security.MachineSource;

/**
 * Unified abstraction over both physical {@link TileAeBridge} blocks (dual-side mode) and
 * anchorless world-discovered {@link ServerOnlyAeAnchor} hubs ({@code compat.serverOnlyMode = true}).
 * Caged strictly inside {@code ext/ae/bridge/}.
 */
public interface AeNetworkAnchor {

    String getBridgeId();

    String getDisplayName();

    void setCustomName(String name);

    default String getOwnerPlayer() {
        return "";
    }

    /**
     * Returns the Minecraft {@link World} hosting this anchor.
     * Named distinctly from {@code TileEntity#getWorldObj()} so Forge 1.7.10 SRG reobfuscation
     * ({@code func_145831_w}) never leaves {@link TileAeBridge} with an unimplemented interface method.
     */
    World getAnchorWorld();

    int getDimId();

    int getPosX();

    int getPosY();

    int getPosZ();

    IGrid getActiveGrid();

    boolean isBridgeActive();

    MachineSource getActionSource();

    boolean isVirtual();
}
