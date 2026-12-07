package com.general000.griddeck.ae;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.fluids.Fluid;
import net.minecraftforge.fluids.FluidStack;

import com.general000.griddeck.GridDeckConfig;
import com.general000.griddeck.GridDeckMod;
import com.general000.griddeck.icon.IconCache;
import com.general000.griddeck.network.GridDeckNetwork;
import com.general000.griddeck.tile.TileAeBridge;
import com.general000.griddeck.web.SseBroadcaster;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;

import appeng.api.AEApi;
import appeng.api.networking.IGrid;
import appeng.api.networking.IGridNode;
import appeng.api.networking.crafting.CraftingItemList;
import appeng.api.networking.crafting.ICraftingCPU;
import appeng.api.networking.crafting.ICraftingGrid;
import appeng.api.networking.crafting.ICraftingPatternDetails;
import appeng.api.networking.energy.IEnergyGrid;
import appeng.api.networking.storage.IStorageGrid;
import appeng.api.storage.ICellInventory;
import appeng.api.storage.ICellInventoryHandler;
import appeng.api.storage.ICellProvider;
import appeng.api.storage.IMEInventory;
import appeng.api.storage.IMEInventoryHandler;
import appeng.api.storage.IMEMonitor;
import appeng.api.storage.StorageChannel;
import appeng.api.storage.data.IAEFluidStack;
import appeng.api.storage.data.IAEItemStack;
import appeng.api.storage.data.IAEStack;
import appeng.api.storage.data.IItemList;
import appeng.me.cluster.implementations.CraftingCPUCluster;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import cpw.mods.fml.common.registry.GameRegistry;

/**
 * Thread-safe bridge registry, periodic AE2 snapshot sampler, and main-thread task dispatcher.
 */
public final class BridgeRegistry {

    private static final Map<String, TileAeBridge> ACTIVE_BRIDGES = new ConcurrentHashMap<String, TileAeBridge>();
    private static final Map<String, NetworkSnapshot.BridgeData> SNAPSHOTS = new ConcurrentHashMap<String, NetworkSnapshot.BridgeData>();
    private static final Map<String, Long> REVISIONS = new ConcurrentHashMap<String, Long>();
    private static final Map<String, Long> CONTENT_HASHES = new ConcurrentHashMap<String, Long>();
    private static final ConcurrentLinkedQueue<Runnable> SERVER_TASKS = new ConcurrentLinkedQueue<Runnable>();
    private static int tickCounter = 0;

    public static final BridgeRegistry INSTANCE = new BridgeRegistry();

    private BridgeRegistry() {}

    public static void register(TileAeBridge bridge) {
        if (bridge == null) {
            return;
        }
        String id = bridge.getBridgeId();
        ACTIVE_BRIDGES.put(id, bridge);
        refreshBridgeNow(bridge);
    }

    public static void unregister(TileAeBridge bridge) {
        if (bridge == null) {
            return;
        }
        String id = bridge.getBridgeId();
        ACTIVE_BRIDGES.remove(id, bridge);
        SNAPSHOTS.remove(id);
    }

    public static void clearAll() {
        ACTIVE_BRIDGES.clear();
        SNAPSHOTS.clear();
        REVISIONS.clear();
        CONTENT_HASHES.clear();
        SERVER_TASKS.clear();
        FlowRateTracker.clearAll();
        tickCounter = 0;
    }

    public static TileAeBridge getBridge(String bridgeId) {
        return bridgeId != null ? ACTIVE_BRIDGES.get(bridgeId) : null;
    }

    public static List<TileAeBridge> getLoadedBridges() {
        return new ArrayList<TileAeBridge>(ACTIVE_BRIDGES.values());
    }

