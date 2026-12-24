package com.general000.griddeck.ext.gt.bridge;

import java.io.File;
import java.util.List;

import net.minecraft.block.Block;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ChatComponentText;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.gt.model.GtActionResult;
import com.general000.griddeck.ext.gt.model.GtBlockInspectResult;
import com.general000.griddeck.ext.gt.model.GtMachineScanResult;
import com.general000.griddeck.ext.gt.model.GtPowerScanResult;

import cpw.mods.fml.common.registry.GameData;

/**
 * Fallback {@link GtWorldBridge} used when GregTech 5 Unofficial is not installed.
 * Still supports safe block inspection, world save directory resolution, and OP same-dim teleport
 * for Link Scanner bookmarks without requiring GT5U.
 */
public final class FallbackGtWorldBridge implements GtWorldBridge {

    private final Gt5uApiProbe probe;
    private final AssetRegistry assets;
    private final Logger log;

    public FallbackGtWorldBridge() {
        this(null, null, null);
    }

    FallbackGtWorldBridge(Gt5uApiProbe probe, AssetRegistry assets, Logger log) {
        this.probe = probe;
        this.assets = assets;
        this.log = log;
    }

    @Override
    public boolean isGtAvailable() {
        return false;
    }

    @Override
    public String getHealthStatus() {
        return probe != null ? probe.healthStatus() : "FAILED";
    }

    @Override
    public String getDetectedVersion() {
        return probe != null ? probe.detectedVersion() : Gt5uApiProbe.detectGregTechModVersion();
    }

    @Override
    public String getHealthDetail() {
        return probe != null ? probe.healthDetail() : "GregTech 5U classes not detected; running FallbackGtWorldBridge";
    }

    @Override
    public GtPowerScanResult scanPower(String requestedOwner, String callerUser) {
        GtPowerScanResult res = new GtPowerScanResult();
        res.gtAvailable = false;
        res.wirelessAvailable = false;
        return res;
    }

    @Override
    public GtMachineScanResult scanMachines() {
        GtMachineScanResult res = new GtMachineScanResult();
        res.gtAvailable = false;
        return res;
    }

    @Override
    public GtActionResult toggleMachine(int dim, int x, int y, int z, boolean enabled, String actor, boolean isOp) {
        return GtActionResult.error("gt_unavailable", "服务端未检测到 GregTech 5U");
    }

    @Override
    public GtBlockInspectResult inspectBlock(int dim, int x, int y, int z) {
        return inspectVanillaOrAeBlock(dim, x, y, z, probe, assets);
    }

    @Override
    public GtActionResult teleportPlayer(String playerName, int dim, int x, int y, int z) {
        return performSameDimTeleport(playerName, dim, x, y, z, log);
    }

    @Override
    public File getWorldSaveDataDir() {
        return resolveWorldSaveDataDir();
    }

    static File resolveWorldSaveDataDir() {
        try {
            File saveRoot = DimensionManager.getCurrentSaveRootDirectory();
            if (saveRoot == null) return null;
            return new File(saveRoot, "data");
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return null;
        }
    }

