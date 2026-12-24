package com.general000.griddeck.ext.rts.bridge.world;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.general000.griddeck.ext.rts.service.RtsSettingsStore;

/**
 * Pure-Java unit tests for {@link RtsChunkTicketManager} covering:
 * <ul>
 *   <li>Clean ticket release on {@code onServerStopping()}, {@code releaseDimensionTickets(dim)} (world unload),
 *       and {@code detachAndReleaseAll()}.</li>
 *   <li>Immediate lease reconciliation via {@code reconcileAllLeases()} when OP disables
 *       {@code allowPersistentChunkLoading} or reduces {@code maxForcedChunksPerNode} / {@code maxForcedChunksGlobal}.</li>
 *   <li>Zero ticket leak when {@code forceChunk} throws an exception (empty ticket released immediately).</li>
 *   <li>Anti-worldgen guard preventing ungenerated chunks from being forced when {@code allowWorldgen=false}.</li>
 * </ul>
 */
public final class RtsChunkTicketManagerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final class FakeTicket implements RtsChunkTicketManager.TicketHandle {
        final int id;
        final int dim;
        final boolean persistent;
        final int maxDepth;
        final Set<String> forced = new HashSet<String>();
        boolean released = false;

        FakeTicket(int id, int dim, boolean persistent, int maxDepth) {
            this.id = id;
            this.dim = dim;
            this.persistent = persistent;
            this.maxDepth = maxDepth;
        }

        @Override
        public int forcedCount() {
            return forced.size();
        }

        @Override
        public int chunkListDepth() {
            return maxDepth;
        }

