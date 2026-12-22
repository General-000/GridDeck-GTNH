package com.general000.griddeck.ext.ae.service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.ext.ae.bridge.AeTopologyBridge;
import com.general000.griddeck.ext.ae.model.AeTopologySnapshot;

/**
 * Pure-Java AE2 Network Topology 4-View aggregator (zero {@code appeng.*} imports):
 * 1. Role Pods ({@code controllers}, {@code interfaces}, {@code drives}, {@code cpus}, {@code terminals},
 *    {@code buses}, {@code p2p}, {@code storage}, {@code power}, {@code other})
 * 2. Spatial Zones (chunk-grouped device clusters with channel usage & summary)
 * 3. P2P Tunnels (paired by hex frequency with input & output endpoints)
 * 4. 2D Worldmap Devices (coalescing contiguous ME Controllers and Crafting CPU multiblocks into 1 logical device each)
 */
public final class AeTopologyService {

    private static final int MAX_POD_DEVICES = 128;
    private static final int MAX_COALESCED_COORDS = 256;
    private static final int[][] NEIGHBORS_6 = new int[][] {
        { 1, 0, 0 }, { -1, 0, 0 }, { 0, 1, 0 }, { 0, -1, 0 }, { 0, 0, 1 }, { 0, 0, -1 }
    };

    private static final List<String> ROLE_ORDER = Arrays.asList(
        "controllers", "interfaces", "drives", "cpus", "terminals",
        "buses", "p2p", "storage", "power", "other");

    private static final Map<String, String> ROLE_LABELS;
    static {
        Map<String, String> labels = new LinkedHashMap<String, String>();
        labels.put("controllers", "ME 控制器");
        labels.put("interfaces", "ME 接口/组装机");
        labels.put("drives", "ME 驱动器/箱子");
        labels.put("cpus", "合成 CPU");
        labels.put("terminals", "ME 终端/面板");
        labels.put("buses", "输入/输出/存储总线");
        labels.put("p2p", "P2P 通道");
        labels.put("storage", "空间/量化/IO端口");
        labels.put("power", "能源/充能设备");
        labels.put("other", "其他设备");
        ROLE_LABELS = Collections.unmodifiableMap(labels);
    }

    private final GridDeckContext ctx;
    private final AeTopologyBridge bridge;

    public AeTopologyService(GridDeckContext ctx, AeTopologyBridge bridge) {
        this.ctx = ctx;
        this.bridge = bridge;
    }

    public AeTopologySnapshot getSnapshot(final String bridgeId) throws Exception {
        if (bridgeId == null || bridgeId.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 bridgeId");
        }
        if (!bridge.isAvailable()) {
            throw new IllegalStateException("AE2 拓扑桥接不可用");
        }
        final String cleanId = bridgeId.trim();
        long t0 = System.nanoTime();
        AeTopologySnapshot.RawTopologyData raw = ctx.runOnMainThread(
            () -> bridge.readRawTopologyOnMainThread(cleanId, ctx.assets())).get(5, TimeUnit.SECONDS);
        if (raw == null) {
            throw new IllegalArgumentException("未找到 AE 网络中枢: " + cleanId);
        }
        AeTopologySnapshot snap = buildFromRaw(raw);
        ctx.recordStageTiming("snapshot", "ae.topology", System.nanoTime() - t0);
        return snap;
    }

