package com.general000.griddeck.ext.ae.bridge.block;

import java.util.EnumSet;
import java.util.UUID;

import net.minecraft.block.Block;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraftforge.common.util.ForgeDirection;

import appeng.api.AEApi;
import appeng.api.networking.GridFlags;
import appeng.api.networking.GridNotification;
import appeng.api.networking.IGrid;
import appeng.api.networking.IGridBlock;
import appeng.api.networking.IGridHost;
import appeng.api.networking.IGridNode;
import appeng.api.networking.security.IActionHost;
import appeng.api.networking.security.MachineSource;
import appeng.api.util.AECableType;
import appeng.api.util.AEColor;
import appeng.api.util.DimensionalCoord;

/**
 * Plug-and-play AE2 Network Hub TileEntity caged strictly inside {@code ext/ae/bridge/}.
 */
public class TileAeBridge extends TileEntity implements IGridHost, IActionHost, AeNetworkAnchor {

    private static final String NBT_BRIDGE_ID = "GridDeckBridgeId";
    private static final String NBT_CUSTOM_NAME = "GridDeckCustomName";
    private static final String NBT_OWNER_PLAYER = "GridDeckOwnerPlayer";
    private static final String NBT_AE_NODE = "GridDeckAENode";

    private static volatile Block registeredBlockRef;

    private String bridgeId;
    private String customName = "";
    private String ownerPlayer = "";
    private IGridNode gridNode;
    private NBTTagCompound pendingNodeNbt;
    private boolean registered;
    private boolean lastActiveState;
    private final MachineSource actionSource = new MachineSource(this);

    public static void setRegisteredBlockRef(Block block) {
        registeredBlockRef = block;
    }

    private final IGridBlock gridBlock = new IGridBlock() {
        @Override
        public double getIdlePowerUsage() {
            return 2.0D;
        }

        @Override
        public EnumSet<GridFlags> getFlags() {
            return EnumSet.of(GridFlags.REQUIRE_CHANNEL);
        }

        @Override
        public boolean isWorldAccessible() {
            return true;
        }

        @Override
        public DimensionalCoord getLocation() {
            return new DimensionalCoord(TileAeBridge.this);
        }

        @Override
        public AEColor getGridColor() {
            return AEColor.Transparent;
        }

        @Override
        public void onGridNotification(GridNotification notification) {}

        @Override
        public void setNetworkStatus(IGrid grid, int channelsInUse) {}

        @Override
        public EnumSet<ForgeDirection> getConnectableSides() {
            return EnumSet.allOf(ForgeDirection.class);
        }

        @Override
        public IGridHost getMachine() {
            return TileAeBridge.this;
        }

        @Override
        public void gridChanged() {}

        @Override
        public ItemStack getMachineRepresentation() {
            return registeredBlockRef != null ? new ItemStack(registeredBlockRef) : null;
        }
    };

    public String getBridgeId() {
        if (bridgeId == null || bridgeId.isEmpty()) {
            bridgeId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        }
        return bridgeId;
    }

    public String getCustomName() {
        return customName != null ? customName : "";
    }

    public String getDisplayName() {
        if (customName != null && !customName.trim().isEmpty()) {
            return customName.trim();
        }
        int dim = worldObj != null ? worldObj.provider.dimensionId : 0;
        return "AE 网络 (" + xCoord + ", " + yCoord + ", " + zCoord + " | D" + dim + ")";
    }

    public void setCustomName(String name) {
        this.customName = name != null ? name.trim() : "";
        markDirty();
    }

    @Override
    public String getOwnerPlayer() {
        return ownerPlayer != null ? ownerPlayer : "";
    }

    public void setOwnerPlayer(String owner) {
        this.ownerPlayer = owner != null ? owner.trim() : "";
        markDirty();
    }

    @Override
    public MachineSource getActionSource() {
        return actionSource;
    }

    @Override
    public World getAnchorWorld() {
        return worldObj;
    }

    @Override
    public int getDimId() {
        return worldObj != null && worldObj.provider != null ? worldObj.provider.dimensionId : 0;
    }

