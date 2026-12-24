package com.general000.griddeck.ext.recipe.bridge;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.CraftingManager;
import net.minecraft.item.crafting.FurnaceRecipes;
import net.minecraft.item.crafting.IRecipe;
import net.minecraft.item.crafting.ShapedRecipes;
import net.minecraft.item.crafting.ShapelessRecipes;
import net.minecraft.util.StatCollector;
import net.minecraftforge.fluids.Fluid;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.oredict.OreDictionary;
import net.minecraftforge.oredict.ShapedOreRecipe;
import net.minecraftforge.oredict.ShapelessOreRecipe;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.recipe.model.RecipeCategoryL10n;
import com.general000.griddeck.ext.recipe.model.RecipeRecord;
import com.general000.griddeck.ext.recipe.model.RecipeStackRef;

import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.ModContainer;
import cpw.mods.fml.common.registry.GameData;
import cpw.mods.fml.common.registry.GameRegistry;

/**
 * Pure vanilla GTNH 2.9.0 recipe collector bridging:
 * <ul>
 *   <li>Vanilla &amp; Forge crafting table recipes ({@link CraftingManager#getRecipeList()})</li>
 *   <li>Vanilla furnace smelting recipes ({@link FurnaceRecipes#getSmeltingList()})</li>
 *   <li>GT5-Unofficial {@code gregtech.api.recipe.RecipeMap.ALL_RECIPE_MAPS} + {@code gregtech.api.util.GTRecipe}
 *       via pure reflection (zero compile-time {@code gregtech.*} imports, zero NESQL/external mod deps).</li>
 * </ul>
 */
public final class VanillaGtRecipeBridge implements RecipeCollectorBridge {

    public static final String CAT_CRAFTING = "minecraft.crafting";
    public static final String CAT_SMELTING = "minecraft.smelting";
    private static final int SMELTING_DURATION_TICKS = 200;
    private static final Pattern MC_COLOR = Pattern.compile("\u00A7[0-9A-FK-ORa-fk-or]");

    private static final class GtMapHolder {
        final String catKey;
        final String catEnLabel;
        final String catLabel;
        final boolean core;
        final int amps;
        final Collection<?> recipes;

        GtMapHolder(String catKey, String catEnLabel, String catLabel, boolean core, int amps, Collection<?> recipes) {
            this.catKey = catKey;
            this.catEnLabel = catEnLabel;
            this.catLabel = catLabel;
            this.core = core;
            this.amps = amps > 0 ? amps : 1;
            this.recipes = recipes;
        }
    }

    private final AssetRegistry assets;
    private final Logger log;

    // Startup-probed GT5U reflection handles (never retains recipe objects in heap)
    private final boolean gtAvailable;
    private final Field fAllRecipeMaps;
    private final Field fMapUnlocalizedName;
    private final Method mMapGetUnlocalizedName;
    private final Method mMapGetAllRecipes;
    private final Method mMapGetBackend;
    private final Field fMapRecipeList;
    private final Field fMapAmps;
    private final Method mMapGetAmps;

    private final Class<?> clsGtRecipe;
    private final Field fInputs;
    private final Field fOutputs;
    private final Field fFluidInputs;
    private final Field fFluidOutputs;
    private final Field fChances;
    private final Method mGetOutputChance;
    private final Field fDuration;
    private final Field fEUt;
    private final Field fRecipeAmps;
    private final Field fSpecialValue;
    private final Field fHidden;
    private final Field fEnabled;

    private final Method mGtGetTranslation;

    // Forge ShapedOreRecipe grid dimensions
    private final Field fShapedOreWidth;
    private final Field fShapedOreHeight;

