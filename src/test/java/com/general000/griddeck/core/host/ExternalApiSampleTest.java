package com.general000.griddeck.core.host;

import static org.junit.Assert.*;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import com.general000.griddeck.core.asset.AssetCacheService;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.contract.ContractBus;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.session.ClientSession;
import com.general000.griddeck.core.session.SessionManager;
import com.general000.griddeck.core.spi.AccessMode;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExtensionState;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.tier.TierGovernor;

/**
 * Verifies the out-of-tree external SPI extension workflow end-to-end:
 * 1. Compiles {@code examples/external-spi-sample} with {@code javac --release 8} strictly against
 *    an isolated compile-only JAR containing ONLY {@code com/general000/griddeck/core/spi/**}
 *    (zero internal core or ext classes on the compile classpath).
 * 2. Packages the standalone extension JAR without bundling any SPI classes.
 * 3. Loads it via {@link ExtensionHost#discoverFromServiceLoader}, activates it, verifies READ_ONLY
 *    handler, async contract, bridge health, and clean runtime disable/re-enable resource cleanup.
 */
public class ExternalApiSampleTest {

    private static final String SPI_PKG_PREFIX = "com/general000/griddeck/core/spi/";
    private static final String SERVICE_ENTRY =
        "META-INF/services/" + GridDeckExtension.class.getName();

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private final Logger log = LogManager.getLogger("ExternalApiSampleTest");
    private CoreConfig cfg;
    private CoreScheduler scheduler;
    private SessionManager sessions;
    private ContractBus bus;
    private ExtensionHost host;

    @Before
    public void setUp() throws Exception {
        cfg = new CoreConfig();
        cfg.setConfigDirForTest(tmp.newFolder("cfg"));
        scheduler = new CoreScheduler(log, cfg);
        scheduler.start();
        sessions = new SessionManager(cfg);
        bus = new ContractBus(log, cfg, scheduler);
        TierGovernor tiers = new TierGovernor(cfg);
        AssetCacheService assets = new AssetCacheService(log);
        host = new ExtensionHost(4, log, cfg, scheduler, sessions, bus, tiers, assets);
    }

    @After
    public void tearDown() {
        if (scheduler != null) {
            scheduler.stop();
        }
    }