    public static List<NetworkSnapshot.BridgeSummary> listSummaries() {
        List<NetworkSnapshot.BridgeSummary> list = new ArrayList<NetworkSnapshot.BridgeSummary>();
        for (NetworkSnapshot.BridgeData data : SNAPSHOTS.values()) {
            if (data != null && data.summary != null) {
                list.add(data.summary);
            }
        }
        Collections.sort(list, new Comparator<NetworkSnapshot.BridgeSummary>() {

            @Override
            public int compare(NetworkSnapshot.BridgeSummary a, NetworkSnapshot.BridgeSummary b) {
                String na = a.name != null ? a.name : "";
                String nb = b.name != null ? b.name : "";
                int c = na.compareToIgnoreCase(nb);
                return c != 0 ? c : a.id.compareTo(b.id);
            }
        });
        return list;
    }

    public static NetworkSnapshot.BridgeData getSnapshot(String bridgeId) {
        return bridgeId != null ? SNAPSHOTS.get(bridgeId) : null;
    }

    /**
     * Executes a task safely on the Minecraft server thread and waits for its result.
     */
    public static <T> T callOnServerThread(final Callable<T> task, long timeoutSeconds) throws Exception {
        final CompletableFuture<T> future = new CompletableFuture<T>();
        SERVER_TASKS.add(new Runnable() {

            @Override
            public void run() {
                try {
                    future.complete(task.call());
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            }
        });
        return future.get(timeoutSeconds, TimeUnit.SECONDS);
    }

    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        // Drain queued server-thread tasks (capped per tick to avoid tick starvation)
        int processed = 0;
        Runnable task;
        while (processed < 32 && (task = SERVER_TASKS.poll()) != null) {
            try {
                task.run();
            } catch (Throwable t) {
                GridDeckMod.LOG.warn("Error running queued GridDeck server task", t);
            }
            processed++;
        }

        tickCounter++;
        if (tickCounter % 10 == 0) {
            dispatchPendingIconRequests();
        }
        int interval = SseBroadcaster.hasSubscribers() ? 10 : Math.max(10, GridDeckConfig.snapshotIntervalTicks);
        if (tickCounter % interval == 0) {
            for (TileAeBridge bridge : new ArrayList<TileAeBridge>(ACTIVE_BRIDGES.values())) {
                if (bridge.isInvalid() || bridge.getWorldObj() == null) {
                    unregister(bridge);
                    continue;
                }
                refreshBridgeNow(bridge);
            }
        }
    }

    private static void dispatchPendingIconRequests() {
        MinecraftServer server = MinecraftServer.getServer();
        if (server == null || server.getConfigurationManager() == null) {
            return;
        }
        List<?> players = server.getConfigurationManager().playerEntityList;
        if (players == null || players.isEmpty()) {
            return;
        }
        List<IconCache.IconDescriptor> batch = IconCache.pollPending(8);
        if (batch.isEmpty()) {
            return;
        }
        for (Object obj : players) {
            if (obj instanceof EntityPlayerMP) {
                GridDeckNetwork.CHANNEL.sendTo(new GridDeckNetwork.PacketRequestIcons(batch), (EntityPlayerMP) obj);
                break;
            }
        }
    }

    public static NetworkSnapshot.BridgeData refreshBridgeNow(TileAeBridge bridge) {
        if (bridge == null || bridge.getWorldObj() == null || bridge.getWorldObj().isRemote) {
            return null;
        }
        try {
            NetworkSnapshot.BridgeData data = captureBridge(bridge);
            String id = bridge.getBridgeId();
            long hash = computeSnapshotHash(data);
            Long prevHash = CONTENT_HASHES.get(id);
            long rev = REVISIONS.containsKey(id) ? REVISIONS.get(id).longValue() : 1L;
            boolean changed = (prevHash == null || prevHash.longValue() != hash);
            if (changed) {
                rev++;
                REVISIONS.put(id, Long.valueOf(rev));
                CONTENT_HASHES.put(id, Long.valueOf(hash));
            }
            data.summary.revision = rev;
            SNAPSHOTS.put(id, data);
            MetricsHistoryStore.record(data.summary);
            if (changed) {
                SseBroadcaster.broadcastUpdate(id, rev);
            }
            return data;
        } catch (Throwable t) {
            GridDeckMod.LOG.warn("Failed to capture AE2 snapshot for bridge " + bridge.getBridgeId(), t);
            return SNAPSHOTS.get(bridge.getBridgeId());
        }
    }

