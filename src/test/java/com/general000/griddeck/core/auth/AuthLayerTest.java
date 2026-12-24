package com.general000.griddeck.core.auth;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.general000.griddeck.core.config.CoreConfig;

/**
 * Comprehensive security tests for {@link AuthLayer}:
 * - Atomic single-use one-time code login & 5-strike invalidation
 * - Password length caps (6..128), unified error message (anti-enumeration), authenticated password change
 * - Token caps (20/owner), non-spoofable guest username, O(1) hash lookup, instant revocation & logout invalidation
 * - Concurrent IP & per-account rate limiting
 * - Proxy-header & Host checks on isLocalNoAuthAllowed + IPv4-mapped/scoped IPv6 loopback detection
 */
public class AuthLayerTest {

    private Logger log;
    private File tempDir;
    private CoreConfig cfg;
    private AuthLayer auth;

    @Before
    public void setUp() throws Exception {
        log = LogManager.getLogger("AuthLayerTest");
        tempDir = Files.createTempDirectory("griddeck-auth-test").toFile();
        cfg = new CoreConfig();
        auth = new AuthLayer(log, cfg);
        auth.init(tempDir);
        auth.attachServerRuntime(true, "Alice", new OpResolver(tempDir, true, null));
    }

    @After
    public void tearDown() {
        deleteRecursive(tempDir);
    }

