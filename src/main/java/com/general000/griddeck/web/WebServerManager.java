package com.general000.griddeck.web;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import com.general000.griddeck.GridDeckConfig;
import com.general000.griddeck.GridDeckMod;
import com.general000.griddeck.Tags;
import com.general000.griddeck.ae.AeCraftTreeService;
import com.general000.griddeck.ae.AeCraftingService;
import com.general000.griddeck.ae.AeInterfaceService;
import com.general000.griddeck.ae.AeTopologyService;
import com.general000.griddeck.ae.BridgeRegistry;
import com.general000.griddeck.ae.MetricsHistoryStore;
import com.general000.griddeck.ae.NetworkSnapshot;
import com.general000.griddeck.ae.OrderHistoryStore;
import com.general000.griddeck.auth.AuthManager;
import com.general000.griddeck.icon.IconCache;
import com.general000.griddeck.tile.TileAeBridge;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

/**
 * Embedded lightweight JDK HTTP server serving both the bundled WebAE SPA and REST API.
 */
public final class WebServerManager {

    private static final Gson GSON = new GsonBuilder().serializeNulls().create();
    private static final String STATIC_ROOT = "/assets/griddeck/web";
    private static final String COOKIE_NAME = "griddeck_session";

    private static HttpServer server;
    private static ExecutorService executor;
    private static String activeHost;
    private static int activePort;

    private WebServerManager() {}

