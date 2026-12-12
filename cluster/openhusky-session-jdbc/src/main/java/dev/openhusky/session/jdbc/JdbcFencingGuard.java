package dev.openhusky.session.jdbc;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Optional transactional fencing guard invoked by {@link JdbcSessionStore} inside the caller's
 * active JDBC transaction before locking {@code openhusky_sessions}.
 */
@FunctionalInterface
public interface JdbcFencingGuard {

    /**
     * Locks and returns the authoritative minimum fencing epoch for {@code sessionId}
     * on the caller's active JDBC transaction BEFORE {@code openhusky_sessions} is locked.
     * Returns {@code 0L} if no external lease record exists.
     */
    long lockAndReadAuthoritativeEpoch(Connection conn, String sessionId) throws SQLException;
}
