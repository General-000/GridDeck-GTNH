package com.general000.griddeck.ext.ae.bridge;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.ae.model.AeCatalogEntry;
import com.general000.griddeck.ext.ae.model.AePatternEncodeResult;
import com.general000.griddeck.ext.ae.model.AePatternInfo;
import com.general000.griddeck.ext.ae.model.AeRecipeSummary;
import com.general000.griddeck.ext.ae.model.AeTerminalAccess;
import com.general000.griddeck.ext.ae.model.AeWorkbenchCraftResult;
import com.general000.griddeck.ext.ae.model.AeWorkbenchPreview;

/**
 * Pure-Java facade for AE-3 interactive Web Crafting Terminal, Web Pattern Terminal,
 * unified item/fluid catalog search, physical terminal gating, and ME Interface pattern management.
 * Implementations are caged strictly inside {@code ext/ae/bridge/}.
 */
public interface AeWorkbenchBridge {

    final class SlotInput {
        public static final long MAX_PATTERN_SLOT_COUNT = 1_000_000_000L;

        public final int slot;
        public final String key;
        public final long count;

        public SlotInput(int slot, String key, long count) {
            this.slot = slot;
            this.key = key;
            this.count = Math.max(1L, Math.min(MAX_PATTERN_SLOT_COUNT, count));
        }
    }

    final class MeStockBrief {
        public final String key;
        public final String iconKey;
        public final long count;

        public MeStockBrief(String key, String iconKey, long count) {
            this.key = key;
            this.iconKey = iconKey;
            this.count = Math.max(0L, count);
        }
    }

    final class RemovePatternOutcome {
        public final boolean removed;
        public final boolean returnedToStorage;
        public final String message;

        public RemovePatternOutcome(boolean removed, boolean returnedToStorage, String message) {
            this.removed = removed;
            this.returnedToStorage = returnedToStorage;
            this.message = message;
        }
    }

    final class SwapOutcome {
        public final boolean swapped;
        public final String message;

        public SwapOutcome(boolean swapped, String message) {
            this.swapped = swapped;
            this.message = message;
        }
    }

    final class ExtractedPattern {
        public final boolean extracted;
        public final String nbtBase64;
        public final boolean craftable;
        public final String primaryOutputName;
        public final String primaryOutputKey;
        public final String primaryOutputIconKey;
        public final String sourceInterfaceId;
        public final String sourceInterfaceName;
        public final int sourceSlot;
        public final List<AePatternInfo.StackRef> inputs;
        public final List<AePatternInfo.StackRef> outputs;
        public final String message;

        public ExtractedPattern(boolean extracted, String nbtBase64, boolean craftable, String primaryOutputName,
            String primaryOutputKey, String primaryOutputIconKey, String sourceInterfaceId, String sourceInterfaceName,
            int sourceSlot, List<AePatternInfo.StackRef> inputs, List<AePatternInfo.StackRef> outputs, String message) {
            this.extracted = extracted;
            this.nbtBase64 = nbtBase64;
            this.craftable = craftable;
            this.primaryOutputName = primaryOutputName;
            this.primaryOutputKey = primaryOutputKey;
            this.primaryOutputIconKey = primaryOutputIconKey;
            this.sourceInterfaceId = sourceInterfaceId;
            this.sourceInterfaceName = sourceInterfaceName;
            this.sourceSlot = sourceSlot;
            this.inputs = inputs != null ? inputs : new ArrayList<AePatternInfo.StackRef>();
            this.outputs = outputs != null ? outputs : new ArrayList<AePatternInfo.StackRef>();
            this.message = message;
        }

        public static ExtractedPattern fail(String message) {
            return new ExtractedPattern(false, null, false, "", "", "", "", "", -1,
                new ArrayList<AePatternInfo.StackRef>(), new ArrayList<AePatternInfo.StackRef>(), message);
        }
    }

    final class InsertPatternOutcome {
        public final boolean inserted;
        public final int slot;
        public final String interfaceId;
        public final String interfaceName;
        public final String message;

        public InsertPatternOutcome(boolean inserted, int slot, String interfaceId, String interfaceName,
            String message) {
            this.inserted = inserted;
            this.slot = slot;
            this.interfaceId = interfaceId;
            this.interfaceName = interfaceName;
            this.message = message;
        }
    }

    boolean isAvailable();

    Set<String> probedCapabilities();

    AeTerminalAccess inspectTerminalAccessOnMainThread(String bridgeId, boolean requirePhysicalTerminal);

    AeWorkbenchPreview previewWorkbenchOnMainThread(String bridgeId, List<SlotInput> slots, AssetRegistry assets);

    AeWorkbenchCraftResult craftWorkbenchOnMainThread(String bridgeId, List<SlotInput> slots, int times,
        AssetRegistry assets);

    List<AeRecipeSummary> searchRecipesOnMainThread(String bridgeId, String query, int limit, AssetRegistry assets);

    List<AeCatalogEntry> searchCatalogOnMainThread(String bridgeId, String query, String stackType, int limit,
        AssetRegistry assets);

