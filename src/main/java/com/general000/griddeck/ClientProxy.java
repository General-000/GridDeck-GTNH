package com.general000.griddeck;

import com.general000.griddeck.client.icon.ClientIconRenderer;
import com.general000.griddeck.core.asset.IconSyncNetwork;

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
    }
}
