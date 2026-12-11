package com.general000.griddeck.core.spi;

/**
 * Handler for inbound WebSocket binary frames routed by extension-owned Channel.
 */
public interface BinaryMessageHandler {

    void onBinaryFrame(String sessionId, String subTopic, byte op, int seq, int flags, byte[] payload) throws Exception;
}
