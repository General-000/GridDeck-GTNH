package com.general000.griddeck.ext.ae.service;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.ext.ae.model.AeCpuInfo;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * Pure-Java 14-day (336h) AE2 Crafting CPU history & capacity analytics store.
 * Persists under {@code config/griddeck/ext/ae/cpu-history.json}.
 *
 * <p>Conservative restart invariant: any job still marked {@code "running"} when reloaded from disk
 * is transitioned to {@code "unknown"} (never assumed {@code "completed"}), and analytics responses
 * surface {@code hasUnknown: true} whenever unknown jobs exist in the queried window.</p>
 */
public final class AeCpuHistoryStore {

    public static final int MAX_WINDOW_HOURS = 336; // 14 days
    public static final long RETENTION_MS = 14L * 24L * 3600L * 1000L;
    public static final int MAX_QUERY_JOBS = 500;
    public static final int MAX_QUERY_SNAPSHOTS = 1000;
    public static final int MAX_STORED_JOBS_PER_BRIDGE = 5000;
    public static final int MAX_STORED_SNAPSHOTS_PER_BRIDGE = 20000;
    public static final long DEFAULT_MIN_SNAPSHOT_INTERVAL_MS = 30_000L;
    private static final long SAVE_DEBOUNCE_MS = 60_000L;
    private static final long CANCEL_INTENT_TTL_MS = 20_000L;

    public static final class BusySample {
        public long ts;
        public int busyCpus;
        public int totalCpus;
        public double busyPct;

        public BusySample() {}

        public BusySample(long ts, int busyCpus, int totalCpus, double busyPct) {
            this.ts = ts;
            this.busyCpus = busyCpus;
            this.totalCpus = totalCpus;
            this.busyPct = busyPct;
        }
    }

    public static final class CpuJobRecord {
        public String jobId;
        public String cpuName;
        public int cpuIndex;
        public String outputName;
        public String outputKey;
        public long amount;
        public String status; // running | completed | cancelled | unknown
        public long startedAt;
        public long endedAt;
        public double durationSec;
        public long storageBytes;
        public long lastSeenAt;
    }

    private static final class PersistedState {
        public Map<String, List<BusySample>> snapshots = new LinkedHashMap<String, List<BusySample>>();
        public Map<String, List<CpuJobRecord>> jobs = new LinkedHashMap<String, List<CpuJobRecord>>();
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private final File file;
    private final Logger log;
    private final long minSnapshotIntervalMs;

    private final Map<String, List<BusySample>> snapshotsByBridge = new LinkedHashMap<String, List<BusySample>>();
    private final Map<String, List<CpuJobRecord>> jobsByBridge = new LinkedHashMap<String, List<CpuJobRecord>>();
    // Runtime tracking of currently running jobs: bridgeId -> (cpuSlotKey -> CpuJobRecord)
    private final Map<String, Map<String, CpuJobRecord>> activeJobsByBridge = new HashMap<String, Map<String, CpuJobRecord>>();
    private final Map<String, Double> activeLastElapsedSec = new HashMap<String, Double>();
    // Recent explicit cancel intents: "bridgeId|cpuIndex" -> timestampMs
    private final Map<String, Long> cancelIntents = new HashMap<String, Long>();

    private boolean dirty = false;
    private long lastSaveAtMs = 0L;

    public AeCpuHistoryStore(File dataDir, Logger log) {
        this(dataDir, log, DEFAULT_MIN_SNAPSHOT_INTERVAL_MS);
    }

    public AeCpuHistoryStore(File dataDir, Logger log, long minSnapshotIntervalMs) {
        this.file = dataDir != null ? new File(dataDir, "cpu-history.json") : null;
        this.log = log;
        this.minSnapshotIntervalMs = Math.max(0L, minSnapshotIntervalMs);
        load();
    }

