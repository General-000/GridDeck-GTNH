package com.general000.griddeck.ext.recipe.model;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import com.general000.griddeck.core.spi.AssetRegistry;

/**
 * Pure-Java Chinese localization dictionary and core-machine priority table for vanilla Minecraft
 * and GTNH 2.9.0 GT5-Unofficial recipe categories.
 * <p>
 * Zero Minecraft/Forge/GregTech imports; safe for both {@code ext/recipe/bridge/} and {@code ext/recipe/service/}.
 */
public final class RecipeCategoryL10n {

    private static final Pattern MC_COLOR = Pattern.compile("\u00A7[0-9A-FK-ORa-fk-or]");

    /** Built-in lowercase category ID -> official GTNH 2.9.0 zh_CN display label. */
    private static final Map<String, String> BUILTIN_ZH_LABELS;

    /** Lowercase core category ID -> deterministic NEI display priority rank (0 = highest). */
    private static final Map<String, Integer> CORE_RANKS;

    private static final int KNOWN_NON_CORE_RANK = 500;
    private static final int DEFAULT_OTHER_RANK = 1000;

    static {
        Map<String, String> zh = new HashMap<String, String>(128);
        // Vanilla Minecraft
        zh.put("minecraft.crafting", "工作台");
        zh.put("minecraft.smelting", "熔炉");

        // Core GT5U machines
        zh.put("gt.recipe.alloysmelter", "合金炉");
        zh.put("gt.recipe.arcfurnace", "电弧炉");
        zh.put("gt.recipe.assembler", "组装机");
        zh.put("gt.recipe.autoclave", "高压釜");
        zh.put("gt.recipe.blastfurnace", "工业高炉");
        zh.put("gt.recipe.brewer", "酿造室");
        zh.put("gt.recipe.cable", "涂层机");
        zh.put("gt.recipe.canner", "装罐机");
        zh.put("gt.recipe.cauldron", "炼药锅");
        zh.put("gt.recipe.centrifuge", "离心机");
        zh.put("gt.recipe.chemicalbath", "化学浸洗机");
        zh.put("gt.recipe.chemicalreactor", "化学反应釜");
        zh.put("gt.recipe.largechemicalreactor", "大型化学反应釜");
        zh.put("gt.recipe.multiblockchemicalreactor", "大型化学反应釜");
        zh.put("gt.recipe.circuitassembler", "电路组装机");
        zh.put("gt.recipe.cokeoven", "焦炉");
        zh.put("gt.recipe.compressor", "压缩机");
        zh.put("gt.recipe.cuttingsaw", "板材切割机");
        zh.put("gt.recipe.distillationtower", "蒸馏塔");
        zh.put("gt.recipe.distillery", "蒸馏室");
        zh.put("gt.recipe.electrolyzer", "电解机");
        zh.put("gt.recipe.electromagneticseparator", "电磁选矿机");
        zh.put("gt.recipe.extractor", "提取机");
        zh.put("gt.recipe.extruder", "压模机");
        zh.put("gt.recipe.fermenter", "发酵槽");
        zh.put("gt.recipe.fluidcanner", "流体灌装机");
        zh.put("gt.recipe.fluidextractor", "流体提取机");
        zh.put("gt.recipe.fluidheater", "流体加热器");
        zh.put("gt.recipe.fluidsolidifier", "流体固化机");
        zh.put("gt.recipe.formingpress", "冲压机床");
        zh.put("gt.recipe.fusionreactor", "核聚变反应堆");
        zh.put("gt.recipe.hammer", "锻造锤");
        zh.put("gt.recipe.forgehammer", "锻造锤");
        zh.put("gt.recipe.implosion", "聚爆压缩机");
        zh.put("gt.recipe.multiblock.implosion", "电动聚爆压缩机");
        zh.put("gt.recipe.electricimplosion", "电动聚爆压缩机");
        zh.put("gt.recipe.laserengraver", "激光蚀刻机");
        zh.put("gt.recipe.lathe", "车床");
        zh.put("gt.recipe.macerator", "研磨机");
        zh.put("gt.recipe.ic2_macerator", "研磨机");
        zh.put("gt.recipe.metalbender", "卷板机");
        zh.put("gt.recipe.bender", "卷板机");
        zh.put("gt.recipe.mixer", "搅拌机");
        zh.put("gt.recipe.orewasher", "洗矿机");
        zh.put("gt.recipe.packer", "打包机");
        zh.put("gt.recipe.unpacker", "解包机");
        zh.put("gt.recipe.plasmaarcfurnace", "等离子电弧炉");
        zh.put("gt.recipe.polarizer", "磁化机");
        zh.put("gt.recipe.printer", "打印机");
        zh.put("gt.recipe.pyrolyse", "热解炉");
        zh.put("gt.recipe.cracking", "裂化机");
        zh.put("gt.recipe.oilcracker", "石油裂化机");
        zh.put("gt.recipe.scanner", "扫描仪");
        zh.put("gt.recipe.sifter", "筛选机");
        zh.put("gt.recipe.slicer", "切片机");
        zh.put("gt.recipe.thermalcentrifuge", "热力离心机");
        zh.put("gt.recipe.vacuumfreezer", "真空冷冻机");
        zh.put("gt.recipe.wiremill", "线材轧机");
        zh.put("gt.recipe.fakeassemblylineprocess", "装配线");
        zh.put("gt.recipe.assemblyline", "装配线");

        // GT5U generators & special machines
        zh.put("gt.recipe.acidgenerator", "酸液发电机");
        zh.put("gt.recipe.dieselgenerator", "柴油发电机");
        zh.put("gt.recipe.gasturbine", "燃气轮机");
        zh.put("gt.recipe.steamturbine", "蒸汽轮机");
        zh.put("gt.recipe.plasmafuel", "等离子发电机");
        zh.put("gt.recipe.magicfuels", "魔力发电机");
        zh.put("gt.recipe.semifluidgenerator", "半流质发电机");
        zh.put("gt.recipe.naquadahreactor", "硅岩发电机");
        zh.put("gt.recipe.neutroniumcompressor", "中子态素压缩机");
        zh.put("gt.recipe.amplifab", "放大液制造机");
        zh.put("gt.recipe.massfab", "质量发生器");
        zh.put("gt.recipe.replicator", "复制机");
        zh.put("gt.recipe.primitiveblastfurnace", "土高炉");
        zh.put("gt.recipe.bronze_blast_furnace", "土高炉");
        zh.put("gt.recipe.rockbreaker", "碎石机");
        zh.put("gt.recipe.microwave", "微波炉");
        zh.put("gt.recipe.simplewasher", "简易洗矿机");

        // GTNH endgame multiblocks & addon machines
        zh.put("gt.recipe.pcb_factory", "电路板工厂");
        zh.put("gt.recipe.nano_forge", "纳米锻炉");
        zh.put("gt.recipe.componentassemblyline", "部件装配线");
        zh.put("gt.recipe.preciseassembler", "精密组装机");
        zh.put("gt.recipe.mega_alloy_blast_smelter", "合金高炉");
        zh.put("gt.recipe.alloyblastsmelter", "合金高炉");
        zh.put("gt.recipe.researchstation", "研究站");
        zh.put("gt.recipe.eyeofharmony", "鸿蒙之眼");
        zh.put("gt.recipe.forgeofthegods", "神之锻炉");
        zh.put("gt.recipe.spaceassembler", "太空组装机");
        zh.put("gt.recipe.spaceminer", "太空采矿机");
        zh.put("gt.recipe.spacepump", "太空流体钻机");
        zh.put("gt.recipe.quantumforcer", "量子操纵者");
        zh.put("gt.recipe.transcendentplasma", "超维度等离子锻炉");
        zh.put("gt.recipe.chemicalplant", "化工厂");
        zh.put("gt.recipe.dehydrator", "脱水机");
        zh.put("gt.recipe.vacuumfurnace", "真空炉");
        zh.put("gt.recipe.flotation", "浮选机");
        zh.put("gt.recipe.cyclotron", "回旋加速器");
        zh.put("gt.recipe.heat_exchanger", "热交换机");
        zh.put("gt.recipe.large_heat_exchanger", "大型热交换机");
        zh.put("gt.recipe.extreme_diesel_generator", "极限柴油发电机");
        zh.put("bw.recipe.biolab", "生物实验室");
        zh.put("bw.recipe.bacvat", "细菌培养缸");
        zh.put("bw.recipe.cal", "电路装配线");
        zh.put("bw.recipe.radhatch", "放射仓");
        zh.put("gg.recipe.naquadah_fuel_refine_factory", "硅岩燃料精炼厂");
        zh.put("gg.recipe.precise_assembler", "精密组装机");
        zh.put("gg.recipe.componentassemblyline", "部件装配线");
        zh.put("gg.recipe.neutronsensor", "中子活化器");
        zh.put("gtpp.recipe.alloyblastsmelter", "合金高炉");
        zh.put("gtpp.recipe.chemicaldehydrator", "化学脱水机");
        zh.put("gtpp.recipe.cokeoven", "工业焦炉");
        zh.put("gtpp.recipe.fissionfuel", "裂变燃料处理厂");
        zh.put("gtpp.recipe.cyclotron", "回旋加速器");
        zh.put("gtpp.recipe.molecular_transformer", "分子重组仪");

        BUILTIN_ZH_LABELS = Collections.unmodifiableMap(zh);

        // Core category ordering (0 = Crafting Table, 1 = Furnace, then core vanilla GT5U machines)
        String[] coreOrder = new String[] {
            "minecraft.crafting",
            "minecraft.smelting",
            "gt.recipe.blastfurnace",
            "gt.recipe.assembler",
            "gt.recipe.chemicalreactor",
            "gt.recipe.largechemicalreactor",
            "gt.recipe.multiblockchemicalreactor",
            "gt.recipe.circuitassembler",
            "gt.recipe.alloysmelter",
            "gt.recipe.metalbender",
            "gt.recipe.bender",
            "gt.recipe.wiremill",
            "gt.recipe.lathe",
            "gt.recipe.extruder",
            "gt.recipe.macerator",
            "gt.recipe.centrifuge",
            "gt.recipe.electrolyzer",
            "gt.recipe.distillationtower",
            "gt.recipe.vacuumfreezer",
            "gt.recipe.autoclave",
            "gt.recipe.chemicalbath",
            "gt.recipe.cuttingsaw",
            "gt.recipe.laserengraver",
            "gt.recipe.fluidsolidifier",
            "gt.recipe.fluidextractor",
            "gt.recipe.mixer",
            "gt.recipe.compressor",
            "gt.recipe.formingpress",
            "gt.recipe.hammer",
            "gt.recipe.forgehammer",
            "gt.recipe.arcfurnace",
            "gt.recipe.plasmaarcfurnace",
            "gt.recipe.canner",
            "gt.recipe.fluidcanner",
            "gt.recipe.distillery",
            "gt.recipe.cracking",
            "gt.recipe.oilcracker",
            "gt.recipe.pyrolyse",
            "gt.recipe.sifter",
            "gt.recipe.thermalcentrifuge",
            "gt.recipe.orewasher",
            "gt.recipe.fakeassemblylineprocess",
            "gt.recipe.assemblyline",
            "gt.recipe.fusionreactor",
            "gt.recipe.cokeoven",
            "gt.recipe.cable",
            "gt.recipe.electromagneticseparator",
            "gt.recipe.extractor",
            "gt.recipe.brewer",
            "gt.recipe.fermenter",
            "gt.recipe.fluidheater",
            "gt.recipe.implosion",
            "gt.recipe.electricimplosion",
            "gt.recipe.multiblock.implosion",
            "gt.recipe.polarizer",
            "gt.recipe.packer",
            "gt.recipe.unpacker",
            "gt.recipe.slicer",
            "gt.recipe.scanner",
            "gt.recipe.primitiveblastfurnace",
            "gt.recipe.bronze_blast_furnace",
            "gt.recipe.alloyblastsmelter",
            "gt.recipe.mega_alloy_blast_smelter",
            "gt.recipe.pcb_factory",
            "gt.recipe.componentassemblyline",
            "gt.recipe.preciseassembler",
            "gt.recipe.nano_forge"
        };
        Map<String, Integer> ranks = new LinkedHashMap<String, Integer>(coreOrder.length * 2);
        for (int i = 0; i < coreOrder.length; i++) {
            ranks.put(coreOrder[i], Integer.valueOf(i));
        }
        CORE_RANKS = Collections.unmodifiableMap(ranks);
    }

