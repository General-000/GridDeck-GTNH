package com.general000.griddeck.ext.quest.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure DTO holding the full node/edge graph for a single BetterQuesting quest line.
 */
public final class QuestGraphData {

    public String lineId;
    public String name;
    public String enName = "";
    public String colorCode;
    public String description;
    public String richDescription = "";
    public int completedCount;
    public int totalCount;
    public int unclaimedCount;
    public List<QuestGraphNode> nodes = new ArrayList<QuestGraphNode>();
    public List<QuestGraphEdge> edges = new ArrayList<QuestGraphEdge>();

    public QuestGraphData() {}
}
