package com.general000.griddeck.ext.social;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.core.spi.BinaryMessageHandler;
import com.general000.griddeck.core.spi.ContractHandler;
import com.general000.griddeck.core.spi.ContractRegistry;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.ExtensionMessageHandler;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.ParamDescriptor;
import com.general000.griddeck.core.spi.ScaleLevel;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.core.spi.TickSliceJob;
import com.general000.griddeck.core.spi.TierLevel;
import com.general000.griddeck.core.spi.TierRegistry;
import com.general000.griddeck.core.spi.TopicActivityListener;
import com.general000.griddeck.ext.social.bridge.FallbackSocialChatBridge;
import com.general000.griddeck.ext.social.model.OnlinePlayerInfo;
import com.general000.griddeck.ext.social.service.SocialService;
import com.google.gson.JsonObject;

/**
 * Pure-Java unit tests for {@code ext.social}:
 * <ul>
 *   <li>Bidirectional chat persistence &amp; reload from {@code chat-history.json}</li>
 *   <li>200-entry ring buffer eviction</li>
 *   <li>Per-user sliding-window rate limiting (10 msgs / 10 s; 11th rejected)</li>
 *   <li>Control-char and {@code \u00A7} injection sanitization &amp; 300-char limit</li>
 *   <li>Screenshot upload MIME + magic-byte + 1.5 MiB size validation</li>
 *   <li>30-screenshot FIFO eviction removing old files and marking history {@code attachmentExpired=true}</li>
 *   <li>{@code players.list} &amp; {@code chat.history} OP vs non-OP / self coordinate visibility</li>
 *   <li>{@code social.broadcast.v1} &amp; {@code social.ops.refresh.v1} contracts and extension lifecycle</li>
 * </ul>
 */