    /**
     * Pure deterministic 4-View builder (unit-testable with zero Minecraft/AE2 runtime).
     */
    public static AeTopologySnapshot buildFromRaw(AeTopologySnapshot.RawTopologyData raw) {
        AeTopologySnapshot snap = new AeTopologySnapshot();
        if (raw == null) {
            return snap;
        }
        snap.bridgeId = raw.bridgeId;
        snap.name = raw.name;
        snap.active = raw.active;
        snap.powered = raw.powered;
        snap.controllerState = raw.controllerState != null ? raw.controllerState : "UNKNOWN";
        snap.networkBooting = raw.networkBooting;
        snap.totalNodes = raw.totalNodes;
        snap.scannedNodes = raw.scannedNodes;
        snap.truncated = raw.truncated;
        snap.updatedAt = raw.updatedAt > 0L ? raw.updatedAt : System.currentTimeMillis();

        // Initialize ordered pods map
        Map<String, AeTopologySnapshot.RolePod> podMap = new LinkedHashMap<String, AeTopologySnapshot.RolePod>();
        for (String role : ROLE_ORDER) {
            AeTopologySnapshot.RolePod pod = new AeTopologySnapshot.RolePod();
            pod.role = role;
            pod.label = ROLE_LABELS.get(role);
            podMap.put(role, pod);
        }

        // Accumulators for spatial zones, P2P tunnels, and coalesced multiblocks
        Map<String, ZoneAccumulator> zoneMap = new LinkedHashMap<String, ZoneAccumulator>();
        Map<String, AeTopologySnapshot.P2pTunnelPair> p2pMap = new LinkedHashMap<String, AeTopologySnapshot.P2pTunnelPair>();
        List<AeTopologySnapshot.RawNode> controllerNodes = new ArrayList<AeTopologySnapshot.RawNode>();
        List<AeTopologySnapshot.RawNode> cpuNodes = new ArrayList<AeTopologySnapshot.RawNode>();
        List<AeTopologySnapshot.RawNode> regularMapNodes = new ArrayList<AeTopologySnapshot.RawNode>();

        int cableCount = 0;
        int channelIssues = 0;
        int totalUsedChannels = 0;

        List<AeTopologySnapshot.RawNode> nodes = raw.nodes != null
            ? raw.nodes : Collections.<AeTopologySnapshot.RawNode>emptyList();

        for (AeTopologySnapshot.RawNode n : nodes) {
            if (n == null) continue;
            if (!n.meetsChannel) {
                channelIssues++;
            }
            if (n.cable) {
                cableCount++;
                continue;
            }
            totalUsedChannels += Math.max(0, n.usedChannels);

            String role = normalizeRole(n.role);
            AeTopologySnapshot.RolePod pod = podMap.get(role);
            pod.count++;
            if (n.active && n.meetsChannel) {
                pod.onlineCount++;
            }
            if (!n.meetsChannel) {
                pod.channelIssues++;
            }
            pod.usedChannels += Math.max(0, n.usedChannels);
            if (pod.devices.size() < MAX_POD_DEVICES) {
                AeTopologySnapshot.DevicePoint dp = new AeTopologySnapshot.DevicePoint();
                dp.name = n.name != null ? n.name : role;
                dp.role = role;
                dp.dim = n.dim;
                dp.x = n.x;
                dp.y = n.y;
                dp.z = n.z;
                dp.side = n.side;
                dp.active = n.active;
                dp.meetsChannel = n.meetsChannel;
                dp.usedChannels = n.usedChannels;
                dp.maxChannels = n.maxChannels;
                pod.devices.add(dp);
            }

            // Spatial zone (chunk grouping using Math.floorDiv for negative coordinates)
            int chunkX = Math.floorDiv(n.x, 16);
            int chunkZ = Math.floorDiv(n.z, 16);
            String zoneId = n.dim + ":" + chunkX + ":" + chunkZ;
            ZoneAccumulator za = zoneMap.get(zoneId);
            if (za == null) {
                za = new ZoneAccumulator(zoneId, n.dim, chunkX, chunkZ);
                zoneMap.put(zoneId, za);
            }
            za.add(n, role);

            // P2P pairing
            if (n.isP2p || "p2p".equals(role)) {
                String freqHex = formatP2pFreq(n.p2pFreq);
                String pType = (n.p2pType != null && !n.p2pType.trim().isEmpty()) ? n.p2pType.trim() : "ME";
                String pairKey = pType + ":" + freqHex;
                AeTopologySnapshot.P2pTunnelPair pair = p2pMap.get(pairKey);
                if (pair == null) {
                    pair = new AeTopologySnapshot.P2pTunnelPair();
                    pair.freq = freqHex;
                    pair.type = pType;
                    pair.customName = "";
                    pair.bound = n.p2pFreq != 0L;
                    p2pMap.put(pairKey, pair);
                }
                AeTopologySnapshot.P2pEndpoint ep = new AeTopologySnapshot.P2pEndpoint();
                ep.dim = n.dim;
                ep.x = n.x;
                ep.y = n.y;
                ep.z = n.z;
                ep.side = n.side;
                ep.customName = n.p2pCustomName != null ? n.p2pCustomName : "";
                ep.active = n.active;
                ep.meetsChannel = n.meetsChannel;
                ep.usedChannels = n.usedChannels;
                if (n.p2pOutput) {
                    pair.outputs.add(ep);
                } else {
                    pair.inputs.add(ep);
                }
                if ((pair.customName == null || pair.customName.isEmpty())
                    && ep.customName != null && !ep.customName.isEmpty()) {
                    pair.customName = ep.customName;
                }
            }

            // Worldmap candidates
            if ("controllers".equals(role)) {
                controllerNodes.add(n);
            } else if ("cpus".equals(role)) {
                cpuNodes.add(n);
            } else {
                regularMapNodes.add(n);
            }
        }

        snap.cableCount = cableCount;
        snap.channelIssueCount = channelIssues;
        snap.totalUsedChannels = totalUsedChannels;

        // 1. Finalize pods (include all roles in order)
        for (AeTopologySnapshot.RolePod pod : podMap.values()) {
            snap.pods.add(pod);
        }

        // 2. Finalize spatial zones (sorted by deviceCount desc, then zoneId)
        for (ZoneAccumulator za : zoneMap.values()) {
            snap.spatialZones.add(za.build());
        }
        Collections.sort(snap.spatialZones, new Comparator<AeTopologySnapshot.SpatialZone>() {
            @Override
            public int compare(AeTopologySnapshot.SpatialZone a, AeTopologySnapshot.SpatialZone b) {
                int c = Integer.compare(b.deviceCount, a.deviceCount);
                if (c != 0) return c;
                return a.zoneId.compareTo(b.zoneId);
            }
        });

        // 3. Finalize P2P tunnels (bound first, then type & freq)
        snap.p2pTunnels.addAll(p2pMap.values());
        Collections.sort(snap.p2pTunnels, new Comparator<AeTopologySnapshot.P2pTunnelPair>() {
            @Override
            public int compare(AeTopologySnapshot.P2pTunnelPair a, AeTopologySnapshot.P2pTunnelPair b) {
                if (a.bound != b.bound) return a.bound ? -1 : 1;
                int c = a.type.compareToIgnoreCase(b.type);
                if (c != 0) return c;
                return a.freq.compareToIgnoreCase(b.freq);
            }
        });

        // 4. Finalize 2D Worldmap devices with contiguous Controller & CPU multiblock coalescing
        List<AeTopologySnapshot.MapDevice> mapDevices = new ArrayList<AeTopologySnapshot.MapDevice>();
        coalesceContiguousMultiblocks(controllerNodes, "controllers", "ME 控制器", mapDevices);
        coalesceContiguousMultiblocks(cpuNodes, "cpus", "合成 CPU", mapDevices);
        int seq = 0;
        for (AeTopologySnapshot.RawNode n : regularMapNodes) {
            AeTopologySnapshot.MapDevice md = new AeTopologySnapshot.MapDevice();
            String role = normalizeRole(n.role);
            md.id = role + ":" + n.dim + ":" + n.x + ":" + n.y + ":" + n.z + ":" + (seq++);
            md.role = role;
            md.name = (n.name != null && !n.name.isEmpty()) ? n.name : ROLE_LABELS.get(role);
            md.dim = n.dim;
            md.x = n.x;
            md.y = n.y;
            md.z = n.z;
            md.blockCount = 1;
            md.coords.add(new AeTopologySnapshot.Coord(n.x, n.y, n.z));
            md.active = n.active;
            md.meetsChannel = n.meetsChannel;
            md.usedChannels = n.usedChannels;
            mapDevices.add(md);
        }
        snap.mapDevices = mapDevices;

        // Compute bounds over mapDevices
        if (mapDevices.isEmpty()) {
            snap.bounds = new AeTopologySnapshot.Bounds(0, 0, 0, 0);
        } else {
            int minX = Integer.MAX_VALUE;
            int maxX = Integer.MIN_VALUE;
            int minZ = Integer.MAX_VALUE;
            int maxZ = Integer.MIN_VALUE;
            for (AeTopologySnapshot.MapDevice md : mapDevices) {
                if (md.coords != null && !md.coords.isEmpty()) {
                    for (AeTopologySnapshot.Coord c : md.coords) {
                        if (c.x < minX) minX = c.x;
                        if (c.x > maxX) maxX = c.x;
                        if (c.z < minZ) minZ = c.z;
                        if (c.z > maxZ) maxZ = c.z;
                    }
                } else {
                    if (md.x < minX) minX = md.x;
                    if (md.x > maxX) maxX = md.x;
                    if (md.z < minZ) minZ = md.z;
                    if (md.z > maxZ) maxZ = md.z;
                }
            }
            snap.bounds = new AeTopologySnapshot.Bounds(minX, maxX, minZ, maxZ);
        }

        return snap;
    }