    @Override
    public int getPosX() {
        return xCoord;
    }

    @Override
    public int getPosY() {
        return yCoord;
    }

    @Override
    public int getPosZ() {
        return zCoord;
    }

    @Override
    public boolean isVirtual() {
        return false;
    }

    @Override
    public IGrid getActiveGrid() {
        return gridNode == null ? null : gridNode.getGrid();
    }

    @Override
    public boolean isBridgeActive() {
        return gridNode != null && gridNode.isActive();
    }

    @Override
    public void updateEntity() {
        if (worldObj == null || worldObj.isRemote) {
            return;
        }
        if (gridNode == null) {
            gridNode = AEApi.instance().createGridNode(gridBlock);
            if (gridNode != null) {
                if (pendingNodeNbt != null) {
                    gridNode.loadFromNBT(NBT_AE_NODE, pendingNodeNbt);
                    pendingNodeNbt = null;
                }
                gridNode.updateState();
            }
        }
        if (!registered) {
            BridgeAnchorRegistry.register(this);
            registered = true;
        }
        boolean active = isBridgeActive();
        if (active != lastActiveState) {
            lastActiveState = active;
            int expectedMeta = active ? 1 : 0;
            if (worldObj.getBlockMetadata(xCoord, yCoord, zCoord) != expectedMeta) {
                worldObj.setBlockMetadataWithNotify(xCoord, yCoord, zCoord, expectedMeta, 2);
            }
        }
    }

    private void teardown() {
        if (registered) {
            BridgeAnchorRegistry.unregister(this);
            registered = false;
        }
        if (gridNode != null) {
            gridNode.destroy();
            gridNode = null;
        }
    }

    @Override
    public void invalidate() {
        super.invalidate();
        teardown();
    }

    @Override
    public void onChunkUnload() {
        super.onChunkUnload();
        teardown();
    }

    @Override
    public void readFromNBT(NBTTagCompound nbt) {
        super.readFromNBT(nbt);
        if (nbt.hasKey(NBT_BRIDGE_ID)) {
            this.bridgeId = nbt.getString(NBT_BRIDGE_ID);
        }
        if (nbt.hasKey(NBT_CUSTOM_NAME)) {
            this.customName = nbt.getString(NBT_CUSTOM_NAME);
        }
        if (nbt.hasKey(NBT_OWNER_PLAYER)) {
            this.ownerPlayer = nbt.getString(NBT_OWNER_PLAYER);
        }
        if (nbt.hasKey(NBT_AE_NODE)) {
            this.pendingNodeNbt = (NBTTagCompound) nbt.copy();
        }
    }

    @Override
    public void writeToNBT(NBTTagCompound nbt) {
        super.writeToNBT(nbt);
        nbt.setString(NBT_BRIDGE_ID, getBridgeId());
        if (customName != null && !customName.isEmpty()) {
            nbt.setString(NBT_CUSTOM_NAME, customName);
        }
        if (ownerPlayer != null && !ownerPlayer.isEmpty()) {
            nbt.setString(NBT_OWNER_PLAYER, ownerPlayer);
        }
        if (gridNode != null) {
            gridNode.saveToNBT(NBT_AE_NODE, nbt);
        } else if (pendingNodeNbt != null && pendingNodeNbt.hasKey(NBT_AE_NODE)) {
            nbt.setTag(NBT_AE_NODE, pendingNodeNbt.getTag(NBT_AE_NODE).copy());
        }
    }

    @Override
    public IGridNode getGridNode(ForgeDirection dir) {
        return gridNode;
    }

    @Override
    public AECableType getCableConnectionType(ForgeDirection dir) {
        return AECableType.SMART;
    }

    @Override
    public void securityBreak() {
        if (worldObj != null && !worldObj.isRemote) {
            worldObj.func_147480_a(xCoord, yCoord, zCoord, true);
        }
    }

    @Override
    public IGridNode getActionableNode() {
        return gridNode;
    }
}
