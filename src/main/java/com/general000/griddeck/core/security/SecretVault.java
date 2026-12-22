package com.general000.griddeck.core.security;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.apache.logging.log4j.Logger;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

/**
 * Server-side AES-256-GCM secret vault persisted under {@code config/griddeck/}.
 * Stores API keys, Webhook URLs, and future Bot secrets strictly encrypted at rest;
 * public inspection APIs only expose presence and last-4-character masked previews.
 */
public final class SecretVault {

    private static final int KEY_BYTES = 32; // AES-256
    private static final int IV_BYTES = 12;  // GCM standard nonce
    private static final int TAG_BITS = 128;
    private static final SecureRandom RNG = new SecureRandom();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static final class StoredSecret {
        public String ivB64;
        public String cipherB64;
        public String masked;
        public long updatedAt;
    }

    private final Logger log;
    private final Map<String, StoredSecret> entries = new ConcurrentHashMap<String, StoredSecret>();
    private File keyFile;
    private File vaultFile;
    private byte[] masterKey;

    public SecretVault(Logger log) {
        this.log = log;
    }

    public synchronized void init(File configDir) {
        File gdDir = new File(configDir, "griddeck");
        if (!gdDir.exists()) {
            gdDir.mkdirs();
        }
        this.keyFile = new File(gdDir, "secrets.master.key");
        this.vaultFile = new File(gdDir, "secrets.vault.json");
        loadOrCreateMasterKey();
        loadVault();
    }

    public synchronized void putSecret(String key, String plaintext) {
        if (key == null || key.trim().isEmpty()) {
            throw new IllegalArgumentException("Secret key cannot be empty");
        }
        if (plaintext == null || plaintext.trim().isEmpty()) {
            deleteSecret(key);
            return;
        }
        ensureKeyReady();
        String cleanKey = key.trim();
        String cleanVal = plaintext.trim();
        try {
            byte[] iv = new byte[IV_BYTES];
            RNG.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(masterKey, "AES"), new GCMParameterSpec(TAG_BITS, iv));
            byte[] encrypted = cipher.doFinal(cleanVal.getBytes(StandardCharsets.UTF_8));

            StoredSecret rec = new StoredSecret();
            rec.ivB64 = Base64.getEncoder().encodeToString(iv);
            rec.cipherB64 = Base64.getEncoder().encodeToString(encrypted);
            rec.masked = maskSecret(cleanVal);
            rec.updatedAt = System.currentTimeMillis();
            entries.put(cleanKey, rec);
            saveVault();
        } catch (Exception e) {
            throw new RuntimeException("Failed to encrypt secret '" + cleanKey + "'", e);
        }
    }

    public synchronized String getSecret(String key) {
        if (key == null || key.trim().isEmpty()) {
            return null;
        }
        StoredSecret rec = entries.get(key.trim());
        if (rec == null || rec.ivB64 == null || rec.cipherB64 == null) {
            return null;
        }
        ensureKeyReady();
        try {
            byte[] iv = Base64.getDecoder().decode(rec.ivB64);
            byte[] ct = Base64.getDecoder().decode(rec.cipherB64);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(masterKey, "AES"), new GCMParameterSpec(TAG_BITS, iv));
            byte[] plain = cipher.doFinal(ct);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception e) {
            if (log != null) {
                log.warn("[GridDeck] Failed to decrypt secret '{}': {}", key, e.getMessage());
            }
            return null;
        }
    }

    public synchronized boolean deleteSecret(String key) {
        if (key == null || key.trim().isEmpty()) {
            return false;
        }
        boolean removed = entries.remove(key.trim()) != null;
        if (removed) {
            saveVault();
        }
        return removed;
    }

    public boolean hasSecret(String key) {
        return key != null && entries.containsKey(key.trim());
    }

    public String getMasked(String key) {
        if (key == null || key.trim().isEmpty()) {
            return "";
        }
        StoredSecret rec = entries.get(key.trim());
        return rec != null && rec.masked != null ? rec.masked : "";
    }

    public List<Map<String, Object>> listMaskedMetadata() {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (Map.Entry<String, StoredSecret> e : entries.entrySet()) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("key", e.getKey());
            m.put("configured", Boolean.TRUE);
            m.put("masked", e.getValue().masked);
            m.put("updatedAt", Long.valueOf(e.getValue().updatedAt));
            out.add(m);
        }
        return out;
    }

    public int count() {
        return entries.size();
    }

    public static String maskSecret(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        if (value.length() <= 4) {
            return "••••";
        }
        return "••••" + value.substring(value.length() - 4);
    }

    private void ensureKeyReady() {
        if (masterKey == null || masterKey.length != KEY_BYTES) {
            masterKey = new byte[KEY_BYTES];
            RNG.nextBytes(masterKey);
        }
    }

    private void loadOrCreateMasterKey() {
        if (keyFile != null && keyFile.isFile()) {
            try (FileInputStream fis = new FileInputStream(keyFile)) {
                byte[] raw = new byte[(int) keyFile.length()];
                int off = 0;
                while (off < raw.length) {
                    int n = fis.read(raw, off, raw.length - off);
                    if (n < 0) break;
                    off += n;
                }
                String b64 = new String(raw, StandardCharsets.UTF_8).trim();
                byte[] decoded = Base64.getDecoder().decode(b64);
                if (decoded.length == KEY_BYTES) {
                    masterKey = decoded;
                    return;
                }
            } catch (Exception e) {
                if (log != null) {
                    log.warn("[GridDeck] Failed to load secret master key, regenerating", e);
                }
            }
        }
        masterKey = new byte[KEY_BYTES];
        RNG.nextBytes(masterKey);
        if (keyFile != null) {
            try {
                try (OutputStreamWriter w = new OutputStreamWriter(
                    new FileOutputStream(keyFile), StandardCharsets.UTF_8)) {
                    w.write(Base64.getEncoder().encodeToString(masterKey));
                }
                // Best-effort owner-only permissions on POSIX/Windows
                keyFile.setReadable(false, false);
                keyFile.setReadable(true, true);
                keyFile.setWritable(false, false);
                keyFile.setWritable(true, true);
            } catch (Exception e) {
                if (log != null) {
                    log.warn("[GridDeck] Failed to persist secret master key", e);
                }
            }
        }
    }

    private void loadVault() {
        entries.clear();
        if (vaultFile == null || !vaultFile.isFile()) {
            return;
        }
        try (InputStreamReader r = new InputStreamReader(new FileInputStream(vaultFile), StandardCharsets.UTF_8)) {
            Map<String, StoredSecret> loaded = GSON.fromJson(
                r, new TypeToken<Map<String, StoredSecret>>() {}.getType());
            if (loaded != null) {
                entries.putAll(loaded);
            }
        } catch (Exception e) {
            if (log != null) {
                log.warn("[GridDeck] Failed to load secret vault", e);
            }
        }
    }

    private void saveVault() {
        if (vaultFile == null) {
            return;
        }
        try {
            File parent = vaultFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            try (OutputStreamWriter w = new OutputStreamWriter(
                new FileOutputStream(vaultFile), StandardCharsets.UTF_8)) {
                GSON.toJson(new LinkedHashMap<String, StoredSecret>(entries), w);
            }
        } catch (Exception e) {
            if (log != null) {
                log.warn("[GridDeck] Failed to save secret vault", e);
            }
        }
    }
}
