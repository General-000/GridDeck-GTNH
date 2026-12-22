package com.general000.griddeck.core.host;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.asset.AssetCacheService;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.contract.ContractBus;
import com.general000.griddeck.core.network.NetworkRegistry;
import com.general000.griddeck.core.perf.PerfDiagnosticsProbe;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.security.SecretVault;
import com.general000.griddeck.core.session.SessionManager;
import com.general000.griddeck.core.spi.ExtensionState;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.tier.TierGovernor;

/**
 * Extension discovery, preInit block-retaining registration, dependency resolution with {@code WAITING_DEP}
 * automatic recovery, bulkhead exception isolation, circuit-breaker management, and admin lifecycle control.
 */
public final class ExtensionHost implements CoreScheduler.ExtensionFaultSink {

    private static final Pattern VALID_ID = Pattern.compile("^[a-z][a-z0-9_]{1,23}$");

    public interface StateListener {
        void onExtensionStateChanged(String extId, ExtensionState newState, String reason);
        void onCapabilitiesChanged();
    }

    private final int coreApiVersion;
    private final Logger log;
    private final CoreConfig config;
    private final CoreScheduler scheduler;
    private final SessionManager sessionManager;
    private final ContractBus contractBus;
    private final TierGovernor tierGovernor;
    private final AssetCacheService assetCache;
    private volatile PerfDiagnosticsProbe perfProbe;
    private volatile NetworkRegistry networkRegistry;
    private volatile SecretVault secretVault;

    private final Map<String, ExtensionContainer> containers = new ConcurrentHashMap<String, ExtensionContainer>();
    private final List<String> discoveryOrder = new ArrayList<String>();
    private volatile StateListener stateListener;
    private volatile boolean serverRunning = false;

    public ExtensionHost(int coreApiVersion, Logger log, CoreConfig config, CoreScheduler scheduler,
        SessionManager sessionManager, ContractBus contractBus, TierGovernor tierGovernor,
        AssetCacheService assetCache) {
        this.coreApiVersion = coreApiVersion;
        this.log = log;
        this.config = config;
        this.scheduler = scheduler;
        this.sessionManager = sessionManager;
        this.contractBus = contractBus;
        this.tierGovernor = tierGovernor;
        this.assetCache = assetCache;

        this.scheduler.setFaultSink(this);
        this.contractBus.setFaultSink(this);
        this.contractBus.setOnContractProvided(contractKey -> reevaluateWaitingDeps());
    }

    public void attachTelemetry(PerfDiagnosticsProbe perfProbe, NetworkRegistry networkRegistry) {
        attachTelemetry(perfProbe, networkRegistry, null);
    }

    public void attachTelemetry(PerfDiagnosticsProbe perfProbe, NetworkRegistry networkRegistry,
        SecretVault secretVault) {
        this.perfProbe = perfProbe;
        this.networkRegistry = networkRegistry;
        this.secretVault = secretVault;
    }

    public void setStateListener(StateListener listener) {
        this.stateListener = listener;
    }

    /**
     * Discovers extensions via ServiceLoader.
     */
    public synchronized void discoverFromServiceLoader(ClassLoader classLoader) {
        ServiceLoader<GridDeckExtension> loader = ServiceLoader.load(GridDeckExtension.class, classLoader);
        List<GridDeckExtension> found = new ArrayList<GridDeckExtension>();
        for (GridDeckExtension ext : loader) {
            found.add(ext);
        }
        discoverExtensions(found);
    }

