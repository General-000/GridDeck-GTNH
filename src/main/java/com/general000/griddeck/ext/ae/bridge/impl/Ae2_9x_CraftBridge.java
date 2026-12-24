package com.general000.griddeck.ext.ae.bridge.impl;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

import net.minecraft.block.Block;
import net.minecraft.inventory.IInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.StatCollector;
import net.minecraft.world.World;
import net.minecraftforge.common.util.ForgeDirection;
import net.minecraftforge.fluids.FluidStack;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.core.util.ExtReflectUtil;
import com.general000.griddeck.ext.ae.bridge.AeCraftBridge;
import com.general000.griddeck.ext.ae.bridge.block.AeNetworkAnchor;
import com.general000.griddeck.ext.ae.bridge.block.BridgeAnchorRegistry;
import com.general000.griddeck.ext.ae.bridge.block.TileAeBridge;
import com.general000.griddeck.ext.ae.model.AeCpuInfo;
import com.general000.griddeck.ext.ae.model.AeCraftPlanItem;
import com.general000.griddeck.ext.ae.model.AeCraftSimResult;
import com.general000.griddeck.ext.ae.model.AeInterfaceGroup;
import com.general000.griddeck.ext.ae.model.AePatternInfo;
import com.general000.griddeck.ext.ae.service.AeCraftTreeBuilder;
import com.general000.griddeck.ext.ae.service.AeGuard;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;

import appeng.api.AEApi;
import appeng.api.config.CraftingMode;
import appeng.api.implementations.ICraftingPatternItem;
import appeng.api.networking.IGrid;
import appeng.api.networking.IGridHost;
import appeng.api.networking.IGridNode;
import appeng.api.networking.crafting.ICraftingCPU;
import appeng.api.networking.crafting.ICraftingCallback;
import appeng.api.networking.crafting.ICraftingGrid;
import appeng.api.networking.crafting.ICraftingJob;
import appeng.api.networking.crafting.ICraftingLink;
import appeng.api.networking.crafting.ICraftingPatternDetails;
import appeng.api.networking.storage.IStorageGrid;
import appeng.api.storage.IMEMonitor;
import appeng.api.storage.data.AEStackTypeRegistry;
import appeng.api.storage.data.IAEFluidStack;
import appeng.api.storage.data.IAEItemStack;
import appeng.api.storage.data.IAEStack;
import appeng.api.storage.data.IAEStackType;
import appeng.api.storage.data.IItemList;
import appeng.api.util.DimensionalCoord;
import appeng.api.util.IInterfaceViewable;
import appeng.me.cache.CraftingGridCache;
import appeng.me.cluster.implementations.CraftingCPUCluster;

/**
 * GTNH 2.9.x / 2.10 forward-compatible crafting, CPU control, ME interface pattern, and craft-tree bridge.
 * Strictly caged inside {@code ext/ae/bridge/} using exclusively non-deprecated modern {@code IAEStack} APIs.
 */
public final class Ae2_9x_CraftBridge implements AeCraftBridge {

    private final boolean hasIgnoreMissingAndLiteMode;
    private final boolean hasCpuControl;
    private final boolean hasInterfaces;

