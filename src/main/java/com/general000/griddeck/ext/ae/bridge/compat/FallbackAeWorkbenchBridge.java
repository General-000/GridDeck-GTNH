package com.general000.griddeck.ext.ae.bridge.compat;

import java.util.Collections;
import java.util.List;
import java.util.Set;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.ae.bridge.AeWorkbenchBridge;
import com.general000.griddeck.ext.ae.model.AeCatalogEntry;
import com.general000.griddeck.ext.ae.model.AePatternEncodeResult;
import com.general000.griddeck.ext.ae.model.AeRecipeSummary;
import com.general000.griddeck.ext.ae.model.AeTerminalAccess;
import com.general000.griddeck.ext.ae.model.AeWorkbenchCraftResult;
import com.general000.griddeck.ext.ae.model.AeWorkbenchPreview;

/**
 * Safe fallback workbench/pattern bridge when AE2 is absent or API probing fails.
 */
public final class FallbackAeWorkbenchBridge implements AeWorkbenchBridge {

    @Override
    public boolean isAvailable() {
        return false;
    }

    @Override
    public Set<String> probedCapabilities() {
        return Collections.emptySet();
    }

    @Override
    public AeTerminalAccess inspectTerminalAccessOnMainThread(String bridgeId, boolean requirePhysicalTerminal) {
        return AeTerminalAccess.evaluate(requirePhysicalTerminal, 0, 0, 0, 0, 0L);
    }

    @Override
    public AeWorkbenchPreview previewWorkbenchOnMainThread(String bridgeId, List<SlotInput> slots,
        AssetRegistry assets) {
        AeWorkbenchPreview p = new AeWorkbenchPreview();
        p.valid = false;
        p.error = "AE2 工作台桥接不可用";
        return p;
    }

    @Override
    public AeWorkbenchCraftResult craftWorkbenchOnMainThread(String bridgeId, List<SlotInput> slots, int times,
        AssetRegistry assets) {
        AeWorkbenchCraftResult r = new AeWorkbenchCraftResult();
        r.ok = false;
        r.message = "AE2 工作台桥接不可用";
        return r;
    }

    @Override
    public List<AeRecipeSummary> searchRecipesOnMainThread(String bridgeId, String query, int limit,
        AssetRegistry assets) {
        return Collections.emptyList();
    }

    @Override
    public List<AeCatalogEntry> searchCatalogOnMainThread(String bridgeId, String query, String stackType, int limit,
        AssetRegistry assets) {
        return Collections.emptyList();
    }

    @Override
    public void invalidateCatalogCache() {}

    @Override
    public AePatternEncodeResult encodePatternOnMainThread(String bridgeId, String mode, List<SlotInput> inputs,
        List<SlotInput> outputs, boolean substitute, boolean beSubstitute, String destination, String interfaceId,
        String author, AssetRegistry assets) {
        AePatternEncodeResult r = new AePatternEncodeResult();
        r.encoded = false;
        r.message = "AE2 样板编码桥接不可用";
        return r;
    }

    @Override
    public RemovePatternOutcome removeInterfacePatternOnMainThread(String bridgeId, String interfaceId, int slot,
        boolean clearToBlank) {
        return new RemovePatternOutcome(false, false, "AE2 接口桥接不可用");
    }

    @Override
    public AePatternEncodeResult overwritePatternInSlot(String bridgeId, String interfaceId, int slot, String mode,
        List<SlotInput> inputs, List<SlotInput> outputs, boolean allowSubstitute, boolean beSubstitute, String author,
        AssetRegistry assets) {
        AePatternEncodeResult r = new AePatternEncodeResult();
        r.encoded = false;
        r.message = "AE2 样板覆写桥接不可用";
        return r;
    }

    @Override
    public SwapOutcome swapInterfacePatternSlots(String bridgeId, String srcInterfaceId, int srcSlot,
        String dstInterfaceId, int dstSlot) {
        return new SwapOutcome(false, "AE2 接口槽位交换桥接不可用");
    }

    @Override
    public ExtractedPattern extractPatternNbtFromSlot(String bridgeId, String interfaceId, int slot,
        AssetRegistry assets) {
        return ExtractedPattern.fail("AE2 样板暂存提取桥接不可用");
    }

    @Override
    public InsertPatternOutcome insertPatternNbtToSlot(String bridgeId, String interfaceId, int slot,
        String nbtBase64) {
        return new InsertPatternOutcome(false, -1, interfaceId, "", "AE2 样板写回桥接不可用");
    }
}
