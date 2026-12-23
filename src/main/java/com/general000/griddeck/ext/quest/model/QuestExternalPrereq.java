package com.general000.griddeck.ext.quest.model;

/**
 * Pure DTO representing a prerequisite quest located in another quest line (or unattached),
 * rendered as a dashed external ghost node in the quest roadmap.
 */
public final class QuestExternalPrereq {

    public String questId;
    public String name;
    public String enName = "";
    public String iconKey;
    public String state;
    public String sourceLineId;
    public String sourceLineName;
    public String lineId;
    public String lineName;

    public QuestExternalPrereq() {}

    public QuestExternalPrereq(String questId, String name, String iconKey, String state,
        String sourceLineId, String sourceLineName) {
        this.questId = questId;
        this.name = name;
        this.iconKey = iconKey;
        this.state = state;
        this.sourceLineId = sourceLineId;
        this.sourceLineName = sourceLineName;
        this.lineId = sourceLineId;
        this.lineName = sourceLineName;
    }

    public QuestExternalPrereq(String questId, String name, String enName, String iconKey, String state,
        String lineId, String lineName) {
        this(questId, name, iconKey, state, lineId, lineName);
        this.enName = enName != null ? enName : "";
    }
}
