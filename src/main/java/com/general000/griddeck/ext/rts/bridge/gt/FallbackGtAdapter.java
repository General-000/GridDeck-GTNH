package com.general000.griddeck.ext.rts.bridge.gt;

import net.minecraft.tileentity.TileEntity;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.rts.model.RtsMachineInfo;

/**
 * No-op GT adapter used when GregTech 5 Unofficial is absent or reflection probe fails.
 */
public final class FallbackGtAdapter implements GtMachineAdapter {

    @Override
    public boolean isAvailable() {
        return false;
    }

    @Override
    public RtsMachineInfo inspect(TileEntity te, int x, int y, int z, AssetRegistry assets) {
        return null;
    }
}
