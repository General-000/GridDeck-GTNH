package com.general000.griddeck.ext.social.service;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.util.AtomicJsonStore;
import com.general000.griddeck.ext.social.bridge.SocialChatBridge;
import com.general000.griddeck.ext.social.model.ChatMessage;
import com.general000.griddeck.ext.social.model.OnlinePlayerInfo;
import com.general000.griddeck.ext.social.model.ScreenshotMeta;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Pure-Java backend service for {@code ext.social}:
 * <ul>
 *   <li>Bounded 200-message ring buffer persisted to {@code ctx.dataDir()/chat-history.json}.</li>
 *   <li>Authenticated screenshot store under {@code ctx.dataDir()/screenshots/} + {@code screenshots-index.json}
 *       (max 30 files, max 1.5 MiB per file, strict MIME + magic-byte validation, FIFO eviction).</li>
 *   <li>Per-user sliding-window send rate limiting (10 msgs / 10 s), 300-char max length, and strict
 *       sanitization of control characters and {@code \u00A7} formatting-code injection.</li>
 *   <li>Real-time event publishing on {@code ext.social:chat:live} ({@code chat.message}, {@code players.update}).</li>
 *   <li>Cross-extension contracts {@code social.broadcast.v1} and {@code social.ops.refresh.v1}.</li>
 * </ul>
 */
public final class SocialService {

    public static final int MAX_HISTORY = 200;
    public static final int MAX_SCREENSHOTS = 30;
    public static final int MAX_SCREENSHOT_BYTES = 1_572_864; // 1.5 MiB
    public static final int MAX_MESSAGE_LENGTH = 300;
    public static final int RATE_LIMIT_MAX_MESSAGES = 10;
    public static final long RATE_LIMIT_WINDOW_MS = 10_000L;
    public static final int UPLOAD_RATE_LIMIT_MAX = 5;
    public static final long UPLOAD_RATE_LIMIT_WINDOW_MS = 60_000L;

    public static final String TOPIC_CHAT_LIVE = "chat:live";
    public static final String EVENT_CHAT_MESSAGE = "chat.message";
    public static final String EVENT_PLAYERS_UPDATE = "players.update";

    public static final String HISTORY_FILE_NAME = "chat-history.json";
    public static final String SCREENSHOTS_DIR_NAME = "screenshots";
    public static final String SCREENSHOTS_INDEX_FILE = "screenshots-index.json";
    private static final String HISTORY_FLUSH_TASK_ID = "social_history_flush";
    private static final long HISTORY_FLUSH_PERIOD_MS = 5_000L;

    private static final int MAX_BASE64_CHARS = 2_100_000;
    private static final int MAX_EVICTED_MEMORY = 512;
    private static final int MAX_RATE_BUCKETS = 512;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static final class HistoryFilePayload {
        int schemaVersion = 1;
        List<ChatMessage> messages = new ArrayList<ChatMessage>();
    }

    private static final class ScreenshotIndexPayload {
        int schemaVersion = 1;
        List<ScreenshotMeta> screenshots = new ArrayList<ScreenshotMeta>();
        List<String> evictedIds = new ArrayList<String>();
    }

    private static final class PlayersSnapshot {
        final List<OnlinePlayerInfo> players;
        final int maxPlayers;

        PlayersSnapshot(List<OnlinePlayerInfo> players, int maxPlayers) {
            this.players = players;
            this.maxPlayers = Math.max(1, maxPlayers);
        }
    }

    private final GridDeckContext ctx;
    private final SocialChatBridge bridge;
    private final LongSupplier clockMs;
    private final File historyFile;
    private final File screenshotsDir;
    private final File screenshotsIndexFile;

    private final Object stateLock = new Object();
    private final Deque<ChatMessage> messages = new ArrayDeque<ChatMessage>();
    private final Map<String, ScreenshotMeta> screenshots = new LinkedHashMap<String, ScreenshotMeta>();
    private final Set<String> evictedScreenshotIds = new LinkedHashSet<String>();
    private final Map<String, Deque<Long>> rateWindows = new HashMap<String, Deque<Long>>();
    private final Map<String, Deque<Long>> uploadRateWindows = new HashMap<String, Deque<Long>>();
    private final AtomicBoolean historyDirty = new AtomicBoolean(false);

    private volatile PlayersSnapshot cachedPlayers = new PlayersSnapshot(Collections.<OnlinePlayerInfo>emptyList(), 20);

    public SocialService(GridDeckContext ctx, SocialChatBridge bridge) {
        this(ctx, bridge, System::currentTimeMillis);
    }

    public SocialService(GridDeckContext ctx, SocialChatBridge bridge, LongSupplier clockMs) {
        this.ctx = ctx;
        this.bridge = bridge;
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;

        File dir = ctx != null ? ctx.dataDir() : null;
        this.historyFile = dir != null ? new File(dir, HISTORY_FILE_NAME) : null;
        this.screenshotsDir = dir != null ? new File(dir, SCREENSHOTS_DIR_NAME) : null;
        this.screenshotsIndexFile = dir != null ? new File(dir, SCREENSHOTS_INDEX_FILE) : null;

        synchronized (stateLock) {
            loadScreenshotsIndexLocked();
            loadHistoryLocked();
            reconcileAttachmentsLocked();
            recordCacheCountsLocked();
        }
    }

    /** Attaches the chat bridge listener to start capturing live in-game chat and player join/leave events. */
    public void start() {
        if (ctx != null) {
            ctx.scheduleAsync(HISTORY_FLUSH_TASK_ID, new Runnable() {
                @Override
                public void run() {
                    flushDirtyHistory();
                }
            }, HISTORY_FLUSH_PERIOD_MS);
        }
        if (bridge == null) {
            return;
        }
        bridge.start(new SocialChatBridge.ChatListener() {
            @Override
            public void onGameChat(String sender, String text, boolean op) {
                handleIncomingGameChat(sender, text, op);
            }

            @Override
            public void onPlayerJoin(String playerName) {
                handlePlayerJoin(playerName);
            }

            @Override
            public void onPlayerLeave(String playerName) {
                handlePlayerLeave(playerName);
            }
        });
    }

