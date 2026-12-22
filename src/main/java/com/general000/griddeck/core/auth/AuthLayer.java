package com.general000.griddeck.core.auth;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.config.CoreConfig;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

/**
 * Core authentication layer supporting:
 * 1. One-time 6-digit login code (/gd code, 5 min TTL)
 * 2. Persistent PBKDF2-HMAC-SHA256 passwords (/gd passwd, 65536 rounds + 16B random salt)
 * 3. Singleplayer localhost convenience login (dedicated servers default to requiring auth per D-P0-2)
 * 4. Per-IP sliding-window brute-force rate limiting (max 10 failures per 5 min)
 */
public final class AuthLayer {

    public static final String SESSION_COOKIE_NAME = "griddeck_sid";

    private static final SecureRandom RNG = new SecureRandom();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final long CODE_TTL_MS = 5 * 60 * 1000L;
    private static final long SESSION_TTL_MS = 7L * 24 * 60 * 60 * 1000L;
    private static final long RATE_WINDOW_MS = 5 * 60 * 1000L;
    private static final int MAX_FAILURES_PER_WINDOW = 10;

    public static final class UserRecord {
        public String displayName;
        public String saltB64;
        public String hashB64;
        public long updatedAt;
    }

    private static final class OneTimeCode {
        final String displayName;
        final String code;
        final long expiresAt;

        OneTimeCode(String displayName, String code, long expiresAt) {
            this.displayName = displayName;
            this.code = code;
            this.expiresAt = expiresAt;
        }
    }

    public static final class TokenRecord {
        public String id;
        public String tokenHashHex;
        public String preview;
        public String role;       // OWNER or GUEST
        public String username;   // Display name / guest name
        public String ownerName;  // Owner player name (for GUEST tokens, owner of allowed networks)
        public String label;
        public long createdAt;
        public long expiresAt;    // 0 = never expires
    }

    public static final class AuthSession {
        public final String token;
        public final String username;
        public final String role;       // OP, OWNER, or GUEST
        public final String guestOwner; // Non-empty for GUEST
        public final long expiresAt;

        public AuthSession(String token, String username, long expiresAt) {
            this(token, username, "OWNER", "", expiresAt);
        }

        public AuthSession(String token, String username, String role, String guestOwner, long expiresAt) {
            this.token = token;
            this.username = username;
            this.role = role == null ? "OWNER" : role;
            this.guestOwner = guestOwner == null ? "" : guestOwner;
            this.expiresAt = expiresAt;
        }
    }

    private static final class RateState {
        long windowStart;
        int failures;
    }

    private final Logger log;
    private final CoreConfig config;
    private final Map<String, UserRecord> users = new ConcurrentHashMap<String, UserRecord>();
    private final Map<String, TokenRecord> apiTokens = new ConcurrentHashMap<String, TokenRecord>();
    private final Map<String, OneTimeCode> codes = new ConcurrentHashMap<String, OneTimeCode>();
    private final Map<String, AuthSession> sessions = new ConcurrentHashMap<String, AuthSession>();
    private final Map<String, RateState> failRates = new ConcurrentHashMap<String, RateState>();

    private File usersFile;
    private File tokensFile;
    private volatile boolean dedicatedServer = true;
    private volatile String singleplayerOwner = "LocalPlayer";
    private volatile OpResolver opResolver = new OpResolver(new File("."), true, null);

    public AuthLayer(Logger log, CoreConfig config) {
        this.log = log;
        this.config = config;
    }

    public synchronized void init(File configDir) {
        this.usersFile = new File(configDir, "griddeck-users.json");
        File gdDir = new File(configDir, "griddeck");
        if (!gdDir.exists()) {
            gdDir.mkdirs();
        }
        this.tokensFile = new File(gdDir, "web-tokens.json");
        loadUsers();
        loadTokens();
    }

    public void attachServerRuntime(boolean dedicated, String singleplayerOwner, OpResolver resolver) {
        this.dedicatedServer = dedicated;
        if (singleplayerOwner != null && !singleplayerOwner.trim().isEmpty()) {
            this.singleplayerOwner = singleplayerOwner;
        }
        if (resolver != null) {
            this.opResolver = resolver;
        }
    }

