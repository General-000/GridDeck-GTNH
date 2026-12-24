package com.general000.griddeck.ext.example;

import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ChatComponentText;
import net.minecraft.world.World;

import com.general000.griddeck.core.spi.RegistrationContext;

/**
 * Lightweight P0 verification block demonstrating V6 block retention when its owning extension is disabled.
 * Hidden from creative inventory ({@code setCreativeTab(null)}) so production installs stay clean while
 * preserving full save compatibility when upgrading from v2.0-v2.5 worlds.
 */
public final class BlockExampleBeacon extends Block {

    private final RegistrationContext regCtx;

    public BlockExampleBeacon(RegistrationContext regCtx) {
        super(Material.iron);
        this.regCtx = regCtx;
        setHardness(2.0F);
        setStepSound(soundTypeMetal);
        setBlockName("griddeck.example_beacon");
        setBlockTextureName("griddeck:ae_bridge_top");
        setCreativeTab(null);
    }

    @Override
    public boolean onBlockActivated(World world, int x, int y, int z, EntityPlayer player, int side, float hitX,
        float hitY, float hitZ) {
        if (!world.isRemote && player != null) {
            if (!regCtx.isOwnerActive()) {
                player.addChatMessage(new ChatComponentText(
                    "[GridDeck] 对应扩展 'example' 当前未启用，方块已安全保留在存档中。"));
            } else {
                player.addChatMessage(new ChatComponentText(
                    "[GridDeck] 示例信标在线 @ (" + x + ", " + y + ", " + z + ")"));
            }
        }
        return true;
    }
}
