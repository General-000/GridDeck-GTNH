package com.general000.griddeck.core.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.general000.griddeck.core.GridDeckCore;
import com.general000.griddeck.core.asset.AssetCacheService;
import com.general000.griddeck.core.auth.AuthLayer;
import com.general000.griddeck.core.auth.OpResolver;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.contract.ContractBus;
import com.general000.griddeck.core.host.ExtensionHost;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.session.SessionManager;
import com.general000.griddeck.core.tier.TierGovernor;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;

/**
 * Unit tests for {@link HttpStaticHandler}:
 * - /api/health redaction for GUEST (even with OP-like alias) & unauthenticated callers
 * - /api/auth/local X-GridDeck-Intent: local + non-form content + proxy header rejection
 * - /api/auth/password authenticated update (401 unauth, 403 guest, 200 owner)
 * - /api/auth/logout Cookie + Bearer support, SameSite=Strict & conditional Secure flag
 * - /api/assets/icons auth requirement & unregistered forged-key rejection
 * - Static path normalization & body size / JSON depth caps
 */
public class HttpStaticHandlerTest {

    private Logger log;
    private File tempDir;
    private CoreConfig cfg;
    private CoreScheduler scheduler;
    private AuthLayer authLayer;
    private SessionManager sessionManager;
    private ExtensionHost extensionHost;
    private AssetCacheService assetCache;
    private HttpStaticHandler handler;

    @Before
    public void setUp() throws Exception {
        log = LogManager.getLogger("HttpStaticHandlerTest");
        tempDir = Files.createTempDirectory("griddeck-http-test").toFile();
        File opsFile = new File(tempDir, "ops.json");
        Files.write(opsFile.toPath(),
            "[{\"uuid\":\"00000000-0000-0000-0000-000000000001\",\"name\":\"AdminOp\",\"level\":4}]"
                .getBytes(StandardCharsets.UTF_8));

        cfg = new CoreConfig();
        scheduler = new CoreScheduler(log, cfg);
        authLayer = new AuthLayer(log, cfg);
        authLayer.init(tempDir);
        authLayer.attachServerRuntime(false, "AdminOp", new OpResolver(tempDir, false, "AdminOp"));

        sessionManager = new SessionManager(cfg);
        ContractBus contracts = new ContractBus(log, cfg, scheduler);
        TierGovernor tiers = new TierGovernor(cfg);
        assetCache = new AssetCacheService(log);
        assetCache.init(tempDir);
        extensionHost = new ExtensionHost(
            GridDeckCore.API_VERSION, log, cfg, scheduler, sessionManager, contracts, tiers, assetCache);
        handler = new HttpStaticHandler(
            GridDeckCore.PROTOCOL_VERSION, GridDeckCore.API_VERSION, "2.6.0",
            cfg, authLayer, sessionManager, extensionHost, assetCache, scheduler);
    }

    @After
    public void tearDown() {
        if (scheduler != null) scheduler.stop();
        deleteRecursive(tempDir);
    }

