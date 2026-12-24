package com.general000.griddeck.ext.ai.service;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.util.AtomicJsonStore;
import com.general000.griddeck.core.util.OutboundUrlGuard;
import com.general000.griddeck.ext.ai.bridge.AiPlayerInventoryBridge;
import com.general000.griddeck.ext.ai.model.AiChatMessage;
import com.general000.griddeck.ext.ai.model.AiConfig;
import com.general000.griddeck.ext.ai.model.AiProfile;
import com.general000.griddeck.ext.ai.model.PendingConfirmation;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Core service for {@code ext.ai} — Multi-model AI Industrial Commander:
 * <ul>
 *   <li>Persists non-secret configuration atomically via {@link AtomicJsonStore} while storing
 *       all server-shared API keys strictly encrypted in Core's AES-256-GCM {@code SecretVault}.</li>
 *   <li>Supports Option-A ephemeral {@code personal_proxy} chat &amp; {@code personal.test} connectivity
 *       probing with DNS-resolved {@link OutboundUrlGuard} SSRF validation and ZERO persistence of user keys.</li>
 *   <li>Enforces OP-only writes for shared LLM profile management, per-user sliding-window rate limits,
 *       non-OP {@code toolTrace}/error redaction, and strict multiplayer isolation.</li>
 *   <li>Enforces single-use, user-bound, 5-minute TTL {@link PendingConfirmation} gating on all write tools.</li>
 *   <li>Maintains bounded LRU/TTL per-user chat history (max 256 users, 24h TTL).</li>
 * </ul>
 */
public final class AiAssistantService {

    public static final String CONFIG_FILE_NAME = "config.json";
    public static final String SECRET_PREFIX = "profile_";
    public static final String LOCAL_PROVIDER = "local-lexicon";
    public static final String LOCAL_MODEL = "offline-industrial-lexicon";

    public static final int CHAT_RATE_LIMIT = 15;
    public static final int PERSONAL_TEST_RATE_LIMIT = 5;
    public static final long RATE_WINDOW_MS = 60_000L;
    public static final int MAX_HISTORY_USERS = 256;
    public static final long HISTORY_TTL_MS = 24L * 3600L * 1000L;

    private static final int MAX_MESSAGE_LEN = 4000;
    private static final int MAX_SYSTEM_PROMPT_EXTRA = 2000;
    private static final int MAX_PENDING_PER_USER = 16;
    private static final int MAX_RATE_BUCKETS = 512;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static final class HistoryEntry {
        final List<AiChatMessage> messages = new ArrayList<AiChatMessage>();
        long lastAccessMs;

        HistoryEntry(long nowMs) {
            this.lastAccessMs = nowMs;
        }
    }

    private static final class EphemeralTarget {
        final AiProfile profile;
        final String apiKey;

        EphemeralTarget(AiProfile profile, String apiKey) {
            this.profile = profile;
            this.apiKey = apiKey;
        }
    }

    private final GridDeckContext ctx;
    private final LlmProviderClient llmClient;
    private final AiToolOrchestrator orchestrator;
    private final LongSupplier clockMs;
    private final OutboundUrlGuard.DnsResolver dnsResolver;
    private final File configFile;

    private AiConfig config = new AiConfig();
    private final Object historyLock = new Object();
    private final LinkedHashMap<String, HistoryEntry> histories =
        new LinkedHashMap<String, HistoryEntry>(32, 0.75f, true);
    private final Map<String, PendingConfirmation> pendingConfirmations =
        new ConcurrentHashMap<String, PendingConfirmation>();
    private final Object rateLock = new Object();
    private final Map<String, Deque<Long>> chatRateBuckets = new LinkedHashMap<String, Deque<Long>>();
    private final Map<String, Deque<Long>> personalTestRateBuckets = new LinkedHashMap<String, Deque<Long>>();

    public AiAssistantService(GridDeckContext ctx, AiPlayerInventoryBridge invBridge) {
        this(ctx, invBridge, LlmProviderClient.defaultHttp(), System::currentTimeMillis, null, 4000L);
    }

    public AiAssistantService(GridDeckContext ctx, AiPlayerInventoryBridge invBridge,
        LlmProviderClient llmClient, LongSupplier clockMs) {
        this(ctx, invBridge, llmClient, clockMs, null, 4000L);
    }

    public AiAssistantService(GridDeckContext ctx, AiPlayerInventoryBridge invBridge,
        LlmProviderClient llmClient, LongSupplier clockMs, OutboundUrlGuard.DnsResolver dnsResolver) {
        this(ctx, invBridge, llmClient, clockMs, dnsResolver, 4000L);
    }

    public AiAssistantService(GridDeckContext ctx, AiPlayerInventoryBridge invBridge,
        LlmProviderClient llmClient, LongSupplier clockMs, OutboundUrlGuard.DnsResolver dnsResolver,
        long mainThreadTimeoutMs) {
        this.ctx = ctx;
        this.llmClient = llmClient != null ? llmClient : LlmProviderClient.defaultHttp();
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
        this.dnsResolver = dnsResolver;
        this.orchestrator = new AiToolOrchestrator(ctx, invBridge, this.clockMs, mainThreadTimeoutMs);
        File dir = ctx != null ? ctx.dataDir() : null;
        this.configFile = dir != null ? new File(dir, CONFIG_FILE_NAME) : null;
        synchronized (this) {
            loadConfigLocked();
        }
        recordCacheCounts();
    }

    // =========================================================================
    // 1. Config & Encrypted Secret Management
    // =========================================================================

