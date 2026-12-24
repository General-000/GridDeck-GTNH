package com.general000.griddeck.core.net;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.auth.AuthLayer;
import com.general000.griddeck.core.auth.OpResolver;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.router.MessageRouter;
import com.general000.griddeck.core.session.ClientSession;
import com.general000.griddeck.core.session.SessionManager;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.ContinuationWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PongWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshakerFactory;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.concurrent.ScheduledFuture;

/**
 * Single-port Netty 4.0.10.Final HTTP/1.1 + WebSocket (/ws) server.
 *
 * <p>Hardening:
 * <ul>
 *   <li>Connection caps: 128 global, 16 per peer IP.</li>
 *   <li>Idle timeouts: 15s HTTP read idle, 90s WebSocket read idle, 10s unauthenticated WS handshake close.</li>
 *   <li>Write buffer high/low water marks (256 KiB / 64 KiB) to detect slow readers.</li>
 *   <li>Rejects missing/duplicate {@code Host} headers; validates exact {@code Origin} authority.</li>
 *   <li>Honors {@code X-Forwarded-*} ONLY when peer TCP IP is in {@code CoreConfig.trustedProxyIps};
 *       always propagates {@code hasProxyHeaders} so local no-auth is disabled behind any proxy.</li>
 *   <li>Synchronous {@link ClientSession} creation before WS handshake completion to eliminate frame races.</li>
 *   <li>Caps unauthenticated WS frames at 4 KiB, Ping frames at 125 B, and fragmented WS frames at 4 MiB UTF-8 / 256 fragments (Close 1009 on overflow).</li>
 * </ul>
 */
public final class WebServerLayer {

    private static final int MAX_HTTP_CONTENT_LENGTH = 2 * 1024 * 1024;
    private static final int MAX_WS_FRAME_LENGTH = 4 * 1024 * 1024;
    private static final int MAX_UNAUTH_WS_FRAME_BYTES = 4 * 1024;
    private static final int MAX_WS_PING_BYTES = 125;
    private static final int MAX_WS_FRAGMENTS = 256;
    private static final int MAX_GLOBAL_CONNECTIONS = 128;
    private static final int MAX_CONNECTIONS_PER_IP = 16;
    private static final int HTTP_IDLE_READ_SEC = 15;
    private static final int WS_IDLE_READ_SEC = 90;
    private static final int WS_UNAUTH_TIMEOUT_SEC = 10;
    private static final int WRITE_HIGH_WATER_MARK = 256 * 1024;
    private static final int WRITE_LOW_WATER_MARK = 64 * 1024;

    private static final String[] PROXY_HEADERS = new String[] {
        "X-Forwarded-For", "Forwarded", "X-Real-IP", "X-Forwarded-Host", "CF-Connecting-IP"
    };

    private final Logger log;
    private final CoreConfig config;
    private final AuthLayer authLayer;
    private final SessionManager sessionManager;
    private final HttpStaticHandler httpHandler;
    private final MessageRouter router;
    private final HostOriginValidator hostOriginValidator;

    private final AtomicInteger activeConnections = new AtomicInteger(0);
    private final ConcurrentHashMap<String, AtomicInteger> connectionsPerIp =
        new ConcurrentHashMap<String, AtomicInteger>();

    private volatile String cachedTrustedProxiesRaw;
    private volatile Set<String> cachedTrustedProxies = Collections.emptySet();

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;

    public WebServerLayer(Logger log, CoreConfig config, AuthLayer authLayer, SessionManager sessionManager,
        HttpStaticHandler httpHandler, MessageRouter router) {
        this.log = log;
        this.config = config;
        this.authLayer = authLayer;
        this.sessionManager = sessionManager;
        this.httpHandler = httpHandler;
        this.router = router;
        this.hostOriginValidator = new HostOriginValidator(config);
    }

