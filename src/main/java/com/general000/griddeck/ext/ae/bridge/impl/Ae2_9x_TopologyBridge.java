package com.general000.griddeck.ext.ae.bridge.impl;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraftforge.common.util.ForgeDirection;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.ae.bridge.AeTopologyBridge;
import com.general000.griddeck.ext.ae.bridge.block.AeNetworkAnchor;
import com.general000.griddeck.ext.ae.bridge.block.BridgeAnchorRegistry;
import com.general000.griddeck.ext.ae.model.AeTopologySnapshot;

import appeng.api.networking.IGrid;
import appeng.api.networking.IGridBlock;
import appeng.api.networking.IGridHost;
import appeng.api.networking.IGridNode;
import appeng.api.networking.energy.IEnergyGrid;
import appeng.api.networking.pathing.ControllerState;
import appeng.api.networking.pathing.IPathingGrid;
import appeng.api.parts.ICraftingTerminal;
import appeng.api.parts.IInterfaceTerminal;
import appeng.api.parts.IPatternTerminal;
import appeng.api.parts.IPatternTerminalEx;
import appeng.api.util.DimensionalCoord;
import appeng.api.util.IInterfaceViewable;
import appeng.api.util.IReadOnlyCollection;
import appeng.me.GridNode;
import cpw.mods.fml.common.registry.GameRegistry;

/**
 * GTNH 2.9.0 AE2 Network Topology bridge traversing {@link IGrid#getNodes()} on the server main thread
 * with a hard 4096-node safety cap and zero implicit chunk loading.
 */
public final class Ae2_9x_TopologyBridge implements AeTopologyBridge {

    public static final int MAX_NODES = 4096;
    private static final Pattern MC_COLOR = Pattern.compile("\u00A7[0-9A-FK-ORa-fk-or]");

    // Cached reflection handles for appeng.parts.p2p.PartP2PTunnel (avoids transitive gtnhlib CapabilityProvider compile dependency)
    private static volatile boolean p2pResolved = false;
    private static Class<?> p2pClass;
    private static Method p2pGetFrequency;
    private static Method p2pIsOutput;
    private static Method p2pGetCustomName;

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public Set<String> probedCapabilities() {
        return Collections.singleton("ext.ae.topology.read");
    }

    @Override
    public AeTopologySnapshot.RawTopologyData readRawTopologyOnMainThread(String bridgeId, AssetRegistry assets) {
        AeNetworkAnchor te = BridgeAnchorRegistry.get(bridgeId);
        if (te == null) {
            return null;
        }
        AeTopologySnapshot.RawTopologyData raw = new AeTopologySnapshot.RawTopologyData();
        raw.bridgeId = te.getBridgeId();
        raw.name = te.getDisplayName();
        raw.updatedAt = System.currentTimeMillis();

        IGrid grid = te.getActiveGrid();
        raw.active = te.isBridgeActive() && grid != null;
        if (!raw.active) {
            raw.controllerState = "NO_CONTROLLER";
            return raw;
        }

        IEnergyGrid energy = grid.getCache(IEnergyGrid.class);
        if (energy != null) {
            raw.powered = energy.isNetworkPowered();
        }

        IPathingGrid pathing = grid.getCache(IPathingGrid.class);
        if (pathing != null) {
            try {
                ControllerState cs = pathing.getControllerState();
                raw.controllerState = cs != null ? cs.name() : "UNKNOWN";
            } catch (Throwable ignored) {
                raw.controllerState = "UNKNOWN";
            }
            try {
                raw.networkBooting = pathing.isNetworkBooting();
            } catch (Throwable ignored) {}
        }

        IReadOnlyCollection<IGridNode> allNodes = grid.getNodes();
        if (allNodes == null) {
            return raw;
        }
        raw.totalNodes = allNodes.size();

        int scanned = 0;
        for (IGridNode node : allNodes) {
            if (scanned >= MAX_NODES) {
                raw.truncated = true;
                break;
            }
            if (node == null) continue;
            scanned++;

            IGridHost host = node.getMachine();
            IGridBlock gb = node.getGridBlock();
            if (host == null || gb == null) continue;

            AeTopologySnapshot.RawNode rn = new AeTopologySnapshot.RawNode();
            String clsFull = host.getClass().getName();
            String clsLower = clsFull.toLowerCase(Locale.ROOT);
            String clsSimple = host.getClass().getSimpleName();

            rn.active = node.isActive();
            rn.meetsChannel = node.meetsChannelRequirements();
            if (node instanceof GridNode) {
                GridNode gn = (GridNode) node;
                rn.usedChannels = Math.max(0, gn.usedChannels());
                try {
                    rn.maxChannels = Math.max(0, gn.getMaxChannels());
                } catch (Throwable ignored) {}
            } else {
                rn.usedChannels = Math.max(0, readUsedChannelsReflective(node));
            }

            DimensionalCoord loc = null;
            try {
                loc = gb.getLocation();
            } catch (Throwable ignored) {}
            if (loc != null) {
                rn.dim = loc.getWorld() != null ? loc.getWorld().provider.dimensionId : 0;
                rn.x = loc.x;
                rn.y = loc.y;
                rn.z = loc.z;
            } else if (te.getWorldObj() != null) {
                rn.dim = te.getWorldObj().provider.dimensionId;
            }
            rn.side = extractPartSide(host);

            rn.name = resolveNodeName(host, gb, clsSimple, assets);
            rn.cable = isPureCable(host, clsLower);
            rn.role = classifyRole(host, clsLower, rn.cable);

            if (isP2pTunnel(host)) {
                rn.isP2p = true;
                rn.role = "p2p";
                rn.cable = false;
                rn.p2pFreq = readP2pFrequency(host);
                rn.p2pOutput = readP2pIsOutput(host);
                rn.p2pCustomName = readP2pCustomName(host);
                rn.p2pType = classifyP2pType(clsLower);
            }

            raw.nodes.add(rn);
        }
        raw.scannedNodes = scanned;
        return raw;
    }

