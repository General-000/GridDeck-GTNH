package com.general000.griddeck.ext.vehicle.bridge;

import java.io.File;
import java.util.List;

import net.minecraft.block.Block;
import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ChatComponentText;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.ChunkEvent;
import net.minecraftforge.event.world.WorldEvent;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.ext.vehicle.model.DroneInfo;
import com.general000.griddeck.ext.vehicle.model.DroneWaypoint;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;

/**
 * MC 1.7.10 / Forge implementation of {@link VehicleWorldBridge} supporting both
 * flying {@link EntityScoutDrone} and tracked {@link EntityGroundRover}.
 * <p>
 * Hardened against P0-7 &amp; P0-9:
 * <ul>
 *   <li>Strictly guards against implicit chunk or dimension loading.</li>
 *   <li>Web {@link #commandRecall} safely returns the vehicle {@link ItemStack} to the online owner's
 *       inventory (or drops cleanly at player/vehicle coordinates) when loaded, or persists a tombstone
 *       in {@link DroneSaveIndex} when unloaded so chunk reloads never resurrect recalled vehicles.</li>
 *   <li>Listens to {@code ChunkEvent.Unload} and {@code WorldEvent.Unload} on the server main thread to
 *       flip published snapshots to {@code loaded=false} cleanly.</li>
 * </ul>
 */
public final class Vehicle1_7_WorldBridge implements VehicleWorldBridge {

    private final Logger log;
    private boolean busRegistered = false;

    public Vehicle1_7_WorldBridge(Logger log) {
        this.log = log;
    }

    @Override
    public void reloadForCurrentWorld() {
        DroneSaveIndex.initForWorld(getWorldSaveDataDir(), log);
        if (!busRegistered) {
            try {
                MinecraftForge.EVENT_BUS.register(this);
                busRegistered = true;
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
        }
    }

    @Override
    public void onServerStopping() {
        if (busRegistered) {
            try {
                MinecraftForge.EVENT_BUS.unregister(this);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
            busRegistered = false;
        }
        DroneSaveIndex.flushAndClear();
    }

    @SubscribeEvent
    @SuppressWarnings("unchecked")
    public void onChunkUnload(ChunkEvent.Unload event) {
        if (event == null || event.world == null || event.world.isRemote || event.getChunk() == null) return;
        Chunk chunk = event.getChunk();
        if (chunk.entityLists == null) return;
        for (int i = 0; i < chunk.entityLists.length; i++) {
            List<Entity> list = chunk.entityLists[i];
            if (list == null || list.isEmpty()) continue;
            for (Entity e : list) {
                if (e instanceof GridDeckVehicleEntity) {
                    GridDeckVehicleEntity v = (GridDeckVehicleEntity) e;
                    DroneSaveIndex.unregisterLive(v, v.isPermanentlyRecalled());
                }
            }
        }
    }

    @SubscribeEvent
    public void onWorldUnload(WorldEvent.Unload event) {
        if (event == null || event.world == null || event.world.isRemote || event.world.provider == null) return;
        DroneSaveIndex.markDimensionUnloaded(event.world.provider.dimensionId);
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
    public void setQuotaLimits(int maxPerPlayer, int maxGlobal) {
        DroneSaveIndex.setQuotaLimits(maxPerPlayer, maxGlobal);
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
        GridDeckVehicleEntity live = DroneSaveIndex.getLive(droneId);
        if (live != null) {
            if (live.isPermanentlyRecalled()) {
                return ActionOutcome.failure("already_recalled", "该载具已被回收");
            }
            String owner = live.getOwnerName();
            World entWorld = (live instanceof Entity) ? ((Entity) live).worldObj : null;
            double ex = (live instanceof Entity) ? ((Entity) live).posX : 0.0D;
            double ey = (live instanceof Entity) ? ((Entity) live).posY : 64.0D;
            double ez = (live instanceof Entity) ? ((Entity) live).posZ : 0.0D;

            // Mark permanentlyRecalled, setDead() and unregister BEFORE creating/giving ItemStack (anti-dupe!)
            live.recallAndRemove();
            ItemStack item = live.createRecallItemStack();

            if (item == null) {
                return ActionOutcome.success("载具已回收并注销锚点", null);
            }

            EntityPlayerMP onlineOwner = findOnlinePlayer(owner);
            if (onlineOwner != null) {
                if (onlineOwner.inventory.addItemStackToInventory(item)) {
                    onlineOwner.inventoryContainer.detectAndSendChanges();
                    onlineOwner.addChatMessage(new ChatComponentText(
                        "\u00A7a[GridDeck] 网页远程回收的载具物品已安全存入您的背包。"));
                    return ActionOutcome.success(
                        "载具已安全回收至所有者「" + onlineOwner.getCommandSenderName() + "」背包", null);
                }
                if (onlineOwner.worldObj != null) {
                    EntityItem drop = new EntityItem(
                        onlineOwner.worldObj, onlineOwner.posX, onlineOwner.posY + 0.5D, onlineOwner.posZ, item);
                    drop.delayBeforeCanPickup = 0;
                    onlineOwner.worldObj.spawnEntityInWorld(drop);
                    onlineOwner.addChatMessage(new ChatComponentText(
                        "\u00A7e[GridDeck] 您的背包已满，网页回收的载具物品已安全掉落至您脚下。"));
                    return ActionOutcome.success("所有者背包已满，载具物品已安全掉落至玩家脚下", null);
                }
            }

            // Owner offline or unowned -> drop safely at vehicle's last loaded world position
            if (entWorld != null) {
                EntityItem drop = new EntityItem(entWorld, ex, ey + 0.5D, ez, item);
                drop.delayBeforeCanPickup = 10;
                entWorld.spawnEntityInWorld(drop);
                return ActionOutcome.success("所有者当前离线，载具物品已安全掉落至原坐标", null);
            }
            return ActionOutcome.success("载具已回收并注销锚点", null);
        }

        // Unloaded chunk recall: persist tombstone so chunk reload immediately destroys entity without resurrecting
        DroneInfo persisted = DroneSaveIndex.find(droneId, 32);
        if (persisted == null) {
            return ActionOutcome.failure("not_found", "未找到指定载具");
        }
        DroneSaveIndex.recordTombstone(droneId);
        return ActionOutcome.success(
            "载具位于未加载区块，已写入持久化回收墓碑（区块重新加载时将自动销毁且不会复活）", null);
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

    private static EntityPlayerMP findOnlinePlayer(String username) {
        if (username == null || username.trim().isEmpty()) {
            return null;
        }
        try {
            MinecraftServer srv = MinecraftServer.getServer();
            if (srv == null || srv.getConfigurationManager() == null) {
                return null;
            }
            EntityPlayerMP exact = srv.getConfigurationManager().func_152612_a(username.trim());
            if (exact != null) {
                return exact;
            }
            List<?> list = srv.getConfigurationManager().playerEntityList;
            if (list != null) {
                for (Object o : list) {
                    if (o instanceof EntityPlayerMP) {
                        EntityPlayerMP p = (EntityPlayerMP) o;
                        if (username.trim().equalsIgnoreCase(p.getCommandSenderName())) {
                            return p;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        return null;
    }
}