    public synchronized void start() throws Exception {
        if (serverChannel != null && serverChannel.isActive()) {
            return;
        }
        this.bossGroup = new NioEventLoopGroup(1, daemonFactory("GridDeck-Netty-Boss"));
        this.workerGroup = new NioEventLoopGroup(2, daemonFactory("GridDeck-Netty-Worker"));

        ServerBootstrap b = new ServerBootstrap();
        b.group(bossGroup, workerGroup)
            .channel(NioServerSocketChannel.class)
            .option(ChannelOption.SO_REUSEADDR, Boolean.TRUE)
            .childOption(ChannelOption.TCP_NODELAY, Boolean.TRUE)
            .childOption(ChannelOption.WRITE_BUFFER_HIGH_WATER_MARK, Integer.valueOf(WRITE_HIGH_WATER_MARK))
            .childOption(ChannelOption.WRITE_BUFFER_LOW_WATER_MARK, Integer.valueOf(WRITE_LOW_WATER_MARK))
            .childHandler(new ChannelInitializer<SocketChannel>() {
                @Override
                protected void initChannel(SocketChannel ch) {
                    ChannelPipeline p = ch.pipeline();
                    p.addLast("idle-state", new IdleStateHandler(HTTP_IDLE_READ_SEC, 0, 0));
                    p.addLast("http-codec", new HttpServerCodec());
                    p.addLast("http-aggregator", new HttpObjectAggregator(MAX_HTTP_CONTENT_LENGTH));
                    p.addLast("griddeck-handler", new ConnectionHandler());
                }
            });

        ChannelFuture bindFuture = b.bind(config.bindHost, config.port).sync();
        this.serverChannel = bindFuture.channel();
        log.info("[GridDeck] WebServerLayer listening on http://{}:{} (WS: /ws)",
            config.bindHost, Integer.valueOf(config.port));
    }

    public synchronized void stop() {
        try {
            sessionManager.closeAll();
        } catch (Throwable ignored) {}

        if (serverChannel != null) {
            try {
                serverChannel.close().syncUninterruptibly();
            } catch (Throwable ignored) {}
            serverChannel = null;
        }
        if (bossGroup != null) {
            try {
                bossGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            } catch (Throwable ignored) {}
            bossGroup = null;
        }
        if (workerGroup != null) {
            try {
                workerGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            } catch (Throwable ignored) {}
            workerGroup = null;
        }
        activeConnections.set(0);
        connectionsPerIp.clear();
        log.info("[GridDeck] WebServerLayer stopped cleanly.");
    }

    public boolean isRunning() {
        return serverChannel != null && serverChannel.isActive();
    }

    private boolean tryAcquireConnectionSlot(String peerIp) {
        if (activeConnections.incrementAndGet() > MAX_GLOBAL_CONNECTIONS) {
            activeConnections.decrementAndGet();
            return false;
        }
        String ipKey = (peerIp == null || peerIp.isEmpty()) ? "unknown" : peerIp;
        final boolean[] allowed = new boolean[] { false };
        connectionsPerIp.compute(ipKey, (k, existing) -> {
            if (existing == null) {
                allowed[0] = true;
                return new AtomicInteger(1);
            }
            if (existing.get() >= MAX_CONNECTIONS_PER_IP) {
                allowed[0] = false;
                return existing;
            }
            existing.incrementAndGet();
            allowed[0] = true;
            return existing;
        });
        if (!allowed[0]) {
            activeConnections.decrementAndGet();
            return false;
        }
        return true;
    }

    private void releaseConnectionSlot(String peerIp) {
        activeConnections.updateAndGet(v -> Math.max(0, v - 1));
        String ipKey = (peerIp == null || peerIp.isEmpty()) ? "unknown" : peerIp;
        connectionsPerIp.computeIfPresent(ipKey, (k, existing) -> {
            int rem = existing.decrementAndGet();
            return rem <= 0 ? null : existing;
        });
    }

    private Set<String> getTrustedProxyIps() {
        String raw = config.trustedProxyIps == null ? "" : config.trustedProxyIps;
        if (raw.equals(cachedTrustedProxiesRaw)) {
            return cachedTrustedProxies;
        }
        Set<String> set = new HashSet<String>();
        if (!raw.trim().isEmpty()) {
            for (String entry : raw.split("[,;]")) {
                String clean = normalizeIpForComparison(entry);
                if (!clean.isEmpty()) {
                    set.add(clean);
                }
            }
        }
        Set<String> unmod = Collections.unmodifiableSet(set);
        cachedTrustedProxies = unmod;
        cachedTrustedProxiesRaw = raw;
        return unmod;
    }

