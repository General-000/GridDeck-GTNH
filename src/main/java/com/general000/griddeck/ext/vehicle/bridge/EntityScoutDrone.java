package com.general000.griddeck.ext.vehicle.bridge;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.block.Block;
import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.DamageSource;
import net.minecraft.util.MathHelper;
import net.minecraft.world.World;

import com.general000.griddeck.ext.vehicle.model.DroneInfo;
import com.general000.griddeck.ext.vehicle.model.DroneMode;
import com.general000.griddeck.ext.vehicle.model.DroneWaypoint;

/**
 * GridDeck VEH-1 Flying/Hovering Scout Drone entity.
 * <p>
 * Explicitly extends {@link Entity} (not {@code EntityLiving}) to completely bypass MC 1.7.10 vanilla
 * ground pathfinding deadlocks in dense GT pipe/cable factories. Enforces zero-implicit-chunk-load
 * boundary holds ({@code EDGE_HOLD}), automatic vertical obstacle clearance, home-pad auto-charging,
 * and owner-protected sneak-recall.
 */
public class EntityScoutDrone extends Entity implements GridDeckVehicleEntity {

    public static final int DW_MODE = 16;
    public static final int DW_ENERGY_PCT = 17;
    public static final int DW_TIER = 18;
    public static final int DW_NAME = 19;

    public static final int MAX_ENERGY_MK1 = 100_000;
    public static final int MAX_ENERGY_MK2 = 400_000;
    public static final int RADIUS_MK1 = 12;
    public static final int RADIUS_MK2 = 16;
    public static final double SPEED_MK1 = 0.30D; // 6 blocks/sec
    public static final double SPEED_MK2 = 0.45D; // 9 blocks/sec
    public static final int MAX_PATROL_WAYPOINTS = 12;

    private String droneId = "";
    private String droneName = "侦察无人机";
    private String ownerName = "";
    private int tier = 1;
    private int energy = MAX_ENERGY_MK1;
    private int maxEnergy = MAX_ENERGY_MK1;
    private int homeDim = 0;
    private double homeX;
    private double homeY = 65.0D;
    private double homeZ;
    private double targetX;
    private double targetY = 65.0D;
    private double targetZ;
    private DroneMode mode = DroneMode.IDLE_HOVER;
    private String statusNote = "悬停待命";
    private boolean charging = false;
    private final List<DroneWaypoint> waypoints = new ArrayList<DroneWaypoint>();
    private int waypointIndex = 0;
    private int tickCounter = 0;
    private boolean permanentlyRecalled = false;
    private volatile long lastServerTickMs = System.currentTimeMillis();

    // Client-side smooth visual animation state
    public float rotorAngle = 0.0F;

    public EntityScoutDrone(World world) {
        super(world);
        this.setSize(0.85F, 0.55F);
        this.noClip = false;
        this.isImmuneToFire = true;
        this.ignoreFrustumCheck = true;
    }

    public void initializeNew(String id, String name, String owner, int tierVal, int initialEnergy,
        int dim, double hx, double hy, double hz) {
        this.droneId = (id != null && !id.isEmpty()) ? id : DroneSaveIndex.newDroneId();
        this.tier = tierVal >= 2 ? 2 : 1;
        this.maxEnergy = this.tier >= 2 ? MAX_ENERGY_MK2 : MAX_ENERGY_MK1;
        this.energy = initialEnergy >= 0 ? Math.min(this.maxEnergy, initialEnergy) : this.maxEnergy;
        this.droneName = (name != null && !name.trim().isEmpty())
            ? name.trim()
            : (this.tier >= 2 ? "巡检无人机 Mk.II" : "侦察无人机 Mk.I");
        this.ownerName = owner != null ? owner : "";
        this.homeDim = dim;
        this.homeX = hx;
        this.homeY = clampY(hy);
        this.homeZ = hz;
        this.targetX = hx;
        this.targetY = clampY(hy);
        this.targetZ = hz;
        this.mode = DroneMode.IDLE_HOVER;
        this.statusNote = "悬停待命";
        this.lastServerTickMs = System.currentTimeMillis();
        syncWatchers();
    }

