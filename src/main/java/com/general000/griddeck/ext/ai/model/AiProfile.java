package com.general000.griddeck.ext.ai.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Configuration metadata for a single server-shared LLM provider profile.
 * <p>
 * API keys are NEVER stored in this DTO or persisted to {@code config.json}; they are stored
 * exclusively in Core's AES-256-GCM {@code SecretVault} under {@code profile_<id>}.
 */
public final class AiProfile {

    public String id;
    public String name;
    public String protocol = "openai";
    public String baseUrl = "";
    public String model = "";
    public boolean enabled = true;
    public int priority = 1;
    public int timeoutSec = 35;

    public AiProfile() {}

    public AiProfile(String id, String name, String protocol, String baseUrl, String model,
        boolean enabled, int priority, int timeoutSec) {
        this.id = id;
        this.name = name;
        this.protocol = protocol != null ? protocol : "openai";
        this.baseUrl = baseUrl != null ? baseUrl : "";
        this.model = model != null ? model : "";
        this.enabled = enabled;
        this.priority = priority;
        this.timeoutSec = timeoutSec;
    }

    public AiProfile copy() {
        return new AiProfile(id, name, protocol, baseUrl, model, enabled, priority, timeoutSec);
    }

    /**
     * Full OP view of this profile including endpoint URL and masked secret preview (never raw key).
     */
    public Map<String, Object> toMaskedMap(boolean configured, String masked) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", id != null ? id : "");
        m.put("name", name != null ? name : "");
        m.put("protocol", protocol != null ? protocol : "openai");
        m.put("baseUrl", baseUrl != null ? baseUrl : "");
        m.put("model", model != null ? model : "");
        m.put("enabled", Boolean.valueOf(enabled));
        m.put("priority", Integer.valueOf(priority));
        m.put("timeoutSec", Integer.valueOf(timeoutSec));
        m.put("apiKeyConfigured", Boolean.valueOf(configured));
        m.put("apiKeyMasked", configured && masked != null ? masked : "");
        return m;
    }

    /**
     * Sanitized non-OP summary view omitting endpoint URLs and masked secret tails.
     */
    public Map<String, Object> toSanitizedSummaryMap(boolean configured) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", id != null ? id : "");
        m.put("name", name != null ? name : "");
        m.put("protocol", protocol != null ? protocol : "openai");
        m.put("model", model != null ? model : "");
        m.put("enabled", Boolean.valueOf(enabled));
        m.put("priority", Integer.valueOf(priority));
        m.put("apiKeyConfigured", Boolean.valueOf(configured));
        return m;
    }
}
