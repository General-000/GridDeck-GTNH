package com.general000.griddeck.ext.faulttest;

import java.util.Collections;
import java.util.Set;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;

/**
 * Compiled ONLY with -PenableFaultTest. Declares minCoreApi = 999 to verify REJECTED state (V6).
 */
public final class BadApiTestExtension implements GridDeckExtension {

    @Override
    public String id() {
        return "badapi_test";
    }

    @Override
    public String displayName() {
        return "Incompatible API Test";
    }

    @Override
    public String version() {
        return "9.9.9";
    }

    @Override
    public int minCoreApi() {
        return 999;
    }

    @Override
    public void onEnable(GridDeckContext ctx) {}

    @Override
    public void onDisable() {}

    @Override
    public Set<String> providedPanels() {
        return Collections.emptySet();
    }

    @Override
    public Set<String> capabilities() {
        return Collections.emptySet();
    }
}
