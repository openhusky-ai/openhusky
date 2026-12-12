package dev.openhusky.cluster.jdbc;

import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.SqlDialect;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;

/**
 * Idempotent DDL helper for optional {@code schemaAutoInit} across PostgreSQL, MySQL, and H2.
 *
 * <p>Production deployments using Flyway or Liquibase must point at exactly one sibling dialect
 * directory ({@code classpath:META-INF/openhusky/sql/postgresql},
 * {@code classpath:META-INF/openhusky/sql/mysql}, or the portable generic
 * {@code classpath:META-INF/openhusky/sql/generic} — never the parent
 * {@code classpath:META-INF/openhusky/sql} root) to apply the unified {@code V1}–{@code V4}
 * sequence spanning {@code openhusky-session-jdbc} and {@code openhusky-cluster-jdbc}:
 * {@code V1__openhusky_session.sql},
 * {@code V2__openhusky_cluster.sql},
 * {@code V3__openhusky_scheduling.sql}, and
 * {@code V4__openhusky_artifacts_and_memory.sql}, and leave
 * {@code schemaAutoInit(false)}.</p>
 */
public final class JdbcClusterSchema {

    private JdbcClusterSchema() {}

    public static void initAll(DataSource dataSource) {
        initAll(dataSource, SqlDialect.detect(dataSource), JdbcDialect.DEFAULT_TABLE_PREFIX);
    }

    public static void initAll(DataSource dataSource, JdbcDialect dialect, String tablePrefix) {
        initAll(dataSource, (SqlDialect) dialect, tablePrefix);
    }

    public static void initAll(DataSource dataSource, SqlDialect dialect, String tablePrefix) {
        initLeaseTable(dataSource, dialect, tablePrefix);
        initControlPlaneTables(dataSource, dialect, tablePrefix);
        initEventStreamTables(dataSource, dialect, tablePrefix);
        initA2aTaskTable(dataSource, dialect, tablePrefix);
        initWakeupTables(dataSource, dialect, tablePrefix);
        initArtifactsAndMemoryTables(dataSource, dialect, tablePrefix);
    }

    public static void initLeaseTable(DataSource dataSource, JdbcDialect dialect, String tablePrefix) {
        initLeaseTable(dataSource, (SqlDialect) dialect, tablePrefix);
    }

