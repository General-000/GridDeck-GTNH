package com.general000.griddeck.core.spi;

/**
 * Declarative authorization mode for extension WebSocket text and binary message handlers.
 * Enforced centrally by Core's {@code MessageRouter} before dispatching to extensions.
 */
public enum AccessMode {
    /** Read-only action accessible to any authenticated session, including GUEST tokens. */
    READ_ONLY,
    /** Mutating or owner-scoped action requiring an authenticated OWNER or OP session (blocked for GUEST). */
    WRITE_OWNER,
    /** Privileged administrative action requiring live-verified OP status. */
    ADMIN_OP
}
