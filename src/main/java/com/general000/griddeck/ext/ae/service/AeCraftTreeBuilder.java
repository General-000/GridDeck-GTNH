package com.general000.griddeck.ext.ae.service;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.general000.griddeck.ext.ae.model.AeCraftTreeNode;

/**
 * Pure-Java recursive crafting dependency tree builder with cycle detection and hard depth truncation.
 * Kept strictly free of {@code appeng.*} so it can be thoroughly unit-tested offline (C6).
 */
public final class AeCraftTreeBuilder {

    public static final int MAX_DEPTH_HARD_CAP = 8;
    public static final int MAX_NODES_HARD_CAP = 512;
    public static final long MAX_AMOUNT_HARD_CAP = 10_000_000L;

    public static final class StackMeta {
        public final String key;
        public final String displayName;
        public final String enName;
        public final String iconKey;
        public final String stackType;
        public final String unit;

        public StackMeta(String key, String displayName, String enName, String iconKey, String stackType, String unit) {
            this.key = key;
            this.displayName = displayName;
            this.enName = enName;
            this.iconKey = iconKey;
            this.stackType = stackType;
            this.unit = unit;
        }
    }

    public static final class Ingredient {
        public final StackMeta meta;
        public final long count;

        public Ingredient(StackMeta meta, long count) {
            this.meta = meta;
            this.count = count;
        }
    }

    public static final class RecipeLookup {
        public final long outputCount;
        public final List<Ingredient> inputs;

        public RecipeLookup(long outputCount, List<Ingredient> inputs) {
            this.outputCount = Math.max(1L, outputCount);
            this.inputs = inputs;
        }
    }

    public interface DataSource {
        StackMeta resolveMeta(String key);

        long getStoredCount(String key);

        RecipeLookup findRecipe(String key);
    }

    public static final class BuildOutput {
        public final AeCraftTreeNode root;
        public final boolean truncated;

        public BuildOutput(AeCraftTreeNode root, boolean truncated) {
            this.root = root;
            this.truncated = truncated;
        }
    }

    private AeCraftTreeBuilder() {}

    public static BuildOutput build(String rootKey, long amount, int requestedMaxDepth, DataSource source) {
        int maxDepth = Math.max(1, Math.min(MAX_DEPTH_HARD_CAP, requestedMaxDepth <= 0 ? MAX_DEPTH_HARD_CAP : requestedMaxDepth));
        long req = Math.max(1L, Math.min(MAX_AMOUNT_HARD_CAP, amount));
        Map<String, Long> remainingStorage = new HashMap<String, Long>();
        boolean[] truncated = new boolean[] { false };
        int[] nodeCounter = new int[] { 0 };
        Set<String> activePath = new HashSet<String>();
        AeCraftTreeNode root = expand(rootKey, req, 0, maxDepth, source, remainingStorage, activePath, truncated, nodeCounter);
        return new BuildOutput(root, truncated[0]);
    }

    private static AeCraftTreeNode expand(String key, long required, int depth, int maxDepth, DataSource source,
        Map<String, Long> remainingStorage, Set<String> activePath, boolean[] truncated, int[] nodeCounter) {
        nodeCounter[0]++;
        StackMeta meta = source.resolveMeta(key);
        AeCraftTreeNode node = new AeCraftTreeNode();
        node.key = meta != null ? meta.key : key;
        node.displayName = meta != null && meta.displayName != null ? meta.displayName : key;
        node.enName = meta != null ? meta.enName : node.displayName;
        node.iconKey = meta != null ? meta.iconKey : "";
        node.stackType = meta != null && meta.stackType != null ? meta.stackType : "item";
        node.unit = meta != null && meta.unit != null ? meta.unit : "";
        node.required = required;

        long avail;
        if (remainingStorage.containsKey(node.key)) {
            avail = remainingStorage.get(node.key).longValue();
        } else {
            avail = Math.max(0L, source.getStoredCount(node.key));
        }

        // For root node (depth == 0), always expand recipe regardless of stock so user can inspect the full tree.
        long consumed = (depth == 0) ? Math.min(avail, required) : Math.min(avail, required);
        if (depth > 0) {
            remainingStorage.put(node.key, Long.valueOf(Math.max(0L, avail - consumed)));
        }
        node.stored = avail;
        long deficit = (depth == 0) ? required : Math.max(0L, required - consumed);

        RecipeLookup recipe = source.findRecipe(node.key);
        node.craftable = recipe != null && recipe.inputs != null && !recipe.inputs.isEmpty();
        node.missing = node.craftable ? 0L : Math.max(0L, required - consumed);

        if (!node.craftable || deficit <= 0L) {
            return node;
        }
        if (activePath.contains(node.key)) {
            node.cycle = true;
            truncated[0] = true;
            return node;
        }
        if (depth >= maxDepth || nodeCounter[0] >= MAX_NODES_HARD_CAP) {
            node.depthTruncated = true;
            truncated[0] = true;
            return node;
        }

        // Overflow-safe ceiling division: avoids (deficit + outputCount - 1) signed 64-bit wraparound
        long outPer = Math.max(1L, recipe.outputCount);
        long batches = (deficit / outPer) + ((deficit % outPer) == 0L ? 0L : 1L);
        activePath.add(node.key);
        try {
            for (Ingredient ing : recipe.inputs) {
                if (ing == null || ing.meta == null || ing.count <= 0L) continue;
                long childReq;
                try {
                    childReq = Math.multiplyExact(batches, ing.count);
                } catch (ArithmeticException overflow) {
                    childReq = Long.MAX_VALUE / 2L;
                }
                AeCraftTreeNode child = expand(
                    ing.meta.key,
                    childReq,
                    depth + 1,
                    maxDepth,
                    source,
                    remainingStorage,
                    activePath,
                    truncated,
                    nodeCounter);
                node.children.add(child);
            }
        } finally {
            activePath.remove(node.key);
        }
        return node;
    }
}
