package com.general000.griddeck.ext.quest.model;

/**
 * Directed prerequisite edge ({@code from} -> {@code to}) in a quest line roadmap.
 */
public final class QuestGraphEdge {

    public String from;
    public String to;
    public boolean external;

    public QuestGraphEdge() {}

    public QuestGraphEdge(String from, String to, boolean external) {
        this.from = from;
        this.to = to;
        this.external = external;
    }
}
