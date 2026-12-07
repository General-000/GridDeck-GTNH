package com.general000.griddeck.command;

import java.util.Arrays;
import java.util.List;

import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.event.ClickEvent;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChatStyle;
import net.minecraft.util.EnumChatFormatting;

import com.general000.griddeck.GridDeckConfig;
import com.general000.griddeck.ae.BridgeRegistry;
import com.general000.griddeck.ae.NetworkSnapshot;
import com.general000.griddeck.auth.AuthManager;
import com.general000.griddeck.tile.TileAeBridge;
import com.general000.griddeck.web.WebServerManager;

public class CommandGridDeck extends CommandBase {

    @Override
    public String getCommandName() {
        return "gd";
    }

    @Override
    public List<String> getCommandAliases() {
        return Arrays.asList("griddeck", "aeweb");
    }

    @Override
    public String getCommandUsage(ICommandSender sender) {
        return "/gd <status|code|passwd <密码>|rename <名称>|reload>";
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
        if (args == null || args.length == 0 || "help".equalsIgnoreCase(args[0])) {
            sendHelp(sender);
            return;
        }
        String sub = args[0].toLowerCase();
        if ("status".equals(sub)) {
            handleStatus(sender);
        } else if ("code".equals(sub) || "login".equals(sub)) {
            handleCode(sender);
        } else if ("passwd".equals(sub) || "password".equals(sub)) {
            handlePasswd(sender, args);
        } else if ("rename".equals(sub)) {
            handleRename(sender, args);
        } else if ("reload".equals(sub)) {
            handleReload(sender);
        } else {
            sendHelp(sender);
        }
    }

    private void sendHelp(ICommandSender sender) {
        sender.addChatMessage(
            new ChatComponentText(EnumChatFormatting.AQUA + "=== GridDeck 网格中枢指令 ==="));
        sender.addChatMessage(
            new ChatComponentText(EnumChatFormatting.YELLOW + "/gd status" + EnumChatFormatting.GRAY + " - 查看网页服务与已接入的 AE 网络"));
        sender.addChatMessage(
            new ChatComponentText(EnumChatFormatting.YELLOW + "/gd code" + EnumChatFormatting.GRAY + " - 生成 6 位一次性网页登录码"));
        sender.addChatMessage(
            new ChatComponentText(EnumChatFormatting.YELLOW + "/gd passwd <密码>" + EnumChatFormatting.GRAY + " - 设置固定网页登录密码"));
        sender.addChatMessage(
            new ChatComponentText(EnumChatFormatting.YELLOW + "/gd rename <名称>" + EnumChatFormatting.GRAY + " - 重命名 16 格内最近的 AE 网络中枢"));
        sender.addChatMessage(
            new ChatComponentText(EnumChatFormatting.YELLOW + "/gd reload" + EnumChatFormatting.GRAY + " - [OP] 重载配置并重启网页服务"));
    }

