package com.general000.griddeck.core.host;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import org.apache.logging.log4j.Logger;

import cpw.mods.fml.common.Loader;

import com.general000.griddeck.core.asset.AssetCacheService;
import com.general000.griddeck.core.audit.AuditLogger;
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
 *
 * <p>Lock discipline: internal state mutations hold {@code stateLock} briefly; extension lifecycle callbacks
 * ({@code onEnable}/{@code onDisable}/{@code onServerStopping}) and {@link StateListener} broadcasts NEVER
 * run while holding {@code stateLock} or the fault-sink monitor, preventing lock-inversion deadlocks.
 */
public final class ExtensionHost implements CoreScheduler.ExtensionFaultSink {

    private static final Pattern VALID_ID = Pattern.compile("^[a-z][a-z0-9_]{1,23}$");
    private static final String SERVICE_RESOURCE =
        "META-INF/services/" + GridDeckExtension.class.getName();

    public static final class DiscoveryFailure {
        public final String providerClass;
        public final String sourceLocation;
        public final String errorType;
        public final String message;
        public final long recordedAt;

        public DiscoveryFailure(String providerClass, String sourceLocation, String errorType,
            String message, long recordedAt) {
            this.providerClass = providerClass == null ? "" : providerClass;
            this.sourceLocation = sourceLocation == null ? "" : sourceLocation;
            this.errorType = errorType == null ? "UNKNOWN" : errorType;
            this.message = message == null ? "" : message;
            this.recordedAt = recordedAt;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("providerClass", providerClass);
            m.put("sourceLocation", sourceLocation);
            m.put("errorType", errorType);
            m.put("message", message);
            m.put("recordedAt", Long.valueOf(recordedAt));
            return m;
        }
    }

    public interface StateListener {
        void onExtensionStateChanged(String extId, ExtensionState newState, String reason);
        void onCapabilitiesChanged();
    }

    public static final class BridgeHealthEntry {
        public final String extId;
        public final String bridge;
        public final String status;
        public final String detectedVersion;
        public final String detail;
        public final long updatedAt;

        public BridgeHealthEntry(String extId, String bridge, String status, String detectedVersion,
            String detail, long updatedAt) {
            this.extId = extId;
            this.bridge = bridge;
            this.status = status;
            this.detectedVersion = detectedVersion;
            this.detail = detail;
            this.updatedAt = updatedAt;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("extId", extId);
            m.put("bridge", bridge);
            m.put("status", status);
            m.put("detectedVersion", detectedVersion);
            m.put("detail", detail);
            m.put("updatedAt", Long.valueOf(updatedAt));
            return m;
        }
    }

    private static final class StateEvent {
        final String extId;
        final ExtensionState next;
        final String reason;

        StateEvent(String extId, ExtensionState next, String reason) {
            this.extId = extId;
            this.next = next;
            this.reason = reason;
        }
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
    private volatile AuditLogger auditLogger;

    private final Object stateLock = new Object();
    private final Map<String, ExtensionContainer> containers = new ConcurrentHashMap<String, ExtensionContainer>();
    private final Map<String, BridgeHealthEntry> bridgeHealth = new ConcurrentHashMap<String, BridgeHealthEntry>();
    private final List<DiscoveryFailure> discoveryFailures = new CopyOnWriteArrayList<DiscoveryFailure>();
    private final List<String> discoveryOrder = new ArrayList<String>();
    private volatile StateListener stateListener;
    private volatile boolean serverRunning = false;
    private volatile Predicate<String> modLoadedChecker = ExtensionHost::isForgeModLoaded;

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
        this.sessionManager.setFaultSink(this);
        this.tierGovernor.setFaultSink(this);
        this.contractBus.setOnContractProvided(contractKey -> reevaluateWaitingDeps());
    }

    public void attachTelemetry(PerfDiagnosticsProbe perfProbe, NetworkRegistry networkRegistry) {
        attachTelemetry(perfProbe, networkRegistry, null, null);
    }

    public void attachTelemetry(PerfDiagnosticsProbe perfProbe, NetworkRegistry networkRegistry,
        SecretVault secretVault) {
        attachTelemetry(perfProbe, networkRegistry, secretVault, null);
    }

    public void attachTelemetry(PerfDiagnosticsProbe perfProbe, NetworkRegistry networkRegistry,
        SecretVault secretVault, AuditLogger auditLogger) {
        this.perfProbe = perfProbe;
        this.networkRegistry = networkRegistry;
        this.secretVault = secretVault;
        this.auditLogger = auditLogger;
    }