    /**
     * Records an explicit CPU cancel action so the active job transitions to {@code "cancelled"} rather than {@code "completed"}.
     */
    public synchronized void markCancelled(String bridgeId, int cpuIndex, long nowMs) {
        if (bridgeId == null || bridgeId.trim().isEmpty() || cpuIndex < 0) {
            return;
        }
        String cleanBridge = bridgeId.trim();
        cancelIntents.put(cleanBridge + "|" + cpuIndex, Long.valueOf(nowMs));

        Map<String, CpuJobRecord> activeMap = activeJobsByBridge.get(cleanBridge);
        if (activeMap != null) {
            Iterator<Map.Entry<String, CpuJobRecord>> it = activeMap.entrySet().iterator();
            boolean changed = false;
            while (it.hasNext()) {
                Map.Entry<String, CpuJobRecord> entry = it.next();
                CpuJobRecord job = entry.getValue();
                if (job != null && job.cpuIndex == cpuIndex && "running".equals(job.status)) {
                    job.status = "cancelled";
                    job.endedAt = nowMs;
                    job.lastSeenAt = nowMs;
                    job.durationSec = round1(Math.max(0L, nowMs - job.startedAt) / 1000.0D);
                    it.remove();
                    activeLastElapsedSec.remove(cleanBridge + "|" + entry.getKey());
                    changed = true;
                }
            }
            if (changed) {
                dirty = true;
                saveNow(nowMs);
            }
        }
    }

