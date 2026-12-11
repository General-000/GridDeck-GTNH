package com.general000.griddeck.core.spi;

import com.google.gson.JsonElement;

/**
 * Handler for JSON text messages routed under {@code ext.<extId>.<action>}.
 */
public interface ExtensionMessageHandler {

    /**
     * Handles an extension action request.
     *
     * @param sessionId unique WS session identifier
     * @param username authenticated player username
     * @param op whether the caller is an OP
     * @param payload parsed JSON payload (may be null)
     * @return optional response object serialized into {@code <type>.result}; may be null
     */
    Object handle(String sessionId, String username, boolean op, JsonElement payload) throws Exception;
}
