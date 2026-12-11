package com.general000.griddeck.ext.ae.bridge;

import java.util.List;
import java.util.Set;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.ae.model.AeCatalogEntry;
import com.general000.griddeck.ext.ae.model.AePatternEncodeResult;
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
        public final int slot;
        public final String key;
        public final long count;

        public SlotInput(int slot, String key, long count) {
            this.slot = slot;
            this.key = key;
            this.count = Math.max(1L, count);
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

    AePatternEncodeResult encodePatternOnMainThread(String bridgeId, String mode, List<SlotInput> inputs,
        List<SlotInput> outputs, boolean substitute, boolean beSubstitute, String destination, String interfaceId,
        String author, AssetRegistry assets);

    RemovePatternOutcome removeInterfacePatternOnMainThread(String bridgeId, String interfaceId, int slot,
        boolean clearToBlank);
}