    public Ae2_9x_CraftBridge(boolean hasIgnoreMissingAndLiteMode, boolean hasCpuControl, boolean hasInterfaces) {
        this.hasIgnoreMissingAndLiteMode = hasIgnoreMissingAndLiteMode;
        this.hasCpuControl = hasCpuControl;
        this.hasInterfaces = hasInterfaces;
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public Set<String> probedCapabilities() {
        Set<String> caps = new LinkedHashSet<String>();
        caps.add("ext.ae.craft.simulate");
        if (hasIgnoreMissingAndLiteMode) {
            caps.add("ext.ae.craft.ignore_missing");
        }
        caps.add("ext.ae.cpu.read");
        caps.add("ext.ae.cpu.analytics");
        if (hasCpuControl) {
            caps.add("ext.ae.cpu.control");
        }
        if (hasInterfaces) {
            caps.add("ext.ae.interfaces.read");
        }
        caps.add("ext.ae.craft.tree");
        caps.add("ext.ae.orders.history");
        return caps;
    }

    @Override
    public String findFirstBridgeWithPatternOnMainThread(String key) {
        List<String> matches = findBridgesWithPatternOnMainThread(key);
        return matches.isEmpty() ? null : matches.get(0);
    }

    @Override
    public List<String> findBridgesWithPatternOnMainThread(String key) {
        if (key == null || key.trim().isEmpty()) {
            return Collections.emptyList();
        }
        String trimmed = key.trim();
        List<String> out = new ArrayList<String>();
        for (AeNetworkAnchor te : BridgeAnchorRegistry.listAll()) {
            if (!te.isBridgeActive()) continue;
            IGrid grid = te.getActiveGrid();
            if (grid == null) continue;
            ICraftingGrid cg = grid.getCache(ICraftingGrid.class);
            IStorageGrid sg = grid.getCache(IStorageGrid.class);
            if (cg != null && resolveCraftableTarget(cg, sg, trimmed) != null) {
                out.add(te.getBridgeId());
            }
        }
        return out;
    }

    @Override
    public StartedSimulation beginSimulationOnMainThread(String bridgeId, String key, long amount,
        boolean ignoreMissing, boolean liteMode, AssetRegistry assets) {
        AeNetworkAnchor te = requireActiveBridge(bridgeId);
        IGrid grid = te.getActiveGrid();
        ICraftingGrid craftingGrid = grid.getCache(ICraftingGrid.class);
        IStorageGrid storageGrid = grid.getCache(IStorageGrid.class);
        if (craftingGrid == null) {
            throw new IllegalStateException("AE2 合成网格不可用");
        }
        IAEStack<?> target = resolveCraftableTarget(craftingGrid, storageGrid, key);
        if (target == null) {
            throw new IllegalArgumentException("未找到该物品/流体的合成样板: " + key);
        }

        IAEStack<?> request = target.copy();
        request.setStackSize(amount);

        StackMetaResolved meta = describeStack(request, assets);
        final CompletableFuture<Object> completed = new CompletableFuture<Object>();
        ICraftingCallback callback = new ICraftingCallback() {
            @Override
            public void calculationComplete(ICraftingJob job) {
                completed.complete(job);
            }
        };

        Future<ICraftingJob> aeFuture;
        if (hasIgnoreMissingAndLiteMode && craftingGrid instanceof CraftingGridCache) {
            CraftingMode mode = ignoreMissing ? CraftingMode.IGNORE_MISSING : CraftingMode.STANDARD;
            aeFuture = ((CraftingGridCache) craftingGrid).beginCraftingJob(
                te.getAnchorWorld(),
                grid,
                te.getActionSource(),
                request,
                mode,
                liteMode,
                callback);
        } else {
            aeFuture = craftingGrid.beginCraftingJob(
                te.getAnchorWorld(),
                grid,
                te.getActionSource(),
                request,
                callback);
        }

        if (aeFuture != null && aeFuture.isDone()) {
            try {
                completed.complete(aeFuture.get());
            } catch (Throwable t) {
                AeGuard.rethrowIfFatal(t);
                completed.completeExceptionally(t);
            }
        }
        return new StartedSimulation(completed, aeFuture, meta.displayName, meta.enName, meta.iconKey, meta.stackType, meta.unit);
    }

    @Override
    public AeCraftSimResult inspectSimulationOnMainThread(String bridgeId, String targetKey, long amount,
        boolean ignoreMissing, boolean liteMode, StartedSimulation started, Object jobHandle, AssetRegistry assets) {
        AeCraftSimResult res = new AeCraftSimResult();
        res.bridgeId = bridgeId;
        res.targetKey = targetKey;
        res.amount = amount;
        res.ignoreMissing = ignoreMissing;
        res.liteMode = liteMode;
        if (started != null) {
            res.displayName = started.displayName;
            res.enName = started.enName;
            res.iconKey = started.iconKey;
            res.stackType = started.stackType;
            res.unit = started.unit;
        }

        if (!(jobHandle instanceof ICraftingJob)) {
            res.error = "AE2 未返回有效的合成计划";
            res.canSubmit = false;
            return res;
        }
        ICraftingJob<?> job = (ICraftingJob<?>) jobHandle;
        AeNetworkAnchor te = BridgeAnchorRegistry.get(bridgeId);
        IGrid grid = (te != null && te.isBridgeActive()) ? te.getActiveGrid() : null;
        IStorageGrid storageGrid = grid != null ? grid.getCache(IStorageGrid.class) : null;
        ICraftingGrid craftingGrid = grid != null ? grid.getCache(ICraftingGrid.class) : null;

        res.byteTotal = job.getByteTotal();
        res.simulation = job.isSimulation();
        String errMsg = null;
        try {
            errMsg = job.getErrorMessage();
        } catch (Throwable t) {
            AeGuard.warnOnce("craft.jobErrMsg", "ICraftingJob.getErrorMessage failed", t);
        }
        if (errMsg != null && !errMsg.trim().isEmpty()) {
            res.error = errMsg.trim();
        }

        IItemList<IAEStack<?>> planList = AEApi.instance().storage().createAEStackList();
        job.populatePlan(planList);

        for (IAEStack<?> stack : planList) {
            if (stack == null) continue;
            StackMetaResolved m = describeStack(stack, assets);
            AeCraftPlanItem line = new AeCraftPlanItem();
            line.key = m.key;
            line.displayName = m.displayName;
            line.enName = m.enName;
            line.iconKey = m.iconKey;
            line.stackType = m.stackType;
            line.unit = m.unit;

            long neededFromStorage = Math.max(0L, stack.getStackSize());
            long toCraft = Math.max(0L, stack.getCountRequestable());
            long available = findAvailableInStorage(storageGrid, stack);
            line.stored = Math.min(neededFromStorage, available);
            line.toCraft = toCraft;
            line.missing = Math.max(0L, neededFromStorage - available);
            res.plan.add(line);
        }

        // Sort plan: missing first, then toCraft, then stored
        Collections.sort(res.plan, new Comparator<AeCraftPlanItem>() {
            @Override
            public int compare(AeCraftPlanItem a, AeCraftPlanItem b) {
                int c = Long.compare(b.missing, a.missing);
                if (c != 0) return c;
                c = Long.compare(b.toCraft, a.toCraft);
                if (c != 0) return c;
                return Long.compare(b.stored, a.stored);
            }
        });

        boolean hasCompatibleCpu = false;
        if (craftingGrid != null) {
            List<ICraftingCPU> ordered = getOrderedCpus(craftingGrid);
            for (int i = 0; i < ordered.size(); i++) {
                ICraftingCPU cpu = ordered.get(i);
                AeCpuInfo dto = convertCpu(i, cpu, assets);
                boolean supports = checkCpuSupportsJob(job, cpu);
                dto.fits = !dto.busy && dto.storageBytes >= res.byteTotal && supports;
                if (dto.fits) {
                    hasCompatibleCpu = true;
                }
                res.compatibleCpus.add(dto);
            }
        }

        boolean allowMissing = !res.simulation || (ignoreMissing && hasIgnoreMissingAndLiteMode);
        res.canSubmit = allowMissing && hasCompatibleCpu && (res.error == null || res.error.isEmpty());
        return res;
    }

    @Override
    public SubmitOutcome submitJobOnMainThread(String bridgeId, Object jobHandle, int cpuIndex, String playerName) {
        if (!(jobHandle instanceof ICraftingJob)) {
            return new SubmitOutcome(false, "", "合成计划已失效，请重新计算");
        }
        AeNetworkAnchor te = requireActiveBridge(bridgeId);
        IGrid grid = te.getActiveGrid();
        ICraftingGrid craftingGrid = grid.getCache(ICraftingGrid.class);
        if (craftingGrid == null) {
            return new SubmitOutcome(false, "", "AE2 合成网格不可用");
        }
        ICraftingJob<?> job = (ICraftingJob<?>) jobHandle;
        List<ICraftingCPU> ordered = getOrderedCpus(craftingGrid);
        ICraftingCPU chosen = null;
        String chosenName = "";

        if (cpuIndex >= 0) {
            if (cpuIndex >= ordered.size()) {
                return new SubmitOutcome(false, "", "指定的合成 CPU 编号无效");
            }
            ICraftingCPU c = ordered.get(cpuIndex);
            if (c.isBusy()) {
                return new SubmitOutcome(false, friendlyCpuName(c, cpuIndex), "指定 CPU 正在忙碌中");
            }
            if (c.getAvailableStorage() < job.getByteTotal()) {
                return new SubmitOutcome(false, friendlyCpuName(c, cpuIndex), "指定 CPU 存储字节不足");
            }
            if (!checkCpuSupportsJob(job, c)) {
                return new SubmitOutcome(false, friendlyCpuName(c, cpuIndex), "指定 CPU 不支持该合成任务（可能类型/协处理器不兼容）");
            }
            chosen = c;
            chosenName = friendlyCpuName(c, cpuIndex);
        } else {
            long bestBytes = Long.MAX_VALUE;
            for (int i = 0; i < ordered.size(); i++) {
                ICraftingCPU c = ordered.get(i);
                if (c.isBusy()) continue;
                if (c.getAvailableStorage() < job.getByteTotal()) continue;
                if (!checkCpuSupportsJob(job, c)) continue;
                if (c.getAvailableStorage() < bestBytes) {
                    bestBytes = c.getAvailableStorage();
                    chosen = c;
                    chosenName = friendlyCpuName(c, i);
                }
            }
            if (chosen == null) {
                return new SubmitOutcome(false, "", "当前没有空闲且容量足够的合成 CPU");
            }
        }

        ICraftingLink link = craftingGrid.submitJob(job, null, chosen, false, te.getActionSource());
        if (link == null) {
            return new SubmitOutcome(false, chosenName, "AE2 拒绝了该合成任务（可能库存变化或 CPU 被占用）");
        }
        return new SubmitOutcome(true, chosenName, "已提交至 " + chosenName);
    }

    private static boolean checkCpuSupportsJob(ICraftingJob<?> job, ICraftingCPU cpu) {
        try {
            return job.supportsCPUCluster(cpu);
        } catch (Throwable t) {
            AeGuard.warnOnce("craft.supportsCpu", "ICraftingJob.supportsCPUCluster failed", t);
            return true;
        }
    }

    @Override
    public List<AeCpuInfo> listCpusOnMainThread(String bridgeId, AssetRegistry assets) {
        AeNetworkAnchor te = BridgeAnchorRegistry.get(bridgeId);
        if (te == null || !te.isBridgeActive()) {
            return Collections.emptyList();
        }
        IGrid grid = te.getActiveGrid();
        ICraftingGrid craftingGrid = grid != null ? grid.getCache(ICraftingGrid.class) : null;
        if (craftingGrid == null) {
            return Collections.emptyList();
        }
        List<ICraftingCPU> ordered = getOrderedCpus(craftingGrid);
        List<AeCpuInfo> out = new ArrayList<AeCpuInfo>(ordered.size());
        for (int i = 0; i < ordered.size(); i++) {
            out.add(convertCpu(i, ordered.get(i), assets));
        }
        return out;
    }

    @Override
    public boolean cancelCpuOnMainThread(String bridgeId, int cpuIndex) {
        if (!hasCpuControl) return false;
        ICraftingCPU cpu = resolveCpuByIndex(bridgeId, cpuIndex);
        if (!(cpu instanceof CraftingCPUCluster)) {
            return false;
        }
        CraftingCPUCluster cluster = (CraftingCPUCluster) cpu;
        if (!cluster.isBusy()) {
            return false;
        }
        cluster.cancel();
        return true;
    }

    @Override
    public boolean toggleSuspendCpuOnMainThread(String bridgeId, int cpuIndex) {
        if (!hasCpuControl) return false;
        ICraftingCPU cpu = resolveCpuByIndex(bridgeId, cpuIndex);
        if (!(cpu instanceof CraftingCPUCluster)) {
            return false;
        }
        CraftingCPUCluster cluster = (CraftingCPUCluster) cpu;
        boolean next = !cluster.isSuspended();
        cluster.setSuspended(next);
        return next;
    }

    @Override
    public List<AeInterfaceGroup> listInterfacesOnMainThread(String bridgeId, AssetRegistry assets) {
        if (!hasInterfaces) {
            return Collections.emptyList();
        }
        AeNetworkAnchor te = BridgeAnchorRegistry.get(bridgeId);
        if (te == null || !te.isBridgeActive()) {
            return Collections.emptyList();
        }
        IGrid grid = te.getActiveGrid();
        if (grid == null) {
            return Collections.emptyList();
        }

        List<AeInterfaceGroup> groups = new ArrayList<AeInterfaceGroup>();
        Set<Object> seenHosts = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());

        for (IGridNode node : grid.getNodes()) {
            if (node == null) continue;
            IGridHost host = node.getMachine();
            if (!(host instanceof IInterfaceViewable) || !seenHosts.add(host)) continue;
            IInterfaceViewable iv = (IInterfaceViewable) host;
            try {
                if (!iv.shouldDisplay()) continue;
            } catch (Throwable t) {
                AeGuard.warnOnce("craft.ivShouldDisplay", "IInterfaceViewable.shouldDisplay failed", t);
            }

            IInventory inv = iv.getPatterns();
            if (inv == null) continue;

            DimensionalCoord loc = iv.getLocation();
            World world = (loc != null && loc.getWorld() != null) ? loc.getWorld() : te.getAnchorWorld();

            AeInterfaceGroup g = new AeInterfaceGroup();
            g.rawName = AeStackKeyUtil.safeString(iv.getName());
            g.name = resolveInterfaceGroupName(iv, loc, world, assets);
            if (loc != null) {
                g.dim = loc.getWorld() != null ? loc.getWorld().provider.dimensionId : 0;
                g.x = loc.x;
                g.y = loc.y;
                g.z = loc.z;
            }
            g.side = AeStackKeyUtil.extractPartSide(host);
            g.interfaceId = g.dim + ":" + g.x + ":" + g.y + ":" + g.z + ":" + g.side;
            g.rows = iv.rows();
            g.rowSize = iv.rowSize();
            try {
                g.priority = iv.getPriority();
            } catch (Throwable t) {
                AeGuard.warnOnce("craft.ivPriority", "IInterfaceViewable.getPriority failed", t);
            }

            int size = inv.getSizeInventory();
            int freeSlots = 0;
            for (int slot = 0; slot < size; slot++) {
                ItemStack is = inv.getStackInSlot(slot);
                if (is == null) {
                    freeSlots++;
                    continue;
                }
                if (!(is.getItem() instanceof ICraftingPatternItem)) continue;
                ICraftingPatternDetails details = null;
                try {
                    details = ((ICraftingPatternItem) is.getItem()).getPatternForItem(is, world);
                } catch (Throwable t) {
                    AeGuard.warnOnce("craft.patternDetails", "ICraftingPatternItem.getPatternForItem failed", t);
                }
                if (details == null) continue;

                AePatternInfo pi = new AePatternInfo();
                pi.slot = slot;
                pi.craftable = details.isCraftable();

                IAEStack<?>[] outputs = details.getCondensedAEOutputs();
                if (outputs != null) {
                    for (IAEStack<?> o : outputs) {
                        if (o == null) continue;
                        pi.outputs.add(toPatternStackRef(o, assets));
                    }
                }
                IAEStack<?>[] inputs = details.getCondensedAEInputs();
                if (inputs != null) {
                    for (IAEStack<?> in : inputs) {
                        if (in == null) continue;
                        pi.inputs.add(toPatternStackRef(in, assets));
                    }
                }
                if (!pi.outputs.isEmpty()) {
                    g.patterns.add(pi);
                }
            }
            g.freeSlots = freeSlots;
            if (!g.patterns.isEmpty() || g.freeSlots > 0) {
                groups.add(g);
            }
        }

        Collections.sort(groups, new Comparator<AeInterfaceGroup>() {
            @Override
            public int compare(AeInterfaceGroup a, AeInterfaceGroup b) {
                int c = a.name.compareToIgnoreCase(b.name);
                if (c != 0) return c;
                c = Integer.compare(a.x, b.x);
                if (c != 0) return c;
                return Integer.compare(a.z, b.z);
            }
        });
        return groups;
    }

