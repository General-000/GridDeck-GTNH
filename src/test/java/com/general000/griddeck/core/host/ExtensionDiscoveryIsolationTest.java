package com.general000.griddeck.core.host;

import static org.junit.Assert.*;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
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

import com.general000.griddeck.core.asset.AssetCacheService;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.contract.ContractBus;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.session.SessionManager;
import com.general000.griddeck.core.spi.ExtensionState;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.tier.TierGovernor;

/**
 * Regression suite verifying external extension discovery fault isolation (v2.8):
 * - A broken provider JAR (missing class / static init error / constructor exception) placed AHEAD of
 *   healthy extension JARs must NOT abort ServiceLoader discovery of remaining healthy providers.
 * - Duplicate extension IDs and unsupported minCoreApi must report actionable diagnostics pointing
 *   to the originating JAR file.
 */
public class ExtensionDiscoveryIsolationTest {

    private static final String SERVICE_ENTRY =
        "META-INF/services/" + GridDeckExtension.class.getName();

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private final Logger log = LogManager.getLogger("ExtensionDiscoveryIsolationTest");
    private CoreConfig cfg;
    private CoreScheduler scheduler;
    private ExtensionHost host;

    @Before
    public void setUp() throws Exception {
        cfg = new CoreConfig();
        cfg.setConfigDirForTest(tmp.newFolder("cfg"));
        scheduler = new CoreScheduler(log, cfg);
        scheduler.start();
        SessionManager sessions = new SessionManager(cfg);
        ContractBus bus = new ContractBus(log, cfg, scheduler);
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
    public void brokenMissingClassJarBeforeHealthyJarDoesNotBlockHealthyDiscovery() throws Exception {
        File brokenJar = createServiceOnlyJar("broken-missing-provider.jar", "trial.NoSuchProvider");
        File healthyJar = compileExtensionJar(
            "healthy-trial.jar",
            "trial.HealthyTrialExt",
            "spi_trial",
            4,
            false);

        // Child-first resource order places the broken JAR literally FIRST before parent + healthy JAR.
        try (URLClassLoader cl = new ChildFirstServiceClassLoader(
            new URL[] { brokenJar.toURI().toURL(), healthyJar.toURI().toURL() },
            GridDeckExtension.class.getClassLoader())) {
            host.discoverFromServiceLoader(cl);
        }

        ExtensionContainer healthy = host.getContainer("spi_trial");
        assertNotNull("Healthy provider after broken JAR must still be discovered", healthy);
        assertEquals(ExtensionState.DISCOVERED, healthy.getState());
        assertTrue("Healthy container should record originating JAR name, got: " + healthy.getSourceLocation(),
            healthy.getSourceLocation().contains("healthy-trial.jar"));

        List<Map<String, Object>> failures = host.buildDiscoveryFailureMaps();
        assertTrue("Broken provider must be recorded in discovery failures", !failures.isEmpty());
        boolean foundBroken = false;
        for (Map<String, Object> f : failures) {
            if ("trial.NoSuchProvider".equals(f.get("providerClass"))) {
                assertTrue("Failure should identify broken JAR, got: " + f.get("sourceLocation"),
                    String.valueOf(f.get("sourceLocation")).contains("broken-missing-provider.jar"));
                foundBroken = true;
            }
        }
        assertTrue("Expected failure entry for trial.NoSuchProvider", foundBroken);
    }

    @Test
    public void constructorFailureAndDuplicateIdAndFutureApiAreIsolatedWithJarDiagnostics() throws Exception {
        File ctorBoomJar = compileExtensionJar(
            "ctor-boom.jar",
            "trial.CtorBoomExt",
            "boom_ext",
            4,
            true);
        File goodFirstJar = compileExtensionJar(
            "good-first.jar",
            "trial.GoodFirstExt",
            "dup_target",
            4,
            false);
        File dupSecondJar = compileExtensionJar(
            "dup-second.jar",
            "trial.DupSecondExt",
            "dup_target",
            4,
            false);
        File futureApiJar = compileExtensionJar(
            "future-api.jar",
            "trial.FutureApiExt",
            "future_ext",
            99,
            false);

        try (URLClassLoader cl = new URLClassLoader(
            new URL[] {
                ctorBoomJar.toURI().toURL(),
                goodFirstJar.toURI().toURL(),
                dupSecondJar.toURI().toURL(),
                futureApiJar.toURI().toURL()
            },
            GridDeckExtension.class.getClassLoader())) {
            host.discoverFromServiceLoader(cl);
        }

        // Good first provider survives constructor boom ahead of it
        ExtensionContainer good = host.getContainer("dup_target");
        assertNotNull("Good extension must be discovered despite ctor-boom JAR ahead of it", good);
        assertEquals("trial.GoodFirstExt", good.extension.getClass().getName());
        assertTrue(good.getSourceLocation().contains("good-first.jar"));

        // Future API extension is rejected cleanly
        ExtensionContainer future = host.getContainer("future_ext");
        assertNotNull(future);
        assertEquals(ExtensionState.REJECTED, future.getState());
        assertTrue(future.getSourceLocation().contains("future-api.jar"));

        // Diagnostics capture ctor boom, duplicate ID, and unsupported API with JAR names
        List<Map<String, Object>> failures = host.buildDiscoveryFailureMaps();
        boolean sawBoom = false;
        boolean sawDup = false;
        boolean sawFuture = false;
        for (Map<String, Object> f : failures) {
            String type = String.valueOf(f.get("errorType"));
            String src = String.valueOf(f.get("sourceLocation"));
            String msg = String.valueOf(f.get("message"));
            if ("INSTANTIATION_FAILED".equals(type) && src.contains("ctor-boom.jar")) {
                sawBoom = true;
            } else if ("DUPLICATE_ID".equals(type) && src.contains("dup-second.jar") && msg.contains("good-first.jar")) {
                sawDup = true;
            } else if ("API_VERSION_UNSUPPORTED".equals(type) && src.contains("future-api.jar")) {
                sawFuture = true;
            }
        }
        assertTrue("Expected INSTANTIATION_FAILED pointing to ctor-boom.jar: " + failures, sawBoom);
        assertTrue("Expected DUPLICATE_ID pointing to dup-second.jar and good-first.jar: " + failures, sawDup);
        assertTrue("Expected API_VERSION_UNSUPPORTED pointing to future-api.jar: " + failures, sawFuture);
    }

    private File createServiceOnlyJar(String jarName, String... providerClasses) throws IOException {
        File jarFile = new File(tmp.getRoot(), jarName);
        StringBuilder sb = new StringBuilder();
        for (String cls : providerClasses) {
            sb.append(cls).append('\n');
        }
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(jarFile))) {
            jos.putNextEntry(new JarEntry(SERVICE_ENTRY));
            jos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        return jarFile;
    }