    public void reportBridgeHealth(String extId, String bridge, String status, String detectedVersion, String detail) {
        if (extId == null || extId.trim().isEmpty() || bridge == null || bridge.trim().isEmpty()) {
            return;
        }
        String cleanExt = extId.trim();
        String cleanBridge = bridge.trim();
        String normStatus = (status == null || status.trim().isEmpty())
            ? "ACTIVE" : status.trim().toUpperCase(Locale.ROOT);
        String ver = detectedVersion == null ? "" : detectedVersion.trim();
        String det = detail == null ? "" : detail.trim();
        BridgeHealthEntry entry = new BridgeHealthEntry(
            cleanExt, cleanBridge, normStatus, ver, det, System.currentTimeMillis());
        bridgeHealth.put(cleanExt + ":" + cleanBridge, entry);
    }

    public List<Map<String, Object>> getBridgeHealthList() {
        List<BridgeHealthEntry> list = new ArrayList<BridgeHealthEntry>(bridgeHealth.values());
        Collections.sort(list, new Comparator<BridgeHealthEntry>() {
            @Override
            public int compare(BridgeHealthEntry a, BridgeHealthEntry b) {
                int c = a.extId.compareTo(b.extId);
                return c != 0 ? c : a.bridge.compareTo(b.bridge);
            }
        });
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>(list.size());
        for (BridgeHealthEntry e : list) {
            out.add(e.toMap());
        }
        return out;
    }

    public List<Map<String, Object>> getBridgeHealthForExtension(String extId) {
        if (extId == null || extId.trim().isEmpty()) {
            return Collections.emptyList();
        }
        List<BridgeHealthEntry> matched = new ArrayList<BridgeHealthEntry>();
        for (BridgeHealthEntry e : bridgeHealth.values()) {
            if (extId.equals(e.extId)) {
                matched.add(e);
            }
        }
        Collections.sort(matched, new Comparator<BridgeHealthEntry>() {
            @Override
            public int compare(BridgeHealthEntry a, BridgeHealthEntry b) {
                return a.bridge.compareTo(b.bridge);
            }
        });
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>(matched.size());
        for (BridgeHealthEntry e : matched) {
            out.add(e.toMap());
        }
        return out;
    }

    public void setStateListener(StateListener listener) {
        this.stateListener = listener;
    }

    /** Overrides the Forge mod presence checker (used by unit tests to simulate modded vs vanilla GTNH). */
    public void setModLoadedChecker(Predicate<String> checker) {
        this.modLoadedChecker = checker != null ? checker : ExtensionHost::isForgeModLoaded;
    }

    public boolean isModLoaded(String modId) {
        if (modId == null || modId.trim().isEmpty()) {
            return false;
        }
        try {
            return modLoadedChecker.test(modId.trim());
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return false;
        }
    }

    private static boolean isForgeModLoaded(String modId) {
        try {
            return Loader.isModLoaded(modId);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return false;
        }
    }

    public List<DiscoveryFailure> getDiscoveryFailures() {
        return Collections.unmodifiableList(new ArrayList<DiscoveryFailure>(discoveryFailures));
    }

    public List<Map<String, Object>> buildDiscoveryFailureMaps() {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>(discoveryFailures.size());
        for (DiscoveryFailure f : discoveryFailures) {
            out.add(f.toMap());
        }
        return out;
    }

    /**
     * Discovers extensions from {@code META-INF/services/com.general000.griddeck.core.spi.GridDeckExtension}
     * with per-provider fault isolation and originating JAR/resource diagnostics.
     *
     * <p>Unlike a raw {@code for (GridDeckExtension e : ServiceLoader.load(...))} loop, a single broken
     * provider JAR (missing class, failed static initializer, throwing constructor, or invalid type) never
     * aborts discovery of remaining healthy extension JARs.
     */
    public void discoverFromServiceLoader(ClassLoader classLoader) {
        ClassLoader effectiveLoader = classLoader != null ? classLoader : GridDeckExtension.class.getClassLoader();
        if (effectiveLoader == null) {
            effectiveLoader = ClassLoader.getSystemClassLoader();
        }
        Enumeration<URL> resources;
        try {
            resources = effectiveLoader.getResources(SERVICE_RESOURCE);
        } catch (IOException ioe) {
            recordDiscoveryFailure("", SERVICE_RESOURCE, "SERVICE_FILE_IO",
                "Failed to enumerate service descriptors: " + ioe.getMessage());
            log.error("[GridDeck] Failed to enumerate {}", SERVICE_RESOURCE, ioe);
            return;
        }

        Set<String> seenProviderClasses = new LinkedHashSet<String>();
        while (resources != null && resources.hasMoreElements()) {
            URL resUrl = resources.nextElement();
            String resourceSource = describeResourceSource(resUrl);
            List<String> providerNames = readServiceProviderNames(resUrl, resourceSource);
            for (String className : providerNames) {
                if (!seenProviderClasses.add(className)) {
                    continue;
                }
                loadSingleProviderIsolated(className, effectiveLoader, resourceSource);
            }
        }
    }

