package com.general000.griddeck;

import com.general000.griddeck.client.icon.ClientIconRenderer;
import com.general000.griddeck.client.render.RenderGroundRover;
import com.general000.griddeck.client.render.RenderScoutDrone;
import com.general000.griddeck.core.asset.IconSyncNetwork;
import com.general000.griddeck.ext.vehicle.bridge.EntityGroundRover;
import com.general000.griddeck.ext.vehicle.bridge.EntityScoutDrone;

import cpw.mods.fml.client.registry.RenderingRegistry;
import cpw.mods.fml.common.FMLCommonHandler;

public class ClientProxy extends CommonProxy {

    @Override
    public void onPreInit() {
        IconSyncNetwork.setClientRequestHandler(items -> ClientIconRenderer.enqueue(items));
        IconSyncNetwork.setClientNameHandler(items -> ClientIconRenderer.resolveAndUploadNames(items));
    }

    @Override
    public void onInit() {
        FMLCommonHandler.instance().bus().register(ClientIconRenderer.INSTANCE);
        RenderingRegistry.registerEntityRenderingHandler(EntityScoutDrone.class, new RenderScoutDrone());
        RenderingRegistry.registerEntityRenderingHandler(EntityGroundRover.class, new RenderGroundRover());
    }
}
