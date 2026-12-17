package com.general000.griddeck.ext.rts.service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.ext.rts.model.RtsAnchorInfo;

/**
 * Pure-Java cross-extension AE restock integration strictly via Core {@code ContractBus}
 * ({@code ae.storage.query.v1} &amp; {@code ae.craft.v1}) with ZERO {@code ext.ae} code imports.
 * Degrades cleanly if {@code ext.ae} is disabled or absent.
 */
public final class RtsAeBridgeService {

    public static final String MOD_AELINK = "aelink";
    private static final String CONTRACT_QUERY = "ae.storage.query.v1";
    private static final String CONTRACT_CRAFT = "ae.craft.v1";

    private final GridDeckContext ctx;
    private final RtsSettingsStore settingsStore;
    private final RtsAnchorRegistry anchorRegistry;

    public RtsAeBridgeService(GridDeckContext ctx, RtsSettingsStore settingsStore, RtsAnchorRegistry anchorRegistry) {
        this.ctx = ctx;
        this.settingsStore = settingsStore;
        this.anchorRegistry = anchorRegistry;
    }

    public Map<String, Object> getStatus(String anchorId) {
        boolean queryAvail = ctx.contracts() != null && ctx.contracts().isAvailable(CONTRACT_QUERY);
        boolean craftAvail = ctx.contracts() != null && ctx.contracts().isAvailable(CONTRACT_CRAFT);
        boolean requireMod = settingsStore.snapshot().requireNodeToolModules;
        boolean hasMod = false;
        if (anchorId != null && !anchorId.isEmpty()) {
            RtsAnchorInfo anchor = anchorRegistry.findAnchor(anchorId);
            hasMod = anchor != null && anchor.modules != null && anchor.modules.contains(MOD_AELINK);
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("aeAvailable", Boolean.valueOf(queryAvail && craftAvail));
        out.put("queryAvailable", Boolean.valueOf(queryAvail));
        out.put("craftAvailable", Boolean.valueOf(craftAvail));
        out.put("requireNodeToolModules", Boolean.valueOf(requireMod));
        out.put("hasAeLinkModule", Boolean.valueOf(hasMod));
        out.put("unlocked", Boolean.valueOf(queryAvail && craftAvail && (!requireMod || hasMod)));
        return out;
    }

    public Map<String, Object> queryStorage(String anchorId, String bridgeId, String key) {
        Map<String, Object> gate = checkGate(anchorId, CONTRACT_QUERY);
        if (gate != null) return gate;

        Map<String, Object> req = new LinkedHashMap<String, Object>();
        if (bridgeId != null && !bridgeId.trim().isEmpty()) req.put("bridgeId", bridgeId.trim());
        if (key != null && !key.trim().isEmpty()) req.put("key", key.trim());

        try {
            ContractResult r = ctx.contracts().call(CONTRACT_QUERY, req, 2_500L).get(3, TimeUnit.SECONDS);
            return wrapContractResult(r);
        } catch (Exception e) {
            return err("contract_timeout", "查询 AE 库存超时: " + e.getMessage());
        }
    }

    public Map<String, Object> orderRestock(String anchorId, String bridgeId, String key, long amount,
        boolean ignoreMissing, boolean liteMode, String username, String sourceLabel) {

        Map<String, Object> gate = checkGate(anchorId, CONTRACT_CRAFT);
        if (gate != null) return gate;

        if (key == null || key.trim().isEmpty()) {
            return err("bad_request", "缺少物品 key");
        }
        if (amount <= 0L || amount > 1_000_000L) {
            return err("bad_request", "补货数量必须在 1..1,000,000 范围内");
        }

        Map<String, Object> req = new LinkedHashMap<String, Object>();
        req.put("action", "request");
        if (bridgeId != null && !bridgeId.trim().isEmpty()) req.put("bridgeId", bridgeId.trim());
        req.put("key", key.trim());
        req.put("amount", Long.valueOf(amount));
        req.put("ignoreMissing", Boolean.valueOf(ignoreMissing));
        req.put("liteMode", Boolean.valueOf(liteMode));
        req.put("requester", "rts:" + username + (sourceLabel != null && !sourceLabel.isEmpty() ? ("@" + sourceLabel) : ""));

        try {
            ContractResult r = ctx.contracts().call(CONTRACT_CRAFT, req, 25_000L).get(26, TimeUnit.SECONDS);
            if (ctx.logger() != null) {
                ctx.logger().info("[ext.rts][AUDIT] AE restock order user={} anchor={} key={} amount={} ok={}",
                    username, anchorId, key, Long.valueOf(amount), Boolean.valueOf(r.isOk()));
            }
            return wrapContractResult(r);
        } catch (Exception e) {
            return err("contract_timeout", "调用 AE 合成下单超时: " + e.getMessage());
        }
    }

    private Map<String, Object> checkGate(String anchorId, String contractKey) {
        if (ctx.contracts() == null || !ctx.contracts().isAvailable(contractKey)) {
            return err("ae_unavailable", "AE 终端扩展 (ext.ae) 当前未启用或契约不可用");
        }
        RtsSettingsStore.Data cfg = settingsStore.snapshot();
        if (cfg.requireNodeToolModules) {
            RtsAnchorInfo anchor = (anchorId != null && !anchorId.isEmpty()) ? anchorRegistry.findAnchor(anchorId) : null;
            if (anchor == null) {
                return err("not_found", "未找到指定的 RTS 节点");
            }
            if (anchor.modules == null || !anchor.modules.contains(MOD_AELINK)) {
                return err("missing_module",
                    "当前节点未安装「RTS 物流联动模块卡」（请在游戏中手持模块卡右键节点安装，或由 OP 关闭模块门禁）");
            }
        }
        return null;
    }

    private static Map<String, Object> wrapContractResult(ContractResult r) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.valueOf(r.isOk()));
        out.put("data", r.getData());
        if (!r.isOk()) {
            out.put("code", r.getErrorCode() != null ? r.getErrorCode() : "contract_error");
            out.put("message", r.getErrorMessage() != null ? r.getErrorMessage() : "契约执行失败");
        }
        return out;
    }

    private static Map<String, Object> err(String code, String message) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.FALSE);
        out.put("code", code);
        out.put("message", message);
        return out;
    }
}