    /**
     * Observes a live CPU snapshot for {@code bridgeId}, updating busy-rate series and job lifecycle transitions.
     */
    public synchronized void observeCpus(String bridgeId, List<AeCpuInfo> cpus, long nowMs) {
        if (bridgeId == null || bridgeId.trim().isEmpty()) {
            return;
        }
        String cleanBridge = bridgeId.trim();
        List<AeCpuInfo> list = cpus != null ? cpus : Collections.<AeCpuInfo>emptyList();

        pruneExpiredLocked(cleanBridge, nowMs);

        int totalCpus = list.size();
        int busyCpus = 0;
        for (AeCpuInfo cpu : list) {
            if (cpu != null && cpu.busy) {
                busyCpus++;
            }
        }
        double busyPct = totalCpus > 0 ? round1((busyCpus * 100.0D) / totalCpus) : 0.0D;

        List<BusySample> samples = getOrCreateSamplesLocked(cleanBridge);
        boolean snapshotAdded = false;
        BusySample lastSample = samples.isEmpty() ? null : samples.get(samples.size() - 1);
        if (lastSample == null
            || lastSample.busyCpus != busyCpus
            || lastSample.totalCpus != totalCpus
            || (nowMs - lastSample.ts) >= minSnapshotIntervalMs) {
            samples.add(new BusySample(nowMs, busyCpus, totalCpus, busyPct));
            trimListHead(samples, MAX_STORED_SNAPSHOTS_PER_BRIDGE);
            snapshotAdded = true;
            dirty = true;
        }

        // Update per-CPU running jobs
        Map<String, CpuJobRecord> activeMap = activeJobsByBridge.get(cleanBridge);
        if (activeMap == null) {
            activeMap = new HashMap<String, CpuJobRecord>();
            activeJobsByBridge.put(cleanBridge, activeMap);
        }

        boolean jobTransitioned = false;
        Set<String> seenCpuKeys = new HashSet<String>();
        for (AeCpuInfo cpu : list) {
            if (cpu == null) continue;
            String cpuName = safeCpuName(cpu.name, cpu.index);
            String cpuKey = cpu.index + ":" + cpuName;
            seenCpuKeys.add(cpuKey);
            String elapsedTrackKey = cleanBridge + "|" + cpuKey;
            CpuJobRecord cur = activeMap.get(cpuKey);

            if (cpu.busy) {
                String outKey = firstNonEmpty(cpu.outputKey, cpu.outputIconKey, cpu.outputName, "unknown");
                String outName = firstNonEmpty(cpu.outputName, cpu.outputEnName, outKey, "Crafting Job");
                Double prevElapsed = activeLastElapsedSec.get(elapsedTrackKey);
                boolean restartedSameOutput = prevElapsed != null
                    && prevElapsed.doubleValue() > 5.0D
                    && cpu.elapsedSec >= 0.0D
                    && (cpu.elapsedSec + 2.0D) < prevElapsed.doubleValue();

                boolean sameJob = cur != null
                    && "running".equals(cur.status)
                    && outKey.equals(cur.outputKey)
                    && !restartedSameOutput;

                if (sameJob) {
                    cur.lastSeenAt = nowMs;
                    cur.durationSec = round1(Math.max(0L, nowMs - cur.startedAt) / 1000.0D);
                    if (cpu.outputAmount > 0L && cur.amount <= 0L) {
                        cur.amount = cpu.outputAmount;
                    }
                    if (cpu.storageBytes > 0L) {
                        cur.storageBytes = cpu.storageBytes;
                    }
                    activeLastElapsedSec.put(elapsedTrackKey, Double.valueOf(Math.max(0.0D, cpu.elapsedSec)));
                } else {
                    if (cur != null && "running".equals(cur.status)) {
                        finishJobLocked(cleanBridge, cur, nowMs);
                        jobTransitioned = true;
                    }
                    CpuJobRecord started = createRunningJob(cpu, cpuName, outName, outKey, nowMs);
                    List<CpuJobRecord> jobList = getOrCreateJobsLocked(cleanBridge);
                    jobList.add(started);
                    trimListHead(jobList, MAX_STORED_JOBS_PER_BRIDGE);
                    activeMap.put(cpuKey, started);
                    activeLastElapsedSec.put(elapsedTrackKey, Double.valueOf(Math.max(0.0D, cpu.elapsedSec)));
                    jobTransitioned = true;
                    dirty = true;
                }
            } else {
                if (cur != null && "running".equals(cur.status)) {
                    finishJobLocked(cleanBridge, cur, nowMs);
                    activeMap.remove(cpuKey);
                    activeLastElapsedSec.remove(elapsedTrackKey);
                    jobTransitioned = true;
                    dirty = true;
                }
            }
        }

        // Any previously active CPU that vanished from the network is conservatively closed as "unknown"
        Iterator<Map.Entry<String, CpuJobRecord>> orphanIt = activeMap.entrySet().iterator();
        while (orphanIt.hasNext()) {
            Map.Entry<String, CpuJobRecord> entry = orphanIt.next();
            if (!seenCpuKeys.contains(entry.getKey())) {
                CpuJobRecord orphan = entry.getValue();
                if (orphan != null && "running".equals(orphan.status)) {
                    orphan.status = "unknown";
                    orphan.endedAt = orphan.lastSeenAt > 0L ? orphan.lastSeenAt : nowMs;
                    orphan.durationSec = round1(Math.max(0L, orphan.endedAt - orphan.startedAt) / 1000.0D);
                    jobTransitioned = true;
                    dirty = true;
                }
                activeLastElapsedSec.remove(cleanBridge + "|" + entry.getKey());
                orphanIt.remove();
            }
        }

        if (jobTransitioned) {
            saveNow(nowMs);
        } else if (snapshotAdded && (nowMs - lastSaveAtMs) >= SAVE_DEBOUNCE_MS) {
            saveNow(nowMs);
        }
    }

    /**
     * Directly appends a synthetic busy-rate sample (useful for testing and external hooks).
     */
    public synchronized void recordBusySample(String bridgeId, long ts, int busyCpus, int totalCpus) {
        if (bridgeId == null || bridgeId.trim().isEmpty()) return;
        String cleanBridge = bridgeId.trim();
        double busyPct = totalCpus > 0 ? round1((busyCpus * 100.0D) / totalCpus) : 0.0D;
        List<BusySample> samples = getOrCreateSamplesLocked(cleanBridge);
        samples.add(new BusySample(ts, Math.max(0, busyCpus), Math.max(0, totalCpus), busyPct));
        trimListHead(samples, MAX_STORED_SNAPSHOTS_PER_BRIDGE);
        dirty = true;
    }

