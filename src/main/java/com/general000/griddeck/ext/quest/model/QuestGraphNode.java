package com.general000.griddeck.ext.quest.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure DTO representing a single quest node placed on a BetterQuesting quest line canvas.
 */
public final class QuestGraphNode {

    public static final String STATE_LOCKED = "LOCKED";
    public static final String STATE_UNLOCKED = "UNLOCKED";
    public static final String STATE_UNCLAIMED = "UNCLAIMED";
    public static final String STATE_COMPLETED = "COMPLETED";

    public String questId;
    public int x;
    public int y;
    public int sizeX;
    public int sizeY;
    public String name;
    public String enName = "";
    public String colorCode;
    public boolean isMain;
    public String iconKey;
    public String state;
    public List<String> prereqs = new ArrayList<String>();
    public List<QuestExternalPrereq> externalPrereqs = new ArrayList<QuestExternalPrereq>();

    public QuestGraphNode() {}
}
