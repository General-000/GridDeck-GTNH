package com.general000.griddeck.core.util;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import net.minecraft.command.ICommandSender;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.ChunkCoordinates;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IChatComponent;
import net.minecraft.world.World;

/**
 * Safe Minecraft 1.7.10 command execution wrapper that captures chat output AND reliably detects
 * command failure by checking BOTH {@code resultCount > 0} AND inspecting every emitted
 * {@link IChatComponent} (including siblings) for {@link EnumChatFormatting#RED} or
 * {@code commands.generic.*} translation keys.
 */
public final class ExtCommandUtil {

    public static final int DEFAULT_MAX_LINES = 60;

    public static final class CommandExecResult {
        public final boolean ok;
        public final int resultCount;
        public final List<String> lines;
        public final String errorReason;
        public final long durationMs;

        public CommandExecResult(boolean ok, int resultCount, List<String> lines, String errorReason, long durationMs) {
            this.ok = ok;
            this.resultCount = resultCount;
            this.lines = lines == null
                ? Collections.<String>emptyList()
                : Collections.unmodifiableList(new ArrayList<String>(lines));
            this.errorReason = errorReason == null ? "" : errorReason;
            this.durationMs = Math.max(0L, durationMs);
        }
    }

    private ExtCommandUtil() {}

    /**
     * Executes {@code cmd} using a virtual OP-capable {@link ICommandSender} named {@code senderName}.
     */
    public static CommandExecResult execute(MinecraftServer server, String senderName, String cmd) {
        World fallbackWorld = (server != null && server.worldServers != null && server.worldServers.length > 0)
            ? server.worldServers[0] : null;
        ICommandSender virtual = createVirtualSender(senderName, fallbackWorld, true);
        return execute(server, virtual, cmd);
    }

    /**
     * Executes {@code cmd} through {@code server.getCommandManager().executeCommand(...)} while capturing
     * emitted {@link IChatComponent}s and evaluating both return count and error chat diagnostics.
     */
    public static CommandExecResult execute(MinecraftServer server, ICommandSender sender, String cmd) {
        if (server == null || server.getCommandManager() == null) {
            return new CommandExecResult(false, 0, Collections.<String>emptyList(), "MinecraftServer unavailable", 0L);
        }
        String clean = stripLeadingSlashes(cmd);
        if (clean.isEmpty()) {
            return new CommandExecResult(false, 0, Collections.<String>emptyList(), "Empty command", 0L);
        }
        final World fallbackWorld = (server.worldServers != null && server.worldServers.length > 0)
            ? server.worldServers[0] : null;
        final ICommandSender baseSender = sender != null
            ? sender : createVirtualSender("GridDeck", fallbackWorld, true);

        final List<String> capturedLines = new ArrayList<String>();
        final boolean[] sawError = new boolean[] { false };
        final String[] firstErrorLine = new String[] { "" };

        ICommandSender capturing = new ICommandSender() {
            @Override
            public String getCommandSenderName() {
                return baseSender.getCommandSenderName();
            }

            @Override
            public IChatComponent func_145748_c_() {
                return baseSender.func_145748_c_();
            }

            @Override
            public void addChatMessage(IChatComponent component) {
                if (component != null) {
                    String text = component.getUnformattedText();
                    if (capturedLines.size() < DEFAULT_MAX_LINES) {
                        capturedLines.add(text);
                    }
                    if (isErrorComponent(component)) {
                        sawError[0] = true;
                        if (firstErrorLine[0].isEmpty() && text != null && !text.trim().isEmpty()) {
                            firstErrorLine[0] = text.trim();
                        }
                    }
                    if (sender != null) {
                        sender.addChatMessage(component);
                    }
                }
            }

            @Override
            public boolean canCommandSenderUseCommand(int permLevel, String commandName) {
                return baseSender.canCommandSenderUseCommand(permLevel, commandName);
            }

            @Override
            public ChunkCoordinates getPlayerCoordinates() {
                return baseSender.getPlayerCoordinates();
            }

            @Override
            public World getEntityWorld() {
                World w = baseSender.getEntityWorld();
                return w != null ? w : fallbackWorld;
            }
        };

        long startMs = System.currentTimeMillis();
        int count;
        try {
            count = server.getCommandManager().executeCommand(capturing, clean);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            long dur = Math.max(0L, System.currentTimeMillis() - startMs);
            String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            return new CommandExecResult(false, 0, capturedLines, msg, dur);
        }
        long dur = Math.max(0L, System.currentTimeMillis() - startMs);
        boolean ok = (count > 0) && !sawError[0];
        String errReason = "";
        if (!ok) {
            if (!firstErrorLine[0].isEmpty()) {
                errReason = firstErrorLine[0];
            } else if (!capturedLines.isEmpty()) {
                errReason = capturedLines.get(0);
            } else {
                errReason = "Command failed (resultCount=" + count + ")";
            }
        }
        return new CommandExecResult(ok, count, capturedLines, errReason, dur);
    }

    /**
     * Creates a lightweight virtual {@link ICommandSender} safe to use from server main thread.
     */
    public static ICommandSender createVirtualSender(final String name, final World world, final boolean opCapable) {
        final String safeName = (name == null || name.trim().isEmpty()) ? "GridDeck" : name.trim();
        return new ICommandSender() {
            @Override
            public String getCommandSenderName() {
                return safeName;
            }

            @Override
            public IChatComponent func_145748_c_() {
                return new ChatComponentText(safeName);
            }

            @Override
            public void addChatMessage(IChatComponent component) {
                // Captured by execute() wrapper
            }

            @Override
            public boolean canCommandSenderUseCommand(int permLevel, String commandName) {
                return opCapable;
            }

            @Override
            public ChunkCoordinates getPlayerCoordinates() {
                return new ChunkCoordinates(0, 64, 0);
            }

            @Override
            public World getEntityWorld() {
                return world;
            }
        };
    }

    /**
     * Recursively inspects an {@link IChatComponent} and its siblings for red error formatting or
     * vanilla {@code commands.generic.*} error translation keys.
     */
    @SuppressWarnings("unchecked")
    public static boolean isErrorComponent(IChatComponent component) {
        if (component == null) {
            return false;
        }
        if (component.getChatStyle() != null && component.getChatStyle().getColor() == EnumChatFormatting.RED) {
            return true;
        }
        if (component instanceof ChatComponentTranslation) {
            String key = ((ChatComponentTranslation) component).getKey();
            if (key != null && key.startsWith("commands.generic.")) {
                return true;
            }
        }
        String unformatted = component.getUnformattedTextForChat();
        if (unformatted != null && unformatted.indexOf("\u00A7c") >= 0) {
            return true;
        }
        List<IChatComponent> siblings = component.getSiblings();
        if (siblings != null) {
            for (IChatComponent sibling : siblings) {
                if (isErrorComponent(sibling)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String stripLeadingSlashes(String cmd) {
        if (cmd == null) {
            return "";
        }
        String t = cmd.trim();
        while (t.startsWith("/")) {
            t = t.substring(1).trim();
        }
        return t;
    }
}