    private static void coalesceContiguousMultiblocks(List<AeTopologySnapshot.RawNode> nodes, String role,
        String defaultLabel, List<AeTopologySnapshot.MapDevice> out) {
        if (nodes.isEmpty()) {
            return;
        }
        // Group nodes by exact (dim, x, y, z) to deduplicate multi-node blocks cleanly
        Map<String, AeTopologySnapshot.RawNode> byPos = new LinkedHashMap<String, AeTopologySnapshot.RawNode>();
        for (AeTopologySnapshot.RawNode n : nodes) {
            String key = posKey(n.dim, n.x, n.y, n.z);
            if (!byPos.containsKey(key)) {
                byPos.put(key, n);
            }
        }

        Set<String> visited = new HashSet<String>();
        int clusterIndex = 0;

        for (Map.Entry<String, AeTopologySnapshot.RawNode> entry : byPos.entrySet()) {
            String startKey = entry.getKey();
            if (visited.contains(startKey)) {
                continue;
            }
            clusterIndex++;
            List<AeTopologySnapshot.RawNode> cluster = new ArrayList<AeTopologySnapshot.RawNode>();
            Deque<AeTopologySnapshot.RawNode> queue = new ArrayDeque<AeTopologySnapshot.RawNode>();
            visited.add(startKey);
            queue.add(entry.getValue());

            while (!queue.isEmpty()) {
                AeTopologySnapshot.RawNode cur = queue.poll();
                cluster.add(cur);
                for (int[] d : NEIGHBORS_6) {
                    String nk = posKey(cur.dim, cur.x + d[0], cur.y + d[1], cur.z + d[2]);
                    if (!visited.contains(nk)) {
                        AeTopologySnapshot.RawNode neighbor = byPos.get(nk);
                        if (neighbor != null) {
                            visited.add(nk);
                            queue.add(neighbor);
                        }
                    }
                }
            }

            long sumX = 0L;
            long sumY = 0L;
            long sumZ = 0L;
            boolean anyActive = false;
            boolean allMeetsChannel = true;
            int maxUsedCh = 0;
            int dim = cluster.get(0).dim;

            AeTopologySnapshot.MapDevice md = new AeTopologySnapshot.MapDevice();
            for (AeTopologySnapshot.RawNode c : cluster) {
                sumX += c.x;
                sumY += c.y;
                sumZ += c.z;
                if (c.active) anyActive = true;
                if (!c.meetsChannel) allMeetsChannel = false;
                if (c.usedChannels > maxUsedCh) maxUsedCh = c.usedChannels;
                if (md.coords.size() < MAX_COALESCED_COORDS) {
                    md.coords.add(new AeTopologySnapshot.Coord(c.x, c.y, c.z));
                }
            }

            int count = cluster.size();
            md.id = role + ":cluster:" + dim + ":" + clusterIndex;
            md.role = role;
            md.name = defaultLabel + (count > 1 ? (" (" + count + " 块)") : "");
            md.dim = dim;
            md.x = (int) Math.round((double) sumX / count);
            md.y = (int) Math.round((double) sumY / count);
            md.z = (int) Math.round((double) sumZ / count);
            md.blockCount = count;
            md.active = anyActive;
            md.meetsChannel = allMeetsChannel;
            md.usedChannels = maxUsedCh;
            out.add(md);
        }
    }

