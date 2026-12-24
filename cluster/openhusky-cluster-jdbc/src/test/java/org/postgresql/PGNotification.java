package org.postgresql;

/**
 * Minimal test stub matching the {@code org.postgresql.PGNotification} method invoked reflectively
 * by {@code JdbcNudgeDispatcher}.
 */
public interface PGNotification {
    String getParameter();
}
