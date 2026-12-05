package dev.openhusky.cluster.jdbc;

import dev.openhusky.session.jdbc.JdbcDialect;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;

/**
 * Idempotent DDL helper for optional {@code schemaAutoInit} across PostgreSQL, MySQL, and H2.
 *
 * <p>Production deployments using Flyway or Liquibase can apply the packaged
 * {@code META-INF/openhusky/sql/V1__openhusky_cluster.sql} migration and leave
 * {@code schemaAutoInit(false)}.</p>
 */
public final class JdbcClusterSchema {

    private JdbcClusterSchema() {}

    public static void initAll(DataSource dataSource) {
        initAll(dataSource, JdbcDialect.detect(dataSource), JdbcDialect.DEFAULT_TABLE_PREFIX);
    }

    public static void initAll(DataSource dataSource, JdbcDialect dialect, String tablePrefix) {
        initLeaseTable(dataSource, dialect, tablePrefix);
        initControlPlaneTables(dataSource, dialect, tablePrefix);
        initEventStreamTables(dataSource, dialect, tablePrefix);
        initA2aTaskTable(dataSource, dialect, tablePrefix);
    }

    public static void initLeaseTable(DataSource dataSource, JdbcDialect dialect, String tablePrefix) {
        Objects.requireNonNull(dataSource, "dataSource");
        JdbcDialect effectiveDialect = dialect != null ? dialect : JdbcDialect.detect(dataSource);
        String prefix = JdbcDialect.normalizeTablePrefix(tablePrefix);
        String tsType = effectiveDialect.timestampTypeSql();
        String leasesTable = prefix + "session_leases";

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS " + leasesTable + " ("
                    + "session_id VARCHAR(128) PRIMARY KEY, "
                    + "owner_id VARCHAR(128) NOT NULL, "
                    + "operation VARCHAR(64) NOT NULL, "
                    + "fencing_token BIGINT NOT NULL, "
                    + "expires_at " + tsType + " NOT NULL, "
                    + "updated_at " + tsType + " NOT NULL"
                    + ")");
            JdbcDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "leases_owner",
                    leasesTable,
                    "owner_id");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize JDBC lease schema", e);
        }
    }

    public static void initControlPlaneTables(DataSource dataSource, JdbcDialect dialect, String tablePrefix) {
        Objects.requireNonNull(dataSource, "dataSource");
        JdbcDialect effectiveDialect = dialect != null ? dialect : JdbcDialect.detect(dataSource);
        String prefix = JdbcDialect.normalizeTablePrefix(tablePrefix);
        String idPk = effectiveDialect.identityPrimaryKeySql();
        String textType = effectiveDialect.textTypeSql();
        String tsType = effectiveDialect.timestampTypeSql();
        String commandsTable = prefix + "control_commands";
        String claimsTable = prefix + "approval_claims";

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS " + commandsTable + " ("
                    + "seq_no " + idPk + ", "
                    + "command_id VARCHAR(128) NOT NULL UNIQUE, "
                    + "session_id VARCHAR(128) NOT NULL, "
                    + "run_id VARCHAR(128), "
                    + "command_type VARCHAR(32) NOT NULL, "
                    + "actor_id VARCHAR(128), "
                    + "payload_json " + textType + ", "
                    + "claimed_at " + tsType + ", "
                    + "created_at " + tsType + " NOT NULL"
                    + ")");
            JdbcDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "ctrl_session_unclaimed",
                    commandsTable,
                    "session_id, command_type, seq_no");

            st.execute("CREATE TABLE IF NOT EXISTS " + claimsTable + " ("
                    + "approval_id VARCHAR(128) PRIMARY KEY, "
                    + "session_id VARCHAR(128) NOT NULL, "
                    + "claimed_by VARCHAR(128) NOT NULL, "
                    + "claimed_at " + tsType + " NOT NULL"
                    + ")");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize JDBC control-plane schema", e);
        }
    }

    public static void initEventStreamTables(DataSource dataSource, JdbcDialect dialect, String tablePrefix) {
        Objects.requireNonNull(dataSource, "dataSource");
        JdbcDialect effectiveDialect = dialect != null ? dialect : JdbcDialect.detect(dataSource);
        String prefix = JdbcDialect.normalizeTablePrefix(tablePrefix);
        String textType = effectiveDialect.textTypeSql();
        String tsType = effectiveDialect.timestampTypeSql();
        String streamsTable = prefix + "run_streams";
        String eventsTable = prefix + "run_events";

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS " + streamsTable + " ("
                    + "run_id VARCHAR(128) PRIMARY KEY, "
                    + "thread_id VARCHAR(128), "
                    + "last_seq BIGINT NOT NULL DEFAULT 0, "
                    + "trimmed_through_seq BIGINT NOT NULL DEFAULT 0, "
                    + "is_terminal BOOLEAN NOT NULL DEFAULT FALSE, "
                    + "terminal_at " + tsType + ", "
                    + "created_at " + tsType + " NOT NULL, "
                    + "updated_at " + tsType + " NOT NULL"
                    + ")");
            JdbcDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "run_streams_thread",
                    streamsTable,
                    "thread_id, is_terminal, updated_at DESC");
            JdbcDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "run_streams_terminal",
                    streamsTable,
                    "is_terminal, terminal_at");

            st.execute("CREATE TABLE IF NOT EXISTS " + eventsTable + " ("
                    + "run_id VARCHAR(128) NOT NULL, "
                    + "seq_id BIGINT NOT NULL, "
                    + "event_type VARCHAR(64) NOT NULL, "
                    + "payload_json " + textType + " NOT NULL, "
                    + "is_terminal BOOLEAN NOT NULL DEFAULT FALSE, "
                    + "created_at " + tsType + " NOT NULL, "
                    + "PRIMARY KEY (run_id, seq_id)"
                    + ")");
            JdbcDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "run_events_created",
                    eventsTable,
                    "created_at");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize JDBC event-stream schema", e);
        }
    }

    public static void initA2aTaskTable(DataSource dataSource, JdbcDialect dialect, String tablePrefix) {
        Objects.requireNonNull(dataSource, "dataSource");
        JdbcDialect effectiveDialect = dialect != null ? dialect : JdbcDialect.detect(dataSource);
        String prefix = JdbcDialect.normalizeTablePrefix(tablePrefix);
        String textType = effectiveDialect.textTypeSql();
        String tsType = effectiveDialect.timestampTypeSql();
        String tasksTable = prefix + "a2a_tasks";

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS " + tasksTable + " ("
                    + "task_id VARCHAR(128) PRIMARY KEY, "
                    + "context_id VARCHAR(128) NOT NULL, "
                    + "state VARCHAR(32) NOT NULL, "
                    + "owner_principal_json " + textType + ", "
                    + "task_json " + textType + " NOT NULL, "
                    + "created_at " + tsType + " NOT NULL, "
                    + "updated_at " + tsType + " NOT NULL"
                    + ")");
            JdbcDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "a2a_tasks_context",
                    tasksTable,
                    "context_id, updated_at DESC");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize JDBC A2A task schema", e);
        }
    }
}
