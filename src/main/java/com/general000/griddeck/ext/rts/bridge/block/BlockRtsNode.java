package com.general000.griddeck.ext.rts.bridge.block;

import net.minecraft.block.Block;
import net.minecraft.block.BlockContainer;
import net.minecraft.block.material.Material;
import net.minecraft.client.renderer.texture.IIconRegister;
import net.minecraft.creativetab.CreativeTabs;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemNameTag;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IIcon;
import net.minecraft.world.World;

import com.general000.griddeck.core.spi.RegistrationContext;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * RTS Command Node block registered via Core's {@link RegistrationContext}.
 * Safely retained in world saves even if {@code ext.rts} is disabled or tripped.
 * Supports atomic in-world installation and safe removal/drop of {@link ItemRtsUpgradeCard}.
 */
public final class BlockRtsNode extends BlockContainer {

    private final RegistrationContext regCtx;
    private final ItemRtsUpgradeCard upgradeCardItem;

    @SideOnly(Side.CLIENT)
    private IIcon iconTop;
    @SideOnly(Side.CLIENT)
    private IIcon iconBottom;
    @SideOnly(Side.CLIENT)
    private IIcon iconSideT1;
    @SideOnly(Side.CLIENT)
    private IIcon iconSideT2;
    @SideOnly(Side.CLIENT)
    private IIcon iconSideT3;

    public BlockRtsNode(RegistrationContext regCtx, ItemRtsUpgradeCard upgradeCardItem) {
        super(Material.iron);
        this.regCtx = regCtx;
        this.upgradeCardItem = upgradeCardItem;
        setBlockName("griddeck.rts_node");
        setHardness(3.0F);
        setResistance(10.0F);
        setStepSound(soundTypeMetal);
        setCreativeTab(CreativeTabs.tabRedstone);
    }