    public boolean isLocalNoAuthAllowed(String remoteIp) {
        if (!isLoopback(remoteIp)) {
            return false;
        }
        if (!dedicatedServer) {
            return config.allowSingleplayerLocalNoAuth;
        }
        return config.allowLocalNoAuth;
    }

    public OpResolver.OpResult resolveOp(String username) {
        return opResolver.resolve(username);
    }

    public String generateOneTimeCode(String playerName) {
        String key = normalize(playerName);
        int num = RNG.nextInt(900000) + 100000;
        String code = Integer.toString(num);
        codes.put(key, new OneTimeCode(playerName, code, System.currentTimeMillis() + CODE_TTL_MS));
        return code;
    }

    public void setPassword(String playerName, String rawPassword) {
        if (rawPassword == null || rawPassword.length() < 4) {
            throw new IllegalArgumentException("密码长度至少为 4 位");
        }
        byte[] salt = new byte[16];
        RNG.nextBytes(salt);
        byte[] hash = pbkdf2(rawPassword, salt);
        UserRecord rec = new UserRecord();
        rec.displayName = playerName;
        rec.saltB64 = Base64.getEncoder().encodeToString(salt);
        rec.hashB64 = Base64.getEncoder().encodeToString(hash);
        rec.updatedAt = System.currentTimeMillis();
        users.put(normalize(playerName), rec);
        saveUsers();
    }

