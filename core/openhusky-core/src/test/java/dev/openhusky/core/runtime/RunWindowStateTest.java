package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.session.ActiveSessionWindow;
import dev.openhusky.session.BranchSnapshot;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHead;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.SessionSummary;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class RunWindowStateTest {

    private static SessionEntry.MessageEntry userMsg(String id, String parentId, String text) {
        return new SessionEntry.MessageEntry(id, parentId, Instant.now(), Message.UserMessage.of(text));
    }

    private static SessionEntry.MessageEntry assistantMsg(String id, String parentId, String text) {
        return new SessionEntry.MessageEntry(id, parentId, Instant.now(), Message.AssistantMessage.text(text));
    }

    private static List<String> entryIds(List<SessionEntry> entries) {
        return entries.stream().map(SessionEntry::id).collect(Collectors.toList());
    }

    /**
     * Delegating {@link SessionStore} that tracks {@code loadActiveWindow} invocations and allows
     * deterministically pausing a specific reload mid-flight after capturing the pre-pause snapshot.
     */
    private static final class InterceptingSessionStore implements SessionStore {
        private final SessionStore delegate;
        private final AtomicInteger loadWindowCalls = new AtomicInteger();
        private volatile int pauseOnLoadCall = -1;
        private volatile CountDownLatch loadPausedLatch;
        private volatile CountDownLatch resumeLoadLatch;

        InterceptingSessionStore(SessionStore delegate) {
            this.delegate = delegate;
        }

        void pauseOnLoadCall(int callNumber, CountDownLatch pausedLatch, CountDownLatch resumeLatch) {
            this.loadPausedLatch = pausedLatch;
            this.resumeLoadLatch = resumeLatch;
            this.pauseOnLoadCall = callNumber;
        }

        int loadWindowCalls() {
            return loadWindowCalls.get();
        }

        @Override
        public Optional<ActiveSessionWindow> loadActiveWindow(String sessionId) {
            int call = loadWindowCalls.incrementAndGet();
            // Capture the snapshot BEFORE pausing to simulate an in-flight DB read returning older data.
            Optional<ActiveSessionWindow> snapshot = delegate.loadActiveWindow(sessionId);
            if (call == pauseOnLoadCall) {
                CountDownLatch paused = loadPausedLatch;
                CountDownLatch resume = resumeLoadLatch;
                if (paused != null) {
                    paused.countDown();
                }
                if (resume != null) {
                    try {
                        assertTrue(resume.await(5, TimeUnit.SECONDS), "Timed out waiting to resume loadActiveWindow");
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(ie);
                    }
                }
            }
            return snapshot;
        }

        @Override public SessionHeader create(SessionHeader header) { return delegate.create(header); }
        @Override public Optional<SessionHeader> getHeader(String sessionId) { return delegate.getHeader(sessionId); }
        @Override public SessionEntry append(String sessionId, SessionEntry entry) { return delegate.append(sessionId, entry); }
        @Override public SessionEntry appendToLeafFenced(String sessionId, long expectedEpoch, Function<String, SessionEntry> factory) {
            return delegate.appendToLeafFenced(sessionId, expectedEpoch, factory);
        }
        @Override public long advanceFencingEpoch(String sessionId, long minPreviousEpoch) {
            return delegate.advanceFencingEpoch(sessionId, minPreviousEpoch);
        }
        @Override public Optional<String> currentLeafId(String sessionId) { return delegate.currentLeafId(sessionId); }
        @Override public void setLeaf(String sessionId, String leafEntryId) { delegate.setLeaf(sessionId, leafEntryId); }
        @Override public List<SessionEntry> getBranch(String sessionId, String leafEntryId) { return delegate.getBranch(sessionId, leafEntryId); }
        @Override public Optional<SessionHead> loadHead(String sessionId) { return delegate.loadHead(sessionId); }
        @Override public Optional<String> findSessionIdByApprovalId(String approvalId) { return delegate.findSessionIdByApprovalId(approvalId); }
        @Override public List<SessionEntry> getAllEntries(String sessionId) { return delegate.getAllEntries(sessionId); }
        @Override public String fork(String sourceSessionId, String fromEntryId, String targetSessionId) {
            return delegate.fork(sourceSessionId, fromEntryId, targetSessionId);
        }
        @Override public String fork(String sourceSessionId, String fromEntryId, SessionHeader targetHeader) {
            return delegate.fork(sourceSessionId, fromEntryId, targetHeader);
        }
        @Override public List<SessionSummary> list(SessionQuery query) { return delegate.list(query); }
        @Override public boolean delete(String sessionId) { return delegate.delete(sessionId); }
    }

    @Test
    void dirtyReloadDiscardsStaleWindowWhenConcurrentAppendFencedRunsMidFlight() throws Exception {
        String sessionId = "sess-reload-race";
        InMemorySessionStore backing = new InMemorySessionStore();
        InterceptingSessionStore store = new InterceptingSessionStore(backing);
        AtomicLong externalVersion = new AtomicLong(0L);

        backing.create(SessionHeader.defaults(sessionId));
        backing.appendToLeafFenced(sessionId, 1L, parent -> userMsg("e1", parent, "first"));

        // Call #1: initial load -> [e1]
        RunWindowState windowState = RunWindowState.load(store, sessionId, externalVersion::get);
        assertEquals(1, store.loadWindowCalls());

        // Write e2 out-of-band directly to backing store, then appendFenced e3 whose parent (e2)
        // diverges from trackedLeafId (e1) -> marks RunWindowState dirty.
        backing.appendToLeafFenced(sessionId, 1L, parent -> assistantMsg("e2", parent, "out-of-band"));
        windowState.appendFenced(1L, parent -> userMsg("e3", parent, "diverged"));

        // Pause loadActiveWindow call #2 AFTER it captures [e1, e2, e3], before returning it.
        CountDownLatch loadPaused = new CountDownLatch(1);
        CountDownLatch resumeLoad = new CountDownLatch(1);
        store.pauseOnLoadCall(2, loadPaused, resumeLoad);

        AtomicReference<RunWindowState.Snapshot> snapshotRef = new AtomicReference<>();
        AtomicReference<Throwable> errorRef = new AtomicReference<>();
        CountDownLatch readerDone = new CountDownLatch(1);

        HuskyExecutors.startThread("test-window-reader", () -> {
            try {
                snapshotRef.set(windowState.snapshotBranchAndProjection());
            } catch (Throwable t) {
                errorRef.set(t);
            } finally {
                readerDone.countDown();
            }
        });

        assertTrue(loadPaused.await(5, TimeUnit.SECONDS), "Reader must reach paused loadActiveWindow()");

        // While reload #2 is paused mid-flight holding stale [e1, e2, e3], append e4 via appendFenced().
        windowState.appendFenced(1L, parent -> assistantMsg("e4", parent, "concurrent-append"));

        // Release reload #2 (which returns the stale [e1, e2, e3] snapshot).
        resumeLoad.countDown();

        assertTrue(readerDone.await(5, TimeUnit.SECONDS), "Reader must finish after discarding stale load and retrying");
        assertNull(errorRef.get(), "Reader must not throw: " + errorRef.get());

        RunWindowState.Snapshot snap = snapshotRef.get();
        assertNotNull(snap);
        assertEquals(List.of("e1", "e2", "e3", "e4"), entryIds(snap.branch()),
                "Stale reload must be discarded so newly appended entry e4 is never lost");
        assertEquals(3, store.loadWindowCalls(),
                "Expected initial load (1) + discarded stale reload (2) + clean retry reload (3)");

        // Subsequent snapshot hits cache with 0 extra store reads and incremental append stays clean.
        RunWindowState.Snapshot cached = windowState.snapshotBranchAndProjection();
        assertEquals(List.of("e1", "e2", "e3", "e4"), entryIds(cached.branch()));
        assertSame(snap.projection(), cached.projection());
        assertEquals(3, store.loadWindowCalls());

        windowState.appendFenced(1L, parent -> userMsg("e5", parent, "post-recovery"));
        RunWindowState.Snapshot afterAppend = windowState.snapshotBranchAndProjection();
        assertEquals(List.of("e1", "e2", "e3", "e4", "e5"), entryIds(afterAppend.branch()));
        assertEquals(3, store.loadWindowCalls(), "Subsequent append must stay on incremental fast path");
    }

    @Test
    void externalVersionReloadDiscardsStaleWindowWhenIncrementalAppendRunsMidFlight() throws Exception {
        String sessionId = "sess-version-reload-race";
        InMemorySessionStore backing = new InMemorySessionStore();
        InterceptingSessionStore store = new InterceptingSessionStore(backing);
        AtomicLong externalVersion = new AtomicLong(0L);

        backing.create(SessionHeader.defaults(sessionId));
        backing.appendToLeafFenced(sessionId, 1L, parent -> userMsg("e1", parent, "first"));

        // Call #1: initial load -> [e1]
        RunWindowState windowState = RunWindowState.load(store, sessionId, externalVersion::get);
        assertEquals(1, store.loadWindowCalls());

        // Trigger reload via externalMutationVersion bump while dirty == false.
        externalVersion.incrementAndGet();

        CountDownLatch loadPaused = new CountDownLatch(1);
        CountDownLatch resumeLoad = new CountDownLatch(1);
        store.pauseOnLoadCall(2, loadPaused, resumeLoad);

        AtomicReference<RunWindowState.Snapshot> snapshotRef = new AtomicReference<>();
        AtomicReference<Throwable> errorRef = new AtomicReference<>();
        CountDownLatch readerDone = new CountDownLatch(1);

        HuskyExecutors.startThread("test-version-window-reader", () -> {
            try {
                snapshotRef.set(windowState.snapshotBranchAndProjection());
            } catch (Throwable t) {
                errorRef.set(t);
            } finally {
                readerDone.countDown();
            }
        });

        assertTrue(loadPaused.await(5, TimeUnit.SECONDS), "Reader must pause inside loadActiveWindow()");

        // Concurrent incremental appendFenced() (dirty is still false and parent == e1) increments mutationSeq!
        windowState.appendFenced(1L, parent -> assistantMsg("e2", parent, "incremental-during-reload"));

        resumeLoad.countDown();
        assertTrue(readerDone.await(5, TimeUnit.SECONDS), "Reader must finish");
        assertNull(errorRef.get(), "Reader must not throw: " + errorRef.get());

        assertEquals(List.of("e1", "e2"), entryIds(snapshotRef.get().branch()),
                "Stale reload must not overwrite concurrent incremental append e2");
        assertEquals(3, store.loadWindowCalls());
    }

    @Test
    void incrementalAppendCompactionTrimAndExternalVersionInvalidation() {
        String sessionId = "sess-normal-flow";
        InMemorySessionStore backing = new InMemorySessionStore();
        InterceptingSessionStore store = new InterceptingSessionStore(backing);
        AtomicLong externalVersion = new AtomicLong(0L);

        backing.create(SessionHeader.defaults(sessionId));

        // Call #1: initial load (empty)
        RunWindowState windowState = RunWindowState.load(store, sessionId, externalVersion::get);
        assertEquals(1, store.loadWindowCalls());

        // Incremental appends without any store reload
        windowState.appendFenced(1L, parent -> userMsg("e1", parent, "hello"));
        windowState.appendFenced(1L, parent -> assistantMsg("e2", parent, "hi there"));
        windowState.appendFenced(1L, parent -> userMsg("e3", parent, "keep me"));

        RunWindowState.Snapshot snap1 = windowState.snapshotBranchAndProjection();
        RunWindowState.Snapshot snap2 = windowState.snapshotBranchAndProjection();
        assertEquals(1, store.loadWindowCalls(), "Incremental appends and repeated snapshots must not reload");
        assertEquals(List.of("e1", "e2", "e3"), entryIds(snap1.branch()));
        assertEquals(3, snap1.projection().messages().size());
        assertSame(snap1.projection(), snap2.projection(), "Repeated snapshot without mutations should reuse cached projection");

        // Compaction entry trims in-memory window to firstKeptEntryId without reloading
        windowState.appendFenced(1L, parent -> new SessionEntry.CompactionEntry(
                "c1", parent, Instant.now(), "summary of e1-e2", "e3", 100, Map.of(), BranchSnapshot.EMPTY));

        RunWindowState.Snapshot afterCompaction = windowState.snapshotBranchAndProjection();
        assertEquals(1, store.loadWindowCalls(), "Compaction append must trim in-memory window without reload");
        assertEquals(List.of("e3", "c1"), entryIds(afterCompaction.branch()),
                "Window must be trimmed starting at firstKeptEntryId=e3");

        // Compaction with null firstKeptEntryId trims everything prior to the compaction entry itself
        windowState.appendFenced(1L, parent -> new SessionEntry.CompactionEntry(
                "c2", parent, Instant.now(), "full summary", null, 50, Map.of(), BranchSnapshot.EMPTY));
        RunWindowState.Snapshot afterFullCompaction = windowState.snapshotBranchAndProjection();
        assertEquals(1, store.loadWindowCalls());
        assertEquals(List.of("c2"), entryIds(afterFullCompaction.branch()));

        // External control-plane mutation advances externalMutationVersion -> forces clean reload
        backing.appendToLeafFenced(sessionId, 1L, parent ->
                new SessionEntry.ModelChangeEntry("m1", parent, Instant.now(), "openai", "gpt-5", "high"));
        externalVersion.incrementAndGet();

        RunWindowState.Snapshot afterExternal = windowState.snapshotBranchAndProjection();
        assertEquals(2, store.loadWindowCalls(), "External version bump must trigger reload");
        assertEquals(List.of("c2", "m1"), entryIds(afterExternal.branch()));
        assertNotNull(afterExternal.projection().activeModel());
        assertEquals("gpt-5", afterExternal.projection().activeModel().modelId());

        // Subsequent snapshot without further version bump hits cache
        RunWindowState.Snapshot afterExternalCached = windowState.snapshotBranchAndProjection();
        assertEquals(2, store.loadWindowCalls());
        assertSame(afterExternal.projection(), afterExternalCached.projection());
    }
}