    private static NetworkSnapshot.BridgeData captureBridge(TileAeBridge bridge) {
        NetworkSnapshot.BridgeData data = new NetworkSnapshot.BridgeData();
        NetworkSnapshot.BridgeSummary s = new NetworkSnapshot.BridgeSummary();
        data.summary = s;

        s.id = bridge.getBridgeId();
        s.name = bridge.getDisplayName();
        s.dim = bridge.getWorldObj().provider.dimensionId;
        s.x = bridge.xCoord;
        s.y = bridge.yCoord;
        s.z = bridge.zCoord;
        s.online = true;
        s.active = bridge.isBridgeActive();
        s.updatedAt = System.currentTimeMillis();

        IGrid grid = bridge.getActiveGrid();
        if (grid == null || !s.active) {
            return data;
        }

        s.nodeCount = grid.getNodes().size();

        // 1. Energy stats
        IEnergyGrid energyGrid = grid.getCache(IEnergyGrid.class);
        if (energyGrid != null) {
            s.powered = energyGrid.isNetworkPowered();
            s.powerUsage = energyGrid.getAvgPowerUsage();
            s.powerInjection = energyGrid.getAvgPowerInjection();
            s.idlePowerUsage = energyGrid.getIdlePowerUsage();
            s.storedPower = energyGrid.getStoredPower();
            s.maxStoredPower = energyGrid.getMaxStoredPower();
        }

        // 2. Cell byte/type capacities via public ICellProvider API
        Set<Object> visitedProviders = new HashSet<Object>();
        for (IGridNode node : grid.getNodes()) {
            Object machine = node.getMachine();
            if (machine instanceof ICellProvider && visitedProviders.add(machine)) {
                ICellProvider provider = (ICellProvider) machine;
                accumulateCellStats(provider, StorageChannel.ITEMS, s, true);
                accumulateCellStats(provider, StorageChannel.FLUIDS, s, false);
            }
        }

        // 3. Storage & craftable items/fluids
        IStorageGrid storageGrid = grid.getCache(IStorageGrid.class);
        ICraftingGrid craftingGrid = grid.getCache(ICraftingGrid.class);

        Map<String, NetworkSnapshot.StackEntry> itemMap = new HashMap<String, NetworkSnapshot.StackEntry>();
        Map<String, NetworkSnapshot.StackEntry> fluidMap = new HashMap<String, NetworkSnapshot.StackEntry>();

        if (storageGrid != null) {
            IMEMonitor<IAEItemStack> itemMonitor = storageGrid.getItemInventory();
            if (itemMonitor != null) {
                for (IAEItemStack aeItem : itemMonitor.getStorageList()) {
                    if (aeItem == null) {
                        continue;
                    }
                    if (aeItem.getStackSize() <= 0 && !aeItem.isCraftable()) {
                        continue;
                    }
                    NetworkSnapshot.StackEntry entry = toItemEntry(aeItem);
                    if (entry != null) {
                        mergeEntry(itemMap, entry);
                    }
                }
            }
            IMEMonitor<IAEFluidStack> fluidMonitor = storageGrid.getFluidInventory();
            if (fluidMonitor != null) {
                for (IAEFluidStack aeFluid : fluidMonitor.getStorageList()) {
                    if (aeFluid == null) {
                        continue;
                    }
                    if (aeFluid.getStackSize() <= 0 && !aeFluid.isCraftable()) {
                        continue;
                    }
                    NetworkSnapshot.StackEntry entry = toFluidEntry(aeFluid);
                    if (entry != null) {
                        mergeEntry(fluidMap, entry);
                    }
                }
            }
        }

        // Ensure all craftable patterns (including 0-stock items & fluids) appear as craftable
        if (craftingGrid != null) {
            ImmutableMap<IAEStack<?>, ImmutableList<ICraftingPatternDetails>> patterns = craftingGrid
                .getCraftingMultiPatterns();
            if (patterns != null) {
                for (IAEStack<?> out : patterns.keySet()) {
                    if (out == null) {
                        continue;
                    }
                    if (out instanceof IAEItemStack) {
                        NetworkSnapshot.StackEntry entry = toItemEntry((IAEItemStack) out);
                        if (entry != null) {
                            entry.count = 0;
                            entry.craftable = true;
                            mergeCraftableOnly(itemMap, entry);
                        }
                    } else if (out instanceof IAEFluidStack) {
                        NetworkSnapshot.StackEntry entry = toFluidEntry((IAEFluidStack) out);
                        if (entry != null) {
                            entry.count = 0;
                            entry.craftable = true;
                            mergeCraftableOnly(fluidMap, entry);
                        }
                    }
                }
            }
        }

        data.items = new ArrayList<NetworkSnapshot.StackEntry>(itemMap.values());
        data.fluids = new ArrayList<NetworkSnapshot.StackEntry>(fluidMap.values());

        int craftables = 0;
        for (NetworkSnapshot.StackEntry e : data.items) {
            if (e.craftable) craftables++;
        }
        for (NetworkSnapshot.StackEntry e : data.fluids) {
            if (e.craftable) craftables++;
        }
        s.itemEntriesCount = data.items.size();
        s.fluidEntriesCount = data.fluids.size();
        s.craftableCount = craftables;

        // 4. Crafting CPUs
        if (craftingGrid != null) {
            ImmutableSet<ICraftingCPU> cpus = craftingGrid.getCpus();
            int idx = 0;
            int busyCount = 0;
            for (ICraftingCPU cpu : cpus) {
                NetworkSnapshot.CpuSummary cs = captureCpu(cpu, idx++);
                if (cs.busy) {
                    busyCount++;
                }
                data.cpus.add(cs);
            }
            s.cpuTotal = data.cpus.size();
            s.cpuBusy = busyCount;
        }

        // 5. Mounted AE2 terminals & flow rates
        data.terminals = AeTerminalDetector.scan(grid);
        FlowRateTracker.updateAndAnnotate(s.id, data.items, data.fluids);

        return data;
    }

