package com.general000.griddeck.ext.ae.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java DTOs for AE2 Network Topology 4-View snapshot
 * (Role Pods, Spatial Zones, P2P Tunnels, and Coalesced 2D Worldmap Devices).
 */
public final class AeTopologySnapshot {

    public static final class RawNode {
        public String name;
        public String role; // controllers | interfaces | drives | cpus | terminals | buses | p2p | storage | power | other
        public boolean cable;
        public int dim;
        public int x;
        public int y;
        public int z;
        public int side = -1;
        public boolean active;
        public boolean meetsChannel;
        public int usedChannels;
        public int maxChannels;

        public boolean isP2p;
        public long p2pFreq;
        public boolean p2pOutput;
        public String p2pType;
        public String p2pCustomName;
    }

    public static final class RawTopologyData {
        public String bridgeId;
        public String name;
        public boolean active;
        public boolean powered;
        public String controllerState = "UNKNOWN";
        public boolean networkBooting;
        public int totalNodes;
        public int scannedNodes;
        public boolean truncated;
        public long updatedAt;
        public List<RawNode> nodes = new ArrayList<RawNode>();
    }

    public static final class Coord {
        public int x;
        public int y;
        public int z;

        public Coord() {}

        public Coord(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    public static final class Bounds {
        public int minX;
        public int maxX;
        public int minZ;
        public int maxZ;

        public Bounds() {}

        public Bounds(int minX, int maxX, int minZ, int maxZ) {
            this.minX = minX;
            this.maxX = maxX;
            this.minZ = minZ;
            this.maxZ = maxZ;
        }
    }

    public static final class DevicePoint {
        public String name;
        public String role;
        public int dim;
        public int x;
        public int y;
        public int z;
        public int side = -1;
        public boolean active;
        public boolean meetsChannel;
        public int usedChannels;
        public int maxChannels;
    }

    public static final class RolePod {
        public String role;
        public String label;
        public int count;
        public int onlineCount;
        public int channelIssues;
        public int usedChannels;
        public List<DevicePoint> devices = new ArrayList<DevicePoint>();
    }

    public static final class SpatialZone {
        public String zoneId;
        public int dim;
        public int chunkX;
        public int chunkZ;
        public int centerX;
        public int centerY;
        public int centerZ;
        public int deviceCount;
        public int channels;
        public int channelIssues;
        public String summary;
        public Map<String, Integer> roleCounts = new LinkedHashMap<String, Integer>();
    }

    public static final class P2pEndpoint {
        public int dim;
        public int x;
        public int y;
        public int z;
        public int side = -1;
        public String customName;
        public boolean active;
        public boolean meetsChannel;
        public int usedChannels;
    }

    public static final class P2pTunnelPair {
        public String freq;
        public String type;
        public String customName;
        public boolean bound;
        public List<P2pEndpoint> inputs = new ArrayList<P2pEndpoint>();
        public List<P2pEndpoint> outputs = new ArrayList<P2pEndpoint>();
    }

    public static final class MapDevice {
        public String id;
        public String role;
        public String name;
        public int dim;
        public int x;
        public int y;
        public int z;
        public int blockCount;
        public List<Coord> coords = new ArrayList<Coord>();
        public boolean active;
        public boolean meetsChannel;
        public int usedChannels;
    }

    public String bridgeId;
    public String name;
    public boolean active;
    public boolean powered;
    public String controllerState = "UNKNOWN";
    public boolean networkBooting;
    public int totalNodes;
    public int scannedNodes;
    public boolean truncated;
    public int cableCount;
    public int channelIssueCount;
    public int totalUsedChannels;
    public Bounds bounds = new Bounds(0, 0, 0, 0);
    public List<RolePod> pods = new ArrayList<RolePod>();
    public List<SpatialZone> spatialZones = new ArrayList<SpatialZone>();
    public List<P2pTunnelPair> p2pTunnels = new ArrayList<P2pTunnelPair>();
    public List<MapDevice> mapDevices = new ArrayList<MapDevice>();
    public long updatedAt;
}
