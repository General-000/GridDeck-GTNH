package com.general000.griddeck.core.auth;

import java.io.File;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.util.AtomicJsonStore;
import com.general000.griddeck.core.util.CoreCryptoUtil;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

/**
 * Core authentication layer supporting:
 * 1. One-time 6-digit login code ({@code /gd code}, 5 min TTL, atomic single-use, 5-attempt lockout)
 * 2. Persistent PBKDF2-HMAC-SHA256 passwords ({@code /gd passwd} & Web UI, 65536 rounds + 16B salt, 6..128 chars, constant-time dummy hash)
 * 3. Persistent Owner & non-spoofable Guest Read-Only API tokens (O(1) hash lookup, capped, instant session revocation)
 * 4. Singleplayer localhost convenience login (blocked behind proxy headers or non-loopback Host)
 * 5. Thread-safe per-IP & per-account sliding-window rate limiting
 */
public final class AuthLayer {

    public static final String SESSION_COOKIE_NAME = "griddeck_sid";

    public static final int MIN_PASSWORD_LENGTH = 6;
    public static final int MAX_PASSWORD_LENGTH = 128;
    public static final int MAX_CODE_ATTEMPTS = 5;
    public static final int MAX_TOKENS_PER_OWNER = 20;
    public static final int MAX_TOKENS_GLOBAL = 500;
    public static final int MAX_SESSIONS_GLOBAL = 1000;
    public static final int MAX_SESSIONS_PER_USER = 16;
    private static final int MAX_RATE_ENTRIES = 4096;