    @Override
    public CraftTreeResult buildCraftTreeOnMainThread(String bridgeId, String key, long amount, int maxDepth,
        final AssetRegistry assets) {
        AeNetworkAnchor te = requireActiveBridge(bridgeId);
        IGrid grid = te.getActiveGrid();
        final ICraftingGrid craftingGrid = grid.getCache(ICraftingGrid.class);
        final IStorageGrid storageGrid = grid.getCache(IStorageGrid.class);
        if (craftingGrid == null) {
            throw new IllegalStateException("AE2 合成网格不可用");
        }

        // Index all modern patterns by normalized key once for fast O(1) lookup during recursion
        final Map<String, AeCraftTreeBuilder.StackMeta> metaByKey = new HashMap<String, AeCraftTreeBuilder.StackMeta>();
        final Map<String, IAEStack<?>> stackByKey = new HashMap<String, IAEStack<?>>();
        final Map<String, ICraftingPatternDetails> bestPatternByKey = new HashMap<String, ICraftingPatternDetails>();

        ImmutableMap<IAEStack<?>, ImmutableList<ICraftingPatternDetails>> patternsMap = craftingGrid.getCraftingMultiPatterns();
        if (patternsMap != null) {
            for (Map.Entry<IAEStack<?>, ImmutableList<ICraftingPatternDetails>> entry : patternsMap.entrySet()) {
                IAEStack<?> outStack = entry.getKey();
                ImmutableList<ICraftingPatternDetails> pList = entry.getValue();
                if (outStack == null || pList == null || pList.isEmpty()) continue;
                StackMetaResolved m = describeStack(outStack, assets);
                metaByKey.put(m.key, m.toTreeMeta());
                stackByKey.put(m.key, outStack);
                if (!bestPatternByKey.containsKey(m.key)) {
                    bestPatternByKey.put(m.key, pList.get(0));
                }
            }
        }

        // Resolve root key cleanly (allow matching with/without NBT hash)
        String resolvedRootKey = key;
        if (!metaByKey.containsKey(resolvedRootKey)) {
            IAEStack<?> matched = resolveCraftableTarget(craftingGrid, storageGrid, key);
            if (matched != null) {
                StackMetaResolved m = describeStack(matched, assets);
                resolvedRootKey = m.key;
                metaByKey.put(m.key, m.toTreeMeta());
                stackByKey.put(m.key, matched);
            }
        }

        AeCraftTreeBuilder.DataSource ds = new AeCraftTreeBuilder.DataSource() {
            @Override
            public AeCraftTreeBuilder.StackMeta resolveMeta(String k) {
                return metaByKey.get(k);
            }

            @Override
            public long getStoredCount(String k) {
                IAEStack<?> st = stackByKey.get(k);
                return st != null ? findAvailableInStorage(storageGrid, st) : 0L;
            }

            @Override
            public AeCraftTreeBuilder.RecipeLookup findRecipe(String k) {
                ICraftingPatternDetails pat = bestPatternByKey.get(k);
                if (pat == null) return null;
                long outCount = 1L;
                IAEStack<?>[] outs = pat.getCondensedAEOutputs();
                if (outs != null) {
                    for (IAEStack<?> o : outs) {
                        if (o == null) continue;
                        StackMetaResolved om = describeStack(o, assets);
                        if (k.equals(om.key)) {
                            outCount = Math.max(1L, o.getStackSize());
                            break;
                        }
                    }
                }
                List<AeCraftTreeBuilder.Ingredient> ings = new ArrayList<AeCraftTreeBuilder.Ingredient>();
                IAEStack<?>[] ins = pat.getCondensedAEInputs();
                if (ins != null) {
                    for (IAEStack<?> in : ins) {
                        if (in == null || in.getStackSize() <= 0L) continue;
                        StackMetaResolved im = describeStack(in, assets);
                        metaByKey.put(im.key, im.toTreeMeta());
                        stackByKey.put(im.key, in);
                        ings.add(new AeCraftTreeBuilder.Ingredient(im.toTreeMeta(), in.getStackSize()));
                    }
                }
                return new AeCraftTreeBuilder.RecipeLookup(outCount, ings);
            }
        };

        AeCraftTreeBuilder.BuildOutput out = AeCraftTreeBuilder.build(resolvedRootKey, amount, maxDepth, ds);
        return new CraftTreeResult(out.root, out.truncated);
    }

