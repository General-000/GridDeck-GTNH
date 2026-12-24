package com.general000.griddeck.ext.ai;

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
import java.util.Locale;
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

import com.general000.griddeck.core.security.SecretVault;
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
import com.general000.griddeck.ext.ai.bridge.FallbackAiPlayerInventoryBridge;
import com.general000.griddeck.ext.ai.model.AiProfile;
import com.general000.griddeck.ext.ai.model.PendingConfirmation;
import com.general000.griddeck.ext.ai.service.AiAssistantService;
import com.general000.griddeck.ext.ai.service.AiToolOrchestrator;
import com.general000.griddeck.ext.ai.service.LlmProviderClient;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * Pure-Java JUnit 4 unit test suite for {@code ext.ai}:
 * <ul>
 *   <li>AES-256-GCM SecretVault storage &amp; masking (zero plaintext keys in {@code config.json})</li>
 *   <li>OP-only {@code config.save} / {@code profile.test} and URL/protocol validation</li>
 *   <li>Priority-ordered multi-profile failover and Offline Local Industrial Lexicon fallback</li>
 *   <li>Real loopback HTTP ({@code Proxy.NO_PROXY}) wire tests for OpenAI, Gemini, and Anthropic</li>
 *   <li>Read-Only Base Ops Briefing across mock contracts with {@code focusTargets}</li>
 *   <li>Confirmation-gated {@code ae_craft}, {@code ae_withdraw} (with partial overflow atomic AE refund),
 *       {@code plan_create}, {@code plan_complete}, and {@code vehicle_dispatch}</li>
 *   <li>Single-use confirmation token, TTL expiration, cancel, guest write block, and cross-user rejection</li>
 *   <li>{@code AiExtension} SPI wiring, RPC handlers, bounded chat history, and {@code ai.ops.refresh.v1}</li>
 * </ul>
 */
