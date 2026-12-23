package com.general000.griddeck.core.net;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.general000.griddeck.core.asset.AssetCacheService;
import com.general000.griddeck.core.audit.AuditLogger;
import com.general000.griddeck.core.auth.AuthLayer;
import com.general000.griddeck.core.auth.OpResolver;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.host.ExtensionHost;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.session.SessionManager;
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
 * - Static SPA files under /assets/griddeck/web/ (serving build-time .gz when Accept-Encoding: gzip)
 * - /api/health (redacted for unauthenticated / non-OP callers, full diagnostics for OP)
 * - /api/auth/login, /api/auth/logout, /api/auth/me (HttpOnly cookie)
 * - /api/assets/icons?key=... (32x32 PNG with ETag, 204 when pending client render)
 */
public final class HttpStaticHandler {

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
        String uri = req.getUri();
        String path = uri;
        String query = "";
        int qIdx = uri.indexOf('?');
        if (qIdx >= 0) {
            path = uri.substring(0, qIdx);
            query = uri.substring(qIdx + 1);
        }
        HttpMethod method = req.getMethod();

        if ("/api/health".equals(path) && HttpMethod.GET.equals(method)) {
            handleHealth(ctx, req);
            return;
        }
        if ("/api/auth/login".equals(path) && HttpMethod.POST.equals(method)) {
            handleLogin(ctx, req, remoteIp);
            return;
        }
        if ("/api/auth/local".equals(path) && HttpMethod.POST.equals(method)) {
            handleLocalLogin(ctx, req, remoteIp);
            return;
        }
        if ("/api/auth/logout".equals(path) && HttpMethod.POST.equals(method)) {
            handleLogout(ctx, req);
            return;
        }
        if ("/api/auth/me".equals(path) && HttpMethod.GET.equals(method)) {
            handleMe(ctx, req, remoteIp);
            return;
        }
        if ("/api/assets/icons".equals(path) && HttpMethod.GET.equals(method)) {
            handleIcon(ctx, req, query);
            return;
        }
        if (HttpMethod.GET.equals(method) && !path.startsWith("/api/")) {
            handleStatic(ctx, req, path);
            return;
        }

        Map<String, Object> err = new LinkedHashMap<String, Object>();
        err.put("error", "not_found");
        err.put("path", path);
        sendJson(ctx, req, HttpResponseStatus.NOT_FOUND, err, null);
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

