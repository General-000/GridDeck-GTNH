package com.general000.griddeck.core.net;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

import com.general000.griddeck.core.asset.AssetCacheService;
import com.general000.griddeck.core.audit.AuditLogger;
import com.general000.griddeck.core.auth.AuthLayer;
import com.general000.griddeck.core.auth.OpResolver;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.host.ExtensionHost;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.session.SessionManager;
import com.general000.griddeck.core.util.CoreCryptoUtil;
import com.general000.griddeck.core.util.JsonParams;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;

/**
 * HTTP/1.1 handler strictly serving:
 * - Static SPA files under {@code /assets/griddeck/web/} (with path normalization, bounded 512-entry cache, and .gz)
 * - {@code /api/health} (redacted for unauthenticated, non-OP, and GUEST callers; full diagnostics for OP)
 * - {@code /api/auth/login}, {@code /api/auth/local}, {@code /api/auth/password}, {@code /api/auth/logout}, {@code /api/auth/me}
 * - {@code /api/assets/icons?key=...} (authenticated only; only enqueues registered descriptors)
 */
public final class HttpStaticHandler {

    public static final int MAX_AUTH_BODY_BYTES = 8 * 1024;
    public static final int MAX_AUTH_JSON_DEPTH = CoreCryptoUtil.DEFAULT_MAX_JSON_DEPTH;
    public static final int MAX_STATIC_CACHE_ENTRIES = 512;
    public static final String LOCAL_INTENT_HEADER = "X-GridDeck-Intent";

    private static final Gson GSON = new Gson();
    private static final JsonParser PARSER = new JsonParser();
    private static final String STATIC_ROOT = "/assets/griddeck/web";
    public static final String HTML_CSP_POLICY =
        "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
            + "img-src 'self' data: blob:; font-src 'self' data:; connect-src 'self' ws: wss:; "
            + "object-src 'none'; frame-ancestors 'none'; base-uri 'self'";

    private static final class CachedAsset {
        final byte[] bytes;
        final String etag;
        final boolean gzipped;

        CachedAsset(byte[] bytes, String etag, boolean gzipped) {
            this.bytes = bytes;
            this.etag = etag;
            this.gzipped = gzipped;
        }
    }

    private final String protocolVersion;
    private final int coreApiVersion;
    private final String modVersion;
    private final CoreConfig config;
    private final AuthLayer authLayer;
    private final SessionManager sessionManager;
    private final ExtensionHost extensionHost;
    private final AssetCacheService assetCache;
    private final CoreScheduler scheduler;
    private final Map<String, CachedAsset> staticCache = new ConcurrentHashMap<String, CachedAsset>();
    private volatile AuditLogger auditLogger;
    private volatile ExecutorService workerExecutor;

    public HttpStaticHandler(String protocolVersion, int coreApiVersion, String modVersion, CoreConfig config,
        AuthLayer authLayer, SessionManager sessionManager, ExtensionHost extensionHost,
        AssetCacheService assetCache, CoreScheduler scheduler) {
        this.protocolVersion = protocolVersion;
        this.coreApiVersion = coreApiVersion;
        this.modVersion = modVersion;
        this.config = config;
        this.authLayer = authLayer;
        this.sessionManager = sessionManager;
        this.extensionHost = extensionHost;
        this.assetCache = assetCache;
        this.scheduler = scheduler;
    }

    public void setAuditLogger(AuditLogger auditLogger) {
        this.auditLogger = auditLogger;
    }

    public void setWorkerExecutor(ExecutorService workerExecutor) {
        this.workerExecutor = workerExecutor;
    }

    /**
     * Applies baseline browser security headers to every HTTP response, and strict CSP to HTML documents.
     */
    public static void applySecurityHeaders(FullHttpResponse resp) {
        if (resp == null) {
            return;
        }
        resp.headers().set("X-Content-Type-Options", "nosniff");
        resp.headers().set("X-Frame-Options", "DENY");
        resp.headers().set("Referrer-Policy", "no-referrer");
        String contentType = resp.headers().get(HttpHeaders.Names.CONTENT_TYPE);
        if (contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("text/html")) {
            resp.headers().set("Content-Security-Policy", HTML_CSP_POLICY);
        }
    }

