package com.general000.griddeck.ext.rts.bridge.gt;

import net.minecraft.tileentity.TileEntity;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.rts.model.RtsControlResult;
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

    @Override
    public RtsControlResult executeAction(TileEntity te, int x, int y, int z, String action,
        String callerUser, boolean isOp, boolean allowRemoteFix) {
        return RtsControlResult.error(x, y, z, "gt_unavailable", "服务端未检测到 GregTech 5U");
    }
}