    // ---- Internal Helpers ----

    private AeNetworkAnchor requireActiveBridge(String bridgeId) {
        AeNetworkAnchor te = BridgeAnchorRegistry.get(bridgeId);
        if (te == null || !te.isBridgeActive() || te.getActiveGrid() == null) {
            throw new IllegalStateException("AE 网络中枢离线或未连接到活跃网格: " + bridgeId);
        }
        return te;
    }

    private ICraftingCPU resolveCpuByIndex(String bridgeId, int cpuIndex) {
        if (cpuIndex < 0) return null;
        AeNetworkAnchor te = BridgeAnchorRegistry.get(bridgeId);
        if (te == null || !te.isBridgeActive()) return null;
        IGrid grid = te.getActiveGrid();
        ICraftingGrid cg = grid != null ? grid.getCache(ICraftingGrid.class) : null;
        if (cg == null) return null;
        List<ICraftingCPU> ordered = getOrderedCpus(cg);
        return cpuIndex < ordered.size() ? ordered.get(cpuIndex) : null;
    }

    private List<ICraftingCPU> getOrderedCpus(ICraftingGrid cg) {
        List<ICraftingCPU> list = new ArrayList<ICraftingCPU>(cg.getCpus());
        final Map<ICraftingCPU, int[]> coords = new IdentityHashMap<ICraftingCPU, int[]>(list.size());
        for (int i = 0; i < list.size(); i++) {
            ICraftingCPU cpu = list.get(i);
            coords.put(cpu, extractCpuSpatialCoord(cpu));
        }
        Collections.sort(list, new Comparator<ICraftingCPU>() {
            @Override
            public int compare(ICraftingCPU a, ICraftingCPU b) {
                int c = Long.compare(b.getAvailableStorage(), a.getAvailableStorage());
                if (c != 0) return c;
                c = Integer.compare(b.getCoProcessors(), a.getCoProcessors());
                if (c != 0) return c;
                c = AeStackKeyUtil.safeString(a.getName()).compareToIgnoreCase(AeStackKeyUtil.safeString(b.getName()));
                if (c != 0) return c;
                int[] ca = coords.get(a);
                int[] cb = coords.get(b);
                if (ca != null && cb != null) {
                    for (int k = 0; k < 4; k++) {
                        c = Integer.compare(ca[k], cb[k]);
                        if (c != 0) return c;
                    }
                }
                return Integer.compare(System.identityHashCode(a), System.identityHashCode(b));
            }
        });
        return list;
    }