    private File compileExtensionJar(String jarName, String fqcn, String extId, int minCoreApi,
        boolean throwInCtor) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull("JDK JavaCompiler must be available", compiler);

        int dot = fqcn.lastIndexOf('.');
        String pkg = fqcn.substring(0, dot);
        String simple = fqcn.substring(dot + 1);

        File work = tmp.newFolder("build_" + simple);
        File srcDir = new File(work, "src");
        File outDir = new File(work, "classes");
        assertTrue(outDir.mkdirs());
        File pkgDir = new File(srcDir, pkg.replace('.', File.separatorChar));
        assertTrue(pkgDir.mkdirs());

        String ctorBody = throwInCtor
            ? "public " + simple + "() { throw new IllegalStateException(\"boom in constructor\"); }"
            : "public " + simple + "() {}";

        String src = "package " + pkg + ";\n"
            + "import java.util.Collections;\n"
            + "import java.util.Set;\n"
            + "import com.general000.griddeck.core.spi.GridDeckContext;\n"
            + "import com.general000.griddeck.core.spi.GridDeckExtension;\n"
            + "public final class " + simple + " implements GridDeckExtension {\n"
            + "    " + ctorBody + "\n"
            + "    @Override public String id() { return \"" + extId + "\"; }\n"
            + "    @Override public String displayName() { return \"" + simple + "\"; }\n"
            + "    @Override public String version() { return \"1.0.0\"; }\n"
            + "    @Override public int minCoreApi() { return " + minCoreApi + "; }\n"
            + "    @Override public void onEnable(GridDeckContext ctx) {}\n"
            + "    @Override public void onDisable() {}\n"
            + "    @Override public Set<String> providedPanels() { return Collections.emptySet(); }\n"
            + "    @Override public Set<String> capabilities() { return Collections.emptySet(); }\n"
            + "}\n";

        File javaFile = new File(pkgDir, simple + ".java");
        try (FileOutputStream fos = new FileOutputStream(javaFile)) {
            fos.write(src.getBytes(StandardCharsets.UTF_8));
        }

        String cp = System.getProperty("java.class.path");
        int rc = compiler.run(
            null,
            null,
            null,
            "--release", "8",
            "-cp", cp,
            "-d", outDir.getAbsolutePath(),
            javaFile.getAbsolutePath());
        assertEquals("Compiling test extension " + fqcn + " failed", 0, rc);

        File jarFile = new File(tmp.getRoot(), jarName);
        String classEntry = fqcn.replace('.', '/') + ".class";
        File classFile = new File(outDir, classEntry.replace('/', File.separatorChar));
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(jarFile))) {
            jos.putNextEntry(new JarEntry(classEntry));
            jos.write(java.nio.file.Files.readAllBytes(classFile.toPath()));
            jos.closeEntry();

            jos.putNextEntry(new JarEntry(SERVICE_ENTRY));
            jos.write((fqcn + "\n").getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        return jarFile;
    }

    /**
     * Places child JAR service descriptors BEFORE parent descriptors so tests genuinely reproduce
     * a broken external JAR appearing ahead of both built-in and healthy external providers.
     */
    private static final class ChildFirstServiceClassLoader extends URLClassLoader {
        ChildFirstServiceClassLoader(URL[] urls, ClassLoader parent) {
            super(urls, parent);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            if (!SERVICE_ENTRY.equals(name)) {
                return super.getResources(name);
            }
            List<URL> ordered = new ArrayList<URL>();
            Enumeration<URL> local = findResources(name);
            while (local.hasMoreElements()) {
                ordered.add(local.nextElement());
            }
            if (getParent() != null) {
                Enumeration<URL> parentRes = getParent().getResources(name);
                while (parentRes.hasMoreElements()) {
                    ordered.add(parentRes.nextElement());
                }
            }
            return Collections.enumeration(ordered);
        }
    }
}
