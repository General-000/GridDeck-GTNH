package com.general000.griddeck.ext.alerts;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.general000.griddeck.core.spi.AccessMode;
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
import com.general000.griddeck.core.util.OutboundUrlGuard;
import com.general000.griddeck.ext.alerts.model.AlertRecord;
import com.general000.griddeck.ext.alerts.service.AlertEngineService;
import com.general000.griddeck.ext.alerts.service.WebhookDispatcher;
import com.google.gson.Gson;
import com.google.gson.JsonObject;

/**
 * Pure-Java unit tests for {@code ext.alerts}:
 * <ul>
 *   <li>Default rule seeding on first run, CRUD, 64-rule cap, and disk reload</li>
 *   <li>Threshold evaluation ({@code lt}/{@code gt}/{@code gte}/{@code eq}), cooldown dedup, and {@code rules.test}</li>
 *   <li>Graceful skip with zero false alarms when cross-extension contracts are absent or report empty inventory</li>
 *   <li>500-record newest-first history cap, filtering, single/all ack, and OP-only clear</li>
 *   <li>Strict Webhook URL validation, SecretVault masking (never persisted in {@code channels.json}), and OP checks</li>
 *   <li>All 4 Webhook payload templates ({@code generic}/{@code discord}/{@code feishu}/{@code dingtalk}) + HTTP loopback</li>
 *   <li>Web push, {@code social.broadcast.v1} forwarding, {@code alerts.emit.v1}, and {@code AlertsExtension} SPI wiring</li>
 * </ul>
 */
public final class AlertsServicesUnitTest {

