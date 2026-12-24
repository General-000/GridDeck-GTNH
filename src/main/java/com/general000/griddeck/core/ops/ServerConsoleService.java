package com.general000.griddeck.core.ops;

import java.io.File;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.audit.AuditLogger;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.util.AtomicJsonStore;
import com.general000.griddeck.core.util.ExtCommandUtil;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.mojang.authlib.GameProfile;

/**
 * OP-only Server Console execution service with:
 * - Main-thread command dispatch & captured chat output via {@link ExtCommandUtil}
 * - Namespace-stripped dangerous command detection + 60s single-use server {@code confirmToken} bound to actor & exact command
 * - Persisted shared command presets via {@link AtomicJsonStore}
 * - Online / Offline / All player lookup with Name & UUID quick insertion
 * - Bounded 200-entry audit log
 */
public final class ServerConsoleService {

    private static final int MAX_AUDIT_ENTRIES = 200;
    private static final long CONFIRM_TOKEN_TTL_MS = 60_000L;
    private static final int MAX_PENDING_CONFIRMATIONS = 128;
    private static final SecureRandom RNG = new SecureRandom();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Set<String> DANGEROUS_ROOTS = new HashSet<String>(Arrays.asList(
        "stop", "restart", "op", "deop", "ban", "ban-ip", "pardon", "pardon-ip",
        "kill", "whitelist", "save-off", "gamerule", "difficulty", "clear", "kick",
        "setworldspawn", "give", "setblock", "fill"
    ));

    public static final class CommandPreset {
        public String id;
        public String label;
        public String command;
        public String note;
    }

    public static final class AuditEntry {
        public long ts;
        public String operator;
        public String command;
        public boolean dangerous;
        public boolean ok;
        public long durationMs;
        public String outputPreview;
    }

    private static final class PendingConfirmation {
        final String operator;
        final String command;
        final long expiresAt;

        PendingConfirmation(String operator, String command, long expiresAt) {
            this.operator = operator;
            this.command = command;
            this.expiresAt = expiresAt;
        }
    }

    private final Logger log;
    private final CoreConfig config;
    private final CoreScheduler scheduler;
    private final List<CommandPreset> presets = new ArrayList<CommandPreset>();
    private final Deque<AuditEntry> auditLog = new ArrayDeque<AuditEntry>();
    private final Map<String, PendingConfirmation> pendingConfirmations =
        new ConcurrentHashMap<String, PendingConfirmation>();
    private volatile AuditLogger auditLogger;
    private File presetsFile;

    public ServerConsoleService(Logger log, CoreConfig config, CoreScheduler scheduler) {
        this.log = log;
        this.config = config;
        this.scheduler = scheduler;
    }

    public void setAuditLogger(AuditLogger auditLogger) {
        this.auditLogger = auditLogger;
    }

    public synchronized void init(File configDir) {
        if (configDir == null) {
            return;
        }
        File gdDir = new File(configDir, "griddeck");
        if (!gdDir.exists()) {
            gdDir.mkdirs();
        }
        this.presetsFile = new File(gdDir, "console-presets.json");
        loadPresets();
        if (presets.isEmpty()) {
            addDefaultPreset("list", "查看在线玩家", "list", "列出当前在线玩家");
            addDefaultPreset("tps", "Forge TPS 统计", "forge tps", "查看各维度 TPS 与 Tick 耗时");
            addDefaultPreset("save", "保存世界", "save-all", "强制落盘世界区块");
            addDefaultPreset("gd_ext", "查看 GridDeck 扩展", "gd ext list", "列出所有已加载扩展状态");
            savePresets();
        }
    }

    /**
     * Checks whether {@code rawCommand} is dangerous, stripping leading slashes and namespace prefixes
     * (e.g. {@code /minecraft:op}, {@code /griddeck:gd passwd}).
     */
    public boolean isDangerousCommand(String rawCommand) {
        String clean = stripSlash(rawCommand);
        if (clean.isEmpty()) {
            return false;
        }
        String[] tokens = clean.split("\\s+");
        String root = stripNamespace(tokens[0]).toLowerCase(Locale.ROOT);
        if (DANGEROUS_ROOTS.contains(root)) {
            return true;
        }
        if (("gd".equals(root) || "griddeck".equals(root)) && tokens.length >= 2) {
            String sub = tokens[1].toLowerCase(Locale.ROOT);
            if ("passwd".equals(sub) || "code".equals(sub) || "token".equals(sub)) {
                return true;
            }
        }
        return false;
    }

