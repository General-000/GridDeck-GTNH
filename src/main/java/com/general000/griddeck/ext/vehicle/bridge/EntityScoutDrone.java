package com.general000.griddeck.ext.vehicle.bridge;

import net.minecraft.block.Block;
import net.minecraft.item.ItemStack;
import net.minecraft.util.MathHelper;
import net.minecraft.world.World;

import com.general000.griddeck.ext.vehicle.model.DroneMode;
import com.general000.griddeck.ext.vehicle.model.DroneWaypoint;

/**
 * GridDeck VEH-1 Flying/Hovering Scout Drone entity.
 * <p>
 * Explicitly extends {@link AbstractGridDeckVehicle} (not {@code EntityLiving}) to completely bypass MC 1.7.10
 * vanilla ground pathfinding deadlocks in dense GT pipe/cable factories. Enforces zero-implicit-chunk-load
 * boundary holds ({@code EDGE_HOLD}), automatic vertical obstacle clearance, home-pad auto-charging,
 * and anti-dupe owner-protected sneak-recall.
 */
public class EntityScoutDrone extends AbstractGridDeckVehicle {

    public static final int MAX_ENERGY_MK1 = 100_000;
    public static final int MAX_ENERGY_MK2 = 400_000;
    public static final int RADIUS_MK1 = 12;
    public static final int RADIUS_MK2 = 16;
    public static final double SPEED_MK1 = 0.30D; // 6 blocks/sec
    public static final double SPEED_MK2 = 0.45D; // 9 blocks/sec
    public static final int MAX_PATROL_WAYPOINTS = 12;

    // Client-side smooth visual animation state
    public float rotorAngle = 0.0F;

    public EntityScoutDrone(World world) {
        super(world);
        this.setSize(0.85F, 0.55F);
    }

    @Override
    protected String idPrefix() {
        return "drn";
    }

    @Override
    protected String defaultNameForTier(int tierVal) {
        return tierVal >= 2 ? "巡检无人机 Mk.II" : "侦察无人机 Mk.I";
    }

    @Override
    protected String defaultIdleNote() {
        return "悬停待命";
    }

    @Override
    protected String recallDeniedLabel() {
        return "无人机";
    }

    @Override
    protected String recallSuccessLabel() {
        return "无人机";
    }

    @Override
    protected String statusChatFormat() {
        return "\u00A7b[GridDeck] %s (Mk.%d) · 状态:%s · 电量:%d%% · 视野半径:%d 格（潜行右键回收）";
    }

    @Override
    protected int maxEnergyForTier(int tierVal) {
        return tierVal >= 2 ? MAX_ENERGY_MK2 : MAX_ENERGY_MK1;
    }

    @Override
    protected int maxPatrolWaypoints() {
        return MAX_PATROL_WAYPOINTS;
    }

    @Override
    protected int snapshotSyncIntervalTicks() {
        return 5;
    }

    @Override
    protected double clampSafeY(double y) {
        if (Double.isNaN(y) || Double.isInfinite(y)) return 65.0D;
        return Math.max(1.5D, Math.min(253.5D, y));
    }

    @Override
    public String getVehicleClass() {
        return "air";
    }

    @Override
    public int getBaseRadius() {
        return tier >= 2 ? RADIUS_MK2 : RADIUS_MK1;
    }

    public double getCruiseSpeed() {
        return tier >= 2 ? SPEED_MK2 : SPEED_MK1;
    }

    @Override
    protected double getNominalSpeed() {
        return getCruiseSpeed();
    }

    @Override
    public boolean issueDirectControl(double throttle, double steer, boolean brake) {
        return false;
    }

    @Override
    public ItemStack createRecallItemStack() {
        return ItemScoutDrone.INSTANCE != null ? ItemScoutDrone.createFromEntity(this) : null;
    }

    @Override
    protected void tickClientAnimation() {
        int mCode = this.dataWatcher.getWatchableObjectByte(DW_MODE);
        float spinRate = (mCode == DroneMode.LOW_BATTERY.code) ? 8.0F
            : (mCode == DroneMode.IDLE_HOVER.code || mCode == DroneMode.EDGE_HOLD.code ? 22.0F : 42.0F);
        this.rotorAngle = (this.rotorAngle + spinRate) % 360.0F;
    }

    @Override
    protected void tickPowerAndCharging() {
        int curDim = getDimensionId();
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
            this.targetY = clampSafeY(this.homeY);
            this.targetZ = this.homeZ;
            this.statusNote = "电量低于 15%，自动返航充电";
        }
    }

    @Override
    protected void tickVehicleMotion() {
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
            this.setPosition(this.targetX, clampSafeY(this.targetY), this.targetZ);
            this.motionX = 0.0D;
            this.motionY = 0.0D;
            this.motionZ = 0.0D;
            if (this.mode == DroneMode.PATROL && !this.waypoints.isEmpty()) {
                this.waypointIndex = (this.waypointIndex + 1) % this.waypoints.size();
                DroneWaypoint next = this.waypoints.get(this.waypointIndex);
                this.targetX = next.x;
                this.targetY = clampSafeY(next.y);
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
        double nextY = clampSafeY(this.posY + stepY);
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
            double climbY = clampSafeY(this.posY + Math.min(0.45D, speed * 1.15D));
            int cby = MathHelper.floor_double(climbY);
            int curBx = MathHelper.floor_double(this.posX);
            int curBz = MathHelper.floor_double(this.posZ);
            if (!isSolidBlockAt(curBx, cby, curBz) && climbY < 252.0D) {
                nextX = this.posX;
                nextY = climbY;
                nextZ = this.posZ;
                this.statusNote = "自动爬升越障中";
            } else {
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
    public void issueMove(double tx, double ty, double tz) {
        if (!DroneSaveIndex.isInfiniteEnergy() && this.energy <= 0) {
            this.mode = DroneMode.LOW_BATTERY;
            this.statusNote = "电量耗尽，无法起飞";
            return;
        }
        this.targetX = tx;
        this.targetY = clampSafeY(ty);
        this.targetZ = tz;
        this.mode = DroneMode.MOVING;
        this.statusNote = String.format("飞往 (%.0f, %.0f, %.0f)",
            Double.valueOf(tx), Double.valueOf(this.targetY), Double.valueOf(tz));
        syncWatchers();
        DroneSaveIndex.updateSnapshot(this, true);
    }

    @Override
    public void issueHover() {
        this.targetX = this.posX;
        this.targetY = clampSafeY(this.posY);
        this.targetZ = this.posZ;
        this.mode = DroneMode.IDLE_HOVER;
        this.statusNote = "指令悬停待命";
        syncWatchers();
        DroneSaveIndex.updateSnapshot(this, true);
    }
}
