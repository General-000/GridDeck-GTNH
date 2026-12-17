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
 * Subtype-based upgrade cards installed into {@link BlockRtsNode} via right-click:
 * <ul>
 *   <li>{@code meta 0}: Range Upgrade T2 (horizontal cylinder radius 32)</li>
 *   <li>{@code meta 1}: Range Upgrade T3 (horizontal cylinder radius 64)</li>
 *   <li>{@code meta 2}: Persistent Chunk Loader Card (subject to server quota)</li>
 * </ul>
 */
public final class ItemRtsUpgradeCard extends Item {

    public static final int META_T2 = 0;
    public static final int META_T3 = 1;
    public static final int META_CHUNK = 2;

    private static final String[] SUFFIXES = new String[] { "t2", "t3", "chunk" };
    private static final String[] ICON_NAMES = new String[] {
        "griddeck:rts_card_t2",
        "griddeck:rts_card_t3",
        "griddeck:rts_card_chunk"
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
        list.add(new ItemStack(item, 1, META_T2));
        list.add(new ItemStack(item, 1, META_T3));
        list.add(new ItemStack(item, 1, META_CHUNK));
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
        }
    }
}