    public Map<String, Object> executeCommand(final String operator, final String rawCommand, boolean confirmed)
        throws Exception {
        return executeCommand(operator, rawCommand, confirmed, null);
    }

    public Map<String, Object> executeCommand(final String operator, final String rawCommand, boolean confirmed,
        String confirmToken) throws Exception {
        if (!config.serverConsoleEnabled) {
            throw new SecurityException("服务端后台命令已在配置中关闭 (core.ops.serverConsoleEnabled=false)");
        }
        final String clean = stripSlash(rawCommand);
        if (clean.isEmpty()) {
            throw new IllegalArgumentException("命令不能为空");
        }
        if (clean.length() > 512) {
            throw new IllegalArgumentException("命令长度不能超过 512 字符");
        }
        final String actor = (operator == null || operator.trim().isEmpty()) ? "OP" : operator.trim();
        boolean dangerous = isDangerousCommand(clean);
        if (dangerous) {
            if (!confirmed) {
                String token = issueConfirmToken(actor, clean);
                Map<String, Object> gate = new LinkedHashMap<String, Object>();
                gate.put("requiresConfirmation", Boolean.TRUE);
                gate.put("dangerous", Boolean.TRUE);
                gate.put("command", clean);
                gate.put("confirmToken", token);
                gate.put("expiresInSec", Integer.valueOf((int) (CONFIRM_TOKEN_TTL_MS / 1000L)));
                gate.put("message", "检测到高危命令 '" + clean.split("\\s+")[0] + "'，请在 60 秒内二次确认后再执行。");
                return gate;
            }
            if (!consumeConfirmToken(confirmToken, actor, clean)) {
                throw new SecurityException("高危命令二次确认令牌无效、已过期或与操作人/命令不匹配，请重新发起确认。");
            }
        }

        final long startMs = System.currentTimeMillis();
        Map<String, Object> execRes = scheduler.runOnMainThread("__ops", "console:" + clean.split("\\s+")[0], () -> {
            MinecraftServer server = MinecraftServer.getServer();
            if (server == null || server.getCommandManager() == null) {
                throw new IllegalStateException("MinecraftServer 当前未运行");
            }
            ExtCommandUtil.CommandExecResult cmdRes = ExtCommandUtil.execute(server, "GridDeck:" + actor, clean);
            Map<String, Object> r = new LinkedHashMap<String, Object>();
            r.put("ok", Boolean.valueOf(cmdRes.ok));
            r.put("command", clean);
            r.put("resultCount", Integer.valueOf(cmdRes.resultCount));
            r.put("lines", new ArrayList<String>(cmdRes.lines));
            if (!cmdRes.ok && !cmdRes.errorReason.isEmpty()) {
                r.put("error", cmdRes.errorReason);
            }
            return r;
        }).get(5, TimeUnit.SECONDS);

        long durationMs = Math.max(0L, System.currentTimeMillis() - startMs);
        boolean ok = Boolean.TRUE.equals(execRes.get("ok"));
        @SuppressWarnings("unchecked")
        List<String> lines = (List<String>) execRes.get("lines");
        String preview = (lines == null || lines.isEmpty()) ? "(无输出)" : lines.get(0);
        if (preview.length() > 140) {
            preview = preview.substring(0, 140) + "…";
        }
        recordAudit(actor, clean, dangerous, ok, durationMs, preview);
        execRes.put("durationMs", Long.valueOf(durationMs));
        execRes.put("dangerous", Boolean.valueOf(dangerous));
        return execRes;
    }

    private String issueConfirmToken(String operator, String cleanCommand) {
        long now = System.currentTimeMillis();
        pruneExpiredConfirmations(now);
        byte[] raw = new byte[16];
        RNG.nextBytes(raw);
        StringBuilder sb = new StringBuilder(36);
        sb.append("cfm_");
        for (byte b : raw) {
            sb.append(String.format("%02x", Integer.valueOf(b & 0xff)));
        }
        String token = sb.toString();
        pendingConfirmations.put(token, new PendingConfirmation(operator, cleanCommand, now + CONFIRM_TOKEN_TTL_MS));
        return token;
    }

