package com.general000.griddeck.ext.quest.model;

/**
 * Pure DTO representing an item or fluid entry inside a quest task requirement or quest reward.
 * <p>
 * {@link #nbtBase64} is marked {@code transient} so exact NBT payloads are available to
 * {@code QuestCoordinatorService} for {@code ae.storage.transfer.v1} without bloating JSON responses.
 */
public final class QuestItemRequirement {

    public int index;
    public String stackType;
    public String key;
    public String iconKey;
    public String displayName;
    public String oreDict;
    public long required;
    public long progress;
    public long remaining;
    public long aeStock;
    public boolean enoughInAe;
    public boolean craftableInAe;
    public String unit;
    public boolean hasNbt;
    public transient String nbtBase64;

    public QuestItemRequirement() {}
}
