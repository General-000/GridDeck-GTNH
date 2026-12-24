package com.general000.griddeck.ext.vehicle.bridge;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.DamageSource;
import net.minecraft.world.World;

import com.general000.griddeck.ext.vehicle.model.DroneInfo;
import com.general000.griddeck.ext.vehicle.model.DroneMode;
import com.general000.griddeck.ext.vehicle.model.DroneWaypoint;

/**
 * Shared server/client base class for GridDeck vehicles ({@link EntityScoutDrone} and {@link EntityGroundRover}).
 * <p>
 * Centralizes:
 * <ul>
 *   <li>Anti-dupe sneak-recall in {@link #interactFirst} (marks {@code permanentlyRecalled=true; setDead();
 *       DroneSaveIndex.unregisterLive(this, true)} strictly BEFORE creating/giving the {@link ItemStack}).</li>
 *   <li>Tombstone self-destruct in {@link #onUpdate()} preventing unloaded recalled vehicles from resurrecting.</li>
 *   <li>World-time-based {@link #isAliveAndLoaded()} + periodic re-registration immune to singleplayer ESC pauses.</li>
 *   <li>DataWatcher synchronization, NBT serialization, waypoint &amp; command mutators, and immutable DTO publishing.</li>
 * </ul>
 */
public abstract class AbstractGridDeckVehicle extends Entity implements GridDeckVehicleEntity {

    public static final int DW_MODE = 16;
    public static final int DW_ENERGY_PCT = 17;
    public static final int DW_TIER = 18;
    public static final int DW_NAME = 19;

    protected String droneId = "";
    protected String droneName = "";
    protected String ownerName = "";
    protected int tier = 1;
    protected int energy;
    protected int maxEnergy;
    protected int homeDim = 0;
    protected double homeX;
    protected double homeY = 65.0D;
    protected double homeZ;
    protected double targetX;
    protected double targetY = 65.0D;
    protected double targetZ;
    protected DroneMode mode = DroneMode.IDLE_HOVER;
    protected String statusNote = "";
    protected boolean charging = false;
    protected final List<DroneWaypoint> waypoints = new ArrayList<DroneWaypoint>();
    protected int waypointIndex = 0;
    protected int tickCounter = 0;
    protected boolean permanentlyRecalled = false;
    protected long lastWorldTotalTime = -1L;

    protected AbstractGridDeckVehicle(World world) {
        super(world);
        this.noClip = false;
        this.isImmuneToFire = true;
        this.ignoreFrustumCheck = true;
        this.droneName = defaultNameForTier(1);
        this.maxEnergy = maxEnergyForTier(1);
        this.energy = this.maxEnergy;
        this.statusNote = defaultIdleNote();
    }

    protected abstract String idPrefix();

    protected abstract String defaultNameForTier(int tierVal);

    protected abstract String defaultIdleNote();

    protected abstract String recallDeniedLabel();

    protected abstract String recallSuccessLabel();

    protected abstract String statusChatFormat();

    protected abstract int maxEnergyForTier(int tierVal);

    protected abstract int maxPatrolWaypoints();

    protected abstract int snapshotSyncIntervalTicks();

    protected abstract double clampSafeY(double y);

    protected abstract void tickClientAnimation();

    protected abstract void tickPowerAndCharging();

    protected abstract void tickVehicleMotion();

    public abstract int getBaseRadius();

    protected abstract double getNominalSpeed();

    protected boolean allowDirectDrivePersist() {
        return false;
    }

    public void initializeNew(String id, String name, String owner, int tierVal, int initialEnergy,
        int dim, double hx, double hy, double hz) {
        this.droneId = (id != null && !id.isEmpty()) ? id : DroneSaveIndex.newDroneId(idPrefix());
        this.tier = tierVal >= 2 ? 2 : 1;
        this.maxEnergy = maxEnergyForTier(this.tier);
        this.energy = initialEnergy >= 0 ? Math.min(this.maxEnergy, initialEnergy) : this.maxEnergy;
        this.droneName = (name != null && !name.trim().isEmpty())
            ? truncateName(name.trim())
            : defaultNameForTier(this.tier);
        this.ownerName = owner != null ? owner.trim() : "";
        this.homeDim = dim;
        this.homeX = hx;
        this.homeY = clampSafeY(hy);
        this.homeZ = hz;
        this.targetX = hx;
        this.targetY = clampSafeY(hy);
        this.targetZ = hz;
        this.mode = DroneMode.IDLE_HOVER;
        this.statusNote = defaultIdleNote();
        if (this.worldObj != null) {
            this.lastWorldTotalTime = this.worldObj.getTotalWorldTime();
        }
        syncWatchers();
    }