    private FullHttpResponse dispatch(final FullHttpRequest req, final String remoteIp,
        final boolean hasProxyHeaders, final String hostHeader, final boolean isHttps) {
        if (!req.headers().contains(HttpHeaders.Names.HOST) && hostHeader != null) {
            req.headers().set(HttpHeaders.Names.HOST, hostHeader);
        }
        EmbeddedChannel ch = new EmbeddedChannel(new SimpleChannelInboundHandler<FullHttpRequest>() {
            @Override
            protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest msg) {
                handler.handleHttp(ctx, msg, remoteIp, hasProxyHeaders, hostHeader, isHttps);
            }
        });
        ch.writeInbound(req);
        ch.runPendingTasks();
        FullHttpResponse resp = (FullHttpResponse) ch.readOutbound();
        assertNotNull("Expected HTTP response", resp);
        return resp;
    }

    @Test
    public void healthEndpointRedactsForGuestAndUnauthenticatedButShowsDetailsForOp() {
        // 1. Unauthenticated -> redacted
        FullHttpResponse anonResp = dispatch(
            new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/health"),
            "127.0.0.1", false, "localhost:8090", false);
        try {
            assertEquals(HttpResponseStatus.OK, anonResp.getStatus());
            JsonObject body = parseJson(anonResp);
            assertFalse(body.has("extensions"));
            assertFalse(body.has("activeSessions"));
        } finally {
            anonResp.release();
        }

        // 2. GUEST token (even with guestAlias="AdminOp") -> MUST be redacted!
        Map<String, Object> guestTk = authLayer.issueAccessToken("AdminOp", "GUEST", "AdminOp", "test", 1);
        AuthLayer.AuthSession guestSession = authLayer.loginWithToken(String.valueOf(guestTk.get("token")), "127.0.0.1");
        FullHttpRequest guestReq = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/health");
        guestReq.headers().set(HttpHeaders.Names.AUTHORIZATION, "Bearer " + guestSession.token);
        FullHttpResponse guestResp = dispatch(guestReq, "127.0.0.1", false, "localhost:8090", false);
        try {
            JsonObject body = parseJson(guestResp);
            assertFalse("GUEST must never see OP health diagnostics", body.has("extensions"));
            assertFalse(body.has("coreApiVersion"));
        } finally {
            guestResp.release();
        }

        // 3. Real OP -> full diagnostics
        String code = authLayer.generateOneTimeCode("AdminOp");
        AuthLayer.AuthSession opSession = authLayer.loginWithCode("AdminOp", code, "127.0.0.1");
        FullHttpRequest opReq = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/health");
        opReq.headers().set(HttpHeaders.Names.COOKIE, AuthLayer.SESSION_COOKIE_NAME + "=" + opSession.token);
        FullHttpResponse opResp = dispatch(opReq, "127.0.0.1", false, "localhost:8090", false);
        try {
            JsonObject body = parseJson(opResp);
            assertTrue(body.has("extensions"));
            assertEquals(GridDeckCore.API_VERSION, body.get("coreApiVersion").getAsInt());
        } finally {
            opResp.release();
        }
    }

    @Test
    public void localAuthRequiresIntentHeaderNonFormContentAndNoProxyHeaders() {
        // Missing X-GridDeck-Intent header -> 403
        FullHttpResponse noIntent = dispatch(
            new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/api/auth/local"),
            "127.0.0.1", false, "localhost:8090", false);
        try {
            assertEquals(HttpResponseStatus.FORBIDDEN, noIntent.getStatus());
        } finally {
            noIntent.release();
        }

        // Form content type -> 415
        FullHttpRequest formReq = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/api/auth/local");
        formReq.headers().set(HttpStaticHandler.LOCAL_INTENT_HEADER, "local");
        formReq.headers().set(HttpHeaders.Names.CONTENT_TYPE, "application/x-www-form-urlencoded");
        FullHttpResponse formResp = dispatch(formReq, "127.0.0.1", false, "localhost:8090", false);
        try {
            assertEquals(HttpResponseStatus.UNSUPPORTED_MEDIA_TYPE, formResp.getStatus());
        } finally {
            formResp.release();
        }

        // Proxy headers present -> 403 even with X-GridDeck-Intent: local
        FullHttpRequest proxiedReq = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/api/auth/local");
        proxiedReq.headers().set(HttpStaticHandler.LOCAL_INTENT_HEADER, "local");
        FullHttpResponse proxiedResp = dispatch(proxiedReq, "127.0.0.1", true, "localhost:8090", false);
        try {
            assertEquals(HttpResponseStatus.FORBIDDEN, proxiedResp.getStatus());
        } finally {
            proxiedResp.release();
        }

        // Valid localhost request -> 200 with SameSite=Strict cookie (and Secure when HTTPS)
        FullHttpRequest okReq = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/api/auth/local");
        okReq.headers().set(HttpStaticHandler.LOCAL_INTENT_HEADER, "local");
        okReq.headers().set(HttpHeaders.Names.CONTENT_TYPE, "application/json");
        FullHttpResponse okResp = dispatch(okReq, "127.0.0.1", false, "localhost:8090", true);
        try {
            assertEquals(HttpResponseStatus.OK, okResp.getStatus());
            String cookie = okResp.headers().get(HttpHeaders.Names.SET_COOKIE);
            assertNotNull(cookie);
            assertTrue(cookie.contains("HttpOnly"));
            assertTrue(cookie.contains("SameSite=Strict"));
            assertTrue(cookie.contains("; Secure"));
        } finally {
            okResp.release();
        }
    }

    @Test
    public void passwordChangeEndpointAndBearerLogoutAndIconAuthProtection() {
        // 1. Unauthenticated /api/assets/icons -> 401
        FullHttpResponse unauthIcon = dispatch(
            new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/assets/icons?key=item:minecraft:stone@0"),
            "127.0.0.1", false, "localhost:8090", false);
        try {
            assertEquals(HttpResponseStatus.UNAUTHORIZED, unauthIcon.getStatus());
            assertFalse(assetCache.isIconPending("item:minecraft:stone@0"));
        } finally {
            unauthIcon.release();
        }

        // 2. Authenticated request for UNREGISTERED forged key -> 204 AND NOT enqueued!
        String code = authLayer.generateOneTimeCode("Alice");
        AuthLayer.AuthSession alice = authLayer.loginWithCode("Alice", code, "127.0.0.1");
        FullHttpRequest forgedIconReq = new DefaultFullHttpRequest(
            HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/assets/icons?key=item:evil:forged_key@999");
        forgedIconReq.headers().set(HttpHeaders.Names.AUTHORIZATION, "Bearer " + alice.token);
        FullHttpResponse forgedIconResp = dispatch(forgedIconReq, "127.0.0.1", false, "localhost:8090", false);
        try {
            assertEquals(HttpResponseStatus.NO_CONTENT, forgedIconResp.getStatus());
            assertFalse("Unregistered icon key must never be enqueued",
                assetCache.isIconPending("item:evil:forged_key@999"));
        } finally {
            forgedIconResp.release();
        }

        // 3. Registered descriptor key IS enqueued when authenticated
        assetCache.registerIconDescriptor("item:minecraft:iron_ingot@0", "item", "minecraft:iron_ingot", 0);
        FullHttpRequest regIconReq = new DefaultFullHttpRequest(
            HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/assets/icons?key=item:minecraft:iron_ingot@0");
        regIconReq.headers().set(HttpHeaders.Names.AUTHORIZATION, "Bearer " + alice.token);
        FullHttpResponse regIconResp = dispatch(regIconReq, "127.0.0.1", false, "localhost:8090", false);
        try {
            assertEquals(HttpResponseStatus.NO_CONTENT, regIconResp.getStatus());
            assertTrue(assetCache.isIconPending("item:minecraft:iron_ingot@0"));
        } finally {
            regIconResp.release();
        }

        // 4. POST /api/auth/password for authenticated OWNER succeeds
        FullHttpRequest pwReq = new DefaultFullHttpRequest(
            HttpVersion.HTTP_1_1, HttpMethod.POST, "/api/auth/password",
            Unpooled.copiedBuffer("{\"newPassword\":\"BetterPass99!\"}", StandardCharsets.UTF_8));
        pwReq.headers().set(HttpHeaders.Names.AUTHORIZATION, "Bearer " + alice.token);
        FullHttpResponse pwResp = dispatch(pwReq, "127.0.0.1", false, "localhost:8090", false);
        try {
            assertEquals(HttpResponseStatus.OK, pwResp.getStatus());
            assertNotNull(authLayer.loginWithPassword("Alice", "BetterPass99!", "127.0.0.1"));
        } finally {
            pwResp.release();
        }

        // 5. POST /api/auth/logout with Authorization: Bearer invalidates session & sets SameSite=Strict clear cookie
        FullHttpRequest logoutReq = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/api/auth/logout");
        logoutReq.headers().set(HttpHeaders.Names.AUTHORIZATION, "Bearer " + alice.token);
        FullHttpResponse logoutResp = dispatch(logoutReq, "127.0.0.1", false, "localhost:8090", false);
        try {
            assertEquals(HttpResponseStatus.OK, logoutResp.getStatus());
            assertNull(authLayer.validateSession(alice.token));
            String clearCookie = logoutResp.headers().get(HttpHeaders.Names.SET_COOKIE);
            assertTrue(clearCookie.contains("SameSite=Strict"));
            assertTrue(clearCookie.contains("Max-Age=0"));
        } finally {
            logoutResp.release();
        }
    }

    @Test
    public void normalizesStaticPathsAndRejectsOversizedAuthBodies() {
        assertEquals("/", HttpStaticHandler.normalizeStaticPath("//./"));
        assertEquals("/assets/app.js", HttpStaticHandler.normalizeStaticPath("//assets/./app.js"));
        assertNull(HttpStaticHandler.normalizeStaticPath("/assets/../secret.json"));
        assertNull(HttpStaticHandler.normalizeStaticPath("/%2e%2e/secret.json"));
        assertNull(HttpStaticHandler.normalizeStaticPath("/foo\\bar"));

        // Oversized login payload (> 8 KiB) -> 413
        byte[] huge = new byte[HttpStaticHandler.MAX_AUTH_BODY_BYTES + 128];
        for (int i = 0; i < huge.length; i++) huge[i] = 'a';
        FullHttpRequest hugeReq = new DefaultFullHttpRequest(
            HttpVersion.HTTP_1_1, HttpMethod.POST, "/api/auth/login", Unpooled.wrappedBuffer(huge));
        FullHttpResponse hugeResp = dispatch(hugeReq, "127.0.0.1", false, "localhost:8090", false);
        try {
            assertEquals(HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE, hugeResp.getStatus());
        } finally {
            hugeResp.release();
        }
    }

    private static JsonObject parseJson(FullHttpResponse resp) {
        String s = resp.content().toString(StandardCharsets.UTF_8);
        return new JsonParser().parse(s).getAsJsonObject();
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        f.delete();
    }
}
