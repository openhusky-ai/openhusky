package io.github.huskyruntime.session;

import java.util.List;
import java.util.Optional;

/**
 * Storage SPI for append-only tree-structured sessions.
 * Implementations can back this with memory, JSONL files, SQLite, or PostgreSQL.
 */
public interface SessionStore {

    SessionEntry append(String sessionId, SessionEntry entry);

    Optional<String> currentLeafId(String sessionId);

    /**
     * Returns ordered entries from root to {@code leafEntryId} (or current leaf when null).
     */
    List<SessionEntry> getBranch(String sessionId, String leafEntryId);

    default List<SessionEntry> getActiveBranch(String sessionId) {
        return getBranch(sessionId, null);
    }

    /**
     * Forks a new session containing the ancestry up to {@code fromEntryId}.
     */
    String fork(String sourceSessionId, String fromEntryId, String targetSessionId);
}