    public Map<String, Object> getConfig(boolean isOp) {
        AiConfig snap;
        synchronized (this) {
            snap = config.copy();
        }
        List<Map<String, Object>> profileViews = new ArrayList<Map<String, Object>>();
        int configuredCount = 0;

        for (int i = 0; i < snap.profiles.size(); i++) {
            AiProfile p = snap.profiles.get(i);
            if (p == null || !notBlank(p.id)) continue;
            boolean hasKey = hasProfileSecret(p.id);
            if (p.enabled && hasKey) {
                configuredCount++;
            }
            if (isOp) {
                String masked = hasKey ? getProfileSecretMasked(p.id) : "";
                profileViews.add(p.toMaskedMap(hasKey, masked));
            } else if (p.enabled) {
                // Non-OP receives strictly sanitized summary (NO URLs, NO masked keys)
                profileViews.add(p.toSanitizedSummaryMap(hasKey));
            }
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("sharedEnabled", Boolean.valueOf(snap.sharedEnabled));
        out.put("allowBrowserDirect", Boolean.valueOf(snap.allowBrowserDirect));
        out.put("maxHistoryTurns", Integer.valueOf(snap.maxHistoryTurns));
        out.put("systemPromptExtra", isOp ? (snap.systemPromptExtra != null ? snap.systemPromptExtra : "") : "");
        out.put("canEditShared", Boolean.valueOf(isOp));
        out.put("sharedConfiguredCount", Integer.valueOf(configuredCount));
        out.put("profiles", profileViews);
        return out;
    }

    public Map<String, Object> saveConfig(boolean isOp, JsonObject payload) {
        if (!isOp) {
            throw new SecurityException("仅服务器 OP 可修改服务端共享 AI 配置");
        }
        JsonObject obj = payload != null ? payload : new JsonObject();
        Collection<String> allowedHosts = allowedHosts();
        int serverPort = serverPort();

        // Prepare secret mutations separately so validation errors never partially mutate secrets
        Map<String, String> secretsToPut = new LinkedHashMap<String, String>();
        Set<String> secretsToDelete = new LinkedHashSet<String>();

        synchronized (this) {
            AiConfig next = config.copy();
            if (obj.has("sharedEnabled") && !obj.get("sharedEnabled").isJsonNull()) {
                next.sharedEnabled = obj.get("sharedEnabled").getAsBoolean();
            }
            if (obj.has("allowBrowserDirect") && !obj.get("allowBrowserDirect").isJsonNull()) {
                next.allowBrowserDirect = obj.get("allowBrowserDirect").getAsBoolean();
            }
            if (obj.has("maxHistoryTurns") && !obj.get("maxHistoryTurns").isJsonNull()) {
                int rawTurns = obj.get("maxHistoryTurns").getAsInt();
                next.maxHistoryTurns = Math.max(AiConfig.MIN_HISTORY_TURNS,
                    Math.min(AiConfig.MAX_HISTORY_TURNS, rawTurns));
            }
            if (obj.has("systemPromptExtra") && !obj.get("systemPromptExtra").isJsonNull()) {
                next.systemPromptExtra = truncate(obj.get("systemPromptExtra").getAsString().trim(),
                    MAX_SYSTEM_PROMPT_EXTRA);
            }

            if (obj.has("profiles") && obj.get("profiles").isJsonArray()) {
                JsonArray arr = obj.getAsJsonArray("profiles");
                if (arr.size() > AiConfig.MAX_PROFILES) {
                    throw new IllegalArgumentException(
                        "服务端 AI 配置数量不能超过上限 (" + AiConfig.MAX_PROFILES + ")");
                }
                Set<String> oldIds = new LinkedHashSet<String>();
                for (int i = 0; i < config.profiles.size(); i++) {
                    AiProfile old = config.profiles.get(i);
                    if (old != null && notBlank(old.id)) {
                        oldIds.add(old.id.trim());
                    }
                }

                List<AiProfile> parsedProfiles = new ArrayList<AiProfile>(arr.size());
                Set<String> newIds = new LinkedHashSet<String>();

                for (int i = 0; i < arr.size(); i++) {
                    JsonElement el = arr.get(i);
                    if (el == null || !el.isJsonObject()) continue;
                    JsonObject po = el.getAsJsonObject();

                    String id = sanitizeProfileId(optStr(po, "id"));
                    if (id.isEmpty() || newIds.contains(id)) {
                        id = newProfileId();
                    }
                    newIds.add(id);

                    String protocol = LlmProviderClient.validateProtocol(optStr(po, "protocol"));
                    String model = optStr(po, "model");
                    if (!notBlank(model)) {
                        throw new IllegalArgumentException("配置 [" + id + "] 的模型名称 model 不能为空");
                    }
                    model = truncate(model.trim(), 120);

                    String rawUrl = optStr(po, "baseUrl");
                    String baseUrl = notBlank(rawUrl)
                        ? LlmProviderClient.validateBaseUrl(rawUrl, allowedHosts, serverPort, dnsResolver)
                        : LlmProviderClient.defaultBaseUrlForProtocol(protocol);

                    String name = optStr(po, "name");
                    if (!notBlank(name)) {
                        name = protocol.toUpperCase(Locale.ROOT) + " / " + model;
                    } else {
                        name = truncate(name.trim(), 64);
                    }

                    boolean enabled = !po.has("enabled") || po.get("enabled").isJsonNull()
                        || po.get("enabled").getAsBoolean();
                    int priority = po.has("priority") && !po.get("priority").isJsonNull()
                        ? Math.max(1, Math.min(100, po.get("priority").getAsInt()))
                        : (i + 1);
                    int timeoutSec = po.has("timeoutSec") && !po.get("timeoutSec").isJsonNull()
                        ? Math.max(5, Math.min(120, po.get("timeoutSec").getAsInt()))
                        : 35;

                    parsedProfiles.add(new AiProfile(id, name, protocol, baseUrl, model, enabled, priority, timeoutSec));

                    boolean clearKey = po.has("clearApiKey") && !po.get("clearApiKey").isJsonNull()
                        && po.get("clearApiKey").getAsBoolean();
                    String rawKey = optStr(po, "apiKey");
                    if (clearKey) {
                        secretsToDelete.add(id);
                    } else if (notBlank(rawKey) && !rawKey.trim().startsWith("••••")) {
                        secretsToPut.put(id, rawKey.trim());
                    }
                }

                // Prune secrets belonging to deleted profiles
                for (String oldId : oldIds) {
                    if (!newIds.contains(oldId)) {
                        secretsToDelete.add(oldId);
                    }
                }
                next.profiles = parsedProfiles;
            }

            // Apply validated secret updates to Core's AES-256-GCM SecretVault
            for (String delId : secretsToDelete) {
                deleteProfileSecret(delId);
            }
            for (Map.Entry<String, String> putEntry : secretsToPut.entrySet()) {
                putProfileSecret(putEntry.getKey(), putEntry.getValue());
            }

            this.config = next;
            saveConfigLocked();
        }
        recordCacheCounts();
        return getConfig(true);
    }

    public Map<String, Object> testProfile(boolean isOp, String profileId) {
        if (!isOp) {
            throw new SecurityException("仅服务器 OP 可测试服务端 AI 模型连通性");
        }
        if (!notBlank(profileId)) {
            throw new IllegalArgumentException("缺少待测试的 profileId");
        }
        String targetId = profileId.trim();
        AiProfile found = null;
        synchronized (this) {
            for (int i = 0; i < config.profiles.size(); i++) {
                AiProfile p = config.profiles.get(i);
                if (p != null && targetId.equals(p.id)) {
                    found = p.copy();
                    break;
                }
            }
        }
        if (found == null) {
            throw new IllegalArgumentException("未找到指定的 AI 配置: " + targetId);
        }

        Collection<String> allowedHosts = allowedHosts();
        int serverPort = serverPort();
        String rawUrl = notBlank(found.baseUrl)
            ? found.baseUrl
            : LlmProviderClient.defaultBaseUrlForProtocol(found.protocol);
        found.baseUrl = LlmProviderClient.validateBaseUrl(rawUrl, allowedHosts, serverPort, dnsResolver);

        String apiKey = getProfileSecret(found.id);
        if (!notBlank(apiKey)) {
            Map<String, Object> miss = new LinkedHashMap<String, Object>();
            miss.put("ok", Boolean.FALSE);
            miss.put("profileId", found.id);
            miss.put("protocol", found.protocol);
            miss.put("model", found.model);
            miss.put("latencyMs", Long.valueOf(0L));
            miss.put("message", "该配置尚未设置 API Key，请先保存密钥后再测试");
            return miss;
        }

        LlmProviderClient.LlmResult res = llmClient.complete(
            found,
            apiKey,
            "You are a connectivity test probe. Reply concisely with OK.",
            Collections.singletonList(new LlmProviderClient.LlmMessage("user", "Reply OK")),
            allowedHosts,
            serverPort);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.valueOf(res.ok));
        out.put("profileId", found.id);
        out.put("protocol", found.protocol);
        out.put("model", found.model);
        out.put("latencyMs", Long.valueOf(res.latencyMs));
        out.put("statusCode", Integer.valueOf(res.statusCode));
        out.put("message", res.ok
            ? ("连通成功 (" + res.latencyMs + " ms): " + truncate(res.content, 120))
            : ("连通失败: " + scrubSecret(res.errorMessage, apiKey)));
        return out;
    }

