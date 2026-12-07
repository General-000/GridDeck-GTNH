package com.general000.griddeck.ae;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;

import com.general000.griddeck.tile.TileAeBridge;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;

import appeng.api.networking.IGrid;
import appeng.api.networking.crafting.ICraftingGrid;
import appeng.api.networking.crafting.ICraftingPatternDetails;
import appeng.api.networking.storage.IStorageGrid;
import appeng.api.storage.data.IAEFluidStack;
import appeng.api.storage.data.IAEItemStack;
import appeng.api.storage.data.IAEStack;
import appeng.api.storage.data.IItemList;

/**
 * Builds a bounded recursive AE2 crafting recipe tree showing live stock vs required amount at each node.
 */
public final class AeCraftTreeService {

    private static final int MAX_DEPTH = 6;
    private static final int MAX_NODES = 240;

    public static final class TreeNode {
        public String key;
        public String displayName;
        public String kind;
        public long required;
        public long stored;
        public long missing;
        public boolean hasPattern;
        public boolean cycle;
        public boolean truncated;
        public List<TreeNode> children = new ArrayList<TreeNode>();
    }

    public static final class TreeResponse {
        public boolean ok;
        public String error;
        public int totalNodes;
        public boolean truncated;
        public TreeNode root;
    }

    private AeCraftTreeService() {}

    public static TreeResponse buildTree(final String bridgeId, final String itemKey, final long amount)
        throws Exception {
        if (amount <= 0 || amount > 100_000_000L) {
            throw new IllegalArgumentException("数量须在 1 到 100,000,000 之间");
        }
        return BridgeRegistry.callOnServerThread(new Callable<TreeResponse>() {

            @Override
            public TreeResponse call() {
                TreeResponse resp = new TreeResponse();
                TileAeBridge bridge = BridgeRegistry.getBridge(bridgeId);
                if (bridge == null || !bridge.isBridgeActive()) {
                    throw new IllegalStateException("AE 网络中枢离线");
                }
                IGrid grid = bridge.getActiveGrid();
                ICraftingGrid craftingGrid = grid != null ? grid.getCache(ICraftingGrid.class) : null;
                IStorageGrid storageGrid = grid != null ? grid.getCache(IStorageGrid.class) : null;
                if (craftingGrid == null) {
                    throw new IllegalStateException("AE2 合成网格不可用");
                }

                ImmutableMap<IAEStack<?>, ImmutableList<ICraftingPatternDetails>> patterns = craftingGrid
                    .getCraftingMultiPatterns();
                IAEStack<?> rootTarget = null;
                if (patterns != null) {
                    for (IAEStack<?> k : patterns.keySet()) {
                        if (k != null && itemKey.equals(BridgeRegistry.computeStackKey(k))) {
                            rootTarget = k;
                            break;
                        }
                    }
                }
                if (rootTarget == null) {
                    throw new IllegalArgumentException("未找到该物品/流体的合成样板");
                }

                IItemList<IAEItemStack> itemStorage = (storageGrid != null && storageGrid.getItemInventory() != null)
                    ? storageGrid.getItemInventory().getStorageList()
                    : null;
                IItemList<IAEFluidStack> fluidStorage = (storageGrid != null && storageGrid.getFluidInventory() != null)
                    ? storageGrid.getFluidInventory().getStorageList()
                    : null;

                int[] nodeCounter = new int[] { 0 };
                boolean[] truncFlag = new boolean[] { false };
                resp.root = expand(
                    rootTarget,
                    amount,
                    0,
                    patterns,
                    itemStorage,
                    fluidStorage,
                    new HashSet<String>(),
                    nodeCounter,
                    truncFlag,
                    true);
                resp.totalNodes = nodeCounter[0];
                resp.truncated = truncFlag[0];
                resp.ok = true;
                return resp;
            }
        }, 5);
    }