    /**
     * Directly appends a job record (useful for testing and migration).
     */
    public synchronized void recordJob(String bridgeId, CpuJobRecord job) {
        if (bridgeId == null || bridgeId.trim().isEmpty() || job == null) return;
        String cleanBridge = bridgeId.trim();
        if (job.jobId == null || job.jobId.isEmpty()) {
            job.jobId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        }
        List<CpuJobRecord> list = getOrCreateJobsLocked(cleanBridge);
        list.add(job);
        trimListHead(list, MAX_STORED_JOBS_PER_BRIDGE);
        dirty = true;
    }

    public synchronized void flush() {
        if (dirty) {
            saveNow(System.currentTimeMillis());
        }
    }

    /**
     * Queries CPU utilization & job analytics for {@code bridgeId} over the given rolling hour window (1..336h).
     */
    public synchronized Map<String, Object> queryAnalytics(String bridgeId, int windowHours, String statusFilter,
        long nowMs) {
        String cleanBridge = bridgeId == null ? "" : bridgeId.trim();
        int clampedHours = clampWindowHours(windowHours);
        String cleanFilter = (statusFilter == null || statusFilter.trim().isEmpty()
            || "all".equalsIgnoreCase(statusFilter.trim())) ? "" : statusFilter.trim().toLowerCase(Locale.ROOT);

        pruneExpiredLocked(cleanBridge, nowMs);
        long sinceMs = nowMs - (clampedHours * 3600_000L);

        boolean truncated = false;
        boolean hasUnknown = false;

        // 1. Collect matching busy-rate snapshots within window
        List<BusySample> rawSamples = snapshotsByBridge.get(cleanBridge);
        List<BusySample> windowSamples = new ArrayList<BusySample>();
        if (rawSamples != null) {
            for (BusySample s : rawSamples) {
                if (s != null && s.ts >= sinceMs && s.ts <= nowMs + 60_000L) {
                    windowSamples.add(s);
                }
            }
        }
        Collections.sort(windowSamples, new Comparator<BusySample>() {
            @Override
            public int compare(BusySample a, BusySample b) {
                return Long.compare(a.ts, b.ts);
            }
        });

        int latestTotalCpus = 0;
        int latestBusyCpus = 0;
        int peakConcurrency = 0;
        double busyPctSum = 0.0D;
        for (BusySample s : windowSamples) {
            if (s.busyCpus > peakConcurrency) {
                peakConcurrency = s.busyCpus;
            }
            busyPctSum += s.busyPct;
            latestTotalCpus = s.totalCpus;
            latestBusyCpus = s.busyCpus;
        }
        double avgBusyPct = windowSamples.isEmpty() ? 0.0D : round1(busyPctSum / windowSamples.size());

        List<BusySample> boundedSamples = windowSamples;
        if (windowSamples.size() > MAX_QUERY_SNAPSHOTS) {
            truncated = true;
            boundedSamples = new ArrayList<BusySample>(
                windowSamples.subList(windowSamples.size() - MAX_QUERY_SNAPSHOTS, windowSamples.size()));
        }

        // 2. Collect matching jobs within window
        List<CpuJobRecord> rawJobs = jobsByBridge.get(cleanBridge);
        List<CpuJobRecord> matchedJobs = new ArrayList<CpuJobRecord>();
        List<Double> completedDurations = new ArrayList<Double>();

        if (rawJobs != null) {
            for (CpuJobRecord j : rawJobs) {
                if (j == null) continue;
                boolean inWindow = j.startedAt >= sinceMs || j.endedAt >= sinceMs || "running".equals(j.status);
                if (!inWindow) continue;

                if ("unknown".equalsIgnoreCase(j.status)) {
                    hasUnknown = true;
                }
                if (!cleanFilter.isEmpty() && !cleanFilter.equalsIgnoreCase(j.status)) {
                    continue;
                }
                matchedJobs.add(j);
                if ("completed".equalsIgnoreCase(j.status) && j.durationSec >= 0.0D) {
                    completedDurations.add(Double.valueOf(j.durationSec));
                }
            }
        }

        Collections.sort(matchedJobs, new Comparator<CpuJobRecord>() {
            @Override
            public int compare(CpuJobRecord a, CpuJobRecord b) {
                int c = Long.compare(b.startedAt, a.startedAt);
                if (c != 0) return c;
                return Long.compare(b.endedAt, a.endedAt);
            }
        });

        int totalMatchedJobs = matchedJobs.size();
        List<CpuJobRecord> boundedJobs = matchedJobs;
        if (matchedJobs.size() > MAX_QUERY_JOBS) {
            truncated = true;
            boundedJobs = new ArrayList<CpuJobRecord>(matchedJobs.subList(0, MAX_QUERY_JOBS));
        }

        // 3. Compute P50 / P95 durations & recommended CPUs
        Collections.sort(completedDurations);
        double p50 = percentile(completedDurations, 0.50D);
        double p95 = percentile(completedDurations, 0.95D);
        int recommendedCpus = computeRecommendedCpus(latestTotalCpus, peakConcurrency, avgBusyPct);

        // 4. Build clean JSON-serializable response maps
        Map<String, Object> summary = new LinkedHashMap<String, Object>();
        summary.put("totalCpus", Integer.valueOf(latestTotalCpus));
        summary.put("busyCpus", Integer.valueOf(latestBusyCpus));
        summary.put("peakConcurrency", Integer.valueOf(peakConcurrency));
        summary.put("avgBusyPct", Double.valueOf(avgBusyPct));
        summary.put("p50DurationSec", Double.valueOf(p50));
        summary.put("p95DurationSec", Double.valueOf(p95));
        summary.put("recommendedCpus", Integer.valueOf(recommendedCpus));
        summary.put("totalJobs", Integer.valueOf(totalMatchedJobs));

        List<Map<String, Object>> seriesOut = new ArrayList<Map<String, Object>>(boundedSamples.size());
        for (BusySample s : boundedSamples) {
            Map<String, Object> pt = new LinkedHashMap<String, Object>();
            pt.put("ts", Long.valueOf(s.ts));
            pt.put("busyCpus", Integer.valueOf(s.busyCpus));
            pt.put("totalCpus", Integer.valueOf(s.totalCpus));
            pt.put("busyPct", Double.valueOf(s.busyPct));
            seriesOut.add(pt);
        }

        List<Map<String, Object>> jobsOut = new ArrayList<Map<String, Object>>(boundedJobs.size());
        for (CpuJobRecord j : boundedJobs) {
            double dur = j.durationSec;
            if ("running".equals(j.status) && j.startedAt > 0L) {
                dur = round1(Math.max(0L, nowMs - j.startedAt) / 1000.0D);
            }
            Map<String, Object> jm = new LinkedHashMap<String, Object>();
            jm.put("jobId", j.jobId);
            jm.put("cpuName", j.cpuName);
            jm.put("outputName", j.outputName);
            jm.put("outputKey", j.outputKey);
            jm.put("amount", Long.valueOf(j.amount));
            jm.put("status", j.status);
            jm.put("startedAt", Long.valueOf(j.startedAt));
            jm.put("endedAt", Long.valueOf(j.endedAt));
            jm.put("durationSec", Double.valueOf(dur));
            jm.put("storageBytes", Long.valueOf(j.storageBytes));
            jobsOut.add(jm);
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("bridgeId", cleanBridge);
        out.put("windowHours", Integer.valueOf(clampedHours));
        out.put("truncated", Boolean.valueOf(truncated));
        out.put("hasUnknown", Boolean.valueOf(hasUnknown));
        out.put("summary", summary);
        out.put("busySeries", seriesOut);
        out.put("jobs", jobsOut);
        return out;
    }

    // ---- Internal Helpers ----

    private void finishJobLocked(String bridgeId, CpuJobRecord job, long nowMs) {
        String cancelKey = bridgeId + "|" + job.cpuIndex;
        Long cancelTs = cancelIntents.remove(cancelKey);
        boolean wasCancelled = cancelTs != null && (nowMs - cancelTs.longValue()) <= CANCEL_INTENT_TTL_MS;
        job.status = wasCancelled ? "cancelled" : "completed";
        job.endedAt = nowMs;
        job.lastSeenAt = nowMs;
        job.durationSec = round1(Math.max(0L, nowMs - job.startedAt) / 1000.0D);
    }

    private CpuJobRecord createRunningJob(AeCpuInfo cpu, String cpuName, String outName, String outKey, long nowMs) {
        CpuJobRecord r = new CpuJobRecord();
        r.jobId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        r.cpuName = cpuName;
        r.cpuIndex = cpu.index;
        r.outputName = outName;
        r.outputKey = outKey;
        r.amount = Math.max(0L, cpu.outputAmount);
        r.status = "running";
        long elapsedMs = cpu.elapsedSec > 0.0D ? Math.round(cpu.elapsedSec * 1000.0D) : 0L;
        r.startedAt = Math.max(1L, nowMs - elapsedMs);
        r.endedAt = 0L;
        r.durationSec = round1(Math.max(0.0D, cpu.elapsedSec));
        r.storageBytes = Math.max(0L, cpu.storageBytes);
        r.lastSeenAt = nowMs;
        return r;
    }

    private void pruneExpiredLocked(String bridgeId, long nowMs) {
        long cutoff = nowMs - RETENTION_MS;
        if (cutoff <= 0L) {
            return;
        }
        List<BusySample> samples = snapshotsByBridge.get(bridgeId);
        if (samples != null && !samples.isEmpty()) {
            Iterator<BusySample> it = samples.iterator();
            while (it.hasNext()) {
                BusySample s = it.next();
                if (s == null || s.ts < cutoff) {
                    it.remove();
                    dirty = true;
                }
            }
        }
        List<CpuJobRecord> jobs = jobsByBridge.get(bridgeId);
        if (jobs != null && !jobs.isEmpty()) {
            Iterator<CpuJobRecord> it = jobs.iterator();
            while (it.hasNext()) {
                CpuJobRecord j = it.next();
                if (j == null) {
                    it.remove();
                    dirty = true;
                    continue;
                }
                if ("running".equals(j.status)) continue;
                long refTs = j.endedAt > 0L ? j.endedAt : j.startedAt;
                if (refTs < cutoff) {
                    it.remove();
                    dirty = true;
                }
            }
        }
    }

    private List<BusySample> getOrCreateSamplesLocked(String bridgeId) {
        List<BusySample> list = snapshotsByBridge.get(bridgeId);
        if (list == null) {
            list = new ArrayList<BusySample>();
            snapshotsByBridge.put(bridgeId, list);
        }
        return list;
    }

    private List<CpuJobRecord> getOrCreateJobsLocked(String bridgeId) {
        List<CpuJobRecord> list = jobsByBridge.get(bridgeId);
        if (list == null) {
            list = new ArrayList<CpuJobRecord>();
            jobsByBridge.put(bridgeId, list);
        }
        return list;
    }

    private void load() {
        if (file == null || !file.isFile()) {
            return;
        }
        boolean convertedRunningToUnknown = false;
        try (Reader r = new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8)) {
            PersistedState loaded = GSON.fromJson(r, PersistedState.class);
            if (loaded != null) {
                snapshotsByBridge.clear();
                jobsByBridge.clear();
                if (loaded.snapshots != null) {
                    for (Map.Entry<String, List<BusySample>> e : loaded.snapshots.entrySet()) {
                        if (e.getKey() == null || e.getValue() == null) continue;
                        List<BusySample> clean = new ArrayList<BusySample>();
                        for (BusySample s : e.getValue()) {
                            if (s != null) clean.add(s);
                        }
                        trimListHead(clean, MAX_STORED_SNAPSHOTS_PER_BRIDGE);
                        snapshotsByBridge.put(e.getKey(), clean);
                    }
                }
                if (loaded.jobs != null) {
                    for (Map.Entry<String, List<CpuJobRecord>> e : loaded.jobs.entrySet()) {
                        if (e.getKey() == null || e.getValue() == null) continue;
                        List<CpuJobRecord> clean = new ArrayList<CpuJobRecord>();
                        for (CpuJobRecord j : e.getValue()) {
                            if (j == null) continue;
                            // Conservative restart invariant: never assume interrupted running jobs completed!
                            if ("running".equalsIgnoreCase(j.status)) {
                                j.status = "unknown";
                                if (j.endedAt <= 0L && j.lastSeenAt > 0L) {
                                    j.endedAt = j.lastSeenAt;
                                }
                                if (j.endedAt > j.startedAt && j.startedAt > 0L) {
                                    j.durationSec = round1((j.endedAt - j.startedAt) / 1000.0D);
                                }
                                convertedRunningToUnknown = true;
                            }
                            clean.add(j);
                        }
                        trimListHead(clean, MAX_STORED_JOBS_PER_BRIDGE);
                        jobsByBridge.put(e.getKey(), clean);
                    }
                }
            }
        } catch (Exception e) {
            if (log != null) {
                log.warn("[ext.ae] Failed to load cpu-history.json: {}", e.getMessage());
            }
        }
        if (convertedRunningToUnknown) {
            dirty = true;
            saveNow(System.currentTimeMillis());
        }
    }

