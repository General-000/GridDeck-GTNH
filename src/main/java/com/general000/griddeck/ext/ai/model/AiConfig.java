package com.general000.griddeck.ext.ai.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Persistent server-side configuration for {@code ext.ai} stored in {@code config.json}.
 * Contains zero API keys; secrets reside strictly in Core's encrypted SecretVault.
 */
public final class AiConfig {

    public static final int MAX_PROFILES = 8;
    public static final int DEFAULT_MAX_HISTORY_TURNS = 20;
    public static final int MIN_HISTORY_TURNS = 4;
    public static final int MAX_HISTORY_TURNS = 60;

    public int schemaVersion = 1;
    public boolean sharedEnabled = true;
    public boolean allowBrowserDirect = false;
    public int maxHistoryTurns = DEFAULT_MAX_HISTORY_TURNS;
    public String systemPromptExtra = "";
    public List<AiProfile> profiles = new ArrayList<AiProfile>();

    public AiConfig() {}

    public AiConfig copy() {
        AiConfig c = new AiConfig();
        c.schemaVersion = schemaVersion;
        c.sharedEnabled = sharedEnabled;
        c.allowBrowserDirect = allowBrowserDirect;
        c.maxHistoryTurns = maxHistoryTurns;
        c.systemPromptExtra = systemPromptExtra != null ? systemPromptExtra : "";
        c.profiles = new ArrayList<AiProfile>();
        if (profiles != null) {
            for (int i = 0; i < profiles.size(); i++) {
                AiProfile p = profiles.get(i);
                if (p != null) {
                    c.profiles.add(p.copy());
                }
            }
        }
        return c;
    }
}
