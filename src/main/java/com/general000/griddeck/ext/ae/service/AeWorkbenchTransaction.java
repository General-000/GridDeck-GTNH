package com.general000.griddeck.ext.ae.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.Logger;

/**
 * Pure-Java atomic crafting transaction engine (zero {@code appeng.*} imports, fully unit-testable):
 * - Deduplicates client-supplied slot indices ({@code 0..8}) before merging duplicate ingredients
 * - Pre-checks ingredient extraction, output injection space, AND expected container/GT-tool return space
 * - Rolls back deducted ingredients AND any partially inserted output whenever {@code outLeftover > 0}
 * - Uses actual returned container stack size, inspects leftover on container inject, drops safely in world
 *   on critical overflow, and refuses further batches so damaged GT tools are NEVER voided
 */
public final class AeWorkbenchTransaction {

    public interface StorageOps<S> {
        /** Simulates extracting {@code amount} of {@code template}; returns actual extractable amount. */
        long simulateExtract(S template, long amount);

        /** Extracts {@code amount} of {@code template}; returns actual extracted stack (or null) and actual count. */
        Extracted<S> extractModulate(S template, long amount);

        /** Simulates injecting {@code stack} of {@code amount}; returns leftover that could NOT fit (0 = all fits). */
        long simulateInject(S stack, long amount);

        /** Injects {@code stack} of {@code amount}; returns leftover that could NOT fit (0 = all inserted). */
        long injectModulate(S stack, long amount);

        /** Returns the container/damaged tool item to return after 1 craft, or null if item is fully consumed. */
        S getContainerItemAfterCraft(S singleConsumed);

        /** Returns the stack size of a single returned container/tool stack (defaults to {@code 1L}). */
        default long getStackSize(S stack) {
            return 1L;
        }

        /**
         * Safely drops un-injectable overflow stacks at the AE bridge coordinates so tools/containers
         * or rolled-back ingredients are never voided if ME storage fills up mid-tick.
         */
        default void dropLeftoverInWorld(S stack, long amount) {
            // Optional hook implemented by world-backed bridges
        }
    }

    public static final class Extracted<S> {
        public final S stack;
        public final long count;

        public Extracted(S stack, long count) {
            this.stack = stack;
            this.count = count;
        }
    }

    public static final class IngredientReq<S> {
        public final int slot;
        public final String key;
        public final S template;
        public final long perBatch;

        public IngredientReq(String key, S template, long perBatch) {
            this(-1, key, template, perBatch);
        }

        public IngredientReq(int slot, String key, S template, long perBatch) {
            this.slot = slot;
            this.key = key;
            this.template = template;
            this.perBatch = perBatch;
        }
    }

    public static final class Outcome<S> {
        public final boolean ok;
        public final int batchesCrafted;
        public final long totalProduced;
        public final List<S> returnedContainers;
        public final String message;

        public Outcome(boolean ok, int batchesCrafted, long totalProduced, List<S> returnedContainers, String message) {
            this.ok = ok;
            this.batchesCrafted = batchesCrafted;
            this.totalProduced = totalProduced;
            this.returnedContainers = returnedContainers;
            this.message = message;
        }
    }

    private AeWorkbenchTransaction() {}

    /**
     * First deduplicates any duplicate slot indices ({@code slot >= 0}, last-write-wins matching
     * {@code InventoryCrafting.setInventorySlotContents}), then merges identical ingredient keys across
     * distinct slots so multi-slot recipes are accurately validated and deducted atomically.
     */
    public static <S> List<IngredientReq<S>> mergeSlotIngredients(List<IngredientReq<S>> rawSlots) {
        if (rawSlots == null || rawSlots.isEmpty()) {
            return new ArrayList<IngredientReq<S>>();
        }
        // Step 1: Deduplicate explicit slot indices (0..8) to prevent duplicate-slot over-deduction
        Map<Integer, IngredientReq<S>> bySlot = new LinkedHashMap<Integer, IngredientReq<S>>();
        List<IngredientReq<S>> unslotted = new ArrayList<IngredientReq<S>>();
        for (IngredientReq<S> r : rawSlots) {
            if (r == null || r.key == null || r.template == null || r.perBatch <= 0L) continue;
            if (r.slot >= 0) {
                bySlot.put(Integer.valueOf(r.slot), r);
            } else {
                unslotted.add(r);
            }
        }
        List<IngredientReq<S>> deduped = new ArrayList<IngredientReq<S>>(bySlot.size() + unslotted.size());
        deduped.addAll(bySlot.values());
        deduped.addAll(unslotted);

        // Step 2: Merge distinct slots that share the same ingredient key
        Map<String, IngredientReq<S>> merged = new LinkedHashMap<String, IngredientReq<S>>();
        for (IngredientReq<S> r : deduped) {
            IngredientReq<S> existing = merged.get(r.key);
            if (existing == null) {
                merged.put(r.key, new IngredientReq<S>(r.slot, r.key, r.template, r.perBatch));
            } else {
                merged.put(r.key, new IngredientReq<S>(existing.slot, r.key, existing.template,
                    existing.perBatch + r.perBatch));
            }
        }
        return new ArrayList<IngredientReq<S>>(merged.values());
    }

