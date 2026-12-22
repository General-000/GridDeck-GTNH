package com.general000.griddeck.ext.quest.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure DTO describing a single reward inside a BetterQuesting quest.
 */
public final class QuestRewardDto {

    public static final String TYPE_ITEM = "item";
    public static final String TYPE_CHOICE = "choice";
    public static final String TYPE_OTHER = "other";

    public int index;
    public int rewardId;
    public String type;
    public String className;
    public String title;
    public boolean aeClaimable;
    public List<QuestItemRequirement> items = new ArrayList<QuestItemRequirement>();

    public QuestRewardDto() {}
}