    private boolean consumeConfirmToken(String rawToken, String operator, String cleanCommand) {
        if (rawToken == null || rawToken.trim().isEmpty()) {
            return false;
        }
        PendingConfirmation pending = pendingConfirmations.remove(rawToken.trim());
        if (pending == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (now > pending.expiresAt) {
            return false;
        }
        return pending.operator.equalsIgnoreCase(operator) && pending.command.equals(cleanCommand);
    }

    private void pruneExpiredConfirmations(long now) {
        Iterator<Map.Entry<String, PendingConfirmation>> it = pendingConfirmations.entrySet().iterator();
        while (it.hasNext()) {
            PendingConfirmation pc = it.next().getValue();
            if (pc == null || now > pc.expiresAt) {
                it.remove();
            }
        }
        if (pendingConfirmations.size() >= MAX_PENDING_CONFIRMATIONS) {
            pendingConfirmations.clear();
        }
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> listPlayers(String filter) throws Exception {
        final String mode = filter == null ? "all" : filter.trim().toLowerCase(Locale.ROOT);
        return scheduler.runOnMainThread("__ops", "players.list", () -> {
            MinecraftServer server = MinecraftServer.getServer();
            if (server == null || server.getConfigurationManager() == null) {
                return Collections.<Map<String, Object>>emptyList();
            }
            Map<String, Map<String, Object>> byName = new LinkedHashMap<String, Map<String, Object>>();
            List<EntityPlayerMP> online = server.getConfigurationManager().playerEntityList;
            if (online != null) {
                for (EntityPlayerMP p : online) {
                    if (p == null) continue;
                    String name = p.getCommandSenderName();
                    UUID uuid = p.getUniqueID();
                    Map<String, Object> row = new LinkedHashMap<String, Object>();
                    row.put("name", name);
                    row.put("uuid", uuid != null ? uuid.toString() : "");
                    row.put("online", Boolean.TRUE);
                    row.put("dim", Integer.valueOf(p.dimension));
                    row.put("ping", Integer.valueOf(p.ping));
                    byName.put(name.toLowerCase(Locale.ROOT), row);
                }
            }

            if (!"online".equals(mode)) {
                try {
                    String[] cachedNames = server.func_152358_ax() != null ? server.func_152358_ax().func_152654_a() : null;
                    if (cachedNames != null) {
                        for (String n : cachedNames) {
                            if (n == null || n.trim().isEmpty()) continue;
                            String key = n.toLowerCase(Locale.ROOT);
                            if (byName.containsKey(key)) continue;
                            GameProfile gp = server.func_152358_ax().func_152655_a(n);
                            Map<String, Object> row = new LinkedHashMap<String, Object>();
                            row.put("name", gp != null && gp.getName() != null ? gp.getName() : n);
                            row.put("uuid", gp != null && gp.getId() != null ? gp.getId().toString() : "");
                            row.put("online", Boolean.FALSE);
                            row.put("dim", Integer.valueOf(0));
                            row.put("ping", Integer.valueOf(0));
                            byName.put(key, row);
                        }
                    }
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                    // PlayerProfileCache lookup optional in unit-test or custom server setups
                }
            }

            List<Map<String, Object>> result = new ArrayList<Map<String, Object>>();
            for (Map<String, Object> row : byName.values()) {
                boolean isOnline = Boolean.TRUE.equals(row.get("online"));
                if ("online".equals(mode) && !isOnline) continue;
                if ("offline".equals(mode) && isOnline) continue;
                result.add(row);
            }
            Collections.sort(result, new Comparator<Map<String, Object>>() {
                @Override
                public int compare(Map<String, Object> a, Map<String, Object> b) {
                    boolean oa = Boolean.TRUE.equals(a.get("online"));
                    boolean ob = Boolean.TRUE.equals(b.get("online"));
                    if (oa != ob) return oa ? -1 : 1;
                    return String.valueOf(a.get("name")).compareToIgnoreCase(String.valueOf(b.get("name")));
                }
            });
            return result;
        }).get(3, TimeUnit.SECONDS);
    }

    public synchronized List<Map<String, Object>> listPresets() {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (CommandPreset p : presets) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("id", p.id);
            m.put("label", p.label);
            m.put("command", p.command);
            m.put("note", p.note == null ? "" : p.note);
            m.put("dangerous", Boolean.valueOf(isDangerousCommand(p.command)));
            out.add(m);
        }
        return out;
    }

    public synchronized List<Map<String, Object>> savePreset(String id, String label, String command, String note) {
        String cleanCmd = stripSlash(command);
        if (label == null || label.trim().isEmpty() || cleanCmd.isEmpty()) {
            throw new IllegalArgumentException("模板名称和命令不能为空");
        }
        String cleanId = (id == null || id.trim().isEmpty())
            ? ("cmd-" + Long.toHexString(System.currentTimeMillis())) : id.trim();
        CommandPreset target = null;
        for (CommandPreset p : presets) {
            if (cleanId.equals(p.id)) {
                target = p;
                break;
            }
        }
        if (target == null) {
            if (presets.size() >= 64) {
                throw new IllegalStateException("常用命令模板已达上限 (64)");
            }
            target = new CommandPreset();
            target.id = cleanId;
            presets.add(target);
        }
        target.label = label.trim();
        target.command = cleanCmd;
        target.note = note == null ? "" : note.trim();
        savePresets();
        return listPresets();
    }

    public synchronized List<Map<String, Object>> deletePreset(String id) {
        if (id != null) {
            for (int i = 0; i < presets.size(); i++) {
                if (id.equals(presets.get(i).id)) {
                    presets.remove(i);
                    savePresets();
                    break;
                }
            }
        }
        return listPresets();
    }

    public synchronized List<Map<String, Object>> listAuditLog() {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>(auditLog.size());
        for (AuditEntry e : auditLog) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("ts", Long.valueOf(e.ts));
            m.put("operator", e.operator);
            m.put("command", e.command);
            m.put("dangerous", Boolean.valueOf(e.dangerous));
            m.put("ok", Boolean.valueOf(e.ok));
            m.put("durationMs", Long.valueOf(e.durationMs));
            m.put("outputPreview", e.outputPreview);
            out.add(m);
        }
        return out;
    }