    @Override
    protected void entityInit() {
        this.dataWatcher.addObject(DW_MODE, Byte.valueOf((byte) DroneMode.IDLE_HOVER.code));
        this.dataWatcher.addObject(DW_ENERGY_PCT, Integer.valueOf(100));
        this.dataWatcher.addObject(DW_TIER, Byte.valueOf((byte) 1));
        this.dataWatcher.addObject(DW_NAME, defaultNameForTier(1));
    }

    @Override
    public boolean canBeCollidedWith() {
        return !this.isDead && !this.permanentlyRecalled;
    }

    @Override
    public boolean attackEntityFrom(DamageSource source, float amount) {
        return false;
    }

    @Override
    protected void fall(float distance) {
        // GridDeck vehicles take zero fall damage
    }

    @Override
    public void onUpdate() {
        super.onUpdate();
        this.prevPosX = this.posX;
        this.prevPosY = this.posY;
        this.prevPosZ = this.posZ;
        this.fallDistance = 0.0F;

        if (this.worldObj == null) return;

        if (this.worldObj.isRemote) {
            tickClientAnimation();
            return;
        }

        if (this.isDead || this.permanentlyRecalled) {
            return;
        }

        if (this.droneId == null || this.droneId.isEmpty()) {
            this.droneId = DroneSaveIndex.newDroneId(idPrefix());
            this.homeDim = getDimensionId();
            this.homeX = this.posX;
            this.homeY = clampSafeY(this.posY);
            this.homeZ = this.posZ;
            this.targetX = this.posX;
            this.targetY = clampSafeY(this.posY);
            this.targetZ = this.posZ;
        }

        // Tombstone resurrection guard: destroy immediately if recalled from Web UI while chunk was unloaded
        if (DroneSaveIndex.isTombstoned(this.droneId)) {
            this.permanentlyRecalled = true;
            this.setDead();
            return;
        }

        this.lastWorldTotalTime = this.worldObj.getTotalWorldTime();

        // Register initially and re-register periodically if absent (immune to singleplayer ESC pause eviction)
        if (tickCounter == 0 || (tickCounter % 20 == 0 && !DroneSaveIndex.isRegisteredLive(this))) {
            if (!DroneSaveIndex.registerLive(this)) {
                this.permanentlyRecalled = true;
                this.setDead();
                return;
            }
        }
        tickCounter++;

        tickPowerAndCharging();
        tickVehicleMotion();

        if (tickCounter % snapshotSyncIntervalTicks() == 0) {
            syncWatchers();
            DroneSaveIndex.updateSnapshot(this, false);
        }
    }

    @Override
    public boolean interactFirst(EntityPlayer player) {
        // ANTI-DUPE GUARD: short-circuit immediately on client, null player, or already dead/recalled entity!
        if (this.worldObj == null || this.worldObj.isRemote || player == null || this.isDead || this.permanentlyRecalled) {
            return true;
        }
        boolean isOwner = !this.ownerName.isEmpty() && this.ownerName.equalsIgnoreCase(player.getCommandSenderName());
        boolean isOp = player.canCommandSenderUseCommand(2, "op");

        if (player.isSneaking()) {
            if (!isOwner && !isOp) {
                String ownerLabel = this.ownerName.isEmpty() ? "OP" : this.ownerName;
                player.addChatMessage(new ChatComponentText(
                    "\u00A7c[GridDeck] 仅所有者 (" + ownerLabel + ") 或 OP 可回收此" + recallDeniedLabel()));
                return true;
            }
            // CRITICAL ANTI-DUPE ORDER: mark permanentlyRecalled, kill entity & unregister BEFORE creating/giving ItemStack!
            this.permanentlyRecalled = true;
            this.setDead();
            DroneSaveIndex.unregisterLive(this, true);

            ItemStack item = createRecallItemStack();
            if (item != null) {
                if (!player.inventory.addItemStackToInventory(item)) {
                    EntityItem drop = new EntityItem(this.worldObj, player.posX, player.posY + 0.5D, player.posZ, item);
                    this.worldObj.spawnEntityInWorld(drop);
                } else {
                    player.inventoryContainer.detectAndSendChanges();
                }
            }
            player.addChatMessage(new ChatComponentText(
                "\u00A7a[GridDeck] 已回收" + recallSuccessLabel() + "「" + this.droneName + "」"));
            return true;
        }

        player.addChatMessage(new ChatComponentText(String.format(
            statusChatFormat(),
            this.droneName, Integer.valueOf(this.tier), this.mode.zhLabel,
            Integer.valueOf(getEnergyPct()), Integer.valueOf(getBaseRadius()))));
        return true;
    }

