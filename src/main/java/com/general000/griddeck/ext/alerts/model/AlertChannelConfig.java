package com.general000.griddeck.ext.alerts.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Non-sensitive notification channel configuration persisted in {@code ctx.dataDir()/channels.json}.
 * <p>
 * Security invariant: Webhook URLs are NEVER stored in this object or written to {@code channels.json}.
 * Webhook URLs live strictly in Core's AES-256-GCM SecretVault via {@code ctx.putSecret("webhook_url", url)}.
 */
public final class AlertChannelConfig {

    public boolean webPushEnabled = true;
    public boolean browserNotifyHint = true;
    public boolean inGameChatEnabled = true;
    public boolean webhookEnabled = false;
    public String webhookTemplate = "generic";
    public String minWebhookSeverity = "warn";

    public AlertChannelConfig() {}

    public AlertChannelConfig copy() {
        AlertChannelConfig c = new AlertChannelConfig();
        c.webPushEnabled = this.webPushEnabled;
        c.browserNotifyHint = this.browserNotifyHint;
        c.inGameChatEnabled = this.inGameChatEnabled;
        c.webhookEnabled = this.webhookEnabled;
        c.webhookTemplate = this.webhookTemplate;
        c.minWebhookSeverity = this.minWebhookSeverity;
        return c;
    }

    public Map<String, Object> toMaskedMap(boolean webhookConfigured, String webhookMasked) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("webPushEnabled", Boolean.valueOf(webPushEnabled));
        m.put("browserNotifyHint", Boolean.valueOf(browserNotifyHint));
        m.put("inGameChatEnabled", Boolean.valueOf(inGameChatEnabled));
        m.put("webhookEnabled", Boolean.valueOf(webhookEnabled));
        m.put("webhookTemplate", webhookTemplate != null ? webhookTemplate : "generic");
        m.put("minWebhookSeverity", minWebhookSeverity != null ? minWebhookSeverity : "warn");
        m.put("webhookConfigured", Boolean.valueOf(webhookConfigured));
        m.put("webhookMasked", (webhookConfigured && webhookMasked != null) ? webhookMasked : "");
        return m;
    }
}