    public void handleHttp(ChannelHandlerContext ctx, FullHttpRequest req, String remoteIp) {
        String host = req.headers().get(HttpHeaders.Names.HOST);
        handleHttp(ctx, req, remoteIp, false, host, config != null && config.secureCookie);
    }

    public void handleHttp(ChannelHandlerContext ctx, FullHttpRequest req, String remoteIp,
        boolean hasProxyHeaders, String hostHeader, boolean isHttps) {
        String uri = req.getUri();
        String path = uri;
        String query = "";
        int qIdx = uri.indexOf('?');
        if (qIdx >= 0) {
            path = uri.substring(0, qIdx);
            query = uri.substring(qIdx + 1);
        }
        HttpMethod method = req.getMethod();
        boolean keepAlive = HttpHeaders.isKeepAlive(req);

        if ("/api/health".equals(path) && HttpMethod.GET.equals(method)) {
            handleHealth(ctx, req, keepAlive);
            return;
        }
        if ("/api/auth/login".equals(path) && HttpMethod.POST.equals(method)) {
            handleLogin(ctx, req, remoteIp, hasProxyHeaders, hostHeader, isHttps, keepAlive);
            return;
        }
        if ("/api/auth/local".equals(path) && HttpMethod.POST.equals(method)) {
            handleLocalLogin(ctx, req, remoteIp, hasProxyHeaders, hostHeader, isHttps, keepAlive);
            return;
        }
        if ("/api/auth/password".equals(path) && HttpMethod.POST.equals(method)) {
            handleChangePassword(ctx, req, remoteIp, keepAlive);
            return;
        }
        if ("/api/auth/logout".equals(path) && HttpMethod.POST.equals(method)) {
            handleLogout(ctx, req, isHttps, keepAlive);
            return;
        }
        if ("/api/auth/me".equals(path) && HttpMethod.GET.equals(method)) {
            handleMe(ctx, req, remoteIp, hasProxyHeaders, hostHeader, keepAlive);
            return;
        }
        if ("/api/assets/icons".equals(path) && HttpMethod.GET.equals(method)) {
            handleIcon(ctx, req, query, keepAlive);
            return;
        }
        if (HttpMethod.GET.equals(method) && !path.startsWith("/api/")) {
            handleStatic(ctx, req, path, keepAlive);
            return;
        }

        Map<String, Object> err = new LinkedHashMap<String, Object>();
        err.put("error", "not_found");
        err.put("path", path);
        sendJson(ctx, keepAlive, HttpResponseStatus.NOT_FOUND, err, null);
    }