    @Override
    public void setDead() {
        super.setDead();
        if (this.worldObj != null && !this.worldObj.isRemote) {
            DroneSaveIndex.unregisterLive(this, this.permanentlyRecalled);
        }
    }

    @Override
    public void recallAndRemove() {
        this.permanentlyRecalled = true;
        this.setDead();
        DroneSaveIndex.unregisterLive(this, true);
    }

    @Override
    public void issueHover() {
        this.targetX = this.posX;
        this.targetY = clampSafeY(this.posY);
        this.targetZ = this.posZ;
        this.mode = DroneMode.IDLE_HOVER;
        this.statusNote = defaultIdleNote();
        syncWatchers();
        DroneSaveIndex.updateSnapshot(this, true);
    }

    @Override
    public void issueReturnHome() {
        this.targetX = this.homeX;
        this.targetY = clampSafeY(this.homeY);
        this.targetZ = this.homeZ;
        this.mode = DroneMode.RETURNING;
        this.statusNote = "正在返航至基座";
        syncWatchers();
        DroneSaveIndex.updateSnapshot(this, true);
    }

    @Override
    public void issueSetPatrol(List<DroneWaypoint> list) {
        this.waypoints.clear();
        if (list != null) {
            int cap = Math.min(maxPatrolWaypoints(), list.size());
            for (int i = 0; i < cap; i++) {
                DroneWaypoint wp = list.get(i);
                if (wp != null) {
                    this.waypoints.add(new DroneWaypoint(wp.x, clampSafeY(wp.y), wp.z, wp.label));
                }
            }
        }
        if (this.waypoints.isEmpty()) {
            issueHover();
            return;
        }
        this.waypointIndex = 0;
        DroneWaypoint first = this.waypoints.get(0);
        this.targetX = first.x;
        this.targetY = clampSafeY(first.y);
        this.targetZ = first.z;
        this.mode = DroneMode.PATROL;
        this.statusNote = "巡航前往航点 #1 / " + this.waypoints.size();
        syncWatchers();
        DroneSaveIndex.updateSnapshot(this, true);
    }

    @Override
    public void issueClearPatrol() {
        this.waypoints.clear();
        this.waypointIndex = 0;
        if (this.mode == DroneMode.PATROL) {
            issueHover();
        } else {
            DroneSaveIndex.updateSnapshot(this, true);
        }
    }

    @Override
    public void setDroneName(String newName) {
        if (newName == null || newName.trim().isEmpty()) return;
        this.droneName = truncateName(newName.trim());
        syncWatchers();
        DroneSaveIndex.updateSnapshot(this, true);
    }

    // ---- Shared Getters & Watchers ----

    @Override
    public String getDroneId() {
        return droneId;
    }

    @Override
    public void setDroneId(String newId) {
        if (newId != null && !newId.trim().isEmpty()) {
            this.droneId = newId.trim();
        }
    }

    @Override
    public String getOwnerName() {
        return ownerName != null ? ownerName : "";
    }

    @Override
    public int getDimensionId() {
        return (this.worldObj != null && this.worldObj.provider != null) ? this.worldObj.provider.dimensionId : this.homeDim;
    }

    @Override
    public int getTier() {
        return tier;
    }

    @Override
    public boolean isPermanentlyRecalled() {
        return permanentlyRecalled;
    }

    @Override
    public boolean isAliveAndLoaded() {
        if (this.isDead || this.permanentlyRecalled || this.worldObj == null) {
            return false;
        }
        if (this.lastWorldTotalTime < 0L) {
            return true;
        }
        long tickDelta = this.worldObj.getTotalWorldTime() - this.lastWorldTotalTime;
        return tickDelta >= 0L && tickDelta < 100L;
    }

