package com.general000.griddeck.core.session;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.general000.griddeck.core.net.ChannelAllocator;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;

/**
 * Represents a single WebSocket client connection, its auth identity, subscriptions, binary channels,
 * accurate UTF-8 byte budget, and slow-reader backpressure disconnection.
 */
public final class ClientSession {

    private static final int MAX_CONSECUTIVE_UNWRITABLE = 64;

    public final String sessionId;
    public final Channel nettyChannel;
    public final String remoteIp;
    public final long connectedAt;

    private volatile boolean authenticated;
    private volatile String username;
    private volatile boolean op;
    private volatile String opSource = "none";
    private volatile String role = "OWNER";
    private volatile String guestOwner = "";
    private volatile String authToken;

    private final Set<String> subscriptions = ConcurrentHashMap.newKeySet();
    private final ChannelAllocator channelAllocator;

    private final AtomicLong windowSecond = new AtomicLong(0L);
    private final AtomicInteger bytesInSecond = new AtomicInteger(0);
    private final AtomicLong droppedFrames = new AtomicLong(0L);
    private final AtomicInteger consecutiveUnwritable = new AtomicInteger(0);

    public ClientSession(String sessionId, Channel nettyChannel, String remoteIp, int maxSubscriptions) {
        this.sessionId = sessionId;
        this.nettyChannel = nettyChannel;
        this.remoteIp = remoteIp;
        this.connectedAt = System.currentTimeMillis();
        this.channelAllocator = new ChannelAllocator(maxSubscriptions);
    }

    public void markAuthenticated(String username, boolean op, String opSource, String authToken) {
        markAuthenticated(username, op, opSource, op ? "OP" : "OWNER", "", authToken);
    }

    public void markAuthenticated(String username, boolean op, String opSource, String role, String guestOwner,
        String authToken) {
        boolean isGuest = "GUEST".equalsIgnoreCase(role);
        this.username = username;
        this.op = !isGuest && op;
        this.opSource = isGuest ? "guest_token" : (opSource == null ? "none" : opSource);
        this.role = isGuest ? "GUEST" : (this.op ? "OP" : "OWNER");
        this.guestOwner = isGuest && guestOwner != null ? guestOwner : "";
        this.authToken = authToken;
        this.authenticated = true;
    }

    /** Refreshes cached OP status after live OpResolver re-verification (e.g. post-/deop). */
    public void refreshOpStatus(boolean liveOp, String liveSource) {
        if ("GUEST".equals(this.role)) {
            this.op = false;
            return;
        }
        this.op = liveOp;
        this.opSource = liveSource == null ? "none" : liveSource;
        this.role = liveOp ? "OP" : "OWNER";
    }

    public String getRole() {
        return role;
    }

    public String getGuestOwner() {
        return guestOwner;
    }

    public boolean isGuest() {
        return "GUEST".equals(role);
    }

    public boolean isAuthenticated() {
        return authenticated;
    }

    public String getUsername() {
        return username;
    }

    public boolean isOp() {
        return op;
    }

    public String getOpSource() {
        return opSource;
    }

    public String getAuthToken() {
        return authToken;
    }

    public Set<String> getSubscriptions() {
        return Collections.unmodifiableSet(subscriptions);
    }

    public boolean addSubscription(String topic) {
        return subscriptions.add(topic);
    }

    public boolean removeSubscription(String topic) {
        channelAllocator.releaseTopic(topic);
        return subscriptions.remove(topic);
    }

    public ChannelAllocator getChannelAllocator() {
        return channelAllocator;
    }

    public int subscriptionCount() {
        return subscriptions.size();
    }

    public long getDroppedFrames() {
        return droppedFrames.get();
    }

    public boolean isOpen() {
        return nettyChannel != null && nettyChannel.isActive();
    }

    /**
     * Sends a text frame using accurate UTF-8 byte counting.
     * Drops coalescable frames when backpressured or over budget, and disconnects persistent slow readers
     * when {@code !nettyChannel.isWritable()} accumulates beyond {@value #MAX_CONSECUTIVE_UNWRITABLE} frames.
     */
    public boolean sendText(String json, boolean coalescable, int maxBytesPerSec) {
        if (!isOpen() || json == null) {
            return false;
        }
        int utf8Bytes = utf8ByteLength(json);
        boolean writable = nettyChannel.isWritable();
        if (!writable) {
            if (consecutiveUnwritable.incrementAndGet() >= MAX_CONSECUTIVE_UNWRITABLE) {
                droppedFrames.incrementAndGet();
                close();
                return false;
            }
            if (coalescable) {
                droppedFrames.incrementAndGet();
                return false;
            }
        } else {
            consecutiveUnwritable.set(0);
        }
        if (coalescable && !consumeBandwidth(utf8Bytes, maxBytesPerSec)) {
            droppedFrames.incrementAndGet();
            return false;
        }
        nettyChannel.writeAndFlush(new TextWebSocketFrame(json));
        return true;
    }

    public boolean sendBinary(ByteBuf frameBytes, boolean coalescable, int maxBytesPerSec) {
        if (!isOpen() || frameBytes == null) {
            if (frameBytes != null) {
                frameBytes.release();
            }
            return false;
        }
        int len = frameBytes.readableBytes();
        boolean writable = nettyChannel.isWritable();
        if (!writable) {
            if (consecutiveUnwritable.incrementAndGet() >= MAX_CONSECUTIVE_UNWRITABLE) {
                frameBytes.release();
                droppedFrames.incrementAndGet();
                close();
                return false;
            }
            if (coalescable) {
                frameBytes.release();
                droppedFrames.incrementAndGet();
                return false;
            }
        } else {
            consecutiveUnwritable.set(0);
        }
        if (coalescable && !consumeBandwidth(len, maxBytesPerSec)) {
            frameBytes.release();
            droppedFrames.incrementAndGet();
            return false;
        }
        nettyChannel.writeAndFlush(new BinaryWebSocketFrame(frameBytes));
        return true;
    }

    public static int utf8ByteLength(String s) {
        if (s == null || s.isEmpty()) {
            return 0;
        }
        int len = s.length();
        int bytes = 0;
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c <= 0x7F) {
                bytes++;
            } else if (c <= 0x7FF) {
                bytes += 2;
            } else if (Character.isHighSurrogate(c) && (i + 1) < len && Character.isLowSurrogate(s.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }

    private boolean consumeBandwidth(int bytes, int limitPerSec) {
        long sec = System.currentTimeMillis() / 1000L;
        long prev = windowSecond.get();
        if (prev != sec && windowSecond.compareAndSet(prev, sec)) {
            bytesInSecond.set(0);
        }
        return bytesInSecond.addAndGet(bytes) <= limitPerSec;
    }

    public void close() {
        channelAllocator.releaseAll();
        subscriptions.clear();
        if (nettyChannel != null && nettyChannel.isOpen()) {
            nettyChannel.close();
        }
    }
}
