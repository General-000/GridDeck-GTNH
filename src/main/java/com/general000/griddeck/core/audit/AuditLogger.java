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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.Logger;

import com.google.gson.Gson;

/**
 * Unified persistent append-only JSONL audit logger for GridDeck Core and extensions.
 *
 * <p>Uses a bounded asynchronous single-thread daemon writer ({@code LinkedBlockingQueue(2048)}) so
 * {@link #record} never blocks Netty EventLoop or Minecraft main-thread ticks on disk I/O, while
 * preserving an instant-access 250-entry in-memory ring buffer and rotating at 5 MiB (up to 3 backups).
 */
public final class AuditLogger {

    public static final long DEFAULT_MAX_FILE_BYTES = 5L * 1024L * 1024L;
    public static final int DEFAULT_MAX_BACKUPS = 3;
    public static final int RING_CAPACITY = 250;
    public static final int ASYNC_QUEUE_CAPACITY = 2048;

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

    private static final class WriteJob {
        final AuditEntry entry;
        final CountDownLatch flushLatch;
        final boolean poison;

        WriteJob(AuditEntry entry, CountDownLatch flushLatch, boolean poison) {
            this.entry = entry;
            this.flushLatch = flushLatch;
            this.poison = poison;
        }
    }

    private final Logger log;
    private final long maxFileBytes;
    private final int maxBackups;
    private final Deque<AuditEntry> ring = new ArrayDeque<AuditEntry>(RING_CAPACITY);
    private final LinkedBlockingQueue<WriteJob> writeQueue = new LinkedBlockingQueue<WriteJob>(ASYNC_QUEUE_CAPACITY);
    private final AtomicLong droppedCount = new AtomicLong(0L);
    private final Object fileLock = new Object();

