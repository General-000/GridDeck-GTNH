package com.general000.griddeck.ext.vehicle.bridge;

import java.io.File;
import java.util.List;

import net.minecraft.block.Block;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.ext.vehicle.model.DroneInfo;
import com.general000.griddeck.ext.vehicle.model.DroneWaypoint;

/**
 * MC 1.7.10 / Forge implementation of {@link VehicleWorldBridge} supporting both
 * flying {@link EntityScoutDrone} and tracked {@link EntityGroundRover}.
 * Strictly guards against implicit chunk or dimension loading.
 */
public final class Vehicle1_7_WorldBridge implements VehicleWorldBridge {

    private final Logger log;

    public Vehicle1_7_WorldBridge(Logger log) {
        this.log = log;
    }

    @Override
    public void reloadForCurrentWorld() {
        DroneSaveIndex.initForWorld(getWorldSaveDataDir(), log);
    }

    @Override
    public void onServerStopping() {
        DroneSaveIndex.flushAndClear();
    }

    @Override
    public File getWorldSaveDataDir() {
        File saveRoot = DimensionManager.getCurrentSaveRootDirectory();
        if (saveRoot == null) return null;
        return new File(saveRoot, "data");
    }

    @Override
    public void setInfiniteEnergy(boolean infinite) {
        DroneSaveIndex.setInfiniteEnergy(infinite);
    }

    @Override
    public List<DroneInfo> listAllDrones(int maxMobileRadius) {
        return DroneSaveIndex.listAll(maxMobileRadius);
    }

    @Override
    public DroneInfo findDrone(String droneId, int maxMobileRadius) {
        return DroneSaveIndex.find(droneId, maxMobileRadius);
    }

    @Override
    public ActionOutcome spawnDrone(int dim, double x, double y, double z, int tier, String vehicleClass,
        String owner, String name, int maxMobileRadius) {
        WorldServer ws = DimensionManager.getWorld(dim);
        if (ws == null) {
            return ActionOutcome.failure("world_unloaded", "维度 D" + dim + " 未加载，拒绝隐式加载维度");
        }
        int bx = (int) Math.floor(x);
        int by = Math.max(2, Math.min(253, (int) Math.floor(y)));
        int bz = (int) Math.floor(z);
        if (!ws.blockExists(bx, by, bz)) {
            return ActionOutcome.failure("chunk_unloaded", "目标坐标所在区块未加载，无法投放载具");
        }

        boolean isGround = "ground".equalsIgnoreCase(vehicleClass);
        if (isGround) {
            // Find nearest solid floor at or below requested Y (within 16 blocks) so rovers spawn cleanly grounded
            double groundY = Math.max(2.0D, Math.min(252.0D, y));
            int scanY = Math.max(2, Math.min(252, (int) Math.floor(y)));
            for (int dy = 0; dy <= 16 && (scanY - dy) >= 2; dy++) {
                int cy = scanY - dy;
                Block below = ws.getBlock(bx, cy - 1, bz);
                Block at = ws.getBlock(bx, cy, bz);
                boolean solidBelow = below != null && below.getMaterial() != null && below.getMaterial().blocksMovement();
                boolean freeAt = at == null || at.getMaterial() == null || !at.getMaterial().blocksMovement();
                if (solidBelow && freeAt) {
                    groundY = (double) cy;
                    break;
                }
            }
            EntityGroundRover rover = new EntityGroundRover(ws);
            rover.setPosition(x, groundY, z);
            rover.initializeNew(DroneSaveIndex.newDroneId("rov"), name, owner, tier, -1, dim, x, groundY, z);
            if (!ws.spawnEntityInWorld(rover)) {
                return ActionOutcome.failure("spawn_failed", "世界拒绝生成陆地载具实体");
            }
            DroneSaveIndex.registerLive(rover);
            DroneSaveIndex.updateSnapshot(rover, true);
            return ActionOutcome.success("已部署陆地载具「" + rover.getDroneName() + "」", rover.toDroneInfo(maxMobileRadius));
        }

        EntityScoutDrone drone = new EntityScoutDrone(ws);
        double sy = Math.max(2.0D, Math.min(253.0D, y));
        drone.setPosition(x, sy, z);
        drone.initializeNew(DroneSaveIndex.newDroneId("drn"), name, owner, tier, -1, dim, x, sy, z);
        if (!ws.spawnEntityInWorld(drone)) {
            return ActionOutcome.failure("spawn_failed", "世界拒绝生成无人机实体");
        }
        DroneSaveIndex.registerLive(drone);
        DroneSaveIndex.updateSnapshot(drone, true);
        return ActionOutcome.success("已部署无人机「" + drone.getDroneName() + "」", drone.toDroneInfo(maxMobileRadius));
    }

