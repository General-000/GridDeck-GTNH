package com.general000.griddeck.ae;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.general000.griddeck.GridDeckConfig;
import com.general000.griddeck.tile.TileAeBridge;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;

import appeng.api.AEApi;
import appeng.api.config.CraftingMode;
import appeng.api.networking.IGrid;
import appeng.api.networking.crafting.ICraftingCPU;
import appeng.api.networking.crafting.ICraftingCallback;
import appeng.api.networking.crafting.ICraftingGrid;
import appeng.api.networking.crafting.ICraftingJob;
import appeng.api.networking.crafting.ICraftingLink;
import appeng.api.networking.crafting.ICraftingPatternDetails;
import appeng.api.networking.storage.IStorageGrid;
import appeng.api.storage.IMEMonitor;
import appeng.api.storage.data.IAEFluidStack;
import appeng.api.storage.data.IAEItemStack;
import appeng.api.storage.data.IAEStack;
import appeng.api.storage.data.IItemList;
import appeng.me.cache.CraftingGridCache;
import appeng.me.cluster.implementations.CraftingCPUCluster;

/**
 * Thread-safe AE2 crafting simulation, job submission, CPU cancellation, and suspension service.
 */
public final class AeCraftingService {

    private static final long SIM_TTL_MS = 120_000L;
    private static final Map<String, CachedSimulation> SIMULATIONS = new ConcurrentHashMap<String, CachedSimulation>();

    private static final class CachedSimulation {
        final String bridgeId;
        final String itemKey;
        final String displayName;
        final String kind;
        final long amount;
        final ICraftingJob job;
        final long createdAt;

        CachedSimulation(String bridgeId, String itemKey, String displayName, String kind, long amount,
            ICraftingJob job) {
            this.bridgeId = bridgeId;
            this.itemKey = itemKey;
            this.displayName = displayName;
            this.kind = kind;
            this.amount = amount;
            this.job = job;
            this.createdAt = System.currentTimeMillis();
        }
    }

    private AeCraftingService() {}

    public static void clearAll() {
        SIMULATIONS.clear();
    }

