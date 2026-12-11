package com.general000.griddeck.core.host;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.general000.griddeck.core.spi.BinaryMessageHandler;
import com.general000.griddeck.core.spi.ExtensionMessageHandler;
import com.general000.griddeck.core.spi.ExtensionState;
import com.general000.griddeck.core.spi.GridDeckExtension;

/**
 * Runtime isolation shell wrapping a single {@link GridDeckExtension}.
 */
public final class ExtensionContainer {

    private static final int MAX_RECENT_ERRORS = 5;

    public final String id;
    public final GridDeckExtension extension;
    public final CircuitBreaker circuitBreaker = new CircuitBreaker();
    public final ExtensionQuota quota = new ExtensionQuota();

    private volatile ExtensionState state = ExtensionState.DISCOVERED;
    private volatile String statusReason = "";
    private volatile boolean runtimeOverride = false;
    private volatile BlockPlaceholderGuard registrationGuard;

    private final Map<String, ExtensionMessageHandler> textHandlers = new ConcurrentHashMap<String, ExtensionMessageHandler>();
    private volatile BinaryMessageHandler binaryHandler;
    private final Deque<String> recentErrors = new ArrayDeque<String>();

    public ExtensionContainer(String id, GridDeckExtension extension) {
        this.id = id;
        this.extension = extension;
    }

    public ExtensionState getState() {
        return state;
    }

    public void setState(ExtensionState next, String reason) {
        this.state = next;
        this.statusReason = reason == null ? "" : reason;
    }

    public String getStatusReason() {
        return statusReason;
    }

    public boolean isActive() {
        return state == ExtensionState.ENABLED || state == ExtensionState.DEGRADED;
    }

    public boolean isRuntimeOverride() {
        return runtimeOverride;
    }

    public void setRuntimeOverride(boolean runtimeOverride) {
        this.runtimeOverride = runtimeOverride;
    }

    public BlockPlaceholderGuard getRegistrationGuard() {
        return registrationGuard;
    }

    public void setRegistrationGuard(BlockPlaceholderGuard guard) {
        this.registrationGuard = guard;
    }

    public void putTextHandler(String action, ExtensionMessageHandler handler) {
        textHandlers.put(action, handler);
    }

    public ExtensionMessageHandler getTextHandler(String action) {
        return textHandlers.get(action);
    }

    public void setBinaryHandler(BinaryMessageHandler handler) {
        this.binaryHandler = handler;
    }

    public BinaryMessageHandler getBinaryHandler() {
        return binaryHandler;
    }

    public void clearHandlers() {
        textHandlers.clear();
        binaryHandler = null;
    }

    public synchronized void recordErrorSummary(String summary) {
        if (recentErrors.size() >= MAX_RECENT_ERRORS) {
            recentErrors.pollFirst();
        }
        recentErrors.addLast(summary);
    }

    public synchronized List<String> getRecentErrors() {
        return Collections.unmodifiableList(new ArrayList<String>(recentErrors));
    }
}