    private static final SecureRandom RNG = new SecureRandom();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final long CODE_TTL_MS = 5 * 60 * 1000L;
    private static final long SESSION_TTL_MS = 7L * 24 * 60 * 60 * 1000L;
    private static final long RATE_WINDOW_MS = 5 * 60 * 1000L;
    private static final int MAX_FAILURES_PER_WINDOW = 10;
    private static final byte[] DUMMY_SALT = "GridDeckDummySalt!".substring(0, 16).getBytes(StandardCharsets.UTF_8);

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
        final AtomicInteger failedAttempts = new AtomicInteger(0);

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
        public String username;   // Canonical: "guest:<owner>:<alias>" for GUEST, or owner name for OWNER
        public String guestAlias; // Sanitized guest alias (empty for OWNER)
        public String ownerName;  // Owner player name (for GUEST tokens, owner of allowed networks)
        public String label;
        public long createdAt;
        public long expiresAt;    // 0 = never expires
    }

    public static final class AuthSession {
        public final String token;
        public final String username;
        public final String role;          // OP, OWNER, or GUEST
        public final String guestOwner;    // Non-empty for GUEST
        public final String guestAlias;    // Sanitized display alias for GUEST
        public final String sourceTokenId; // TokenRecord.id if created from API token, else ""
        public final long createdAt;
        public final long expiresAt;

        public AuthSession(String token, String username, long expiresAt) {
            this(token, username, "OWNER", "", "", "", System.currentTimeMillis(), expiresAt);
        }

        public AuthSession(String token, String username, String role, String guestOwner, long expiresAt) {
            this(token, username, role, guestOwner, "", "", System.currentTimeMillis(), expiresAt);
        }

        public AuthSession(String token, String username, String role, String guestOwner, String guestAlias,
            String sourceTokenId, long createdAt, long expiresAt) {
            this.token = token;
            this.username = username;
            this.role = role == null ? "OWNER" : role;
            this.guestOwner = guestOwner == null ? "" : guestOwner;
            this.guestAlias = guestAlias == null ? "" : guestAlias;
            this.sourceTokenId = sourceTokenId == null ? "" : sourceTokenId;
            this.createdAt = createdAt;
            this.expiresAt = expiresAt;
        }
    }

    private static final class RateState {
        final long windowStart;
        final int failures;

        RateState(long windowStart, int failures) {
            this.windowStart = windowStart;
            this.failures = failures;
        }
    }

    private final Logger log;
    private final CoreConfig config;
    private final Map<String, UserRecord> users = new ConcurrentHashMap<String, UserRecord>();
    private final Map<String, TokenRecord> apiTokens = new ConcurrentHashMap<String, TokenRecord>();
    private final Map<String, TokenRecord> apiTokensByHash = new ConcurrentHashMap<String, TokenRecord>();
    private final Map<String, OneTimeCode> codes = new ConcurrentHashMap<String, OneTimeCode>();
    private final Map<String, AuthSession> sessions = new ConcurrentHashMap<String, AuthSession>();
    private final ConcurrentHashMap<String, RateState> failRates = new ConcurrentHashMap<String, RateState>();
    private final ConcurrentHashMap<String, RateState> accountFailRates = new ConcurrentHashMap<String, RateState>();

    private File usersFile;
    private File tokensFile;
    private volatile boolean dedicatedServer = true;
    private volatile String singleplayerOwner = "LocalPlayer";
    private volatile OpResolver opResolver = new OpResolver(new File("."), true, null);
    private volatile Consumer<Set<String>> onSessionsInvalidated;

    public AuthLayer(Logger log, CoreConfig config) {
        this.log = log;
        this.config = config;
    }

    public void setOnSessionsInvalidated(Consumer<Set<String>> listener) {
        this.onSessionsInvalidated = listener;
    }

    public synchronized void init(File configDir) {
        if (configDir == null) {
            return;
        }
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

    /**
     * Hardened localhost no-auth check that ALWAYS rejects requests carrying reverse-proxy headers
     * or targeting a non-loopback HTTP {@code Host} header.
     */
    public boolean isLocalNoAuthAllowed(String remoteIp, boolean hasProxyHeaders, String hostHeader) {
        if (hasProxyHeaders) {
            return false;
        }
        if (!isLoopbackHostHeader(hostHeader)) {
            return false;
        }
        return isLocalNoAuthAllowed(remoteIp);
    }

    public OpResolver.OpResult resolveOp(String username) {
        return opResolver.resolve(username);
    }

    public String generateOneTimeCode(String playerName) {
        if (playerName == null || playerName.trim().isEmpty()) {
            throw new IllegalArgumentException("玩家名不能为空");
        }
        String cleanName = playerName.trim();
        String key = normalize(cleanName);
        int num = RNG.nextInt(900000) + 100000;
        String code = Integer.toString(num);
        codes.put(key, new OneTimeCode(cleanName, code, System.currentTimeMillis() + CODE_TTL_MS));
        return code;
    }

    public void setPassword(String playerName, String rawPassword) {
        if (playerName == null || playerName.trim().isEmpty()) {
            throw new IllegalArgumentException("玩家名不能为空");
        }
        if (rawPassword == null || rawPassword.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("密码长度至少为 " + MIN_PASSWORD_LENGTH + " 位");
        }
        if (rawPassword.length() > MAX_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("密码长度不能超过 " + MAX_PASSWORD_LENGTH + " 位");
        }
        String cleanName = playerName.trim();
        byte[] salt = new byte[16];
        RNG.nextBytes(salt);
        byte[] hash = pbkdf2(rawPassword, salt);
        UserRecord rec = new UserRecord();
        rec.displayName = cleanName;
        rec.saltB64 = Base64.getEncoder().encodeToString(salt);
        rec.hashB64 = Base64.getEncoder().encodeToString(hash);
        rec.updatedAt = System.currentTimeMillis();
        users.put(normalize(cleanName), rec);
        saveUsers();
    }

    /**
     * Authenticated web password update endpoint ({@code POST /api/auth/password}).
     */
    public void changePasswordAuthenticated(String username, String newPassword) {
        if (username == null || username.trim().isEmpty()) {
            throw new IllegalArgumentException("玩家名不能为空");
        }
        if (username.trim().toLowerCase(Locale.ROOT).startsWith("guest:")) {
            throw new SecurityException("访客账户不能修改密码");
        }
        setPassword(username.trim(), newPassword);
    }

    public boolean isRateLimited(String ip) {
        return isBucketRateLimited(failRates, ip);
    }

    public boolean isRateLimited(String ip, String account) {
        return isBucketRateLimited(failRates, ip) || isBucketRateLimited(accountFailRates, normalize(account));
    }

    public void recordExternalAuthFailure(String ip) {
        recordBucketFailure(failRates, ip);
    }

    public void clearExternalAuthFailure(String ip) {
        clearBucketFailure(failRates, ip);
    }

    public AuthSession loginWithCode(String playerName, String code, String ip) {
        String key = normalize(playerName);
        if (isRateLimited(ip, key)) {
            throw new IllegalStateException("登录失败次数过多，请 5 分钟后再试");
        }
        OneTimeCode stored = codes.get(key);
        long now = System.currentTimeMillis();
        if (stored == null || now > stored.expiresAt) {
            if (stored != null) {
                codes.remove(key, stored);
            }
            recordFailure(ip, key);
            throw new IllegalArgumentException("玩家名或一次性登录码无效（请在游戏内输入 /gd code 获取）");
        }
        if (code == null || !CoreCryptoUtil.constantTimeEquals(stored.code, code.trim())) {
            if (stored.failedAttempts.incrementAndGet() >= MAX_CODE_ATTEMPTS) {
                codes.remove(key, stored);
            }
            recordFailure(ip, key);
            throw new IllegalArgumentException("玩家名或一次性登录码无效（请在游戏内输入 /gd code 获取）");
        }
        // Atomic single-use removal to eliminate concurrent double-redemption races
        if (!codes.remove(key, stored)) {
            recordFailure(ip, key);
            throw new IllegalArgumentException("玩家名或一次性登录码无效（请在游戏内输入 /gd code 获取）");
        }
        clearFailure(ip, key);
        return createSession(stored.displayName);
    }

    public AuthSession loginWithPassword(String playerName, String password, String ip) {
        String key = normalize(playerName);
        if (isRateLimited(ip, key)) {
            throw new IllegalStateException("登录失败次数过多，请 5 分钟后再试");
        }
        if (password == null || password.isEmpty() || password.length() > MAX_PASSWORD_LENGTH) {
            recordFailure(ip, key);
            throw new IllegalArgumentException("玩家名或密码错误");
        }
        UserRecord rec = users.get(key);
        if (rec == null) {
            // Constant-work dummy PBKDF2 to eliminate user-existence timing oracle
            pbkdf2(password, DUMMY_SALT);
            recordFailure(ip, key);
            throw new IllegalArgumentException("玩家名或密码错误");
        }
        byte[] salt = Base64.getDecoder().decode(rec.saltB64);
        byte[] expected = Base64.getDecoder().decode(rec.hashB64);
        byte[] actual = pbkdf2(password, salt);
        if (!MessageDigest.isEqual(expected, actual)) {
            recordFailure(ip, key);
            throw new IllegalArgumentException("玩家名或密码错误");
        }
        clearFailure(ip, key);
        return createSession(rec.displayName);
    }

    public AuthSession loginLocalDirect(String remoteIp) {
        if (!isLocalNoAuthAllowed(remoteIp)) {
            throw new IllegalStateException("当前环境不允许免密登录，请使用游戏内 /gd code 或密码");
        }
        return createSession(singleplayerOwner != null ? singleplayerOwner : "LocalPlayer");
    }

    public AuthSession loginLocalDirect(String remoteIp, boolean hasProxyHeaders, String hostHeader) {
        if (!isLocalNoAuthAllowed(remoteIp, hasProxyHeaders, hostHeader)) {
            throw new IllegalStateException("当前环境不允许免密登录，请使用游戏内 /gd code 或密码");
        }
        return createSession(singleplayerOwner != null ? singleplayerOwner : "LocalPlayer");
    }

    /**
     * Issues a persistent Owner or Guest Read-Only access token.
     * Plaintext token is returned ONCE; only SHA-256 hash is persisted on disk.
     * For {@code GUEST}, canonical username is strictly namespaced as {@code guest:<owner>:<cleanAlias>}.
     */
    public synchronized Map<String, Object> issueAccessToken(String ownerName, String role, String guestName,
        String label, int ttlHours) {
        if (ownerName == null || ownerName.trim().isEmpty()) {
            throw new IllegalArgumentException("ownerName 不能为空");
        }
        String cleanOwner = ownerName.trim();
        pruneExpiredTokensLocked();

        if (apiTokens.size() >= MAX_TOKENS_GLOBAL) {
            throw new IllegalStateException("全局访问令牌数量已达上限 (" + MAX_TOKENS_GLOBAL + ")");
        }
        int ownerCount = 0;
        for (TokenRecord existing : apiTokens.values()) {
            if (existing != null && cleanOwner.equalsIgnoreCase(existing.ownerName)) {
                ownerCount++;
            }
        }
        if (ownerCount >= MAX_TOKENS_PER_OWNER) {
            throw new IllegalStateException("每个玩家最多签发 " + MAX_TOKENS_PER_OWNER + " 个访问令牌");
        }

        String normRole = "GUEST".equalsIgnoreCase(role) ? "GUEST" : "OWNER";
        String cleanAlias = "";
        String canonicalUsername;
        if ("GUEST".equals(normRole)) {
            cleanAlias = sanitizeGuestAlias(guestName);
            canonicalUsername = "guest:" + cleanOwner + ":" + cleanAlias;
        } else {
            canonicalUsername = cleanOwner;
        }

        byte[] raw = new byte[24];
        RNG.nextBytes(raw);
        StringBuilder sb = new StringBuilder(56);
        sb.append("GUEST".equals(normRole) ? "gdg_" : "gdo_");
        for (byte b : raw) {
            sb.append(String.format("%02x", Integer.valueOf(b & 0xff)));
        }
        String plaintext = sb.toString();
        String hashHex = CoreCryptoUtil.sha256Hex(plaintext);

        TokenRecord rec = new TokenRecord();
        rec.id = "tk-" + hashHex.substring(0, 10);
        rec.tokenHashHex = hashHex;
        rec.preview = plaintext.substring(0, 8) + "…" + plaintext.substring(plaintext.length() - 4);
        rec.role = normRole;
        rec.username = canonicalUsername;
        rec.guestAlias = cleanAlias;
        rec.ownerName = cleanOwner;
        rec.label = label == null ? "" : label.trim();
        rec.createdAt = System.currentTimeMillis();
        rec.expiresAt = ttlHours > 0 ? (rec.createdAt + ttlHours * 3600_000L) : 0L;

        apiTokens.put(rec.id, rec);
        apiTokensByHash.put(rec.tokenHashHex, rec);
        saveTokens();

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("id", rec.id);
        out.put("token", plaintext);
        out.put("preview", rec.preview);
        out.put("role", rec.role);
        out.put("username", rec.username);
        out.put("guestAlias", rec.guestAlias);
        out.put("ownerName", rec.ownerName);
        out.put("label", rec.label);
        out.put("expiresAt", Long.valueOf(rec.expiresAt));
        return out;
    }

    public AuthSession loginWithToken(String rawToken, String ip) {
        if (isRateLimited(ip)) {
            throw new IllegalStateException("登录失败次数过多，请 5 分钟后再试");
        }
        if (rawToken == null || rawToken.trim().length() < 12 || rawToken.trim().length() > 256) {
            recordBucketFailure(failRates, ip);
            throw new IllegalArgumentException("访问令牌格式无效");
        }
        String hashHex = CoreCryptoUtil.sha256Hex(rawToken.trim());
        long now = System.currentTimeMillis();
        TokenRecord matched = apiTokensByHash.get(hashHex);
        if (matched == null || !CoreCryptoUtil.constantTimeEquals(matched.tokenHashHex, hashHex)
            || (matched.expiresAt > 0L && now > matched.expiresAt)) {
            recordBucketFailure(failRates, ip);
            throw new IllegalArgumentException("访问令牌无效或已过期");
        }
        clearBucketFailure(failRates, ip);
        boolean isGuest = "GUEST".equalsIgnoreCase(matched.role);
        String guestOwner = isGuest ? matched.ownerName : "";
        String guestAlias = isGuest ? effectiveGuestAlias(matched) : "";
        String username = isGuest ? ensureCanonicalGuestUsername(matched) : matched.username;
        return createSessionWithRole(username, matched.role, guestOwner, guestAlias, matched.id);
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
            m.put("guestAlias", rec.guestAlias == null ? "" : rec.guestAlias);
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
        String cleanId = tokenId.trim();
        TokenRecord rec = apiTokens.get(cleanId);
        if (rec == null) {
            return false;
        }
        if (!isOp && (caller == null || !caller.equalsIgnoreCase(rec.ownerName))) {
            throw new SecurityException("只能撤销自己签发的令牌");
        }
        apiTokens.remove(cleanId);
        if (rec.tokenHashHex != null) {
            apiTokensByHash.remove(rec.tokenHashHex, rec);
        }
        saveTokens();

        // Immediately purge all AuthSessions derived from this token and close active WS sessions
        Set<String> invalidated = new HashSet<String>();
        Iterator<Map.Entry<String, AuthSession>> it = sessions.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, AuthSession> e = it.next();
            AuthSession s = e.getValue();
            if (s != null && cleanId.equals(s.sourceTokenId)) {
                it.remove();
                invalidated.add(s.token);
            }
        }
        notifySessionsInvalidated(invalidated);
        return true;
    }

    public AuthSession validateSession(String token) {
        if (token == null || token.trim().isEmpty()) {
            return null;
        }
        String clean = token.trim();
        AuthSession s = sessions.get(clean);
        if (s == null) {
            return null;
        }
        if (System.currentTimeMillis() > s.expiresAt) {
            sessions.remove(clean, s);
            return null;
        }
        return s;
    }

    public void logout(String token) {
        if (token == null || token.trim().isEmpty()) {
            return;
        }
        String clean = token.trim();
        sessions.remove(clean);
        notifySessionsInvalidated(Collections.singleton(clean));
    }

    public int activeSessionCount() {
        pruneSessions();
        return sessions.size();
    }

    /**
     * Checks whether {@code ip} is a loopback literal (IPv4 {@code 127.0.0.0/8}, IPv6 {@code ::1},
     * scoped IPv6 {@code 0:0:0:0:0:0:0:1%0}, or IPv4-mapped IPv6 {@code ::ffff:127.0.0.1}).
     * Never performs DNS lookups.
     */
    public static boolean isLoopback(String ip) {
        if (ip == null) {
            return false;
        }
        String clean = ip.trim();
        if (clean.isEmpty()) {
            return false;
        }
        if (clean.startsWith("[") && clean.endsWith("]") && clean.length() > 2) {
            clean = clean.substring(1, clean.length() - 1);
        }
        int pct = clean.indexOf('%');
        if (pct > 0) {
            clean = clean.substring(0, pct);
        }
        if ("127.0.0.1".equals(clean) || "::1".equals(clean) || "0:0:0:0:0:0:0:1".equals(clean)) {
            return true;
        }
        if (!isIpLiteralChars(clean)) {
            return false;
        }
        try {
            InetAddress addr = InetAddress.getByName(clean);
            if (addr.isLoopbackAddress()) {
                return true;
            }
            byte[] raw = addr.getAddress();
            if (raw.length == 4) {
                return (raw[0] & 0xFF) == 127;
            }
            if (raw.length == 16) {
                boolean prefixZero10 = true;
                for (int i = 0; i < 10; i++) {
                    if (raw[i] != 0) {
                        prefixZero10 = false;
                        break;
                    }
                }
                if (prefixZero10 && raw[10] == (byte) 0xFF && raw[11] == (byte) 0xFF) {
                    return (raw[12] & 0xFF) == 127;
                }
            }
            return false;
        } catch (Exception ignored) {
            return false;
        }
    }

    public static boolean isLoopbackHostHeader(String hostHeader) {
        if (hostHeader == null) {
            return false;
        }
        String s = hostHeader.trim();
        if (s.isEmpty()) {
            return false;
        }
        String host;
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close <= 1) {
                return false;
            }
            host = s.substring(1, close);
        } else {
            int firstColon = s.indexOf(':');
            int lastColon = s.lastIndexOf(':');
            if (firstColon > 0 && firstColon == lastColon) {
                host = s.substring(0, firstColon);
            } else {
                host = s;
            }
        }
        String lower = host.trim().toLowerCase(Locale.ROOT);
        return "localhost".equals(lower) || isLoopback(lower);
    }

    public static String sanitizeGuestAlias(String rawAlias) {
        if (rawAlias == null) {
            return "guest";
        }
        String trimmed = rawAlias.trim();
        StringBuilder out = new StringBuilder(32);
        for (int i = 0; i < trimmed.length() && out.length() < 32; i++) {
            char c = trimmed.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '_' || c == '.' || c == '-'
                || (c >= '\u4e00' && c <= '\u9fa5');
            if (ok) {
                out.append(c);
            }
        }
        return out.length() == 0 ? "guest" : out.toString();
    }

    private static String effectiveGuestAlias(TokenRecord rec) {
        if (rec.guestAlias != null && !rec.guestAlias.trim().isEmpty()) {
            return sanitizeGuestAlias(rec.guestAlias);
        }
        if (rec.username != null && rec.username.startsWith("guest:")) {
            int last = rec.username.lastIndexOf(':');
            if (last > 5 && last < rec.username.length() - 1) {
                return sanitizeGuestAlias(rec.username.substring(last + 1));
            }
        }
        return sanitizeGuestAlias(rec.username);
    }

    private static String ensureCanonicalGuestUsername(TokenRecord rec) {
        String owner = rec.ownerName == null ? "unknown" : rec.ownerName.trim();
        String alias = effectiveGuestAlias(rec);
        String prefix = "guest:" + owner + ":";
        if (rec.username != null && rec.username.startsWith(prefix) && rec.username.length() > prefix.length()) {
            return rec.username;
        }
        return prefix + alias;
    }

    private void notifySessionsInvalidated(Set<String> tokens) {
        if (tokens == null || tokens.isEmpty()) {
            return;
        }
        Consumer<Set<String>> cb = onSessionsInvalidated;
        if (cb != null) {
            try {
                cb.accept(tokens);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                if (log != null) {
                    log.warn("[GridDeck] Session invalidation callback error", t);
                }
            }
        }
    }

    private boolean isBucketRateLimited(ConcurrentHashMap<String, RateState> map, String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        RateState st = map.get(key);
        if (st == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (now - st.windowStart > RATE_WINDOW_MS) {
            map.remove(key, st);
            return false;
        }
        return st.failures >= MAX_FAILURES_PER_WINDOW;
    }

    private void recordFailure(String ip, String accountKey) {
        recordBucketFailure(failRates, ip);
        recordBucketFailure(accountFailRates, accountKey);
    }

    private void clearFailure(String ip, String accountKey) {
        clearBucketFailure(failRates, ip);
        clearBucketFailure(accountFailRates, accountKey);
    }

    private void recordBucketFailure(ConcurrentHashMap<String, RateState> map, String key) {
        if (key == null || key.isEmpty()) {
            return;
        }
        final long now = System.currentTimeMillis();
        if (map.size() >= MAX_RATE_ENTRIES) {
            sweepExpiredRates(map, now);
        }
        map.compute(key, (k, existing) -> {
            if (existing == null || (now - existing.windowStart) > RATE_WINDOW_MS) {
                return new RateState(now, 1);
            }
            return new RateState(existing.windowStart, existing.failures + 1);
        });
    }

    private static void clearBucketFailure(ConcurrentHashMap<String, RateState> map, String key) {
        if (key != null && !key.isEmpty()) {
            map.remove(key);
        }
    }

    private static void sweepExpiredRates(ConcurrentHashMap<String, RateState> map, long now) {
        Iterator<Map.Entry<String, RateState>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            RateState st = it.next().getValue();
            if (st == null || (now - st.windowStart) > RATE_WINDOW_MS) {
                it.remove();
            }
        }
        if (map.size() >= MAX_RATE_ENTRIES) {
            // Drop oldest half if flooded within a single window
            int toDrop = map.size() / 2;
            Iterator<String> keys = map.keySet().iterator();
            while (toDrop > 0 && keys.hasNext()) {
                keys.next();
                keys.remove();
                toDrop--;
            }
        }
    }

    private AuthSession createSession(String displayName) {
        OpResolver.OpResult opRes = resolveOp(displayName);
        return createSessionWithRole(displayName, opRes.op ? "OP" : "OWNER", "", "", "");
    }

    private AuthSession createSessionWithRole(String displayName, String role, String guestOwner,
        String guestAlias, String sourceTokenId) {
        pruneSessions();
        Set<String> evicted = enforceSessionBounds(displayName);

        byte[] bytes = new byte[24];
        RNG.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(48);
        for (byte b : bytes) {
            sb.append(String.format("%02x", Integer.valueOf(b & 0xff)));
        }
        String token = sb.toString();
        boolean isGuest = "GUEST".equalsIgnoreCase(role);
        String effRole = isGuest ? "GUEST" : (resolveOp(displayName).op ? "OP" : "OWNER");
        long now = System.currentTimeMillis();
        AuthSession session = new AuthSession(
            token,
            displayName,
            effRole,
            isGuest ? guestOwner : "",
            isGuest ? guestAlias : "",
            sourceTokenId,
            now,
            now + SESSION_TTL_MS);
        sessions.put(token, session);
        if (!evicted.isEmpty()) {
            notifySessionsInvalidated(evicted);
        }
        return session;
    }

    private Set<String> enforceSessionBounds(String displayName) {
        Set<String> evicted = new HashSet<String>();
        String normUser = normalize(displayName);
        List<AuthSession> userSessions = new ArrayList<AuthSession>();
        for (AuthSession s : sessions.values()) {
            if (s != null && normUser.equals(normalize(s.username))) {
                userSessions.add(s);
            }
        }
        if (userSessions.size() >= MAX_SESSIONS_PER_USER) {
            Collections.sort(userSessions, new Comparator<AuthSession>() {
                @Override
                public int compare(AuthSession a, AuthSession b) {
                    return Long.compare(a.createdAt, b.createdAt);
                }
            });
            int removeCount = (userSessions.size() - MAX_SESSIONS_PER_USER) + 1;
            for (int i = 0; i < removeCount && i < userSessions.size(); i++) {
                AuthSession victim = userSessions.get(i);
                if (sessions.remove(victim.token, victim)) {
                    evicted.add(victim.token);
                }
            }
        }
        if (sessions.size() >= MAX_SESSIONS_GLOBAL) {
            List<AuthSession> all = new ArrayList<AuthSession>(sessions.values());
            Collections.sort(all, new Comparator<AuthSession>() {
                @Override
                public int compare(AuthSession a, AuthSession b) {
                    return Long.compare(a.createdAt, b.createdAt);
                }
            });
            int removeCount = (all.size() - MAX_SESSIONS_GLOBAL) + 1;
            for (int i = 0; i < removeCount && i < all.size(); i++) {
                AuthSession victim = all.get(i);
                if (sessions.remove(victim.token, victim)) {
                    evicted.add(victim.token);
                }
            }
        }
        return evicted;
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

    private void pruneExpiredTokensLocked() {
        long now = System.currentTimeMillis();
        boolean changed = false;
        Iterator<Map.Entry<String, TokenRecord>> it = apiTokens.entrySet().iterator();
        while (it.hasNext()) {
            TokenRecord rec = it.next().getValue();
            if (rec != null && rec.expiresAt > 0L && now > rec.expiresAt) {
                it.remove();
                if (rec.tokenHashHex != null) {
                    apiTokensByHash.remove(rec.tokenHashHex, rec);
                }
                changed = true;
            }
        }
        if (changed) {
            saveTokens();
        }
    }

    private void loadUsers() {
        users.clear();
        if (usersFile == null) {
            return;
        }
        try {
            Map<String, UserRecord> loaded = AtomicJsonStore.readJsonWithFallback(
                usersFile,
                new TypeToken<Map<String, UserRecord>>() {}.getType(),
                GSON);
            if (loaded != null) {
                users.putAll(loaded);
            }
        } catch (Exception e) {
            if (log != null) {
                log.warn("Failed to load GridDeck users file", e);
            }
        }
    }

    private synchronized void saveUsers() {
        if (usersFile == null) {
            return;
        }
        try {
            Map<String, UserRecord> snapshot = new HashMap<String, UserRecord>(users);
            AtomicJsonStore.writeJsonAtomic(usersFile, snapshot, GSON, true);
        } catch (Exception e) {
            if (log != null) {
                log.warn("Failed to save GridDeck users file", e);
            }
        }
    }

    private void loadTokens() {
        apiTokens.clear();
        apiTokensByHash.clear();
        if (tokensFile == null) {
            return;
        }
        try {
            Map<String, TokenRecord> loaded = AtomicJsonStore.readJsonWithFallback(
                tokensFile,
                new TypeToken<Map<String, TokenRecord>>() {}.getType(),
                GSON);
            if (loaded != null) {
                for (Map.Entry<String, TokenRecord> e : loaded.entrySet()) {
                    TokenRecord rec = e.getValue();
                    if (rec == null || rec.tokenHashHex == null || rec.tokenHashHex.isEmpty()) {
                        continue;
                    }
                    if ("GUEST".equalsIgnoreCase(rec.role)) {
                        rec.guestAlias = effectiveGuestAlias(rec);
                        rec.username = ensureCanonicalGuestUsername(rec);
                    }
                    apiTokens.put(e.getKey(), rec);
                    apiTokensByHash.put(rec.tokenHashHex, rec);
                }
            }
        } catch (Exception e) {
            if (log != null) {
                log.warn("Failed to load GridDeck web-tokens.json", e);
            }
        }
    }

    private synchronized void saveTokens() {
        if (tokensFile == null) {
            return;
        }
        try {
            Map<String, TokenRecord> snapshot = new HashMap<String, TokenRecord>(apiTokens);
            AtomicJsonStore.writeJsonAtomic(tokensFile, snapshot, GSON, true);
        } catch (Exception e) {
            if (log != null) {
                log.warn("Failed to save GridDeck web-tokens.json", e);
            }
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

    private static boolean isIpLiteralChars(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        boolean hasDotOrColon = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '.' || c == ':') {
                hasDotOrColon = true;
                continue;
            }
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) {
                return false;
            }
        }
        return hasDotOrColon;
    }

    private static String normalize(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }
}
