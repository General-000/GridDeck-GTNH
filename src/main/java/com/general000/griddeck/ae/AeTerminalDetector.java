package com.general000.griddeck.ae;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

import net.minecraft.item.ItemStack;

import com.general000.griddeck.icon.IconCache;

import appeng.api.networking.IGrid;
import appeng.api.networking.IGridBlock;
import appeng.api.networking.IGridNode;
import appeng.api.util.DimensionalCoord;

/**
 * Discovers all AE2 terminals & access endpoints mounted on an active AE2 grid.
 */
public final class AeTerminalDetector {

    public static final class TerminalInfo {
        public String type; // crafting, item, fluid, pattern, interface, essentia, wireless, monitor
        public String label;
        public String displayName;
        public String regName;
        public String iconKey;
        public int dim;
        public int x;
        public int y;
        public int z;
        public boolean online;
    }

    public static final class TerminalReport {
        public boolean hasItemTerminal;
        public boolean hasCraftingTerminal;
        public boolean hasFluidTerminal;
        public boolean hasPatternTerminal;
        public boolean hasInterfaceTerminal;
        public boolean hasEssentiaTerminal;
        public boolean hasWireless;
        public boolean hasCraftingMonitor;
        public List<TerminalInfo> terminals = new ArrayList<TerminalInfo>();
    }

    private AeTerminalDetector() {}

    public static TerminalReport scan(IGrid grid) {
        TerminalReport report = new TerminalReport();
        if (grid == null) {
            return report;
        }
        for (IGridNode node : grid.getNodes()) {
            if (node == null) {
                continue;
            }
            Object machine = node.getMachine();
            IGridBlock gb = node.getGridBlock();
            if (machine == null || gb == null) {
                continue;
            }
            String clsName = machine.getClass().getName().toLowerCase(Locale.ROOT);
            ItemStack rep = null;
            try {
                rep = gb.getMachineRepresentation();
            } catch (Throwable ignored) {}

            String disp = "";
            String regName = "";
            String iconKey = null;
            if (rep != null && rep.getItem() != null) {
                regName = BridgeRegistry.getRegistryName(rep.getItem()) + ":" + rep.getItemDamage();
                iconKey = "item:" + BridgeRegistry.getRegistryName(rep.getItem()) + "@" + rep.getItemDamage();
                IconCache.registerDescriptor(iconKey, "item", BridgeRegistry.getRegistryName(rep.getItem()), rep.getItemDamage());
                try {
                    String d = rep.getDisplayName();
                    if (d != null) disp = BridgeRegistry.stripColorCodes(d);
                } catch (Throwable ignored) {}
            }

            String[] classified = classifyTerminal(clsName, disp.toLowerCase(Locale.ROOT));
            if (classified == null) {
                continue;
            }
            TerminalInfo info = new TerminalInfo();
            info.type = classified[0];
            info.label = classified[1];
            info.displayName = !disp.isEmpty() ? disp : classified[1];
            info.regName = regName;
            info.iconKey = iconKey;
            info.online = node.isActive() && node.meetsChannelRequirements();
            DimensionalCoord loc = gb.getLocation();
            if (loc != null) {
                info.dim = loc.getDimension();
                info.x = loc.x;
                info.y = loc.y;
                info.z = loc.z;
            }
            report.terminals.add(info);

            if ("crafting".equals(info.type)) {
                report.hasCraftingTerminal = true;
                report.hasItemTerminal = true;
            } else if ("item".equals(info.type)) {
                report.hasItemTerminal = true;
            } else if ("fluid".equals(info.type)) {
                report.hasFluidTerminal = true;
            } else if ("pattern".equals(info.type)) {
                report.hasPatternTerminal = true;
                if (clsName.contains("fluid")) {
                    report.hasFluidTerminal = true;
                }
            } else if ("interface".equals(info.type)) {
                report.hasInterfaceTerminal = true;
            } else if ("essentia".equals(info.type)) {
                report.hasEssentiaTerminal = true;
            } else if ("wireless".equals(info.type)) {
                report.hasWireless = true;
            } else if ("monitor".equals(info.type)) {
                report.hasCraftingMonitor = true;
            }
        }

        Collections.sort(report.terminals, new Comparator<TerminalInfo>() {

            @Override
            public int compare(TerminalInfo a, TerminalInfo b) {
                int c = a.type.compareTo(b.type);
                return c != 0 ? c : a.displayName.compareToIgnoreCase(b.displayName);
            }
        });
        return report;
    }

    private static String[] classifyTerminal(String cls, String dispLower) {
        if (cls.contains("securityterminal") || cls.contains("tilesecurity")) {
            return null;
        }
        if (cls.contains("essentia") && cls.contains("terminal")) {
            return new String[] { "essentia", "ME 源质终端" };
        }
        if (cls.contains("interfaceterminal") || dispLower.contains("接口终端") || dispLower.contains("interface terminal")) {
            return new String[] { "interface", "ME 接口终端" };
        }
        if (cls.contains("patternterminal") || dispLower.contains("样板终端") || dispLower.contains("pattern terminal")) {
            return new String[] { "pattern", "ME 样板终端" };
        }
        if (cls.contains("fluidterminal") || (cls.contains("fluid") && cls.contains("terminal"))
            || dispLower.contains("流体终端")) {
            return new String[] { "fluid", "ME 流体终端" };
        }
        if (cls.contains("craftingterminal") || dispLower.contains("合成终端") || dispLower.contains("crafting terminal")) {
            return new String[] { "crafting", "ME 合成终端" };
        }
        if (cls.contains("partterminal") || (cls.contains("terminal") && !cls.contains("security"))
            || dispLower.contains("me终端") || dispLower.contains("me 终端")) {
            return new String[] { "item", "ME 物品终端" };
        }
        if (cls.contains("tilewireless") || cls.contains("wirelessaccess")) {
            return new String[] { "wireless", "ME 无线访问点" };
        }
        if (cls.contains("craftingmonitor") || cls.contains("storagemonitor") || cls.contains("conversionmonitor")) {
            return new String[] { "monitor", "ME 监控面板" };
        }
        return null;
    }
}