public final class SocialServicesUnitTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    @SuppressWarnings("unchecked")
    public void testBidirectionalChatPersistenceAndReload() throws Exception {
        File dir = tmp.newFolder("social-persist");
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        MockContext ctx = new MockContext(dir);
        FallbackSocialChatBridge bridge = new FallbackSocialChatBridge();
        bridge.setMaxPlayers(32);

        SocialService svc = new SocialService(ctx, bridge, clock::get);
        svc.start();
        Assert.assertTrue(bridge.isStarted());

        // 1. Player joins in-game -> system message + players.update event
        OnlinePlayerInfo steve = new OnlinePlayerInfo(
            "Steve", "11111111-1111-1111-1111-111111111111", 0, 24, false, "survival", 12, 64, -30, true);
        bridge.simulatePlayerJoin(steve);

        // 2. Game -> Web chat
        clock.addAndGet(500L);
        bridge.simulateGameChat("Steve", "Hello from GTNH!", false);

        // 3. Web -> Game chat
        clock.addAndGet(500L);
        Map<String, Object> sendRes = svc.sendWebMessage("Alice", true, "Welcome to GridDeck!", null);
        Assert.assertEquals(Boolean.TRUE, sendRes.get("ok"));
        Map<String, Object> webMsg = (Map<String, Object>) sendRes.get("message");
        Assert.assertEquals("web", webMsg.get("source"));
        Assert.assertEquals("Alice", webMsg.get("sender"));
        Assert.assertEquals("OP", webMsg.get("role"));
        Assert.assertEquals("Welcome to GridDeck!", webMsg.get("text"));

        // Verify game broadcast reached bridge via main thread
        List<String> gameLines = bridge.getBroadcastedMessages();
        Assert.assertEquals(1, gameLines.size());
        Assert.assertEquals("[Web] Alice: Welcome to GridDeck!", gameLines.get(0));

        // 4. Player leaves in-game
        clock.addAndGet(500L);
        bridge.simulatePlayerLeave("Steve");

        // Verify live topic events published
        Assert.assertTrue(ctx.countEvents(SocialService.TOPIC_CHAT_LIVE, SocialService.EVENT_CHAT_MESSAGE) >= 4);
        Assert.assertEquals(2, ctx.countEvents(SocialService.TOPIC_CHAT_LIVE, SocialService.EVENT_PLAYERS_UPDATE));
        // Ensure players.update broadcast NEVER exposes coordinates
        for (PublishedEvent ev : ctx.publishedEvents) {
            if (SocialService.EVENT_PLAYERS_UPDATE.equals(ev.eventAction)) {
                Map<String, Object> pl = (Map<String, Object>) ev.payload;
                List<Map<String, Object>> rows = (List<Map<String, Object>>) pl.get("players");
                for (Map<String, Object> row : rows) {
                    Assert.assertEquals(Boolean.FALSE, row.get("hasCoords"));
                    Assert.assertFalse(row.containsKey("x"));
                }
            }
        }

        // 5. Verify disk file created & reload into a fresh SocialService instance
        Assert.assertTrue(new File(dir, SocialService.HISTORY_FILE_NAME).isFile());
        svc.shutdown();
        Assert.assertFalse(bridge.isStarted());

        SocialService reloaded = new SocialService(ctx, bridge, clock::get);
        Map<String, Object> hist = reloaded.getHistory(50, "Alice", true);
        List<Map<String, Object>> msgs = (List<Map<String, Object>>) hist.get("messages");
        Assert.assertEquals(4, msgs.size());
        Assert.assertEquals("system", msgs.get(0).get("source"));
        Assert.assertTrue(String.valueOf(msgs.get(0).get("text")).contains("Steve"));
        Assert.assertEquals("game", msgs.get(1).get("source"));
        Assert.assertEquals("Hello from GTNH!", msgs.get(1).get("text"));
        Assert.assertEquals("web", msgs.get(2).get("source"));
        Assert.assertEquals("Welcome to GridDeck!", msgs.get(2).get("text"));
        Assert.assertEquals("system", msgs.get(3).get("source"));
        Assert.assertEquals(Integer.valueOf(32), hist.get("maxPlayers"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testRingBufferCapAt200Entries() throws Exception {
        File dir = tmp.newFolder("social-ring");
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        MockContext ctx = new MockContext(dir);
        FallbackSocialChatBridge bridge = new FallbackSocialChatBridge();
        SocialService svc = new SocialService(ctx, bridge, clock::get);
        svc.start();

        for (int i = 0; i < 235; i++) {
            clock.addAndGet(100L);
            bridge.simulateGameChat("Miner", "Msg #" + i, false);
        }

        Assert.assertEquals(SocialService.MAX_HISTORY, svc.getMessageCount());
        Assert.assertTrue("Game chat must mark historyDirty for async flush", svc.isHistoryDirty());
        svc.flush();
        Assert.assertFalse("flush() must clear historyDirty", svc.isHistoryDirty());

        // Reload from disk and verify ring cap survived persistence
        SocialService reloaded = new SocialService(ctx, bridge, clock::get);
        Assert.assertEquals(SocialService.MAX_HISTORY, reloaded.getMessageCount());

        Map<String, Object> all = reloaded.getHistory(250, "Miner", false);
        List<Map<String, Object>> msgs = (List<Map<String, Object>>) all.get("messages");
        Assert.assertEquals(200, msgs.size());
        Assert.assertEquals("Msg #35", msgs.get(0).get("text"));
        Assert.assertEquals("Msg #234", msgs.get(199).get("text"));

        // Verify limit parameter returns most recent N messages
        Map<String, Object> limited = reloaded.getHistory(10, "Miner", false);
        List<Map<String, Object>> last10 = (List<Map<String, Object>>) limited.get("messages");
        Assert.assertEquals(10, last10.size());
        Assert.assertEquals("Msg #225", last10.get(0).get("text"));
        Assert.assertEquals("Msg #234", last10.get(9).get("text"));
    }

    @Test
    public void testRateLimitingTenPerTenSeconds() throws Exception {
        File dir = tmp.newFolder("social-ratelimit");
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        MockContext ctx = new MockContext(dir);
        FallbackSocialChatBridge bridge = new FallbackSocialChatBridge();
        SocialService svc = new SocialService(ctx, bridge, clock::get);

        // First 10 messages within 10s succeed
        for (int i = 0; i < SocialService.RATE_LIMIT_MAX_MESSAGES; i++) {
            clock.addAndGet(200L);
            Map<String, Object> r = svc.sendWebMessage("Alice", false, "Ping " + i, null);
            Assert.assertEquals(Boolean.TRUE, r.get("ok"));
        }

        // 11th message within window must be rejected
        boolean rateLimited = false;
        try {
            svc.sendWebMessage("Alice", false, "Overflow #11", null);
        } catch (IllegalArgumentException e) {
            rateLimited = true;
        }
        Assert.assertTrue("11th message within 10 seconds must be rejected", rateLimited);

        // Another user at the same timestamp is unaffected
        Map<String, Object> bobRes = svc.sendWebMessage("Bob", false, "Hi from Bob", null);
        Assert.assertEquals(Boolean.TRUE, bobRes.get("ok"));

        // Advance past sliding window (> 10s after earliest Alice message) -> succeeds again
        clock.addAndGet(SocialService.RATE_LIMIT_WINDOW_MS + 50L);
        Map<String, Object> recovered = svc.sendWebMessage("Alice", false, "After cooldown", null);
        Assert.assertEquals(Boolean.TRUE, recovered.get("ok"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testSanitizationControlCharsSectionSignAndLength() throws Exception {
        File dir = tmp.newFolder("social-sanitize");
        MockContext ctx = new MockContext(dir);
        FallbackSocialChatBridge bridge = new FallbackSocialChatBridge();
        SocialService svc = new SocialService(ctx, bridge);

        String dirty = "Hello\r\nWorld\u0000\u0007\t\u00A7cRed\u00A7lBold\u00A7r\u00A7!";
        Map<String, Object> res = svc.sendWebMessage("Alice", false, dirty, null);
        Map<String, Object> msg = (Map<String, Object>) res.get("message");
        String cleaned = String.valueOf(msg.get("text"));

        Assert.assertFalse("Must strip CR", cleaned.contains("\r"));
        Assert.assertFalse("Must strip LF", cleaned.contains("\n"));
        Assert.assertFalse("Must strip NUL", cleaned.contains("\u0000"));
        Assert.assertFalse("Must strip BEL", cleaned.contains("\u0007"));
        Assert.assertFalse("Must strip section sign", cleaned.contains("\u00A7"));
        Assert.assertEquals("Hello World RedBold!", cleaned);

        // Game broadcast must also be completely clean
        Assert.assertEquals("[Web] Alice: Hello World RedBold!", bridge.getBroadcastedMessages().get(0));

        // Exceeding 300 chars must be rejected
        StringBuilder over300 = new StringBuilder();
        for (int i = 0; i < 301; i++) {
            over300.append('a');
        }
        boolean tooLongRejected = false;
        try {
            svc.sendWebMessage("Alice", false, over300.toString(), null);
        } catch (IllegalArgumentException e) {
            tooLongRejected = true;
        }
        Assert.assertTrue("Messages > 300 chars must be rejected", tooLongRejected);

        // Guest username rejected with SecurityException
        boolean guestBlocked = false;
        try {
            svc.sendWebMessage("Guest@Alice", false, "sneaky", null);
        } catch (SecurityException se) {
            guestBlocked = true;
        }
        Assert.assertTrue("Guest users must be blocked from sending chat", guestBlocked);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testScreenshotUploadValidationMagicBytesAndSizeLimit() throws Exception {
        File dir = tmp.newFolder("social-shots-valid");
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        MockContext ctx = new MockContext(dir);
        FallbackSocialChatBridge bridge = new FallbackSocialChatBridge();
        SocialService svc = new SocialService(ctx, bridge, clock::get);

        // 1. Valid PNG (raw base64)
        byte[] pngBytes = makeValidPng(64);
        String pngB64 = Base64.getEncoder().encodeToString(pngBytes);
        Map<String, Object> upPng = svc.uploadScreenshot(
            "Alice", false, "../evil/lsc_base.png", "image/png", pngB64, "LSC Power Plant");
        Assert.assertEquals(Boolean.TRUE, upPng.get("ok"));
        String pngId = String.valueOf(upPng.get("attachmentId"));
        Assert.assertTrue(pngId.startsWith("shot_"));
        Assert.assertTrue(new File(new File(dir, SocialService.SCREENSHOTS_DIR_NAME), pngId + ".png").isFile());

        Map<String, Object> gotPng = svc.getScreenshot(pngId);
        Assert.assertEquals(Boolean.TRUE, gotPng.get("found"));
        Assert.assertEquals(Boolean.FALSE, gotPng.get("expired"));
        Assert.assertEquals("image/png", gotPng.get("mimeType"));
        Assert.assertEquals(pngB64, gotPng.get("dataBase64"));
        Assert.assertFalse("Path traversal must be sanitized",
            String.valueOf(gotPng.get("filename")).contains(".."));

        // 2. Valid JPEG via DataURL prefix
        clock.addAndGet(15_000L);
        byte[] jpgBytes = makeValidJpeg(48);
        String jpgB64 = Base64.getEncoder().encodeToString(jpgBytes);
        Map<String, Object> upJpg = svc.uploadScreenshot(
            "Alice", false, "reactor.jpg", "image/jpeg", "data:image/jpeg;base64," + jpgB64, "");
        Assert.assertEquals(Boolean.TRUE, upJpg.get("ok"));
        Map<String, Object> gotJpg = svc.getScreenshot(String.valueOf(upJpg.get("attachmentId")));
        Assert.assertEquals(Boolean.TRUE, gotJpg.get("found"));
        Assert.assertEquals(jpgB64, gotJpg.get("dataBase64"));

        // 3. Valid WEBP
        byte[] webpBytes = makeValidWebp(48);
        String webpB64 = Base64.getEncoder().encodeToString(webpBytes);
        Map<String, Object> upWebp = svc.uploadScreenshot(
            "Bob", true, "ae_grid.webp", "image/webp", webpB64, "AE Core");
        Assert.assertEquals(Boolean.TRUE, upWebp.get("ok"));
        Assert.assertEquals(Boolean.TRUE, svc.getScreenshot(String.valueOf(upWebp.get("attachmentId"))).get("found"));

        // 4. Reject unsupported MIME type
        clock.addAndGet(65_000L);
        assertUploadFails(svc, "bad.gif", "image/gif", pngB64, "Unsupported MIME must fail");

        // 5. Reject magic-bytes mismatch (claims PNG, actually JPEG)
        clock.addAndGet(15_000L);
        assertUploadFails(svc, "fake.png", "image/png", jpgB64, "Mismatched magic bytes must fail");

        // 5b. Reject truncated/forged 4-byte PNG header (must validate full 8-byte signature 89 50 4E 47 0D 0A 1A 0A)
        byte[] badPng8 = new byte[] { (byte) 0x89, 0x50, 0x4E, 0x47, 0x00, 0x00, 0x00, 0x00, 0x01, 0x02 };
        Assert.assertFalse("4-byte partial PNG header must be rejected",
            SocialService.matchesMagicBytes("image/png", badPng8));
        clock.addAndGet(15_000L);
        assertUploadFails(svc, "bad8.png", "image/png", Base64.getEncoder().encodeToString(badPng8),
            "Partial 4-byte PNG header must fail upload");

        // 6. Reject random non-image bytes claiming PNG
        clock.addAndGet(65_000L);
        String garbageB64 = Base64.getEncoder().encodeToString("NOT_AN_IMAGE_PAYLOAD".getBytes(StandardCharsets.UTF_8));
        assertUploadFails(svc, "garbage.png", "image/png", garbageB64, "Garbage bytes must fail magic check");

        // 7. Reject oversized image (> 1.5 MiB)
        clock.addAndGet(15_000L);
        byte[] tooBig = makeValidPng(SocialService.MAX_SCREENSHOT_BYTES + 1);
        String tooBigB64 = Base64.getEncoder().encodeToString(tooBig);
        assertUploadFails(svc, "huge.png", "image/png", tooBigB64, "Image > 1.5 MiB must fail");

        // 8. Accept exact 1.5 MiB image
        clock.addAndGet(65_000L);
        byte[] exactMax = makeValidPng(SocialService.MAX_SCREENSHOT_BYTES);
        String exactMaxB64 = Base64.getEncoder().encodeToString(exactMax);
        Map<String, Object> upMax = svc.uploadScreenshot("Alice", false, "max.png", "image/png", exactMaxB64, "");
        Assert.assertEquals(Boolean.TRUE, upMax.get("ok"));

        // 9. Unknown ID returns found=false, expired=false
        Map<String, Object> unknown = svc.getScreenshot("shot_doesnotexist");
        Assert.assertEquals(Boolean.FALSE, unknown.get("found"));
        Assert.assertEquals(Boolean.FALSE, unknown.get("expired"));
    }

    @Test
    public void testScreenshotUploadRateLimitAndAsyncHistoryFlush() throws Exception {
        File dir = tmp.newFolder("social-upload-rl");
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        MockContext ctx = new MockContext(dir);
        FallbackSocialChatBridge bridge = new FallbackSocialChatBridge();
        SocialService svc = new SocialService(ctx, bridge, clock::get);
        svc.start();

        // In-game chat does NOT synchronously write chat-history.json on main thread
        bridge.simulateGameChat("Steve", "Hello async flush", false);
        Assert.assertTrue(svc.isHistoryDirty());
        Assert.assertFalse("Main-thread game chat must not synchronously write history file",
            new File(dir, SocialService.HISTORY_FILE_NAME).exists());
        svc.flushDirtyHistory();
        Assert.assertFalse(svc.isHistoryDirty());
        Assert.assertTrue("Async dirty flush must persist chat-history.json",
            new File(dir, SocialService.HISTORY_FILE_NAME).isFile());

        // Enforce 5 uploads / 60s upload rate limit
        String pngB64 = Base64.getEncoder().encodeToString(makeValidPng(32));
        for (int i = 0; i < SocialService.UPLOAD_RATE_LIMIT_MAX; i++) {
            clock.addAndGet(1_000L);
            Map<String, Object> r = svc.uploadScreenshot("Uploader", false, "u" + i + ".png", "image/png", pngB64, "");
            Assert.assertEquals(Boolean.TRUE, r.get("ok"));
        }
        boolean uploadLimited = false;
        try {
            svc.uploadScreenshot("Uploader", false, "u6.png", "image/png", pngB64, "");
        } catch (IllegalArgumentException e) {
            uploadLimited = true;
        }
        Assert.assertTrue("6th upload within 60s must be rate-limited", uploadLimited);

        // After 60s window expires, upload succeeds again
        clock.addAndGet(SocialService.UPLOAD_RATE_LIMIT_WINDOW_MS + 100L);
        Map<String, Object> afterWindow = svc.uploadScreenshot("Uploader", false, "u7.png", "image/png", pngB64, "");
        Assert.assertEquals(Boolean.TRUE, afterWindow.get("ok"));

        // Chat rate limit (10 / 10s) also blocks subsequent upload in the same 10s window
        for (int i = 0; i < SocialService.RATE_LIMIT_MAX_MESSAGES; i++) {
            clock.addAndGet(100L);
            svc.sendWebMessage("Spammer", false, "chat #" + i, null);
        }
        boolean chatBlockedUpload = false;
        try {
            svc.uploadScreenshot("Spammer", false, "after_spam.png", "image/png", pngB64, "");
        } catch (IllegalArgumentException e) {
            chatBlockedUpload = true;
        }
        Assert.assertTrue("Upload must also obey chat rate limit", chatBlockedUpload);
        svc.shutdown();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testScreenshotFifoEvictionAt30MarksHistoryExpired() throws Exception {
        File dir = tmp.newFolder("social-fifo");
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        MockContext ctx = new MockContext(dir);
        FallbackSocialChatBridge bridge = new FallbackSocialChatBridge();
        SocialService svc = new SocialService(ctx, bridge, clock::get);

        String pngB64 = Base64.getEncoder().encodeToString(makeValidPng(32));
        List<String> ids = new ArrayList<String>();
        for (int i = 0; i < 32; i++) {
            clock.addAndGet(15_000L);
            Map<String, Object> r = svc.uploadScreenshot(
                "Alice", false, "shot_" + i + ".png", "image/png", pngB64, "Shot #" + i);
            ids.add(String.valueOf(r.get("attachmentId")));
        }

        Assert.assertEquals(SocialService.MAX_SCREENSHOTS, svc.getScreenshotCount());

        File shotsDir = new File(dir, SocialService.SCREENSHOTS_DIR_NAME);
        // Oldest two (#0 and #1) must be deleted from disk & reported expired
        Assert.assertFalse(new File(shotsDir, ids.get(0) + ".png").exists());
        Assert.assertFalse(new File(shotsDir, ids.get(1) + ".png").exists());
        Assert.assertTrue(new File(shotsDir, ids.get(2) + ".png").isFile());
        Assert.assertTrue(new File(shotsDir, ids.get(31) + ".png").isFile());

        Map<String, Object> get0 = svc.getScreenshot(ids.get(0));
        Assert.assertEquals(Boolean.FALSE, get0.get("found"));
        Assert.assertEquals(Boolean.TRUE, get0.get("expired"));

        Map<String, Object> get1 = svc.getScreenshot(ids.get(1));
        Assert.assertEquals(Boolean.FALSE, get1.get("found"));
        Assert.assertEquals(Boolean.TRUE, get1.get("expired"));

        Map<String, Object> get2 = svc.getScreenshot(ids.get(2));
        Assert.assertEquals(Boolean.TRUE, get2.get("found"));
        Assert.assertEquals(Boolean.FALSE, get2.get("expired"));

        // Verify matching chat history entries have attachmentExpired=true for #0 and #1, false for #2..#31
        Map<String, Object> hist = svc.getHistory(50, "Alice", false);
        List<Map<String, Object>> msgs = (List<Map<String, Object>>) hist.get("messages");
        Assert.assertEquals(32, msgs.size());
        Assert.assertEquals(Boolean.TRUE, msgs.get(0).get("attachmentExpired"));
        Assert.assertEquals(Boolean.TRUE, msgs.get(1).get("attachmentExpired"));
        Assert.assertEquals(Boolean.FALSE, msgs.get(2).get("attachmentExpired"));
        Assert.assertEquals(Boolean.FALSE, msgs.get(31).get("attachmentExpired"));

        // Reload from disk and verify expired flags and counts persist
        SocialService reloaded = new SocialService(ctx, bridge, clock::get);
        Assert.assertEquals(30, reloaded.getScreenshotCount());
        Map<String, Object> reloadedGet0 = reloaded.getScreenshot(ids.get(0));
        Assert.assertEquals(Boolean.FALSE, reloadedGet0.get("found"));
        Assert.assertEquals(Boolean.TRUE, reloadedGet0.get("expired"));

        List<Map<String, Object>> reloadedMsgs = (List<Map<String, Object>>) reloaded.getHistory(50, "Alice", false)
            .get("messages");
        Assert.assertEquals(Boolean.TRUE, reloadedMsgs.get(0).get("attachmentExpired"));
        Assert.assertEquals(Boolean.FALSE, reloadedMsgs.get(2).get("attachmentExpired"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testPlayersListOpVsNonOpCoordVisibility() throws Exception {
        File dir = tmp.newFolder("social-coords");
        MockContext ctx = new MockContext(dir);
        FallbackSocialChatBridge bridge = new FallbackSocialChatBridge();
        bridge.setMaxPlayers(16);
        bridge.addOnlinePlayer(new OnlinePlayerInfo(
            "Alice", "uuid-alice", 0, 18, false, "survival", 120, 64, -340, true));
        bridge.addOnlinePlayer(new OnlinePlayerInfo(
            "Bob", "uuid-bob", -1, 42, true, "creative", -55, 72, 88, true));

        SocialService svc = new SocialService(ctx, bridge);

        // 1. Non-OP Alice sees ONLY her own coordinates, NOT Bob's
        Map<String, Object> aliceView = svc.listPlayers("Alice", false);
        Assert.assertEquals(Integer.valueOf(2), aliceView.get("onlineCount"));
        Assert.assertEquals(Integer.valueOf(16), aliceView.get("maxPlayers"));
        List<Map<String, Object>> aliceRows = (List<Map<String, Object>>) aliceView.get("players");
        Assert.assertEquals("Alice", aliceRows.get(0).get("name"));
        Assert.assertEquals(Boolean.TRUE, aliceRows.get(0).get("hasCoords"));
        Assert.assertEquals(Integer.valueOf(120), aliceRows.get(0).get("x"));
        Assert.assertEquals(Integer.valueOf(64), aliceRows.get(0).get("y"));
        Assert.assertEquals(Integer.valueOf(-340), aliceRows.get(0).get("z"));

        Assert.assertEquals("Bob", aliceRows.get(1).get("name"));
        Assert.assertEquals(Boolean.FALSE, aliceRows.get(1).get("hasCoords"));
        Assert.assertFalse("Non-OP must NOT see other player's x", aliceRows.get(1).containsKey("x"));
        Assert.assertFalse("Non-OP must NOT see other player's y", aliceRows.get(1).containsKey("y"));
        Assert.assertFalse("Non-OP must NOT see other player's z", aliceRows.get(1).containsKey("z"));

        // 2. Non-OP third party Charlie sees NO coordinates
        Map<String, Object> charlieView = svc.listPlayers("Charlie", false);
        List<Map<String, Object>> charlieRows = (List<Map<String, Object>>) charlieView.get("players");
        for (Map<String, Object> row : charlieRows) {
            Assert.assertEquals(Boolean.FALSE, row.get("hasCoords"));
            Assert.assertFalse(row.containsKey("x"));
        }

        // 3. OP Bob sees ALL players' coordinates
        Map<String, Object> opView = svc.listPlayers("Bob", true);
        List<Map<String, Object>> opRows = (List<Map<String, Object>>) opView.get("players");
        Assert.assertEquals(Boolean.TRUE, opRows.get(0).get("hasCoords"));
        Assert.assertEquals(Integer.valueOf(120), opRows.get(0).get("x"));
        Assert.assertEquals(Boolean.TRUE, opRows.get(1).get("hasCoords"));
        Assert.assertEquals(Integer.valueOf(-55), opRows.get(1).get("x"));

        // 4. chat.history respects the same visibility rule
        Map<String, Object> histNonOp = svc.getHistory(10, "Charlie", false);
        List<Map<String, Object>> histRows = (List<Map<String, Object>>) histNonOp.get("players");
        Assert.assertEquals(Boolean.FALSE, histRows.get(0).get("hasCoords"));
        Assert.assertFalse(histRows.get(0).containsKey("x"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testBroadcastContractAndExtensionLifecycle() throws Exception {
        File dir = tmp.newFolder("social-ext");
        MockContext ctx = new MockContext(dir);
        FallbackSocialChatBridge bridge = new FallbackSocialChatBridge();
        bridge.addOnlinePlayer(new OnlinePlayerInfo(
            "Operator", "uuid-op", 0, 10, true, "survival", 0, 64, 0, true));

        SocialExtension ext = new SocialExtension(bridge);
        Assert.assertEquals("social", ext.id());
        Assert.assertEquals("2.6.0", ext.version());
        Assert.assertEquals(3, ext.minCoreApi());
        Assert.assertEquals(Collections.singleton("social.chat"), ext.providedPanels());
        Assert.assertEquals(
            new LinkedHashSet<String>(Arrays.asList("social.chat", "social.players", "social.screenshots")),
            ext.capabilities());

        ext.onEnable(ctx);

        // Verify all 5 RPC handlers registered
        Set<String> rpcs = ctx.handlers.keySet();
        Assert.assertTrue(rpcs.contains("chat.history"));
        Assert.assertTrue(rpcs.contains("chat.send"));
        Assert.assertTrue(rpcs.contains("players.list"));
        Assert.assertTrue(rpcs.contains("screenshot.upload"));
        Assert.assertTrue(rpcs.contains("screenshot.get"));

        // Verify both contracts registered with ASYNC execution mode
        ContractHandler broadcastHandler = ctx.providedContracts.get("social.broadcast.v1");
        Assert.assertNotNull("social.broadcast.v1 must be registered", broadcastHandler);
        Assert.assertEquals(ExecutionMode.ASYNC, ctx.contractModes.get("social.broadcast.v1"));

        ContractHandler refreshHandler = ctx.providedContracts.get("social.ops.refresh.v1");
        Assert.assertNotNull("social.ops.refresh.v1 must be registered", refreshHandler);
        Assert.assertEquals(ExecutionMode.ASYNC, ctx.contractModes.get("social.ops.refresh.v1"));

        // 1. Test social.broadcast.v1 with toGame=true & toWeb=true
        Map<String, Object> alertReq = new LinkedHashMap<String, Object>();
        alertReq.put("text", "LSC 储电低于 20%");
        alertReq.put("source", "system");
        alertReq.put("sender", "Alerts");
        alertReq.put("toGame", Boolean.TRUE);
        alertReq.put("toWeb", Boolean.TRUE);

        ContractResult res1 = broadcastHandler.handle(alertReq).get();
        Assert.assertTrue(res1.isOk());
        Map<String, Object> data1 = (Map<String, Object>) res1.getData();
        Assert.assertEquals(Boolean.TRUE, data1.get("delivered"));
        Assert.assertNotNull(data1.get("messageId"));
        Assert.assertEquals(1, bridge.getBroadcastedMessages().size());
        Assert.assertEquals("[Alerts] LSC 储电低于 20%", bridge.getBroadcastedMessages().get(0));
        Assert.assertEquals(1, ctx.countEvents(SocialService.TOPIC_CHAT_LIVE, SocialService.EVENT_CHAT_MESSAGE));

        // 2. Test social.broadcast.v1 with toGame=false, toWeb=true
        Map<String, Object> webOnlyReq = new LinkedHashMap<String, Object>();
        webOnlyReq.put("text", "仅网页通知");
        webOnlyReq.put("toGame", Boolean.FALSE);
        webOnlyReq.put("toWeb", Boolean.TRUE);
        ContractResult res2 = broadcastHandler.handle(webOnlyReq).get();
        Assert.assertTrue(res2.isOk());
        Assert.assertEquals(1, bridge.getBroadcastedMessages().size());
        Assert.assertEquals(2, ctx.countEvents(SocialService.TOPIC_CHAT_LIVE, SocialService.EVENT_CHAT_MESSAGE));

        // 3. Test social.broadcast.v1 empty text rejected cleanly
        ContractResult badRes = broadcastHandler.handle(Collections.singletonMap("text", "   ")).get();
        Assert.assertFalse(badRes.isOk());
        Assert.assertEquals("invalid_payload", badRes.getErrorCode());

        // 4. Test RPC chat.send & screenshot.upload & screenshot.get through handlers
        JsonObject sendPayload = new JsonObject();
        sendPayload.addProperty("text", "RPC hello");
        Map<String, Object> rpcSend = (Map<String, Object>) ctx.handlers.get("chat.send")
            .handle("s-1", "Operator", true, sendPayload);
        Assert.assertEquals(Boolean.TRUE, rpcSend.get("ok"));

        JsonObject upPayload = new JsonObject();
        upPayload.addProperty("filename", "demo.png");
        upPayload.addProperty("mimeType", "image/png");
        upPayload.addProperty("dataBase64", Base64.getEncoder().encodeToString(makeValidPng(24)));
        upPayload.addProperty("caption", "Demo shot");
        Map<String, Object> rpcUp = (Map<String, Object>) ctx.handlers.get("screenshot.upload")
            .handle("s-1", "Operator", true, upPayload);
        Assert.assertEquals(Boolean.TRUE, rpcUp.get("ok"));
        String shotId = String.valueOf(rpcUp.get("attachmentId"));

        JsonObject getPayload = new JsonObject();
        getPayload.addProperty("attachmentId", shotId);
        Map<String, Object> rpcGet = (Map<String, Object>) ctx.handlers.get("screenshot.get")
            .handle("s-1", "Operator", true, getPayload);
        Assert.assertEquals(Boolean.TRUE, rpcGet.get("found"));

        // 5. Test social.ops.refresh.v1
        ContractResult refreshRes = refreshHandler.handle(Collections.singletonMap("force", Boolean.TRUE)).get();
        Assert.assertTrue(refreshRes.isOk());
        Map<String, Object> refreshData = (Map<String, Object>) refreshRes.getData();
        Assert.assertEquals(Integer.valueOf(1), refreshData.get("onlineCount"));
        Assert.assertEquals(Integer.valueOf(4), refreshData.get("messageCount"));
        Assert.assertEquals(Integer.valueOf(1), refreshData.get("screenshotCount"));

        ext.onServerStopping();
        ext.onDisable();
        Assert.assertFalse("Bridge must be stopped on disable", bridge.isStarted());

        // 6. Verify default constructor cleanly falls back in headless JUnit environment
        File fallbackDir = tmp.newFolder("social-headless");
        MockContext headlessCtx = new MockContext(fallbackDir);
        SocialExtension defaultExt = new SocialExtension();
        defaultExt.onEnable(headlessCtx);
        Map<String, Object> pRes = (Map<String, Object>) headlessCtx.handlers.get("players.list")
            .handle("s-2", "Tester", false, new JsonObject());
        Assert.assertEquals(Integer.valueOf(0), pRes.get("onlineCount"));
        defaultExt.onDisable();
    }

    // ---- Test Helpers ----

    private static void assertUploadFails(SocialService svc, String filename, String mime, String b64, String msg) {
        boolean failed = false;
        try {
            svc.uploadScreenshot("Alice", false, filename, mime, b64, "");
        } catch (IllegalArgumentException expected) {
            failed = true;
        }
        Assert.assertTrue(msg, failed);
    }

    private static byte[] makeValidPng(int size) {
        byte[] out = new byte[Math.max(8, size)];
        out[0] = (byte) 0x89;
        out[1] = 0x50; // P
        out[2] = 0x4E; // N
        out[3] = 0x47; // G
        out[4] = 0x0D;
        out[5] = 0x0A;
        out[6] = 0x1A;
        out[7] = 0x0A;
        return out;
    }

    private static byte[] makeValidJpeg(int size) {
        byte[] out = new byte[Math.max(4, size)];
        out[0] = (byte) 0xFF;
        out[1] = (byte) 0xD8;
        out[2] = (byte) 0xFF;
        out[3] = (byte) 0xE0;
        return out;
    }

    private static byte[] makeValidWebp(int size) {
        byte[] out = new byte[Math.max(12, size)];
        out[0] = 'R';
        out[1] = 'I';
        out[2] = 'F';
        out[3] = 'F';
        out[8] = 'W';
        out[9] = 'E';
        out[10] = 'B';
        out[11] = 'P';
        return out;
    }

    private static final class PublishedEvent {
        final String subTopic;
        final String eventAction;
        final Object payload;

        PublishedEvent(String subTopic, String eventAction, Object payload) {
            this.subTopic = subTopic;
            this.eventAction = eventAction;
            this.payload = payload;
        }
    }

    private static final class MockContext implements GridDeckContext {

        final File dir;
        final Logger log = LogManager.getLogger("SocialTest");
        final Map<String, ExtensionMessageHandler> handlers = new LinkedHashMap<String, ExtensionMessageHandler>();
        final Map<String, ContractHandler> providedContracts = new LinkedHashMap<String, ContractHandler>();
        final Map<String, ExecutionMode> contractModes = new LinkedHashMap<String, ExecutionMode>();
        final List<PublishedEvent> publishedEvents = new ArrayList<PublishedEvent>();
        final Map<String, Integer> cacheCounts = new LinkedHashMap<String, Integer>();

        MockContext(File dir) {
            this.dir = dir;
        }

        int countEvents(String subTopic, String eventAction) {
            int n = 0;
            for (PublishedEvent ev : publishedEvents) {
                if (subTopic.equals(ev.subTopic) && eventAction.equals(ev.eventAction)) {
                    n++;
                }
            }
            return n;
        }

        @Override public int coreApiVersion() { return 3; }
        @Override public String extensionId() { return "social"; }
        @Override public Logger logger() { return log; }
        @Override public File dataDir() { return dir; }

        @Override
        public void registerHandler(String action, ExtensionMessageHandler handler) {
            handlers.put(action, handler);
        }

        @Override public void registerBinaryHandler(BinaryMessageHandler handler) {}

        @Override
        public void publishText(String subTopic, String eventAction, Object payload) {
            publishedEvents.add(new PublishedEvent(subTopic, eventAction, payload));
        }

        @Override public void publishBinary(String subTopic, byte op, byte[] payload, boolean compress, boolean isLastChunk) {}
        @Override public void onTopicActivity(String subTopicPrefix, TopicActivityListener listener) {}

        @Override
        public ContractRegistry contracts() {
            return new ContractRegistry() {
                @Override
                public void provide(String name, int version, ExecutionMode mode, ContractHandler handler) {
                    String key = "social." + name + ".v" + version;
                    providedContracts.put(key, handler);
                    contractModes.put(key, mode);
                }

                @Override
                public boolean isAvailable(String contractKey) {
                    return providedContracts.containsKey(contractKey);
                }

                @Override
                public CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs) {
                    ContractHandler h = providedContracts.get(contractKey);
                    if (h != null) {
                        try {
                            return h.handle(payload);
                        } catch (Exception e) {
                            return CompletableFuture.completedFuture(ContractResult.error("internal_error", e.getMessage()));
                        }
                    }
                    return CompletableFuture.completedFuture(
                        ContractResult.error("extension_unavailable", "unavailable"));
                }

                @Override
                public ContractResult callOnMainSync(String contractKey, Object payload) {
                    return ContractResult.error("unsupported", "unsupported");
                }
            };
        }

        @Override
        public TierRegistry tiers() {
            return new TierRegistry() {
                @Override public void registerParams(List<ParamDescriptor> descriptors) {}
                @Override public <T> T getEffectiveValue(String sessionId, String paramKey, Class<T> type) { return null; }
                @Override public void onSessionTierChanged(java.util.function.BiConsumer<String, Map<String, Object>> listener) {}
            };
        }

        @Override public void reportScale(String target, ScaleLevel level, TierLevel recommendedTier, Map<String, Object> metrics) {}
        @Override public void notifyCapabilitiesChanged() {}

        @Override
        public <T> CompletableFuture<T> runOnMainThread(Callable<T> task) {
            try {
                return CompletableFuture.completedFuture(task.call());
            } catch (Exception e) {
                CompletableFuture<T> cf = new CompletableFuture<T>();
                cf.completeExceptionally(e);
                return cf;
            }
        }

        @Override public void scheduleTickSliced(String jobId, TickSliceJob job) {}
        @Override public void scheduleAsync(String taskId, Runnable task, long periodMs) {}
        @Override public void cancelTask(String taskId) {}
        @Override public SessionQuery sessions() { return null; }
        @Override public AssetRegistry assets() { return null; }

        @Override
        public void recordCacheCount(String cacheKey, int entries) {
            cacheCounts.put(cacheKey, Integer.valueOf(entries));
        }
    }
}
