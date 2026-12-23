package com.general000.griddeck.core.audit;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.apache.logging.log4j.Logger;

import com.google.gson.Gson;

/**
 * Unified persistent append-only JSONL audit logger for GridDeck Core and extensions.
 * Persists events to {@code <configDir>/griddeck/audit/audit.jsonl} with automatic size rotation
 * (default 5 MiB per file, up to 3 rotated backups {@code .1}, {@code .2}, {@code .3}) and retains
 * a bounded 250-entry in-memory ring buffer for instant OP inspection.
 */
public final class AuditLogger {

    public static final long DEFAULT_MAX_FILE_BYTES = 5L * 1024L * 1024L;
    public static final int DEFAULT_MAX_BACKUPS = 3;
    public static final int RING_CAPACITY = 250;

    private static final Gson GSON = new Gson();

    public static final class AuditEntry {
        public long ts;
        public String category;
        public String actor;
        public String ip;
        public String action;
        public String target;
        public String details;
        public boolean ok;

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("ts", Long.valueOf(ts));
            m.put("category", category);
            m.put("actor", actor);
            m.put("ip", ip);
            m.put("action", action);
            m.put("target", target);
            m.put("details", details);
            m.put("ok", Boolean.valueOf(ok));
            return m;
        }
    }

    private final Logger log;
    private final long maxFileBytes;
    private final int maxBackups;
    private final Deque<AuditEntry> ring = new ArrayDeque<AuditEntry>(RING_CAPACITY);

    private File auditDir;
    private File auditFile;

    public AuditLogger(Logger log) {
        this(log, DEFAULT_MAX_FILE_BYTES, DEFAULT_MAX_BACKUPS);
    }

    public AuditLogger(Logger log, long maxFileBytes, int maxBackups) {
        this.log = log;
        this.maxFileBytes = Math.max(256L, maxFileBytes);
        this.maxBackups = Math.max(1, Math.min(20, maxBackups));
    }

    public synchronized void init(File configDir) {
        if (configDir == null) {
            return;
        }
        this.auditDir = new File(new File(configDir, "griddeck"), "audit");
        if (!this.auditDir.exists()) {
            this.auditDir.mkdirs();
        }
        this.auditFile = new File(this.auditDir, "audit.jsonl");
        loadRecentTail();
    }

    public synchronized void record(String category, String actor, String ip, String action,
        String target, String details, boolean ok) {
        AuditEntry entry = new AuditEntry();
        entry.ts = System.currentTimeMillis();
        entry.category = sanitizeCategory(category);
        entry.actor = sanitizeField(actor, "system", 64);
        entry.ip = sanitizeField(ip, "", 64);
        entry.action = sanitizeField(action, "unknown", 96);
        entry.target = sanitizeField(target, "", 160);
        entry.details = sanitizeField(details, "", 512);
        entry.ok = ok;

        ring.addFirst(entry);
        while (ring.size() > RING_CAPACITY) {
            ring.removeLast();
        }

        appendToFile(entry);
    }

    public synchronized List<Map<String, Object>> recent(int limit, String categoryFilter) {
        int max = limit <= 0 ? 50 : Math.min(limit, RING_CAPACITY);
        String filter = null;
        if (categoryFilter != null) {
            String trimmed = categoryFilter.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty() && !"all".equals(trimmed) && !"*".equals(trimmed)) {
                filter = trimmed;
            }
        }
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>(Math.min(max, ring.size()));
        for (AuditEntry e : ring) {
            if (filter != null && !filter.equals(e.category)) {
                continue;
            }
            out.add(e.toMap());
            if (out.size() >= max) {
                break;
            }
        }
        return out;
    }

    public synchronized String getFilePath() {
        return auditFile != null ? auditFile.getAbsolutePath() : "";
    }

    public synchronized long getTotalBytes() {
        if (auditFile == null) {
            return 0L;
        }
        long total = auditFile.isFile() ? auditFile.length() : 0L;
        for (int i = 1; i <= maxBackups; i++) {
            File backup = backupFile(i);
            if (backup != null && backup.isFile()) {
                total += backup.length();
            }
        }
        return total;
    }

    private void appendToFile(AuditEntry entry) {
        if (auditFile == null) {
            return;
        }
        try {
            if (auditDir != null && !auditDir.exists()) {
                auditDir.mkdirs();
            }
            byte[] lineBytes = (GSON.toJson(entry) + "\n").getBytes(StandardCharsets.UTF_8);
            if (auditFile.isFile() && auditFile.length() > 0L
                && auditFile.length() + lineBytes.length > maxFileBytes) {
                rotateFiles();
            }
            try (FileOutputStream fos = new FileOutputStream(auditFile, true)) {
                fos.write(lineBytes);
                fos.flush();
            }
        } catch (Exception e) {
            if (log != null) {
                log.warn("[GridDeck] Failed to write audit log entry", e);
            }
        }
    }

    private void rotateFiles() {
        File oldest = backupFile(maxBackups);
        if (oldest != null && oldest.exists()) {
            oldest.delete();
        }
        for (int i = maxBackups - 1; i >= 1; i--) {
            File src = backupFile(i);
            File dst = backupFile(i + 1);
            if (src != null && src.exists() && dst != null) {
                if (dst.exists()) {
                    dst.delete();
                }
                src.renameTo(dst);
            }
        }
        if (auditFile != null && auditFile.exists()) {
            File first = backupFile(1);
            if (first != null) {
                if (first.exists()) {
                    first.delete();
                }
                auditFile.renameTo(first);
            }
        }
    }

    private File backupFile(int index) {
        if (auditDir == null) {
            return null;
        }
        return new File(auditDir, "audit.jsonl." + index);
    }

    private void loadRecentTail() {
        ring.clear();
        if (auditFile == null || !auditFile.isFile()) {
            return;
        }
        Deque<AuditEntry> tail = new ArrayDeque<AuditEntry>(RING_CAPACITY);
        try (BufferedReader br = new BufferedReader(
            new InputStreamReader(new FileInputStream(auditFile), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                try {
                    AuditEntry parsed = GSON.fromJson(trimmed, AuditEntry.class);
                    if (parsed != null) {
                        tail.addLast(parsed);
                        while (tail.size() > RING_CAPACITY) {
                            tail.removeFirst();
                        }
                    }
                } catch (Exception ignored) {
                    // Ignore malformed line so startup never fails
                }
            }
        } catch (Exception e) {
            if (log != null) {
                log.debug("[GridDeck] Failed to load existing audit.jsonl tail", e);
            }
        }
        for (AuditEntry e : tail) {
            ring.addFirst(e);
        }
    }

    private static String sanitizeCategory(String raw) {
        if (raw == null) {
            return "ext";
        }
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        if (clean.isEmpty()) {
            return "ext";
        }
        return clean.length() > 32 ? clean.substring(0, 32) : clean;
    }

    private static String sanitizeField(String raw, String fallback, int maxLen) {
        if (raw == null) {
            return fallback;
        }
        String clean = raw.replace('\r', ' ').replace('\n', ' ').trim();
        if (clean.isEmpty()) {
            return fallback;
        }
        return clean.length() > maxLen ? clean.substring(0, maxLen) : clean;
    }
}
