package com.general000.griddeck.ext.ae.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java DTO representing one encoded crafting/processing pattern inside an ME Interface or Pattern Bus.
 */
public final class AePatternInfo {

    public static final class StackRef {
        public String key;
        public String displayName;
        public String enName;
        public String iconKey;
        public String stackType;
        public String unit;
        public long count;
    }

    public int slot;
    public boolean craftable;
    public List<StackRef> outputs = new ArrayList<StackRef>();
    public List<StackRef> inputs = new ArrayList<StackRef>();
}
