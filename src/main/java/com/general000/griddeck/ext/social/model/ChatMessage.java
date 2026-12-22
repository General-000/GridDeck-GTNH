package com.general000.griddeck.ext.social.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Bounded chat history entry shared between Web UI and Minecraft in-game chat.
 * Pure Java POJO persisted in {@code ctx.dataDir()/chat-history.json}.
 */
public final class ChatMessage {

    public String id = "";
    public long ts = 0L;
    /** One of {@code "game"}, {@code "web"}, {@code "system"}, {@code "screenshot"}. */
    public String source = "system";
    public String sender = "";
    public String role = "";
    public String text = "";
    public String attachmentId = "";
    public String attachmentName = "";
    public boolean attachmentExpired = false;

    public ChatMessage() {}

    public ChatMessage(String id, long ts, String source, String sender, String role, String text,
        String attachmentId, String attachmentName, boolean attachmentExpired) {
        this.id = id != null ? id : "";
        this.ts = ts;
        this.source = source != null ? source : "system";
        this.sender = sender != null ? sender : "";
        this.role = role != null ? role : "";
        this.text = text != null ? text : "";
        this.attachmentId = attachmentId != null ? attachmentId : "";
        this.attachmentName = attachmentName != null ? attachmentName : "";
        this.attachmentExpired = attachmentExpired;
    }

    public ChatMessage copy() {
        return new ChatMessage(
            this.id,
            this.ts,
            this.source,
            this.sender,
            this.role,
            this.text,
            this.attachmentId,
            this.attachmentName,
            this.attachmentExpired);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", safeStr(id));
        m.put("ts", Long.valueOf(ts));
        m.put("source", safeStr(source));
        m.put("sender", safeStr(sender));
        m.put("role", safeStr(role));
        m.put("text", safeStr(text));
        m.put("attachmentId", safeStr(attachmentId));
        m.put("attachmentName", safeStr(attachmentName));
        m.put("attachmentExpired", Boolean.valueOf(attachmentExpired));
        return m;
    }

    private static String safeStr(String s) {
        return s != null ? s : "";
    }
}
