package com.general000.griddeck.ext.rts.bridge.block;

import java.util.List;

import net.minecraft.client.renderer.texture.IIconRegister;
import net.minecraft.creativetab.CreativeTabs;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IIcon;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Subtype-based upgrade & tool module cards installed into {@link BlockRtsNode} via right-click:
 * <ul>
 *   <li>{@code meta 0}: Range Upgrade T2 (horizontal cylinder radius 32)</li>
 *   <li>{@code meta 1}: Range Upgrade T3 (horizontal cylinder radius 64)</li>
 *   <li>{@code meta 2}: Persistent Chunk Loader Card (subject to server quota)</li>
 *   <li>{@code meta 3}: Soft Mallet Control Module Card (remote batch GT5U enable/disable)</li>
 *   <li>{@code meta 4}: Maintenance &amp; Tool Module Card (6-tool diagnostics, muffler, batch/mode/structure check)</li>
 *   <li>{@code meta 5}: AE Logistics Link Module Card (cross-extension AE query &amp; restock ordering)</li>
 * </ul>
 */
public final class ItemRtsUpgradeCard extends Item {

    public static final int META_T2 = 0;
    public static final int META_T3 = 1;
    public static final int META_CHUNK = 2;
    public static final int META_MALLET = 3;
    public static final int META_TOOL = 4;
    public static final int META_AELINK = 5;

    public static final String MOD_MALLET = "mallet";
    public static final String MOD_TOOL = "tool";
    public static final String MOD_AELINK = "aelink";

    private static final String[] SUFFIXES = new String[] { "t2", "t3", "chunk", "mallet", "tool", "aelink" };
    private static final String[] ICON_NAMES = new String[] {
        "griddeck:rts_card_t2",
        "griddeck:rts_card_t3",
        "griddeck:rts_card_chunk",
        "griddeck:rts_card_mallet",
        "griddeck:rts_card_tool",
        "griddeck:rts_card_aelink"
    };

    @SideOnly(Side.CLIENT)
    private IIcon[] icons;

    public ItemRtsUpgradeCard() {
        setUnlocalizedName("griddeck.rts_upgrade_card");
        setHasSubtypes(true);
        setMaxDamage(0);
        setMaxStackSize(16);
        setCreativeTab(CreativeTabs.tabRedstone);
    }

    public static String moduleIdForMeta(int meta) {
        if (meta == META_MALLET) return MOD_MALLET;
        if (meta == META_TOOL) return MOD_TOOL;
        if (meta == META_AELINK) return MOD_AELINK;
        return null;
    }

    public static int metaForModuleId(String modId) {
        if (MOD_MALLET.equals(modId)) return META_MALLET;
        if (MOD_TOOL.equals(modId)) return META_TOOL;
        if (MOD_AELINK.equals(modId)) return META_AELINK;
        return -1;
    }

    public static String displayNameForModule(String modId) {
        if (MOD_MALLET.equals(modId)) return "软锤控制模块";
        if (MOD_TOOL.equals(modId)) return "维护与调校模块";
        if (MOD_AELINK.equals(modId)) return "AE 物流联动模块";
        return modId;
    }

    @Override
    public String getUnlocalizedName(ItemStack stack) {
        int meta = stack != null ? stack.getItemDamage() : 0;
        if (meta < 0 || meta >= SUFFIXES.length) meta = 0;
        return "item.griddeck.rts_upgrade_card." + SUFFIXES[meta];
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void registerIcons(IIconRegister reg) {
        icons = new IIcon[ICON_NAMES.length];
        for (int i = 0; i < ICON_NAMES.length; i++) {
            icons[i] = reg.registerIcon(ICON_NAMES[i]);
        }
    }

    @Override
    @SideOnly(Side.CLIENT)
    public IIcon getIconFromDamage(int meta) {
        if (icons == null) return null;
        if (meta < 0 || meta >= icons.length) meta = 0;
        return icons[meta];
    }

    @Override
    @SideOnly(Side.CLIENT)
    @SuppressWarnings("unchecked")
    public void getSubItems(Item item, CreativeTabs tab, List list) {
        for (int m = 0; m < SUFFIXES.length; m++) {
            list.add(new ItemStack(item, 1, m));
        }
    }

    @Override
    @SideOnly(Side.CLIENT)
    @SuppressWarnings("unchecked")
    public void addInformation(ItemStack stack, EntityPlayer player, List list, boolean advanced) {
        int meta = stack != null ? stack.getItemDamage() : 0;
        if (meta == META_T2) {
            list.add(EnumChatFormatting.AQUA + "将 RTS 指挥节点视野扩容至 T2（水平圆柱半径 32 格）");
            list.add(EnumChatFormatting.GRAY + "右键 RTS 指挥节点安装；替换已有范围卡时自动退还旧卡");
        } else if (meta == META_T3) {
            list.add(EnumChatFormatting.LIGHT_PURPLE + "将 RTS 指挥节点视野扩容至 T3（水平圆柱半径 64 格）");
            list.add(EnumChatFormatting.GRAY + "右键 RTS 指挥节点安装；替换已有范围卡时自动退还旧卡");
        } else if (meta == META_CHUNK) {
            list.add(EnumChatFormatting.GOLD + "为 RTS 指挥节点启用常驻区块强载（受服主配额限制）");
            list.add(EnumChatFormatting.GRAY + "右键 RTS 指挥节点安装；潜行空手右键可安全取回升级卡");
        } else if (meta == META_MALLET) {
            list.add(EnumChatFormatting.GREEN + "解锁网页 RTS 沙盘远程批量软锤启停 GT5U 机器");
            list.add(EnumChatFormatting.GRAY + "右键 RTS 指挥节点插槽安装（尊重 GT 私有机器权限）");
        } else if (meta == META_TOOL) {
            list.add(EnumChatFormatting.YELLOW + "解锁 6 项维护诊断、批量消音、批处理/模式切换与结构重检");
            list.add(EnumChatFormatting.GRAY + "右键 RTS 指挥节点插槽安装；潜行空手右键可取回");
        } else if (meta == META_AELINK) {
            list.add(EnumChatFormatting.AQUA + "解锁 RTS 沙盘跨扩展联动 AE 终端查库存并一键下单补货");
            list.add(EnumChatFormatting.GRAY + "右键 RTS 指挥节点插槽安装（需 ext.ae 在线）");
        }
    }
}