    @Override
    public TileEntity createNewTileEntity(World world, int meta) {
        return new TileRtsNode();
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void registerBlockIcons(IIconRegister reg) {
        iconTop = reg.registerIcon("griddeck:rts_node_top");
        iconBottom = reg.registerIcon("griddeck:rts_node_bottom");
        iconSideT1 = reg.registerIcon("griddeck:rts_node_side_t1");
        iconSideT2 = reg.registerIcon("griddeck:rts_node_side_t2");
        iconSideT3 = reg.registerIcon("griddeck:rts_node_side_t3");
    }

    @Override
    @SideOnly(Side.CLIENT)
    public IIcon getIcon(int side, int meta) {
        if (side == 1) return iconTop;
        if (side == 0) return iconBottom;
        if (meta >= 2) return iconSideT3;
        if (meta == 1) return iconSideT2;
        return iconSideT1;
    }

    @Override
    public void onBlockPlacedBy(World world, int x, int y, int z, EntityLivingBase placer, ItemStack stack) {
        super.onBlockPlacedBy(world, x, y, z, placer, stack);
        if (world.isRemote) return;
        TileEntity te = world.getTileEntity(x, y, z);
        if (te instanceof TileRtsNode) {
            TileRtsNode node = (TileRtsNode) te;
            if (placer instanceof EntityPlayer) {
                node.setOwnerPlayer(((EntityPlayer) placer).getCommandSenderName());
            }
            if (stack != null && stack.hasDisplayName()) {
                node.setCustomName(stack.getDisplayName());
            }
            int expectedMeta = Math.max(0, Math.min(2, node.getTier() - 1));
            if (world.getBlockMetadata(x, y, z) != expectedMeta) {
                world.setBlockMetadataWithNotify(x, y, z, expectedMeta, 2);
            }
            node.syncTableIfServer();
        }
    }

    @Override
    public boolean onBlockActivated(World world, int x, int y, int z, EntityPlayer player, int side, float hitX,
        float hitY, float hitZ) {
        if (world.isRemote || player == null) {
            return true;
        }
        if (!regCtx.isOwnerActive()) {
            player.addChatMessage(new ChatComponentText(
                EnumChatFormatting.YELLOW + "[GridDeck] ext.rts 扩展当前未启用，RTS 指挥节点方块已安全保留。"));
            return true;
        }
        TileEntity te = world.getTileEntity(x, y, z);
        if (!(te instanceof TileRtsNode)) {
            return false;
        }
        TileRtsNode node = (TileRtsNode) te;
        ItemStack held = player.getCurrentEquippedItem();

        String nodeOwner = node.getOwnerPlayer();
        String playerName = player.getCommandSenderName();
        boolean isOp = player.canCommandSenderUseCommand(2, "op");
        boolean isOwner = !nodeOwner.isEmpty() && nodeOwner.equalsIgnoreCase(playerName);
        boolean canModify = isOp || isOwner;

        // 1. Sneak + NameTag -> rename node (requires owner or OP)
        if (player.isSneaking() && held != null && held.getItem() instanceof ItemNameTag && held.hasDisplayName()) {
            if (!canModify) {
                denyModify(player, nodeOwner);
                return true;
            }
            node.setCustomName(held.getDisplayName());
            player.addChatMessage(new ChatComponentText(
                EnumChatFormatting.AQUA + "[GridDeck] " + EnumChatFormatting.WHITE + "已重命名 RTS 指挥节点: "
                    + EnumChatFormatting.GREEN + node.getDisplayName()));
            return true;
        }

        // 2. Holding an RTS Upgrade Card -> atomic install / swap (requires owner or OP)
        if (held != null && held.getItem() == upgradeCardItem) {
            if (!canModify) {
                denyModify(player, nodeOwner);
                return true;
            }
            int meta = held.getItemDamage();
            if (meta == ItemRtsUpgradeCard.META_T2 || meta == ItemRtsUpgradeCard.META_T3) {
                int targetTier = meta == ItemRtsUpgradeCard.META_T3 ? 3 : 2;
                int oldTier = node.getTier();
                if (oldTier == targetTier) {
                    player.addChatMessage(new ChatComponentText(
                        EnumChatFormatting.YELLOW + "[GridDeck] 该节点当前已是 T" + targetTier
                            + "（半径 " + node.getBaseRadius() + " 格），未消耗升级卡。"));
                    return true;
                }
                ItemStack oldCard = tierCardStack(oldTier);
                if (!player.capabilities.isCreativeMode) {
                    held.stackSize--;
                    if (held.stackSize <= 0) {
                        player.inventory.setInventorySlotContents(player.inventory.currentItem, null);
                    }
                }
                node.setTier(targetTier);
                if (oldCard != null && !player.capabilities.isCreativeMode) {
                    giveOrDrop(world, x, y, z, player, oldCard);
                }
                player.inventoryContainer.detectAndSendChanges();
                player.addChatMessage(new ChatComponentText(
                    EnumChatFormatting.AQUA + "[GridDeck] " + EnumChatFormatting.GREEN
                        + "已将节点升级至 T" + targetTier + "（水平圆柱半径 " + node.getBaseRadius() + " 格）"
                        + (oldCard != null ? EnumChatFormatting.GRAY + "，已退还旧范围卡" : "")));
                return true;
            }
            if (meta == ItemRtsUpgradeCard.META_CHUNK) {
                if (node.hasChunkLoader()) {
                    player.addChatMessage(new ChatComponentText(
                        EnumChatFormatting.YELLOW + "[GridDeck] 该节点已安装区块常驻卡，未消耗物品。"));
                    return true;
                }
                if (!player.capabilities.isCreativeMode) {
                    held.stackSize--;
                    if (held.stackSize <= 0) {
                        player.inventory.setInventorySlotContents(player.inventory.currentItem, null);
                    }
                }
                node.setHasChunkLoader(true);
                player.inventoryContainer.detectAndSendChanges();
                player.addChatMessage(new ChatComponentText(
                    EnumChatFormatting.AQUA + "[GridDeck] " + EnumChatFormatting.GOLD
                        + "已安装区块常驻卡！节点将在服主配额范围内保持常驻加载。"));
                return true;
            }
            String modId = ItemRtsUpgradeCard.moduleIdForMeta(meta);
            if (modId != null) {
                if (node.hasModule(modId)) {
                    player.addChatMessage(new ChatComponentText(
                        EnumChatFormatting.YELLOW + "[GridDeck] 该节点已安装 "
                            + ItemRtsUpgradeCard.displayNameForModule(modId) + "，未消耗物品。"));
                    return true;
                }
                if (!player.capabilities.isCreativeMode) {
                    held.stackSize--;
                    if (held.stackSize <= 0) {
                        player.inventory.setInventorySlotContents(player.inventory.currentItem, null);
                    }
                }
                node.installModule(modId);
                player.inventoryContainer.detectAndSendChanges();
                player.addChatMessage(new ChatComponentText(
                    EnumChatFormatting.AQUA + "[GridDeck] " + EnumChatFormatting.GREEN
                        + "已安装插件模块：" + ItemRtsUpgradeCard.displayNameForModule(modId) + "！"));
                return true;
            }
        }

        // 3. Sneak + Empty Hand -> safely eject installed upgrade/module card(s) in LIFO priority order (requires owner or OP)
        if (player.isSneaking() && held == null) {
            if (!canModify) {
                denyModify(player, nodeOwner);
                return true;
            }
            String[] modPopOrder = new String[] {
                ItemRtsUpgradeCard.MOD_AELINK,
                ItemRtsUpgradeCard.MOD_TOOL,
                ItemRtsUpgradeCard.MOD_MALLET
            };
            for (String modId : modPopOrder) {
                if (node.hasModule(modId)) {
                    node.removeModule(modId);
                    int m = ItemRtsUpgradeCard.metaForModuleId(modId);
                    if (m >= 0) {
                        giveOrDrop(world, x, y, z, player, new ItemStack(upgradeCardItem, 1, m));
                    }
                    player.inventoryContainer.detectAndSendChanges();
                    player.addChatMessage(new ChatComponentText(
                        EnumChatFormatting.AQUA + "[GridDeck] " + EnumChatFormatting.WHITE
                            + "已卸下插件模块：" + ItemRtsUpgradeCard.displayNameForModule(modId) + "。"));
                    return true;
                }
            }
            if (node.hasChunkLoader()) {
                node.setHasChunkLoader(false);
                giveOrDrop(world, x, y, z, player, new ItemStack(upgradeCardItem, 1, ItemRtsUpgradeCard.META_CHUNK));
                player.inventoryContainer.detectAndSendChanges();
                player.addChatMessage(new ChatComponentText(
                    EnumChatFormatting.AQUA + "[GridDeck] " + EnumChatFormatting.WHITE + "已卸下区块常驻升级卡。"));
                return true;
            }
            if (node.getTier() > 1) {
                ItemStack oldCard = tierCardStack(node.getTier());
                node.setTier(1);
                if (oldCard != null) {
                    giveOrDrop(world, x, y, z, player, oldCard);
                }
                player.inventoryContainer.detectAndSendChanges();
                player.addChatMessage(new ChatComponentText(
                    EnumChatFormatting.AQUA + "[GridDeck] " + EnumChatFormatting.WHITE
                        + "已卸下范围升级卡，节点恢复为 T1（半径 16 格）。"));
                return true;
            }
            player.addChatMessage(new ChatComponentText(
                EnumChatFormatting.GRAY + "[GridDeck] 该节点当前未安装任何升级卡。"));
            return true;
        }

        // 4. Normal right-click -> status summary
        String loaderStr = node.hasChunkLoader()
            ? (EnumChatFormatting.GOLD + "常驻强载")
            : (EnumChatFormatting.GREEN + "按需加载");
        java.util.List<String> mods = node.getModulesSnapshot();
        StringBuilder modStr = new StringBuilder();
        for (String m : mods) {
            if (modStr.length() > 0) modStr.append(", ");
            modStr.append(ItemRtsUpgradeCard.displayNameForModule(m));
        }
        player.addChatMessage(new ChatComponentText(
            EnumChatFormatting.AQUA + "[GridDeck RTS] " + EnumChatFormatting.WHITE + node.getDisplayName()
                + " | ID: " + node.getAnchorId()
                + " | 等级: T" + node.getTier() + " (r=" + node.getBaseRadius() + ")"
                + " | 区块: " + loaderStr
                + " | 模块: " + (modStr.length() > 0 ? (EnumChatFormatting.AQUA + modStr.toString()) : (EnumChatFormatting.GRAY + "无"))));
        player.addChatMessage(new ChatComponentText(
            EnumChatFormatting.GRAY + "提示：手持范围/区块/工具模块卡右键安装 · 潜行+空手右键卸卡 · 潜行+命名牌右键改名"));
        return true;
    }

    @Override
    public void breakBlock(World world, int x, int y, int z, Block block, int meta) {
        if (!world.isRemote) {
            TileEntity te = world.getTileEntity(x, y, z);
            if (te instanceof TileRtsNode) {
                TileRtsNode node = (TileRtsNode) te;
                ItemStack tierCard = tierCardStack(node.getTier());
                if (tierCard != null) {
                    spawnDrop(world, x, y, z, tierCard);
                }
                if (node.hasChunkLoader()) {
                    spawnDrop(world, x, y, z, new ItemStack(upgradeCardItem, 1, ItemRtsUpgradeCard.META_CHUNK));
                }
                for (String modId : node.getModulesSnapshot()) {
                    int m = ItemRtsUpgradeCard.metaForModuleId(modId);
                    if (m >= 0 && upgradeCardItem != null) {
                        spawnDrop(world, x, y, z, new ItemStack(upgradeCardItem, 1, m));
                    }
                }
                RtsNodeAnchorTable.onTileDestroyed(node);
            }
        }
        super.breakBlock(world, x, y, z, block, meta);
    }

    private static void denyModify(EntityPlayer player, String nodeOwner) {
        String label = (nodeOwner != null && !nodeOwner.isEmpty()) ? nodeOwner : "OP";
        player.addChatMessage(new ChatComponentText(
            EnumChatFormatting.RED + "[GridDeck] 仅节点所有者 (" + label + ") 或 OP 可重命名或插拔该 RTS 指挥节点升级卡。"));
    }

    private ItemStack tierCardStack(int tier) {
        if (upgradeCardItem == null) return null;
        if (tier == 2) return new ItemStack(upgradeCardItem, 1, ItemRtsUpgradeCard.META_T2);
        if (tier == 3) return new ItemStack(upgradeCardItem, 1, ItemRtsUpgradeCard.META_T3);
        return null;
    }

    private static void giveOrDrop(World world, int x, int y, int z, EntityPlayer player, ItemStack stack) {
        if (stack == null || stack.stackSize <= 0) return;
        if (!player.inventory.addItemStackToInventory(stack)) {
            spawnDrop(world, x, y, z, stack);
        }
    }

    private static void spawnDrop(World world, int x, int y, int z, ItemStack stack) {
        if (stack == null || stack.stackSize <= 0) return;
        EntityItem ent = new EntityItem(world, x + 0.5D, y + 0.5D, z + 0.5D, stack);
        ent.delayBeforeCanPickup = 10;
        world.spawnEntityInWorld(ent);
    }
}