    /**
     * Registers a supplied list of extensions (used directly by unit tests and {@link #discoverFromServiceLoader}).
     */
    public synchronized void discoverExtensions(Collection<GridDeckExtension> extensions) {
        for (GridDeckExtension ext : extensions) {
            if (ext == null) continue;
            String rawId = ext.id();
            String id = rawId == null ? "invalid_" + System.identityHashCode(ext) : rawId.trim();
            ExtensionContainer container = new ExtensionContainer(id, ext);

            if (rawId == null || !VALID_ID.matcher(id).matches()) {
                container.setState(ExtensionState.REJECTED, "Invalid extension id: " + rawId);
                containers.put(id, container);
                discoveryOrder.add(id);
                log.error("[GridDeck] Extension REJECTED (invalid id): " + rawId);
                continue;
            }
            if (containers.containsKey(id)) {
                log.error("[GridDeck] Duplicate extension id ignored: " + id);
                continue;
            }
            if (ext.minCoreApi() > coreApiVersion) {
                container.setState(
                    ExtensionState.REJECTED,
                    "Requires coreApiVersion >= " + ext.minCoreApi() + ", current is " + coreApiVersion);
                containers.put(id, container);
                discoveryOrder.add(id);
                log.warn("[GridDeck] Extension '{}' REJECTED: {}", id, container.getStatusReason());
                continue;
            }

            containers.put(id, container);
            discoveryOrder.add(id);
        }
    }

    /**
     * Forge FMLPreInitializationEvent hook: runs {@link GridDeckExtension#onRegister} for every non-REJECTED
     * extension regardless of config enabled flag, so blocks/items are always retained in saves.
     */
    public synchronized void runPreInitRegistration() {
        for (String id : discoveryOrder) {
            ExtensionContainer c = containers.get(id);
            if (c == null || c.getState() == ExtensionState.REJECTED) {
                continue;
            }
            BlockPlaceholderGuard guard = new BlockPlaceholderGuard(id, () -> c.isActive());
            c.setRegistrationGuard(guard);
            try {
                c.extension.onRegister(guard);
                c.setState(ExtensionState.REGISTERED, "preInit registration complete");
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                c.recordErrorSummary("preInit: " + t.getMessage());
                c.setState(ExtensionState.REJECTED, "onRegister failed: " + t.getMessage());
                log.error("[GridDeck] Extension '{}' failed in onRegister", id, t);
            } finally {
                guard.seal();
            }
        }
    }

    /**
     * Activates all configured-enabled extensions at server startup, automatically retrying WAITING_DEP passes
     * up to N rounds (with circular dependency protection).
     */
    public synchronized void startAllForServer() {
        serverRunning = true;
        for (String id : discoveryOrder) {
            ExtensionContainer c = containers.get(id);
            if (c == null || c.getState() == ExtensionState.REJECTED) {
                continue;
            }
            boolean enabledInCfg = config.isExtensionEnabledInConfig(id, true);
            c.setRuntimeOverride(false);
            if (!enabledInCfg) {
                transition(c, ExtensionState.DISABLED, "Disabled in config/griddeck.cfg");
            } else {
                tryEnableInternal(c, false);
            }
        }
        // Final sweep in case extensions were discovered out-of-order
        reevaluateWaitingDeps();

        // Start periodic circuit-breaker cooldown monitor
        scheduler.scheduleAsync("__core", "breaker_monitor", () -> checkBreakerAutoRetries(), 5000L);
    }