    private AuthLayer.AuthSession resolveRequestSession(FullHttpRequest req) {
        String sid = extractCookie(req, AuthLayer.SESSION_COOKIE_NAME);
        if (sid != null) {
            AuthLayer.AuthSession s = authLayer.validateSession(sid);
            if (s != null) return s;
        }
        String authHeader = req.headers().get(HttpHeaders.Names.AUTHORIZATION);
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            return authLayer.validateSession(authHeader.substring(7).trim());
        }
        return null;
    }

    private void handleHealth(ChannelHandlerContext ctx, FullHttpRequest req) {
        AuthLayer.AuthSession session = resolveRequestSession(req);
        boolean isOp = false;
        if (session != null) {
            isOp = authLayer.resolveOp(session.username).op;
        }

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
        sendJson(ctx, req, HttpResponseStatus.OK, body, null);
    }

    private void handleMe(ChannelHandlerContext ctx, FullHttpRequest req, String remoteIp) {
        AuthLayer.AuthSession session = resolveRequestSession(req);
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("authenticated", Boolean.valueOf(session != null));
        body.put("allowLocalNoAuth", Boolean.valueOf(authLayer.isLocalNoAuthAllowed(remoteIp)));
        body.put("wsEndpoint", config.backendWebsocketEndpoint == null ? "" : config.backendWebsocketEndpoint);
        body.put("modVersion", modVersion);
        if (session != null) {
            boolean isGuest = "GUEST".equalsIgnoreCase(session.role);
            OpResolver.OpResult opRes = isGuest ? new OpResolver.OpResult(false, "guest_token") : authLayer.resolveOp(session.username);
            body.put("username", session.username);
            body.put("op", Boolean.valueOf(opRes.op));
            body.put("opSource", opRes.source);
            body.put("role", isGuest ? "GUEST" : (opRes.op ? "OP" : "OWNER"));
            body.put("guestOwner", session.guestOwner);
        }
        sendJson(ctx, req, HttpResponseStatus.OK, body, null);
    }

    private void handleLogin(ChannelHandlerContext ctx, FullHttpRequest req, String remoteIp) {
        String raw = req.content().toString(StandardCharsets.UTF_8);
        JsonObject body;
        try {
            JsonElement el = PARSER.parse(raw);
            body = (el != null && el.isJsonObject()) ? el.getAsJsonObject() : new JsonObject();
        } catch (Exception e) {
            recordAuthAudit("anonymous", remoteIp, "unknown", "malformed JSON", false);
            sendErrorJson(ctx, req, HttpResponseStatus.BAD_REQUEST, "invalid_payload", "JSON 格式错误");
            return;
        }
        String mode = getStr(body, "mode");
        String username = getStr(body, "username");
        String code = getStr(body, "code");
        String password = getStr(body, "password");
        String token = getStr(body, "token");

        String method;
        if ("local".equalsIgnoreCase(mode)) {
            method = "local";
        } else if ("password".equalsIgnoreCase(mode)) {
            method = "password";
        } else if ("token".equalsIgnoreCase(mode)) {
            method = "token";
        } else {
            method = "code";
        }
        String attemptedUser = (username != null && !username.trim().isEmpty())
            ? username.trim()
            : ("local".equals(method) ? "local" : ("token".equals(method) ? "token" : "anonymous"));

        try {
            AuthLayer.AuthSession session;
            if ("local".equals(method)) {
                session = authLayer.loginLocalDirect(remoteIp);
            } else if ("password".equals(method)) {
                session = authLayer.loginWithPassword(username, password, remoteIp);
            } else if ("token".equals(method)) {
                session = authLayer.loginWithToken(token, remoteIp);
            } else {
                session = authLayer.loginWithCode(username, code, remoteIp);
            }
            sendLoginSuccess(ctx, req, remoteIp, method, session);
        } catch (IllegalStateException rateOrPolicy) {
            recordAuthAudit(attemptedUser, remoteIp, method, rateOrPolicy.getMessage(), false);
            sendErrorJson(ctx, req, HttpResponseStatus.FORBIDDEN, "forbidden", rateOrPolicy.getMessage());
        } catch (IllegalArgumentException badCred) {
            recordAuthAudit(attemptedUser, remoteIp, method, badCred.getMessage(), false);
            sendErrorJson(ctx, req, HttpResponseStatus.UNAUTHORIZED, "unauthorized", badCred.getMessage());
        }
    }

    private void handleLocalLogin(ChannelHandlerContext ctx, FullHttpRequest req, String remoteIp) {
        try {
            AuthLayer.AuthSession session = authLayer.loginLocalDirect(remoteIp);
            sendLoginSuccess(ctx, req, remoteIp, "local", session);
        } catch (IllegalStateException rateOrPolicy) {
            recordAuthAudit("local", remoteIp, "local", rateOrPolicy.getMessage(), false);
            sendErrorJson(ctx, req, HttpResponseStatus.FORBIDDEN, "forbidden", rateOrPolicy.getMessage());
        } catch (IllegalArgumentException badCred) {
            recordAuthAudit("local", remoteIp, "local", badCred.getMessage(), false);
            sendErrorJson(ctx, req, HttpResponseStatus.UNAUTHORIZED, "unauthorized", badCred.getMessage());
        }
    }

    private void sendLoginSuccess(ChannelHandlerContext ctx, FullHttpRequest req, String remoteIp,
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

        String setCookie = AuthLayer.SESSION_COOKIE_NAME + "=" + session.token
            + "; Path=/; HttpOnly; SameSite=Lax; Max-Age=" + (7 * 24 * 3600);
        sendJson(ctx, req, HttpResponseStatus.OK, res, setCookie);
    }

    private void recordAuthAudit(String username, String remoteIp, String method, String reason, boolean ok) {
        AuditLogger al = auditLogger;
        if (al != null) {
            al.record("auth", username, remoteIp, "login." + method, username, reason, ok);
        }
    }

    private void handleLogout(ChannelHandlerContext ctx, FullHttpRequest req) {
        String sid = extractCookie(req, AuthLayer.SESSION_COOKIE_NAME);
        if (sid != null) {
            authLayer.logout(sid);
        }
        Map<String, Object> res = new LinkedHashMap<String, Object>();
        res.put("ok", Boolean.TRUE);
        String clearCookie = AuthLayer.SESSION_COOKIE_NAME + "=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0";
        sendJson(ctx, req, HttpResponseStatus.OK, res, clearCookie);
    }

    private void handleIcon(ChannelHandlerContext ctx, FullHttpRequest req, String query) {
        String key = queryParam(query, "key");
        if (key == null || key.isEmpty()) {
            sendEmpty(ctx, req, HttpResponseStatus.BAD_REQUEST);
            return;
        }
        AssetCacheService.CachedIcon icon = assetCache.getOrRequest(key);
        if (icon == null) {
            FullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.NO_CONTENT);
            resp.headers().set(HttpHeaders.Names.CACHE_CONTROL, "no-store, no-cache, must-revalidate");
            HttpHeaders.setContentLength(resp, 0);
            finishResponse(ctx, req, resp);
            return;
        }
        String inm = req.headers().get(HttpHeaders.Names.IF_NONE_MATCH);
        if (icon.etag.equals(inm)) {
            FullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.NOT_MODIFIED);
            resp.headers().set(HttpHeaders.Names.ETAG, icon.etag);
            resp.headers().set(HttpHeaders.Names.CACHE_CONTROL, "public, max-age=86400");
            finishResponse(ctx, req, resp);
            return;
        }
        FullHttpResponse resp = new DefaultFullHttpResponse(
            HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.wrappedBuffer(icon.png));
        resp.headers().set(HttpHeaders.Names.CONTENT_TYPE, "image/png");
        resp.headers().set(HttpHeaders.Names.ETAG, icon.etag);
        resp.headers().set(HttpHeaders.Names.CACHE_CONTROL, "public, max-age=86400");
        HttpHeaders.setContentLength(resp, icon.png.length);
        finishResponse(ctx, req, resp);
    }

    private void handleStatic(ChannelHandlerContext ctx, FullHttpRequest req, String rawPath) {
        String cleanPath = "/".equals(rawPath) ? "/index.html" : rawPath;
        if (cleanPath.contains("..") || cleanPath.contains("\\")) {
            sendEmpty(ctx, req, HttpResponseStatus.FORBIDDEN);
            return;
        }
        String acceptEnc = req.headers().get(HttpHeaders.Names.ACCEPT_ENCODING);
        boolean wantsGzip = acceptEnc != null && acceptEnc.toLowerCase().contains("gzip");

        CachedAsset asset = loadStatic(cleanPath, wantsGzip);
        if (asset == null && !cleanPath.contains(".")) {
            // SPA client-side route fallback to index.html
            cleanPath = "/index.html";
            asset = loadStatic(cleanPath, wantsGzip);
        }
        if (asset == null) {
            sendEmpty(ctx, req, HttpResponseStatus.NOT_FOUND);
            return;
        }

        String inm = req.headers().get(HttpHeaders.Names.IF_NONE_MATCH);
        if (asset.etag.equals(inm)) {
            FullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.NOT_MODIFIED);
            resp.headers().set(HttpHeaders.Names.ETAG, asset.etag);
            finishResponse(ctx, req, resp);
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
        finishResponse(ctx, req, resp);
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
                CachedAsset a = new CachedAsset(gz, "\"" + shortHash(gz) + "\"", true);
                staticCache.put(cacheKey, a);
                return a;
            }
        }
        byte[] raw = readClasspath(STATIC_ROOT + path);
        if (raw == null) {
            return null;
        }
        CachedAsset a = new CachedAsset(raw, "\"" + shortHash(raw) + "\"", false);
        staticCache.put(cacheKey, a);
        return a;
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

    private static void sendErrorJson(ChannelHandlerContext ctx, FullHttpRequest req, HttpResponseStatus status,
        String code, String msg) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("ok", Boolean.FALSE);
        m.put("code", code);
        m.put("message", msg);
        sendJson(ctx, req, status, m, null);
    }

    private static void sendJson(ChannelHandlerContext ctx, FullHttpRequest req, HttpResponseStatus status,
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
        finishResponse(ctx, req, resp);
    }

    private static void sendEmpty(ChannelHandlerContext ctx, FullHttpRequest req, HttpResponseStatus status) {
        FullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status);
        HttpHeaders.setContentLength(resp, 0);
        finishResponse(ctx, req, resp);
    }

    private static void finishResponse(ChannelHandlerContext ctx, FullHttpRequest req, FullHttpResponse resp) {
        applySecurityHeaders(resp);
        boolean keepAlive = HttpHeaders.isKeepAlive(req);
        if (keepAlive) {
            resp.headers().set(HttpHeaders.Names.CONNECTION, HttpHeaders.Values.KEEP_ALIVE);
            ctx.writeAndFlush(resp);
        } else {
            ctx.writeAndFlush(resp).addListener(ChannelFutureListener.CLOSE);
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

    private static String getStr(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : null;
    }

    private static String shortHash(byte[] data) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i] & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(java.util.Arrays.hashCode(data));
        }
    }
}
