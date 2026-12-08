package dev.openhusky.session;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * Storage SPI for append-only tree-structured sessions.
 * Implementations can back this with memory, JSONL files, SQLite, or PostgreSQL.
 */
public interface SessionStore {

    SessionHeader create(SessionHeader header);

    Optional<SessionHeader> getHeader(String sessionId);

    /**
     * Appends an entry and advances the active leaf; if the session has not been created explicitly,
     * initializes it with {@link SessionHeader#defaults(String)}.
     */
    SessionEntry append(String sessionId, SessionEntry entry);

    /**
     * Atomically reads the current active leaf ID (or {@code null} when the session is empty),
     * invokes {@code entryFactory} with that leaf ID, validates the resulting entry's parent linkage,
     * persists it, and advances the active leaf. Prevents sibling forks under concurrent writes.
     */
    SessionEntry appendToLeaf(String sessionId, Function<String, SessionEntry> entryFactory);

    /**
     * Atomically verifies that the current active leaf equals {@code expectedLeafId}
     * (or is empty when {@code expectedLeafId == null}) before appending and advancing the leaf.
     * Throws {@link StaleSessionWriteException} on mismatch.
     */
    default SessionEntry appendToLeafIfMatch(
            String sessionId,
            String expectedLeafId,
            Function<String, SessionEntry> entryFactory
    ) {
        return appendToLeaf(sessionId, currentLeafId -> {
            if (!Objects.equals(currentLeafId, expectedLeafId)) {
                throw new StaleSessionWriteException(sessionId, expectedLeafId, null,
                        "Active leaf changed concurrently (expected=" + expectedLeafId + ", actual=" + currentLeafId + ")");
            }
            return entryFactory.apply(currentLeafId);
        });
    }

    /**
     * Fenced append: verifies that the session's persisted fencing epoch is not greater than
     * {@code expectedEpoch} (when {@code expectedEpoch > 0}) atomically with the append.
     * Prevents zombie pods resuming after GC pauses from corrupting a session taken over by another pod.
     */
    default SessionEntry appendToLeafFenced(
            String sessionId,
            long expectedEpoch,
            Function<String, SessionEntry> entryFactory
    ) {
        return appendToLeaf(sessionId, entryFactory);
    }

    Optional<String> currentLeafId(String sessionId);

    /**
     * Moves the active leaf pointer to any existing entry in the session without deleting entries.
     */
    void setLeaf(String sessionId, String leafEntryId);

    /**
     * Returns ordered entries from root to {@code leafEntryId} (or current leaf when null).
     */
    List<SessionEntry> getBranch(String sessionId, String leafEntryId);

    default List<SessionEntry> getActiveBranch(String sessionId) {
        return getBranch(sessionId, null);
    }

    /**
     * Loads the self-contained active window (starting from the latest self-contained compaction anchor
     * through {@code activeLeafId}) in O(window) time, or {@link Optional#empty()} if the session does not exist.
     */
    Optional<ActiveSessionWindow> loadActiveWindow(String sessionId);

    /**
     * Loads the O(1) session head ({@link SessionHeader}, {@code activeLeafId}, {@code fencingEpoch},
     * and folded {@link BranchSnapshot}) without scanning session entries.
     */
    default Optional<SessionHead> loadHead(String sessionId) {
        return loadActiveWindow(sessionId).map(SessionHead::fromWindow);
    }

    /**
     * Looks up the owning {@code sessionId} for a persisted {@link SessionEntry.PendingApprovalEntry}
     * by {@code approvalId} in O(1) (via index).
     */
    Optional<String> findSessionIdByApprovalId(String approvalId);

    /**
     * Returns all entries in the session tree in append order for UI branch rendering, export, and audit.
     */
    List<SessionEntry> getAllEntries(String sessionId);

    /**
     * Forks a new session containing the ancestry up to {@code fromEntryId}.
     */
    String fork(String sourceSessionId, String fromEntryId, String targetSessionId);

    /**
     * Forks a new session containing the ancestry up to {@code fromEntryId} using a custom {@link SessionHeader}.
     */
    String fork(String sourceSessionId, String fromEntryId, SessionHeader targetHeader);

    List<SessionSummary> list(SessionQuery query);

    boolean delete(String sessionId);
}
