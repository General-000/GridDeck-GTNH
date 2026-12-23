package com.general000.griddeck.ext.quest.model;

/**
 * Pure DTO representing a BetterQuesting quest line (chapter) summary with per-player progress.
 */
public final class QuestLineSummary {

    public String lineId;
    public String name;
    public String enName = "";
    public String colorCode;
    public String description;
    public String iconKey;
    public int order;
    public int completedCount;
    public int totalCount;
    public int unclaimedCount;

    public QuestLineSummary() {}
}
