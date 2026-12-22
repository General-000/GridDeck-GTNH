package com.general000.griddeck.core.ops;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reserved extension slot for optional QQ Group Bot adapters (QQ Official WebSocket Gateway / OneBot v11).
 * Keeps Core clean and ready for plug-and-play activation when enabled in a future extension.
 */
public final class QqBotSpiRegistry {

    public interface QqBotAdapter {
        String adapterId();
        String displayName();
        String protocol();
        boolean isConnected();
        Map<String, Object> getStatusSnapshot();
    }

    private volatile QqBotAdapter activeAdapter;

    public void registerAdapter(QqBotAdapter adapter) {
        this.activeAdapter = adapter;
    }

    public void unregisterAdapter(String adapterId) {
        QqBotAdapter cur = this.activeAdapter;
        if (cur != null && cur.adapterId().equals(adapterId)) {
            this.activeAdapter = null;
        }
    }

    public Map<String, Object> buildStatusSnapshot(boolean secretVaultReady) {
        QqBotAdapter adapter = this.activeAdapter;
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("installed", Boolean.valueOf(adapter != null));
        out.put("secretVaultReady", Boolean.valueOf(secretVaultReady));
        out.put("supportedProtocols", new String[] { "qq_official_ws", "onebot_v11" });
        if (adapter == null) {
            out.put("state", "RESERVED");
            out.put("message", "QQ 群机器人扩展位已就绪（AES-256-GCM 密钥库与审计框架已备好，后续安装 QQ 扩展即可免改内核启用）。");
        } else {
            out.put("state", adapter.isConnected() ? "CONNECTED" : "DISCONNECTED");
            out.put("adapterId", adapter.adapterId());
            out.put("displayName", adapter.displayName());
            out.put("protocol", adapter.protocol());
            out.put("details", adapter.getStatusSnapshot());
        }
        return out;
    }
}