    /** Asynchronously flushes chat history if dirty (never called synchronously on game main thread). */
    public void flushDirtyHistory() {
        if (!historyDirty.compareAndSet(true, false)) {
            return;
        }
        synchronized (stateLock) {
            saveHistoryLocked();
        }
    }

    /** Returns true when in-game chat/join/leave history changes are awaiting async disk flush. */
    public boolean isHistoryDirty() {
        return historyDirty.get();
    }

    /** Flushes chat history and screenshot index to disk. */
    public void flush() {
        synchronized (stateLock) {
            historyDirty.set(false);
            saveHistoryLocked();
            saveScreenshotsIndexLocked();
        }
    }

    /** Stops the chat bridge and flushes persisted state to disk. */
    public void shutdown() {
        if (ctx != null) {
            ctx.cancelTask(HISTORY_FLUSH_TASK_ID);
        }
        if (bridge != null) {
            bridge.stop();
        }
        flush();
    }

    // ---- RPC Operations ----

    /**
     * Returns bounded chronological chat history together with the current online player directory.
     */
    public Map<String, Object> getHistory(int limit, String viewerName, boolean viewerIsOp) {
        int clamped = limit <= 0 ? MAX_HISTORY : Math.min(MAX_HISTORY, limit);
        List<Map<String, Object>> msgList;
        synchronized (stateLock) {
            int total = messages.size();
            int skip = Math.max(0, total - clamped);
            msgList = new ArrayList<Map<String, Object>>(total - skip);
            int idx = 0;
            for (ChatMessage m : messages) {
                if (idx >= skip) {
                    msgList.add(m.toMap());
                }
                idx++;
            }
        }

        PlayersSnapshot snap = fetchPlayersSnapshot();
        Map<String, Object> playersMap = formatPlayersSnapshot(snap, viewerName, viewerIsOp, false);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("messages", msgList);
        out.put("onlineCount", playersMap.get("onlineCount"));
        out.put("maxPlayers", playersMap.get("maxPlayers"));
        out.put("players", playersMap.get("players"));
        return out;
    }

    /**
     * Validates, rate-limits, persists, and broadcasts a Web UI chat message to both web subscribers and in-game chat.
     */
    public Map<String, Object> sendWebMessage(String sender, boolean op, String rawText, String attachmentId) {
        String cleanSender = sanitizeSender(sender);
        if (cleanSender.isEmpty()) {
            throw new SecurityException("未认证的用户无法发送聊天消息");
        }
        if (isGuestUser(cleanSender, op)) {
            throw new SecurityException("访客只读会话不允许发送聊天消息");
        }

        String cleanText = sanitizeInput(rawText);
        if (cleanText.length() > MAX_MESSAGE_LENGTH) {
            throw new IllegalArgumentException("消息长度不能超过 " + MAX_MESSAGE_LENGTH + " 字符");
        }

        String cleanAttachmentId = attachmentId != null ? attachmentId.trim() : "";
        if (cleanText.isEmpty() && cleanAttachmentId.isEmpty()) {
            throw new IllegalArgumentException("消息内容不能为空");
        }

        ChatMessage msg;
        String attachmentName = "";

        synchronized (stateLock) {
            checkAndRecordRateLimitLocked(cleanSender);

            if (!cleanAttachmentId.isEmpty()) {
                if (!isSafeId(cleanAttachmentId)) {
                    throw new IllegalArgumentException("无效的附件 ID: " + cleanAttachmentId);
                }
                ScreenshotMeta meta = screenshots.get(cleanAttachmentId);
                if (meta == null) {
                    throw new IllegalArgumentException("附件不存在或已过期: " + cleanAttachmentId);
                }
                attachmentName = meta.filename;
                if (cleanText.isEmpty()) {
                    cleanText = "[截图] " + attachmentName;
                }
            }

            msg = new ChatMessage(
                newMessageId(),
                clockMs.getAsLong(),
                "web",
                cleanSender,
                op ? "OP" : "OWNER",
                cleanText,
                cleanAttachmentId,
                attachmentName,
                false);
            appendMessageLocked(msg);
            saveHistoryLocked();
            recordCacheCountsLocked();
        }

        String gameLine = formatWebGameLine(cleanSender, msg.text);
        dispatchToGameMainThread(gameLine);
        publishChatMessage(msg);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("message", msg.toMap());
        return out;
    }

    /**
     * Lists online Minecraft players, exposing coordinates strictly to OPs or the player themselves.
     */
    public Map<String, Object> listPlayers(String viewerName, boolean viewerIsOp) {
        PlayersSnapshot snap = fetchPlayersSnapshot();
        return formatPlayersSnapshot(snap, viewerName, viewerIsOp, false);
    }

    /**
     * Builds the player-directory payload using the latest cached/live snapshot.
     * Broadcasts MUST pass {@code includeAllCoords = false}.
     */
    public Map<String, Object> buildPlayersPayload(boolean includeAllCoords) {
        PlayersSnapshot snap = cachedPlayers;
        if (bridge != null && !bridge.isLiveMinecraft()) {
            snap = new PlayersSnapshot(bridge.listOnlinePlayers(), bridge.getMaxPlayers());
            cachedPlayers = snap;
        }
        return formatPlayersSnapshot(snap, null, includeAllCoords, includeAllCoords);
    }

    /**
     * Refreshes online player state and pushes a {@code players.update} event on {@code chat:live}.
     */
    public void publishPlayersUpdate() {
        PlayersSnapshot snap = fetchPlayersSnapshot();
        publishPlayersPayload(formatPlayersSnapshot(snap, null, false, false));
    }

