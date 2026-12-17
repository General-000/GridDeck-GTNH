package com.general000.griddeck.ext.vehicle.bridge;

import java.io.File;
import java.util.List;

import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.ext.vehicle.model.DroneInfo;
import com.general000.griddeck.ext.vehicle.model.DroneWaypoint;

/**
 * MC 1.7.10 / Forge implementation of {@link VehicleWorldBridge}.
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
    public ActionOutcome spawnDrone(int dim, double x, double y, double z, int tier, String owner, String name, int maxMobileRadius) {
        WorldServer ws = DimensionManager.getWorld(dim);
        if (ws == null) {
            return ActionOutcome.failure("world_unloaded", "维度 D" + dim + " 未加载，拒绝隐式加载维度");
        }
        int bx = (int) Math.floor(x);
        int by = Math.max(2, Math.min(253, (int) Math.floor(y)));
        int bz = (int) Math.floor(z);
        if (!ws.blockExists(bx, by, bz)) {
            return ActionOutcome.failure("chunk_unloaded", "目标坐标所在区块未加载，无法投放无人机");
        }

        EntityScoutDrone drone = new EntityScoutDrone(ws);
        double sy = Math.max(2.0D, Math.min(253.0D, y));
        drone.setPosition(x, sy, z);
        drone.initializeNew(DroneSaveIndex.newDroneId(), name, owner, tier, -1, dim, x, sy, z);
        if (!ws.spawnEntityInWorld(drone)) {
            return ActionOutcome.failure("spawn_failed", "世界拒绝生成无人机实体");
        }
        DroneSaveIndex.registerLive(drone);
        DroneSaveIndex.updateSnapshot(drone, true);
        return ActionOutcome.success("已部署无人机「" + drone.getDroneName() + "」", drone.toDroneInfo(maxMobileRadius));
    }

    @Override
    public ActionOutcome commandMove(String droneId, double tx, double ty, double tz, int maxMobileRadius) {
        EntityScoutDrone e = DroneSaveIndex.getLive(droneId);
        if (e == null) {
            return ActionOutcome.failure("unloaded", "无人机当前位于未加载区块或离线");
        }
        e.issueMove(tx, ty, tz);
        return ActionOutcome.success("已下发飞行指令", e.toDroneInfo(maxMobileRadius));
    }

    @Override
    public ActionOutcome commandHover(String droneId, int maxMobileRadius) {
        EntityScoutDrone e = DroneSaveIndex.getLive(droneId);
        if (e == null) {
            return ActionOutcome.failure("unloaded", "无人机当前位于未加载区块或离线");
        }
        e.issueHover();
        return ActionOutcome.success("已切换悬停待命", e.toDroneInfo(maxMobileRadius));
    }

    @Override
    public ActionOutcome commandReturnHome(String droneId, int maxMobileRadius) {
        EntityScoutDrone e = DroneSaveIndex.getLive(droneId);
        if (e == null) {
            return ActionOutcome.failure("unloaded", "无人机当前位于未加载区块或离线");
        }
        e.issueReturnHome();
        return ActionOutcome.success("已下发返航指令", e.toDroneInfo(maxMobileRadius));
    }

    @Override
    public ActionOutcome commandSetPatrol(String droneId, List<DroneWaypoint> waypoints, int maxMobileRadius) {
        EntityScoutDrone e = DroneSaveIndex.getLive(droneId);
        if (e == null) {
            return ActionOutcome.failure("unloaded", "无人机当前位于未加载区块或离线");
        }
        if (e.getTier() < 2) {
            return ActionOutcome.failure("tier_required", "多点自动巡航需要 Mk.II 工业巡检无人机");
        }
        e.issueSetPatrol(waypoints);
        return ActionOutcome.success("已启动多点巡航（" + waypoints.size() + " 个航点）", e.toDroneInfo(maxMobileRadius));
    }

    @Override
    public ActionOutcome commandClearPatrol(String droneId, int maxMobileRadius) {
        EntityScoutDrone e = DroneSaveIndex.getLive(droneId);
        if (e == null) {
            return ActionOutcome.failure("unloaded", "无人机当前位于未加载区块或离线");
        }
        e.issueClearPatrol();
        return ActionOutcome.success("已清空巡航航点", e.toDroneInfo(maxMobileRadius));
    }

    @Override
    public ActionOutcome commandRecall(String droneId) {
        EntityScoutDrone e = DroneSaveIndex.getLive(droneId);
        if (e != null) {
            e.recallAndRemove();
        }
        DroneSaveIndex.removeRecord(droneId);
        return ActionOutcome.success("无人机已回收并注销锚点", null);
    }

    @Override
    public ActionOutcome renameDrone(String droneId, String newName, int maxMobileRadius) {
        EntityScoutDrone e = DroneSaveIndex.getLive(droneId);
        if (e == null) {
            return ActionOutcome.failure("unloaded", "无人机位于未加载区块，无法在线改名");
        }
        e.setDroneName(newName);
        return ActionOutcome.success("已重命名为「" + e.getDroneName() + "」", e.toDroneInfo(maxMobileRadius));
    }
}
