package dev.openhusky.session;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * Thread-safe, virtual-thread-friendly in-memory tree {@link SessionStore}
 * using per-session {@link ReentrantLock}s.
 */
public final class InMemorySessionStore implements SessionStore {

    private final Map<String, SessionTree> sessions = new ConcurrentHashMap<>();
    private final Map<String, Long> pendingFencingEpochs = new ConcurrentHashMap<>();
    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();
    private final Map<String, CopyOnWriteArrayList<String>> approvalToSessions = new ConcurrentHashMap<>();

    private ReentrantLock lockFor(String sessionId) {
        return locks.computeIfAbsent(sessionId, ignored -> new ReentrantLock());
    }

    @Override
    public SessionHeader create(SessionHeader header) {
        Objects.requireNonNull(header, "header");
        String sessionId = SessionHeader.requireSafeSessionId(header.id());
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            if (sessions.containsKey(sessionId)) {
                throw new SessionException("Session already exists: " + sessionId);
            }
            SessionTree tree = new SessionTree(header);
            Long pendingEpoch = pendingFencingEpochs.remove(sessionId);
            if (pendingEpoch != null) {
                tree.fencingEpoch = pendingEpoch;
            }
            sessions.put(sessionId, tree);
            return header;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<SessionHeader> getHeader(String sessionId) {
        SessionHeader.requireSafeSessionId(sessionId);
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            SessionTree tree = sessions.get(sessionId);
            return tree == null ? Optional.empty() : Optional.of(tree.header);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public SessionEntry append(String sessionId, SessionEntry entry) {
        SessionHeader.requireSafeSessionId(sessionId);
        Objects.requireNonNull(entry, "entry");
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            SessionTree tree = sessions.get(sessionId);
            if (tree == null) {
                tree = new SessionTree(SessionHeader.defaults(sessionId));
                Long pendingEpoch = pendingFencingEpochs.remove(sessionId);
                if (pendingEpoch != null) {
                    tree.fencingEpoch = pendingEpoch;
                }
                sessions.put(sessionId, tree);
            }
            if (tree.entries.containsKey(entry.id())) {
                throw new SessionException("Duplicate entryId '" + entry.id() + "' in session " + sessionId);
            }
            String prevLeaf = tree.leafId;
            recordAppendedEntry(tree, prevLeaf, entry);
            return entry;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public SessionEntry appendToLeafFenced(String sessionId,
                                           long expectedEpoch,
                                           Function<String, SessionEntry> entryFactory) {
        SessionHeader.requireSafeSessionId(sessionId);
        Objects.requireNonNull(entryFactory, "entryFactory");
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            SessionTree existing = sessions.get(sessionId);
            long currentEpoch = existing == null
                    ? pendingFencingEpochs.getOrDefault(sessionId, 0L)
                    : existing.fencingEpoch;
            if (expectedEpoch > 0L && expectedEpoch < currentEpoch) {
                throw new StaleSessionWriteException(sessionId, null, expectedEpoch,
                        "Stale fencing epoch for session '" + sessionId
                                + "' (expected=" + expectedEpoch + ", current=" + currentEpoch + ")");
            }
            String currentLeaf = existing == null ? null : existing.leafId;
            SessionEntry entry = Objects.requireNonNull(entryFactory.apply(currentLeaf), "entryFactory returned null");
            if (!Objects.equals(currentLeaf, entry.parentId())) {
                throw new SessionException("appendToLeaf expected parentId '" + currentLeaf
                        + "' but factory produced '" + entry.parentId() + "' for session " + sessionId);
            }
            final SessionTree tree;
            if (existing != null) {
                tree = existing;
            } else {
                tree = new SessionTree(SessionHeader.defaults(sessionId));
                pendingFencingEpochs.remove(sessionId);
                tree.fencingEpoch = Math.max(currentEpoch, Math.max(0L, expectedEpoch));
                sessions.put(sessionId, tree);
            }
            if (tree.entries.containsKey(entry.id())) {
                throw new SessionException("Duplicate entryId '" + entry.id() + "' in session " + sessionId);
            }
            recordAppendedEntry(tree, currentLeaf, entry);
            if (expectedEpoch > tree.fencingEpoch) {
                tree.fencingEpoch = expectedEpoch;
            }
            return entry;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public long advanceFencingEpoch(String sessionId, long minPreviousEpoch) {
        SessionHeader.requireSafeSessionId(sessionId);
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            SessionTree tree = sessions.get(sessionId);
            if (tree != null) {
                long next = Math.max(tree.fencingEpoch, Math.max(0L, minPreviousEpoch)) + 1L;
                tree.fencingEpoch = next;
                return next;
            }
            long prev = pendingFencingEpochs.getOrDefault(sessionId, 0L);
            long next = Math.max(prev, Math.max(0L, minPreviousEpoch)) + 1L;
            pendingFencingEpochs.put(sessionId, next);
            return next;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<String> currentLeafId(String sessionId) {
        SessionHeader.requireSafeSessionId(sessionId);
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            SessionTree tree = sessions.get(sessionId);
            return tree == null ? Optional.empty() : Optional.ofNullable(tree.leafId);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void setLeaf(String sessionId, String leafEntryId) {
        SessionHeader.requireSafeSessionId(sessionId);
        Objects.requireNonNull(leafEntryId, "leafEntryId");
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            SessionTree tree = sessions.get(sessionId);
            if (tree == null) {
                throw new SessionException("Session not found: " + sessionId);
            }
            if (!tree.entries.containsKey(leafEntryId)) {
                throw new SessionException("Entry not found in session " + sessionId + ": " + leafEntryId);
            }
            tree.leafId = leafEntryId;
            recomputeHeadAndWindow(tree);
            Instant now = Instant.now();
            if (now.isAfter(tree.updatedAt)) {
                tree.updatedAt = now;
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<SessionEntry> getBranch(String sessionId, String leafEntryId) {
        SessionHeader.requireSafeSessionId(sessionId);
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            SessionTree tree = sessions.get(sessionId);
            return tree == null ? List.of() : extractBranch(tree, leafEntryId);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<ActiveSessionWindow> loadActiveWindow(String sessionId) {
        SessionHeader.requireSafeSessionId(sessionId);
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            SessionTree tree = sessions.get(sessionId);
            if (tree == null) {
                return Optional.empty();
            }
            List<SessionEntry> windowEntries = extractActiveWindowEntries(tree);
            return Optional.of(new ActiveSessionWindow(tree.header, tree.leafId, tree.fencingEpoch, windowEntries));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<SessionHead> loadHead(String sessionId) {
        SessionHeader.requireSafeSessionId(sessionId);
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            SessionTree tree = sessions.get(sessionId);
            if (tree == null) {
                return Optional.empty();
            }
            return Optional.of(new SessionHead(tree.header, tree.leafId, tree.fencingEpoch, tree.headSnapshot));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<String> findSessionIdByApprovalId(String approvalId) {
        if (approvalId == null || approvalId.isBlank()) {
            return Optional.empty();
        }
        CopyOnWriteArrayList<String> owners = approvalToSessions.get(approvalId);
        if (owners == null || owners.isEmpty()) {
            return Optional.empty();
        }
        for (String owner : owners) {
            if (sessions.containsKey(owner)) {
                return Optional.of(owner);
            }
        }
        return Optional.empty();
    }

    @Override
    public List<SessionEntry> getAllEntries(String sessionId) {
        SessionHeader.requireSafeSessionId(sessionId);
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            SessionTree tree = sessions.get(sessionId);
            return tree == null ? List.of() : List.copyOf(tree.entries.values());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public String fork(String sourceSessionId, String fromEntryId, String targetSessionId) {
        SessionHeader.requireSafeSessionId(sourceSessionId);
        ForkSnapshot snapshot = readForkSnapshot(sourceSessionId, fromEntryId);
        SessionHeader targetHeader = SessionQuerySupport.buildForkHeader(
                snapshot.header(), sourceSessionId, snapshot.effectiveFromEntryId(), targetSessionId);
        return writeForkTarget(snapshot.branch(), targetHeader);
    }

    @Override
    public String fork(String sourceSessionId, String fromEntryId, SessionHeader targetHeader) {
        SessionHeader.requireSafeSessionId(sourceSessionId);
        Objects.requireNonNull(targetHeader, "targetHeader");
        ForkSnapshot snapshot = readForkSnapshot(sourceSessionId, fromEntryId);
        SessionHeader normalized = SessionQuerySupport.normalizeForkHeader(
                targetHeader, sourceSessionId, snapshot.effectiveFromEntryId());
        return writeForkTarget(snapshot.branch(), normalized);
    }

    @Override
    public List<SessionSummary> list(SessionQuery query) {
        SessionQuery effective = query == null ? SessionQuery.all() : query;
        List<SessionSummary> matched = new ArrayList<>();
        for (String sessionId : sessions.keySet()) {
            ReentrantLock lock = lockFor(sessionId);
            lock.lock();
            try {
                SessionTree tree = sessions.get(sessionId);
                if (tree == null || !SessionQuerySupport.matchesMetadata(tree.header, effective)) {
                    continue;
                }
                List<SessionEntry> activeBranch = extractBranch(tree, null);
                String title = SessionQuerySupport.resolveTitle(activeBranch, tree.entries.values());
                if (!SessionQuerySupport.matchesText(title, tree.entries.values(), effective.textQuery())) {
                    continue;
                }
                matched.add(new SessionSummary(
                        tree.header.id(),
                        title,
                        tree.header.tenantId(),
                        tree.header.principalId(),
                        tree.header.agentId(),
                        tree.header.sessionKey(),
                        tree.header.createdAt(),
                        tree.updatedAt,
                        tree.entries.size(),
                        tree.leafId,
                        tree.header.parentSessionId()
                ));
            } finally {
                lock.unlock();
            }
        }
        return SessionQuerySupport.sortAndPaginate(matched, effective);
    }

    @Override
    public boolean delete(String sessionId) {
        SessionHeader.requireSafeSessionId(sessionId);
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            pendingFencingEpochs.remove(sessionId);
            SessionTree removed = sessions.remove(sessionId);
            if (removed != null) {
                removeApprovalIndexEntries(sessionId, removed.approvalIds);
                return true;
            }
            return false;
        } finally {
            lock.unlock();
        }
    }

    private ForkSnapshot readForkSnapshot(String sourceSessionId, String fromEntryId) {
        ReentrantLock sourceLock = lockFor(sourceSessionId);
        sourceLock.lock();
        try {
            SessionTree sourceTree = sessions.get(sourceSessionId);
            if (sourceTree == null) {
                throw new SessionException("Source session not found: " + sourceSessionId);
            }
            if (fromEntryId != null && !sourceTree.entries.containsKey(fromEntryId)) {
                throw new SessionException("Source entry not found in session " + sourceSessionId + ": " + fromEntryId);
            }
            List<SessionEntry> branch = extractBranch(sourceTree, fromEntryId);
            String effectiveFrom = fromEntryId != null ? fromEntryId : sourceTree.leafId;
            return new ForkSnapshot(sourceTree.header, branch, effectiveFrom);
        } finally {
            sourceLock.unlock();
        }
    }

    private String writeForkTarget(List<SessionEntry> branch, SessionHeader targetHeader) {
        String targetId = targetHeader.id();
        ReentrantLock targetLock = lockFor(targetId);
        targetLock.lock();
        try {
            if (sessions.containsKey(targetId)) {
                throw new SessionException("Target session already exists: " + targetId);
            }
            SessionTree targetTree = new SessionTree(targetHeader);
            for (SessionEntry entry : branch) {
                targetTree.entries.put(entry.id(), entry);
                targetTree.leafId = entry.id();
                if (entry instanceof SessionEntry.PendingApprovalEntry pa) {
                    indexApproval(pa.approvalId(), targetId, targetTree);
                }
            }
            targetTree.windowStartEntryId = SessionProjector.resolveWindowStartEntryId(branch);
            targetTree.headSnapshot = BranchSnapshot.fromProjection(SessionProjector.project(branch));
            sessions.put(targetId, targetTree);
            return targetId;
        } finally {
            targetLock.unlock();
        }
    }

    private static List<SessionEntry> extractBranch(SessionTree tree, String leafEntryId) {
        String cursor = leafEntryId != null ? leafEntryId : tree.leafId;
        if (cursor == null) {
            return List.of();
        }
        List<SessionEntry> reversed = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        while (cursor != null && visited.add(cursor)) {
            SessionEntry current = tree.entries.get(cursor);
            if (current == null) {
                break;
            }
            reversed.add(current);
            cursor = current.parentId();
        }
        Collections.reverse(reversed);
        return List.copyOf(reversed);
    }

    private void recordAppendedEntry(SessionTree tree, String prevLeafId, SessionEntry entry) {
        tree.entries.put(entry.id(), entry);
        tree.leafId = entry.id();
        if (entry.timestamp().isAfter(tree.updatedAt)) {
            tree.updatedAt = entry.timestamp();
        }
        if (entry instanceof SessionEntry.PendingApprovalEntry pa) {
            indexApproval(pa.approvalId(), tree.header.id(), tree);
        }
        if (Objects.equals(entry.parentId(), prevLeafId)) {
            tree.headSnapshot = tree.headSnapshot.apply(entry);
            if (entry instanceof SessionEntry.CompactionEntry ce) {
                if (isAncestorOnBranch(tree, prevLeafId, ce.firstKeptEntryId())) {
                    tree.windowStartEntryId = ce.firstKeptEntryId();
                } else {
                    tree.windowStartEntryId = ce.id();
                }
            }
        } else {
            recomputeHeadAndWindow(tree);
        }
    }

    private static void recomputeHeadAndWindow(SessionTree tree) {
        List<SessionEntry> activeBranch = extractBranch(tree, tree.leafId);
        tree.windowStartEntryId = SessionProjector.resolveWindowStartEntryId(activeBranch);
        tree.headSnapshot = BranchSnapshot.fromProjection(SessionProjector.project(activeBranch));
    }

    private static boolean isAncestorOnBranch(SessionTree tree, String startLeafId, String targetEntryId) {
        if (targetEntryId == null || targetEntryId.isBlank() || startLeafId == null) {
            return false;
        }
        String cursor = startLeafId;
        Set<String> visited = new HashSet<>();
        while (cursor != null && visited.add(cursor)) {
            if (targetEntryId.equals(cursor)) {
                return true;
            }
            SessionEntry current = tree.entries.get(cursor);
            if (current == null) {
                return false;
            }
            cursor = current.parentId();
        }
        return false;
    }

    private static List<SessionEntry> extractActiveWindowEntries(SessionTree tree) {
        String cursor = tree.leafId;
        if (cursor == null) {
            return List.of();
        }
        String stopId = tree.windowStartEntryId;
        List<SessionEntry> reversed = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        while (cursor != null && visited.add(cursor)) {
            SessionEntry current = tree.entries.get(cursor);
            if (current == null) {
                break;
            }
            reversed.add(current);
            if (stopId != null && stopId.equals(current.id())) {
                break;
            }
            cursor = current.parentId();
        }
        Collections.reverse(reversed);
        return List.copyOf(reversed);
    }

    private void indexApproval(String approvalId, String sessionId, SessionTree tree) {
        tree.approvalIds.add(approvalId);
        CopyOnWriteArrayList<String> owners = approvalToSessions.computeIfAbsent(
                approvalId, ignored -> new CopyOnWriteArrayList<>());
        owners.addIfAbsent(sessionId);
    }

    private void removeApprovalIndexEntries(String sessionId, Set<String> approvalIds) {
        for (String approvalId : approvalIds) {
            CopyOnWriteArrayList<String> owners = approvalToSessions.get(approvalId);
            if (owners != null) {
                owners.remove(sessionId);
                if (owners.isEmpty()) {
                    approvalToSessions.remove(approvalId, owners);
                }
            }
        }
    }

    private record ForkSnapshot(SessionHeader header, List<SessionEntry> branch, String effectiveFromEntryId) {}

    private static final class SessionTree {
        final SessionHeader header;
        final Map<String, SessionEntry> entries = new LinkedHashMap<>();
        final Set<String> approvalIds = new HashSet<>();
        String leafId;
        String windowStartEntryId;
        BranchSnapshot headSnapshot = BranchSnapshot.EMPTY;
        Instant updatedAt;
        long fencingEpoch;

        SessionTree(SessionHeader header) {
            this.header = header;
            this.updatedAt = header.createdAt();
        }
    }
}
