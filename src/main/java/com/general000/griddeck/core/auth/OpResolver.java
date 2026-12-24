package com.general000.griddeck.core.auth;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import net.minecraft.server.MinecraftServer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Resolves operator permissions reliably for offline-mode dedicated servers and singleplayer integrated servers.
 * Matches directly by case-insensitive player name against live server ops list and an mtime/length-cached
 * {@code ops.json} snapshot (eliminating per-request disk I/O while reflecting {@code /op}/{@code /deop} live).
 */
public final class OpResolver {

    private static final Logger LOG = LogManager.getLogger(OpResolver.class);

    public static final class OpResult {
        public final boolean op;
        /** One of: {@code "ops.json"}, {@code "singleplayer_owner"}, {@code "none"}. */
        public final String source;

        public OpResult(boolean op, String source) {
            this.op = op;
            this.source = source;
        }
    }

    private final File serverRootDir;
    private final boolean dedicatedServer;
    private final String singleplayerOwner;

    private final Object cacheLock = new Object();
    private volatile long cachedOpsMtime = Long.MIN_VALUE;
    private volatile long cachedOpsLen = -1L;
    private volatile Set<String> cachedOpsNames = Collections.emptySet();

    public OpResolver(File serverRootDir, boolean dedicatedServer, String singleplayerOwner) {
        this.serverRootDir = serverRootDir;
        this.dedicatedServer = dedicatedServer;
        this.singleplayerOwner = singleplayerOwner;
    }

    public static OpResolver fromRunningServer() {
        MinecraftServer server = MinecraftServer.getServer();
        if (server == null) {
            return new OpResolver(new File("."), true, null);
        }
        File root = server.getFile(".");
        boolean dedicated = server.isDedicatedServer();
        String owner = dedicated ? null : server.getServerOwner();
        return new OpResolver(root, dedicated, owner);
    }

    public OpResult resolve(String username) {
        if (username == null || username.trim().isEmpty()) {
            return new OpResult(false, "none");
        }
        String target = username.trim().toLowerCase(Locale.ROOT);
        // Never allow canonical guest identities to resolve as OP
        if (target.startsWith("guest:")) {
            return new OpResult(false, "none");
        }

        // 1. Check live server ops list by username (case-insensitive)
        MinecraftServer server = MinecraftServer.getServer();
        if (server != null && server.getConfigurationManager() != null
            && server.getConfigurationManager().func_152603_m() != null) {
            String[] opNames = server.getConfigurationManager().func_152603_m().func_152685_a();
            if (opNames != null) {
                for (String n : opNames) {
                    if (n != null && n.trim().toLowerCase(Locale.ROOT).equals(target)) {
                        return new OpResult(true, "ops.json");
                    }
                }
            }
        }

        // 2. Fallback: mtime + length cached ops.json lookup
        if (matchesOpsJsonFile(target)) {
            return new OpResult(true, "ops.json");
        }

        // 3. Singleplayer integrated server owner
        if (!dedicatedServer && singleplayerOwner != null
            && singleplayerOwner.trim().toLowerCase(Locale.ROOT).equals(target)) {
            return new OpResult(true, "singleplayer_owner");
        }

        return new OpResult(false, "none");
    }

    private boolean matchesOpsJsonFile(String normalizedTarget) {
        if (serverRootDir == null) {
            return false;
        }
        File opsFile = new File(serverRootDir, "ops.json");
        if (!opsFile.isFile()) {
            if (cachedOpsLen != -1L) {
                synchronized (cacheLock) {
                    cachedOpsNames = Collections.emptySet();
                    cachedOpsMtime = Long.MIN_VALUE;
                    cachedOpsLen = -1L;
                }
            }
            return false;
        }
        long mtime = opsFile.lastModified();
        long len = opsFile.length();
        Set<String> names = cachedOpsNames;
        if (mtime != cachedOpsMtime || len != cachedOpsLen) {
            synchronized (cacheLock) {
                if (mtime != cachedOpsMtime || len != cachedOpsLen) {
                    names = parseOpsJson(opsFile);
                    cachedOpsNames = names;
                    cachedOpsMtime = mtime;
                    cachedOpsLen = len;
                } else {
                    names = cachedOpsNames;
                }
            }
        }
        return names.contains(normalizedTarget);
    }

    private static Set<String> parseOpsJson(File opsFile) {
        Set<String> parsed = new HashSet<String>();
        try (InputStreamReader r = new InputStreamReader(new FileInputStream(opsFile), StandardCharsets.UTF_8)) {
            JsonElement root = new JsonParser().parse(r);
            if (root != null && root.isJsonArray()) {
                JsonArray arr = root.getAsJsonArray();
                for (JsonElement el : arr) {
                    if (el != null && el.isJsonObject()) {
                        JsonObject obj = el.getAsJsonObject();
                        JsonElement nameEl = obj.get("name");
                        if (nameEl != null && nameEl.isJsonPrimitive()) {
                            String name = nameEl.getAsString().trim().toLowerCase(Locale.ROOT);
                            if (!name.isEmpty()) {
                                parsed.add(name);
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            LOG.warn("[GridDeck] Failed to parse ops.json at {}: {} (defaulting to empty op set)",
                opsFile.getAbsolutePath(), e.getMessage());
        }
        return Collections.unmodifiableSet(parsed);
    }
}