    private static long computeSnapshotHash(NetworkSnapshot.BridgeData data) {
        long h = 1469598103934665603L;
        if (data.summary != null) {
            h = mix(h, data.summary.active ? 1L : 0L);
            h = mix(h, data.summary.nodeCount);
            h = mix(h, data.summary.itemBytesUsed);
            h = mix(h, data.summary.fluidBytesUsed);
            h = mix(h, data.summary.cpuBusy);
            h = mix(h, data.summary.itemEntriesCount);
            h = mix(h, data.summary.fluidEntriesCount);
            h = mix(h, Math.round(data.summary.powerUsage));
        }
        for (NetworkSnapshot.StackEntry e : data.items) {
            h = mix(h, e.key.hashCode());
            h = mix(h, e.count);
            h = mix(h, e.craftable ? 1L : 0L);
            h = mix(h, Math.round(e.flowPerSec * 10.0D));
        }
        for (NetworkSnapshot.StackEntry e : data.fluids) {
            h = mix(h, e.key.hashCode());
            h = mix(h, e.count);
            h = mix(h, e.craftable ? 1L : 0L);
        }
        for (NetworkSnapshot.CpuSummary c : data.cpus) {
            h = mix(h, c.busy ? 1L : 0L);
            h = mix(h, c.suspended ? 1L : 0L);
            h = mix(h, c.remainingCount);
            h = mix(h, c.usedStorage);
        }
        if (data.terminals != null) {
            h = mix(h, data.terminals.terminals.size());
        }
        return h;
    }