    public synchronized void notifyServerStopping() {
        for (int i = discoveryOrder.size() - 1; i >= 0; i--) {
            ExtensionContainer c = containers.get(discoveryOrder.get(i));
            if (c != null && c.isActive()) {
                try {
                    c.extension.onServerStopping();
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError) {
                        throw (VirtualMachineError) t;
                    }
                    log.warn("[GridDeck] Extension '{}' threw in onServerStopping()", c.id, t);
                }
            }
        }
    }

    public synchronized void stopAllForServer() {
        serverRunning = false;
        for (int i = discoveryOrder.size() - 1; i >= 0; i--) {
            ExtensionContainer c = containers.get(discoveryOrder.get(i));
            if (c != null && c.isActive()) {
                deactivateInternal(c, ExtensionState.REGISTERED, "Server stopped");
            }
        }
    }

    /**
     * Re-evaluates all {@link ExtensionState#WAITING_DEP} extensions.
     * Bounded by container count so circular {@code requires} never loops infinitely.
     */
    public synchronized int reevaluateWaitingDeps() {
        if (!serverRunning) {
            return 0;
        }
        int totalActivated = 0;
        int maxPasses = Math.max(1, containers.size());
        for (int pass = 0; pass < maxPasses; pass++) {
            int activatedThisPass = 0;
            for (String id : discoveryOrder) {
                ExtensionContainer c = containers.get(id);
                if (c != null && c.getState() == ExtensionState.WAITING_DEP) {
                    if (allRequiredContractsAvailable(c)) {
                        if (tryEnableInternal(c, false)) {
                            activatedThisPass++;
                            totalActivated++;
                        }
                    }
                }
            }
            if (activatedThisPass == 0) {
                break;
            }
        }
        return totalActivated;
    }

    public synchronized String enableExtension(String id, boolean persist) {
        ExtensionContainer c = containers.get(id);
        if (c == null) {
            return "未找到扩展: " + id;
        }
        if (c.getState() == ExtensionState.REJECTED) {
            return "扩展 '" + id + "' 处于 REJECTED 终态，无法启用: " + c.getStatusReason();
        }
        if (persist) {
            config.persistExtensionEnabled(id, true);
            c.setRuntimeOverride(false);
        } else {
            boolean cfgVal = config.isExtensionEnabledInConfig(id, true);
            c.setRuntimeOverride(!cfgVal);
        }
        c.circuitBreaker.reset();
        c.quota.reset();
        tryEnableInternal(c, true);
        reevaluateWaitingDeps();
        return "扩展 '" + id + "' 当前状态: " + c.getState()
            + (c.getStatusReason().isEmpty() ? "" : " (" + c.getStatusReason() + ")")
            + (persist ? " [已写入配置]" : " [仅内存生效]");
    }

    public synchronized String disableExtension(String id, boolean persist) {
        ExtensionContainer c = containers.get(id);
        if (c == null) {
            return "未找到扩展: " + id;
        }
        if (c.getState() == ExtensionState.REJECTED) {
            return "扩展 '" + id + "' 处于 REJECTED 状态";
        }
        if (persist) {
            config.persistExtensionEnabled(id, false);
            c.setRuntimeOverride(false);
        } else {
            boolean cfgVal = config.isExtensionEnabledInConfig(id, true);
            c.setRuntimeOverride(cfgVal);
        }
        deactivateInternal(c, ExtensionState.DISABLED, persist ? "Disabled persistently" : "Disabled by runtime command");
        return "扩展 '" + id + "' 已关闭（方块注册已保留）" + (persist ? " [已写入配置]" : " [仅内存生效]");
    }

    public synchronized String resetExtension(String id) {
        ExtensionContainer c = containers.get(id);
        if (c == null) {
            return "未找到扩展: " + id;
        }
        if (c.getState() == ExtensionState.REJECTED) {
            return "扩展 '" + id + "' 为 REJECTED 终态，无法重置: " + c.getStatusReason();
        }
        c.circuitBreaker.reset();
        c.quota.reset();
        if (c.isActive()) {
            transition(c, ExtensionState.ENABLED, "Reset by admin");
            return "扩展 '" + id + "' 计数器已重置，状态: ENABLED";
        }
        tryEnableInternal(c, true);
        reevaluateWaitingDeps();
        return "扩展 '" + id + "' 已重置，当前状态: " + c.getState();
    }

    public synchronized int reloadWaiting() {
        return reevaluateWaitingDeps();
    }

    public ExtensionContainer getContainer(String id) {
        return id == null ? null : containers.get(id);
    }

    public List<ExtensionContainer> listContainers() {
        List<ExtensionContainer> list = new ArrayList<ExtensionContainer>(discoveryOrder.size());
        for (String id : discoveryOrder) {
            ExtensionContainer c = containers.get(id);
            if (c != null) list.add(c);
        }
        return Collections.unmodifiableList(list);
    }

    public Set<String> aggregateCapabilities() {
        Set<String> caps = new LinkedHashSet<String>();
        for (ExtensionContainer c : listContainers()) {
            if (c.isActive()) {
                try {
                    Set<String> extCaps = c.extension.capabilities();
                    if (extCaps != null) {
                        caps.addAll(extCaps);
                    }
                } catch (Throwable t) {
                    onExtensionException(c.id, "capabilities", t);
                }
            }
        }
        return caps;
    }

    public List<Map<String, Object>> buildHelloExtensions() {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        for (ExtensionContainer c : listContainers()) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("id", c.id);
            m.put("name", c.extension.displayName());
            m.put("version", c.extension.version());
            m.put("state", c.getState().name());
            m.put("reason", c.getStatusReason());
            m.put("panels", c.isActive() ? new ArrayList<String>(c.extension.providedPanels()) : Collections.emptyList());
            m.put("tierParams", c.isActive() ? tierGovernor.describeParamsForHello(c.id) : Collections.emptyList());
            list.add(m);
        }
        return list;
    }

    public List<Map<String, Object>> buildAdminDiagnostics() {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        long now = System.currentTimeMillis();
        for (ExtensionContainer c : listContainers()) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("id", c.id);
            m.put("name", c.extension.displayName());
            m.put("version", c.extension.version());
            m.put("minCoreApi", Integer.valueOf(c.extension.minCoreApi()));
            m.put("state", c.getState().name());
            m.put("reason", c.getStatusReason());
            m.put("runtimeOverride", Boolean.valueOf(c.isRuntimeOverride()));
            m.put("requires", new ArrayList<String>(c.extension.requires()));
            m.put("recentFailures", Integer.valueOf(c.circuitBreaker.recentFailureCount(now)));
            m.put("autoRetries", Integer.valueOf(c.circuitBreaker.getAutoRetryCount()));
            m.put("quota", c.quota.snapshot(scheduler.getExtensionTaskCount(c.id)));
            m.put("recentErrors", c.getRecentErrors());
            if (c.getRegistrationGuard() != null) {
                m.put("registeredBlocks", c.getRegistrationGuard().getRegisteredBlocks());
            }
            list.add(m);
        }
        return list;
    }

    @Override
    public void onExtensionException(String extId, String context, Throwable t) {
        ExtensionContainer c = containers.get(extId);
        if (c == null) {
            return;
        }
        String summary = context + ": " + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
        c.recordErrorSummary(summary);
        log.warn("[GridDeck] Extension '{}' fault in {}", extId, summary);

        long now = System.currentTimeMillis();
        boolean justTripped = c.circuitBreaker.recordFailure(now);
        if (justTripped) {
            synchronized (this) {
                if (c.isActive()) {
                    deactivateInternal(c, ExtensionState.TRIPPED, "Tripped after repeated exceptions: " + summary);
                }
            }
        }
    }

    @Override
    public void onExtensionWatchdogSlow(String extId, String context, double elapsedMs) {
        ExtensionContainer c = containers.get(extId);
        if (c == null) return;
        c.quota.recordWatchdogAlert(elapsedMs);
        String msg = String.format("Watchdog slow %s (%.1fms > 50ms)", context, elapsedMs);
        c.recordErrorSummary(msg);
        log.warn("[GridDeck] Extension '{}' {}", extId, msg);
    }

    @Override
    public void onExtensionTickQuotaOverrun(String extId, double elapsedMs) {
        ExtensionContainer c = containers.get(extId);
        if (c == null || !c.isActive()) return;
        boolean shouldDegrade = c.quota.recordTickOverrun(elapsedMs);
        if (shouldDegrade && c.getState() == ExtensionState.ENABLED) {
            synchronized (this) {
                if (c.getState() == ExtensionState.ENABLED) {
                    transition(c, ExtensionState.DEGRADED,
                        String.format("Sustained tick quota overrun (%.2fms > %.2fms)", elapsedMs, config.defaultExtTickQuotaMs));
                }
            }
        }
    }

    @Override
    public void onExtensionTickHealthy(String extId) {
        ExtensionContainer c = containers.get(extId);
        if (c == null) return;
        c.quota.recordTickHealthy();
    }

    private boolean tryEnableInternal(ExtensionContainer c, boolean manual) {
        if (!allRequiredContractsAvailable(c)) {
            List<String> missing = missingContracts(c);
            transition(c, ExtensionState.WAITING_DEP, "Waiting for contracts: " + missing);
            return false;
        }
        ScopedContextImpl ctx = new ScopedContextImpl(
            coreApiVersion, c, config, scheduler, sessionManager, contractBus, tierGovernor, assetCache,
            perfProbe, networkRegistry, secretVault,
            () -> {
                StateListener l = stateListener;
                if (l != null) l.onCapabilitiesChanged();
            });
        try {
            c.setState(ExtensionState.ENABLED, "");
            c.extension.onEnable(ctx);
            c.circuitBreaker.markHealthy();
            transition(c, ExtensionState.ENABLED, manual ? "Enabled" : "Started");
            return true;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            c.recordErrorSummary("onEnable: " + t.getMessage());
            cleanupResources(c);
            boolean tripped = c.circuitBreaker.recordFailure(System.currentTimeMillis());
            transition(c, tripped ? ExtensionState.TRIPPED : ExtensionState.DISABLED, "onEnable failed: " + t.getMessage());
            log.error("[GridDeck] Extension '{}' failed in onEnable", c.id, t);
            return false;
        }
    }

    private void deactivateInternal(ExtensionContainer c, ExtensionState targetState, String reason) {
        try {
            c.extension.onDisable();
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            c.recordErrorSummary("onDisable: " + t.getMessage());
            log.warn("[GridDeck] Extension '{}' threw during onDisable", c.id, t);
        } finally {
            cleanupResources(c);
            transition(c, targetState, reason);
        }
    }

    private void cleanupResources(ExtensionContainer c) {
        c.clearHandlers();
        scheduler.cancelAllForExtension(c.id);
        contractBus.unregisterAllForExtension(c.id);
        tierGovernor.clearForExtension(c.id);
        sessionManager.cleanupForExtension(c.id);
    }

    private void checkBreakerAutoRetries() {
        long now = System.currentTimeMillis();
        synchronized (this) {
            if (!serverRunning) return;
            for (String id : discoveryOrder) {
                ExtensionContainer c = containers.get(id);
                if (c == null || c.getState() != ExtensionState.TRIPPED) continue;
                if (c.circuitBreaker.hasExhaustedAutoRetries()) {
                    transition(c, ExtensionState.DISABLED, "Auto-retry exhausted (3/3)");
                } else if (c.circuitBreaker.isReadyForAutoRetry(now)) {
                    c.circuitBreaker.consumeAutoRetry(now);
                    log.info("[GridDeck] Auto-retrying tripped extension '{}' (attempt {})",
                        c.id, Integer.valueOf(c.circuitBreaker.getAutoRetryCount()));
                    tryEnableInternal(c, false);
                }
            }
        }
    }

    private boolean allRequiredContractsAvailable(ExtensionContainer c) {
        Set<String> reqs = c.extension.requires();
        if (reqs == null || reqs.isEmpty()) return true;
        for (String key : reqs) {
            if (!contractBus.isAvailable(key)) {
                return false;
            }
        }
        return true;
    }

    private List<String> missingContracts(ExtensionContainer c) {
        List<String> missing = new ArrayList<String>();
        Set<String> reqs = c.extension.requires();
        if (reqs != null) {
            for (String key : reqs) {
                if (!contractBus.isAvailable(key)) {
                    missing.add(key);
                }
            }
        }
        return missing;
    }

    private void transition(ExtensionContainer c, ExtensionState next, String reason) {
        ExtensionState prev = c.getState();
        c.setState(next, reason);
        StateListener l = stateListener;
        if (l != null && (prev != next || !reason.isEmpty())) {
            l.onExtensionStateChanged(c.id, next, reason);
            l.onCapabilitiesChanged();
        }
    }
}
