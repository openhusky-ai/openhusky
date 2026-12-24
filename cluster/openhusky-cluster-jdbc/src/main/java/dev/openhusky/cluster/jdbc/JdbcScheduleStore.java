package dev.openhusky.cluster.jdbc;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.schedule.OverlapPolicy;
import dev.openhusky.core.schedule.ScheduleDeliveryMode;
import dev.openhusky.core.schedule.ScheduleKind;
import dev.openhusky.core.schedule.ScheduleQuotas;
import dev.openhusky.core.schedule.ScheduleRecord;
import dev.openhusky.core.schedule.ScheduleStatus;
import dev.openhusky.core.schedule.ScheduleStore;
import dev.openhusky.core.schedule.ScheduleWakeupChannel;
import dev.openhusky.core.schedule.TimerCondition;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.JdbcSupport;
import dev.openhusky.session.jdbc.SqlDialect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Pure-JDBC durable {@link ScheduleStore} backed by {@code openhusky_schedules} (RFC-019 §4.4).
 *
 * <p>Key multi-pod guarantees:</p>
 * <ul>
 *   <li>Atomic per-session and per-tenant {@link ScheduleQuotas} enforcement inside {@link #create}.</li>
 *   <li>Portable active-only {@code (session_id, active_dedup_key)} uniqueness: {@code active_dedup_key}
 *       is cleared to {@code NULL} on every terminal transition so {@code dedupKey} can be cleanly reused.</li>
 *   <li>Multi-pod clock-skew resistance: when {@code clock == null} (production default) and
 *       {@code nowOverride == null}, {@link #claimDue} reads database server {@code CURRENT_TIMESTAMP}
 *       within the same transaction.</li>
 *   <li>Dialect-safe {@code FOR UPDATE SKIP LOCKED} claiming and {@code claimed_by} claim fencing
 *       across PostgreSQL 12+, MySQL 8+, and H2 2.3+.</li>
 * </ul>
 */
public final class JdbcScheduleStore implements ScheduleStore {

    /**
     * Conservative upper bound for MySQL {@code TIMESTAMP(6)} (Y2038 limit is 2038-01-19T03:14:07.999999Z).
     */
    public static final Instant MYSQL_MAX_TIMESTAMP = Instant.parse("2038-01-19T00:00:00Z");

    private static final Logger LOG = LoggerFactory.getLogger(JdbcScheduleStore.class);
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private static final String SELECT_COLUMNS =
            "schedule_id, session_id, tenant_id, principal_id, kind, cron_expression, interval_seconds, "
                    + "timezone, prompt, delivery_mode, overlap_policy, quiet_on_no_action, discard_on_abort, "
                    + "cancel_condition_type, cancel_condition_target, status, next_run_at, last_run_at, "
                    + "fire_count, max_fires, expires_at, jitter_max_ms, consecutive_failures, max_failures, "
                    + "last_error, claimed_by, claim_expires_at, dedup_key, metadata_json, created_at, updated_at";

    private static final String INSERT_COLUMNS =
            "schedule_id, session_id, tenant_id, principal_id, kind, cron_expression, interval_seconds, "
                    + "timezone, prompt, delivery_mode, overlap_policy, quiet_on_no_action, discard_on_abort, "
                    + "cancel_condition_type, cancel_condition_target, status, next_run_at, last_run_at, "
                    + "fire_count, max_fires, expires_at, jitter_max_ms, consecutive_failures, max_failures, "
                    + "last_error, claimed_by, claim_expires_at, dedup_key, active_dedup_key, metadata_json, "
                    + "created_at, updated_at";

    private final DataSource dataSource;
    private final SqlDialect dialect;
    private final String tablePrefix;
    private final String schedulesTable;
    private final String quotaLocksTable;
    private final String countersTable;
    private final Clock clock;
    private final ScheduleWakeupChannel wakeupChannel;

    private JdbcScheduleStore(Builder builder) {
        this.dataSource = Objects.requireNonNull(builder.dataSource, "dataSource");
        this.dialect = builder.dialect != null ? builder.dialect : SqlDialect.detect(this.dataSource);
        this.tablePrefix = SqlDialect.normalizeTablePrefix(builder.tablePrefix);
        this.schedulesTable = this.tablePrefix + "schedules";
        this.quotaLocksTable = this.tablePrefix + "schedule_quota_locks";
        this.countersTable = this.tablePrefix + "session_wakeup_counters";
        this.clock = builder.clock;
        this.wakeupChannel = builder.wakeupChannel;
        if (builder.schemaAutoInit) {
            JdbcClusterSchema.initScheduleTable(this.dataSource, this.dialect, this.tablePrefix);
        }
    }

    @Override
    public Optional<ScheduleWakeupChannel> wakeupChannel() {
        return Optional.ofNullable(wakeupChannel);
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
    public ScheduleRecord create(ScheduleRecord record, ScheduleQuotas quotas) {
        Objects.requireNonNull(record, "record");
        ScheduleQuotas effectiveQuotas = quotas != null ? quotas : ScheduleQuotas.unlimited();

        Instant nextRunAt = truncateMicros(record.nextRunAt());
        Instant lastRunAt = truncateMicros(record.lastRunAt());
        Instant expiresAt = truncateMicros(record.expiresAt());
        Instant claimExpiresAt = truncateMicros(record.claimExpiresAt());
        Instant createdAt = truncateMicros(record.createdAt());
        Instant updatedAt = truncateMicros(record.updatedAt());

        validateMysqlTimestamp("nextRunAt", nextRunAt);
        validateMysqlTimestamp("lastRunAt", lastRunAt);
        validateMysqlTimestamp("expiresAt", expiresAt);
        validateMysqlTimestamp("claimExpiresAt", claimExpiresAt);
        validateMysqlTimestamp("createdAt", createdAt);
        validateMysqlTimestamp("updatedAt", updatedAt);

        String rawDedupKey = (record.dedupKey() != null && !record.dedupKey().isBlank())
                ? record.dedupKey()
                : null;
        String activeDedupKey = (rawDedupKey != null && record.status() == ScheduleStatus.ACTIVE)
                ? rawDedupKey
                : null;

        ScheduleRecord normalized = new ScheduleRecord(
                record.scheduleId(),
                record.sessionId(),
                record.tenantId(),
                record.principalId(),
                record.kind(),
                record.cronExpression(),
                record.intervalSeconds(),
                record.timezone(),
                record.prompt(),
                record.deliveryMode(),
                record.overlapPolicy(),
                record.quietOnNoAction(),
                record.discardOnAbort(),
                record.cancelConditionType(),
                record.cancelConditionTarget(),
                record.status(),
                nextRunAt,
                lastRunAt,
                record.fireCount(),
                record.maxFires(),
                expiresAt,
                record.jitterMaxMs(),
                record.consecutiveFailures(),
                record.maxFailures(),
                record.lastError(),
                record.claimedBy(),
                claimExpiresAt,
                rawDedupKey,
                record.metadata(),
                createdAt,
                updatedAt
        );

        Instant lockTs = updatedAt != null ? updatedAt : createdAt;

        try {
            ScheduleRecord stored = JdbcSupport.inTransaction(
                    dataSource,
                    conn -> {
                        // Lock quota scope rows FIRST before any plain SELECT (critical for InnoDB REPEATABLE READ)
                        if (normalized.status() == ScheduleStatus.ACTIVE) {
                            if (normalized.tenantId() != null && !normalized.tenantId().isBlank()) {
                                acquireQuotaLock(conn, "TENANT", normalized.tenantId(), lockTs);
                            }
                            acquireQuotaLock(conn, "SESSION", normalized.sessionId(), lockTs);
                        }

                        if (rawDedupKey != null) {
                            Optional<ScheduleRecord> existing = findActiveByDedupKey(conn, normalized.sessionId(), rawDedupKey);
                            if (existing.isPresent()) {
                                return existing.get();
                            }
                        }

                        if (normalized.status() == ScheduleStatus.ACTIVE) {
                            int sessionActive = countActiveBySessionInternal(conn, normalized.sessionId());
                            if (sessionActive >= effectiveQuotas.maxActivePerSession()) {
                                throw new IllegalStateException(
                                        "Maximum active schedules per session (" + effectiveQuotas.maxActivePerSession()
                                                + ") reached for session '" + normalized.sessionId() + "'");
                            }
                            if (normalized.tenantId() != null && !normalized.tenantId().isBlank()) {
                                int tenantActive = countActiveByTenantInternal(conn, normalized.tenantId());
                                if (tenantActive >= effectiveQuotas.maxActivePerTenant()) {
                                    throw new IllegalStateException(
                                            "Maximum active schedules per tenant (" + effectiveQuotas.maxActivePerTenant()
                                                    + ") reached for tenant '" + normalized.tenantId() + "'");
                                }
                            }
                        }

                        insertRecord(conn, normalized, activeDedupKey);
                        return normalized;
                    },
                    8,
                    e -> e instanceof LockRowRaceSignal || isTransientDeadlock(e),
                    e -> {
                        if (e instanceof DuplicateKeySignal dks) {
                            return dks;
                        }
                        if (e instanceof RuntimeException re) {
                            return re;
                        }
                        return new IllegalStateException("Failed to create schedule " + normalized.scheduleId(), e);
                    },
                    () -> new IllegalStateException(
                            "Failed to acquire schedule quota lock after retries for schedule " + normalized.scheduleId()));
            // 仅新插入 ACTIVE 记录且事务提交成功后才发送通知，重复幂等返回或失败回滚均不发送。
            if (stored == normalized && normalized.status() == ScheduleStatus.ACTIVE) {
                notifyScheduleChangedBestEffort();
            }
            return stored;
        } catch (DuplicateKeySignal dup) {
            if (rawDedupKey != null) {
                Optional<ScheduleRecord> concurrentExisting = findActiveByDedupKey(normalized.sessionId(), rawDedupKey);
                if (concurrentExisting.isPresent()) {
                    return concurrentExisting.get();
                }
            }
            throw new IllegalStateException("Schedule already exists: " + normalized.scheduleId(), dup.getCause());
        }
    }

    @Override
    public Optional<ScheduleRecord> get(String scheduleId) {
        if (scheduleId == null || scheduleId.isBlank()) {
            return Optional.empty();
        }
        String sql = "SELECT " + SELECT_COLUMNS + " FROM " + schedulesTable + " WHERE schedule_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, scheduleId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapRow(rs));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error reading schedule " + scheduleId, e);
        }
    }

    @Override
    public List<ScheduleRecord> listBySession(String sessionId, boolean activeOnly) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        String sql = activeOnly
                ? "SELECT " + SELECT_COLUMNS + " FROM " + schedulesTable
                        + " WHERE session_id = ? AND status = ? ORDER BY created_at ASC, schedule_id ASC"
                : "SELECT " + SELECT_COLUMNS + " FROM " + schedulesTable
                        + " WHERE session_id = ? ORDER BY created_at ASC, schedule_id ASC";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            if (activeOnly) {
                ps.setString(2, ScheduleStatus.ACTIVE.name());
            }
            List<ScheduleRecord> result = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(mapRow(rs));
                }
            }
            return result.isEmpty() ? List.of() : List.copyOf(result);
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error listing schedules for session " + sessionId, e);
        }
    }

    @Override
    public int countActiveBySession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        try (Connection conn = dataSource.getConnection()) {
            return countActiveBySessionInternal(conn, sessionId);
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error counting active schedules for session " + sessionId, e);
        }
    }

    @Override
    public int countActiveByTenant(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return 0;
        }
        try (Connection conn = dataSource.getConnection()) {
            return countActiveByTenantInternal(conn, tenantId);
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error counting active schedules for tenant " + tenantId, e);
        }
    }

    @Override
    public boolean cancel(String scheduleId, String sessionId, Instant now) {
        if (scheduleId == null || scheduleId.isBlank() || sessionId == null || sessionId.isBlank()) {
            return false;
        }
        String sql = "UPDATE " + schedulesTable
                + " SET status = ?, next_run_at = NULL, claimed_by = NULL, claim_expires_at = NULL,"
                + " active_dedup_key = NULL, updated_at = ?"
                + " WHERE schedule_id = ? AND session_id = ? AND status = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            Instant effectiveNow = resolveNow(conn, now);
            ps.setString(1, ScheduleStatus.CANCELLED.name());
            JdbcSupport.setTimestampUtc(ps, 2, effectiveNow);
            ps.setString(3, scheduleId);
            ps.setString(4, sessionId);
            ps.setString(5, ScheduleStatus.ACTIVE.name());
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error cancelling schedule " + scheduleId, e);
        }
    }

    @Override
    public int cancelAllBySession(String sessionId, Instant now) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        String sql = "UPDATE " + schedulesTable
                + " SET status = ?, next_run_at = NULL, claimed_by = NULL, claim_expires_at = NULL,"
                + " active_dedup_key = NULL, updated_at = ?"
                + " WHERE session_id = ? AND status = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            Instant effectiveNow = resolveNow(conn, now);
            ps.setString(1, ScheduleStatus.CANCELLED.name());
            JdbcSupport.setTimestampUtc(ps, 2, effectiveNow);
            ps.setString(3, sessionId);
            ps.setString(4, ScheduleStatus.ACTIVE.name());
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error cancelling all schedules for session " + sessionId, e);
        }
    }

    @Override
    public int cancelAbortableBySession(String sessionId, Instant now) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        String sql = "UPDATE " + schedulesTable
                + " SET status = ?, next_run_at = NULL, claimed_by = NULL, claim_expires_at = NULL,"
                + " active_dedup_key = NULL, updated_at = ?"
                + " WHERE session_id = ? AND status = ? AND discard_on_abort = " + dialect.booleanTrueLiteral();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            Instant effectiveNow = resolveNow(conn, now);
            ps.setString(1, ScheduleStatus.CANCELLED.name());
            JdbcSupport.setTimestampUtc(ps, 2, effectiveNow);
            ps.setString(3, sessionId);
            ps.setString(4, ScheduleStatus.ACTIVE.name());
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error cancelling abortable schedules for session " + sessionId, e);
        }
    }

    @Override
    public int cancelMatchingCondition(String sessionId, String completedTaskId, Instant now) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        boolean hasTaskId = completedTaskId != null && !completedTaskId.isBlank();
        String sql = hasTaskId
                ? "UPDATE " + schedulesTable
                        + " SET status = ?, next_run_at = NULL, claimed_by = NULL, claim_expires_at = NULL,"
                        + " active_dedup_key = NULL, updated_at = ?"
                        + " WHERE session_id = ? AND status = ?"
                        + " AND (UPPER(cancel_condition_type) = ?"
                        + " OR (UPPER(cancel_condition_type) = ? AND cancel_condition_target = ?))"
                : "UPDATE " + schedulesTable
                        + " SET status = ?, next_run_at = NULL, claimed_by = NULL, claim_expires_at = NULL,"
                        + " active_dedup_key = NULL, updated_at = ?"
                        + " WHERE session_id = ? AND status = ?"
                        + " AND UPPER(cancel_condition_type) = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            Instant effectiveNow = resolveNow(conn, now);
            ps.setString(1, ScheduleStatus.CANCELLED.name());
            JdbcSupport.setTimestampUtc(ps, 2, effectiveNow);
            ps.setString(3, sessionId);
            ps.setString(4, ScheduleStatus.ACTIVE.name());
            ps.setString(5, TimerCondition.TYPE_ON_ANY_INJECT);
            if (hasTaskId) {
                ps.setString(6, TimerCondition.TYPE_ON_TASK_COMPLETED);
                ps.setString(7, completedTaskId);
            }
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "JDBC error cancelling matching condition schedules for session " + sessionId, e);
        }
    }

    @Override
    public List<ScheduleRecord> claimDue(Instant nowOverride, String ownerInstanceId, Duration claimLease, int limit) {
        Objects.requireNonNull(ownerInstanceId, "ownerInstanceId");
        Objects.requireNonNull(claimLease, "claimLease");
        if (limit <= 0) {
            return List.of();
        }

        return JdbcSupport.inTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            Instant claimUntil = truncateMicros(now.plus(claimLease));
            validateMysqlTimestamp("claimExpiresAt", claimUntil);

            StringBuilder selectSql = new StringBuilder("SELECT " + SELECT_COLUMNS + " FROM ")
                    .append(SqlDialect.formatTableWithLockHint(schedulesTable, dialect))
                    .append(" WHERE status = ? AND next_run_at IS NOT NULL AND next_run_at <= ?")
                    .append(" AND (claim_expires_at IS NULL OR claim_expires_at <= ?)")
                    .append(" ORDER BY next_run_at ASC");
            dialect.appendLimitForUpdate(selectSql, -1, true);

            List<ScheduleRecord> selected = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(selectSql.toString())) {
                ps.setString(1, ScheduleStatus.ACTIVE.name());
                JdbcSupport.setTimestampUtc(ps, 2, now);
                JdbcSupport.setTimestampUtc(ps, 3, now);
                ps.setInt(4, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        selected.add(mapRow(rs));
                    }
                }
            }

            if (selected.isEmpty()) {
                return List.of();
            }

            String updateSql = "UPDATE " + schedulesTable
                    + " SET claimed_by = ?, claim_expires_at = ?, updated_at = ?"
                    + " WHERE schedule_id = ?";
            List<ScheduleRecord> claimed = new ArrayList<>(selected.size());
            try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                for (ScheduleRecord current : selected) {
                    ps.setString(1, ownerInstanceId);
                    JdbcSupport.setTimestampUtc(ps, 2, claimUntil);
                    JdbcSupport.setTimestampUtc(ps, 3, now);
                    ps.setString(4, current.scheduleId());
                    ps.addBatch();
                    claimed.add(new ScheduleRecord(
                            current.scheduleId(),
                            current.sessionId(),
                            current.tenantId(),
                            current.principalId(),
                            current.kind(),
                            current.cronExpression(),
                            current.intervalSeconds(),
                            current.timezone(),
                            current.prompt(),
                            current.deliveryMode(),
                            current.overlapPolicy(),
                            current.quietOnNoAction(),
                            current.discardOnAbort(),
                            current.cancelConditionType(),
                            current.cancelConditionTarget(),
                            current.status(),
                            current.nextRunAt(),
                            current.lastRunAt(),
                            current.fireCount(),
                            current.maxFires(),
                            current.expiresAt(),
                            current.jitterMaxMs(),
                            current.consecutiveFailures(),
                            current.maxFailures(),
                            current.lastError(),
                            ownerInstanceId,
                            claimUntil,
                            current.dedupKey(),
                            current.metadata(),
                            current.createdAt(),
                            now
                    ));
                }
                ps.executeBatch();
            }

            return List.copyOf(claimed);
        }, "Failed to claim due schedules for owner " + ownerInstanceId);
    }

    @Override
    public boolean completeFire(String scheduleId,
                                String ownerInstanceId,
                                ScheduleStatus nextStatus,
                                Instant lastRunAt,
                                Instant nextRunAt,
                                int newFireCount,
                                Instant updatedAt) {
        Objects.requireNonNull(scheduleId, "scheduleId");
        Objects.requireNonNull(ownerInstanceId, "ownerInstanceId");
        Objects.requireNonNull(nextStatus, "nextStatus");

        Instant effectiveLastRunAt = truncateMicros(lastRunAt);
        Instant effectiveNextRunAt = nextStatus == ScheduleStatus.ACTIVE ? truncateMicros(nextRunAt) : null;
        validateMysqlTimestamp("lastRunAt", effectiveLastRunAt);
        validateMysqlTimestamp("nextRunAt", effectiveNextRunAt);

        boolean terminal = nextStatus.isTerminal();
        String sql = terminal
                ? "UPDATE " + schedulesTable
                        + " SET status = ?, next_run_at = NULL, last_run_at = ?, fire_count = ?,"
                        + " occurrence_at = NULL, consecutive_failures = 0, last_error = NULL, claimed_by = NULL,"
                        + " claim_expires_at = NULL, active_dedup_key = NULL, updated_at = ?"
                        + " WHERE schedule_id = ? AND claimed_by = ? AND status = ?"
                : "UPDATE " + schedulesTable
                        + " SET status = ?, next_run_at = ?, last_run_at = ?, fire_count = ?,"
                        + " occurrence_at = NULL, consecutive_failures = 0, last_error = NULL, claimed_by = NULL,"
                        + " claim_expires_at = NULL, updated_at = ?"
                        + " WHERE schedule_id = ? AND claimed_by = ? AND status = ?";

        boolean updated = JdbcSupport.inTransaction(dataSource, conn -> {
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                Instant effectiveUpdatedAt = resolveNow(conn, updatedAt);
                validateMysqlTimestamp("updatedAt", effectiveUpdatedAt);
                int idx = 1;
                ps.setString(idx++, nextStatus.name());
                if (!terminal) {
                    JdbcSupport.setTimestampUtc(ps, idx++, effectiveNextRunAt);
                }
                JdbcSupport.setTimestampUtc(ps, idx++, effectiveLastRunAt);
                ps.setInt(idx++, Math.max(0, newFireCount));
                JdbcSupport.setTimestampUtc(ps, idx++, effectiveUpdatedAt);
                ps.setString(idx++, scheduleId);
                ps.setString(idx++, ownerInstanceId);
                ps.setString(idx, ScheduleStatus.ACTIVE.name());
                return ps.executeUpdate() == 1;
            }
        }, "JDBC error completing fire for schedule " + scheduleId);
        if (updated && nextStatus == ScheduleStatus.ACTIVE) {
            notifyScheduleChangedBestEffort();
        }
        return updated;
    }

    @Override
    public boolean recordFailure(String scheduleId,
                                 String ownerInstanceId,
                                 ScheduleStatus nextStatus,
                                 int consecutiveFailures,
                                 Instant nextRunAt,
                                 String lastError,
                                 Instant updatedAt) {
        Objects.requireNonNull(scheduleId, "scheduleId");
        Objects.requireNonNull(ownerInstanceId, "ownerInstanceId");
        Objects.requireNonNull(nextStatus, "nextStatus");

        Instant effectiveNextRunAt = nextStatus == ScheduleStatus.ACTIVE ? truncateMicros(nextRunAt) : null;
        validateMysqlTimestamp("nextRunAt", effectiveNextRunAt);
        String normalizedError = (lastError == null || lastError.isBlank()) ? null : lastError;

        boolean terminal = nextStatus.isTerminal();
        String sql = terminal
                ? "UPDATE " + schedulesTable
                        + " SET status = ?, next_run_at = NULL, consecutive_failures = ?, last_error = ?,"
                        + " claimed_by = NULL, claim_expires_at = NULL, active_dedup_key = NULL, updated_at = ?"
                        + " WHERE schedule_id = ? AND claimed_by = ? AND status = ?"
                : "UPDATE " + schedulesTable
                        + " SET status = ?, next_run_at = ?, consecutive_failures = ?, last_error = ?,"
                        + " claimed_by = NULL, claim_expires_at = NULL, updated_at = ?"
                        + " WHERE schedule_id = ? AND claimed_by = ? AND status = ?";

        boolean updated = JdbcSupport.inTransaction(dataSource, conn -> {
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                Instant effectiveUpdatedAt = resolveNow(conn, updatedAt);
                validateMysqlTimestamp("updatedAt", effectiveUpdatedAt);
                int idx = 1;
                ps.setString(idx++, nextStatus.name());
                if (!terminal) {
                    JdbcSupport.setTimestampUtc(ps, idx++, effectiveNextRunAt);
                }
                ps.setInt(idx++, Math.max(0, consecutiveFailures));
                ps.setString(idx++, normalizedError);
                JdbcSupport.setTimestampUtc(ps, idx++, effectiveUpdatedAt);
                ps.setString(idx++, scheduleId);
                ps.setString(idx++, ownerInstanceId);
                ps.setString(idx, ScheduleStatus.ACTIVE.name());
                return ps.executeUpdate() == 1;
            }
        }, "JDBC error recording failure for schedule " + scheduleId);
        if (updated && nextStatus == ScheduleStatus.ACTIVE) {
            notifyScheduleChangedBestEffort();
        }
        return updated;
    }

    @Override
    public boolean unclaim(String scheduleId, String ownerInstanceId, Instant updatedAt) {
        if (scheduleId == null || scheduleId.isBlank() || ownerInstanceId == null || ownerInstanceId.isBlank()) {
            return false;
        }
        String sql = "UPDATE " + schedulesTable
                + " SET claimed_by = NULL, claim_expires_at = NULL, updated_at = ?"
                + " WHERE schedule_id = ? AND claimed_by = ? AND status = ?";
        boolean updated = JdbcSupport.inTransaction(dataSource, conn -> {
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                Instant effectiveUpdatedAt = resolveNow(conn, updatedAt);
                JdbcSupport.setTimestampUtc(ps, 1, effectiveUpdatedAt);
                ps.setString(2, scheduleId);
                ps.setString(3, ownerInstanceId);
                ps.setString(4, ScheduleStatus.ACTIVE.name());
                return ps.executeUpdate() == 1;
            }
        }, "JDBC error unclaiming schedule " + scheduleId);
        if (updated) {
            notifyScheduleChangedBestEffort();
        }
        return updated;
    }

    @Override
    public Optional<Instant> nextDueAt() {
        String sql = "SELECT MIN(next_run_at) FROM " + schedulesTable
                + " WHERE status = ? AND next_run_at IS NOT NULL";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, ScheduleStatus.ACTIVE.name());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.ofNullable(JdbcSupport.getInstantUtc(rs, 1));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error querying nextDueAt", e);
        }
    }

    @Override
    public Optional<ClaimWindow> nextClaimableWindow() {
        // 最早计划的可领取时间给出了上界，后续计划只需查到这个时间，复用 (status, next_run_at) 索引。
        String candidate = "CASE WHEN claim_expires_at > next_run_at THEN claim_expires_at ELSE next_run_at END";
        StringBuilder first = new StringBuilder("SELECT ").append(candidate).append(" AS upper_bound FROM ")
                .append(schedulesTable).append(" WHERE status = ? AND next_run_at IS NOT NULL ORDER BY next_run_at");
        dialect.appendLimit(first, 1);
        try (Connection conn = dataSource.getConnection()) {
            boolean useUtcDecode = clock == null && JdbcDurableSupport.usesMysqlUtcTimestamp(conn, dialect);
            String nowExpr = clock != null ? "" : JdbcDurableSupport.currentTimestampExprSql(conn, dialect) + ", ";
            String sql = "SELECT " + nowExpr + "MIN(" + candidate + ") FROM " + schedulesTable
                    + " WHERE status = ? AND next_run_at <= (" + first + ")";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, ScheduleStatus.ACTIVE.name());
                ps.setString(2, ScheduleStatus.ACTIVE.name());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    Instant now;
                    Instant nextClaimable;
                    if (clock != null) {
                        now = truncateMicros(clock.instant());
                        nextClaimable = JdbcSupport.getInstantUtc(rs, 1);
                    } else {
                        now = truncateMicros(JdbcDurableSupport.readDbCurrentTimestamp(rs, 1, useUtcDecode));
                        nextClaimable = JdbcSupport.getInstantUtc(rs, 2);
                    }
                    if (now == null) {
                        return Optional.empty();
                    }
                    return Optional.of(new ClaimWindow(now, nextClaimable));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error querying nextClaimableWindow", e);
        }
    }

    private void notifyScheduleChangedBestEffort() {
        ScheduleWakeupChannel ch = this.wakeupChannel;
        if (ch == null) {
            return;
        }
        try {
            ch.publishScheduleChanged();
        } catch (RuntimeException ex) {
            LOG.debug("Best-effort schedule change notification failed (write already committed): {}",
                    ex.getMessage());
        }
    }

    @Override
    public int getAutonomousWakeupCount(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        String sql = "SELECT autonomous_count FROM " + countersTable + " WHERE session_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Math.max(0, rs.getInt(1)) : 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "JDBC error reading autonomous wakeup count for session " + sessionId, e);
        }
    }

    @Override
    public boolean tryIncrementAutonomousWakeup(String sessionId, int maxAllowed, Instant now) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        return JdbcSupport.inTransaction(dataSource, conn -> incrementWakeup(conn, sessionId, maxAllowed, now),
                8, e -> e instanceof SQLException se && dialect.isDuplicateKeyException(se),
                "JDBC error incrementing autonomous wakeup count for session " + sessionId,
                () -> new IllegalStateException("Failed to increment autonomous wakeup count for session " + sessionId));
    }

    @Override
    public Optional<Instant> reservedDurableWakeup(ScheduleRecord claimed) {
        return durableWakeup(claimed, false, 0, null);
    }

    @Override
    public Optional<Instant> reserveDurableWakeup(ScheduleRecord claimed, int maxAllowed, Instant now) {
        return durableWakeup(claimed, true, maxAllowed, now);
    }

    private Optional<Instant> durableWakeup(ScheduleRecord claimed, boolean reserve, int maxAllowed, Instant now) {
        StringBuilder sql = new StringBuilder("SELECT occurrence_at, next_run_at FROM ")
                .append(SqlDialect.formatTableWithLockHint(schedulesTable, dialect))
                .append(" WHERE schedule_id = ? AND claimed_by = ? AND fire_count = ? AND session_id = ?");
        dialect.appendForUpdate(sql);
        return JdbcSupport.inTransaction(dataSource, conn -> {
            Instant occurrence;
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                ps.setString(1, claimed.scheduleId());
                ps.setString(2, claimed.claimedBy());
                ps.setInt(3, claimed.fireCount());
                ps.setString(4, claimed.sessionId());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) throw new IllegalStateException("Schedule claim no longer owns this occurrence");
                    Instant reserved = JdbcSupport.getInstantUtc(rs, 1);
                    if (!reserve || reserved != null) return Optional.ofNullable(reserved);
                    occurrence = JdbcSupport.getInstantUtc(rs, 2);
                }
            }
            if (!incrementWakeup(conn, claimed.sessionId(), maxAllowed, now)) return Optional.empty();
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE " + schedulesTable + " SET occurrence_at = ? WHERE schedule_id = ?")) {
                JdbcSupport.setTimestampUtc(ps, 1, occurrence);
                ps.setString(2, claimed.scheduleId());
                ps.executeUpdate();
            }
            return Optional.of(occurrence);
        }, 8, e -> e instanceof SQLException se && dialect.isDuplicateKeyException(se),
                "Failed to reserve durable wakeup", () -> new IllegalStateException("Failed to reserve durable wakeup"));
    }

    private boolean incrementWakeup(Connection conn, String sessionId, int maxAllowed, Instant now) throws SQLException {
        StringBuilder selectSqlBuilder = new StringBuilder("SELECT autonomous_count FROM ")
                .append(SqlDialect.formatTableWithLockHint(countersTable, dialect))
                .append(" WHERE session_id = ?");
        dialect.appendForUpdate(selectSqlBuilder);
        String selectSql = selectSqlBuilder.toString();
        String insertSql = "INSERT INTO " + countersTable
                + " (session_id, autonomous_count, updated_at) VALUES (?, ?, ?)";
        String updateSql = "UPDATE " + countersTable
                + " SET autonomous_count = autonomous_count + 1, updated_at = ?"
                + " WHERE session_id = ?";

        Instant effectiveNow = resolveNow(conn, now);
        validateMysqlTimestamp("updatedAt", effectiveNow);
        Integer current = null;
        try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    current = Math.max(0, rs.getInt(1));
                }
            }
        }
        if (current == null) {
            try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                ps.setString(1, sessionId);
                ps.setInt(2, 1);
                JdbcSupport.setTimestampUtc(ps, 3, effectiveNow);
                ps.executeUpdate();
            }
            return true;
        }
        if (maxAllowed > 0 && current >= maxAllowed) {
            return false;
        }
        try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
            JdbcSupport.setTimestampUtc(ps, 1, effectiveNow);
            ps.setString(2, sessionId);
            ps.executeUpdate();
        }
        return true;
    }

    @Override
    public void decrementAutonomousWakeup(String sessionId, Instant now) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        String sql = "UPDATE " + countersTable
                + " SET autonomous_count = CASE WHEN autonomous_count > 0 THEN autonomous_count - 1 ELSE 0 END,"
                + " updated_at = ?"
                + " WHERE session_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            Instant effectiveNow = resolveNow(conn, now);
            validateMysqlTimestamp("updatedAt", effectiveNow);
            JdbcSupport.setTimestampUtc(ps, 1, effectiveNow);
            ps.setString(2, sessionId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "JDBC error decrementing autonomous wakeup count for session " + sessionId, e);
        }
    }

    @Override
    public void resetAutonomousWakeupCount(String sessionId, Instant now) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        String sql = "UPDATE " + countersTable
                + " SET autonomous_count = 0, updated_at = ?"
                + " WHERE session_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            Instant effectiveNow = resolveNow(conn, now);
            validateMysqlTimestamp("updatedAt", effectiveNow);
            JdbcSupport.setTimestampUtc(ps, 1, effectiveNow);
            ps.setString(2, sessionId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "JDBC error resetting autonomous wakeup count for session " + sessionId, e);
        }
    }

    private void acquireQuotaLock(Connection conn, String scopeType, String scopeKey, Instant now) throws SQLException {
        StringBuilder selectSql = new StringBuilder("SELECT scope_key FROM ")
                .append(SqlDialect.formatTableWithLockHint(quotaLocksTable, dialect))
                .append(" WHERE scope_type = ? AND scope_key = ?");
        dialect.appendForUpdate(selectSql);
        try (PreparedStatement ps = conn.prepareStatement(selectSql.toString())) {
            ps.setString(1, scopeType);
            ps.setString(2, scopeKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return;
                }
            }
        }
        String insertSql = "INSERT INTO " + quotaLocksTable
                + " (scope_type, scope_key, updated_at) VALUES (?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
            ps.setString(1, scopeType);
            ps.setString(2, scopeKey);
            JdbcSupport.setTimestampUtc(ps, 3, now);
            ps.executeUpdate();
        } catch (SQLException e) {
            if (dialect.isDuplicateKeyException(e)) {
                throw new LockRowRaceSignal(e);
            }
            throw e;
        }
    }

    private static boolean isTransientDeadlock(Exception e) {
        if (!(e instanceof SQLException se)) {
            return false;
        }
        SQLException current = se;
        while (current != null) {
            String state = current.getSQLState();
            int code = current.getErrorCode();
            if ("40001".equals(state) || "40P01".equals(state) || code == 1213) {
                return true;
            }
            current = current.getNextException();
        }
        return false;
    }

    private void insertRecord(Connection conn, ScheduleRecord record, String activeDedupKey) throws SQLException {
        String sql = "INSERT INTO " + schedulesTable + " (" + INSERT_COLUMNS + ") VALUES ("
                + "?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, record.scheduleId());
            ps.setString(2, record.sessionId());
            ps.setString(3, record.tenantId());
            ps.setString(4, record.principalId());
            ps.setString(5, record.kind().name());
            ps.setString(6, record.cronExpression());
            if (record.intervalSeconds() != null) {
                ps.setLong(7, record.intervalSeconds());
            } else {
                ps.setNull(7, Types.BIGINT);
            }
            ps.setString(8, record.timezone());
            ps.setString(9, record.prompt());
            ps.setString(10, record.deliveryMode().name());
            ps.setString(11, record.overlapPolicy().name());
            ps.setBoolean(12, record.quietOnNoAction());
            ps.setBoolean(13, record.discardOnAbort());
            ps.setString(14, record.cancelConditionType());
            ps.setString(15, record.cancelConditionTarget());
            ps.setString(16, record.status().name());
            JdbcSupport.setTimestampUtc(ps, 17, record.nextRunAt());
            JdbcSupport.setTimestampUtc(ps, 18, record.lastRunAt());
            ps.setInt(19, record.fireCount());
            ps.setInt(20, record.maxFires());
            JdbcSupport.setTimestampUtc(ps, 21, record.expiresAt());
            ps.setLong(22, record.jitterMaxMs());
            ps.setInt(23, record.consecutiveFailures());
            ps.setInt(24, record.maxFailures());
            ps.setString(25, record.lastError());
            ps.setString(26, record.claimedBy());
            JdbcSupport.setTimestampUtc(ps, 27, record.claimExpiresAt());
            ps.setString(28, record.dedupKey());
            ps.setString(29, activeDedupKey);
            ps.setString(30, encodeMetadata(record.metadata()));
            JdbcSupport.setTimestampUtc(ps, 31, record.createdAt());
            JdbcSupport.setTimestampUtc(ps, 32, record.updatedAt());
            ps.executeUpdate();
        } catch (SQLException e) {
            if (dialect.isDuplicateKeyException(e)) {
                throw new DuplicateKeySignal(e);
            }
            throw e;
        }
    }

    private Optional<ScheduleRecord> findActiveByDedupKey(String sessionId, String dedupKey) {
        try (Connection conn = dataSource.getConnection()) {
            return findActiveByDedupKey(conn, sessionId, dedupKey);
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error querying active dedupKey for session " + sessionId, e);
        }
    }

    private Optional<ScheduleRecord> findActiveByDedupKey(Connection conn, String sessionId, String dedupKey)
            throws SQLException {
        String sql = "SELECT " + SELECT_COLUMNS + " FROM " + schedulesTable
                + " WHERE session_id = ? AND active_dedup_key = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            ps.setString(2, dedupKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapRow(rs));
            }
        }
    }

    private int countActiveBySessionInternal(Connection conn, String sessionId) throws SQLException {
        String sql = "SELECT COUNT(*) FROM " + schedulesTable
                + " WHERE session_id = ? AND status = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            ps.setString(2, ScheduleStatus.ACTIVE.name());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private int countActiveByTenantInternal(Connection conn, String tenantId) throws SQLException {
        String sql = "SELECT COUNT(*) FROM " + schedulesTable
                + " WHERE tenant_id = ? AND status = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, ScheduleStatus.ACTIVE.name());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private Instant resolveNow(Connection conn, Instant nowOverride) throws SQLException {
        return JdbcDurableSupport.resolveNow(conn, dialect, clock, nowOverride);
    }

    private void validateMysqlTimestamp(String fieldName, Instant value) {
        if (value == null) {
            return;
        }
        Optional<Instant> maxTs = dialect.maxTimestamp();
        if (maxTs.isPresent() && value.isAfter(maxTs.get())) {
            throw new IllegalArgumentException(
                    fieldName + " exceeds dialect TIMESTAMP upper bound (" + maxTs.get() + "): " + value);
        }
    }

    private static ScheduleRecord mapRow(ResultSet rs) throws SQLException {
        long intervalRaw = rs.getLong(7);
        Long intervalSeconds = rs.wasNull() ? null : intervalRaw;
        return new ScheduleRecord(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                ScheduleKind.valueOf(rs.getString(5)),
                rs.getString(6),
                intervalSeconds,
                rs.getString(8),
                rs.getString(9),
                ScheduleDeliveryMode.valueOf(rs.getString(10)),
                OverlapPolicy.valueOf(rs.getString(11)),
                rs.getBoolean(12),
                rs.getBoolean(13),
                rs.getString(14),
                rs.getString(15),
                ScheduleStatus.valueOf(rs.getString(16)),
                JdbcSupport.getInstantUtc(rs, 17),
                JdbcSupport.getInstantUtc(rs, 18),
                rs.getInt(19),
                rs.getInt(20),
                JdbcSupport.getInstantUtc(rs, 21),
                rs.getLong(22),
                rs.getInt(23),
                rs.getInt(24),
                rs.getString(25),
                rs.getString(26),
                JdbcSupport.getInstantUtc(rs, 27),
                rs.getString(28),
                decodeMetadata(rs.getString(29)),
                JdbcSupport.getInstantUtc(rs, 30),
                JdbcSupport.getInstantUtc(rs, 31)
        );
    }

    private static String encodeMetadata(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return null;
        }
        try {
            return MAPPER.writeValueAsString(metadata);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize schedule metadata JSON", e);
        }
    }

    private static Map<String, Object> decodeMetadata(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = MAPPER.readValue(json, MAP_TYPE);
            return (parsed == null || parsed.isEmpty()) ? Map.of() : parsed;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Corrupted schedule metadata JSON", e);
        }
    }

    private static Instant truncateMicros(Instant instant) {
        return instant == null ? null : instant.truncatedTo(ChronoUnit.MICROS);
    }

    private static final class DuplicateKeySignal extends RuntimeException {
        DuplicateKeySignal(SQLException cause) {
            super(cause);
        }
    }

    private static final class LockRowRaceSignal extends RuntimeException {
        LockRowRaceSignal(SQLException cause) {
            super(cause);
        }
    }

    public static final class Builder {
        private final DataSource dataSource;
        private SqlDialect dialect;
        private String tablePrefix = JdbcDialect.DEFAULT_TABLE_PREFIX;
        private boolean schemaAutoInit = false;
        private Clock clock;
        private ScheduleWakeupChannel wakeupChannel;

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

        /**
         * Optional override clock for deterministic tests. Leave unset (or {@code null}) in
         * production to use database server {@code CURRENT_TIMESTAMP} inside {@link #claimDue}.
         */
        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        /**
         * 配置可选的跨节点定时任务变更通知通道；仅在事务提交成功后做 best-effort 发布。
         */
        public Builder wakeupChannel(ScheduleWakeupChannel wakeupChannel) {
            this.wakeupChannel = wakeupChannel;
            return this;
        }

        public JdbcScheduleStore build() {
            return new JdbcScheduleStore(this);
        }
    }
}