    private RecipeCategoryL10n() {}

    /**
     * Resolves a recipe category's display label with full zh_CN support:
     * <ol>
     *   <li>Try {@code assets.translate(catId)} (exact GTNH {@code zh_CN.lang} key).</li>
     *   <li>Try built-in Chinese GT5U dictionary (case-insensitive on {@code catId}).</li>
     *   <li>Fallback to {@code fallbackEn} (or {@code catId}).</li>
     * </ol>
     */
    public static String resolveLabel(String catId, String fallbackEn, AssetRegistry assets) {
        String cleanId = catId != null ? catId.trim() : "";
        if (!cleanId.isEmpty()) {
            if (assets != null) {
                String dynamic = cleanTranslation(assets.translate(cleanId), cleanId);
                if (dynamic != null) {
                    return dynamic;
                }
            }
            String builtin = BUILTIN_ZH_LABELS.get(cleanId.toLowerCase(Locale.ROOT));
            if (builtin != null && !builtin.isEmpty()) {
                return builtin;
            }
        }
        if (fallbackEn != null) {
            String cleanFallback = stripColor(fallbackEn).trim();
            if (!cleanFallback.isEmpty()) {
                return cleanFallback;
            }
        }
        return cleanId;
    }

    /**
     * Resolves a stack's display name via live client-synced name cache &amp; {@code zh_CN.lang} dictionary:
     * <ol>
     *   <li>{@code assets.getLocalizedName(iconKey)}</li>
     *   <li>{@code assets.translate(unlocName + ".name")} (when {@code unlocName} does not already end with {@code .name})</li>
     *   <li>{@code assets.translate(unlocName)}</li>
     *   <li>{@code fallbackName} (may be {@code null} when caller only probes dynamic translations)</li>
     * </ol>
     */
    public static String resolveStackName(String iconKey, String unlocName, String fallbackName, AssetRegistry assets) {
        if (assets != null) {
            if (iconKey != null && !iconKey.isEmpty()) {
                String localized = cleanTranslation(assets.getLocalizedName(iconKey), iconKey);
                if (localized != null) {
                    return localized;
                }
            }
            if (unlocName != null && !unlocName.isEmpty()) {
                String trimmedUnloc = unlocName.trim();
                if (!trimmedUnloc.isEmpty()) {
                    if (!trimmedUnloc.endsWith(".name")) {
                        String withName = trimmedUnloc + ".name";
                        String t1 = cleanTranslation(assets.translate(withName), withName);
                        if (t1 != null) {
                            return t1;
                        }
                    }
                    String t2 = cleanTranslation(assets.translate(trimmedUnloc), trimmedUnloc);
                    if (t2 != null) {
                        return t2;
                    }
                }
            }
        }
        return fallbackName != null ? stripColor(fallbackName).trim() : null;
    }