    @Test
    public void oneTimeCodeIsAtomicSingleUseUnderConcurrency() throws Exception {
        final String code = auth.generateOneTimeCode("Alice");
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        final CountDownLatch ready = new CountDownLatch(threads);
        final CountDownLatch go = new CountDownLatch(1);
        final AtomicInteger successes = new AtomicInteger(0);
        List<Future<Void>> futures = new ArrayList<Future<Void>>();
        try {
            for (int i = 0; i < threads; i++) {
                final String ip = "10.0.0." + (i + 1);
                futures.add(pool.submit(new Callable<Void>() {
                    @Override
                    public Void call() throws Exception {
                        ready.countDown();
                        go.await();
                        try {
                            AuthLayer.AuthSession s = auth.loginWithCode("Alice", code, ip);
                            if (s != null) {
                                successes.incrementAndGet();
                            }
                        } catch (IllegalArgumentException ignored) {}
                        return null;
                    }
                }));
            }
            ready.await();
            go.countDown();
            for (Future<Void> f : futures) {
                f.get();
            }
            assertEquals("Exactly one concurrent thread may redeem a single-use code", 1, successes.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void oneTimeCodeInvalidatesAfterFiveFailedAttempts() {
        String code = auth.generateOneTimeCode("Bob");
        for (int i = 0; i < AuthLayer.MAX_CODE_ATTEMPTS; i++) {
            try {
                auth.loginWithCode("Bob", "000000", "10.0.1." + i);
                fail("Expected invalid code rejection");
            } catch (IllegalArgumentException expected) {}
        }
        // Even the real code must now fail because 5 wrong guesses auto-invalidated it
        try {
            auth.loginWithCode("Bob", code, "10.0.1.99");
            fail("Expected code to be invalidated after 5 failed attempts");
        } catch (IllegalArgumentException expected) {}
    }

    @Test
    public void passwordPolicyLengthCapsUnifiedErrorAndWebChange() {
        // Below minimum length (6) rejected
        try {
            auth.setPassword("Alice", "12345");
            fail("Expected short password rejection");
        } catch (IllegalArgumentException expected) {}

        // Above maximum length (128) rejected
        StringBuilder tooLong = new StringBuilder();
        for (int i = 0; i < 129; i++) tooLong.append('a');
        try {
            auth.setPassword("Alice", tooLong.toString());
            fail("Expected oversized password rejection");
        } catch (IllegalArgumentException expected) {}

        auth.setPassword("Alice", "Secret123!");
        AuthLayer.AuthSession ok = auth.loginWithPassword("Alice", "Secret123!", "192.168.1.2");
        assertNotNull(ok);
        assertEquals("Alice", ok.username);

        // Unified error message for unknown user vs wrong password (no user enumeration)
        String errUnknown = null;
        try {
            auth.loginWithPassword("NonExistentUser", "Secret123!", "192.168.1.3");
        } catch (IllegalArgumentException e) {
            errUnknown = e.getMessage();
        }
        String errWrongPw = null;
        try {
            auth.loginWithPassword("Alice", "WrongPass999", "192.168.1.4");
        } catch (IllegalArgumentException e) {
            errWrongPw = e.getMessage();
        }
        assertNotNull(errUnknown);
        assertEquals("玩家名或密码错误", errUnknown);
        assertEquals(errUnknown, errWrongPw);

        // Authenticated web password change works for OWNER and rejects GUEST
        auth.changePasswordAuthenticated("Alice", "NewSecurePass!");
        assertNotNull(auth.loginWithPassword("Alice", "NewSecurePass!", "192.168.1.5"));
        try {
            auth.changePasswordAuthenticated("guest:Alice:Friend", "AnotherPass1!");
            fail("Expected SecurityException for guest password change");
        } catch (SecurityException expected) {}
    }

    @Test
    public void tokensRespectPerOwnerCapGuestSanitizationAndImmediateRevocation() {
        final Set<String> invalidated = new HashSet<String>();
        auth.setOnSessionsInvalidated(invalidated::addAll);

        // Guest alias is strictly sanitized & namespaced so it cannot spoof OP/MC usernames
        Map<String, Object> guest = auth.issueAccessToken("Alice", "GUEST", "Admin:../evil!访客", "test", 24);
        assertEquals("guest:Alice:Admin..evil访客", guest.get("username"));
        assertEquals("Admin..evil访客", guest.get("guestAlias"));

        AuthLayer.AuthSession gs = auth.loginWithToken(String.valueOf(guest.get("token")), "127.0.0.1");
        assertNotNull(gs);
        assertEquals("GUEST", gs.role);
        assertEquals("Alice", gs.guestOwner);
        assertFalse(auth.resolveOp(gs.username).op);

        // Revocation purges active session & fires WS close callback
        assertTrue(auth.revokeToken(String.valueOf(guest.get("id")), "Alice", false));
        assertNull(auth.validateSession(gs.token));
        assertTrue(invalidated.contains(gs.token));

        // Logout also triggers invalidation callback for active WS teardown
        String code = auth.generateOneTimeCode("Alice");
        AuthLayer.AuthSession s2 = auth.loginWithCode("Alice", code, "127.0.0.1");
        invalidated.clear();
        auth.logout(s2.token);
        assertNull(auth.validateSession(s2.token));
        assertTrue(invalidated.contains(s2.token));

        // Per-owner cap of 20 tokens enforced
        for (int i = 0; i < AuthLayer.MAX_TOKENS_PER_OWNER; i++) {
            auth.issueAccessToken("Bob", "OWNER", "", "t" + i, 0);
        }
        try {
            auth.issueAccessToken("Bob", "OWNER", "", "overflow", 0);
            fail("Expected IllegalStateException at per-owner token cap");
        } catch (IllegalStateException expected) {}
    }

    @Test
    public void rateLimitingHandlesConcurrencyAndPerAccountLockout() throws Exception {
        auth.setPassword("TargetUser", "ValidPass123");
        int threads = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        final CountDownLatch ready = new CountDownLatch(threads);
        final CountDownLatch go = new CountDownLatch(1);
        List<Future<Void>> futures = new ArrayList<Future<Void>>();
        try {
            for (int i = 0; i < threads; i++) {
                final String distinctIp = "203.0.113." + (i + 1);
                futures.add(pool.submit(new Callable<Void>() {
                    @Override
                    public Void call() throws Exception {
                        ready.countDown();
                        go.await();
                        try {
                            auth.loginWithPassword("TargetUser", "WrongPass!", distinctIp);
                        } catch (RuntimeException ignored) {}
                        return null;
                    }
                }));
            }
            ready.await();
            go.countDown();
            for (Future<Void> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }

        // Distributed brute-force across 10 distinct IPs must still lock TargetUser by account bucket
        try {
            auth.loginWithPassword("TargetUser", "ValidPass123", "198.51.100.55");
            fail("Expected per-account rate limit lockout");
        } catch (IllegalStateException expected) {}
    }

    @Test
    public void localNoAuthRejectsProxyHeadersAndNonLoopbackHostAndParsesIpv6Loopback() {
        assertTrue(AuthLayer.isLoopback("127.0.0.1"));
        assertTrue(AuthLayer.isLoopback("127.0.0.42"));
        assertTrue(AuthLayer.isLoopback("::1"));
        assertTrue(AuthLayer.isLoopback("0:0:0:0:0:0:0:1"));
        assertTrue(AuthLayer.isLoopback("0:0:0:0:0:0:0:1%0"));
        assertTrue(AuthLayer.isLoopback("::ffff:127.0.0.1"));
        assertFalse(AuthLayer.isLoopback("192.168.1.1"));
        assertFalse(AuthLayer.isLoopback("8.8.8.8"));

        // Singleplayer integrated server with allowSingleplayerLocalNoAuth=true
        auth.attachServerRuntime(false, "SinglePlayer", new OpResolver(tempDir, false, "SinglePlayer"));
        assertTrue(auth.isLocalNoAuthAllowed("127.0.0.1", false, "localhost:8090"));
        assertTrue(auth.isLocalNoAuthAllowed("::ffff:127.0.0.1", false, "[::1]:8090"));
        // Proxy headers ALWAYS disable local no-auth even from loopback
        assertFalse(auth.isLocalNoAuthAllowed("127.0.0.1", true, "localhost:8090"));
        // Non-loopback Host header ALWAYS disables local no-auth
        assertFalse(auth.isLocalNoAuthAllowed("127.0.0.1", false, "grid.example.com"));
        assertFalse(auth.isLocalNoAuthAllowed("127.0.0.1", false, null));
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        f.delete();
    }
}
