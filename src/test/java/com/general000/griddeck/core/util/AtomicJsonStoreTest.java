package com.general000.griddeck.core.util;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;

/**
 * Unit tests for {@link AtomicJsonStore}, {@link CoreCryptoUtil}, {@link JsonParams}, and {@link ExtReflectUtil}.
 */
public class AtomicJsonStoreTest {

    private File tempDir;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("griddeck-atomic-test").toFile();
    }

    @After
    public void tearDown() {
        deleteRecursive(tempDir);
    }

    @Test
    public void atomicWriteCreatesBackupAndFallsBackOnCorruptionOrMissingPrimary() throws Exception {
        Gson gson = new Gson();
        File target = new File(tempDir, "state.json");

        Map<String, String> v1 = new LinkedHashMap<String, String>();
        v1.put("ver", "1");
        AtomicJsonStore.writeJsonAtomic(target, v1, gson, true);
        assertTrue(target.isFile());
        assertFalse(new File(tempDir, "state.json.tmp").exists());

        Map<String, String> v2 = new LinkedHashMap<String, String>();
        v2.put("ver", "2");
        AtomicJsonStore.writeJsonAtomic(target, v2, gson, true);
        assertTrue(AtomicJsonStore.backupFile(target).isFile());
        assertFalse(new File(tempDir, "state.json.tmp").exists());

        Map<String, String> loaded = AtomicJsonStore.readJsonWithFallback(
            target, new TypeToken<Map<String, String>>() {}.getType(), gson);
        assertEquals("2", loaded.get("ver"));

        // Corrupt primary file -> readJsonWithFallback seamlessly recovers v1 from .bak
        Files.write(target.toPath(), "{corrupt json".getBytes(StandardCharsets.UTF_8));
        Map<String, String> recovered = AtomicJsonStore.readJsonWithFallback(
            target, new TypeToken<Map<String, String>>() {}.getType(), gson);
        assertNotNull(recovered);
        assertEquals("1", recovered.get("ver"));

        // Delete primary file -> readWithFallback returns .bak text
        assertTrue(target.delete());
        String bakText = AtomicJsonStore.readWithFallback(target);
        assertNotNull(bakText);
        assertTrue(bakText.contains("\"1\""));

        // Binary write round-trip
        File bin = new File(tempDir, "icon.png");
        byte[] sample = new byte[] { (byte) 0x89, 0x50, 0x4E, 0x47, 1, 2, 3 };
        AtomicJsonStore.writeBytesAtomic(bin, sample);
        assertArrayEquals(sample, AtomicJsonStore.readBytesWithFallback(bin));
    }

    @Test
    public void coreCryptoUtilValidatesJsonDepthAndHashing() {
        assertEquals(64, CoreCryptoUtil.sha256Hex("hello").length());
        assertEquals(20, CoreCryptoUtil.sha256Short("hello".getBytes(StandardCharsets.UTF_8)).length());
        assertTrue(CoreCryptoUtil.constantTimeEquals("abc123", "abc123"));
        assertFalse(CoreCryptoUtil.constantTimeEquals("abc123", "abc124"));
        assertFalse(CoreCryptoUtil.constantTimeEquals(null, "abc"));

        CoreCryptoUtil.validateJsonDepth("{\"a\":{\"b\":[1,2,3]}}", 32);

        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 40; i++) deep.append('[');
        deep.append('1');
        for (int i = 0; i < 40; i++) deep.append(']');
        try {
            CoreCryptoUtil.validateJsonDepth(deep.toString(), 32);
            fail("Expected depth > 32 to be rejected");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("32"));
        }
    }

    @Test
    public void jsonParamsSafelyHandlesNonPrimitiveAdversarialValues() {
        JsonObject obj = new JsonParser().parse(
            "{\"strObj\":{},\"arrInt\":[1,2],\"badNum\":\"NaN\",\"okInt\":42,\"okBool\":\"true\",\"okStr\":\"hi\"}")
            .getAsJsonObject();

        // Must never throw UnsupportedOperationException or NumberFormatException
        assertNull(JsonParams.str(obj, "strObj"));
        assertEquals("fallback", JsonParams.strOrDefault(obj, "strObj", "fallback"));
        assertEquals(7, JsonParams.intVal(obj, "arrInt", 7));
        assertNull(JsonParams.optInt(obj, "arrInt"));
        assertNull(JsonParams.optDouble(obj, "badNum"));
        assertEquals(1.5D, JsonParams.doubleVal(obj, "badNum", 1.5D), 0.0001D);
        assertFalse(JsonParams.boolVal(obj, "strObj", false));

        assertEquals("hi", JsonParams.str(obj, "okStr"));
        assertEquals(42, JsonParams.intVal(obj, "okInt", 0));
        assertTrue(JsonParams.boolVal(obj, "okBool", false));
    }

    @Test
    public void extReflectUtilWalksSuperclassesAndCachesMisses() throws Exception {
        ExtReflectUtil.clearCache();
        assertNotNull(ExtReflectUtil.findField(SubDummy.class, "baseSecret"));
        assertNull(ExtReflectUtil.findField(SubDummy.class, "nonExistentField"));
        assertNotNull(ExtReflectUtil.findMethodAny(SubDummy.class, "missing", "baseMethod"));
        assertEquals(String.class, ExtReflectUtil.loadClass("java.lang.String"));
        assertNull(ExtReflectUtil.loadClass("com.example.DefinitelyDoesNotExist"));
    }

    private static class BaseDummy {
        @SuppressWarnings("unused")
        private final int baseSecret = 99;

        @SuppressWarnings("unused")
        private String baseMethod() {
            return "ok";
        }
    }

    private static final class SubDummy extends BaseDummy {}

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
