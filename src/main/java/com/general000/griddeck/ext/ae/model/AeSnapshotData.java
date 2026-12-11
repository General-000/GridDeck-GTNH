package com.general000.griddeck.ext.ae.model;

import java.util.Collections;
import java.util.List;

/**
 * Snapshot bundle produced by {@code ext/ae/bridge/} and consumed by {@code ext/ae/service/}.
 */
public final class AeSnapshotData {
    public AeNetworkSummary overview;
    public List<AeStackTypeInfo> stackTypes = Collections.emptyList();
    public List<AeStackEntry> items = Collections.emptyList();
    public List<AeTerminalInfo> terminals = Collections.emptyList();
}