    static GtBlockInspectResult inspectVanillaOrAeBlock(int dim, int x, int y, int z, Gt5uApiProbe probe,
        AssetRegistry assets) {
        WorldServer ws;
        try {
            ws = DimensionManager.getWorld(dim);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            ws = null;
        }
        if (ws == null || !ws.blockExists(x, y, z)) {
            return GtBlockInspectResult.unloaded(dim, x, y, z);
        }

        GtBlockInspectResult res = new GtBlockInspectResult();
        res.loaded = true;
        res.dim = dim;
        res.x = x;
        res.y = y;
        res.z = z;

        Block block = ws.getBlock(x, y, z);
        int meta = ws.getBlockMetadata(x, y, z);
        TileEntity te = ws.getTileEntity(x, y, z);

        String regName = "";
        if (block != null) {
            try {
                String rn = GameData.getBlockRegistry().getNameForObject(block);
                if (rn != null) regName = rn;
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
        }
        res.blockId = regName;

        String displayName = regName;
        if (block != null) {
            try {
                ItemStack st = new ItemStack(block, 1, meta);
                if (st.getItem() != null) {
                    String dn = st.getDisplayName();
                    if (dn != null && !dn.trim().isEmpty()) {
                        displayName = stripColor(dn);
                    }
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
            if (displayName == null || displayName.trim().isEmpty()) {
                try {
                    String ln = block.getLocalizedName();
                    if (ln != null && !ln.trim().isEmpty()) {
                        displayName = stripColor(ln);
                    }
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                }
            }
        }

        if (regName != null && !regName.isEmpty()) {
            String iconKey = "item:" + regName + "@" + meta;
            res.iconKey = iconKey;
            if (assets != null) {
                assets.registerIconDescriptor(iconKey, "item", regName, meta);
                String localized = assets.getLocalizedName(iconKey);
                if (localized != null && !localized.trim().isEmpty()) {
                    displayName = stripColor(localized);
                } else {
                    assets.requestLocalizedName(iconKey, "item", regName, meta);
                }
            }
        }
        res.displayName = (displayName != null && !displayName.trim().isEmpty())
            ? displayName
            : ("Block (" + x + "," + y + "," + z + ")");

        boolean isAe = (probe != null && probe.isAeTile(te))
            || (regName != null && (regName.startsWith("appliedenergistics2:")
                || regName.startsWith("ae2fc:")
                || regName.startsWith("thaumicenergistics:")));
        if (isAe) {
            res.category = "ae_node";
            res.active = readAeActive(te);
        } else {
            res.category = "other";
            res.active = false;
        }
        return res;
    }

    @SuppressWarnings("unchecked")
    static GtActionResult performSameDimTeleport(String playerName, int dim, int x, int y, int z, Logger log) {
        if (playerName == null || playerName.trim().isEmpty()) {
            return GtActionResult.error("bad_request", "缺少目标玩家名");
        }
        MinecraftServer server;
        try {
            server = MinecraftServer.getServer();
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return GtActionResult.error("server_unavailable", "服务端当前未运行");
        }
        if (server == null || server.getConfigurationManager() == null) {
            return GtActionResult.error("server_unavailable", "服务端当前未运行");
        }

        EntityPlayerMP target = null;
        List<EntityPlayerMP> players = server.getConfigurationManager().playerEntityList;
        if (players != null) {
            for (EntityPlayerMP p : players) {
                if (p != null && playerName.equalsIgnoreCase(p.getCommandSenderName())) {
                    target = p;
                    break;
                }
            }
        }
        if (target == null) {
            return GtActionResult.error("player_offline", "玩家 " + playerName + " 当前不在线，无法传送");
        }
        if (target.dimension != dim) {
            return GtActionResult.error("cross_dimension",
                "目标位于维度 D" + dim + "，你当前位于维度 D" + target.dimension + "，仅支持同维度安全传送");
        }
        WorldServer ws = DimensionManager.getWorld(dim);
        if (ws == null) {
            return GtActionResult.error("world_unloaded", "维度 D" + dim + " 未加载");
        }

        double tx = x + 0.5D;
        double ty = Math.max(1.0D, Math.min(255.0D, y + 1.0D));
        double tz = z + 0.5D;
        try {
            target.fallDistance = 0.0F;
            target.setPositionAndUpdate(tx, ty, tz);
            target.addChatMessage(new ChatComponentText(
                "\u00A7a[GridDeck] 已安全传送至 D" + dim + " (" + x + ", " + y + ", " + z + ")"));
            if (log != null) {
                log.info("[ext.gt] OP {} teleported to D{} ({},{},{})",
                    target.getCommandSenderName(), Integer.valueOf(dim),
                    Integer.valueOf(x), Integer.valueOf(y), Integer.valueOf(z));
            }
            return GtActionResult.ok("已传送至 D" + dim + " (" + x + ", " + y + ", " + z + ")");
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return GtActionResult.error("teleport_failed", "传送失败: " + t.getMessage());
        }
    }

    private static boolean readAeActive(TileEntity te) {
        if (te == null) return false;
        try {
            Object v = te.getClass().getMethod("isActive").invoke(te);
            if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        try {
            Object v = te.getClass().getMethod("isPowered").invoke(te);
            if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        return true;
    }

    static String stripColor(String s) {
        if (s == null) return "";
        return s.replaceAll("\u00A7[0-9a-fA-Fk-oK-OrR]", "").trim();
    }
}
