package com.general000.griddeck.ae;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

import net.minecraft.item.ItemStack;

import com.general000.griddeck.tile.TileAeBridge;

import appeng.api.networking.GridFlags;
import appeng.api.networking.IGrid;
import appeng.api.networking.IGridBlock;
import appeng.api.networking.IGridConnection;
import appeng.api.networking.IGridNode;
import appeng.api.util.DimensionalCoord;

/**
 * AE2 device, channel, and idle-power topology diagnostics using 100% public appeng.api interfaces.
 */
public final class AeTopologyService {

    public static final class DeviceGroup {
        public String name;
        public String regName;
        public String iconKey;
        public int count;
        public int channelUsers;
        public int offlineCount;
        public double totalIdlePower;
    }

    public static final class NodeIssue {
        public String name;
        public int dim;
        public int x;
        public int y;
        public int z;
        public String reason;
        public boolean active;
        public boolean meetsChannels;
    }

    public static final class TopologyReport {
        public boolean ok;
        public int totalNodes;
        public int activeNodes;
        public int channelRequiringNodes;
        public int missingChannelNodes;
        public int maxLinkChannels;
        public double totalIdlePower;
        public List<DeviceGroup> devices = new ArrayList<DeviceGroup>();
        public List<NodeIssue> issues = new ArrayList<NodeIssue>();
    }

    private AeTopologyService() {}

    public static TopologyReport inspect(final String bridgeId) throws Exception {
        return BridgeRegistry.callOnServerThread(new Callable<TopologyReport>() {

            @Override
            public TopologyReport call() {
                TopologyReport report = new TopologyReport();
                TileAeBridge bridge = BridgeRegistry.getBridge(bridgeId);
                if (bridge == null || !bridge.isBridgeActive()) {
                    throw new IllegalStateException("AE 网络中枢离线或未连接网络");
                }
                IGrid grid = bridge.getActiveGrid();
                if (grid == null) {
                    throw new IllegalStateException("找不到活跃的 AE2 网格");
                }

                Map<String, DeviceGroup> groups = new HashMap<String, DeviceGroup>();
                int maxConnCh = 0;

                for (IGridNode node : grid.getNodes()) {
                    if (node == null) {
                        continue;
                    }
                    report.totalNodes++;
                    boolean active = node.isActive();
                    boolean meets = node.meetsChannelRequirements();
                    boolean needsCh = node.hasFlag(GridFlags.REQUIRE_CHANNEL);
                    if (active) {
                        report.activeNodes++;
                    }
                    if (needsCh) {
                        report.channelRequiringNodes++;
                    }
                    if (!meets) {
                        report.missingChannelNodes++;
                    }

                    for (IGridConnection conn : node.getConnections()) {
                        if (conn != null) {
                            int ch = conn.getUsedChannels();
                            if (ch > maxConnCh) {
                                maxConnCh = ch;
                            }
                        }
                    }

                    IGridBlock gb = node.getGridBlock();
                    double idle = gb != null ? Math.max(0.0D, gb.getIdlePowerUsage()) : 0.0D;
                    report.totalIdlePower += idle;

                    String name = "未知 AE 设备";
                    String regName = "appliedenergistics2:unknown";
                    String iconKey = null;
                    if (gb != null) {
                        ItemStack rep = null;
                        try {
                            rep = gb.getMachineRepresentation();
                        } catch (Throwable ignored) {}
                        if (rep != null && rep.getItem() != null) {
                            regName = BridgeRegistry.getRegistryName(rep.getItem()) + ":" + rep.getItemDamage();
                            try {
                                String disp = rep.getDisplayName();
                                if (disp != null && !disp.trim().isEmpty()) {
                                    name = BridgeRegistry.stripColorCodes(disp);
                                }
                            } catch (Throwable ignored) {}
                            iconKey = "item:" + BridgeRegistry.getRegistryName(rep.getItem()) + "@"
                                + rep.getItemDamage();
                        } else if (node.getMachine() != null) {
                            name = node.getMachine().getClass().getSimpleName();
                        }
                    }

                    String groupKey = name + "|" + regName;
                    DeviceGroup dg = groups.get(groupKey);
                    if (dg == null) {
                        dg = new DeviceGroup();
                        dg.name = name;
                        dg.regName = regName;
                        dg.iconKey = iconKey;
                        groups.put(groupKey, dg);
                    }
                    dg.count++;
                    if (needsCh) dg.channelUsers++;
                    if (!active || !meets) dg.offlineCount++;
                    dg.totalIdlePower += idle;

                    if ((!meets || !active) && report.issues.size() < 60 && gb != null) {
                        DimensionalCoord loc = gb.getLocation();
                        NodeIssue issue = new NodeIssue();
                        issue.name = name;
                        issue.active = active;
                        issue.meetsChannels = meets;
                        if (loc != null) {
                            issue.dim = loc.getDimension();
                            issue.x = loc.x;
                            issue.y = loc.y;
                            issue.z = loc.z;
                        }
                        if (!meets) {
                            issue.reason = "频道不足";
                        } else {
                            issue.reason = "设备离线/供电不足";
                        }
                        report.issues.add(issue);
                    }
                }

                report.maxLinkChannels = maxConnCh;
                report.totalIdlePower = Math.round(report.totalIdlePower * 10.0D) / 10.0D;

                List<DeviceGroup> list = new ArrayList<DeviceGroup>(groups.values());
                for (DeviceGroup dg : list) {
                    dg.totalIdlePower = Math.round(dg.totalIdlePower * 10.0D) / 10.0D;
                }
                Collections.sort(list, new Comparator<DeviceGroup>() {

                    @Override
                    public int compare(DeviceGroup a, DeviceGroup b) {
                        int c = Double.compare(b.totalIdlePower, a.totalIdlePower);
                        if (c != 0) return c;
                        return Integer.compare(b.count, a.count);
                    }
                });
                report.devices = list;
                report.ok = true;
                return report;
            }
        }, 5);
    }
}
