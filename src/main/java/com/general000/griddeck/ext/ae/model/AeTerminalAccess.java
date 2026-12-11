package com.general000.griddeck.ext.ae.model;

/**
 * Pure-Java DTO describing physical-terminal-gated access state for one AE network.
 */
public final class AeTerminalAccess {
    public boolean requirePhysicalTerminal = true;
    public boolean craftingUnlocked;
    public boolean patternUnlocked;
    public boolean patternExUnlocked;
    public boolean interfaceManageUnlocked;

    public int craftingOnline;
    public int patternOnline;
    public int patternExOnline;
    public int interfaceOnline;
    public long blankPatternCount;

    public static AeTerminalAccess evaluate(boolean requirePhysical, int craftingOnline, int patternOnline,
        int patternExOnline, int interfaceOnline, long blankPatternCount) {
        AeTerminalAccess a = new AeTerminalAccess();
        a.requirePhysicalTerminal = requirePhysical;
        a.craftingOnline = craftingOnline;
        a.patternOnline = patternOnline;
        a.patternExOnline = patternExOnline;
        a.interfaceOnline = interfaceOnline;
        a.blankPatternCount = Math.max(0L, blankPatternCount);

        if (!requirePhysical) {
            a.craftingUnlocked = true;
            a.patternUnlocked = true;
            a.patternExUnlocked = true;
            a.interfaceManageUnlocked = true;
        } else {
            a.craftingUnlocked = craftingOnline > 0;
            a.patternUnlocked = patternOnline > 0 || patternExOnline > 0;
            a.patternExUnlocked = patternExOnline > 0;
            a.interfaceManageUnlocked = interfaceOnline > 0;
        }
        return a;
    }
}
