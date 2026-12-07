package com.general000.griddeck;

import net.minecraft.block.Block;
import net.minecraft.creativetab.CreativeTabs;
import net.minecraft.init.Blocks;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.general000.griddeck.ae.AeCraftingService;
import com.general000.griddeck.ae.BridgeRegistry;
import com.general000.griddeck.ae.MetricsHistoryStore;
import com.general000.griddeck.ae.OrderHistoryStore;
import com.general000.griddeck.auth.AuthManager;
import com.general000.griddeck.block.BlockAeBridge;
import com.general000.griddeck.block.ItemBlockAeBridge;
import com.general000.griddeck.command.CommandGridDeck;
import com.general000.griddeck.icon.IconCache;
import com.general000.griddeck.network.GridDeckNetwork;
import com.general000.griddeck.tile.TileAeBridge;
import com.general000.griddeck.web.WebServerManager;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.SidedProxy;
import cpw.mods.fml.common.event.FMLInitializationEvent;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.event.FMLServerStoppedEvent;
import cpw.mods.fml.common.registry.GameRegistry;

@Mod(
    modid = GridDeckMod.MODID,
    name = GridDeckMod.NAME,
    version = Tags.VERSION,
    dependencies = "required-after:appliedenergistics2")
public class GridDeckMod {

    public static final String MODID = "griddeck";
    public static final String NAME = "GridDeck";
    public static final Logger LOG = LogManager.getLogger(MODID);

    @SidedProxy(
        clientSide = "com.general000.griddeck.ClientProxy",
        serverSide = "com.general000.griddeck.CommonProxy")
    public static CommonProxy proxy;

    public static Block blockAeBridge;

    public static final CreativeTabs CREATIVE_TAB = new CreativeTabs(MODID) {

        @Override
        public Item getTabIconItem() {
            return Item.getItemFromBlock(blockAeBridge);
        }
    };

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        GridDeckConfig.init(event.getSuggestedConfigurationFile());
        AuthManager.init(GridDeckConfig.getConfigDir());
        IconCache.init(GridDeckConfig.getConfigDir());
        OrderHistoryStore.init(GridDeckConfig.getConfigDir());
        GridDeckNetwork.init();

        blockAeBridge = new BlockAeBridge();
        GameRegistry.registerBlock(blockAeBridge, ItemBlockAeBridge.class, "ae_bridge");
        GameRegistry.registerTileEntity(TileAeBridge.class, "griddeck_ae_bridge");

        FMLCommonHandler.instance().bus().register(BridgeRegistry.INSTANCE);
        proxy.preInit();
    }

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        // Simple survival-accessible recipe; creative tab also provides instant access
        GameRegistry.addShapedRecipe(
            new ItemStack(blockAeBridge, 1),
            "IGI",
            "RCR",
            "IGI",
            'I', Items.iron_ingot,
            'G', Blocks.glass,
            'R', Items.redstone,
            'C', Items.ender_pearl);
    }

    @Mod.EventHandler
    public void onServerStarting(FMLServerStartingEvent event) {
        BridgeRegistry.clearAll();
        AeCraftingService.clearAll();
        MetricsHistoryStore.clearAll();
        event.registerServerCommand(new CommandGridDeck());
        WebServerManager.start();
    }

    @Mod.EventHandler
    public void onServerStopped(FMLServerStoppedEvent event) {
        WebServerManager.stop();
        BridgeRegistry.clearAll();
        AeCraftingService.clearAll();
        MetricsHistoryStore.clearAll();
    }
}