    @Override
    public ActionOutcome commandMove(String droneId, double tx, double ty, double tz, int maxMobileRadius) {
        GridDeckVehicleEntity e = DroneSaveIndex.getLive(droneId);
        if (e == null) {
            return ActionOutcome.failure("unloaded", "载具当前位于未加载区块或离线");
        }
        e.issueMove(tx, ty, tz);
        return ActionOutcome.success("ground".equals(e.getVehicleClass()) ? "已下发地面驶往指令" : "已下发飞行指令",
            e.toDroneInfo(maxMobileRadius));
    }

    @Override
    public ActionOutcome commandHover(String droneId, int maxMobileRadius) {
        GridDeckVehicleEntity e = DroneSaveIndex.getLive(droneId);
        if (e == null) {
            return ActionOutcome.failure("unloaded", "载具当前位于未加载区块或离线");
        }
        e.issueHover();
        return ActionOutcome.success("ground".equals(e.getVehicleClass()) ? "已驻车制动" : "已切换悬停待命",
            e.toDroneInfo(maxMobileRadius));
    }

    @Override
    public ActionOutcome commandReturnHome(String droneId, int maxMobileRadius) {
        GridDeckVehicleEntity e = DroneSaveIndex.getLive(droneId);
        if (e == null) {
            return ActionOutcome.failure("unloaded", "载具当前位于未加载区块或离线");
        }
        e.issueReturnHome();
        return ActionOutcome.success("已下发返航指令", e.toDroneInfo(maxMobileRadius));
    }

    @Override
    public ActionOutcome commandSetPatrol(String droneId, List<DroneWaypoint> waypoints, int maxMobileRadius) {
        GridDeckVehicleEntity e = DroneSaveIndex.getLive(droneId);
        if (e == null) {
            return ActionOutcome.failure("unloaded", "载具当前位于未加载区块或离线");
        }
        if ("air".equals(e.getVehicleClass()) && e.getTier() < 2) {
            return ActionOutcome.failure("tier_required", "空中多点自动巡航需要 Mk.II 工业巡检无人机");
        }
        e.issueSetPatrol(waypoints);
        return ActionOutcome.success("已启动多点巡航（" + waypoints.size() + " 个航点）", e.toDroneInfo(maxMobileRadius));
    }

    @Override
    public ActionOutcome commandClearPatrol(String droneId, int maxMobileRadius) {
        GridDeckVehicleEntity e = DroneSaveIndex.getLive(droneId);
        if (e == null) {
            return ActionOutcome.failure("unloaded", "载具当前位于未加载区块或离线");
        }
        e.issueClearPatrol();
        return ActionOutcome.success("已清空巡航航点", e.toDroneInfo(maxMobileRadius));
    }

    @Override
    public ActionOutcome commandDirectDrive(String droneId, double throttle, double steer, boolean brake, int maxMobileRadius) {
        GridDeckVehicleEntity e = DroneSaveIndex.getLive(droneId);
        if (e == null) {
            return ActionOutcome.failure("unloaded", "载具当前位于未加载区块或离线");
        }
        if (!e.issueDirectControl(throttle, steer, brake)) {
            return ActionOutcome.failure("ground_only", "仅陆地履带载具支持网页 WASD 方向直控");
        }
        return ActionOutcome.success(brake ? "已刹停" : "直控指令生效", e.toDroneInfo(maxMobileRadius));
    }

    @Override
    public ActionOutcome commandRecall(String droneId) {
        GridDeckVehicleEntity e = DroneSaveIndex.getLive(droneId);
        if (e != null) {
            e.recallAndRemove();
        }
        DroneSaveIndex.removeRecord(droneId);
        return ActionOutcome.success("载具已回收并注销锚点", null);
    }

    @Override
    public ActionOutcome renameDrone(String droneId, String newName, int maxMobileRadius) {
        GridDeckVehicleEntity e = DroneSaveIndex.getLive(droneId);
        if (e == null) {
            return ActionOutcome.failure("unloaded", "载具位于未加载区块，无法在线改名");
        }
        e.setDroneName(newName);
        return ActionOutcome.success("已重命名为「" + newName.trim() + "」", e.toDroneInfo(maxMobileRadius));
    }
}
