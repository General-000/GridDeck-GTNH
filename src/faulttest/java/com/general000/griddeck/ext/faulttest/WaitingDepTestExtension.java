package com.general000.griddeck.ext.faulttest;

import java.util.Collections;
import java.util.Set;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;

/**
 * Compiled ONLY with -PenableFaultTest. Declares a hard dependency on example.echo.v1
 * to verify WAITING_DEP -> ENABLED automatic recovery (V6).
 */
public final class WaitingDepTestExtension implements GridDeckExtension {

    @Override
    public String id() {
        return "waitdep_test";
    }

    @Override
    public String displayName() {
        return "Waiting Dependency Test";
    }

    @Override
    public String version() {
        return "1.0.0";
    }

    @Override
    public Set<String> requires() {
        return Collections.singleton("example.echo.v1");
    }

    @Override
    public void onEnable(GridDeckContext ctx) {
        ctx.logger().info("WaitingDepTestExtension enabled because example.echo.v1 is ready!");
    }

    @Override
    public void onDisable() {}

    @Override
    public Set<String> providedPanels() {
        return Collections.emptySet();
    }

    @Override
    public Set<String> capabilities() {
        return Collections.singleton("ext.waitdep_test.ready");
    }
}