    private static <S> boolean canFitExpectedContainers(List<IngredientReq<S>> merged, StorageOps<S> ops) {
        for (IngredientReq<S> req : merged) {
            S previewContainer = ops.getContainerItemAfterCraft(req.template);
            if (previewContainer != null) {
                long perUnit = Math.max(1L, ops.getStackSize(previewContainer));
                long totalReturn;
                try {
                    totalReturn = Math.multiplyExact(perUnit, req.perBatch);
                } catch (ArithmeticException overflow) {
                    return false;
                }
                if (ops.simulateInject(previewContainer, totalReturn) > 0L) {
                    return false;
                }
            }
        }
        return true;
    }

    public static <S> Outcome<S> execute(List<IngredientReq<S>> rawSlotReqs, S outputTemplate, long outputPerBatch,
        int requestedBatches, StorageOps<S> ops, Logger log) {
        if (requestedBatches < 1 || requestedBatches > 64) {
            return new Outcome<S>(false, 0, 0L, new ArrayList<S>(), "单次合成次数必须在 1 到 64 之间");
        }
        if (outputTemplate == null || outputPerBatch <= 0L) {
            return new Outcome<S>(false, 0, 0L, new ArrayList<S>(), "当前 3×3 摆法无匹配配方");
        }
        List<IngredientReq<S>> merged = mergeSlotIngredients(rawSlotReqs);
        if (merged.isEmpty()) {
            return new Outcome<S>(false, 0, 0L, new ArrayList<S>(), "工作台原料为空");
        }

        // Phase 0: Pre-simulate ingredients, output space, AND expected container/tool return space!
        for (IngredientReq<S> req : merged) {
            long avail = ops.simulateExtract(req.template, req.perBatch);
            if (avail < req.perBatch) {
                return new Outcome<S>(false, 0, 0L, new ArrayList<S>(), "ME 存储原料不足，无法合成");
            }
        }
        if (ops.simulateInject(outputTemplate, outputPerBatch) > 0L) {
            return new Outcome<S>(false, 0, 0L, new ArrayList<S>(), "ME 存储空间不足，无法容纳合成产物（已拦截以防吞物）");
        }
        if (!canFitExpectedContainers(merged, ops)) {
            return new Outcome<S>(false, 0, 0L, new ArrayList<S>(),
                "ME 存储空间或种类已满，无法容纳返还的容器/工具（已拦截以防吞工具）");
        }

        int crafted = 0;
        long totalProduced = 0L;
        List<S> allReturned = new ArrayList<S>();

        // Execute batch-by-batch so containers / GT tools returned after batch N can be reused cleanly in batch N+1,
        // and any mid-batch MODULATE failure triggers full rollback of that batch!
        for (int b = 0; b < requestedBatches; b++) {
            // Re-verify output AND container space for this batch via SIMULATE before mutating
            if (ops.simulateInject(outputTemplate, outputPerBatch) > 0L) {
                break;
            }
            if (!canFitExpectedContainers(merged, ops)) {
                break;
            }
            // Re-verify ingredients via SIMULATE before mutating
            boolean canDoBatch = true;
            for (IngredientReq<S> req : merged) {
                if (ops.simulateExtract(req.template, req.perBatch) < req.perBatch) {
                    canDoBatch = false;
                    break;
                }
            }
            if (!canDoBatch) {
                break;
            }

            // MODULATE extraction with strict rollback list
            List<Extracted<S>> deducted = new ArrayList<Extracted<S>>(merged.size());
            boolean batchExtractOk = true;
            for (IngredientReq<S> req : merged) {
                Extracted<S> ex = ops.extractModulate(req.template, req.perBatch);
                if (ex != null && ex.count > 0L && ex.stack != null) {
                    deducted.add(ex);
                }
                if (ex == null || ex.count < req.perBatch) {
                    batchExtractOk = false;
                    break;
                }
            }

            if (!batchExtractOk) {
                boolean rollbackClean = rollbackDeducted(deducted, ops, log);
                if (crafted == 0) {
                    String msg = rollbackClean
                        ? "并发扣料不足，已将本次扣除的原料完整退回 ME 存储，请重试"
                        : "并发扣料失败且部分原料退回 ME 时存储已满，已安全掉落在桥接方块位置";
                    return new Outcome<S>(false, 0, 0L, allReturned, msg);
                }
                break;
            }

            // Inject crafted output into ME
            long outLeftover = ops.injectModulate(outputTemplate, outputPerBatch);
            if (outLeftover > 0L) {
                // ANY leftover (including partial!) triggers full reclaim of inserted output + ingredient rollback!
                long insertedOut = Math.max(0L, outputPerBatch - outLeftover);
                boolean reclaimedAll = true;
                if (insertedOut > 0L) {
                    Extracted<S> reclaimed = ops.extractModulate(outputTemplate, insertedOut);
                    long reclaimedCount = reclaimed != null ? reclaimed.count : 0L;
                    if (reclaimedCount < insertedOut) {
                        reclaimedAll = false;
                        if (log != null) {
                            log.error("[ext.ae] CRITICAL: partial output reclaim shortfall (inserted={}, reclaimed={}); dropping leftover={}",
                                Long.valueOf(insertedOut), Long.valueOf(reclaimedCount), Long.valueOf(outLeftover));
                        }
                    }
                }
                if (reclaimedAll) {
                    rollbackDeducted(deducted, ops, log);
                    if (crafted == 0) {
                        return new Outcome<S>(false, 0, 0L, allReturned,
                            "ME 存储空间不足以容纳全部产物，已完整回滚部分产物与本次原料");
                    }
                    break;
                } else {
                    // Partial output could not be reclaimed (externally consumed mid-tick) -> drop leftover safely & return containers
                    ops.dropLeftoverInWorld(outputTemplate, outLeftover);
                    returnContainersForBatch(deducted, ops, allReturned, log);
                    crafted++;
                    totalProduced += outputPerBatch;
                    break;
                }
            }

            // Return container items / GT tools using actual container stack size & non-voiding overflow guard
            boolean containerOverflow = returnContainersForBatch(deducted, ops, allReturned, log);

            crafted++;
            totalProduced += outputPerBatch;
            if (containerOverflow) {
                // Refuse further batches immediately after any container overflow
                break;
            }
        }

        if (crafted == 0) {
            return new Outcome<S>(false, 0, 0L, allReturned, "ME 存储原料或空间不足，未能完成合成");
        }
        String msg = "已合成 " + crafted + " 次，共入库 " + totalProduced + " 个";
        if (!allReturned.isEmpty()) {
            msg += "（已返还 " + allReturned.size() + " 个容器/工具至 ME）";
        }
        return new Outcome<S>(true, crafted, totalProduced, allReturned, msg);
    }

