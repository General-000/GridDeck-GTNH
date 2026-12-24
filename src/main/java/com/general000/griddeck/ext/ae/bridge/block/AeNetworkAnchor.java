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

    World getWorldObj();

    int getDimId();

    int getPosX();

    int getPosY();

    int getPosZ();

    IGrid getActiveGrid();

    boolean isBridgeActive();

    MachineSource getActionSource();

    boolean isVirtual();
}
