package com.general000.griddeck;

import java.util.List;

import com.general000.griddeck.client.ClientIconRenderer;
import com.general000.griddeck.icon.IconCache;

import cpw.mods.fml.common.FMLCommonHandler;

public class ClientProxy extends CommonProxy {

    @Override
    public void preInit() {
        FMLCommonHandler.instance().bus().register(ClientIconRenderer.INSTANCE);
    }

    @Override
    public void enqueueClientIconRequests(List<IconCache.IconDescriptor> items) {
        ClientIconRenderer.enqueue(items);
    }
}