    private static long mix(long h, long v) {
        h ^= v;
        return h * 1099511628211L;
    }

    @SuppressWarnings("rawtypes")
    private static void accumulateCellStats(ICellProvider provider, StorageChannel channel,
        NetworkSnapshot.BridgeSummary summary, boolean isItem) {
        List<IMEInventoryHandler> handlers = provider.getCellArray(channel);
        if (handlers == null) {
            return;
        }
        for (IMEInventoryHandler handler : handlers) {
            ICellInventory<?> cellInv = unwrapCellInventory(handler);
            if (cellInv == null) {
                continue;
            }
            long usedBytes = Math.max(0L, cellInv.getUsedBytes());
            long totalBytes = Math.max(0L, cellInv.getTotalBytes());
            long usedTypes = Math.max(0L, cellInv.getStoredItemTypes());
            long totalTypes = Math.max(0L, cellInv.getTotalItemTypes());
            if (isItem) {
                summary.itemBytesUsed += usedBytes;
                summary.itemBytesTotal += totalBytes;
                summary.itemTypesUsed += usedTypes;
                summary.itemTypesTotal += totalTypes;
            } else {
                summary.fluidBytesUsed += usedBytes;
                summary.fluidBytesTotal += totalBytes;
                summary.fluidTypesUsed += usedTypes;
                summary.fluidTypesTotal += totalTypes;
            }
        }
    }

    @SuppressWarnings("rawtypes")
    private static ICellInventory<?> unwrapCellInventory(IMEInventory<?> inv) {
        IMEInventory<?> current = inv;
        for (int depth = 0; depth < 8 && current != null; depth++) {
            if (current instanceof ICellInventoryHandler) {
                return ((ICellInventoryHandler<?>) current).getCellInv();
            }
            if (current instanceof IMEInventoryHandler) {
                IMEInventory<?> inner = ((IMEInventoryHandler<?>) current).getInternal();
                if (inner == current) {
                    break;
                }
                current = inner;
            } else {
                break;
            }
        }
        return null;
    }

    private static NetworkSnapshot.CpuSummary captureCpu(ICraftingCPU cpu, int index) {
        NetworkSnapshot.CpuSummary cs = new NetworkSnapshot.CpuSummary();
        cs.index = index;
        String rawName = cpu.getName();
        cs.name = (rawName != null && !rawName.trim().isEmpty()) ? rawName.trim() : ("CPU #" + (index + 1));
        cs.busy = cpu.isBusy();
        cs.suspended = cpu.isSuspended();
        cs.availableStorage = cpu.getAvailableStorage();
        cs.usedStorage = cpu.getUsedStorage();
        cs.coProcessors = cpu.getCoProcessors();
        cs.elapsedMs = cpu.getElapsedTime() / 1_000_000L; // AE2 stores elapsedTime in nanoseconds
        cs.startCount = cpu.getStartItemCount();
        cs.remainingCount = cpu.getRemainingItemCount();
        cs.sourcePlayer = cpu.getSourcePlayer();
        cs.canCancel = (cpu instanceof CraftingCPUCluster);

        IAEStack<?> finalOut = cpu.getFinalMultiOutput();
        if (finalOut == null) {
            finalOut = cpu.getFinalOutput();
        }
        if (finalOut != null) {
            cs.finalOutputName = safeStackDisplayName(finalOut);
            cs.finalOutputKind = finalOut.isFluid() ? "fluid" : "item";
            cs.finalOutputCount = finalOut.getStackSize();
        }

        if (cs.busy && cpu instanceof CraftingCPUCluster) {
            CraftingCPUCluster cluster = (CraftingCPUCluster) cpu;
            collectCpuTasks(cluster, CraftingItemList.ACTIVE, cs.activeTasks, 16);
            collectCpuTasks(cluster, CraftingItemList.PENDING, cs.pendingTasks, 16);
        }
        return cs;
    }

