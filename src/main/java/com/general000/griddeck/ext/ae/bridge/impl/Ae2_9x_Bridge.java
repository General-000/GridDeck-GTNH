package com.general000.griddeck.ext.ae.bridge.impl;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraftforge.fluids.FluidStack;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.ae.bridge.AeBridge;
import com.general000.griddeck.ext.ae.bridge.block.BridgeAnchorRegistry;
import com.general000.griddeck.ext.ae.bridge.block.TileAeBridge;
import com.general000.griddeck.ext.ae.model.AeNetworkSummary;
import com.general000.griddeck.ext.ae.model.AeSnapshotData;
import com.general000.griddeck.ext.ae.model.AeStackEntry;
import com.general000.griddeck.ext.ae.model.AeStackTypeInfo;
import com.general000.griddeck.ext.ae.model.AeTerminalInfo;

import appeng.api.networking.IGrid;
import appeng.api.networking.IGridBlock;
import appeng.api.networking.IGridHost;
import appeng.api.networking.IGridNode;
import appeng.api.networking.energy.IEnergyGrid;
import appeng.api.networking.storage.IStorageGrid;
import appeng.api.parts.ICraftingTerminal;
import appeng.api.parts.IInterfaceTerminal;
import appeng.api.parts.IPatternTerminal;
import appeng.api.parts.IPatternTerminalEx;
import appeng.api.storage.IMEMonitor;
import appeng.api.storage.data.AEStackTypeRegistry;
import appeng.api.storage.data.IAEFluidStack;
import appeng.api.storage.data.IAEItemStack;
import appeng.api.storage.data.IAEStack;
import appeng.api.storage.data.IAEStackType;
import appeng.api.storage.data.IItemList;
import cpw.mods.fml.common.registry.GameRegistry;

/**
 * GTNH 2.9.x / 2.10 forward-compatible read-only AE2 bridge using exclusively non-deprecated modern APIs:
 * {@link AEStackTypeRegistry#getSortedTypes()}, {@link IStorageGrid#getMEMonitor(IAEStackType)},
 * and {@link IMEMonitor#getStorageList()}.
 */
public final class Ae2_9x_Bridge implements AeBridge {

    private static final Pattern MC_COLOR = Pattern.compile("\u00A7[0-9A-FK-ORa-fk-or]");

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public Set<String> probedCapabilities() {
        return new LinkedHashSet<String>(Arrays.asList(
            "ext.ae.networks.read",
            "ext.ae.storage.read",
            "ext.ae.terminals.detect",
            "ext.ae.metrics.read",
            "ext.ae.fluids.trend",
            "ext.ae.essentia.read"));
    }

    @Override
    public List<AeNetworkSummary> listNetworks() {
        List<TileAeBridge> tiles = BridgeAnchorRegistry.listAll();
        List<AeNetworkSummary> out = new ArrayList<AeNetworkSummary>(tiles.size());
        for (TileAeBridge te : tiles) {
            out.add(readSummaryOnly(te, -1));
        }
        return out;
    }

    @Override
    public boolean renameNetwork(String bridgeId, String newName) {
        TileAeBridge te = BridgeAnchorRegistry.get(bridgeId);
        if (te == null) {
            return false;
        }
        te.setCustomName(newName);
        return true;
    }

    @Override
    public AeSnapshotData readNetworkSnapshot(String bridgeId, AssetRegistry assetRegistry) {
        TileAeBridge te = BridgeAnchorRegistry.get(bridgeId);
        if (te == null) {
            return null;
        }
        AeSnapshotData snap = new AeSnapshotData();
        IGrid grid = te.getActiveGrid();
        boolean active = te.isBridgeActive() && grid != null;

        List<AeStackTypeInfo> typeInfos = new ArrayList<AeStackTypeInfo>();
        List<AeStackEntry> entries = new ArrayList<AeStackEntry>();
        List<AeTerminalInfo> terminals = Collections.emptyList();

        if (active) {
            IStorageGrid storageGrid = grid.getCache(IStorageGrid.class);
            if (storageGrid != null) {
                Collection<IAEStackType<?>> types = AEStackTypeRegistry.getSortedTypes();
                if (types != null) {
                    for (IAEStackType<?> st : types) {
                        if (st == null) continue;
                        String typeId = normalizeTypeId(st.getId());
                        String typeName = friendlyTypeName(typeId, st.getDisplayName());
                        String unit = st.getDisplayUnit() != null ? st.getDisplayUnit() : ("fluid".equals(typeId) ? "mB" : "");
                        typeInfos.add(new AeStackTypeInfo(typeId, typeName, unit));

                        IMEMonitor<?> monitor = storageGrid.getMEMonitor(st);
                        if (monitor == null) continue;
                        IItemList<?> list = monitor.getStorageList();
                        if (list == null) continue;

                        for (Object obj : list) {
                            if (!(obj instanceof IAEStack)) continue;
                            IAEStack<?> stack = (IAEStack<?>) obj;
                            if (stack.getStackSize() <= 0 && !stack.isCraftable()) continue;
                            AeStackEntry dto = convertStack(stack, typeId, unit, assetRegistry);
                            if (dto != null) {
                                entries.add(dto);
                            }
                        }
                    }
                }
            }
            terminals = inspectTerminals(grid, assetRegistry);
        }

        snap.overview = readSummaryOnly(te, entries.size());
        snap.stackTypes = typeInfos;
        snap.items = entries;
        snap.terminals = terminals;
        return snap;
    }