    /**
     * Option-A ephemeral personal proxy connectivity probe ({@code ext.ai.personal.test}).
     * Validates URL through {@link OutboundUrlGuard}, enforces per-user rate limiting (5 req / 60s),
     * executes strictly in memory, and NEVER persists {@code apiKey} to disk, vault, history, or logs.
     */
    public Map<String, Object> testPersonalProxy(String username, boolean isOp, boolean isGuest,
        JsonObject ephemeralConfig) {
        String cleanUser = notBlank(username) ? username.trim() : "";
        if (isGuest || (!isOp && isGuestUsername(cleanUser))) {
            throw new SecurityException("访客只读会话不允许测试个人 AI 代理");
        }
        if (cleanUser.isEmpty()) {
            throw new IllegalArgumentException("缺少用户名");
        }
        long now = clockMs.getAsLong();
        checkRateLimit(personalTestRateBuckets, normalizeUserKey(cleanUser), PERSONAL_TEST_RATE_LIMIT, now,
            "个人模型连通性测试过于频繁（每分钟最多 " + PERSONAL_TEST_RATE_LIMIT + " 次），请稍后再试");

        Collection<String> allowedHosts = allowedHosts();
        int serverPort = serverPort();
        EphemeralTarget target = parseAndValidateEphemeralConfig(ephemeralConfig, allowedHosts, serverPort);

        LlmProviderClient.LlmResult res = llmClient.complete(
            target.profile,
            target.apiKey,
            "You are a connectivity test probe. Reply concisely with OK.",
            Collections.singletonList(new LlmProviderClient.LlmMessage("user", "Reply OK")),
            allowedHosts,
            serverPort);

        boolean ok = res != null && res.ok;
        long latency = res != null ? res.latencyMs : 0L;
        int status = res != null ? res.statusCode : 0;
        String safeMessage;
        if (ok) {
            safeMessage = "连通成功 (" + latency + " ms): " + truncate(scrubSecret(res.content, target.apiKey), 120);
        } else if (isOp) {
            String err = res != null ? scrubSecret(res.errorMessage, target.apiKey) : "null response";
            safeMessage = "连通失败: " + err;
        } else {
            safeMessage = status > 0
                ? ("连通失败：上游服务返回错误 (HTTP " + status + ")")
                : "连通失败：无法连接到目标 AI 接口";
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.valueOf(ok));
        out.put("protocol", target.profile.protocol);
        out.put("model", target.profile.model);
        out.put("latencyMs", Long.valueOf(latency));
        out.put("statusCode", Integer.valueOf(status));
        out.put("message", safeMessage);
        return out;
    }

    // =========================================================================
    // 2. Base Ops Briefing & Multi-Profile / Ephemeral Personal Proxy Chat
    // =========================================================================

    public Map<String, Object> buildBaseBriefing(String username, boolean isOp, String lang) {
        return buildBaseBriefing("", username, isOp, isOp ? "OP" : "OWNER", "", lang);
    }

    public Map<String, Object> buildBaseBriefing(String sid, String username, boolean isOp,
        String role, String guestOwner, String lang) {
        long t0 = System.nanoTime();
        AiToolOrchestrator.CallerIdentity caller = new AiToolOrchestrator.CallerIdentity(
            sid, username, isOp, role, guestOwner);
        Map<String, Object> res = orchestrator.buildBaseBriefing(caller, lang);
        if (ctx != null) {
            ctx.recordStageTiming("snapshot", "ai.briefing", System.nanoTime() - t0);
        }
        return res;
    }

    public Map<String, Object> chat(String username, boolean isOp, boolean isGuest, String message,
        String mode, String lang, String bridgeId, String contextNote) {
        return chat("", username, isOp, isGuest, isOp ? "OP" : (isGuest ? "GUEST" : "OWNER"), "",
            message, mode, lang, bridgeId, contextNote, null);
    }

