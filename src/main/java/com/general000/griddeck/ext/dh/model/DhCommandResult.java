package com.general000.griddeck.ext.dh.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Result of executing a validated OP-only {@code /dh ...} command on the Minecraft server main thread.
 */
public final class DhCommandResult {

    public boolean ok;
    public String command = "";
    public int resultCount;
    public String errorMessage = "";
    public final List<String> lines = new ArrayList<String>();

    public String outputPreview() {
        if (!lines.isEmpty()) {
            String first = lines.get(0);
            if (first != null && first.length() > 140) {
                return first.substring(0, 140) + "...";
            }
            return first == null ? "" : first;
        }
        if (errorMessage != null && !errorMessage.isEmpty()) {
            return errorMessage;
        }
        return "(no output)";
    }
}