    @Test
    public void externalSampleCompilesStrictlyAgainstSpiOnlyAndRunsFullLifecycle() throws Exception {
        // 1. Build a strict compile-only JAR containing ONLY com/general000/griddeck/core/spi/**
        File spiOnlyApiJar = buildSpiOnlyCompileJar();
        assertTrue("Strict SPI API jar must exist", spiOnlyApiJar.isFile());

        // 2. Compile examples/external-spi-sample strictly against [spiOnlyApiJar, gson] with --release 8
        File sampleSource = new File(
            "examples/external-spi-sample/src/main/java/com/example/griddeck/sample/SpiTrialExtension.java");
        File sampleService = new File(
            "examples/external-spi-sample/src/main/resources/" + SERVICE_ENTRY);
        assertTrue("Sample source must exist at " + sampleSource.getAbsolutePath(), sampleSource.isFile());
        assertTrue("Sample META-INF/services must exist", sampleService.isFile());

        File gsonJar = new File(JsonElement.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        String compileClasspath = spiOnlyApiJar.getAbsolutePath() + File.pathSeparator + gsonJar.getAbsolutePath();

        File classesOut = tmp.newFolder("sample-classes");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull("JDK JavaCompiler required", compiler);

        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int rc = compiler.run(
            null,
            null,
            errBuf,
            "--release", "8",
            "-cp", compileClasspath,
            "-d", classesOut.getAbsolutePath(),
            sampleSource.getAbsolutePath());
        assertEquals(
            "Out-of-tree sample must compile with ONLY core.spi + gson on classpath; stderr:\n"
                + new String(errBuf.toByteArray(), StandardCharsets.UTF_8),
            0, rc);

        // 3. Package standalone extension JAR and verify zero SPI classes are bundled
        File extJar = new File(tmp.getRoot(), "griddeck-spi-trial-1.0.0.jar");
        packageStandaloneJar(classesOut, sampleService, extJar);
        verifyNoDuplicateSpiInJar(extJar);

        // 4-6. Keep the extension ClassLoader open across the full lifecycle (matching Forge LaunchClassLoader)
        try (URLClassLoader cl = new IsolatedServiceClassLoader(
            new URL[] { extJar.toURI().toURL() },
            GridDeckExtension.class.getClassLoader())) {
            host.discoverFromServiceLoader(cl);

            ExtensionContainer container = host.getContainer("spi_trial");
            assertNotNull("External spi_trial must be discovered", container);
            assertTrue("Container should identify external JAR, got: " + container.getSourceLocation(),
                container.getSourceLocation().contains("griddeck-spi-trial-1.0.0.jar"));
            assertTrue("Zero discovery failures expected: " + host.buildDiscoveryFailureMaps(),
                host.buildDiscoveryFailureMaps().isEmpty());

            // 5. Register + Activate + Exercise READ_ONLY handler, contract, and bridge health
            host.runPreInitRegistration();
            host.startAllForServer();
            assertEquals(ExtensionState.ENABLED, container.getState());
            assertEquals(AccessMode.READ_ONLY, container.getTextHandlerAccessMode("summary"));

            ClientSession alice = sessions.createSession(null, "127.0.0.1");
            alice.markAuthenticated("Alice", false, "none", "OWNER", "", "tok-alice");
            Object replyObj = container.getTextHandler("summary").handle(
                alice.sessionId, "Alice", false, new JsonObject());
            assertTrue(replyObj instanceof Map);
            Map<?, ?> reply = (Map<?, ?>) replyObj;
            assertEquals(Boolean.TRUE, reply.get("ok"));
            assertEquals("spi_trial", reply.get("extId"));
            assertEquals(Integer.valueOf(4), reply.get("coreApi"));
            assertEquals("Alice", reply.get("actor"));
            assertEquals("OWNER", reply.get("role"));

            ContractResult ping = bus.call("tester", "spi_trial.ping.v1", null, 2000L).get(2, TimeUnit.SECONDS);
            assertTrue("spi_trial.ping.v1 should succeed", ping.isOk());
            assertEquals(Boolean.TRUE, ((Map<?, ?>) ping.getData()).get("pong"));

            List<Map<String, Object>> health = host.getBridgeHealthForExtension("spi_trial");
            assertEquals(1, health.size());
            assertEquals("ACTIVE", health.get(0).get("status"));

            // 6. Runtime disable cleans up handlers, contracts, and tasks cleanly; re-enable restores them
            host.disableExtension("spi_trial", false);
            assertEquals(ExtensionState.DISABLED, container.getState());
            assertNull("Disabled extension must have zero active handlers", container.getTextHandler("summary"));
            assertFalse("Disabled extension contract must be unregistered", bus.isAvailable("spi_trial.ping.v1"));
            assertEquals(0, scheduler.getExtensionTaskCount("spi_trial"));

            host.enableExtension("spi_trial", false);
            assertEquals(ExtensionState.ENABLED, container.getState());
            assertNotNull(container.getTextHandler("summary"));
            assertTrue(bus.isAvailable("spi_trial.ping.v1"));
        }
    }

    private File buildSpiOnlyCompileJar() throws Exception {
        URL loc = GridDeckExtension.class.getProtectionDomain().getCodeSource().getLocation();
        assertNotNull("GridDeckExtension CodeSource must be available", loc);
        File classesRoot = new File(loc.toURI());
        File spiDir = new File(classesRoot, SPI_PKG_PREFIX.replace('/', File.separatorChar));
        assertTrue("Compiled core.spi directory must exist at " + spiDir.getAbsolutePath(), spiDir.isDirectory());

        File apiJar = new File(tmp.getRoot(), "griddeck-api-compile-only.jar");
        int count = 0;
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(apiJar))) {
            Path rootPath = classesRoot.toPath();
            for (File f : spiDir.listFiles()) {
                if (f == null || !f.isFile() || !f.getName().endsWith(".class")) {
                    continue;
                }
                String entryName = rootPath.relativize(f.toPath()).toString().replace('\\', '/');
                assertTrue("Only core.spi classes may enter compile-only API jar: " + entryName,
                    entryName.startsWith(SPI_PKG_PREFIX));
                jos.putNextEntry(new JarEntry(entryName));
                jos.write(Files.readAllBytes(f.toPath()));
                jos.closeEntry();
                count++;
            }
        }
        assertTrue("Expected >= 20 compiled SPI classes, got " + count, count >= 20);
        return apiJar;
    }

    private static void packageStandaloneJar(File classesDir, File serviceFile, File outJar) throws IOException {
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(outJar))) {
            Path base = classesDir.toPath();
            Files.walk(base)
                .filter(Files::isRegularFile)
                .forEach(p -> {
                    String entry = base.relativize(p).toString().replace('\\', '/');
                    try {
                        jos.putNextEntry(new JarEntry(entry));
                        jos.write(Files.readAllBytes(p));
                        jos.closeEntry();
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                });
            jos.putNextEntry(new JarEntry(SERVICE_ENTRY));
            jos.write(Files.readAllBytes(serviceFile.toPath()));
            jos.closeEntry();
        }
    }

    private static void verifyNoDuplicateSpiInJar(File extJar) throws IOException {
        try (JarFile jf = new JarFile(extJar)) {
            Enumeration<JarEntry> en = jf.entries();
            while (en.hasMoreElements()) {
                String name = en.nextElement().getName();
                assertFalse("External extension JAR must NOT bundle core.spi classes: " + name,
                    name.startsWith(SPI_PKG_PREFIX));
            }
        }
    }

    /** Only returns META-INF/services descriptors from the external sample JAR itself. */
    private static final class IsolatedServiceClassLoader extends URLClassLoader {
        IsolatedServiceClassLoader(URL[] urls, ClassLoader parent) {
            super(urls, parent);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            if (SERVICE_ENTRY.equals(name)) {
                return findResources(name);
            }
            return super.getResources(name);
        }
    }
}