    private static void pruneExpired() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, CachedSimulation>> it = SIMULATIONS.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue().createdAt > SIM_TTL_MS) {
                it.remove();
            }
        }
    }

    public static NetworkSnapshot.CraftSimResult simulate(final String bridgeId, final String itemKey,
        final long amount) {
        return simulate(bridgeId, itemKey, amount, false, false);
    }

    public static NetworkSnapshot.CraftSimResult simulate(final String bridgeId, final String itemKey,
        final long amount, final boolean ignoreMissing, final boolean liteMode) {
        pruneExpired();
        final NetworkSnapshot.CraftSimResult res = new NetworkSnapshot.CraftSimResult();
        res.itemKey = itemKey;
        res.requestedAmount = amount;

        if (amount <= 0 || amount > 100_000_000L) {
            res.ok = false;
            res.error = "合成数量必须在 1 到 100,000,000 之间";
            return res;
        }

        // Step 1: Start AE2 crafting calculation on the server thread via ICraftingCallback.
        // Note: Avoid calling AE2's CraftingJobV2.get(timeout, TimeUnit.SECONDS) directly because
        // GTNH AE2 reverses TimeUnit.convert(timeout, MILLISECONDS) and also runs simulateFor()
        // on the calling thread instead of the server tick.
        final CompletableFuture<ICraftingJob> completedJob = new CompletableFuture<ICraftingJob>();
        final Future<ICraftingJob> aeFuture;
        final String[] targetMeta = new String[2]; // [0]=displayName, [1]=kind
        try {
            aeFuture = BridgeRegistry.callOnServerThread(new Callable<Future<ICraftingJob>>() {

                @Override
                public Future<ICraftingJob> call() throws Exception {
                    TileAeBridge bridge = BridgeRegistry.getBridge(bridgeId);
                    if (bridge == null || !bridge.isBridgeActive()) {
                        throw new IllegalStateException("AE 网络中枢离线或未连接网络");
                    }
                    IGrid grid = bridge.getActiveGrid();
                    if (grid == null) {
                        throw new IllegalStateException("找不到活跃的 AE2 网格");
                    }
                    ICraftingGrid craftingGrid = grid.getCache(ICraftingGrid.class);
                    IStorageGrid storageGrid = grid.getCache(IStorageGrid.class);
                    if (craftingGrid == null) {
                        throw new IllegalStateException("AE2 合成网格不可用");
                    }
                    IAEStack<?> target = resolveCraftableTarget(craftingGrid, storageGrid, itemKey);
                    if (target == null) {
                        throw new IllegalArgumentException("未找到该物品/流体的合成样板");
                    }
                    IAEStack<?> request = target.copy();
                    request.setStackSize(amount);
                    targetMeta[0] = BridgeRegistry.safeStackDisplayName(request);
                    targetMeta[1] = request.isFluid() ? "fluid" : "item";
                    ICraftingCallback cb = new ICraftingCallback() {

                        @Override
                        public void calculationComplete(ICraftingJob job) {
                            completedJob.complete(job);
                        }
                    };
                    Future<ICraftingJob> f;
                    if (craftingGrid instanceof CraftingGridCache) {
                        CraftingMode mode = ignoreMissing ? CraftingMode.IGNORE_MISSING : CraftingMode.STANDARD;
                        f = ((CraftingGridCache) craftingGrid).beginCraftingJob(
                            bridge.getWorldObj(),
                            grid,
                            bridge.getActionSource(),
                            request,
                            mode,
                            liteMode,
                            cb);
                    } else {
                        f = craftingGrid.beginCraftingJob(
                            bridge.getWorldObj(),
                            grid,
                            bridge.getActionSource(),
                            request,
                            cb);
                    }
                    if (f != null && f.isDone()) {
                        try {
                            completedJob.complete(f.get());
                        } catch (Throwable t) {
                            completedJob.completeExceptionally(t);
                        }
                    }
                    return f;
                }
            }, 5);
        } catch (TimeoutException e) {
            res.ok = false;
            res.error = "服务端主线程未响应（单人模式请先按 F3+P 关闭切窗暂停，且不要停留在 ESC 暂停菜单）";
            return res;
        } catch (Exception e) {
            res.ok = false;
            res.error = rootMessage(e);
            return res;
        }

        // Step 2: Wait on our CompletableFuture until AE2's TickHandler invokes calculationComplete
        final ICraftingJob job;
        try {
            int timeout = Math.max(3, GridDeckConfig.craftSimulationTimeoutSec);
            job = completedJob.get(timeout, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            if (aeFuture != null) {
                aeFuture.cancel(true);
            }
            res.ok = false;
            res.error = "AE2 合成计算超时（单人模式切窗若触发游戏暂停会停止计算，请在游戏内按 F3+P 关闭切窗暂停）";
            return res;
        } catch (Exception e) {
            if (aeFuture != null) {
                aeFuture.cancel(true);
            }
            res.ok = false;
            res.error = "AE2 合成计算失败: " + rootMessage(e);
            return res;
        }

        if (job == null) {
            res.ok = false;
            res.error = "AE2 未返回合成计划";
            return res;
        }

        // Step 3: Populate plan & eligible CPUs on the server thread
        try {
            return BridgeRegistry.callOnServerThread(new Callable<NetworkSnapshot.CraftSimResult>() {

                @Override
                public NetworkSnapshot.CraftSimResult call() {
                    TileAeBridge bridge = BridgeRegistry.getBridge(bridgeId);
                    IGrid grid = bridge != null ? bridge.getActiveGrid() : null;
                    IStorageGrid storageGrid = grid != null ? grid.getCache(IStorageGrid.class) : null;
                    ICraftingGrid craftingGrid = grid != null ? grid.getCache(ICraftingGrid.class) : null;

                    res.ok = true;
                    res.displayName = targetMeta[0];
                    res.kind = targetMeta[1];
                    res.byteTotal = job.getByteTotal();
                    res.simulationMissing = job.isSimulation();
                    String errMsg = job.getErrorMessage();
                    if (errMsg != null && !errMsg.trim().isEmpty()) {
                        res.error = errMsg;
                    }

                    IItemList<IAEStack<?>> planList = AEApi.instance().storage().createAEStackList();
                    job.populatePlan(planList);

                    IItemList<IAEItemStack> itemStorage = (storageGrid != null && storageGrid.getItemInventory() != null)
                        ? storageGrid.getItemInventory().getStorageList()
                        : null;
                    IItemList<IAEFluidStack> fluidStorage = (storageGrid != null
                        && storageGrid.getFluidInventory() != null)
                            ? storageGrid.getFluidInventory().getStorageList()
                            : null;

                    for (IAEStack<?> stack : planList) {
                        if (stack == null) {
                            continue;
                        }
                        NetworkSnapshot.PlanLine line = new NetworkSnapshot.PlanLine();
                        line.displayName = BridgeRegistry.safeStackDisplayName(stack);
                        line.kind = stack.isFluid() ? "fluid" : "item";
                        if (stack instanceof IAEItemStack && ((IAEItemStack) stack).getItem() != null) {
                            line.regName = BridgeRegistry.getRegistryName(((IAEItemStack) stack).getItem());
                        } else if (stack instanceof IAEFluidStack && ((IAEFluidStack) stack).getFluid() != null) {
                            line.regName = ((IAEFluidStack) stack).getFluid().getName();
                        } else {
                            line.regName = "";
                        }

                        long neededFromStorage = Math.max(0L, stack.getStackSize());
                        long toCraft = Math.max(0L, stack.getCountRequestable());
                        long available = findAvailable(stack, itemStorage, fluidStorage);
                        long storedUsed = Math.min(neededFromStorage, available);
                        long missing = Math.max(0L, neededFromStorage - available);

                        line.stored = storedUsed;
                        line.toCraft = toCraft;
                        line.missing = missing;

                        res.plan.add(line);
                        if (missing > 0) {
                            res.missing.add(line);
                        }
                    }

                    if (craftingGrid != null) {
                        int idx = 0;
                        for (ICraftingCPU cpu : craftingGrid.getCpus()) {
                            NetworkSnapshot.EligibleCpu ec = new NetworkSnapshot.EligibleCpu();
                            ec.index = idx++;
                            String rawName = cpu.getName();
                            ec.name = (rawName != null && !rawName.trim().isEmpty()) ? rawName.trim()
                                : ("CPU #" + ec.index);
                            ec.availableStorage = cpu.getAvailableStorage();
                            ec.coProcessors = cpu.getCoProcessors();
                            ec.busy = cpu.isBusy();
                            ec.fits = !ec.busy && ec.availableStorage >= res.byteTotal && job.supportsCPUCluster(cpu);
                            res.cpus.add(ec);
                        }
                    }

                    if (!res.simulationMissing || ignoreMissing) {
                        String simId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                        SIMULATIONS.put(
                            simId,
                            new CachedSimulation(bridgeId, itemKey, res.displayName, res.kind, amount, job));
                        res.simId = simId;
                    }
                    return res;
                }
            }, 5);
        } catch (Exception e) {
            res.ok = false;
            res.error = "读取合成计划失败: " + rootMessage(e);
            return res;
        }
    }

    public static String submit(final String bridgeId, final String simId, final Integer cpuIndex,
        final String playerName) throws Exception {
        pruneExpired();
        final CachedSimulation cached = simId != null ? SIMULATIONS.remove(simId) : null;
        if (cached == null || !bridgeId.equals(cached.bridgeId)) {
            throw new IllegalStateException("合成模拟已过期，请重新计算");
        }
        return BridgeRegistry.callOnServerThread(new Callable<String>() {

            @Override
            public String call() throws Exception {
                TileAeBridge bridge = BridgeRegistry.getBridge(bridgeId);
                if (bridge == null || !bridge.isBridgeActive()) {
                    throw new IllegalStateException("AE 网络中枢离线或未连接网络");
                }
                IGrid grid = bridge.getActiveGrid();
                ICraftingGrid craftingGrid = grid != null ? grid.getCache(ICraftingGrid.class) : null;
                if (craftingGrid == null) {
                    throw new IllegalStateException("AE2 合成网格不可用");
                }

                ICraftingCPU selectedCpu = null;
                String cpuName = "自动";
                if (cpuIndex != null && cpuIndex.intValue() >= 0) {
                    List<ICraftingCPU> cpus = new ArrayList<ICraftingCPU>(craftingGrid.getCpus());
                    if (cpuIndex.intValue() >= cpus.size()) {
                        throw new IllegalArgumentException("所选 CPU 编号不存在");
                    }
                    selectedCpu = cpus.get(cpuIndex.intValue());
                    if (selectedCpu.isBusy()) {
                        throw new IllegalStateException("所选 CPU 正在忙碌中，请选择其他空闲 CPU");
                    }
                    if (selectedCpu.getAvailableStorage() < cached.job.getByteTotal()) {
                        throw new IllegalStateException("所选 CPU 内存不足");
                    }
                    String rawName = selectedCpu.getName();
                    cpuName = (rawName != null && !rawName.trim().isEmpty()) ? rawName.trim()
                        : ("CPU #" + (cpuIndex.intValue() + 1));
                }

                ICraftingLink link = craftingGrid
                    .submitJob(cached.job, null, selectedCpu, false, bridge.getActionSource());
                if (link == null) {
                    throw new IllegalStateException("下单失败：没有可用的空闲 CPU，或库存材料已发生变化");
                }
                String craftId = link.getCraftingID() != null ? link.getCraftingID() : "submitted";
                OrderHistoryStore.record(
                    bridgeId,
                    cached.itemKey,
                    cached.displayName,
                    cached.kind,
                    cached.amount,
                    playerName,
                    cpuName,
                    craftId);
                BridgeRegistry.refreshBridgeNow(bridge);
                return craftId;
            }
        }, 5);
    }

    public static void cancelCpu(final String bridgeId, final int cpuIndex) throws Exception {
        BridgeRegistry.callOnServerThread(new Callable<Void>() {

            @Override
            public Void call() throws Exception {
                TileAeBridge bridge = BridgeRegistry.getBridge(bridgeId);
                if (bridge == null || !bridge.isBridgeActive()) {
                    throw new IllegalStateException("AE 网络中枢离线");
                }
                IGrid grid = bridge.getActiveGrid();
                ICraftingGrid craftingGrid = grid != null ? grid.getCache(ICraftingGrid.class) : null;
                if (craftingGrid == null) {
                    throw new IllegalStateException("AE2 合成网格不可用");
                }
                List<ICraftingCPU> cpus = new ArrayList<ICraftingCPU>(craftingGrid.getCpus());
                if (cpuIndex < 0 || cpuIndex >= cpus.size()) {
                    throw new IllegalArgumentException("CPU 编号无效");
                }
                ICraftingCPU cpu = cpus.get(cpuIndex);
                if (!(cpu instanceof CraftingCPUCluster)) {
                    throw new IllegalStateException("该 CPU 不支持远程取消");
                }
                ((CraftingCPUCluster) cpu).cancel();
                BridgeRegistry.refreshBridgeNow(bridge);
                return null;
            }
        }, 5);
    }

    public static boolean toggleSuspendCpu(final String bridgeId, final int cpuIndex) throws Exception {
        return BridgeRegistry.callOnServerThread(new Callable<Boolean>() {

            @Override
            public Boolean call() throws Exception {
                TileAeBridge bridge = BridgeRegistry.getBridge(bridgeId);
                if (bridge == null || !bridge.isBridgeActive()) {
                    throw new IllegalStateException("AE 网络中枢离线");
                }
                IGrid grid = bridge.getActiveGrid();
                ICraftingGrid craftingGrid = grid != null ? grid.getCache(ICraftingGrid.class) : null;
                if (craftingGrid == null) {
                    throw new IllegalStateException("AE2 合成网格不可用");
                }
                List<ICraftingCPU> cpus = new ArrayList<ICraftingCPU>(craftingGrid.getCpus());
                if (cpuIndex < 0 || cpuIndex >= cpus.size()) {
                    throw new IllegalArgumentException("CPU 编号无效");
                }
                ICraftingCPU cpu = cpus.get(cpuIndex);
                if (!(cpu instanceof CraftingCPUCluster)) {
                    throw new IllegalStateException("该 CPU 不支持暂停/继续");
                }
                CraftingCPUCluster cluster = (CraftingCPUCluster) cpu;
                boolean next = !cluster.isSuspended();
                cluster.setSuspended(next);
                BridgeRegistry.refreshBridgeNow(bridge);
                return Boolean.valueOf(next);
            }
        }, 5).booleanValue();
    }

    private static IAEStack<?> resolveCraftableTarget(ICraftingGrid craftingGrid, IStorageGrid storageGrid,
        String itemKey) {
        if (itemKey == null || itemKey.isEmpty()) {
            return null;
        }
        // First search multi-patterns directly (covers both items & fluids even at 0 stock)
        ImmutableMap<IAEStack<?>, ImmutableList<ICraftingPatternDetails>> patterns = craftingGrid
            .getCraftingMultiPatterns();
        if (patterns != null) {
            for (IAEStack<?> out : patterns.keySet()) {
                if (out == null) {
                    continue;
                }
                String k = BridgeRegistry.computeStackKey(out);
                if (itemKey.equals(k)) {
                    return out;
                }
            }
        }
        // Fallback: search storage lists for craftable entries
        if (storageGrid != null) {
            if (itemKey.startsWith("item:")) {
                IMEMonitor<IAEItemStack> mon = storageGrid.getItemInventory();
                if (mon != null) {
                    for (IAEItemStack st : mon.getStorageList()) {
                        if (st != null && st.isCraftable() && itemKey.equals(BridgeRegistry.computeItemKey(st))) {
                            return st;
                        }
                    }
                }
            } else if (itemKey.startsWith("fluid:")) {
                IMEMonitor<IAEFluidStack> mon = storageGrid.getFluidInventory();
                if (mon != null) {
                    for (IAEFluidStack st : mon.getStorageList()) {
                        if (st != null && st.isCraftable() && itemKey.equals(BridgeRegistry.computeFluidKey(st))) {
                            return st;
                        }
                    }
                }
            }
        }
        return null;
    }

    private static long findAvailable(IAEStack<?> stack, IItemList<IAEItemStack> items,
        IItemList<IAEFluidStack> fluids) {
        if (stack instanceof IAEItemStack && items != null) {
            IAEItemStack found = items.findPrecise((IAEItemStack) stack);
            return found != null ? Math.max(0L, found.getStackSize()) : 0L;
        }
        if (stack instanceof IAEFluidStack && fluids != null) {
            IAEFluidStack found = fluids.findPrecise((IAEFluidStack) stack);
            return found != null ? Math.max(0L, found.getStackSize()) : 0L;
        }
        return 0L;
    }

    private static String rootMessage(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur.getMessage() != null ? cur.getMessage() : cur.getClass().getSimpleName();
    }
}