    /**
     * Validates MIME type, Base64 encoding, 1.5 MiB size limit, and binary magic bytes; persists screenshot,
     * applies 30-file FIFO eviction (marking old chat attachments expired), appends a screenshot chat message,
     * and notifies both in-game chat and web subscribers.
     */
    public Map<String, Object> uploadScreenshot(String sender, boolean op, String filename, String mimeType,
        String dataBase64, String caption) {
        String cleanSender = sanitizeSender(sender);
        if (cleanSender.isEmpty()) {
            throw new SecurityException("未认证的用户无法上传截图");
        }
        if (isGuestUser(cleanSender, op)) {
            throw new SecurityException("访客只读会话不允许上传截图");
        }

        // Enforce BOTH chat rate limit and stricter upload rate limit (5 uploads / 60s) before decoding payload
        synchronized (stateLock) {
            checkAndRecordUploadAndChatRateLimitsLocked(cleanSender);
        }

        if (dataBase64 == null || dataBase64.trim().isEmpty()) {
            throw new IllegalArgumentException("截图数据不能为空");
        }

        String trimmedData = dataBase64.trim();
        String dataUrlMime = null;
        String base64Payload = trimmedData;

        if (trimmedData.regionMatches(true, 0, "data:", 0, 5)) {
            int marker = trimmedData.indexOf(";base64,");
            if (marker < 6) {
                throw new IllegalArgumentException("不支持的 DataURL 格式（仅支持 base64 图片）");
            }
            dataUrlMime = trimmedData.substring(5, marker).trim().toLowerCase(Locale.ROOT);
            base64Payload = trimmedData.substring(marker + 8);
        }

        String normMime = normalizeMimeType(mimeType != null && !mimeType.trim().isEmpty() ? mimeType : dataUrlMime);
        if (normMime == null) {
            throw new IllegalArgumentException("不支持的图片类型（仅支持 image/png、image/jpeg、image/webp）");
        }
        if (dataUrlMime != null && !dataUrlMime.equals(normMime)) {
            throw new IllegalArgumentException("DataURL MIME 类型与声明的 mimeType 不一致");
        }

        String compactBase64 = stripBase64Whitespace(base64Payload);
        if (compactBase64.isEmpty()) {
            throw new IllegalArgumentException("截图 Base64 数据不能为空");
        }
        if (compactBase64.length() > MAX_BASE64_CHARS) {
            throw new IllegalArgumentException("截图大小超过 1.5 MiB 上限");
        }

        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(compactBase64);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("截图 Base64 数据解码失败");
        }

        if (decoded == null || decoded.length == 0) {
            throw new IllegalArgumentException("截图数据不能为空");
        }
        if (decoded.length > MAX_SCREENSHOT_BYTES) {
            throw new IllegalArgumentException(
                "截图大小超过 1.5 MiB 上限 (" + decoded.length + " > " + MAX_SCREENSHOT_BYTES + ")");
        }
        if (!matchesMagicBytes(normMime, decoded)) {
            throw new IllegalArgumentException("图片文件魔数校验失败，内容与 " + normMime + " 不匹配");
        }

        String ext = extensionForMime(normMime);
        String cleanFilename = sanitizeFilename(filename, ext);
        String cleanCaption = truncate(sanitizeInput(caption), MAX_MESSAGE_LENGTH);
        String id = newScreenshotId();
        long now = clockMs.getAsLong();

        writeScreenshotBytes(id, ext, decoded);

        ScreenshotMeta meta = new ScreenshotMeta(id, cleanFilename, normMime, cleanSender, now, decoded.length, ext);
        String msgText = !cleanCaption.isEmpty() ? cleanCaption : ("[截图] " + cleanFilename);
        ChatMessage msg = new ChatMessage(
            newMessageId(),
            now,
            "screenshot",
            cleanSender,
            op ? "OP" : "OWNER",
            msgText,
            id,
            cleanFilename,
            false);

        synchronized (stateLock) {
            screenshots.put(id, meta);
            evictScreenshotsIfNeededLocked();
            appendMessageLocked(msg);
            saveScreenshotsIndexLocked();
            saveHistoryLocked();
            recordCacheCountsLocked();
        }

