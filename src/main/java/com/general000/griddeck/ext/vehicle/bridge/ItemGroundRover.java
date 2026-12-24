package com.general000.griddeck.ext.vehicle.bridge;

import java.util.List;

import net.minecraft.client.renderer.texture.IIconRegister;
import net.minecraft.creativetab.CreativeTabs;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.IIcon;
import net.minecraft.world.World;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Deployable Heavy Tracked Ground Rover item ({@code griddeck:ground_rover}):
 * <ul>
 *   <li>meta 0: Mk.I Heavy Patrol Rover (radius 14, 600K energy, 16-waypoint patrol, Web direct drive)</li>
 *   <li>meta 1: Mk.II Heavy Engineering Rover (radius 18, 1.5M energy, higher speed &amp; vision)</li>
 * </ul>
 */
public class ItemGroundRover extends Item {

    public static final int META_MK1 = 0;
    public static final int META_MK2 = 1;

    public static ItemGroundRover INSTANCE;

    @SideOnly(Side.CLIENT)
    private IIcon iconMk1;
    @SideOnly(Side.CLIENT)
    private IIcon iconMk2;

    public ItemGroundRover() {
        setHasSubtypes(true);
        setMaxDamage(0);
        setMaxStackSize(1);
        setUnlocalizedName("griddeck.ground_rover");
        setCreativeTab(CreativeTabs.tabTransport);
        INSTANCE = this;
    }

    @Override
    public String getUnlocalizedName(ItemStack stack) {
        int meta = stack != null ? stack.getItemDamage() : 0;
        return meta >= META_MK2 ? "item.griddeck.ground_rover.mk2" : "item.griddeck.ground_rover.mk1";
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    @Override
    @SideOnly(Side.CLIENT)
    public void getSubItems(Item item, CreativeTabs tab, List list) {
        list.add(new ItemStack(item, 1, META_MK1));
        list.add(new ItemStack(item, 1, META_MK2));
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void registerIcons(IIconRegister reg) {
        this.iconMk1 = reg.registerIcon("griddeck:rover_mk1");
        this.iconMk2 = reg.registerIcon("griddeck:rover_mk2");
    }

    @Override
    @SideOnly(Side.CLIENT)
    public IIcon getIconFromDamage(int meta) {
        return meta >= META_MK2 ? iconMk2 : iconMk1;
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    @Override
    @SideOnly(Side.CLIENT)
    public void addInformation(ItemStack stack, EntityPlayer player, List tooltip, boolean advanced) {
        int tier = (stack != null && stack.getItemDamage() >= META_MK2) ? 2 : 1;
        tooltip.add(tier >= 2
            ? "\u00A7e视野半径 18 格 · 能量 1.5M · 16 航点巡航 + 网页 WASD 直控"
            : "\u00A76视野半径 14 格 · 能量 600K · 1 格爬阶 + 网页方向直控");
        if (stack != null && stack.hasTagCompound()) {
            NBTTagCompound tag = stack.getTagCompound();
            if (tag.hasKey("GridDeckDroneName")) {
                tooltip.add("\u00A77名称: \u00A7f" + tag.getString("GridDeckDroneName"));
            }
            if (tag.hasKey("GridDeckEnergy")) {
                int maxE = tier >= 2 ? EntityGroundRover.MAX_ENERGY_MK2 : EntityGroundRover.MAX_ENERGY_MK1;
                int pct = Math.max(0, Math.min(100, (int) Math.round(tag.getInteger("GridDeckEnergy") * 100.0D / maxE)));
                tooltip.add("\u00A77剩余电量: \u00A7a" + pct + "%");
            }
        }
        tooltip.add("\u00A78右键地面部署，潜行空手右键车辆安全回收");
    }

    @Override
    public boolean onItemUse(ItemStack stack, EntityPlayer player, World world, int x, int y, int z,
        int side, float hitX, float hitY, float hitZ) {
        if (world.isRemote || player == null || stack == null || stack.stackSize <= 0) return true;

        String ownerName = player.getCommandSenderName();
        String quotaErr = DroneSaveIndex.checkSpawnQuota(ownerName);
        if (quotaErr != null) {
            player.addChatMessage(new ChatComponentText("\u00A7c[GridDeck] 无法部署陆地载具：" + quotaErr));
            return false;
        }

        double sx = x + 0.5D;
        double sy = y + 1.0D;
        double sz = z + 0.5D;
        int tier = stack.getItemDamage() >= META_MK2 ? 2 : 1;
        String id = null;
        String name = null;
        int energy = -1;

        if (stack.hasTagCompound()) {
            NBTTagCompound tag = stack.getTagCompound();
            if (tag.hasKey("GridDeckDroneId")) id = tag.getString("GridDeckDroneId");
            if (tag.hasKey("GridDeckDroneName")) name = tag.getString("GridDeckDroneName");
            if (tag.hasKey("GridDeckEnergy")) energy = tag.getInteger("GridDeckEnergy");
        }
        if (id == null || id.isEmpty() || DroneSaveIndex.hasIdConflict(id)) {
            id = DroneSaveIndex.newDroneId("rov");
        }

        EntityGroundRover rover = new EntityGroundRover(world);
        rover.setPosition(sx, sy, sz);
        rover.rotationYaw = player.rotationYaw;
        int dim = world.provider != null ? world.provider.dimensionId : 0;
        rover.initializeNew(id, name, ownerName, tier, energy, dim, sx, sy, sz);
        if (!world.spawnEntityInWorld(rover)) {
            player.addChatMessage(new ChatComponentText("\u00A7e[GridDeck] 世界或保护插件拒绝生成陆地载具实体，未消耗物品"));
            return false;
        }
        DroneSaveIndex.registerLive(rover);
        DroneSaveIndex.updateSnapshot(rover, true);

        if (!player.capabilities.isCreativeMode) {
            stack.stackSize--;
        }
        player.addChatMessage(new ChatComponentText("\u00A7a[GridDeck] 已部署陆地载具「" + rover.getDroneName() + "」 (ID: " + rover.getDroneId() + ")"));
        return true;
    }

    public static ItemStack createFromEntity(EntityGroundRover entity) {
        int meta = entity.getTier() >= 2 ? META_MK2 : META_MK1;
        ItemStack stack = new ItemStack(INSTANCE, 1, meta);
        NBTTagCompound tag = new NBTTagCompound();
        tag.setString("GridDeckDroneId", entity.getDroneId());
        tag.setString("GridDeckDroneName", entity.getDroneName());
        tag.setInteger("GridDeckEnergy", entity.getEnergy());
        stack.setTagCompound(tag);
        return stack;
    }
}
