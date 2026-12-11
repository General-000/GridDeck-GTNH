package com.general000.griddeck.core.cmd;

import java.util.Arrays;
import java.util.List;

import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ChatComponentText;

import com.general000.griddeck.core.GridDeckCore;
import com.general000.griddeck.core.host.ExtensionContainer;

/**
 * Core platform command {@code /gd} (alias {@code /griddeck}):
 * - /gd code                          (any player)
 * - /gd passwd <password>             (any player)
 * - /gd ext list                      (OP)
 * - /gd ext enable <id> [persist]     (OP)
 * - /gd ext disable <id> [persist]    (OP)
 * - /gd ext reset <id>                (OP)
 * - /gd ext reload                    (OP)
 */
public final class CommandGridDeck extends CommandBase {

    private final GridDeckCore core;

    public CommandGridDeck(GridDeckCore core) {
        this.core = core;
    }

    @Override
    public String getCommandName() {
        return "gd";
    }

    @Override
    public List getCommandAliases() {
        return Arrays.asList("griddeck");
    }

    @Override
    public String getCommandUsage(ICommandSender sender) {
        return "/gd <code | passwd <密码> | ext <list|enable|disable|reset|reload>>";
    }

    @Override
    public int getRequiredPermissionLevel() {
        return 0;
    }

    @Override
    public boolean canCommandSenderUseCommand(ICommandSender sender) {
        return true;
    }

    @Override
    public void processCommand(ICommandSender sender, String[] args) {
        if (args == null || args.length == 0) {
            reply(sender, "GridDeck Core v" + core.getModVersion()
                + " | Web: http://" + core.getConfig().bindHost + ":" + core.getConfig().port);
            reply(sender, "用法: " + getCommandUsage(sender));
            return;
        }

        String sub = args[0].toLowerCase();
        if ("code".equals(sub)) {
            String playerName = sender.getCommandSenderName();
            if (!(sender instanceof EntityPlayer) && args.length >= 2) {
                playerName = args[1];
            }
            String code = core.getAuthLayer().generateOneTimeCode(playerName);
            reply(sender, "[GridDeck] 玩家 " + playerName + " 的一次性登录码（5 分钟有效）: " + code);
            return;
        }

        if ("passwd".equals(sub)) {
            if (args.length < 2) {
                reply(sender, "用法: /gd passwd <密码（至少4位）>");
                return;
            }
            String playerName = sender.getCommandSenderName();
            String pw = args[1];
            if (!(sender instanceof EntityPlayer) && args.length >= 3) {
                playerName = args[1];
                pw = args[2];
            }
            try {
                core.getAuthLayer().setPassword(playerName, pw);
                reply(sender, "[GridDeck] 已更新玩家 " + playerName + " 的长期网页密码。");
            } catch (IllegalArgumentException e) {
                reply(sender, "[GridDeck] 设置失败: " + e.getMessage());
            }
            return;
        }

        if ("ext".equals(sub)) {
            if (!isOpSender(sender)) {
                reply(sender, "[GridDeck] 需要 OP 权限才能管理扩展。");
                return;
            }
            handleExtSubcommand(sender, args);
            return;
        }

        reply(sender, "未知子命令。用法: " + getCommandUsage(sender));
    }

    private void handleExtSubcommand(ICommandSender sender, String[] args) {
        if (args.length < 2 || "list".equalsIgnoreCase(args[1])) {
            reply(sender, "=== GridDeck 扩展列表 (Core API v" + GridDeckCore.API_VERSION + ") ===");
            for (ExtensionContainer c : core.getExtensionHost().listContainers()) {
                String tag = c.isRuntimeOverride() ? " [运行时覆盖,重启恢复配置]" : "";
                String reason = c.getStatusReason().isEmpty() ? "" : " - " + c.getStatusReason();
                reply(sender, String.format("  - %s v%s : %s%s%s",
                    c.id, c.extension.version(), c.getState().name(), tag, reason));
            }
            return;
        }

        String op = args[1].toLowerCase();
        if ("reload".equals(op)) {
            int n = core.getExtensionHost().reloadWaiting();
            reply(sender, "[GridDeck] 已重新检查 WAITING_DEP 扩展，新激活数量: " + n);
            return;
        }

        if (args.length < 3) {
            reply(sender, "用法: /gd ext <enable|disable|reset> <extId> [persist]");
            return;
        }
        String extId = args[2];
        boolean persist = args.length >= 4 && "persist".equalsIgnoreCase(args[3]);

        if ("enable".equals(op)) {
            reply(sender, "[GridDeck] " + core.getExtensionHost().enableExtension(extId, persist));
        } else if ("disable".equals(op)) {
            reply(sender, "[GridDeck] " + core.getExtensionHost().disableExtension(extId, persist));
        } else if ("reset".equals(op)) {
            reply(sender, "[GridDeck] " + core.getExtensionHost().resetExtension(extId));
        } else {
            reply(sender, "未知 /gd ext 操作: " + op);
        }
    }

    private boolean isOpSender(ICommandSender sender) {
        if (!(sender instanceof EntityPlayer)) {
            return true; // Server console / RCON
        }
        return core.getAuthLayer().resolveOp(sender.getCommandSenderName()).op
            || sender.canCommandSenderUseCommand(2, "op");
    }

    private static void reply(ICommandSender sender, String text) {
        sender.addChatMessage(new ChatComponentText(text));
    }
}
