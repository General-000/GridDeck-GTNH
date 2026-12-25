package com.general000.griddeck.core.cmd;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ChatComponentText;

import com.general000.griddeck.core.GridDeckCore;
import com.general000.griddeck.core.auth.AuthLayer;
import com.general000.griddeck.core.host.ExtensionContainer;

/**
 * Core platform command {@code /gd} (alias {@code /griddeck}):
 * - /gd code                          (any player)
 * - /gd passwd <password>             (any player, with log-visibility warning)
 * - /gd sync                          (OP, 60s server cooldown)
 * - /gd config reload                 (OP)
 * - /gd token [guest <alias>] [hours] (any player)
 * - /gd ext list|enable|disable|reset|reload (OP)
 */
public final class CommandGridDeck extends CommandBase {

    private static final long SYNC_COOLDOWN_MS = 60_000L;

    private final GridDeckCore core;
    private final AtomicLong lastSyncMs = new AtomicLong(0L);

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
        return "/gd <code | passwd <密码> | sync | config reload | token [guest <访客名>] [小时] | token list | token revoke <id> | ext <list|enable|disable|reset|reload>>";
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
                reply(sender, "用法: /gd passwd <密码（至少 " + AuthLayer.MIN_PASSWORD_LENGTH + " 位）>");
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
                reply(sender, "[GridDeck] 安全提示: 游戏内 /gd passwd 命令可能记录在服务端日志中，建议今后登录后在 Web 界面直接修改密码。");
            } catch (IllegalArgumentException e) {
                reply(sender, "[GridDeck] 设置失败: " + e.getMessage());
            }
            return;
        }

        if ("token".equals(sub)) {
            handleTokenSubcommand(sender, args);
            return;
        }

        if ("sync".equals(sub)) {
            if (!isOpSender(sender)) {
                reply(sender, "[GridDeck] 需要 OP 权限才能触发全服汉化与图标同步。");
                return;
            }
            long now = System.currentTimeMillis();
            long prev = lastSyncMs.get();
            long elapsed = now - prev;
            if (prev > 0L && elapsed < SYNC_COOLDOWN_MS) {
                long remSec = Math.max(1L, (SYNC_COOLDOWN_MS - elapsed + 999L) / 1000L);
                reply(sender, "[GridDeck] /gd sync 冷却中，请在 " + remSec + " 秒后重试。");
                return;
            }
            if (!lastSyncMs.compareAndSet(prev, now)) {
                reply(sender, "[GridDeck] /gd sync 正在冷却，请稍后重试。");
                return;
            }
            int sent = core.triggerClientLangSync(true);
            Map<String, Object> stats = core.getAssetCache().getStats();
            reply(sender, "[GridDeck] 已向 " + sent + " 名在线客户端触发中文汉化与图标同步。当前缓存: 汉化词条="
                + stats.get("langTranslations") + ", 物品中文名=" + stats.get("localizedNames")
                + ", 图标=" + stats.get("diskIcons"));
            return;
        }

        if ("config".equals(sub)) {
            if (!isOpSender(sender)) {
                reply(sender, "[GridDeck] 需要 OP 权限才能重载配置。");
                return;
            }
            if (args.length >= 2 && "reload".equalsIgnoreCase(args[1])) {
                Map<String, Object> reloaded = core.getConfig().reloadSafe();
                if (core.getAuditLogger() != null) {
                    core.getAuditLogger().record("admin", sender.getCommandSenderName(), "",
                        "config.reload", "griddeck.cfg", "cmd /gd config reload", true);
                }
                reply(sender, "[GridDeck] 已热重载 config/griddeck.cfg（scanCadence="
                    + reloaded.get("scanCadence") + ", serverConsoleEnabled="
                    + reloaded.get("serverConsoleEnabled") + ", publicHosts="
                    + reloaded.get("publicHosts") + "）。注意: bindHost/port/serverOnlyMode 需重启生效。");
            } else {
                reply(sender, "用法: /gd config reload");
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

    private void handleTokenSubcommand(ICommandSender sender, String[] args) {
        String caller = sender.getCommandSenderName();
        boolean op = isOpSender(sender);
        if (args.length >= 2 && "list".equalsIgnoreCase(args[1])) {
            List<Map<String, Object>> tokens = core.getAuthLayer().listTokens(caller, op);
            reply(sender, "=== GridDeck 访问令牌 (" + tokens.size() + ") ===");
            for (Map<String, Object> t : tokens) {
                reply(sender, String.format("  - %s [%s] %s (%s) 所属:%s",
                    t.get("id"), t.get("role"), t.get("username"), t.get("preview"), t.get("ownerName")));
            }
            return;
        }
        if (args.length >= 3 && "revoke".equalsIgnoreCase(args[1])) {
            try {
                boolean ok = core.getAuthLayer().revokeToken(args[2], caller, op);
                reply(sender, ok ? "[GridDeck] 已撤销令牌: " + args[2] : "[GridDeck] 未找到令牌: " + args[2]);
            } catch (SecurityException se) {
                reply(sender, "[GridDeck] 拒绝: " + se.getMessage());
            }
            return;
        }
        String role = "OWNER";
        String guestName = "";
        int ttlHours = 0;
        if (args.length >= 2 && "guest".equalsIgnoreCase(args[1])) {
            role = "GUEST";
            guestName = args.length >= 3 ? args[2] : "guest";
            if (args.length >= 4) {
                try { ttlHours = Integer.parseInt(args[3]); } catch (NumberFormatException ignored) {}
            }
        } else if (args.length >= 2) {
            try { ttlHours = Integer.parseInt(args[1]); } catch (NumberFormatException ignored) {}
        }
        try {
            Map<String, Object> issued = core.getAuthLayer()
                .issueAccessToken(caller, role, guestName, "cmd", ttlHours);
            reply(sender, "[GridDeck] 已签发 " + role + " 令牌 (" + issued.get("id") + ")，仅展示一次:");
            reply(sender, "  " + issued.get("token"));
        } catch (RuntimeException e) {
            reply(sender, "[GridDeck] 签发失败: " + e.getMessage());
        }
    }

    private void handleExtSubcommand(ICommandSender sender, String[] args) {
        if (args.length < 2 || "list".equalsIgnoreCase(args[1])) {
            reply(sender, "=== GridDeck 扩展列表 (Core API v" + GridDeckCore.API_VERSION + ") ===");
            for (ExtensionContainer c : core.getExtensionHost().listContainers()) {
                String tag = c.isRuntimeOverride() ? " [运行时覆盖,重启恢复配置]" : "";
                String src = c.getSourceLocation().isEmpty() ? "" : " [" + c.getSourceLocation() + "]";
                String reason = c.getStatusReason().isEmpty() ? "" : " - " + c.getStatusReason();
                reply(sender, String.format("  - %s v%s : %s%s%s%s",
                    c.id, c.extension.version(), c.getState().name(), src, tag, reason));
            }
            List<Map<String, Object>> discoveryFailures = core.getExtensionHost().buildDiscoveryFailureMaps();
            if (!discoveryFailures.isEmpty()) {
                reply(sender, "=== 扩展发现异常 (" + discoveryFailures.size() + ") ===");
                for (Map<String, Object> f : discoveryFailures) {
                    reply(sender, String.format("  - [%s] %s (%s) - %s",
                        f.get("errorType"), f.get("providerClass"), f.get("sourceLocation"), f.get("message")));
                }
            }
            List<Map<String, Object>> bridges = core.getExtensionHost().getBridgeHealthList();
            if (!bridges.isEmpty()) {
                reply(sender, "=== 反射桥接健康状态 (" + bridges.size() + ") ===");
                for (Map<String, Object> b : bridges) {
                    String ver = b.get("detectedVersion") == null ? "" : String.valueOf(b.get("detectedVersion"));
                    String det = b.get("detail") == null ? "" : String.valueOf(b.get("detail"));
                    String verPart = ver.isEmpty() ? "" : " (" + ver + ")";
                    String detPart = det.isEmpty() ? "" : " - " + det;
                    reply(sender, String.format("  - [%s] %s/%s%s%s",
                        b.get("status"), b.get("extId"), b.get("bridge"), verPart, detPart));
                }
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
