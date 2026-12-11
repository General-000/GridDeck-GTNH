package com.general000.griddeck.core.spi;

import java.util.Collection;

/**
 * Read-only view of authenticated WebSocket sessions exposed to extensions.
 */
public interface SessionQuery {

    int activeSessionCount();

    boolean isSessionConnected(String sessionId);

    String getUsername(String sessionId);

    boolean isOp(String sessionId);

    Collection<String> getSubscribers(String subTopic);
}
