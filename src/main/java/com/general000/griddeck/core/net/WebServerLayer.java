package com.general000.griddeck.core.net;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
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

/**
 * Single-port Netty 4.0.10.Final HTTP/1.1 + WebSocket (/ws) server.
 * Uses strictly daemon EventLoop threads and synchronously releases port & worker threads on shutdown
 * so Minecraft singleplayer world exit and dedicated server stop never hang or leak threads.
 */
public final class WebServerLayer {

    private static final int MAX_HTTP_CONTENT_LENGTH = 2 * 1024 * 1024;
    private static final int MAX_WS_FRAME_LENGTH = 4 * 1024 * 1024;

    private final Logger log;
    private final CoreConfig config;
    private final AuthLayer authLayer;
    private final SessionManager sessionManager;
    private final HttpStaticHandler httpHandler;
    private final MessageRouter router;
    private final HostOriginValidator hostOriginValidator;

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
            .childHandler(new ChannelInitializer<SocketChannel>() {
                @Override
                protected void initChannel(SocketChannel ch) {
                    ChannelPipeline p = ch.pipeline();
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
        log.info("[GridDeck] WebServerLayer stopped cleanly.");
    }

    public boolean isRunning() {
        return serverChannel != null && serverChannel.isActive();
    }

    /**
     * Reassembles RFC 6455 fragmented WebSocket text and binary frames (needed on Netty 4.0.10.Final where
     * {@code WebSocketFrameAggregator} does not exist and browsers split payloads &gt; 128 KiB such as Base64 screenshots).
     */
    static final class FrameReassembler {

        private final int maxBytes;
        private StringBuilder textBuf;
        private ByteArrayOutputStream binaryBuf;
        private boolean overflowed;

        FrameReassembler(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        void reset() {
            textBuf = null;
            binaryBuf = null;
            overflowed = false;
        }

        /**
         * Feeds a text frame; returns the complete text payload when {@code isFinalFragment()} is true,
         * or {@code null} while awaiting continuation frames (or if the payload exceeded {@code maxBytes}).
         */
        String onText(TextWebSocketFrame frame) {
            binaryBuf = null;
            overflowed = false;
            String chunk = frame.text();
            if (frame.isFinalFragment()) {
                textBuf = null;
                return chunk.length() <= maxBytes ? chunk : null;
            }
            if (chunk.length() > maxBytes) {
                textBuf = null;
                overflowed = true;
                return null;
            }
            textBuf = new StringBuilder(Math.min(maxBytes, Math.max(256, chunk.length() * 2)));
            textBuf.append(chunk);
            return null;
        }

        /**
         * Feeds a binary frame; returns the complete bytes when {@code isFinalFragment()} is true,
         * or {@code null} while awaiting continuation frames.
         */
        byte[] onBinary(BinaryWebSocketFrame frame) {
            textBuf = null;
            overflowed = false;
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

        /**
         * Feeds a continuation frame into the active text or binary fragment buffer.
         * Returns a {@link String} (complete text), a {@code byte[]} (complete binary), or {@code null}.
         */
        Object onContinuation(ContinuationWebSocketFrame frame) {
            if (overflowed) {
                if (frame.isFinalFragment()) {
                    overflowed = false;
                }
                return null;
            }
            if (textBuf != null) {
                String chunk = frame.text();
                if (textBuf.length() + chunk.length() > maxBytes) {
                    textBuf = null;
                    overflowed = !frame.isFinalFragment();
                    return null;
                }
                textBuf.append(chunk);
                if (frame.isFinalFragment()) {
                    String completed = textBuf.toString();
                    textBuf = null;
                    return completed;
                }
                return null;
            }
            if (binaryBuf != null) {
                ByteBuf content = frame.content();
                int len = content.readableBytes();
                if (binaryBuf.size() + len > maxBytes) {
                    binaryBuf = null;
                    overflowed = !frame.isFinalFragment();
                    return null;
                }
                byte[] bytes = new byte[len];
                content.getBytes(content.readerIndex(), bytes);
                binaryBuf.write(bytes, 0, bytes.length);
                if (frame.isFinalFragment()) {
                    byte[] completed = binaryBuf.toByteArray();
                    binaryBuf = null;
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
        private final FrameReassembler reassembler = new FrameReassembler(MAX_WS_FRAME_LENGTH);

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, Object msg) {
            if (msg instanceof FullHttpRequest) {
                handleHttpOrUpgrade(ctx, (FullHttpRequest) msg);
            } else if (msg instanceof WebSocketFrame) {
                handleWebSocketFrame(ctx, (WebSocketFrame) msg);
            }
        }

        private void handleHttpOrUpgrade(ChannelHandlerContext ctx, FullHttpRequest req) {
            String remoteIp = extractRemoteIp(ctx.channel());
            String host = req.headers().get(HttpHeaders.Names.HOST);
            if (!hostOriginValidator.isHostAllowed(host)) {
                log.warn("[GridDeck] Rejected request with disallowed Host '{}' from {}", host, remoteIp);
                sendForbidden(ctx, "Forbidden: disallowed Host header");
                return;
            }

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
                || HttpMethod.DELETE.equals(method);

            String origin = req.headers().get(HttpHeaders.Names.ORIGIN);
            if ((isWsUpgrade || isMutating) && origin != null && !hostOriginValidator.isOriginAllowed(origin)) {
                log.warn("[GridDeck] Rejected {} {} with disallowed Origin '{}' from {}",
                    method, path, origin, remoteIp);
                sendForbidden(ctx, "Forbidden: disallowed Origin header");
                return;
            }

            if (isWsUpgrade) {
                String wsUrl = "ws://" + (host != null ? host : (config.bindHost + ":" + config.port)) + "/ws";
                WebSocketServerHandshakerFactory factory = new WebSocketServerHandshakerFactory(
                    wsUrl, null, false, MAX_WS_FRAME_LENGTH);
                handshaker = factory.newHandshaker(req);
                if (handshaker == null) {
                    WebSocketServerHandshakerFactory.sendUnsupportedWebSocketVersionResponse(ctx.channel());
                    return;
                }

                // Read HttpOnly session cookie during HTTP upgrade before Netty replaces HTTP codecs
                String cookieSid = HttpStaticHandler.extractCookie(req, AuthLayer.SESSION_COOKIE_NAME);

                handshaker.handshake(ctx.channel(), req).addListener(future -> {
                    if (future.isSuccess()) {
                        ClientSession session = sessionManager.createSession(ctx.channel(), remoteIp);
                        AuthLayer.AuthSession auth = authLayer.validateSession(cookieSid);
                        if (auth != null) {
                            boolean isGuest = "GUEST".equalsIgnoreCase(auth.role);
                            OpResolver.OpResult opRes = isGuest
                                ? new OpResolver.OpResult(false, "guest_token")
                                : authLayer.resolveOp(auth.username);
                            session.markAuthenticated(auth.username, opRes.op, opRes.source, auth.role, auth.guestOwner, auth.token);
                            router.sendHello(session);
                        }
                    }
                });
                return;
            }

            httpHandler.handleHttp(ctx, req, remoteIp);
        }

        private void sendForbidden(ChannelHandlerContext ctx, String message) {
            byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
            FullHttpResponse resp = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, HttpResponseStatus.FORBIDDEN, Unpooled.wrappedBuffer(bytes));
            resp.headers().set(HttpHeaders.Names.CONTENT_TYPE, "text/plain; charset=utf-8");
            resp.headers().set(HttpHeaders.Names.CACHE_CONTROL, "no-store");
            HttpHeaders.setContentLength(resp, bytes.length);
            HttpStaticHandler.applySecurityHeaders(resp);
            ctx.writeAndFlush(resp).addListener(ChannelFutureListener.CLOSE);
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
            if (frame instanceof TextWebSocketFrame) {
                TextWebSocketFrame tf = (TextWebSocketFrame) frame;
                if (tf.isFinalFragment()) {
                    reassembler.reset();
                    router.onTextFrame(session, tf.text());
                } else {
                    reassembler.onText(tf);
                }
            } else if (frame instanceof BinaryWebSocketFrame) {
                BinaryWebSocketFrame bf = (BinaryWebSocketFrame) frame;
                if (bf.isFinalFragment()) {
                    reassembler.reset();
                    router.onBinaryFrame(session, bf.content());
                } else {
                    reassembler.onBinary(bf);
                }
            } else if (frame instanceof ContinuationWebSocketFrame) {
                Object completed = reassembler.onContinuation((ContinuationWebSocketFrame) frame);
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
            reassembler.reset();
            ClientSession s = sessionManager.getByChannel(ctx.channel());
            if (s != null) {
                sessionManager.removeSession(s);
            }
            super.channelInactive(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            log.debug("[GridDeck] Netty channel error: {}", cause.getMessage());
            ctx.close();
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
