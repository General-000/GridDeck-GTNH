package com.general000.griddeck.core.audit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Unit tests for async {@link AuditLogger}:
 * JSONL persistence, bounded async queue flush/shutdown, append-only reload,
 * size rotation (.1/.2/.3), and category/limit filtering.
 */
public class AuditLoggerTest {

    private Logger log;
    private File tempDir;

    @Before
    public void setUp() throws Exception {
        log = LogManager.getLogger("AuditLoggerTest");
        tempDir = Files.createTempDirectory("griddeck-audit-test").toFile();
    }

    @After
    public void tearDown() {
        deleteRecursive(tempDir);
    }

    @Test
    public void writesJsonlAndPersistsAcrossReloadAndFiltersByCategory() throws Exception {
        AuditLogger logger = new AuditLogger(log);
        logger.init(tempDir);
        try {
            logger.record("auth", "Alice", "127.0.0.1", "login.code", "Alice", "role=OP", true);
            logger.record("admin", "Alice", "127.0.0.1", "ext.enable", "rts", "persist=true", true);
            logger.record("auth", "Mallory", "192.168.1.99", "login.password", "Mallory", "bad password", false);
            logger.record("console", "Alice", "", "console.exec", "forge tps", "durationMs=4", true);
            logger.flush();

            File auditFile = new File(logger.getFilePath());
            assertTrue(auditFile.isFile());
            assertTrue(logger.getTotalBytes() > 0L);

            List<String> lines = readLines(auditFile);
            assertEquals(4, lines.size());
            JsonParser parser = new JsonParser();
            JsonObject first = parser.parse(lines.get(0)).getAsJsonObject();
            assertEquals("auth", first.get("category").getAsString());
            assertEquals("Alice", first.get("actor").getAsString());
            assertTrue(first.get("ok").getAsBoolean());

            List<Map<String, Object>> authOnly = logger.recent(10, "auth");
            assertEquals(2, authOnly.size());
            assertEquals("Mallory", authOnly.get(0).get("actor"));
            assertEquals(Boolean.FALSE, authOnly.get(0).get("ok"));
            assertEquals("Alice", authOnly.get(1).get("actor"));

            List<Map<String, Object>> top2 = logger.recent(2, null);
            assertEquals(2, top2.size());
            assertEquals("console", top2.get(0).get("category"));
            assertEquals("auth", top2.get(1).get("category"));
        } finally {
            logger.shutdown();
        }

        // Reload new AuditLogger instance on same directory -> existing tail restored + append-only
        AuditLogger reloaded = new AuditLogger(log);
        reloaded.init(tempDir);
        try {
            assertEquals(4, reloaded.recent(50, null).size());
            reloaded.record("ae", "Alice", "", "craft.submit", "item:minecraft:iron_ingot@0", "qty=64", true);
            reloaded.flush();
            File auditFile = new File(reloaded.getFilePath());
            assertEquals(5, readLines(auditFile).size());
            assertEquals("ae", reloaded.recent(1, null).get(0).get("category"));
        } finally {
            reloaded.shutdown();
        }
    }

    @Test
    public void rotatesFilesUpToMaxBackups() {
        AuditLogger logger = new AuditLogger(log, 350L, 3);
        logger.init(tempDir);
        try {
            for (int i = 0; i < 30; i++) {
                logger.record("admin", "Admin", "127.0.0.1", "config.update", "core.ops",
                    "iteration=" + i + " padding=0123456789abcdef0123456789abcdef", true);
            }
            logger.flush();

            File auditDir = new File(new File(tempDir, "griddeck"), "audit");
            File mainFile = new File(auditDir, "audit.jsonl");
            File b1 = new File(auditDir, "audit.jsonl.1");
            File b2 = new File(auditDir, "audit.jsonl.2");
            File b3 = new File(auditDir, "audit.jsonl.3");
            File b4 = new File(auditDir, "audit.jsonl.4");

            assertTrue(mainFile.isFile() && mainFile.length() > 0L);
            assertTrue(b1.isFile() && b1.length() > 0L);
            assertTrue(b2.isFile() && b2.length() > 0L);
            assertTrue(b3.isFile() && b3.length() > 0L);
            assertFalse(b4.exists());

            long expectedTotal = mainFile.length() + b1.length() + b2.length() + b3.length();
            assertEquals(expectedTotal, logger.getTotalBytes());
            assertEquals(30, logger.recent(50, null).size());
        } finally {
            logger.shutdown();
        }
    }

    private static List<String> readLines(File file) throws Exception {
        List<String> lines = new ArrayList<String>();
        try (BufferedReader br = new BufferedReader(
            new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                lines.add(line);
            }
        }
        return lines;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursive(c);
                }
            }
        }
        f.delete();
    }
}
