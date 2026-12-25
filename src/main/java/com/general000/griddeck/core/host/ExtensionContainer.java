package com.general000.griddeck.core.host;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.general000.griddeck.core.spi.AccessMode;
import com.general000.griddeck.core.spi.BinaryMessageHandler;
import com.general000.griddeck.core.spi.ExtensionMessageHandler;
import com.general000.griddeck.core.spi.ExtensionState;
import com.general000.griddeck.core.spi.GridDeckExtension;

/**
 * Runtime isolation shell wrapping a single {@link GridDeckExtension}.
 */
public final class ExtensionContainer {

    private static final int MAX_RECENT_ERRORS = 5;

    public static final class TextHandlerBinding {
        public final ExtensionMessageHandler handler;
        public final AccessMode accessMode;

        public TextHandlerBinding(ExtensionMessageHandler handler, AccessMode accessMode) {
            this.handler = handler;
            this.accessMode = accessMode == null ? AccessMode.WRITE_OWNER : accessMode;
        }
    }

    public final String id;
    public final GridDeckExtension extension;
    public final CircuitBreaker circuitBreaker = new CircuitBreaker();
    public final ExtensionQuota quota = new ExtensionQuota();

    private volatile ExtensionState state = ExtensionState.DISCOVERED;
    private volatile String statusReason = "";
    private volatile String sourceLocation = "";
    private volatile boolean runtimeOverride = false;
    private volatile BlockPlaceholderGuard registrationGuard;

    private final Map<String, TextHandlerBinding> textHandlers = new ConcurrentHashMap<String, TextHandlerBinding>();
    private volatile BinaryMessageHandler binaryHandler;
    private volatile AccessMode binaryAccessMode = AccessMode.WRITE_OWNER;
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

    public String getSourceLocation() {
        return sourceLocation;
    }

    public void setSourceLocation(String sourceLocation) {
        this.sourceLocation = sourceLocation == null ? "" : sourceLocation;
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
        putTextHandler(action, AccessMode.WRITE_OWNER, handler);
    }

    public void putTextHandler(String action, AccessMode mode, ExtensionMessageHandler handler) {
        textHandlers.put(action, new TextHandlerBinding(handler, mode));
    }

    public ExtensionMessageHandler getTextHandler(String action) {
        TextHandlerBinding binding = textHandlers.get(action);
        return binding != null ? binding.handler : null;
    }

    public TextHandlerBinding getTextHandlerBinding(String action) {
        return textHandlers.get(action);
    }

    public AccessMode getTextHandlerAccessMode(String action) {
        TextHandlerBinding binding = textHandlers.get(action);
        return binding != null ? binding.accessMode : AccessMode.WRITE_OWNER;
    }

    public void setBinaryHandler(BinaryMessageHandler handler) {
        setBinaryHandler(AccessMode.WRITE_OWNER, handler);
    }

    public void setBinaryHandler(AccessMode mode, BinaryMessageHandler handler) {
        this.binaryAccessMode = mode == null ? AccessMode.WRITE_OWNER : mode;
        this.binaryHandler = handler;
    }

    public BinaryMessageHandler getBinaryHandler() {
        return binaryHandler;
    }

    public AccessMode getBinaryAccessMode() {
        return binaryAccessMode;
    }

    public void clearHandlers() {
        textHandlers.clear();
        binaryHandler = null;
        binaryAccessMode = AccessMode.WRITE_OWNER;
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
