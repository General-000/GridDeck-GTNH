package com.general000.griddeck.ext.vehicle.bridge;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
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
 * GridDeck VEH-2 Heavy Tracked Ground Rover entity.
 * <p>
 * Explicitly extends {@link Entity} (bypassing MC 1.7.10 vanilla ground pathfinding freezes).
 * Features deterministic terrain-following physics, 1-block step climbing, lava/water/cliff
 * safety braking, lateral obstacle steering detours for open-terrain waypoint navigation,
 * strict zero-implicit-chunk-load {@code EDGE_HOLD}, and 650ms dead-man-switch Web direct drive.
 */
public class EntityGroundRover extends Entity implements GridDeckVehicleEntity {

    public static final int DW_MODE = 16;
    public static final int DW_ENERGY_PCT = 17;
    public static final int DW_TIER = 18;
    public static final int DW_NAME = 19;

    public static final int MAX_ENERGY_MK1 = 600_000;
    public static final int MAX_ENERGY_MK2 = 1_500_000;
    public static final int RADIUS_MK1 = 14;
    public static final int RADIUS_MK2 = 18;
    public static final double SPEED_MK1 = 0.26D; // 5.2 blocks/sec
    public static final double SPEED_MK2 = 0.34D; // 6.8 blocks/sec
    public static final int MAX_PATROL_WAYPOINTS = 16;
    public static final long DIRECT_DRIVE_DEADMAN_MS = 650L;

    private String droneId = "";
    private String droneName = "重型履带巡逻车";
    private String ownerName = "";
    private int tier = 1;
    private int energy = MAX_ENERGY_MK1;
    private int maxEnergy = MAX_ENERGY_MK1;
    private int homeDim = 0;
    private double homeX;
    private double homeY = 64.0D;
    private double homeZ;
    private double targetX;
    private double targetY = 64.0D;
    private double targetZ;
    private DroneMode mode = DroneMode.IDLE_HOVER;
    private String statusNote = "驻车待命";
    private boolean charging = false;
    private final List<DroneWaypoint> waypoints = new ArrayList<DroneWaypoint>();
    private int waypointIndex = 0;
    private int tickCounter = 0;
    private boolean permanentlyRecalled = false;
    private volatile long lastServerTickMs = System.currentTimeMillis();

    // Direct manual drive state (with 650ms dead-man auto-brake)
    private double driveThrottle = 0.0D;
    private double driveSteer = 0.0D;
    private long lastDriveInputMs = 0L;

    // Client-side smooth visual animation state
    public float treadPhase = 0.0F;
    public float radarAngle = 0.0F;

    public EntityGroundRover(World world) {
        super(world);
        this.setSize(1.25F, 0.95F);
        this.stepHeight = 1.0F;
        this.noClip = false;
        this.isImmuneToFire = true;
        this.ignoreFrustumCheck = true;
    }

    public void initializeNew(String id, String name, String owner, int tierVal, int initialEnergy,
        int dim, double hx, double hy, double hz) {
        this.droneId = (id != null && !id.isEmpty()) ? id : DroneSaveIndex.newDroneId("rov");
        this.tier = tierVal >= 2 ? 2 : 1;
        this.maxEnergy = this.tier >= 2 ? MAX_ENERGY_MK2 : MAX_ENERGY_MK1;
        this.energy = initialEnergy >= 0 ? Math.min(this.maxEnergy, initialEnergy) : this.maxEnergy;
        this.droneName = (name != null && !name.trim().isEmpty())
            ? name.trim()
            : (this.tier >= 2 ? "重型工程勘探车 Mk.II" : "重型履带巡逻车 Mk.I");
        this.ownerName = owner != null ? owner : "";
        this.homeDim = dim;
        this.homeX = hx;
        this.homeY = clampY(hy);
        this.homeZ = hz;
        this.targetX = hx;
        this.targetY = clampY(hy);
        this.targetZ = hz;
        this.mode = DroneMode.IDLE_HOVER;
        this.statusNote = "驻车待命";
        this.lastServerTickMs = System.currentTimeMillis();
        syncWatchers();
    }

    @Override
    protected void entityInit() {
        this.dataWatcher.addObject(DW_MODE, Byte.valueOf((byte) DroneMode.IDLE_HOVER.code));
        this.dataWatcher.addObject(DW_ENERGY_PCT, Integer.valueOf(100));
        this.dataWatcher.addObject(DW_TIER, Byte.valueOf((byte) 1));
        this.dataWatcher.addObject(DW_NAME, "重型履带巡逻车");
    }

