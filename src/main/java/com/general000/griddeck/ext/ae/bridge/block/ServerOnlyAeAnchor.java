package com.general000.griddeck.ext.ae.bridge.block;

import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraftforge.common.util.ForgeDirection;

import appeng.api.networking.IGrid;
import appeng.api.networking.IGridHost;
import appeng.api.networking.IGridNode;
import appeng.api.networking.security.IActionHost;
import appeng.api.networking.security.MachineSource;
import appeng.api.util.AECableType;

/**
 * Anchorless AE2 network handle discovered from live AE2 grids ({@code TickHandler.INSTANCE.getGridList()}
 * or loaded chunk {@code chunkTileEntityMap}) when {@code compat.serverOnlyMode = true}.
 * Registers zero custom blocks/items/TileEntities and uses a standard AE2 {@link MachineSource}.
 */
public final class ServerOnlyAeAnchor implements AeNetworkAnchor {

    private final String bridgeId;
    private final IGridNode directNode;
    private final TileEntity hostTile;
    private final IGridHost gridHost;
    private final ForgeDirection nodeSide;
    private final World fallbackWorld;
    private final int dim;
    private final int x;
    private final int y;
    private final int z;
    private final String hostLabel;
    private final MachineSource actionSource;

    public ServerOnlyAeAnchor(
        String bridgeId,
        IGridNode directNode,
        TileEntity hostTile,
        IGridHost gridHost,
        ForgeDirection nodeSide,
        World world,
        int dim,
        int x,
        int y,
        int z,
        String hostLabel) {
        this.bridgeId = bridgeId;
        this.directNode = directNode;
        this.hostTile = hostTile;
        this.gridHost = gridHost;
        this.nodeSide = nodeSide != null ? nodeSide : ForgeDirection.UNKNOWN;
        this.fallbackWorld = world;
        this.dim = dim;
        this.x = x;
        this.y = y;
        this.z = z;
        this.hostLabel = (hostLabel != null && !hostLabel.trim().isEmpty()) ? hostLabel.trim() : "ME 网络";

        final IActionHost actionHost = (gridHost instanceof IActionHost)
            ? (IActionHost) gridHost
            : new IActionHost() {
                @Override
                public IGridNode getActionableNode() {
                    return resolveGridNode();
                }

                @Override
                public IGridNode getGridNode(ForgeDirection dir) {
                    return gridHost != null ? gridHost.getGridNode(dir) : resolveGridNode();
                }

                @Override
                public AECableType getCableConnectionType(ForgeDirection dir) {
                    return gridHost != null ? gridHost.getCableConnectionType(dir) : AECableType.NONE;
                }

                @Override
                public void securityBreak() {
                    if (gridHost != null) {
                        gridHost.securityBreak();
                    }
                }
            };
        this.actionSource = new MachineSource(actionHost);
    }

    private IGridNode resolveGridNode() {
        if (hostTile != null) {
            if (hostTile.isInvalid() || hostTile.getWorldObj() == null) {
                return null;
            }
            if (gridHost != null) {
                try {
                    IGridNode node = gridHost.getGridNode(nodeSide);
                    if (node != null) return node;
                    if (nodeSide != ForgeDirection.UNKNOWN) {
                        node = gridHost.getGridNode(ForgeDirection.UNKNOWN);
                        if (node != null) return node;
                    }
                    for (ForgeDirection dir : ForgeDirection.VALID_DIRECTIONS) {
                        node = gridHost.getGridNode(dir);
                        if (node != null) return node;
                    }
                } catch (Throwable ignored) {}
            }
        }
        if (directNode != null) {
            try {
                if (directNode.getGrid() != null) {
                    return directNode;
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    @Override
    public String getBridgeId() {
        return bridgeId;
    }

    @Override
    public String getDisplayName() {
        String custom = BridgeAnchorRegistry.getVirtualCustomName(bridgeId);
        if (custom != null && !custom.trim().isEmpty()) {
            return custom.trim();
        }
        return hostLabel + " (" + x + ", " + y + ", " + z + " | D" + dim + ")";
    }

    @Override
    public void setCustomName(String name) {
        BridgeAnchorRegistry.setVirtualCustomName(bridgeId, name);
    }

    @Override
    public World getWorldObj() {
        if (hostTile != null && !hostTile.isInvalid() && hostTile.getWorldObj() != null) {
            return hostTile.getWorldObj();
        }
        IGridNode node = resolveGridNode();
        if (node != null) {
            try {
                World w = node.getWorld();
                if (w != null) return w;
            } catch (Throwable ignored) {}
        }
        return fallbackWorld;
    }

    @Override
    public int getDimId() {
        return dim;
    }

    @Override
    public int getPosX() {
        return x;
    }

    @Override
    public int getPosY() {
        return y;
    }

    @Override
    public int getPosZ() {
        return z;
    }

    @Override
    public IGrid getActiveGrid() {
        IGridNode node = resolveGridNode();
        return node != null ? node.getGrid() : null;
    }

    @Override
    public boolean isBridgeActive() {
        IGridNode node = resolveGridNode();
        return node != null && node.isActive() && node.getGrid() != null;
    }

    @Override
    public MachineSource getActionSource() {
        return actionSource;
    }

    @Override
    public boolean isVirtual() {
        return true;
    }
}