    public static String extractCookie(FullHttpRequest req, String cookieName) {
        String header = req.headers().get(HttpHeaders.Names.COOKIE);
        if (header == null || header.isEmpty()) {
            return null;
        }
        String[] parts = header.split(";");
        for (String part : parts) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                String name = part.substring(0, eq).trim();
                if (cookieName.equals(name)) {
                    return part.substring(eq + 1).trim();
                }
            }
        }
        return null;
    }

    public static String extractSessionToken(FullHttpRequest req) {
        String sid = extractCookie(req, AuthLayer.SESSION_COOKIE_NAME);
        if (sid != null && !sid.isEmpty()) {
            return sid;
        }
        String authHeader = req.headers().get(HttpHeaders.Names.AUTHORIZATION);
        if (authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String bearer = authHeader.substring(7).trim();
            if (!bearer.isEmpty()) {
                return bearer;
            }
        }
        return null;
    }

    private AuthLayer.AuthSession resolveRequestSession(FullHttpRequest req) {
        String sid = extractCookie(req, AuthLayer.SESSION_COOKIE_NAME);
        if (sid != null && !sid.isEmpty()) {
            AuthLayer.AuthSession s = authLayer.validateSession(sid);
            if (s != null) return s;
        }
        String authHeader = req.headers().get(HttpHeaders.Names.AUTHORIZATION);
        if (authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return authLayer.validateSession(authHeader.substring(7).trim());
        }
        return null;
    }

    private void handleHealth(ChannelHandlerContext ctx, FullHttpRequest req, boolean keepAlive) {
        AuthLayer.AuthSession session = resolveRequestSession(req);
        boolean isOp = session != null
            && !"GUEST".equalsIgnoreCase(session.role)
            && authLayer.resolveOp(session.username).op;

        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("status", "ok");
        body.put("protocolVersion", protocolVersion);
        body.put("modVersion", modVersion);

        if (isOp) {
            body.put("coreApiVersion", Integer.valueOf(coreApiVersion));
            body.put("activeSessions", Integer.valueOf(sessionManager.activeCount()));
            body.put("totalSubscriptions", Integer.valueOf(sessionManager.totalSubscriptions()));
            body.put("lastTickUsedMs", Double.valueOf(Math.round(scheduler.getLastTickUsedMs() * 100.0D) / 100.0D));
            body.put("serverLimits", config.serverLimits.toMap());
            body.put("extensions", extensionHost.buildAdminDiagnostics());
            body.put("bridgeHealth", extensionHost.getBridgeHealthList());
        }
        sendJson(ctx, keepAlive, HttpResponseStatus.OK, body, null);
    }

    private void handleMe(ChannelHandlerContext ctx, FullHttpRequest req, String remoteIp,
        boolean hasProxyHeaders, String hostHeader, boolean keepAlive) {
        AuthLayer.AuthSession session = resolveRequestSession(req);
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("authenticated", Boolean.valueOf(session != null));
        body.put("allowLocalNoAuth", Boolean.valueOf(
            authLayer.isLocalNoAuthAllowed(remoteIp, hasProxyHeaders, hostHeader)));
        body.put("wsEndpoint", config.backendWebsocketEndpoint == null ? "" : config.backendWebsocketEndpoint);
        body.put("modVersion", modVersion);
        if (session != null) {
            boolean isGuest = "GUEST".equalsIgnoreCase(session.role);
            OpResolver.OpResult opRes = isGuest
                ? new OpResolver.OpResult(false, "guest_token")
                : authLayer.resolveOp(session.username);
            body.put("username", session.username);
            body.put("op", Boolean.valueOf(opRes.op));
            body.put("opSource", opRes.source);
            body.put("role", isGuest ? "GUEST" : (opRes.op ? "OP" : "OWNER"));
            body.put("guestOwner", session.guestOwner);
            body.put("guestAlias", session.guestAlias);
        }
        sendJson(ctx, keepAlive, HttpResponseStatus.OK, body, null);
    }

    private void handleLogin(final ChannelHandlerContext ctx, FullHttpRequest req, final String remoteIp,
        final boolean hasProxyHeaders, final String hostHeader, final boolean isHttps, final boolean keepAlive) {
        if (req.content().readableBytes() > MAX_AUTH_BODY_BYTES) {
            recordAuthAudit("anonymous", remoteIp, "unknown", "body_too_large", false);
            sendErrorJson(ctx, keepAlive, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE,
                "payload_too_large", "请求体过大（最大 8 KiB）");
            return;
        }
        final String raw = req.content().toString(StandardCharsets.UTF_8);
        final JsonObject body;
        try {
            CoreCryptoUtil.validateJsonDepth(raw, MAX_AUTH_JSON_DEPTH);
            JsonElement el = PARSER.parse(raw);
            if (el == null || !el.isJsonObject()) {
                recordAuthAudit("anonymous", remoteIp, "unknown", "non_object_json", false);
                sendErrorJson(ctx, keepAlive, HttpResponseStatus.BAD_REQUEST, "invalid_payload", "JSON 格式错误");
                return;
            }
            body = el.getAsJsonObject();
        } catch (Exception e) {
            recordAuthAudit("anonymous", remoteIp, "unknown", "malformed JSON", false);
            sendErrorJson(ctx, keepAlive, HttpResponseStatus.BAD_REQUEST, "invalid_payload", "JSON 格式错误");
            return;
        }

        final String mode = JsonParams.str(body, "mode");
        final String username = JsonParams.str(body, "username");
        final String code = JsonParams.str(body, "code");
        final String password = JsonParams.str(body, "password");
        final String token = JsonParams.str(body, "token");

        final String method;
        if ("local".equalsIgnoreCase(mode)) {
            method = "local";
        } else if ("password".equalsIgnoreCase(mode)) {
            method = "password";
        } else if ("token".equalsIgnoreCase(mode)) {
            method = "token";
        } else {
            method = "code";
        }
        final String attemptedUser = (username != null && !username.trim().isEmpty())
            ? username.trim()
            : ("local".equals(method) ? "local" : ("token".equals(method) ? "token" : "anonymous"));

        Runnable authTask = new Runnable() {
            @Override
            public void run() {
                try {
                    AuthLayer.AuthSession session;
                    if ("local".equals(method)) {
                        session = authLayer.loginLocalDirect(remoteIp, hasProxyHeaders, hostHeader);
                    } else if ("password".equals(method)) {
                        session = authLayer.loginWithPassword(username, password, remoteIp);
                    } else if ("token".equals(method)) {
                        session = authLayer.loginWithToken(token, remoteIp);
                    } else {
                        session = authLayer.loginWithCode(username, code, remoteIp);
                    }
                    sendLoginSuccess(ctx, keepAlive, remoteIp, isHttps, method, session);
                } catch (IllegalStateException rateOrPolicy) {
                    recordAuthAudit(attemptedUser, remoteIp, method, rateOrPolicy.getMessage(), false);
                    sendErrorJson(ctx, keepAlive, HttpResponseStatus.FORBIDDEN, "forbidden", rateOrPolicy.getMessage());
                } catch (IllegalArgumentException badCred) {
                    recordAuthAudit(attemptedUser, remoteIp, method, badCred.getMessage(), false);
                    sendErrorJson(ctx, keepAlive, HttpResponseStatus.UNAUTHORIZED, "unauthorized", badCred.getMessage());
                }
            }
        };

        runOnWorkerOrInline(ctx, keepAlive, authTask);
    }

    private void handleLocalLogin(ChannelHandlerContext ctx, FullHttpRequest req, String remoteIp,
        boolean hasProxyHeaders, String hostHeader, boolean isHttps, boolean keepAlive) {
        String intent = req.headers().get(LOCAL_INTENT_HEADER);
        if (intent == null || !"local".equalsIgnoreCase(intent.trim())) {
            recordAuthAudit("local", remoteIp, "local", "missing_intent_header", false);
            sendErrorJson(ctx, keepAlive, HttpResponseStatus.FORBIDDEN,
                "forbidden", "缺少必要的安全头 " + LOCAL_INTENT_HEADER + ": local");
            return;
        }
        String contentType = req.headers().get(HttpHeaders.Names.CONTENT_TYPE);
        if (isDisallowedFormContentType(contentType)) {
            recordAuthAudit("local", remoteIp, "local", "disallowed_content_type", false);
            sendErrorJson(ctx, keepAlive, HttpResponseStatus.UNSUPPORTED_MEDIA_TYPE,
                "unsupported_media_type", "不允许使用表单 Content-Type 调用本地免密登录");
            return;
        }
        try {
            AuthLayer.AuthSession session = authLayer.loginLocalDirect(remoteIp, hasProxyHeaders, hostHeader);
            sendLoginSuccess(ctx, keepAlive, remoteIp, isHttps, "local", session);
        } catch (IllegalStateException rateOrPolicy) {
            recordAuthAudit("local", remoteIp, "local", rateOrPolicy.getMessage(), false);
            sendErrorJson(ctx, keepAlive, HttpResponseStatus.FORBIDDEN, "forbidden", rateOrPolicy.getMessage());
        } catch (IllegalArgumentException badCred) {
            recordAuthAudit("local", remoteIp, "local", badCred.getMessage(), false);
            sendErrorJson(ctx, keepAlive, HttpResponseStatus.UNAUTHORIZED, "unauthorized", badCred.getMessage());
        }
    }

    private void handleChangePassword(final ChannelHandlerContext ctx, FullHttpRequest req,
        final String remoteIp, final boolean keepAlive) {
        final AuthLayer.AuthSession session = resolveRequestSession(req);
        if (session == null) {
            sendErrorJson(ctx, keepAlive, HttpResponseStatus.UNAUTHORIZED, "unauthorized", "请先登录");
            return;
        }
        if ("GUEST".equalsIgnoreCase(session.role)) {
            sendErrorJson(ctx, keepAlive, HttpResponseStatus.FORBIDDEN, "forbidden", "访客会话无法修改密码");
            return;
        }
        if (req.content().readableBytes() > MAX_AUTH_BODY_BYTES) {
            sendErrorJson(ctx, keepAlive, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE,
                "payload_too_large", "请求体过大（最大 8 KiB）");
            return;
        }
        final String raw = req.content().toString(StandardCharsets.UTF_8);
        final JsonObject body;
        try {
            CoreCryptoUtil.validateJsonDepth(raw, MAX_AUTH_JSON_DEPTH);
            JsonElement el = PARSER.parse(raw);
            if (el == null || !el.isJsonObject()) {
                sendErrorJson(ctx, keepAlive, HttpResponseStatus.BAD_REQUEST, "invalid_payload", "JSON 格式错误");
                return;
            }
            body = el.getAsJsonObject();
        } catch (Exception e) {
            sendErrorJson(ctx, keepAlive, HttpResponseStatus.BAD_REQUEST, "invalid_payload", "JSON 格式错误");
            return;
        }

        String pw = JsonParams.str(body, "newPassword");
        if (pw == null) {
            pw = JsonParams.str(body, "password");
        }
        final String newPassword = pw;

        runOnWorkerOrInline(ctx, keepAlive, new Runnable() {
            @Override
            public void run() {
                try {
                    authLayer.changePasswordAuthenticated(session.username, newPassword);
                    recordAuthAudit(session.username, remoteIp, "password.change", "updated_via_web", true);
                    Map<String, Object> res = new LinkedHashMap<String, Object>();
                    res.put("ok", Boolean.TRUE);
                    res.put("message", "密码已安全更新");
                    sendJson(ctx, keepAlive, HttpResponseStatus.OK, res, null);
                } catch (SecurityException se) {
                    recordAuthAudit(session.username, remoteIp, "password.change", se.getMessage(), false);
                    sendErrorJson(ctx, keepAlive, HttpResponseStatus.FORBIDDEN, "forbidden", se.getMessage());
                } catch (IllegalArgumentException iae) {
                    recordAuthAudit(session.username, remoteIp, "password.change", iae.getMessage(), false);
                    sendErrorJson(ctx, keepAlive, HttpResponseStatus.BAD_REQUEST, "invalid_payload", iae.getMessage());
                }
            }
        });
    }

    private void runOnWorkerOrInline(final ChannelHandlerContext ctx, final boolean keepAlive, final Runnable task) {
        ExecutorService exec = workerExecutor;
        if (exec == null || exec.isShutdown()) {
            task.run();
            return;
        }
        try {
            exec.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        task.run();
                    } catch (Throwable t) {
                        if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                        sendErrorJson(ctx, keepAlive, HttpResponseStatus.INTERNAL_SERVER_ERROR,
                            "internal_error", "认证服务内部错误");
                    }
                }
            });
        } catch (RejectedExecutionException rejected) {
            sendErrorJson(ctx, keepAlive, HttpResponseStatus.SERVICE_UNAVAILABLE,
                "overloaded", "服务繁忙，请稍后再试");
        }
    }

    private void sendLoginSuccess(ChannelHandlerContext ctx, boolean keepAlive, String remoteIp, boolean isHttps,
        String method, AuthLayer.AuthSession session) {
        boolean isGuest = "GUEST".equalsIgnoreCase(session.role);
        OpResolver.OpResult opRes = isGuest
            ? new OpResolver.OpResult(false, "guest_token")
            : authLayer.resolveOp(session.username);
        String effRole = isGuest ? "GUEST" : (opRes.op ? "OP" : "OWNER");
        recordAuthAudit(session.username, remoteIp, method, "role=" + effRole, true);

        Map<String, Object> res = new LinkedHashMap<String, Object>();
        res.put("ok", Boolean.TRUE);
        res.put("username", session.username);
        res.put("op", Boolean.valueOf(opRes.op));
        res.put("opSource", opRes.source);
        res.put("role", effRole);
        res.put("guestOwner", session.guestOwner);
        res.put("guestAlias", session.guestAlias);

        String setCookie = buildSessionCookie(session.token, 7 * 24 * 3600, isHttps || config.secureCookie);
        sendJson(ctx, keepAlive, HttpResponseStatus.OK, res, setCookie);
    }

    private void recordAuthAudit(String username, String remoteIp, String method, String reason, boolean ok) {
        AuditLogger al = auditLogger;
        if (al != null) {
            al.record("auth", username, remoteIp, "login." + method, username, reason, ok);
        }
    }

    private void handleLogout(ChannelHandlerContext ctx, FullHttpRequest req, boolean isHttps, boolean keepAlive) {
        String sid = extractSessionToken(req);
        if (sid != null) {
            authLayer.logout(sid);
        }
        Map<String, Object> res = new LinkedHashMap<String, Object>();
        res.put("ok", Boolean.TRUE);
        String clearCookie = buildSessionCookie("", 0, isHttps || config.secureCookie);
        sendJson(ctx, keepAlive, HttpResponseStatus.OK, res, clearCookie);
    }

    private void handleIcon(ChannelHandlerContext ctx, FullHttpRequest req, String query, boolean keepAlive) {
        // Require authenticated session for icon queries
        if (resolveRequestSession(req) == null) {
            sendErrorJson(ctx, keepAlive, HttpResponseStatus.UNAUTHORIZED, "unauthorized", "Authentication required");
            return;
        }
        String key = queryParam(query, "key");
        if (key == null || key.isEmpty()) {
            sendEmpty(ctx, keepAlive, HttpResponseStatus.BAD_REQUEST);
            return;
        }
        AssetCacheService.CachedIcon icon = assetCache.getOrRequest(key);
        if (icon == null) {
            FullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.NO_CONTENT);
            resp.headers().set(HttpHeaders.Names.CACHE_CONTROL, "no-store, no-cache, must-revalidate");
            HttpHeaders.setContentLength(resp, 0);
            finishResponse(ctx, keepAlive, resp);
            return;
        }
        String inm = req.headers().get(HttpHeaders.Names.IF_NONE_MATCH);
        if (icon.etag.equals(inm)) {
            FullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.NOT_MODIFIED);
            resp.headers().set(HttpHeaders.Names.ETAG, icon.etag);
            resp.headers().set(HttpHeaders.Names.CACHE_CONTROL, "public, max-age=86400");
            finishResponse(ctx, keepAlive, resp);
            return;
        }
        FullHttpResponse resp = new DefaultFullHttpResponse(
            HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.wrappedBuffer(icon.png));
        resp.headers().set(HttpHeaders.Names.CONTENT_TYPE, "image/png");
        resp.headers().set(HttpHeaders.Names.ETAG, icon.etag);
        resp.headers().set(HttpHeaders.Names.CACHE_CONTROL, "public, max-age=86400");
        HttpHeaders.setContentLength(resp, icon.png.length);
        finishResponse(ctx, keepAlive, resp);
    }

    private void handleStatic(ChannelHandlerContext ctx, FullHttpRequest req, String rawPath, boolean keepAlive) {
        String cleanPath = normalizeStaticPath(rawPath);
        if (cleanPath == null) {
            sendEmpty(ctx, keepAlive, HttpResponseStatus.FORBIDDEN);
            return;
        }
        if ("/".equals(cleanPath)) {
            cleanPath = "/index.html";
        }
        String acceptEnc = req.headers().get(HttpHeaders.Names.ACCEPT_ENCODING);
        boolean wantsGzip = acceptEnc != null && acceptEnc.toLowerCase(Locale.ROOT).contains("gzip");

        CachedAsset asset = loadStatic(cleanPath, wantsGzip);
        if (asset == null && !cleanPath.contains(".")) {
            cleanPath = "/index.html";
            asset = loadStatic(cleanPath, wantsGzip);
        }
        if (asset == null) {
            sendEmpty(ctx, keepAlive, HttpResponseStatus.NOT_FOUND);
            return;
        }

        String inm = req.headers().get(HttpHeaders.Names.IF_NONE_MATCH);
        if (asset.etag.equals(inm)) {
            FullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.NOT_MODIFIED);
            resp.headers().set(HttpHeaders.Names.ETAG, asset.etag);
            finishResponse(ctx, keepAlive, resp);
            return;
        }

        FullHttpResponse resp = new DefaultFullHttpResponse(
            HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.wrappedBuffer(asset.bytes));
        resp.headers().set(HttpHeaders.Names.CONTENT_TYPE, contentTypeFor(cleanPath));
        resp.headers().set(HttpHeaders.Names.ETAG, asset.etag);
        if (asset.gzipped) {
            resp.headers().set(HttpHeaders.Names.CONTENT_ENCODING, "gzip");
            resp.headers().set(HttpHeaders.Names.VARY, HttpHeaders.Names.ACCEPT_ENCODING);
        }
        if (cleanPath.endsWith(".html")) {
            resp.headers().set(HttpHeaders.Names.CACHE_CONTROL, "no-store, no-cache, must-revalidate");
            resp.headers().set(HttpHeaders.Names.PRAGMA, "no-cache");
            resp.headers().set(HttpHeaders.Names.EXPIRES, "0");
        } else {
            resp.headers().set(HttpHeaders.Names.CACHE_CONTROL, "public, max-age=31536000, immutable");
        }
        HttpHeaders.setContentLength(resp, asset.bytes.length);
        finishResponse(ctx, keepAlive, resp);
    }

    /**
     * Normalizes {@code //} and {@code /./} segments in static request paths and rejects traversal
     * sequences ({@code ..}, backslashes, NUL bytes, or encoded traversal).
     */
    public static String normalizeStaticPath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return "/";
        }
        if (rawPath.indexOf('\\') >= 0 || rawPath.indexOf('\0') >= 0) {
            return null;
        }
        String lower = rawPath.toLowerCase(Locale.ROOT);
        if (lower.contains("%2e") || lower.contains("%2f") || lower.contains("%5c")) {
            return null;
        }
        String[] parts = rawPath.split("/");
        StringBuilder sb = new StringBuilder(rawPath.length());
        for (int i = 0; i < parts.length; i++) {
            String seg = parts[i];
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                return null;
            }
            sb.append('/').append(seg);
        }
        return sb.length() == 0 ? "/" : sb.toString();
    }

    private CachedAsset loadStatic(String path, boolean preferGzip) {
        String cacheKey = (preferGzip ? "gz:" : "raw:") + path;
        CachedAsset hit = staticCache.get(cacheKey);
        if (hit != null) {
            return hit;
        }
        if (preferGzip) {
            byte[] gz = readClasspath(STATIC_ROOT + path + ".gz");
            if (gz != null) {
                CachedAsset a = new CachedAsset(gz, "\"" + CoreCryptoUtil.sha256Short(gz) + "\"", true);
                putStaticCacheBounded(cacheKey, a);
                return a;
            }
        }
        byte[] raw = readClasspath(STATIC_ROOT + path);
        if (raw == null) {
            return null;
        }
        CachedAsset a = new CachedAsset(raw, "\"" + CoreCryptoUtil.sha256Short(raw) + "\"", false);
        putStaticCacheBounded(cacheKey, a);
        return a;
    }

    private void putStaticCacheBounded(String key, CachedAsset asset) {
        if (staticCache.size() >= MAX_STATIC_CACHE_ENTRIES) {
            staticCache.clear();
        }
        staticCache.put(key, asset);
    }

    private static byte[] readClasspath(String resourcePath) {
        try (InputStream is = HttpStaticHandler.class.getResourceAsStream(resourcePath)) {
            if (is == null) return null;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) >= 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    public static String buildSessionCookie(String tokenValue, int maxAgeSeconds, boolean secure) {
        StringBuilder sb = new StringBuilder(128);
        sb.append(AuthLayer.SESSION_COOKIE_NAME).append('=').append(tokenValue == null ? "" : tokenValue);
        sb.append("; Path=/; HttpOnly; SameSite=Strict; Max-Age=").append(maxAgeSeconds);
        if (secure) {
            sb.append("; Secure");
        }
        return sb.toString();
    }

    private static boolean isDisallowedFormContentType(String contentType) {
        if (contentType == null || contentType.trim().isEmpty()) {
            return false;
        }
        String lower = contentType.toLowerCase(Locale.ROOT);
        return lower.startsWith("application/x-www-form-urlencoded")
            || lower.startsWith("multipart/form-data")
            || lower.startsWith("text/plain");
    }

    private static void sendErrorJson(ChannelHandlerContext ctx, boolean keepAlive, HttpResponseStatus status,
        String code, String msg) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("ok", Boolean.FALSE);
        m.put("code", code);
        m.put("message", msg);
        sendJson(ctx, keepAlive, status, m, null);
    }

    private static void sendJson(ChannelHandlerContext ctx, boolean keepAlive, HttpResponseStatus status,
        Object body, String setCookie) {
        byte[] bytes = GSON.toJson(body).getBytes(StandardCharsets.UTF_8);
        ByteBuf buf = Unpooled.wrappedBuffer(bytes);
        FullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, buf);
        resp.headers().set(HttpHeaders.Names.CONTENT_TYPE, "application/json; charset=utf-8");
        resp.headers().set(HttpHeaders.Names.CACHE_CONTROL, "no-store");
        if (setCookie != null) {
            resp.headers().set(HttpHeaders.Names.SET_COOKIE, setCookie);
        }
        HttpHeaders.setContentLength(resp, bytes.length);
        finishResponse(ctx, keepAlive, resp);
    }

    private static void sendEmpty(ChannelHandlerContext ctx, boolean keepAlive, HttpResponseStatus status) {
        FullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status);
        HttpHeaders.setContentLength(resp, 0);
        finishResponse(ctx, keepAlive, resp);
    }

    private static void finishResponse(final ChannelHandlerContext ctx, final boolean keepAlive,
        final FullHttpResponse resp) {
        applySecurityHeaders(resp);
        if (keepAlive) {
            resp.headers().set(HttpHeaders.Names.CONNECTION, HttpHeaders.Values.KEEP_ALIVE);
        }
        Runnable writeTask = new Runnable() {
            @Override
            public void run() {
                if (!ctx.channel().isActive()) {
                    resp.release();
                    return;
                }
                if (keepAlive) {
                    ctx.writeAndFlush(resp);
                } else {
                    ctx.writeAndFlush(resp).addListener(ChannelFutureListener.CLOSE);
                }
            }
        };
        if (ctx.executor().inEventLoop()) {
            writeTask.run();
        } else {
            ctx.executor().execute(writeTask);
        }
    }

    private static String contentTypeFor(String path) {
        if (path.endsWith(".html")) return "text/html; charset=utf-8";
        if (path.endsWith(".js") || path.endsWith(".mjs")) return "application/javascript; charset=utf-8";
        if (path.endsWith(".css")) return "text/css; charset=utf-8";
        if (path.endsWith(".svg")) return "image/svg+xml";
        if (path.endsWith(".png")) return "image/png";
        if (path.endsWith(".json")) return "application/json; charset=utf-8";
        if (path.endsWith(".webmanifest")) return "application/manifest+json; charset=utf-8";
        return "application/octet-stream";
    }

    private static String queryParam(String query, String name) {
        if (query == null || query.isEmpty()) return null;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            if (name.equals(k)) {
                String v = eq >= 0 ? pair.substring(eq + 1) : "";
                try {
                    return URLDecoder.decode(v, "UTF-8");
                } catch (Exception e) {
                    return v;
                }
            }
        }
        return null;
    }
}