    public Map<String, Object> chat(String sid, String username, boolean isOp, boolean isGuest,
        String role, String guestOwner, String message, String mode, String lang,
        String bridgeId, String contextNote, JsonObject ephemeralConfig) {
        String cleanUser = notBlank(username) ? username.trim() : "Player";
        boolean effectiveGuest = isGuest || (!isOp && isGuestUsername(cleanUser));
        if (effectiveGuest) {
            throw new SecurityException("访客只读会话不允许调用 AI 对话或写操作");
        }
        if (!notBlank(message)) {
            throw new IllegalArgumentException("消息内容不能为空");
        }

        String userKey = normalizeUserKey(cleanUser);
        long now = clockMs.getAsLong();
        checkRateLimit(chatRateBuckets, userKey, CHAT_RATE_LIMIT, now,
            "AI 对话请求过于频繁（每分钟最多 " + CHAT_RATE_LIMIT + " 次），请稍后再试");

        String cleanMsg = truncate(message.trim(), MAX_MESSAGE_LEN);
        String cleanMode = normalizeMode(mode);
        String cleanLang = normalizeLang(lang);
        Collection<String> allowedHosts = allowedHosts();
        int serverPort = serverPort();

        // Validate ephemeral personal_proxy config BEFORE recording history or calling tools
        EphemeralTarget ephemeralTarget = null;
        if ("personal_proxy".equals(cleanMode)) {
            ephemeralTarget = parseAndValidateEphemeralConfig(ephemeralConfig, allowedHosts, serverPort);
        }

        AiConfig cfgSnap;
        synchronized (this) {
            cfgSnap = config.copy();
        }
        int maxTurns = Math.max(AiConfig.MIN_HISTORY_TURNS, cfgSnap.maxHistoryTurns);

        // Analyze intent, enforce network access checks, gather read-only live telemetry, draft confirmation
        AiToolOrchestrator.CallerIdentity caller = new AiToolOrchestrator.CallerIdentity(
            sid, cleanUser, isOp, role, guestOwner);
        AiToolOrchestrator.TurnAnalysis analysis = orchestrator.analyzeAndGather(
            caller, false, cleanMsg, cleanLang, bridgeId, contextNote);

        // Snapshot prior conversation history BEFORE appending current user message
        List<LlmProviderClient.LlmMessage> priorHistory = snapshotLlmHistory(userKey, maxTurns, now);

        // Record user turn (never stores ephemeralConfig or apiKey!)
        AiChatMessage userMsg = new AiChatMessage();
        userMsg.id = newMsgId("u");
        userMsg.ts = now;
        userMsg.role = "user";
        userMsg.text = cleanMsg;
        appendHistory(userKey, userMsg, maxTurns, now);

        Map<String, Object> confirmationClientMap = null;
        if (analysis.pendingDraft != null) {
            PendingConfirmation pending = createPendingConfirmation(cleanUser, analysis.pendingDraft, now);
            confirmationClientMap = pending.toClientMap(now);
        }

        String finalText = null;
        String providerUsed = LOCAL_PROVIDER;
        String modelUsed = LOCAL_MODEL;
        boolean usedFallback = false;

        if ("personal_proxy".equals(cleanMode) && ephemeralTarget != null) {
            String systemPrompt = buildSystemPrompt(cleanLang, cfgSnap.systemPromptExtra, confirmationClientMap != null);
            List<LlmProviderClient.LlmMessage> llmMessages = new ArrayList<LlmProviderClient.LlmMessage>(priorHistory.size() + 1);
            llmMessages.addAll(priorHistory);
            llmMessages.add(new LlmProviderClient.LlmMessage("user", buildGroundedUserPrompt(cleanMsg, analysis)));

            LlmProviderClient.LlmResult res = llmClient.complete(
                ephemeralTarget.profile,
                ephemeralTarget.apiKey,
                systemPrompt,
                llmMessages,
                allowedHosts,
                serverPort);

            if (res != null && res.ok && notBlank(res.content)) {
                finalText = scrubSecret(res.content.trim(), ephemeralTarget.apiKey);
                providerUsed = ephemeralTarget.profile.protocol;
                modelUsed = ephemeralTarget.profile.model;
                usedFallback = false;
                analysis.toolTrace.add("llm:personal_proxy -> ok (" + res.latencyMs + "ms)");
            } else {
                usedFallback = true;
                providerUsed = LOCAL_PROVIDER;
                modelUsed = LOCAL_MODEL;
                if (isOp) {
                    String err = res != null ? scrubSecret(res.errorMessage, ephemeralTarget.apiKey) : "null response";
                    analysis.toolTrace.add("llm:personal_proxy -> failed (" + err + ")");
                } else {
                    analysis.toolTrace.add("llm:personal_proxy -> failed");
                }
                String failNote = isEnglish(cleanLang)
                    ? "\n\n> *[Failover Notice]* Personal proxy LLM endpoint failed; answered via built-in Offline Industrial Lexicon."
                    : "\n\n> *[故障切换提示]* 个人代理模型调用暂不可用，已自动回退至内置离线工业词典与本地工具引擎。";
                finalText = analysis.localReply + failNote;
            }
        } else if ("server".equals(cleanMode) && cfgSnap.sharedEnabled) {
            List<AiProfile> candidates = new ArrayList<AiProfile>();
            for (int i = 0; i < cfgSnap.profiles.size(); i++) {
                AiProfile p = cfgSnap.profiles.get(i);
                if (p != null && p.enabled && notBlank(p.id) && notBlank(p.model) && hasProfileSecret(p.id)) {
                    candidates.add(p);
                }
            }
            Collections.sort(candidates, new Comparator<AiProfile>() {
                @Override
                public int compare(AiProfile a, AiProfile b) {
                    int c = Integer.compare(a.priority, b.priority);
                    return c != 0 ? c : safeStr(a.id).compareTo(safeStr(b.id));
                }
            });

            if (!candidates.isEmpty()) {
                String systemPrompt = buildSystemPrompt(cleanLang, cfgSnap.systemPromptExtra, confirmationClientMap != null);
                List<LlmProviderClient.LlmMessage> llmMessages = new ArrayList<LlmProviderClient.LlmMessage>(priorHistory.size() + 1);
                llmMessages.addAll(priorHistory);
                llmMessages.add(new LlmProviderClient.LlmMessage("user", buildGroundedUserPrompt(cleanMsg, analysis)));

                int triedCount = 0;
                for (int i = 0; i < candidates.size(); i++) {
                    AiProfile p = candidates.get(i);
                    String apiKey = getProfileSecret(p.id);
                    if (!notBlank(apiKey)) continue;
                    triedCount++;
                    LlmProviderClient.LlmResult res = llmClient.complete(
                        p, apiKey, systemPrompt, llmMessages, allowedHosts, serverPort);
                    if (res != null && res.ok && notBlank(res.content)) {
                        finalText = scrubSecret(res.content.trim(), apiKey);
                        providerUsed = p.protocol;
                        modelUsed = p.model;
                        usedFallback = false;
                        if (isOp) {
                            analysis.toolTrace.add("llm:" + p.id + "(" + p.protocol + "/" + p.model + ") -> ok (" + res.latencyMs + "ms)");
                        } else {
                            analysis.toolTrace.add("llm:server -> ok (" + res.latencyMs + "ms)");
                        }
                        break;
                    } else {
                        if (isOp) {
                            String err = res != null ? scrubSecret(res.errorMessage, apiKey) : "null response";
                            analysis.toolTrace.add("llm:" + p.id + "(" + p.protocol + "/" + p.model + ") -> failed (" + err + ")");
                        } else {
                            analysis.toolTrace.add("llm:server -> failed");
                        }
                    }
                }

                if (finalText == null) {
                    usedFallback = true;
                    providerUsed = LOCAL_PROVIDER;
                    modelUsed = LOCAL_MODEL;
                    String failNote = isEnglish(cleanLang)
                        ? ("\n\n> *[Failover Notice]* All server LLM profiles were unavailable ("
                            + triedCount + " tried); answered via built-in Offline Industrial Lexicon.")
                        : ("\n\n> *[故障切换提示]* 服务端云端模型均暂不可用（已尝试 "
                            + triedCount + " 个配置），已自动回退至内置离线工业词典与本地工具引擎。");
                    finalText = analysis.localReply + failNote;
                }
            } else {
                finalText = analysis.localReply;
                providerUsed = LOCAL_PROVIDER;
                modelUsed = LOCAL_MODEL;
                usedFallback = true;
                analysis.toolTrace.add("llm:local-lexicon");
            }
        } else {
            // Mode is "local" OR sharedEnabled == false
            finalText = analysis.localReply;
            providerUsed = LOCAL_PROVIDER;
            modelUsed = LOCAL_MODEL;
            usedFallback = !"local".equals(cleanMode);
            analysis.toolTrace.add("llm:local-lexicon");
        }

        long replyTs = clockMs.getAsLong();
        AiChatMessage assistantMsg = new AiChatMessage();
        assistantMsg.id = newMsgId("a");
        assistantMsg.ts = replyTs;
        assistantMsg.role = "assistant";
        assistantMsg.text = finalText;
        assistantMsg.providerUsed = providerUsed;
        assistantMsg.modelUsed = modelUsed;
        assistantMsg.usedFallback = usedFallback;
        assistantMsg.toolTrace = new ArrayList<String>(analysis.toolTrace);
        assistantMsg.focusTargets = new ArrayList<Map<String, Object>>(analysis.focusTargets);
        assistantMsg.confirmation = confirmationClientMap;
        appendHistory(userKey, assistantMsg, maxTurns, replyTs);

        recordCacheCounts();

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("reply", assistantMsg.text);
        out.put("message", assistantMsg.toMap());
        out.put("id", assistantMsg.id);
        out.put("ts", Long.valueOf(assistantMsg.ts));
        out.put("role", assistantMsg.role);
        out.put("text", assistantMsg.text);
        out.put("providerUsed", assistantMsg.providerUsed);
        out.put("modelUsed", assistantMsg.modelUsed);
        out.put("usedFallback", Boolean.valueOf(assistantMsg.usedFallback));
        out.put("toolTrace", assistantMsg.toolTrace);
        out.put("focusTargets", assistantMsg.focusTargets);
        if (assistantMsg.confirmation != null) {
            out.put("confirmation", assistantMsg.confirmation);
        }
        return out;
    }

