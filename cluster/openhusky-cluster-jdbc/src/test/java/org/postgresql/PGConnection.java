package org.postgresql;

import java.sql.SQLException;

/**
 * Minimal test stub matching the {@code org.postgresql.PGConnection} method invoked reflectively
 * by {@code JdbcNudgeDispatcher}.
 */
public interface PGConnection {
    PGNotification[] getNotifications(int timeoutMillis) throws SQLException;
}
