package com.general000.griddeck.ae;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;

import net.minecraft.inventory.IInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.world.World;

import com.general000.griddeck.icon.IconCache;
import com.general000.griddeck.tile.TileAeBridge;

import appeng.api.implementations.ICraftingPatternItem;
import appeng.api.networking.IGrid;
import appeng.api.networking.IGridNode;
import appeng.api.networking.crafting.ICraftingPatternDetails;
import appeng.api.storage.data.IAEStack;
import appeng.api.util.DimensionalCoord;
import appeng.api.util.IInterfaceViewable;

/**
 * Exposes all ME Interfaces / Dual Interfaces / Pattern Providers on an AE2 network (ME Interface Terminal view).
 */
public final class AeInterfaceService {

    public static final class PatternSlot {
        public int slot;
        public String outputKey;
        public String outputName;
        public String outputKind;
        public long outputCount;
        public boolean isCraftingTable;
        public List<String> inputs = new ArrayList<String>();
    }

    public static final class InterfaceEntry {
        public String id;
        public String name;
        public String iconKey;
        public int dim;
        public int x;
        public int y;
        public int z;
        public int priority;
        public int totalSlots;
        public int usedSlots;
        public List<PatternSlot> patterns = new ArrayList<PatternSlot>();
    }

    public static final class InterfaceReport {
        public boolean ok;
        public int totalInterfaces;
        public int totalPatterns;
        public List<InterfaceEntry> interfaces = new ArrayList<InterfaceEntry>();
    }

    private AeInterfaceService() {}

    public static InterfaceReport inspect(final String bridgeId) throws Exception {
        return BridgeRegistry.callOnServerThread(new Callable<InterfaceReport>() {

            @Override
            public InterfaceReport call() {
                InterfaceReport report = new InterfaceReport();
                TileAeBridge bridge = BridgeRegistry.getBridge(bridgeId);
                if (bridge == null || !bridge.isBridgeActive()) {
                    throw new IllegalStateException("AE 网络中枢离线或未连接网络");
                }
                IGrid grid = bridge.getActiveGrid();
                if (grid == null) {
                    throw new IllegalStateException("找不到活跃的 AE2 网格");
                }
                World world = bridge.getWorldObj();
                Set<Object> visited = new HashSet<Object>();

                for (IGridNode node : grid.getNodes()) {
                    if (node == null) {
                        continue;
                    }
                    Object machine = node.getMachine();
                    if (!(machine instanceof IInterfaceViewable) || !visited.add(machine)) {
                        continue;
                    }
                    IInterfaceViewable host = (IInterfaceViewable) machine;
                    if (!host.shouldDisplay()) {
                        continue;
                    }
                    IInventory inv = host.getPatterns();
                    if (inv == null) {
                        continue;
                    }

                    InterfaceEntry entry = new InterfaceEntry();
                    String rawName = host.getName();
                    entry.name = (rawName != null && !rawName.trim().isEmpty())
                        ? BridgeRegistry.stripColorCodes(rawName)
                        : "ME 接口";
                    entry.priority = host.getPriority();
                    entry.totalSlots = inv.getSizeInventory();

                    DimensionalCoord loc = host.getLocation();
                    if (loc != null) {
                        entry.dim = loc.getDimension();
                        entry.x = loc.x;
                        entry.y = loc.y;
                        entry.z = loc.z;
                        entry.id = entry.dim + ":" + entry.x + ":" + entry.y + ":" + entry.z;
                    } else {
                        entry.id = Integer.toHexString(System.identityHashCode(host));
                    }

                    ItemStack rep = host.getDisplayRep();
                    if (rep == null) {
                        rep = host.getSelfRep();
                    }
                    if (rep != null && rep.getItem() != null) {
                        String reg = BridgeRegistry.getRegistryName(rep.getItem());
                        entry.iconKey = "item:" + reg + "@" + rep.getItemDamage();
                        IconCache.registerDescriptor(entry.iconKey, "item", reg, rep.getItemDamage());
                    }

                    for (int slot = 0; slot < inv.getSizeInventory(); slot++) {
                        ItemStack st = inv.getStackInSlot(slot);
                        if (st == null || !(st.getItem() instanceof ICraftingPatternItem)) {
                            continue;
                        }
                        ICraftingPatternDetails details = null;
                        try {
                            details = ((ICraftingPatternItem) st.getItem()).getPatternForItem(st, world);
                        } catch (Throwable ignored) {}
                        if (details == null) {
                            continue;
                        }
                        IAEStack<?>[] outs = details.getCondensedAEOutputs();
                        if (outs == null || outs.length == 0 || outs[0] == null) {
                            continue;
                        }
                        IAEStack<?> primaryOut = outs[0];
                        PatternSlot ps = new PatternSlot();
                        ps.slot = slot;
                        ps.outputKey = BridgeRegistry.computeStackKey(primaryOut);
                        ps.outputName = BridgeRegistry.safeStackDisplayName(primaryOut);
                        ps.outputKind = primaryOut.isFluid() ? "fluid" : "item";
                        ps.outputCount = Math.max(1L, primaryOut.getStackSize());
                        ps.isCraftingTable = details.isCraftable();

                        IAEStack<?>[] ins = details.getCondensedAEInputs();
                        if (ins != null) {
                            for (IAEStack<?> in : ins) {
                                if (in != null && in.getStackSize() > 0) {
                                    ps.inputs.add(BridgeRegistry.safeStackDisplayName(in) + " ×" + in.getStackSize());
                                }
                            }
                        }
                        entry.patterns.add(ps);
                    }
                    entry.usedSlots = entry.patterns.size();
                    report.totalPatterns += entry.usedSlots;
                    report.interfaces.add(entry);
                }

                Collections.sort(report.interfaces, new Comparator<InterfaceEntry>() {

                    @Override
                    public int compare(InterfaceEntry a, InterfaceEntry b) {
                        int c = Integer.compare(b.usedSlots, a.usedSlots);
                        return c != 0 ? c : a.name.compareToIgnoreCase(b.name);
                    }
                });
                report.totalInterfaces = report.interfaces.size();
                report.ok = true;
                return report;
            }
        }, 5);
    }
}