    /**
     * Extracts deterministic {@code [dim, x, y, z]} spatial coordinates for an AE2 CPU cluster so
     * identical unnamed CPUs never reorder non-deterministically between polls.
     */
    private static int[] extractCpuSpatialCoord(ICraftingCPU cpu) {
        int[] fallback = new int[] { Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE };
        if (cpu == null) {
            return fallback;
        }
        try {
            int dim = 0;
            Method mWorld = ExtReflectUtil.findMethod(cpu.getClass(), "getWorld");
            if (mWorld != null) {
                Object wObj = mWorld.invoke(cpu);
                if (wObj instanceof World && ((World) wObj).provider != null) {
                    dim = ((World) wObj).provider.dimensionId;
                }
            }
            Object coord = null;
            Field fMin = ExtReflectUtil.findField(cpu.getClass(), "min");
            if (fMin != null) {
                coord = fMin.get(cpu);
            }
            if (coord == null) {
                Method mMin = ExtReflectUtil.findMethod(cpu.getClass(), "getBoundsMin");
                if (mMin != null) {
                    coord = mMin.invoke(cpu);
                }
            }
            if (coord != null) {
                Field fx = ExtReflectUtil.findField(coord.getClass(), "x");
                Field fy = ExtReflectUtil.findField(coord.getClass(), "y");
                Field fz = ExtReflectUtil.findField(coord.getClass(), "z");
                if (fx != null && fy != null && fz != null) {
                    return new int[] { dim, fx.getInt(coord), fy.getInt(coord), fz.getInt(coord) };
                }
            }
            Method mTiles = ExtReflectUtil.findMethod(cpu.getClass(), "getTiles");
            if (mTiles != null) {
                Object raw = mTiles.invoke(cpu);
                if (raw instanceof Iterator) {
                    Iterator<?> it = (Iterator<?>) raw;
                    if (it.hasNext()) {
                        Object t = it.next();
                        if (t instanceof TileEntity) {
                            TileEntity te = (TileEntity) t;
                            int td = (te.getWorldObj() != null && te.getWorldObj().provider != null)
                                ? te.getWorldObj().provider.dimensionId : dim;
                            return new int[] { td, te.xCoord, te.yCoord, te.zCoord };
                        }
                    }
                }
            }
        } catch (Throwable t) {
            AeGuard.warnOnce("craft.cpuCoord", "Extracting CraftingCPUCluster spatial coord failed", t);
        }
        return fallback;
    }

