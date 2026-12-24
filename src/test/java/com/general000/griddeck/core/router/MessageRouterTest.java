package com.general000.griddeck.core.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.general000.griddeck.core.GridDeckCore;
import com.general000.griddeck.core.asset.AssetCacheService;
import com.general000.griddeck.core.auth.AuthLayer;
import com.general000.griddeck.core.auth.OpResolver;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.contract.ContractBus;
import com.general000.griddeck.core.host.ExtensionHost;
import com.general000.griddeck.core.net.BinaryFrameCodec;
import com.general000.griddeck.core.network.NetworkRegistry;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.session.ClientSession;
import com.general000.griddeck.core.session.SessionManager;
import com.general000.griddeck.core.spi.AccessMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.tier.TierGovernor;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;

/**
 * Unit tests for {@link MessageRouter} & {@link PlatformAdminDispatcher}:
 * - Declarative AccessMode (READ_ONLY / WRITE_OWNER / ADMIN_OP) on text & binary frames
 * - Fail-closed default WRITE_OWNER on legacy 2-arg registerHandler
 * - JSON nesting depth (> 32) rejection before JsonParser
 * - Live /deop re-check via mtime-cached OpResolver
 * - Network isolation on subscribe topics
 * - Explicit target required on platform.resources.clear & Channel-0 binary echo cap
 */
public class MessageRouterTest {

    private Logger log;
    private File tempDir;
    private CoreConfig cfg;
    private CoreScheduler scheduler;
    private AuthLayer authLayer;
    private SessionManager sessionManager;
    private ExtensionHost extensionHost;
    private NetworkRegistry networkRegistry;
    private AssetCacheService assetCache;
    private MessageRouter router;
    private AtomicInteger binaryCalls;

    @Before
    public void setUp() throws Exception {
        log = LogManager.getLogger("MessageRouterTest");
        tempDir = Files.createTempDirectory("griddeck-router-test").toFile();
        writeOpsJson(tempDir, "AdminOp");

        cfg = new CoreConfig();
        scheduler = new CoreScheduler(log, cfg);
        scheduler.start();
        authLayer = new AuthLayer(log, cfg);
        authLayer.init(tempDir);
        authLayer.attachServerRuntime(true, null, new OpResolver(tempDir, true, null));

        sessionManager = new SessionManager(cfg);
        ContractBus contracts = new ContractBus(log, cfg, scheduler);
        TierGovernor tiers = new TierGovernor(cfg);
        assetCache = new AssetCacheService(log);
        assetCache.init(tempDir);
        networkRegistry = new NetworkRegistry(log);
        networkRegistry.init(tempDir);
        networkRegistry.reportNetwork("ae", "dim0:10:64:20", "AliceNet", "Alice", "healthy", Collections.<String, Object>emptyMap());
        networkRegistry.reportNetwork("ae", "dim0:20:64:20", "BobNet", "Bob", "healthy", Collections.<String, Object>emptyMap());
        networkRegistry.reportNetwork("ae", "dim0:0:64:0", "Unowned", "", "healthy", Collections.<String, Object>emptyMap());

        extensionHost = new ExtensionHost(
            GridDeckCore.API_VERSION, log, cfg, scheduler, sessionManager, contracts, tiers, assetCache);
        extensionHost.attachTelemetry(null, networkRegistry);

        binaryCalls = new AtomicInteger(0);
        GridDeckExtension sampleExt = new GridDeckExtension() {
            @Override public String id() { return "sample"; }
            @Override public String displayName() { return "Sample"; }
            @Override public String version() { return "1.0.0"; }
            @Override public void onDisable() {}
            @Override public Set<String> providedPanels() { return Collections.emptySet(); }
            @Override public Set<String> capabilities() { return Collections.singleton("ext.sample.ok"); }

            @Override
            public void onEnable(GridDeckContext ctx) {
                ctx.registerHandler("read_info", AccessMode.READ_ONLY, (sid, u, op, p) -> "read_ok");
                ctx.registerHandler("mutate_data", AccessMode.WRITE_OWNER, (sid, u, op, p) -> "write_ok");
                ctx.registerHandler("legacy_default", (sid, u, op, p) -> "legacy_ok");
                ctx.registerHandler("admin_nuke", AccessMode.ADMIN_OP, (sid, u, op, p) -> "admin_ok");
                ctx.registerBinaryHandler(AccessMode.WRITE_OWNER, (sid, sub, op, seq, flags, payload) ->
                    binaryCalls.incrementAndGet());
            }
        };
        extensionHost.discoverExtensions(Collections.singletonList(sampleExt));
        extensionHost.runPreInitRegistration();
        extensionHost.startAllForServer();

        router = new MessageRouter(
            GridDeckCore.API_VERSION, GridDeckCore.PROTOCOL_VERSION, "2.6.0", log, cfg,
            authLayer, sessionManager, extensionHost, tiers, scheduler);
        router.attachOpsServices(null, networkRegistry, null, null, null, null, assetCache, contracts);
        router.setInlineDispatchForTests(true);
    }

