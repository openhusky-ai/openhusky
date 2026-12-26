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
 * {@code classpath:META-INF/openhusky/sql} root) to apply the unified {@code V1}–{@code V5}
 * sequence spanning {@code openhusky-session-jdbc} and {@code openhusky-cluster-jdbc}:
 * {@code V1__openhusky_session.sql},
 * {@code V2__openhusky_cluster.sql},
 * {@code V3__openhusky_scheduling.sql},
 * {@code V4__openhusky_artifacts_and_memory.sql},
 * {@code V5__openhusky_durable_turns.sql}, and
 * {@code V6__openhusky_turn_interactions.sql}, and leave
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
        initDurableTurnTables(dataSource, dialect, tablePrefix);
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

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute(createPrefix + commandsTable + " ("
                    + "seq_no " + idPk + ", "
                    + "command_id VARCHAR(128) NOT NULL UNIQUE, "
                    + "session_id VARCHAR(128) NOT NULL, "
                    + "run_id VARCHAR(128), "
                    + "target_turn_id VARCHAR(96), "
                    + "target_incarnation VARCHAR(64), "
                    + "command_type VARCHAR(32) NOT NULL, "
                    + "actor_id VARCHAR(128), "
                    + "payload_json " + textType + ", "
                    + "claim_state VARCHAR(16) NOT NULL DEFAULT 'PENDING', "
                    + "claimed_generation BIGINT, "
                    + "claimed_at " + tsType + ", "
                    + "created_at " + tsType + " NOT NULL"
                    + ")" + tableSuffix);
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "ctrl_session_unclaimed",
                    commandsTable,
                    "session_id, command_type, seq_no");
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "ctrl_turn_state",
                    commandsTable,
                    "session_id, target_turn_id, claim_state, seq_no");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize JDBC control-plane schema", e);
        }
        initApprovalTable(dataSource, effectiveDialect, prefix);
    }

    public static void initApprovalTable(DataSource dataSource, JdbcDialect dialect, String tablePrefix) {
        initApprovalTable(dataSource, (SqlDialect) dialect, tablePrefix);
    }

    public static void initApprovalTable(DataSource dataSource, SqlDialect dialect, String tablePrefix) {
        Objects.requireNonNull(dataSource, "dataSource");
        SqlDialect effectiveDialect = dialect != null ? dialect : SqlDialect.detect(dataSource);
        String prefix = SqlDialect.normalizeTablePrefix(tablePrefix);
        String createPrefix = effectiveDialect.createTableIfNotExistsPrefix();
        String tableSuffix = effectiveDialect.createTableSuffixSql();
        String textType = effectiveDialect.longTextTypeSql();
        String tsType = effectiveDialect.timestampTypeSql();
        String approvalsTable = prefix + "approvals";

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute(createPrefix + approvalsTable + " ("
                    + "approval_id VARCHAR(128) PRIMARY KEY, "
                    + "session_id VARCHAR(128) NOT NULL, "
                    + "turn_id VARCHAR(96), "
                    + "decision_kind VARCHAR(16) NOT NULL, "
                    + "reason " + textType + ", "
                    + "modified_arguments_json " + textType + ", "
                    + "grant_scope VARCHAR(32) NOT NULL DEFAULT 'ONCE', "
                    + "actor_principal_id VARCHAR(128) NOT NULL, "
                    + "policy_fingerprint VARCHAR(128), "
                    + "applied_entry_id VARCHAR(128), "
                    + "decided_at " + tsType + " NOT NULL"
                    + ")" + tableSuffix);
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "approvals_turn",
                    approvalsTable,
                    "turn_id, approval_id");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize JDBC approvals schema", e);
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
                    + "incarnation VARCHAR(64), "
                    + "writer_generation BIGINT NOT NULL DEFAULT 0, "
                    + "open_spans_json " + textType + ", "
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
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "run_streams_stale",
                    streamsTable,
                    "is_terminal, updated_at");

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
                    + "occurrence_at " + tsType + ", "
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

    public static void initDurableTurnTables(DataSource dataSource, JdbcDialect dialect, String tablePrefix) {
        initDurableTurnTables(dataSource, (SqlDialect) dialect, tablePrefix);
    }

    public static void initDurableTurnTables(DataSource dataSource, SqlDialect dialect, String tablePrefix) {
        Objects.requireNonNull(dataSource, "dataSource");
        SqlDialect effectiveDialect = dialect != null ? dialect : SqlDialect.detect(dataSource);
        String prefix = SqlDialect.normalizeTablePrefix(tablePrefix);
        String createPrefix = effectiveDialect.createTableIfNotExistsPrefix();
        String tableSuffix = effectiveDialect.createTableSuffixSql();
        String idPk = effectiveDialect.identityPrimaryKeySql();
        String textType = effectiveDialect.longTextTypeSql();
        String tsType = effectiveDialect.timestampTypeSql();
        String boolType = effectiveDialect.booleanTypeSql();
        String boolTrue = effectiveDialect.booleanTrueLiteral();
        String boolFalse = effectiveDialect.booleanFalseLiteral();

        String queuesTable = prefix + "durable_session_queues";
        String turnsTable = prefix + "turns";
        String toolExecTable = prefix + "turn_tool_executions";
        String auditTable = prefix + "turn_reconciliation_audit";

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute(createPrefix + prefix + "tenant_quotas ("
                    + "tenant_id VARCHAR(255) PRIMARY KEY, "
                    + "updated_at " + tsType + " NOT NULL"
                    + ")" + tableSuffix);
            st.execute(createPrefix + queuesTable + " ("
                    + "session_id VARCHAR(128) PRIMARY KEY, "
                    + "owner_tenant_id VARCHAR(255), "
                    + "owner_principal_id VARCHAR(255), "
                    + "active_turn_id VARCHAR(96), "
                    + "next_seq_no BIGINT NOT NULL DEFAULT 1, "
                    + "durable_mode " + boolType + " NOT NULL DEFAULT " + boolTrue + ", "
                    + "quarantined " + boolType + " NOT NULL DEFAULT " + boolFalse + ", "
                    + "quarantine_reason " + textType + ", "
                    + "updated_at " + tsType + " NOT NULL"
                    + ")" + tableSuffix);
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "durable_queues_active",
                    queuesTable,
                    "quarantined, active_turn_id");

            st.execute(createPrefix + turnsTable + " ("
                    + "turn_id VARCHAR(96) PRIMARY KEY, "
                    + "execution_incarnation VARCHAR(64) NOT NULL, "
                    + "session_id VARCHAR(128) NOT NULL, "
                    + "seq_no BIGINT NOT NULL, "
                    + "tenant_id VARCHAR(128), "
                    + "principal_id VARCHAR(128), "
                    + "idempotency_key VARCHAR(128), "
                    + "payload_digest VARCHAR(64) NOT NULL, "
                    + "status VARCHAR(32) NOT NULL, "
                    + "continuation_phase VARCHAR(32) NOT NULL, "
                    + "input_json " + textType + " NOT NULL, "
                    + "source VARCHAR(64) NOT NULL DEFAULT 'USER_PROMPT', "
                    + "model_id VARCHAR(128), "
                    + "provider_id VARCHAR(128), "
                    + "profile_id VARCHAR(128), "
                    + "metadata_json " + textType + ", "
                    + "checkpoint_json " + textType + ", "
                    + "execution_generation BIGINT NOT NULL DEFAULT 0, "
                    + "recovery_attempts INT NOT NULL DEFAULT 0, "
                    + "max_attempts INT NOT NULL DEFAULT 3, "
                    + "yield_count INT NOT NULL DEFAULT 0, "
                    + "max_yields INT NOT NULL DEFAULT 5, "
                    + "turn_index INT NOT NULL DEFAULT 1, "
                    + "total_steps INT NOT NULL DEFAULT 0, "
                    + "step_in_turn INT NOT NULL DEFAULT 0, "
                    + "active_step_in_progress " + boolType + " NOT NULL DEFAULT " + boolFalse + ", "
                    + "handoff_count INT NOT NULL DEFAULT 0, "
                    + "active_profile_id VARCHAR(128), "
                    + "last_committed_entry_id VARCHAR(128), "
                    + "active_assistant_entry_id VARCHAR(128), "
                    + "active_approval_id VARCHAR(128), "
                    + "unknown_tool_call_id VARCHAR(128), "
                    + "input_tokens BIGINT NOT NULL DEFAULT 0, "
                    + "output_tokens BIGINT NOT NULL DEFAULT 0, "
                    + "total_tokens BIGINT NOT NULL DEFAULT 0, "
                    + "total_cost_usd DOUBLE PRECISION NOT NULL DEFAULT 0, "
                    + "deadline_at " + tsType + ", "
                    + "owner_instance_id VARCHAR(128), "
                    + "lease_fencing_token BIGINT NOT NULL DEFAULT 0, "
                    + "lease_heartbeat_at " + tsType + ", "
                    + "next_attempt_at " + tsType + " NOT NULL, "
                    + "cancel_requested " + boolType + " NOT NULL DEFAULT " + boolFalse + ", "
                    + "cancel_reason " + textType + ", "
                    + "termination_reason VARCHAR(64), "
                    + "final_output_text " + textType + ", "
                    + "error_code VARCHAR(64), "
                    + "error_message " + textType + ", "
                    + "created_at " + tsType + " NOT NULL, "
                    + "updated_at " + tsType + " NOT NULL, "
                    + "started_at " + tsType + ", "
                    + "completed_at " + tsType + ", "
                    + "CONSTRAINT uq_" + prefix + "turns_session_seq UNIQUE (session_id, seq_no), "
                    + "CONSTRAINT uq_" + prefix + "turns_idem UNIQUE (session_id, idempotency_key)"
                    + ")" + tableSuffix);
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "turns_queued_due",
                    turnsTable,
                    "status, next_attempt_at, session_id, seq_no");
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "turns_session_status_seq",
                    turnsTable,
                    "session_id, status, seq_no");
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "turns_running_hb",
                    turnsTable,
                    "status, lease_heartbeat_at");
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "turns_tenant_status",
                    turnsTable,
                    "tenant_id, status");
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "turns_terminal_cleanup",
                    turnsTable,
                    "status, completed_at");

            st.execute(createPrefix + toolExecTable + " ("
                    + "turn_id VARCHAR(96) NOT NULL, "
                    + "assistant_message_entry_id VARCHAR(128) NOT NULL, "
                    + "tool_call_id VARCHAR(128) NOT NULL, "
                    + "step_index INT NOT NULL, "
                    + "tool_name VARCHAR(128) NOT NULL, "
                    + "approval_id VARCHAR(128), "
                    + "effective_arguments_json " + textType + ", "
                    + "effective_args_digest VARCHAR(64) NOT NULL, "
                    + "durable_idempotency_key VARCHAR(128) NOT NULL, "
                    + "recovery_policy_snapshot VARCHAR(32) NOT NULL, "
                    + "status VARCHAR(32) NOT NULL, "
                    + "execution_generation BIGINT NOT NULL, "
                    + "lease_fencing_token BIGINT NOT NULL, "
                    + "state_patch_entry_id VARCHAR(128), "
                    + "state_patch_applied " + boolType + " NOT NULL DEFAULT " + boolFalse + ", "
                    + "result_payload_json " + textType + ", "
                    + "created_at " + tsType + " NOT NULL, "
                    + "updated_at " + tsType + " NOT NULL, "
                    + "PRIMARY KEY (turn_id, assistant_message_entry_id, tool_call_id)"
                    + ")" + tableSuffix);

            st.execute(createPrefix + auditTable + " ("
                    + "audit_id " + idPk + ", "
                    + "turn_id VARCHAR(96) NOT NULL, "
                    + "assistant_message_entry_id VARCHAR(128) NOT NULL, "
                    + "tool_call_id VARCHAR(128) NOT NULL, "
                    + "resolution_type VARCHAR(32) NOT NULL, "
                    + "operator_principal_id VARCHAR(128) NOT NULL, "
                    + "audit_reason " + textType + " NOT NULL, "
                    + "created_at " + tsType + " NOT NULL"
                    + ")" + tableSuffix);
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "turn_recon_audit_turn",
                    auditTable,
                    "turn_id, created_at");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize JDBC durable turn schema", e);
        }
        initApprovalTable(dataSource, effectiveDialect, prefix);
    }

    /**
     * Initializes the V6 {@code {prefix}turn_interactions} table with FK cascade to {@code {prefix}turns}
     * (RFC-033 §4.2).
     */
    public static void initInteractionTable(DataSource dataSource, SqlDialect dialect, String tablePrefix) {
        Objects.requireNonNull(dataSource, "dataSource");
        SqlDialect effectiveDialect = dialect != null ? dialect : SqlDialect.detect(dataSource);
        String prefix = SqlDialect.normalizeTablePrefix(tablePrefix);
        String createPrefix = effectiveDialect.createTableIfNotExistsPrefix();
        String tableSuffix = effectiveDialect.createTableSuffixSql();
        String textType = effectiveDialect.longTextTypeSql();
        String tsType = effectiveDialect.timestampTypeSql();
        String turnsTable = prefix + "turns";
        String interTable = prefix + "turn_interactions";

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute(createPrefix + interTable + " ("
                    + "interaction_id VARCHAR(96) PRIMARY KEY, "
                    + "turn_id VARCHAR(96) NOT NULL, "
                    + "execution_incarnation VARCHAR(64) NOT NULL, "
                    + "assistant_message_entry_id VARCHAR(128) NOT NULL, "
                    + "tool_call_id VARCHAR(128) NOT NULL, "
                    + "kind VARCHAR(16) NOT NULL, "
                    + "version INT NOT NULL DEFAULT 1, "
                    + "plan_json " + textType + " NOT NULL, "
                    + "adapter_id VARCHAR(128), "
                    + "policy_fingerprint VARCHAR(128), "
                    + "active_profile_id VARCHAR(128), "
                    + "state VARCHAR(16) NOT NULL, "
                    + "dispatch_state VARCHAR(16) NOT NULL, "
                    + "next_dispatch_at " + tsType + ", "
                    + "attempts INT NOT NULL DEFAULT 0, "
                    + "claim_token VARCHAR(96), "
                    + "claim_until " + tsType + ", "
                    + "actor_id VARCHAR(255), "
                    + "request_id VARCHAR(128), "
                    + "payload_digest VARCHAR(64), "
                    + "result_json " + textType + ", "
                    + "reason_code VARCHAR(64), "
                    + "created_at " + tsType + " NOT NULL, "
                    + "expires_at " + tsType + " NOT NULL, "
                    + "resolved_at " + tsType + ", "
                    + "CONSTRAINT uq_" + prefix + "ti_inv "
                    + "UNIQUE (turn_id, execution_incarnation, assistant_message_entry_id, tool_call_id), "
                    + "CONSTRAINT fk_" + prefix + "ti_turn "
                    + "FOREIGN KEY (turn_id) REFERENCES " + turnsTable + " (turn_id) ON DELETE CASCADE"
                    + ")" + tableSuffix);
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "ti_turn_state",
                    interTable,
                    "turn_id, execution_incarnation, state");
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "ti_expires",
                    interTable,
                    "state, expires_at");
            SqlDialect.createIndexIdempotent(st, effectiveDialect,
                    "idx_" + prefix + "ti_dispatch",
                    interTable,
                    "state, dispatch_state, next_dispatch_at");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize JDBC turn interactions schema (V6)", e);
        }
    }

    /**
     * Checks whether the V6 {@code {prefix}turn_interactions} table exists with the required key columns.
     */
    public static void verifyInteractionTable(DataSource dataSource, String tablePrefix) {
        Objects.requireNonNull(dataSource, "dataSource");
        String prefix = SqlDialect.normalizeTablePrefix(tablePrefix);
        String interTable = prefix + "turn_interactions";
        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.executeQuery("SELECT interaction_id, turn_id, execution_incarnation, state, dispatch_state, "
                    + "next_dispatch_at, attempts, claim_token, claim_until, expires_at FROM "
                    + interTable + " WHERE 1 = 0").close();
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "V6 interaction table '" + interTable + "' is missing or incomplete; apply V6 migration", e);
        }
    }

    /**
     * Idempotently adds {@code durable_incarnation VARCHAR(64)} to {@code {prefix}a2a_tasks}
     * for optional A2A durable binding (RFC-033 §6.3).
     */
    public static void ensureA2aDurableBindingColumn(DataSource dataSource, SqlDialect dialect, String tablePrefix) {
        Objects.requireNonNull(dataSource, "dataSource");
        String prefix = SqlDialect.normalizeTablePrefix(tablePrefix);
        String tasksTable = prefix + "a2a_tasks";
        if (hasColumn(dataSource, tasksTable, "durable_incarnation")) {
            return;
        }
        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("ALTER TABLE " + tasksTable + " ADD COLUMN durable_incarnation VARCHAR(64)");
        } catch (SQLException e) {
            if (!hasColumn(dataSource, tasksTable, "durable_incarnation")) {
                throw new IllegalStateException(
                        "Failed to add durable_incarnation column to '" + tasksTable + "'", e);
            }
        }
    }

    /** Verifies {@code durable_incarnation} exists on {@code {prefix}a2a_tasks}. */
    public static void verifyA2aDurableBindingColumn(DataSource dataSource, String tablePrefix) {
        Objects.requireNonNull(dataSource, "dataSource");
        String prefix = SqlDialect.normalizeTablePrefix(tablePrefix);
        String tasksTable = prefix + "a2a_tasks";
        if (!hasColumn(dataSource, tasksTable, "durable_incarnation")) {
            throw new IllegalStateException(
                    "Column 'durable_incarnation' missing on '" + tasksTable + "'; apply V6 migration");
        }
    }

    private static boolean hasColumn(DataSource dataSource, String tableName, String columnName) {
        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.executeQuery("SELECT " + columnName + " FROM " + tableName + " WHERE 1 = 0").close();
            return true;
        } catch (SQLException ignored) {
            return false;
        }
    }
}