        @Override
        public int maxChunkListDepth() {
            return maxDepth;
        }
    }

    private static final class FakeTicketBackend implements RtsChunkTicketManager.TicketBackend {
        final AtomicInteger idSeq = new AtomicInteger(0);
        final Set<Integer> loadedDims = new HashSet<Integer>();
        final Set<FakeTicket> activeTickets = new HashSet<FakeTicket>();
        final Set<FakeTicket> releasedTickets = new HashSet<FakeTicket>();
        final Set<String> generatedChunks = new HashSet<String>();
        int ticketDepth = 25;
        int availablePerDim = 16;
        boolean restrictGeneratedSet = false;
        boolean throwOnForceChunk = false;

        FakeTicketBackend() {
            loadedDims.add(Integer.valueOf(0));
            loadedDims.add(Integer.valueOf(-1));
        }

        @Override
        public boolean isWorldAvailable(int dim, boolean allowInit) {
            return loadedDims.contains(Integer.valueOf(dim));
        }

        @Override
        public int availableTicketCount(int dim) {
            int used = 0;
            for (FakeTicket t : activeTickets) {
                if (t.dim == dim) used++;
            }
            return Math.max(0, availablePerDim - used);
        }

        @Override
        public RtsChunkTicketManager.TicketHandle requestTicket(int dim, boolean persistent) {
            if (availableTicketCount(dim) <= 0) return null;
            FakeTicket t = new FakeTicket(idSeq.incrementAndGet(), dim, persistent, ticketDepth);
            activeTickets.add(t);
            return t;
        }

        @Override
        public void forceChunk(RtsChunkTicketManager.TicketHandle ticket, int dim, int cx, int cz) {
            if (throwOnForceChunk) {
                throw new RuntimeException("Simulated Forge forceChunk error");
            }
            ((FakeTicket) ticket).forced.add(dim + ":" + cx + ":" + cz);
        }

        @Override
        public void unforceChunk(RtsChunkTicketManager.TicketHandle ticket, int dim, int cx, int cz) {
            ((FakeTicket) ticket).forced.remove(dim + ":" + cx + ":" + cz);
        }

        @Override
        public void releaseTicket(RtsChunkTicketManager.TicketHandle ticket) {
            FakeTicket ft = (FakeTicket) ticket;
            ft.released = true;
            ft.forced.clear();
            activeTickets.remove(ft);
            releasedTickets.add(ft);
        }

        @Override
        public boolean isChunkAlreadyGeneratedOrLoaded(int dim, int cx, int cz) {
            if (!restrictGeneratedSet) return true;
            return generatedChunks.contains(dim + ":" + cx + ":" + cz);
        }
    }

    @Test
    public void testTicketReleaseOnWorldUnloadAndServerStopping() throws Exception {
        File dir = tmp.newFolder("rts-tickets-stop");
        RtsSettingsStore settings = new RtsSettingsStore(dir, null);
        FakeTicketBackend backend = new FakeTicketBackend();
        RtsChunkTicketManager mgr = new RtsChunkTicketManager(settings, null, backend);

        mgr.updateAnchorLeaseOnMainThread("fixed:ow_1", 0, 0, 0, 16, false, true);
        mgr.updateAnchorLeaseOnMainThread("fixed:nether_1", -1, 0, 0, 16, true, true);

        assertTrue(mgr.getForcedCountForAnchor("fixed:ow_1") > 0);
        assertTrue(mgr.getForcedCountForAnchor("fixed:nether_1") > 0);
        assertEquals(2, backend.activeTickets.size());

        // Unload dim -1 -> releases Nether lease & ticket while keeping Overworld intact
        mgr.releaseDimensionTickets(-1);
        assertEquals(0, mgr.getForcedCountForAnchor("fixed:nether_1"));
        assertTrue(mgr.getForcedCountForAnchor("fixed:ow_1") > 0);
        assertEquals(1, backend.activeTickets.size());

        // Server stopping -> releases all remaining leases & tickets cleanly before save
        mgr.onServerStopping();
        assertEquals(0, mgr.getForcedCountForAnchor("fixed:ow_1"));
        assertEquals(0, mgr.getTotalForcedPhysicalChunks());
        assertEquals(Integer.valueOf(0), mgr.debugSummary().get("activeTickets"));
        assertTrue(backend.activeTickets.isEmpty());
        assertEquals(2, backend.releasedTickets.size());
    }

    @Test
    public void testSettingsReductionReconcilesLeasesImmediately() throws Exception {
        File dir = tmp.newFolder("rts-tickets-reconcile");
        RtsSettingsStore settings = new RtsSettingsStore(dir, null);
        settings.update(Integer.valueOf(64), Integer.valueOf(25), Integer.valueOf(64),
            Boolean.TRUE, null, null, null, null);

        FakeTicketBackend backend = new FakeTicketBackend();
        RtsChunkTicketManager mgr = new RtsChunkTicketManager(settings, null, backend);

        // Persistent node at (0, 0) and on-demand node far away at (1000, 1000) so chunks do not overlap
        mgr.updateAnchorLeaseOnMainThread("fixed:persist1", 0, 0, 0, 32, true, true);
        mgr.updateAnchorLeaseOnMainThread("fixed:demand1", 0, 1000, 1000, 32, false, true);

        int pCount = mgr.getForcedCountForAnchor("fixed:persist1");
        int dCount = mgr.getForcedCountForAnchor("fixed:demand1");
        assertTrue("Expected >10 forced chunks for r=32 persistent node", pCount > 10);
        assertTrue("Expected >10 forced chunks for r=32 on-demand node", dCount > 10);

        // 1. OP disables allowPersistentChunkLoading -> persistent lease released IMMEDIATELY
        settings.update(null, null, null, Boolean.FALSE, null, null, null, null);
        mgr.reconcileAllLeases();
        assertEquals(0, mgr.getForcedCountForAnchor("fixed:persist1"));
        assertFalse(mgr.hasPersistentLease("fixed:persist1"));
        assertEquals(dCount, mgr.getForcedCountForAnchor("fixed:demand1"));

        // 2. OP lowers maxForcedChunksPerNode to 5 -> demand1 trimmed immediately to 5
        settings.update(null, Integer.valueOf(5), null, null, null, null, null, null);
        mgr.reconcileAllLeases();
        assertEquals(5, mgr.getForcedCountForAnchor("fixed:demand1"));
        assertEquals(5, mgr.getTotalForcedPhysicalChunks());

        // 3. Add second on-demand node (5 chunks, total 10) -> OP lowers maxForcedChunksGlobal to 4
        mgr.updateAnchorLeaseOnMainThread("fixed:demand2", 0, -1000, -1000, 32, false, true);
        assertEquals(10, mgr.getTotalForcedPhysicalChunks());

        settings.update(null, null, Integer.valueOf(4), null, null, null, null, null);
        mgr.reconcileAllLeases();
        assertTrue("Global forced chunks must not exceed 4 after reduction", mgr.getTotalForcedPhysicalChunks() <= 4);

        // 4. OP sets maxForcedChunksGlobal to 0 -> all tickets released
        settings.update(null, null, Integer.valueOf(0), null, null, null, null, null);
        mgr.reconcileAllLeases();
        assertEquals(0, mgr.getTotalForcedPhysicalChunks());
        assertTrue(backend.activeTickets.isEmpty());
    }

    @Test
    public void testEmptyTicketCleanupWhenForceChunkThrows() throws Exception {
        File dir = tmp.newFolder("rts-tickets-err");
        RtsSettingsStore settings = new RtsSettingsStore(dir, null);
        FakeTicketBackend backend = new FakeTicketBackend();
        backend.throwOnForceChunk = true;
        RtsChunkTicketManager mgr = new RtsChunkTicketManager(settings, null, backend);

        mgr.updateAnchorLeaseOnMainThread("fixed:err1", 0, 0, 0, 16, false, true);

        assertEquals(0, mgr.getForcedCountForAnchor("fixed:err1"));
        assertEquals(0, mgr.getTotalForcedPhysicalChunks());
        assertEquals(Integer.valueOf(0), mgr.debugSummary().get("activeTickets"));
        assertTrue("Empty ticket must be released immediately on forceChunk failure", backend.activeTickets.isEmpty());
        assertFalse("At least one failed ticket should have been cleanly released", backend.releasedTickets.isEmpty());
    }

    @Test
    public void testAntiWorldgenGuardSkipsUngeneratedChunksWhenDisallowed() throws Exception {
        File dir = tmp.newFolder("rts-tickets-noworldgen");
        RtsSettingsStore settings = new RtsSettingsStore(dir, null);
        FakeTicketBackend backend = new FakeTicketBackend();
        backend.restrictGeneratedSet = true;
        backend.generatedChunks.add("0:0:0");
        RtsChunkTicketManager mgr = new RtsChunkTicketManager(settings, null, backend);

        // allowWorldgen=false (non-OP virtual anchor): must force ONLY already-generated chunk (0,0)
        mgr.updateAnchorLeaseOnMainThread("fixed:v_nonop", 0, 8, 8, 16, false, false);
        assertEquals(1, mgr.getForcedCountForAnchor("fixed:v_nonop"));
        assertTrue(mgr.isChunkForcedForAnchor("fixed:v_nonop", 0, 0, 0));
        assertFalse(mgr.isChunkForcedForAnchor("fixed:v_nonop", 0, 1, 0));
        assertTrue(mgr.isChunkQuotaDeniedForAnchor("fixed:v_nonop", 0, 1, 0));

        mgr.detachAndReleaseAll();
        assertTrue(backend.activeTickets.isEmpty());
    }
}
