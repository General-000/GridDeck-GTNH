package com.general000.griddeck.ext.quest.model;

/**
 * Pure DTO representing one item or fluid stack extracted into virtual escrow and handed to
 * {@code QuestBridge.submitTaskOnMainThread}.
 */
public final class QuestSubmitInput {

    public int requirementIndex;
    public String stackType;
    public String key;
    public long count;
    public String nbtBase64;

    public QuestSubmitInput() {}

    public QuestSubmitInput(int requirementIndex, String stackType, String key, long count, String nbtBase64) {
        this.requirementIndex = requirementIndex;
        this.stackType = stackType;
        this.key = key;
        this.count = count;
        this.nbtBase64 = nbtBase64;
    }
}
