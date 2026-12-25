package com.example.griddeck.sample;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import com.google.gson.JsonElement;

import com.general000.griddeck.core.spi.AccessMode;
import com.general000.griddeck.core.spi.ContractHandler;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.ExtensionMessageHandler;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.spi.TopicActivityListener;

/**
 * Minimal out-of-tree, read-only, blockless external GridDeck extension sample.
 *
 * <p>Compiles strictly against {@code griddeck-api-<version>.jar} ({@code com.general000.griddeck.core.spi.*})
 * using Java 8 bytecode with zero references to GridDeck internal classes ({@code core.host}, {@code core.util},
 * {@code ext.*}) and zero Minecraft block/item/entity registrations.
 */
public final class SpiTrialExtension implements GridDeckExtension {

    public static final String EXT_ID = "spi_trial";
    public static final String VERSION = "1.0.0";
    private static final String TOPIC_LIVE = "live";
    private static final String TASK_HEARTBEAT = "heartbeat";

    private final AtomicLong liveTicks = new AtomicLong(0L);
    private final AtomicBoolean liveActive = new AtomicBoolean(false);
    private volatile long enabledAt = 0L;
    private volatile GridDeckContext ctx;

    /** Required public no-arg constructor for ServiceLoader discovery. */
    public SpiTrialExtension() {
    }

    @Override
    public String id() {
        return EXT_ID;
    }

    @Override
    public String displayName() {
        return "SPI Trial Sample";
    }

    @Override
    public String version() {
        return VERSION;
    }

    @Override
    public int minCoreApi() {
        return 4;
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.emptySet();
    }

    @Override
    public Set<String> capabilities() {
        return Collections.singleton("ext.spi_trial.read");
    }

    @Override
    public void onEnable(final GridDeckContext context) {
        this.ctx = context;
        this.enabledAt = System.currentTimeMillis();
        this.liveTicks.set(0L);
        this.liveActive.set(false);

        context.registerHandler("summary", AccessMode.READ_ONLY, new ExtensionMessageHandler() {
            @Override
            public Object handle(String sessionId, String username, boolean isOp, JsonElement payload) {
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("ok", Boolean.TRUE);
                out.put("extId", EXT_ID);
                out.put("version", VERSION);
                out.put("coreApi", Integer.valueOf(context.coreApiVersion()));
                out.put("actor", context.sessions().getUsername(sessionId));
                out.put("role", context.sessions().getRole(sessionId));
                out.put("op", Boolean.valueOf(context.sessions().isOp(sessionId)));
                out.put("serverOnlyMode", Boolean.valueOf(context.isServerOnlyMode()));
                out.put("enabledAt", Long.valueOf(enabledAt));
                out.put("liveActive", Boolean.valueOf(liveActive.get()));
                out.put("liveTicks", Long.valueOf(liveTicks.get()));
                out.put("vitals", context.perfVitals());
                return out;
            }
        });

        context.contracts().provide("ping", 1, ExecutionMode.ASYNC, new ContractHandler() {
            @Override
            public CompletableFuture<ContractResult> handle(Object payload) {
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("pong", Boolean.TRUE);
                out.put("extId", EXT_ID);
                out.put("version", VERSION);
                out.put("liveTicks", Long.valueOf(liveTicks.get()));
                return CompletableFuture.completedFuture(ContractResult.ok(out));
            }
        });

        context.onTopicActivity(TOPIC_LIVE, new TopicActivityListener() {
            @Override
            public void onTopicActivityChanged(String subTopic, int subscriberCount, boolean active) {
                if (active) {
                    if (liveActive.compareAndSet(false, true)) {
                        long periodMs = Math.max(1000L, context.scanCadenceMs());
                        context.scheduleAsync(TASK_HEARTBEAT, new Runnable() {
                            @Override
                            public void run() {
                                if (context.isScanningPaused()) {
                                    return;
                                }
                                long seq = liveTicks.incrementAndGet();
                                Map<String, Object> event = new LinkedHashMap<String, Object>();
                                event.put("seq", Long.valueOf(seq));
                                event.put("tps", Double.valueOf(context.currentTps()));
                                event.put("mspt", Double.valueOf(context.currentMspt()));
                                context.publishText(TOPIC_LIVE, "ext.spi_trial.live", event);
                            }
                        }, periodMs);
                    }
                } else {
                    if (liveActive.compareAndSet(true, false)) {
                        context.cancelTask(TASK_HEARTBEAT);
                    }
                }
            }
        });

        context.reportBridgeHealth("pure_spi", "ACTIVE", VERSION, "Out-of-tree read-only SPI sample active");
    }

    @Override
    public void onDisable() {
        GridDeckContext current = this.ctx;
        this.liveActive.set(false);
        if (current != null) {
            current.cancelTask(TASK_HEARTBEAT);
        }
        this.ctx = null;
    }
}