    private volatile File auditDir;
    private volatile File auditFile;
    private volatile boolean writerRunning = false;
    private Thread writerThread;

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
        flush();
        this.auditDir = new File(new File(configDir, "griddeck"), "audit");
        if (!this.auditDir.exists()) {
            this.auditDir.mkdirs();
        }
        this.auditFile = new File(this.auditDir, "audit.jsonl");
        loadRecentTail();
        ensureWriterStarted();
    }

    public void record(String category, String actor, String ip, String action,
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

        synchronized (ring) {
            ring.addFirst(entry);
            while (ring.size() > RING_CAPACITY) {
                ring.removeLast();
            }
        }

        if (auditFile == null) {
            return;
        }
        ensureWriterStarted();
        if (!writeQueue.offer(new WriteJob(entry, null, false))) {
            long dropped = droppedCount.incrementAndGet();
            if (log != null && (dropped == 1L || (dropped % 100L) == 0L)) {
                log.warn("[GridDeck] Audit log async queue full ({}); dropped {} entries",
                    Integer.valueOf(ASYNC_QUEUE_CAPACITY), Long.valueOf(dropped));
            }
        }
    }

    public List<Map<String, Object>> recent(int limit, String categoryFilter) {
        int max = limit <= 0 ? 50 : Math.min(limit, RING_CAPACITY);
        String filter = null;
        if (categoryFilter != null) {
            String trimmed = categoryFilter.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty() && !"all".equals(trimmed) && !"*".equals(trimmed)) {
                filter = trimmed;
            }
        }
        synchronized (ring) {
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
    }

    public String getFilePath() {
        File f = auditFile;
        return f != null ? f.getAbsolutePath() : "";
    }

    public long getTotalBytes() {
        flush();
        File main = auditFile;
        if (main == null) {
            return 0L;
        }
        synchronized (fileLock) {
            long total = main.isFile() ? main.length() : 0L;
            for (int i = 1; i <= maxBackups; i++) {
                File backup = backupFile(i);
                if (backup != null && backup.isFile()) {
                    total += backup.length();
                }
            }
            return total;
        }
    }

    public long getDroppedCount() {
        return droppedCount.get();
    }

    /**
     * Waits until all currently queued audit entries have been written to disk (bounded 3s wait).
     */
    public void flush() {
        if (!writerRunning) {
            drainSyncFallback();
            return;
        }
        CountDownLatch latch = new CountDownLatch(1);
        WriteJob barrier = new WriteJob(null, latch, false);
        try {
            if (writeQueue.offer(barrier, 2, TimeUnit.SECONDS)) {
                latch.await(3, TimeUnit.SECONDS);
            } else {
                drainSyncFallback();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Flushes pending audit entries and stops the background writer thread cleanly.
     */
    public synchronized void shutdown() {
        if (!writerRunning) {
            drainSyncFallback();
            return;
        }
        CountDownLatch latch = new CountDownLatch(1);
        WriteJob stop = new WriteJob(null, latch, true);
        try {
            writeQueue.put(stop);
            latch.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        writerRunning = false;
        if (writerThread != null) {
            writerThread.interrupt();
            try {
                writerThread.join(1000L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            writerThread = null;
        }
        drainSyncFallback();
    }

    private synchronized void ensureWriterStarted() {
        if (writerRunning && writerThread != null && writerThread.isAlive()) {
            return;
        }
        writerRunning = true;
        writerThread = new Thread(new Runnable() {
            @Override
            public void run() {
                runWriterLoop();
            }
        }, "GridDeck-AuditWriter");
        writerThread.setDaemon(true);
        writerThread.start();
    }

    private void runWriterLoop() {
        List<WriteJob> batch = new ArrayList<WriteJob>(64);
        while (writerRunning || !writeQueue.isEmpty()) {
            try {
                WriteJob first = writeQueue.poll(500L, TimeUnit.MILLISECONDS);
                if (first == null) {
                    continue;
                }
                batch.clear();
                batch.add(first);
                writeQueue.drainTo(batch, 63);

                boolean stopRequested = false;
                for (int i = 0; i < batch.size(); i++) {
                    WriteJob job = batch.get(i);
                    if (job.entry != null) {
                        appendToFile(job.entry);
                    }
                    if (job.flushLatch != null) {
                        job.flushLatch.countDown();
                    }
                    if (job.poison) {
                        stopRequested = true;
                    }
                }
                if (stopRequested) {
                    writerRunning = false;
                    break;
                }
            } catch (InterruptedException e) {
                if (!writerRunning) {
                    break;
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                if (log != null) {
                    log.warn("[GridDeck] Audit writer loop error", t);
                }
            }
        }
        drainSyncFallback();
    }

    private void drainSyncFallback() {
        WriteJob job;
        while ((job = writeQueue.poll()) != null) {
            if (job.entry != null) {
                appendToFile(job.entry);
            }
            if (job.flushLatch != null) {
                job.flushLatch.countDown();
            }
        }
    }

    private void appendToFile(AuditEntry entry) {
        File target = auditFile;
        File dir = auditDir;
        if (target == null) {
            return;
        }
        synchronized (fileLock) {
            try {
                if (dir != null && !dir.exists()) {
                    dir.mkdirs();
                }
                byte[] lineBytes = (GSON.toJson(entry) + "\n").getBytes(StandardCharsets.UTF_8);
                if (target.isFile() && target.length() > 0L
                    && target.length() + lineBytes.length > maxFileBytes) {
                    rotateFiles();
                }
                try (FileOutputStream fos = new FileOutputStream(target, true)) {
                    fos.write(lineBytes);
                    fos.flush();
                }
            } catch (Exception e) {
                if (log != null) {
                    log.warn("[GridDeck] Failed to write audit log entry", e);
                }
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
        File target = auditFile;
        if (target != null && target.exists()) {
            File first = backupFile(1);
            if (first != null) {
                if (first.exists()) {
                    first.delete();
                }
                target.renameTo(first);
            }
        }
    }

    private File backupFile(int index) {
        File dir = auditDir;
        if (dir == null) {
            return null;
        }
        return new File(dir, "audit.jsonl." + index);
    }

    private void loadRecentTail() {
        synchronized (ring) {
            ring.clear();
        }
        File target = auditFile;
        if (target == null || !target.isFile()) {
            return;
        }
        Deque<AuditEntry> tail = new ArrayDeque<AuditEntry>(RING_CAPACITY);
        try (BufferedReader br = new BufferedReader(
            new InputStreamReader(new FileInputStream(target), StandardCharsets.UTF_8))) {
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
        synchronized (ring) {
            for (AuditEntry e : tail) {
                ring.addFirst(e);
            }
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