    // =========================================================================
    // 3. Confirmation-Gated Execution (Single-Use, User-Bound, 5-Min TTL)
    // =========================================================================

    public Map<String, Object> confirmAction(String username, boolean isOp, String confirmToken) {
        return confirmAction("", username, isOp, isOp ? "OP" : "OWNER", "", confirmToken);
    }

    public Map<String, Object> confirmAction(String sid, String username, boolean isOp,
        String role, String guestOwner, String confirmToken) {
        String cleanUser = notBlank(username) ? username.trim() : "";
        if (!isOp && isGuestUsername(cleanUser)) {
            throw new SecurityException("访客只读会话不允许确认执行写操作");
        }
        if (!notBlank(confirmToken)) {
            throw new IllegalArgumentException("缺少确认令牌 confirmToken");
        }
        String token = confirmToken.trim();
        long now = clockMs.getAsLong();
        pruneExpiredConfirmations(now);

        PendingConfirmation pending = pendingConfirmations.get(token);
        if (pending == null) {
            Map<String, Object> miss = new LinkedHashMap<String, Object>();
            miss.put("ok", Boolean.FALSE);
            miss.put("actionType", "");
            miss.put("resultMessage", "确认令牌不存在、已过期或已被使用");
            miss.put("details", Collections.singletonMap("reason", "not_found_or_used"));
            return miss;
        }
        // Strict ownership check BEFORE consuming token so other users cannot DoS the owner's token!
        if (!pending.username.equalsIgnoreCase(cleanUser)) {
            throw new SecurityException("无权确认其他玩家 (" + pending.username + ") 发起的操作");
        }
        if (pending.isExpired(now)) {
            pendingConfirmations.remove(token, pending);
            Map<String, Object> exp = new LinkedHashMap<String, Object>();
            exp.put("ok", Boolean.FALSE);
            exp.put("actionType", pending.actionType);
            exp.put("resultMessage", "确认卡片已超过 5 分钟有效期，请重新发起指令");
            exp.put("details", Collections.singletonMap("reason", "expired"));
            return exp;
        }
        // Re-verify network access for AE actions BEFORE consuming token so denied callers don't fail silently
        AiToolOrchestrator.CallerIdentity caller = new AiToolOrchestrator.CallerIdentity(
            sid, cleanUser, isOp, role, guestOwner);
        if (PendingConfirmation.ACTION_AE_CRAFT.equals(pending.actionType)
            || PendingConfirmation.ACTION_AE_WITHDRAW.equals(pending.actionType)) {
            Object rawBridge = pending.params != null ? pending.params.get("bridgeId") : null;
            String bridgeId = rawBridge != null ? String.valueOf(rawBridge).trim() : "";
            if (notBlank(bridgeId) && ctx != null) {
                boolean allowed = notBlank(sid)
                    ? ctx.canAccessNetwork(sid, bridgeId, true)
                    : ctx.canAccessNetworkByActor(cleanUser, isOp, caller.role, caller.guestOwner, bridgeId, true);
                if (!allowed) {
                    throw new SecurityException("无权操作目标 AE 网络: " + bridgeId);
                }
            }
        }
        // Atomic single-use consumption
        if (!pendingConfirmations.remove(token, pending)) {
            Map<String, Object> race = new LinkedHashMap<String, Object>();
            race.put("ok", Boolean.FALSE);
            race.put("actionType", pending.actionType);
            race.put("resultMessage", "该确认令牌已被消费，请勿重复提交");
            race.put("details", Collections.singletonMap("reason", "already_consumed"));
            return race;
        }

        Map<String, Object> res = orchestrator.executeConfirmation(pending, caller);

        if (ctx != null) {
            String toolName = notBlank(pending.actionType) ? pending.actionType.trim() : "unknown";
            String targetSummary = notBlank(pending.summary)
                ? pending.summary.trim()
                : (notBlank(pending.title) ? pending.title.trim() : toolName);
            String resultMsg = res.get("resultMessage") != null ? String.valueOf(res.get("resultMessage")) : "";
            String outcome = "ok=" + res.get("ok") + ", msg=" + truncate(resultMsg, 300);
            ctx.recordAudit("ai", cleanUser, "confirm." + toolName, truncate(targetSummary, 240), outcome);
        }
        if (ctx != null && ctx.logger() != null) {
            ctx.logger().info("[ext.ai][AUDIT] confirm user={} action={} ok={} msg={}",
                cleanUser, pending.actionType, res.get("ok"), res.get("resultMessage"));
        }

        // Append execution outcome to user's history
        int maxTurns;
        synchronized (this) {
            maxTurns = config.maxHistoryTurns;
        }
        long doneTs = clockMs.getAsLong();
        AiChatMessage outcomeMsg = new AiChatMessage();
        outcomeMsg.id = newMsgId("e");
        outcomeMsg.ts = doneTs;
        outcomeMsg.role = "assistant";
        outcomeMsg.text = (Boolean.TRUE.equals(res.get("ok")) ? "[已执行] " : "[执行未完成] ")
            + String.valueOf(res.get("resultMessage"));
        outcomeMsg.providerUsed = "tool-executor";
        outcomeMsg.modelUsed = pending.actionType;
        outcomeMsg.usedFallback = false;
        outcomeMsg.toolTrace.add("confirm:" + pending.actionType);
        appendHistory(normalizeUserKey(cleanUser), outcomeMsg, maxTurns, doneTs);
        recordCacheCounts();
        return res;
    }