public final class AiServicesUnitTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    // =========================================================================
    // 1. AES-256-GCM Secret Storage, Masking, OP-Only Save & URL Validation
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    public void testSecretVaultMaskingZeroPlaintextInConfigAndOpGuard() throws Exception {
        File root = tmp.newFolder("ai-secrets");
        File dataDir = new File(root, "ext-ai");
        dataDir.mkdirs();
        SecretVault vault = new SecretVault(LogManager.getLogger("TestVault"));
        vault.init(root);

        MockContext ctx = new MockContext(dataDir, vault);
        FallbackAiPlayerInventoryBridge inv = new FallbackAiPlayerInventoryBridge();
        AiAssistantService svc = new AiAssistantService(ctx, inv, new StubLlmClient(), System::currentTimeMillis,
            deterministicDns());

        // Default allowBrowserDirect must be false in v2.6.0
        Assert.assertEquals(Boolean.FALSE, svc.getConfig(true).get("allowBrowserDirect"));

        // Non-OP save must throw SecurityException
        try {
            svc.saveConfig(false, new JsonObject());
            Assert.fail("Expected SecurityException for non-OP config.save");
        } catch (SecurityException expected) {
            // ok
        }

        // Non-OP profile.test must throw SecurityException
        try {
            svc.testProfile(false, "p1");
            Assert.fail("Expected SecurityException for non-OP profile.test");
        } catch (SecurityException expected) {
            // ok
        }

        // Reject external plaintext http:// URL via OutboundUrlGuard
        JsonObject badPayload = new JsonObject();
        JsonArray badProfiles = new JsonArray();
        JsonObject badP = new JsonObject();
        badP.addProperty("id", "bad");
        badP.addProperty("protocol", "openai");
        badP.addProperty("baseUrl", "http://evil.example.com/v1");
        badP.addProperty("model", "gpt-4o");
        badProfiles.add(badP);
        badPayload.add("profiles", badProfiles);
        try {
            svc.saveConfig(true, badPayload);
            Assert.fail("Expected SecurityException for external plaintext HTTP URL");
        } catch (SecurityException expected) {
            // ok
        }

        // Valid OP save with 2 profiles (1 enabled, 1 disabled) and real secret keys
        String secret1 = "sk-super-secret-alpha-1234";
        String secret2 = "gm-super-secret-beta-9876";

        JsonObject savePayload = new JsonObject();
        savePayload.addProperty("sharedEnabled", true);
        savePayload.addProperty("allowBrowserDirect", true);
        savePayload.addProperty("maxHistoryTurns", 12);
        savePayload.addProperty("systemPromptExtra", "Prioritize LSC stability.");

        JsonArray profiles = new JsonArray();
        JsonObject p1 = new JsonObject();
        p1.addProperty("id", "primary");
        p1.addProperty("name", "Primary OpenAI");
        p1.addProperty("protocol", "openai");
        p1.addProperty("baseUrl", "https://api.openai.com/v1");
        p1.addProperty("model", "gpt-4o-mini");
        p1.addProperty("enabled", true);
        p1.addProperty("priority", 1);
        p1.addProperty("timeoutSec", 30);
        p1.addProperty("apiKey", secret1);
        profiles.add(p1);

        JsonObject p2 = new JsonObject();
        p2.addProperty("id", "backup");
        p2.addProperty("name", "Disabled Gemini");
        p2.addProperty("protocol", "gemini");
        p2.addProperty("baseUrl", "https://generativelanguage.googleapis.com/v1beta");
        p2.addProperty("model", "gemini-2.5-flash");
        p2.addProperty("enabled", false);
        p2.addProperty("priority", 2);
        p2.addProperty("apiKey", secret2);
        profiles.add(p2);
        savePayload.add("profiles", profiles);

        Map<String, Object> opCfg = svc.saveConfig(true, savePayload);
        Assert.assertEquals(Boolean.TRUE, opCfg.get("canEditShared"));
        Assert.assertEquals(Integer.valueOf(1), opCfg.get("sharedConfiguredCount"));
        List<Map<String, Object>> opProfiles = (List<Map<String, Object>>) opCfg.get("profiles");
        Assert.assertEquals(2, opProfiles.size());
        Assert.assertEquals("••••1234", opProfiles.get(0).get("apiKeyMasked"));
        Assert.assertEquals(Boolean.TRUE, opProfiles.get(0).get("apiKeyConfigured"));
        Assert.assertEquals("https://api.openai.com/v1", opProfiles.get(0).get("baseUrl"));

        // Verify config.json on disk contains ZERO plaintext API keys!
        File cfgFile = new File(dataDir, AiAssistantService.CONFIG_FILE_NAME);
        Assert.assertTrue(cfgFile.isFile());
        String diskJson = readFileUtf8(cfgFile);
        Assert.assertFalse("config.json must not contain secret1", diskJson.contains(secret1));
        Assert.assertFalse("config.json must not contain secret2", diskJson.contains(secret2));
        Assert.assertFalse("config.json must not contain key tail 1234", diskJson.contains("1234"));

        // Verify SecretVault persisted encrypted ciphertexts (not plaintext)
        File vaultFile = new File(new File(root, "griddeck"), "secrets.vault.json");
        Assert.assertTrue(vaultFile.isFile());
        String vaultJson = readFileUtf8(vaultFile);
        Assert.assertFalse("vault must not store plaintext secret1", vaultJson.contains(secret1));
        Assert.assertEquals(secret1, ctx.getSecret("profile_primary"));

        // Non-OP view: ONLY enabled profiles, NO baseUrl, NO apiKeyMasked
        Map<String, Object> playerCfg = svc.getConfig(false);
        Assert.assertEquals(Boolean.FALSE, playerCfg.get("canEditShared"));
        Assert.assertEquals(Integer.valueOf(1), playerCfg.get("sharedConfiguredCount"));
        List<Map<String, Object>> playerProfiles = (List<Map<String, Object>>) playerCfg.get("profiles");
        Assert.assertEquals(1, playerProfiles.size());
        Assert.assertEquals("Primary OpenAI", playerProfiles.get(0).get("name"));
        Assert.assertEquals("openai", playerProfiles.get(0).get("protocol"));
        Assert.assertEquals("gpt-4o-mini", playerProfiles.get(0).get("model"));
        Assert.assertEquals(Boolean.TRUE, playerProfiles.get(0).get("apiKeyConfigured"));
        Assert.assertFalse(playerProfiles.get(0).containsKey("baseUrl"));
        Assert.assertFalse(playerProfiles.get(0).containsKey("apiKeyMasked"));

        // Deleting "backup" profile and clearing key on "primary" prunes secrets cleanly
        JsonObject prunePayload = new JsonObject();
        JsonArray kept = new JsonArray();
        JsonObject p1Clear = new JsonObject();
        p1Clear.addProperty("id", "primary");
        p1Clear.addProperty("name", "Primary OpenAI");
        p1Clear.addProperty("protocol", "openai");
        p1Clear.addProperty("baseUrl", "https://api.openai.com/v1");
        p1Clear.addProperty("model", "gpt-4o-mini");
        p1Clear.addProperty("enabled", true);
        p1Clear.addProperty("clearApiKey", true);
        kept.add(p1Clear);
        prunePayload.add("profiles", kept);

        Map<String, Object> afterPrune = svc.saveConfig(true, prunePayload);
        Assert.assertEquals(Integer.valueOf(0), afterPrune.get("sharedConfiguredCount"));
        Assert.assertFalse(ctx.hasSecret("profile_primary"));
        Assert.assertFalse(ctx.hasSecret("profile_backup"));
    }

    // =========================================================================
    // 2. Multi-Profile Priority Failover & Offline Local Lexicon Fallback
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    public void testMultiProfileFailoverAndOfflineLocalLexiconFallback() throws Exception {
        File dir = tmp.newFolder("ai-failover");
        MockContext ctx = new MockContext(dir, null);
        FallbackAiPlayerInventoryBridge inv = new FallbackAiPlayerInventoryBridge();
        StubLlmClient stub = new StubLlmClient();
        AiAssistantService svc = new AiAssistantService(ctx, inv, stub, System::currentTimeMillis,
            deterministicDns());

        // Save 2 profiles: p2 has priority 1 (higher priority), p1 has priority 2
        JsonObject payload = new JsonObject();
        payload.addProperty("sharedEnabled", true);
        JsonArray arr = new JsonArray();

        JsonObject sec = new JsonObject();
        sec.addProperty("id", "secondary");
        sec.addProperty("name", "Secondary Anthropic");
        sec.addProperty("protocol", "anthropic");
        sec.addProperty("baseUrl", "https://api.anthropic.com");
        sec.addProperty("model", "claude-3-7-sonnet");
        sec.addProperty("enabled", true);
        sec.addProperty("priority", 2);
        sec.addProperty("apiKey", "ant-key-2222");
        arr.add(sec);

        JsonObject pri = new JsonObject();
        pri.addProperty("id", "primary");
        pri.addProperty("name", "Primary OpenAI");
        pri.addProperty("protocol", "openai");
        pri.addProperty("baseUrl", "https://api.openai.com/v1");
        pri.addProperty("model", "gpt-4o");
        pri.addProperty("enabled", true);
        pri.addProperty("priority", 1);
        pri.addProperty("apiKey", "sk-key-1111");
        arr.add(pri);
        payload.add("profiles", arr);
        svc.saveConfig(true, payload);

        // Case A: Primary fails -> Secondary succeeds!
        stub.setOutcome("primary", LlmProviderClient.LlmResult.fail("openai", "gpt-4o", "HTTP 503 overloaded", 503, 12));
        stub.setOutcome("secondary", LlmProviderClient.LlmResult.ok("anthropic", "claude-3-7-sonnet", "LSC reserve is stable.", 200, 35));

        Map<String, Object> r1 = svc.chat("Alice", true, false, "检查基地状态", "server", "zh", null, null);
        Assert.assertEquals(Boolean.TRUE, r1.get("ok"));
        Assert.assertEquals("anthropic", r1.get("providerUsed"));
        Assert.assertEquals("claude-3-7-sonnet", r1.get("modelUsed"));
        Assert.assertEquals(Boolean.FALSE, r1.get("usedFallback"));
        Assert.assertEquals("LSC reserve is stable.", r1.get("text"));
        Assert.assertEquals(Arrays.asList("primary", "secondary"), stub.calledProfileIds);

        // Case B: ALL profiles fail -> seamlessly falls back to Offline Local Industrial Lexicon!
        stub.calledProfileIds.clear();
        stub.setOutcome("secondary", LlmProviderClient.LlmResult.fail("anthropic", "claude-3-7-sonnet", "timeout", 0, 50));

        Map<String, Object> r2 = svc.chat("Alice", true, false, "分析服务器 TPS 和性能", "server", "zh", null, null);
        Assert.assertEquals(Boolean.TRUE, r2.get("ok"));
        Assert.assertEquals(AiAssistantService.LOCAL_PROVIDER, r2.get("providerUsed"));
        Assert.assertEquals(Boolean.TRUE, r2.get("usedFallback"));
        Assert.assertTrue(String.valueOf(r2.get("text")).contains("TPS"));
        Assert.assertEquals(Arrays.asList("primary", "secondary"), stub.calledProfileIds);

        // Case C: Explicit "local" mode skips LLM completely!
        stub.calledProfileIds.clear();
        Map<String, Object> r3 = svc.chat("Alice", true, false, "分析 TPS", "local", "en", null, null);
        Assert.assertEquals(AiAssistantService.LOCAL_PROVIDER, r3.get("providerUsed"));
        Assert.assertEquals(Boolean.FALSE, r3.get("usedFallback"));
        Assert.assertTrue(stub.calledProfileIds.isEmpty());

        // Case D: OP profile.test succeeds for working profile
        stub.setOutcome("primary", LlmProviderClient.LlmResult.ok("openai", "gpt-4o", "OK", 200, 18));
        Map<String, Object> testRes = svc.testProfile(true, "primary");
        Assert.assertEquals(Boolean.TRUE, testRes.get("ok"));
        Assert.assertEquals("primary", testRes.get("profileId"));
        Assert.assertEquals("openai", testRes.get("protocol"));
    }

    // =========================================================================
    // 3. Real Loopback HTTP Tests (OpenAI, Gemini, Anthropic) with Proxy.NO_PROXY
    // =========================================================================

    @Test
    public void testHttpLlmProviderClientOpenAiGeminiAnthropicLoopback() throws Exception {
        LlmProviderClient client = new LlmProviderClient.HttpLlmProviderClient(3000, 3000, true);
        LlmProviderClient strictClient = new LlmProviderClient.HttpLlmProviderClient(3000, 3000, false);
        List<LlmProviderClient.LlmMessage> msgs = Collections.singletonList(
            new LlmProviderClient.LlmMessage("user", "Reply OK"));

        // 3.1 OpenAI protocol
        LoopbackHttpCapture openaiSrv = startLoopbackServer(200,
            "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"OPENAI_OK_42\"}}]}");
        try {
            AiProfile p = new AiProfile("o1", "Local OpenAI", "openai",
                "http://127.0.0.1:" + openaiSrv.port + "/v1", "gpt-4o-mini", true, 1, 10);
            // Strict production client MUST reject non-allowlisted loopback URL via OutboundUrlGuard!
            LlmProviderClient.LlmResult blocked = strictClient.complete(p, "sk-test-openai", "Be brief.", msgs);
            Assert.assertFalse("Non-allowlisted loopback must be blocked by SSRF guard", blocked.ok);
            Assert.assertEquals(0, blocked.statusCode);

            LlmProviderClient.LlmResult res = client.complete(p, "sk-test-openai", "Be brief.", msgs);
            Assert.assertTrue("OpenAI failed: " + res.errorMessage, res.ok);
            Assert.assertEquals("OPENAI_OK_42", res.content);
            Assert.assertEquals(200, res.statusCode);
            openaiSrv.awaitHandled();
            Assert.assertEquals("POST /v1/chat/completions", openaiSrv.requestLine.get());
            Assert.assertEquals("Bearer sk-test-openai", openaiSrv.headers.get("authorization"));
            Assert.assertTrue(openaiSrv.body.get().contains("\"model\":\"gpt-4o-mini\""));
            Assert.assertTrue(openaiSrv.body.get().contains("Be brief."));
        } finally {
            openaiSrv.close();
        }

        // 3.2 Gemini protocol
        LoopbackHttpCapture geminiSrv = startLoopbackServer(200,
            "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"GEMINI_OK_77\"}]}}]}");
        try {
            AiProfile p = new AiProfile("g1", "Local Gemini", "gemini",
                "http://127.0.0.1:" + geminiSrv.port + "/v1beta", "gemini-2.5-flash", true, 1, 10);
            LlmProviderClient.LlmResult res = client.complete(p, "gm-test-key", "System ctx.", msgs);
            Assert.assertTrue("Gemini failed: " + res.errorMessage, res.ok);
            Assert.assertEquals("GEMINI_OK_77", res.content);
            geminiSrv.awaitHandled();
            Assert.assertEquals("POST /v1beta/models/gemini-2.5-flash:generateContent", geminiSrv.requestLine.get());
            Assert.assertEquals("gm-test-key", geminiSrv.headers.get("x-goog-api-key"));
            Assert.assertTrue(geminiSrv.body.get().contains("\"system_instruction\""));
            Assert.assertTrue(geminiSrv.body.get().contains("\"contents\""));
        } finally {
            geminiSrv.close();
        }

        // 3.3 Anthropic protocol
        LoopbackHttpCapture anthSrv = startLoopbackServer(200,
            "{\"id\":\"msg_1\",\"type\":\"message\",\"content\":[{\"type\":\"text\",\"text\":\"ANTHROPIC_OK_99\"}]}");
        try {
            AiProfile p = new AiProfile("a1", "Local Anthropic", "anthropic",
                "http://127.0.0.1:" + anthSrv.port, "claude-3-7-sonnet", true, 1, 10);
            LlmProviderClient.LlmResult res = client.complete(p, "ant-test-key", "Sys prompt.", msgs);
            Assert.assertTrue("Anthropic failed: " + res.errorMessage, res.ok);
            Assert.assertEquals("ANTHROPIC_OK_99", res.content);
            anthSrv.awaitHandled();
            Assert.assertEquals("POST /v1/messages", anthSrv.requestLine.get());
            Assert.assertEquals("ant-test-key", anthSrv.headers.get("x-api-key"));
            Assert.assertEquals("2023-06-01", anthSrv.headers.get("anthropic-version"));
            Assert.assertTrue(anthSrv.body.get().contains("\"system\":\"Sys prompt.\""));
        } finally {
            anthSrv.close();
        }

        // 3.4 Upstream error returns clean LlmResult.fail without throwing
        LoopbackHttpCapture errSrv = startLoopbackServer(429,
            "{\"error\":{\"message\":\"rate limit reached\"}}");
        try {
            AiProfile p = new AiProfile("e1", "Err", "openai",
                "http://127.0.0.1:" + errSrv.port + "/v1", "gpt-4o", true, 1, 10);
            LlmProviderClient.LlmResult res = client.complete(p, "sk-err", "", msgs);
            Assert.assertFalse(res.ok);
            Assert.assertEquals(429, res.statusCode);
            Assert.assertTrue(res.errorMessage.contains("rate limit reached"));
        } finally {
            errSrv.close();
        }
    }

    // =========================================================================
    // 4. Read-Only Base Ops Briefing across Mock Contracts & focusTargets
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    public void testReadOnlyBaseOpsBriefingWithFocusTargetsAndGracefulDegradation() throws Exception {
        File dir = tmp.newFolder("ai-briefing");
        MockContext ctx = new MockContext(dir, null);
        ctx.tps = 15.2D;
        ctx.mspt = 61.5D;

        // Register mock contracts for GT, AE power/storage, Planner, Vehicle
        ctx.registerMockContract(AiToolOrchestrator.CONTRACT_GT_POWER, payload -> {
            Map<String, Object> lscItem = new LinkedHashMap<String, Object>();
            lscItem.put("name", "Main LSC");
            lscItem.put("dim", Integer.valueOf(0));
            lscItem.put("x", Integer.valueOf(120));
            lscItem.put("y", Integer.valueOf(64));
            lscItem.put("z", Integer.valueOf(-80));
            lscItem.put("fillPct", Double.valueOf(18.5D));
            lscItem.put("structureValid", Boolean.TRUE);
            lscItem.put("allowedToWork", Boolean.TRUE);
            lscItem.put("active", Boolean.TRUE);

            Map<String, Object> faultMachine = new LinkedHashMap<String, Object>();
            faultMachine.put("name", "Electric Blast Furnace #2");
            faultMachine.put("dim", Integer.valueOf(0));
            faultMachine.put("x", Integer.valueOf(140));
            faultMachine.put("y", Integer.valueOf(68));
            faultMachine.put("z", Integer.valueOf(-60));
            faultMachine.put("status", "maintenance");
            faultMachine.put("shutDownReason", "Missing Wrench");

            Map<String, Object> lsc = new LinkedHashMap<String, Object>();
            lsc.put("count", Integer.valueOf(1));
            lsc.put("fillPct", Double.valueOf(18.5D));
            lsc.put("netEuPerTick", Long.valueOf(-32768L));
            lsc.put("items", Collections.singletonList(lscItem));

            Map<String, Object> wireless = new LinkedHashMap<String, Object>();
            wireless.put("available", Boolean.TRUE);
            wireless.put("owner", "Steve");
            wireless.put("storedEu", "9500000000");
            wireless.put("deltaEuPerTickStr", "-12000");

            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("gtAvailable", Boolean.TRUE);
            out.put("wireless", wireless);
            out.put("lsc", lsc);
            out.put("abnormalMachines", Collections.singletonList(faultMachine));
            return ContractResult.ok(out);
        });

        ctx.registerMockContract(AiToolOrchestrator.CONTRACT_AE_POWER, payload -> {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("available", Boolean.TRUE);
            out.put("storedAe", Double.valueOf(1250000.0D));
            out.put("maxStoredAe", Double.valueOf(2000000.0D));
            out.put("avgUsageAePerTick", Double.valueOf(420.5D));
            out.put("networksCount", Integer.valueOf(2));
            return ContractResult.ok(out);
        });

        ctx.registerMockContract(AiToolOrchestrator.CONTRACT_AE_STORAGE, payload -> {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("found", Boolean.FALSE);
            out.put("count", Long.valueOf(0L));
            out.put("networksQueried", Integer.valueOf(2));
            return ContractResult.ok(out);
        });

        ctx.registerMockContract(AiToolOrchestrator.CONTRACT_PLANNER_MANAGE, payload -> {
            Map<String, Object> p1 = new LinkedHashMap<String, Object>();
            p1.put("id", "plan_001");
            p1.put("title", "Upgrade IV Assembly Line");
            p1.put("group", "IV");
            p1.put("priority", "high");
            p1.put("done", Boolean.FALSE);
            p1.put("progressPct", Double.valueOf(65.0D));
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("total", Integer.valueOf(3));
            out.put("activeCount", Integer.valueOf(1));
            out.put("doneCount", Integer.valueOf(2));
            out.put("plans", Collections.singletonList(p1));
            return ContractResult.ok(out);
        });

        ctx.registerMockContract(AiToolOrchestrator.CONTRACT_VEHICLE_FLEET, payload -> {
            Map<String, Object> drone = new LinkedHashMap<String, Object>();
            drone.put("droneId", "drone-alpha");
            drone.put("name", "Scout-01");
            drone.put("vehicleClass", "air");
            drone.put("dim", Integer.valueOf(0));
            drone.put("x", Double.valueOf(10.0D));
            drone.put("y", Double.valueOf(80.0D));
            drone.put("z", Double.valueOf(20.0D));
            drone.put("energyPct", Integer.valueOf(12));
            drone.put("loaded", Boolean.TRUE);

            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("drones", Collections.singletonList(drone));
            out.put("airCount", Integer.valueOf(1));
            out.put("groundCount", Integer.valueOf(0));
            out.put("rtsAvailable", Boolean.TRUE);
            return ContractResult.ok(out);
        });

        AiAssistantService svc = new AiAssistantService(
            ctx, new FallbackAiPlayerInventoryBridge(), new StubLlmClient(), System::currentTimeMillis);

        Map<String, Object> briefing = svc.buildBaseBriefing("Steve", true, "zh");
        Assert.assertEquals(Boolean.TRUE, briefing.get("ok"));
        String md = String.valueOf(briefing.get("summaryMarkdown"));
        Assert.assertTrue(md.contains("基地运维简报"));
        Assert.assertTrue(md.contains("15.2"));
        Assert.assertTrue(md.contains("18.5%"));

        Map<String, Object> metrics = (Map<String, Object>) briefing.get("metrics");
        Map<String, Object> gt = (Map<String, Object>) metrics.get("gt");
        Assert.assertEquals(Integer.valueOf(2), gt.get("abnormalMachineCount")); // low LSC + EBF fault
        Map<String, Object> fleet = (Map<String, Object>) metrics.get("fleet");
        Assert.assertEquals(Integer.valueOf(12), fleet.get("minBatteryPct"));
        Assert.assertEquals(Integer.valueOf(1), fleet.get("lowBatteryCount"));

        List<Map<String, Object>> targets = (List<Map<String, Object>>) briefing.get("focusTargets");
        Assert.assertEquals(3, targets.size()); // Main LSC, EBF #2, Scout-01
        Assert.assertEquals(Integer.valueOf(120), targets.get(0).get("x"));
        Assert.assertEquals(Integer.valueOf(140), targets.get(1).get("x"));
        Assert.assertEquals(Integer.valueOf(10), targets.get(2).get("x"));

        // Graceful degradation when ZERO contracts are registered
        MockContext emptyCtx = new MockContext(tmp.newFolder("ai-briefing-empty"), null);
        AiAssistantService emptySvc = new AiAssistantService(
            emptyCtx, new FallbackAiPlayerInventoryBridge(), new StubLlmClient(), System::currentTimeMillis);
        Map<String, Object> degraded = emptySvc.buildBaseBriefing("Steve", false, "en");
        Assert.assertEquals(Boolean.TRUE, degraded.get("ok"));
        Assert.assertTrue(String.valueOf(degraded.get("summaryMarkdown")).contains("Base Operations Briefing"));
    }

    // =========================================================================
    // 5. Confirmation-Gated AE Craft, Withdraw (with Atomic Refund), Planner & Vehicle
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    public void testAeWithdrawPartialOverflowAtomicRefundAndOfflineSafety() throws Exception {
        File dir = tmp.newFolder("ai-withdraw");
        MockContext ctx = new MockContext(dir, null);
        FallbackAiPlayerInventoryBridge inv = new FallbackAiPlayerInventoryBridge();
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);

        // Simulated AE network starting with 100 minecraft:iron_ingot
        final AtomicLong aeStock = new AtomicLong(100L);
        final AtomicInteger extractCalls = new AtomicInteger(0);
        final AtomicInteger injectCalls = new AtomicInteger(0);
        final AtomicReference<String> refundedNbt = new AtomicReference<String>();
        final String fakeNbtB64 = "H4sIAAAAAAAA/2NgGAWjYBSMglEwCoYOAABl4r4yAQAAAA==";

        ctx.registerMockContract(AiToolOrchestrator.CONTRACT_AE_STORAGE, payload -> {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("found", Boolean.TRUE);
            out.put("count", Long.valueOf(aeStock.get()));
            out.put("displayName", "Iron Ingot");
            out.put("craftable", Boolean.TRUE);
            return ContractResult.ok(out);
        });

        ctx.registerMockContract(AiToolOrchestrator.CONTRACT_AE_TRANSFER, payload -> {
            Map<?, ?> mp = (Map<?, ?>) payload;
            String action = String.valueOf(mp.get("action"));
            long count = ((Number) mp.get("count")).longValue();
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            if ("extract".equals(action)) {
                extractCalls.incrementAndGet();
                long avail = aeStock.get();
                long moved = Math.min(avail, count);
                aeStock.addAndGet(-moved);
                out.put("ok", Boolean.valueOf(moved > 0L));
                out.put("transferred", Long.valueOf(moved));
                out.put("remaining", Long.valueOf(count - moved));
                out.put("nbtBase64", fakeNbtB64);
                return ContractResult.ok(out);
            }
            if ("inject".equals(action)) {
                injectCalls.incrementAndGet();
                refundedNbt.set(mp.get("nbtBase64") != null ? String.valueOf(mp.get("nbtBase64")) : null);
                aeStock.addAndGet(count);
                out.put("ok", Boolean.TRUE);
                out.put("transferred", Long.valueOf(count));
                out.put("remaining", Long.valueOf(0L));
                return ContractResult.ok(out);
            }
            return ContractResult.error("bad_action", action);
        });

        AiAssistantService svc = new AiAssistantService(ctx, inv, new StubLlmClient(), clock::get);

        // Step 1: Chat drafts PendingConfirmation WITHOUT calling ae.storage.transfer.v1!
        Map<String, Object> chat1 = svc.chat("Steve", false, false,
            "从AE取出 64 个 minecraft:iron_ingot", "local", "zh", "br-main", null);
        Assert.assertEquals(0, extractCalls.get());
        Map<String, Object> cfm1 = (Map<String, Object>) chat1.get("confirmation");
        Assert.assertNotNull(cfm1);
        Assert.assertEquals(PendingConfirmation.ACTION_AE_WITHDRAW, cfm1.get("actionType"));
        String token1 = String.valueOf(cfm1.get("confirmToken"));

        // Step 2: Player offline -> confirm aborts BEFORE extracting anything from AE!
        inv.setPlayerOnline("Steve", false);
        Map<String, Object> offlineRes = svc.confirmAction("Steve", false, token1);
        Assert.assertEquals(Boolean.FALSE, offlineRes.get("ok"));
        Assert.assertEquals(0, extractCalls.get());
        Assert.assertEquals(100L, aeStock.get());

        // Step 3: Player online with ONLY 20 slots free -> withdraws 64, inserts 20, atomically refunds 44 to AE!
        inv.setPlayerOnline("Steve", true);
        inv.setPlayerFreeCapacity("Steve", 20);

        Map<String, Object> chat2 = svc.chat("Steve", false, false,
            "withdraw 64 minecraft:iron_ingot", "local", "en", "br-main", null);
        Map<String, Object> cfm2 = (Map<String, Object>) chat2.get("confirmation");
        Assert.assertNotNull(cfm2);
        String token2 = String.valueOf(cfm2.get("confirmToken"));

        Map<String, Object> partialRes = svc.confirmAction("Steve", false, token2);
        Assert.assertEquals(Boolean.TRUE, partialRes.get("ok"));
        Assert.assertEquals(1, extractCalls.get());
        Assert.assertEquals(1, injectCalls.get());
        Assert.assertEquals(fakeNbtB64, refundedNbt.get());
        Assert.assertEquals(Integer.valueOf(20), inv.getPlayerInventory("Steve").get("minecraft:iron_ingot"));
        Assert.assertEquals("AE must recover exact 44 overflow items", 80L, aeStock.get());

        Map<String, Object> details = (Map<String, Object>) partialRes.get("details");
        Assert.assertEquals(Long.valueOf(64L), details.get("totalExtracted"));
        Assert.assertEquals(Long.valueOf(20L), details.get("totalInserted"));
        Assert.assertEquals(Long.valueOf(44L), details.get("totalRefunded"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testConfirmationGatedCraftPlanVehicleSingleUseAndCrossUserRejection() throws Exception {
        File dir = tmp.newFolder("ai-confirm-flow");
        MockContext ctx = new MockContext(dir, null);
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);

        final List<Map<?, ?>> craftCalls = new ArrayList<Map<?, ?>>();
        final List<Map<?, ?>> planCalls = new ArrayList<Map<?, ?>>();
        final List<Map<?, ?>> vehicleCalls = new ArrayList<Map<?, ?>>();

        ctx.registerMockContract(AiToolOrchestrator.CONTRACT_AE_CRAFT, payload -> {
            craftCalls.add((Map<?, ?>) payload);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("submitted", Boolean.TRUE);
            out.put("orderId", "ord_901");
            out.put("cpuName", "CPU-1");
            out.put("byteTotal", Long.valueOf(4096L));
            out.put("message", "已提交合成");
            return ContractResult.ok(out);
        });

        ctx.registerMockContract(AiToolOrchestrator.CONTRACT_PLANNER_MANAGE, payload -> {
            Map<?, ?> mp = (Map<?, ?>) payload;
            planCalls.add(mp);
            String action = String.valueOf(mp.get("action"));
            if ("create".equals(action)) {
                Map<String, Object> plan = new LinkedHashMap<String, Object>();
                plan.put("id", "plan_hv_01");
                plan.put("title", mp.get("title"));
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("ok", Boolean.TRUE);
                out.put("plan", plan);
                return ContractResult.ok(out);
            }
            if ("list".equals(action)) {
                Map<String, Object> plan = new LinkedHashMap<String, Object>();
                plan.put("id", "plan_hv_01");
                plan.put("title", "HV Petrochem Line");
                plan.put("done", Boolean.FALSE);
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("ok", Boolean.TRUE);
                out.put("plans", Collections.singletonList(plan));
                return ContractResult.ok(out);
            }
            if ("complete".equals(action)) {
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("ok", Boolean.TRUE);
                out.put("id", mp.get("id"));
                out.put("done", Boolean.TRUE);
                return ContractResult.ok(out);
            }
            return ContractResult.error("bad_action", action);
        });

        ctx.registerMockContract(AiToolOrchestrator.CONTRACT_VEHICLE_FLEET, payload -> {
            Map<?, ?> mp = (Map<?, ?>) payload;
            String action = String.valueOf(mp.get("action"));
            if ("list".equals(action)) {
                Map<String, Object> d = new LinkedHashMap<String, Object>();
                d.put("droneId", "drone-7");
                d.put("name", "Recon-7");
                d.put("owner", "Alice");
                d.put("dim", Integer.valueOf(0));
                d.put("x", Double.valueOf(0.0D));
                d.put("y", Double.valueOf(70.0D));
                d.put("z", Double.valueOf(0.0D));
                d.put("loaded", Boolean.TRUE);
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("drones", Collections.singletonList(d));
                out.put("airCount", Integer.valueOf(1));
                out.put("groundCount", Integer.valueOf(0));
                return ContractResult.ok(out);
            }
            vehicleCalls.add(mp);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("hovered", Integer.valueOf(1));
            out.put("action", action);
            return ContractResult.ok(out);
        });

        AiAssistantService svc = new AiAssistantService(
            ctx, new FallbackAiPlayerInventoryBridge(), new StubLlmClient(), clock::get);

        // 1. GUEST write/chat attempt must be strictly rejected with SecurityException!
        try {
            svc.chat("guest@Alice", false, true, "合成 16 个 minecraft:diamond", "local", "zh", null, null);
            Assert.fail("Expected SecurityException for GUEST chat");
        } catch (SecurityException expected) {
            // ok
        }
        Assert.assertTrue(craftCalls.isEmpty());

        // 2. AE Craft: chat creates confirmation -> cross-user rejected -> owner confirms -> single-use rejects replay!
        Map<String, Object> craftChat = svc.chat("Alice", false, false,
            "帮我合成 32 个 minecraft:iron_ingot, 8 个 minecraft:gold_ingot", "local", "zh", "br-1", null);
        Assert.assertTrue("Must not execute during chat", craftCalls.isEmpty());
        Map<String, Object> craftCfm = (Map<String, Object>) craftChat.get("confirmation");
        Assert.assertNotNull(craftCfm);
        Assert.assertEquals(PendingConfirmation.ACTION_AE_CRAFT, craftCfm.get("actionType"));
        String craftToken = String.valueOf(craftCfm.get("confirmToken"));

        // Cross-user rejection MUST NOT consume Alice's token
        try {
            svc.confirmAction("Bob", true, craftToken);
            Assert.fail("Expected SecurityException when Bob tries to confirm Alice's token");
        } catch (SecurityException expected) {
            // ok
        }
        try {
            svc.cancelAction("Bob", craftToken);
            Assert.fail("Expected SecurityException when Bob tries to cancel Alice's token");
        } catch (SecurityException expected) {
            // ok
        }
        Assert.assertTrue(craftCalls.isEmpty());

        // Alice confirms -> executes both batch items!
        Map<String, Object> craftExec = svc.confirmAction("Alice", false, craftToken);
        Assert.assertEquals(Boolean.TRUE, craftExec.get("ok"));
        Assert.assertEquals(2, craftCalls.size());
        Assert.assertEquals("minecraft:iron_ingot", craftCalls.get(0).get("key"));
        Assert.assertEquals(Long.valueOf(32L), craftCalls.get(0).get("amount"));
        Assert.assertEquals("minecraft:gold_ingot", craftCalls.get(1).get("key"));
        Assert.assertEquals(Long.valueOf(8L), craftCalls.get(1).get("amount"));

        // Single-use replay MUST fail and NOT execute again!
        Map<String, Object> replay = svc.confirmAction("Alice", false, craftToken);
        Assert.assertEquals(Boolean.FALSE, replay.get("ok"));
        Assert.assertEquals(2, craftCalls.size());

        // 3. Plan Create + Plan Complete
        Map<String, Object> planChat = svc.chat("Alice", false, false,
            "创建计划：HV 化工厂扩容 优先级 high", "local", "zh", null, null);
        Map<String, Object> planCfm = (Map<String, Object>) planChat.get("confirmation");
        Assert.assertEquals(PendingConfirmation.ACTION_PLAN_CREATE, planCfm.get("actionType"));
        Map<String, Object> planExec = svc.confirmAction("Alice", false, String.valueOf(planCfm.get("confirmToken")));
        Assert.assertEquals(Boolean.TRUE, planExec.get("ok"));
        Assert.assertEquals("create", planCalls.get(0).get("action"));
        Assert.assertEquals("HV", planCalls.get(0).get("group"));
        Assert.assertEquals("high", planCalls.get(0).get("priority"));

        Map<String, Object> completeChat = svc.chat("Alice", false, false,
            "完成计划 plan_hv_01", "local", "zh", null, null);
        Map<String, Object> completeCfm = (Map<String, Object>) completeChat.get("confirmation");
        Assert.assertEquals(PendingConfirmation.ACTION_PLAN_COMPLETE, completeCfm.get("actionType"));
        Map<String, Object> completeExec = svc.confirmAction("Alice", false, String.valueOf(completeCfm.get("confirmToken")));
        Assert.assertEquals(Boolean.TRUE, completeExec.get("ok"));

        // 4. Vehicle Dispatch (coordinate move + hover_all)
        Map<String, Object> vehMoveChat = svc.chat("Alice", false, false,
            "派无人机巡检 120 75 -40", "local", "zh", null, null);
        Map<String, Object> vehMoveCfm = (Map<String, Object>) vehMoveChat.get("confirmation");
        Assert.assertEquals(PendingConfirmation.ACTION_VEHICLE_DISPATCH, vehMoveCfm.get("actionType"));
        List<Map<String, Object>> vehTargets = (List<Map<String, Object>>) vehMoveChat.get("focusTargets");
        Assert.assertFalse(vehTargets.isEmpty());
        Assert.assertEquals(Integer.valueOf(120), vehTargets.get(0).get("x"));
        Map<String, Object> vehMoveExec = svc.confirmAction("Alice", false, String.valueOf(vehMoveCfm.get("confirmToken")));
        Assert.assertEquals(Boolean.TRUE, vehMoveExec.get("ok"));
        Assert.assertEquals("move", vehicleCalls.get(0).get("action"));
        Assert.assertEquals("drone-7", vehicleCalls.get(0).get("droneId"));

        Map<String, Object> vehHoverChat = svc.chat("Alice", false, false,
            "全部载具悬停", "local", "zh", null, null);
        Map<String, Object> vehHoverCfm = (Map<String, Object>) vehHoverChat.get("confirmation");
        Map<String, Object> vehHoverExec = svc.confirmAction("Alice", false, String.valueOf(vehHoverCfm.get("confirmToken")));
        Assert.assertEquals(Boolean.TRUE, vehHoverExec.get("ok"));
        Assert.assertEquals("hover_all", vehicleCalls.get(1).get("action"));

        // 5. Cancel & 5-minute TTL expiration
        Map<String, Object> cancelChat = svc.chat("Alice", false, false,
            "craft 4 minecraft:stone", "local", "en", null, null);
        String cancelTok = String.valueOf(((Map<String, Object>) cancelChat.get("confirmation")).get("confirmToken"));
        Map<String, Object> cancelRes = svc.cancelAction("Alice", cancelTok);
        Assert.assertEquals(Boolean.TRUE, cancelRes.get("cancelled"));
        Assert.assertEquals(Boolean.FALSE, svc.confirmAction("Alice", false, cancelTok).get("ok"));

        Map<String, Object> ttlChat = svc.chat("Alice", false, false,
            "craft 4 minecraft:stone", "local", "en", null, null);
        String ttlTok = String.valueOf(((Map<String, Object>) ttlChat.get("confirmation")).get("confirmToken"));
        clock.addAndGet(PendingConfirmation.DEFAULT_TTL_MS + 1000L);
        Assert.assertEquals(Boolean.FALSE, svc.confirmAction("Alice", false, ttlTok).get("ok"));
    }

    // =========================================================================
    // 6. AiExtension SPI Wiring, RPCs, Bounded History & ai.ops.refresh.v1
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    public void testAiExtensionSpiWiringRpcsHistoryAndOpsRefreshContract() throws Exception {
        File dir = tmp.newFolder("ai-ext-spi");
        MockContext ctx = new MockContext(dir, null);
        AiExtension ext = new AiExtension(new FallbackAiPlayerInventoryBridge(), new StubLlmClient(),
            deterministicDns());

        Assert.assertEquals("ai", ext.id());
        Assert.assertEquals("2.6.0", ext.version());
        Assert.assertEquals(3, ext.minCoreApi());
        Assert.assertEquals(Collections.singleton("ai.assistant"), ext.providedPanels());
        Set<String> caps = ext.capabilities();
        Assert.assertTrue(caps.contains("ai.chat"));
        Assert.assertTrue(caps.contains("ai.briefing"));
        Assert.assertTrue(caps.contains("ai.tools"));
        Assert.assertTrue(caps.contains("ai.multi_provider"));
        Assert.assertTrue(caps.contains("ai.personal_proxy"));

        ext.onEnable(ctx);

        // Verify all 10 RPC handlers are registered with explicit AccessMode
        List<String> expectedRpcs = Arrays.asList(
            "config.get", "config.save", "profile.test", "personal.test",
            "briefing", "chat", "confirm", "cancel",
            "history.list", "history.clear");
        for (String rpc : expectedRpcs) {
            Assert.assertNotNull("Missing RPC handler: " + rpc, ctx.handlers.get(rpc));
        }
        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("config.get"));
        Assert.assertEquals(AccessMode.ADMIN_OP, ctx.handlerModes.get("config.save"));
        Assert.assertEquals(AccessMode.ADMIN_OP, ctx.handlerModes.get("profile.test"));
        Assert.assertEquals(AccessMode.WRITE_OWNER, ctx.handlerModes.get("personal.test"));
        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("briefing"));
        Assert.assertEquals(AccessMode.WRITE_OWNER, ctx.handlerModes.get("chat"));
        Assert.assertEquals(AccessMode.WRITE_OWNER, ctx.handlerModes.get("confirm"));
        Assert.assertEquals(AccessMode.WRITE_OWNER, ctx.handlerModes.get("cancel"));
        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("history.list"));
        Assert.assertEquals(AccessMode.WRITE_OWNER, ctx.handlerModes.get("history.clear"));

        // Verify ai.ops.refresh.v1 contract is registered as ASYNC and works
        Assert.assertTrue(ctx.providedContracts.containsKey("ai.ops.refresh.v1"));
        Assert.assertEquals(ExecutionMode.ASYNC, ctx.providedModes.get("ai.ops.refresh.v1"));
        ContractResult refreshRes = ctx.providedContracts.get("ai.ops.refresh.v1")
            .handle(Collections.<String, Object>emptyMap()).get();
        Assert.assertTrue(refreshRes.isOk());
        Assert.assertEquals(Boolean.TRUE, ((Map<?, ?>) refreshRes.getData()).get("ok"));

        // Invoke RPCs: chat -> history.list -> history.clear -> config.get -> briefing
        JsonObject chatReq = new JsonObject();
        chatReq.addProperty("message", "你好");
        chatReq.addProperty("mode", "local");
        Map<String, Object> chatRes = (Map<String, Object>) ctx.handlers.get("chat")
            .handle("s-1", "Steve", false, chatReq);
        Assert.assertEquals(Boolean.TRUE, chatRes.get("ok"));

        Map<String, Object> hist = (Map<String, Object>) ctx.handlers.get("history.list")
            .handle("s-1", "Steve", false, new JsonObject());
        Assert.assertEquals(Integer.valueOf(2), hist.get("count"));

        Map<String, Object> cleared = (Map<String, Object>) ctx.handlers.get("history.clear")
            .handle("s-1", "Steve", false, new JsonObject());
        Assert.assertEquals(Integer.valueOf(2), cleared.get("cleared"));

        Map<String, Object> afterClear = (Map<String, Object>) ctx.handlers.get("history.list")
            .handle("s-1", "Steve", false, new JsonObject());
        Assert.assertEquals(Integer.valueOf(0), afterClear.get("count"));

        Map<String, Object> briefRes = (Map<String, Object>) ctx.handlers.get("briefing")
            .handle("s-1", "Steve", false, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, briefRes.get("ok"));

        ext.onServerStopping();
        ext.onDisable();
    }

    // =========================================================================
    // 7. Option-A Ephemeral Personal Proxy, personal.test & Zero Persistence
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    public void testOptionAPersonalProxyEphemeralZeroPersistenceAndPersonalTest() throws Exception {
        File root = tmp.newFolder("ai-personal-proxy");
        File dataDir = new File(root, "ext-ai");
        dataDir.mkdirs();
        SecretVault vault = new SecretVault(LogManager.getLogger("TestVaultPersonal"));
        vault.init(root);

        MockContext ctx = new MockContext(dataDir, vault);
        StubLlmClient stub = new StubLlmClient();
        stub.setOutcome("__ephemeral__", LlmProviderClient.LlmResult.ok("openai", "gpt-4o-mini", "EPHEMERAL_OK", 200, 15));

        AiAssistantService svc = new AiAssistantService(
            ctx, new FallbackAiPlayerInventoryBridge(), stub, System::currentTimeMillis, deterministicDns());

        String ephemeralKey = "sk-ephemeral-never-persist-998877";
        JsonObject ephCfg = new JsonObject();
        ephCfg.addProperty("protocol", "openai");
        ephCfg.addProperty("baseUrl", "https://api.openai.com/v1");
        ephCfg.addProperty("model", "gpt-4o-mini");
        ephCfg.addProperty("apiKey", ephemeralKey);

        // 1. Chat with mode="personal_proxy" executes strictly in memory
        Map<String, Object> res = svc.chat("sid-a", "Alice", false, false, "OWNER", "",
            "检查基地状态", "personal_proxy", "zh", null, null, ephCfg);
        Assert.assertEquals(Boolean.TRUE, res.get("ok"));
        Assert.assertEquals("openai", res.get("providerUsed"));
        Assert.assertEquals("gpt-4o-mini", res.get("modelUsed"));
        Assert.assertEquals(Boolean.FALSE, res.get("usedFallback"));
        Assert.assertEquals("EPHEMERAL_OK", res.get("text"));
        Assert.assertEquals(ephemeralKey, stub.lastApiKey.get());

        // 2. personal.test succeeds strictly in memory
        Map<String, Object> testRes = svc.testPersonalProxy("Alice", false, false, ephCfg);
        Assert.assertEquals(Boolean.TRUE, testRes.get("ok"));
        Assert.assertEquals("openai", testRes.get("protocol"));
        Assert.assertEquals("gpt-4o-mini", testRes.get("model"));

        // 3. ZERO persistence of ephemeral apiKey anywhere on disk, SecretVault, history, or audit!
        svc.flush();
        File cfgFile = new File(dataDir, AiAssistantService.CONFIG_FILE_NAME);
        if (cfgFile.isFile()) {
            Assert.assertFalse("config.json must never contain ephemeral key",
                readFileUtf8(cfgFile).contains(ephemeralKey));
        }
        File vaultFile = new File(new File(root, "griddeck"), "secrets.vault.json");
        if (vaultFile.isFile()) {
            Assert.assertFalse("SecretVault must never persist ephemeral key",
                readFileUtf8(vaultFile).contains(ephemeralKey));
        }
        Map<String, Object> hist = svc.listHistory("Alice");
        Assert.assertFalse("History must never contain ephemeral key", String.valueOf(hist).contains(ephemeralKey));
        Assert.assertFalse("Audit log must never contain ephemeral key",
            String.valueOf(ctx.auditRecords).contains(ephemeralKey));

        // 4. SSRF blocked on both personal_proxy chat & personal.test (metadata IP & self port)
        JsonObject ssrfMeta = new JsonObject();
        ssrfMeta.addProperty("protocol", "openai");
        ssrfMeta.addProperty("baseUrl", "https://169.254.169.254/latest/meta-data");
        ssrfMeta.addProperty("model", "gpt-4o");
        ssrfMeta.addProperty("apiKey", "sk-ssrf");
        try {
            svc.testPersonalProxy("Alice", false, false, ssrfMeta);
            Assert.fail("Metadata SSRF URL must be blocked in personal.test");
        } catch (SecurityException expected) {}

        JsonObject ssrfSelf = new JsonObject();
        ssrfSelf.addProperty("protocol", "openai");
        ssrfSelf.addProperty("baseUrl", "http://127.0.0.1:8090/v1");
        ssrfSelf.addProperty("model", "gpt-4o");
        ssrfSelf.addProperty("apiKey", "sk-ssrf");
        try {
            svc.chat("sid-a", "Alice", false, false, "OWNER", "", "hi", "personal_proxy", "zh", null, null, ssrfSelf);
            Assert.fail("Self-port SSRF URL must be blocked in personal_proxy chat");
        } catch (SecurityException expected) {}

        // 5. GUEST rejected on personal.test
        try {
            svc.testPersonalProxy("guest@Alice", false, true, ephCfg);
            Assert.fail("GUEST must be rejected on personal.test");
        } catch (SecurityException expected) {}
    }

    // =========================================================================
    // 8. Rate Limits, Non-OP toolTrace Redaction & Network ACL Isolation
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    public void testRateLimitsNonOpToolTraceRedactionAndNetworkIsolation() throws Exception {
        File dir = tmp.newFolder("ai-security");
        MockContext ctx = new MockContext(dir, null);
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        StubLlmClient stub = new StubLlmClient();

        AiAssistantService svc = new AiAssistantService(
            ctx, new FallbackAiPlayerInventoryBridge(), stub, clock::get, deterministicDns());

        // Configure a server-shared profile with internal id & model
        JsonObject savePayload = new JsonObject();
        savePayload.addProperty("sharedEnabled", true);
        JsonArray arr = new JsonArray();
        JsonObject p1 = new JsonObject();
        p1.addProperty("id", "secret_internal_prof_42");
        p1.addProperty("name", "Internal Corp LLM");
        p1.addProperty("protocol", "openai");
        p1.addProperty("baseUrl", "https://api.openai.com/v1");
        p1.addProperty("model", "internal-corp-model-v9");
        p1.addProperty("enabled", true);
        p1.addProperty("priority", 1);
        p1.addProperty("apiKey", "sk-corp-key-123456");
        arr.add(p1);
        savePayload.add("profiles", arr);
        svc.saveConfig(true, savePayload);

        // 1. Non-OP toolTrace redaction on upstream failure (must hide profile ID, model name, and raw HTTP body!)
        stub.setOutcome("secret_internal_prof_42", LlmProviderClient.LlmResult.fail(
            "openai", "internal-corp-model-v9", "HTTP 500 upstream db 10.0.0.5 failed", 500, 22));
        Map<String, Object> failRes = svc.chat("sid-p", "Player1", false, false, "OWNER", "",
            "分析 TPS", "server", "zh", null, null, null);
        List<String> failTrace = (List<String>) failRes.get("toolTrace");
        String failTraceStr = String.valueOf(failTrace);
        Assert.assertFalse("Non-OP toolTrace must redact profile ID", failTraceStr.contains("secret_internal_prof_42"));
        Assert.assertFalse("Non-OP toolTrace must redact internal model name", failTraceStr.contains("internal-corp-model-v9"));
        Assert.assertFalse("Non-OP toolTrace must redact upstream HTTP error details", failTraceStr.contains("10.0.0.5"));
        Assert.assertTrue(failTraceStr.contains("llm:server -> failed"));

        // Non-OP toolTrace redaction on success as well
        stub.setOutcome("secret_internal_prof_42", LlmProviderClient.LlmResult.ok(
            "openai", "internal-corp-model-v9", "All clear", 200, 14));
        Map<String, Object> okRes = svc.chat("sid-p", "Player1", false, false, "OWNER", "",
            "分析 TPS", "server", "zh", null, null, null);
        String okTraceStr = String.valueOf(okRes.get("toolTrace"));
        Assert.assertFalse("Non-OP toolTrace must redact profile ID on success", okTraceStr.contains("secret_internal_prof_42"));
        Assert.assertFalse("Non-OP toolTrace must redact internal model on success", okTraceStr.contains("internal-corp-model-v9"));
        Assert.assertTrue(okTraceStr.contains("llm:server -> ok"));

        // 2. Network ACL check blocks drafting & confirming AE craft/withdraw on another player's bridgeId
        ctx.deniedNetworks.add("br-bob");
        try {
            svc.chat("sid-a", "Alice", false, false, "OWNER", "",
                "合成 8 个 minecraft:iron_ingot", "local", "zh", "br-bob", null, null);
            Assert.fail("Drafting AE craft on unauthorized bridgeId must throw SecurityException");
        } catch (SecurityException expected) {}

        try {
            svc.chat("sid-a", "Alice", false, false, "OWNER", "",
                "从AE取出 8 个 minecraft:iron_ingot", "local", "zh", "br-bob", null, null);
            Assert.fail("Drafting AE withdraw on unauthorized bridgeId must throw SecurityException");
        } catch (SecurityException expected) {}

        // Draft on allowed bridge, then revoke access before confirm -> confirm MUST reject!
        Map<String, Object> allowedDraft = svc.chat("sid-a", "Alice", false, false, "OWNER", "",
            "合成 8 个 minecraft:iron_ingot", "local", "zh", "br-alice", null, null);
        String tok = String.valueOf(((Map<String, Object>) allowedDraft.get("confirmation")).get("confirmToken"));
        ctx.deniedNetworks.add("br-alice");
        try {
            svc.confirmAction("sid-a", "Alice", false, "OWNER", "", tok);
            Assert.fail("Confirming AE craft after bridge access revoked must throw SecurityException");
        } catch (SecurityException expected) {}

        // 3. Per-user sliding-window rate limit on chat (15 req / 60s)
        for (int i = 0; i < AiAssistantService.CHAT_RATE_LIMIT; i++) {
            svc.chat("sid-r", "RateUser", false, false, "OWNER", "", "你好 " + i, "local", "zh", null, null, null);
        }
        try {
            svc.chat("sid-r", "RateUser", false, false, "OWNER", "", "overflow", "local", "zh", null, null, null);
            Assert.fail("16th chat within 60s must be rate-limited");
        } catch (IllegalStateException expected) {}
        clock.addAndGet(AiAssistantService.RATE_WINDOW_MS + 100L);
        Assert.assertEquals(Boolean.TRUE,
            svc.chat("sid-r", "RateUser", false, false, "OWNER", "", "recovered", "local", "zh", null, null, null).get("ok"));

        // 4. Per-user sliding-window rate limit on personal.test (5 req / 60s)
        stub.setOutcome("__ephemeral__", LlmProviderClient.LlmResult.ok("openai", "gpt-4o-mini", "OK", 200, 5));
        JsonObject eph = new JsonObject();
        eph.addProperty("protocol", "openai");
        eph.addProperty("baseUrl", "https://api.openai.com/v1");
        eph.addProperty("model", "gpt-4o-mini");
        eph.addProperty("apiKey", "sk-rate");
        for (int i = 0; i < AiAssistantService.PERSONAL_TEST_RATE_LIMIT; i++) {
            Assert.assertEquals(Boolean.TRUE, svc.testPersonalProxy("RateUser", false, false, eph).get("ok"));
        }
        try {
            svc.testPersonalProxy("RateUser", false, false, eph);
            Assert.fail("6th personal.test within 60s must be rate-limited");
        } catch (IllegalStateException expected) {}
        clock.addAndGet(AiAssistantService.RATE_WINDOW_MS + 100L);
        Assert.assertEquals(Boolean.TRUE, svc.testPersonalProxy("RateUser", false, false, eph).get("ok"));
    }

    // =========================================================================
    // 9. P0-6 Atomic Withdraw Main-Thread Timeout Guard (Zero Dupe)
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    public void testWithdrawMainThreadTimeoutGuardPreventsDupe() throws Exception {
        File dir = tmp.newFolder("ai-withdraw-timeout");
        MockContext ctx = new MockContext(dir, null);
        FallbackAiPlayerInventoryBridge inv = new FallbackAiPlayerInventoryBridge();
        inv.setPlayerOnline("Steve", true);
        inv.setPlayerFreeCapacity("Steve", 64);

        final AtomicLong aeStock = new AtomicLong(100L);
        ctx.registerMockContract(AiToolOrchestrator.CONTRACT_AE_STORAGE, payload -> {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("found", Boolean.TRUE);
            out.put("count", Long.valueOf(aeStock.get()));
            out.put("displayName", "Iron Ingot");
            return ContractResult.ok(out);
        });
        ctx.registerMockContract(AiToolOrchestrator.CONTRACT_AE_TRANSFER, payload -> {
            Map<?, ?> mp = (Map<?, ?>) payload;
            String action = String.valueOf(mp.get("action"));
            long count = ((Number) mp.get("count")).longValue();
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            if ("extract".equals(action)) {
                long moved = Math.min(aeStock.get(), count);
                aeStock.addAndGet(-moved);
                out.put("ok", Boolean.valueOf(moved > 0L));
                out.put("transferred", Long.valueOf(moved));
                out.put("remaining", Long.valueOf(count - moved));
                return ContractResult.ok(out);
            }
            if ("inject".equals(action)) {
                aeStock.addAndGet(count);
                out.put("ok", Boolean.TRUE);
                out.put("transferred", Long.valueOf(count));
                out.put("remaining", Long.valueOf(0L));
                return ContractResult.ok(out);
            }
            return ContractResult.error("bad", action);
        });

        AiAssistantService svc = new AiAssistantService(
            ctx, inv, new StubLlmClient(), System::currentTimeMillis, deterministicDns(), 120L);

        // Chat drafts withdraw confirmation (main-thread call #1 = isPlayerOnline during draft)
        Map<String, Object> draft = svc.chat("sid-s", "Steve", false, false, "OWNER", "",
            "withdraw 32 minecraft:iron_ingot", "local", "en", "br-main", null, null);
        String token = String.valueOf(((Map<String, Object>) draft.get("confirmation")).get("confirmToken"));

        // Defer main-thread call #3 (call #2 = isPlayerOnline during confirm, call #3 = insertItemStackFromNbt!)
        ctx.deferMainThreadCallIndex = 3;
        Map<String, Object> res = svc.confirmAction("sid-s", "Steve", false, "OWNER", "", token);
        Assert.assertEquals(Boolean.FALSE, res.get("ok"));
        Assert.assertEquals("AE must be 100% refunded when insert timed out before start", 100L, aeStock.get());

        // Now execute the late main-thread lambda -> AtomicInteger CAS MUST abort it (ZERO items inserted!)
        ctx.flushDeferredMainThreadTasks();
        Assert.assertTrue("Late main-thread lambda must NOT insert items after timeout refund",
            inv.getPlayerInventory("Steve").isEmpty());
    }

    // =========================================================================
    // Test Infrastructure Helpers (Pure Java 8)
    // =========================================================================

    private static String readFileUtf8(File f) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (InputStream is = new FileInputStream(f)) {
            byte[] buf = new byte[1024];
            int n;
            while ((n = is.read(buf)) >= 0) {
                bos.write(buf, 0, n);
            }
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static OutboundUrlGuard.DnsResolver deterministicDns() {
        return new OutboundUrlGuard.DnsResolver() {
            @Override
            public InetAddress[] resolveAll(String host) throws java.net.UnknownHostException {
                if ("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host)) {
                    return new InetAddress[] { InetAddress.getByName("127.0.0.1") };
                }
                if ("169.254.169.254".equals(host)) {
                    return new InetAddress[] { InetAddress.getByName("169.254.169.254") };
                }
                return new InetAddress[] { InetAddress.getByAddress(host, new byte[] { 93, (byte) 184, (byte) 216, 34 }) };
            }
        };
    }

    private static final class StubLlmClient implements LlmProviderClient {
        final Map<String, LlmResult> outcomes = new LinkedHashMap<String, LlmResult>();
        final List<String> calledProfileIds = new ArrayList<String>();
        final AtomicReference<String> lastApiKey = new AtomicReference<String>("");
        final AtomicReference<AiProfile> lastProfile = new AtomicReference<AiProfile>();

        void setOutcome(String profileId, LlmResult result) {
            outcomes.put(profileId, result);
        }

        @Override
        public LlmResult complete(AiProfile profile, String apiKey, String systemPrompt, List<LlmMessage> messages) {
            String pid = profile != null ? profile.id : "";
            calledProfileIds.add(pid);
            lastApiKey.set(apiKey != null ? apiKey : "");
            lastProfile.set(profile);
            LlmResult r = outcomes.get(pid);
            if (r != null) return r;
            return LlmResult.fail(profile != null ? profile.protocol : "",
                profile != null ? profile.model : "", "stub not configured", 500, 1);
        }
    }

    private static final class LoopbackHttpCapture {
        final ServerSocket server;
        final int port;
        final Thread thread;
        final AtomicReference<String> requestLine = new AtomicReference<String>("");
        final Map<String, String> headers = Collections.synchronizedMap(new LinkedHashMap<String, String>());
        final AtomicReference<String> body = new AtomicReference<String>("");
        final CompletableFuture<Void> handled = new CompletableFuture<Void>();

        LoopbackHttpCapture(ServerSocket server, Thread thread) {
            this.server = server;
            this.port = server.getLocalPort();
            this.thread = thread;
        }

        void awaitHandled() throws Exception {
            handled.get(3, java.util.concurrent.TimeUnit.SECONDS);
        }

        void close() {
            try { server.close(); } catch (Exception ignored) {}
            try { thread.join(1000L); } catch (Exception ignored) {}
        }
    }

    private static LoopbackHttpCapture startLoopbackServer(final int statusCode, final String jsonResp) throws Exception {
        final ServerSocket ss = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));
        final LoopbackHttpCapture[] holder = new LoopbackHttpCapture[1];
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try (Socket sock = ss.accept()) {
                    sock.setSoTimeout(3000);
                    InputStream in = sock.getInputStream();
                    ByteArrayOutputStream raw = new ByteArrayOutputStream();
                    byte[] buf = new byte[1024];
                    int headerEnd = -1;
                    int contentLen = 0;
                    while (true) {
                        int n = in.read(buf);
                        if (n < 0) break;
                        raw.write(buf, 0, n);
                        byte[] all = raw.toByteArray();
                        if (headerEnd < 0) {
                            String cur = new String(all, StandardCharsets.UTF_8);
                            int idx = cur.indexOf("\r\n\r\n");
                            if (idx >= 0) {
                                headerEnd = idx + 4;
                                String[] lines = cur.substring(0, idx).split("\r\n");
                                if (lines.length > 0) {
                                    String rl = lines[0];
                                    int sp2 = rl.lastIndexOf(' ');
                                    holder[0].requestLine.set(sp2 > 0 ? rl.substring(0, sp2) : rl);
                                }
                                for (int i = 1; i < lines.length; i++) {
                                    int colon = lines[i].indexOf(':');
                                    if (colon > 0) {
                                        String k = lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT);
                                        String v = lines[i].substring(colon + 1).trim();
                                        holder[0].headers.put(k, v);
                                        if ("content-length".equals(k)) {
                                            contentLen = Integer.parseInt(v);
                                        }
                                    }
                                }
                            }
                        }
                        if (headerEnd >= 0 && all.length >= headerEnd + contentLen) {
                            byte[] bodyBytes = Arrays.copyOfRange(all, headerEnd, headerEnd + contentLen);
                            holder[0].body.set(new String(bodyBytes, StandardCharsets.UTF_8));
                            break;
                        }
                    }

                    byte[] respBytes = jsonResp.getBytes(StandardCharsets.UTF_8);
                    String statusText = statusCode == 200 ? "OK" : "Error";
                    String http = "HTTP/1.1 " + statusCode + " " + statusText + "\r\n"
                        + "Content-Type: application/json; charset=UTF-8\r\n"
                        + "Content-Length: " + respBytes.length + "\r\n"
                        + "Connection: close\r\n\r\n";
                    OutputStream os = sock.getOutputStream();
                    os.write(http.getBytes(StandardCharsets.UTF_8));
                    os.write(respBytes);
                    os.flush();
                    holder[0].handled.complete(null);
                } catch (Throwable ex) {
                    if (holder[0] != null && !holder[0].handled.isDone()) {
                        holder[0].handled.completeExceptionally(ex);
                    }
                }
            }
        }, "GridDeck-AiTest-Loopback");
        t.setDaemon(true);
        holder[0] = new LoopbackHttpCapture(ss, t);
        t.start();
        return holder[0];
    }

    private interface MockContractFn {
        ContractResult call(Object payload);
    }

    private static final class MockContext implements GridDeckContext {
        private final File dataDir;
        private final SecretVault vault;
        private final Map<String, String> memSecrets = new LinkedHashMap<String, String>();
        final Map<String, ExtensionMessageHandler> handlers = new LinkedHashMap<String, ExtensionMessageHandler>();
        final Map<String, AccessMode> handlerModes = new LinkedHashMap<String, AccessMode>();
        final Map<String, ContractHandler> providedContracts = new LinkedHashMap<String, ContractHandler>();
        final Map<String, ExecutionMode> providedModes = new LinkedHashMap<String, ExecutionMode>();
        final Map<String, MockContractFn> mockExternalContracts = new LinkedHashMap<String, MockContractFn>();
        final Set<String> deniedNetworks = new java.util.LinkedHashSet<String>();
        final List<String> auditRecords = new ArrayList<String>();
        final AtomicInteger mainThreadCalls = new AtomicInteger();
        final List<Runnable> deferredMainTasks = new ArrayList<Runnable>();
        int deferMainThreadCallIndex = -1;
        double tps = 20.0D;
        double mspt = 12.0D;

        MockContext(File dataDir, SecretVault vault) {
            this.dataDir = dataDir;
            this.vault = vault;
        }

        void registerMockContract(String key, MockContractFn fn) {
            mockExternalContracts.put(key, fn);
        }

        void flushDeferredMainThreadTasks() {
            for (Runnable r : deferredMainTasks) {
                r.run();
            }
            deferredMainTasks.clear();
        }

        @Override public int coreApiVersion() { return 3; }
        @Override public String extensionId() { return "ai"; }
        @Override public Logger logger() { return LogManager.getLogger("TestAi"); }
        @Override public File dataDir() { return dataDir; }

        @Override
        public void registerHandler(String action, ExtensionMessageHandler handler) {
            registerHandler(action, AccessMode.WRITE_OWNER, handler);
        }

        @Override
        public void registerHandler(String action, AccessMode mode, ExtensionMessageHandler handler) {
            handlers.put(action, handler);
            handlerModes.put(action, mode);
        }

        @Override
        public boolean canAccessNetwork(String sessionId, String networkId, boolean writeAccess) {
            return !deniedNetworks.contains(networkId);
        }

        @Override
        public boolean canAccessNetworkByActor(String username, boolean isOp, String role, String guestOwner,
            String networkId, boolean writeAccess) {
            if (isOp) return true;
            return !deniedNetworks.contains(networkId);
        }

        @Override
        public void recordAudit(String category, String actor, String action, String target, String details) {
            auditRecords.add(category + "|" + actor + "|" + action + "|" + target + "|" + details);
        }

        @Override public void registerBinaryHandler(BinaryMessageHandler handler) {}
        @Override public void publishText(String subTopic, String eventAction, Object payload) {}
        @Override public void publishBinary(String subTopic, byte op, byte[] payload, boolean compress, boolean isLastChunk) {}
        @Override public void onTopicActivity(String subTopicPrefix, TopicActivityListener listener) {}

        @Override
        public ContractRegistry contracts() {
            return new ContractRegistry() {
                @Override
                public void provide(String name, int version, ExecutionMode mode, ContractHandler handler) {
                    String full = "ai." + name + ".v" + version;
                    providedContracts.put(full, handler);
                    providedModes.put(full, mode);
                }

                @Override
                public boolean isAvailable(String contractKey) {
                    return mockExternalContracts.containsKey(contractKey) || providedContracts.containsKey(contractKey);
                }

                @Override
                public CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs) {
                    MockContractFn fn = mockExternalContracts.get(contractKey);
                    if (fn != null) {
                        return CompletableFuture.completedFuture(fn.call(payload));
                    }
                    ContractHandler h = providedContracts.get(contractKey);
                    if (h != null) {
                        try {
                            return h.handle(payload);
                        } catch (Exception e) {
                            return CompletableFuture.completedFuture(ContractResult.error("internal_error", e.getMessage()));
                        }
                    }
                    return CompletableFuture.completedFuture(
                        ContractResult.error("extension_unavailable", "Missing contract: " + contractKey));
                }

                @Override
                public ContractResult callOnMainSync(String contractKey, Object payload) {
                    try {
                        return call(contractKey, payload, 2000L).get();
                    } catch (Exception e) {
                        return ContractResult.error("internal_error", e.getMessage());
                    }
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
            int seq = mainThreadCalls.incrementAndGet();
            CompletableFuture<T> f = new CompletableFuture<T>();
            if (deferMainThreadCallIndex > 0 && seq == deferMainThreadCallIndex) {
                deferredMainTasks.add(() -> {
                    try {
                        f.complete(task.call());
                    } catch (Throwable t) {
                        f.completeExceptionally(t);
                    }
                });
                return f;
            }
            try {
                f.complete(task.call());
            } catch (Throwable e) {
                f.completeExceptionally(e);
            }
            return f;
        }

        @Override public void scheduleTickSliced(String jobId, TickSliceJob job) {}
        @Override public void scheduleAsync(String taskId, Runnable task, long periodMs) {}
        @Override public void cancelTask(String taskId) {}

        @Override
        public SessionQuery sessions() {
            return new SessionQuery() {
                @Override public int activeSessionCount() { return 1; }
                @Override public boolean isSessionConnected(String sessionId) { return true; }
                @Override public String getUsername(String sessionId) { return "Steve"; }
                @Override public boolean isOp(String sessionId) { return false; }
                @Override public java.util.Collection<String> getSubscribers(String subTopic) { return Collections.emptyList(); }
            };
        }

        @Override public AssetRegistry assets() { return null; }

        @Override public double currentTps() { return tps; }
        @Override public double currentMspt() { return mspt; }

        @Override
        public Map<String, Object> perfVitals() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("tps", Double.valueOf(tps));
            m.put("mspt", Double.valueOf(mspt));
            m.put("heapUsedMb", Long.valueOf(512L));
            m.put("heapMaxMb", Long.valueOf(2048L));
            m.put("activeSessions", Integer.valueOf(2));
            m.put("uptimeSeconds", Long.valueOf(3600L));
            return m;
        }

        @Override
        public void putSecret(String subKey, String plaintext) {
            if (vault != null) {
                vault.putSecret("ext.ai." + subKey, plaintext);
            } else {
                memSecrets.put(subKey, plaintext);
            }
        }

        @Override
        public String getSecret(String subKey) {
            return vault != null ? vault.getSecret("ext.ai." + subKey) : memSecrets.get(subKey);
        }

        @Override
        public String getSecretMasked(String subKey) {
            if (vault != null) {
                return vault.getMasked("ext.ai." + subKey);
            }
            String v = memSecrets.get(subKey);
            return v != null ? SecretVault.maskSecret(v) : "";
        }

        @Override
        public boolean hasSecret(String subKey) {
            return vault != null ? vault.hasSecret("ext.ai." + subKey) : memSecrets.containsKey(subKey);
        }

        @Override
        public void deleteSecret(String subKey) {
            if (vault != null) {
                vault.deleteSecret("ext.ai." + subKey);
            } else {
                memSecrets.remove(subKey);
            }
        }
    }
}