    /** Returns {@code true} if {@code catId} is vanilla Crafting/Smelting or a core GT5U machine category. */
    public static boolean isCoreCategory(String catId) {
        if (catId == null) return false;
        return CORE_RANKS.containsKey(catId.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * Returns deterministic display priority rank (lower is earlier):
     * {@code minecraft.crafting} (0), {@code minecraft.smelting} (1), core GT5U machines (2..N),
     * known GT5U auxiliary/addon machines (500), and miscellaneous maps (1000).
     */
    public static int priorityRank(String catId) {
        if (catId == null) return DEFAULT_OTHER_RANK;
        String lower = catId.trim().toLowerCase(Locale.ROOT);
        Integer rank = CORE_RANKS.get(lower);
        if (rank != null) {
            return rank.intValue();
        }
        if (BUILTIN_ZH_LABELS.containsKey(lower)) {
            return KNOWN_NON_CORE_RANK;
        }
        return DEFAULT_OTHER_RANK;
    }

    /** Returns the built-in Chinese label map entry if present, or {@code null}. */
    public static String getBuiltinLabel(String catId) {
        if (catId == null) return null;
        return BUILTIN_ZH_LABELS.get(catId.trim().toLowerCase(Locale.ROOT));
    }

    public static String stripColor(String s) {
        return s == null ? "" : MC_COLOR.matcher(s).replaceAll("");
    }

    private static String cleanTranslation(String raw, String originalKey) {
        if (raw == null) return null;
        String clean = stripColor(raw).trim();
        if (clean.isEmpty()) return null;
        if (originalKey != null && clean.equalsIgnoreCase(originalKey)) return null;
        return clean;
    }
}