    public String getDroneName() {
        return droneName;
    }

    public int getEnergy() {
        return energy;
    }

    public int getMaxEnergy() {
        return maxEnergy;
    }

    public int getEnergyPct() {
        return maxEnergy <= 0 ? 100 : Math.max(0, Math.min(100, (int) Math.round(energy * 100.0D / maxEnergy)));
    }

    public DroneMode getMode() {
        return mode;
    }

    public int getWatchedModeCode() {
        return this.dataWatcher.getWatchableObjectByte(DW_MODE);
    }

    public int getWatchedTier() {
        return this.dataWatcher.getWatchableObjectByte(DW_TIER);
    }

    public int getWatchedEnergyPct() {
        return this.dataWatcher.getWatchableObjectInt(DW_ENERGY_PCT);
    }

    public String getWatchedName() {
        return this.dataWatcher.getWatchableObjectString(DW_NAME);
    }

    protected void syncWatchers() {
        this.dataWatcher.updateObject(DW_MODE, Byte.valueOf((byte) this.mode.code));
        this.dataWatcher.updateObject(DW_ENERGY_PCT, Integer.valueOf(getEnergyPct()));
        this.dataWatcher.updateObject(DW_TIER, Byte.valueOf((byte) this.tier));
        this.dataWatcher.updateObject(DW_NAME, this.droneName != null ? this.droneName : defaultNameForTier(this.tier));
    }

    @Override
    public DroneInfo toDroneInfo(int maxMobileRadius) {
        DroneInfo d = new DroneInfo();
        d.droneId = this.droneId;
        d.vehicleClass = getVehicleClass();
        d.name = this.droneName;
        d.owner = this.ownerName;
        d.tier = this.tier;
        d.dim = getDimensionId();
        d.x = round2(this.posX);
        d.y = round2(this.posY);
        d.z = round2(this.posZ);
        d.targetX = round2(this.targetX);
        d.targetY = round2(this.targetY);
        d.targetZ = round2(this.targetZ);
        d.homeDim = this.homeDim;
        d.homeX = round2(this.homeX);
        d.homeY = round2(this.homeY);
        d.homeZ = round2(this.homeZ);
        d.yaw = Math.round(wrapDegrees(this.rotationYaw) * 10.0F) / 10.0F;
        d.mode = this.mode.id;
        d.statusNote = this.statusNote;
        d.energy = this.energy;
        d.maxEnergy = this.maxEnergy;
        d.energyPct = getEnergyPct();
        d.radius = Math.max(4, Math.min(getBaseRadius(), maxMobileRadius));
        d.speed = getNominalSpeed();
        d.loaded = !this.isDead && !this.permanentlyRecalled;
        d.charging = this.charging;
        d.anchorId = "mobile:vehicle:" + this.droneId;
        d.waypointIndex = this.waypointIndex;
        for (DroneWaypoint wp : this.waypoints) {
            if (wp != null) {
                d.waypoints.add(wp.copy());
            }
        }
        d.lastSeenMs = System.currentTimeMillis();
        return d;
    }

    // ---- Shared NBT Persistence ----

