package com.general000.griddeck.ext.ae.bridge.block;

import net.minecraft.block.BlockContainer;
import net.minecraft.block.material.Material;
import net.minecraft.client.renderer.texture.IIconRegister;
import net.minecraft.creativetab.CreativeTabs;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemNameTag;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IIcon;
import net.minecraft.world.World;

import com.general000.griddeck.core.spi.RegistrationContext;

import cpw.mods.fml.common.Loader;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * AE Network Hub block registered via Core's {@link RegistrationContext}.
 * Safely retained in world saves even if {@code ext.ae} is disabled or tripped.
 */
public final class BlockAeBridge extends BlockContainer {

    private final RegistrationContext regCtx;

    @SideOnly(Side.CLIENT)
    private IIcon iconTop;
    @SideOnly(Side.CLIENT)
    private IIcon iconBottom;
    @SideOnly(Side.CLIENT)
    private IIcon iconSideOff;
    @SideOnly(Side.CLIENT)
    private IIcon iconSideOn;

    public BlockAeBridge(RegistrationContext regCtx) {
        super(Material.iron);
        this.regCtx = regCtx;
        setBlockName("griddeck.ae_bridge");
        setHardness(3.0F);
        setResistance(10.0F);
        setStepSound(soundTypeMetal);
        setCreativeTab(CreativeTabs.tabRedstone);
    }

    @Override
    public TileEntity createNewTileEntity(World world, int meta) {
        if (!Loader.isModLoaded("appliedenergistics2")) {
            return null;
        }
        return new TileAeBridge();
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void registerBlockIcons(IIconRegister reg) {
        iconTop = reg.registerIcon("griddeck:ae_bridge_top");
        iconBottom = reg.registerIcon("griddeck:ae_bridge_bottom");
        iconSideOff = reg.registerIcon("griddeck:ae_bridge_side");
        iconSideOn = reg.registerIcon("griddeck:ae_bridge_side_on");
    }

    @Override
    @SideOnly(Side.CLIENT)
    public IIcon getIcon(int side, int meta) {
        if (side == 1) return iconTop;
        if (side == 0) return iconBottom;
        return (meta & 1) == 1 ? iconSideOn : iconSideOff;
    }

    @Override
    public void onBlockPlacedBy(World world, int x, int y, int z, EntityLivingBase placer, ItemStack stack) {
        super.onBlockPlacedBy(world, x, y, z, placer, stack);
        if (world == null || world.isRemote || !(placer instanceof EntityPlayer)) {
            return;
        }
        if (!Loader.isModLoaded("appliedenergistics2")) {
            return;
        }
        TileEntity te = world.getTileEntity(x, y, z);
        if (te instanceof TileAeBridge) {
            String placerName = ((EntityPlayer) placer).getCommandSenderName();
            if (placerName != null && !placerName.trim().isEmpty()) {
                ((TileAeBridge) te).setOwnerPlayer(placerName.trim());
            }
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
                EnumChatFormatting.YELLOW + "[GridDeck] ext.ae 扩展当前未启用，AE 网络中枢方块已安全保留。"));
            return true;
        }
        if (!Loader.isModLoaded("appliedenergistics2")) {
            player.addChatMessage(new ChatComponentText(
                EnumChatFormatting.RED + "[GridDeck] 未检测到 Applied Energistics 2。"));
            return true;
        }
        TileEntity te = world.getTileEntity(x, y, z);
        if (!(te instanceof TileAeBridge)) {
            return false;
        }
        TileAeBridge bridge = (TileAeBridge) te;

        ItemStack held = player.getCurrentEquippedItem();
        if (player.isSneaking() && held != null && held.getItem() instanceof ItemNameTag && held.hasDisplayName()) {
            String owner = bridge.getOwnerPlayer();
            String actor = player.getCommandSenderName();
            boolean isOp = player.canCommandSenderUseCommand(2, "");
            boolean isOwner = !owner.isEmpty() && owner.equalsIgnoreCase(actor);
            if (!isOp && !isOwner) {
                player.addChatMessage(new ChatComponentText(
                    EnumChatFormatting.RED + "[GridDeck] 仅网络归属者或 OP 可重命名该 AE 网络中枢。"));
                return true;
            }
            bridge.setCustomName(held.getDisplayName());
            player.addChatMessage(new ChatComponentText(
                EnumChatFormatting.AQUA + "[GridDeck] " + EnumChatFormatting.WHITE + "已重命名 AE 网络中枢: "
                    + EnumChatFormatting.GREEN + bridge.getDisplayName()));
            return true;
        }

        String status = bridge.isBridgeActive()
            ? (EnumChatFormatting.GREEN + "在线")
            : (EnumChatFormatting.RED + "未连接/缺频道");
        String ownerLabel = bridge.getOwnerPlayer().isEmpty() ? "未分配(仅OP)" : bridge.getOwnerPlayer();
        player.addChatMessage(new ChatComponentText(
            EnumChatFormatting.AQUA + "[GridDeck] " + EnumChatFormatting.WHITE + bridge.getDisplayName()
                + " | ID: " + bridge.getBridgeId()
                + " | 归属: " + ownerLabel
                + " | 状态: " + status));
        player.addChatMessage(new ChatComponentText(
            EnumChatFormatting.GRAY + "提示：潜行+命名牌右键可重命名；输入 /gd code 获取网页登录码。"));
        return true;
    }
}
