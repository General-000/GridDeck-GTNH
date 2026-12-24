package com.general000.griddeck.core.security;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Security tests for {@link SecretVault}:
 * - Fail-closed on corrupt/unreadable existing secrets.master.key (NEVER overwrites key file!)
 * - GRIDDECK_MASTER_KEY environment variable priority and validation
 * - Atomic vault write/reload persistence
 */
public class SecretVaultTest {

    private Logger log;
    private File tempDir;

    @Before
    public void setUp() throws Exception {
        log = LogManager.getLogger("SecretVaultTest");
        tempDir = Files.createTempDirectory("griddeck-vault-test").toFile();
    }

    @After
    public void tearDown() {
        deleteRecursive(tempDir);
    }

    @Test
    public void failsClosedOnCorruptMasterKeyWithoutOverwritingDiskFile() throws Exception {
        File gdDir = new File(tempDir, "griddeck");
        assertTrue(gdDir.mkdirs());
        File keyFile = new File(gdDir, "secrets.master.key");
        byte[] corruptContent = "NOT-A-VALID-32-BYTE-KEY!!!".getBytes(StandardCharsets.UTF_8);
        Files.write(keyFile.toPath(), corruptContent);

        SecretVault vault = new SecretVault(log, () -> null);
        vault.init(tempDir);

        assertTrue("Vault MUST fail closed on corrupt existing master key", vault.isLocked());
        assertNull(vault.getSecret("any.key"));
        assertFalse(vault.hasSecret("any.key"));

        try {
            vault.putSecret("ai.key", "sk-123456");
            fail("Expected IllegalStateException on write while vault is locked");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("locked"));
        }

        try {
            vault.deleteSecret("ai.key");
            fail("Expected IllegalStateException on delete while vault is locked");
        } catch (IllegalStateException expected) {}

        // Critical invariant: existing key file on disk MUST NOT be overwritten!
        assertArrayEquals(corruptContent, Files.readAllBytes(keyFile.toPath()));
    }

    @Test
    public void honorsGridDeckMasterKeyEnvironmentVariableOverDisk() throws Exception {
        byte[] rawKey = new byte[32];
        for (int i = 0; i < 32; i++) rawKey[i] = (byte) (i + 1);
        final String b64Key = Base64.getEncoder().encodeToString(rawKey);

        SecretVault vault = new SecretVault(log, () -> b64Key);
        vault.init(tempDir);
        assertFalse(vault.isLocked());

        // Must not create disk key file when env var supplies key
        File diskKey = new File(new File(tempDir, "griddeck"), "secrets.master.key");
        assertFalse(diskKey.exists());

        vault.putSecret("webhook.discord", "https://discord.com/api/webhooks/123456/secret");
        assertEquals("https://discord.com/api/webhooks/123456/secret", vault.getSecret("webhook.discord"));

        // Reload with same env key decrypts cleanly
        SecretVault reloaded = new SecretVault(log, () -> b64Key);
        reloaded.init(tempDir);
        assertEquals("https://discord.com/api/webhooks/123456/secret", reloaded.getSecret("webhook.discord"));

        // Invalid env var length fails closed rather than generating a key
        SecretVault badEnv = new SecretVault(log, () -> Base64.getEncoder().encodeToString(new byte[16]));
        badEnv.init(tempDir);
        assertTrue(badEnv.isLocked());
        assertNull(badEnv.getSecret("webhook.discord"));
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
