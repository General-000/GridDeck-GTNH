package com.general000.griddeck.web;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpExchange;

/**
 * Lightweight Server-Sent Events (SSE) broadcaster pushing real-time bridge revision updates to connected browsers.
 */
public final class SseBroadcaster {

    private static final int MAX_CLIENTS = 32;

    private static final class SseClient {
        final HttpExchange exchange;
        final OutputStream out;
        volatile boolean open = true;

        SseClient(HttpExchange exchange) {
            this.exchange = exchange;
            this.out = exchange.getResponseBody();
        }

        synchronized boolean sendRaw(byte[] bytes) {
            if (!open) {
                return false;
            }
            try {
                out.write(bytes);
                out.flush();
                return true;
            } catch (IOException e) {
                close();
                return false;
            }
        }

        synchronized void close() {
            if (!open) {
                return;
            }
            open = false;
            try {
                out.close();
            } catch (Throwable ignored) {}
            try {
                exchange.close();
            } catch (Throwable ignored) {}
        }
    }

    private static final CopyOnWriteArrayList<SseClient> CLIENTS = new CopyOnWriteArrayList<SseClient>();
    private static ScheduledExecutorService keepaliveExec;

    private SseBroadcaster() {}

    public static synchronized void start() {
        stop();
        keepaliveExec = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {

            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "GridDeck-SSE-Keepalive");
                t.setDaemon(true);
                return t;
            }
        });
        keepaliveExec.scheduleAtFixedRate(new Runnable() {

            @Override
            public void run() {
                broadcastRaw(": keepalive\n\n");
            }
        }, 15, 15, TimeUnit.SECONDS);
    }

    public static synchronized void stop() {
        if (keepaliveExec != null) {
            keepaliveExec.shutdownNow();
            keepaliveExec = null;
        }
        for (SseClient c : CLIENTS) {
            c.close();
        }
        CLIENTS.clear();
    }

    public static boolean hasSubscribers() {
        return !CLIENTS.isEmpty();
    }

    public static void subscribe(HttpExchange exchange) throws IOException {
        if (CLIENTS.size() >= MAX_CLIENTS) {
            SseClient oldest = CLIENTS.remove(0);
            if (oldest != null) {
                oldest.close();
            }
        }
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.getResponseHeaders().set("Connection", "keep-alive");
        exchange.getResponseHeaders().set("X-Accel-Buffering", "no");
        exchange.sendResponseHeaders(200, 0);

        SseClient client = new SseClient(exchange);
        if (client.sendRaw("event: connected\ndata: {\"ok\":true}\n\n".getBytes(StandardCharsets.UTF_8))) {
            CLIENTS.add(client);
        }
    }

    public static void broadcastUpdate(String bridgeId, long revision) {
        if (CLIENTS.isEmpty() || bridgeId == null) {
            return;
        }
        String payload = "event: update\ndata: {\"bridgeId\":\"" + escapeJson(bridgeId) + "\",\"rev\":" + revision
            + "}\n\n";
        broadcastRaw(payload);
    }

    private static void broadcastRaw(String text) {
        if (CLIENTS.isEmpty()) {
            return;
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        for (SseClient client : CLIENTS) {
            if (!client.sendRaw(bytes)) {
                CLIENTS.remove(client);
            }
        }
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
