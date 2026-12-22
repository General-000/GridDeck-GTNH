package com.general000.griddeck.ext.quest.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Outcome returned by {@code QuestBridge} task submission/completion calls on the server main thread.
 * <p>
 * {@link #unconsumedByReqIndex} reports exact unconsumed quantities so the coordinator can atomically
 * refund any rejected or partial remainder back to AE storage.
 */
public final class QuestTaskApplyResult {

    public boolean ok;
    public boolean taskCompleted;
    public boolean questCompleted;
    public String newQuestState;
    public String message;
    public Map<Integer, Long> consumedByReqIndex = new LinkedHashMap<Integer, Long>();
    public Map<Integer, Long> unconsumedByReqIndex = new LinkedHashMap<Integer, Long>();

    public QuestTaskApplyResult() {}

    public static QuestTaskApplyResult failure(String message) {
        QuestTaskApplyResult r = new QuestTaskApplyResult();
        r.ok = false;
        r.message = message;
        return r;
    }
}
