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
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * Thread-safe, virtual-thread-friendly in-memory tree {@link SessionStore}
 * using per-session {@link ReentrantLock}s.
 */
public final class InMemorySessionStore implements SessionStore {

    private final Map<String, SessionTree> sessions = new ConcurrentHashMap<>();
    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();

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
            sessions.put(sessionId, new SessionTree(header));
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
            SessionTree tree = sessions.computeIfAbsent(sessionId, id -> new SessionTree(SessionHeader.defaults(id)));
            if (tree.entries.containsKey(entry.id())) {
                throw new SessionException("Duplicate entryId '" + entry.id() + "' in session " + sessionId);
            }
            tree.entries.put(entry.id(), entry);
            tree.leafId = entry.id();
            if (entry.timestamp().isAfter(tree.updatedAt)) {
                tree.updatedAt = entry.timestamp();
            }
            return entry;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public SessionEntry appendToLeaf(String sessionId, Function<String, SessionEntry> entryFactory) {
        return appendToLeafFenced(sessionId, 0L, entryFactory);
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
            long currentEpoch = existing == null ? 0L : existing.fencingEpoch;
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
            SessionTree tree = existing != null
                    ? existing
                    : sessions.computeIfAbsent(sessionId, id -> new SessionTree(SessionHeader.defaults(id)));
            if (tree.entries.containsKey(entry.id())) {
                throw new SessionException("Duplicate entryId '" + entry.id() + "' in session " + sessionId);
            }
            tree.entries.put(entry.id(), entry);
            tree.leafId = entry.id();
            if (expectedEpoch > tree.fencingEpoch) {
                tree.fencingEpoch = expectedEpoch;
            }
            if (entry.timestamp().isAfter(tree.updatedAt)) {
                tree.updatedAt = entry.timestamp();
            }
            return entry;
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
            return sessions.remove(sessionId) != null;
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
            }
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

    private record ForkSnapshot(SessionHeader header, List<SessionEntry> branch, String effectiveFromEntryId) {}

    private static final class SessionTree {
        final SessionHeader header;
        final Map<String, SessionEntry> entries = new LinkedHashMap<>();
        String leafId;
        Instant updatedAt;
        long fencingEpoch;

        SessionTree(SessionHeader header) {
            this.header = header;
            this.updatedAt = header.createdAt();
        }
    }
}
