package com.general000.griddeck.core.asset;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

import org.apache.logging.log4j.LogManager;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class LangTranslationServiceTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testChunkedUploadAndDiskPersistence() throws Exception {
        File cfgDir = tmp.newFolder("config");
        LangTranslationService svc = new LangTranslationService(LogManager.getLogger("test-lang"));
        AtomicInteger callbackCount = new AtomicInteger(0);
        svc.setOnUpdatedListener(() -> callbackCount.incrementAndGet());
        svc.init(cfgDir);

        String sample = "betterquesting.questline.AAAAAAAAAAAAAAAAAAAAAA.name=由此开始\n"
            + "betterquesting.quest.AAAAAAAAAAAAAAAAAAABug.name=§9§l土豆的三种吃法\n"
            + "gt.recipe.blastfurnace=工业高炉\n"
            + "gt.recipe.assembler=组装机\n";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (GZIPOutputStream gos = new GZIPOutputStream(bos)) {
            gos.write(sample.getBytes(StandardCharsets.UTF_8));
        }
        byte[] gz = bos.toByteArray();
        String fp = LangTranslationService.sha256Hex(gz);

        int half = gz.length / 2;
        byte[] c0 = new byte[half];
        byte[] c1 = new byte[gz.length - half];
        System.arraycopy(gz, 0, c0, 0, c0.length);
        System.arraycopy(gz, half, c1, 0, c1.length);

        assertFalse(svc.receiveChunk("Starshards456", 1, fp, 0, 2, c0));
        assertTrue(svc.receiveChunk("Starshards456", 1, fp, 1, 2, c1));

        assertEquals(1, callbackCount.get());
        assertEquals("由此开始", svc.translate("betterquesting.questline.AAAAAAAAAAAAAAAAAAAAAA.name"));
        assertEquals("§9§l土豆的三种吃法", svc.translate("betterquesting.quest.AAAAAAAAAAAAAAAAAAABug.name"));
        assertEquals("工业高炉", svc.translate("gt.recipe.blastfurnace"));
        assertEquals(fp, svc.getSyncedFingerprint());

        // Reload from persisted griddeck-lang-zh_cn.gz into a brand-new instance
        LangTranslationService reloaded = new LangTranslationService(LogManager.getLogger("test-lang-reload"));
        reloaded.init(cfgDir);
        assertEquals("由此开始", reloaded.translate("betterquesting.questline.AAAAAAAAAAAAAAAAAAAAAA.name"));
        assertEquals("组装机", reloaded.translate("gt.recipe.assembler"));
        assertEquals(fp, reloaded.getSyncedFingerprint());
        assertNotNull(reloaded.translate("gt.recipe.blastfurnace"));
    }

    @Test
    public void testRejectsGzipDecompressionBombExceeding16MiB() throws Exception {
        File cfgDir = tmp.newFolder("config-bomb");
        LangTranslationService svc = new LangTranslationService(LogManager.getLogger("test-lang-bomb"));
        svc.init(cfgDir);

        // Compress ~18 MiB of repeating valid-looking lines into a tiny GZIP bomb (~25 KiB compressed)
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] chunk = "k=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\n"
            .getBytes(StandardCharsets.UTF_8);
        try (GZIPOutputStream gos = new GZIPOutputStream(bos)) {
            int written = 0;
            while (written < 18 * 1024 * 1024) {
                gos.write(chunk);
                written += chunk.length;
            }
        }
        byte[] bombGz = bos.toByteArray();
        assertTrue(bombGz.length < 256 * 1024);
        assertFalse("GZIP decompression bomb (>16 MiB) must be rejected", svc.applyClientBundle(bombGz, "bomb"));
        assertEquals(0, svc.size());
    }
}
