package com.general000.griddeck.core.net;

import java.net.InetSocketAddress;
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
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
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

    private final class ConnectionHandler extends SimpleChannelInboundHandler<Object> {

        private WebSocketServerHandshaker handshaker;

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, Object msg) {
            if (msg instanceof FullHttpRequest) {
                handleHttpOrUpgrade(ctx, (FullHttpRequest) msg);
            } else if (msg instanceof WebSocketFrame) {
                handleWebSocketFrame(ctx, (WebSocketFrame) msg);
            }
        }

        private void handleHttpOrUpgrade(ChannelHandlerContext ctx, FullHttpRequest req) {
            String uri = req.getUri();
            String path = uri;
            int q = uri.indexOf('?');
            if (q >= 0) path = uri.substring(0, q);

            String upgrade = req.headers().get(HttpHeaders.Names.UPGRADE);
            if ("/ws".equals(path) && upgrade != null && "websocket".equalsIgnoreCase(upgrade.trim())) {
                String host = req.headers().get(HttpHeaders.Names.HOST);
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
                String remoteIp = extractRemoteIp(ctx.channel());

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

            httpHandler.handleHttp(ctx, req, extractRemoteIp(ctx.channel()));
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
                router.onTextFrame(session, ((TextWebSocketFrame) frame).text());
            } else if (frame instanceof BinaryWebSocketFrame) {
                router.onBinaryFrame(session, frame.content());
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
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
