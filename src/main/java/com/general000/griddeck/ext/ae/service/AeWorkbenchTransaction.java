package com.general000.griddeck.ext.ae.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.Logger;

/**
 * Pure-Java atomic crafting transaction engine (zero {@code appeng.*} imports, fully unit-testable):
 * - Merges duplicate ingredients across multiple crafting slots before SIMULATE / MODULATE
 * - Pre-checks both ingredient extraction AND output/container injection space (prevents full-ME item loss)
 * - Performs explicit MODULATE mid-flight rollback if any ingredient extraction fails partway through
 * - Strictly follows Forge {@code getContainerItem} semantics (non-null returned to ME; null consumed cleanly)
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
        public final String key;
        public final S template;
        public final long perBatch;

        public IngredientReq(String key, S template, long perBatch) {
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
     * Merges duplicate slot requirements by key so multi-slot recipes (e.g. 2 iron ingots in 2 slots)
     * are accurately validated and deducted atomically.
     */
    public static <S> List<IngredientReq<S>> mergeSlotIngredients(List<IngredientReq<S>> rawSlots) {
        Map<String, IngredientReq<S>> merged = new LinkedHashMap<String, IngredientReq<S>>();
        for (IngredientReq<S> r : rawSlots) {
            if (r == null || r.key == null || r.template == null || r.perBatch <= 0L) continue;
            IngredientReq<S> existing = merged.get(r.key);
            if (existing == null) {
                merged.put(r.key, new IngredientReq<S>(r.key, r.template, r.perBatch));
            } else {
                merged.put(r.key, new IngredientReq<S>(r.key, existing.template, existing.perBatch + r.perBatch));
            }
        }
        return new ArrayList<IngredientReq<S>>(merged.values());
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

        // Phase 0: Check at least 1 batch is craftable and output fits in ME storage (SIMULATE)
        for (IngredientReq<S> req : merged) {
            long avail = ops.simulateExtract(req.template, req.perBatch);
            if (avail < req.perBatch) {
                return new Outcome<S>(false, 0, 0L, new ArrayList<S>(), "ME 存储原料不足，无法合成");
            }
        }
        if (ops.simulateInject(outputTemplate, outputPerBatch) > 0L) {
            return new Outcome<S>(false, 0, 0L, new ArrayList<S>(), "ME 存储空间不足，无法容纳合成产物（已拦截以防吞物）");
        }

        int crafted = 0;
        long totalProduced = 0L;
        List<S> allReturned = new ArrayList<S>();

        // Execute batch-by-batch so containers / GT tools returned after batch N can be reused cleanly in batch N+1,
        // and any mid-batch MODULATE failure triggers full rollback of that batch's deducted ingredients!
        for (int b = 0; b < requestedBatches; b++) {
            // Re-verify space for this batch's output
            if (ops.simulateInject(outputTemplate, outputPerBatch) > 0L) {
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
                // Rollback ALL already-deducted ingredients of this failed batch back to ME!
                boolean rollbackClean = true;
                for (Extracted<S> d : deducted) {
                    long leftover = ops.injectModulate(d.stack, d.count);
                    if (leftover > 0L) {
                        rollbackClean = false;
                        if (log != null) {
                            log.warn("[ext.ae] Rollback inject leftover={} during workbench craft abort!",
                                Long.valueOf(leftover));
                        }
                    }
                }
                if (crafted == 0) {
                    String msg = rollbackClean
                        ? "并发扣料不足，已将本次扣除的原料完整退回 ME 存储，请重试"
                        : "并发扣料失败且部分原料退回 ME 时存储已满，请检查 ME 存储空间";
                    return new Outcome<S>(false, 0, 0L, allReturned, msg);
                }
                break;
            }

            // Inject crafted output into ME
            long outLeftover = ops.injectModulate(outputTemplate, outputPerBatch);
            if (outLeftover >= outputPerBatch) {
                // Storage filled up concurrently between SIMULATE and MODULATE -> rollback ingredients!
                for (Extracted<S> d : deducted) {
                    ops.injectModulate(d.stack, d.count);
                }
                if (crafted == 0) {
                    return new Outcome<S>(false, 0, 0L, allReturned, "ME 存储已满，已回滚本次原料");
                }
                break;
            }

            // Handle container items / GT tools (strictly via getContainerItem semantics)
            for (Extracted<S> d : deducted) {
                for (long i = 0L; i < d.count; i++) {
                    S container = ops.getContainerItemAfterCraft(d.stack);
                    if (container != null) {
                        ops.injectModulate(container, 1L);
                        allReturned.add(container);
                    }
                }
            }

            crafted++;
            totalProduced += (outputPerBatch - outLeftover);
            if (outLeftover > 0L) {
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
}
