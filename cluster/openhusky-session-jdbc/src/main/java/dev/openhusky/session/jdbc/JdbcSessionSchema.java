package dev.openhusky.session.jdbc;

import dev.openhusky.session.SessionException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Multi-dialect idempotent DDL initializer for {@link JdbcSessionStore}.
 */
final class JdbcSessionSchema {

    private JdbcSessionSchema() {}

    static void initialize(
            DataSource dataSource,
            SqlDialect dialect,
            String tablePrefix,
            String sessionsTable,
            String entriesTable
    ) {
        String textType = dialect.longTextTypeSql();
        String tsType = dialect.timestampTypeSql();
        String idPk = dialect.identityPrimaryKeySql();
        String createPrefix = dialect.createTableIfNotExistsPrefix();
        String tableSuffix = dialect.createTableSuffixSql();

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute(createPrefix + sessionsTable + " ("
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
                    + "head_snapshot_json " + textType + " NOT NULL, "
                    + "entry_count INT NOT NULL DEFAULT 0, "
                    + "fencing_epoch BIGINT NOT NULL DEFAULT 0, "
                    + "metadata_json " + textType + ", "
                    + "created_at " + tsType + " NOT NULL, "
                    + "updated_at " + tsType + " NOT NULL"
                    + ")" + tableSuffix);

            SqlDialect.createIndexIdempotent(st, dialect,
                    "idx_" + tablePrefix + "sessions_tenant_updated",
                    sessionsTable,
                    "tenant_id, updated_at DESC");
            SqlDialect.createIndexIdempotent(st, dialect,
                    "idx_" + tablePrefix + "sessions_key",
                    sessionsTable,
                    "session_key");
            SqlDialect.createIndexIdempotent(st, dialect,
                    "idx_" + tablePrefix + "sessions_parent",
                    sessionsTable,
                    "parent_session_id");

            st.execute(createPrefix + entriesTable + " ("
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
                    + ")" + tableSuffix);

            SqlDialect.createIndexIdempotent(st, dialect,
                    "idx_" + tablePrefix + "entries_session_seq",
                    entriesTable,
                    "session_id, seq_no");
            SqlDialect.createIndexIdempotent(st, dialect,
                    "idx_" + tablePrefix + "entries_approval",
                    entriesTable,
                    "approval_id");
        } catch (SQLException e) {
            throw new SessionException("Failed to initialize JDBC session schema", e);
        }
    }
}
