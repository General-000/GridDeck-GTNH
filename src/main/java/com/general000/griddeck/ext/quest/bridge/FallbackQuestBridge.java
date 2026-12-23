package com.general000.griddeck.ext.quest.bridge;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import com.general000.griddeck.ext.quest.model.QuestDetail;
import com.general000.griddeck.ext.quest.model.QuestGraphData;
import com.general000.griddeck.ext.quest.model.QuestLineSummary;
import com.general000.griddeck.ext.quest.model.QuestSearchHit;
import com.general000.griddeck.ext.quest.model.QuestSubmitInput;
import com.general000.griddeck.ext.quest.model.QuestTaskApplyResult;

/**
 * Safe no-op fallback {@link QuestBridge} used when vanilla GTNH BetterQuesting is not loaded
 * or reflection probing fails.
 */
public final class FallbackQuestBridge implements QuestBridge {

    private final String reason;

    public FallbackQuestBridge(String reason) {
        this.reason = (reason == null || reason.trim().isEmpty())
            ? "BetterQuesting 未安装或反射探测未就绪"
            : reason.trim();
    }

    @Override
    public boolean isAvailable() {
        return false;
    }

    @Override
    public String unavailableReason() {
        return reason;
    }

    @Override
    public String getHealthStatus() {
        return "FAILED";
    }

    @Override
    public String getDetectedVersion() {
        return BqApiProbe.detectBetterQuestingModVersion();
    }

    @Override
    public String getHealthDetail() {
        return reason;
    }

    @Override
    public String resolvePlayerUuid(String playerName) {
        if (playerName == null || playerName.trim().isEmpty()) {
            return null;
        }
        String clean = playerName.trim();
        try {
            return UUID.fromString(clean).toString();
        } catch (IllegalArgumentException ignored) {
            return UUID.nameUUIDFromBytes(("OfflinePlayer:" + clean).getBytes(StandardCharsets.UTF_8)).toString();
        }
    }

    @Override
    public List<QuestLineSummary> listQuestLinesOnMainThread(String playerName) {
        return Collections.emptyList();
    }

    @Override
    public QuestGraphData getQuestLineGraphOnMainThread(String lineId, String playerName) {
        return null;
    }

    @Override
    public QuestDetail getQuestDetailOnMainThread(String questId, String playerName) {
        return null;
    }

    @Override
    public QuestTaskApplyResult markCheckboxCompleteOnMainThread(String questId, int taskIndex, String playerName) {
        return QuestTaskApplyResult.failure(reason);
    }

    @Override
    public QuestTaskApplyResult markDetectTaskCompleteOnMainThread(String questId, int taskIndex, String playerName) {
        return QuestTaskApplyResult.failure(reason);
    }

    @Override
    public QuestTaskApplyResult submitTaskOnMainThread(String questId, int taskIndex, List<QuestSubmitInput> inputs,
        String playerName) {
        QuestTaskApplyResult res = QuestTaskApplyResult.failure(reason);
        if (inputs != null) {
            for (QuestSubmitInput in : inputs) {
                if (in != null && in.count > 0L) {
                    res.unconsumedByReqIndex.put(Integer.valueOf(in.requirementIndex), Long.valueOf(in.count));
                }
            }
        }
        return res;
    }

    @Override
    public boolean markQuestClaimedAndSyncPartyOnMainThread(String questId, String playerName) {
        return false;
    }

    @Override
    public int getTotalQuestCountOnMainThread() {
        return 0;
    }

    @Override
    public List<QuestSearchHit> searchQuestsOnMainThread(String query, String stateFilter, boolean mainOnly,
        int limit, String playerName) {
        return Collections.emptyList();
    }

    @Override
    public List<String> listUnclaimedQuestIdsOnMainThread(String lineIdFilter, String playerName) {
        return Collections.emptyList();
    }
}