    private void handleStatus(ICommandSender sender) {
        String status = WebServerManager.isRunning()
            ? (EnumChatFormatting.GREEN + "运行中 (" + WebServerManager.getBoundAddress() + ")")
            : (EnumChatFormatting.RED + "未启动");
        sender.addChatMessage(
            new ChatComponentText(EnumChatFormatting.AQUA + "[GridDeck] " + EnumChatFormatting.WHITE + "Web 服务: " + status));

        String url = GridDeckConfig.getDisplayUrl();
        ChatComponentText urlMsg = new ChatComponentText(
            EnumChatFormatting.AQUA + "[GridDeck] " + EnumChatFormatting.GRAY + "打开控制台: ");
        ChatComponentText link = new ChatComponentText(url);
        ChatStyle style = new ChatStyle();
        style.setColor(EnumChatFormatting.YELLOW);
        style.setUnderlined(Boolean.TRUE);
        style.setChatClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, url));
        link.setChatStyle(style);
        urlMsg.appendSibling(link);
        sender.addChatMessage(urlMsg);

        List<NetworkSnapshot.BridgeSummary> bridges = BridgeRegistry.listSummaries();
        if (bridges.isEmpty()) {
            sender.addChatMessage(
                new ChatComponentText(
                    EnumChatFormatting.GRAY + "当前没有已加载的 AE 网络中枢。请将「AE 网络中枢」方块贴在 AE2 线缆旁。"));
        } else {
            for (NetworkSnapshot.BridgeSummary s : bridges) {
                sender.addChatMessage(
                    new ChatComponentText(
                        EnumChatFormatting.GRAY + " - " + EnumChatFormatting.WHITE + s.name
                            + (s.active ? EnumChatFormatting.GREEN + " [在线]" : EnumChatFormatting.RED + " [离线]")
                            + EnumChatFormatting.GRAY + " 物品:" + s.itemEntriesCount
                            + " 流体:" + s.fluidEntriesCount
                            + " CPU:" + s.cpuBusy + "/" + s.cpuTotal));
            }
        }
    }

    private void handleCode(ICommandSender sender) {
        String name = sender.getCommandSenderName();
        String code = AuthManager.generateOneTimeCode(name);
        sender.addChatMessage(
            new ChatComponentText(
                EnumChatFormatting.AQUA + "[GridDeck] " + EnumChatFormatting.WHITE + "一次性登录码: "
                    + EnumChatFormatting.GOLD + EnumChatFormatting.BOLD + code
                    + EnumChatFormatting.RESET + EnumChatFormatting.GRAY
                    + " (5 分钟内有效，玩家名: " + name + ")"));

        String url = GridDeckConfig.getDisplayUrl();
        ChatComponentText urlMsg = new ChatComponentText(
            EnumChatFormatting.AQUA + "[GridDeck] " + EnumChatFormatting.GRAY + "访问地址: ");
        ChatComponentText link = new ChatComponentText(url);
        ChatStyle style = new ChatStyle();
        style.setColor(EnumChatFormatting.YELLOW);
        style.setUnderlined(Boolean.TRUE);
        style.setChatClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, url));
        link.setChatStyle(style);
        urlMsg.appendSibling(link);
        sender.addChatMessage(urlMsg);
    }

    private void handlePasswd(ICommandSender sender, String[] args) {
        if (args.length < 2) {
            sender.addChatMessage(new ChatComponentText(EnumChatFormatting.RED + "用法: /gd passwd <至少4位密码>"));
            return;
        }
        try {
            AuthManager.setPassword(sender.getCommandSenderName(), args[1]);
            sender.addChatMessage(
                new ChatComponentText(
                    EnumChatFormatting.AQUA + "[GridDeck] " + EnumChatFormatting.GREEN
                        + "已设置玩家 " + sender.getCommandSenderName() + " 的网页登录密码。"));
        } catch (IllegalArgumentException e) {
            sender.addChatMessage(new ChatComponentText(EnumChatFormatting.RED + e.getMessage()));
        }
    }

    private void handleRename(ICommandSender sender, String[] args) {
        if (!(sender instanceof EntityPlayerMP)) {
            sender.addChatMessage(new ChatComponentText(EnumChatFormatting.RED + "该指令需由游戏内玩家执行"));
            return;
        }
        if (args.length < 2) {
            sender.addChatMessage(new ChatComponentText(EnumChatFormatting.RED + "用法: /gd rename <新名称>"));
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i < args.length; i++) {
            if (i > 1) sb.append(' ');
            sb.append(args[i]);
        }
        String newName = sb.toString().trim();
        EntityPlayerMP player = (EntityPlayerMP) sender;
        TileAeBridge nearest = null;
        double bestDistSq = 16.0 * 16.0;
        for (TileAeBridge b : BridgeRegistry.getLoadedBridges()) {
            if (b.getWorldObj() != player.worldObj) {
                continue;
            }
            double dx = (b.xCoord + 0.5) - player.posX;
            double dy = (b.yCoord + 0.5) - player.posY;
            double dz = (b.zCoord + 0.5) - player.posZ;
            double d2 = dx * dx + dy * dy + dz * dz;
            if (d2 <= bestDistSq) {
                bestDistSq = d2;
                nearest = b;
            }
        }
        if (nearest == null) {
            sender.addChatMessage(new ChatComponentText(EnumChatFormatting.RED + "16 格范围内未找到 AE 网络中枢"));
            return;
        }
        nearest.setCustomName(newName);
        BridgeRegistry.refreshBridgeNow(nearest);
        sender.addChatMessage(
            new ChatComponentText(
                EnumChatFormatting.AQUA + "[GridDeck] " + EnumChatFormatting.GREEN
                    + "已将最近的 AE 网络中枢重命名为: " + nearest.getDisplayName()));
    }

    private void handleReload(ICommandSender sender) {
        if (!sender.canCommandSenderUseCommand(2, getCommandName())) {
            sender.addChatMessage(new ChatComponentText(EnumChatFormatting.RED + "需要管理员权限才能重载配置"));
            return;
        }
        GridDeckConfig.reload();
        WebServerManager.start();
        sender.addChatMessage(
            new ChatComponentText(
                EnumChatFormatting.AQUA + "[GridDeck] " + EnumChatFormatting.GREEN
                    + "配置已重载，当前监听: " + WebServerManager.getBoundAddress()));
    }
}