    @Override
    public boolean canBeCollidedWith() {
        return !this.isDead;
    }

    @Override
    public boolean attackEntityFrom(DamageSource source, float amount) {
        return false;
    }

    @Override
    protected void fall(float distance) {}

    @Override
    public void onUpdate() {
        super.onUpdate();
        this.prevPosX = this.posX;
        this.prevPosY = this.posY;
        this.prevPosZ = this.posZ;
        this.fallDistance = 0.0F;

        if (this.worldObj == null) return;

        if (this.worldObj.isRemote) {
            this.radarAngle = (this.radarAngle + 5.5F) % 360.0F;
            double spd = Math.hypot(this.posX - this.prevPosX, this.posZ - this.prevPosZ);
            if (spd > 0.01D) {
                this.treadPhase = (float) ((this.treadPhase + spd * 3.0D) % 1.0D);
            }
            return;
        }

        if (this.droneId == null || this.droneId.isEmpty()) {
            this.droneId = DroneSaveIndex.newDroneId("rov");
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
        tickGroundMovement();

        if (tickCounter % 4 == 0) {
            syncWatchers();
            DroneSaveIndex.updateSnapshot(this, false);
        }
    }

    private void tickPowerAndCharging() {
        int curDim = this.worldObj.provider != null ? this.worldObj.provider.dimensionId : 0;
        double distHome = (curDim == this.homeDim)
            ? Math.hypot(this.posX - this.homeX, this.posZ - this.homeZ)
            : 9999.0D;

        if (distHome <= 4.0D && this.energy < this.maxEnergy) {
            this.charging = true;
            this.energy = Math.min(this.maxEnergy, this.energy + 400);
            if (this.mode == DroneMode.LOW_BATTERY && getEnergyPct() >= 25) {
                this.mode = DroneMode.IDLE_HOVER;
                this.statusNote = "充电恢复驻车待命";
            }
        } else {
            this.charging = false;
        }

        if (DroneSaveIndex.isInfiniteEnergy()) {
            if (this.energy < this.maxEnergy) this.energy = this.maxEnergy;
            if (this.mode == DroneMode.LOW_BATTERY) {
                this.mode = DroneMode.IDLE_HOVER;
                this.statusNote = "驻车待命（无限能源）";
            }
            return;
        }

        boolean moving = (this.mode == DroneMode.MOVING || this.mode == DroneMode.PATROL
            || this.mode == DroneMode.RETURNING || this.mode == DroneMode.DIRECT_DRIVE);
        int drain = moving ? (this.tier >= 2 ? 8 : 5) : 1;
        if (!this.charging && this.energy > 0) {
            this.energy = Math.max(0, this.energy - drain);
        }

        if (this.energy <= 0) {
            this.mode = DroneMode.LOW_BATTERY;
            this.driveThrottle = 0.0D;
            this.driveSteer = 0.0D;
            this.statusNote = "电量耗尽，履带锁定制动";
        } else if (getEnergyPct() < 15 && this.mode != DroneMode.RETURNING && this.mode != DroneMode.DIRECT_DRIVE
            && distHome > 4.5D && curDim == this.homeDim) {
            this.mode = DroneMode.RETURNING;
            this.targetX = this.homeX;
            this.targetY = clampY(this.homeY);
            this.targetZ = this.homeZ;
            this.statusNote = "电量低于 15%，自动返航充电";
        }
    }

    private void tickGroundMovement() {
        // Always ensure grounded gently if floating 1-2 blocks above solid ground
        snapToGroundStep();

        if (this.mode == DroneMode.DIRECT_DRIVE) {
            long now = System.currentTimeMillis();
            if ((now - this.lastDriveInputMs) > DIRECT_DRIVE_DEADMAN_MS) {
                // Dead-man switch: release keys or connection drop -> automatic safe brake!
                this.driveThrottle = 0.0D;
                this.driveSteer = 0.0D;
                this.mode = DroneMode.IDLE_HOVER;
                this.statusNote = "松键自动驻车制动";
                this.motionX = 0.0D;
                this.motionY = 0.0D;
                this.motionZ = 0.0D;
                syncWatchers();
                DroneSaveIndex.updateSnapshot(this, true);
                return;
            }

            if (Math.abs(this.driveSteer) > 0.01D) {
                float turnRate = (this.tier >= 2 ? 7.5F : 6.0F);
                this.rotationYaw = wrapDegrees(this.rotationYaw + (float) (this.driveSteer * turnRate));
            }

            if (Math.abs(this.driveThrottle) > 0.01D) {
                double rad = Math.toRadians(this.rotationYaw);
                double fx = -Math.sin(rad);
                double fz = Math.cos(rad);
                double speed = getMaxSpeed() * this.driveThrottle;
                StepOutcome step = tryGroundStep(this.posX + fx * speed, this.posZ + fz * speed);
                if (step.status == StepStatus.OK) {
                    this.motionX = step.x - this.posX;
                    this.motionY = step.y - this.posY;
                    this.motionZ = step.z - this.posZ;
                    this.setPosition(step.x, step.y, step.z);
                    this.targetX = step.x;
                    this.targetY = step.y;
                    this.targetZ = step.z;
                    this.statusNote = this.driveThrottle > 0 ? "网页直控前进中" : "网页直控倒车中";
                } else if (step.status == StepStatus.UNLOADED) {
                    this.mode = DroneMode.EDGE_HOLD;
                    this.driveThrottle = 0.0D;
                    this.statusNote = "前方为未加载区块边缘，自动制动";
                    syncWatchers();
                    DroneSaveIndex.updateSnapshot(this, true);
                } else {
                    this.motionX = 0.0D;
                    this.motionZ = 0.0D;
                    this.statusNote = step.reason;
                }
            } else {
                this.motionX = 0.0D;
                this.motionZ = 0.0D;
                this.statusNote = Math.abs(this.driveSteer) > 0.01D ? "原地履带转向中" : "直控驻车";
            }
            return;
        }

        if (this.mode == DroneMode.IDLE_HOVER || this.mode == DroneMode.EDGE_HOLD
            || this.mode == DroneMode.OBSTACLE_HOLD || this.mode == DroneMode.LOW_BATTERY) {
            this.motionX = 0.0D;
            this.motionY = 0.0D;
            this.motionZ = 0.0D;
            return;
        }

        // Waypoint / Patrol / RTH open-terrain ground navigation
        double dx = this.targetX - this.posX;
        double dz = this.targetZ - this.posZ;
        double distHz = Math.hypot(dx, dz);

        if (distHz <= 0.75D) {
            this.motionX = 0.0D;
            this.motionY = 0.0D;
            this.motionZ = 0.0D;
            if (this.mode == DroneMode.PATROL && !this.waypoints.isEmpty()) {
                this.waypointIndex = (this.waypointIndex + 1) % this.waypoints.size();
                DroneWaypoint next = this.waypoints.get(this.waypointIndex);
                this.targetX = next.x;
                this.targetY = clampY(next.y);
                this.targetZ = next.z;
                this.statusNote = "巡航前往路径点 #" + (this.waypointIndex + 1);
            } else if (this.mode == DroneMode.RETURNING) {
                this.mode = DroneMode.IDLE_HOVER;
                this.statusNote = "已返航至充电基座";
            } else {
                this.mode = DroneMode.IDLE_HOVER;
                this.statusNote = "已抵达目标并驻车";
            }
            syncWatchers();
            DroneSaveIndex.updateSnapshot(this, true);
            return;
        }

        double speed = Math.min(getMaxSpeed(), distHz);
        double baseAngle = Math.atan2(dz, dx);
        double[] tryAngles = new double[] { 0.0D, 0.61D, -0.61D, 1.22D, -1.22D }; // 0, +-35 deg, +-70 deg
        StepOutcome chosen = null;
        double chosenAngle = baseAngle;

        for (double delta : tryAngles) {
            double ang = baseAngle + delta;
            double nx = this.posX + Math.cos(ang) * speed;
            double nz = this.posZ + Math.sin(ang) * speed;
            StepOutcome res = tryGroundStep(nx, nz);
            if (res.status == StepStatus.UNLOADED) {
                this.mode = DroneMode.EDGE_HOLD;
                this.statusNote = "前方为未加载区块边缘，安全驻车";
                this.motionX = 0.0D;
                this.motionZ = 0.0D;
                syncWatchers();
                DroneSaveIndex.updateSnapshot(this, true);
                return;
            }
            if (res.status == StepStatus.OK) {
                chosen = res;
                chosenAngle = ang;
                break;
            }
        }

        if (chosen == null) {
            this.mode = DroneMode.OBSTACLE_HOLD;
            this.statusNote = "前方地形阻挡/熔岩/悬崖，安全制动";
            this.motionX = 0.0D;
            this.motionZ = 0.0D;
            syncWatchers();
            DroneSaveIndex.updateSnapshot(this, true);
            return;
        }

        // Convert world angle (dx, dz) to MC yaw (yaw=0 -> +Z, yaw=-90 -> +X)
        this.rotationYaw = wrapDegrees((float) Math.toDegrees(Math.atan2(-Math.cos(chosenAngle), Math.sin(chosenAngle))));
        this.motionX = chosen.x - this.posX;
        this.motionY = chosen.y - this.posY;
        this.motionZ = chosen.z - this.posZ;
        this.setPosition(chosen.x, chosen.y, chosen.z);
    }

    private enum StepStatus { OK, UNLOADED, BLOCKED }

    private static final class StepOutcome {
        final StepStatus status;
        final double x;
        final double y;
        final double z;
        final String reason;

        StepOutcome(StepStatus status, double x, double y, double z, String reason) {
            this.status = status;
            this.x = x; this.y = y; this.z = z;
            this.reason = reason;
        }
    }

    private StepOutcome tryGroundStep(double nx, double nz) {
        int bx = MathHelper.floor_double(nx);
        int curY = MathHelper.floor_double(this.posY + 0.05D);
        int bz = MathHelper.floor_double(nz);

        if (curY < 2 || curY > 252) {
            return new StepOutcome(StepStatus.BLOCKED, nx, this.posY, nz, "超出安全高度范围");
        }
        // ZERO-IMPLICIT-CHUNK-LOAD GUARD
        if (!this.worldObj.blockExists(bx, curY, bz)) {
            return new StepOutcome(StepStatus.UNLOADED, nx, this.posY, nz, "未加载区块");
        }

        // Determine target ground Y: level (0), step up (+1), or step down (-1..-2)
        int targetFloorY = -1;
        if (!isSolid(bx, curY, bz) && !isSolid(bx, curY + 1, bz)) {
            // Check floor beneath (allow descending up to 2 blocks; reject >3 block cliffs)
            for (int drop = 1; drop <= 3; drop++) {
                int fy = curY - drop;
                if (fy < 1) break;
                if (isHazardousFluid(bx, fy, bz)) {
                    return new StepOutcome(StepStatus.BLOCKED, nx, this.posY, nz, "前方熔岩/水体，自动制动");
                }
                if (isSolid(bx, fy, bz)) {
                    targetFloorY = fy + 1;
                    break;
                }
            }
            if (targetFloorY < 0) {
                return new StepOutcome(StepStatus.BLOCKED, nx, this.posY, nz, "前方陡崖 (>3 格)，防坠落制动");
            }
        } else if (isSolid(bx, curY, bz) && !isSolid(bx, curY + 1, bz) && !isSolid(bx, curY + 2, bz)) {
            // 1-block step up!
            targetFloorY = curY + 1;
        } else {
            return new StepOutcome(StepStatus.BLOCKED, nx, this.posY, nz, "前方墙体/障碍阻挡，自动制动");
        }

        if (isHazardousFluid(bx, targetFloorY, bz) || isHazardousFluid(bx, targetFloorY - 1, bz)) {
            return new StepOutcome(StepStatus.BLOCKED, nx, this.posY, nz, "前方熔岩/水体，自动制动");
        }
        return new StepOutcome(StepStatus.OK, nx, (double) targetFloorY, nz, "");
    }

    private void snapToGroundStep() {
        int bx = MathHelper.floor_double(this.posX);
        int by = MathHelper.floor_double(this.posY);
        int bz = MathHelper.floor_double(this.posZ);
        if (by <= 1 || by >= 253 || !this.worldObj.blockExists(bx, by, bz)) return;
        if (!isSolid(bx, by - 1, bz) && !isHazardousFluid(bx, by - 1, bz)) {
            double ny = Math.max(1.0D, this.posY - 0.35D);
            int nby = MathHelper.floor_double(ny);
            if (isSolid(bx, nby - 1, bz)) {
                this.setPosition(this.posX, (double) nby, this.posZ);
            } else {
                this.setPosition(this.posX, ny, this.posZ);
            }
        }
    }

    private boolean isSolid(int x, int y, int z) {
        if (y < 0 || y > 255 || !this.worldObj.blockExists(x, y, z)) return true;
        Block b = this.worldObj.getBlock(x, y, z);
        return b != null && b.getMaterial() != null && b.getMaterial().blocksMovement();
    }

    private boolean isHazardousFluid(int x, int y, int z) {
        if (y < 0 || y > 255 || !this.worldObj.blockExists(x, y, z)) return false;
        Block b = this.worldObj.getBlock(x, y, z);
        if (b == null || b.getMaterial() == null) return false;
        Material m = b.getMaterial();
        return m == Material.lava || m == Material.water || m == Material.fire;
    }

    @Override
    public boolean interactFirst(EntityPlayer player) {
        if (this.worldObj.isRemote || player == null) return true;
        boolean isOwner = this.ownerName.isEmpty() || this.ownerName.equalsIgnoreCase(player.getCommandSenderName());
        boolean isOp = player.canCommandSenderUseCommand(2, "op");

        if (player.isSneaking()) {
            if (!isOwner && !isOp) {
                player.addChatMessage(new ChatComponentText("\u00A7c[GridDeck] 仅所有者 (" + this.ownerName + ") 或 OP 可回收此履带车"));
                return true;
            }
            ItemStack item = ItemGroundRover.createFromEntity(this);
            if (!player.inventory.addItemStackToInventory(item)) {
                EntityItem drop = new EntityItem(this.worldObj, player.posX, player.posY + 0.5D, player.posZ, item);
                this.worldObj.spawnEntityInWorld(drop);
            }
            this.permanentlyRecalled = true;
            this.setDead();
            DroneSaveIndex.unregisterLive(this, true);
            player.addChatMessage(new ChatComponentText("\u00A7a[GridDeck] 已回收陆地载具「" + this.droneName + "」"));
            return true;
        }

        player.addChatMessage(new ChatComponentText(String.format(
            "\u00A76[GridDeck] %s (陆地 Mk.%d) · 状态:%s · 电量:%d%% · 视野半径:%d 格（潜行右键回收）",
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

    @Override
    public void recallAndRemove() {
        this.permanentlyRecalled = true;
        this.setDead();
    }

    // ---- Command & Direct Drive Mutators ----

    @Override
    public void issueMove(double tx, double ty, double tz) {
        if (!DroneSaveIndex.isInfiniteEnergy() && this.energy <= 0) {
            this.mode = DroneMode.LOW_BATTERY;
            this.statusNote = "电量耗尽，无法行驶";
            return;
        }
        this.driveThrottle = 0.0D;
        this.driveSteer = 0.0D;
        this.targetX = tx;
        this.targetY = clampY(ty);
        this.targetZ = tz;
        this.mode = DroneMode.MOVING;
        this.statusNote = String.format("驶往 (%.0f, %.0f)", Double.valueOf(tx), Double.valueOf(tz));
        syncWatchers();
        DroneSaveIndex.updateSnapshot(this, true);
    }

    @Override
    public void issueHover() {
        this.driveThrottle = 0.0D;
        this.driveSteer = 0.0D;
        this.targetX = this.posX;
        this.targetY = clampY(this.posY);
        this.targetZ = this.posZ;
        this.mode = DroneMode.IDLE_HOVER;
        this.statusNote = "指令驻车制动";
        syncWatchers();
        DroneSaveIndex.updateSnapshot(this, true);
    }

    @Override
    public void issueReturnHome() {
        this.driveThrottle = 0.0D;
        this.driveSteer = 0.0D;
        this.targetX = this.homeX;
        this.targetY = clampY(this.homeY);
        this.targetZ = this.homeZ;
        this.mode = DroneMode.RETURNING;
        this.statusNote = "正在沿地表返航至基座";
        syncWatchers();
        DroneSaveIndex.updateSnapshot(this, true);
    }

    @Override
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
        this.driveThrottle = 0.0D;
        this.driveSteer = 0.0D;
        this.waypointIndex = 0;
        DroneWaypoint first = this.waypoints.get(0);
        this.targetX = first.x;
        this.targetY = clampY(first.y);
        this.targetZ = first.z;
        this.mode = DroneMode.PATROL;
        this.statusNote = "路径点巡航 #1 / " + this.waypoints.size();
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
    public boolean issueDirectControl(double throttle, double steer, boolean brake) {
        if (brake) {
            issueHover();
            return true;
        }
        if (!DroneSaveIndex.isInfiniteEnergy() && this.energy <= 0) {
            this.mode = DroneMode.LOW_BATTERY;
            this.statusNote = "电量耗尽，无法直控行驶";
            return true;
        }
        this.driveThrottle = Math.max(-1.0D, Math.min(1.0D, throttle));
        this.driveSteer = Math.max(-1.0D, Math.min(1.0D, steer));
        this.lastDriveInputMs = System.currentTimeMillis();
        this.mode = DroneMode.DIRECT_DRIVE;
        this.statusNote = "网页方向直控中";
        syncWatchers();
        return true;
    }

    @Override
    public void setDroneName(String newName) {
        if (newName == null || newName.trim().isEmpty()) return;
        String clean = newName.trim();
        this.droneName = clean.length() > 32 ? clean.substring(0, 32) : clean;
        syncWatchers();
        DroneSaveIndex.updateSnapshot(this, true);
    }

    // ---- Getters & DTO Export ----

    @Override public String getDroneId() { return droneId; }
    @Override public String getVehicleClass() { return "ground"; }
    @Override public int getTier() { return tier; }
    @Override
    public boolean isAliveAndLoaded() {
        return !this.isDead && this.worldObj != null && (System.currentTimeMillis() - this.lastServerTickMs) < 5_000L;
    }
    public String getDroneName() { return droneName; }
    public String getOwnerName() { return ownerName; }
    public int getEnergy() { return energy; }
    public int getMaxEnergy() { return maxEnergy; }
    public int getEnergyPct() { return maxEnergy <= 0 ? 100 : Math.max(0, Math.min(100, (int) Math.round(energy * 100.0D / maxEnergy))); }
    public int getBaseRadius() { return tier >= 2 ? RADIUS_MK2 : RADIUS_MK1; }
    public double getMaxSpeed() { return tier >= 2 ? SPEED_MK2 : SPEED_MK1; }

    public int getWatchedModeCode() { return this.dataWatcher.getWatchableObjectByte(DW_MODE); }
    public int getWatchedTier() { return this.dataWatcher.getWatchableObjectByte(DW_TIER); }

    private void syncWatchers() {
        this.dataWatcher.updateObject(DW_MODE, Byte.valueOf((byte) this.mode.code));
        this.dataWatcher.updateObject(DW_ENERGY_PCT, Integer.valueOf(getEnergyPct()));
        this.dataWatcher.updateObject(DW_TIER, Byte.valueOf((byte) this.tier));
        this.dataWatcher.updateObject(DW_NAME, this.droneName != null ? this.droneName : "重型履带巡逻车");
    }

    @Override
    public DroneInfo toDroneInfo(int maxMobileRadius) {
        DroneInfo d = new DroneInfo();
        d.droneId = this.droneId;
        d.vehicleClass = "ground";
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
        d.yaw = Math.round(wrapDegrees(this.rotationYaw) * 10.0F) / 10.0F;
        d.mode = this.mode.id;
        d.statusNote = this.statusNote;
        d.energy = this.energy;
        d.maxEnergy = this.maxEnergy;
        d.energyPct = getEnergyPct();
        d.radius = Math.max(4, Math.min(getBaseRadius(), maxMobileRadius));
        d.speed = getMaxSpeed();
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

    @Override
    protected void readEntityFromNBT(NBTTagCompound tag) {
        this.droneId = tag.getString("GridDeckDroneId");
        if (this.droneId == null || this.droneId.isEmpty()) {
            this.droneId = DroneSaveIndex.newDroneId("rov");
        }
        this.droneName = tag.hasKey("GridDeckDroneName") ? tag.getString("GridDeckDroneName") : "重型履带巡逻车";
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
        DroneMode m = DroneMode.fromId(tag.getString("GridDeckMode"));
        this.mode = (m == DroneMode.DIRECT_DRIVE) ? DroneMode.IDLE_HOVER : m;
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
        tag.setString("GridDeckDroneName", this.droneName != null ? this.droneName : "重型履带巡逻车");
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
        tag.setString("GridDeckMode", this.mode == DroneMode.DIRECT_DRIVE ? DroneMode.IDLE_HOVER.id : this.mode.id);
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
        if (Double.isNaN(y) || Double.isInfinite(y)) return 64.0D;
        return Math.max(1.0D, Math.min(253.0D, y));
    }

    private static float wrapDegrees(float deg) {
        float d = deg % 360.0F;
        if (d >= 180.0F) d -= 360.0F;
        if (d < -180.0F) d += 360.0F;
        return d;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0D) / 100.0D;
    }
}