    public static synchronized void start() {
        stop();
        if (!GridDeckConfig.webEnabled) {
            GridDeckMod.LOG.info("GridDeck WebAE server is disabled in config.");
            return;
        }
        String host = GridDeckConfig.bindHost != null && !GridDeckConfig.bindHost.trim().isEmpty()
            ? GridDeckConfig.bindHost.trim()
            : "127.0.0.1";
        int port = GridDeckConfig.port;
        try {
            InetSocketAddress addr = new InetSocketAddress(host, port);
            server = HttpServer.create(addr, 32);
            executor = Executors.newFixedThreadPool(16, new ThreadFactory() {

                private int count = 1;

                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "GridDeck-HTTP-" + (count++));
                    t.setDaemon(true);
                    return t;
                }
            });
            server.setExecutor(executor);
            server.createContext("/api/", new ApiHandler());
            server.createContext("/", new StaticHandler());
            SseBroadcaster.start();
            server.start();
            activeHost = host;
            activePort = port;
            GridDeckMod.LOG.info("GridDeck WebAE console started on http://{}:{}", host, Integer.valueOf(port));
        } catch (Exception e) {
            GridDeckMod.LOG.error("Failed to start GridDeck HTTP server on " + host + ":" + port, e);
            stop();
        }
    }

    public static synchronized void stop() {
        SseBroadcaster.stop();
        if (server != null) {
            try {
                server.stop(0);
            } catch (Throwable ignored) {}
            server = null;
        }
        if (executor != null) {
            try {
                executor.shutdownNow();
            } catch (Throwable ignored) {}
            executor = null;
        }
        activeHost = null;
        activePort = 0;
    }

    public static synchronized boolean isRunning() {
        return server != null;
    }

    public static synchronized String getBoundAddress() {
        return server != null ? (activeHost + ":" + activePort) : "stopped";
    }

    private static final class ApiHandler implements HttpHandler {

        @Override
        public void handle(HttpExchange ex) throws IOException {
            boolean keepOpen = false;
            try {
                String method = ex.getRequestMethod().toUpperCase(Locale.ROOT);
                String path = ex.getRequestURI().getPath();
                if (path.endsWith("/") && path.length() > 1) {
                    path = path.substring(0, path.length() - 1);
                }
                String remoteIp = getRemoteIp(ex);

                // CORS preflight support for local dev
                if ("OPTIONS".equals(method)) {
                    addSecurityHeaders(ex);
                    ex.sendResponseHeaders(204, -1);
                    return;
                }

                // Public auth endpoints
                if ("GET".equals(method) && "/api/auth/me".equals(path)) {
                    handleAuthMe(ex, remoteIp);
                    return;
                }
                if ("POST".equals(method) && "/api/auth/login".equals(path)) {
                    handleLogin(ex, remoteIp);
                    return;
                }
                if ("POST".equals(method) && "/api/auth/logout".equals(path)) {
                    handleLogout(ex);
                    return;
                }

                // Protected endpoints require a valid session (or loopback auto-session when enabled)
                AuthManager.Session session = resolveSession(ex, remoteIp);
                if (session == null) {
                    sendError(ex, 401, "未登录，请先使用游戏内登录码或密码登录");
                    return;
                }

                if ("GET".equals(method) && "/api/events".equals(path)) {
                    SseBroadcaster.subscribe(ex);
                    keepOpen = true;
                    return;
                }

                if ("GET".equals(method) && "/api/icons".equals(path)) {
                    handleIcon(ex);
                    return;
                }

                if ("GET".equals(method) && "/api/bridges".equals(path)) {
                    Map<String, Object> resp = new HashMap<String, Object>();
                    resp.put("ok", Boolean.TRUE);
                    resp.put("version", Tags.VERSION);
                    resp.put("bridges", BridgeRegistry.listSummaries());
                    sendJson(ex, 200, resp);
                    return;
                }

                // Bridge-scoped routes: /api/bridges/{id}/...
                if (path.startsWith("/api/bridges/")) {
                    String rest = path.substring("/api/bridges/".length());
                    String[] parts = rest.split("/");
                    if (parts.length < 2) {
                        sendError(ex, 404, "无效接口路径");
                        return;
                    }
                    String bridgeId = URLDecoder.decode(parts[0], "UTF-8");
                    String sub = parts[1];

                    if ("GET".equals(method) && "overview".equals(sub)) {
                        handleBridgeOverview(ex, bridgeId);
                        return;
                    }
                    if ("GET".equals(method) && "storage".equals(sub)) {
                        handleBridgeStorage(ex, bridgeId);
                        return;
                    }
                    if ("GET".equals(method) && "history".equals(sub)) {
                        handleBridgeHistory(ex, bridgeId);
                        return;
                    }
                    if ("GET".equals(method) && "topology".equals(sub)) {
                        handleBridgeTopology(ex, bridgeId);
                        return;
                    }
                    if ("GET".equals(method) && "interfaces".equals(sub)) {
                        handleBridgeInterfaces(ex, bridgeId);
                        return;
                    }
                    if ("GET".equals(method) && "orders".equals(sub)) {
                        handleBridgeOrders(ex, bridgeId);
                        return;
                    }
                    if ("GET".equals(method) && "craft".equals(sub) && parts.length == 3 && "tree".equals(parts[2])) {
                        handleCraftTree(ex, bridgeId);
                        return;
                    }
                    if ("POST".equals(method) && "rename".equals(sub)) {
                        handleBridgeRename(ex, bridgeId);
                        return;
                    }
                    if ("POST".equals(method) && "craft".equals(sub) && parts.length == 3) {
                        if ("simulate".equals(parts[2])) {
                            handleCraftSimulate(ex, bridgeId);
                            return;
                        }
                        if ("submit".equals(parts[2])) {
                            handleCraftSubmit(ex, bridgeId, session.username);
                            return;
                        }
                    }
                    if ("POST".equals(method) && "cpus".equals(sub) && parts.length == 4) {
                        int cpuIndex = parseIntSafe(parts[2], -1);
                        if ("cancel".equals(parts[3])) {
                            handleCpuCancel(ex, bridgeId, cpuIndex);
                            return;
                        }
                        if ("suspend".equals(parts[3])) {
                            handleCpuSuspend(ex, bridgeId, cpuIndex);
                            return;
                        }
                    }
                }

                sendError(ex, 404, "接口不存在: " + path);
            } catch (IllegalArgumentException e) {
                sendError(ex, 400, e.getMessage());
            } catch (IllegalStateException e) {
                sendError(ex, 409, e.getMessage());
            } catch (Throwable t) {
                GridDeckMod.LOG.warn("GridDeck API error", t);
                sendError(ex, 500, "服务端内部错误: " + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName()));
            } finally {
                if (!keepOpen) {
                    ex.close();
                }
            }
        }
    }

    private static void handleAuthMe(HttpExchange ex, String remoteIp) throws IOException {
        AuthManager.Session session = resolveSession(ex, remoteIp);
        boolean localNoAuth = GridDeckConfig.allowLocalNoAuth && AuthManager.isLoopback(remoteIp);
        Map<String, Object> resp = new HashMap<String, Object>();
        resp.put("ok", Boolean.TRUE);
        resp.put("authenticated", Boolean.valueOf(session != null));
        resp.put("username", session != null ? session.username : null);
        resp.put("allowLocalNoAuth", Boolean.valueOf(localNoAuth));
        resp.put("version", Tags.VERSION);
        sendJson(ex, 200, resp);
    }

    private static void handleLogin(HttpExchange ex, String remoteIp) throws IOException {
        JsonObject body = readJsonBody(ex);
        boolean local = body.has("local") && body.get("local").getAsBoolean();
        AuthManager.Session session;
        if (local) {
            session = AuthManager.loginLocalDirect(remoteIp);
        } else {
            String username = getStr(body, "username");
            String code = getStr(body, "code");
            String password = getStr(body, "password");
            if (username.isEmpty()) {
                throw new IllegalArgumentException("请输入游戏内玩家名");
            }
            if (!code.isEmpty()) {
                session = AuthManager.loginWithCode(username, code, remoteIp);
            } else if (!password.isEmpty()) {
                session = AuthManager.loginWithPassword(username, password, remoteIp);
            } else {
                throw new IllegalArgumentException("请输入一次性登录码或密码");
            }
        }

        ex.getResponseHeaders().add(
            "Set-Cookie",
            COOKIE_NAME + "=" + session.token + "; Path=/; HttpOnly; SameSite=Lax; Max-Age=604800");
        Map<String, Object> resp = new HashMap<String, Object>();
        resp.put("ok", Boolean.TRUE);
        resp.put("username", session.username);
        resp.put("token", session.token);
        sendJson(ex, 200, resp);
    }

    private static void handleLogout(HttpExchange ex) throws IOException {
        String token = extractToken(ex);
        AuthManager.logout(token);
        ex.getResponseHeaders().add("Set-Cookie", COOKIE_NAME + "=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0");
        Map<String, Object> resp = new HashMap<String, Object>();
        resp.put("ok", Boolean.TRUE);
        sendJson(ex, 200, resp);
    }

    private static void handleBridgeOverview(HttpExchange ex, String bridgeId) throws IOException {
        NetworkSnapshot.BridgeData data = BridgeRegistry.getSnapshot(bridgeId);
        if (data == null) {
            sendError(ex, 404, "未找到该 AE 网络中枢（可能所在区块未加载）");
            return;
        }
        Map<String, Object> resp = new HashMap<String, Object>();
        resp.put("ok", Boolean.TRUE);
        resp.put("summary", data.summary);
        resp.put("cpus", data.cpus);
        resp.put("terminals", data.terminals);
        sendJson(ex, 200, resp);
    }

    private static void handleBridgeStorage(HttpExchange ex, String bridgeId) throws IOException {
        NetworkSnapshot.BridgeData data = BridgeRegistry.getSnapshot(bridgeId);
        if (data == null) {
            sendError(ex, 404, "未找到该 AE 网络中枢");
            return;
        }
        Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
        String kind = q.getOrDefault("kind", "all").toLowerCase(Locale.ROOT);
        String filter = q.getOrDefault("filter", "all").toLowerCase(Locale.ROOT);
        String search = q.getOrDefault("q", "").trim().toLowerCase(Locale.ROOT);
        String sort = q.getOrDefault("sort", "count").toLowerCase(Locale.ROOT);
        final boolean asc = "asc".equalsIgnoreCase(q.getOrDefault("order", "desc"));
        int page = Math.max(1, parseIntSafe(q.get("page"), 1));
        int pageSize = Math.min(2000, Math.max(10, parseIntSafe(q.get("pageSize"), 200)));

        List<NetworkSnapshot.StackEntry> pool = new ArrayList<NetworkSnapshot.StackEntry>();
        if ("all".equals(kind) || "item".equals(kind)) {
            pool.addAll(data.items);
        }
        if ("all".equals(kind) || "fluid".equals(kind)) {
            pool.addAll(data.fluids);
        }

        List<NetworkSnapshot.StackEntry> filtered = new ArrayList<NetworkSnapshot.StackEntry>(pool.size());
        for (NetworkSnapshot.StackEntry e : pool) {
            if ("stored".equals(filter) && e.count <= 0) {
                continue;
            }
            if ("craftable".equals(filter) && !e.craftable) {
                continue;
            }
            if (!search.isEmpty()) {
                boolean match = containsIgnoreCase(e.displayName, search)
                    || containsIgnoreCase(e.regName, search)
                    || containsIgnoreCase(e.modId, search);
                if (!match) {
                    continue;
                }
            }
            filtered.add(e);
        }

        final boolean sortByName = "name".equals(sort);
        Collections.sort(filtered, new Comparator<NetworkSnapshot.StackEntry>() {

            @Override
            public int compare(NetworkSnapshot.StackEntry a, NetworkSnapshot.StackEntry b) {
                int c;
                if (sortByName) {
                    String na = a.displayName != null ? a.displayName : "";
                    String nb = b.displayName != null ? b.displayName : "";
                    c = na.compareToIgnoreCase(nb);
                } else {
                    c = Long.compare(a.count, b.count);
                    if (c == 0) {
                        String na = a.displayName != null ? a.displayName : "";
                        String nb = b.displayName != null ? b.displayName : "";
                        c = na.compareToIgnoreCase(nb);
                    }
                }
                return asc ? c : -c;
            }
        });

        int total = filtered.size();
        int from = Math.min(total, (page - 1) * pageSize);
        int to = Math.min(total, from + pageSize);
        List<NetworkSnapshot.StackEntry> slice = filtered.subList(from, to);

        Map<String, Object> resp = new HashMap<String, Object>();
        resp.put("ok", Boolean.TRUE);
        resp.put("total", Integer.valueOf(total));
        resp.put("page", Integer.valueOf(page));
        resp.put("pageSize", Integer.valueOf(pageSize));
        resp.put("entries", slice);
        sendJson(ex, 200, resp);
    }

    private static void handleIcon(HttpExchange ex) throws IOException {
        Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
        String key = q.get("key");
        byte[] png = IconCache.getOrRequest(key);
        addSecurityHeaders(ex);
        if (png == null) {
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.sendResponseHeaders(204, -1);
            return;
        }
        ex.getResponseHeaders().set("Content-Type", "image/png");
        ex.getResponseHeaders().set("Cache-Control", "public, max-age=86400");
        ex.sendResponseHeaders(200, png.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(png);
        }
    }

    private static void handleBridgeHistory(HttpExchange ex, String bridgeId) throws IOException {
        Map<String, Object> resp = new HashMap<String, Object>();
        resp.put("ok", Boolean.TRUE);
        resp.put("points", MetricsHistoryStore.getSeries(bridgeId));
        sendJson(ex, 200, resp);
    }

    private static void handleBridgeTopology(HttpExchange ex, String bridgeId) throws Exception {
        AeTopologyService.TopologyReport report = AeTopologyService.inspect(bridgeId);
        sendJson(ex, 200, report);
    }

    private static void handleBridgeInterfaces(HttpExchange ex, String bridgeId) throws Exception {
        AeInterfaceService.InterfaceReport report = AeInterfaceService.inspect(bridgeId);
        sendJson(ex, 200, report);
    }

    private static void handleBridgeOrders(HttpExchange ex, String bridgeId) throws IOException {
        Map<String, Object> resp = new HashMap<String, Object>();
        resp.put("ok", Boolean.TRUE);
        resp.put("orders", OrderHistoryStore.listForBridge(bridgeId, 50));
        sendJson(ex, 200, resp);
    }

    private static void handleCraftTree(HttpExchange ex, String bridgeId) throws Exception {
        Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
        String key = q.get("key");
        long amount = 1L;
        try {
            amount = Long.parseLong(q.getOrDefault("amount", "1"));
        } catch (NumberFormatException ignored) {}
        AeCraftTreeService.TreeResponse tree = AeCraftTreeService.buildTree(bridgeId, key, amount);
        sendJson(ex, 200, tree);
    }

    private static void handleBridgeRename(HttpExchange ex, final String bridgeId) throws Exception {
        JsonObject body = readJsonBody(ex);
        final String newName = getStr(body, "name");
        if (newName.isEmpty() || newName.length() > 48) {
            throw new IllegalArgumentException("网络名称长度须在 1~48 个字符之间");
        }
        String saved = BridgeRegistry.callOnServerThread(new Callable<String>() {

            @Override
            public String call() {
                TileAeBridge bridge = BridgeRegistry.getBridge(bridgeId);
                if (bridge == null) {
                    throw new IllegalStateException("未找到该 AE 网络中枢");
                }
                bridge.setCustomName(newName);
                BridgeRegistry.refreshBridgeNow(bridge);
                return bridge.getDisplayName();
            }
        }, 5);
        Map<String, Object> resp = new HashMap<String, Object>();
        resp.put("ok", Boolean.TRUE);
        resp.put("name", saved);
        sendJson(ex, 200, resp);
    }

    private static void handleCraftSimulate(HttpExchange ex, String bridgeId) throws IOException {
        JsonObject body = readJsonBody(ex);
        String key = getStr(body, "key");
        long amount = body.has("amount") ? body.get("amount").getAsLong() : 0L;
        boolean ignoreMissing = body.has("ignoreMissing") && body.get("ignoreMissing").getAsBoolean();
        boolean liteMode = body.has("liteMode") && body.get("liteMode").getAsBoolean();
        NetworkSnapshot.CraftSimResult sim = AeCraftingService.simulate(bridgeId, key, amount, ignoreMissing, liteMode);
        sendJson(ex, sim.ok ? 200 : 400, sim);
    }

    private static void handleCraftSubmit(HttpExchange ex, String bridgeId, String username) throws Exception {
        JsonObject body = readJsonBody(ex);
        String simId = getStr(body, "simId");
        Integer cpuIndex = (body.has("cpuIndex") && !body.get("cpuIndex").isJsonNull())
            ? Integer.valueOf(body.get("cpuIndex").getAsInt())
            : null;
        String craftId = AeCraftingService.submit(bridgeId, simId, cpuIndex, username);
        Map<String, Object> resp = new HashMap<String, Object>();
        resp.put("ok", Boolean.TRUE);
        resp.put("craftingId", craftId);
        sendJson(ex, 200, resp);
    }

    private static void handleCpuCancel(HttpExchange ex, String bridgeId, int cpuIndex) throws Exception {
        AeCraftingService.cancelCpu(bridgeId, cpuIndex);
        Map<String, Object> resp = new HashMap<String, Object>();
        resp.put("ok", Boolean.TRUE);
        sendJson(ex, 200, resp);
    }

    private static void handleCpuSuspend(HttpExchange ex, String bridgeId, int cpuIndex) throws Exception {
        boolean suspended = AeCraftingService.toggleSuspendCpu(bridgeId, cpuIndex);
        Map<String, Object> resp = new HashMap<String, Object>();
        resp.put("ok", Boolean.TRUE);
        resp.put("suspended", Boolean.valueOf(suspended));
        sendJson(ex, 200, resp);
    }

    private static final class StaticHandler implements HttpHandler {

        @Override
        public void handle(HttpExchange ex) throws IOException {
            try {
                if (!"GET".equalsIgnoreCase(ex.getRequestMethod()) && !"HEAD".equalsIgnoreCase(ex.getRequestMethod())) {
                    sendError(ex, 405, "Method Not Allowed");
                    return;
                }
                String reqPath = ex.getRequestURI().getPath();
                if (reqPath == null || "/".equals(reqPath) || reqPath.isEmpty()) {
                    reqPath = "/index.html";
                }
                if (reqPath.contains("..")) {
                    sendError(ex, 400, "Invalid path");
                    return;
                }
                byte[] content = loadClasspathAsset(STATIC_ROOT + reqPath);
                String servedPath = reqPath;
                if (content == null && !reqPath.contains(".")) {
                    content = loadClasspathAsset(STATIC_ROOT + "/index.html");
                    servedPath = "/index.html";
                }
                if (content == null) {
                    sendError(ex, 404, "Not Found");
                    return;
                }
                addSecurityHeaders(ex);
                ex.getResponseHeaders().set("Content-Type", contentTypeFor(servedPath));
                if (servedPath.startsWith("/assets/")) {
                    ex.getResponseHeaders().set("Cache-Control", "public, max-age=31536000, immutable");
                } else {
                    ex.getResponseHeaders().set("Cache-Control", "no-cache");
                }
                if ("HEAD".equalsIgnoreCase(ex.getRequestMethod())) {
                    ex.sendResponseHeaders(200, -1);
                } else {
                    ex.sendResponseHeaders(200, content.length);
                    try (OutputStream os = ex.getResponseBody()) {
                        os.write(content);
                    }
                }
            } finally {
                ex.close();
            }
        }
    }

    private static AuthManager.Session resolveSession(HttpExchange ex, String remoteIp) {
        String token = extractToken(ex);
        AuthManager.Session s = AuthManager.validateSession(token);
        if (s != null) {
            return s;
        }
        // Seamless local singleplayer experience when listening/accessed from loopback
        if (GridDeckConfig.allowLocalNoAuth && AuthManager.isLoopback(remoteIp)) {
            return new AuthManager.Session("local", "本地玩家", Long.MAX_VALUE);
        }
        return null;
    }

    private static String extractToken(HttpExchange ex) {
        Headers headers = ex.getRequestHeaders();
        String auth = headers.getFirst("Authorization");
        if (auth != null && auth.startsWith("Bearer ")) {
            return auth.substring(7).trim();
        }
        List<String> cookies = headers.get("Cookie");
        if (cookies != null) {
            for (String header : cookies) {
                String[] parts = header.split(";");
                for (String p : parts) {
                    String trimmed = p.trim();
                    if (trimmed.startsWith(COOKIE_NAME + "=")) {
                        return trimmed.substring((COOKIE_NAME + "=").length()).trim();
                    }
                }
            }
        }
        return null;
    }

    private static String getRemoteIp(HttpExchange ex) {
        InetSocketAddress remote = ex.getRemoteAddress();
        if (remote == null || remote.getAddress() == null) {
            return "";
        }
        return remote.getAddress().getHostAddress();
    }

    private static JsonObject readJsonBody(HttpExchange ex) throws IOException {
        byte[] bytes = readLimitedBytes(ex.getRequestBody(), 65536);
        String text = new String(bytes, StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) {
            return new JsonObject();
        }
        return new JsonParser().parse(text).getAsJsonObject();
    }

    private static byte[] readLimitedBytes(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                throw new IllegalArgumentException("请求体过大");
            }
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private static byte[] loadClasspathAsset(String resourcePath) {
        try (InputStream in = WebServerManager.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                return null;
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    private static String contentTypeFor(String path) {
        String p = path.toLowerCase(Locale.ROOT);
        if (p.endsWith(".html")) return "text/html; charset=utf-8";
        if (p.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (p.endsWith(".css")) return "text/css; charset=utf-8";
        if (p.endsWith(".json")) return "application/json; charset=utf-8";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".ico")) return "image/x-icon";
        return "application/octet-stream";
    }

    private static void addSecurityHeaders(HttpExchange ex) {
        Headers h = ex.getResponseHeaders();
        h.set("X-Content-Type-Options", "nosniff");
        h.set("X-Frame-Options", "SAMEORIGIN");
        h.set("Referrer-Policy", "no-referrer");
    }

    private static void sendJson(HttpExchange ex, int status, Object payload) throws IOException {
        byte[] bytes = GSON.toJson(payload).getBytes(StandardCharsets.UTF_8);
        addSecurityHeaders(ex);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void sendError(HttpExchange ex, int status, String message) throws IOException {
        Map<String, Object> err = new HashMap<String, Object>();
        err.put("ok", Boolean.FALSE);
        err.put("error", message != null ? message : "Unknown error");
        sendJson(ex, status, err);
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> map = new HashMap<String, String>();
        if (raw == null || raw.isEmpty()) {
            return map;
        }
        String[] pairs = raw.split("&");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            try {
                if (eq > 0) {
                    String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                    String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                    map.put(k, v);
                } else if (!pair.isEmpty()) {
                    map.put(URLDecoder.decode(pair, "UTF-8"), "");
                }
            } catch (Exception ignored) {}
        }
        return map;
    }

    private static String getStr(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return "";
        }
        return obj.get(key).getAsString().trim();
    }

    private static int parseIntSafe(String val, int fallback) {
        if (val == null || val.isEmpty()) {
            return fallback;
        }
        try {
            return Integer.parseInt(val.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static boolean containsIgnoreCase(String haystack, String lowerNeedle) {
        return haystack != null && haystack.toLowerCase(Locale.ROOT).contains(lowerNeedle);
    }
}