    private AeNetworkSummary readSummaryOnly(TileAeBridge te, int knownEntryCount) {
        AeNetworkSummary s = new AeNetworkSummary();
        s.bridgeId = te.getBridgeId();
        s.name = te.getDisplayName();
        s.dim = te.getWorldObj() != null ? te.getWorldObj().provider.dimensionId : 0;
        s.x = te.xCoord;
        s.y = te.yCoord;
        s.z = te.zCoord;
        s.updatedAt = System.currentTimeMillis();

        IGrid grid = te.getActiveGrid();
        s.active = te.isBridgeActive() && grid != null;
        if (grid != null) {
            IEnergyGrid energy = grid.getCache(IEnergyGrid.class);
            if (energy != null) {
                s.powered = energy.isNetworkPowered();
                s.idlePower = round1(energy.getIdlePowerUsage());
                s.avgPowerUsage = round1(energy.getAvgPowerUsage());
                s.avgPowerInjection = round1(energy.getAvgPowerInjection());
                s.storedPower = round1(energy.getStoredPower());
                s.maxStoredPower = round1(energy.getMaxStoredPower());
            }
            int nodes = 0;
            for (IGridNode ignored : grid.getNodes()) {
                nodes++;
            }
            s.nodeCount = nodes;
        }
        s.entryCount = knownEntryCount >= 0 ? knownEntryCount : 0;
        return s;
    }

    private AeStackEntry convertStack(IAEStack<?> stack, String typeId, String unit, AssetRegistry assetRegistry) {
        AeStackEntry e = new AeStackEntry();
        e.stackType = typeId;
        e.unit = unit;
        e.count = Math.max(0L, stack.getStackSize());
        e.craftable = stack.isCraftable();

        String regName = "";
        int meta = 0;
        String iconKind = "item";
        String displayName = "";

        if (stack instanceof IAEItemStack) {
            ItemStack is = ((IAEItemStack) stack).getItemStack();
            if (is != null && is.getItem() != null) {
                regName = getItemRegistryName(is.getItem());
                meta = is.getItemDamage();
                try {
                    displayName = stripColor(is.getDisplayName());
                } catch (Throwable ignored) {}
            }
        } else if (stack instanceof IAEFluidStack) {
            iconKind = "fluid";
            FluidStack fs = ((IAEFluidStack) stack).getFluidStack();
            if (fs != null && fs.getFluid() != null) {
                regName = fs.getFluid().getName();
                try {
                    displayName = stripColor(fs.getLocalizedName());
                } catch (Throwable ignored) {}
            }
        } else {
            // Generic modern stack (e.g. ThaumicEnergistics Essentia or custom GTNH stack)
            try {
                displayName = stripColor(stack.getDisplayName());
            } catch (Throwable ignored) {}
            ItemStack nei = null;
            try {
                nei = stack.getItemStackForNEI();
            } catch (Throwable ignored) {}
            if (nei != null && nei.getItem() != null) {
                regName = getItemRegistryName(nei.getItem());
                meta = nei.getItemDamage();
            } else {
                regName = stack.getUnlocalizedName() != null ? stack.getUnlocalizedName() : "unknown";
            }
        }

        if (displayName == null || displayName.isEmpty()) {
            try {
                displayName = stripColor(stack.getDisplayName());
            } catch (Throwable ignored) {}
        }
        if (displayName == null || displayName.isEmpty()) {
            displayName = regName;
        }

        e.regName = regName;
        e.meta = meta;
        e.enName = displayName;
        e.displayName = displayName;
        try {
            e.modId = stack.getModId() != null ? stack.getModId() : "";
        } catch (Throwable ignored) {
            e.modId = "";
        }
        if ((e.modId == null || e.modId.isEmpty()) && regName != null && regName.indexOf(':') > 0) {
            e.modId = regName.substring(0, regName.indexOf(':'));
        }

        String nbtSuffix = "";
        if (stack.hasTagCompound() && stack.getTagCompound() != null) {
            nbtSuffix = "#" + Integer.toHexString(stack.getTagCompound().hashCode());
        }
        if ("fluid".equals(iconKind)) {
            e.key = "fluid:" + regName + nbtSuffix;
            e.iconKey = "fluid:" + regName;
        } else {
            e.key = typeId + ":" + regName + "@" + meta + nbtSuffix;
            e.iconKey = "item:" + regName + "@" + meta;
        }
        if (assetRegistry != null && regName != null && !regName.isEmpty()) {
            assetRegistry.registerIconDescriptor(e.iconKey, iconKind, regName, meta);
            String localized = assetRegistry.getLocalizedName(e.iconKey);
            if (localized != null && !localized.isEmpty()) {
                e.displayName = localized;
            } else {
                assetRegistry.requestLocalizedName(e.iconKey, iconKind, regName, meta);
            }
        }
        return e;
    }

