package com.general000.griddeck.ext.rts.bridge.block;

import java.util.List;

import net.minecraft.block.Block;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemBlock;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumChatFormatting;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * ItemBlock for {@link BlockRtsNode} with in-game usage tooltips.
 */
public final class ItemBlockRtsNode extends ItemBlock {

    public ItemBlockRtsNode(Block block) {
        super(block);
    }

    @Override
    @SideOnly(Side.CLIENT)
    @SuppressWarnings("unchecked")
    public void addInformation(ItemStack stack, EntityPlayer player, List list, boolean advanced) {
        list.add(EnumChatFormatting.AQUA + "GridDeck RTS 指挥节点 (ext.rts)");
        list.add(EnumChatFormatting.GRAY + "默认视野 T1（水平圆柱半径 16 格，Y=0..255）");
        list.add(EnumChatFormatting.GRAY + "手持升级卡右键安装 T2(32) / T3(64) / 区块常驻卡");
        list.add(EnumChatFormatting.DARK_GRAY + "潜行+空手右键卸载升级卡 · 潜行+命名牌右键重命名");
    }
}
