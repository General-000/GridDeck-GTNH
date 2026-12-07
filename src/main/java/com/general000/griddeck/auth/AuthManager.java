package com.general000.griddeck.auth;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

import com.general000.griddeck.GridDeckConfig;
import com.general000.griddeck.GridDeckMod;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

/**
 * Lightweight authentication manager supporting:
 * 1. In-game 6-digit one-time login codes (/gd code or Shift+right-click hub)
 * 2. Persistent PBKDF2-HMAC-SHA256 passwords (/gd passwd <password>)
 * 3. Optional one-click localhost access when allowLocalNoAuth=true
 */
public final class AuthManager {

    private static final SecureRandom RNG = new SecureRandom();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final long CODE_TTL_MS = 5 * 60 * 1000L;
    private static final long SESSION_TTL_MS = 7L * 24 * 60 * 60 * 1000L;
    private static final long RATE_WINDOW_MS = 5 * 60 * 1000L;
    private static final int MAX_FAILURES_PER_WINDOW = 10;

    private static final Map<String, UserRecord> USERS = new ConcurrentHashMap<String, UserRecord>();
    private static final Map<String, OneTimeCode> CODES = new ConcurrentHashMap<String, OneTimeCode>();
    private static final Map<String, Session> SESSIONS = new ConcurrentHashMap<String, Session>();
    private static final Map<String, RateState> FAIL_RATES = new ConcurrentHashMap<String, RateState>();

    private static File usersFile;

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

    public static final class Session {
        public final String token;
        public final String username;
        public final long expiresAt;

        public Session(String token, String username, long expiresAt) {
            this.token = token;
            this.username = username;
            this.expiresAt = expiresAt;
        }
    }

    private static final class RateState {
        long windowStart;
        int failures;
    }

    private AuthManager() {}

    public static synchronized void init(File configDir) {
        usersFile = new File(configDir, "griddeck-users.json");
        loadUsers();
    }

    private static void loadUsers() {
        USERS.clear();
        if (usersFile == null || !usersFile.isFile()) {
            return;
        }
        try (InputStreamReader reader = new InputStreamReader(new FileInputStream(usersFile), StandardCharsets.UTF_8)) {
            Map<String, UserRecord> loaded = GSON.fromJson(
                reader,
                new TypeToken<Map<String, UserRecord>>() {}.getType());
            if (loaded != null) {
                USERS.putAll(loaded);
            }
        } catch (Exception e) {
            GridDeckMod.LOG.warn("Failed to load GridDeck users file", e);
        }
    }

    private static synchronized void saveUsers() {
        if (usersFile == null) {
            return;
        }
        try {
            File parent = usersFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            Map<String, UserRecord> snapshot = new HashMap<String, UserRecord>(USERS);
            try (OutputStreamWriter writer = new OutputStreamWriter(
                new FileOutputStream(usersFile),
                StandardCharsets.UTF_8)) {
                GSON.toJson(snapshot, writer);
            }
        } catch (Exception e) {
            GridDeckMod.LOG.warn("Failed to save GridDeck users file", e);
        }
    }

    public static String generateOneTimeCode(String playerName) {
        String key = normalize(playerName);
        int num = RNG.nextInt(900000) + 100000;
        String code = Integer.toString(num);
        CODES.put(key, new OneTimeCode(playerName, code, System.currentTimeMillis() + CODE_TTL_MS));
        return code;
    }

    public static void setPassword(String playerName, String rawPassword) {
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
        USERS.put(normalize(playerName), rec);
        saveUsers();
    }

    public static boolean isRateLimited(String ip) {
        if (ip == null) {
            return false;
        }
        RateState st = FAIL_RATES.get(ip);
        if (st == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (now - st.windowStart > RATE_WINDOW_MS) {
            FAIL_RATES.remove(ip);
            return false;
        }
        return st.failures >= MAX_FAILURES_PER_WINDOW;
    }

    private static void recordFailure(String ip) {
        if (ip == null) {
            return;
        }
        long now = System.currentTimeMillis();
        RateState st = FAIL_RATES.get(ip);
        if (st == null || now - st.windowStart > RATE_WINDOW_MS) {
            st = new RateState();
            st.windowStart = now;
            st.failures = 1;
            FAIL_RATES.put(ip, st);
        } else {
            st.failures++;
        }
    }

    private static void clearFailure(String ip) {
        if (ip != null) {
            FAIL_RATES.remove(ip);
        }
    }

    public static Session loginWithCode(String playerName, String code, String ip) {
        if (isRateLimited(ip)) {
            throw new IllegalStateException("登录失败次数过多，请 5 分钟后再试");
        }
        String key = normalize(playerName);
        OneTimeCode stored = CODES.get(key);
        long now = System.currentTimeMillis();
        if (stored == null || now > stored.expiresAt || code == null
            || !constantTimeEquals(stored.code, code.trim())) {
            recordFailure(ip);
            throw new IllegalArgumentException("玩家名或一次性登录码无效（请在游戏内输入 /gd code 获取）");
        }
        CODES.remove(key);
        clearFailure(ip);
        return createSession(stored.displayName);
    }

    public static Session loginWithPassword(String playerName, String password, String ip) {
        if (isRateLimited(ip)) {
            throw new IllegalStateException("登录失败次数过多，请 5 分钟后再试");
        }
        String key = normalize(playerName);
        UserRecord rec = USERS.get(key);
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

    public static Session loginLocalDirect(String remoteIp) {
        if (!GridDeckConfig.allowLocalNoAuth || !isLoopback(remoteIp)) {
            throw new IllegalStateException("当前环境不允许免密登录，请使用游戏内登录码或密码");
        }
        return createSession("LocalPlayer");
    }

    public static Session validateSession(String token) {
        if (token == null || token.trim().isEmpty()) {
            return null;
        }
        Session s = SESSIONS.get(token.trim());
        if (s == null) {
            return null;
        }
        if (System.currentTimeMillis() > s.expiresAt) {
            SESSIONS.remove(token.trim());
            return null;
        }
        return s;
    }

    public static void logout(String token) {
        if (token != null) {
            SESSIONS.remove(token.trim());
        }
    }

    public static boolean isLoopback(String ip) {
        if (ip == null) {
            return false;
        }
        String clean = ip.trim();
        return "127.0.0.1".equals(clean) || "::1".equals(clean) || "0:0:0:0:0:0:0:1".equals(clean);
    }

    private static Session createSession(String displayName) {
        pruneSessions();
        byte[] bytes = new byte[24];
        RNG.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(48);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b & 0xff));
        }
        String token = sb.toString();
        Session session = new Session(token, displayName, System.currentTimeMillis() + SESSION_TTL_MS);
        SESSIONS.put(token, session);
        return session;
    }

    private static void pruneSessions() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, Session>> it = SESSIONS.entrySet().iterator();
        while (it.hasNext()) {
            if (now > it.next().getValue().expiresAt) {
                it.remove();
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