    private static final Gson GSON = new Gson();

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    @SuppressWarnings("unchecked")
    public void testDefaultRuleSeedingCrudMaxCapAndPersistenceReload() throws Exception {
        File dir = tmp.newFolder("alerts-rules");
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        MockContext ctx = new MockContext(dir);
        MockWebhookDispatcher wh = new MockWebhookDispatcher();

        AlertEngineService svc = new AlertEngineService(ctx, wh, clock::get);
        Map<String, Object> listed = svc.listRules();
        List<Map<String, Object>> rules = (List<Map<String, Object>>) listed.get("rules");
        List<Map<String, Object>> catalog = (List<Map<String, Object>>) listed.get("metricsCatalog");

        // 4 default rules seeded on first run
        Assert.assertEquals(4, rules.size());
        Assert.assertEquals(6, catalog.size());
        Assert.assertEquals(Integer.valueOf(0), listed.get("unackedCount"));
        Assert.assertTrue(new File(dir, AlertEngineService.RULES_FILE_NAME).isFile());

        Assert.assertEquals("rule_tps_low", rules.get(0).get("id"));
        Assert.assertEquals("server_tps", rules.get(0).get("metric"));
        Assert.assertEquals("lt", rules.get(0).get("operator"));
        Assert.assertEquals(16.0D, ((Number) rules.get(0).get("threshold")).doubleValue(), 0.001D);
        Assert.assertEquals("error", rules.get(0).get("severity"));
        Assert.assertEquals(Integer.valueOf(180), rules.get(0).get("cooldownSec"));

        Assert.assertEquals("rule_mspt_high", rules.get(1).get("id"));
        Assert.assertEquals("rule_lsc_low", rules.get(2).get("id"));
        Assert.assertEquals("rule_veh_batt", rules.get(3).get("id"));

        // Create a custom rule & update an existing rule
        Map<String, Object> created = svc.saveRule(
            null, "AE 功耗激增", "ae_power_usage", "gte",
            Double.valueOf(5000.0D), "warn", Integer.valueOf(120), Boolean.TRUE);
        Map<String, Object> createdRule = (Map<String, Object>) created.get("rule");
        String customId = String.valueOf(createdRule.get("id"));
        Assert.assertFalse(customId.isEmpty());
        Assert.assertEquals(5, ((List<?>) created.get("rules")).size());

        // Partial update existing rule (toggle enabled=false and adjust threshold)
        svc.saveRule("rule_mspt_high", null, null, null, Double.valueOf(48.5D), null, null, Boolean.FALSE);

        // Reload into a fresh service instance from disk
        AlertEngineService reloaded = new AlertEngineService(ctx, wh, clock::get);
        List<Map<String, Object>> reloadedRules = (List<Map<String, Object>>) reloaded.listRules().get("rules");
        Assert.assertEquals(5, reloadedRules.size());
        Map<String, Object> msptRule = findRule(reloadedRules, "rule_mspt_high");
        Assert.assertNotNull(msptRule);
        Assert.assertEquals(48.5D, ((Number) msptRule.get("threshold")).doubleValue(), 0.001D);
        Assert.assertEquals(Boolean.FALSE, msptRule.get("enabled"));

        // Delete custom rule & verify persistence
        Map<String, Object> delRes = reloaded.deleteRule(customId);
        Assert.assertEquals(Boolean.TRUE, delRes.get("deleted"));
        Assert.assertEquals(4, ((List<?>) delRes.get("rules")).size());
        Assert.assertEquals(Boolean.FALSE, reloaded.deleteRule("non_existent_rule").get("deleted"));

        // Deleting all rules must NOT re-seed defaults on reload when rules.json exists
        reloaded.deleteRule("rule_tps_low");
        reloaded.deleteRule("rule_mspt_high");
        reloaded.deleteRule("rule_lsc_low");
        reloaded.deleteRule("rule_veh_batt");
        AlertEngineService emptyReloaded = new AlertEngineService(ctx, wh, clock::get);
        Assert.assertEquals(0, ((List<?>) emptyReloaded.listRules().get("rules")).size());

        // Enforce 64-rule cap
        for (int i = 0; i < AlertEngineService.MAX_RULES; i++) {
            emptyReloaded.saveRule(
                null, "Rule " + i, "server_tps", "lt",
                Double.valueOf(15.0D), "warn", Integer.valueOf(60), Boolean.TRUE);
        }
        boolean threwCap = false;
        try {
            emptyReloaded.saveRule(
                null, "Overflow Rule", "server_tps", "lt",
                Double.valueOf(15.0D), "warn", Integer.valueOf(60), Boolean.TRUE);
        } catch (IllegalArgumentException e) {
            threwCap = true;
        }
        Assert.assertTrue("Exceeding 64 rules must fail", threwCap);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testThresholdEvaluationOperatorsCooldownDedupAndMissingContractSkip() throws Exception {
        File dir = tmp.newFolder("alerts-eval");
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        MockContext ctx = new MockContext(dir);
        MockWebhookDispatcher wh = new MockWebhookDispatcher();

        // Direct operator evaluation unit checks
        Assert.assertTrue(AlertEngineService.evaluateCondition(14.5D, "lt", 16.0D));
        Assert.assertFalse(AlertEngineService.evaluateCondition(16.0D, "lt", 16.0D));
        Assert.assertTrue(AlertEngineService.evaluateCondition(50.0D, "gt", 45.0D));
        Assert.assertFalse(AlertEngineService.evaluateCondition(45.0D, "gt", 45.0D));
        Assert.assertTrue(AlertEngineService.evaluateCondition(45.0D, "gte", 45.0D));
        Assert.assertTrue(AlertEngineService.evaluateCondition(46.0D, "gte", 45.0D));
        Assert.assertFalse(AlertEngineService.evaluateCondition(44.9D, "gte", 45.0D));
        Assert.assertTrue(AlertEngineService.evaluateCondition(3.0D, "eq", 3.0D));
        Assert.assertFalse(AlertEngineService.evaluateCondition(3.1D, "eq", 3.0D));

        // Healthy TPS/MSPT, all external contracts unavailable -> zero false alarms!
        ctx.tps = 20.0D;
        ctx.mspt = 12.0D;
        ctx.gtAvailable = false;
        ctx.aeAvailable = false;
        ctx.vehicleAvailable = false;

        AlertEngineService svc = new AlertEngineService(ctx, wh, clock::get);
        Map<String, Object> eval0 = svc.evaluateAllRules();
        Assert.assertEquals(Integer.valueOf(2), eval0.get("evaluatedRules")); // only server_tps + server_mspt
        Assert.assertEquals(Integer.valueOf(0), eval0.get("triggeredNow"));
        Assert.assertEquals(Integer.valueOf(0), eval0.get("unackedCount"));

        // Even when GT is available with 0 loaded LSCs and Vehicle has 0 loaded drones -> still zero false alarms!
        ctx.gtAvailable = true;
        ctx.lscCount = 0;
        ctx.lscFillPct = 0.0D;
        ctx.vehicleAvailable = true;
        ctx.drones.clear();
        Map<String, Object> offlineDrone = new LinkedHashMap<String, Object>();
        offlineDrone.put("droneId", "d_off");
        offlineDrone.put("loaded", Boolean.FALSE);
        offlineDrone.put("energyPct", Integer.valueOf(5));
        ctx.drones.add(offlineDrone);

        Map<String, Object> evalEmpty = svc.evaluateAllRules();
        Assert.assertEquals(Integer.valueOf(0), evalEmpty.get("triggeredNow"));

        // Add gte and eq rules for AE power and GT machine issues
        svc.saveRule("rule_ae_high", "AE 功耗偏高", "ae_power_usage", "gte",
            Double.valueOf(1000.0D), "warn", Integer.valueOf(100), Boolean.TRUE);
        svc.saveRule("rule_gt_issue", "GT 机器维护告警", "gt_machine_issues", "eq",
            Double.valueOf(2.0D), "error", Integer.valueOf(100), Boolean.TRUE);

        // Now trigger ALL 6 metrics simultaneously (including gt.machines.summary.v1)!
        ctx.tps = 13.5D; // < 16.0 (lt)
        ctx.mspt = 52.0D; // > 45.0 (gt)
        ctx.lscCount = 1;
        ctx.lscFillPct = 12.0D; // < 20.0 (lt)
        ctx.gtMachinesSummaryAvailable = true;
        ctx.gtMachineIssues = Integer.valueOf(2); // == 2.0 (eq) via gt.machines.summary.v1
        ctx.aeAvailable = true;
        ctx.aePowerUsage = 1000.0D; // >= 1000.0 (gte)
        Map<String, Object> onlineDrone1 = new LinkedHashMap<String, Object>();
        onlineDrone1.put("droneId", "d_1");
        onlineDrone1.put("loaded", Boolean.TRUE);
        onlineDrone1.put("energyPct", Integer.valueOf(80));
        Map<String, Object> onlineDrone2 = new LinkedHashMap<String, Object>();
        onlineDrone2.put("droneId", "d_2");
        onlineDrone2.put("loaded", Boolean.TRUE);
        onlineDrone2.put("energyPct", Integer.valueOf(15)); // min = 15 < 20 (lt)
        ctx.drones.add(onlineDrone1);
        ctx.drones.add(onlineDrone2);

        Map<String, Object> eval1 = svc.evaluateAllRules();
        Assert.assertEquals(Integer.valueOf(6), eval1.get("evaluatedRules"));
        Assert.assertEquals(Integer.valueOf(6), eval1.get("triggeredNow"));
        Assert.assertEquals(Integer.valueOf(6), eval1.get("unackedCount"));

        // Re-evaluate 60s later -> all 6 rules are still within cooldown (100s / 180s / 300s) -> 0 triggered!
        clock.addAndGet(60_000L);
        Map<String, Object> evalCooldown = svc.evaluateAllRules();
        Assert.assertEquals(Integer.valueOf(6), evalCooldown.get("evaluatedRules"));
        Assert.assertEquals(Integer.valueOf(0), evalCooldown.get("triggeredNow"));
        Assert.assertEquals(Integer.valueOf(6), evalCooldown.get("unackedCount"));

        // rules.test MUST bypass cooldown immediately!
        Map<String, Object> testRes = svc.testRule("rule_tps_low", null, null, null, "Alice");
        Assert.assertNotNull(testRes.get("alert"));
        Assert.assertEquals(Integer.valueOf(7), testRes.get("unackedCount"));

        // Advance +130s (total 190s since eval1): cooldowns 100s & 180s expired (4 rules), 300s still cooling (2 rules)
        clock.addAndGet(130_000L);
        Map<String, Object> evalAfterPartial = svc.evaluateAllRules();
        Assert.assertEquals(Integer.valueOf(4), evalAfterPartial.get("triggeredNow"));
        Assert.assertEquals(Integer.valueOf(11), evalAfterPartial.get("unackedCount"));

        // Advance +120s (total 310s): the 300s rules (LSC + vehicle) fire again (100s rules also expired -> +4)
        clock.addAndGet(120_000L);
        Map<String, Object> evalAfterFull = svc.evaluateAllRules();
        Assert.assertTrue(((Number) evalAfterFull.get("triggeredNow")).intValue() >= 2);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testHistory500CapFiltersAckSingleAllAndOpOnlyClear() throws Exception {
        File dir = tmp.newFolder("alerts-history");
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        MockContext ctx = new MockContext(dir);
        MockWebhookDispatcher wh = new MockWebhookDispatcher();
        AlertEngineService svc = new AlertEngineService(ctx, wh, clock::get);

        // Emit 540 alerts -> history MUST remain capped at 500 newest-first
        String newestId = null;
        for (int i = 1; i <= 540; i++) {
            clock.addAndGet(1000L);
            String sev = (i % 3 == 0) ? "error" : ((i % 2 == 0) ? "warn" : "info");
            Map<String, Object> r = svc.emitAlert(
                sev, "Alert #" + i, "Body " + i, "unit", "server_tps",
                Double.valueOf((double) i), Double.valueOf(16.0D), null, null);
            newestId = String.valueOf(r.get("alertId"));
        }

        Map<String, Object> allHist = svc.listHistory(null, false, null, 500);
        List<Map<String, Object>> items = (List<Map<String, Object>>) allHist.get("items");
        Assert.assertEquals(AlertEngineService.MAX_HISTORY, items.size());
        Assert.assertEquals(Integer.valueOf(500), allHist.get("total"));
        Assert.assertEquals(Integer.valueOf(500), allHist.get("unackedCount"));

        // Newest-first ordering: index 0 is Alert #540, index 499 is Alert #41 (oldest 40 evicted)
        Assert.assertEquals(newestId, items.get(0).get("id"));
        Assert.assertEquals("Alert #540", items.get(0).get("title"));
        Assert.assertEquals("Alert #41", items.get(499).get("title"));

        // Filter by severity + query + limit
        Map<String, Object> filtered = svc.listHistory("error", true, "Alert #540", 10);
        Assert.assertEquals(Integer.valueOf(1), filtered.get("total"));
        Assert.assertEquals(1, ((List<?>) filtered.get("items")).size());

        // Single ack
        Map<String, Object> ackOne = svc.ackHistory(newestId, false, "Bob");
        Assert.assertEquals(Integer.valueOf(1), ackOne.get("updated"));
        Assert.assertEquals(Integer.valueOf(499), ackOne.get("unackedCount"));

        // Verify ack metadata & onlyUnacked filter
        Map<String, Object> afterAckList = svc.listHistory(null, true, "Alert #540", 10);
        Assert.assertEquals(Integer.valueOf(0), afterAckList.get("total"));

        // Ack all
        Map<String, Object> ackAll = svc.ackHistory(null, true, "Admin");
        Assert.assertEquals(Integer.valueOf(499), ackAll.get("updated"));
        Assert.assertEquals(Integer.valueOf(0), ackAll.get("unackedCount"));

        // Reload from disk preserves 500 records & ack state
        AlertEngineService reloaded = new AlertEngineService(ctx, wh, clock::get);
        Map<String, Object> reloadedHist = reloaded.listHistory(null, false, null, 5);
        Assert.assertEquals(Integer.valueOf(500), reloadedHist.get("total"));
        Assert.assertEquals(Integer.valueOf(0), reloadedHist.get("unackedCount"));

        // Non-OP cannot clear history -> SecurityException
        boolean denied = false;
        try {
            reloaded.clearHistory(false);
        } catch (SecurityException se) {
            denied = true;
        }
        Assert.assertTrue("Non-OP clearHistory must throw SecurityException", denied);

        // OP can clear history
        Map<String, Object> cleared = reloaded.clearHistory(true);
        Assert.assertEquals(Boolean.TRUE, cleared.get("cleared"));
        Assert.assertEquals(Integer.valueOf(0), cleared.get("unackedCount"));
        Assert.assertEquals(Integer.valueOf(0), reloaded.listHistory(null, false, null, 10).get("total"));
    }

    @Test
    public void testWebhookUrlValidationSecretMaskingAndOpPermissions() throws Exception {
        OutboundUrlGuard.DnsResolver dns = deterministicDns();

        // Public HTTPS URLs pass
        Assert.assertNotNull(WebhookDispatcher.validateWebhookUrl(
            "https://discord.com/api/webhooks/123/secretToken", Collections.<String>emptyList(), 8090, dns));
        Assert.assertNotNull(WebhookDispatcher.validateWebhookUrl(
            "https://open.feishu.cn/open-apis/bot/v2/hook/abc", Collections.<String>emptyList(), 8090, dns));

        // SSRF Guard MUST block loopback, private RFC1918, cloud metadata, DNS rebinding, plaintext HTTP by default
        assertUrlBlocked("http://127.0.0.1:8080/webhook", Collections.<String>emptyList(), 8090, dns);
        assertUrlBlocked("http://localhost:3000/hook", Collections.<String>emptyList(), 8090, dns);
        assertUrlBlocked("http://[::1]:9000/hook", Collections.<String>emptyList(), 8090, dns);
        assertUrlBlocked("https://169.254.169.254/latest/meta-data/", Collections.<String>emptyList(), 8090, dns);
        assertUrlBlocked("https://10.0.0.5/hook", Collections.<String>emptyList(), 8090, dns);
        assertUrlBlocked("https://rebind.evil.test/hook", Collections.<String>emptyList(), 8090, dns);
        assertUrlBlocked("http://example.com/webhook", Collections.<String>emptyList(), 8090, dns);
        assertUrlBlocked("http://192.168.1.50:8080/hook", Collections.<String>emptyList(), 8090, dns);
        assertUrlBlocked("http://127.0.0.1@evil.com/hook", Collections.<String>emptyList(), 8090, dns);
        assertUrlBlocked("ftp://127.0.0.1/hook", Collections.<String>emptyList(), 8090, dns);
        assertUrlBlocked("file:///etc/passwd", Collections.<String>emptyList(), 8090, dns);
        assertUrlBlocked("https://", Collections.<String>emptyList(), 8090, dns);
        assertUrlBlocked("", Collections.<String>emptyList(), 8090, dns);
        assertUrlBlocked(null, Collections.<String>emptyList(), 8090, dns);

        // Allowlisted loopback port passes, while GridDeck's own self-port remains blocked unless exact-port allowlisted
        Assert.assertNotNull(WebhookDispatcher.validateWebhookUrl(
            "http://127.0.0.1:8080/webhook", Collections.singletonList("127.0.0.1:8080"), 8090, dns));
        assertUrlBlocked("http://127.0.0.1:8090/webhook", Collections.singletonList("127.0.0.1"), 8090, dns);

        File dir = tmp.newFolder("alerts-channels");
        MockContext ctx = new MockContext(dir);
        MockWebhookDispatcher wh = new MockWebhookDispatcher();
        AlertEngineService svc = new AlertEngineService(ctx, wh, System::currentTimeMillis, dns);

        String rawUrl = "https://discord.com/api/webhooks/999/SuperSecret9876";

        // Non-OP trying to set webhookUrl -> SecurityException
        boolean nonOpSetDenied = false;
        try {
            svc.saveChannelConfig(Boolean.TRUE, Boolean.TRUE, Boolean.TRUE, Boolean.TRUE,
                "discord", "warn", rawUrl, Boolean.FALSE, false);
        } catch (SecurityException se) {
            nonOpSetDenied = true;
        }
        Assert.assertTrue("Non-OP setting webhookUrl must throw SecurityException", nonOpSetDenied);
        Assert.assertFalse(ctx.hasSecret(AlertEngineService.SECRET_WEBHOOK_URL));

        // Non-OP trying to clearWebhookUrl -> SecurityException
        boolean nonOpClearDenied = false;
        try {
            svc.saveChannelConfig(null, null, null, null, null, null, null, Boolean.TRUE, false);
        } catch (SecurityException se) {
            nonOpClearDenied = true;
        }
        Assert.assertTrue("Non-OP clearing webhookUrl must throw SecurityException", nonOpClearDenied);

        // Non-OP trying to toggle even non-URL channel fields MUST ALSO be denied!
        boolean nonOpToggleDenied = false;
        try {
            svc.saveChannelConfig(Boolean.FALSE, null, null, null, null, null, "", Boolean.FALSE, false);
        } catch (SecurityException se) {
            nonOpToggleDenied = true;
        }
        Assert.assertTrue("Non-OP toggling any channel config field must throw SecurityException", nonOpToggleDenied);

        // OP attempting insecure plaintext external URL -> blocked
        boolean badUrlRejected = false;
        try {
            svc.saveChannelConfig(Boolean.TRUE, Boolean.TRUE, Boolean.TRUE, Boolean.TRUE,
                "generic", "warn", "http://evil.example.com/hook", Boolean.FALSE, true);
        } catch (RuntimeException re) {
            badUrlRejected = true;
        }
        Assert.assertTrue("External plaintext http:// must be rejected", badUrlRejected);

        // OP saving valid HTTPS URL succeeds, stores ONLY in SecretVault, returns ONLY masked preview
        Map<String, Object> savedCfg = svc.saveChannelConfig(
            Boolean.TRUE, Boolean.TRUE, Boolean.TRUE, Boolean.TRUE,
            "discord", "warn", rawUrl, Boolean.FALSE, true);
        Assert.assertEquals(Boolean.TRUE, savedCfg.get("webhookConfigured"));
        Assert.assertEquals("••••9876", savedCfg.get("webhookMasked"));
        Assert.assertFalse(savedCfg.containsKey("webhookUrl"));
        Assert.assertFalse(GSON.toJson(savedCfg).contains("SuperSecret"));
        Assert.assertEquals(rawUrl, ctx.getSecret(AlertEngineService.SECRET_WEBHOOK_URL));

        // Verify channels.json on disk NEVER contains raw webhook URL
        File channelsFile = new File(dir, AlertEngineService.CHANNELS_FILE_NAME);
        Assert.assertTrue(channelsFile.isFile());
        String channelsJson = readUtf8File(channelsFile);
        Assert.assertFalse("channels.json must never contain webhook URL", channelsJson.contains("SuperSecret"));
        Assert.assertFalse("channels.json must never contain https://", channelsJson.contains("https://"));

        // OP can toggle non-sensitive fields without affecting stored secret
        Map<String, Object> toggled = svc.saveChannelConfig(
            Boolean.FALSE, null, null, null, null, null, "", Boolean.FALSE, true);
        Assert.assertEquals(Boolean.FALSE, toggled.get("webPushEnabled"));
        Assert.assertEquals(Boolean.TRUE, toggled.get("webhookConfigured"));
        Assert.assertEquals("••••9876", toggled.get("webhookMasked"));

        // OP clearing webhook URL deletes secret
        Map<String, Object> cleared = svc.saveChannelConfig(
            null, null, null, Boolean.FALSE, null, null, null, Boolean.TRUE, true);
        Assert.assertEquals(Boolean.FALSE, cleared.get("webhookConfigured"));
        Assert.assertEquals("", cleared.get("webhookMasked"));
        Assert.assertFalse(ctx.hasSecret(AlertEngineService.SECRET_WEBHOOK_URL));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testWebhookTemplatesSeverityGatingSocialForwardingAndLoopbackHttp() throws Exception {
        // 1. Verify all 4 payload templates
        AlertRecord sample = new AlertRecord();
        sample.id = "alt_demo";
        sample.ts = 1_700_000_123_000L;
        sample.severity = "error";
        sample.title = "TPS 过低";
        sample.message = "当前 14.2 TPS < 16 TPS";
        sample.metric = "server_tps";
        sample.value = 14.2D;
        sample.threshold = 16.0D;

        Map<String, Object> generic = WebhookDispatcher.buildPayloadMap("generic", sample);
        Assert.assertEquals("griddeck", generic.get("source"));
        Assert.assertEquals("error", generic.get("severity"));
        Assert.assertEquals("TPS 过低", generic.get("title"));
        Assert.assertEquals("当前 14.2 TPS < 16 TPS", generic.get("message"));
        Assert.assertEquals("server_tps", generic.get("metric"));
        Assert.assertEquals(14.2D, ((Number) generic.get("value")).doubleValue(), 0.001D);
        Assert.assertEquals(16.0D, ((Number) generic.get("threshold")).doubleValue(), 0.001D);
        Assert.assertEquals(Long.valueOf(1_700_000_123_000L), generic.get("ts"));

        Map<String, Object> discord = WebhookDispatcher.buildPayloadMap("discord", sample);
        Assert.assertTrue(String.valueOf(discord.get("content")).contains("TPS 过低"));

        Map<String, Object> feishu = WebhookDispatcher.buildPayloadMap("feishu", sample);
        Assert.assertEquals("text", feishu.get("msg_type"));
        Map<String, Object> feishuContent = (Map<String, Object>) feishu.get("content");
        Assert.assertTrue(String.valueOf(feishuContent.get("text")).contains("TPS 过低"));

        Map<String, Object> dingtalk = WebhookDispatcher.buildPayloadMap("dingtalk", sample);
        Assert.assertEquals("text", dingtalk.get("msgtype"));
        Map<String, Object> dingText = (Map<String, Object>) dingtalk.get("text");
        Assert.assertTrue(String.valueOf(dingText.get("content")).contains("TPS 过低"));

        // 2. Verify multi-channel delivery (Web push + social.broadcast.v1 + minWebhookSeverity gating + 5s test rate limit)
        File dir = tmp.newFolder("alerts-delivery");
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        MockContext ctx = new MockContext(dir);
        ctx.socialAvailable = true;
        MockWebhookDispatcher wh = new MockWebhookDispatcher();
        AlertEngineService svc = new AlertEngineService(ctx, wh, clock::get, deterministicDns());

        svc.saveChannelConfig(Boolean.TRUE, Boolean.TRUE, Boolean.TRUE, Boolean.TRUE,
            "feishu", "warn", "https://open.feishu.cn/open-apis/bot/v2/hook/test1234", Boolean.FALSE, true);

        // Info alert -> web + social fire, webhook skipped due to minWebhookSeverity=warn
        Map<String, Object> infoTest = svc.testRule(null, "info", "信息通知", "低级别消息", "Alice");
        Assert.assertEquals(1, ctx.publishedEvents.size());
        Assert.assertEquals(1, ctx.socialBroadcasts.size());
        Assert.assertEquals(0, wh.calls.size());
        Map<String, Object> infoWhRes = (Map<String, Object>) infoTest.get("webhookResult");
        Assert.assertEquals(Boolean.FALSE, infoWhRes.get("ok"));

        // Immediate second test within 5s cooldown must be rejected
        boolean rateLimited = false;
        try {
            svc.testRule(null, "error", "过于频繁", "应被限流", "Alice");
        } catch (IllegalArgumentException e) {
            rateLimited = true;
        }
        Assert.assertTrue("Second rules.test within 5s must be rate-limited", rateLimited);

        // Verify social.broadcast.v1 payload fields
        Map<?, ?> bc = ctx.socialBroadcasts.get(0);
        Assert.assertEquals("[告警/info] 信息通知 - 低级别消息", bc.get("text"));
        Assert.assertEquals("system", bc.get("source"));
        Assert.assertEquals("Alerts", bc.get("sender"));
        Assert.assertEquals(Boolean.TRUE, bc.get("toGame"));
        Assert.assertEquals(Boolean.TRUE, bc.get("toWeb"));

        // Advance past 5s test cooldown -> Error alert fires web + social + webhook!
        clock.addAndGet(AlertEngineService.TEST_COOLDOWN_MS + 100L);
        Map<String, Object> errTest = svc.testRule(null, "error", "严重故障", "LSC 电量归零", "Alice");
        Assert.assertEquals(2, ctx.publishedEvents.size());
        Assert.assertEquals(2, ctx.socialBroadcasts.size());
        Assert.assertEquals(1, wh.calls.size());
        Assert.assertEquals("feishu", wh.lastTemplate);
        Assert.assertEquals("https://open.feishu.cn/open-apis/bot/v2/hook/test1234", wh.lastUrl);
        Map<String, Object> errWhRes = (Map<String, Object>) errTest.get("webhookResult");
        Assert.assertEquals(Boolean.TRUE, errWhRes.get("ok"));
        Assert.assertEquals(Integer.valueOf(200), errWhRes.get("statusCode"));

        // 3. Verify real HttpWebhookDispatcher against an ephemeral 127.0.0.1 loopback server
        final AtomicReference<String> receivedBody = new AtomicReference<String>("");
        final ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        final int port = server.getLocalPort();
        Thread acceptThread = new Thread(() -> {
            try (Socket sock = server.accept()) {
                sock.setSoTimeout(3000);
                InputStream in = sock.getInputStream();
                java.io.ByteArrayOutputStream raw = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[1024];
                int headerEnd = -1;
                int contentLen = -1;
                while (true) {
                    int n = in.read(buf);
                    if (n < 0) break;
                    raw.write(buf, 0, n);
                    byte[] arr = raw.toByteArray();
                    if (headerEnd < 0) {
                        String s = new String(arr, StandardCharsets.ISO_8859_1);
                        int idx = s.indexOf("\r\n\r\n");
                        if (idx >= 0) {
                            headerEnd = idx + 4;
                            for (String line : s.substring(0, idx).split("\r\n")) {
                                if (line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
                                    contentLen = Integer.parseInt(line.substring("content-length:".length()).trim());
                                }
                            }
                        }
                    }
                    if (headerEnd >= 0 && (contentLen <= 0 || arr.length >= headerEnd + contentLen)) {
                        break;
                    }
                }
                receivedBody.set(new String(raw.toByteArray(), StandardCharsets.UTF_8));
                OutputStream out = sock.getOutputStream();
                out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK"
                    .getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (Exception ignored) {
                // ignore test server teardown
            } finally {
                try {
                    server.close();
                } catch (Exception ignored) {
                    // ignore
                }
            }
        }, "webhook-loopback-test");
        acceptThread.setDaemon(true);
        acceptThread.start();

        WebhookDispatcher realHttp = WebhookDispatcher.defaultHttp();
        Map<String, Object> httpRes = realHttp.dispatch(
            "http://127.0.0.1:" + port + "/hook", "generic", sample,
            Collections.singletonList("127.0.0.1:" + port), 8090);
        acceptThread.join(3000L);
        Assert.assertEquals(Boolean.TRUE, httpRes.get("ok"));
        Assert.assertEquals(Integer.valueOf(200), httpRes.get("statusCode"));
        Assert.assertTrue(receivedBody.get().contains("\"source\":\"griddeck\""));

        // Loopback without allowlist MUST be rejected by SSRF guard without throwing
        Map<String, Object> ssrfBlocked = realHttp.dispatch(
            "http://127.0.0.1:" + port + "/hook", "generic", sample,
            Collections.<String>emptyList(), 8090);
        Assert.assertEquals(Boolean.FALSE, ssrfBlocked.get("ok"));
        Assert.assertEquals(Integer.valueOf(0), ssrfBlocked.get("statusCode"));

        // Reject invalid URL without throwing uncaught exceptions
        Map<String, Object> badRes = realHttp.dispatch("http://example.com/hook", "generic", sample);
        Assert.assertEquals(Boolean.FALSE, badRes.get("ok"));
        Assert.assertEquals(Integer.valueOf(0), badRes.get("statusCode"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testExtensionSpiContractsAndRpcWiring() throws Exception {
        File dir = tmp.newFolder("alerts-ext");
        MockContext ctx = new MockContext(dir);
        ctx.tps = 12.0D;

        AlertsExtension ext = new AlertsExtension(deterministicDns());
        Assert.assertEquals("alerts", ext.id());
        Assert.assertEquals("2.6.0", ext.version());
        Assert.assertEquals(3, ext.minCoreApi());
        Assert.assertEquals(
            Arrays.asList("alerts.rules", "alerts.history", "alerts.channels"),
            new ArrayList<String>(ext.capabilities()));

        ext.onEnable(ctx);

        // Verify all 9 RPC handlers registered with explicit AccessMode
        Set<String> rpcs = ctx.handlers.keySet();
        Assert.assertTrue(rpcs.contains("rules.list"));
        Assert.assertTrue(rpcs.contains("rules.save"));
        Assert.assertTrue(rpcs.contains("rules.delete"));
        Assert.assertTrue(rpcs.contains("rules.test"));
        Assert.assertTrue(rpcs.contains("history.list"));
        Assert.assertTrue(rpcs.contains("history.ack"));
        Assert.assertTrue(rpcs.contains("history.clear"));
        Assert.assertTrue(rpcs.contains("channels.get"));
        Assert.assertTrue(rpcs.contains("channels.save"));

        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("rules.list"));
        Assert.assertEquals(AccessMode.ADMIN_OP, ctx.handlerModes.get("rules.save"));
        Assert.assertEquals(AccessMode.ADMIN_OP, ctx.handlerModes.get("rules.delete"));
        Assert.assertEquals(AccessMode.ADMIN_OP, ctx.handlerModes.get("rules.test"));
        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("history.list"));
        Assert.assertEquals(AccessMode.ADMIN_OP, ctx.handlerModes.get("history.ack"));
        Assert.assertEquals(AccessMode.ADMIN_OP, ctx.handlerModes.get("history.clear"));
        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("channels.get"));
        Assert.assertEquals(AccessMode.ADMIN_OP, ctx.handlerModes.get("channels.save"));

        // Verify non-OP is denied on ALL admin RPC handlers
        for (String opAction : Arrays.asList("rules.save", "rules.delete", "rules.test", "history.ack", "history.clear", "channels.save")) {
            boolean denied = false;
            try {
                ctx.handlers.get(opAction).handle("s1", "Player1", false, new JsonObject());
            } catch (SecurityException se) {
                denied = true;
            }
            Assert.assertTrue("Non-OP must be denied on " + opAction, denied);
        }

        // Verify periodic async task (15000ms)
        Assert.assertEquals(Long.valueOf(15_000L), ctx.scheduledPeriods.get(AlertsExtension.EVAL_TASK_ID));

        // Verify alerts.emit.v1 contract
        ContractHandler emitHandler = ctx.providedContracts.get("alerts.emit.v1");
        Assert.assertNotNull(emitHandler);
        Map<String, Object> emitReq = new LinkedHashMap<String, Object>();
        emitReq.put("severity", "error");
        emitReq.put("title", "AI 异常检测");
        emitReq.put("message", "电解线能量不足");
        emitReq.put("source", "ai");
        emitReq.put("metric", "gt_lsc_pct");
        emitReq.put("value", Double.valueOf(5.0D));

        ContractResult emitRes = emitHandler.handle(emitReq).get();
        Assert.assertTrue(emitRes.isOk());
        Map<String, Object> emitData = (Map<String, Object>) emitRes.getData();
        Assert.assertEquals(Boolean.TRUE, emitData.get("ok"));
        Assert.assertNotNull(emitData.get("alertId"));

        // Verify alerts.ops.refresh.v1 contract triggers immediate evaluation (TPS=12 < 16)
        ContractHandler refreshHandler = ctx.providedContracts.get("alerts.ops.refresh.v1");
        Assert.assertNotNull(refreshHandler);
        ContractResult refreshRes = refreshHandler.handle(Collections.singletonMap("force", Boolean.TRUE)).get();
        Assert.assertTrue(refreshRes.isOk());
        Map<String, Object> refreshData = (Map<String, Object>) refreshRes.getData();
        Assert.assertEquals(Integer.valueOf(1), refreshData.get("triggeredNow"));
        Assert.assertEquals(Integer.valueOf(2), refreshData.get("unackedCount"));

        // Verify RPC handler invocation: history.clear denies non-OP
        boolean rpcDenied = false;
        try {
            ctx.handlers.get("history.clear").handle("s1", "Player1", false, new JsonObject());
        } catch (SecurityException se) {
            rpcDenied = true;
        }
        Assert.assertTrue(rpcDenied);

        // Verify RPC handler invocation: channels.save with OP sets secret & returns masked config
        JsonObject chReq = new JsonObject();
        chReq.addProperty("webhookEnabled", true);
        chReq.addProperty("webhookTemplate", "dingtalk");
        chReq.addProperty("webhookUrl", "https://oapi.dingtalk.com/robot/send?access_token=abcd5678");
        Map<String, Object> chOut = (Map<String, Object>) ctx.handlers.get("channels.save")
            .handle("s1", "OpUser", true, chReq);
        Assert.assertEquals(Boolean.TRUE, chOut.get("webhookConfigured"));
        Assert.assertEquals("••••5678", chOut.get("webhookMasked"));

        // Clean shutdown
        ext.onServerStopping();
        ext.onDisable();
        Assert.assertTrue(ctx.cancelledTasks.contains(AlertsExtension.EVAL_TASK_ID));
    }

    private static void assertUrlBlocked(String url, List<String> allow, int port,
        OutboundUrlGuard.DnsResolver dns) {
        boolean blocked = false;
        try {
            WebhookDispatcher.validateWebhookUrl(url, allow, port, dns);
        } catch (RuntimeException expected) {
            blocked = true;
        }
        Assert.assertTrue("URL must be blocked: " + url, blocked);
    }

    private static OutboundUrlGuard.DnsResolver deterministicDns() {
        return new OutboundUrlGuard.DnsResolver() {
            @Override
            public InetAddress[] resolveAll(String host) throws java.net.UnknownHostException {
                String h = host == null ? "" : host.trim().toLowerCase(java.util.Locale.ROOT);
                if ("127.0.0.1".equals(h) || "localhost".equals(h)) {
                    return new InetAddress[] { InetAddress.getByAddress(h, new byte[] { 127, 0, 0, 1 }) };
                }
                if ("::1".equals(h)) {
                    byte[] ipv6 = new byte[16];
                    ipv6[15] = 1;
                    return new InetAddress[] { InetAddress.getByAddress(h, ipv6) };
                }
                if ("169.254.169.254".equals(h) || "rebind.evil.test".equals(h)) {
                    return new InetAddress[] { InetAddress.getByAddress(h, new byte[] { (byte) 169, (byte) 254, (byte) 169, (byte) 254 }) };
                }
                if ("10.0.0.5".equals(h)) {
                    return new InetAddress[] { InetAddress.getByAddress(h, new byte[] { 10, 0, 0, 5 }) };
                }
                if ("192.168.1.50".equals(h)) {
                    return new InetAddress[] { InetAddress.getByAddress(h, new byte[] { (byte) 192, (byte) 168, 1, 50 }) };
                }
                return new InetAddress[] { InetAddress.getByAddress(h, new byte[] { 93, (byte) 184, (byte) 216, 34 }) };
            }
        };
    }

    private static Map<String, Object> findRule(List<Map<String, Object>> rules, String id) {
        for (int i = 0; i < rules.size(); i++) {
            if (id.equals(rules.get(i).get("id"))) {
                return rules.get(i);
            }
        }
        return null;
    }

    private static String readUtf8File(File file) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] buf = new byte[1024];
            int n;
            while ((n = fis.read(buf)) >= 0) {
                baos.write(buf, 0, n);
            }
        }
        return new String(baos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static final class MockWebhookDispatcher implements WebhookDispatcher {

        final List<AlertRecord> calls = new ArrayList<AlertRecord>();
        String lastUrl = "";
        String lastTemplate = "";

        @Override
        public Map<String, Object> dispatch(String url, String template, AlertRecord record) {
            calls.add(record);
            lastUrl = url;
            lastTemplate = template;
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("ok", Boolean.TRUE);
            m.put("statusCode", Integer.valueOf(200));
            m.put("message", "HTTP 200 OK");
            return m;
        }
    }

    private static final class MockContext implements GridDeckContext {

        final File dir;
        final Logger log = LogManager.getLogger("AlertsTest");
        final Map<String, ExtensionMessageHandler> handlers = new LinkedHashMap<String, ExtensionMessageHandler>();
        final Map<String, AccessMode> handlerModes = new LinkedHashMap<String, AccessMode>();
        final Map<String, ContractHandler> providedContracts = new LinkedHashMap<String, ContractHandler>();
        final Map<String, Long> scheduledPeriods = new LinkedHashMap<String, Long>();
        final List<String> cancelledTasks = new ArrayList<String>();
        final List<Map<String, Object>> publishedEvents = new ArrayList<Map<String, Object>>();
        final List<Map<?, ?>> socialBroadcasts = new ArrayList<Map<?, ?>>();
        final Map<String, String> secrets = new LinkedHashMap<String, String>();
        final AtomicInteger contractCalls = new AtomicInteger(0);

        double tps = 20.0D;
        double mspt = 10.0D;
        boolean gtAvailable = false;
        boolean gtMachinesSummaryAvailable = false;
        int lscCount = 1;
        double lscFillPct = 80.0D;
        Integer gtMachineIssues = null;
        boolean aeAvailable = false;
        double aePowerUsage = 0.0D;
        boolean vehicleAvailable = false;
        final List<Map<String, Object>> drones = new ArrayList<Map<String, Object>>();
        boolean socialAvailable = false;

        MockContext(File dir) {
            this.dir = dir;
        }

        @Override public int coreApiVersion() { return 3; }
        @Override public String extensionId() { return "alerts"; }
        @Override public Logger logger() { return log; }
        @Override public File dataDir() { return dir; }
        @Override public double currentTps() { return tps; }
        @Override public double currentMspt() { return mspt; }

        @Override
        public void putSecret(String subKey, String plaintext) {
            if (plaintext == null || plaintext.trim().isEmpty()) {
                secrets.remove(subKey);
            } else {
                secrets.put(subKey, plaintext.trim());
            }
        }

        @Override
        public String getSecret(String subKey) {
            return secrets.get(subKey);
        }

        @Override
        public String getSecretMasked(String subKey) {
            String v = secrets.get(subKey);
            if (v == null || v.isEmpty()) {
                return "";
            }
            if (v.length() <= 4) {
                return "••••";
            }
            return "••••" + v.substring(v.length() - 4);
        }

        @Override
        public boolean hasSecret(String subKey) {
            return secrets.containsKey(subKey);
        }

        @Override
        public void deleteSecret(String subKey) {
            secrets.remove(subKey);
        }

        @Override
        public void registerHandler(String action, ExtensionMessageHandler handler) {
            handlers.put(action, handler);
        }

        @Override
        public void registerHandler(String action, AccessMode mode, ExtensionMessageHandler handler) {
            handlers.put(action, handler);
            handlerModes.put(action, mode);
        }

        @Override public void registerBinaryHandler(BinaryMessageHandler handler) {}

        @Override
        public void publishText(String subTopic, String eventAction, Object payload) {
            Map<String, Object> ev = new LinkedHashMap<String, Object>();
            ev.put("subTopic", subTopic);
            ev.put("eventAction", eventAction);
            ev.put("payload", payload);
            publishedEvents.add(ev);
        }

        @Override public void publishBinary(String subTopic, byte op, byte[] payload, boolean compress, boolean isLastChunk) {}
        @Override public void onTopicActivity(String subTopicPrefix, TopicActivityListener listener) {}

        @Override
        public ContractRegistry contracts() {
            return new ContractRegistry() {
                @Override
                public void provide(String name, int version, ExecutionMode mode, ContractHandler handler) {
                    providedContracts.put("alerts." + name + ".v" + version, handler);
                }

                @Override
                public boolean isAvailable(String contractKey) {
                    if (AlertEngineService.CONTRACT_GT_POWER.equals(contractKey)) return gtAvailable;
                    if (AlertEngineService.CONTRACT_GT_MACHINES_V1.equals(contractKey)) return gtMachinesSummaryAvailable;
                    if (AlertEngineService.CONTRACT_AE_POWER.equals(contractKey)) return aeAvailable;
                    if (AlertEngineService.CONTRACT_VEHICLE_FLEET.equals(contractKey)) return vehicleAvailable;
                    if (AlertEngineService.CONTRACT_SOCIAL_BROADCAST.equals(contractKey)) return socialAvailable;
                    return false;
                }

                @Override
                public CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs) {
                    contractCalls.incrementAndGet();
                    if (gtMachinesSummaryAvailable && AlertEngineService.CONTRACT_GT_MACHINES_V1.equals(contractKey)) {
                        Map<String, Object> m = new LinkedHashMap<String, Object>();
                        m.put("ok", Boolean.TRUE);
                        m.put("gtAvailable", Boolean.TRUE);
                        m.put("total", Integer.valueOf(10));
                        m.put("running", Integer.valueOf(8));
                        m.put("idle", Integer.valueOf(0));
                        m.put("abnormalMachines", gtMachineIssues != null ? gtMachineIssues : Integer.valueOf(0));
                        m.put("machineIssues", gtMachineIssues != null ? gtMachineIssues : Integer.valueOf(0));
                        return CompletableFuture.completedFuture(ContractResult.ok(m));
                    }
                    if (gtAvailable && AlertEngineService.CONTRACT_GT_POWER.equals(contractKey)) {
                        Map<String, Object> lsc = new LinkedHashMap<String, Object>();
                        lsc.put("count", Integer.valueOf(lscCount));
                        lsc.put("fillPct", Double.valueOf(lscFillPct));

                        Map<String, Object> snap = new LinkedHashMap<String, Object>();
                        snap.put("ok", Boolean.TRUE);
                        snap.put("gtAvailable", Boolean.TRUE);
                        snap.put("lsc", lsc);
                        if (gtMachineIssues != null) {
                            snap.put("machineIssues", gtMachineIssues);
                        }
                        return CompletableFuture.completedFuture(ContractResult.ok(snap));
                    }
                    if (aeAvailable && AlertEngineService.CONTRACT_AE_POWER.equals(contractKey)) {
                        Map<String, Object> ae = new LinkedHashMap<String, Object>();
                        ae.put("available", Boolean.TRUE);
                        ae.put("avgUsageAePerTick", Double.valueOf(aePowerUsage));
                        ae.put("networksCount", Integer.valueOf(1));
                        return CompletableFuture.completedFuture(ContractResult.ok(ae));
                    }
                    if (vehicleAvailable && AlertEngineService.CONTRACT_VEHICLE_FLEET.equals(contractKey)) {
                        Map<String, Object> fleet = new LinkedHashMap<String, Object>();
                        fleet.put("drones", new ArrayList<Map<String, Object>>(drones));
                        return CompletableFuture.completedFuture(ContractResult.ok(fleet));
                    }
                    if (socialAvailable && AlertEngineService.CONTRACT_SOCIAL_BROADCAST.equals(contractKey)) {
                        if (payload instanceof Map) {
                            socialBroadcasts.add((Map<?, ?>) payload);
                        }
                        return CompletableFuture.completedFuture(
                            ContractResult.ok(Collections.singletonMap("ok", Boolean.TRUE)));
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

        @Override
        public void scheduleAsync(String taskId, Runnable task, long periodMs) {
            scheduledPeriods.put(taskId, Long.valueOf(periodMs));
        }

        @Override
        public void cancelTask(String taskId) {
            cancelledTasks.add(taskId);
        }

        @Override public SessionQuery sessions() { return null; }
        @Override public AssetRegistry assets() { return null; }
    }
}