    public Map<String, Object> cancelAction(String username, String confirmToken) {
        String cleanUser = notBlank(username) ? username.trim() : "";
        if (!notBlank(confirmToken)) {
            throw new IllegalArgumentException("缺少确认令牌 confirmToken");
        }
        String token = confirmToken.trim();
        PendingConfirmation pending = pendingConfirmations.get(token);
        if (pending != null && !pending.username.equalsIgnoreCase(cleanUser)) {
            throw new SecurityException("无权取消其他玩家 (" + pending.username + ") 发起的操作");
        }
        boolean cancelled = pending != null && pendingConfirmations.remove(token, pending);
        recordCacheCounts();
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("cancelled", Boolean.valueOf(cancelled));
        out.put("confirmToken", token);
        return out;
    }

    // =========================================================================
    // 4. Per-User Bounded LRU/TTL History & Ops Refresh
    // =========================================================================

    public Map<String, Object> listHistory(String username) {
        String userKey = normalizeUserKey(username);
        long now = clockMs.getAsLong();
        List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
        synchronized (historyLock) {
            pruneHistoriesLocked(now);
            HistoryEntry entry = histories.get(userKey);
            if (entry != null) {
                entry.lastAccessMs = now;
                for (int i = 0; i < entry.messages.size(); i++) {
                    rows.add(entry.messages.get(i).toMap());
                }
            }
        }
        int maxTurns;
        synchronized (this) {
            maxTurns = config.maxHistoryTurns;
        }
        List<Map<String, Object>> pendingRows = new ArrayList<Map<String, Object>>();
        pruneExpiredConfirmations(now);
        for (PendingConfirmation pc : pendingConfirmations.values()) {
            if (pc != null && pc.username != null && pc.username.equalsIgnoreCase(username)) {
                pendingRows.add(pc.toClientMap(now));
            }
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("messages", rows);
        out.put("history", rows);
        out.put("pendingConfirmations", pendingRows);
        out.put("count", Integer.valueOf(rows.size()));
        out.put("maxHistoryTurns", Integer.valueOf(maxTurns));
        return out;
    }

    public Map<String, Object> clearHistory(String username) {
        String userKey = normalizeUserKey(username);
        int cleared;
        synchronized (historyLock) {
            HistoryEntry removed = histories.remove(userKey);
            cleared = removed != null ? removed.messages.size() : 0;
        }
        recordCacheCounts();
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("cleared", Integer.valueOf(cleared));
        return out;
    }

    public Map<String, Object> buildRefreshSummary() {
        long now = clockMs.getAsLong();
        pruneExpiredConfirmations(now);
        int historyUsers;
        synchronized (historyLock) {
            pruneHistoriesLocked(now);
            historyUsers = histories.size();
        }
        AiConfig snap;
        synchronized (this) {
            if (configFile != null && configFile.isFile()) {
                loadConfigLocked();
            }
            snap = config.copy();
        }
        int configured = 0;
        for (int i = 0; i < snap.profiles.size(); i++) {
            AiProfile p = snap.profiles.get(i);
            if (p != null && p.enabled && notBlank(p.id) && hasProfileSecret(p.id)) {
                configured++;
            }
        }
        recordCacheCounts();
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("sharedEnabled", Boolean.valueOf(snap.sharedEnabled));
        out.put("profilesCount", Integer.valueOf(snap.profiles.size()));
        out.put("sharedConfiguredCount", Integer.valueOf(configured));
        out.put("pendingConfirmations", Integer.valueOf(pendingConfirmations.size()));
        out.put("activeHistoryUsers", Integer.valueOf(historyUsers));
        return out;
    }

    public synchronized void flush() {
        saveConfigLocked();
    }

    // =========================================================================
    // 5. Internal Helpers
    // =========================================================================

    private EphemeralTarget parseAndValidateEphemeralConfig(JsonObject cfg,
        Collection<String> allowedHosts, int serverPort) {
        if (cfg == null) {
            throw new IllegalArgumentException("personal_proxy 模式缺少 ephemeralConfig 配置");
        }
        String protocol = LlmProviderClient.validateProtocol(optStr(cfg, "protocol"));
        String model = optStr(cfg, "model");
        if (!notBlank(model)) {
            throw new IllegalArgumentException("ephemeralConfig 缺少模型名称 model");
        }
        model = truncate(model.trim(), 120);

        String rawUrl = optStr(cfg, "baseUrl");
        String targetUrl = notBlank(rawUrl)
            ? rawUrl.trim()
            : LlmProviderClient.defaultBaseUrlForProtocol(protocol);
        String validBaseUrl = LlmProviderClient.validateBaseUrl(targetUrl, allowedHosts, serverPort, dnsResolver);

        String rawKey = optStr(cfg, "apiKey");
        String apiKey = rawKey != null ? rawKey.trim() : "";

        int timeoutSec = cfg.has("timeoutSec") && !cfg.get("timeoutSec").isJsonNull()
            ? Math.max(5, Math.min(90, cfg.get("timeoutSec").getAsInt()))
            : 35;

        AiProfile ephemeralProfile = new AiProfile(
            "__ephemeral__", "Personal Proxy", protocol, validBaseUrl, model, true, 1, timeoutSec);
        return new EphemeralTarget(ephemeralProfile, apiKey);
    }

    private void checkRateLimit(Map<String, Deque<Long>> buckets, String userKey, int maxRequests, long nowMs,
        String errMsg) {
        synchronized (rateLock) {
            if (buckets.size() > MAX_RATE_BUCKETS) {
                Iterator<Map.Entry<String, Deque<Long>>> it = buckets.entrySet().iterator();
                while (it.hasNext()) {
                    Deque<Long> dq = it.next().getValue();
                    while (!dq.isEmpty() && nowMs - dq.peekFirst().longValue() >= RATE_WINDOW_MS) {
                        dq.removeFirst();
                    }
                    if (dq.isEmpty()) {
                        it.remove();
                    }
                }
            }
            Deque<Long> dq = buckets.get(userKey);
            if (dq == null) {
                dq = new ArrayDeque<Long>();
                buckets.put(userKey, dq);
            }
            while (!dq.isEmpty() && nowMs - dq.peekFirst().longValue() >= RATE_WINDOW_MS) {
                dq.removeFirst();
            }
            if (dq.size() >= maxRequests) {
                throw new IllegalStateException(errMsg);
            }
            dq.addLast(Long.valueOf(nowMs));
        }
    }

    private Collection<String> allowedHosts() {
        return ctx != null && ctx.outboundAllowedHosts() != null
            ? ctx.outboundAllowedHosts()
            : Collections.<String>emptyList();
    }

    private int serverPort() {
        return ctx != null ? ctx.serverPort() : 8090;
    }

    private PendingConfirmation createPendingConfirmation(String username, AiToolOrchestrator.PendingDraft draft,
        long nowMs) {
        pruneExpiredConfirmations(nowMs);
        enforceUserPendingCap(username);

        PendingConfirmation pc = new PendingConfirmation();
        pc.confirmToken = "cfm_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        pc.username = username;
        pc.actionType = draft.actionType;
        pc.title = draft.title;
        pc.summary = draft.summary;
        pc.params = new LinkedHashMap<String, Object>(draft.params);
        pc.items = new ArrayList<Map<String, Object>>(draft.items);
        pc.createdAt = nowMs;
        pc.expiresAt = nowMs + PendingConfirmation.DEFAULT_TTL_MS;
        pendingConfirmations.put(pc.confirmToken, pc);
        return pc;
    }

    private void pruneExpiredConfirmations(long nowMs) {
        Iterator<Map.Entry<String, PendingConfirmation>> it = pendingConfirmations.entrySet().iterator();
        while (it.hasNext()) {
            PendingConfirmation pc = it.next().getValue();
            if (pc == null || pc.isExpired(nowMs)) {
                it.remove();
            }
        }
    }

    private void enforceUserPendingCap(String username) {
        List<PendingConfirmation> owned = new ArrayList<PendingConfirmation>();
        for (PendingConfirmation pc : pendingConfirmations.values()) {
            if (pc != null && pc.username != null && pc.username.equalsIgnoreCase(username)) {
                owned.add(pc);
            }
        }
        if (owned.size() < MAX_PENDING_PER_USER) {
            return;
        }
        Collections.sort(owned, new Comparator<PendingConfirmation>() {
            @Override
            public int compare(PendingConfirmation a, PendingConfirmation b) {
                return Long.compare(a.createdAt, b.createdAt);
            }
        });
        int toRemove = owned.size() - MAX_PENDING_PER_USER + 1;
        for (int i = 0; i < toRemove && i < owned.size(); i++) {
            pendingConfirmations.remove(owned.get(i).confirmToken);
        }
    }

    private void appendHistory(String userKey, AiChatMessage msg, int maxTurns, long nowMs) {
        int maxMessages = Math.max(2, maxTurns * 2);
        synchronized (historyLock) {
            pruneHistoriesLocked(nowMs);
            HistoryEntry entry = histories.get(userKey);
            if (entry == null) {
                entry = new HistoryEntry(nowMs);
                histories.put(userKey, entry);
            }
            entry.lastAccessMs = nowMs;
            entry.messages.add(msg);
            while (entry.messages.size() > maxMessages) {
                entry.messages.remove(0);
            }
            evictExcessHistoriesLocked();
        }
    }

    private List<LlmProviderClient.LlmMessage> snapshotLlmHistory(String userKey, int maxTurns, long nowMs) {
        int maxPrior = Math.max(2, Math.min(20, maxTurns * 2));
        List<LlmProviderClient.LlmMessage> out = new ArrayList<LlmProviderClient.LlmMessage>();
        synchronized (historyLock) {
            pruneHistoriesLocked(nowMs);
            HistoryEntry entry = histories.get(userKey);
            if (entry == null) return Collections.emptyList();
            entry.lastAccessMs = nowMs;
            int start = Math.max(0, entry.messages.size() - maxPrior);
            for (int i = start; i < entry.messages.size(); i++) {
                AiChatMessage m = entry.messages.get(i);
                if (m == null || !notBlank(m.text)) continue;
                String role = "user".equalsIgnoreCase(m.role) ? "user" : "assistant";
                out.add(new LlmProviderClient.LlmMessage(role, truncate(m.text, 1500)));
            }
        }
        return out;
    }

    private void pruneHistoriesLocked(long nowMs) {
        Iterator<Map.Entry<String, HistoryEntry>> it = histories.entrySet().iterator();
        while (it.hasNext()) {
            HistoryEntry entry = it.next().getValue();
            if (entry == null || (nowMs - entry.lastAccessMs) > HISTORY_TTL_MS) {
                it.remove();
            }
        }
        evictExcessHistoriesLocked();
    }

    private void evictExcessHistoriesLocked() {
        while (histories.size() > MAX_HISTORY_USERS) {
            Iterator<Map.Entry<String, HistoryEntry>> it = histories.entrySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            } else {
                break;
            }
        }
    }

