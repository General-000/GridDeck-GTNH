package com.general000.griddeck.ext.ai.service;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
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
 *   <li>Persists non-secret configuration in {@code config.json} under {@code ctx.dataDir()} while storing
 *       all API keys strictly encrypted in Core's AES-256-GCM {@code SecretVault} ({@code profile_<id>}).</li>
 *   <li>Enforces OP-only writes for shared LLM profile management and profile connectivity probing.</li>
 *   <li>Executes priority-ordered multi-profile failover across OpenAI/Gemini/Anthropic with seamless
 *       fallback to the built-in Offline Local Industrial Lexicon.</li>
 *   <li>Enforces single-use, user-bound, 5-minute TTL {@link PendingConfirmation} gating on all write tools.</li>
 *   <li>Maintains per-user bounded chat history ({@code maxHistoryTurns * 2}).</li>
 * </ul>
 */
public final class AiAssistantService {

    public static final String CONFIG_FILE_NAME = "config.json";
    public static final String SECRET_PREFIX = "profile_";
    public static final String LOCAL_PROVIDER = "local-lexicon";
    public static final String LOCAL_MODEL = "offline-industrial-lexicon";

    private static final int MAX_MESSAGE_LEN = 4000;
    private static final int MAX_SYSTEM_PROMPT_EXTRA = 2000;
    private static final int MAX_PENDING_PER_USER = 16;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private final GridDeckContext ctx;
    private final LlmProviderClient llmClient;
    private final AiToolOrchestrator orchestrator;
    private final LongSupplier clockMs;
    private final File configFile;

    private AiConfig config = new AiConfig();
    private final Map<String, List<AiChatMessage>> histories =
        new ConcurrentHashMap<String, List<AiChatMessage>>();
    private final Map<String, PendingConfirmation> pendingConfirmations =
        new ConcurrentHashMap<String, PendingConfirmation>();

    public AiAssistantService(GridDeckContext ctx, AiPlayerInventoryBridge invBridge) {
        this(ctx, invBridge, LlmProviderClient.defaultHttp(), System::currentTimeMillis);
    }