    @Override
    protected void entityInit() {
        this.dataWatcher.addObject(DW_MODE, Byte.valueOf((byte) DroneMode.IDLE_HOVER.code));
        this.dataWatcher.addObject(DW_ENERGY_PCT, Integer.valueOf(100));
        this.dataWatcher.addObject(DW_TIER, Byte.valueOf((byte) 1));
        this.dataWatcher.addObject(DW_NAME, "侦察无人机");
    }

    @Override
    public boolean canBeCollidedWith() {
        return !this.isDead;
    }

    @Override
    public boolean attackEntityFrom(DamageSource source, float amount) {
        return false; // Protected against accidental damage; owners use sneak+right-click or Web recall
    }

    @Override
    protected void fall(float distance) {
        // Flying drone takes zero fall damage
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
            int mCode = this.dataWatcher.getWatchableObjectByte(DW_MODE);
            float spinRate = (mCode == DroneMode.LOW_BATTERY.code) ? 8.0F
                : (mCode == DroneMode.IDLE_HOVER.code || mCode == DroneMode.EDGE_HOLD.code ? 22.0F : 42.0F);
            this.rotorAngle = (this.rotorAngle + spinRate) % 360.0F;
            return;
        }

        if (this.droneId == null || this.droneId.isEmpty()) {
            this.droneId = DroneSaveIndex.newDroneId();
            this.homeDim = this.worldObj.provider != null ? this.worldObj.provider.dimensionId : 0;
            this.homeX = this.posX;
            this.homeY = clampY(this.posY);
            this.homeZ = this.posZ;
            this.targetX = this.posX;
            this.targetY = clampY(this.posY);
            this.targetZ = this.posZ;
        }

        if (tickCounter == 0) {
            DroneSaveIndex.registerLive(this);
        }
        this.lastServerTickMs = System.currentTimeMillis();
        tickCounter++;

        tickPowerAndCharging();
        tickFlightNavigation();

