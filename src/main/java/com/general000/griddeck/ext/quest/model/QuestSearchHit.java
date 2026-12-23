package com.general000.griddeck.ext.quest.model;

/**
 * Pure DTO representing one matching quest returned by cross-chapter quest search ({@code ext.quest.search}).
 */
public final class QuestSearchHit {

    public String questId = "";
    public String name = "";
    public String enName = "";
    public String colorCode = "";
    public String lineId = "";
    public String lineName = "";
    public String state = "";
    public boolean isMain;
    public String iconKey = "";

    public QuestSearchHit() {}

    public QuestSearchHit(String questId, String name, String enName, String colorCode,
        String lineId, String lineName, String state, boolean isMain, String iconKey) {
        this.questId = questId != null ? questId : "";
        this.name = name != null ? name : "";
        this.enName = enName != null ? enName : "";
        this.colorCode = colorCode != null ? colorCode : "";
        this.lineId = lineId != null ? lineId : "";
        this.lineName = lineName != null ? lineName : "";
        this.state = state != null ? state : "";
        this.isMain = isMain;
        this.iconKey = iconKey != null ? iconKey : "";
    }
}