    @Override
    protected void readEntityFromNBT(NBTTagCompound tag) {
        this.droneId = tag.getString("GridDeckDroneId");
        if (this.droneId == null || this.droneId.isEmpty()) {
            this.droneId = DroneSaveIndex.newDroneId(idPrefix());
        }
        this.tier = tag.hasKey("GridDeckTier") ? Math.max(1, Math.min(2, tag.getInteger("GridDeckTier"))) : 1;
        this.droneName = tag.hasKey("GridDeckDroneName")
            ? tag.getString("GridDeckDroneName")
            : defaultNameForTier(this.tier);
        this.ownerName = tag.getString("GridDeckOwner");
        this.maxEnergy = maxEnergyForTier(this.tier);
        this.energy = tag.hasKey("GridDeckEnergy")
            ? Math.max(0, Math.min(this.maxEnergy, tag.getInteger("GridDeckEnergy")))
            : this.maxEnergy;
        this.homeDim = tag.getInteger("GridDeckHomeDim");
        this.homeX = tag.hasKey("GridDeckHomeX") ? tag.getDouble("GridDeckHomeX") : this.posX;
        this.homeY = tag.hasKey("GridDeckHomeY") ? clampSafeY(tag.getDouble("GridDeckHomeY")) : clampSafeY(this.posY);
        this.homeZ = tag.hasKey("GridDeckHomeZ") ? tag.getDouble("GridDeckHomeZ") : this.posZ;
        this.targetX = tag.hasKey("GridDeckTargetX") ? tag.getDouble("GridDeckTargetX") : this.posX;
        this.targetY = tag.hasKey("GridDeckTargetY") ? clampSafeY(tag.getDouble("GridDeckTargetY")) : clampSafeY(this.posY);
        this.targetZ = tag.hasKey("GridDeckTargetZ") ? tag.getDouble("GridDeckTargetZ") : this.posZ;
        DroneMode m = DroneMode.fromId(tag.getString("GridDeckMode"));
        this.mode = (!allowDirectDrivePersist() && m == DroneMode.DIRECT_DRIVE) ? DroneMode.IDLE_HOVER : m;
        this.statusNote = tag.hasKey("GridDeckStatus") ? tag.getString("GridDeckStatus") : this.mode.zhLabel;
        this.waypointIndex = Math.max(0, tag.getInteger("GridDeckWpIdx"));
        this.waypoints.clear();
        if (tag.hasKey("GridDeckWaypoints", 9)) {
            NBTTagList list = tag.getTagList("GridDeckWaypoints", 10);
            int cap = maxPatrolWaypoints();
            for (int i = 0; i < list.tagCount() && i < cap; i++) {
                NBTTagCompound c = list.getCompoundTagAt(i);
                this.waypoints.add(new DroneWaypoint(
                    c.getDouble("x"), clampSafeY(c.getDouble("y")), c.getDouble("z"), c.getString("label")));
            }
        }
        syncWatchers();
    }

    @Override
    protected void writeEntityToNBT(NBTTagCompound tag) {
        tag.setString("GridDeckDroneId", this.droneId != null ? this.droneId : "");
        tag.setString("GridDeckDroneName", this.droneName != null ? this.droneName : defaultNameForTier(this.tier));
        tag.setString("GridDeckOwner", this.ownerName != null ? this.ownerName : "");
        tag.setInteger("GridDeckTier", this.tier);
        tag.setInteger("GridDeckEnergy", this.energy);
        tag.setInteger("GridDeckHomeDim", this.homeDim);
        tag.setDouble("GridDeckHomeX", this.homeX);
        tag.setDouble("GridDeckHomeY", this.homeY);
        tag.setDouble("GridDeckHomeZ", this.homeZ);
        tag.setDouble("GridDeckTargetX", this.targetX);
        tag.setDouble("GridDeckTargetY", this.targetY);
        tag.setDouble("GridDeckTargetZ", this.targetZ);
        DroneMode persistedMode = (!allowDirectDrivePersist() && this.mode == DroneMode.DIRECT_DRIVE)
            ? DroneMode.IDLE_HOVER
            : this.mode;
        tag.setString("GridDeckMode", persistedMode.id);
        tag.setString("GridDeckStatus", this.statusNote != null ? this.statusNote : "");
        tag.setInteger("GridDeckWpIdx", this.waypointIndex);
        NBTTagList list = new NBTTagList();
        for (DroneWaypoint wp : this.waypoints) {
            NBTTagCompound c = new NBTTagCompound();
            c.setDouble("x", wp.x);
            c.setDouble("y", wp.y);
            c.setDouble("z", wp.z);
            c.setString("label", wp.label != null ? wp.label : "");
            list.appendTag(c);
        }
        tag.setTag("GridDeckWaypoints", list);
    }

    protected static String truncateName(String clean) {
        return clean.length() > 32 ? clean.substring(0, 32) : clean;
    }

    protected static float wrapDegrees(float deg) {
        float d = deg % 360.0F;
        if (d >= 180.0F) d -= 360.0F;
        if (d < -180.0F) d += 360.0F;
        return d;
    }

    protected static double sq(double v) {
        return v * v;
    }

    protected static double round2(double v) {
        return Math.round(v * 100.0D) / 100.0D;
    }
}
