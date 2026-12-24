package com.general000.griddeck.core.security;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.util.AtomicJsonStore;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

/**
 * Server-side AES-256-GCM secret vault persisted under {@code config/griddeck/}.
 *
 * <p>Security properties:
 * <ul>
 *   <li>{@code GRIDDECK_MASTER_KEY} environment variable (Base64-encoded 32-byte AES-256 key)
 *       takes priority over disk key file.</li>
 *   <li>Fail-closed on corrupt/unreadable existing {@code secrets.master.key}: NEVER overwrites
 *       an existing key file; locks the vault ({@link #isLocked()}) so reads return {@code null}
 *       and writes throw {@link IllegalStateException}.</li>
 *   <li>Applies owner-only POSIX ({@code rw-------}) or Windows ACL permissions on creation and
 *       persists {@code secrets.vault.json} atomically via {@link AtomicJsonStore}.</li>
 * </ul>
 */
public final class SecretVault {

    public static final String ENV_MASTER_KEY = "GRIDDECK_MASTER_KEY";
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
    private final Supplier<String> envKeySupplier;
    private final Map<String, StoredSecret> entries = new ConcurrentHashMap<String, StoredSecret>();
    private File keyFile;
    private File vaultFile;
    private byte[] masterKey;
    private volatile boolean vaultLockedError = false;
    private volatile String lockReason = "";

    public SecretVault(Logger log) {
        this(log, new Supplier<String>() {
            @Override
            public String get() {
                return System.getenv(ENV_MASTER_KEY);
            }
        });
    }

    /** Constructor allowing deterministic unit-test injection of {@code GRIDDECK_MASTER_KEY}. */
    public SecretVault(Logger log, Supplier<String> envKeySupplier) {
        this.log = log;
        this.envKeySupplier = envKeySupplier != null ? envKeySupplier : new Supplier<String>() {
            @Override
            public String get() {
                return System.getenv(ENV_MASTER_KEY);
            }
        };
    }

    public boolean isLocked() {
        return vaultLockedError;
    }

    public String getLockReason() {
        return lockReason;
    }

    public synchronized void init(File configDir) {
        vaultLockedError = false;
        lockReason = "";
        masterKey = null;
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
        if (vaultLockedError) {
            throw new IllegalStateException("SecretVault is locked: " + lockReason);
        }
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
        } catch (IllegalStateException ise) {
            throw ise;
        } catch (Exception e) {
            throw new RuntimeException("Failed to encrypt secret '" + cleanKey + "'", e);
        }
    }

    public synchronized String getSecret(String key) {
        if (vaultLockedError) {
            return null;
        }
        if (key == null || key.trim().isEmpty()) {
            return null;
        }
        StoredSecret rec = entries.get(key.trim());
        if (rec == null || rec.ivB64 == null || rec.cipherB64 == null) {
            return null;
        }
        if (masterKey == null || masterKey.length != KEY_BYTES) {
            return null;
        }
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
        if (vaultLockedError) {
            throw new IllegalStateException("SecretVault is locked: " + lockReason);
        }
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
        return !vaultLockedError && key != null && entries.containsKey(key.trim());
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
        if (vaultLockedError) {
            throw new IllegalStateException("SecretVault is locked: " + lockReason);
        }
        if (masterKey == null || masterKey.length != KEY_BYTES) {
            masterKey = new byte[KEY_BYTES];
            RNG.nextBytes(masterKey);
        }
    }

    private void loadOrCreateMasterKey() {
        // 1. Environment variable GRIDDECK_MASTER_KEY takes top priority
        String envRaw = null;
        try {
            envRaw = envKeySupplier.get();
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        if (envRaw != null && !envRaw.trim().isEmpty()) {
            try {
                byte[] decoded = Base64.getDecoder().decode(envRaw.trim());
                if (decoded.length != KEY_BYTES) {
                    lockVault("GRIDDECK_MASTER_KEY must decode to exactly 32 bytes (got " + decoded.length + ")");
                    return;
                }
                masterKey = decoded;
                return;
            } catch (Exception e) {
                lockVault("Invalid Base64 in GRIDDECK_MASTER_KEY: " + e.getMessage());
                return;
            }
        }

        // 2. Existing key file on disk -> FAIL CLOSED if unreadable/corrupt (NEVER overwrite!)
        if (keyFile != null && keyFile.exists()) {
            try {
                byte[] raw = Files.readAllBytes(keyFile.toPath());
                String b64 = new String(raw, StandardCharsets.UTF_8).trim();
                byte[] decoded = Base64.getDecoder().decode(b64);
                if (decoded.length != KEY_BYTES) {
                    lockVault("Existing secrets.master.key has invalid key length (" + decoded.length
                        + " bytes); refusing to overwrite");
                    return;
                }
                masterKey = decoded;
                return;
            } catch (Exception e) {
                lockVault("Existing secrets.master.key could not be read or decoded (" + e.getMessage()
                    + "); refusing to overwrite");
                return;
            }
        }

        // 3. First-time creation
        byte[] freshKey = new byte[KEY_BYTES];
        RNG.nextBytes(freshKey);
        masterKey = freshKey;
        if (keyFile != null) {
            try {
                String encoded = Base64.getEncoder().encodeToString(freshKey);
                AtomicJsonStore.writeBytesAtomic(keyFile, encoded.getBytes(StandardCharsets.UTF_8), false);
                applyOwnerOnlyPermissions(keyFile);
            } catch (Exception e) {
                if (log != null) {
                    log.warn("[GridDeck] Failed to persist secret master key", e);
                }
            }
        }
    }

    private void lockVault(String reason) {
        this.vaultLockedError = true;
        this.lockReason = reason == null ? "master key error" : reason;
        this.masterKey = null;
        if (log != null) {
            log.error("[GridDeck] SecretVault FAIL-CLOSED: {}", this.lockReason);
        }
    }

    private static void applyOwnerOnlyPermissions(File file) {
        Path path = file.toPath();
        // POSIX rw-------
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
            return;
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX filesystem (e.g. Windows)
        } catch (Exception ignored) {
            // Best-effort fallback below
        }

        // Windows ACL owner-only best effort
        try {
            AclFileAttributeView aclView = Files.getFileAttributeView(path, AclFileAttributeView.class);
            if (aclView != null) {
                UserPrincipal owner = aclView.getOwner();
                if (owner != null) {
                    AclEntry entry = AclEntry.newBuilder()
                        .setType(AclEntryType.ALLOW)
                        .setPrincipal(owner)
                        .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                        .build();
                    aclView.setAcl(Collections.singletonList(entry));
                    return;
                }
            }
        } catch (Exception ignored) {
            // Fallback to java.io.File flags
        }

        file.setReadable(false, false);
        file.setReadable(true, true);
        file.setWritable(false, false);
        file.setWritable(true, true);
    }

    private void loadVault() {
        entries.clear();
        if (vaultFile == null) {
            return;
        }
        try {
            Map<String, StoredSecret> loaded = AtomicJsonStore.readJsonWithFallback(
                vaultFile,
                new TypeToken<Map<String, StoredSecret>>() {}.getType(),
                GSON);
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
            AtomicJsonStore.writeJsonAtomic(
                vaultFile,
                new LinkedHashMap<String, StoredSecret>(entries),
                GSON,
                true);
        } catch (Exception e) {
            if (log != null) {
                log.warn("[GridDeck] Failed to save secret vault", e);
            }
        }
    }
}