    private static final class ZoneAccumulator {
        final String zoneId;
        final int dim;
        final int chunkX;
        final int chunkZ;
        long sumX;
        long sumY;
        long sumZ;
        int deviceCount;
        int channels;
        int channelIssues;
        final Map<String, Integer> roleCounts = new LinkedHashMap<String, Integer>();

        ZoneAccumulator(String zoneId, int dim, int chunkX, int chunkZ) {
            this.zoneId = zoneId;
            this.dim = dim;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
        }

        void add(AeTopologySnapshot.RawNode n, String role) {
            sumX += n.x;
            sumY += n.y;
            sumZ += n.z;
            deviceCount++;
            channels += Math.max(0, n.usedChannels);
            if (!n.meetsChannel) {
                channelIssues++;
            }
            Integer prev = roleCounts.get(role);
            roleCounts.put(role, Integer.valueOf((prev != null ? prev.intValue() : 0) + 1));
        }

        AeTopologySnapshot.SpatialZone build() {
            AeTopologySnapshot.SpatialZone z = new AeTopologySnapshot.SpatialZone();
            z.zoneId = zoneId;
            z.dim = dim;
            z.chunkX = chunkX;
            z.chunkZ = chunkZ;
            z.deviceCount = deviceCount;
            z.channels = channels;
            z.channelIssues = channelIssues;
            if (deviceCount > 0) {
                z.centerX = (int) Math.round((double) sumX / deviceCount);
                z.centerY = (int) Math.round((double) sumY / deviceCount);
                z.centerZ = (int) Math.round((double) sumZ / deviceCount);
            }
            z.roleCounts.putAll(roleCounts);

            StringBuilder sb = new StringBuilder();
            for (String role : ROLE_ORDER) {
                Integer cnt = roleCounts.get(role);
                if (cnt == null || cnt.intValue() <= 0) continue;
                if (sb.length() > 0) sb.append(", ");
                sb.append(ROLE_LABELS.get(role)).append(" x").append(cnt.intValue());
            }
            z.summary = sb.toString();
            return z;
        }
    }

    private static String normalizeRole(String role) {
        if (role == null) return "other";
        String lower = role.trim().toLowerCase(Locale.ROOT);
        return ROLE_LABELS.containsKey(lower) ? lower : "other";
    }

    private static String formatP2pFreq(long freq) {
        if ((freq & ~0xFFFFL) == 0L) {
            return String.format(Locale.ROOT, "%04X", Long.valueOf(freq & 0xFFFFL));
        }
        return Long.toHexString(freq).toUpperCase(Locale.ROOT);
    }

    private static String posKey(int dim, int x, int y, int z) {
        return dim + ":" + x + ":" + y + ":" + z;
    }
}