    public AiAssistantService(GridDeckContext ctx, AiPlayerInventoryBridge invBridge,
        LlmProviderClient llmClient, LongSupplier clockMs) {
        this.ctx = ctx;
        this.llmClient = llmClient != null ? llmClient : LlmProviderClient.defaultHttp();
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
        this.orchestrator = new AiToolOrchestrator(ctx, invBridge, this.clockMs);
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
                        ? LlmProviderClient.validateBaseUrl(rawUrl)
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
            Collections.singletonList(new LlmProviderClient.LlmMessage("user", "Reply OK")));

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.valueOf(res.ok));
        out.put("profileId", found.id);
        out.put("protocol", found.protocol);
        out.put("model", found.model);
        out.put("latencyMs", Long.valueOf(res.latencyMs));
        out.put("statusCode", Integer.valueOf(res.statusCode));
        out.put("message", res.ok
            ? ("连通成功 (" + res.latencyMs + " ms): " + truncate(res.content, 120))
            : ("连通失败: " + res.errorMessage));
        return out;
    }

    // =========================================================================
    // 2. Base Ops Briefing & Multi-Profile Failover Chat
    // =========================================================================

    public Map<String, Object> buildBaseBriefing(String username, boolean isOp, String lang) {
        long t0 = System.nanoTime();
        Map<String, Object> res = orchestrator.buildBaseBriefing(username, isOp, lang);
        if (ctx != null) {
            ctx.recordStageTiming("snapshot", "ai.briefing", System.nanoTime() - t0);
        }
        return res;
    }

    public Map<String, Object> chat(String username, boolean isOp, boolean isGuest, String message,
        String mode, String lang, String bridgeId, String contextNote) {
        if (!notBlank(message)) {
            throw new IllegalArgumentException("消息内容不能为空");
        }
        String cleanUser = notBlank(username) ? username.trim() : "Player";
        String userKey = normalizeUserKey(cleanUser);
        String cleanMsg = truncate(message.trim(), MAX_MESSAGE_LEN);
        String cleanMode = normalizeMode(mode);
        String cleanLang = normalizeLang(lang);
        long now = clockMs.getAsLong();

        AiConfig cfgSnap;
        synchronized (this) {
            cfgSnap = config.copy();
        }
        int maxTurns = Math.max(AiConfig.MIN_HISTORY_TURNS, cfgSnap.maxHistoryTurns);

        // Snapshot prior conversation history BEFORE appending current user message
        List<LlmProviderClient.LlmMessage> priorHistory = snapshotLlmHistory(userKey, maxTurns);

        // Record user turn
        AiChatMessage userMsg = new AiChatMessage();
        userMsg.id = newMsgId("u");
        userMsg.ts = now;
        userMsg.role = "user";
        userMsg.text = cleanMsg;
        appendHistory(userKey, userMsg, maxTurns);

        // Analyze intent, gather read-only live telemetry via ContractBus, and draft confirmation if write intent
        boolean effectiveGuest = isGuest || (!isOp && isGuestUsername(cleanUser));
        AiToolOrchestrator.TurnAnalysis analysis = orchestrator.analyzeAndGather(
            cleanUser, isOp, effectiveGuest, cleanMsg, cleanLang, bridgeId, contextNote);

        Map<String, Object> confirmationClientMap = null;
        if (analysis.pendingDraft != null && !effectiveGuest) {
            PendingConfirmation pending = createPendingConfirmation(cleanUser, analysis.pendingDraft, now);
            confirmationClientMap = pending.toClientMap(now);
        }

        // Select LLM failover candidates (only when mode="server" and sharedEnabled)
        List<AiProfile> candidates = new ArrayList<AiProfile>();
        if ("server".equals(cleanMode) && cfgSnap.sharedEnabled) {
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
        }

        String finalText = null;
        String providerUsed = LOCAL_PROVIDER;
        String modelUsed = LOCAL_MODEL;
        boolean usedFallback = false;

        if (!candidates.isEmpty()) {
            String systemPrompt = buildSystemPrompt(cleanLang, cfgSnap.systemPromptExtra, confirmationClientMap != null);
            List<LlmProviderClient.LlmMessage> llmMessages = new ArrayList<LlmProviderClient.LlmMessage>(priorHistory.size() + 1);
            llmMessages.addAll(priorHistory);
            llmMessages.add(new LlmProviderClient.LlmMessage("user", buildGroundedUserPrompt(cleanMsg, analysis)));

            List<String> failures = new ArrayList<String>();
            for (int i = 0; i < candidates.size(); i++) {
                AiProfile p = candidates.get(i);
                String apiKey = getProfileSecret(p.id);
                if (!notBlank(apiKey)) continue;
                LlmProviderClient.LlmResult res = llmClient.complete(p, apiKey, systemPrompt, llmMessages);
                if (res != null && res.ok && notBlank(res.content)) {
                    finalText = res.content.trim();
                    providerUsed = p.protocol;
                    modelUsed = p.model;
                    usedFallback = false;
                    analysis.toolTrace.add("llm:" + p.id + "(" + p.protocol + "/" + p.model + ") -> ok (" + res.latencyMs + "ms)");
                    break;
                } else {
                    String err = res != null ? res.errorMessage : "null response";
                    failures.add(p.name + ": " + err);
                    analysis.toolTrace.add("llm:" + p.id + "(" + p.protocol + "/" + p.model + ") -> failed (" + err + ")");
                }
            }

            if (finalText == null) {
                // All configured server profiles failed -> graceful failover to Offline Local Industrial Lexicon
                usedFallback = true;
                providerUsed = LOCAL_PROVIDER;
                modelUsed = LOCAL_MODEL;
                String failNote = isEnglish(cleanLang)
                    ? ("\n\n> *[Failover Notice]* All server LLM profiles were unavailable ("
                        + failures.size() + " tried); answered via built-in Offline Industrial Lexicon.")
                    : ("\n\n> *[故障切换提示]* 服务端云端模型均暂不可用（已尝试 "
                        + failures.size() + " 个配置），已自动回退至内置离线工业词典与本地工具引擎。");
                finalText = analysis.localReply + failNote;
            }
        } else {
            // Mode is "local" OR no server profile configured/enabled
            finalText = analysis.localReply;
            providerUsed = LOCAL_PROVIDER;
            modelUsed = LOCAL_MODEL;
            usedFallback = !"local".equals(cleanMode);
            analysis.toolTrace.add("llm:local-lexicon");
        }

        AiChatMessage assistantMsg = new AiChatMessage();
        assistantMsg.id = newMsgId("a");
        assistantMsg.ts = clockMs.getAsLong();
        assistantMsg.role = "assistant";
        assistantMsg.text = finalText;
        assistantMsg.providerUsed = providerUsed;
        assistantMsg.modelUsed = modelUsed;
        assistantMsg.usedFallback = usedFallback;
        assistantMsg.toolTrace = new ArrayList<String>(analysis.toolTrace);
        assistantMsg.focusTargets = new ArrayList<Map<String, Object>>(analysis.focusTargets);
        assistantMsg.confirmation = confirmationClientMap;
        appendHistory(userKey, assistantMsg, maxTurns);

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
        // Atomic single-use consumption
        if (!pendingConfirmations.remove(token, pending)) {
            Map<String, Object> race = new LinkedHashMap<String, Object>();
            race.put("ok", Boolean.FALSE);
            race.put("actionType", pending.actionType);
            race.put("resultMessage", "该确认令牌已被消费，请勿重复提交");
            race.put("details", Collections.singletonMap("reason", "already_consumed"));
            return race;
        }

        Map<String, Object> res = orchestrator.executeConfirmation(pending, isOp);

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
        AiChatMessage outcomeMsg = new AiChatMessage();
        outcomeMsg.id = newMsgId("e");
        outcomeMsg.ts = clockMs.getAsLong();
        outcomeMsg.role = "assistant";
        outcomeMsg.text = (Boolean.TRUE.equals(res.get("ok")) ? "[已执行] " : "[执行未完成] ")
            + String.valueOf(res.get("resultMessage"));
        outcomeMsg.providerUsed = "tool-executor";
        outcomeMsg.modelUsed = pending.actionType;
        outcomeMsg.usedFallback = false;
        outcomeMsg.toolTrace.add("confirm:" + pending.actionType);
        appendHistory(normalizeUserKey(cleanUser), outcomeMsg, maxTurns);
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
    // 4. Per-User Bounded History & Ops Refresh
    // =========================================================================

    public Map<String, Object> listHistory(String username) {
        String userKey = normalizeUserKey(username);
        List<AiChatMessage> list = histories.get(userKey);
        List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
        if (list != null) {
            synchronized (list) {
                for (int i = 0; i < list.size(); i++) {
                    rows.add(list.get(i).toMap());
                }
            }
        }
        int maxTurns;
        synchronized (this) {
            maxTurns = config.maxHistoryTurns;
        }
        List<Map<String, Object>> pendingRows = new ArrayList<Map<String, Object>>();
        long now = clockMs.getAsLong();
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
        List<AiChatMessage> removed = histories.remove(userKey);
        int cleared = removed != null ? removed.size() : 0;
        recordCacheCounts();
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("cleared", Integer.valueOf(cleared));
        return out;
    }

    public Map<String, Object> buildRefreshSummary() {
        long now = clockMs.getAsLong();
        pruneExpiredConfirmations(now);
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
        out.put("activeHistoryUsers", Integer.valueOf(histories.size()));
        return out;
    }

    public synchronized void flush() {
        saveConfigLocked();
    }

    // =========================================================================
    // 5. Internal Helpers
    // =========================================================================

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

    private void appendHistory(String userKey, AiChatMessage msg, int maxTurns) {
        int maxMessages = Math.max(2, maxTurns * 2);
        List<AiChatMessage> list = histories.computeIfAbsent(userKey,
            k -> new ArrayList<AiChatMessage>());
        synchronized (list) {
            list.add(msg);
            while (list.size() > maxMessages) {
                list.remove(0);
            }
        }
    }

    private List<LlmProviderClient.LlmMessage> snapshotLlmHistory(String userKey, int maxTurns) {
        List<AiChatMessage> list = histories.get(userKey);
        if (list == null) return Collections.emptyList();
        int maxPrior = Math.max(2, Math.min(20, maxTurns * 2));
        List<LlmProviderClient.LlmMessage> out = new ArrayList<LlmProviderClient.LlmMessage>();
        synchronized (list) {
            int start = Math.max(0, list.size() - maxPrior);
            for (int i = start; i < list.size(); i++) {
                AiChatMessage m = list.get(i);
                if (m == null || !notBlank(m.text)) continue;
                String role = "user".equalsIgnoreCase(m.role) ? "user" : "assistant";
                out.add(new LlmProviderClient.LlmMessage(role, truncate(m.text, 1500)));
            }
        }
        return out;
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
        if (configFile != null && configFile.isFile()) {
            try (Reader r = new InputStreamReader(new FileInputStream(configFile), StandardCharsets.UTF_8)) {
                loaded = GSON.fromJson(r, AiConfig.class);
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
        List<AiProfile> cleanProfiles = new ArrayList<AiProfile>();
        if (loaded.profiles != null) {
            for (int i = 0; i < loaded.profiles.size() && cleanProfiles.size() < AiConfig.MAX_PROFILES; i++) {
                AiProfile p = loaded.profiles.get(i);
                if (p == null || !notBlank(p.id) || !notBlank(p.model)) continue;
                try {
                    p.protocol = LlmProviderClient.validateProtocol(p.protocol);
                    p.baseUrl = notBlank(p.baseUrl)
                        ? LlmProviderClient.validateBaseUrl(p.baseUrl)
                        : LlmProviderClient.defaultBaseUrlForProtocol(p.protocol);
                    p.timeoutSec = Math.max(5, Math.min(120, p.timeoutSec > 0 ? p.timeoutSec : 35));
                    p.priority = Math.max(1, Math.min(100, p.priority > 0 ? p.priority : (i + 1)));
                    cleanProfiles.add(p);
                } catch (IllegalArgumentException ignored) {
                    // skip corrupted profile entries
                }
            }
        }
        loaded.profiles = cleanProfiles;
        this.config = loaded;
    }

    private void saveConfigLocked() {
        if (configFile == null) return;
        File parent = configFile.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        AiConfig toWrite = config.copy();
        File tmp = new File(parent, configFile.getName() + ".tmp");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            GSON.toJson(toWrite, w);
        } catch (Exception e) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.ai] Failed to write config.json.tmp: {}", e.getMessage());
            }
            return;
        }
        if (configFile.exists() && !configFile.delete()) {
            writeDirect(toWrite);
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(configFile)) {
            writeDirect(toWrite);
            tmp.delete();
        }
    }

    private void writeDirect(AiConfig toWrite) {
        try (Writer w = new OutputStreamWriter(new FileOutputStream(configFile), StandardCharsets.UTF_8)) {
            GSON.toJson(toWrite, w);
        } catch (Exception e) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.ai] Failed to write config.json: {}", e.getMessage());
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
        }
    }

    public static boolean isGuestUsername(String username) {
        if (!notBlank(username)) return false;
        String lower = username.trim().toLowerCase(Locale.ROOT);
        return "guest".equals(lower) || lower.startsWith("guest@") || lower.startsWith("guest:");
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
        if (notBlank(mode) && "local".equalsIgnoreCase(mode.trim())) {
            return "local";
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
