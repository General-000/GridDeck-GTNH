package com.general000.griddeck.ext.ae.bridge.impl;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.inventory.Container;
import net.minecraft.inventory.IInventory;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.CraftingManager;
import net.minecraft.item.crafting.IRecipe;
import net.minecraft.item.crafting.ShapedRecipes;
import net.minecraft.item.crafting.ShapelessRecipes;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.world.World;
import net.minecraftforge.fluids.Fluid;
import net.minecraftforge.fluids.FluidRegistry;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.oredict.OreDictionary;
import net.minecraftforge.oredict.ShapedOreRecipe;
import net.minecraftforge.oredict.ShapelessOreRecipe;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.core.util.ExtReflectUtil;
import com.general000.griddeck.ext.ae.bridge.AeWorkbenchBridge;
import com.general000.griddeck.ext.ae.bridge.block.AeNetworkAnchor;
import com.general000.griddeck.ext.ae.bridge.block.BridgeAnchorRegistry;
import com.general000.griddeck.ext.ae.model.AeCatalogEntry;
import com.general000.griddeck.ext.ae.model.AePatternEncodeResult;
import com.general000.griddeck.ext.ae.model.AePatternInfo;
import com.general000.griddeck.ext.ae.model.AeRecipeSummary;
import com.general000.griddeck.ext.ae.model.AeTerminalAccess;
import com.general000.griddeck.ext.ae.model.AeWorkbenchCraftResult;
import com.general000.griddeck.ext.ae.model.AeWorkbenchPreview;
import com.general000.griddeck.ext.ae.model.AeWorkbenchSlot;
import com.general000.griddeck.ext.ae.service.AeGuard;
import com.general000.griddeck.ext.ae.service.AeWorkbenchTransaction;

import appeng.api.AEApi;
import appeng.api.config.Actionable;
import appeng.api.implementations.ICraftingPatternItem;
import appeng.api.networking.IGrid;
import appeng.api.networking.IGridHost;
import appeng.api.networking.IGridNode;
import appeng.api.networking.crafting.ICraftingPatternDetails;
import appeng.api.networking.security.BaseActionSource;
import appeng.api.networking.storage.IStorageGrid;
import appeng.api.parts.ICraftingTerminal;
import appeng.api.parts.IInterfaceTerminal;
import appeng.api.parts.IPatternTerminal;
import appeng.api.parts.IPatternTerminalEx;
import appeng.api.storage.IMEMonitor;
import appeng.api.storage.data.AEStackTypeRegistry;
import appeng.api.storage.data.IAEFluidStack;
import appeng.api.storage.data.IAEItemStack;
import appeng.api.storage.data.IAEStack;
import appeng.api.storage.data.IAEStackType;
import appeng.api.util.DimensionalCoord;
import appeng.api.util.IInterfaceViewable;
import cpw.mods.fml.common.registry.GameRegistry;

/**
 * GTNH 2.9.x / 2.10 forward-compatible Web Crafting Terminal, Web Pattern Terminal,
 * unified item/fluid catalog, physical terminal gating, and ME Interface slot manager.
 * Caged strictly inside {@code ext/ae/bridge/}.
 */
public final class Ae2_9x_WorkbenchBridge implements AeWorkbenchBridge {

    private static final long MAX_PATTERN_STACK_COUNT = SlotInput.MAX_PATTERN_SLOT_COUNT;

    /** Lazy holder avoids initializing vanilla MC Container when instantiating bridge in pure-Java unit tests. */
    private static final class DummyContainerHolder {
        static final Container INSTANCE = new Container() {
            @Override
            public boolean canInteractWith(EntityPlayer player) {
                return false;
            }
        };
    }

    /** Immutable pure-Java stack descriptor used by off-main-thread recipe/catalog search. */
    private static final class IndexedStackInfo {
        final String key;
        final String iconKey;
        final String regName;
        final int meta;
        final String enName;
        final long count;

        IndexedStackInfo(String key, String iconKey, String regName, int meta, String enName, long count) {
            this.key = key;
            this.iconKey = iconKey;
            this.regName = regName;
            this.meta = meta;
            this.enName = enName;
            this.count = Math.max(1L, count);
        }
    }

    private static final class IndexedRecipe {
        final int id;
        final IndexedStackInfo output;
        final boolean shapeless;
        final List<IndexedStackInfo>[] slotCandidates;

        IndexedRecipe(int id, IndexedStackInfo output, boolean shapeless, List<IndexedStackInfo>[] slotCandidates) {
            this.id = id;
            this.output = output;
            this.shapeless = shapeless;
            this.slotCandidates = slotCandidates;
        }
    }

    private static final class IndexedCatalogItem {
        final String key;
        final String iconKey;
        final String enName;
        final String regName;
        final String modId;
        final int meta;
        final String stackType; // "item" | "fluid"
        final String unit;

        IndexedCatalogItem(String key, String iconKey, String enName, String regName, String modId, int meta,
            String stackType, String unit) {
            this.key = key;
            this.iconKey = iconKey;
            this.enName = enName;
            this.regName = regName;
            this.modId = modId;
            this.meta = meta;
            this.stackType = stackType;
            this.unit = unit;
        }
    }

    private static final class CatalogSnapshot {
        final List<IndexedRecipe> recipes;
        final List<IndexedCatalogItem> catalog;

        CatalogSnapshot(List<IndexedRecipe> recipes, List<IndexedCatalogItem> catalog) {
            this.recipes = Collections.unmodifiableList(recipes);
            this.catalog = Collections.unmodifiableList(catalog);
        }
    }

    private static final class CatalogBuildState {
        int phase = 0; // 0=recipes, 1=items, 2=fluids, 3=done
        List<IRecipe> recipes;
        int recipeIdx = 0;
        int nextRecipeId = 0;
        Iterator<?> itemIter;
        List<Fluid> fluids;
        int fluidIdx = 0;
        final List<IndexedRecipe> builtRecipes = new ArrayList<IndexedRecipe>();
        final Map<String, IndexedCatalogItem> builtCatalog = new LinkedHashMap<String, IndexedCatalogItem>();
    }

    private final boolean hasUltimatePattern;
    private final boolean hasInterfaces;
    private final Logger log;

    private final Object catalogBuildLock = new Object();
    private volatile CatalogSnapshot catalogSnapshot;
    private CatalogBuildState activeBuildState;

