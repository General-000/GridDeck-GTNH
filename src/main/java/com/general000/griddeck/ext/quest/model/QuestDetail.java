package com.general000.griddeck.ext.quest.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure DTO containing full details of a single BetterQuesting quest: metadata, state,
 * prerequisites, tasks (enriched with AE stock in coordinator), and rewards.
 */
public final class QuestDetail {

    public String questId;
    public String name;
    public String enName = "";
    public String colorCode;
    public String description;
    public String richDescription = "";
    public String lineId = "";
    public String lineName = "";
    public boolean isMain;
    public String iconKey;
    public String state;
    public String taskLogic;
    public String questLogic;
    public boolean repeatable;
    public boolean canSubmit;
    public boolean canClaimToAe;
    public String claimBlockReason;
    public String partyName = "";
    public List<String> partyMembers = new ArrayList<String>();
    public List<String> prereqs = new ArrayList<String>();
    public List<QuestExternalPrereq> prereqDetails = new ArrayList<QuestExternalPrereq>();
    public List<QuestExternalPrereq> dependents = new ArrayList<QuestExternalPrereq>();
    public List<QuestTaskDto> tasks = new ArrayList<QuestTaskDto>();
    public List<QuestRewardDto> rewards = new ArrayList<QuestRewardDto>();

    public QuestDetail() {}
}
