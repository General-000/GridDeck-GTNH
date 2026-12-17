package com.general000.griddeck.ext.rts.bridge.block;

import java.util.UUID;

import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;

import com.general000.griddeck.ext.rts.service.RtsGeometry;

/**
 * Non-ticking TileEntity backing {@link BlockRtsNode}.
 * Uses {@link #validate()}, {@link #invalidate()}, and {@link #onChunkUnload()} strictly per MC 1.7.10 semantics
 * (zero per-tick overhead). Destruction is signaled separately by {@link BlockRtsNode#breakBlock}.
 */
public class TileRtsNode extends TileEntity {

    public static final String FIXED_PREFIX = "fixed:";

    private static final String NBT_NODE_ID = "GridDeckRtsNodeId";
    private static final String NBT_CUSTOM_NAME = "GridDeckRtsCustomName";
    private static final String NBT_OWNER_PLAYER = "GridDeckRtsOwnerPlayer";
    private static final String NBT_TIER = "GridDeckRtsTier";
    private static final String NBT_CHUNK_LOADER = "GridDeckRtsChunkLoader";

    private String nodeId;
    private String customName = "";
    private String ownerPlayer = "";
    private int tier = 1;
    private boolean hasChunkLoader = false;

    @Override
    public boolean canUpdate() {
        return false;
    }

    public String getRawNodeId() {
        if (nodeId == null || nodeId.trim().isEmpty()) {
            nodeId = newShortId();
        }
        return nodeId;
    }

    /** Globally unique fixed anchor identifier prefixed with {@code fixed:}. */
    public String getAnchorId() {
        String raw = getRawNodeId();
        return raw.startsWith(FIXED_PREFIX) ? raw : (FIXED_PREFIX + raw);
    }

    /** Regenerates a fresh node ID (used when copied NBT creates a duplicate ID at another coordinate). */
    public void regenerateNodeId() {
        this.nodeId = newShortId();
        markDirty();
    }

    public String getCustomName() {
        return customName != null ? customName : "";
    }

    public String getDisplayName() {
        if (customName != null && !customName.trim().isEmpty()) {
            return customName.trim();
        }
        int dim = getDimensionId();
        return "RTS 节点 (" + xCoord + ", " + yCoord + ", " + zCoord + " | D" + dim + ")";
    }

    public void setCustomName(String name) {
        this.customName = name != null ? name.trim() : "";
        markDirty();
        syncTableIfServer();
    }

    public String getOwnerPlayer() {
        return ownerPlayer != null ? ownerPlayer : "";
    }

    public void setOwnerPlayer(String owner) {
        this.ownerPlayer = owner != null ? owner.trim() : "";
        markDirty();
        syncTableIfServer();
    }

    public int getTier() {
        return Math.max(1, Math.min(3, tier));
    }

    public int getBaseRadius() {
        return RtsGeometry.radiusForTier(getTier());
    }

    public void setTier(int newTier) {
        int clamped = Math.max(1, Math.min(3, newTier));
        this.tier = clamped;
        markDirty();
        syncVisualMetadata();
        syncTableIfServer();
    }

    public boolean hasChunkLoader() {
        return hasChunkLoader;
    }

    public void setHasChunkLoader(boolean enabled) {
        this.hasChunkLoader = enabled;
        markDirty();
        syncTableIfServer();
    }

    public int getDimensionId() {
        return (worldObj != null && worldObj.provider != null) ? worldObj.provider.dimensionId : 0;
    }

    private void syncVisualMetadata() {
        if (worldObj != null && !worldObj.isRemote) {
            int expectedMeta = Math.max(0, Math.min(2, getTier() - 1));
            if (worldObj.blockExists(xCoord, yCoord, zCoord)
                && worldObj.getBlockMetadata(xCoord, yCoord, zCoord) != expectedMeta) {
                worldObj.setBlockMetadataWithNotify(xCoord, yCoord, zCoord, expectedMeta, 2);
            }
        }
    }

    void syncTableIfServer() {
        if (worldObj != null && !worldObj.isRemote && !isInvalid()) {
            RtsNodeAnchorTable.onTileLoadedOrUpdated(this);
        }
    }

    @Override
    public void validate() {
        super.validate();
        if (worldObj != null && !worldObj.isRemote) {
            RtsNodeAnchorTable.onTileLoadedOrUpdated(this);
        }
    }

    @Override
    public void invalidate() {
        super.invalidate();
        if (worldObj != null && !worldObj.isRemote) {
            RtsNodeAnchorTable.onTileUnloaded(this);
        }
    }

    @Override
    public void onChunkUnload() {
        super.onChunkUnload();
        if (worldObj != null && !worldObj.isRemote) {
            RtsNodeAnchorTable.onTileUnloaded(this);
        }
    }

    @Override
    public void readFromNBT(NBTTagCompound nbt) {
        super.readFromNBT(nbt);
        if (nbt.hasKey(NBT_NODE_ID)) {
            String raw = nbt.getString(NBT_NODE_ID);
            if (raw != null && raw.startsWith(FIXED_PREFIX)) {
                raw = raw.substring(FIXED_PREFIX.length());
            }
            this.nodeId = (raw != null && !raw.trim().isEmpty()) ? raw.trim() : newShortId();
        }
        if (nbt.hasKey(NBT_CUSTOM_NAME)) {
            this.customName = nbt.getString(NBT_CUSTOM_NAME);
        }
        if (nbt.hasKey(NBT_OWNER_PLAYER)) {
            this.ownerPlayer = nbt.getString(NBT_OWNER_PLAYER);
        }
        if (nbt.hasKey(NBT_TIER)) {
            this.tier = Math.max(1, Math.min(3, nbt.getInteger(NBT_TIER)));
        }
        if (nbt.hasKey(NBT_CHUNK_LOADER)) {
            this.hasChunkLoader = nbt.getBoolean(NBT_CHUNK_LOADER);
        }
        if (worldObj != null && !worldObj.isRemote && !isInvalid()) {
            RtsNodeAnchorTable.onTileLoadedOrUpdated(this);
        }
    }

    @Override
    public void writeToNBT(NBTTagCompound nbt) {
        super.writeToNBT(nbt);
        nbt.setString(NBT_NODE_ID, getRawNodeId());
        if (customName != null && !customName.isEmpty()) {
            nbt.setString(NBT_CUSTOM_NAME, customName);
        }
        if (ownerPlayer != null && !ownerPlayer.isEmpty()) {
            nbt.setString(NBT_OWNER_PLAYER, ownerPlayer);
        }
        nbt.setInteger(NBT_TIER, getTier());
        nbt.setBoolean(NBT_CHUNK_LOADER, hasChunkLoader);
    }

    private static String newShortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}