    private static String resolveNodeName(IGridHost host, IGridBlock gb, String clsSimple, AssetRegistry assets) {
        if (isP2pTunnel(host)) {
            String cn = readP2pCustomName(host);
            if (!cn.isEmpty()) {
                return cn;
            }
        }
        try {
            ItemStack rep = gb.getMachineRepresentation();
            if (rep != null && rep.getItem() != null) {
                String reg = getItemRegistryName(rep.getItem());
                int meta = rep.getItemDamage();
                String iconKey = "item:" + reg + "@" + meta;
                if (assets != null && reg != null && !reg.isEmpty()) {
                    assets.registerIconDescriptor(iconKey, "item", reg, meta);
                    String zh = assets.getLocalizedName(iconKey);
                    if (zh != null && !zh.isEmpty()) {
                        return zh;
                    }
                    assets.requestLocalizedName(iconKey, "item", reg, meta);
                }
                String disp = stripColor(rep.getDisplayName()).trim();
                if (!disp.isEmpty()) {
                    return disp;
                }
            }
        } catch (Throwable ignored) {}
        if (host instanceof IInterfaceViewable) {
            try {
                String n = stripColor(((IInterfaceViewable) host).getName()).trim();
                if (!n.isEmpty()) return n;
            } catch (Throwable ignored) {}
        }
        return clsSimple != null ? clsSimple : "AE2 Device";
    }

    private static boolean isPureCable(IGridHost host, String clsLower) {
        if (isP2pTunnel(host) || host instanceof IInterfaceViewable) {
            return false;
        }
        return clsLower.contains("partcable")
            || clsLower.contains("partdensecable")
            || clsLower.contains("partsmartcable")
            || clsLower.contains("partcoveredcable")
            || clsLower.contains("partglasscable")
            || clsLower.contains("partquartzfiber")
            || clsLower.contains("cablebus");
    }

    private static String classifyRole(IGridHost host, String clsLower, boolean cable) {
        if (cable) {
            return "other";
        }
        if (isP2pTunnel(host) || clsLower.contains("partp2p") || clsLower.contains("p2ptunnel")) {
            return "p2p";
        }
        if (clsLower.contains("tilecontroller") || clsLower.endsWith(".controller")) {
            return "controllers";
        }
        if (clsLower.contains("tilecraftingtile") || clsLower.contains("tilecraftingstorage")
            || clsLower.contains("tilecraftingmonitor") || clsLower.contains("craftingcpu")) {
            return "cpus";
        }
        if (host instanceof IPatternTerminal || host instanceof IPatternTerminalEx
            || host instanceof ICraftingTerminal || host instanceof IInterfaceTerminal
            || clsLower.contains("terminal") || clsLower.contains("partcraftingmonitor")
            || clsLower.contains("storagemonitor") || clsLower.contains("conversionmonitor")
            || clsLower.contains("tilewireless") || clsLower.contains("wirelessaccess")) {
            return "terminals";
        }
        if (host instanceof IInterfaceViewable || clsLower.contains("interface") || clsLower.contains("molecularassembler")
            || clsLower.contains("patternbus")) {
            return "interfaces";
        }
        if (clsLower.contains("tiledrive") || clsLower.contains("tilechest") || clsLower.contains("medrive")) {
            return "drives";
        }
        if (clsLower.contains("importbus") || clsLower.contains("exportbus") || clsLower.contains("storagebus")
            || clsLower.contains("formationplane") || clsLower.contains("annihilationplane")
            || clsLower.contains("levelemitter") || clsLower.contains("togglebus") || clsLower.contains("partbus")) {
            return "buses";
        }
        if (clsLower.contains("ioport") || clsLower.contains("condenser") || clsLower.contains("spatial")
            || clsLower.contains("quantum")) {
            return "storage";
        }
        if (clsLower.contains("energyacceptor") || clsLower.contains("energycell")
            || clsLower.contains("vibrationchamber") || clsLower.contains("charger")
            || clsLower.contains("inscriber") || clsLower.contains("power")) {
            return "power";
        }
        return "other";
    }