    private AeCpuInfo convertCpu(int idx, ICraftingCPU cpu, AssetRegistry assets) {
        AeCpuInfo info = new AeCpuInfo();
        info.index = idx;
        info.name = friendlyCpuName(cpu, idx);
        info.busy = cpu.isBusy();
        info.storageBytes = cpu.getAvailableStorage();
        info.coProcessors = cpu.getCoProcessors();
        try {
            info.usedBytes = cpu.getUsedStorage();
        } catch (Throwable t) {
            AeGuard.warnOnce("craft.cpu.usedStorage", "ICraftingCPU.getUsedStorage failed", t);
        }
        try {
            info.suspended = cpu.isSuspended();
        } catch (Throwable t) {
            AeGuard.warnOnce("craft.cpu.isSuspended", "ICraftingCPU.isSuspended failed", t);
        }
        try {
            info.remaining = cpu.getRemainingItemCount();
            info.startCount = cpu.getStartItemCount();
        } catch (Throwable t) {
            AeGuard.warnOnce("craft.cpu.itemCount", "ICraftingCPU remaining/start count failed", t);
        }
        try {
            long elapsedNs = cpu.getElapsedTime();
            info.elapsedSec = Math.round((elapsedNs / 1_000_000_000.0D) * 10.0D) / 10.0D;
        } catch (Throwable t) {
            AeGuard.warnOnce("craft.cpu.elapsed", "ICraftingCPU.getElapsedTime failed", t);
        }
        try {
            info.sourcePlayer = AeStackKeyUtil.safeString(cpu.getSourcePlayer());
        } catch (Throwable t) {
            AeGuard.warnOnce("craft.cpu.sourcePlayer", "ICraftingCPU.getSourcePlayer failed", t);
        }

        if (info.busy) {
            IAEStack<?> out = null;
            try {
                out = cpu.getFinalMultiOutput();
            } catch (Throwable t) {
                AeGuard.warnOnce("craft.cpu.finalOutput", "ICraftingCPU.getFinalMultiOutput failed", t);
            }
            if (out != null) {
                StackMetaResolved m = describeStack(out, assets);
                info.outputName = m.displayName;
                info.outputEnName = m.enName;
                info.outputKey = m.key;
                info.outputIconKey = m.iconKey;
                info.outputStackType = m.stackType;
                info.outputUnit = m.unit;
                info.outputAmount = Math.max(0L, out.getStackSize());
            }
        }
        return info;
    }