    @After
    public void tearDown() {
        if (router != null) router.shutdown();
        if (extensionHost != null) extensionHost.stopAllForServer();
        if (scheduler != null) scheduler.stop();
        deleteRecursive(tempDir);
    }

    private static EmbeddedChannel newTestChannel() {
        return new EmbeddedChannel(new ChannelInboundHandlerAdapter());
    }

    @Test
    public void enforcesDeclarativeAccessModesOnTextAndBinaryFrames() {
        EmbeddedChannel guestCh = newTestChannel();
        ClientSession guest = sessionManager.createSession(guestCh, "127.0.0.1");
        guest.markAuthenticated("guest:Alice:Viewer", false, "guest_token", "GUEST", "Alice", "tok-g");

        EmbeddedChannel ownerCh = newTestChannel();
        ClientSession owner = sessionManager.createSession(ownerCh, "127.0.0.1");
        owner.markAuthenticated("Alice", false, "none", "OWNER", "", "tok-a");

        EmbeddedChannel opCh = newTestChannel();
        ClientSession op = sessionManager.createSession(opCh, "127.0.0.1");
        op.markAuthenticated("AdminOp", true, "ops.json", "OP", "", "tok-op");

        // READ_ONLY allowed for GUEST, OWNER, OP
        router.onTextFrame(guest, "{\"type\":\"ext.sample.read_info\",\"reqId\":\"g1\"}");
        assertEquals("ext.sample.read_info.result", readJson(guestCh).get("type").getAsString());

        // WRITE_OWNER and legacy 2-arg handler MUST be forbidden for GUEST
        router.onTextFrame(guest, "{\"type\":\"ext.sample.mutate_data\",\"reqId\":\"g2\"}");
        assertEquals(ErrorCodes.FORBIDDEN, readJson(guestCh).get("code").getAsString());

        router.onTextFrame(guest, "{\"type\":\"ext.sample.legacy_default\",\"reqId\":\"g3\"}");
        assertEquals(ErrorCodes.FORBIDDEN, readJson(guestCh).get("code").getAsString());

        // OWNER allowed for WRITE_OWNER & legacy_default, forbidden for ADMIN_OP
        router.onTextFrame(owner, "{\"type\":\"ext.sample.mutate_data\",\"reqId\":\"o1\"}");
        assertEquals("ext.sample.mutate_data.result", readJson(ownerCh).get("type").getAsString());
        router.onTextFrame(owner, "{\"type\":\"ext.sample.legacy_default\",\"reqId\":\"o2\"}");
        assertEquals("ext.sample.legacy_default.result", readJson(ownerCh).get("type").getAsString());
        router.onTextFrame(owner, "{\"type\":\"ext.sample.admin_nuke\",\"reqId\":\"o3\"}");
        assertEquals(ErrorCodes.FORBIDDEN, readJson(ownerCh).get("code").getAsString());

        // OP allowed for ADMIN_OP
        router.onTextFrame(op, "{\"type\":\"ext.sample.admin_nuke\",\"reqId\":\"op1\"}");
        assertEquals("ext.sample.admin_nuke.result", readJson(opCh).get("type").getAsString());

        // Binary handler registered as WRITE_OWNER: GUEST blocked, OWNER allowed
        int guestBinCh = sessionManager.subscribe(guest, "sample", "ext.sample:live", "live", true);
        int ownerBinCh = sessionManager.subscribe(owner, "sample", "ext.sample:live", "live", true);
        ByteBuf gFrame = BinaryFrameCodec.encode((byte) 1, guestBinCh, 1, BinaryFrameCodec.FLAG_LAST_CHUNK, new byte[] { 9 });
        try {
            router.onBinaryFrame(guest, gFrame);
            assertEquals(ErrorCodes.FORBIDDEN, readJson(guestCh).get("code").getAsString());
            assertEquals(0, binaryCalls.get());
        } finally {
            gFrame.release();
        }

        ByteBuf oFrame = BinaryFrameCodec.encode((byte) 1, ownerBinCh, 1, BinaryFrameCodec.FLAG_LAST_CHUNK, new byte[] { 9 });
        try {
            router.onBinaryFrame(owner, oFrame);
            assertEquals(1, binaryCalls.get());
        } finally {
            oFrame.release();
        }

        // Channel-0 binary control echo rejects payload > 1 KiB
        ByteBuf bigCtrl = BinaryFrameCodec.encode(BinaryFrameCodec.CORE_CONTROL_OP, 0, 1, BinaryFrameCodec.FLAG_LAST_CHUNK, new byte[1025]);
        try {
            router.onBinaryFrame(owner, bigCtrl);
            assertEquals(ErrorCodes.INVALID_PAYLOAD, readJson(ownerCh).get("code").getAsString());
        } finally {
            bigCtrl.release();
        }
    }

