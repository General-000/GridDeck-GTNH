package com.general000.griddeck.ext.vehicle.bridge;

import java.util.List;

import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.item.ItemStack;
import net.minecraft.util.MathHelper;
import net.minecraft.world.World;

import com.general000.griddeck.ext.vehicle.model.DroneMode;
import com.general000.griddeck.ext.vehicle.model.DroneWaypoint;

/**
 * GridDeck VEH-2 Heavy Tracked Ground Rover entity.
 * <p>
 * Explicitly extends {@link AbstractGridDeckVehicle} (bypassing MC 1.7.10 vanilla ground pathfinding freezes).
 * Features deterministic terrain-following physics, 1-block step climbing, lava/water/cliff
 * safety braking, lateral obstacle steering detours for open-terrain waypoint navigation,
 * strict zero-implicit-chunk-load {@code EDGE_HOLD}, and 650ms dead-man-switch Web direct drive.
 */
public class EntityGroundRover extends AbstractGridDeckVehicle {

    public static final int MAX_ENERGY_MK1 = 600_000;
    public static final int MAX_ENERGY_MK2 = 1_500_000;
    public static final int RADIUS_MK1 = 14;
    public static final int RADIUS_MK2 = 18;
    public static final double SPEED_MK1 = 0.26D; // 5.2 blocks/sec
    public static final double SPEED_MK2 = 0.34D; // 6.8 blocks/sec
    public static final int MAX_PATROL_WAYPOINTS = 16;
    public static final long DIRECT_DRIVE_DEADMAN_MS = 650L;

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
    }

    @Override
    protected String idPrefix() {
        return "rov";
    }

    @Override
    protected String defaultNameForTier(int tierVal) {
        return tierVal >= 2 ? "重型工程勘探车 Mk.II" : "重型履带巡逻车 Mk.I";
    }

    @Override
    protected String defaultIdleNote() {
        return "驻车待命";
    }

    @Override
    protected String recallDeniedLabel() {
        return "履带车";
    }

    @Override
    protected String recallSuccessLabel() {
        return "陆地载具";
    }

    @Override
    protected String statusChatFormat() {
        return "\u00A76[GridDeck] %s (陆地 Mk.%d) · 状态:%s · 电量:%d%% · 视野半径:%d 格（潜行右键回收）";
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
        return 4;
    }

    @Override
    protected double clampSafeY(double y) {
        if (Double.isNaN(y) || Double.isInfinite(y)) return 64.0D;
        return Math.max(1.0D, Math.min(253.0D, y));
    }

    @Override
    public String getVehicleClass() {
        return "ground";
    }

    @Override
    public int getBaseRadius() {
        return tier >= 2 ? RADIUS_MK2 : RADIUS_MK1;
    }

    public double getMaxSpeed() {
        return tier >= 2 ? SPEED_MK2 : SPEED_MK1;
    }

    @Override
    protected double getNominalSpeed() {
        return getMaxSpeed();
    }

    @Override
    public ItemStack createRecallItemStack() {
        return ItemGroundRover.INSTANCE != null ? ItemGroundRover.createFromEntity(this) : null;
    }

    @Override
    protected void tickClientAnimation() {
        this.radarAngle = (this.radarAngle + 5.5F) % 360.0F;
        double spd = Math.hypot(this.posX - this.prevPosX, this.posZ - this.prevPosZ);
        if (spd > 0.01D) {
            this.treadPhase = (float) ((this.treadPhase + spd * 3.0D) % 1.0D);
        }
    }

    @Override
    protected void tickPowerAndCharging() {
        int curDim = getDimensionId();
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
            this.targetY = clampSafeY(this.homeY);
            this.targetZ = this.homeZ;
            this.statusNote = "电量低于 15%，自动返航充电";
        }
    }

    @Override
    protected void tickVehicleMotion() {
        snapToGroundStep();

        if (this.mode == DroneMode.DIRECT_DRIVE) {
            long now = System.currentTimeMillis();
            if ((now - this.lastDriveInputMs) > DIRECT_DRIVE_DEADMAN_MS) {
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
                this.targetY = clampSafeY(next.y);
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
        double[] tryAngles = new double[] { 0.0D, 0.61D, -0.61D, 1.22D, -1.22D };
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
        if (!this.worldObj.blockExists(bx, curY, bz)) {
            return new StepOutcome(StepStatus.UNLOADED, nx, this.posY, nz, "未加载区块");
        }

        int targetFloorY = -1;
        if (!isSolid(bx, curY, bz) && !isSolid(bx, curY + 1, bz)) {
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
    public void issueMove(double tx, double ty, double tz) {
        if (!DroneSaveIndex.isInfiniteEnergy() && this.energy <= 0) {
            this.mode = DroneMode.LOW_BATTERY;
            this.statusNote = "电量耗尽，无法行驶";
            return;
        }
        this.driveThrottle = 0.0D;
        this.driveSteer = 0.0D;
        this.targetX = tx;
        this.targetY = clampSafeY(ty);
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
        this.targetY = clampSafeY(this.posY);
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
        super.issueReturnHome();
        this.statusNote = "正在沿地表返航至基座";
        DroneSaveIndex.updateSnapshot(this, true);
    }

    @Override
    public void issueSetPatrol(List<DroneWaypoint> list) {
        this.driveThrottle = 0.0D;
        this.driveSteer = 0.0D;
        super.issueSetPatrol(list);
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
        DroneSaveIndex.updateSnapshot(this, false);
        return true;
    }
}