    private static void collectCpuTasks(CraftingCPUCluster cluster, CraftingItemList mode,
        List<NetworkSnapshot.CpuTaskItem> out, int maxCount) {
        try {
            IItemList<IAEStack<?>> list = AEApi.instance().storage().createAEStackList();
            cluster.getModernListOfItem(list, mode);
            int added = 0;
            for (IAEStack<?> stack : list) {
                if (stack == null || stack.getStackSize() <= 0) {
                    continue;
                }
                NetworkSnapshot.CpuTaskItem item = new NetworkSnapshot.CpuTaskItem();
                item.displayName = safeStackDisplayName(stack);
                item.kind = stack.isFluid() ? "fluid" : "item";
                item.count = stack.getStackSize();
                out.add(item);
                if (++added >= maxCount) {
                    break;
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void mergeEntry(Map<String, NetworkSnapshot.StackEntry> map, NetworkSnapshot.StackEntry entry) {
        NetworkSnapshot.StackEntry existing = map.get(entry.key);
        if (existing == null) {
            map.put(entry.key, entry);
        } else {
            existing.count += entry.count;
            existing.craftable = existing.craftable || entry.craftable;
            existing.countRequestable += entry.countRequestable;
        }
    }

    private static void mergeCraftableOnly(Map<String, NetworkSnapshot.StackEntry> map,
        NetworkSnapshot.StackEntry entry) {
        NetworkSnapshot.StackEntry existing = map.get(entry.key);
        if (existing == null) {
            map.put(entry.key, entry);
        } else {
            existing.craftable = true;
        }
    }

    public static String computeItemKey(IAEItemStack aeItem) {
        ItemStack is = aeItem.getItemStack();
        if (is == null || is.getItem() == null) {
            return null;
        }
        String regName = getRegistryName(is.getItem());
        int meta = is.getItemDamage();
        String nbtHash = "";
        if (is.hasTagCompound() && is.getTagCompound() != null && !is.getTagCompound().hasNoTags()) {
            nbtHash = "#" + shortSha256(is.getTagCompound().toString());
        }
        return "item:" + regName + "@" + meta + nbtHash;
    }

    public static String computeFluidKey(IAEFluidStack aeFluid) {
        Fluid fluid = aeFluid.getFluid();
        if (fluid == null) {
            return null;
        }
        FluidStack fs = aeFluid.getFluidStack();
        String nbtHash = "";
        if (fs != null && fs.tag != null && !fs.tag.hasNoTags()) {
            nbtHash = "#" + shortSha256(fs.tag.toString());
        }
        return "fluid:" + fluid.getName() + nbtHash;
    }

    public static String computeStackKey(IAEStack<?> stack) {
        if (stack instanceof IAEItemStack) {
            return computeItemKey((IAEItemStack) stack);
        }
        if (stack instanceof IAEFluidStack) {
            return computeFluidKey((IAEFluidStack) stack);
        }
        return null;
    }

    private static NetworkSnapshot.StackEntry toItemEntry(IAEItemStack aeItem) {
        ItemStack is = aeItem.getItemStack();
        if (is == null || is.getItem() == null) {
            return null;
        }
        String key = computeItemKey(aeItem);
        if (key == null) {
            return null;
        }
        String regName = getRegistryName(is.getItem());
        NetworkSnapshot.StackEntry entry = new NetworkSnapshot.StackEntry();
        entry.key = key;
        entry.kind = "item";
        entry.regName = regName;
        entry.meta = is.getItemDamage();
        int colon = regName.indexOf(':');
        entry.modId = colon > 0 ? regName.substring(0, colon) : "minecraft";
        entry.displayName = safeItemDisplayName(is, regName);
        entry.count = Math.max(0L, aeItem.getStackSize());
        entry.craftable = aeItem.isCraftable();
        entry.countRequestable = Math.max(0L, aeItem.getCountRequestable());
        IconCache.registerDescriptor(entry.key, "item", entry.regName, entry.meta);
        if (is.hasTagCompound() && is.getTagCompound() != null && !is.getTagCompound().hasNoTags()) {
            String raw = is.getTagCompound().toString();
            entry.nbtSummary = raw.length() > 96 ? raw.substring(0, 96) + "..." : raw;
        }
        return entry;
    }

    private static NetworkSnapshot.StackEntry toFluidEntry(IAEFluidStack aeFluid) {
        Fluid fluid = aeFluid.getFluid();
        if (fluid == null) {
            return null;
        }
        String key = computeFluidKey(aeFluid);
        if (key == null) {
            return null;
        }
        FluidStack fs = aeFluid.getFluidStack();
        NetworkSnapshot.StackEntry entry = new NetworkSnapshot.StackEntry();
        entry.key = key;
        entry.kind = "fluid";
        entry.regName = fluid.getName();
        entry.meta = 0;
        entry.modId = "fluid";
        String disp = null;
        try {
            disp = fs != null ? fs.getLocalizedName() : fluid.getLocalizedName(new FluidStack(fluid, 1000));
        } catch (Throwable ignored) {}
        if (disp == null || disp.trim().isEmpty()) {
            disp = fluid.getName();
        }
        entry.displayName = stripColorCodes(disp);
        entry.count = Math.max(0L, aeFluid.getStackSize());
        entry.craftable = aeFluid.isCraftable();
        entry.countRequestable = Math.max(0L, aeFluid.getCountRequestable());
        IconCache.registerDescriptor(entry.key, "fluid", entry.regName, 0);
        if (fs != null && fs.tag != null && !fs.tag.hasNoTags()) {
            String raw = fs.tag.toString();
            entry.nbtSummary = raw.length() > 96 ? raw.substring(0, 96) + "..." : raw;
        }
        return entry;
    }

    public static String safeStackDisplayName(IAEStack<?> stack) {
        if (stack == null) {
            return "Unknown";
        }
        if (stack instanceof IAEItemStack) {
            ItemStack is = ((IAEItemStack) stack).getItemStack();
            if (is != null && is.getItem() != null) {
                return safeItemDisplayName(is, getRegistryName(is.getItem()));
            }
        }
        if (stack instanceof IAEFluidStack) {
            FluidStack fs = ((IAEFluidStack) stack).getFluidStack();
            if (fs != null && fs.getFluid() != null) {
                try {
                    return stripColorCodes(fs.getLocalizedName());
                } catch (Throwable ignored) {
                    return fs.getFluid().getName();
                }
            }
        }
        try {
            String d = stack.getDisplayName();
            if (d != null && !d.trim().isEmpty()) {
                return stripColorCodes(d);
            }
        } catch (Throwable ignored) {}
        return "Unknown";
    }

    private static String safeItemDisplayName(ItemStack is, String fallback) {
        try {
            String name = is.getDisplayName();
            if (name != null && !name.trim().isEmpty()) {
                return stripColorCodes(name);
            }
        } catch (Throwable ignored) {}
        return fallback;
    }

    public static String getRegistryName(Item item) {
        try {
            GameRegistry.UniqueIdentifier uid = GameRegistry.findUniqueIdentifierFor(item);
            if (uid != null) {
                return uid.modId + ":" + uid.name;
            }
        } catch (Throwable ignored) {}
        Object key = Item.itemRegistry.getNameForObject(item);
        return key != null ? key.toString() : "unknown:item";
    }

    public static String stripColorCodes(String input) {
        if (input == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '\u00a7' && i + 1 < input.length()) {
                i++;
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static String shortSha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(12);
            for (int i = 0; i < 6; i++) {
                sb.append(String.format("%02x", digest[i] & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
