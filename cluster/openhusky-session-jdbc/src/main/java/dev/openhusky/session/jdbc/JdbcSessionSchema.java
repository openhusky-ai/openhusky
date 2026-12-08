package dev.openhusky.session.jdbc;

import dev.openhusky.session.SessionException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Multi-dialect idempotent DDL initializer for {@link JdbcSessionStore}.
 */
final class JdbcSessionSchema {

    private JdbcSessionSchema() {}

    static void initialize(
            DataSource dataSource,
            JdbcDialect dialect,
            String tablePrefix,
            String sessionsTable,
            String entriesTable
    ) {
        String textType = dialect.textTypeSql();
        String tsType = dialect.timestampTypeSql();
        String idPk = dialect.identityPrimaryKeySql();

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS " + sessionsTable + " ("
                    + "session_id VARCHAR(128) PRIMARY KEY, "
                    + "version INT NOT NULL DEFAULT 1, "
                    + "tenant_id VARCHAR(128) NOT NULL DEFAULT 'default', "
                    + "principal_id VARCHAR(128) NOT NULL DEFAULT 'anonymous', "
                    + "agent_id VARCHAR(128), "
                    + "session_key VARCHAR(256), "
                    + "parent_session_id VARCHAR(128), "
                    + "parent_entry_id VARCHAR(128), "
                    + "title VARCHAR(512), "
                    + "active_leaf_id VARCHAR(128), "
                    + "active_leaf_seq BIGINT NOT NULL DEFAULT 0, "
                    + "window_start_entry_id VARCHAR(128), "
                    + "window_start_seq BIGINT NOT NULL DEFAULT 0, "
                    + "head_snapshot_json " + textType + ", "
                    + "entry_count INT NOT NULL DEFAULT 0, "
                    + "fencing_epoch BIGINT NOT NULL DEFAULT 0, "
                    + "metadata_json " + textType + ", "
                    + "created_at " + tsType + " NOT NULL, "
                    + "updated_at " + tsType + " NOT NULL"
                    + ")");

            ensureSessionColumns(st, sessionsTable, textType);

            JdbcDialect.createIndexIdempotent(st, dialect,
                    "idx_" + tablePrefix + "sessions_tenant_updated",
                    sessionsTable,
                    "tenant_id, updated_at DESC");
            JdbcDialect.createIndexIdempotent(st, dialect,
                    "idx_" + tablePrefix + "sessions_key",
                    sessionsTable,
                    "session_key");
            JdbcDialect.createIndexIdempotent(st, dialect,
                    "idx_" + tablePrefix + "sessions_parent",
                    sessionsTable,
                    "parent_session_id");

            st.execute("CREATE TABLE IF NOT EXISTS " + entriesTable + " ("
                    + "seq_no " + idPk + ", "
                    + "entry_id VARCHAR(128) NOT NULL, "
                    + "session_id VARCHAR(128) NOT NULL, "
                    + "parent_id VARCHAR(128), "
                    + "entry_type VARCHAR(64) NOT NULL, "
                    + "approval_id VARCHAR(128), "
                    + "payload_json " + textType + " NOT NULL, "
                    + "searchable_text " + textType + ", "
                    + "created_at " + tsType + " NOT NULL, "
                    + "CONSTRAINT uq_" + tablePrefix + "entries_sid_eid UNIQUE (session_id, entry_id), "
                    + "FOREIGN KEY (session_id) REFERENCES " + sessionsTable + " (session_id) ON DELETE CASCADE"
                    + ")");

            ensureEntryColumns(st, entriesTable);

            JdbcDialect.createIndexIdempotent(st, dialect,
                    "idx_" + tablePrefix + "entries_session_seq",
                    entriesTable,
                    "session_id, seq_no");
            JdbcDialect.createIndexIdempotent(st, dialect,
                    "idx_" + tablePrefix + "entries_approval",
                    entriesTable,
                    "approval_id");
        } catch (SQLException e) {
            throw new SessionException("Failed to initialize JDBC session schema", e);
        }
    }

    private static void ensureSessionColumns(Statement st, String sessionsTable, String textType) throws SQLException {
        Set<String> cols = readColumnNames(st, sessionsTable);
        if (!cols.contains("active_leaf_seq")) {
            st.execute("ALTER TABLE " + sessionsTable + " ADD COLUMN active_leaf_seq BIGINT NOT NULL DEFAULT 0");
        }
        if (!cols.contains("window_start_entry_id")) {
            st.execute("ALTER TABLE " + sessionsTable + " ADD COLUMN window_start_entry_id VARCHAR(128)");
        }
        if (!cols.contains("window_start_seq")) {
            st.execute("ALTER TABLE " + sessionsTable + " ADD COLUMN window_start_seq BIGINT NOT NULL DEFAULT 0");
        }
        if (!cols.contains("head_snapshot_json")) {
            st.execute("ALTER TABLE " + sessionsTable + " ADD COLUMN head_snapshot_json " + textType);
        }
    }

    private static void ensureEntryColumns(Statement st, String entriesTable) throws SQLException {
        Set<String> cols = readColumnNames(st, entriesTable);
        if (!cols.contains("approval_id")) {
            st.execute("ALTER TABLE " + entriesTable + " ADD COLUMN approval_id VARCHAR(128)");
        }
    }

    private static Set<String> readColumnNames(Statement st, String tableName) throws SQLException {
        Set<String> cols = new HashSet<>();
        try (ResultSet rs = st.executeQuery("SELECT * FROM " + tableName + " WHERE 1 = 0")) {
            ResultSetMetaData meta = rs.getMetaData();
            int count = meta.getColumnCount();
            for (int i = 1; i <= count; i++) {
                String name = meta.getColumnName(i);
                if (name != null) {
                    cols.add(name.toLowerCase(Locale.ROOT));
                }
            }
        }
        return cols;
    }
}