    void invalidateCatalogCache();

    /** True if this bridge supports cooperative sliced catalog indexing and off-main-thread search. */
    default boolean supportsOffThreadCatalogSearch() {
        return false;
    }

    /** True once the immutable recipe/catalog snapshot is built and ready for off-main-thread queries. */
    default boolean isCatalogReady() {
        return true;
    }

    /**
     * Advances lazy cooperative catalog/recipe indexing on the main thread by at most {@code maxSteps} entries.
     *
     * @return {@code true} when indexing is complete and the immutable snapshot has been published.
     */
    default boolean buildCatalogSlice(int maxSteps) {
        return true;
    }

    default java.util.Map<String, MeStockBrief> snapshotMeStockForRecipesOnMainThread(String bridgeId) {
        return java.util.Collections.emptyMap();
    }

    default List<AeCatalogEntry> readMeCatalogEntriesOnMainThread(String bridgeId, String query, String stackType,
        int limit, AssetRegistry assets) {
        return java.util.Collections.emptyList();
    }

    default List<AeRecipeSummary> searchRecipesOffThread(java.util.Map<String, MeStockBrief> meStock, String query,
        int limit, AssetRegistry assets) {
        return java.util.Collections.emptyList();
    }

    default List<AeCatalogEntry> searchCatalogOffThread(List<AeCatalogEntry> meEntries, String query, String stackType,
        int limit, AssetRegistry assets) {
        return meEntries != null ? meEntries : java.util.Collections.<AeCatalogEntry>emptyList();
    }

    AePatternEncodeResult encodePatternOnMainThread(String bridgeId, String mode, List<SlotInput> inputs,
        List<SlotInput> outputs, boolean substitute, boolean beSubstitute, String destination, String interfaceId,
        String author, AssetRegistry assets);

    RemovePatternOutcome removeInterfacePatternOnMainThread(String bridgeId, String interfaceId, int slot,
        boolean clearToBlank);

    /**
     * Overwrites an existing encoded pattern slot IN-PLACE without consuming a new blank pattern.
     */
    default AePatternEncodeResult overwritePatternInSlot(String bridgeId, String interfaceId, int slot, String mode,
        List<SlotInput> inputs, List<SlotInput> outputs, boolean allowSubstitute, boolean beSubstitute) {
        return overwritePatternInSlot(bridgeId, interfaceId, slot, mode, inputs, outputs, allowSubstitute,
            beSubstitute, null, null);
    }

    default AePatternEncodeResult overwritePatternInSlot(String bridgeId, String interfaceId, int slot, String mode,
        List<SlotInput> inputs, List<SlotInput> outputs, boolean allowSubstitute, boolean beSubstitute, String author,
        AssetRegistry assets) {
        AePatternEncodeResult r = new AePatternEncodeResult();
        r.encoded = false;
        r.message = "当前 AE2 桥接不支持原地覆写样板";
        return r;
    }

    /**
     * Atomically moves or swaps the physical ItemStack between two ME Interface pattern slots.
     */
    default SwapOutcome swapInterfacePatternSlots(String bridgeId, String srcInterfaceId, int srcSlot,
        String dstInterfaceId, int dstSlot) {
        return new SwapOutcome(false, "当前 AE2 桥接不支持接口槽位交换");
    }

    /**
     * Physically removes an encoded pattern from an interface slot and returns its Base64 compressed NBT + metadata.
     */
    default ExtractedPattern extractPatternNbtFromSlot(String bridgeId, String interfaceId, int slot) {
        return extractPatternNbtFromSlot(bridgeId, interfaceId, slot, null);
    }

    default ExtractedPattern extractPatternNbtFromSlot(String bridgeId, String interfaceId, int slot,
        AssetRegistry assets) {
        return ExtractedPattern.fail("当前 AE2 桥接不支持暂存样板提取");
    }

    /**
     * Deserializes exact ItemStack from Base64 compressed NBT and inserts into specified empty slot
     * (or first empty slot if {@code slot < 0}); returns inserted slot index or {@code -1} if full/occupied.
     */
    default InsertPatternOutcome insertPatternNbtToSlot(String bridgeId, String interfaceId, int slot,
        String nbtBase64) {
        return new InsertPatternOutcome(false, -1, interfaceId, "", "当前 AE2 桥接不支持样板写回");
    }

    /**
     * Extracts or injects an item/fluid stack on the server main thread (used by {@code ae.storage.transfer.v1}
     * for Questbook AE virtual-escrow submission and reward claiming, plus AI assistant withdraw).
     * {@code action}: {@code "extract"}, {@code "inject"}, or {@code "simulate_inject"}.
     */
    default java.util.Map<String, Object> transferStorageOnMainThread(String bridgeId, String action, String key,
        long count, String nbtBase64) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<String, Object>();
        m.put("ok", Boolean.FALSE);
        m.put("transferred", Long.valueOf(0L));
        m.put("remaining", Long.valueOf(Math.max(0L, count)));
        m.put("message", "当前 AE2 桥接不支持存储存取");
        return m;
    }
}
