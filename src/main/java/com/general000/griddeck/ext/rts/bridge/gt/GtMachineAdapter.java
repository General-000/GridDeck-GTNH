package com.general000.griddeck.ext.rts.bridge.gt;

import net.minecraft.tileentity.TileEntity;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.rts.model.RtsControlResult;
import com.general000.griddeck.ext.rts.model.RtsMachineInfo;

/**
 * Isolated GT5U machine/pipe/multiblock inspection &amp; safe tool-control adapter inside {@code ext/rts/bridge/gt/}.
 * Implemented strictly via startup-cached reflection so {@code ext.rts} compiles with zero GT5U Gradle deps.
 */
public interface GtMachineAdapter {

    boolean isAvailable();

    /**
     * Inspects an already-loaded, non-invalid {@link TileEntity}.
     * Returns {@code null} if {@code te} is not a GT5U machine/pipe.
     */
    RtsMachineInfo inspect(TileEntity te, int x, int y, int z, AssetRegistry assets);

    /**
     * Executes a single safe GT5U tool/control action on an already-loaded TileEntity on the server main thread.
     * Enforces GT5U {@code privateAccess()} ownership checks and refuses pipes.
     */
    RtsControlResult executeAction(TileEntity te, int x, int y, int z, String action,
        String callerUser, boolean isOp, boolean allowRemoteFix);
}