    private void saveNow(long nowMs) {
        if (file == null) {
            dirty = false;
            lastSaveAtMs = nowMs;
            return;
        }
        PersistedState state = new PersistedState();
        state.snapshots = snapshotsByBridge;
        state.jobs = jobsByBridge;

        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        File tmp = new File(parent, file.getName() + ".tmp");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            GSON.toJson(state, w);
        } catch (Exception e) {
            if (log != null) {
                log.warn("[ext.ae] Failed to write cpu-history.json.tmp: {}", e.getMessage());
            }
            return;
        }
        if (file.exists() && !file.delete()) {
            writeDirect(state);
            tmp.delete();
        } else if (!tmp.renameTo(file)) {
            writeDirect(state);
            tmp.delete();
        }
        dirty = false;
        lastSaveAtMs = nowMs;
    }

    private void writeDirect(PersistedState state) {
        try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            GSON.toJson(state, w);
        } catch (Exception e) {
            if (log != null) {
                log.warn("[ext.ae] Failed to save cpu-history.json: {}", e.getMessage());
            }
        }
    }

    private static int clampWindowHours(int windowHours) {
        if (windowHours <= 0) return 24;
        return Math.max(1, Math.min(MAX_WINDOW_HOURS, windowHours));
    }

    private static double percentile(List<Double> sortedAsc, double p) {
        if (sortedAsc == null || sortedAsc.isEmpty()) {
            return 0.0D;
        }
        int n = sortedAsc.size();
        int idx = (int) Math.ceil(p * n) - 1;
        if (idx < 0) idx = 0;
        if (idx >= n) idx = n - 1;
        return round1(sortedAsc.get(idx).doubleValue());
    }

    private static int computeRecommendedCpus(int totalCpus, int peakConcurrency, double avgBusyPct) {
        if (totalCpus <= 0) {
            return Math.max(1, peakConcurrency);
        }
        if (avgBusyPct >= 80.0D) {
            return Math.max(totalCpus + 2, (int) Math.ceil(totalCpus * 1.5D));
        }
        if (peakConcurrency >= totalCpus && avgBusyPct >= 50.0D) {
            return Math.max(totalCpus + 1, (int) Math.ceil(peakConcurrency * 1.25D));
        }
        if (peakConcurrency >= totalCpus && peakConcurrency > 0) {
            return totalCpus + 1;
        }
        return totalCpus;
    }

    private static <T> void trimListHead(List<T> list, int maxSize) {
        if (list.size() > maxSize) {
            int removeCount = list.size() - maxSize;
            list.subList(0, removeCount).clear();
        }
    }

    private static String safeCpuName(String name, int idx) {
        if (name != null && !name.trim().isEmpty()) {
            return name.trim();
        }
        return "CPU #" + (idx + 1);
    }

    private static String firstNonEmpty(String... candidates) {
        for (String s : candidates) {
            if (s != null && !s.trim().isEmpty()) {
                return s.trim();
            }
        }
        return "";
    }

    private static double round1(double v) {
        return Math.round(v * 10.0D) / 10.0D;
    }
}
