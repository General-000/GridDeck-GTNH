package com.general000.griddeck.ext.ae.bridge.impl;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraftforge.fluids.Fluid;
import net.minecraftforge.fluids.FluidRegistry;
import net.minecraftforge.fluids.FluidStack;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.ae.bridge.AeBridge;
import com.general000.griddeck.ext.ae.bridge.block.AeNetworkAnchor;
import com.general000.griddeck.ext.ae.bridge.block.BridgeAnchorRegistry;
import com.general000.griddeck.ext.ae.model.AeNetworkSummary;
import com.general000.griddeck.ext.ae.model.AeSnapshotData;
import com.general000.griddeck.ext.ae.model.AeStackEntry;
import com.general000.griddeck.ext.ae.model.AeStackTypeInfo;
import com.general000.griddeck.ext.ae.model.AeTerminalInfo;
import com.general000.griddeck.ext.ae.service.AeGuard;

import appeng.api.AEApi;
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
        List<AeNetworkAnchor> anchors = BridgeAnchorRegistry.listAll();
        List<AeNetworkSummary> out = new ArrayList<AeNetworkSummary>(anchors.size());
        for (AeNetworkAnchor te : anchors) {
            out.add(readSummaryOnly(te, -1));
        }
        return out;
    }

    @Override
    public boolean renameNetwork(String bridgeId, String newName) {
        AeNetworkAnchor te = BridgeAnchorRegistry.get(bridgeId);
        if (te == null) {
            return false;
        }
        te.setCustomName(newName);
        return true;
    }

    @Override
    public AeSnapshotData readNetworkSnapshot(String bridgeId, AssetRegistry assetRegistry) {
        AeNetworkAnchor te = BridgeAnchorRegistry.get(bridgeId);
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
                        String typeId = AeStackKeyUtil.normalizeTypeId(st.getId());
                        String typeName = AeStackKeyUtil.friendlyTypeName(typeId, st.getDisplayName());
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

    @Override
    @SuppressWarnings({ "rawtypes", "unchecked" })
    public Map<String, StackQueryResult> queryStacksOnMainThread(String bridgeId, Collection<String> keys) {
        Map<String, StackQueryResult> results = new LinkedHashMap<String, StackQueryResult>();
        if (keys == null || keys.isEmpty()) {
            return results;
        }
        AeNetworkAnchor te = BridgeAnchorRegistry.get(bridgeId);
        if (te == null || !te.isBridgeActive()) {
            return results;
        }
        IGrid grid = te.getActiveGrid();
        IStorageGrid storageGrid = grid != null ? grid.getCache(IStorageGrid.class) : null;
        if (storageGrid == null) {
            return results;
        }

        // Normalize unique non-empty requested keys
        List<String> cleanKeys = new ArrayList<String>(keys.size());
        Set<String> seen = new LinkedHashSet<String>();
        for (String raw : keys) {
            if (raw != null && !raw.trim().isEmpty()) {
                String k = raw.trim();
                if (seen.add(k)) {
                    cleanKeys.add(k);
                }
            }
        }
        if (cleanKeys.isEmpty()) {
            return results;
        }

        // Fast O(1) findPrecise shortcut for a single non-NBT item or fluid key
        if (cleanKeys.size() == 1) {
            String single = cleanKeys.get(0);
            if (single.indexOf('#') < 0) {
                StackQueryResult direct = tryFindPreciseDirect(storageGrid, single);
                if (direct != null) {
                    results.put(single, direct);
                    return results;
                }
            }
        }

        // Batch / NBT-aware single-pass scan over only the needed IMEMonitor channels (zero inspectTerminals!)
        boolean needItem = false;
        boolean needFluid = false;
        boolean needOther = false;
        Map<String, List<String>> baseToQueryKeys = new HashMap<String, List<String>>();
        Map<String, QueryAccum> accums = new LinkedHashMap<String, QueryAccum>(cleanKeys.size());

        for (String qk : cleanKeys) {
            accums.put(qk, new QueryAccum());
            String base = stripHash(qk);
            addLookup(baseToQueryKeys, base, qk);
            if (qk.startsWith("fluid:")) {
                needFluid = true;
            } else if (qk.startsWith("item:")) {
                needItem = true;
            } else if (qk.startsWith("essentia:") || qk.contains(":")) {
                // Plain "modid:name" (meta 0) matches item:modid:name@0; prefixed non-item/fluid needs other monitor
                int colon = qk.indexOf(':');
                String prefix = colon > 0 ? qk.substring(0, colon) : "";
                if ("essentia".equalsIgnoreCase(prefix)) {
                    needOther = true;
                } else {
                    needItem = true;
                    if (qk.indexOf('@') < 0) {
                        addLookup(baseToQueryKeys, "item:" + base + "@0", qk);
                    }
                    needOther = true;
                }
            } else {
                needItem = true;
                needFluid = true;
                needOther = true;
            }
        }

        Collection<IAEStackType<?>> types = AEStackTypeRegistry.getSortedTypes();
        if (types != null) {
            for (IAEStackType<?> st : types) {
                if (st == null) continue;
                String typeId = AeStackKeyUtil.normalizeTypeId(st.getId());
                if ("item".equals(typeId) && !needItem) continue;
                if ("fluid".equals(typeId) && !needFluid) continue;
                if (!"item".equals(typeId) && !"fluid".equals(typeId) && !needOther) continue;

                IMEMonitor<?> monitor = storageGrid.getMEMonitor(st);
                if (monitor == null) continue;
                IItemList<?> list = monitor.getStorageList();
                if (list == null) continue;

                for (Object obj : list) {
                    if (!(obj instanceof IAEStack)) continue;
                    IAEStack<?> stack = (IAEStack<?>) obj;
                    long cnt = Math.max(0L, stack.getStackSize());
                    boolean craftable = stack.isCraftable();
                    if (cnt <= 0L && !craftable) continue;

                    String baseKey;
                    String regName = "";
                    int meta = 0;
                    if (stack instanceof IAEItemStack) {
                        ItemStack is = ((IAEItemStack) stack).getItemStack();
                        if (is == null || is.getItem() == null) continue;
                        regName = AeStackKeyUtil.getItemRegistryName(is.getItem());
                        meta = is.getItemDamage();
                        baseKey = "item:" + regName + "@" + meta;
                    } else if (stack instanceof IAEFluidStack) {
                        FluidStack fs = ((IAEFluidStack) stack).getFluidStack();
                        if (fs == null || fs.getFluid() == null) continue;
                        regName = fs.getFluid().getName();
                        baseKey = "fluid:" + regName;
                    } else {
                        ItemStack nei = null;
                        try {
                            nei = stack.getItemStackForNEI();
                        } catch (Throwable t) {
                            AeGuard.warnOnce("query.nei", "IAEStack.getItemStackForNEI failed", t);
                        }
                        if (nei != null && nei.getItem() != null) {
                            regName = AeStackKeyUtil.getItemRegistryName(nei.getItem());
                            meta = nei.getItemDamage();
                        } else {
                            regName = stack.getUnlocalizedName() != null ? stack.getUnlocalizedName() : "unknown";
                        }
                        baseKey = typeId + ":" + regName + "@" + meta;
                    }

                    List<String> candidates = baseToQueryKeys.get(baseKey);
                    if (candidates == null && meta == 0 && !regName.isEmpty()) {
                        candidates = baseToQueryKeys.get(regName);
                    }
                    if (candidates == null || candidates.isEmpty()) {
                        continue;
                    }

                    // Lazy NBT digest & displayName only for matching base keys!
                    String fullKey = null;
                    String dispName = null;
                    for (int i = 0; i < candidates.size(); i++) {
                        String qk = candidates.get(i);
                        boolean matched;
                        if (qk.indexOf('#') >= 0) {
                            if (fullKey == null) {
                                fullKey = baseKey + AeStackKeyUtil.nbtSuffix(stack);
                            }
                            matched = qk.equals(fullKey);
                        } else {
                            matched = true;
                        }
                        if (matched) {
                            QueryAccum acc = accums.get(qk);
                            if (acc != null) {
                                acc.found = true;
                                acc.count += cnt;
                                if (craftable) acc.craftable = true;
                                acc.stackType = typeId;
                                if (acc.displayName.isEmpty()) {
                                    if (dispName == null) {
                                        dispName = readDisplayNameSafe(stack, regName);
                                    }
                                    acc.displayName = dispName;
                                }
                            }
                        }
                    }
                }
            }
        }

        for (Map.Entry<String, QueryAccum> entry : accums.entrySet()) {
            QueryAccum a = entry.getValue();
            results.put(entry.getKey(), new StackQueryResult(a.found, a.count, a.craftable, a.stackType, a.displayName));
        }
        return results;
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private StackQueryResult tryFindPreciseDirect(IStorageGrid storageGrid, String key) {
        try {
            if (key.startsWith("fluid:")) {
                String fluidName = key.substring("fluid:".length());
                Fluid fl = FluidRegistry.getFluid(fluidName);
                if (fl == null) return null;
                IAEFluidStack probe = AEApi.instance().storage().createFluidStack(new FluidStack(fl, 1));
                if (probe == null) return null;
                IMEMonitor mon = findMonitorByType(storageGrid, "fluid");
                if (mon == null || mon.getStorageList() == null) return null;
                IAEStack found = mon.getStorageList().findPrecise(probe);
                if (found != null && (found.getStackSize() > 0L || found.isCraftable())) {
                    return new StackQueryResult(true, found.getStackSize(), found.isCraftable(), "fluid",
                        readDisplayNameSafe(found, fluidName));
                }
                return null;
            }
            String body = key.startsWith("item:") ? key.substring("item:".length()) : key;
            int at = body.lastIndexOf('@');
            String regName = at > 0 ? body.substring(0, at) : body;
            int meta = 0;
            if (at > 0 && at + 1 < body.length()) {
                meta = Integer.parseInt(body.substring(at + 1));
            }
            Item item = (Item) Item.itemRegistry.getObject(regName);
            if (item == null) {
                int colon = regName.indexOf(':');
                if (colon > 0) {
                    item = GameRegistry.findItem(regName.substring(0, colon), regName.substring(colon + 1));
                }
            }
            if (item == null) return null;
            IAEItemStack probe = AEApi.instance().storage().createItemStack(new ItemStack(item, 1, Math.max(0, meta)));
            if (probe == null) return null;
            IMEMonitor mon = findMonitorByType(storageGrid, "item");
            if (mon == null || mon.getStorageList() == null) return null;
            IAEStack found = mon.getStorageList().findPrecise(probe);
            if (found != null && (found.getStackSize() > 0L || found.isCraftable())) {
                return new StackQueryResult(true, found.getStackSize(), found.isCraftable(), "item",
                    readDisplayNameSafe(found, regName));
            }
        } catch (Throwable t) {
            AeGuard.warnOnce("bridge.findPrecise", "Direct findPrecise query fell back to scan", t);
        }
        return null;
    }

    @SuppressWarnings("rawtypes")
    private static IMEMonitor findMonitorByType(IStorageGrid storageGrid, String targetTypeId) {
        Collection<IAEStackType<?>> types = AEStackTypeRegistry.getSortedTypes();
        if (types == null) return null;
        for (IAEStackType<?> st : types) {
            if (st != null && targetTypeId.equals(AeStackKeyUtil.normalizeTypeId(st.getId()))) {
                return storageGrid.getMEMonitor(st);
            }
        }
        return null;
    }

    private static String readDisplayNameSafe(IAEStack<?> stack, String fallback) {
        try {
            if (stack instanceof IAEItemStack) {
                ItemStack is = ((IAEItemStack) stack).getItemStack();
                if (is != null) {
                    String s = AeStackKeyUtil.stripColor(is.getDisplayName());
                    if (!s.isEmpty()) return s;
                }
            } else if (stack instanceof IAEFluidStack) {
                FluidStack fs = ((IAEFluidStack) stack).getFluidStack();
                if (fs != null) {
                    String s = AeStackKeyUtil.stripColor(fs.getLocalizedName());
                    if (!s.isEmpty()) return s;
                }
            }
            String s = AeStackKeyUtil.stripColor(stack.getDisplayName());
            if (!s.isEmpty()) return s;
        } catch (Throwable t) {
            AeGuard.warnOnce("bridge.displayName", "Reading stack display name failed", t);
        }
        return fallback != null ? fallback : "";
    }

    private static String stripHash(String key) {
        int h = key.indexOf('#');
        return h >= 0 ? key.substring(0, h) : key;
    }

    private static void addLookup(Map<String, List<String>> map, String base, String queryKey) {
        List<String> list = map.get(base);
        if (list == null) {
            list = new ArrayList<String>(2);
            map.put(base, list);
        }
        if (!list.contains(queryKey)) {
            list.add(queryKey);
        }
    }

    private static final class QueryAccum {
        boolean found;
        long count;
        boolean craftable;
        String stackType = "item";
        String displayName = "";
    }

    private AeNetworkSummary readSummaryOnly(AeNetworkAnchor te, int knownEntryCount) {
        AeNetworkSummary s = new AeNetworkSummary();
        s.bridgeId = te.getBridgeId();
        s.name = te.getDisplayName();
        String owner = te.getOwnerPlayer();
        s.owner = owner != null ? owner : "";
        s.dim = te.getDimId();
        s.x = te.getPosX();
        s.y = te.getPosY();
        s.z = te.getPosZ();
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
                regName = AeStackKeyUtil.getItemRegistryName(is.getItem());
                meta = is.getItemDamage();
                try {
                    displayName = AeStackKeyUtil.stripColor(is.getDisplayName());
                } catch (Throwable t) {
                    AeGuard.warnOnce("bridge.itemDisp", "ItemStack.getDisplayName failed", t);
                }
            }
        } else if (stack instanceof IAEFluidStack) {
            iconKind = "fluid";
            FluidStack fs = ((IAEFluidStack) stack).getFluidStack();
            if (fs != null && fs.getFluid() != null) {
                regName = fs.getFluid().getName();
                try {
                    displayName = AeStackKeyUtil.stripColor(fs.getLocalizedName());
                } catch (Throwable t) {
                    AeGuard.warnOnce("bridge.fluidDisp", "FluidStack.getLocalizedName failed", t);
                }
            }
        } else {
            // Generic modern stack (e.g. ThaumicEnergistics Essentia or custom GTNH stack)
            try {
                displayName = AeStackKeyUtil.stripColor(stack.getDisplayName());
            } catch (Throwable t) {
                AeGuard.warnOnce("bridge.genericDisp", "IAEStack.getDisplayName failed", t);
            }
            ItemStack nei = null;
            try {
                nei = stack.getItemStackForNEI();
            } catch (Throwable t) {
                AeGuard.warnOnce("bridge.genericNei", "IAEStack.getItemStackForNEI failed", t);
            }
            if (nei != null && nei.getItem() != null) {
                regName = AeStackKeyUtil.getItemRegistryName(nei.getItem());
                meta = nei.getItemDamage();
            } else {
                regName = stack.getUnlocalizedName() != null ? stack.getUnlocalizedName() : "unknown";
            }
        }

        if (displayName == null || displayName.isEmpty()) {
            try {
                displayName = AeStackKeyUtil.stripColor(stack.getDisplayName());
            } catch (Throwable t) {
                AeGuard.warnOnce("bridge.fallbackDisp", "IAEStack fallback getDisplayName failed", t);
            }
        }
        if (displayName == null || displayName.isEmpty()) {
            displayName = regName;
        }

        e.regName = regName;
        e.meta = meta;
        e.enName = displayName;
        e.displayName = displayName;
        e.modId = "";
        if (regName != null && regName.indexOf(':') > 0) {
            e.modId = regName.substring(0, regName.indexOf(':'));
        }
        if (e.modId.isEmpty()) {
            try {
                e.modId = stack.getModId() != null ? stack.getModId() : "";
            } catch (Throwable t) {
                AeGuard.warnOnce("bridge.modId", "IAEStack.getModId failed", t);
                e.modId = "";
            }
        }

        boolean isFluid = "fluid".equals(iconKind);
        e.key = AeStackKeyUtil.buildStackKey(stack, typeId, regName, meta, isFluid);
        e.iconKey = isFluid ? ("fluid:" + regName) : ("item:" + regName + "@" + meta);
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
                    String reg = AeStackKeyUtil.getItemRegistryName(rep.getItem());
                    iconKey = "item:" + reg + "@" + rep.getItemDamage();
                    if (assetRegistry != null) {
                        assetRegistry.registerIconDescriptor(iconKey, "item", reg, rep.getItemDamage());
                    }
                    disp = AeStackKeyUtil.stripColor(rep.getDisplayName());
                }
            } catch (Throwable t) {
                AeGuard.warnOnce("bridge.termRep", "IGridBlock.getMachineRepresentation failed", t);
            }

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

    private static double round1(double v) {
        return Math.round(v * 10.0D) / 10.0D;
    }
}