    private static String buildSystemPrompt(String lang, String extra, boolean hasConfirmationCard) {
        StringBuilder sb = new StringBuilder();
        sb.append("You are GridDeck AI Industrial Commander for vanilla GregTech: New Horizons (GTNH 2.9.0). ");
        sb.append("Be concise, accurate, and grounded strictly in the provided live ContractBus telemetry. ");
        sb.append("Never fabricate item counts, coordinates, or EU metrics. ");
        if (hasConfirmationCard) {
            sb.append("A server-side confirmation card has been attached for a mutating action; ");
            sb.append("summarize the planned action and instruct the user to click Confirm. ");
            sb.append("NEVER claim the write action has already executed. ");
        }
        sb.append(isEnglish(lang) ? "Respond in English." : "请使用简洁专业的中文回复（必要时保留 GTNH 专有术语）。");
        if (notBlank(extra)) {
            sb.append("\nAdditional Server Guidance:\n").append(extra.trim());
        }
        return sb.toString();
    }

    private static String buildGroundedUserPrompt(String userMessage, AiToolOrchestrator.TurnAnalysis analysis) {
        StringBuilder sb = new StringBuilder();
        sb.append("User Request:\n").append(userMessage);
        if (analysis != null && notBlank(analysis.telemetryContext)) {
            sb.append("\n\nLive Server Telemetry (Read-Only Ground Truth):\n")
                .append(truncate(analysis.telemetryContext, 3000));
        }
        return sb.toString();
    }

