package com.general000.griddeck.ext.gt.bridge;

import java.util.List;

import net.minecraft.creativetab.CreativeTabs;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ChatComponentText;
import net.minecraft.world.World;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Lightweight in-game Link Scanner item ({@code griddeck:link_scanner}).
 * Zero TileEntity, zero custom client GL rendering.
 * Right-click any block to scan and bookmark it (auto-classified as {@code lsc}, {@code gt_machine},
 * {@code ae_node}, or {@code other}); sneak + right-click to display bookmark count.
 */
public class ItemLinkScanner extends Item {

    /**
     * Outcome returned to the scanner item after recording an in-game scan on the server main thread.
     */
    public static final class ScanOutcome {
        public final boolean ok;
        public final boolean updated;
        public final String label;
        public final String category;
        public final String message;

        public ScanOutcome(boolean ok, boolean updated, String label, String category, String message) {
            this.ok = ok;
            this.updated = updated;
            this.label = label;
            this.category = category;
            this.message = message;
        }
    }

    /**
     * Listener attached by {@code GtExtension.onEnable()} and detached on {@code onDisable()}.
     */
    public interface ScanListener {
        ScanOutcome onBlockScanned(String playerName, int dim, int x, int y, int z);

        int getBookmarkCountForPlayer(String playerName);

        int getTotalBookmarkCount();
    }

    private static volatile ScanListener listener;

    public ItemLinkScanner() {
        setUnlocalizedName("griddeck.link_scanner");
        setTextureName("minecraft:compass");
        setMaxStackSize(1);
        setCreativeTab(CreativeTabs.tabTools);
    }

    public static void setListener(ScanListener scanListener) {
        listener = scanListener;
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    @Override
    @SideOnly(Side.CLIENT)
    public void addInformation(ItemStack stack, EntityPlayer player, List tooltip, boolean advanced) {
        tooltip.add("\u00A7b右键方块：扫描并收藏坐标至 GridDeck 网页端");
        tooltip.add("\u00A77自动识别 LSC / GT 机器 / AE 节点 / 其他设备");
        tooltip.add("\u00A78潜行右键空气：查看当前书签收藏统计");
    }

    @Override
    public boolean onItemUse(ItemStack stack, EntityPlayer player, World world, int x, int y, int z,
        int side, float hitX, float hitY, float hitZ) {
        if (world == null || world.isRemote) {
            return true;
        }
        if (player == null) {
            return false;
        }
        ScanListener activeListener = listener;
        if (activeListener == null) {
            player.addChatMessage(new ChatComponentText("\u00A7e[GridDeck] 链接扫描器服务当前未启用"));
            return true;
        }

        int dim = world.provider != null ? world.provider.dimensionId : 0;
        ScanOutcome outcome = activeListener.onBlockScanned(player.getCommandSenderName(), dim, x, y, z);
        if (outcome == null || !outcome.ok) {
            String err = (outcome != null && outcome.message != null) ? outcome.message : "未知错误";
            player.addChatMessage(new ChatComponentText("\u00A7c[GridDeck] 扫描收藏失败: " + err));
            return true;
        }

        String catLabel = formatCategoryLabel(outcome.category);
        String verb = outcome.updated ? "\u00A7b已更新书签" : "\u00A7a已收藏书签";
        player.addChatMessage(new ChatComponentText(
            verb + "「" + outcome.label + "」 \u00A77[" + catLabel + "] (D" + dim + " " + x + ", " + y + ", " + z + ")"));
        return true;
    }

    @Override
    public ItemStack onItemRightClick(ItemStack stack, World world, EntityPlayer player) {
        if (world != null && !world.isRemote && player != null && player.isSneaking()) {
            ScanListener activeListener = listener;
            if (activeListener == null) {
                player.addChatMessage(new ChatComponentText("\u00A7e[GridDeck] 链接扫描器服务当前未启用"));
            } else {
                int mine = activeListener.getBookmarkCountForPlayer(player.getCommandSenderName());
                int total = activeListener.getTotalBookmarkCount();
                player.addChatMessage(new ChatComponentText(
                    "\u00A7b[GridDeck] 链接扫描器：你已收藏 \u00A7f" + mine
                        + " \u00A7b个书签（全服共 \u00A7f" + total + " \u00A7b个）"));
            }
        }
        return stack;
    }

    private static String formatCategoryLabel(String category) {
        if ("lsc".equals(category)) return "LSC 超级电容";
        if ("gt_machine".equals(category)) return "GT 机器";
        if ("ae_node".equals(category)) return "AE 节点";
        return "其他方块";
    }
}