    @Test
    public void rejectsDeeplyNestedJsonAndNonPrimitivePayloadFields() {
        EmbeddedChannel ch = newTestChannel();
        ClientSession op = sessionManager.createSession(ch, "127.0.0.1");
        op.markAuthenticated("AdminOp", true, "ops.json", "OP", "", "tok-op");

        StringBuilder nested = new StringBuilder();
        for (int i = 0; i < 40; i++) nested.append("{\"a\":");
        nested.append("1");
        for (int i = 0; i < 40; i++) nested.append('}');

        router.onTextFrame(op, nested.toString());
        JsonObject err = readJson(ch);
        assertEquals("error", err.get("type").getAsString());
        assertEquals(ErrorCodes.INVALID_PAYLOAD, err.get("code").getAsString());

        // Adversarial object {} in primitive fields must not crash router
        router.onTextFrame(op, "{\"type\":{\"bad\":1},\"reqId\":[]}");
        assertEquals(ErrorCodes.INVALID_PAYLOAD, readJson(ch).get("code").getAsString());

        // platform.resources.clear requires explicit target ('icons' or 'names')
        router.onTextFrame(op, "{\"type\":\"platform.resources.clear\",\"reqId\":\"r1\",\"payload\":{}}");
        assertEquals(ErrorCodes.INVALID_PAYLOAD, readJson(ch).get("code").getAsString());
    }

    @Test
    public void reVerifiesLiveOpStatusAfterDeopAndEnforcesSubscribeNetworkAcl() throws Exception {
        EmbeddedChannel opCh = newTestChannel();
        ClientSession op = sessionManager.createSession(opCh, "127.0.0.1");
        op.markAuthenticated("AdminOp", true, "ops.json", "OP", "", "tok-op");

        // Initially OP succeeds on platform.config.reload and ADMIN_OP extension
        router.onTextFrame(op, "{\"type\":\"platform.config.reload\",\"reqId\":\"c1\"}");
        assertEquals("platform.config.reload.result", readJson(opCh).get("type").getAsString());

        // Simulate /deop by overwriting ops.json with empty list (different length + mtime)
        writeOpsJson(tempDir, null);
        // Existing WS session MUST immediately lose OP access without reconnecting!
        router.onTextFrame(op, "{\"type\":\"platform.status\",\"reqId\":\"c2\"}");
        assertEquals(ErrorCodes.FORBIDDEN, readJson(opCh).get("code").getAsString());
        router.onTextFrame(op, "{\"type\":\"ext.sample.admin_nuke\",\"reqId\":\"c3\"}");
        assertEquals(ErrorCodes.FORBIDDEN, readJson(opCh).get("code").getAsString());
        assertFalse(op.isOp());

        // Subscribe network isolation check
        EmbeddedChannel aliceCh = newTestChannel();
        ClientSession alice = sessionManager.createSession(aliceCh, "127.0.0.1");
        alice.markAuthenticated("Alice", false, "none", "OWNER", "", "tok-a");

        // Alice can subscribe to own network
        router.onTextFrame(alice, "{\"type\":\"subscribe\",\"reqId\":\"s1\",\"topic\":\"ext.sample:net:dim0:10:64:20\"}");
        assertEquals("subscribe.ok", readJson(aliceCh).get("type").getAsString());

        // Alice CANNOT subscribe to Bob's network or unowned network
        router.onTextFrame(alice, "{\"type\":\"subscribe\",\"reqId\":\"s2\",\"topic\":\"ext.sample:net:dim0:20:64:20\"}");
        assertEquals(ErrorCodes.FORBIDDEN, readJson(aliceCh).get("code").getAsString());
        router.onTextFrame(alice, "{\"type\":\"subscribe\",\"reqId\":\"s3\",\"topic\":\"ext.sample:net:dim0:0:64:0\"}");
        assertEquals(ErrorCodes.FORBIDDEN, readJson(aliceCh).get("code").getAsString());
    }

    private static JsonObject readJson(EmbeddedChannel ch) {
        TextWebSocketFrame frame = (TextWebSocketFrame) ch.readOutbound();
        assertNotNull("Expected outbound TextWebSocketFrame", frame);
        try {
            return new JsonParser().parse(frame.text()).getAsJsonObject();
        } finally {
            frame.release();
        }
    }

    private static void writeOpsJson(File dir, String opName) throws Exception {
        File opsFile = new File(dir, "ops.json");
        String json = opName == null
            ? "[]"
            : "[{\"uuid\":\"00000000-0000-0000-0000-000000000001\",\"name\":\"" + opName + "\",\"level\":4}]";
        Files.write(opsFile.toPath(), json.getBytes(StandardCharsets.UTF_8));
        opsFile.setLastModified(System.currentTimeMillis() + (opName == null ? 5000L : 1000L));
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
