package com.general000.griddeck.ext.ae.service;

import java.util.concurrent.ConcurrentHashMap;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Shared fatal-error guard and first-occurrence warning helper for {@code ext.ae}.
 * Ensures {@link VirtualMachineError} is ALWAYS rethrown and reflection/bridge failures
 * surface once at {@code WARN} instead of being silently swallowed.
 */
public final class AeGuard {

    private static final Logger DEFAULT_LOG = LogManager.getLogger("GridDeck:ae");
    private static final int MAX_LOGGED_KEYS = 256;
    private static final ConcurrentHashMap<String, Boolean> LOGGED_ONCE = new ConcurrentHashMap<String, Boolean>();

    private AeGuard() {}

    /**
     * Immediately rethrows fatal JVM errors ({@link OutOfMemoryError}, {@link StackOverflowError}, etc.).
     */
    public static void rethrowIfFatal(Throwable t) {
        if (t instanceof VirtualMachineError) {
            throw (VirtualMachineError) t;
        }
    }

    /**
     * Rethrows {@link VirtualMachineError} and logs the first occurrence of {@code key} at {@code WARN}.
     */
    public static void warnOnce(Logger log, String key, String context, Throwable t) {
        rethrowIfFatal(t);
        if (t == null) {
            return;
        }
        String dedupKey = (key != null && !key.isEmpty()) ? key : context;
        if (dedupKey != null && LOGGED_ONCE.size() < MAX_LOGGED_KEYS
            && LOGGED_ONCE.putIfAbsent(dedupKey, Boolean.TRUE) == null) {
            Logger target = log != null ? log : DEFAULT_LOG;
            if (target != null) {
                target.warn("[ext.ae] {} ({}): {}",
                    context != null ? context : dedupKey,
                    t.getClass().getSimpleName(),
                    t.getMessage());
            }
        }
    }

    public static void warnOnce(String key, String context, Throwable t) {
        warnOnce(null, key, context, t);
    }
}