    private static TreeNode expand(IAEStack<?> stack, long required, int depth,
        ImmutableMap<IAEStack<?>, ImmutableList<ICraftingPatternDetails>> patterns,
        IItemList<IAEItemStack> itemStorage, IItemList<IAEFluidStack> fluidStorage,
        Set<String> pathKeys, int[] nodeCounter, boolean[] truncFlag, boolean forceExpand) {

        nodeCounter[0]++;
        TreeNode node = new TreeNode();
        String key = BridgeRegistry.computeStackKey(stack);
        node.key = key != null ? key : "";
        node.displayName = BridgeRegistry.safeStackDisplayName(stack);
        node.kind = stack.isFluid() ? "fluid" : "item";
        node.required = required;
        node.stored = findStored(stack, itemStorage, fluidStorage);

        ICraftingPatternDetails pattern = findBestPattern(patterns, stack, key);
        node.hasPattern = (pattern != null);
        long deficit = forceExpand ? required : Math.max(0L, required - node.stored);
        node.missing = Math.max(0L, required - node.stored);

        if (pattern == null || deficit <= 0) {
            return node;
        }
        if (depth >= MAX_DEPTH || nodeCounter[0] >= MAX_NODES) {
            node.truncated = true;
            truncFlag[0] = true;
            return node;
        }
        if (key != null && !pathKeys.add(key)) {
            node.cycle = true;
            return node;
        }

        try {
            long outPerCraft = findOutputCount(pattern, stack, key);
            if (outPerCraft <= 0) {
                outPerCraft = 1;
            }
            long crafts = (deficit + outPerCraft - 1L) / outPerCraft;

            IAEStack<?>[] inputs = pattern.getCondensedAEInputs();
            if (inputs != null) {
                for (IAEStack<?> in : inputs) {
                    if (in == null || in.getStackSize() <= 0) {
                        continue;
                    }
                    if (nodeCounter[0] >= MAX_NODES) {
                        node.truncated = true;
                        truncFlag[0] = true;
                        break;
                    }
                    long childReq = safeMultiply(in.getStackSize(), crafts);
                    node.children.add(
                        expand(
                            in,
                            childReq,
                            depth + 1,
                            patterns,
                            itemStorage,
                            fluidStorage,
                            pathKeys,
                            nodeCounter,
                            truncFlag,
                            false));
                }
            }
        } finally {
            if (key != null) {
                pathKeys.remove(key);
            }
        }
        return node;
    }

    private static ICraftingPatternDetails findBestPattern(
        ImmutableMap<IAEStack<?>, ImmutableList<ICraftingPatternDetails>> patterns, IAEStack<?> target, String key) {
        if (patterns == null) {
            return null;
        }
        ImmutableList<ICraftingPatternDetails> direct = patterns.get(target);
        if (direct != null && !direct.isEmpty()) {
            return direct.get(0);
        }
        if (key != null) {
            for (ImmutableMap.Entry<IAEStack<?>, ImmutableList<ICraftingPatternDetails>> e : patterns.entrySet()) {
                if (e.getKey() != null && key.equals(BridgeRegistry.computeStackKey(e.getKey()))) {
                    if (e.getValue() != null && !e.getValue().isEmpty()) {
                        return e.getValue().get(0);
                    }
                }
            }
        }
        return null;
    }

    private static long findOutputCount(ICraftingPatternDetails pattern, IAEStack<?> target, String key) {
        IAEStack<?>[] outputs = pattern.getCondensedAEOutputs();
        if (outputs != null) {
            for (IAEStack<?> out : outputs) {
                if (out == null) continue;
                String ok = BridgeRegistry.computeStackKey(out);
                if ((key != null && key.equals(ok)) || out.equals(target)) {
                    return Math.max(1L, out.getStackSize());
                }
            }
        }
        return 1L;
    }

    private static long findStored(IAEStack<?> stack, IItemList<IAEItemStack> items, IItemList<IAEFluidStack> fluids) {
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

    private static long safeMultiply(long a, long b) {
        if (a <= 0 || b <= 0) return 0L;
        if (a > Long.MAX_VALUE / b) return Long.MAX_VALUE;
        return a * b;
    }
}
