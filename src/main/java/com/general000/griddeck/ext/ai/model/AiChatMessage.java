package com.general000.griddeck.ext.ai.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Single conversation message stored in per-user bounded AI chat history.
 */
public final class AiChatMessage {

    public String id;
    public long ts;
    public String role; // "user" | "assistant"
    public String text;
    public String providerUsed;
    public String modelUsed;
    public boolean usedFallback;
    public List<String> toolTrace = new ArrayList<String>();
    public List<Map<String, Object>> focusTargets = new ArrayList<Map<String, Object>>();
    public Map<String, Object> confirmation; // nullable

    public AiChatMessage() {}

    public AiChatMessage copy() {
        AiChatMessage c = new AiChatMessage();
        c.id = id;
        c.ts = ts;
        c.role = role;
        c.text = text;
        c.providerUsed = providerUsed;
        c.modelUsed = modelUsed;
        c.usedFallback = usedFallback;
        c.toolTrace = toolTrace != null ? new ArrayList<String>(toolTrace) : new ArrayList<String>();
        c.focusTargets = new ArrayList<Map<String, Object>>();
        if (focusTargets != null) {
            for (int i = 0; i < focusTargets.size(); i++) {
                Map<String, Object> ft = focusTargets.get(i);
                if (ft != null) {
                    c.focusTargets.add(new LinkedHashMap<String, Object>(ft));
                }
            }
        }
        c.confirmation = confirmation != null ? new LinkedHashMap<String, Object>(confirmation) : null;
        return c;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", id != null ? id : "");
        m.put("ts", Long.valueOf(ts));
        m.put("role", role != null ? role : "assistant");
        m.put("text", text != null ? text : "");
        m.put("providerUsed", providerUsed != null ? providerUsed : "");
        m.put("modelUsed", modelUsed != null ? modelUsed : "");
        m.put("usedFallback", Boolean.valueOf(usedFallback));
        m.put("toolTrace", toolTrace != null ? new ArrayList<String>(toolTrace) : new ArrayList<String>());
        m.put("focusTargets", focusTargets != null
            ? new ArrayList<Map<String, Object>>(focusTargets)
            : new ArrayList<Map<String, Object>>());
        if (confirmation != null) {
            m.put("confirmation", new LinkedHashMap<String, Object>(confirmation));
        }
        return m;
    }
}
