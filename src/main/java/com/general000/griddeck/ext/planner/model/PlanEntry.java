package com.general000.griddeck.ext.planner.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Persistent base production plan / stage checklist entry stored in {@code ctx.dataDir()/plans.json}.
 * Pure Java POJO with zero Minecraft / mod dependencies.
 */
public final class PlanEntry {

    public String id = "";
    public String title = "";
    public String group = "";
    public String notes = "";
    public String owner = "";
    public boolean done = false;
    public String priority = "normal";
    public long createdAt = 0L;
    public long updatedAt = 0L;
    public List<PlanTarget> targets = new ArrayList<PlanTarget>();

    public PlanEntry() {}

    public PlanEntry copy() {
        PlanEntry c = new PlanEntry();
        c.id = this.id;
        c.title = this.title;
        c.group = this.group;
        c.notes = this.notes;
        c.owner = this.owner;
        c.done = this.done;
        c.priority = this.priority;
        c.createdAt = this.createdAt;
        c.updatedAt = this.updatedAt;
        c.targets = new ArrayList<PlanTarget>();
        if (this.targets != null) {
            for (int i = 0; i < this.targets.size(); i++) {
                PlanTarget t = this.targets.get(i);
                if (t != null) {
                    c.targets.add(t.copy());
                }
            }
        }
        return c;
    }
}