    public static void initLeaseTable(DataSource dataSource, SqlDialect dialect, String tablePrefix) {
        Objects.requireNonNull(dataSource, "dataSource");
        SqlDialect effectiveDialect = dialect != null ? dialect : SqlDialect.detect(dataSource);
        String prefix = SqlDialect.normalizeTablePrefix(tablePrefix);
        String createPrefix = effectiveDialect.createTableIfNotExistsPrefix();
        String tableSuffix = effectiveDialect.createTableSuffixSql();
        String tsType = effectiveDialect.timestampTypeSql();
        String leasesTable = prefix + "session_leases";

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute(createPrefix + leasesTable + " ("
                    + "session_id VARCHAR(128) PRIMARY KEY, "
                    + "owner_id VARCHAR(128) NOT NULL, "
                    + "operation VARCHAR(64) NOT NULL, "
                    + "fencing_token BIGINT NOT NULL, "
                    + "expires_at " + tsType + " NOT NULL, "
                    + "updated_at " + tsType + " NOT NULL"
                    + ")" + tableSuffix);
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "leases_owner",
                    leasesTable,
                    "owner_id");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize JDBC lease schema", e);
        }
    }

    public static void initControlPlaneTables(DataSource dataSource, JdbcDialect dialect, String tablePrefix) {
        initControlPlaneTables(dataSource, (SqlDialect) dialect, tablePrefix);
    }

    public static void initControlPlaneTables(DataSource dataSource, SqlDialect dialect, String tablePrefix) {
        Objects.requireNonNull(dataSource, "dataSource");
        SqlDialect effectiveDialect = dialect != null ? dialect : SqlDialect.detect(dataSource);
        String prefix = SqlDialect.normalizeTablePrefix(tablePrefix);
        String createPrefix = effectiveDialect.createTableIfNotExistsPrefix();
        String tableSuffix = effectiveDialect.createTableSuffixSql();
        String idPk = effectiveDialect.identityPrimaryKeySql();
        String textType = effectiveDialect.longTextTypeSql();
        String tsType = effectiveDialect.timestampTypeSql();
        String commandsTable = prefix + "control_commands";
        String claimsTable = prefix + "approval_claims";

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute(createPrefix + commandsTable + " ("
                    + "seq_no " + idPk + ", "
                    + "command_id VARCHAR(128) NOT NULL UNIQUE, "
                    + "session_id VARCHAR(128) NOT NULL, "
                    + "run_id VARCHAR(128), "
                    + "command_type VARCHAR(32) NOT NULL, "
                    + "actor_id VARCHAR(128), "
                    + "payload_json " + textType + ", "
                    + "claimed_at " + tsType + ", "
                    + "created_at " + tsType + " NOT NULL"
                    + ")" + tableSuffix);
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "ctrl_session_unclaimed",
                    commandsTable,
                    "session_id, command_type, seq_no");

            st.execute(createPrefix + claimsTable + " ("
                    + "approval_id VARCHAR(128) PRIMARY KEY, "
                    + "session_id VARCHAR(128) NOT NULL, "
                    + "claimed_by VARCHAR(128) NOT NULL, "
                    + "claimed_at " + tsType + " NOT NULL"
                    + ")" + tableSuffix);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize JDBC control-plane schema", e);
        }
    }

    public static void initEventStreamTables(DataSource dataSource, JdbcDialect dialect, String tablePrefix) {
        initEventStreamTables(dataSource, (SqlDialect) dialect, tablePrefix);
    }

    public static void initEventStreamTables(DataSource dataSource, SqlDialect dialect, String tablePrefix) {
        Objects.requireNonNull(dataSource, "dataSource");
        SqlDialect effectiveDialect = dialect != null ? dialect : SqlDialect.detect(dataSource);
        String prefix = SqlDialect.normalizeTablePrefix(tablePrefix);
        String createPrefix = effectiveDialect.createTableIfNotExistsPrefix();
        String tableSuffix = effectiveDialect.createTableSuffixSql();
        String textType = effectiveDialect.longTextTypeSql();
        String tsType = effectiveDialect.timestampTypeSql();
        String boolType = effectiveDialect.booleanTypeSql();
        String boolFalse = effectiveDialect.booleanFalseLiteral();
        String streamsTable = prefix + "run_streams";
        String eventsTable = prefix + "run_events";

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute(createPrefix + streamsTable + " ("
                    + "run_id VARCHAR(128) PRIMARY KEY, "
                    + "thread_id VARCHAR(128), "
                    + "last_seq BIGINT NOT NULL DEFAULT 0, "
                    + "trimmed_through_seq BIGINT NOT NULL DEFAULT 0, "
                    + "is_terminal " + boolType + " NOT NULL DEFAULT " + boolFalse + ", "
                    + "terminal_at " + tsType + ", "
                    + "created_at " + tsType + " NOT NULL, "
                    + "updated_at " + tsType + " NOT NULL"
                    + ")" + tableSuffix);
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "run_streams_thread",
                    streamsTable,
                    "thread_id, is_terminal, updated_at DESC");
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "run_streams_terminal",
                    streamsTable,
                    "is_terminal, terminal_at");

            st.execute(createPrefix + eventsTable + " ("
                    + "run_id VARCHAR(128) NOT NULL, "
                    + "seq_id BIGINT NOT NULL, "
                    + "event_type VARCHAR(64) NOT NULL, "
                    + "payload_json " + textType + " NOT NULL, "
                    + "is_terminal " + boolType + " NOT NULL DEFAULT " + boolFalse + ", "
                    + "created_at " + tsType + " NOT NULL, "
                    + "PRIMARY KEY (run_id, seq_id)"
                    + ")" + tableSuffix);
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "run_events_created",
                    eventsTable,
                    "created_at");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize JDBC event-stream schema", e);
        }
    }

    public static void initA2aTaskTable(DataSource dataSource, JdbcDialect dialect, String tablePrefix) {
        initA2aTaskTable(dataSource, (SqlDialect) dialect, tablePrefix);
    }

    public static void initA2aTaskTable(DataSource dataSource, SqlDialect dialect, String tablePrefix) {
        Objects.requireNonNull(dataSource, "dataSource");
        SqlDialect effectiveDialect = dialect != null ? dialect : SqlDialect.detect(dataSource);
        String prefix = SqlDialect.normalizeTablePrefix(tablePrefix);
        String createPrefix = effectiveDialect.createTableIfNotExistsPrefix();
        String tableSuffix = effectiveDialect.createTableSuffixSql();
        String textType = effectiveDialect.longTextTypeSql();
        String tsType = effectiveDialect.timestampTypeSql();
        String tasksTable = prefix + "a2a_tasks";

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute(createPrefix + tasksTable + " ("
                    + "task_id VARCHAR(128) PRIMARY KEY, "
                    + "context_id VARCHAR(128) NOT NULL, "
                    + "state VARCHAR(32) NOT NULL, "
                    + "owner_principal_json " + textType + ", "
                    + "task_json " + textType + " NOT NULL, "
                    + "created_at " + tsType + " NOT NULL, "
                    + "updated_at " + tsType + " NOT NULL"
                    + ")" + tableSuffix);
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "a2a_tasks_context",
                    tasksTable,
                    "context_id, updated_at DESC");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize JDBC A2A task schema", e);
        }
    }

    public static void initWakeupTables(DataSource dataSource, JdbcDialect dialect, String tablePrefix) {
        initWakeupTables(dataSource, (SqlDialect) dialect, tablePrefix);
    }

    public static void initWakeupTables(DataSource dataSource, SqlDialect dialect, String tablePrefix) {
        initBackgroundTaskTable(dataSource, dialect, tablePrefix);
        initScheduleTable(dataSource, dialect, tablePrefix);
    }

    public static void initBackgroundTaskTable(DataSource dataSource, JdbcDialect dialect, String tablePrefix) {
        initBackgroundTaskTable(dataSource, (SqlDialect) dialect, tablePrefix);
    }

    public static void initBackgroundTaskTable(DataSource dataSource, SqlDialect dialect, String tablePrefix) {
        Objects.requireNonNull(dataSource, "dataSource");
        SqlDialect effectiveDialect = dialect != null ? dialect : SqlDialect.detect(dataSource);
        String prefix = SqlDialect.normalizeTablePrefix(tablePrefix);
        String createPrefix = effectiveDialect.createTableIfNotExistsPrefix();
        String tableSuffix = effectiveDialect.createTableSuffixSql();
        String textType = effectiveDialect.longTextTypeSql();
        String tsType = effectiveDialect.timestampTypeSql();
        String tasksTable = prefix + "background_tasks";

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute(createPrefix + tasksTable + " ("
                    + "task_id VARCHAR(128) PRIMARY KEY, "
                    + "parent_session_id VARCHAR(128) NOT NULL, "
                    + "child_session_id VARCHAR(128) NOT NULL, "
                    + "subagent_name VARCHAR(128) NOT NULL, "
                    + "tenant_id VARCHAR(128), "
                    + "principal_id VARCHAR(128), "
                    + "prompt " + textType + " NOT NULL, "
                    + "status VARCHAR(32) NOT NULL, "
                    + "delivery_mode VARCHAR(32) NOT NULL, "
                    + "parent_close_policy VARCHAR(32) NOT NULL, "
                    + "result_text " + textType + ", "
                    + "error_message " + textType + ", "
                    + "details_json " + textType + ", "
                    + "owner_instance_id VARCHAR(128), "
                    + "heartbeat_at " + tsType + " NOT NULL, "
                    + "created_at " + tsType + " NOT NULL, "
                    + "updated_at " + tsType + " NOT NULL, "
                    + "completed_at " + tsType + ", "
                    + "delegation_depth INT NOT NULL DEFAULT 0"
                    + ")" + tableSuffix);
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "bg_tasks_parent",
                    tasksTable,
                    "parent_session_id, created_at");
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "bg_tasks_status_hb",
                    tasksTable,
                    "status, heartbeat_at");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize JDBC background task schema", e);
        }
    }

    public static void initScheduleTable(DataSource dataSource, JdbcDialect dialect, String tablePrefix) {
        initScheduleTable(dataSource, (SqlDialect) dialect, tablePrefix);
    }

    public static void initScheduleTable(DataSource dataSource, SqlDialect dialect, String tablePrefix) {
        Objects.requireNonNull(dataSource, "dataSource");
        SqlDialect effectiveDialect = dialect != null ? dialect : SqlDialect.detect(dataSource);
        String prefix = SqlDialect.normalizeTablePrefix(tablePrefix);
        String createPrefix = effectiveDialect.createTableIfNotExistsPrefix();
        String tableSuffix = effectiveDialect.createTableSuffixSql();
        String textType = effectiveDialect.longTextTypeSql();
        String tsType = effectiveDialect.timestampTypeSql();
        String boolType = effectiveDialect.booleanTypeSql();
        String boolFalse = effectiveDialect.booleanFalseLiteral();
        String schedulesTable = prefix + "schedules";

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute(createPrefix + schedulesTable + " ("
                    + "schedule_id VARCHAR(128) PRIMARY KEY, "
                    + "session_id VARCHAR(128) NOT NULL, "
                    + "tenant_id VARCHAR(128), "
                    + "principal_id VARCHAR(128), "
                    + "kind VARCHAR(32) NOT NULL, "
                    + "cron_expression VARCHAR(128), "
                    + "interval_seconds BIGINT, "
                    + "timezone VARCHAR(64) NOT NULL DEFAULT 'UTC', "
                    + "prompt " + textType + " NOT NULL, "
                    + "delivery_mode VARCHAR(32) NOT NULL, "
                    + "overlap_policy VARCHAR(32) NOT NULL, "
                    + "quiet_on_no_action " + boolType + " NOT NULL DEFAULT " + boolFalse + ", "
                    + "discard_on_abort " + boolType + " NOT NULL DEFAULT " + boolFalse + ", "
                    + "cancel_condition_type VARCHAR(32) NOT NULL DEFAULT 'NONE', "
                    + "cancel_condition_target VARCHAR(128), "
                    + "status VARCHAR(32) NOT NULL, "
                    + "next_run_at " + tsType + ", "
                    + "last_run_at " + tsType + ", "
                    + "fire_count INT NOT NULL DEFAULT 0, "
                    + "max_fires INT NOT NULL DEFAULT 0, "
                    + "expires_at " + tsType + ", "
                    + "jitter_max_ms BIGINT NOT NULL DEFAULT 0, "
                    + "consecutive_failures INT NOT NULL DEFAULT 0, "
                    + "max_failures INT NOT NULL DEFAULT 5, "
                    + "last_error " + textType + ", "
                    + "claimed_by VARCHAR(128), "
                    + "claim_expires_at " + tsType + ", "
                    + "dedup_key VARCHAR(128), "
                    + "active_dedup_key VARCHAR(128), "
                    + "metadata_json " + textType + ", "
                    + "created_at " + tsType + " NOT NULL, "
                    + "updated_at " + tsType + " NOT NULL, "
                    + "CONSTRAINT uq_" + prefix + "schedules_active_dedup UNIQUE (session_id, active_dedup_key)"
                    + ")" + tableSuffix);
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "schedules_due",
                    schedulesTable,
                    "status, next_run_at");
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "schedules_session",
                    schedulesTable,
                    "session_id, status, created_at");
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "schedules_tenant",
                    schedulesTable,
                    "tenant_id, status");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize JDBC schedule schema", e);
        }
        initScheduleQuotaLockTable(dataSource, effectiveDialect, prefix);
        initWakeupCounterTable(dataSource, effectiveDialect, prefix);
    }

    public static void initScheduleQuotaLockTable(DataSource dataSource, JdbcDialect dialect, String tablePrefix) {
        initScheduleQuotaLockTable(dataSource, (SqlDialect) dialect, tablePrefix);
    }

    public static void initScheduleQuotaLockTable(DataSource dataSource, SqlDialect dialect, String tablePrefix) {
        Objects.requireNonNull(dataSource, "dataSource");
        SqlDialect effectiveDialect = dialect != null ? dialect : SqlDialect.detect(dataSource);
        String prefix = SqlDialect.normalizeTablePrefix(tablePrefix);
        String createPrefix = effectiveDialect.createTableIfNotExistsPrefix();
        String tableSuffix = effectiveDialect.createTableSuffixSql();
        String tsType = effectiveDialect.timestampTypeSql();
        String locksTable = prefix + "schedule_quota_locks";

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute(createPrefix + locksTable + " ("
                    + "scope_type VARCHAR(16) NOT NULL, "
                    + "scope_key VARCHAR(128) NOT NULL, "
                    + "updated_at " + tsType + " NOT NULL, "
                    + "PRIMARY KEY (scope_type, scope_key)"
                    + ")" + tableSuffix);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize JDBC schedule quota lock schema", e);
        }
    }

    public static void initWakeupCounterTable(DataSource dataSource, JdbcDialect dialect, String tablePrefix) {
        initWakeupCounterTable(dataSource, (SqlDialect) dialect, tablePrefix);
    }

    public static void initWakeupCounterTable(DataSource dataSource, SqlDialect dialect, String tablePrefix) {
        Objects.requireNonNull(dataSource, "dataSource");
        SqlDialect effectiveDialect = dialect != null ? dialect : SqlDialect.detect(dataSource);
        String prefix = SqlDialect.normalizeTablePrefix(tablePrefix);
        String createPrefix = effectiveDialect.createTableIfNotExistsPrefix();
        String tableSuffix = effectiveDialect.createTableSuffixSql();
        String tsType = effectiveDialect.timestampTypeSql();
        String countersTable = prefix + "session_wakeup_counters";

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute(createPrefix + countersTable + " ("
                    + "session_id VARCHAR(128) PRIMARY KEY, "
                    + "autonomous_count INT NOT NULL DEFAULT 0, "
                    + "updated_at " + tsType + " NOT NULL"
                    + ")" + tableSuffix);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize JDBC wakeup counter schema", e);
        }
    }

    public static void initArtifactsAndMemoryTables(DataSource dataSource, JdbcDialect dialect, String tablePrefix) {
        initArtifactsAndMemoryTables(dataSource, (SqlDialect) dialect, tablePrefix);
    }

    public static void initArtifactsAndMemoryTables(DataSource dataSource, SqlDialect dialect, String tablePrefix) {
        initArtifactTable(dataSource, dialect, tablePrefix);
        initMemoryTable(dataSource, dialect, tablePrefix);
    }

    public static void initArtifactTable(DataSource dataSource, JdbcDialect dialect, String tablePrefix) {
        initArtifactTable(dataSource, (SqlDialect) dialect, tablePrefix);
    }

    public static void initArtifactTable(DataSource dataSource, SqlDialect dialect, String tablePrefix) {
        Objects.requireNonNull(dataSource, "dataSource");
        SqlDialect effectiveDialect = dialect != null ? dialect : SqlDialect.detect(dataSource);
        String prefix = SqlDialect.normalizeTablePrefix(tablePrefix);
        String createPrefix = effectiveDialect.createTableIfNotExistsPrefix();
        String tableSuffix = effectiveDialect.createTableSuffixSql();
        String textType = effectiveDialect.longTextTypeSql();
        String binaryType = effectiveDialect.binaryTypeSql();
        String tsType = effectiveDialect.timestampTypeSql();
        String artifactsTable = prefix + "artifacts";

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute(createPrefix + artifactsTable + " ("
                    + "artifact_id VARCHAR(128) PRIMARY KEY, "
                    + "tenant_id VARCHAR(128) NOT NULL, "
                    + "principal_id VARCHAR(128) NOT NULL, "
                    + "session_id VARCHAR(128) NOT NULL, "
                    + "visibility VARCHAR(16) NOT NULL, "
                    + "idempotency_key VARCHAR(191) NULL, "
                    + "name VARCHAR(255) NOT NULL, "
                    + "content_type VARCHAR(128) NOT NULL, "
                    + "byte_size BIGINT NOT NULL, "
                    + "sha256 VARCHAR(64) NULL, "
                    + "attributes_json " + textType + " NULL, "
                    + "content_bytes " + binaryType + " NOT NULL, "
                    + "created_at " + tsType + " NOT NULL, "
                    + "expires_at " + tsType + " NULL, "
                    + "CONSTRAINT uq_" + prefix + "artifacts_idem "
                    + "UNIQUE (tenant_id, principal_id, session_id, visibility, idempotency_key)"
                    + ")" + tableSuffix);
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "artifacts_scope",
                    artifactsTable,
                    "tenant_id, visibility, principal_id, session_id, created_at DESC");
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "artifacts_expires",
                    artifactsTable,
                    "expires_at");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize JDBC artifact schema", e);
        }
    }

    public static void initMemoryTable(DataSource dataSource, JdbcDialect dialect, String tablePrefix) {
        initMemoryTable(dataSource, (SqlDialect) dialect, tablePrefix);
    }

    public static void initMemoryTable(DataSource dataSource, SqlDialect dialect, String tablePrefix) {
        Objects.requireNonNull(dataSource, "dataSource");
        SqlDialect effectiveDialect = dialect != null ? dialect : SqlDialect.detect(dataSource);
        String prefix = SqlDialect.normalizeTablePrefix(tablePrefix);
        String createPrefix = effectiveDialect.createTableIfNotExistsPrefix();
        String tableSuffix = effectiveDialect.createTableSuffixSql();
        String textType = effectiveDialect.longTextTypeSql();
        String tsType = effectiveDialect.timestampTypeSql();
        String memoriesTable = prefix + "memories";

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute(createPrefix + memoriesTable + " ("
                    + "memory_id VARCHAR(128) PRIMARY KEY, "
                    + "tenant_id VARCHAR(128) NOT NULL, "
                    + "principal_id VARCHAR(128) NOT NULL, "
                    + "agent_id VARCHAR(128) NOT NULL, "
                    + "namespace VARCHAR(64) NOT NULL, "
                    + "memory_key VARCHAR(128) NOT NULL, "
                    + "content " + textType + " NOT NULL, "
                    + "tags_json " + textType + " NULL, "
                    + "tags_search VARCHAR(1024) NOT NULL DEFAULT '', "
                    + "metadata_json " + textType + " NULL, "
                    + "created_at " + tsType + " NOT NULL, "
                    + "updated_at " + tsType + " NOT NULL, "
                    + "expires_at " + tsType + " NULL, "
                    + "CONSTRAINT uq_" + prefix + "memories_scope_key "
                    + "UNIQUE (tenant_id, principal_id, agent_id, namespace, memory_key)"
                    + ")" + tableSuffix);
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "memories_scope_upd",
                    memoriesTable,
                    "tenant_id, principal_id, agent_id, namespace, updated_at DESC");
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "memories_principal",
                    memoriesTable,
                    "tenant_id, principal_id");
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "memories_expires",
                    memoriesTable,
                    "expires_at");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize JDBC memory schema", e);
        }
    }
}