    private synchronized void recordAudit(String operator, String command, boolean dangerous,
        boolean ok, long durationMs, String preview) {
        AuditEntry e = new AuditEntry();
        e.ts = System.currentTimeMillis();
        e.operator = operator == null ? "OP" : operator;
        e.command = command;
        e.dangerous = dangerous;
        e.ok = ok;
        e.durationMs = durationMs;
        e.outputPreview = preview;
        auditLog.addFirst(e);
        while (auditLog.size() > MAX_AUDIT_ENTRIES) {
            auditLog.removeLast();
        }
        AuditLogger al = auditLogger;
        if (al != null) {
            String action = dangerous ? "console.exec.dangerous" : "console.exec";
            String details = "durationMs=" + durationMs + (preview != null && !preview.isEmpty() ? (" " + preview) : "");
            al.record("console", e.operator, "", action, command, details, ok);
        }
    }

    private void addDefaultPreset(String id, String label, String command, String note) {
        CommandPreset p = new CommandPreset();
        p.id = id;
        p.label = label;
        p.command = command;
        p.note = note;
        presets.add(p);
    }

    private void loadPresets() {
        presets.clear();
        if (presetsFile == null) {
            return;
        }
        try {
            List<CommandPreset> loaded = AtomicJsonStore.readJsonWithFallback(
                presetsFile,
                new TypeToken<List<CommandPreset>>() {}.getType(),
                GSON);
            if (loaded != null) {
                presets.addAll(loaded);
            }
        } catch (Exception e) {
            if (log != null) {
                log.warn("[GridDeck] Failed to load console-presets.json", e);
            }
        }
    }

    private void savePresets() {
        if (presetsFile == null) {
            return;
        }
        try {
            AtomicJsonStore.writeJsonAtomic(presetsFile, new ArrayList<CommandPreset>(presets), GSON, true);
        } catch (Exception e) {
            if (log != null) {
                log.warn("[GridDeck] Failed to save console-presets.json", e);
            }
        }
    }

    private static String stripNamespace(String token) {
        int colon = token.indexOf(':');
        return colon >= 0 ? token.substring(colon + 1) : token;
    }

    private static String stripSlash(String cmd) {
        if (cmd == null) return "";
        String t = cmd.trim();
        while (t.startsWith("/")) {
            t = t.substring(1).trim();
        }
        return t;
    }
}
