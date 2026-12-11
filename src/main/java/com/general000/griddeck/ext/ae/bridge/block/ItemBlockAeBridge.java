package com.general000.griddeck.ext.ae.bridge.block;

import java.util.List;

import net.minecraft.block.Block;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemBlock;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumChatFormatting;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

public final class ItemBlockAeBridge extends ItemBlock {

    public ItemBlockAeBridge(Block block) {
        super(block);
    }

    @Override
    @SideOnly(Side.CLIENT)
    @SuppressWarnings("unchecked")
    public void addInformation(ItemStack stack, EntityPlayer player, List list, boolean advanced) {
        list.add(EnumChatFormatting.AQUA + "GridDeck AE 终端中枢 (ext.ae)");
        list.add(EnumChatFormatting.GRAY + "紧贴 ME 线缆或控制器放置即可接入网页端");
        list.add(EnumChatFormatting.DARK_GRAY + "潜行+命名牌右键可自定义网络名称");
    }
}