        if (tickCounter % 5 == 0) {
            syncWatchers();
            DroneSaveIndex.updateSnapshot(this, false);
        }
    }

    private void tickPowerAndCharging() {
        int curDim = this.worldObj.provider != null ? this.worldObj.provider.dimensionId : 0;
        double distHome = (curDim == this.homeDim)
            ? Math.sqrt(sq(this.posX - this.homeX) + sq(this.posY - this.homeY) + sq(this.posZ - this.homeZ))
            : 9999.0D;

        if (distHome <= 3.5D && this.energy < this.maxEnergy) {
            this.charging = true;
            this.energy = Math.min(this.maxEnergy, this.energy + 250);
            if (this.mode == DroneMode.LOW_BATTERY && getEnergyPct() >= 25) {
                this.mode = DroneMode.IDLE_HOVER;
                this.statusNote = "充电恢复待命";
            }
        } else {
            this.charging = false;
        }

        if (DroneSaveIndex.isInfiniteEnergy()) {
            if (this.energy < this.maxEnergy) this.energy = this.maxEnergy;
            if (this.mode == DroneMode.LOW_BATTERY) {
                this.mode = DroneMode.IDLE_HOVER;
                this.statusNote = "悬停待命（无限能源）";
            }
            return;
        }

        boolean moving = (this.mode == DroneMode.MOVING || this.mode == DroneMode.PATROL || this.mode == DroneMode.RETURNING);
        int drain = moving ? (this.tier >= 2 ? 10 : 6) : 1;
        if (!this.charging && this.energy > 0) {
            this.energy = Math.max(0, this.energy - drain);
        }

        if (this.energy <= 0) {
            this.mode = DroneMode.LOW_BATTERY;
            this.statusNote = "电量耗尽，安全锁停悬停";
        } else if (getEnergyPct() < 15 && this.mode != DroneMode.RETURNING && distHome > 4.0D && curDim == this.homeDim) {
            this.mode = DroneMode.RETURNING;
            this.targetX = this.homeX;
            this.targetY = clampY(this.homeY);
            this.targetZ = this.homeZ;
            this.statusNote = "电量低于 15%，自动返航充电";
        }
    }

    private void tickFlightNavigation() {
        if (this.mode == DroneMode.IDLE_HOVER || this.mode == DroneMode.EDGE_HOLD || this.mode == DroneMode.LOW_BATTERY) {
            this.motionX = 0.0D;
            this.motionY = 0.0D;
            this.motionZ = 0.0D;
            return;
        }

        double dx = this.targetX - this.posX;
        double dy = this.targetY - this.posY;
        double dz = this.targetZ - this.posZ;
        double distSq = dx * dx + dy * dy + dz * dz;

        if (distSq <= 0.36D) {
            // Reached current target
            this.setPosition(this.targetX, clampY(this.targetY), this.targetZ);
            this.motionX = 0.0D;
            this.motionY = 0.0D;
            this.motionZ = 0.0D;
            if (this.mode == DroneMode.PATROL && !this.waypoints.isEmpty()) {
                this.waypointIndex = (this.waypointIndex + 1) % this.waypoints.size();
                DroneWaypoint next = this.waypoints.get(this.waypointIndex);
                this.targetX = next.x;
                this.targetY = clampY(next.y);
                this.targetZ = next.z;
                this.statusNote = "巡航前往航点 #" + (this.waypointIndex + 1);
            } else if (this.mode == DroneMode.RETURNING) {
                this.mode = DroneMode.IDLE_HOVER;
                this.statusNote = "已返航至基座";
            } else {
                this.mode = DroneMode.IDLE_HOVER;
                this.statusNote = "已抵达目标并悬停";
            }
            syncWatchers();
            DroneSaveIndex.updateSnapshot(this, true);
            return;
        }

        double speed = getCruiseSpeed();
        double dist = Math.sqrt(distSq);
        double step = Math.min(speed, dist);
        double stepX = (dx / dist) * step;
        double stepY = (dy / dist) * step;
        double stepZ = (dz / dist) * step;

        double nextX = this.posX + stepX;
        double nextY = clampY(this.posY + stepY);
        double nextZ = this.posZ + stepZ;

        int bx = MathHelper.floor_double(nextX);
        int by = MathHelper.floor_double(nextY);
        int bz = MathHelper.floor_double(nextZ);

        // STRICT ZERO-IMPLICIT-CHUNK-LOAD GUARD: never cross into an unloaded chunk
        if (!this.worldObj.blockExists(bx, by, bz)) {
            this.mode = DroneMode.EDGE_HOLD;
            this.statusNote = "前方为未加载区块边缘，安全悬停待命";
            this.motionX = 0.0D;
            this.motionY = 0.0D;
            this.motionZ = 0.0D;
            syncWatchers();
            DroneSaveIndex.updateSnapshot(this, true);
            return;
        }

        // Obstacle clearance: if next block is solid, climb smoothly over walls/pipes/multiblocks
        if (isSolidBlockAt(bx, by, bz)) {
            double climbY = clampY(this.posY + Math.min(0.45D, speed * 1.15D));
            int cby = MathHelper.floor_double(climbY);
            int curBx = MathHelper.floor_double(this.posX);
            int curBz = MathHelper.floor_double(this.posZ);
            if (!isSolidBlockAt(curBx, cby, curBz) && climbY < 252.0D) {
                nextX = this.posX;
                nextY = climbY;
                nextZ = this.posZ;
                this.statusNote = "自动爬升越障中";
            } else {
                // Ceiling blocked as well -> hold safely
                this.mode = DroneMode.IDLE_HOVER;
                this.statusNote = "航线受阻，已安全悬停";
                this.motionX = 0.0D;
                this.motionY = 0.0D;
                this.motionZ = 0.0D;
                syncWatchers();
                DroneSaveIndex.updateSnapshot(this, true);
                return;
            }
        }

        if (Math.abs(dx) > 0.01D || Math.abs(dz) > 0.01D) {
            this.rotationYaw = (float) (Math.atan2(dz, dx) * 180.0D / Math.PI) - 90.0F;
        }
        this.motionX = nextX - this.posX;
        this.motionY = nextY - this.posY;
        this.motionZ = nextZ - this.posZ;
        this.setPosition(nextX, nextY, nextZ);
    }

    private boolean isSolidBlockAt(int x, int y, int z) {
        if (y < 1 || y > 254) return true;
        if (!this.worldObj.blockExists(x, y, z)) return true;
        Block b = this.worldObj.getBlock(x, y, z);
        return b != null && b.getMaterial() != null && b.getMaterial().blocksMovement();
    }

    @Override
    public boolean interactFirst(EntityPlayer player) {
        if (this.worldObj.isRemote || player == null) return true;
        boolean isOwner = this.ownerName.isEmpty() || this.ownerName.equalsIgnoreCase(player.getCommandSenderName());
        boolean isOp = player.canCommandSenderUseCommand(2, "op");

        if (player.isSneaking()) {
            if (!isOwner && !isOp) {
                player.addChatMessage(new ChatComponentText("\u00A7c[GridDeck] 仅所有者 (" + this.ownerName + ") 或 OP 可回收此无人机"));
                return true;
            }
            ItemStack item = ItemScoutDrone.createFromEntity(this);
            if (!player.inventory.addItemStackToInventory(item)) {
                EntityItem drop = new EntityItem(this.worldObj, player.posX, player.posY + 0.5D, player.posZ, item);
                this.worldObj.spawnEntityInWorld(drop);
            }
            this.permanentlyRecalled = true;
            this.setDead();
            DroneSaveIndex.unregisterLive(this, true);
            player.addChatMessage(new ChatComponentText("\u00A7a[GridDeck] 已回收无人机「" + this.droneName + "」"));
            return true;
        }

        player.addChatMessage(new ChatComponentText(String.format(
            "\u00A7b[GridDeck] %s (Mk.%d) · 状态:%s · 电量:%d%% · 视野半径:%d 格（潜行右键回收）",
            this.droneName, Integer.valueOf(this.tier), this.mode.zhLabel, Integer.valueOf(getEnergyPct()), Integer.valueOf(getBaseRadius()))));
        return true;
    }

    @Override
    public void setDead() {
        super.setDead();
        if (this.worldObj != null && !this.worldObj.isRemote) {
            DroneSaveIndex.unregisterLive(this, this.permanentlyRecalled);
        }
    }

    public void recallAndRemove() {
        this.permanentlyRecalled = true;
        this.setDead();
    }

    // ---- Command Mutators (called on Server Main Thread) ----

    public void issueMove(double tx, double ty, double tz) {
        if (!DroneSaveIndex.isInfiniteEnergy() && this.energy <= 0) {
            this.mode = DroneMode.LOW_BATTERY;
            this.statusNote = "电量耗尽，无法起飞";
            return;
        }
        this.targetX = tx;
        this.targetY = clampY(ty);
        this.targetZ = tz;
        this.mode = DroneMode.MOVING;
        this.statusNote = String.format("飞往 (%.0f, %.0f, %.0f)", Double.valueOf(tx), Double.valueOf(this.targetY), Double.valueOf(tz));
        syncWatchers();
        DroneSaveIndex.updateSnapshot(this, true);
    }

    public void issueHover() {
        this.targetX = this.posX;
        this.targetY = clampY(this.posY);
        this.targetZ = this.posZ;
        this.mode = DroneMode.IDLE_HOVER;
        this.statusNote = "指令悬停待命";
        syncWatchers();
        DroneSaveIndex.updateSnapshot(this, true);
    }

    public void issueReturnHome() {
        this.targetX = this.homeX;
        this.targetY = clampY(this.homeY);
        this.targetZ = this.homeZ;
        this.mode = DroneMode.RETURNING;
        this.statusNote = "正在返航至基座";
        syncWatchers();
        DroneSaveIndex.updateSnapshot(this, true);
    }

    public void issueSetPatrol(List<DroneWaypoint> list) {
        this.waypoints.clear();
        if (list != null) {
            int cap = Math.min(MAX_PATROL_WAYPOINTS, list.size());
            for (int i = 0; i < cap; i++) {
                DroneWaypoint wp = list.get(i);
                if (wp != null) {
                    this.waypoints.add(new DroneWaypoint(wp.x, clampY(wp.y), wp.z, wp.label));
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
        this.targetY = clampY(first.y);
        this.targetZ = first.z;
        this.mode = DroneMode.PATROL;
        this.statusNote = "巡航前往航点 #1 / " + this.waypoints.size();
        syncWatchers();
        DroneSaveIndex.updateSnapshot(this, true);
    }

    public void issueClearPatrol() {
        this.waypoints.clear();
        this.waypointIndex = 0;
        if (this.mode == DroneMode.PATROL) {
            issueHover();
        } else {
            DroneSaveIndex.updateSnapshot(this, true);
        }
    }

    public void setDroneName(String newName) {
        if (newName == null || newName.trim().isEmpty()) return;
        String clean = newName.trim();
        this.droneName = clean.length() > 32 ? clean.substring(0, 32) : clean;
        syncWatchers();
        DroneSaveIndex.updateSnapshot(this, true);
    }

    // ---- Getters & DTO Export ----

    @Override
    public String getDroneId() { return droneId; }
    @Override
    public String getVehicleClass() { return "air"; }
    @Override
    public boolean isAliveAndLoaded() {
        return !this.isDead && this.worldObj != null && (System.currentTimeMillis() - this.lastServerTickMs) < 5_000L;
    }
    @Override
    public boolean issueDirectControl(double throttle, double steer, boolean brake) {
        return false;
    }
    public String getDroneName() { return droneName; }
    public String getOwnerName() { return ownerName; }
    public int getTier() { return tier; }
    public int getEnergy() { return energy; }
    public int getMaxEnergy() { return maxEnergy; }
    public int getEnergyPct() { return maxEnergy <= 0 ? 100 : Math.max(0, Math.min(100, (int) Math.round(energy * 100.0D / maxEnergy))); }
    public int getBaseRadius() { return tier >= 2 ? RADIUS_MK2 : RADIUS_MK1; }
    public double getCruiseSpeed() { return tier >= 2 ? SPEED_MK2 : SPEED_MK1; }
    public DroneMode getMode() { return mode; }

    public int getWatchedModeCode() { return this.dataWatcher.getWatchableObjectByte(DW_MODE); }
    public int getWatchedTier() { return this.dataWatcher.getWatchableObjectByte(DW_TIER); }
    public int getWatchedEnergyPct() { return this.dataWatcher.getWatchableObjectInt(DW_ENERGY_PCT); }
    public String getWatchedName() { return this.dataWatcher.getWatchableObjectString(DW_NAME); }

    private void syncWatchers() {
        this.dataWatcher.updateObject(DW_MODE, Byte.valueOf((byte) this.mode.code));
        this.dataWatcher.updateObject(DW_ENERGY_PCT, Integer.valueOf(getEnergyPct()));
        this.dataWatcher.updateObject(DW_TIER, Byte.valueOf((byte) this.tier));
        this.dataWatcher.updateObject(DW_NAME, this.droneName != null ? this.droneName : "侦察无人机");
    }

    public DroneInfo toDroneInfo(int maxMobileRadius) {
        DroneInfo d = new DroneInfo();
        d.droneId = this.droneId;
        d.vehicleClass = "air";
        d.name = this.droneName;
        d.owner = this.ownerName;
        d.tier = this.tier;
        d.dim = (this.worldObj != null && this.worldObj.provider != null) ? this.worldObj.provider.dimensionId : this.homeDim;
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
        d.yaw = this.rotationYaw;
        d.mode = this.mode.id;
        d.statusNote = this.statusNote;
        d.energy = this.energy;
        d.maxEnergy = this.maxEnergy;
        d.energyPct = getEnergyPct();
        d.radius = Math.max(4, Math.min(getBaseRadius(), maxMobileRadius));
        d.speed = getCruiseSpeed();
        d.loaded = !this.isDead;
        d.charging = this.charging;
        d.anchorId = "mobile:vehicle:" + this.droneId;
        d.waypointIndex = this.waypointIndex;
        for (DroneWaypoint wp : this.waypoints) {
            d.waypoints.add(wp.copy());
        }
        d.lastSeenMs = System.currentTimeMillis();
        return d;
    }

    // ---- NBT Persistence ----

    @Override
    protected void readEntityFromNBT(NBTTagCompound tag) {
        this.droneId = tag.getString("GridDeckDroneId");
        if (this.droneId == null || this.droneId.isEmpty()) {
            this.droneId = DroneSaveIndex.newDroneId();
        }
        this.droneName = tag.hasKey("GridDeckDroneName") ? tag.getString("GridDeckDroneName") : "侦察无人机";
        this.ownerName = tag.getString("GridDeckOwner");
        this.tier = tag.hasKey("GridDeckTier") ? Math.max(1, Math.min(2, tag.getInteger("GridDeckTier"))) : 1;
        this.maxEnergy = this.tier >= 2 ? MAX_ENERGY_MK2 : MAX_ENERGY_MK1;
        this.energy = tag.hasKey("GridDeckEnergy") ? Math.max(0, Math.min(this.maxEnergy, tag.getInteger("GridDeckEnergy"))) : this.maxEnergy;
        this.homeDim = tag.getInteger("GridDeckHomeDim");
        this.homeX = tag.hasKey("GridDeckHomeX") ? tag.getDouble("GridDeckHomeX") : this.posX;
        this.homeY = tag.hasKey("GridDeckHomeY") ? clampY(tag.getDouble("GridDeckHomeY")) : clampY(this.posY);
        this.homeZ = tag.hasKey("GridDeckHomeZ") ? tag.getDouble("GridDeckHomeZ") : this.posZ;
        this.targetX = tag.hasKey("GridDeckTargetX") ? tag.getDouble("GridDeckTargetX") : this.posX;
        this.targetY = tag.hasKey("GridDeckTargetY") ? clampY(tag.getDouble("GridDeckTargetY")) : clampY(this.posY);
        this.targetZ = tag.hasKey("GridDeckTargetZ") ? tag.getDouble("GridDeckTargetZ") : this.posZ;
        this.mode = DroneMode.fromId(tag.getString("GridDeckMode"));
        this.statusNote = tag.hasKey("GridDeckStatus") ? tag.getString("GridDeckStatus") : this.mode.zhLabel;
        this.waypointIndex = Math.max(0, tag.getInteger("GridDeckWpIdx"));
        this.waypoints.clear();
        if (tag.hasKey("GridDeckWaypoints", 9)) {
            NBTTagList list = tag.getTagList("GridDeckWaypoints", 10);
            for (int i = 0; i < list.tagCount() && i < MAX_PATROL_WAYPOINTS; i++) {
                NBTTagCompound c = list.getCompoundTagAt(i);
                this.waypoints.add(new DroneWaypoint(c.getDouble("x"), clampY(c.getDouble("y")), c.getDouble("z"), c.getString("label")));
            }
        }
        syncWatchers();
    }

    @Override
    protected void writeEntityToNBT(NBTTagCompound tag) {
        tag.setString("GridDeckDroneId", this.droneId != null ? this.droneId : "");
        tag.setString("GridDeckDroneName", this.droneName != null ? this.droneName : "侦察无人机");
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
        tag.setString("GridDeckMode", this.mode.id);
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

    private static double clampY(double y) {
        if (Double.isNaN(y) || Double.isInfinite(y)) return 65.0D;
        return Math.max(1.5D, Math.min(253.5D, y));
    }

    private static double sq(double v) {
        return v * v;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0D) / 100.0D;
    }
}