    private void loadConfigLocked() {
        AiConfig loaded = null;
        if (configFile != null) {
            try {
                loaded = AtomicJsonStore.readJsonWithFallback(configFile, AiConfig.class, GSON);
            } catch (Exception e) {
                if (ctx != null && ctx.logger() != null) {
                    ctx.logger().warn("[ext.ai] Failed to load config.json from {}: {}",
                        configFile.getAbsolutePath(), e.getMessage());
                }
            }
        }
        if (loaded == null) {
            this.config = new AiConfig();
            return;
        }
        loaded.maxHistoryTurns = Math.max(AiConfig.MIN_HISTORY_TURNS,
            Math.min(AiConfig.MAX_HISTORY_TURNS,
                loaded.maxHistoryTurns > 0 ? loaded.maxHistoryTurns : AiConfig.DEFAULT_MAX_HISTORY_TURNS));
        if (loaded.systemPromptExtra == null) {
            loaded.systemPromptExtra = "";
        }
        Collection<String> allowedHosts = allowedHosts();
        int serverPort = serverPort();
        List<AiProfile> cleanProfiles = new ArrayList<AiProfile>();
        if (loaded.profiles != null) {
            for (int i = 0; i < loaded.profiles.size() && cleanProfiles.size() < AiConfig.MAX_PROFILES; i++) {
                AiProfile p = loaded.profiles.get(i);
                if (p == null || !notBlank(p.id) || !notBlank(p.model)) continue;
                try {
                    p.protocol = LlmProviderClient.validateProtocol(p.protocol);
                    p.baseUrl = notBlank(p.baseUrl)
                        ? LlmProviderClient.validateBaseUrl(p.baseUrl, allowedHosts, serverPort, dnsResolver)
                        : LlmProviderClient.defaultBaseUrlForProtocol(p.protocol);
                    p.timeoutSec = Math.max(5, Math.min(120, p.timeoutSec > 0 ? p.timeoutSec : 35));
                    p.priority = Math.max(1, Math.min(100, p.priority > 0 ? p.priority : (i + 1)));
                    cleanProfiles.add(p);
                } catch (RuntimeException ignored) {
                    // skip corrupted or policy-blocked profile entries
                }
            }
        }
        loaded.profiles = cleanProfiles;
        this.config = loaded;
    }

    private void saveConfigLocked() {
        if (configFile == null) return;
        try {
            AtomicJsonStore.writeJsonAtomic(configFile, config.copy(), GSON);
        } catch (Exception e) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.ai] Failed to write config.json atomically: {}", e.getMessage());
            }
        }
    }

    private void putProfileSecret(String profileId, String rawKey) {
        if (ctx != null && notBlank(profileId)) {
            ctx.putSecret(SECRET_PREFIX + profileId.trim(), rawKey);
        }
    }

    private String getProfileSecret(String profileId) {
        return (ctx != null && notBlank(profileId)) ? ctx.getSecret(SECRET_PREFIX + profileId.trim()) : null;
    }

    private String getProfileSecretMasked(String profileId) {
        return (ctx != null && notBlank(profileId)) ? ctx.getSecretMasked(SECRET_PREFIX + profileId.trim()) : "";
    }

    private boolean hasProfileSecret(String profileId) {
        return ctx != null && notBlank(profileId) && ctx.hasSecret(SECRET_PREFIX + profileId.trim());
    }

    private void deleteProfileSecret(String profileId) {
        if (ctx != null && notBlank(profileId)) {
            ctx.deleteSecret(SECRET_PREFIX + profileId.trim());
        }
    }

    private void recordCacheCounts() {
        if (ctx != null) {
            ctx.recordCacheCount("profiles", config.profiles.size());
            ctx.recordCacheCount("pending", pendingConfirmations.size());
            synchronized (historyLock) {
                ctx.recordCacheCount("historyUsers", histories.size());
            }
        }
    }

    public static boolean isGuestUsername(String username) {
        if (!notBlank(username)) return false;
        String lower = username.trim().toLowerCase(Locale.ROOT);
        return "guest".equals(lower) || lower.startsWith("guest@") || lower.startsWith("guest:");
    }

    private static String scrubSecret(String text, String apiKey) {
        if (text == null) return "";
        if (!notBlank(apiKey)) return text;
        String clean = apiKey.trim();
        if (clean.length() < 4) return text;
        return text.replace(clean, "[REDACTED]");
    }

    private static String sanitizeProfileId(String raw) {
        if (!notBlank(raw)) return "";
        StringBuilder sb = new StringBuilder();
        String trimmed = raw.trim();
        for (int i = 0; i < trimmed.length() && sb.length() < 40; i++) {
            char c = trimmed.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String newProfileId() {
        return "prof_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private static String newMsgId(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    private static String normalizeUserKey(String username) {
        return notBlank(username) ? username.trim().toLowerCase(Locale.ROOT) : "_anon";
    }

    private static String normalizeMode(String mode) {
        if (notBlank(mode)) {
            String m = mode.trim().toLowerCase(Locale.ROOT);
            if ("local".equals(m)) return "local";
            if ("personal_proxy".equals(m)) return "personal_proxy";
        }
        return "server";
    }

    private static String normalizeLang(String lang) {
        return isEnglish(lang) ? "en" : "zh";
    }

    private static boolean isEnglish(String lang) {
        return lang != null && lang.trim().toLowerCase(Locale.ROOT).startsWith("en");
    }

    private static String optStr(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return null;
        return obj.get(key).getAsString();
    }

    private static String safeStr(String s) {
        return s != null ? s : "";
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }
}