    private List<String> readServiceProviderNames(URL resUrl, String resourceSource) {
        List<String> names = new ArrayList<String>();
        try (BufferedReader reader = new BufferedReader(
            new InputStreamReader(resUrl.openStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                int commentIdx = line.indexOf('#');
                if (commentIdx >= 0) {
                    line = line.substring(0, commentIdx);
                }
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) {
                    names.add(trimmed);
                }
            }
        } catch (IOException ioe) {
            recordDiscoveryFailure("", resourceSource, "SERVICE_FILE_IO",
                "Failed to read service descriptor: " + ioe.getMessage());
            log.error("[GridDeck] Failed to read service descriptor from {}", resourceSource, ioe);
        }
        return names;
    }

    private void loadSingleProviderIsolated(String className, ClassLoader loader, String resourceSource) {
        try {
            Class<?> rawClass = Class.forName(className, false, loader);
            String actualSource = describeClassSource(rawClass, resourceSource);
            if (!GridDeckExtension.class.isAssignableFrom(rawClass)) {
                recordDiscoveryFailure(className, actualSource, "INVALID_TYPE",
                    "Class does not implement GridDeckExtension");
                log.error("[GridDeck] Extension provider '{}' from {} does not implement GridDeckExtension",
                    className, actualSource);
                return;
            }
            Class<? extends GridDeckExtension> extClass = rawClass.asSubclass(GridDeckExtension.class);
            Constructor<? extends GridDeckExtension> ctor = extClass.getConstructor();
            GridDeckExtension ext = ctor.newInstance();
            discoverSingleExtension(ext, actualSource);
        } catch (ClassNotFoundException cnfe) {
            recordDiscoveryFailure(className, resourceSource, "CLASS_NOT_FOUND",
                "Provider class not found: " + safeErrorMessage(cnfe));
            log.error("[GridDeck] Extension provider '{}' declared in {} could not be found: {}",
                className, resourceSource, safeErrorMessage(cnfe));
        } catch (NoClassDefFoundError ncdfe) {
            recordDiscoveryFailure(className, resourceSource, "CLASS_NOT_FOUND",
                "Missing class dependency while loading provider: " + safeErrorMessage(ncdfe));
            log.error("[GridDeck] Extension provider '{}' from {} is missing a required class: {}",
                className, resourceSource, safeErrorMessage(ncdfe));
        } catch (InvocationTargetException ite) {
            Throwable cause = ite.getTargetException() != null ? ite.getTargetException() : ite;
            if (cause instanceof VirtualMachineError) {
                throw (VirtualMachineError) cause;
            }
            recordDiscoveryFailure(className, resourceSource, "INSTANTIATION_FAILED",
                "Provider constructor threw " + cause.getClass().getSimpleName() + ": " + safeErrorMessage(cause));
            log.error("[GridDeck] Extension provider '{}' from {} threw in constructor",
                className, resourceSource, cause);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            recordDiscoveryFailure(className, resourceSource, "INSTANTIATION_FAILED",
                t.getClass().getSimpleName() + ": " + safeErrorMessage(t));
            log.error("[GridDeck] Extension provider '{}' from {} failed during discovery",
                className, resourceSource, t);
        }
    }

    /**
     * Registers a supplied list of extensions (used directly by unit tests and programmatic callers).
     */
    public void discoverExtensions(Collection<GridDeckExtension> extensions) {
        if (extensions == null) {
            return;
        }
        for (GridDeckExtension ext : extensions) {
            if (ext == null) {
                continue;
            }
            String src = describeClassSource(ext.getClass(), "programmatic");
            discoverSingleExtension(ext, src);
        }
    }

