package dev.openhusky.session.sqlite;

import dev.openhusky.session.SessionFormatException;
import dev.openhusky.session.SessionHeader;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Schema DDL, {@code user_version} validation, column migration, and connection PRAGMA helper
 * for {@link SqliteSessionStore}.
 *
 * <p>Stateless and lock-free: callers MUST hold {@link SqliteSessionStore}'s write lock when
 * invoking schema initialization.</p>
 */
final class SqliteSchemaManager {

    private SqliteSchemaManager() {}

    static void initialize(Statement st, boolean ownsDataSource) throws SQLException {
        applyConnectionPragmas(st, ownsDataSource);

        int userVersion;
        try (ResultSet rs = st.executeQuery("PRAGMA user_version")) {
            userVersion = rs.next() ? rs.getInt(1) : 0;
        }
        if (userVersion > SessionHeader.CURRENT_FORMAT_VERSION) {
            throw new SessionFormatException(
                    "Unsupported SQLite session schema user_version " + userVersion
                            + " (max supported: " + SessionHeader.CURRENT_FORMAT_VERSION
                            + "); please upgrade OpenHusky");
        }

        st.execute("""
                CREATE TABLE IF NOT EXISTS sessions (
                    id TEXT PRIMARY KEY,
                    version INTEGER NOT NULL,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    tenant_id TEXT NOT NULL,
                    principal_id TEXT NOT NULL,
                    agent_id TEXT,
                    session_key TEXT,
                    parent_session_id TEXT,
                    parent_entry_id TEXT,
                    metadata_json TEXT NOT NULL,
                    title TEXT,
                    leaf_entry_id TEXT,
                    entry_count INTEGER NOT NULL DEFAULT 0,
                    fencing_epoch INTEGER NOT NULL DEFAULT 0
                )
                """);
        ensureFencingEpochColumn(st);
        st.execute("""
                CREATE INDEX IF NOT EXISTS idx_sessions_tenant_updated
                    ON sessions (tenant_id, principal_id, updated_at DESC)
                """);
        st.execute("CREATE INDEX IF NOT EXISTS idx_sessions_key ON sessions (session_key)");
        st.execute("CREATE INDEX IF NOT EXISTS idx_sessions_parent ON sessions (parent_session_id)");
        st.execute("""
                CREATE TABLE IF NOT EXISTS session_entries (
                    seq INTEGER PRIMARY KEY AUTOINCREMENT,
                    session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
                    entry_id TEXT NOT NULL,
                    parent_id TEXT,
                    entry_type TEXT NOT NULL,
                    timestamp TEXT NOT NULL,
                    payload_json TEXT NOT NULL,
                    UNIQUE (session_id, entry_id)
                )
                """);
        st.execute("""
                CREATE INDEX IF NOT EXISTS idx_session_entries_session_seq
                    ON session_entries (session_id, seq)
                """);
        st.execute("""
                CREATE VIRTUAL TABLE IF NOT EXISTS session_entries_fts USING fts5(
                    session_id UNINDEXED,
                    entry_id UNINDEXED,
                    content,
                    tokenize='unicode61'
                )
                """);
        if (userVersion == 0) {
            st.execute("PRAGMA user_version = " + SessionHeader.CURRENT_FORMAT_VERSION);
        }
    }

    static void applyConnectionPragmas(Statement st, boolean ownsDataSource) throws SQLException {
        st.execute("PRAGMA foreign_keys = ON");
        st.execute("PRAGMA busy_timeout = 5000");
        if (ownsDataSource) {
            st.execute("PRAGMA journal_mode = WAL");
            st.execute("PRAGMA synchronous = NORMAL");
        }
    }

    private static void ensureFencingEpochColumn(Statement st) throws SQLException {
        boolean hasFencingEpoch = false;
        try (ResultSet rs = st.executeQuery("PRAGMA table_info(sessions)")) {
            while (rs.next()) {
                if ("fencing_epoch".equalsIgnoreCase(rs.getString("name"))) {
                    hasFencingEpoch = true;
                    break;
                }
            }
        }
        if (!hasFencingEpoch) {
            st.execute("ALTER TABLE sessions ADD COLUMN fencing_epoch INTEGER NOT NULL DEFAULT 0");
        }
    }
}
