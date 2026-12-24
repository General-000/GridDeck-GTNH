package com.general000.griddeck.ext.quest.bridge;

import java.util.Collections;
import java.util.List;

import com.general000.griddeck.ext.quest.model.QuestDetail;
import com.general000.griddeck.ext.quest.model.QuestGraphData;
import com.general000.griddeck.ext.quest.model.QuestLineSummary;
import com.general000.griddeck.ext.quest.model.QuestSearchHit;
import com.general000.griddeck.ext.quest.model.QuestSubmitInput;
import com.general000.griddeck.ext.quest.model.QuestTaskApplyResult;

/**
 * Pure Java bridge contract isolating BetterQuesting reflection and Minecraft 1.7.10 server types
 * strictly inside {@code ext/quest/bridge/}.
 * <p>
 * All {@code *OnMainThread} methods MUST be invoked on the Minecraft server main thread via
 * {@code ctx.runOnMainThread(...)}.
 */
public interface QuestBridge {

    boolean isAvailable();

    String unavailableReason();

    default String getHealthStatus() {
        return isAvailable() ? "ACTIVE" : "FAILED";
    }

    default String getDetectedVersion() {
        return BqApiProbe.detectBetterQuestingModVersion();
    }

    default String getHealthDetail() {
        return isAvailable() ? "BetterQuesting reflection bridge active" : unavailableReason();
    }

    String resolvePlayerUuid(String playerName);

    List<QuestLineSummary> listQuestLinesOnMainThread(String playerName);

    QuestGraphData getQuestLineGraphOnMainThread(String lineId, String playerName);

    QuestDetail getQuestDetailOnMainThread(String questId, String playerName);

    QuestTaskApplyResult markCheckboxCompleteOnMainThread(String questId, int taskIndex, String playerName);

    QuestTaskApplyResult markDetectTaskCompleteOnMainThread(String questId, int taskIndex, String playerName);

    QuestTaskApplyResult submitTaskOnMainThread(String questId, int taskIndex, List<QuestSubmitInput> inputs,
        String playerName);

    boolean markQuestClaimedAndSyncPartyOnMainThread(String questId, String playerName);

    /**
     * Rolls back a prior claim mark if AE reward injection failed after claiming.
     * Returns {@code true} if the quest was restored to unclaimed state.
     */
    default boolean unclaimQuestAndSyncPartyOnMainThread(String questId, String playerName) {
        return false;
    }

    /**
     * Verifies whether {@code playerA} and {@code playerB} belong to the same BetterQuesting party.
     */
    default boolean areSamePartyOnMainThread(String playerA, String playerB) {
        return playerA != null && playerB != null && !playerA.trim().isEmpty()
            && playerA.trim().equalsIgnoreCase(playerB.trim());
    }

    int getTotalQuestCountOnMainThread();

    default List<QuestSearchHit> searchQuestsOnMainThread(String query, String stateFilter, boolean mainOnly,
        int limit, String playerName) {
        return Collections.emptyList();
    }

    default List<String> listUnclaimedQuestIdsOnMainThread(String lineIdFilter, String playerName) {
        return Collections.emptyList();
    }
}