    private void discoverSingleExtension(GridDeckExtension ext, String sourceLocation) {
        String providerClass = ext.getClass().getName();
        String rawId;
        int minApi;
        try {
            rawId = ext.id();
            minApi = ext.minCoreApi();
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            recordDiscoveryFailure(providerClass, sourceLocation, "METADATA_FAILED",
                "Failed to read extension metadata: " + safeErrorMessage(t));
            log.error("[GridDeck] Extension provider '{}' from {} failed reading metadata",
                providerClass, sourceLocation, t);
            return;
        }

        synchronized (stateLock) {
            String id = rawId == null ? "invalid_" + System.identityHashCode(ext) : rawId.trim();
            ExtensionContainer container = new ExtensionContainer(id, ext);
            container.setSourceLocation(sourceLocation);

            if (rawId == null || !VALID_ID.matcher(id).matches()) {
                container.setState(ExtensionState.REJECTED, "Invalid extension id: " + rawId);
                containers.put(id, container);
                discoveryOrder.add(id);
                recordDiscoveryFailure(providerClass, sourceLocation, "INVALID_ID",
                    "Invalid extension id '" + rawId + "'");
                log.error("[GridDeck] Extension REJECTED (invalid id '{}' from {})", rawId, sourceLocation);
                return;
            }
            if (containers.containsKey(id)) {
                ExtensionContainer existing = containers.get(id);
                String existingSource = existing != null ? existing.getSourceLocation() : "unknown";
                String msg = "Duplicate extension id '" + id + "' from " + sourceLocation
                    + " conflicts with already-loaded provider from " + existingSource;
                recordDiscoveryFailure(providerClass, sourceLocation, "DUPLICATE_ID", msg);
                log.error("[GridDeck] {}", msg);
                return;
            }
            if (minApi > coreApiVersion) {
                String reason = "Requires coreApiVersion >= " + minApi + ", current is " + coreApiVersion;
                container.setState(ExtensionState.REJECTED, reason);
                containers.put(id, container);
                discoveryOrder.add(id);
                recordDiscoveryFailure(providerClass, sourceLocation, "API_VERSION_UNSUPPORTED",
                    "Extension '" + id + "' " + reason);
                log.warn("[GridDeck] Extension '{}' from {} REJECTED: {}", id, sourceLocation, reason);
                return;
            }

            containers.put(id, container);
            discoveryOrder.add(id);
        }
    }

    private void recordDiscoveryFailure(String providerClass, String sourceLocation,
        String errorType, String message) {
        discoveryFailures.add(new DiscoveryFailure(
            providerClass, sourceLocation, errorType, message, System.currentTimeMillis()));
    }

    private static String safeErrorMessage(Throwable t) {
        if (t == null) {
            return "unknown";
        }
        String m = t.getMessage();
        return (m != null && !m.trim().isEmpty()) ? m.trim() : t.getClass().getSimpleName();
    }

    private static String describeClassSource(Class<?> cls, String fallback) {
        try {
            if (cls != null && cls.getProtectionDomain() != null) {
                CodeSource cs = cls.getProtectionDomain().getCodeSource();
                if (cs != null && cs.getLocation() != null) {
                    return describeResourceSource(cs.getLocation());
                }
            }
        } catch (Throwable ignored) {
            // SecurityManager or synthetic classloader may omit CodeSource; fall back to service descriptor source.
        }
        return fallback != null ? fallback : "";
    }

    private static String describeResourceSource(URL url) {
        if (url == null) {
            return "";
        }
        String raw = url.toString();
        int bang = raw.indexOf("!/");
        if (bang >= 0) {
            raw = raw.substring(0, bang);
        }
        if (raw.startsWith("jar:")) {
            raw = raw.substring(4);
        }
        int lastSlash = raw.lastIndexOf('/');
        if (lastSlash >= 0 && lastSlash + 1 < raw.length()) {
            String tail = raw.substring(lastSlash + 1);
            if (!tail.trim().isEmpty()) {
                return tail;
            }
        }
        return raw;
    }

