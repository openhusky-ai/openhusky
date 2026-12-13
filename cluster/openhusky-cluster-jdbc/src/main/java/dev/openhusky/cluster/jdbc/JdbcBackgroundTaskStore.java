package dev.openhusky.cluster.jdbc;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.subagent.BackgroundTaskRecord;
import dev.openhusky.core.subagent.BackgroundTaskStatus;
import dev.openhusky.core.subagent.BackgroundTaskStore;
import dev.openhusky.core.subagent.ParentClosePolicy;
import dev.openhusky.core.subagent.SubagentDeliveryMode;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.JdbcSupport;
import dev.openhusky.session.jdbc.SqlDialect;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Pure-JDBC durable {@link BackgroundTaskStore} backed by {@code openhusky_background_tasks}
 * (RFC-018 §3.2 &amp; §3.4).
 *
 * <p>Provides atomic CAS status transitions ({@link #markTerminalIfRunning},
 * {@link #markSuspendedIfRunning}, {@link #markResumedRunning}) and stale-heartbeat orphan
 * detection across PostgreSQL, MySQL 8+, and H2.</p>
 */
public final class JdbcBackgroundTaskStore implements BackgroundTaskStore {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private static final String SELECT_COLUMNS =
            "task_id, parent_session_id, child_session_id, subagent_name, tenant_id, principal_id, "
                    + "prompt, status, delivery_mode, parent_close_policy, result_text, error_message, "
                    + "details_json, owner_instance_id, heartbeat_at, created_at, updated_at, completed_at, "
                    + "delegation_depth";

    private final DataSource dataSource;
    private final SqlDialect dialect;
    private final String tablePrefix;
    private final String tasksTable;
    private final Clock clock;

    private JdbcBackgroundTaskStore(Builder builder) {
        this.dataSource = Objects.requireNonNull(builder.dataSource, "dataSource");
        this.dialect = builder.dialect != null ? builder.dialect : SqlDialect.detect(this.dataSource);
        this.tablePrefix = SqlDialect.normalizeTablePrefix(builder.tablePrefix);
        this.tasksTable = this.tablePrefix + "background_tasks";
        this.clock = builder.clock != null ? builder.clock : Clock.systemUTC();
        if (builder.schemaAutoInit) {
            JdbcClusterSchema.initBackgroundTaskTable(this.dataSource, this.dialect, this.tablePrefix);
        }
    }

    public static Builder builder(DataSource dataSource) {
        return new Builder(dataSource);
    }

    public JdbcDialect dialect() {
        return dialect instanceof JdbcDialect jd ? jd : null;
    }

    public SqlDialect sqlDialect() {
        return dialect;
    }

    @Override
    public void create(BackgroundTaskRecord record) {
        Objects.requireNonNull(record, "record");
        String sql = "INSERT INTO " + tasksTable + " (" + SELECT_COLUMNS + ")"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.taskId());
            ps.setString(2, record.parentSessionId());
            ps.setString(3, record.childSessionId());
            ps.setString(4, record.subagentName());
            ps.setString(5, record.tenantId());
            ps.setString(6, record.principalId());
            ps.setString(7, record.prompt());
            ps.setString(8, record.status().name());
            ps.setString(9, record.deliveryMode().name());
            ps.setString(10, record.parentClosePolicy().name());
            ps.setString(11, record.resultText());
            ps.setString(12, record.errorMessage());
            ps.setString(13, encodeDetails(record.details()));
            ps.setString(14, record.ownerInstanceId());
            JdbcSupport.setTimestampUtc(ps, 15, truncateMicros(record.heartbeatAt()));
            JdbcSupport.setTimestampUtc(ps, 16, truncateMicros(record.createdAt()));
            JdbcSupport.setTimestampUtc(ps, 17, truncateMicros(record.updatedAt()));
            JdbcSupport.setTimestampUtc(ps, 18, truncateMicros(record.completedAt()));
            ps.setInt(19, record.delegationDepth());
            ps.executeUpdate();
        } catch (SQLException e) {
            if (dialect.isDuplicateKeyException(e)) {
                throw new IllegalStateException("Background task already exists: " + record.taskId(), e);
            }
            throw new IllegalStateException("JDBC error creating background task " + record.taskId(), e);
        }
    }

    @Override
    public Optional<BackgroundTaskRecord> get(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        String sql = "SELECT " + SELECT_COLUMNS + " FROM " + tasksTable + " WHERE task_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapRow(rs));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error reading background task " + taskId, e);
        }
    }

    @Override
    public List<BackgroundTaskRecord> listByParentSession(String parentSessionId) {
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return List.of();
        }
        String sql = "SELECT " + SELECT_COLUMNS + " FROM " + tasksTable
                + " WHERE parent_session_id = ? ORDER BY created_at ASC, task_id ASC";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, parentSessionId);
            List<BackgroundTaskRecord> result = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(mapRow(rs));
                }
            }
            return result.isEmpty() ? List.of() : List.copyOf(result);
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "JDBC error listing background tasks for parent session " + parentSessionId, e);
        }
    }

    @Override
    public int countRunningByParentSession(String parentSessionId) {
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return 0;
        }
        String sql = "SELECT COUNT(*) FROM " + tasksTable
                + " WHERE parent_session_id = ? AND status = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, parentSessionId);
            ps.setString(2, BackgroundTaskStatus.RUNNING.name());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "JDBC error counting running background tasks for parent session " + parentSessionId, e);
        }
    }

    @Override
    public int countTotalByParentSession(String parentSessionId) {
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return 0;
        }
        String sql = "SELECT COUNT(*) FROM " + tasksTable + " WHERE parent_session_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, parentSessionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "JDBC error counting total background tasks for parent session " + parentSessionId, e);
        }
    }

    @Override
    public int countRunningGlobal() {
        String sql = "SELECT COUNT(*) FROM " + tasksTable + " WHERE status = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, BackgroundTaskStatus.RUNNING.name());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error counting global running background tasks", e);
        }
    }

    @Override
    public boolean updateHeartbeat(String taskId, String ownerInstanceId, Instant heartbeatAt) {
        if (taskId == null || taskId.isBlank()) {
            return false;
        }
        Instant effective = truncateMicros(heartbeatAt != null ? heartbeatAt : clock.instant());
        String sql = ownerInstanceId != null
                ? "UPDATE " + tasksTable + " SET heartbeat_at = ?, updated_at = ?"
                        + " WHERE task_id = ? AND status = ? AND owner_instance_id = ?"
                : "UPDATE " + tasksTable + " SET heartbeat_at = ?, updated_at = ?"
                        + " WHERE task_id = ? AND status = ? AND owner_instance_id IS NULL";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            JdbcSupport.setTimestampUtc(ps, 1, effective);
            JdbcSupport.setTimestampUtc(ps, 2, effective);
            ps.setString(3, taskId);
            ps.setString(4, BackgroundTaskStatus.RUNNING.name());
            if (ownerInstanceId != null) {
                ps.setString(5, ownerInstanceId);
            }
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error updating heartbeat for background task " + taskId, e);
        }
    }

    @Override
    public boolean markTerminalIfRunningAndBound(String taskId, String expectedDurableTurnId,
                                                  BackgroundTaskStatus status, String resultText, String errorMessage,
                                                  Map<String, Object> details, Instant completedAt) {
        Objects.requireNonNull(status, "status");
        if (!status.isTerminal()) {
            throw new IllegalArgumentException("Status must be terminal: " + status);
        }
        if (taskId == null || taskId.isBlank()) {
            return false;
        }
        Instant effective = truncateMicros(completedAt != null ? completedAt : clock.instant());

        return JdbcSupport.inTransaction(dataSource, conn -> {
            StringBuilder selectSql = new StringBuilder("SELECT status, details_json FROM ")
                    .append(SqlDialect.formatTableWithLockHint(tasksTable, dialect))
                    .append(" WHERE task_id = ?");
            dialect.appendForUpdate(selectSql);
            BackgroundTaskStatus currentStatus;
            Map<String, Object> currentDetails;
            try (PreparedStatement ps = conn.prepareStatement(selectSql.toString())) {
                ps.setString(1, taskId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return false;
                    }
                    currentStatus = BackgroundTaskStatus.valueOf(rs.getString(1));
                    currentDetails = decodeDetails(rs.getString(2));
                    if (expectedDurableTurnId != null && !expectedDurableTurnId.equals(currentDetails.get("durableTurnId"))) {
                        return false;
                    }
                }
            }

            boolean eligible = currentStatus == BackgroundTaskStatus.RUNNING
                    || (status == BackgroundTaskStatus.CANCELLED
                    && currentStatus == BackgroundTaskStatus.SUSPENDED_WAITING_APPROVAL);
            if (!eligible) {
                return false;
            }

            Map<String, Object> mergedDetails = mergeDetails(currentDetails, details);
            String updateSql = "UPDATE " + tasksTable
                    + " SET status = ?, result_text = ?, error_message = ?, details_json = ?,"
                    + " updated_at = ?, completed_at = ?"
                    + " WHERE task_id = ? AND status = ?";
            try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                ps.setString(1, status.name());
                ps.setString(2, resultText);
                ps.setString(3, errorMessage);
                ps.setString(4, encodeDetails(mergedDetails));
                JdbcSupport.setTimestampUtc(ps, 5, effective);
                JdbcSupport.setTimestampUtc(ps, 6, effective);
                ps.setString(7, taskId);
                ps.setString(8, currentStatus.name());
                return ps.executeUpdate() == 1;
            }
        }, "Failed to transition background task " + taskId + " to " + status);
    }

    @Override
    public boolean markSuspendedIfRunningAndBound(String taskId, String expectedDurableTurnId,
                                                   String approvalId, String toolName, Instant updatedAt) {
        if (taskId == null || taskId.isBlank()) {
            return false;
        }
        Instant effective = truncateMicros(updatedAt != null ? updatedAt : clock.instant());

        return JdbcSupport.inTransaction(dataSource, conn -> {
            StringBuilder selectSql = new StringBuilder("SELECT status, details_json FROM ")
                    .append(SqlDialect.formatTableWithLockHint(tasksTable, dialect))
                    .append(" WHERE task_id = ?");
            dialect.appendForUpdate(selectSql);
            BackgroundTaskStatus currentStatus;
            Map<String, Object> currentDetails;
            try (PreparedStatement ps = conn.prepareStatement(selectSql.toString())) {
                ps.setString(1, taskId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return false;
                    }
                    currentStatus = BackgroundTaskStatus.valueOf(rs.getString(1));
                    currentDetails = decodeDetails(rs.getString(2));
                    if (expectedDurableTurnId != null && !expectedDurableTurnId.equals(currentDetails.get("durableTurnId"))) {
                        return false;
                    }
                }
            }
            if (currentStatus != BackgroundTaskStatus.RUNNING) {
                return false;
            }

            Map<String, Object> extra = new LinkedHashMap<>();
            if (approvalId != null) {
                extra.put("approvalId", approvalId);
            }
            if (toolName != null) {
                extra.put("approvalToolName", toolName);
            }
            Map<String, Object> mergedDetails = mergeDetails(currentDetails, extra);

            String updateSql = "UPDATE " + tasksTable
                    + " SET status = ?, details_json = ?, updated_at = ?, completed_at = NULL"
                    + " WHERE task_id = ? AND status = ?";
            try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                ps.setString(1, BackgroundTaskStatus.SUSPENDED_WAITING_APPROVAL.name());
                ps.setString(2, encodeDetails(mergedDetails));
                JdbcSupport.setTimestampUtc(ps, 3, effective);
                ps.setString(4, taskId);
                ps.setString(5, BackgroundTaskStatus.RUNNING.name());
                return ps.executeUpdate() == 1;
            }
        }, "Failed to suspend background task " + taskId);
    }

    @Override
    public boolean markResumedRunning(String taskId, String ownerInstanceId, Instant heartbeatAt, Map<String, Object> details) {
        if (taskId == null || taskId.isBlank()) {
            return false;
        }
        Instant effective = truncateMicros(heartbeatAt != null ? heartbeatAt : clock.instant());
        String sql = "UPDATE " + tasksTable
                + " SET status = ?, error_message = NULL, owner_instance_id = ?,"
                + " heartbeat_at = ?, updated_at = ?, completed_at = NULL"
                + (details == null ? "" : ", details_json = ?")
                + " WHERE task_id = ? AND status <> ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, BackgroundTaskStatus.RUNNING.name());
            ps.setString(2, ownerInstanceId);
            JdbcSupport.setTimestampUtc(ps, 3, effective);
            JdbcSupport.setTimestampUtc(ps, 4, effective);
            int index = 5;
            if (details != null) {
                ps.setString(index++, encodeDetails(details));
            }
            ps.setString(index++, taskId);
            ps.setString(index, BackgroundTaskStatus.RUNNING.name());
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error resuming background task " + taskId, e);
        }
    }

    @Override
    public List<BackgroundTaskRecord> findStaleRunning(Instant heartbeatBefore, int limit) {
        Objects.requireNonNull(heartbeatBefore, "heartbeatBefore");
        if (limit <= 0) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("SELECT " + SELECT_COLUMNS + " FROM " + tasksTable
                + " WHERE status = ? AND heartbeat_at < ?"
                + " ORDER BY heartbeat_at ASC, task_id ASC");
        dialect.appendLimitOffset(sql, false);
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setString(1, BackgroundTaskStatus.RUNNING.name());
            JdbcSupport.setTimestampUtc(ps, 2, truncateMicros(heartbeatBefore));
            ps.setInt(3, limit);
            List<BackgroundTaskRecord> result = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(mapRow(rs));
                }
            }
            return result.isEmpty() ? List.of() : List.copyOf(result);
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error querying stale background tasks", e);
        }
    }

    private static BackgroundTaskRecord mapRow(ResultSet rs) throws SQLException {
        return new BackgroundTaskRecord(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getString(7),
                BackgroundTaskStatus.valueOf(rs.getString(8)),
                SubagentDeliveryMode.valueOf(rs.getString(9)),
                ParentClosePolicy.valueOf(rs.getString(10)),
                rs.getString(11),
                rs.getString(12),
                decodeDetails(rs.getString(13)),
                rs.getString(14),
                JdbcSupport.getInstantUtc(rs, 15),
                JdbcSupport.getInstantUtc(rs, 16),
                JdbcSupport.getInstantUtc(rs, 17),
                JdbcSupport.getInstantUtc(rs, 18),
                rs.getInt(19)
        );
    }

    private static String encodeDetails(Map<String, Object> details) {
        if (details == null || details.isEmpty()) {
            return null;
        }
        try {
            return MAPPER.writeValueAsString(details);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize background task details JSON", e);
        }
    }

    private static Map<String, Object> decodeDetails(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = MAPPER.readValue(json, MAP_TYPE);
            return (parsed == null || parsed.isEmpty()) ? Map.of() : parsed;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Corrupted background task details JSON", e);
        }
    }

    private static Map<String, Object> mergeDetails(Map<String, Object> base, Map<String, Object> extra) {
        if ((base == null || base.isEmpty()) && (extra == null || extra.isEmpty())) {
            return Map.of();
        }
        Map<String, Object> merged = new LinkedHashMap<>();
        if (base != null) {
            merged.putAll(base);
        }
        if (extra != null) {
            merged.putAll(extra);
        }
        return merged;
    }

    private static Instant truncateMicros(Instant instant) {
        return instant == null ? null : instant.truncatedTo(ChronoUnit.MICROS);
    }

    public static final class Builder {
        private final DataSource dataSource;
        private SqlDialect dialect;
        private String tablePrefix = JdbcDialect.DEFAULT_TABLE_PREFIX;
        private boolean schemaAutoInit = false;
        private Clock clock = Clock.systemUTC();

        private Builder(DataSource dataSource) {
            this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        }

        public Builder dialect(JdbcDialect dialect) {
            return dialect((SqlDialect) dialect);
        }

        public Builder dialect(SqlDialect dialect) {
            this.dialect = dialect;
            return this;
        }

        public Builder tablePrefix(String tablePrefix) {
            this.tablePrefix = SqlDialect.normalizeTablePrefix(tablePrefix);
            return this;
        }

        public Builder schemaAutoInit(boolean schemaAutoInit) {
            this.schemaAutoInit = schemaAutoInit;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        public JdbcBackgroundTaskStore build() {
            return new JdbcBackgroundTaskStore(this);
        }
    }
}
