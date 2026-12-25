package com.general000.griddeck.core.router;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

import com.general000.griddeck.core.asset.AssetCacheService;
import com.general000.griddeck.core.audit.AuditLogger;
import com.general000.griddeck.core.auth.AuthLayer;
import com.general000.griddeck.core.auth.OpResolver;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.contract.ContractBus;
import com.general000.griddeck.core.host.ExtensionContainer;
import com.general000.griddeck.core.host.ExtensionHost;
import com.general000.griddeck.core.network.NetworkRegistry;
import com.general000.griddeck.core.ops.QqBotSpiRegistry;
import com.general000.griddeck.core.ops.ServerConsoleService;
import com.general000.griddeck.core.perf.JvmHotspotProfiler;
import com.general000.griddeck.core.perf.PerfDiagnosticsProbe;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.security.SecretVault;
import com.general000.griddeck.core.session.ClientSession;
import com.general000.griddeck.core.session.SessionManager;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.util.JsonParams;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Handles {@code platform.*} RPC messages offloaded from {@link MessageRouter}.
 *
 * <p>Security properties:
 * <ul>
 *   <li>Re-verifies live {@link OpResolver} status on EVERY OP-only RPC (preventing post-{@code /deop} bypass).</li>
 *   <li>Uses {@link JsonParams} exclusively so malformed nested payloads never throw {@link UnsupportedOperationException}.</li>
 *   <li>Requires explicit {@code target} ({@code "icons"} or {@code "names"}) on {@code platform.resources.clear}.</li>
 *   <li>Passes server-issued {@code confirmToken} through to {@link ServerConsoleService}.</li>
 *   <li>Supports live config reload via {@code platform.config.reload}.</li>
 * </ul>
 */
final class PlatformAdminDispatcher {

    interface ReplySink {
        void sendPlatformOk(ClientSession session, String reqId, String type, Map<String, Object> result);
        void sendError(ClientSession session, String reqId, String code, String message);
    }

    private final int coreApiVersion;
    private final String protocolVersion;
    private final String modVersion;
    private final CoreConfig config;
    private final AuthLayer authLayer;
    private final SessionManager sessionManager;
    private final ExtensionHost extensionHost;
    private final CoreScheduler scheduler;
    private final ReplySink replySink;

    private volatile PerfDiagnosticsProbe perfProbe;
    private volatile NetworkRegistry networkRegistry;
    private volatile SecretVault secretVault;
    private volatile JvmHotspotProfiler jvmProfiler;
    private volatile ServerConsoleService consoleService;
    private volatile QqBotSpiRegistry qqBotSpi;
    private volatile AssetCacheService assetCache;
    private volatile ContractBus contractBus;
    private volatile AuditLogger auditLogger;
    private volatile IntSupplier clientLangSyncTrigger;

    PlatformAdminDispatcher(int coreApiVersion, String protocolVersion, String modVersion,
        CoreConfig config, AuthLayer authLayer, SessionManager sessionManager,
        ExtensionHost extensionHost, CoreScheduler scheduler, ReplySink replySink) {
        this.coreApiVersion = coreApiVersion;
        this.protocolVersion = protocolVersion;
        this.modVersion = modVersion;
        this.config = config;
        this.authLayer = authLayer;
        this.sessionManager = sessionManager;
        this.extensionHost = extensionHost;
        this.scheduler = scheduler;
        this.replySink = replySink;
    }

    void attachOpsServices(PerfDiagnosticsProbe perfProbe, NetworkRegistry networkRegistry,
        SecretVault secretVault, JvmHotspotProfiler jvmProfiler, ServerConsoleService consoleService,
        QqBotSpiRegistry qqBotSpi, AssetCacheService assetCache, ContractBus contractBus) {
        this.perfProbe = perfProbe;
        this.networkRegistry = networkRegistry;
        this.secretVault = secretVault;
        this.jvmProfiler = jvmProfiler;
        this.consoleService = consoleService;
        this.qqBotSpi = qqBotSpi;
        this.assetCache = assetCache;
        this.contractBus = contractBus;
    }