    static boolean hasAnyProxyHeader(FullHttpRequest req) {
        HttpHeaders headers = req.headers();
        for (String h : PROXY_HEADERS) {
            String v = headers.get(h);
            if (v != null && !v.trim().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private String resolveClientIp(FullHttpRequest req, String peerIp, Set<String> trustedProxies) {
        String normPeer = normalizeIpForComparison(peerIp);
        if (trustedProxies.isEmpty() || !trustedProxies.contains(normPeer)) {
            return peerIp;
        }
        // Take the right-most IP in X-Forwarded-For that is not itself a trusted proxy
        String xff = req.headers().get("X-Forwarded-For");
        if (xff != null && !xff.trim().isEmpty()) {
            String[] hops = xff.split(",");
            for (int i = hops.length - 1; i >= 0; i--) {
                String hop = hops[i].trim();
                if (hop.isEmpty()) continue;
                String normHop = normalizeIpForComparison(hop);
                if (!trustedProxies.contains(normHop)) {
                    return hop;
                }
            }
            String first = hops[0].trim();
            if (!first.isEmpty()) {
                return first;
            }
        }
        String xReal = req.headers().get("X-Real-IP");
        if (xReal != null && !xReal.trim().isEmpty()) {
            return xReal.trim();
        }
        return peerIp;
    }

    private static String normalizeIpForComparison(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.startsWith("[") && s.endsWith("]") && s.length() > 2) {
            s = s.substring(1, s.length() - 1);
        }
        int pct = s.indexOf('%');
        if (pct > 0) {
            s = s.substring(0, pct);
        }
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.indexOf(':') >= 0) {
            String canon = HostOriginValidator.canonicalizeIpv6Literal(lower);
            if (canon != null) {
                return canon;
            }
        }
        return lower;
    }

    /**
     * Reassembles RFC 6455 fragmented WebSocket text and binary frames (needed on Netty 4.0.10.Final where
     * {@code WebSocketFrameAggregator} does not exist). Strictly bounds UTF-8 byte count AND total fragment count
     * (default max 256 fragments).
     */
    static final class FrameReassembler {

        private final int maxBytes;
        private final int maxFragments;
        private StringBuilder textBuf;
        private int textUtf8Bytes;
        private ByteArrayOutputStream binaryBuf;
        private int fragmentCount;
        private boolean overflowed;

        FrameReassembler(int maxBytes) {
            this(maxBytes, MAX_WS_FRAGMENTS);
        }

        FrameReassembler(int maxBytes, int maxFragments) {
            this.maxBytes = Math.max(1, maxBytes);
            this.maxFragments = Math.max(1, maxFragments);
        }

        void reset() {
            textBuf = null;
            textUtf8Bytes = 0;
            binaryBuf = null;
            fragmentCount = 0;
            overflowed = false;
        }

        String onText(TextWebSocketFrame frame) {
            binaryBuf = null;
            overflowed = false;
            fragmentCount = 1;
            String chunk = frame.text();
            int chunkUtf8 = ClientSession.utf8ByteLength(chunk);
            if (chunkUtf8 > maxBytes) {
                textBuf = null;
                textUtf8Bytes = 0;
                overflowed = true;
                return null;
            }
            if (frame.isFinalFragment()) {
                textBuf = null;
                textUtf8Bytes = 0;
                return chunk;
            }
            textBuf = new StringBuilder(Math.min(maxBytes, Math.max(256, chunk.length() * 2)));
            textBuf.append(chunk);
            textUtf8Bytes = chunkUtf8;
            return null;
        }

        byte[] onBinary(BinaryWebSocketFrame frame) {
            textBuf = null;
            textUtf8Bytes = 0;
            overflowed = false;
            fragmentCount = 1;
            ByteBuf content = frame.content();
            int len = content.readableBytes();
            if (len > maxBytes) {
                binaryBuf = null;
                overflowed = true;
                return null;
            }
            byte[] bytes = new byte[len];
            content.getBytes(content.readerIndex(), bytes);
            if (frame.isFinalFragment()) {
                binaryBuf = null;
                return bytes;
            }
            binaryBuf = new ByteArrayOutputStream(Math.min(maxBytes, Math.max(256, len * 2)));
            binaryBuf.write(bytes, 0, bytes.length);
            return null;
        }

        Object onContinuation(ContinuationWebSocketFrame frame) {
            if (overflowed) {
                return null;
            }
            fragmentCount++;
            if (fragmentCount > maxFragments) {
                textBuf = null;
                textUtf8Bytes = 0;
                binaryBuf = null;
                overflowed = true;
                return null;
            }
            if (textBuf != null) {
                String chunk = frame.text();
                int chunkUtf8 = ClientSession.utf8ByteLength(chunk);
                if (textUtf8Bytes + chunkUtf8 > maxBytes) {
                    textBuf = null;
                    textUtf8Bytes = 0;
                    overflowed = true;
                    return null;
                }
                textBuf.append(chunk);
                textUtf8Bytes += chunkUtf8;
                if (frame.isFinalFragment()) {
                    String completed = textBuf.toString();
                    textBuf = null;
                    textUtf8Bytes = 0;
                    fragmentCount = 0;
                    return completed;
                }
                return null;
            }
            if (binaryBuf != null) {
                ByteBuf content = frame.content();
                int len = content.readableBytes();
                if (binaryBuf.size() + len > maxBytes) {
                    binaryBuf = null;
                    overflowed = true;
                    return null;
                }
                byte[] bytes = new byte[len];
                content.getBytes(content.readerIndex(), bytes);
                binaryBuf.write(bytes, 0, bytes.length);
                if (frame.isFinalFragment()) {
                    byte[] completed = binaryBuf.toByteArray();
                    binaryBuf = null;
                    fragmentCount = 0;
                    return completed;
                }
            }
            return null;
        }

        boolean wasOverflowed() {
            return overflowed;
        }
    }

    private final class ConnectionHandler extends SimpleChannelInboundHandler<Object> {

        private WebSocketServerHandshaker handshaker;
        private final FrameReassembler reassembler = new FrameReassembler(MAX_WS_FRAME_LENGTH, MAX_WS_FRAGMENTS);
        private boolean slotAcquired = false;
        private String peerIp = "";
        private ScheduledFuture<?> authTimeoutFuture;

        @Override
        public void channelActive(ChannelHandlerContext ctx) throws Exception {
            this.peerIp = extractRemoteIp(ctx.channel());
            if (!tryAcquireConnectionSlot(this.peerIp)) {
                log.warn("[GridDeck] Rejected TCP connection from {} (connection cap reached)", this.peerIp);
                ctx.close();
                return;
            }
            this.slotAcquired = true;
            super.channelActive(ctx);
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            if (evt instanceof IdleStateEvent) {
                log.debug("[GridDeck] Closing idle connection from {}", peerIp);
                ctx.close();
                return;
            }
            super.userEventTriggered(ctx, evt);
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, Object msg) {
            if (msg instanceof FullHttpRequest) {
                handleHttpOrUpgrade(ctx, (FullHttpRequest) msg);
            } else if (msg instanceof WebSocketFrame) {
                handleWebSocketFrame(ctx, (WebSocketFrame) msg);
            }
        }

        private void handleHttpOrUpgrade(final ChannelHandlerContext ctx, FullHttpRequest req) {
            List<String> hostHeaders = req.headers().getAll(HttpHeaders.Names.HOST);
            if (hostHeaders == null || hostHeaders.size() != 1) {
                log.warn("[GridDeck] Rejected request with missing/duplicate Host headers ({}) from {}",
                    Integer.valueOf(hostHeaders == null ? 0 : hostHeaders.size()), peerIp);
                sendStatusPlain(ctx, HttpResponseStatus.BAD_REQUEST, "Bad Request: exactly one Host header required");
                return;
            }
            String host = hostHeaders.get(0);
            if (!hostOriginValidator.isHostAllowed(host)) {
                log.warn("[GridDeck] Rejected request with disallowed Host '{}' from {}", host, peerIp);
                sendStatusPlain(ctx, HttpResponseStatus.FORBIDDEN, "Forbidden: disallowed Host header");
                return;
            }

            Set<String> trustedProxies = getTrustedProxyIps();
            boolean peerIsTrustedProxy = !trustedProxies.isEmpty()
                && trustedProxies.contains(normalizeIpForComparison(peerIp));
            boolean hasProxyHeaders = hasAnyProxyHeader(req);
            String effectiveRemoteIp = resolveClientIp(req, peerIp, trustedProxies);
            boolean isHttps = config.secureCookie
                || (peerIsTrustedProxy && "https".equalsIgnoreCase(req.headers().get("X-Forwarded-Proto")));

            String uri = req.getUri();
            String path = uri;
            int q = uri.indexOf('?');
            if (q >= 0) path = uri.substring(0, q);

            String upgrade = req.headers().get(HttpHeaders.Names.UPGRADE);
            boolean isWsUpgrade = "/ws".equals(path)
                && upgrade != null
                && "websocket".equalsIgnoreCase(upgrade.trim());
            HttpMethod method = req.getMethod();
            boolean isMutating = HttpMethod.POST.equals(method)
                || HttpMethod.PUT.equals(method)
                || HttpMethod.DELETE.equals(method)
                || HttpMethod.PATCH.equals(method);

            String origin = req.headers().get(HttpHeaders.Names.ORIGIN);
            if ((isWsUpgrade || isMutating) && origin != null
                && !hostOriginValidator.isOriginAllowed(origin, host)) {
                log.warn("[GridDeck] Rejected {} {} with disallowed Origin '{}' (Host='{}') from {}",
                    method, path, origin, host, effectiveRemoteIp);
                sendStatusPlain(ctx, HttpResponseStatus.FORBIDDEN, "Forbidden: disallowed Origin header");
                return;
            }

            if (isWsUpgrade) {
                String scheme = isHttps ? "wss://" : "ws://";
                String wsUrl = scheme + host + "/ws";
                WebSocketServerHandshakerFactory factory = new WebSocketServerHandshakerFactory(
                    wsUrl, null, false, MAX_WS_FRAME_LENGTH);
                handshaker = factory.newHandshaker(req);
                if (handshaker == null) {
                    WebSocketServerHandshakerFactory.sendUnsupportedWebSocketVersionResponse(ctx.channel());
                    return;
                }

                // Read HttpOnly cookie / Bearer token BEFORE Netty replaces HTTP codecs
                final String cookieSid = HttpStaticHandler.extractSessionToken(req);
                final AuthLayer.AuthSession preAuth = authLayer.validateSession(cookieSid);

                // Create ClientSession synchronously BEFORE handshake to prevent early-frame races
                final ClientSession session = sessionManager.createSession(ctx.channel(), effectiveRemoteIp);
                if (preAuth != null) {
                    boolean isGuest = "GUEST".equalsIgnoreCase(preAuth.role);
                    OpResolver.OpResult opRes = isGuest
                        ? new OpResolver.OpResult(false, "guest_token")
                        : authLayer.resolveOp(preAuth.username);
                    session.markAuthenticated(
                        preAuth.username, opRes.op, opRes.source, preAuth.role, preAuth.guestOwner, preAuth.token);
                }

                handshaker.handshake(ctx.channel(), req).addListener(future -> {
                    if (!future.isSuccess() || !ctx.channel().isActive()) {
                        sessionManager.removeSession(session);
                        return;
                    }
                    // Upgrade pipeline IdleStateHandler from 15s HTTP read idle to 90s WS read idle
                    try {
                        if (ctx.pipeline().get("idle-state") != null) {
                            ctx.pipeline().replace("idle-state", "idle-state",
                                new IdleStateHandler(WS_IDLE_READ_SEC, 0, 0));
                        }
                    } catch (Throwable ignored) {}

                    if (session.isAuthenticated()) {
                        router.sendHello(session);
                    } else {
                        // Close unauthenticated WS connections after 10 seconds
                        authTimeoutFuture = ctx.executor().schedule(new Runnable() {
                            @Override
                            public void run() {
                                if (ctx.channel().isActive() && !session.isAuthenticated()) {
                                    ctx.writeAndFlush(new CloseWebSocketFrame(4001, "Authentication timeout"))
                                        .addListener(ChannelFutureListener.CLOSE);
                                }
                            }
                        }, WS_UNAUTH_TIMEOUT_SEC, TimeUnit.SECONDS);
                    }
                });
                return;
            }

            httpHandler.handleHttp(ctx, req, effectiveRemoteIp, hasProxyHeaders, host, isHttps);
        }

        private void sendStatusPlain(ChannelHandlerContext ctx, HttpResponseStatus status, String message) {
            byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
            FullHttpResponse resp = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(bytes));
            resp.headers().set(HttpHeaders.Names.CONTENT_TYPE, "text/plain; charset=utf-8");
            resp.headers().set(HttpHeaders.Names.CACHE_CONTROL, "no-store");
            HttpHeaders.setContentLength(resp, bytes.length);
            HttpStaticHandler.applySecurityHeaders(resp);
            ctx.writeAndFlush(resp).addListener(ChannelFutureListener.CLOSE);
        }

        private void closeTooBig(ChannelHandlerContext ctx) {
            reassembler.reset();
            ctx.writeAndFlush(new CloseWebSocketFrame(1009, "Message too big"))
                .addListener(ChannelFutureListener.CLOSE);
        }

        private void handleWebSocketFrame(ChannelHandlerContext ctx, WebSocketFrame frame) {
            if (frame instanceof CloseWebSocketFrame) {
                if (handshaker != null) {
                    handshaker.close(ctx.channel(), (CloseWebSocketFrame) frame.retain());
                } else {
                    ctx.close();
                }
                return;
            }
            if (frame instanceof PingWebSocketFrame) {
                if (frame.content().readableBytes() > MAX_WS_PING_BYTES) {
                    ctx.writeAndFlush(new CloseWebSocketFrame(1002, "Ping payload exceeds 125 bytes"))
                        .addListener(ChannelFutureListener.CLOSE);
                    return;
                }
                ctx.channel().writeAndFlush(new PongWebSocketFrame(frame.content().retain()));
                return;
            }
            if (frame instanceof PongWebSocketFrame) {
                return;
            }
            ClientSession session = sessionManager.getByChannel(ctx.channel());
            if (session == null) {
                ctx.close();
                return;
            }

            // Cap unauthenticated WS frame size strictly at 4 KiB
            if (!session.isAuthenticated()) {
                if (!frame.isFinalFragment() || frame.content().readableBytes() > MAX_UNAUTH_WS_FRAME_BYTES) {
                    closeTooBig(ctx);
                    return;
                }
            }

            if (frame instanceof TextWebSocketFrame) {
                TextWebSocketFrame tf = (TextWebSocketFrame) frame;
                String completed = reassembler.onText(tf);
                if (reassembler.wasOverflowed()) {
                    closeTooBig(ctx);
                    return;
                }
                if (completed != null) {
                    if (!session.isAuthenticated() && ClientSession.utf8ByteLength(completed) > MAX_UNAUTH_WS_FRAME_BYTES) {
                        closeTooBig(ctx);
                        return;
                    }
                    router.onTextFrame(session, completed);
                }
            } else if (frame instanceof BinaryWebSocketFrame) {
                BinaryWebSocketFrame bf = (BinaryWebSocketFrame) frame;
                if (bf.isFinalFragment()) {
                    reassembler.reset();
                    if (bf.content().readableBytes() > MAX_WS_FRAME_LENGTH) {
                        closeTooBig(ctx);
                        return;
                    }
                    router.onBinaryFrame(session, bf.content());
                } else {
                    reassembler.onBinary(bf);
                    if (reassembler.wasOverflowed()) {
                        closeTooBig(ctx);
                    }
                }
            } else if (frame instanceof ContinuationWebSocketFrame) {
                Object completed = reassembler.onContinuation((ContinuationWebSocketFrame) frame);
                if (reassembler.wasOverflowed()) {
                    closeTooBig(ctx);
                    return;
                }
                if (completed instanceof String) {
                    router.onTextFrame(session, (String) completed);
                } else if (completed instanceof byte[]) {
                    ByteBuf wrapped = Unpooled.wrappedBuffer((byte[]) completed);
                    try {
                        router.onBinaryFrame(session, wrapped);
                    } finally {
                        wrapped.release();
                    }
                }
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            cancelAuthTimeout();
            reassembler.reset();
            if (slotAcquired) {
                slotAcquired = false;
                releaseConnectionSlot(peerIp);
            }
            ClientSession s = sessionManager.getByChannel(ctx.channel());
            if (s != null) {
                sessionManager.removeSession(s);
            }
            super.channelInactive(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            if (cause instanceof IOException) {
                log.debug("[GridDeck] Netty channel I/O error from {}: {}", peerIp, cause.getMessage());
            } else {
                log.warn("[GridDeck] Unexpected Netty channel error from {}", peerIp, cause);
            }
            ctx.close();
        }

        private void cancelAuthTimeout() {
            ScheduledFuture<?> f = authTimeoutFuture;
            if (f != null) {
                f.cancel(false);
                authTimeoutFuture = null;
            }
        }
    }

    private static String extractRemoteIp(Channel ch) {
        if (ch != null && ch.remoteAddress() instanceof InetSocketAddress) {
            InetSocketAddress isa = (InetSocketAddress) ch.remoteAddress();
            if (isa.getAddress() != null) {
                return isa.getAddress().getHostAddress();
            }
        }
        return "";
    }

    private static ThreadFactory daemonFactory(final String prefix) {
        final AtomicInteger n = new AtomicInteger(0);
        return new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, prefix + "-" + n.incrementAndGet());
                t.setDaemon(true);
                return t;
            }
        };
    }
}