    /**
     * Forge FMLPreInitializationEvent hook: runs {@link GridDeckExtension#onRegister} for every non-REJECTED
     * extension regardless of config enabled flag, so blocks/items are always retained in saves.
     */
    public void runPreInitRegistration() {
        List<ExtensionContainer> snapshot = listContainers();
        for (ExtensionContainer c : snapshot) {
            if (c == null || c.getState() == ExtensionState.REJECTED) {
                continue;
            }
            BlockPlaceholderGuard guard = new BlockPlaceholderGuard(c.id, () -> c.isActive(), log);
            guard.setServerOnlyMode(config.serverOnlyMode);
            c.setRegistrationGuard(guard);
            try {
                c.extension.onRegister(guard);
                c.setState(ExtensionState.REGISTERED, "preInit registration complete");
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                c.recordErrorSummary("preInit: " + t.getMessage());
                c.setState(ExtensionState.REJECTED, "onRegister failed: " + t.getMessage());
                log.error("[GridDeck] Extension '{}' failed in onRegister", c.id, t);
            } finally {
                guard.seal();
            }
        }
    }

    /**
     * Activates all configured-enabled extensions at server startup, automatically retrying WAITING_DEP passes
     * up to N rounds (with circular dependency protection).
     */
    public void startAllForServer() {
        serverRunning = true;
        List<ExtensionContainer> snapshot = listContainers();
        for (ExtensionContainer c : snapshot) {
            if (c == null || c.getState() == ExtensionState.REJECTED) {
                continue;
            }
            boolean enabledInCfg = config.isExtensionEnabledInConfig(c.id, c.extension.defaultEnabled());
            c.setRuntimeOverride(false);
            if (!enabledInCfg) {
                String disabledReason = c.extension.defaultEnabled()
                    ? "Disabled in config/griddeck.cfg"
                    : "Disabled by default (experimental; enable in config/griddeck.cfg or /gd ext enable)";
                StateEvent ev;
                synchronized (stateLock) {
                    ev = recordTransitionLocked(c, ExtensionState.DISABLED, disabledReason);
                }
                fireStateEvent(ev);
            } else {
                tryEnableInternal(c, false);
            }
        }
        // Final sweep in case extensions were discovered out-of-order
        reevaluateWaitingDeps();
        logBridgeHealthSummary();

        // Start periodic circuit-breaker cooldown monitor
        if (!scheduler.isStopped()) {
            scheduler.scheduleAsync("__core", "breaker_monitor", () -> checkBreakerAutoRetries(), 5000L);
        }
    }

    public void notifyServerStopping() {
        List<ExtensionContainer> snapshot = listContainers();
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            ExtensionContainer c = snapshot.get(i);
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

    public void stopAllForServer() {
        serverRunning = false;
        List<ExtensionContainer> snapshot = listContainers();
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            ExtensionContainer c = snapshot.get(i);
            if (c != null && c.isActive()) {
                deactivateInternal(c, ExtensionState.REGISTERED, "Server stopped");
            }
        }
    }

    /**
     * Resets transient server-run state on {@code FMLServerStoppedEvent} while retaining preInit
     * extension registrations for subsequent singleplayer world loads.
     */
    public void resetForServerStop() {
        synchronized (stateLock) {
            serverRunning = false;
            bridgeHealth.clear();
            for (ExtensionContainer c : containers.values()) {
                c.setRuntimeOverride(false);
                c.circuitBreaker.reset();
                c.quota.reset();
            }
        }
    }