    void setAuditLogger(AuditLogger auditLogger) {
        this.auditLogger = auditLogger;
    }

    void setClientLangSyncTrigger(IntSupplier trigger) {
        this.clientLangSyncTrigger = trigger;
    }

    void dispatch(ClientSession session, String reqId, String type, JsonElement payloadEl) {
        JsonObject payload = JsonParams.asObj(payloadEl);
        Map<String, Object> result = new LinkedHashMap<String, Object>();

        boolean isGuest = session.isGuest();
        OpResolver.OpResult opRes = isGuest
            ? new OpResolver.OpResult(false, "guest_token")
            : authLayer.resolveOp(session.getUsername());
        boolean liveOp = !isGuest && opRes.op;
        if (!isGuest) {
            session.refreshOpStatus(liveOp, opRes.source);
        }

        // 1. Authenticated non-OP endpoints (read-only vitals, authorized networks, own token management)
        if ("platform.vitals".equals(type)) {
            MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
            result.put("protocolVersion", protocolVersion);
            result.put("coreApiVersion", Integer.valueOf(coreApiVersion));
            result.put("modVersion", modVersion);
            result.put("tps", Double.valueOf(perfProbe != null ? Math.round(perfProbe.getCurrentTps() * 10.0D) / 10.0D : 20.0D));
            result.put("mspt", Double.valueOf(perfProbe != null ? Math.round(perfProbe.getCurrentMspt() * 10.0D) / 10.0D : 0.0D));
            result.put("lastTickUsedMs", Double.valueOf(Math.round(scheduler.getLastTickUsedMs() * 100.0D) / 100.0D));
            result.put("uptimeSeconds", Long.valueOf(perfProbe != null ? perfProbe.getUptimeSeconds() : 0L));
            result.put("activeSessions", Integer.valueOf(sessionManager.activeCount()));
            result.put("totalSubscriptions", Integer.valueOf(sessionManager.totalSubscriptions()));
            result.put("queueDepth", Integer.valueOf(scheduler.getMainQueueDepth()));
            result.put("tasksThisTick", Integer.valueOf(scheduler.getTasksExecutedLastTick()));
            result.put("heapUsedMb", Long.valueOf(heap.getUsed() / (1024L * 1024L)));
            result.put("heapMaxMb", Long.valueOf(Math.max(1L, heap.getMax()) / (1024L * 1024L)));
            result.put("networks", networkRegistry != null
                ? networkRegistry.listNetworksFor(session.getUsername(), liveOp, session.getRole(),
                    session.getGuestOwner(), config.maxNetworksDisplayed)
                : Collections.emptyList());
            result.put("extensions", extensionHost.buildHelloExtensions());
            replySink.sendPlatformOk(session, reqId, type, result);
            return;
        }
        if ("platform.networks".equals(type)) {
            result.put("networks", networkRegistry != null
                ? networkRegistry.listNetworksFor(session.getUsername(), liveOp, session.getRole(),
                    session.getGuestOwner(), config.maxNetworksDisplayed)
                : Collections.emptyList());
            replySink.sendPlatformOk(session, reqId, type, result);
            return;
        }
        if ("platform.tokens.list".equals(type)) {
            if (isGuest) {
                replySink.sendError(session, reqId, ErrorCodes.FORBIDDEN, "访客会话无法管理令牌");
                return;
            }
            result.put("tokens", authLayer.listTokens(session.getUsername(), liveOp));
            replySink.sendPlatformOk(session, reqId, type, result);
            return;
        }
        if ("platform.tokens.issue".equals(type)) {
            if (isGuest) {
                replySink.sendError(session, reqId, ErrorCodes.FORBIDDEN, "访客会话无法签发令牌");
                return;
            }
            try {
                String role = JsonParams.str(payload, "role");
                String guestName = JsonParams.str(payload, "guestName");
                String label = JsonParams.str(payload, "label");
                int ttlHours = JsonParams.intVal(payload, "ttlHours", 0);
                String requestedOwner = JsonParams.str(payload, "ownerName");
                String owner = (liveOp && requestedOwner != null && !requestedOwner.trim().isEmpty())
                    ? requestedOwner.trim() : session.getUsername();
                Map<String, Object> issued = authLayer.issueAccessToken(owner, role, guestName, label, ttlHours);
                recordAdminAudit(session, "tokens.issue", String.valueOf(issued.get("id")),
                    "role=" + issued.get("role") + " owner=" + owner + " ttlHours=" + ttlHours, true);
                result.put("issued", issued);
                result.put("tokens", authLayer.listTokens(session.getUsername(), liveOp));
                replySink.sendPlatformOk(session, reqId, type, result);
            } catch (IllegalArgumentException iae) {
                replySink.sendError(session, reqId, ErrorCodes.INVALID_PAYLOAD, iae.getMessage());
            } catch (IllegalStateException ise) {
                replySink.sendError(session, reqId, ErrorCodes.QUOTA_EXCEEDED, ise.getMessage());
            }
            return;
        }
        if ("platform.tokens.revoke".equals(type)) {
            if (isGuest) {
                replySink.sendError(session, reqId, ErrorCodes.FORBIDDEN, "访客会话无法撤销令牌");
                return;
            }
            String tokenId = JsonParams.str(payload, "id");
            try {
                boolean revoked = authLayer.revokeToken(tokenId, session.getUsername(), liveOp);
                recordAdminAudit(session, "tokens.revoke", tokenId == null ? "" : tokenId,
                    "revoked=" + revoked, revoked);
                result.put("revoked", Boolean.valueOf(revoked));
                result.put("tokens", authLayer.listTokens(session.getUsername(), liveOp));
                replySink.sendPlatformOk(session, reqId, type, result);
            } catch (SecurityException se) {
                recordAdminAudit(session, "tokens.revoke", tokenId == null ? "" : tokenId, se.getMessage(), false);
                replySink.sendError(session, reqId, ErrorCodes.FORBIDDEN, se.getMessage());
            }
            return;
        }

        // 2. Strictly OP-only Admin Console endpoints (live-verified against OpResolver)
        if (!liveOp) {
            replySink.sendError(session, reqId, ErrorCodes.FORBIDDEN, "OP permission required for " + type);
            return;
        }

        try {
            if ("platform.status".equals(type)) {
                MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
                result.put("protocolVersion", protocolVersion);
                result.put("coreApiVersion", Integer.valueOf(coreApiVersion));
                result.put("modVersion", modVersion);
                result.put("activeSessions", Integer.valueOf(sessionManager.activeCount()));
                result.put("totalSubscriptions", Integer.valueOf(sessionManager.totalSubscriptions()));
                result.put("lastTickUsedMs", Double.valueOf(Math.round(scheduler.getLastTickUsedMs() * 100.0D) / 100.0D));
                result.put("tps", Double.valueOf(perfProbe != null ? Math.round(perfProbe.getCurrentTps() * 10.0D) / 10.0D : 20.0D));
                result.put("mspt", Double.valueOf(perfProbe != null ? Math.round(perfProbe.getCurrentMspt() * 10.0D) / 10.0D : 0.0D));
                result.put("uptimeSeconds", Long.valueOf(perfProbe != null ? perfProbe.getUptimeSeconds() : 0L));
                result.put("heapUsedMb", Long.valueOf(heap.getUsed() / (1024L * 1024L)));
                result.put("heapMaxMb", Long.valueOf(Math.max(1L, heap.getMax()) / (1024L * 1024L)));
                result.put("sliceJobs", Integer.valueOf(scheduler.getSliceJobCount()));
                result.put("asyncTasks", Integer.valueOf(scheduler.getAsyncTaskCount()));
                result.put("serverLimits", config.serverLimits.toMap());
                result.put("opsConfig", config.toOpsConfigMap());
                result.put("extensions", extensionHost.buildAdminDiagnostics());
                result.put("bridgeHealth", extensionHost.getBridgeHealthList());
                result.put("discoveryFailures", extensionHost.buildDiscoveryFailureMaps());
                result.put("extMsptBill", perfProbe != null
                    ? perfProbe.buildExtMsptBill(extensionHost, config)
                    : scheduler.buildExtMsptBill(extensionHost, config));
            } else if ("platform.diagnostics".equals(type) || "platform.admin.diagnostics".equals(type)) {
                int extraCache = assetCache != null ? assetCache.memoryIconCount() : 0;
                int netCnt = networkRegistry != null ? networkRegistry.activeNetworkCount() : 0;
                if (perfProbe != null) {
                    result.putAll(perfProbe.buildSnapshot(
                        scheduler.getMainQueueDepth(), netCnt, extraCache, config.toOpsConfigMap()));
                }
                result.put("networkHealth", networkRegistry != null
                    ? networkRegistry.listNetworksFor(session.getUsername(), true, "OP", "", 128)
                    : Collections.emptyList());
                result.put("extMsptBill", perfProbe != null
                    ? perfProbe.buildExtMsptBill(extensionHost, config)
                    : scheduler.buildExtMsptBill(extensionHost, config));
                result.put("bridgeHealth", extensionHost.getBridgeHealthList());
                result.put("discoveryFailures", extensionHost.buildDiscoveryFailureMaps());
            } else if ("platform.ops.refresh".equals(type)) {
                String targetExt = JsonParams.str(payload, "ext");
                List<Map<String, Object>> results = new ArrayList<Map<String, Object>>();
                for (ExtensionContainer c : extensionHost.listContainers()) {
                    if (!c.isActive()) continue;
                    if (targetExt != null && !targetExt.isEmpty() && !targetExt.equalsIgnoreCase(c.id)) continue;
                    String contractKey = c.id + ".ops.refresh.v1";
                    if (contractBus != null && contractBus.isAvailable(contractKey)) {
                        long t0 = System.nanoTime();
                        Map<String, Object> item = new LinkedHashMap<String, Object>();
                        item.put("ext", c.id);
                        try {
                            ContractResult cr = contractBus.scoped("__ops")
                                .call(contractKey, Collections.<String, Object>singletonMap("force", Boolean.TRUE), 5000L)
                                .get(5, TimeUnit.SECONDS);
                            item.put("ok", Boolean.valueOf(cr.isOk()));
                            item.put("data", cr.isOk() ? cr.getData() : cr.getErrorMessage());
                        } catch (Exception ex) {
                            item.put("ok", Boolean.FALSE);
                            item.put("data", ex.getMessage());
                        }
                        item.put("elapsedMs", Double.valueOf(Math.round(((System.nanoTime() - t0) / 1_000_000.0D) * 100.0D) / 100.0D));
                        results.add(item);
                    }
                }
                result.put("refreshed", results);
                result.put("refreshedAt", Long.valueOf(System.currentTimeMillis()));
            } else if ("platform.service.config.get".equals(type)) {
                result.put("opsConfig", config.toOpsConfigMap());
                result.put("serverLimits", config.serverLimits.toMap());
                result.put("secrets", secretVault != null ? secretVault.listMaskedMetadata() : Collections.emptyList());
                result.put("tokens", authLayer.listTokens(session.getUsername(), true));
            } else if ("platform.service.config.set".equals(type) || "platform.admin.config.update".equals(type)) {
                Boolean perfLog = JsonParams.optBool(payload, "enablePerfLog");
                Integer maxNets = JsonParams.optInt(payload, "maxNetworksDisplayed");
                Boolean consoleEn = JsonParams.optBool(payload, "serverConsoleEnabled");
                Integer profDur = JsonParams.optInt(payload, "profilerDefaultDurationSec");
                String scanCadence = JsonParams.str(payload, "scanCadence");
                Double maxTickBudgetMs = JsonParams.optDouble(payload, "maxTickBudgetMs");
                Double defaultExtTickQuotaMs = JsonParams.optDouble(payload, "defaultExtTickQuotaMs");
                config.updateOpsSettings(
                    perfLog, maxNets, consoleEn, profDur, scanCadence, maxTickBudgetMs, defaultExtTickQuotaMs);
                recordAdminAudit(session, "config.update", "core.ops",
                    "scanCadence=" + config.scanCadence
                        + " maxTickBudgetMs=" + config.serverLimits.maxTickBudgetMs
                        + " defaultExtTickQuotaMs=" + config.defaultExtTickQuotaMs,
                    true);
                result.put("opsConfig", config.toOpsConfigMap());
                result.put("serverLimits", config.serverLimits.toMap());
                result.put("message", "运维配置已更新并持久化到 config/griddeck.cfg");
            } else if ("platform.config.reload".equals(type)) {
                Map<String, Object> reloaded = config.reloadSafe();
                recordAdminAudit(session, "config.reload", "griddeck.cfg",
                    "scanCadence=" + config.scanCadence + " serverConsoleEnabled=" + config.serverConsoleEnabled,
                    true);
                result.put("opsConfig", reloaded);
                result.put("serverLimits", config.serverLimits.toMap());
                result.put("message", "已从 config/griddeck.cfg 热重载支持热更新的配置项");
            } else if ("platform.profiler.status".equals(type)) {
                if (jvmProfiler != null) {
                    result.putAll(jvmProfiler.getStatus());
                }
            } else if ("platform.profiler.start".equals(type)) {
                if (jvmProfiler == null) {
                    throw new IllegalStateException("Profiler unavailable");
                }
                int dur = JsonParams.intVal(payload, "durationSec", config.profilerDefaultDurationSec);
                int interval = JsonParams.intVal(payload, "intervalMs", 20);
                result.putAll(jvmProfiler.startSampling(
                    scheduler.getAsyncPool(), scheduler.getServerMainThread(), dur, interval));
            } else if ("platform.profiler.stop".equals(type)) {
                if (jvmProfiler != null) {
                    result.putAll(jvmProfiler.stopSampling());
                }
            } else if ("platform.profiler.report".equals(type)) {
                if (jvmProfiler == null) {
                    throw new IllegalStateException("Profiler unavailable");
                }
                String id = JsonParams.str(payload, "id");
                result.put("report", jvmProfiler.getReport(id));
            } else if ("platform.profiler.compare".equals(type)) {
                if (jvmProfiler == null) {
                    throw new IllegalStateException("Profiler unavailable");
                }
                String baseId = JsonParams.str(payload, "baseId");
                String targetId = JsonParams.str(payload, "targetId");
                result.put("comparison", jvmProfiler.compareReports(baseId, targetId));
            } else if ("platform.qq.status".equals(type)) {
                if (qqBotSpi != null) {
                    result.putAll(qqBotSpi.buildStatusSnapshot(secretVault != null));
                }
            } else if ("platform.console.exec".equals(type)) {
                if (consoleService == null) {
                    throw new IllegalStateException("Console service unavailable");
                }
                String cmd = JsonParams.str(payload, "command");
                boolean confirmed = JsonParams.boolVal(payload, "confirmed", false);
                String confirmToken = JsonParams.str(payload, "confirmToken");
                result.putAll(consoleService.executeCommand(session.getUsername(), cmd, confirmed, confirmToken));
                result.put("audit", consoleService.listAuditLog());
            } else if ("platform.console.players".equals(type)) {
                if (consoleService == null) {
                    throw new IllegalStateException("Console service unavailable");
                }
                String filter = JsonParams.str(payload, "filter");
                result.put("players", consoleService.listPlayers(filter));
            } else if ("platform.console.presets.list".equals(type)) {
                if (consoleService == null) {
                    throw new IllegalStateException("Console service unavailable");
                }
                result.put("presets", consoleService.listPresets());
                result.put("audit", consoleService.listAuditLog());
                result.put("consoleEnabled", Boolean.valueOf(config.serverConsoleEnabled));
            } else if ("platform.console.presets.save".equals(type)) {
                if (consoleService == null) {
                    throw new IllegalStateException("Console service unavailable");
                }
                String id = JsonParams.str(payload, "id");
                String label = JsonParams.str(payload, "label");
                String cmd = JsonParams.str(payload, "command");
                String note = JsonParams.str(payload, "note");
                result.put("presets", consoleService.savePreset(id, label, cmd, note));
            } else if ("platform.console.presets.delete".equals(type)) {
                if (consoleService == null) {
                    throw new IllegalStateException("Console service unavailable");
                }
                String id = JsonParams.str(payload, "id");
                result.put("presets", consoleService.deletePreset(id));
            } else if ("platform.console.audit".equals(type)) {
                if (consoleService == null) {
                    throw new IllegalStateException("Console service unavailable");
                }
                result.put("audit", consoleService.listAuditLog());
            } else if ("platform.networks.update".equals(type) || "platform.admin.networks.update".equals(type)) {
                if (networkRegistry == null) {
                    throw new IllegalStateException("NetworkRegistry unavailable");
                }
                String networkId = JsonParams.str(payload, "networkId");
                if (payload.has("alias")) {
                    networkRegistry.setAlias(networkId, JsonParams.str(payload, "alias"));
                }
                if (payload.has("owner")) {
                    networkRegistry.setOwner(networkId, JsonParams.str(payload, "owner"));
                }
                if (payload.has("allowedGuests") && payload.get("allowedGuests").isJsonArray()) {
                    networkRegistry.setAllowedGuests(networkId, JsonParams.strList(payload, "allowedGuests"));
                }
                Boolean allowWildcard = JsonParams.optBool(payload, "allowWildcardGuest");
                if (allowWildcard != null) {
                    networkRegistry.setAllowWildcardGuest(networkId, allowWildcard.booleanValue());
                }
                recordAdminAudit(session, "networks.update", networkId == null ? "" : networkId,
                    "updated network metadata", true);
                result.put("networks", networkRegistry.listNetworksFor(session.getUsername(), true, "OP", "", 128));
            } else if ("platform.resources.stats".equals(type)) {
                result.put("assets", assetCache != null ? assetCache.getStats() : Collections.emptyMap());
                result.put("secretsCount", Integer.valueOf(secretVault != null ? secretVault.count() : 0));
                ExtensionContainer recipeExt = extensionHost.getContainer("recipe");
                Map<String, Object> recipeCacheMap = new LinkedHashMap<String, Object>();
                recipeCacheMap.put("status", recipeExt != null && recipeExt.isActive()
                    ? "已启用（服务端 400 条/块磁盘索引 + 浏览器 IndexedDB 本地检索）"
                    : "未启用 (ext.recipe)");
                result.put("recipeCache", recipeCacheMap);
                ExtensionContainer aeExt = extensionHost.getContainer("ae");
                Map<String, Object> worldmapCacheMap = new LinkedHashMap<String, Object>();
                worldmapCacheMap.put("status", aeExt != null && aeExt.isActive()
                    ? "已启用（AE2 网络拓扑 2D 世界透视层 + 3D RTS 联动）"
                    : "未启用 (ext.ae)");
                result.put("worldmapCache", worldmapCacheMap);
            } else if ("platform.resources.clear".equals(type)) {
                String target = JsonParams.str(payload, "target");
                if (!"icons".equalsIgnoreCase(target) && !"names".equalsIgnoreCase(target)) {
                    replySink.sendError(session, reqId, ErrorCodes.INVALID_PAYLOAD,
                        "platform.resources.clear 必须显式指定 target 为 'icons' 或 'names'");
                    return;
                }
                int removed = 0;
                if (assetCache != null) {
                    if ("names".equalsIgnoreCase(target)) {
                        removed = assetCache.clearNameCache();
                    } else {
                        removed = assetCache.clearIconCache();
                    }
                }
                recordAdminAudit(session, "resources.clear", target.toLowerCase(), "removed=" + removed, true);
                result.put("target", target.toLowerCase());
                result.put("removed", Integer.valueOf(removed));
                result.put("assets", assetCache != null ? assetCache.getStats() : Collections.emptyMap());
            } else if ("platform.resources.sync".equals(type)) {
                int notified = 0;
                if (clientLangSyncTrigger != null) {
                    notified = clientLangSyncTrigger.getAsInt();
                } else if (assetCache != null) {
                    assetCache.resetRequestCooldowns();
                }
                result.put("ok", Boolean.TRUE);
                result.put("notifiedClients", Integer.valueOf(notified));
                result.put("assets", assetCache != null ? assetCache.getStats() : Collections.emptyMap());
                result.put("message", notified > 0
                    ? ("已向 " + notified + " 名在线客户端触发中文汉化与图标同步")
                    : "已重置同步队列，当中文客户端进服后将自动上传汉化与图标");
            } else if ("platform.ext.enable".equals(type) || "platform.admin.ext.enable".equals(type)) {
                String id = JsonParams.str(payload, "id");
                boolean persist = JsonParams.boolVal(payload, "persist", false);
                String msg = extensionHost.enableExtension(id, persist);
                recordAdminAudit(session, "ext.enable", id == null ? "" : id, "persist=" + persist + " " + msg, true);
                result.put("message", msg);
                result.put("extensions", extensionHost.buildAdminDiagnostics());
            } else if ("platform.ext.disable".equals(type) || "platform.admin.ext.disable".equals(type)) {
                String id = JsonParams.str(payload, "id");
                boolean persist = JsonParams.boolVal(payload, "persist", false);
                String msg = extensionHost.disableExtension(id, persist);
                recordAdminAudit(session, "ext.disable", id == null ? "" : id, "persist=" + persist + " " + msg, true);
                result.put("message", msg);
                result.put("extensions", extensionHost.buildAdminDiagnostics());
            } else if ("platform.ext.reset".equals(type) || "platform.admin.ext.reset".equals(type)) {
                String id = JsonParams.str(payload, "id");
                String msg = extensionHost.resetExtension(id);
                recordAdminAudit(session, "ext.reset", id == null ? "" : id, msg, true);
                result.put("message", msg);
                result.put("extensions", extensionHost.buildAdminDiagnostics());
            } else if ("platform.ext.reload".equals(type) || "platform.admin.ext.reload".equals(type)) {
                int n = extensionHost.reloadWaiting();
                recordAdminAudit(session, "ext.reload", "waiting_dep", "activated=" + n, true);
                result.put("activated", Integer.valueOf(n));
                result.put("extensions", extensionHost.buildAdminDiagnostics());
            } else if ("platform.audit.recent".equals(type)) {
                int limit = JsonParams.intVal(payload, "limit", 50);
                String category = JsonParams.str(payload, "category");
                if (auditLogger != null) {
                    result.put("entries", auditLogger.recent(limit, category));
                    result.put("filePath", auditLogger.getFilePath());
                    result.put("totalBytes", Long.valueOf(auditLogger.getTotalBytes()));
                } else {
                    result.put("entries", Collections.emptyList());
                    result.put("filePath", "");
                    result.put("totalBytes", Long.valueOf(0L));
                }
            } else {
                replySink.sendError(session, reqId, ErrorCodes.NOT_FOUND, "Unknown platform admin action: " + type);
                return;
            }
            replySink.sendPlatformOk(session, reqId, type, result);
        } catch (IllegalArgumentException iae) {
            replySink.sendError(session, reqId, ErrorCodes.INVALID_PAYLOAD, iae.getMessage());
        } catch (SecurityException se) {
            replySink.sendError(session, reqId, ErrorCodes.FORBIDDEN, se.getMessage());
        } catch (Exception e) {
            replySink.sendError(session, reqId, ErrorCodes.INTERNAL_ERROR,
                e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    private void recordAdminAudit(ClientSession session, String action, String target, String details, boolean ok) {
        AuditLogger al = auditLogger;
        if (al != null) {
            String actor = session != null && session.getUsername() != null ? session.getUsername() : "OP";
            String ip = session != null && session.remoteIp != null ? session.remoteIp : "";
            al.record("admin", actor, ip, action, target, details, ok);
        }
    }
}