    public static RecipeCollectorBridge create(AssetRegistry assets, Logger log) {
        try {
            Class.forName("net.minecraft.item.crafting.CraftingManager");
            Class.forName("net.minecraft.item.crafting.FurnaceRecipes");
            return new VanillaGtRecipeBridge(assets, log);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) {
                log.info("[ext.recipe] Minecraft recipe registries unavailable ({}), using FallbackRecipeBridge",
                    t.getClass().getSimpleName());
            }
            return new FallbackRecipeBridge();
        }
    }

    VanillaGtRecipeBridge(AssetRegistry assets, Logger log) {
        this.assets = assets;
        this.log = log;

        Class<?> clsRecipeMap = loadClass("gregtech.api.recipe.RecipeMap");
        this.fAllRecipeMaps = findField(clsRecipeMap, "ALL_RECIPE_MAPS");
        this.fMapUnlocalizedName = findField(clsRecipeMap, "unlocalizedName");
        this.mMapGetUnlocalizedName = findMethod(clsRecipeMap, "getUnlocalizedName");
        this.mMapGetAllRecipes = findMethod(clsRecipeMap, "getAllRecipes");
        this.mMapGetBackend = findMethod(clsRecipeMap, "getBackend");
        this.fMapRecipeList = findField(clsRecipeMap, "mRecipeList");
        Field mapAmps = findField(clsRecipeMap, "amperage");
        if (mapAmps == null) {
            mapAmps = findField(clsRecipeMap, "mAmperage");
        }
        this.fMapAmps = mapAmps;
        this.mMapGetAmps = findMethod(clsRecipeMap, "getAmperage");

        this.clsGtRecipe = loadClass("gregtech.api.util.GTRecipe");
        this.fInputs = findField(this.clsGtRecipe, "mInputs");
        this.fOutputs = findField(this.clsGtRecipe, "mOutputs");
        this.fFluidInputs = findField(this.clsGtRecipe, "mFluidInputs");
        this.fFluidOutputs = findField(this.clsGtRecipe, "mFluidOutputs");
        this.fChances = findField(this.clsGtRecipe, "mChances");
        this.mGetOutputChance = findMethod(this.clsGtRecipe, "getOutputChance", int.class);
        this.fDuration = findField(this.clsGtRecipe, "mDuration");
        this.fEUt = findField(this.clsGtRecipe, "mEUt");
        Field recAmps = findField(this.clsGtRecipe, "mAmperage");
        if (recAmps == null) {
            recAmps = findField(this.clsGtRecipe, "amperage");
        }
        this.fRecipeAmps = recAmps;
        this.fSpecialValue = findField(this.clsGtRecipe, "mSpecialValue");
        this.fHidden = findField(this.clsGtRecipe, "mHidden");
        this.fEnabled = findField(this.clsGtRecipe, "mEnabled");

        Class<?> clsGtLang = loadClass("gregtech.api.util.GTLanguageManager");
        this.mGtGetTranslation = findMethod(clsGtLang, "getTranslation", String.class);

        this.fShapedOreWidth = findField(ShapedOreRecipe.class, "width");
        this.fShapedOreHeight = findField(ShapedOreRecipe.class, "height");

        this.gtAvailable = clsRecipeMap != null
            && this.fAllRecipeMaps != null
            && this.clsGtRecipe != null
            && this.fInputs != null
            && this.fOutputs != null;

        if (log != null) {
            log.info("[ext.recipe] VanillaGtRecipeBridge initialized: gtAvailable={}, hasGetAllRecipes={}, hasFluidFields={}",
                Boolean.valueOf(this.gtAvailable),
                Boolean.valueOf(this.mMapGetAllRecipes != null || this.mMapGetBackend != null),
                Boolean.valueOf(this.fFluidInputs != null && this.fFluidOutputs != null));
        }
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public boolean isGtAvailable() {
        return gtAvailable;
    }

    @Override
    public String getDetectedVersion() {
        return gtAvailable ? detectGregTechModVersion() : "mc1.7.10";
    }

    public static String detectGregTechModVersion() {
        try {
            Loader loader = Loader.instance();
            if (loader != null) {
                Map<String, ModContainer> mods = loader.getIndexedModList();
                if (mods != null) {
                    ModContainer mc = mods.get("gregtech");
                    if (mc != null && mc.getVersion() != null && !mc.getVersion().trim().isEmpty()) {
                        return mc.getVersion().trim();
                    }
                }
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        try {
            return Loader.isModLoaded("gregtech") ? "gt5u" : "mc1.7.10";
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return "gt5u";
        }
    }

    @Override
    public CollectionResult collect(int maxRecipes) {
        int cap = maxRecipes > 0 ? maxRecipes : DEFAULT_MAX_RECIPES;
        List<RecipeRecord> out = new ArrayList<RecipeRecord>(Math.min(cap, 4096));
        StackResolver resolver = new StackResolver(assets);
        boolean truncated = false;
        int[] skipped = new int[] { 0 };

        // Budget allocation: prioritize core GT5U machine RecipeMaps first (core-first water-filling)
        // so GTNH's huge Crafting Table list (>60k auto-generated tool recipes) never starves GT5U maps.
        int craftingReserve = Math.min(20000, Math.max(1000, cap / 5));
        int smeltingReserve = Math.min(3000, Math.max(200, cap / 20));
        int gtBudget = gtAvailable ? Math.max(1, cap - craftingReserve - smeltingReserve) : 0;

        // 1. Vanilla GTNH 2.9.0 GT5U RecipeMap.ALL_RECIPE_MAPS (with fair water-filling)
        if (gtAvailable && gtBudget > 0) {
            truncated |= collectGtRecipes(out, resolver, gtBudget, skipped);
        }

        // 2. Vanilla Furnace Smelting recipes
        int smeltingCap = Math.min(cap, out.size() + smeltingReserve);
        if (out.size() < cap) {
            truncated |= collectSmeltingRecipes(out, resolver, smeltingCap, skipped);
        } else {
            truncated = true;
        }

        // 3. Vanilla & Forge Crafting Table recipes (uses all remaining capacity up to global cap)
        if (out.size() < cap) {
            truncated |= collectCraftingRecipes(out, resolver, cap, skipped);
        } else {
            truncated = true;
        }

        return new CollectionResult(out, gtAvailable, truncated, skipped[0]);
    }

    // ---- 1. Vanilla Crafting ----

    @SuppressWarnings("unchecked")
    private boolean collectCraftingRecipes(List<RecipeRecord> out, StackResolver resolver, int cap, int[] skipped) {
        List<IRecipe> list;
        try {
            CraftingManager cm = CraftingManager.getInstance();
            list = cm != null ? (List<IRecipe>) cm.getRecipeList() : null;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) {
                log.warn("[ext.recipe] Failed to read CraftingManager.getRecipeList()", t);
            }
            return false;
        }
        if (list == null || list.isEmpty()) {
            return false;
        }

        String catEnLabel = translateSafe("tile.workbench.name", "Crafting Table");
        String catLabel = RecipeCategoryL10n.resolveLabel(CAT_CRAFTING, catEnLabel, assets);
        int catIdx = 0;
        for (int i = 0; i < list.size(); i++) {
            if (out.size() >= cap) {
                return true;
            }
            IRecipe recipe = list.get(i);
            if (recipe == null) continue;
            try {
                RecipeRecord rec = convertCraftingRecipe(recipe, catIdx, catEnLabel, catLabel, resolver);
                if (rec != null) {
                    out.add(rec);
                    catIdx++;
                } else {
                    skipped[0]++;
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                skipped[0]++;
            }
        }
        return false;
    }

    private RecipeRecord convertCraftingRecipe(IRecipe recipe, int idx, String catEnLabel, String catLabel,
        StackResolver resolver) {
        ItemStack outputStack = recipe.getRecipeOutput();
        if (outputStack == null || outputStack.getItem() == null || outputStack.stackSize <= 0) {
            return null;
        }

        List<RecipeStackRef> inputs = new ArrayList<RecipeStackRef>(9);
        int gridWidth = 0;
        int gridHeight = 0;
        boolean shapeless = false;

        if (recipe instanceof ShapedRecipes) {
            ShapedRecipes sr = (ShapedRecipes) recipe;
            if (sr.recipeItems == null) return null;
            gridWidth = sr.recipeWidth > 0 ? sr.recipeWidth : inferGridWidth(sr.recipeItems.length);
            gridHeight = sr.recipeHeight > 0 ? sr.recipeHeight : inferGridHeight(sr.recipeItems.length, gridWidth);
            shapeless = false;
            for (int i = 0; i < sr.recipeItems.length; i++) {
                RecipeStackRef ref = resolveCraftingIngredient(sr.recipeItems[i], resolver);
                if (ref == null) continue;
                int x = i % gridWidth;
                int y = i / gridWidth;
                ref.slot = (x >= 0 && x < 3 && y >= 0 && y < 3) ? (y * 3 + x) : -1;
                inputs.add(ref);
            }
        } else if (recipe instanceof ShapelessRecipes) {
            ShapelessRecipes sl = (ShapelessRecipes) recipe;
            if (sl.recipeItems == null) return null;
            shapeless = true;
            int seqSlot = 0;
            for (int i = 0; i < sl.recipeItems.size(); i++) {
                RecipeStackRef ref = resolveCraftingIngredient(sl.recipeItems.get(i), resolver);
                if (ref == null) continue;
                ref.slot = seqSlot < 9 ? seqSlot : -1;
                seqSlot++;
                inputs.add(ref);
            }
        } else if (recipe instanceof ShapedOreRecipe) {
            ShapedOreRecipe sor = (ShapedOreRecipe) recipe;
            Object[] items = sor.getInput();
            if (items == null) return null;
            int w = readIntField(fShapedOreWidth, sor, 0);
            int h = readIntField(fShapedOreHeight, sor, 0);
            if (w <= 0) {
                w = inferGridWidth(items.length);
            }
            if (h <= 0) {
                h = inferGridHeight(items.length, w);
            }
            gridWidth = w;
            gridHeight = h;
            shapeless = false;
            for (int i = 0; i < items.length; i++) {
                RecipeStackRef ref = resolveCraftingIngredient(items[i], resolver);
                if (ref == null) continue;
                int x = i % w;
                int y = i / w;
                ref.slot = (x >= 0 && x < 3 && y >= 0 && y < 3) ? (y * 3 + x) : -1;
                inputs.add(ref);
            }
        } else if (recipe instanceof ShapelessOreRecipe) {
            ShapelessOreRecipe slor = (ShapelessOreRecipe) recipe;
            List<?> items = slor.getInput();
            if (items == null) return null;
            shapeless = true;
            int seqSlot = 0;
            for (int i = 0; i < items.size(); i++) {
                RecipeStackRef ref = resolveCraftingIngredient(items.get(i), resolver);
                if (ref == null) continue;
                ref.slot = seqSlot < 9 ? seqSlot : -1;
                seqSlot++;
                inputs.add(ref);
            }
        } else {
            return null;
        }

        if (inputs.isEmpty()) {
            return null;
        }

        RecipeStackRef outRef = resolver.fromItemStack(outputStack, outputStack.stackSize);
        if (outRef == null) {
            return null;
        }

        RecipeRecord rec = new RecipeRecord();
        rec.id = CAT_CRAFTING + ":" + idx;
        rec.cat = CAT_CRAFTING;
        rec.catEnLabel = catEnLabel;
        rec.catLabel = catLabel;
        rec.eut = 0L;
        rec.amps = 1;
        rec.durationTicks = 0;
        rec.special = 0;
        rec.gridWidth = gridWidth;
        rec.gridHeight = gridHeight;
        rec.shapeless = shapeless;
        rec.inputs.addAll(inputs);
        rec.outputs.add(outRef);
        return rec;
    }

    private RecipeStackRef resolveCraftingIngredient(Object ingredient, StackResolver resolver) {
        ItemStack picked = pickRepresentativeItemStack(ingredient);
        if (picked == null) return null;
        return resolver.fromItemStack(picked, 1);
    }

    private static int inferGridWidth(int len) {
        if (len == 4) return 2;
        if (len > 0 && len <= 3) return len;
        return 3;
    }

    private static int inferGridHeight(int len, int width) {
        if (width <= 0 || len <= 0) return 0;
        return Math.min(3, (len + width - 1) / width);
    }

    private static ItemStack pickRepresentativeItemStack(Object ingredient) {
        if (ingredient == null) return null;
        if (ingredient instanceof ItemStack) {
            ItemStack st = (ItemStack) ingredient;
            return st.getItem() != null ? st : null;
        }
        if (ingredient instanceof Collection) {
            for (Object elem : (Collection<?>) ingredient) {
                if (elem instanceof ItemStack) {
                    ItemStack st = (ItemStack) elem;
                    if (st.getItem() != null) {
                        return st;
                    }
                }
            }
        }
        return null;
    }

    // ---- 2. Vanilla Furnace Smelting ----

    private boolean collectSmeltingRecipes(List<RecipeRecord> out, StackResolver resolver, int cap, int[] skipped) {
        Map<?, ?> smeltingMap;
        try {
            FurnaceRecipes fr = FurnaceRecipes.smelting();
            smeltingMap = fr != null ? fr.getSmeltingList() : null;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) {
                log.warn("[ext.recipe] Failed to read FurnaceRecipes.smelting().getSmeltingList()", t);
            }
            return false;
        }
        if (smeltingMap == null || smeltingMap.isEmpty()) {
            return false;
        }

        String catEnLabel = translateSafe("tile.furnace.name", "Furnace");
        String catLabel = RecipeCategoryL10n.resolveLabel(CAT_SMELTING, catEnLabel, assets);
        int catIdx = 0;
        for (Map.Entry<?, ?> entry : smeltingMap.entrySet()) {
            if (out.size() >= cap) {
                return true;
            }
            if (!(entry.getKey() instanceof ItemStack) || !(entry.getValue() instanceof ItemStack)) {
                continue;
            }
            ItemStack inStack = (ItemStack) entry.getKey();
            ItemStack outStack = (ItemStack) entry.getValue();
            try {
                if (inStack.getItem() == null || outStack.getItem() == null || outStack.stackSize <= 0) {
                    skipped[0]++;
                    continue;
                }
                RecipeStackRef inRef = resolver.fromItemStack(inStack, Math.max(1, inStack.stackSize));
                RecipeStackRef outRef = resolver.fromItemStack(outStack, outStack.stackSize);
                if (inRef == null || outRef == null) {
                    skipped[0]++;
                    continue;
                }
                RecipeRecord rec = new RecipeRecord();
                rec.id = CAT_SMELTING + ":" + catIdx;
                rec.cat = CAT_SMELTING;
                rec.catEnLabel = catEnLabel;
                rec.catLabel = catLabel;
                rec.eut = 0L;
                rec.amps = 1;
                rec.durationTicks = SMELTING_DURATION_TICKS;
                rec.special = 0;
                rec.inputs.add(inRef);
                rec.outputs.add(outRef);
                out.add(rec);
                catIdx++;
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                skipped[0]++;
            }
        }
        return false;
    }

    // ---- 3. GT5-Unofficial RecipeMap.ALL_RECIPE_MAPS ----

    private boolean collectGtRecipes(List<RecipeRecord> out, StackResolver resolver, int cap, int[] skipped) {
        Object allMapsObj;
        try {
            allMapsObj = fAllRecipeMaps.get(null);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) {
                log.warn("[ext.recipe] Failed to read RecipeMap.ALL_RECIPE_MAPS", t);
            }
            return false;
        }
        if (allMapsObj == null) {
            return false;
        }

        List<GtMapHolder> holders = new ArrayList<GtMapHolder>();
        if (allMapsObj instanceof Map) {
            Map<?, ?> rawMap = (Map<?, ?>) allMapsObj;
            for (Map.Entry<?, ?> e : rawMap.entrySet()) {
                Object mapObj = e.getValue();
                if (mapObj == null) continue;
                String key = e.getKey() != null ? String.valueOf(e.getKey()) : readMapKey(mapObj);
                addMapHolderIfNonEmpty(holders, key, mapObj);
            }
        } else if (allMapsObj instanceof Collection) {
            for (Object mapObj : (Collection<?>) allMapsObj) {
                if (mapObj == null) continue;
                String key = readMapKey(mapObj);
                addMapHolderIfNonEmpty(holders, key, mapObj);
            }
        }

        if (holders.isEmpty()) {
            return false;
        }

        // Partition into core GT5U machine maps (Blast Furnace, Assembler, Chemical Reactor, etc.)
        // and non-core/misc maps so core GT5U machines get priority coverage (70%+ of GT budget).
        List<GtMapHolder> coreHolders = new ArrayList<GtMapHolder>();
        List<GtMapHolder> otherHolders = new ArrayList<GtMapHolder>();
        for (int i = 0; i < holders.size(); i++) {
            GtMapHolder h = holders.get(i);
            if (h.core) {
                coreHolders.add(h);
            } else {
                otherHolders.add(h);
            }
        }

        Comparator<GtMapHolder> holderSort = new Comparator<GtMapHolder>() {
            @Override
            public int compare(GtMapHolder a, GtMapHolder b) {
                int pa = RecipeCategoryL10n.priorityRank(a.catKey);
                int pb = RecipeCategoryL10n.priorityRank(b.catKey);
                if (pa != pb) return Integer.compare(pa, pb);
                return a.catKey.compareToIgnoreCase(b.catKey);
            }
        };
        Collections.sort(coreHolders, holderSort);
        Collections.sort(otherHolders, holderSort);

        int startSize = out.size();
        int totalBudget = Math.max(0, cap - startSize);
        long totalCoreRaw = 0L;
        for (int i = 0; i < coreHolders.size(); i++) {
            totalCoreRaw += coreHolders.get(i).recipes.size();
        }
        long totalOtherRaw = 0L;
        for (int i = 0; i < otherHolders.size(); i++) {
            totalOtherRaw += otherHolders.get(i).recipes.size();
        }

        boolean truncated = false;
        int corePerMapCap = Integer.MAX_VALUE;
        int coreEndLimit = cap;

        if (totalCoreRaw + totalOtherRaw > totalBudget) {
            truncated = true;
            if (!coreHolders.isEmpty() && !otherHolders.isEmpty()) {
                int coreTarget = (int) Math.max(1L, (totalBudget * 70L) / 100L);
                int minOtherReserve = (int) Math.min(totalOtherRaw, Math.max(0L, (long) totalBudget - coreTarget));
                int coreBudget = Math.max(coreTarget, totalBudget - minOtherReserve);
                coreEndLimit = Math.min(cap, startSize + coreBudget);
                if (totalCoreRaw > coreBudget) {
                    corePerMapCap = computeWaterFillingCap(coreHolders, coreBudget);
                }
            } else if (!coreHolders.isEmpty()) {
                corePerMapCap = computeWaterFillingCap(coreHolders, totalBudget);
            }
        }

        // Phase 1: collect core GT5U machine maps first
        truncated |= collectGtHolderGroup(coreHolders, out, resolver, coreEndLimit, corePerMapCap, skipped);

        // Phase 2: fair water-fill remaining GT budget across non-core maps
        if (!otherHolders.isEmpty()) {
            int otherBudget = Math.max(0, cap - out.size());
            if (otherBudget <= 0) {
                truncated = true;
            } else {
                int otherPerMapCap = totalOtherRaw > otherBudget
                    ? computeWaterFillingCap(otherHolders, otherBudget)
                    : Integer.MAX_VALUE;
                truncated |= collectGtHolderGroup(otherHolders, out, resolver, cap, otherPerMapCap, skipped);
            }
        }

        return truncated;
    }

    private boolean collectGtHolderGroup(List<GtMapHolder> group, List<RecipeRecord> out, StackResolver resolver,
        int groupEndLimit, int perMapCap, int[] skipped) {
        boolean truncated = false;
        for (int hi = 0; hi < group.size(); hi++) {
            if (out.size() >= groupEndLimit) {
                truncated = true;
                break;
            }
            GtMapHolder h = group.get(hi);
            int catIdx = 0;
            for (Object recObj : h.recipes) {
                if (out.size() >= groupEndLimit) {
                    truncated = true;
                    break;
                }
                if (catIdx >= perMapCap) {
                    truncated = true;
                    break;
                }
                if (recObj == null || !clsGtRecipe.isInstance(recObj)) {
                    continue;
                }
                try {
                    RecipeRecord rec = convertGtRecipe(recObj, h, catIdx, resolver);
                    if (rec != null) {
                        out.add(rec);
                        catIdx++;
                    } else {
                        skipped[0]++;
                    }
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                    skipped[0]++;
                }
            }
        }
        return truncated;
    }

    private void addMapHolderIfNonEmpty(List<GtMapHolder> holders, String rawKey, Object mapObj) {
        if (rawKey == null || rawKey.trim().isEmpty()) {
            return;
        }
        String key = rawKey.trim();
        Collection<?> recipes = readRecipesFromMap(mapObj);
        if (recipes == null || recipes.isEmpty()) {
            return;
        }
        String enLabel = resolveGtCategoryEnLabel(key);
        String zhLabel = RecipeCategoryL10n.resolveLabel(key, enLabel, assets);
        boolean core = RecipeCategoryL10n.isCoreCategory(key);
        int mapAmps = readMapAmperage(mapObj);
        holders.add(new GtMapHolder(key, enLabel, zhLabel, core, mapAmps, recipes));
    }

    private int readMapAmperage(Object mapObj) {
        if (mMapGetAmps != null) {
            try {
                Object v = mMapGetAmps.invoke(mapObj);
                if (v instanceof Number && ((Number) v).intValue() > 0) {
                    return ((Number) v).intValue();
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
        }
        if (fMapAmps != null) {
            int amps = readIntField(fMapAmps, mapObj, 1);
            if (amps > 0) return amps;
        }
        return 1;
    }

    private String readMapKey(Object mapObj) {
        if (mMapGetUnlocalizedName != null) {
            try {
                Object v = mMapGetUnlocalizedName.invoke(mapObj);
                if (v instanceof String && !((String) v).trim().isEmpty()) {
                    return ((String) v).trim();
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
        }
        if (fMapUnlocalizedName != null) {
            try {
                Object v = fMapUnlocalizedName.get(mapObj);
                if (v instanceof String && !((String) v).trim().isEmpty()) {
                    return ((String) v).trim();
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
        }
        return mapObj.getClass().getSimpleName();
    }

    private Collection<?> readRecipesFromMap(Object mapObj) {
        if (mMapGetAllRecipes != null) {
            try {
                Object res = mMapGetAllRecipes.invoke(mapObj);
                if (res instanceof Collection) {
                    return (Collection<?>) res;
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
        }
        if (mMapGetBackend != null) {
            try {
                Object backend = mMapGetBackend.invoke(mapObj);
                if (backend != null) {
                    Method bm = findMethod(backend.getClass(), "getAllRecipes");
                    if (bm != null) {
                        Object res = bm.invoke(backend);
                        if (res instanceof Collection) {
                            return (Collection<?>) res;
                        }
                    }
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
        }
        if (fMapRecipeList != null) {
            try {
                Object res = fMapRecipeList.get(mapObj);
                if (res instanceof Collection) {
                    return (Collection<?>) res;
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
        }
        return Collections.emptyList();
    }

    private RecipeRecord convertGtRecipe(Object gtRec, GtMapHolder h, int idx, StackResolver resolver) {
        // Respect mHidden / mEnabled flags when present
        if (fHidden != null && readBoolField(fHidden, gtRec, false)) {
            return null;
        }
        if (fEnabled != null && !readBoolField(fEnabled, gtRec, true)) {
            return null;
        }

        RecipeRecord rec = new RecipeRecord();
        rec.id = h.catKey + ":" + idx;
        rec.cat = h.catKey;
        rec.catEnLabel = h.catEnLabel;
        rec.catLabel = h.catLabel;
        rec.eut = Math.max(0L, readLongField(fEUt, gtRec, 0L));
        int recAmps = fRecipeAmps != null ? readIntField(fRecipeAmps, gtRec, 0) : 0;
        rec.amps = recAmps > 0 ? recAmps : h.amps;
        rec.durationTicks = Math.max(0, readIntField(fDuration, gtRec, 0));
        rec.special = readIntField(fSpecialValue, gtRec, 0);

        Object rawInItems = readObjField(fInputs, gtRec);
        if (rawInItems instanceof ItemStack[]) {
            ItemStack[] arr = (ItemStack[]) rawInItems;
            for (int i = 0; i < arr.length; i++) {
                ItemStack st = arr[i];
                if (st == null || st.getItem() == null) continue;
                int amt = Math.max(0, st.stackSize);
                // Preserve stackSize == 0 for GT5U programmed circuits, molds, lenses, and non-consumed catalysts
                RecipeStackRef ref = resolver.fromItemStack(st, amt);
                if (ref != null) {
                    ref.catalyst = (amt == 0)
                        || (ref.regName != null && ref.regName.contains("integrated_circuit"));
                    rec.inputs.add(ref);
                }
            }
        }

        Object rawInFluids = readObjField(fFluidInputs, gtRec);
        if (rawInFluids instanceof FluidStack[]) {
            FluidStack[] arr = (FluidStack[]) rawInFluids;
            for (int i = 0; i < arr.length; i++) {
                FluidStack fs = arr[i];
                if (fs == null || fs.getFluid() == null) continue;
                int amt = Math.max(0, fs.amount);
                RecipeStackRef ref = resolver.fromFluidStack(fs, amt);
                if (ref != null) {
                    ref.catalyst = (amt == 0);
                    rec.inputs.add(ref);
                }
            }
        }

        int[] chances = null;
        Object rawChances = readObjField(fChances, gtRec);
        if (rawChances instanceof int[]) {
            chances = (int[]) rawChances;
        }

        Object rawOutItems = readObjField(fOutputs, gtRec);
        if (rawOutItems instanceof ItemStack[]) {
            ItemStack[] arr = (ItemStack[]) rawOutItems;
            for (int i = 0; i < arr.length; i++) {
                ItemStack st = arr[i];
                if (st == null || st.getItem() == null || st.stackSize <= 0) continue;
                RecipeStackRef ref = resolver.fromItemStack(st, st.stackSize);
                if (ref != null) {
                    int ch = 10000;
                    if (chances != null && i < chances.length && chances[i] > 0) {
                        ch = chances[i];
                    } else if (chances == null && mGetOutputChance != null) {
                        try {
                            Object v = mGetOutputChance.invoke(gtRec, Integer.valueOf(i));
                            if (v instanceof Number && ((Number) v).intValue() > 0) {
                                ch = ((Number) v).intValue();
                            }
                        } catch (Throwable t) {
                            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                        }
                    }
                    ref.chance = ch;
                    rec.outputs.add(ref);
                }
            }
        }

        Object rawOutFluids = readObjField(fFluidOutputs, gtRec);
        if (rawOutFluids instanceof FluidStack[]) {
            FluidStack[] arr = (FluidStack[]) rawOutFluids;
            for (int i = 0; i < arr.length; i++) {
                FluidStack fs = arr[i];
                if (fs == null || fs.getFluid() == null || fs.amount <= 0) continue;
                RecipeStackRef ref = resolver.fromFluidStack(fs, fs.amount);
                if (ref != null) {
                    ref.chance = 10000;
                    rec.outputs.add(ref);
                }
            }
        }

        if (rec.inputs.isEmpty() && rec.outputs.isEmpty()) {
            return null;
        }
        return rec;
    }

    private String resolveGtCategoryEnLabel(String catKey) {
        if (mGtGetTranslation != null) {
            try {
                Object v = mGtGetTranslation.invoke(null, catKey);
                if (v instanceof String) {
                    String clean = stripColor((String) v).trim();
                    if (!clean.isEmpty() && !clean.equals(catKey)) {
                        return clean;
                    }
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
        }
        String translated = translateSafe(catKey, null);
        if (translated != null && !translated.isEmpty() && !translated.equals(catKey)) {
            return translated;
        }
        return prettifyCategoryKey(catKey);
    }

    private static int computeWaterFillingCap(List<GtMapHolder> holders, int budget) {
        if (holders.isEmpty() || budget <= 0) return 0;
        List<Integer> sizes = new ArrayList<Integer>(holders.size());
        for (int i = 0; i < holders.size(); i++) {
            sizes.add(Integer.valueOf(holders.get(i).recipes.size()));
        }
        Collections.sort(sizes);
        int rem = budget;
        int n = sizes.size();
        for (int i = 0; i < n; i++) {
            int left = n - i;
            int fair = Math.max(1, rem / left);
            int sz = sizes.get(i).intValue();
            if (sz <= fair) {
                rem -= sz;
            } else {
                return fair;
            }
        }
        return Integer.MAX_VALUE;
    }

    private static String translateSafe(String key, String fallback) {
        try {
            if (StatCollector.canTranslate(key)) {
                String t = stripColor(StatCollector.translateToLocal(key)).trim();
                if (!t.isEmpty() && !t.equals(key)) {
                    return t;
                }
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        return fallback;
    }

    static String prettifyCategoryKey(String key) {
        if (key == null || key.trim().isEmpty()) {
            return "Unknown";
        }
        String s = key.trim();
        String lower = s.toLowerCase(Locale.ROOT);
        String[] prefixes = new String[] {
            "gt.recipe.map.", "gt.recipe.", "bw.recipe.", "gg.recipe.", "tt.recipe.", "gtpp.recipe.", "recipe."
        };
        for (int i = 0; i < prefixes.length; i++) {
            if (lower.startsWith(prefixes[i]) && s.length() > prefixes[i].length()) {
                s = s.substring(prefixes[i].length());
                break;
            }
        }
        String[] tokens = s.split("[._\\-]+");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < tokens.length; i++) {
            String tok = tokens[i];
            if (tok == null || tok.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(tok.charAt(0)));
            if (tok.length() > 1) {
                sb.append(tok.substring(1));
            }
        }
        return sb.length() > 0 ? sb.toString() : key;
    }

    private static String stripColor(String s) {
        return s == null ? "" : MC_COLOR.matcher(s).replaceAll("");
    }

    // ---- Pass-local stack descriptor & name cache (GC'd after collect() finishes) ----

    private static final class ResolvedStackMeta {
        final String name;
        final String enName;
        final String unlocName;

        ResolvedStackMeta(String name, String enName, String unlocName) {
            this.name = name;
            this.enName = enName;
            this.unlocName = unlocName;
        }
    }

    private static final class StackResolver {
        private final AssetRegistry assets;
        private final IdentityHashMap<Item, String> itemRegCache = new IdentityHashMap<Item, String>(2048);
        private final HashMap<String, ResolvedStackMeta> metaCache = new HashMap<String, ResolvedStackMeta>(4096);

        StackResolver(AssetRegistry assets) {
            this.assets = assets;
        }

        RecipeStackRef fromItemStack(ItemStack stack, int amount) {
            if (stack == null || stack.getItem() == null) return null;
            Item item = stack.getItem();
            int rawMeta = stack.getItemDamage();
            // Preserve OreDictionary.WILDCARD_VALUE (32767) in RecipeStackRef.meta/key so wildcard
            // crafting recipes match non-zero-meta variants; use meta 0 only for iconKey & display lookup.
            boolean wildcard = (rawMeta == OreDictionary.WILDCARD_VALUE || rawMeta < 0);
            int storedMeta = wildcard ? OreDictionary.WILDCARD_VALUE : rawMeta;
            int iconMeta = wildcard ? 0 : rawMeta;

            String regName = resolveItemRegName(item);
            if (regName == null || regName.isEmpty()) return null;

            String key = "item:" + regName + "@" + storedMeta;
            String iconKey = "item:" + regName + "@" + iconMeta;
            ResolvedStackMeta rm = metaCache.get(iconKey);
            if (rm == null) {
                // Defer AssetRegistry.registerIconDescriptor to RecipeIndexService.queuePageAssets
                // (never eagerly register 40k items during index rebuild)
                ItemStack target = wildcard ? new ItemStack(item, 1, iconMeta) : stack;
                String unloc = readItemUnlocName(target, item);
                String enName = readItemEnName(target, regName);
                String resolved = RecipeCategoryL10n.resolveStackName(iconKey, unloc, enName, assets);
                if (resolved == null || resolved.isEmpty()) {
                    resolved = enName;
                }
                rm = new ResolvedStackMeta(resolved, enName, unloc);
                metaCache.put(iconKey, rm);
            }
            RecipeStackRef ref = new RecipeStackRef(key, iconKey, rm.name, regName, storedMeta, amount, false);
            ref.enName = rm.enName;
            ref.unlocName = rm.unlocName;
            return ref;
        }

        RecipeStackRef fromFluidStack(FluidStack fs, int amount) {
            if (fs == null || fs.getFluid() == null) return null;
            Fluid fluid = fs.getFluid();
            String regName = fluid.getName();
            if (regName == null || regName.trim().isEmpty()) return null;
            regName = regName.trim();

            String key = "fluid:" + regName;
            ResolvedStackMeta rm = metaCache.get(key);
            if (rm == null) {
                // Defer icon registration to queuePageAssets
                String unloc = readFluidUnlocName(fs, fluid);
                String enName = readFluidEnName(fs, fluid, regName);
                String resolved = RecipeCategoryL10n.resolveStackName(key, unloc, enName, assets);
                if (resolved == null || resolved.isEmpty()) {
                    resolved = enName;
                }
                rm = new ResolvedStackMeta(resolved, enName, unloc);
                metaCache.put(key, rm);
            }
            RecipeStackRef ref = new RecipeStackRef(key, key, rm.name, regName, 0, amount, true);
            ref.enName = rm.enName;
            ref.unlocName = rm.unlocName;
            return ref;
        }

        private String resolveItemRegName(Item item) {
            String cached = itemRegCache.get(item);
            if (cached != null) return cached;
            String reg = null;
            try {
                reg = GameData.getItemRegistry().getNameForObject(item);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
            if (reg == null || reg.isEmpty()) {
                try {
                    GameRegistry.UniqueIdentifier uid = GameRegistry.findUniqueIdentifierFor(item);
                    if (uid != null && uid.modId != null && uid.name != null) {
                        reg = uid.modId + ":" + uid.name;
                    }
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                }
            }
            if (reg == null || reg.isEmpty()) {
                try {
                    reg = item.getUnlocalizedName();
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                }
            }
            if (reg == null || reg.isEmpty()) {
                reg = "unknown:item";
            }
            itemRegCache.put(item, reg);
            return reg;
        }

        private static String readItemUnlocName(ItemStack target, Item item) {
            try {
                String u = target.getUnlocalizedName();
                if (u != null && !u.trim().isEmpty()) {
                    return u.trim();
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
            try {
                String u = item.getUnlocalizedName();
                if (u != null && !u.trim().isEmpty()) {
                    return u.trim();
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
            return null;
        }

        private static String readItemEnName(ItemStack target, String regName) {
            try {
                String disp = target.getDisplayName();
                if (disp != null && !disp.trim().isEmpty()) {
                    return stripColor(disp).trim();
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
            return regName;
        }

        private static String readFluidUnlocName(FluidStack fs, Fluid fluid) {
            try {
                String u = fluid.getUnlocalizedName(fs);
                if (u != null && !u.trim().isEmpty()) {
                    return u.trim();
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
            try {
                String u = fluid.getUnlocalizedName();
                if (u != null && !u.trim().isEmpty()) {
                    return u.trim();
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
            return null;
        }

        private static String readFluidEnName(FluidStack fs, Fluid fluid, String regName) {
            try {
                String disp = fs.getLocalizedName();
                if (disp != null && !disp.trim().isEmpty()) {
                    return stripColor(disp).trim();
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
            try {
                String disp = fluid.getLocalizedName(fs);
                if (disp != null && !disp.trim().isEmpty()) {
                    return stripColor(disp).trim();
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
            return regName;
        }
    }

    // ---- Reflection helpers ----

    private static Class<?> loadClass(String name) {
        try {
            return Class.forName(name);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return null;
        }
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        if (cls == null) return null;
        try {
            Method m = cls.getMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Method m = cur.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Field findField(Class<?> cls, String name) {
        if (cls == null) return null;
        try {
            Field f = cls.getField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Object readObjField(Field f, Object target) {
        if (f == null || target == null) return null;
        try {
            return f.get(target);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return null;
        }
    }

    private static boolean readBoolField(Field f, Object target, boolean def) {
        if (f == null || target == null) return def;
        try {
            return f.getBoolean(target);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return def;
        }
    }

    private static int readIntField(Field f, Object target, int def) {
        if (f == null || target == null) return def;
        try {
            Object v = f.get(target);
            return v instanceof Number ? ((Number) v).intValue() : def;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return def;
        }
    }

    private static long readLongField(Field f, Object target, long def) {
        if (f == null || target == null) return def;
        try {
            Object v = f.get(target);
            return v instanceof Number ? ((Number) v).longValue() : def;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return def;
        }
    }
}