    /**
     * Re-evaluates all {@link ExtensionState#WAITING_DEP} extensions.
     * Bounded by container count so circular {@code requires} never loops infinitely.
     */
    public int reevaluateWaitingDeps() {
        if (!serverRunning) {
            return 0;
        }
        int totalActivated = 0;
        List<ExtensionContainer> snapshot = listContainers();
        int maxPasses = Math.max(1, snapshot.size());
        for (int pass = 0; pass < maxPasses; pass++) {
            int activatedThisPass = 0;
            for (ExtensionContainer c : snapshot) {
                if (c != null && c.getState() == ExtensionState.WAITING_DEP) {
                    if (allRequiredModsAvailable(c) && allRequiredContractsAvailable(c)) {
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

    public String enableExtension(String id, boolean persist) {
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
            boolean cfgVal = config.isExtensionEnabledInConfig(id, c.extension.defaultEnabled());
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

    public String disableExtension(String id, boolean persist) {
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
            boolean cfgVal = config.isExtensionEnabledInConfig(id, c.extension.defaultEnabled());
            c.setRuntimeOverride(cfgVal);
        }
        deactivateInternal(c, ExtensionState.DISABLED, persist ? "Disabled persistently" : "Disabled by runtime command");
        return "扩展 '" + id + "' 已关闭（方块注册已保留）" + (persist ? " [已写入配置]" : " [仅内存生效]");
    }

    public String resetExtension(String id) {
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
            StateEvent ev;
            synchronized (stateLock) {
                ev = recordTransitionLocked(c, ExtensionState.ENABLED, "Reset by admin");
            }
            fireStateEvent(ev);
            return "扩展 '" + id + "' 计数器已重置，状态: ENABLED";
        }
        tryEnableInternal(c, true);
        reevaluateWaitingDeps();
        return "扩展 '" + id + "' 已重置，当前状态: " + c.getState();
    }

    public int reloadWaiting() {
        return reevaluateWaitingDeps();
    }

    public ExtensionContainer getContainer(String id) {
        return id == null ? null : containers.get(id);
    }

    public List<ExtensionContainer> listContainers() {
        synchronized (stateLock) {
            List<ExtensionContainer> list = new ArrayList<ExtensionContainer>(discoveryOrder.size());
            for (String id : discoveryOrder) {
                ExtensionContainer c = containers.get(id);
                if (c != null) list.add(c);
            }
            return Collections.unmodifiableList(list);
        }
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
                    if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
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
            m.put("requiredMods", new ArrayList<String>(safeRequiredMods(c)));
            m.put("missingMods", missingMods(c));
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
            m.put("sourceJar", c.getSourceLocation());
            m.put("runtimeOverride", Boolean.valueOf(c.isRuntimeOverride()));
            m.put("requires", new ArrayList<String>(c.extension.requires()));
            m.put("requiredMods", new ArrayList<String>(safeRequiredMods(c)));
            m.put("missingMods", missingMods(c));
            m.put("recentFailures", Integer.valueOf(c.circuitBreaker.recentFailureCount(now)));
            m.put("autoRetries", Integer.valueOf(c.circuitBreaker.getAutoRetryCount()));
            m.put("quota", c.quota.snapshot(scheduler.getExtensionTaskCount(c.id)));
            m.put("recentErrors", c.getRecentErrors());
            m.put("bridgeHealth", getBridgeHealthForExtension(c.id));
            if (c.getRegistrationGuard() != null) {
                m.put("registeredBlocks", c.getRegistrationGuard().getRegisteredBlocks());
            }
            list.add(m);
        }
        return list;
    }

    @Override
    public void onExtensionException(String extId, String context, Throwable t) {
        if (t instanceof VirtualMachineError) {
            throw (VirtualMachineError) t;
        }
        ExtensionContainer c = containers.get(extId);
        if (c == null) {
            return;
        }
        String summary = context + ": " + (t != null && t.getMessage() != null
            ? t.getMessage() : (t != null ? t.getClass().getSimpleName() : "unknown"));
        c.recordErrorSummary(summary);
        log.warn("[GridDeck] Extension '{}' fault in {}", extId, summary);

        long now = System.currentTimeMillis();
        boolean justTripped = c.circuitBreaker.recordFailure(now);
        if (justTripped && c.isActive()) {
            deactivateInternal(c, ExtensionState.TRIPPED, "Tripped after repeated exceptions: " + summary);
        }
    }

    @Override
    public void onExtensionWatchdogSlow(String extId, String context, double elapsedMs) {
        ExtensionContainer c = containers.get(extId);
        if (c == null) return;
        c.quota.recordWatchdogAlert(elapsedMs);
        String msg = String.format("Watchdog slow %s (%.1fms > 50ms)", context, Double.valueOf(elapsedMs));
        c.recordErrorSummary(msg);
        log.warn("[GridDeck] Extension '{}' {}", extId, msg);
    }

    @Override
    public void onExtensionTickQuotaOverrun(String extId, double elapsedMs) {
        ExtensionContainer c = containers.get(extId);
        if (c == null || !c.isActive()) return;
        boolean shouldDegrade = c.quota.recordTickOverrun(elapsedMs);
        if (shouldDegrade && c.getState() == ExtensionState.ENABLED) {
            StateEvent ev = null;
            synchronized (stateLock) {
                if (c.getState() == ExtensionState.ENABLED) {
                    ev = recordTransitionLocked(c, ExtensionState.DEGRADED,
                        String.format("Sustained tick quota overrun (%.2fms > %.2fms)",
                            Double.valueOf(elapsedMs), Double.valueOf(config.defaultExtTickQuotaMs)));
                }
            }
            fireStateEvent(ev);
        }
    }

    @Override
    public void onExtensionTickHealthy(String extId) {
        ExtensionContainer c = containers.get(extId);
        if (c == null) return;
        c.quota.recordTickHealthy();
    }

    private boolean tryEnableInternal(ExtensionContainer c, boolean manual) {
        if (!allRequiredModsAvailable(c)) {
            List<String> missing = missingMods(c);
            StateEvent ev;
            synchronized (stateLock) {
                ev = recordTransitionLocked(c, ExtensionState.WAITING_DEP, "Missing required mod(s): " + missing);
            }
            fireStateEvent(ev);
            return false;
        }
        if (!allRequiredContractsAvailable(c)) {
            List<String> missing = missingContracts(c);
            StateEvent ev;
            synchronized (stateLock) {
                ev = recordTransitionLocked(c, ExtensionState.WAITING_DEP, "Waiting for contracts: " + missing);
            }
            fireStateEvent(ev);
            return false;
        }
        ScopedContextImpl ctx = new ScopedContextImpl(
            coreApiVersion, c, config, scheduler, sessionManager, contractBus, tierGovernor, assetCache,
            perfProbe, networkRegistry, secretVault, this, auditLogger,
            () -> {
                StateListener l = stateListener;
                if (l != null) l.onCapabilitiesChanged();
            });

        synchronized (stateLock) {
            if (c.isActive()) {
                return false;
            }
            c.setState(ExtensionState.ENABLED, "");
        }

        // Run onEnable outside stateLock & fault-sink monitor to avoid deadlocks
        try {
            c.extension.onEnable(ctx);
            c.circuitBreaker.markHealthy();
            StateEvent ev;
            synchronized (stateLock) {
                ev = recordTransitionLocked(c, ExtensionState.ENABLED, manual ? "Enabled" : "Started");
            }
            fireStateEvent(ev);
            return true;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            c.recordErrorSummary("onEnable: " + t.getMessage());
            cleanupResources(c);
            boolean tripped = c.circuitBreaker.recordFailure(System.currentTimeMillis());
            StateEvent ev;
            synchronized (stateLock) {
                ev = recordTransitionLocked(
                    c,
                    tripped ? ExtensionState.TRIPPED : ExtensionState.DISABLED,
                    "onEnable failed: " + t.getMessage());
            }
            log.error("[GridDeck] Extension '{}' failed in onEnable", c.id, t);
            fireStateEvent(ev);
            return false;
        }
    }

    private void deactivateInternal(ExtensionContainer c, ExtensionState targetState, String reason) {
        boolean shouldRunDisable;
        StateEvent ev;
        synchronized (stateLock) {
            shouldRunDisable = c.isActive();
            ev = recordTransitionLocked(c, targetState, reason);
        }

        if (shouldRunDisable) {
            try {
                c.extension.onDisable();
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                c.recordErrorSummary("onDisable: " + t.getMessage());
                log.warn("[GridDeck] Extension '{}' threw during onDisable", c.id, t);
            } finally {
                cleanupResources(c);
            }
        } else {
            cleanupResources(c);
        }

        fireStateEvent(ev);
    }

    private void cleanupResources(ExtensionContainer c) {
        c.clearHandlers();
        scheduler.cancelAllForExtension(c.id);
        contractBus.unregisterAllForExtension(c.id);
        tierGovernor.clearForExtension(c.id);
        sessionManager.cleanupForExtension(c.id);
    }

    private void checkBreakerAutoRetries() {
        if (!serverRunning) {
            return;
        }
        long now = System.currentTimeMillis();
        List<ExtensionContainer> toRetry = new ArrayList<ExtensionContainer>();
        List<StateEvent> exhaustedEvents = new ArrayList<StateEvent>();

        synchronized (stateLock) {
            if (!serverRunning) return;
            for (String id : discoveryOrder) {
                ExtensionContainer c = containers.get(id);
                if (c == null || c.getState() != ExtensionState.TRIPPED) continue;
                if (c.circuitBreaker.hasExhaustedAutoRetries()) {
                    StateEvent ev = recordTransitionLocked(c, ExtensionState.DISABLED, "Auto-retry exhausted (3/3)");
                    if (ev != null) exhaustedEvents.add(ev);
                } else if (c.circuitBreaker.isReadyForAutoRetry(now)) {
                    c.circuitBreaker.consumeAutoRetry(now);
                    toRetry.add(c);
                }
            }
        }

        for (StateEvent ev : exhaustedEvents) {
            fireStateEvent(ev);
        }
        for (ExtensionContainer c : toRetry) {
            log.info("[GridDeck] Auto-retrying tripped extension '{}' (attempt {})",
                c.id, Integer.valueOf(c.circuitBreaker.getAutoRetryCount()));
            tryEnableInternal(c, false);
        }
    }

    private Set<String> safeRequiredMods(ExtensionContainer c) {
        Set<String> reqs = c.extension.requiredMods();
        return reqs != null ? reqs : Collections.<String>emptySet();
    }

    private boolean allRequiredModsAvailable(ExtensionContainer c) {
        Set<String> mods = safeRequiredMods(c);
        if (mods.isEmpty()) {
            return true;
        }
        if (c.extension.matchAnyRequiredMod()) {
            for (String m : mods) {
                if (isModLoaded(m)) {
                    return true;
                }
            }
            return false;
        }
        for (String m : mods) {
            if (!isModLoaded(m)) {
                return false;
            }
        }
        return true;
    }

    private List<String> missingMods(ExtensionContainer c) {
        Set<String> mods = safeRequiredMods(c);
        if (mods.isEmpty()) {
            return Collections.emptyList();
        }
        if (c.extension.matchAnyRequiredMod()) {
            for (String m : mods) {
                if (isModLoaded(m)) {
                    return Collections.emptyList();
                }
            }
            return new ArrayList<String>(mods);
        }
        List<String> missing = new ArrayList<String>();
        for (String m : mods) {
            if (!isModLoaded(m)) {
                missing.add(m);
            }
        }
        return missing;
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

    private void logBridgeHealthSummary() {
        List<Map<String, Object>> bridges = getBridgeHealthList();
        if (bridges.isEmpty()) {
            log.info("[GridDeck] Reflection bridge self-check: no bridges reported.");
            return;
        }
        int active = 0;
        int fallback = 0;
        int failed = 0;
        int skipped = 0;
        StringBuilder details = new StringBuilder();
        for (int i = 0; i < bridges.size(); i++) {
            Map<String, Object> b = bridges.get(i);
            String st = String.valueOf(b.get("status"));
            if ("ACTIVE".equals(st)) {
                active++;
            } else if ("FALLBACK".equals(st)) {
                fallback++;
            } else if ("FAILED".equals(st)) {
                failed++;
            } else if ("SKIPPED".equals(st)) {
                skipped++;
            }
            if (i > 0) {
                details.append(", ");
            }
            details.append(b.get("extId")).append('/').append(b.get("bridge")).append('=').append(st);
            String ver = String.valueOf(b.get("detectedVersion"));
            if (!ver.isEmpty()) {
                details.append('(').append(ver).append(')');
            }
        }
        if (failed > 0) {
            log.warn(
                "[GridDeck] Reflection bridge self-check: total={} (ACTIVE={}, FALLBACK={}, FAILED={}, SKIPPED={}) [{}]",
                Integer.valueOf(bridges.size()), Integer.valueOf(active), Integer.valueOf(fallback),
                Integer.valueOf(failed), Integer.valueOf(skipped), details.toString());
        } else {
            log.info(
                "[GridDeck] Reflection bridge self-check: total={} (ACTIVE={}, FALLBACK={}, FAILED={}, SKIPPED={}) [{}]",
                Integer.valueOf(bridges.size()), Integer.valueOf(active), Integer.valueOf(fallback),
                Integer.valueOf(failed), Integer.valueOf(skipped), details.toString());
        }
    }

    private StateEvent recordTransitionLocked(ExtensionContainer c, ExtensionState next, String reason) {
        ExtensionState prev = c.getState();
        String safeReason = reason == null ? "" : reason;
        c.setState(next, safeReason);
        if (prev != next || !safeReason.isEmpty()) {
            return new StateEvent(c.id, next, safeReason);
        }
        return null;
    }

    private void fireStateEvent(StateEvent ev) {
        if (ev == null) {
            return;
        }
        StateListener l = stateListener;
        if (l != null) {
            try {
                l.onExtensionStateChanged(ev.extId, ev.next, ev.reason);
                l.onCapabilitiesChanged();
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                if (log != null) {
                    log.warn("[GridDeck] StateListener error for '{}'", ev.extId, t);
                }
            }
        }
    }
}
