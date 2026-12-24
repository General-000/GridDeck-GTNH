package com.general000.griddeck.core.util;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.Gson;

/**
 * Crash-safe atomic file persistence for GridDeck Core and extensions.
 *
 * <p>Writes to a sibling {@code <name>.tmp}, flushes and fsyncs via {@link java.io.FileDescriptor#sync()},
 * optionally copies the existing file to {@code <name>.bak}, and atomically replaces the target via
 * {@link Files#move} with {@code REPLACE_EXISTING} (falling back to non-atomic move only when the
 * underlying filesystem does not support {@code ATOMIC_MOVE}). Never deletes the target file before moving.
 */
public final class AtomicJsonStore {

    private static final Logger LOG = LogManager.getLogger(AtomicJsonStore.class);
    private static final ConcurrentHashMap<String, Object> PATH_LOCKS = new ConcurrentHashMap<String, Object>();

    private AtomicJsonStore() {}

    /**
     * Atomically writes a UTF-8 JSON representation of {@code data} to {@code target}, creating a {@code .bak} backup.
     */
    public static void writeJsonAtomic(File target, Object data, Gson gson) throws IOException {
        writeJsonAtomic(target, data, gson, true);
    }

    /**
     * Atomically writes a UTF-8 JSON representation of {@code data} to {@code target}.
     */
    public static void writeJsonAtomic(File target, Object data, Gson gson, boolean createBackup) throws IOException {
        if (gson == null) {
            throw new IllegalArgumentException("gson cannot be null");
        }
        writeStringAtomic(target, gson.toJson(data), createBackup);
    }

    /**
     * Atomically writes UTF-8 text to {@code target}, creating a {@code .bak} backup when target exists.
     */
    public static void writeStringAtomic(File target, String content) throws IOException {
        writeStringAtomic(target, content, true);
    }

    /**
     * Atomically writes UTF-8 text to {@code target}.
     */
    public static void writeStringAtomic(File target, String content, boolean createBackup) throws IOException {
        byte[] bytes = (content == null ? "" : content).getBytes(StandardCharsets.UTF_8);
        writeBytesAtomic(target, bytes, createBackup);
    }

    /**
     * Atomically writes raw bytes to {@code target} without creating a {@code .bak} backup.
     */
    public static void writeBytesAtomic(File target, byte[] bytes) throws IOException {
        writeBytesAtomic(target, bytes, false);
    }

    /**
     * Atomically writes raw bytes to {@code target} via sibling {@code <name>.tmp} + fsync + {@code Files.move}.
     */
    public static void writeBytesAtomic(File target, byte[] bytes, boolean createBackup) throws IOException {
        if (target == null) {
            throw new IllegalArgumentException("target file cannot be null");
        }
        byte[] payload = bytes == null ? new byte[0] : bytes;
        File absTarget = target.getAbsoluteFile();
        Object lock = lockFor(absTarget);
        synchronized (lock) {
            File parent = absTarget.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory()) {
                throw new IOException("Failed to create parent directory: " + parent);
            }
            File tmp = new File(parent, absTarget.getName() + ".tmp");
            boolean moved = false;
            try {
                FileOutputStream fos = new FileOutputStream(tmp);
                try {
                    fos.write(payload);
                    fos.flush();
                    try {
                        fos.getFD().sync();
                    } catch (IOException syncErr) {
                        // Safe to continue: some virtual filesystems / RAM disks do not support fsync.
                        LOG.debug("[GridDeck/Store] fsync unsupported for {}: {}", tmp.getName(), syncErr.getMessage());
                    }
                } finally {
                    fos.close();
                }

                if (createBackup && absTarget.isFile()) {
                    File bak = backupFile(absTarget);
                    try {
                        Files.copy(absTarget.toPath(), bak.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException backupErr) {
                        // Proceed with atomic move of the new tmp file; old backup (if any) remains untouched.
                        LOG.warn("[GridDeck/Store] Best-effort backup copy failed for {}: {}",
                            absTarget.getName(), backupErr.getMessage());
                    }
                }

                try {
                    Files.move(
                        tmp.toPath(),
                        absTarget.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp.toPath(), absTarget.toPath(), StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException moveErr) {
                    // On Windows, ATOMIC_MOVE can occasionally fail with AccessDeniedException while AV scans;
                    // retry once with standard REPLACE_EXISTING without deleting the target first.
                    Files.move(tmp.toPath(), absTarget.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
                moved = true;
            } finally {
                if (!moved && tmp.exists()) {
                    tmp.delete();
                }
            }
        }
    }

    /**
     * Reads UTF-8 text from {@code target}, falling back to {@code <name>.bak} if {@code target}
     * is missing or unreadable. Returns {@code null} if neither file exists.
     */
    public static String readWithFallback(File target) throws IOException {
        byte[] bytes = readBytesWithFallback(target);
        return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
    }

    /**
     * Reads raw bytes from {@code target}, falling back to {@code <name>.bak} if {@code target}
     * is missing or unreadable. Returns {@code null} if neither file exists.
     */
    public static byte[] readBytesWithFallback(File target) throws IOException {
        if (target == null) {
            return null;
        }
        File absTarget = target.getAbsoluteFile();
        IOException primaryErr = null;
        if (absTarget.isFile()) {
            try {
                return Files.readAllBytes(absTarget.toPath());
            } catch (IOException e) {
                primaryErr = e;
            }
        }
        File bak = backupFile(absTarget);
        if (bak.isFile()) {
            return Files.readAllBytes(bak.toPath());
        }
        if (primaryErr != null) {
            throw primaryErr;
        }
        return null;
    }

    /**
     * Parses JSON from {@code target}, automatically falling back to {@code <name>.bak} if the primary
     * file is missing, unreadable, or contains corrupt JSON.
     */
    public static <T> T readJsonWithFallback(File target, Type type, Gson gson) {
        if (target == null || type == null || gson == null) {
            return null;
        }
        File absTarget = target.getAbsoluteFile();
        if (absTarget.isFile()) {
            try {
                String raw = new String(Files.readAllBytes(absTarget.toPath()), StandardCharsets.UTF_8);
                T parsed = gson.fromJson(raw, type);
                if (parsed != null) {
                    return parsed;
                }
            } catch (Exception primaryErr) {
                LOG.warn("[GridDeck/Store] Primary JSON unreadable for {} ({}); attempting .bak fallback",
                    absTarget.getName(), primaryErr.getMessage());
            }
        }
        File bak = backupFile(absTarget);
        if (bak.isFile()) {
            try {
                String raw = new String(Files.readAllBytes(bak.toPath()), StandardCharsets.UTF_8);
                return gson.fromJson(raw, type);
            } catch (Exception bakErr) {
                LOG.warn("[GridDeck/Store] Backup JSON unreadable for {}: {}", bak.getName(), bakErr.getMessage());
                return null;
            }
        }
        return null;
    }

    public static File backupFile(File target) {
        return new File(target.getParentFile(), target.getName() + ".bak");
    }

    private static Object lockFor(File absTarget) {
        if (PATH_LOCKS.size() > 1024) {
            PATH_LOCKS.clear();
        }
        String key = absTarget.getPath();
        Object existing = PATH_LOCKS.get(key);
        if (existing != null) {
            return existing;
        }
        Object created = new Object();
        Object raced = PATH_LOCKS.putIfAbsent(key, created);
        return raced != null ? raced : created;
    }
}