    private IAEStack<?> resolveCraftableTarget(ICraftingGrid cg, IStorageGrid sg, String key) {
        if (key == null || key.trim().isEmpty()) return null;
        String wanted = key.trim();
        IAEStack<?> prefixFallback = null;

        // 1. Search modern crafting patterns map first (covers items, fluids, essentia)
        ImmutableMap<IAEStack<?>, ImmutableList<ICraftingPatternDetails>> patterns = cg.getCraftingMultiPatterns();
        if (patterns != null) {
            for (IAEStack<?> out : patterns.keySet()) {
                if (out == null) continue;
                StackMetaResolved m = describeStack(out, null);
                if (wanted.equals(m.key)) {
                    return out;
                }
                if (prefixFallback == null && (wanted.equals(m.iconKey) || m.key.startsWith(wanted + "#"))) {
                    prefixFallback = out;
                }
            }
        }
        if (prefixFallback != null) {
            return prefixFallback;
        }

        // 2. Fallback scan storage monitors for craftable entries
        if (sg != null) {
            for (IAEStackType<?> st : AEStackTypeRegistry.getSortedTypes()) {
                if (st == null) continue;
                IMEMonitor<?> mon = sg.getMEMonitor(st);
                if (mon == null) continue;
                IItemList<?> list = mon.getStorageList();
                if (list == null) continue;
                for (Object obj : list) {
                    if (!(obj instanceof IAEStack)) continue;
                    IAEStack<?> s = (IAEStack<?>) obj;
                    if (!s.isCraftable()) continue;
                    StackMetaResolved m = describeStack(s, null);
                    if (wanted.equals(m.key)) {
                        return s;
                    }
                    if (prefixFallback == null && (wanted.equals(m.iconKey) || m.key.startsWith(wanted + "#"))) {
                        prefixFallback = s;
                    }
                }
            }
        }
        return prefixFallback;
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private long findAvailableInStorage(IStorageGrid storageGrid, IAEStack<?> stack) {
        if (storageGrid == null || stack == null) return 0L;
        try {
            IAEStackType<?> type = stack.getStackType();
            if (type == null) return 0L;
            IMEMonitor mon = storageGrid.getMEMonitor(type);
            if (mon == null) return 0L;
            IItemList list = mon.getStorageList();
            if (list == null) return 0L;
            IAEStack found = list.findPrecise(stack);
            return found != null ? Math.max(0L, found.getStackSize()) : 0L;
        } catch (Throwable t) {
            AeGuard.warnOnce("craft.findAvail", "findAvailableInStorage failed", t);
            return 0L;
        }
    }

    private String resolveInterfaceGroupName(IInterfaceViewable iv, DimensionalCoord loc, World world,
        AssetRegistry assets) {
        String raw = AeStackKeyUtil.stripColor(AeStackKeyUtil.safeString(iv.getName())).trim();
        String translated = raw;
        if (!raw.isEmpty() && StatCollector.canTranslate(raw)) {
            translated = AeStackKeyUtil.stripColor(StatCollector.translateToLocal(raw)).trim();
        }

        String repLocalized = "";
        try {
            ItemStack rep = iv.getDisplayRep();
            if (rep != null && rep.getItem() != null) {
                String reg = AeStackKeyUtil.getItemRegistryName(rep.getItem());
                int meta = rep.getItemDamage();
                String iconKey = "item:" + reg + "@" + meta;
                if (assets != null) {
                    assets.registerIconDescriptor(iconKey, "item", reg, meta);
                    String zh = assets.getLocalizedName(iconKey);
                    if (zh != null && !zh.isEmpty()) {
                        repLocalized = zh;
                    } else {
                        assets.requestLocalizedName(iconKey, "item", reg, meta);
                    }
                }
                if (repLocalized.isEmpty()) {
                    repLocalized = AeStackKeyUtil.stripColor(rep.getDisplayName()).trim();
                }
            }
        } catch (Throwable t) {
            AeGuard.warnOnce("craft.ivDisplayRep", "IInterfaceViewable.getDisplayRep failed", t);
        }

        boolean isGenericInterface = translated.isEmpty()
            || translated.equalsIgnoreCase("ME Interface")
            || translated.equalsIgnoreCase("ME Dual Interface")
            || translated.equals("ME 接口")
            || translated.equals("ME 双接口")
            || raw.startsWith("tile.appliedenergistics2.BlockInterface")
            || raw.startsWith("item.appliedenergistics2.ItemMultiPart.Interface");

        if (!isGenericInterface) {
            if (!repLocalized.isEmpty() && (raw.contains(".") || !containsCjk(translated))) {
                return repLocalized;
            }
            return translated;
        }

        if (!repLocalized.isEmpty()
            && !repLocalized.equalsIgnoreCase("ME Interface")
            && !repLocalized.equals("ME 接口")) {
            return "ME 接口 → " + repLocalized;
        }

        String adjName = findAdjacentMachineName(loc, world, assets);
        if (!adjName.isEmpty()) {
            return "ME 接口 → " + adjName;
        }
        return translated.isEmpty() ? "ME 接口" : translated;
    }

    private String findAdjacentMachineName(DimensionalCoord loc, World world, AssetRegistry assets) {
        if (loc == null || world == null) return "";
        for (ForgeDirection dir : ForgeDirection.VALID_DIRECTIONS) {
            int nx = loc.x + dir.offsetX;
            int ny = loc.y + dir.offsetY;
            int nz = loc.z + dir.offsetZ;
            if (!world.blockExists(nx, ny, nz)) continue;
            TileEntity te = world.getTileEntity(nx, ny, nz);
            if (te == null || te instanceof IInterfaceViewable || te instanceof TileAeBridge) continue;
            String cls = te.getClass().getName().toLowerCase(Locale.ROOT);
            if (cls.contains("tilecablebus")) continue;
            Block block = world.getBlock(nx, ny, nz);
            if (block == null) continue;
            int meta = world.getBlockMetadata(nx, ny, nz);
            Item item = Item.getItemFromBlock(block);
            if (item != null) {
                String reg = AeStackKeyUtil.getItemRegistryName(item);
                String iconKey = "item:" + reg + "@" + meta;
                if (assets != null) {
                    assets.registerIconDescriptor(iconKey, "item", reg, meta);
                    String zh = assets.getLocalizedName(iconKey);
                    if (zh != null && !zh.isEmpty()) {
                        return zh;
                    }
                    assets.requestLocalizedName(iconKey, "item", reg, meta);
                }
                try {
                    ItemStack is = new ItemStack(item, 1, meta);
                    String dn = AeStackKeyUtil.stripColor(is.getDisplayName()).trim();
                    if (!dn.isEmpty()) return dn;
                } catch (Throwable t) {
                    AeGuard.warnOnce("craft.adjDisp", "Adjacent machine display name failed", t);
                }
            }
            String bn = AeStackKeyUtil.stripColor(block.getLocalizedName()).trim();
            if (!bn.isEmpty()) return bn;
        }
        return "";
    }

    private AePatternInfo.StackRef toPatternStackRef(IAEStack<?> stack, AssetRegistry assets) {
        StackMetaResolved m = describeStack(stack, assets);
        AePatternInfo.StackRef ref = new AePatternInfo.StackRef();
        ref.key = m.key;
        ref.displayName = m.displayName;
        ref.enName = m.enName;
        ref.iconKey = m.iconKey;
        ref.stackType = m.stackType;
        ref.unit = m.unit;
        ref.count = Math.max(0L, stack.getStackSize());
        return ref;
    }

    private static final class StackMetaResolved {
        String key;
        String displayName;
        String enName;
        String iconKey;
        String stackType;
        String unit;

        AeCraftTreeBuilder.StackMeta toTreeMeta() {
            return new AeCraftTreeBuilder.StackMeta(key, displayName, enName, iconKey, stackType, unit);
        }
    }

    private StackMetaResolved describeStack(IAEStack<?> stack, AssetRegistry assets) {
        StackMetaResolved m = new StackMetaResolved();
        String typeId = "item";
        String unit = "";
        try {
            IAEStackType<?> st = stack.getStackType();
            if (st != null) {
                typeId = AeStackKeyUtil.normalizeTypeId(st.getId());
                unit = st.getDisplayUnit() != null ? st.getDisplayUnit() : ("fluid".equals(typeId) ? "mB" : "");
            } else if (stack.isFluid()) {
                typeId = "fluid";
                unit = "mB";
            }
        } catch (Throwable t) {
            AeGuard.warnOnce("craft.stackType", "IAEStack.getStackType failed", t);
            if (stack.isFluid()) {
                typeId = "fluid";
                unit = "mB";
            }
        }
        m.stackType = typeId;
        m.unit = unit;

        String regName = "";
        int meta = 0;
        String iconKind = "item";
        String enName = "";

        if (stack instanceof IAEItemStack) {
            ItemStack is = ((IAEItemStack) stack).getItemStack();
            if (is != null && is.getItem() != null) {
                regName = AeStackKeyUtil.getItemRegistryName(is.getItem());
                meta = is.getItemDamage();
                try {
                    enName = AeStackKeyUtil.stripColor(is.getDisplayName());
                } catch (Throwable t) {
                    AeGuard.warnOnce("craft.itemDisp", "ItemStack.getDisplayName failed", t);
                }
            }
        } else if (stack instanceof IAEFluidStack) {
            iconKind = "fluid";
            FluidStack fs = ((IAEFluidStack) stack).getFluidStack();
            if (fs != null && fs.getFluid() != null) {
                regName = fs.getFluid().getName();
                try {
                    enName = AeStackKeyUtil.stripColor(fs.getLocalizedName());
                } catch (Throwable t) {
                    AeGuard.warnOnce("craft.fluidDisp", "FluidStack.getLocalizedName failed", t);
                }
            }
        } else {
            try {
                enName = AeStackKeyUtil.stripColor(stack.getDisplayName());
            } catch (Throwable t) {
                AeGuard.warnOnce("craft.genericDisp", "IAEStack.getDisplayName failed", t);
            }
            try {
                ItemStack nei = stack.getItemStackForNEI();
                if (nei != null && nei.getItem() != null) {
                    regName = AeStackKeyUtil.getItemRegistryName(nei.getItem());
                    meta = nei.getItemDamage();
                }
            } catch (Throwable t) {
                AeGuard.warnOnce("craft.genericNei", "IAEStack.getItemStackForNEI failed", t);
            }
            if (regName.isEmpty()) {
                regName = stack.getUnlocalizedName() != null ? stack.getUnlocalizedName() : "unknown";
            }
        }
        if (enName == null || enName.isEmpty()) {
            try {
                enName = AeStackKeyUtil.stripColor(stack.getDisplayName());
            } catch (Throwable t) {
                AeGuard.warnOnce("craft.fallbackDisp", "IAEStack fallback getDisplayName failed", t);
            }
        }
        if (enName == null || enName.isEmpty()) {
            enName = regName;
        }

        boolean isFluid = "fluid".equals(iconKind);
        m.key = AeStackKeyUtil.buildStackKey(stack, typeId, regName, meta, isFluid);
        m.iconKey = isFluid ? ("fluid:" + regName) : ("item:" + regName + "@" + meta);
        m.enName = enName;
        m.displayName = enName;

        if (assets != null && regName != null && !regName.isEmpty()) {
            assets.registerIconDescriptor(m.iconKey, iconKind, regName, meta);
            String localized = assets.getLocalizedName(m.iconKey);
            if (localized != null && !localized.isEmpty()) {
                m.displayName = localized;
            } else {
                assets.requestLocalizedName(m.iconKey, iconKind, regName, meta);
            }
        }
        return m;
    }

    private static String friendlyCpuName(ICraftingCPU cpu, int idx) {
        String raw = AeStackKeyUtil.safeString(cpu.getName()).trim();
        return raw.isEmpty() ? ("CPU #" + (idx + 1)) : raw;
    }

    private static boolean containsCjk(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) return true;
        }
        return false;
    }
}