    private static String classifyP2pType(String clsLower) {
        if (clsLower.contains("tunnelme") || clsLower.endsWith("partp2ptunnelme")) return "ME";
        if (clsLower.contains("fluid") || clsLower.contains("liquid")) return "Fluid";
        if (clsLower.contains("item")) return "Item";
        if (clsLower.contains("redstone")) return "Redstone";
        if (clsLower.contains("light")) return "Light";
        if (clsLower.contains("gt") || clsLower.contains("gregtech") || clsLower.contains("eu") || clsLower.contains("ic2")) return "EU";
        if (clsLower.contains("rf") || clsLower.contains("fe")) return "RF";
        if (clsLower.contains("opencomputers") || clsLower.contains("oc")) return "OC";
        if (clsLower.contains("essentia")) return "Essentia";
        return "Other";
    }

    private static int readUsedChannelsReflective(IGridNode node) {
        try {
            Method m = node.getClass().getMethod("usedChannels");
            Object res = m.invoke(node);
            if (res instanceof Number) return ((Number) res).intValue();
        } catch (Throwable ignored) {}
        try {
            Method m = node.getClass().getMethod("getUsedChannels");
            Object res = m.invoke(node);
            if (res instanceof Number) return ((Number) res).intValue();
        } catch (Throwable ignored) {}
        return 0;
    }

    private static int extractPartSide(Object host) {
        if (host == null) return -1;
        try {
            Object side = host.getClass().getMethod("getSide").invoke(host);
            if (side instanceof ForgeDirection) {
                return ((ForgeDirection) side).ordinal();
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private static String getItemRegistryName(Item item) {
        try {
            GameRegistry.UniqueIdentifier uid = GameRegistry.findUniqueIdentifierFor(item);
            if (uid != null) {
                return uid.modId + ":" + uid.name;
            }
        } catch (Throwable ignored) {}
        String name = Item.itemRegistry.getNameForObject(item);
        return name != null ? name : "unknown:item";
    }

    private static String stripColor(String s) {
        return s == null ? "" : MC_COLOR.matcher(s).replaceAll("");
    }

    private static void ensureP2pHandles() {
        if (p2pResolved) return;
        synchronized (Ae2_9x_TopologyBridge.class) {
            if (p2pResolved) return;
            try {
                Class<?> cls = Class.forName("appeng.parts.p2p.PartP2PTunnel");
                p2pClass = cls;
                p2pGetFrequency = cls.getMethod("getFrequency");
                p2pIsOutput = cls.getMethod("isOutput");
                try {
                    p2pGetCustomName = cls.getMethod("getCustomName");
                } catch (Throwable ignored) {}
            } catch (Throwable ignored) {
                p2pClass = null;
            } finally {
                p2pResolved = true;
            }
        }
    }

    private static boolean isP2pTunnel(Object host) {
        if (host == null) return false;
        ensureP2pHandles();
        return p2pClass != null && p2pClass.isInstance(host);
    }

    private static long readP2pFrequency(Object host) {
        try {
            if (p2pGetFrequency != null) {
                Object v = p2pGetFrequency.invoke(host);
                if (v instanceof Number) return ((Number) v).longValue();
            }
        } catch (Throwable ignored) {}
        return 0L;
    }

    private static boolean readP2pIsOutput(Object host) {
        try {
            if (p2pIsOutput != null) {
                return Boolean.TRUE.equals(p2pIsOutput.invoke(host));
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static String readP2pCustomName(Object host) {
        try {
            if (p2pGetCustomName != null) {
                Object v = p2pGetCustomName.invoke(host);
                if (v != null) return stripColor(String.valueOf(v)).trim();
            }
        } catch (Throwable ignored) {}
        return "";
    }
}
