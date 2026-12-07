package com.general000.griddeck.block;

import net.minecraft.block.BlockContainer;
import net.minecraft.block.material.Material;
import net.minecraft.client.renderer.texture.IIconRegister;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.event.ClickEvent;
import net.minecraft.item.ItemNameTag;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChatStyle;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IIcon;
import net.minecraft.world.World;

import com.general000.griddeck.GridDeckConfig;
import com.general000.griddeck.GridDeckMod;
import com.general000.griddeck.ae.BridgeRegistry;
import com.general000.griddeck.ae.NetworkSnapshot;
import com.general000.griddeck.auth.AuthManager;
import com.general000.griddeck.tile.TileAeBridge;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

public class BlockAeBridge extends BlockContainer {

    @SideOnly(Side.CLIENT)
    private IIcon iconTop;
    @SideOnly(Side.CLIENT)
    private IIcon iconBottom;
    @SideOnly(Side.CLIENT)
    private IIcon iconSideOff;
    @SideOnly(Side.CLIENT)
    private IIcon iconSideOn;

    public BlockAeBridge() {
        super(Material.iron);
        setBlockName("griddeck.ae_bridge");
        setHardness(3.0F);
        setResistance(10.0F);
        setStepSound(soundTypeMetal);
        setCreativeTab(GridDeckMod.CREATIVE_TAB);
    }

    @Override
    public TileEntity createNewTileEntity(World world, int meta) {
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
        if (side == 1) {
            return iconTop;
        }
        if (side == 0) {
            return iconBottom;
        }
        return (meta & 1) == 1 ? iconSideOn : iconSideOff;
    }

    @Override
    public boolean onBlockActivated(World world, int x, int y, int z, EntityPlayer player, int side, float hitX,
        float hitY, float hitZ) {
        if (world.isRemote) {
            return true;
        }
        TileEntity te = world.getTileEntity(x, y, z);
        if (!(te instanceof TileAeBridge)) {
            return false;
        }
        TileAeBridge bridge = (TileAeBridge) te;

        // Shift + right-click with a renamed Name Tag renames the hub directly
        ItemStack held = player.getCurrentEquippedItem();
        if (player.isSneaking() && held != null && held.getItem() instanceof ItemNameTag && held.hasDisplayName()) {
            bridge.setCustomName(held.getDisplayName());
            player.addChatMessage(
                new ChatComponentText(
                    EnumChatFormatting.AQUA + "[GridDeck] " + EnumChatFormatting.WHITE + "已将 AE 网络中枢重命名为: "
                        + EnumChatFormatting.GREEN + bridge.getDisplayName()));
            return true;
        }

        // Refresh snapshot immediately so chat output is up-to-date
        NetworkSnapshot.BridgeData data = BridgeRegistry.refreshBridgeNow(bridge);
        NetworkSnapshot.BridgeSummary s = data != null ? data.summary : null;
        String statusText = (s != null && s.active)
            ? (EnumChatFormatting.GREEN + "在线")
            : (EnumChatFormatting.RED + "未连接/无频道");

        if (s != null) {
            player.addChatMessage(
                new ChatComponentText(
                    EnumChatFormatting.AQUA + "[GridDeck] " + EnumChatFormatting.WHITE + s.name
                        + " | 状态: " + statusText
                        + EnumChatFormatting.WHITE + " | 节点: " + s.nodeCount
                        + " | 物品: " + s.itemEntriesCount + " 种"
                        + " | 流体: " + s.fluidEntriesCount + " 种"
                        + " | CPU: " + s.cpuBusy + "/" + s.cpuTotal + " 忙碌"));
        }

        // Show clickable Web Console URL
        String url = GridDeckConfig.getDisplayUrl();
        ChatComponentText urlMsg = new ChatComponentText(
            EnumChatFormatting.AQUA + "[GridDeck] " + EnumChatFormatting.GRAY + "网页控制台: ");
        ChatComponentText link = new ChatComponentText(url);
        ChatStyle style = new ChatStyle();
        style.setColor(EnumChatFormatting.YELLOW);
        style.setUnderlined(Boolean.TRUE);
        style.setChatClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, url));
        link.setChatStyle(style);
        urlMsg.appendSibling(link);
        player.addChatMessage(urlMsg);

        // Shift + right-click (empty hand or normal item) also generates a quick 6-digit login code
        if (player.isSneaking()) {
            String code = AuthManager.generateOneTimeCode(player.getCommandSenderName());
            player.addChatMessage(
                new ChatComponentText(
                    EnumChatFormatting.AQUA + "[GridDeck] " + EnumChatFormatting.WHITE + "一次性登录码: "
                        + EnumChatFormatting.GOLD + EnumChatFormatting.BOLD + code
                        + EnumChatFormatting.RESET + EnumChatFormatting.GRAY
                        + " (5 分钟内有效，玩家名: " + player.getCommandSenderName() + ")"));
        } else {
            player.addChatMessage(
                new ChatComponentText(
                    EnumChatFormatting.GRAY + "提示: 潜行右键生成网页登录码 | /gd rename <名称> 可重命名此网络"));
        }
        return true;
    }
}