    private static <S> boolean rollbackDeducted(List<Extracted<S>> deducted, StorageOps<S> ops, Logger log) {
        boolean clean = true;
        for (Extracted<S> d : deducted) {
            long leftover = ops.injectModulate(d.stack, d.count);
            if (leftover > 0L) {
                clean = false;
                if (log != null) {
                    log.error("[ext.ae] CRITICAL: rollback ingredient inject leftover={}; dropping safely at bridge",
                        Long.valueOf(leftover));
                }
                ops.dropLeftoverInWorld(d.stack, leftover);
            }
        }
        return clean;
    }

    private static <S> boolean returnContainersForBatch(List<Extracted<S>> deducted, StorageOps<S> ops,
        List<S> allReturned, Logger log) {
        boolean overflow = false;
        for (Extracted<S> d : deducted) {
            for (long i = 0L; i < d.count; i++) {
                S container = ops.getContainerItemAfterCraft(d.stack);
                if (container != null) {
                    long stackSize = Math.max(1L, ops.getStackSize(container));
                    long leftover = ops.injectModulate(container, stackSize);
                    if (leftover > 0L) {
                        overflow = true;
                        if (log != null) {
                            log.error("[ext.ae] CRITICAL: container/tool inject leftover={} (size={}); dropping safely at bridge coordinates",
                                Long.valueOf(leftover), Long.valueOf(stackSize));
                        }
                        ops.dropLeftoverInWorld(container, leftover);
                    }
                    allReturned.add(container);
                }
            }
        }
        return overflow;
    }
}
