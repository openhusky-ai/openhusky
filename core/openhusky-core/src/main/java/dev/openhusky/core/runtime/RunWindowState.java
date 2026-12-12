package dev.openhusky.core.runtime;

import dev.openhusky.session.ActiveSessionWindow;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHead;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;
import dev.openhusky.session.SessionStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Single-run in-memory window cache held under an active {@code SessionLease}.
 *
 * <p>Loaded once at leased run start via {@link SessionStore#loadActiveWindow(String)} and kept
 * synchronized across turns, steps, tool state deltas, approvals, and compactions by routing all
 * fenced appends through {@link #appendFenced(long, Function)}. Automatically reloads if an
 * external control-plane mutation (e.g. {@code setModel}, {@code setPermissionPolicy},
 * {@code rewindTo}) advances {@code externalMutationVersionSupplier} or if a write's parent
 * diverges from {@code trackedLeafId}.</p>
 */
final class RunWindowState {

    record Snapshot(List<SessionEntry> branch, SessionProjection projection) {}

    private final SessionStore store;
    private final String sessionId;
    private final Supplier<Long> externalMutationVersionSupplier;
    private final ReentrantLock lock = new ReentrantLock();
    private final ArrayList<SessionEntry> entries;
    private String trackedLeafId;
    private long trackedExternalVersion;
    private long mutationSeq = 0L;
    private boolean dirty;
    private SessionProjection cachedProjection;

    private RunWindowState(
            SessionStore store,
            String sessionId,
            Supplier<Long> externalMutationVersionSupplier,
            List<SessionEntry> initialEntries,
            String initialLeafId,
            long initialExternalVersion
    ) {
        this.store = Objects.requireNonNull(store, "store");
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId");
        this.externalMutationVersionSupplier = Objects.requireNonNull(
                externalMutationVersionSupplier, "externalMutationVersionSupplier");
        this.entries = new ArrayList<>(initialEntries);
        this.trackedLeafId = initialLeafId;
        this.trackedExternalVersion = initialExternalVersion;
        this.dirty = false;
        this.cachedProjection = null;
    }

    static RunWindowState load(
            SessionStore store,
            String sessionId,
            Supplier<Long> externalMutationVersionSupplier
    ) {
        long versionBeforeLoad = externalMutationVersionSupplier.get();
        Optional<ActiveSessionWindow> winOpt = store.loadActiveWindow(sessionId);
        List<SessionEntry> initialEntries = winOpt.map(ActiveSessionWindow::entries).orElse(List.of());
        String initialLeafId = winOpt.map(ActiveSessionWindow::activeLeafId).orElse(null);
        return new RunWindowState(
                store, sessionId, externalMutationVersionSupplier, initialEntries, initialLeafId, versionBeforeLoad);
    }

    static RunWindowState fromLoaded(
            SessionStore store,
            String sessionId,
            Supplier<Long> externalMutationVersionSupplier,
            ActiveSessionWindow window,
            long versionBeforeLoad
    ) {
        Objects.requireNonNull(window, "window");
        return new RunWindowState(
                store, sessionId, externalMutationVersionSupplier, window.entries(), window.activeLeafId(), versionBeforeLoad);
    }

    SessionEntry appendFenced(long fencingToken, Function<String, SessionEntry> factory) {
        SessionEntry persisted = store.appendToLeafFenced(sessionId, fencingToken, factory);
        recordExternallyCommittedEntry(persisted);
        return persisted;
    }

    /**
     * Synchronizes this in-memory window strictly AFTER an entry has been durably committed in an
     * external fenced transaction (e.g., {@code ToolExecutionJournal.recordFinishedAtomic} or
     * {@code flushPendingReconciledStatePatches}, RFC-028 §6.2).
     */
    void recordExternallyCommittedEntry(SessionEntry persisted) {
        if (persisted == null) {
            return;
        }
        lock.lock();
        try {
            mutationSeq++;
            if (!dirty && Objects.equals(persisted.parentId(), trackedLeafId)) {
                entries.add(persisted);
                trackedLeafId = persisted.id();
                cachedProjection = null;
                if (persisted instanceof SessionEntry.CompactionEntry ce) {
                    trimToCompactionAnchorLocked(ce);
                }
            } else {
                dirty = true;
                cachedProjection = null;
            }
        } finally {
            lock.unlock();
        }
    }

    Snapshot snapshotBranchAndProjection() {
        while (true) {
            long seqBeforeReload;
            lock.lock();
            try {
                long currentVersion = externalMutationVersionSupplier.get();
                if (!dirty && currentVersion == trackedExternalVersion) {
                    if (cachedProjection == null) {
                        cachedProjection = SessionProjector.project(entries);
                    }
                    return new Snapshot(List.copyOf(entries), cachedProjection);
                }
                seqBeforeReload = mutationSeq;
            } finally {
                lock.unlock();
            }

            // Reload outside lock so virtual threads never hold lock across storage I/O.
            long reloadVersion = externalMutationVersionSupplier.get();
            Optional<ActiveSessionWindow> winOpt = store.loadActiveWindow(sessionId);
            lock.lock();
            try {
                if (mutationSeq != seqBeforeReload) {
                    // Concurrent appendFenced() mutated state while loadActiveWindow() was in flight;
                    // discard the potentially stale window and reload cleanly.
                    dirty = true;
                    cachedProjection = null;
                    continue;
                }
                entries.clear();
                if (winOpt.isPresent()) {
                    entries.addAll(winOpt.get().entries());
                    trackedLeafId = winOpt.get().activeLeafId();
                } else {
                    trackedLeafId = null;
                }
                trackedExternalVersion = reloadVersion;
                dirty = false;
                cachedProjection = null;
            } finally {
                lock.unlock();
            }
        }
    }

    Optional<SessionHead> loadHead() {
        return store.loadHead(sessionId);
    }

    SessionProjection projection() {
        return snapshotBranchAndProjection().projection();
    }

    private void trimToCompactionAnchorLocked(SessionEntry.CompactionEntry compaction) {
        int compIdx = entries.size() - 1;
        int keepFrom = compIdx;
        String firstKeptId = compaction.firstKeptEntryId();
        if (firstKeptId != null && !firstKeptId.isBlank()) {
            for (int i = 0; i < compIdx; i++) {
                if (firstKeptId.equals(entries.get(i).id())) {
                    keepFrom = i;
                    break;
                }
            }
        }
        if (keepFrom > 0) {
            entries.subList(0, keepFrom).clear();
        }
    }
}
