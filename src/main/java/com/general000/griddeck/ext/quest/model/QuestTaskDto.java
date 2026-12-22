package com.general000.griddeck.ext.quest.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure DTO describing a single task inside a BetterQuesting quest.
 */
public final class QuestTaskDto {

    public static final String TYPE_RETRIEVAL = "retrieval";
    public static final String TYPE_FLUID = "fluid";
    public static final String TYPE_CHECKBOX = "checkbox";
    public static final String TYPE_OTHER = "other";

    public int index;
    public int taskId;
    public String type;
    public String className;
    public String title;
    public boolean consume;
    public boolean ignoreNbt;
    public boolean partialMatch;
    public boolean completed;
    public boolean submittable;
    public List<QuestItemRequirement> items = new ArrayList<QuestItemRequirement>();

    public QuestTaskDto() {}
}