        String gameLine = !cleanCaption.isEmpty()
            ? formatWebGameLine(cleanSender, "[截图] " + cleanFilename + " - " + cleanCaption)
            : formatWebGameLine(cleanSender, "[截图] " + cleanFilename);
        dispatchToGameMainThread(gameLine);
        publishChatMessage(msg);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("attachmentId", id);
        out.put("message", msg.toMap());
        return out;
    }

    /**
     * Fetches an authenticated screenshot by ID, reporting expiration accurately when evicted by FIFO.
     */
    public Map<String, Object> getScreenshot(String attachmentId) {
        if (attachmentId == null || attachmentId.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 attachmentId");
        }
        String id = attachmentId.trim();
        if (!isSafeId(id)) {
            throw new IllegalArgumentException("无效的 attachmentId");
        }

        ScreenshotMeta meta;
        synchronized (stateLock) {
            ScreenshotMeta stored = screenshots.get(id);
            meta = stored != null ? stored.copy() : null;
        }

        if (meta != null) {
            byte[] bytes = readScreenshotBytes(meta.id, meta.ext);
            if (bytes != null) {
                String b64 = Base64.getEncoder().encodeToString(bytes);
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("found", Boolean.TRUE);
                out.put("expired", Boolean.FALSE);
                out.put("attachmentId", meta.id);
                out.put("filename", meta.filename);
                out.put("mimeType", meta.mimeType);
                out.put("dataBase64", b64);
                out.put("sizeBytes", Long.valueOf(bytes.length));
                out.put("sender", meta.sender);
                out.put("uploadedAt", Long.valueOf(meta.uploadedAt));
                return out;
            }
            // File disappeared from disk; expire it consistently
            synchronized (stateLock) {
                screenshots.remove(id);
                recordEvictedIdLocked(id);
                markAttachmentExpiredInHistoryLocked(id);
                saveScreenshotsIndexLocked();
                saveHistoryLocked();
                recordCacheCountsLocked();
            }
        }

        boolean expired = false;
        String fallbackName = "";
        String fallbackSender = "";
        synchronized (stateLock) {
            if (evictedScreenshotIds.contains(id)) {
                expired = true;
            }
            for (ChatMessage m : messages) {
                if (id.equals(m.attachmentId)) {
                    expired = true;
                    if (fallbackName.isEmpty() && m.attachmentName != null) {
                        fallbackName = m.attachmentName;
                    }
                    if (fallbackSender.isEmpty() && m.sender != null) {
                        fallbackSender = m.sender;
                    }
                }
            }
        }

        Map<String, Object> missing = new LinkedHashMap<String, Object>();
        missing.put("found", Boolean.FALSE);
        missing.put("expired", Boolean.valueOf(expired));
        missing.put("attachmentId", id);
        missing.put("filename", fallbackName);
        missing.put("mimeType", "");
        missing.put("dataBase64", "");
        missing.put("sender", fallbackSender);
        missing.put("uploadedAt", Long.valueOf(0L));
        return missing;
    }

    // ---- Cross-Extension Contracts ----

    /**
     * Handles {@code social.broadcast.v1}: accepts {@code { text, source?, sender?, toGame?, toWeb? }},
     * appends a system/alert message, broadcasts to web and optionally game, and returns
     * {@code { delivered: true, messageId }}.
     */
    public ContractResult handleBroadcastContract(Object payload) {
        String rawText = null;
        String rawSource = null;
        String rawSender = null;
        boolean toGame = true;
        boolean toWeb = true;

        if (payload instanceof Map) {
            Map<?, ?> mp = (Map<?, ?>) payload;
            rawText = mapStr(mp, "text");
            if (rawText == null) {
                rawText = mapStr(mp, "message");
            }
            rawSource = mapStr(mp, "source");
            rawSender = mapStr(mp, "sender");
            Boolean optGame = mapOptBool(mp, "toGame");
            if (optGame != null) {
                toGame = optGame.booleanValue();
            }
            Boolean optWeb = mapOptBool(mp, "toWeb");
            if (optWeb != null) {
                toWeb = optWeb.booleanValue();
            }
        } else if (payload instanceof JsonObject) {
            JsonObject jo = (JsonObject) payload;
            rawText = jsonStr(jo, "text");
            if (rawText == null) {
                rawText = jsonStr(jo, "message");
            }
            rawSource = jsonStr(jo, "source");
            rawSender = jsonStr(jo, "sender");
            Boolean optGame = jsonOptBool(jo, "toGame");
            if (optGame != null) {
                toGame = optGame.booleanValue();
            }
            Boolean optWeb = jsonOptBool(jo, "toWeb");
            if (optWeb != null) {
                toWeb = optWeb.booleanValue();
            }
        } else {
            return ContractResult.error("invalid_payload", "Expected Map payload for social.broadcast.v1");
        }

        String cleanText = truncate(sanitizeInput(rawText), MAX_MESSAGE_LENGTH);
        if (cleanText.isEmpty()) {
            return ContractResult.error("invalid_payload", "Broadcast text cannot be empty");
        }

        String cleanSender = sanitizeSender(rawSender);
        if (cleanSender.isEmpty()) {
            cleanSender = "System";
        }
        String normSource = normalizeSource(rawSource);

        ChatMessage msg = new ChatMessage(
            newMessageId(),
            clockMs.getAsLong(),
            normSource,
            cleanSender,
            "SYSTEM",
            cleanText,
            "",
            "",
            false);

        synchronized (stateLock) {
            appendMessageLocked(msg);
            saveHistoryLocked();
            recordCacheCountsLocked();
        }

        if (toWeb) {
            publishChatMessage(msg);
        }
        if (toGame) {
            dispatchToGameMainThread(formatSystemGameLine(cleanSender, cleanText));
        }

        Map<String, Object> res = new LinkedHashMap<String, Object>();
        res.put("delivered", Boolean.TRUE);
        res.put("messageId", msg.id);
        return ContractResult.ok(res);
    }

    /**
     * Handles {@code social.ops.refresh.v1}: refreshes player directory and returns summary counts.
     */
    public Map<String, Object> handleOpsRefresh() {
        PlayersSnapshot snap = fetchPlayersSnapshot();
        int msgCount;
        int shotCount;
        synchronized (stateLock) {
            msgCount = messages.size();
            shotCount = screenshots.size();
            recordCacheCountsLocked();
        }
        Map<String, Object> res = new LinkedHashMap<String, Object>();
        res.put("onlineCount", Integer.valueOf(snap.players.size()));
        res.put("messageCount", Integer.valueOf(msgCount));
        res.put("screenshotCount", Integer.valueOf(shotCount));
        return res;
    }

    // ---- Diagnostic / Test Helpers ----

    public int getMessageCount() {
        synchronized (stateLock) {
            return messages.size();
        }
    }

    public int getScreenshotCount() {
        synchronized (stateLock) {
            return screenshots.size();
        }
    }

    // ---- Bridge Event Handlers ----

    private void handleIncomingGameChat(String sender, String text, boolean op) {
        String cleanText = truncate(sanitizeInput(text), MAX_MESSAGE_LENGTH);
        if (cleanText.isEmpty()) {
            return;
        }
        String cleanSender = sanitizeSender(sender);
        if (cleanSender.isEmpty()) {
            cleanSender = "Player";
        }
        ChatMessage msg = new ChatMessage(
            newMessageId(),
            clockMs.getAsLong(),
            "game",
            cleanSender,
            op ? "OP" : "PLAYER",
            cleanText,
            "",
            "",
            false);

        synchronized (stateLock) {
            appendMessageLocked(msg);
            historyDirty.set(true);
            recordCacheCountsLocked();
        }
        publishChatMessage(msg);
    }

    private void handlePlayerJoin(String playerName) {
        String cleanName = sanitizeSender(playerName);
        if (cleanName.isEmpty()) {
            return;
        }
        ChatMessage msg = new ChatMessage(
            newMessageId(),
            clockMs.getAsLong(),
            "system",
            "System",
            "SYSTEM",
            cleanName + " 加入了游戏",
            "",
            "",
            false);

        synchronized (stateLock) {
            appendMessageLocked(msg);
            historyDirty.set(true);
            recordCacheCountsLocked();
        }

        PlayersSnapshot snap = captureBridgePlayersDirectly(null);
        publishChatMessage(msg);
        publishPlayersPayload(formatPlayersSnapshot(snap, null, false, false));
    }

    private void handlePlayerLeave(String playerName) {
        String cleanName = sanitizeSender(playerName);
        if (cleanName.isEmpty()) {
            return;
        }
        ChatMessage msg = new ChatMessage(
            newMessageId(),
            clockMs.getAsLong(),
            "system",
            "System",
            "SYSTEM",
            cleanName + " 离开了游戏",
            "",
            "",
            false);

        synchronized (stateLock) {
            appendMessageLocked(msg);
            historyDirty.set(true);
            recordCacheCountsLocked();
        }

        // MC 1.7.10 fires PlayerLoggedOutEvent just before removing the player from playerEntityList
        PlayersSnapshot snap = captureBridgePlayersDirectly(cleanName);
        publishChatMessage(msg);
        publishPlayersPayload(formatPlayersSnapshot(snap, null, false, false));
    }

    // ---- Player Enumeration & Publishing ----

    private PlayersSnapshot captureBridgePlayersDirectly(String excludeName) {
        if (bridge == null) {
            return cachedPlayers;
        }
        List<OnlinePlayerInfo> list = bridge.listOnlinePlayers();
        List<OnlinePlayerInfo> filtered = new ArrayList<OnlinePlayerInfo>(list != null ? list.size() : 0);
        if (list != null) {
            for (int i = 0; i < list.size(); i++) {
                OnlinePlayerInfo p = list.get(i);
                if (p == null) {
                    continue;
                }
                if (excludeName != null && p.name != null && p.name.equalsIgnoreCase(excludeName)) {
                    continue;
                }
                filtered.add(p.copy());
            }
        }
        PlayersSnapshot snap = new PlayersSnapshot(filtered, bridge.getMaxPlayers());
        cachedPlayers = snap;
        return snap;
    }

    private PlayersSnapshot fetchPlayersSnapshot() {
        if (bridge == null) {
            return cachedPlayers;
        }
        if (!bridge.isLiveMinecraft() || ctx == null) {
            return captureBridgePlayersDirectly(null);
        }
        try {
            CompletableFuture<PlayersSnapshot> fut = ctx.runOnMainThread(
                new Callable<PlayersSnapshot>() {
                    @Override
                    public PlayersSnapshot call() {
                        return new PlayersSnapshot(bridge.listOnlinePlayers(), bridge.getMaxPlayers());
                    }
                });
            PlayersSnapshot fresh = fut != null ? fut.get(2, TimeUnit.SECONDS) : null;
            if (fresh != null) {
                cachedPlayers = fresh;
                return fresh;
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (ctx.logger() != null) {
                ctx.logger().debug("[ext.social] Using cached player list after main-thread query fallback: {}",
                    t.getMessage());
            }
        }
        return cachedPlayers;
    }

    private static Map<String, Object> formatPlayersSnapshot(PlayersSnapshot snap, String viewerName,
        boolean viewerIsOp, boolean forceAllCoords) {
        List<OnlinePlayerInfo> list = snap != null && snap.players != null
            ? snap.players
            : Collections.<OnlinePlayerInfo>emptyList();
        int maxPlayers = snap != null ? snap.maxPlayers : 20;

        List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>(list.size());
        for (int i = 0; i < list.size(); i++) {
            OnlinePlayerInfo p = list.get(i);
            if (p == null) {
                continue;
            }
            boolean isSelf = viewerName != null && !viewerName.trim().isEmpty()
                && p.name != null && p.name.equalsIgnoreCase(viewerName.trim());
            boolean includeCoords = forceAllCoords || viewerIsOp || isSelf;
            rows.add(p.toMap(includeCoords));
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("onlineCount", Integer.valueOf(rows.size()));
        out.put("maxPlayers", Integer.valueOf(maxPlayers));
        out.put("players", rows);
        return out;
    }

    private void dispatchToGameMainThread(final String formattedLine) {
        if (bridge == null || formattedLine == null || formattedLine.isEmpty()) {
            return;
        }
        if (ctx == null) {
            bridge.broadcastToGame(formattedLine);
            return;
        }
        CompletableFuture<Void> fut = ctx.runOnMainThread(new Callable<Void>() {
            @Override
            public Void call() {
                bridge.broadcastToGame(formattedLine);
                return null;
            }
        });
        if (fut != null) {
            fut.exceptionally(ex -> {
                if (ctx.logger() != null) {
                    ctx.logger().debug("[ext.social] Failed to dispatch game chat broadcast: {}", ex.getMessage());
                }
                return null;
            });
        }
    }

    private void publishChatMessage(ChatMessage msg) {
        if (ctx != null && msg != null) {
            ctx.publishText(TOPIC_CHAT_LIVE, EVENT_CHAT_MESSAGE, msg.toMap());
        }
    }

    private void publishPlayersPayload(Map<String, Object> payload) {
        if (ctx != null && payload != null) {
            ctx.publishText(TOPIC_CHAT_LIVE, EVENT_PLAYERS_UPDATE, payload);
        }
    }

    // ---- Internal Ring Buffer, Rate Limit, and Eviction ----

    private void appendMessageLocked(ChatMessage msg) {
        messages.addLast(msg);
        while (messages.size() > MAX_HISTORY) {
            messages.removeFirst();
        }
    }

    private void checkAndRecordRateLimitLocked(String sender) {
        long now = clockMs.getAsLong();
        long cutoff = now - RATE_LIMIT_WINDOW_MS;
        String key = sender.toLowerCase(Locale.ROOT);

        if (rateWindows.size() > MAX_RATE_BUCKETS) {
            pruneWindowsLocked(rateWindows, cutoff);
        }

        Deque<Long> bucket = rateWindows.get(key);
        if (bucket == null) {
            bucket = new ArrayDeque<Long>();
            rateWindows.put(key, bucket);
        }
        while (!bucket.isEmpty() && bucket.peekFirst().longValue() <= cutoff) {
            bucket.removeFirst();
        }
        if (bucket.size() >= RATE_LIMIT_MAX_MESSAGES) {
            throw new IllegalArgumentException("发送过于频繁（每 10 秒最多 10 条），请稍后再试");
        }
        bucket.addLast(Long.valueOf(now));
    }

    private void checkAndRecordUploadAndChatRateLimitsLocked(String sender) {
        long now = clockMs.getAsLong();
        long uploadCutoff = now - UPLOAD_RATE_LIMIT_WINDOW_MS;
        long chatCutoff = now - RATE_LIMIT_WINDOW_MS;
        String key = sender.toLowerCase(Locale.ROOT);

        if (uploadRateWindows.size() > MAX_RATE_BUCKETS) {
            pruneWindowsLocked(uploadRateWindows, uploadCutoff);
        }
        if (rateWindows.size() > MAX_RATE_BUCKETS) {
            pruneWindowsLocked(rateWindows, chatCutoff);
        }

        Deque<Long> upBucket = uploadRateWindows.get(key);
        if (upBucket == null) {
            upBucket = new ArrayDeque<Long>();
            uploadRateWindows.put(key, upBucket);
        }
        while (!upBucket.isEmpty() && upBucket.peekFirst().longValue() <= uploadCutoff) {
            upBucket.removeFirst();
        }
        if (upBucket.size() >= UPLOAD_RATE_LIMIT_MAX) {
            throw new IllegalArgumentException("截图上传过于频繁（每 60 秒最多 5 张），请稍后再试");
        }

        Deque<Long> chatBucket = rateWindows.get(key);
        if (chatBucket == null) {
            chatBucket = new ArrayDeque<Long>();
            rateWindows.put(key, chatBucket);
        }
        while (!chatBucket.isEmpty() && chatBucket.peekFirst().longValue() <= chatCutoff) {
            chatBucket.removeFirst();
        }
        if (chatBucket.size() >= RATE_LIMIT_MAX_MESSAGES) {
            throw new IllegalArgumentException("发送过于频繁（每 10 秒最多 10 条），请稍后再试");
        }

        Long stamp = Long.valueOf(now);
        upBucket.addLast(stamp);
        chatBucket.addLast(stamp);
    }

    private static void pruneWindowsLocked(Map<String, Deque<Long>> windows, long cutoff) {
        Iterator<Map.Entry<String, Deque<Long>>> it = windows.entrySet().iterator();
        while (it.hasNext()) {
            Deque<Long> dq = it.next().getValue();
            while (!dq.isEmpty() && dq.peekFirst().longValue() <= cutoff) {
                dq.removeFirst();
            }
            if (dq.isEmpty()) {
                it.remove();
            }
        }
    }

    private void evictScreenshotsIfNeededLocked() {
        while (screenshots.size() > MAX_SCREENSHOTS) {
            Iterator<Map.Entry<String, ScreenshotMeta>> it = screenshots.entrySet().iterator();
            if (!it.hasNext()) {
                break;
            }
            ScreenshotMeta oldest = it.next().getValue();
            it.remove();
            if (oldest != null && oldest.id != null && !oldest.id.isEmpty()) {
                deleteScreenshotFile(oldest.id, oldest.ext);
                recordEvictedIdLocked(oldest.id);
                markAttachmentExpiredInHistoryLocked(oldest.id);
            }
        }
    }

    private void recordEvictedIdLocked(String id) {
        if (id == null || id.isEmpty()) {
            return;
        }
        evictedScreenshotIds.add(id);
        while (evictedScreenshotIds.size() > MAX_EVICTED_MEMORY) {
            Iterator<String> it = evictedScreenshotIds.iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            } else {
                break;
            }
        }
    }

    private void markAttachmentExpiredInHistoryLocked(String attachmentId) {
        if (attachmentId == null || attachmentId.isEmpty()) {
            return;
        }
        for (ChatMessage m : messages) {
            if (attachmentId.equals(m.attachmentId)) {
                m.attachmentExpired = true;
            }
        }
    }

    private void reconcileAttachmentsLocked() {
        boolean changed = false;
        Iterator<Map.Entry<String, ScreenshotMeta>> it = screenshots.entrySet().iterator();
        while (it.hasNext()) {
            ScreenshotMeta meta = it.next().getValue();
            if (meta == null || !screenshotFileExists(meta.id, meta.ext)) {
                if (meta != null && meta.id != null && !meta.id.isEmpty()) {
                    recordEvictedIdLocked(meta.id);
                }
                it.remove();
                changed = true;
            }
        }
        for (ChatMessage m : messages) {
            if (m.attachmentId != null && !m.attachmentId.isEmpty() && !screenshots.containsKey(m.attachmentId)) {
                if (!m.attachmentExpired) {
                    m.attachmentExpired = true;
                    changed = true;
                }
                recordEvictedIdLocked(m.attachmentId);
            }
        }
        if (changed) {
            saveScreenshotsIndexLocked();
            saveHistoryLocked();
        }
    }

    private void recordCacheCountsLocked() {
        if (ctx != null) {
            ctx.recordCacheCount("messages", messages.size());
            ctx.recordCacheCount("screenshots", screenshots.size());
        }
    }

    // ---- Disk Persistence ----

    private void loadHistoryLocked() {
        messages.clear();
        if (historyFile == null) {
            return;
        }
        try {
            HistoryFilePayload fp = AtomicJsonStore.readJsonWithFallback(historyFile, HistoryFilePayload.class, GSON);
            if (fp != null && fp.messages != null) {
                int start = Math.max(0, fp.messages.size() - MAX_HISTORY);
                for (int i = start; i < fp.messages.size(); i++) {
                    ChatMessage m = fp.messages.get(i);
                    if (m == null) {
                        continue;
                    }
                    if (m.id == null || m.id.trim().isEmpty()) {
                        m.id = newMessageId();
                    }
                    m.source = normalizeSource(m.source);
                    m.sender = m.sender != null ? m.sender : "";
                    m.role = m.role != null ? m.role : "";
                    m.text = m.text != null ? m.text : "";
                    m.attachmentId = m.attachmentId != null ? m.attachmentId : "";
                    m.attachmentName = m.attachmentName != null ? m.attachmentName : "";
                    messages.addLast(m);
                }
            }
        } catch (Exception e) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.social] Failed to load chat-history.json: {}", e.getMessage());
            }
        }
    }

    private void saveHistoryLocked() {
        if (historyFile == null) {
            return;
        }
        HistoryFilePayload fp = new HistoryFilePayload();
        fp.messages = new ArrayList<ChatMessage>(messages);
        try {
            AtomicJsonStore.writeJsonAtomic(historyFile, fp, GSON);
        } catch (Exception e) {
            historyDirty.set(true);
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.social] Failed to save {}: {}", historyFile.getName(), e.getMessage());
            }
        }
    }

    private void loadScreenshotsIndexLocked() {
        screenshots.clear();
        evictedScreenshotIds.clear();
        if (screenshotsIndexFile == null) {
            return;
        }
        try {
            ScreenshotIndexPayload fp = AtomicJsonStore.readJsonWithFallback(
                screenshotsIndexFile, ScreenshotIndexPayload.class, GSON);
            if (fp != null) {
                if (fp.screenshots != null) {
                    for (int i = 0; i < fp.screenshots.size(); i++) {
                        ScreenshotMeta meta = fp.screenshots.get(i);
                        if (meta == null || !isSafeId(meta.id)) {
                            continue;
                        }
                        String normMime = normalizeMimeType(meta.mimeType);
                        if (normMime == null) {
                            continue;
                        }
                        meta.mimeType = normMime;
                        meta.ext = extensionForMime(normMime);
                        meta.filename = sanitizeFilename(meta.filename, meta.ext);
                        meta.sender = meta.sender != null ? meta.sender : "";
                        screenshots.put(meta.id, meta);
                    }
                }
                if (fp.evictedIds != null) {
                    for (int i = 0; i < fp.evictedIds.size(); i++) {
                        String eid = fp.evictedIds.get(i);
                        if (isSafeId(eid)) {
                            recordEvictedIdLocked(eid);
                        }
                    }
                }
                evictScreenshotsIfNeededLocked();
            }
        } catch (Exception e) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.social] Failed to load screenshots-index.json: {}", e.getMessage());
            }
        }
    }

    private void saveScreenshotsIndexLocked() {
        if (screenshotsIndexFile == null) {
            return;
        }
        ScreenshotIndexPayload fp = new ScreenshotIndexPayload();
        fp.screenshots = new ArrayList<ScreenshotMeta>(screenshots.values());
        fp.evictedIds = new ArrayList<String>(evictedScreenshotIds);
        try {
            AtomicJsonStore.writeJsonAtomic(screenshotsIndexFile, fp, GSON);
        } catch (Exception e) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.social] Failed to save {}: {}", screenshotsIndexFile.getName(), e.getMessage());
            }
        }
    }

    private void writeScreenshotBytes(String id, String ext, byte[] data) {
        if (screenshotsDir == null) {
            return;
        }
        if (!screenshotsDir.exists()) {
            screenshotsDir.mkdirs();
        }
        File file = new File(screenshotsDir, id + "." + ext);
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(data);
        } catch (Exception e) {
            throw new IllegalArgumentException("保存截图文件失败: " + e.getMessage());
        }
    }

    private byte[] readScreenshotBytes(String id, String ext) {
        if (screenshotsDir == null) {
            return null;
        }
        File file = new File(screenshotsDir, id + "." + ext);
        if (!file.isFile()) {
            return null;
        }
        try (FileInputStream fis = new FileInputStream(file);
            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.min(file.length(), MAX_SCREENSHOT_BYTES))) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (Exception e) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.social] Failed to read screenshot {}.{}: {}", id, ext, e.getMessage());
            }
            return null;
        }
    }

    private boolean screenshotFileExists(String id, String ext) {
        if (screenshotsDir == null || !isSafeId(id) || ext == null || ext.isEmpty()) {
            return false;
        }
        return new File(screenshotsDir, id + "." + ext).isFile();
    }

    private void deleteScreenshotFile(String id, String ext) {
        if (screenshotsDir == null || !isSafeId(id) || ext == null || ext.isEmpty()) {
            return;
        }
        File file = new File(screenshotsDir, id + "." + ext);
        if (file.isFile()) {
            file.delete();
        }
    }

    // ---- Validation & Sanitization Helpers ----

    /**
     * Sanitizes untrusted text by removing Minecraft {@code \u00A7} formatting injections,
     * converting CR/LF/TAB line breaks to spaces, and stripping all other ISO control characters.
     */
    public static String sanitizeInput(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        int len = raw.length();
        for (int i = 0; i < len; i++) {
            char c = raw.charAt(i);
            if (c == '\u00A7') {
                if (i + 1 < len && isMinecraftFormatChar(raw.charAt(i + 1))) {
                    i++;
                }
                continue;
            }
            if (c == '\r') {
                if (i + 1 < len && raw.charAt(i + 1) == '\n') {
                    i++;
                }
                sb.append(' ');
                continue;
            }
            if (c == '\n' || c == '\t') {
                sb.append(' ');
                continue;
            }
            if (c < 0x20 || c == 0x7F || Character.isISOControl(c)) {
                continue;
            }
            sb.append(c);
        }
        return sb.toString().trim();
    }

    /**
     * Validates decoded image magic bytes strictly against the normalized MIME type:
     * PNG ({@code 89 50 4E 47 0D 0A 1A 0A}), JPEG ({@code FF D8 FF}), WEBP ({@code RIFF....WEBP}).
     */
    public static boolean matchesMagicBytes(String normalizedMime, byte[] bytes) {
        if (normalizedMime == null || bytes == null) {
            return false;
        }
        if ("image/png".equals(normalizedMime)) {
            return bytes.length >= 8
                && (bytes[0] & 0xFF) == 0x89
                && (bytes[1] & 0xFF) == 0x50
                && (bytes[2] & 0xFF) == 0x4E
                && (bytes[3] & 0xFF) == 0x47
                && (bytes[4] & 0xFF) == 0x0D
                && (bytes[5] & 0xFF) == 0x0A
                && (bytes[6] & 0xFF) == 0x1A
                && (bytes[7] & 0xFF) == 0x0A;
        }
        if ("image/jpeg".equals(normalizedMime)) {
            return bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xFF
                && (bytes[1] & 0xFF) == 0xD8
                && (bytes[2] & 0xFF) == 0xFF;
        }
        if ("image/webp".equals(normalizedMime)) {
            return bytes.length >= 12
                && bytes[0] == 'R'
                && bytes[1] == 'I'
                && bytes[2] == 'F'
                && bytes[3] == 'F'
                && bytes[8] == 'W'
                && bytes[9] == 'E'
                && bytes[10] == 'B'
                && bytes[11] == 'P';
        }
        return false;
    }

    private static boolean isMinecraftFormatChar(char c) {
        return (c >= '0' && c <= '9')
            || (c >= 'a' && c <= 'f')
            || (c >= 'A' && c <= 'F')
            || (c >= 'k' && c <= 'o')
            || (c >= 'K' && c <= 'O')
            || c == 'r' || c == 'R';
    }

    private static String normalizeMimeType(String raw) {
        if (raw == null) {
            return null;
        }
        String m = raw.trim().toLowerCase(Locale.ROOT);
        if ("image/png".equals(m) || "image/jpeg".equals(m) || "image/webp".equals(m)) {
            return m;
        }
        return null;
    }

    private static String extensionForMime(String normMime) {
        if ("image/jpeg".equals(normMime)) {
            return "jpg";
        }
        if ("image/webp".equals(normMime)) {
            return "webp";
        }
        return "png";
    }

    private static String stripBase64Whitespace(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != ' ' && c != '\r' && c != '\n' && c != '\t') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String sanitizeFilename(String raw, String ext) {
        String fallback = "screenshot." + ext;
        if (raw == null || raw.trim().isEmpty()) {
            return fallback;
        }
        String clean = sanitizeInput(raw);
        clean = clean.replace('/', '_').replace('\\', '_').replace("..", "_");
        clean = clean.trim();
        if (clean.isEmpty()) {
            return fallback;
        }
        return truncate(clean, 80);
    }

    private static String sanitizeSender(String raw) {
        return truncate(sanitizeInput(raw), 48);
    }

    private static boolean isGuestUser(String username, boolean op) {
        if (op || username == null) {
            return false;
        }
        return username.trim().toLowerCase(Locale.ROOT).startsWith("guest@");
    }

    private static String normalizeSource(String raw) {
        if (raw == null) {
            return "system";
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if ("game".equals(s) || "web".equals(s) || "system".equals(s) || "screenshot".equals(s)) {
            return s;
        }
        return "system";
    }

    private static boolean isSafeId(String id) {
        if (id == null || id.isEmpty() || id.length() > 64) {
            return false;
        }
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9')
                || c == '_' || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static String formatWebGameLine(String sender, String text) {
        return "[Web] " + sender + ": " + text;
    }

    private static String formatSystemGameLine(String sender, String text) {
        if ("System".equalsIgnoreCase(sender)) {
            return "[GridDeck] " + text;
        }
        return "[" + sender + "] " + text;
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    private static String newMessageId() {
        return "msg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static String newScreenshotId() {
        return "shot_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static String mapStr(Map<?, ?> m, String key) {
        Object v = m.get(key);
        return v != null ? String.valueOf(v) : null;
    }

    private static Boolean mapOptBool(Map<?, ?> m, String key) {
        Object v = m.get(key);
        if (v instanceof Boolean) {
            return (Boolean) v;
        }
        if (v instanceof String) {
            String s = ((String) v).trim();
            if ("true".equalsIgnoreCase(s)) {
                return Boolean.TRUE;
            }
            if ("false".equalsIgnoreCase(s)) {
                return Boolean.FALSE;
            }
        }
        return null;
    }

    private static String jsonStr(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        return obj.get(key).getAsString();
    }

    private static Boolean jsonOptBool(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        try {
            JsonElement el = obj.get(key);
            if (el.isJsonPrimitive()) {
                return Boolean.valueOf(el.getAsBoolean());
            }
        } catch (Exception ignored) {}
        return null;
    }
}
