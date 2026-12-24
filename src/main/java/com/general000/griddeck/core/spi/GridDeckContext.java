package com.general000.griddeck.core.spi;

import java.io.File;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;

import org.apache.logging.log4j.Logger;

/**
 * Controlled capability context supplied by GridDeck Core to each enabled extension.
 * Compatibility contract: all future Core API additions MUST be added as {@code default} methods.
 */
public interface GridDeckContext {

    int coreApiVersion();

    String extensionId();

    Logger logger();

    /** Extension-isolated directory: {@code config/griddeck/ext/<id>/}. */
    File dataDir();

    /** Registers a JSON handler for {@code ext.<id>.<action>} (defaults to {@link AccessMode#WRITE_OWNER}). */
    void registerHandler(String action, ExtensionMessageHandler handler);

    /** Registers a JSON handler for {@code ext.<id>.<action>} with explicit declarative {@link AccessMode}. */
    default void registerHandler(String action, AccessMode mode, ExtensionMessageHandler handler) {
        registerHandler(action, handler);
    }

    /** Registers a binary frame handler for inbound frames on Channels belonging to this extension (defaults to {@link AccessMode#WRITE_OWNER}). */
    void registerBinaryHandler(BinaryMessageHandler handler);

    /** Registers a binary frame handler with explicit declarative {@link AccessMode}. */
    default void registerBinaryHandler(AccessMode mode, BinaryMessageHandler handler) {
        registerBinaryHandler(handler);
    }

    /** Publishes a JSON text event to all sessions subscribed to {@code ext.<id>:<subTopic>}. */
    void publishText(String subTopic, String eventAction, Object payload);

    /**
     * Publishes a binary frame to all sessions subscribed to {@code ext.<id>:<subTopic>}.
     * Core fills each session's assigned Channel and monotonic Seq automatically.
     * {@code op} is extension-private (must not be {@code 0x00}).
     */
    void publishBinary(String subTopic, byte op, byte[] payload, boolean compress, boolean isLastChunk);

    /** Subscribes to 0->1 and 1->0 subscriber transitions for zero-subscriber hibernation. */
    void onTopicActivity(String subTopicPrefix, TopicActivityListener listener);

    ContractRegistry contracts();

    TierRegistry tiers();

    /** Reports extension-specific scale classification and metrics for Core forwarding. */
    void reportScale(String target, ScaleLevel level, TierLevel recommendedTier, Map<String, Object> metrics);

    /** Notifies Core that {@link GridDeckExtension#capabilities()} has changed at runtime. */
    void notifyCapabilitiesChanged();

    /** Executes a short task on the server main thread (bounded queue, 50ms watchdog). */
    <T> CompletableFuture<T> runOnMainThread(Callable<T> task);

    /** Schedules a cooperative main-thread sliced job within Core's tick budget and extension quota. */
    void scheduleTickSliced(String jobId, TickSliceJob job);

    /** Schedules a periodic task on Core's shared daemon async pool (extensions must never spawn raw threads). */
    void scheduleAsync(String taskId, Runnable task, long periodMs);

    void cancelTask(String taskId);

    SessionQuery sessions();

    AssetRegistry assets();

    /** Helper utility for manual Deflate compression of binary payloads (Netty 4.0.10 has no permessage-deflate). */
    default byte[] deflate(byte[] raw) {
        throw new UnsupportedOperationException("deflate not implemented by this context");
    }

    /**
     * Reports a timed stage duration into Core's performance diagnostics probe (Core API v3+).
     * {@code category} is typically {@code "tick"} or {@code "snapshot"}.
     */
    default void recordStageTiming(String category, String stage, long elapsedNs) {
        // optional default for API v2 compatibility
    }

    /**
     * Reports a discovered logical network and its conservative health status
     * ({@code healthy}, {@code degraded}, {@code failed}, {@code unknown}) to Core's multi-network registry (Core API v3+).
     */
    default void reportNetworkHealth(String networkId, String label, String owner, String status,
        Map<String, Object> evidence) {
        // optional default for API v2 compatibility
    }

    /**
     * Reports current snapshot cache entry count for diagnostics display (Core API v3+).
     */
    default void recordCacheCount(String cacheKey, int entries) {
        // optional default for API v2 compatibility
    }

    /** Returns live server TPS sampled by Core's PerfDiagnosticsProbe (Core API v3+). */
    default double currentTps() {
        return 20.0D;
    }

    /** Returns live server MSPT sampled by Core's PerfDiagnosticsProbe (Core API v3+). */
    default double currentMspt() {
        return 0.0D;
    }

    /** Returns a lightweight read-only snapshot of Core vitals (TPS, MSPT, heap, sessions, uptime). */
    default Map<String, Object> perfVitals() {
        return java.util.Collections.emptyMap();
    }

    /** Stores an extension-scoped secret encrypted at rest in Core's AES-256-GCM SecretVault. */
    default void putSecret(String subKey, String plaintext) {
        // optional default for unit test mocks
    }

    /** Reads an extension-scoped secret from Core's SecretVault (server-side only; never echo to clients). */
    default String getSecret(String subKey) {
        return null;
    }

    /** Returns a masked preview (e.g. {@code ••••1234}) of an extension-scoped secret, or empty string if unset. */
    default String getSecretMasked(String subKey) {
        return "";
    }

    /** Returns whether an extension-scoped secret is configured in Core's SecretVault. */
    default boolean hasSecret(String subKey) {
        return false;
    }

    /** Removes an extension-scoped secret from Core's SecretVault. */
    default void deleteSecret(String subKey) {
        // optional default for unit test mocks
    }

    /** True when compat.serverOnlyMode is enabled in CoreConfig (extensions must not register Forge blocks/items/entities). */
    default boolean isServerOnlyMode() {
        return false;
    }

    /** Report reflection bridge health (status: ACTIVE | FALLBACK | FAILED | SKIPPED). */
    default void reportBridgeHealth(String bridgeName, String status, String detectedVersion, String detail) {
        // optional default for API v3 compatibility
    }

    /** Record a persistent append-only audit event (category: auth|ae|quest|ai|admin|console|ext). */
    default void recordAudit(String category, String actor, String action, String target, String details) {
        // optional default for API v3 compatibility
    }

    /** Checks whether the given session is authorized to read/mutate the specified logical network (Core API v4+). */
    default boolean canAccessNetwork(String sessionId, String networkId, boolean writeAccess) {
        return true;
    }

    /** Actor-based network ACL check for contexts without a WebSocket session id (Core API v4+). */
    default boolean canAccessNetworkByActor(String username, boolean isOp, String role, String guestOwner,
        String networkId, boolean writeAccess) {
        return isOp;
    }

    /** Returns the set of logical network IDs readable by the given session (Core API v4+). */
    default java.util.Set<String> listAccessibleNetworkIds(String sessionId) {
        return java.util.Collections.emptySet();
    }

    /** Returns the configured background scan cadence in milliseconds (Core API v4+). */
    default long scanCadenceMs() {
        return 5000L;
    }

    /** Returns true when admin paused background scans via {@code scanCadence=paused} (Core API v4+). */
    default boolean isScanningPaused() {
        return false;
    }

    /** Returns admin-configured outbound SSRF allowlist entries ({@code core.network.outboundAllowedHosts}) (Core API v4+). */
    default java.util.List<String> outboundAllowedHosts() {
        return java.util.Collections.emptyList();
    }

    /** Returns the configured GridDeck HTTP/WS server port (Core API v4+). */
    default int serverPort() {
        return 8090;
    }
}
