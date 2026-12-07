package com.general000.griddeck.ae;

import java.util.ArrayList;
import java.util.List;

/**
 * Immutable snapshot DTOs shared safely between the Minecraft server thread and HTTP worker threads.
 */
public final class NetworkSnapshot {

    private NetworkSnapshot() {}

    public static final class BridgeData {
        public BridgeSummary summary;
        public List<StackEntry> items = new ArrayList<StackEntry>();
        public List<StackEntry> fluids = new ArrayList<StackEntry>();
        public List<CpuSummary> cpus = new ArrayList<CpuSummary>();
        public AeTerminalDetector.TerminalReport terminals = new AeTerminalDetector.TerminalReport();
    }

    public static final class BridgeSummary {
        public String id;
        public String name;
        public int dim;
        public int x;
        public int y;
        public int z;
        public boolean online;
        public boolean active;
        public boolean powered;
        public int nodeCount;
        public double powerUsage;
        public double powerInjection;
        public double idlePowerUsage;
        public double storedPower;
        public double maxStoredPower;

        public long itemBytesUsed;
        public long itemBytesTotal;
        public long itemTypesUsed;
        public long itemTypesTotal;

        public long fluidBytesUsed;
        public long fluidBytesTotal;
        public long fluidTypesUsed;
        public long fluidTypesTotal;

        public int itemEntriesCount;
        public int fluidEntriesCount;
        public int craftableCount;
        public int cpuTotal;
        public int cpuBusy;
        public long revision;
        public long updatedAt;
    }

    public static final class StackEntry {
        public String key;
        public String kind; // "item" or "fluid"
        public String regName;
        public int meta;
        public String modId;
        public String displayName;
        public long count;
        public boolean craftable;
        public long countRequestable;
        public double flowPerSec;
        public String nbtSummary;
    }

    public static final class CpuTaskItem {
        public String displayName;
        public String kind;
        public long count;
    }

    public static final class CpuSummary {
        public int index;
        public String name;
        public boolean busy;
        public boolean suspended;
        public long availableStorage;
        public long usedStorage;
        public int coProcessors;
        public long elapsedMs;
        public long startCount;
        public long remainingCount;
        public String finalOutputName;
        public String finalOutputKind;
        public long finalOutputCount;
        public String sourcePlayer;
        public boolean canCancel;
        public List<CpuTaskItem> activeTasks = new ArrayList<CpuTaskItem>();
        public List<CpuTaskItem> pendingTasks = new ArrayList<CpuTaskItem>();
    }

    public static final class PlanLine {
        public String displayName;
        public String kind;
        public String regName;
        public long stored;
        public long toCraft;
        public long missing;
    }

    public static final class EligibleCpu {
        public int index;
        public String name;
        public long availableStorage;
        public int coProcessors;
        public boolean busy;
        public boolean fits;
    }

    public static final class CraftSimResult {
        public boolean ok;
        public boolean simulationMissing;
        public String error;
        public String simId;
        public String itemKey;
        public String displayName;
        public String kind;
        public long requestedAmount;
        public long byteTotal;
        public List<PlanLine> plan = new ArrayList<PlanLine>();
        public List<PlanLine> missing = new ArrayList<PlanLine>();
        public List<EligibleCpu> cpus = new ArrayList<EligibleCpu>();
    }
}