    public boolean isRateLimited(String ip) {
        if (ip == null) {
            return false;
        }
        RateState st = failRates.get(ip);
        if (st == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (now - st.windowStart > RATE_WINDOW_MS) {
            failRates.remove(ip);
            return false;
        }
        return st.failures >= MAX_FAILURES_PER_WINDOW;
    }

    public AuthSession loginWithCode(String playerName, String code, String ip) {
        if (isRateLimited(ip)) {
            throw new IllegalStateException("登录失败次数过多，请 5 分钟后再试");
        }
        String key = normalize(playerName);
        OneTimeCode stored = codes.get(key);
        long now = System.currentTimeMillis();
        if (stored == null || now > stored.expiresAt || code == null
            || !constantTimeEquals(stored.code, code.trim())) {
            recordFailure(ip);
            throw new IllegalArgumentException("玩家名或一次性登录码无效（请在游戏内输入 /gd code 获取）");
        }
        codes.remove(key);
        clearFailure(ip);
        return createSession(stored.displayName);
    }

    public AuthSession loginWithPassword(String playerName, String password, String ip) {
        if (isRateLimited(ip)) {
            throw new IllegalStateException("登录失败次数过多，请 5 分钟后再试");
        }
        String key = normalize(playerName);
        UserRecord rec = users.get(key);
        if (rec == null || password == null) {
            recordFailure(ip);
            throw new IllegalArgumentException("玩家未设置密码或密码错误（请在游戏内输入 /gd passwd <密码>）");
        }
        byte[] salt = Base64.getDecoder().decode(rec.saltB64);
        byte[] expected = Base64.getDecoder().decode(rec.hashB64);
        byte[] actual = pbkdf2(password, salt);
        if (!MessageDigest.isEqual(expected, actual)) {
            recordFailure(ip);
            throw new IllegalArgumentException("玩家名或密码错误");
        }
        clearFailure(ip);
        return createSession(rec.displayName);
    }

    public AuthSession loginLocalDirect(String remoteIp) {
        if (!isLocalNoAuthAllowed(remoteIp)) {
            throw new IllegalStateException("当前环境不允许免密登录，请使用游戏内 /gd code 或密码");
        }
        return createSession(singleplayerOwner != null ? singleplayerOwner : "LocalPlayer");
    }

    /**
     * Issues a persistent Owner or Guest Read-Only access token.
     * Plaintext token is returned ONCE; only SHA-256 hash is persisted on disk.
     */
    public synchronized Map<String, Object> issueAccessToken(String ownerName, String role, String guestName,
        String label, int ttlHours) {
        if (ownerName == null || ownerName.trim().isEmpty()) {
            throw new IllegalArgumentException("ownerName 不能为空");
        }
        String normRole = "GUEST".equalsIgnoreCase(role) ? "GUEST" : "OWNER";
        String displayUser = "GUEST".equals(normRole)
            ? ((guestName != null && !guestName.trim().isEmpty()) ? guestName.trim() : ("Guest@" + ownerName.trim()))
            : ownerName.trim();

        byte[] raw = new byte[24];
        RNG.nextBytes(raw);
        StringBuilder sb = new StringBuilder(56);
        sb.append("GUEST".equals(normRole) ? "gdg_" : "gdo_");
        for (byte b : raw) {
            sb.append(String.format("%02x", b & 0xff));
        }
        String plaintext = sb.toString();
        String hashHex = sha256Hex(plaintext);

        TokenRecord rec = new TokenRecord();
        rec.id = "tk-" + hashHex.substring(0, 10);
        rec.tokenHashHex = hashHex;
        rec.preview = plaintext.substring(0, 8) + "…" + plaintext.substring(plaintext.length() - 4);
        rec.role = normRole;
        rec.username = displayUser;
        rec.ownerName = ownerName.trim();
        rec.label = label == null ? "" : label.trim();
        rec.createdAt = System.currentTimeMillis();
        rec.expiresAt = ttlHours > 0 ? (rec.createdAt + ttlHours * 3600_000L) : 0L;

        apiTokens.put(rec.id, rec);
        saveTokens();

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("id", rec.id);
        out.put("token", plaintext);
        out.put("preview", rec.preview);
        out.put("role", rec.role);
        out.put("username", rec.username);
        out.put("ownerName", rec.ownerName);
        out.put("label", rec.label);
        out.put("expiresAt", Long.valueOf(rec.expiresAt));
        return out;
    }

    public AuthSession loginWithToken(String rawToken, String ip) {
        if (isRateLimited(ip)) {
            throw new IllegalStateException("登录失败次数过多，请 5 分钟后再试");
        }
        if (rawToken == null || rawToken.trim().length() < 12) {
            recordFailure(ip);
            throw new IllegalArgumentException("访问令牌格式无效");
        }
        String hashHex = sha256Hex(rawToken.trim());
        long now = System.currentTimeMillis();
        TokenRecord matched = null;
        for (TokenRecord rec : apiTokens.values()) {
            if (constantTimeEquals(rec.tokenHashHex, hashHex)) {
                matched = rec;
                break;
            }
        }
        if (matched == null || (matched.expiresAt > 0L && now > matched.expiresAt)) {
            recordFailure(ip);
            throw new IllegalArgumentException("访问令牌无效或已过期");
        }
        clearFailure(ip);
        String guestOwner = "GUEST".equals(matched.role) ? matched.ownerName : "";
        return createSessionWithRole(matched.username, matched.role, guestOwner);
    }

    public List<Map<String, Object>> listTokens(String caller, boolean isOp) {
        long now = System.currentTimeMillis();
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (TokenRecord rec : apiTokens.values()) {
            if (!isOp && (caller == null || !caller.equalsIgnoreCase(rec.ownerName))) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("id", rec.id);
            m.put("preview", rec.preview);
            m.put("role", rec.role);
            m.put("username", rec.username);
            m.put("ownerName", rec.ownerName);
            m.put("label", rec.label == null ? "" : rec.label);
            m.put("createdAt", Long.valueOf(rec.createdAt));
            m.put("expiresAt", Long.valueOf(rec.expiresAt));
            m.put("expired", Boolean.valueOf(rec.expiresAt > 0L && now > rec.expiresAt));
            out.add(m);
        }
        return out;
    }

    public synchronized boolean revokeToken(String tokenId, String caller, boolean isOp) {
        if (tokenId == null || tokenId.trim().isEmpty()) {
            return false;
        }
        TokenRecord rec = apiTokens.get(tokenId.trim());
        if (rec == null) {
            return false;
        }
        if (!isOp && (caller == null || !caller.equalsIgnoreCase(rec.ownerName))) {
            throw new SecurityException("只能撤销自己签发的令牌");
        }
        apiTokens.remove(tokenId.trim());
        saveTokens();
        return true;
    }

    public AuthSession validateSession(String token) {
        if (token == null || token.trim().isEmpty()) {
            return null;
        }
        AuthSession s = sessions.get(token.trim());
        if (s == null) {
            return null;
        }
        if (System.currentTimeMillis() > s.expiresAt) {
            sessions.remove(token.trim());
            return null;
        }
        return s;
    }

    public void logout(String token) {
        if (token != null) {
            sessions.remove(token.trim());
        }
    }

    public static boolean isLoopback(String ip) {
        if (ip == null) {
            return false;
        }
        String clean = ip.trim();
        return "127.0.0.1".equals(clean) || "::1".equals(clean) || "0:0:0:0:0:0:0:1".equals(clean);
    }

    private void recordFailure(String ip) {
        if (ip == null) {
            return;
        }
        long now = System.currentTimeMillis();
        RateState st = failRates.get(ip);
        if (st == null || now - st.windowStart > RATE_WINDOW_MS) {
            st = new RateState();
            st.windowStart = now;
            st.failures = 1;
            failRates.put(ip, st);
        } else {
            st.failures++;
        }
    }

    private void clearFailure(String ip) {
        if (ip != null) {
            failRates.remove(ip);
        }
    }

    private AuthSession createSession(String displayName) {
        OpResolver.OpResult opRes = resolveOp(displayName);
        return createSessionWithRole(displayName, opRes.op ? "OP" : "OWNER", "");
    }

    private AuthSession createSessionWithRole(String displayName, String role, String guestOwner) {
        pruneSessions();
        byte[] bytes = new byte[24];
        RNG.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(48);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b & 0xff));
        }
        String token = sb.toString();
        String effRole = "GUEST".equalsIgnoreCase(role) ? "GUEST" : (resolveOp(displayName).op ? "OP" : "OWNER");
        AuthSession session = new AuthSession(token, displayName, effRole, guestOwner,
            System.currentTimeMillis() + SESSION_TTL_MS);
        sessions.put(token, session);
        return session;
    }

    private void pruneSessions() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, AuthSession>> it = sessions.entrySet().iterator();
        while (it.hasNext()) {
            if (now > it.next().getValue().expiresAt) {
                it.remove();
            }
        }
    }

    private void loadUsers() {
        users.clear();
        if (usersFile == null || !usersFile.isFile()) {
            return;
        }
        try (InputStreamReader reader = new InputStreamReader(new FileInputStream(usersFile), StandardCharsets.UTF_8)) {
            Map<String, UserRecord> loaded = GSON.fromJson(
                reader,
                new TypeToken<Map<String, UserRecord>>() {}.getType());
            if (loaded != null) {
                users.putAll(loaded);
            }
        } catch (Exception e) {
            log.warn("Failed to load GridDeck users file", e);
        }
    }

    private synchronized void saveUsers() {
        if (usersFile == null) {
            return;
        }
        try {
            File parent = usersFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            Map<String, UserRecord> snapshot = new HashMap<String, UserRecord>(users);
            try (OutputStreamWriter writer = new OutputStreamWriter(
                new FileOutputStream(usersFile),
                StandardCharsets.UTF_8)) {
                GSON.toJson(snapshot, writer);
            }
        } catch (Exception e) {
            log.warn("Failed to save GridDeck users file", e);
        }
    }

    private void loadTokens() {
        apiTokens.clear();
        if (tokensFile == null || !tokensFile.isFile()) {
            return;
        }
        try (InputStreamReader reader = new InputStreamReader(new FileInputStream(tokensFile), StandardCharsets.UTF_8)) {
            Map<String, TokenRecord> loaded = GSON.fromJson(
                reader,
                new TypeToken<Map<String, TokenRecord>>() {}.getType());
            if (loaded != null) {
                apiTokens.putAll(loaded);
            }
        } catch (Exception e) {
            log.warn("Failed to load GridDeck web-tokens.json", e);
        }
    }

    private synchronized void saveTokens() {
        if (tokensFile == null) {
            return;
        }
        try {
            File parent = tokensFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            Map<String, TokenRecord> snapshot = new HashMap<String, TokenRecord>(apiTokens);
            try (OutputStreamWriter writer = new OutputStreamWriter(
                new FileOutputStream(tokensFile),
                StandardCharsets.UTF_8)) {
                GSON.toJson(snapshot, writer);
            }
        } catch (Exception e) {
            log.warn("Failed to save GridDeck web-tokens.json", e);
        }
    }

    private static String sha256Hex(String input) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : d) {
                sb.append(String.format("%02x", b & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException("SHA-256 unavailable", e);
        }
    }

    private static byte[] pbkdf2(String password, byte[] salt) {
        try {
            PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, 65536, 256);
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return skf.generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new RuntimeException("PBKDF2 unavailable", e);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static String normalize(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }
}