    private List<AeTerminalInfo> inspectTerminals(IGrid grid, AssetRegistry assetRegistry) {
        Map<String, AeTerminalInfo> grouped = new LinkedHashMap<String, AeTerminalInfo>();
        for (IGridNode node : grid.getNodes()) {
            if (node == null) continue;
            IGridHost host = node.getMachine();
            IGridBlock gb = node.getGridBlock();
            if (host == null || gb == null) continue;

            String clsName = host.getClass().getName().toLowerCase(Locale.ROOT);
            String disp = "";
            String iconKey = null;
            try {
                ItemStack rep = gb.getMachineRepresentation();
                if (rep != null && rep.getItem() != null) {
                    String reg = getItemRegistryName(rep.getItem());
                    iconKey = "item:" + reg + "@" + rep.getItemDamage();
                    if (assetRegistry != null) {
                        assetRegistry.registerIconDescriptor(iconKey, "item", reg, rep.getItemDamage());
                    }
                    disp = stripColor(rep.getDisplayName());
                }
            } catch (Throwable ignored) {}

            String[] classified = classifyTerminal(host, clsName, disp.toLowerCase(Locale.ROOT));
            if (classified == null) continue;

            String type = classified[0];
            String label = classified[1];
            AeTerminalInfo info = grouped.get(type);
            if (info == null) {
                info = new AeTerminalInfo(type, label, 0, 0, iconKey);
                grouped.put(type, info);
            }
            info.total++;
            if (node.isActive() && node.meetsChannelRequirements()) {
                info.online++;
            }
            if (info.iconKey == null && iconKey != null) {
                info.iconKey = iconKey;
            }
        }
        List<AeTerminalInfo> list = new ArrayList<AeTerminalInfo>(grouped.values());
        Collections.sort(list, Comparator.comparing(a -> a.type));
        return list;
    }

    private static String[] classifyTerminal(IGridHost host, String cls, String dispLower) {
        if (cls.contains("securityterminal") || cls.contains("tilesecurity")) return null;
        if (host instanceof IPatternTerminalEx || (cls.contains("patternterminal") && cls.contains("ex")))
            return new String[] { "pattern_ex", "ME 扩展样板终端" };
        if (host instanceof IPatternTerminal || cls.contains("patternterminal") || dispLower.contains("样板终端") || dispLower.contains("pattern terminal")) {
            if (cls.contains("fluid")) {
                return new String[] { "pattern_ex", "ME 流体样板终端" };
            }
            return new String[] { "pattern", "ME 样板终端" };
        }
        if (host instanceof IInterfaceTerminal || cls.contains("interfaceterminal") || dispLower.contains("接口终端") || dispLower.contains("interface terminal"))
            return new String[] { "interface", "ME 接口终端" };
        if (host instanceof ICraftingTerminal || cls.contains("craftingterminal") || dispLower.contains("合成终端") || dispLower.contains("crafting terminal"))
            return new String[] { "crafting", "ME 合成终端" };
        if (cls.contains("essentia") && cls.contains("terminal")) return new String[] { "essentia", "ME 源质终端" };
        if (cls.contains("fluidterminal") || (cls.contains("fluid") && cls.contains("terminal")) || dispLower.contains("流体终端"))
            return new String[] { "fluid", "ME 流体终端" };
        if (cls.contains("partterminal") || (cls.contains("terminal") && !cls.contains("security"))
            || dispLower.contains("me终端") || dispLower.contains("me 终端"))
            return new String[] { "item", "ME 物品终端" };
        if (cls.contains("tilewireless") || cls.contains("wirelessaccess"))
            return new String[] { "wireless", "ME 无线访问点" };
        if (cls.contains("craftingmonitor") || cls.contains("storagemonitor") || cls.contains("conversionmonitor"))
            return new String[] { "monitor", "ME 监控面板" };
        return null;
    }

    private static String normalizeTypeId(String raw) {
        if (raw == null) return "item";
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if (lower.contains("item")) return "item";
        if (lower.contains("fluid")) return "fluid";
        if (lower.contains("essentia")) return "essentia";
        return lower;
    }

    private static String friendlyTypeName(String id, String fallback) {
        if ("item".equals(id)) return "物品";
        if ("fluid".equals(id)) return "流体";
        if ("essentia".equals(id)) return "源质";
        return (fallback != null && !fallback.isEmpty()) ? fallback : id;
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

    private static double round1(double v) {
        return Math.round(v * 10.0D) / 10.0D;
    }
}