    public Ae2_9x_WorkbenchBridge(boolean hasUltimatePattern, boolean hasInterfaces, Logger log) {
        this.hasUltimatePattern = hasUltimatePattern;
        this.hasInterfaces = hasInterfaces;
        this.log = log;
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public Set<String> probedCapabilities() {
        Set<String> caps = new LinkedHashSet<String>();
        caps.add("ext.ae.workbench.craft");
        caps.add("ext.ae.pattern.encode");
        if (hasUltimatePattern) {
            caps.add("ext.ae.pattern.ultimate");
        }
        if (hasInterfaces) {
            caps.add("ext.ae.interfaces.manage");
            caps.add("ext.ae.pattern.buffer");
        }
        return caps;
    }

    @Override
    public AeTerminalAccess inspectTerminalAccessOnMainThread(String bridgeId, boolean requirePhysicalTerminal) {
        AeNetworkAnchor te = BridgeAnchorRegistry.get(bridgeId);
        if (te == null || !te.isBridgeActive() || te.getActiveGrid() == null) {
            return AeTerminalAccess.evaluate(requirePhysicalTerminal, 0, 0, 0, 0, 0L);
        }
        IGrid grid = te.getActiveGrid();
        int craftingOnline = 0;
        int patternOnline = 0;
        int patternExOnline = 0;
        int interfaceOnline = 0;

        for (IGridNode node : grid.getNodes()) {
            if (node == null || !node.isActive() || !node.meetsChannelRequirements()) continue;
            IGridHost host = node.getMachine();
            if (host == null) continue;
            String cls = host.getClass().getName().toLowerCase(Locale.ROOT);
            if (cls.contains("securityterminal") || cls.contains("tilesecurity")) continue;

            if (host instanceof IPatternTerminalEx || (cls.contains("patternterminal") && (cls.contains("ex") || cls.contains("fluid")))) {
                patternExOnline++;
                patternOnline++;
            } else if (host instanceof IPatternTerminal || cls.contains("patternterminal")) {
                patternOnline++;
            }
            if (host instanceof ICraftingTerminal || cls.contains("craftingterminal")) {
                craftingOnline++;
            }
            if (host instanceof IInterfaceTerminal || cls.contains("interfaceterminal")) {
                interfaceOnline++;
            }
        }

        long blankCount = getBlankPatternCount(grid);
        return AeTerminalAccess.evaluate(
            requirePhysicalTerminal, craftingOnline, patternOnline, patternExOnline, interfaceOnline, blankCount);
    }

    @Override
    public AeWorkbenchPreview previewWorkbenchOnMainThread(String bridgeId, List<SlotInput> slots,
        AssetRegistry assets) {
        AeWorkbenchPreview preview = new AeWorkbenchPreview();
        AeNetworkAnchor te = requireActiveBridge(bridgeId);
        IGrid grid = te.getActiveGrid();
        IStorageGrid sg = grid.getCache(IStorageGrid.class);
        IMEMonitor<IAEItemStack> itemMon = getItemMonitor(sg);
        World world = te.getAnchorWorld();

        InventoryCrafting inv = new InventoryCrafting(DummyContainerHolder.INSTANCE, 3, 3);
        Map<String, Integer> neededPerBatch = new LinkedHashMap<String, Integer>();
        Map<String, Long> availByKey = new HashMap<String, Long>();
        Map<String, Boolean> reusableByKey = new HashMap<String, Boolean>();

        List<SlotInput> deduped = deduplicateGridSlots(slots);
        for (int idx = 0; idx < deduped.size(); idx++) {
            SlotInput si = deduped.get(idx);
            IAEItemStack aeItem = resolveItemStack(itemMon, si.key.trim(), false);
            if (aeItem == null) continue;
            ItemStack single = aeItem.getItemStack();
            if (single == null || single.getItem() == null) continue;
            single.stackSize = 1;
            inv.setInventorySlotContents(si.slot, single);

            String canonKey = AeStackKeyUtil.buildItemKey(aeItem);
            long avail = findItemCount(itemMon, aeItem);
            availByKey.put(canonKey, Long.valueOf(avail));
            Integer prevNeed = neededPerBatch.get(canonKey);
            neededPerBatch.put(canonKey, Integer.valueOf((prevNeed != null ? prevNeed.intValue() : 0) + 1));

            AeWorkbenchSlot ws = new AeWorkbenchSlot();
            ws.slot = si.slot;
            ws.key = canonKey;
            StackMeta m = describeItemStack(single, assets);
            ws.displayName = m.displayName;
            ws.enName = m.enName;
            ws.iconKey = m.iconKey;
            ws.count = 1L;
            ws.availableInMe = avail;
            preview.resolvedSlots.add(ws);

            if (single.getItem().hasContainerItem(single)) {
                try {
                    ItemStack container = single.getItem().getContainerItem(single.copy());
                    if (container != null && container.getItem() != null) {
                        preview.containersReturned.add(toStackRef(container, assets));
                        if (container.getItem() == single.getItem()) {
                            reusableByKey.put(canonKey, Boolean.TRUE);
                        }
                    }
                } catch (Throwable t) {
                    AeGuard.warnOnce(log, "wb.previewContainer", "Item.getContainerItem failed during preview", t);
                }
            }
        }

        ItemStack out = CraftingManager.getInstance().findMatchingRecipe(inv, world);
        if (out == null || out.getItem() == null || out.stackSize <= 0) {
            preview.valid = false;
            return preview;
        }

        preview.valid = true;
        preview.output = toStackRef(out, assets);

        long maxCraft = Long.MAX_VALUE;
        for (Map.Entry<String, Integer> e : neededPerBatch.entrySet()) {
            Long aObj = availByKey.get(e.getKey());
            long avail = aObj != null ? aObj.longValue() : 0L;
            int per = e.getValue().intValue();
            if (avail < per) {
                maxCraft = 0L;
                break;
            }
            if (Boolean.TRUE.equals(reusableByKey.get(e.getKey()))) {
                maxCraft = Math.min(maxCraft, 64L);
            } else {
                maxCraft = Math.min(maxCraft, avail / per);
            }
        }
        preview.maxCraftable = (maxCraft == Long.MAX_VALUE) ? 0L : Math.min(64L, maxCraft);
        return preview;
    }

    @Override
    public AeWorkbenchCraftResult craftWorkbenchOnMainThread(String bridgeId, List<SlotInput> slots, int times,
        AssetRegistry assets) {
        AeWorkbenchCraftResult res = new AeWorkbenchCraftResult();
        final AeNetworkAnchor te = requireActiveBridge(bridgeId);
        IGrid grid = te.getActiveGrid();
        IStorageGrid sg = grid.getCache(IStorageGrid.class);
        final IMEMonitor<IAEItemStack> itemMon = getItemMonitor(sg);
        if (itemMon == null) {
            res.ok = false;
            res.message = "AE2 物品存储监控不可用";
            return res;
        }
        final World world = te.getAnchorWorld();

        InventoryCrafting inv = new InventoryCrafting(DummyContainerHolder.INSTANCE, 3, 3);
        List<AeWorkbenchTransaction.IngredientReq<IAEItemStack>> rawReqs =
            new ArrayList<AeWorkbenchTransaction.IngredientReq<IAEItemStack>>();

        // Deduplicate client slots by index 0..8 BEFORE placing into grid or ingredient requirements!
        List<SlotInput> deduped = deduplicateGridSlots(slots);
        for (int idx = 0; idx < deduped.size(); idx++) {
            SlotInput si = deduped.get(idx);
            IAEItemStack aeItem = resolveItemStack(itemMon, si.key.trim(), false);
            if (aeItem == null) {
                res.ok = false;
                res.message = "ME 存储中未找到原料: " + si.key;
                return res;
            }
            ItemStack single = aeItem.getItemStack();
            if (single == null || single.getItem() == null) continue;
            single.stackSize = 1;
            inv.setInventorySlotContents(si.slot, single);
            rawReqs.add(new AeWorkbenchTransaction.IngredientReq<IAEItemStack>(
                si.slot, AeStackKeyUtil.buildItemKey(aeItem), aeItem.copy(), 1L));
        }

        ItemStack outStack = CraftingManager.getInstance().findMatchingRecipe(inv, world);
        if (outStack == null || outStack.getItem() == null || outStack.stackSize <= 0) {
            res.ok = false;
            res.message = "当前 3×3 摆法无有效工作台配方";
            return res;
        }

        final IAEItemStack outputAe = AEApi.instance().storage().createItemStack(outStack.copy());
        final long outPerBatch = Math.max(1L, outStack.stackSize);

        AeWorkbenchTransaction.StorageOps<IAEItemStack> ops = new AeWorkbenchTransaction.StorageOps<IAEItemStack>() {
            @Override
            public long simulateExtract(IAEItemStack template, long amount) {
                IAEItemStack req = template.copy();
                req.setStackSize(amount);
                IAEItemStack ex = itemMon.extractItems(req, Actionable.SIMULATE, te.getActionSource());
                return ex != null ? ex.getStackSize() : 0L;
            }

            @Override
            public AeWorkbenchTransaction.Extracted<IAEItemStack> extractModulate(IAEItemStack template, long amount) {
                IAEItemStack req = template.copy();
                req.setStackSize(amount);
                IAEItemStack ex = itemMon.extractItems(req, Actionable.MODULATE, te.getActionSource());
                if (ex == null || ex.getStackSize() <= 0L) {
                    return new AeWorkbenchTransaction.Extracted<IAEItemStack>(null, 0L);
                }
                return new AeWorkbenchTransaction.Extracted<IAEItemStack>(ex, ex.getStackSize());
            }

            @Override
            public long simulateInject(IAEItemStack stack, long amount) {
                IAEItemStack req = stack.copy();
                req.setStackSize(amount);
                IAEItemStack rem = itemMon.injectItems(req, Actionable.SIMULATE, te.getActionSource());
                return rem != null ? rem.getStackSize() : 0L;
            }

            @Override
            public long injectModulate(IAEItemStack stack, long amount) {
                IAEItemStack req = stack.copy();
                req.setStackSize(amount);
                IAEItemStack rem = itemMon.injectItems(req, Actionable.MODULATE, te.getActionSource());
                return rem != null ? rem.getStackSize() : 0L;
            }

            @Override
            public IAEItemStack getContainerItemAfterCraft(IAEItemStack singleConsumed) {
                if (singleConsumed == null) return null;
                ItemStack raw = singleConsumed.getItemStack();
                if (raw == null || raw.getItem() == null) return null;
                ItemStack is = raw.copy();
                is.stackSize = 1;
                if (!is.getItem().hasContainerItem(is)) return null;
                try {
                    ItemStack container = is.getItem().getContainerItem(is);
                    if (container == null || container.getItem() == null || container.stackSize <= 0) {
                        return null;
                    }
                    return AEApi.instance().storage().createItemStack(container);
                } catch (Throwable t) {
                    AeGuard.warnOnce(log, "wb.craftContainer", "Item.getContainerItem failed during craft", t);
                    return null;
                }
            }

            @Override
            public long getStackSize(IAEItemStack stack) {
                return stack != null ? Math.max(1L, stack.getStackSize()) : 1L;
            }

            @Override
            public void dropLeftoverInWorld(IAEItemStack stack, long amount) {
                dropStackAtBridge(te, world, stack, amount);
            }
        };

        AeWorkbenchTransaction.Outcome<IAEItemStack> outcome = AeWorkbenchTransaction.execute(
            rawReqs, outputAe, outPerBatch, times, ops, log);

        res.ok = outcome.ok;
        res.craftedBatches = outcome.batchesCrafted;
        res.totalProduced = outcome.totalProduced;
        res.output = toStackRef(outStack, assets);
        res.message = outcome.message;
        for (IAEItemStack ret : outcome.returnedContainers) {
            if (ret != null && ret.getItemStack() != null) {
                res.returnedContainers.add(toStackRef(ret.getItemStack(), assets));
            }
        }
        return res;
    }

    private void dropStackAtBridge(AeNetworkAnchor te, World world, IAEItemStack stack, long amount) {
        if (world == null || world.isRemote || stack == null || amount <= 0L) {
            return;
        }
        ItemStack base = stack.getItemStack();
        if (base == null || base.getItem() == null) {
            return;
        }
        int maxStack = Math.max(1, base.getMaxStackSize());
        long remaining = amount;
        double dx = te.getPosX() + 0.5D;
        double dy = te.getPosY() + 1.0D;
        double dz = te.getPosZ() + 0.5D;
        while (remaining > 0L) {
            int dropCount = (int) Math.min(remaining, maxStack);
            ItemStack drop = base.copy();
            drop.stackSize = dropCount;
            try {
                EntityItem entity = new EntityItem(world, dx, dy, dz, drop);
                entity.delayBeforeCanPickup = 10;
                world.spawnEntityInWorld(entity);
            } catch (Throwable t) {
                AeGuard.warnOnce(log, "wb.dropOverflow", "Failed spawning overflow EntityItem at bridge", t);
                break;
            }
            remaining -= dropCount;
        }
    }

    /**
     * Deduplicates client-supplied crafting grid slots by index {@code 0..8} (last-write-wins),
     * matching {@link InventoryCrafting#setInventorySlotContents(int, ItemStack)}.
     */
    public static List<SlotInput> deduplicateGridSlots(List<SlotInput> slots) {
        if (slots == null || slots.isEmpty()) {
            return Collections.emptyList();
        }
        SlotInput[] bySlot = new SlotInput[9];
        for (int i = 0; i < slots.size(); i++) {
            SlotInput si = slots.get(i);
            if (si == null || si.slot < 0 || si.slot > 8 || si.key == null || si.key.trim().isEmpty()) {
                continue;
            }
            bySlot[si.slot] = si;
        }
        List<SlotInput> out = new ArrayList<SlotInput>(9);
        for (int s = 0; s < 9; s++) {
            if (bySlot[s] != null) {
                out.add(bySlot[s]);
            }
        }
        return out;
    }

    // ---- Cooperative Sliced Catalog Indexing & Off-Main-Thread Search ----

    @Override
    public boolean supportsOffThreadCatalogSearch() {
        return true;
    }

    @Override
    public boolean isCatalogReady() {
        return catalogSnapshot != null;
    }

    @Override
    @SuppressWarnings("unchecked")
    public boolean buildCatalogSlice(int maxSteps) {
        if (catalogSnapshot != null) {
            return true;
        }
        int budget = Math.max(16, maxSteps);
        synchronized (catalogBuildLock) {
            if (catalogSnapshot != null) {
                return true;
            }
            if (activeBuildState == null) {
                activeBuildState = new CatalogBuildState();
                List<IRecipe> rawRecipes = CraftingManager.getInstance().getRecipeList();
                activeBuildState.recipes = rawRecipes != null
                    ? new ArrayList<IRecipe>(rawRecipes) : Collections.<IRecipe>emptyList();
                activeBuildState.itemIter = Item.itemRegistry.iterator();
                Map<String, Fluid> fluidMap = FluidRegistry.getRegisteredFluids();
                activeBuildState.fluids = fluidMap != null
                    ? new ArrayList<Fluid>(fluidMap.values()) : Collections.<Fluid>emptyList();
            }

            CatalogBuildState st = activeBuildState;
            int processed = 0;

            while (processed < budget && st.phase < 3) {
                if (st.phase == 0) {
                    if (st.recipeIdx >= st.recipes.size()) {
                        st.phase = 1;
                        continue;
                    }
                    IRecipe recipe = st.recipes.get(st.recipeIdx++);
                    processed++;
                    if (recipe == null) continue;
                    ItemStack out = null;
                    try {
                        out = recipe.getRecipeOutput();
                    } catch (Throwable t) {
                        AeGuard.warnOnce(log, "catalog.recipeOut", "IRecipe.getRecipeOutput failed during indexing", t);
                    }
                    if (out == null || out.getItem() == null || out.stackSize <= 0) continue;
                    addCatalogItem(st.builtCatalog, out);
                    IndexedRecipe ir = extractIndexedRecipe(st.nextRecipeId++, recipe, out, st.builtCatalog);
                    if (ir != null) {
                        st.builtRecipes.add(ir);
                    }
                } else if (st.phase == 1) {
                    if (st.itemIter == null || !st.itemIter.hasNext()) {
                        st.phase = 2;
                        continue;
                    }
                    Object obj = st.itemIter.next();
                    processed++;
                    if (!(obj instanceof Item)) continue;
                    Item item = (Item) obj;
                    try {
                        addCatalogItem(st.builtCatalog, new ItemStack(item, 1, 0));
                    } catch (Throwable t) {
                        AeGuard.warnOnce(log, "catalog.itemReg", "Indexing registered item failed", t);
                    }
                } else if (st.phase == 2) {
                    if (st.fluidIdx >= st.fluids.size()) {
                        st.phase = 3;
                        break;
                    }
                    Fluid fl = st.fluids.get(st.fluidIdx++);
                    processed++;
                    if (fl == null || fl.getName() == null) continue;
                    String key = "fluid:" + fl.getName();
                    if (st.builtCatalog.containsKey(key)) continue;
                    String enName = "";
                    try {
                        enName = AeStackKeyUtil.stripColor(fl.getLocalizedName(new FluidStack(fl, 1000)));
                    } catch (Throwable t) {
                        AeGuard.warnOnce(log, "catalog.fluidName", "Fluid.getLocalizedName failed during indexing", t);
                    }
                    if (enName == null || enName.isEmpty()) enName = fl.getName();
                    st.builtCatalog.put(key, new IndexedCatalogItem(
                        key, key, enName, fl.getName(), "fluid", 0, "fluid", "mB"));
                }
            }

            if (st.phase >= 3) {
                CatalogSnapshot published = new CatalogSnapshot(
                    st.builtRecipes, new ArrayList<IndexedCatalogItem>(st.builtCatalog.values()));
                this.catalogSnapshot = published;
                this.activeBuildState = null;
                if (log != null) {
                    log.info("[ext.ae] Indexed {} crafting recipes and {} catalog entries (static cache; OP catalog.reload to refresh).",
                        Integer.valueOf(published.recipes.size()), Integer.valueOf(published.catalog.size()));
                }
                return true;
            }
            return false;
        }
    }

    private void ensureCatalogBuiltBlocking() {
        while (!buildCatalogSlice(Integer.MAX_VALUE / 4)) {
            // Finishes in single pass when called directly via legacy main-thread API
        }
    }

    @Override
    public Map<String, MeStockBrief> snapshotMeStockForRecipesOnMainThread(String bridgeId) {
        Map<String, MeStockBrief> map = new HashMap<String, MeStockBrief>();
        AeNetworkAnchor te = BridgeAnchorRegistry.get(bridgeId);
        IGrid grid = (te != null && te.isBridgeActive()) ? te.getActiveGrid() : null;
        IStorageGrid sg = grid != null ? grid.getCache(IStorageGrid.class) : null;
        IMEMonitor<IAEItemStack> mon = getItemMonitor(sg);
        if (mon == null || mon.getStorageList() == null) {
            return map;
        }
        for (IAEItemStack st : mon.getStorageList()) {
            if (st == null || st.getStackSize() <= 0L) continue;
            ItemStack is = st.getItemStack();
            if (is == null || is.getItem() == null) continue;
            String ik = AeStackKeyUtil.buildIconKey(is);
            MeStockBrief prev = map.get(ik);
            if (prev == null || st.getStackSize() > prev.count) {
                map.put(ik, new MeStockBrief(AeStackKeyUtil.buildItemKey(st), ik, st.getStackSize()));
            }
        }
        return map;
    }

    @Override
    public List<AeCatalogEntry> readMeCatalogEntriesOnMainThread(String bridgeId, String query, String stackType,
        int limit, AssetRegistry assets) {
        int cap = Math.max(1, Math.min(80, limit <= 0 ? 40 : limit));
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        String wantType = (stackType == null || stackType.trim().isEmpty())
            ? "all" : stackType.trim().toLowerCase(Locale.ROOT);
        Map<String, AeCatalogEntry> found = new LinkedHashMap<String, AeCatalogEntry>();

        AeNetworkAnchor te = BridgeAnchorRegistry.get(bridgeId);
        IGrid grid = (te != null && te.isBridgeActive()) ? te.getActiveGrid() : null;
        IStorageGrid sg = grid != null ? grid.getCache(IStorageGrid.class) : null;
        if (sg != null) {
            for (IAEStackType<?> st : AEStackTypeRegistry.getSortedTypes()) {
                if (st == null) continue;
                String tid = AeStackKeyUtil.normalizeTypeId(st.getId());
                if (!"all".equals(wantType) && !wantType.equals(tid)) continue;
                IMEMonitor<?> mon = sg.getMEMonitor(st);
                if (mon == null || mon.getStorageList() == null) continue;
                for (Object obj : mon.getStorageList()) {
                    if (!(obj instanceof IAEStack)) continue;
                    IAEStack<?> stack = (IAEStack<?>) obj;
                    if (stack.getStackSize() <= 0L) continue;
                    AeCatalogEntry ce = catalogFromAeStack(stack, tid, assets);
                    if (ce == null) continue;
                    if (!q.isEmpty() && !matchesCatalogQuery(ce, q)) continue;
                    found.put(ce.key, ce);
                    if (found.size() >= cap) break;
                }
                if (found.size() >= cap) break;
            }
        }
        return new ArrayList<AeCatalogEntry>(found.values());
    }

    @Override
    public List<AeRecipeSummary> searchRecipesOffThread(Map<String, MeStockBrief> meStock, String query, int limit,
        AssetRegistry assets) {
        CatalogSnapshot snap = catalogSnapshot;
        if (snap == null) {
            return Collections.emptyList();
        }
        int cap = Math.max(1, Math.min(60, limit <= 0 ? 30 : limit));
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        Map<String, MeStockBrief> stockMap = meStock != null ? meStock : Collections.<String, MeStockBrief>emptyMap();

        List<AeRecipeSummary> matches = new ArrayList<AeRecipeSummary>();
        for (int rIdx = 0; rIdx < snap.recipes.size(); rIdx++) {
            IndexedRecipe ir = snap.recipes.get(rIdx);
            String zhName = (assets != null && ir.output.iconKey != null) ? assets.getLocalizedName(ir.output.iconKey) : null;
            String displayName = (zhName != null && !zhName.isEmpty()) ? zhName : ir.output.enName;
            if (!q.isEmpty()) {
                boolean hit = containsLower(displayName, q)
                    || containsLower(ir.output.enName, q)
                    || containsLower(ir.output.regName, q);
                if (!hit) continue;
            }

            AeRecipeSummary sum = new AeRecipeSummary();
            sum.recipeId = ir.id;
            sum.shapeless = ir.shapeless;
            sum.output = toStackRefFromIndexed(ir.output, assets);

            boolean allInStock = true;
            Map<String, Integer> neededMap = new HashMap<String, Integer>();
            for (int slot = 0; slot < 9; slot++) {
                List<IndexedStackInfo> cands = ir.slotCandidates[slot];
                if (cands == null || cands.isEmpty()) continue;

                IndexedStackInfo chosen = cands.get(0);
                long bestAvail = 0L;
                String chosenKey = chosen.key;
                for (int ci = 0; ci < cands.size(); ci++) {
                    IndexedStackInfo cand = cands.get(ci);
                    MeStockBrief inMe = stockMap.get(cand.iconKey);
                    if (inMe != null && inMe.count > bestAvail) {
                        bestAvail = inMe.count;
                        chosen = cand;
                        chosenKey = inMe.key;
                    }
                }

                AeWorkbenchSlot ws = new AeWorkbenchSlot();
                ws.slot = slot;
                ws.key = chosenKey;
                String slotZh = resolveLocalizedOffThread(chosen.iconKey, "item", chosen.regName, chosen.meta, assets);
                ws.displayName = (slotZh != null && !slotZh.isEmpty()) ? slotZh : chosen.enName;
                ws.enName = chosen.enName;
                ws.iconKey = chosen.iconKey;
                ws.count = 1L;
                ws.availableInMe = bestAvail;
                sum.grid.add(ws);

                Integer prevNeed = neededMap.get(chosenKey);
                int nextNeed = (prevNeed != null ? prevNeed.intValue() : 0) + 1;
                neededMap.put(chosenKey, Integer.valueOf(nextNeed));
                if (bestAvail < nextNeed) {
                    allInStock = false;
                }
            }
            sum.craftableInMe = allInStock && !sum.grid.isEmpty();
            matches.add(sum);
            if (matches.size() >= cap * 3) {
                break;
            }
        }

        Collections.sort(matches, new Comparator<AeRecipeSummary>() {
            @Override
            public int compare(AeRecipeSummary a, AeRecipeSummary b) {
                if (a.craftableInMe != b.craftableInMe) return a.craftableInMe ? -1 : 1;
                return AeStackKeyUtil.safeString(a.output != null ? a.output.displayName : "")
                    .compareToIgnoreCase(AeStackKeyUtil.safeString(b.output != null ? b.output.displayName : ""));
            }
        });
        return matches.size() > cap ? new ArrayList<AeRecipeSummary>(matches.subList(0, cap)) : matches;
    }

    @Override
    public List<AeCatalogEntry> searchCatalogOffThread(List<AeCatalogEntry> meEntries, String query, String stackType,
        int limit, AssetRegistry assets) {
        int cap = Math.max(1, Math.min(80, limit <= 0 ? 40 : limit));
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        String wantType = (stackType == null || stackType.trim().isEmpty())
            ? "all" : stackType.trim().toLowerCase(Locale.ROOT);

        Map<String, AeCatalogEntry> merged = new LinkedHashMap<String, AeCatalogEntry>();
        if (meEntries != null) {
            for (int i = 0; i < meEntries.size() && merged.size() < cap; i++) {
                AeCatalogEntry ce = meEntries.get(i);
                if (ce != null && ce.key != null) {
                    merged.put(ce.key, ce);
                }
            }
        }

        CatalogSnapshot snap = catalogSnapshot;
        if (snap != null && merged.size() < cap) {
            List<IndexedCatalogItem> global = snap.catalog;
            for (int i = 0; i < global.size() && merged.size() < cap; i++) {
                IndexedCatalogItem ci = global.get(i);
                if (!"all".equals(wantType) && !wantType.equals(ci.stackType)) continue;
                if (merged.containsKey(ci.key)) continue;
                String zh = (assets != null && ci.iconKey != null) ? assets.getLocalizedName(ci.iconKey) : null;
                String disp = (zh != null && !zh.isEmpty()) ? zh : ci.enName;
                if (!q.isEmpty() && !containsLower(disp, q) && !containsLower(ci.enName, q)
                    && !containsLower(ci.regName, q) && !containsLower(ci.modId, q)) {
                    continue;
                }
                if (assets != null && ci.iconKey != null && ci.regName != null) {
                    String kind = "fluid".equals(ci.stackType) ? "fluid" : "item";
                    assets.registerIconDescriptor(ci.iconKey, kind, ci.regName, ci.meta);
                    if (zh == null || zh.isEmpty()) {
                        assets.requestLocalizedName(ci.iconKey, kind, ci.regName, ci.meta);
                    }
                }
                AeCatalogEntry ce = new AeCatalogEntry();
                ce.key = ci.key;
                ce.iconKey = ci.iconKey;
                ce.displayName = disp;
                ce.enName = ci.enName;
                ce.modId = ci.modId;
                ce.regName = ci.regName;
                ce.meta = ci.meta;
                ce.stackType = ci.stackType;
                ce.unit = ci.unit;
                ce.inStock = 0L;
                merged.put(ce.key, ce);
            }
        }
        return new ArrayList<AeCatalogEntry>(merged.values());
    }

    @Override
    public List<AeRecipeSummary> searchRecipesOnMainThread(String bridgeId, String query, int limit,
        AssetRegistry assets) {
        ensureCatalogBuiltBlocking();
        Map<String, MeStockBrief> stock = snapshotMeStockForRecipesOnMainThread(bridgeId);
        return searchRecipesOffThread(stock, query, limit, assets);
    }

    @Override
    public List<AeCatalogEntry> searchCatalogOnMainThread(String bridgeId, String query, String stackType, int limit,
        AssetRegistry assets) {
        ensureCatalogBuiltBlocking();
        List<AeCatalogEntry> meEntries = readMeCatalogEntriesOnMainThread(bridgeId, query, stackType, limit, assets);
        return searchCatalogOffThread(meEntries, query, stackType, limit, assets);
    }

    @Override
    public void invalidateCatalogCache() {
        synchronized (catalogBuildLock) {
            this.catalogSnapshot = null;
            this.activeBuildState = null;
        }
    }

    // ---- Pattern Encoding, Overwrite, Swap, Stash/Pop ----

    @Override
    public AePatternEncodeResult encodePatternOnMainThread(String bridgeId, String mode, List<SlotInput> inputs,
        List<SlotInput> outputs, boolean substitute, boolean beSubstitute, String destination, String interfaceId,
        String author, AssetRegistry assets) {
        AePatternEncodeResult res = new AePatternEncodeResult();
        AeNetworkAnchor te = requireActiveBridge(bridgeId);
        IGrid grid = te.getActiveGrid();
        IStorageGrid sg = grid.getCache(IStorageGrid.class);
        IMEMonitor<IAEItemStack> itemMon = getItemMonitor(sg);
        World world = te.getAnchorWorld();
        if (itemMon == null) {
            res.encoded = false;
            res.message = "AE2 物品存储不可用";
            return res;
        }

        boolean toInterface = "interface".equalsIgnoreCase(destination);

        // 1. Build and self-validate encoded pattern via shared helper BEFORE deducting any Blank Pattern!
        BuiltPattern built = buildValidatedPatternStack(
            sg, itemMon, world, mode, inputs, outputs, substitute, beSubstitute, author);
        if (built.stack == null) {
            res.encoded = false;
            res.message = built.error;
            return res;
        }
        ItemStack encodedStack = built.stack;

        // 2. Validate target ME interface & valid empty slot BEFORE deducting any Blank Pattern!
        IInterfaceViewable targetIv = null;
        IInventory targetInv = null;
        int targetFreeSlot = -1;
        String targetIvName = "";
        if (toInterface) {
            if (!hasInterfaces) {
                res.encoded = false;
                res.message = "当前服务端不支持 ME 接口样板写入";
                return res;
            }
            targetIv = findInterfaceById(grid, interfaceId);
            if (targetIv == null) {
                res.encoded = false;
                res.message = "未找到指定的 ME 接口或样板总线: " + interfaceId;
                return res;
            }
            targetInv = targetIv.getPatterns();
            if (targetInv == null) {
                res.encoded = false;
                res.message = "目标 ME 接口不支持写入样板";
                return res;
            }
            targetFreeSlot = findFirstEmptySlot(targetInv, encodedStack);
            if (targetFreeSlot < 0) {
                res.encoded = false;
                res.message = "目标 ME 接口已满或槽位不接受该类型样板";
                return res;
            }
            targetIvName = AeStackKeyUtil.stripColor(AeStackKeyUtil.safeString(targetIv.getName()));
            if (targetIvName.isEmpty()) targetIvName = "ME 接口";
        }

        // 3. Verify storage destination space if saving to ME storage
        IAEItemStack encodedAe = AEApi.instance().storage().createItemStack(encodedStack.copy());
        if (!toInterface) {
            IAEItemStack simRem = itemMon.injectItems(encodedAe.copy(), Actionable.SIMULATE, te.getActionSource());
            if (simRem != null && simRem.getStackSize() > 0L) {
                res.encoded = false;
                res.message = "ME 存储空间不足，无法存入编码后的样板";
                return res;
            }
        }

        // 4. Deduct 1 Blank Pattern from ME storage atomically
        ItemStack blankStack = AEApi.instance().definitions().materials().blankPattern().maybeStack(1).orNull();
        if (blankStack == null) {
            res.encoded = false;
            res.message = "无法定位 AE2 空白样板物品定义";
            return res;
        }
        IAEItemStack blankReq = AEApi.instance().storage().createItemStack(blankStack);
        blankReq.setStackSize(1L);
        IAEItemStack extractedBlank = itemMon.extractItems(blankReq, Actionable.MODULATE, te.getActionSource());
        if (extractedBlank == null || extractedBlank.getStackSize() < 1L) {
            res.encoded = false;
            res.blankPatternsRemaining = getBlankPatternCount(grid);
            res.message = "ME 存储中缺少空白样板（Blank Pattern），请先放入空白样板";
            return res;
        }

        // 5. Deliver encoded pattern to target interface OR ME storage (with post-write verification & refund guard)
        if (toInterface) {
            if (targetInv.getStackInSlot(targetFreeSlot) != null
                || !targetInv.isItemValidForSlot(targetFreeSlot, encodedStack)) {
                targetFreeSlot = findFirstEmptySlot(targetInv, encodedStack);
            }
            if (targetFreeSlot >= 0) {
                targetInv.setInventorySlotContents(targetFreeSlot, encodedStack);
                targetInv.markDirty();
                if (targetInv.getStackInSlot(targetFreeSlot) != null) {
                    res.encoded = true;
                    res.destination = "interface";
                    res.interfaceId = interfaceId;
                    res.interfaceName = targetIvName;
                    res.slot = targetFreeSlot;
                    res.blankPatternsRemaining = getBlankPatternCount(grid);
                    res.message = "已编码并直接塞入「" + targetIvName + "」槽位 #" + targetFreeSlot;
                    return res;
                }
            }
            // Fallback: target interface filled/rejected -> inject encoded pattern into ME (or refund blank)
            IAEItemStack fallbackRem = itemMon.injectItems(encodedAe.copy(), Actionable.MODULATE, te.getActionSource());
            if (fallbackRem == null || fallbackRem.getStackSize() == 0L) {
                res.encoded = true;
                res.destination = "storage";
                res.blankPatternsRemaining = getBlankPatternCount(grid);
                res.message = "目标接口槽位不可用，已自动将编码样板存入 ME 存储";
                return res;
            }
            itemMon.injectItems(blankReq.copy(), Actionable.MODULATE, te.getActionSource());
            res.encoded = false;
            res.blankPatternsRemaining = getBlankPatternCount(grid);
            res.message = "目标接口拒绝写入且 ME 存储已满，已退回空白样板";
            return res;
        } else {
            IAEItemStack rem = itemMon.injectItems(encodedAe.copy(), Actionable.MODULATE, te.getActionSource());
            if (rem != null && rem.getStackSize() > 0L) {
                itemMon.injectItems(blankReq.copy(), Actionable.MODULATE, te.getActionSource());
                res.encoded = false;
                res.blankPatternsRemaining = getBlankPatternCount(grid);
                res.message = "ME 存储已满，已退回空白样板";
                return res;
            }
            res.encoded = true;
            res.destination = "storage";
            res.blankPatternsRemaining = getBlankPatternCount(grid);
            res.message = "样板编码成功，已存入 ME 存储";
            return res;
        }
    }

    @Override
    public RemovePatternOutcome removeInterfacePatternOnMainThread(String bridgeId, String interfaceId, int slot,
        boolean clearToBlank) {
        AeNetworkAnchor te = requireActiveBridge(bridgeId);
        IGrid grid = te.getActiveGrid();
        IStorageGrid sg = grid.getCache(IStorageGrid.class);
        IMEMonitor<IAEItemStack> itemMon = getItemMonitor(sg);
        if (itemMon == null) {
            return new RemovePatternOutcome(false, false, "AE2 物品存储不可用");
        }
        IInterfaceViewable iv = findInterfaceById(grid, interfaceId);
        if (iv == null) {
            return new RemovePatternOutcome(false, false, "未找到指定的 ME 接口: " + interfaceId);
        }
        IInventory inv = iv.getPatterns();
        if (inv == null || slot < 0 || slot >= inv.getSizeInventory()) {
            return new RemovePatternOutcome(false, false, "槽位编号无效: " + slot);
        }
        ItemStack existing = inv.getStackInSlot(slot);
        if (existing == null || !(existing.getItem() instanceof ICraftingPatternItem)) {
            return new RemovePatternOutcome(false, false, "该槽位当前没有编码样板");
        }

        ItemStack toReturn;
        if (clearToBlank) {
            toReturn = AEApi.instance().definitions().materials().blankPattern().maybeStack(1).orNull();
            if (toReturn == null) {
                return new RemovePatternOutcome(false, false, "无法构造空白样板物品");
            }
        } else {
            toReturn = existing.copy();
            toReturn.stackSize = 1;
        }

        IAEItemStack retAe = AEApi.instance().storage().createItemStack(toReturn);
        IAEItemStack simRem = itemMon.injectItems(retAe.copy(), Actionable.SIMULATE, te.getActionSource());
        if (simRem != null && simRem.getStackSize() > 0L) {
            return new RemovePatternOutcome(false, false, "ME 存储空间不足，无法回收该样板（已拦截以防吞样板）");
        }

        inv.setInventorySlotContents(slot, null);
        inv.markDirty();
        IAEItemStack rem = itemMon.injectItems(retAe.copy(), Actionable.MODULATE, te.getActionSource());
        if (rem != null && rem.getStackSize() > 0L) {
            inv.setInventorySlotContents(slot, existing);
            inv.markDirty();
            return new RemovePatternOutcome(false, false, "ME 存储并发写满，已将样板还原回原接口槽位");
        }
        return new RemovePatternOutcome(
            true,
            true,
            clearToBlank ? "已洗白为空白样板并存入 ME 存储" : "已将样板移出并存入 ME 存储");
    }

    @Override
    public AePatternEncodeResult overwritePatternInSlot(String bridgeId, String interfaceId, int slot, String mode,
        List<SlotInput> inputs, List<SlotInput> outputs, boolean allowSubstitute, boolean beSubstitute, String author,
        AssetRegistry assets) {
        AePatternEncodeResult res = new AePatternEncodeResult();
        if (!hasInterfaces) {
            res.encoded = false;
            res.message = "当前服务端不支持 ME 接口样板写入";
            return res;
        }
        AeNetworkAnchor te = requireActiveBridge(bridgeId);
        IGrid grid = te.getActiveGrid();
        IStorageGrid sg = grid.getCache(IStorageGrid.class);
        IMEMonitor<IAEItemStack> itemMon = getItemMonitor(sg);
        World world = te.getAnchorWorld();
        if (itemMon == null) {
            res.encoded = false;
            res.message = "AE2 物品存储不可用";
            return res;
        }

        IInterfaceViewable targetIv = findInterfaceById(grid, interfaceId);
        if (targetIv == null) {
            res.encoded = false;
            res.message = "未找到指定的 ME 接口或样板总线: " + interfaceId;
            return res;
        }
        IInventory targetInv = targetIv.getPatterns();
        if (targetInv == null || slot < 0 || slot >= targetInv.getSizeInventory()) {
            res.encoded = false;
            res.message = "槽位编号无效: " + slot;
            return res;
        }
        ItemStack existing = targetInv.getStackInSlot(slot);
        if (existing == null || !(existing.getItem() instanceof ICraftingPatternItem)) {
            res.encoded = false;
            res.message = "该槽位当前没有已编码样板，原地覆写已拦截（不会凭空生成样板）";
            return res;
        }

        String targetIvName = AeStackKeyUtil.stripColor(AeStackKeyUtil.safeString(targetIv.getName()));
        if (targetIvName.isEmpty()) targetIvName = "ME 接口";

        BuiltPattern built = buildValidatedPatternStack(
            sg, itemMon, world, mode, inputs, outputs, allowSubstitute, beSubstitute, author);
        if (built.stack == null) {
            res.encoded = false;
            res.message = built.error;
            return res;
        }

        if (!targetInv.isItemValidForSlot(slot, built.stack)) {
            res.encoded = false;
            res.message = "目标 ME 接口槽位不接受该类型的样板，已拦截覆写";
            return res;
        }

        // Overwrite existing pattern slot IN-PLACE with post-write verification & restore on rejection!
        ItemStack backup = existing.copy();
        targetInv.setInventorySlotContents(slot, built.stack);
        targetInv.markDirty();
        if (targetInv.getStackInSlot(slot) == null) {
            targetInv.setInventorySlotContents(slot, backup);
            targetInv.markDirty();
            res.encoded = false;
            res.message = "目标 ME 接口拒绝了覆写样板，已自动还原原样板";
            return res;
        }

        res.encoded = true;
        res.destination = "interface";
        res.interfaceId = interfaceId;
        res.interfaceName = targetIvName;
        res.slot = slot;
        res.blankPatternsRemaining = getBlankPatternCount(grid);
        res.message = "已原地覆写「" + targetIvName + "」槽位 #" + slot + "（未消耗新空白样板）";
        return res;
    }

    @Override
    public SwapOutcome swapInterfacePatternSlots(String bridgeId, String srcInterfaceId, int srcSlot,
        String dstInterfaceId, int dstSlot) {
        if (!hasInterfaces) {
            return new SwapOutcome(false, "当前服务端不支持 ME 接口样板管理");
        }
        AeNetworkAnchor te = requireActiveBridge(bridgeId);
        IGrid grid = te.getActiveGrid();

        IInterfaceViewable srcIv = findInterfaceById(grid, srcInterfaceId);
        if (srcIv == null) {
            return new SwapOutcome(false, "未找到源 ME 接口: " + srcInterfaceId);
        }
        IInterfaceViewable dstIv = findInterfaceById(grid, dstInterfaceId);
        if (dstIv == null) {
            return new SwapOutcome(false, "未找到目标 ME 接口: " + dstInterfaceId);
        }
        IInventory srcInv = srcIv.getPatterns();
        IInventory dstInv = dstIv.getPatterns();
        if (srcInv == null || srcSlot < 0 || srcSlot >= srcInv.getSizeInventory()) {
            return new SwapOutcome(false, "源槽位编号无效: " + srcSlot);
        }
        if (dstInv == null || dstSlot < 0 || dstSlot >= dstInv.getSizeInventory()) {
            return new SwapOutcome(false, "目标槽位编号无效: " + dstSlot);
        }
        if (srcInv == dstInv && srcSlot == dstSlot) {
            return new SwapOutcome(true, "源与目标槽位相同，无需变更");
        }

        ItemStack srcStack = srcInv.getStackInSlot(srcSlot);
        ItemStack dstStack = dstInv.getStackInSlot(dstSlot);
        if (srcStack == null && dstStack == null) {
            return new SwapOutcome(false, "源槽位与目标槽位均为空");
        }
        if (srcStack != null && !(srcStack.getItem() instanceof ICraftingPatternItem)) {
            return new SwapOutcome(false, "源槽位物品不是有效的编码样板");
        }
        if (dstStack != null && !(dstStack.getItem() instanceof ICraftingPatternItem)) {
            return new SwapOutcome(false, "目标槽位物品不是有效的编码样板");
        }

        ItemStack srcCopy = srcStack != null ? srcStack.copy() : null;
        ItemStack dstCopy = dstStack != null ? dstStack.copy() : null;
        if (srcCopy != null && !dstInv.isItemValidForSlot(dstSlot, srcCopy)) {
            return new SwapOutcome(false, "目标槽位不接受源样板类型");
        }
        if (dstCopy != null && !srcInv.isItemValidForSlot(srcSlot, dstCopy)) {
            return new SwapOutcome(false, "源槽位不接受目标样板类型");
        }

        srcInv.setInventorySlotContents(srcSlot, dstCopy);
        dstInv.setInventorySlotContents(dstSlot, srcCopy);
        // Post-write verification
        boolean dstOk = (srcCopy == null) || (dstInv.getStackInSlot(dstSlot) != null);
        boolean srcOk = (dstCopy == null) || (srcInv.getStackInSlot(srcSlot) != null);
        if (!dstOk || !srcOk) {
            srcInv.setInventorySlotContents(srcSlot, srcCopy);
            dstInv.setInventorySlotContents(dstSlot, dstCopy);
            srcInv.markDirty();
            if (dstInv != srcInv) dstInv.markDirty();
            return new SwapOutcome(false, "接口槽位拒绝了样板交换，已回滚原样板");
        }
        srcInv.markDirty();
        if (dstInv != srcInv) {
            dstInv.markDirty();
        }
        return new SwapOutcome(true, dstCopy == null ? "样板已移动至目标槽位" : "两个槽位的样板已完成对调");
    }

    @Override
    public ExtractedPattern extractPatternNbtFromSlot(String bridgeId, String interfaceId, int slot,
        AssetRegistry assets) {
        if (!hasInterfaces) {
            return ExtractedPattern.fail("当前服务端不支持 ME 接口样板管理");
        }
        AeNetworkAnchor te = requireActiveBridge(bridgeId);
        IGrid grid = te.getActiveGrid();
        World world = te.getAnchorWorld();

        IInterfaceViewable iv = findInterfaceById(grid, interfaceId);
        if (iv == null) {
            return ExtractedPattern.fail("未找到指定的 ME 接口: " + interfaceId);
        }
        IInventory inv = iv.getPatterns();
        if (inv == null || slot < 0 || slot >= inv.getSizeInventory()) {
            return ExtractedPattern.fail("槽位编号无效: " + slot);
        }
        ItemStack existing = inv.getStackInSlot(slot);
        if (existing == null || !(existing.getItem() instanceof ICraftingPatternItem)) {
            return ExtractedPattern.fail("该槽位当前没有已编码样板");
        }

        String ivName = AeStackKeyUtil.stripColor(AeStackKeyUtil.safeString(iv.getName()));
        if (ivName.isEmpty()) ivName = "ME 接口";

        // 1. Serialize exact ItemStack to Base64 GZIP-compressed NBT and verify round-trip BEFORE mutating world!
        String b64;
        try {
            ItemStack single = existing.copy();
            single.stackSize = 1;
            NBTTagCompound tag = new NBTTagCompound();
            single.writeToNBT(tag);
            byte[] compressed = CompressedStreamTools.compress(tag);
            if (compressed == null || compressed.length == 0) {
                return ExtractedPattern.fail("样板 NBT 压缩失败");
            }
            NBTTagCompound verifyTag = CompressedStreamTools.readCompressed(new ByteArrayInputStream(compressed));
            ItemStack verifyStack = ItemStack.loadItemStackFromNBT(verifyTag);
            if (verifyStack == null || !(verifyStack.getItem() instanceof ICraftingPatternItem)) {
                return ExtractedPattern.fail("样板 NBT 往返校验失败，已中止提取以防丢失");
            }
            b64 = Base64.getEncoder().encodeToString(compressed);
        } catch (Exception e) {
            return ExtractedPattern.fail("样板序列化失败: " + e.getMessage());
        }

        // 2. Inspect pattern summary metadata
        boolean craftable = false;
        List<AePatternInfo.StackRef> inputs = new ArrayList<AePatternInfo.StackRef>();
        List<AePatternInfo.StackRef> outputs = new ArrayList<AePatternInfo.StackRef>();
        String primaryName = "";
        String primaryKey = "";
        String primaryIconKey = "";
        try {
            ICraftingPatternDetails details = ((ICraftingPatternItem) existing.getItem())
                .getPatternForItem(existing, world);
            if (details != null) {
                craftable = details.isCraftable();
                IAEStack<?>[] outs = details.getCondensedAEOutputs();
                if (outs != null) {
                    for (IAEStack<?> o : outs) {
                        if (o == null) continue;
                        AePatternInfo.StackRef ref = toPatternStackRef(o, assets);
                        if (ref != null) outputs.add(ref);
                    }
                }
                IAEStack<?>[] ins = details.getCondensedAEInputs();
                if (ins != null) {
                    for (IAEStack<?> in : ins) {
                        if (in == null) continue;
                        AePatternInfo.StackRef ref = toPatternStackRef(in, assets);
                        if (ref != null) inputs.add(ref);
                    }
                }
            }
        } catch (Throwable t) {
            AeGuard.warnOnce(log, "wb.extractMeta", "Inspecting pattern details during stash failed", t);
        }

        if (!outputs.isEmpty()) {
            AePatternInfo.StackRef p = outputs.get(0);
            primaryName = p.displayName != null ? p.displayName : "";
            primaryKey = p.key != null ? p.key : "";
            primaryIconKey = p.iconKey != null ? p.iconKey : "";
        }
        if (primaryName.isEmpty()) {
            try {
                primaryName = AeStackKeyUtil.stripColor(existing.getDisplayName());
            } catch (Throwable t) {
                AeGuard.warnOnce(log, "wb.extractDisp", "Pattern displayName lookup failed", t);
            }
        }

        // 3. Physically remove from ME interface slot
        inv.setInventorySlotContents(slot, null);
        inv.markDirty();

        return new ExtractedPattern(true, b64, craftable, primaryName, primaryKey, primaryIconKey,
            interfaceId, ivName, slot, inputs, outputs, "已将样板移入物理暂存区");
    }

    @Override
    public InsertPatternOutcome insertPatternNbtToSlot(String bridgeId, String interfaceId, int slot,
        String nbtBase64) {
        if (!hasInterfaces) {
            return new InsertPatternOutcome(false, -1, interfaceId, "", "当前服务端不支持 ME 接口样板管理");
        }
        if (nbtBase64 == null || nbtBase64.trim().isEmpty()) {
            return new InsertPatternOutcome(false, -1, interfaceId, "", "样板 NBT 数据为空");
        }
        ItemStack restored;
        try {
            byte[] compressed = Base64.getDecoder().decode(nbtBase64.trim());
            NBTTagCompound tag = CompressedStreamTools.readCompressed(new ByteArrayInputStream(compressed));
            restored = ItemStack.loadItemStackFromNBT(tag);
        } catch (Exception e) {
            return new InsertPatternOutcome(false, -1, interfaceId, "", "样板 NBT 反序列化失败: " + e.getMessage());
        }
        if (restored == null || !(restored.getItem() instanceof ICraftingPatternItem)) {
            return new InsertPatternOutcome(false, -1, interfaceId, "", "反序列化结果不是有效的 AE2 编码样板");
        }
        restored.stackSize = 1;

        AeNetworkAnchor te = requireActiveBridge(bridgeId);
        IGrid grid = te.getActiveGrid();
        IInterfaceViewable iv = findInterfaceById(grid, interfaceId);
        if (iv == null) {
            return new InsertPatternOutcome(false, -1, interfaceId, "", "未找到指定的 ME 接口: " + interfaceId);
        }
        IInventory inv = iv.getPatterns();
        if (inv == null) {
            return new InsertPatternOutcome(false, -1, interfaceId, "", "目标 ME 接口不支持写入样板");
        }
        String ivName = AeStackKeyUtil.stripColor(AeStackKeyUtil.safeString(iv.getName()));
        if (ivName.isEmpty()) ivName = "ME 接口";

        int targetSlot;
        if (slot >= 0) {
            if (slot >= inv.getSizeInventory()) {
                return new InsertPatternOutcome(false, -1, interfaceId, ivName, "目标槽位越界: " + slot);
            }
            if (inv.getStackInSlot(slot) != null) {
                return new InsertPatternOutcome(false, -1, interfaceId, ivName, "目标槽位 #" + slot + " 已被占用");
            }
            if (!inv.isItemValidForSlot(slot, restored)) {
                return new InsertPatternOutcome(false, -1, interfaceId, ivName, "目标槽位 #" + slot + " 不接受该样板");
            }
            targetSlot = slot;
        } else {
            targetSlot = findFirstEmptySlot(inv, restored);
            if (targetSlot < 0) {
                return new InsertPatternOutcome(false, -1, interfaceId, ivName, "目标 ME 接口已满或无可用槽位");
            }
        }

        inv.setInventorySlotContents(targetSlot, restored);
        inv.markDirty();
        if (inv.getStackInSlot(targetSlot) == null) {
            return new InsertPatternOutcome(false, -1, interfaceId, ivName, "目标 ME 接口拒绝了该样板写入");
        }
        return new InsertPatternOutcome(true, targetSlot, interfaceId, ivName,
            "已将样板写回「" + ivName + "」槽位 #" + targetSlot);
    }

    private static final class BuiltPattern {
        final ItemStack stack;
        final String error;

        BuiltPattern(ItemStack stack, String error) {
            this.stack = stack;
            this.error = error;
        }
    }

    private BuiltPattern buildValidatedPatternStack(IStorageGrid sg, IMEMonitor<IAEItemStack> itemMon, World world,
        String mode, List<SlotInput> inputs, List<SlotInput> outputs, boolean substitute, boolean beSubstitute,
        String author) {
        boolean isCrafting = "crafting".equalsIgnoreCase(mode);
        ItemStack encodedStack;
        NBTTagCompound encodedTag = new NBTTagCompound();
        NBTTagList inTag = new NBTTagList();
        NBTTagList outTag = new NBTTagList();

        if (isCrafting) {
            encodedStack = AEApi.instance().definitions().items().encodedPattern().maybeStack(1).orNull();
            if (encodedStack == null) {
                return new BuiltPattern(null, "无法创建 AE2 编码样板物品");
            }
            InventoryCrafting inv = new InventoryCrafting(DummyContainerHolder.INSTANCE, 3, 3);
            IAEStack<?>[] gridAe = new IAEStack<?>[9];
            List<SlotInput> deduped = deduplicateGridSlots(inputs);
            for (int idx = 0; idx < deduped.size(); idx++) {
                SlotInput si = deduped.get(idx);
                IAEItemStack ae = resolveItemStack(itemMon, si.key.trim(), false);
                if (ae == null) {
                    return new BuiltPattern(null, "无法解析原料: " + si.key);
                }
                ae = ae.copy();
                ae.setStackSize(1L);
                gridAe[si.slot] = ae;
                ItemStack is = ae.getItemStack();
                is.stackSize = 1;
                inv.setInventorySlotContents(si.slot, is);
            }
            ItemStack matchedOut = CraftingManager.getInstance().findMatchingRecipe(inv, world);
            if (matchedOut == null || matchedOut.getItem() == null || matchedOut.stackSize <= 0) {
                return new BuiltPattern(null, "工作台样板的 3×3 摆法无有效合成配方");
            }
            for (int i = 0; i < 9; i++) {
                inTag.appendTag(gridAe[i] != null ? gridAe[i].toNBTGeneric() : new NBTTagCompound());
            }
            IAEItemStack outAe = AEApi.instance().storage().createItemStack(matchedOut.copy());
            outTag.appendTag(outAe.toNBTGeneric());
            encodedTag.setBoolean("crafting", true);
        } else {
            boolean hasFluidOrGeneric = false;
            List<IAEStack<?>> resolvedIns = new ArrayList<IAEStack<?>>();
            List<IAEStack<?>> resolvedOuts = new ArrayList<IAEStack<?>>();

            if (inputs != null) {
                for (SlotInput si : inputs) {
                    if (si == null || si.key == null || si.key.trim().isEmpty()) continue;
                    long clampedCount = clampPatternCount(si.count);
                    IAEStack<?> ae = resolveAnyStack(sg, si.key.trim(), clampedCount, false);
                    if (ae == null) {
                        return new BuiltPattern(null, "无法解析处理原料: " + si.key);
                    }
                    if (!ae.isItem()) hasFluidOrGeneric = true;
                    resolvedIns.add(ae);
                }
            }
            if (outputs != null) {
                for (SlotInput so : outputs) {
                    if (so == null || so.key == null || so.key.trim().isEmpty()) continue;
                    long clampedCount = clampPatternCount(so.count);
                    IAEStack<?> ae = resolveAnyStack(sg, so.key.trim(), clampedCount, false);
                    if (ae == null) {
                        return new BuiltPattern(null, "无法解析处理产物: " + so.key);
                    }
                    if (!ae.isItem()) hasFluidOrGeneric = true;
                    resolvedOuts.add(ae);
                }
            }
            if (resolvedIns.isEmpty() || resolvedOuts.isEmpty()) {
                return new BuiltPattern(null, "处理样板必须至少包含 1 个原料和 1 个产物");
            }

            if (hasUltimatePattern) {
                encodedStack = AEApi.instance().definitions().items().encodedUltimatePattern().maybeStack(1).orNull();
            } else {
                if (hasFluidOrGeneric) {
                    return new BuiltPattern(null, "当前 AE2 版本未探测到多态流体处理样板 (encodedUltimatePattern)");
                }
                encodedStack = AEApi.instance().definitions().items().encodedPattern().maybeStack(1).orNull();
            }
            if (encodedStack == null) {
                return new BuiltPattern(null, "无法创建 AE2 处理样板物品");
            }
            for (IAEStack<?> inAe : resolvedIns) {
                inTag.appendTag(inAe.toNBTGeneric());
            }
            for (IAEStack<?> outAe : resolvedOuts) {
                outTag.appendTag(outAe.toNBTGeneric());
            }
            encodedTag.setBoolean("crafting", false);
        }

        encodedTag.setTag("in", inTag);
        encodedTag.setTag("out", outTag);
        encodedTag.setBoolean("substitute", substitute);
        encodedTag.setBoolean("beSubstitute", beSubstitute);
        if (author != null && !author.trim().isEmpty()) {
            encodedTag.setString("author", author.trim());
        }
        encodedStack.setTagCompound(encodedTag);

        if (!(encodedStack.getItem() instanceof ICraftingPatternItem)
            || ((ICraftingPatternItem) encodedStack.getItem()).getPatternForItem(encodedStack, world) == null) {
            return new BuiltPattern(null, "样板编码自检未通过（AE2 拒绝解析），未扣除空白样板");
        }
        return new BuiltPattern(encodedStack, null);
    }

    private static long clampPatternCount(long count) {
        return Math.max(1L, Math.min(MAX_PATTERN_STACK_COUNT, count));
    }

    // ---- Transfer Storage (P0-5 Strict Action Whitelist & NBT Exactness) ----

    @Override
    public Map<String, Object> transferStorageOnMainThread(String bridgeId, String action, String key, long count,
        String nbtBase64) {
        Map<String, Object> invalid = com.general000.griddeck.ext.ae.service.AeTransferValidator.validateRequest(
            bridgeId, action, key, count, nbtBase64);
        if (invalid != null) {
            return invalid;
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        String normAction = action.trim().toLowerCase(Locale.ROOT);
        boolean isExtract = "extract".equals(normAction);
        boolean isSimExtract = "simulate_extract".equals(normAction);
        boolean isSimInject = "simulate_inject".equals(normAction);
        String targetBridge = bridgeId.trim();

        boolean hasNbt = nbtBase64 != null && !nbtBase64.trim().isEmpty();
        String cleanKey = key == null ? "" : key.trim();

        AeNetworkAnchor te = requireActiveBridge(targetBridge);
        IGrid grid = te.getActiveGrid();
        IStorageGrid sg = grid.getCache(IStorageGrid.class);
        if (sg == null) {
            out.put("ok", Boolean.FALSE);
            out.put("transferred", Long.valueOf(0L));
            out.put("remaining", Long.valueOf(count));
            out.put("message", "AE2 存储网格不可用");
            return out;
        }
        BaseActionSource src = te.getActionSource();

        // 4. Fluid path
        if (!hasNbt && cleanKey.startsWith("fluid:")) {
            IMEMonitor<IAEFluidStack> fMon = getFluidMonitor(sg);
            IAEStack<?> resolved = resolveAnyStack(sg, cleanKey, count, true);
            if (fMon == null || !(resolved instanceof IAEFluidStack)) {
                out.put("ok", Boolean.FALSE);
                out.put("transferred", Long.valueOf(0L));
                out.put("remaining", Long.valueOf(count));
                out.put("message", "无法解析流体或 AE2 流体存储不可用: " + cleanKey);
                return out;
            }
            IAEFluidStack req = ((IAEFluidStack) resolved).copy();
            req.setStackSize(count);
            if (isExtract || isSimExtract) {
                Actionable mode = isSimExtract ? Actionable.SIMULATE : Actionable.MODULATE;
                IAEFluidStack got = fMon.extractItems(req, mode, src);
                long moved = got != null ? got.getStackSize() : 0L;
                out.put("ok", Boolean.valueOf(moved > 0L));
                out.put("transferred", Long.valueOf(moved));
                out.put("remaining", Long.valueOf(Math.max(0L, count - moved)));
                return out;
            }
            Actionable mode = isSimInject ? Actionable.SIMULATE : Actionable.MODULATE;
            IAEFluidStack leftover = fMon.injectItems(req, mode, src);
            long rem = leftover != null ? leftover.getStackSize() : 0L;
            long moved = Math.max(0L, count - rem);
            out.put("ok", Boolean.valueOf(rem == 0L));
            out.put("transferred", Long.valueOf(moved));
            out.put("remaining", Long.valueOf(rem));
            return out;
        }

        // 5. Item path
        IMEMonitor<IAEItemStack> iMon = getItemMonitor(sg);
        if (iMon == null) {
            out.put("ok", Boolean.FALSE);
            out.put("transferred", Long.valueOf(0L));
            out.put("remaining", Long.valueOf(count));
            out.put("message", "AE2 物品存储不可用");
            return out;
        }

        IAEItemStack req = null;
        if (hasNbt) {
            // Strict NBT decode: fail immediately on any error, NEVER fall back to stripped NBT!
            try {
                byte[] bytes = Base64.getDecoder().decode(nbtBase64.trim());
                NBTTagCompound tag = CompressedStreamTools.readCompressed(new ByteArrayInputStream(bytes));
                ItemStack exact = ItemStack.loadItemStackFromNBT(tag);
                if (exact != null && exact.getItem() != null) {
                    req = AEApi.instance().storage().createItemStack(exact);
                }
            } catch (Throwable t) {
                AeGuard.warnOnce(log, "transfer.nbtDecode", "nbtBase64 decode/deserialize failed in transferStorage", t);
                out.put("ok", Boolean.FALSE);
                out.put("transferred", Long.valueOf(0L));
                out.put("remaining", Long.valueOf(count));
                out.put("message", "物品 NBT 数据解析失败，已拒绝降级回退");
                return out;
            }
            if (req == null) {
                out.put("ok", Boolean.FALSE);
                out.put("transferred", Long.valueOf(0L));
                out.put("remaining", Long.valueOf(count));
                out.put("message", "物品 NBT 反序列化结果为空，已拒绝降级回退");
                return out;
            }
        } else {
            // Strict #hash matching: if key specifies #hash and cannot match exact NBT in storage, fail immediately!
            req = resolveItemStack(iMon, cleanKey, true);
            if (req == null) {
                out.put("ok", Boolean.FALSE);
                out.put("transferred", Long.valueOf(0L));
                out.put("remaining", Long.valueOf(count));
                out.put("message", cleanKey.indexOf('#') >= 0
                    ? ("未在 ME 存储中匹配到精确 NBT 物品: " + cleanKey)
                    : ("无法解析物品: " + cleanKey));
                return out;
            }
        }

        req = req.copy();
        req.setStackSize(count);

        if (isExtract || isSimExtract) {
            Actionable mode = isSimExtract ? Actionable.SIMULATE : Actionable.MODULATE;
            IAEItemStack got = iMon.extractItems(req, mode, src);
            long moved = got != null ? got.getStackSize() : 0L;
            out.put("ok", Boolean.valueOf(moved > 0L));
            out.put("transferred", Long.valueOf(moved));
            out.put("remaining", Long.valueOf(Math.max(0L, count - moved)));
            if (got != null && got.getItemStack() != null) {
                try {
                    NBTTagCompound tag = new NBTTagCompound();
                    ItemStack one = got.getItemStack().copy();
                    one.stackSize = 1;
                    one.writeToNBT(tag);
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    CompressedStreamTools.writeCompressed(tag, bos);
                    out.put("nbtBase64", Base64.getEncoder().encodeToString(bos.toByteArray()));
                } catch (Throwable t) {
                    AeGuard.warnOnce(log, "transfer.nbtEncode", "Failed encoding extracted stack NBT", t);
                }
            }
            return out;
        }

        Actionable mode = isSimInject ? Actionable.SIMULATE : Actionable.MODULATE;
        IAEItemStack leftover = iMon.injectItems(req, mode, src);
        long rem = leftover != null ? leftover.getStackSize() : 0L;
        long moved = Math.max(0L, count - rem);
        out.put("ok", Boolean.valueOf(rem == 0L));
        out.put("transferred", Long.valueOf(moved));
        out.put("remaining", Long.valueOf(rem));
        return out;
    }

    // ---- Internal Helpers ----

    @SuppressWarnings("unchecked")
    private IndexedRecipe extractIndexedRecipe(int id, IRecipe recipe, ItemStack out,
        Map<String, IndexedCatalogItem> catMap) {
        List<IndexedStackInfo>[] slots = new List[9];
        boolean shapeless = false;
        int w = 3;
        int h = 3;

        if (recipe instanceof ShapedRecipes) {
            ShapedRecipes sr = (ShapedRecipes) recipe;
            w = sr.recipeWidth;
            h = sr.recipeHeight;
            if (w <= 0 || h <= 0 || w > 3 || h > 3 || sr.recipeItems == null) return null;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int src = y * w + x;
                    if (src < sr.recipeItems.length && sr.recipeItems[src] != null) {
                        ItemStack s = sr.recipeItems[src];
                        IndexedStackInfo info = toIndexedStackInfo(s, 1L);
                        if (info != null) {
                            slots[y * 3 + x] = Collections.singletonList(info);
                            addCatalogItem(catMap, s);
                        }
                    }
                }
            }
        } else if (recipe instanceof ShapelessRecipes) {
            shapeless = true;
            ShapelessRecipes sl = (ShapelessRecipes) recipe;
            if (sl.recipeItems == null || sl.recipeItems.isEmpty() || sl.recipeItems.size() > 9) return null;
            for (int i = 0; i < sl.recipeItems.size(); i++) {
                Object o = sl.recipeItems.get(i);
                if (o instanceof ItemStack) {
                    ItemStack s = (ItemStack) o;
                    IndexedStackInfo info = toIndexedStackInfo(s, 1L);
                    if (info != null) {
                        slots[i] = Collections.singletonList(info);
                        addCatalogItem(catMap, s);
                    }
                }
            }
        } else if (recipe instanceof ShapedOreRecipe) {
            ShapedOreRecipe sor = (ShapedOreRecipe) recipe;
            Object[] input = sor.getInput();
            if (input == null || input.length == 0 || input.length > 9) return null;
            w = readIntField(sor, "width", 3);
            h = readIntField(sor, "height", 3);
            if (w <= 0 || h <= 0 || w > 3 || h > 3) return null;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int src = y * w + x;
                    if (src < input.length && input[src] != null) {
                        List<IndexedStackInfo> cands = expandOreInput(input[src], catMap);
                        if (!cands.isEmpty()) slots[y * 3 + x] = cands;
                    }
                }
            }
        } else if (recipe instanceof ShapelessOreRecipe) {
            shapeless = true;
            ShapelessOreRecipe slor = (ShapelessOreRecipe) recipe;
            List<Object> input = slor.getInput();
            if (input == null || input.isEmpty() || input.size() > 9) return null;
            for (int i = 0; i < input.size(); i++) {
                List<IndexedStackInfo> cands = expandOreInput(input.get(i), catMap);
                if (!cands.isEmpty()) slots[i] = cands;
            }
        } else {
            return null;
        }

        boolean any = false;
        for (int i = 0; i < 9; i++) {
            if (slots[i] != null && !slots[i].isEmpty()) {
                any = true;
                break;
            }
        }
        if (!any) return null;

        IndexedStackInfo outInfo = toIndexedStackInfo(out, Math.max(1L, out.stackSize));
        if (outInfo == null) return null;
        return new IndexedRecipe(id, outInfo, shapeless, slots);
    }

    private IndexedStackInfo toIndexedStackInfo(ItemStack s, long count) {
        if (s == null || s.getItem() == null) return null;
        int meta = s.getItemDamage();
        if (meta == OreDictionary.WILDCARD_VALUE || meta < 0) meta = 0;
        String reg = AeStackKeyUtil.getItemRegistryName(s.getItem());
        if (reg == null || reg.isEmpty()) return null;
        String iconKey = "item:" + reg + "@" + meta;
        String key = iconKey + AeStackKeyUtil.nbtSuffix(s);
        String enName = "";
        try {
            ItemStack clean = new ItemStack(s.getItem(), 1, meta);
            if (s.hasTagCompound() && s.getTagCompound() != null) {
                clean.setTagCompound((NBTTagCompound) s.getTagCompound().copy());
            }
            enName = AeStackKeyUtil.stripColor(clean.getDisplayName());
        } catch (Throwable t) {
            AeGuard.warnOnce(log, "catalog.stackDisp", "ItemStack.getDisplayName failed during recipe index", t);
        }
        if (enName == null || enName.isEmpty()) enName = reg;
        return new IndexedStackInfo(key, iconKey, reg, meta, enName, count);
    }

    private List<IndexedStackInfo> expandOreInput(Object obj, Map<String, IndexedCatalogItem> catMap) {
        if (obj instanceof ItemStack) {
            ItemStack s = (ItemStack) obj;
            if (s.getItem() != null) {
                addCatalogItem(catMap, s);
                IndexedStackInfo info = toIndexedStackInfo(s, 1L);
                return info != null ? Collections.singletonList(info) : Collections.<IndexedStackInfo>emptyList();
            }
        } else if (obj instanceof List) {
            List<?> raw = (List<?>) obj;
            List<IndexedStackInfo> out = new ArrayList<IndexedStackInfo>(Math.min(raw.size(), 16));
            for (Object e : raw) {
                if (e instanceof ItemStack && ((ItemStack) e).getItem() != null) {
                    ItemStack s = (ItemStack) e;
                    IndexedStackInfo info = toIndexedStackInfo(s, 1L);
                    if (info != null) {
                        out.add(info);
                        if (out.size() <= 4) addCatalogItem(catMap, s);
                        if (out.size() >= 16) break;
                    }
                }
            }
            return out;
        }
        return Collections.emptyList();
    }

    private void addCatalogItem(Map<String, IndexedCatalogItem> map, ItemStack is) {
        if (is == null || is.getItem() == null) return;
        int meta = is.getItemDamage();
        if (meta == OreDictionary.WILDCARD_VALUE || meta < 0) meta = 0;
        String reg = AeStackKeyUtil.getItemRegistryName(is.getItem());
        if (reg == null || reg.isEmpty()) return;
        String key = "item:" + reg + "@" + meta;
        if (map.containsKey(key)) return;
        int colon = reg.indexOf(':');
        String modId = colon > 0 ? reg.substring(0, colon) : "minecraft";
        String enName = "";
        try {
            ItemStack clean = new ItemStack(is.getItem(), 1, meta);
            enName = AeStackKeyUtil.stripColor(clean.getDisplayName());
        } catch (Throwable t) {
            AeGuard.warnOnce(log, "catalog.itemDisp", "ItemStack.getDisplayName failed during catalog index", t);
        }
        if (enName == null || enName.isEmpty()) enName = reg;
        map.put(key, new IndexedCatalogItem(key, key, enName, reg, modId, meta, "item", ""));
    }

    private AePatternInfo.StackRef toStackRefFromIndexed(IndexedStackInfo info, AssetRegistry assets) {
        AePatternInfo.StackRef ref = new AePatternInfo.StackRef();
        ref.key = info.key;
        ref.iconKey = info.iconKey;
        ref.stackType = "item";
        ref.unit = "";
        ref.count = info.count;
        ref.enName = info.enName;
        String zh = resolveLocalizedOffThread(info.iconKey, "item", info.regName, info.meta, assets);
        ref.displayName = (zh != null && !zh.isEmpty()) ? zh : info.enName;
        return ref;
    }

    private static String resolveLocalizedOffThread(String iconKey, String kind, String regName, int meta,
        AssetRegistry assets) {
        if (assets == null || iconKey == null || regName == null || regName.isEmpty()) {
            return null;
        }
        assets.registerIconDescriptor(iconKey, kind, regName, meta);
        String zh = assets.getLocalizedName(iconKey);
        if (zh == null || zh.isEmpty()) {
            assets.requestLocalizedName(iconKey, kind, regName, meta);
        }
        return zh;
    }

    private AePatternInfo.StackRef toPatternStackRef(IAEStack<?> stack, AssetRegistry assets) {
        if (stack == null) return null;
        AePatternInfo.StackRef ref = new AePatternInfo.StackRef();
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
            AeGuard.warnOnce(log, "wb.stackType", "IAEStack.getStackType failed", t);
            if (stack.isFluid()) {
                typeId = "fluid";
                unit = "mB";
            }
        }
        ref.stackType = typeId;
        ref.unit = unit;
        ref.count = Math.max(0L, stack.getStackSize());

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
                    AeGuard.warnOnce(log, "wb.patItemDisp", "ItemStack.getDisplayName failed", t);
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
                    AeGuard.warnOnce(log, "wb.patFluidDisp", "FluidStack.getLocalizedName failed", t);
                }
            }
        } else {
            try {
                enName = AeStackKeyUtil.stripColor(stack.getDisplayName());
            } catch (Throwable t) {
                AeGuard.warnOnce(log, "wb.patGenDisp", "IAEStack.getDisplayName failed", t);
            }
            try {
                ItemStack nei = stack.getItemStackForNEI();
                if (nei != null && nei.getItem() != null) {
                    regName = AeStackKeyUtil.getItemRegistryName(nei.getItem());
                    meta = nei.getItemDamage();
                }
            } catch (Throwable t) {
                AeGuard.warnOnce(log, "wb.patGenNei", "IAEStack.getItemStackForNEI failed", t);
            }
            if (regName.isEmpty()) {
                regName = stack.getUnlocalizedName() != null ? stack.getUnlocalizedName() : "unknown";
            }
        }
        if (enName == null || enName.isEmpty()) enName = regName;

        boolean isFluid = "fluid".equals(iconKind);
        ref.key = AeStackKeyUtil.buildStackKey(stack, typeId, regName, meta, isFluid);
        ref.iconKey = isFluid ? ("fluid:" + regName) : ("item:" + regName + "@" + meta);
        ref.enName = enName;
        ref.displayName = enName;
        if (assets != null && regName != null && !regName.isEmpty()) {
            assets.registerIconDescriptor(ref.iconKey, iconKind, regName, meta);
            String zh = assets.getLocalizedName(ref.iconKey);
            if (zh != null && !zh.isEmpty()) {
                ref.displayName = zh;
            } else {
                assets.requestLocalizedName(ref.iconKey, iconKind, regName, meta);
            }
        }
        return ref;
    }

    private AeCatalogEntry catalogFromAeStack(IAEStack<?> stack, String typeId, AssetRegistry assets) {
        AeCatalogEntry ce = new AeCatalogEntry();
        ce.stackType = typeId;
        ce.unit = "fluid".equals(typeId) ? "mB" : "";
        ce.inStock = Math.max(0L, stack.getStackSize());
        String reg = "";
        int meta = 0;
        String en = "";
        String kind = "item";

        if (stack instanceof IAEItemStack) {
            ItemStack is = ((IAEItemStack) stack).getItemStack();
            if (is == null || is.getItem() == null) return null;
            reg = AeStackKeyUtil.getItemRegistryName(is.getItem());
            meta = is.getItemDamage();
            try {
                en = AeStackKeyUtil.stripColor(is.getDisplayName());
            } catch (Throwable t) {
                AeGuard.warnOnce(log, "wb.catItemDisp", "ItemStack.getDisplayName failed", t);
            }
        } else if (stack instanceof IAEFluidStack) {
            kind = "fluid";
            FluidStack fs = ((IAEFluidStack) stack).getFluidStack();
            if (fs == null || fs.getFluid() == null) return null;
            reg = fs.getFluid().getName();
            try {
                en = AeStackKeyUtil.stripColor(fs.getLocalizedName());
            } catch (Throwable t) {
                AeGuard.warnOnce(log, "wb.catFluidDisp", "FluidStack.getLocalizedName failed", t);
            }
        } else {
            return null;
        }
        if (en == null || en.isEmpty()) en = reg;

        boolean isFluid = "fluid".equals(kind);
        ce.regName = reg;
        ce.meta = meta;
        ce.enName = en;
        ce.displayName = en;
        int colon = reg.indexOf(':');
        ce.modId = isFluid ? "fluid" : (colon > 0 ? reg.substring(0, colon) : "minecraft");
        ce.key = AeStackKeyUtil.buildStackKey(stack, typeId, reg, meta, isFluid);
        ce.iconKey = isFluid ? ("fluid:" + reg) : ("item:" + reg + "@" + meta);
        if (assets != null && !reg.isEmpty()) {
            assets.registerIconDescriptor(ce.iconKey, kind, reg, meta);
            String zh = assets.getLocalizedName(ce.iconKey);
            if (zh != null && !zh.isEmpty()) {
                ce.displayName = zh;
            } else {
                assets.requestLocalizedName(ce.iconKey, kind, reg, meta);
            }
        }
        return ce;
    }

    private IInterfaceViewable findInterfaceById(IGrid grid, String interfaceId) {
        if (grid == null || interfaceId == null || interfaceId.trim().isEmpty()) return null;
        String wanted = interfaceId.trim();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        for (IGridNode node : grid.getNodes()) {
            if (node == null) continue;
            IGridHost host = node.getMachine();
            if (!(host instanceof IInterfaceViewable) || !seen.add(host)) continue;
            IInterfaceViewable iv = (IInterfaceViewable) host;
            DimensionalCoord loc = iv.getLocation();
            int dim = (loc != null && loc.getWorld() != null) ? loc.getWorld().provider.dimensionId : 0;
            int x = loc != null ? loc.x : 0;
            int y = loc != null ? loc.y : 0;
            int z = loc != null ? loc.z : 0;
            int side = AeStackKeyUtil.extractPartSide(host);
            String id = dim + ":" + x + ":" + y + ":" + z + ":" + side;
            if (wanted.equals(id)) {
                return iv;
            }
        }
        return null;
    }

    private static int findFirstEmptySlot(IInventory inv, ItemStack candidate) {
        int size = inv.getSizeInventory();
        for (int i = 0; i < size; i++) {
            if (inv.getStackInSlot(i) == null && (candidate == null || inv.isItemValidForSlot(i, candidate))) {
                return i;
            }
        }
        return -1;
    }

    private long getBlankPatternCount(IGrid grid) {
        try {
            IStorageGrid sg = grid.getCache(IStorageGrid.class);
            IMEMonitor<IAEItemStack> itemMon = getItemMonitor(sg);
            if (itemMon == null) return 0L;
            ItemStack blank = AEApi.instance().definitions().materials().blankPattern().maybeStack(1).orNull();
            if (blank == null) return 0L;
            return findItemCount(itemMon, AEApi.instance().storage().createItemStack(blank));
        } catch (Throwable t) {
            AeGuard.warnOnce(log, "wb.blankCount", "Failed counting blank patterns", t);
            return 0L;
        }
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private IMEMonitor<IAEItemStack> getItemMonitor(IStorageGrid sg) {
        if (sg == null) return null;
        for (IAEStackType<?> st : AEStackTypeRegistry.getSortedTypes()) {
            if (st != null && "item".equals(AeStackKeyUtil.normalizeTypeId(st.getId()))) {
                IMEMonitor mon = sg.getMEMonitor(st);
                if (mon != null) return (IMEMonitor<IAEItemStack>) mon;
            }
        }
        return null;
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private IMEMonitor<IAEFluidStack> getFluidMonitor(IStorageGrid sg) {
        if (sg == null) return null;
        for (IAEStackType<?> st : AEStackTypeRegistry.getSortedTypes()) {
            if (st != null && "fluid".equals(AeStackKeyUtil.normalizeTypeId(st.getId()))) {
                IMEMonitor mon = sg.getMEMonitor(st);
                if (mon != null) return (IMEMonitor<IAEFluidStack>) mon;
            }
        }
        return null;
    }

    private long findItemCount(IMEMonitor<IAEItemStack> mon, IAEItemStack target) {
        if (mon == null || target == null || mon.getStorageList() == null) return 0L;
        IAEItemStack found = mon.getStorageList().findPrecise(target);
        return found != null ? Math.max(0L, found.getStackSize()) : 0L;
    }

    private IAEStack<?> resolveAnyStack(IStorageGrid sg, String key, long count, boolean strictHash) {
        if (key == null || key.trim().isEmpty()) return null;
        String clean = key.trim();
        long safeCount = Math.max(1L, count);
        if (clean.startsWith("fluid:")) {
            String rest = clean.substring("fluid:".length());
            int hash = rest.indexOf('#');
            String fluidName = hash >= 0 ? rest.substring(0, hash) : rest;
            IMEMonitor<IAEFluidStack> fMon = getFluidMonitor(sg);
            if (fMon != null && fMon.getStorageList() != null) {
                for (IAEFluidStack fs : fMon.getStorageList()) {
                    if (fs == null || fs.getFluid() == null) continue;
                    String fk = AeStackKeyUtil.buildFluidKey(fs);
                    if (clean.equals(fk)) {
                        IAEFluidStack copy = fs.copy();
                        copy.setStackSize(safeCount);
                        return copy;
                    }
                }
            }
            if (strictHash && hash >= 0) {
                return null; // Never strip #hash silently in strict transfer mode!
            }
            Fluid fluid = FluidRegistry.getFluid(fluidName);
            if (fluid == null) return null;
            IAEFluidStack aeFluid = AEApi.instance().storage().createFluidStack(new FluidStack(fluid, 1));
            if (aeFluid != null) aeFluid.setStackSize(safeCount);
            return aeFluid;
        }
        IAEItemStack aeItem = resolveItemStack(getItemMonitor(sg), clean, strictHash);
        if (aeItem != null) {
            aeItem = aeItem.copy();
            aeItem.setStackSize(safeCount);
        }
        return aeItem;
    }

    private IAEItemStack resolveItemStack(IMEMonitor<IAEItemStack> mon, String key, boolean strictHash) {
        if (key == null || key.trim().isEmpty()) return null;
        String wanted = key.trim();
        boolean hasHash = wanted.indexOf('#') >= 0;
        IAEItemStack iconFallback = null;
        // 1. Check ME storage first (preserves exact NBT for GT tools/circuits/cells!)
        if (mon != null && mon.getStorageList() != null) {
            for (IAEItemStack st : mon.getStorageList()) {
                if (st == null) continue;
                String full = AeStackKeyUtil.buildItemKey(st);
                if (wanted.equals(full)) {
                    return st.copy();
                }
                if (!hasHash && iconFallback == null && full.startsWith(wanted + "#")) {
                    iconFallback = st.copy();
                }
            }
        }
        if (hasHash && strictHash) {
            return null; // Never silently strip #hash when exact NBT could not be matched in storage!
        }
        if (iconFallback != null) return iconFallback;

        // 2. Construct from registry ("item:modid:name@meta")
        String body = wanted.startsWith("item:") ? wanted.substring("item:".length()) : wanted;
        int hash = body.indexOf('#');
        if (hash >= 0) body = body.substring(0, hash);
        int at = body.lastIndexOf('@');
        String regName = at > 0 ? body.substring(0, at) : body;
        int meta = 0;
        if (at > 0 && at + 1 < body.length()) {
            try {
                meta = Integer.parseInt(body.substring(at + 1));
            } catch (NumberFormatException ignored) {
                // Malformed @meta suffix defaults to metadata 0.
            }
        }
        Item item = (Item) Item.itemRegistry.getObject(regName);
        if (item == null) {
            int colon = regName.indexOf(':');
            if (colon > 0) {
                item = GameRegistry.findItem(regName.substring(0, colon), regName.substring(colon + 1));
            }
        }
        if (item == null) return null;
        return AEApi.instance().storage().createItemStack(new ItemStack(item, 1, Math.max(0, meta)));
    }

    private AeNetworkAnchor requireActiveBridge(String bridgeId) {
        AeNetworkAnchor te = BridgeAnchorRegistry.get(bridgeId);
        if (te == null || !te.isBridgeActive() || te.getActiveGrid() == null) {
            throw new IllegalStateException("AE 网络中枢离线或未连接活跃网络: " + bridgeId);
        }
        return te;
    }

    private AePatternInfo.StackRef toStackRef(ItemStack is, AssetRegistry assets) {
        AePatternInfo.StackRef ref = new AePatternInfo.StackRef();
        int meta = is.getItemDamage() == OreDictionary.WILDCARD_VALUE ? 0 : is.getItemDamage();
        String reg = AeStackKeyUtil.getItemRegistryName(is.getItem());
        ref.key = "item:" + reg + "@" + meta + AeStackKeyUtil.nbtSuffix(is);
        ref.iconKey = "item:" + reg + "@" + meta;
        ref.stackType = "item";
        ref.unit = "";
        ref.count = Math.max(1L, is.stackSize);
        StackMeta sm = describeItemStack(is, assets);
        ref.displayName = sm.displayName;
        ref.enName = sm.enName;
        return ref;
    }

    private static final class StackMeta {
        String displayName;
        String enName;
        String iconKey;
    }

    private StackMeta describeItemStack(ItemStack is, AssetRegistry assets) {
        StackMeta m = new StackMeta();
        int meta = is.getItemDamage() == OreDictionary.WILDCARD_VALUE ? 0 : is.getItemDamage();
        String reg = AeStackKeyUtil.getItemRegistryName(is.getItem());
        m.iconKey = "item:" + reg + "@" + meta;
        String en = "";
        try {
            en = AeStackKeyUtil.stripColor(is.getDisplayName());
        } catch (Throwable t) {
            AeGuard.warnOnce(log, "wb.descDisp", "ItemStack.getDisplayName failed", t);
        }
        if (en == null || en.isEmpty()) en = reg;
        m.enName = en;
        m.displayName = en;
        if (assets != null && reg != null && !reg.isEmpty()) {
            assets.registerIconDescriptor(m.iconKey, "item", reg, meta);
            String zh = assets.getLocalizedName(m.iconKey);
            if (zh != null && !zh.isEmpty()) {
                m.displayName = zh;
            } else {
                assets.requestLocalizedName(m.iconKey, "item", reg, meta);
            }
        }
        return m;
    }

    private static boolean matchesCatalogQuery(AeCatalogEntry ce, String q) {
        return containsLower(ce.displayName, q) || containsLower(ce.enName, q)
            || containsLower(ce.regName, q) || containsLower(ce.modId, q);
    }

    private static boolean containsLower(String s, String q) {
        return s != null && s.toLowerCase(Locale.ROOT).contains(q);
    }

    private int readIntField(Object obj, String fieldName, int def) {
        try {
            Field f = ExtReflectUtil.findField(obj.getClass(), fieldName);
            if (f != null) {
                return f.getInt(obj);
            }
        } catch (Throwable t) {
            AeGuard.warnOnce(log, "wb.intField." + fieldName, "Reading ShapedOreRecipe field failed", t);
        }
        return def;
    }
}
