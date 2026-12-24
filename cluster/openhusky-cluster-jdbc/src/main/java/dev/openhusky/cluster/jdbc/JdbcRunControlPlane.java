package dev.openhusky.cluster.jdbc;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.durable.ApprovalDecisionKind;
import dev.openhusky.core.durable.DurableApprovalRecord;
import dev.openhusky.core.durable.TurnWakeupChannel;
import dev.openhusky.core.schedule.ScheduleWakeupChannel;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Pure-JDBC durable {@link RunControlPlane} implementing the Durable Write + Ephemeral Fast Nudge
 * architecture (RFC-014 upgraded by RFC-028 §6.3).
 *
 * <p>Commands ({@code ABORT}, {@code STEER}, {@code FOLLOW_UP}, {@code INJECT}) are persisted in
 * {@code openhusky_control_commands} with generation-bound two-phase consumption
 * ({@code PENDING -> IN_FLIGHT(generation) -> COMMITTED}) and optional {@code target_turn_id}.
 * Exactly-once HITL approval decisions and cancellations delegate to unified {@link JdbcApprovalStore}
 * ({@code openhusky_approvals}).</p>
 */
public final class JdbcRunControlPlane implements RunControlPlane, AutoCloseable {

    public static final Duration DEFAULT_POLL_INTERVAL = Duration.ofMillis(200);
    public static final Duration DEFAULT_PG_FALLBACK_POLL_INTERVAL = JdbcNudgeDispatcher.DEFAULT_PG_FALLBACK_POLL_INTERVAL;

    private static final Logger LOG = LoggerFactory.getLogger(JdbcRunControlPlane.class);
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final Pattern SAFE_CHANNEL = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]{0,62}$");

    private static final String TYPE_ABORT = "ABORT";
    private static final String TYPE_STEER = "STEER";
    private static final String TYPE_FOLLOW_UP = "FOLLOW_UP";
    private static final String TYPE_INJECT = "INJECT";
    private static final String STATE_PENDING = ClaimState.PENDING.name();
    private static final String STATE_IN_FLIGHT = ClaimState.IN_FLIGHT.name();
    private static final String STATE_COMMITTED = ClaimState.COMMITTED.name();

    private final DataSource dataSource;
    private final SqlDialect dialect;
    private final String tablePrefix;
    private final String commandsTable;
    private final JdbcApprovalStore approvalStore;
    private final Clock clock;
    private final JdbcNudgeDispatcher nudgeDispatcher;
    private final JdbcPgTurnWakeupChannel turnWakeupChannel;
    private final JdbcPgScheduleWakeupChannel scheduleWakeupChannel;

    private JdbcRunControlPlane(Builder builder) {
        this.dataSource = Objects.requireNonNull(builder.dataSource, "dataSource");
        this.dialect = builder.dialect != null ? builder.dialect : SqlDialect.detect(this.dataSource);
        this.tablePrefix = SqlDialect.normalizeTablePrefix(builder.tablePrefix);
        this.commandsTable = this.tablePrefix + "control_commands";
        this.clock = builder.clock;
        Duration pollInterval = builder.pollInterval != null ? builder.pollInterval : DEFAULT_POLL_INTERVAL;
        if (pollInterval.isZero() || pollInterval.isNegative()) {
            throw new IllegalArgumentException("pollInterval must be positive: " + pollInterval);
        }
        Duration pgFallbackPollInterval = builder.pgFallbackPollInterval != null
                ? builder.pgFallbackPollInterval
                : DEFAULT_PG_FALLBACK_POLL_INTERVAL;
        if (pgFallbackPollInterval.isZero() || pgFallbackPollInterval.isNegative()) {
            throw new IllegalArgumentException("pgFallbackPollInterval must be positive: " + pgFallbackPollInterval);
        }
        String channel = (builder.pgNotifyChannel != null && !builder.pgNotifyChannel.isBlank())
                ? builder.pgNotifyChannel.trim()
                : null;
        if (channel != null && !SAFE_CHANNEL.matcher(channel).matches()) {
            throw new IllegalArgumentException("Invalid PostgreSQL NOTIFY channel: " + builder.pgNotifyChannel);
        }
        Supplier<Connection> effectiveListenSupplier = builder.pgListenConnectionSupplier != null
                ? builder.pgListenConnectionSupplier
                : (channel != null && this.dialect.supportsPgNotify()
                        ? () -> JdbcNudgeDispatcher.openPgListenConnection(this.dataSource)
                        : null);
        this.nudgeDispatcher = builder.nudgeDispatcher != null
                ? builder.nudgeDispatcher
                : new JdbcNudgeDispatcher(
                        this.dataSource,
                        this.dialect,
                        this.commandsTable,
                        pollInterval,
                        pgFallbackPollInterval,
                        channel,
                        effectiveListenSupplier
                );
        this.turnWakeupChannel = (channel != null && this.dialect.supportsPgNotify())
                ? new JdbcPgTurnWakeupChannel(this.dataSource, this.dialect, this.nudgeDispatcher, channel)
                : null;
        this.scheduleWakeupChannel = (channel != null && this.dialect.supportsPgNotify())
                ? new JdbcPgScheduleWakeupChannel(this.dataSource, this.dialect, this.nudgeDispatcher, channel)
                : null;

        if (builder.schemaAutoInit) {
            JdbcClusterSchema.initControlPlaneTables(this.dataSource, this.dialect, this.tablePrefix);
        }

        if (builder.approvalStore != null) {
            this.approvalStore = builder.approvalStore;
        } else {
            JdbcApprovalStore.Builder approvalBuilder = JdbcApprovalStore.builder(this.dataSource)
                    .dialect(this.dialect)
                    .tablePrefix(this.tablePrefix)
                    .schemaAutoInit(false);
            if (this.clock != null) {
                approvalBuilder.clock(this.clock);
            }
            this.approvalStore = approvalBuilder.build();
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

    public JdbcApprovalStore approvalStore() {
        return approvalStore;
    }

    /**
     * Returns a {@link TurnWakeupChannel} sharing this control plane's PostgreSQL
     * {@code LISTEN/NOTIFY} connection when {@code pgNotifyChannel} is configured and supported
     * by the active {@link SqlDialect}.
     */
    public Optional<TurnWakeupChannel> turnWakeupChannel() {
        return Optional.ofNullable(turnWakeupChannel);
    }

    /**
     * 返回复用同一 PostgreSQL {@code LISTEN/NOTIFY} 连接的定时任务变更通道（若已配置且方言支持）。
     */
    public Optional<ScheduleWakeupChannel> scheduleWakeupChannel() {
        return Optional.ofNullable(scheduleWakeupChannel);
    }

    JdbcNudgeDispatcher nudgeDispatcher() {
        return nudgeDispatcher;
    }

    @Override
    public void publish(Command command) {
        publishIdempotent(command);
    }

    @Override
    public boolean publishIdempotent(Command command) {
        Objects.requireNonNull(command, "command");
        String commandType;
        String runId = null;
        String targetTurnId = null;
        String payloadJson;

        if (command instanceof Command.Abort abort) {
            commandType = TYPE_ABORT;
            runId = abort.runId();
            if (abort.targetIncarnation() != null) targetTurnId = runId;
            Map<String, Object> payload = new LinkedHashMap<>();
            if (abort.reason() != null) {
                payload.put("reason", abort.reason());
            }
            payloadJson = encodeJson(payload);
        } else if (command instanceof Command.Steer steer) {
            commandType = TYPE_STEER;
            targetTurnId = steer.targetTurnId();
            payloadJson = encodeJson(Map.of("text", steer.text()));
        } else if (command instanceof Command.FollowUp followUp) {
            commandType = TYPE_FOLLOW_UP;
            payloadJson = encodeJson(Map.of("text", followUp.text()));
        } else if (command instanceof Command.Inject inject) {
            commandType = TYPE_INJECT;
            targetTurnId = inject.targetTurnId();
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("text", inject.text());
            payload.put("source", inject.source());
            payload.put("discardOnAbort", inject.discardOnAbort());
            if (!inject.metadata().isEmpty()) {
                payload.put("metadata", inject.metadata());
            }
            payloadJson = encodeJson(payload);
        } else {
            throw new IllegalStateException("Unhandled RunControlPlane.Command: " + command);
        }

        String insertSql = "INSERT INTO " + commandsTable
                + " (command_id, session_id, run_id, target_turn_id, command_type, actor_id, payload_json,"
                + " claim_state, claimed_generation, claimed_at, created_at, target_incarnation)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, NULL, NULL, ?, ?)";

        final String finalRunId = runId;
        final String finalTargetTurnId = targetTurnId;
        Boolean inserted = JdbcSupport.inTransaction(dataSource, conn -> {
            try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                ps.setString(1, command.commandId());
                ps.setString(2, command.sessionId());
                ps.setString(3, finalRunId);
                ps.setString(4, finalTargetTurnId);
                ps.setString(5, commandType);
                ps.setString(6, command.actorId());
                ps.setString(7, payloadJson);
                ps.setString(8, STATE_PENDING);
                JdbcSupport.setTimestampUtc(ps, 9, Timestamp.from(command.createdAt()));
                ps.setString(10, command.targetIncarnation());
                ps.executeUpdate();
                return Boolean.TRUE;
            } catch (SQLException e) {
                if (dialect.isDuplicateKeyException(e)) {
                    try {
                        conn.rollback();
                    } catch (SQLException ignored) {
                        // Transaction is discarded; duplicate idempotent publish returns false cleanly.
                    }
                    return Boolean.FALSE;
                }
                throw e;
            }
        }, "JDBC error publishing control command " + command.commandId());

        if (!Boolean.TRUE.equals(inserted)) {
            return false;
        }

        emitPgNotifyAfterCommit(command.sessionId());
        nudgeDispatcher.fireNudges(command.sessionId());
        return true;
    }

    private void emitPgNotifyAfterCommit(String payload) {
        if (!nudgeDispatcher.isPgNotifyEnabled()) {
            return;
        }
        try (Connection conn = dataSource.getConnection()) {
            nudgeDispatcher.emitPgNotifyBestEffort(conn, payload);
            if (!conn.getAutoCommit()) {
                conn.commit();
            }
        } catch (SQLException | RuntimeException ex) {
            LOG.debug("Best-effort post-commit pg_notify skipped for session '{}': {}", payload, ex.getMessage());
        }
    }

    @Override
    public List<Command.Steer> drainSteer(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        return JdbcSupport.inTransaction(dataSource, conn -> {
            Instant now = JdbcDurableSupport.resolveNow(conn, dialect, clock, null);
            StringBuilder selectSql = new StringBuilder(
                    "SELECT seq_no, command_id, target_turn_id, actor_id, payload_json, created_at, target_incarnation FROM ")
                    .append(SqlDialect.formatTableWithLockHint(commandsTable, dialect))
                    .append(" WHERE session_id = ? AND command_type = ? AND claim_state = ? AND target_turn_id IS NULL ORDER BY seq_no ASC");
            dialect.appendForUpdate(selectSql);
            List<Long> seqNos = new ArrayList<>();
            List<Command.Steer> drained = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(selectSql.toString())) {
                ps.setString(1, sessionId);
                ps.setString(2, TYPE_STEER);
                ps.setString(3, STATE_PENDING);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        seqNos.add(rs.getLong(1));
                        drained.add(mapSteerRow(sessionId, rs));
                    }
                }
            }
            if (!seqNos.isEmpty()) {
                markCommitted(conn, seqNos, now);
            }
            return drained.isEmpty() ? List.of() : List.copyOf(drained);
        }, "Failed to drain steer commands for session " + sessionId);
    }

    @Override
    public List<Command.Inject> drainInject(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        return JdbcSupport.inTransaction(dataSource, conn -> {
            Instant now = JdbcDurableSupport.resolveNow(conn, dialect, clock, null);
            StringBuilder selectSql = new StringBuilder(
                    "SELECT seq_no, command_id, target_turn_id, actor_id, payload_json, created_at, target_incarnation FROM ")
                    .append(SqlDialect.formatTableWithLockHint(commandsTable, dialect))
                    .append(" WHERE session_id = ? AND command_type = ? AND claim_state = ? AND target_turn_id IS NULL ORDER BY seq_no ASC");
            dialect.appendForUpdate(selectSql);
            List<Long> seqNos = new ArrayList<>();
            List<Command.Inject> drained = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(selectSql.toString())) {
                ps.setString(1, sessionId);
                ps.setString(2, TYPE_INJECT);
                ps.setString(3, STATE_PENDING);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        seqNos.add(rs.getLong(1));
                        drained.add(mapInjectRow(sessionId, rs));
                    }
                }
            }
            if (!seqNos.isEmpty()) {
                markCommitted(conn, seqNos, now);
            }
            return drained.isEmpty() ? List.of() : List.copyOf(drained);
        }, "Failed to drain inject commands for session " + sessionId);
    }

    @Override
    public List<Command.Steer> claimSteerInFlight(String sessionId, String targetTurnId, long generation) {
        return claimSteerInFlight(sessionId, targetTurnId, null, generation);
    }

    @Override
    public List<Command.Steer> claimSteerInFlight(String sessionId, String targetTurnId, String incarnation, long generation) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        return JdbcSupport.inTransaction(dataSource, conn -> {
            Instant now = JdbcDurableSupport.resolveNow(conn, dialect, clock, null);
            StringBuilder selectSql = new StringBuilder(
                    "SELECT seq_no, command_id, target_turn_id, actor_id, payload_json, created_at, target_incarnation FROM ")
                    .append(SqlDialect.formatTableWithLockHint(commandsTable, dialect))
                    .append(" WHERE session_id = ? AND command_type = ? AND claim_state = ?");
            if (targetTurnId != null && !targetTurnId.isBlank()) {
                selectSql.append(" AND (target_turn_id IS NULL OR (target_turn_id = ? AND ")
                        .append(incarnationPredicate(incarnation)).append("))");
            } else {
                selectSql.append(" AND target_turn_id IS NULL");
            }
            selectSql.append(" ORDER BY seq_no ASC");
            dialect.appendForUpdate(selectSql);

            List<Long> seqNos = new ArrayList<>();
            List<Command.Steer> claimed = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(selectSql.toString())) {
                ps.setString(1, sessionId);
                ps.setString(2, TYPE_STEER);
                ps.setString(3, STATE_PENDING);
                if (targetTurnId != null && !targetTurnId.isBlank()) {
                    ps.setString(4, targetTurnId);
                    if (incarnation != null) ps.setString(5, incarnation);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        seqNos.add(rs.getLong(1));
                        claimed.add(mapSteerRow(sessionId, rs));
                    }
                }
            }
            if (!seqNos.isEmpty()) {
                markInFlight(conn, seqNos, generation, now);
            }
            return claimed.isEmpty() ? List.of() : List.copyOf(claimed);
        }, "Failed to claim in-flight steer commands for session " + sessionId);
    }

    @Override
    public List<Command.Inject> claimInjectInFlight(String sessionId, String targetTurnId, long generation) {
        return claimInjectInFlight(sessionId, targetTurnId, null, generation);
    }

    @Override
    public List<Command.Inject> claimInjectInFlight(String sessionId, String targetTurnId, String incarnation, long generation) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        return JdbcSupport.inTransaction(dataSource, conn -> {
            Instant now = JdbcDurableSupport.resolveNow(conn, dialect, clock, null);
            StringBuilder selectSql = new StringBuilder(
                    "SELECT seq_no, command_id, target_turn_id, actor_id, payload_json, created_at, target_incarnation FROM ")
                    .append(SqlDialect.formatTableWithLockHint(commandsTable, dialect))
                    .append(" WHERE session_id = ? AND command_type = ? AND claim_state = ?");
            if (targetTurnId != null && !targetTurnId.isBlank()) {
                selectSql.append(" AND (target_turn_id IS NULL OR (target_turn_id = ? AND ")
                        .append(incarnationPredicate(incarnation)).append("))");
            } else {
                selectSql.append(" AND target_turn_id IS NULL");
            }
            selectSql.append(" ORDER BY seq_no ASC");
            dialect.appendForUpdate(selectSql);

            List<Long> seqNos = new ArrayList<>();
            List<Command.Inject> claimed = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(selectSql.toString())) {
                ps.setString(1, sessionId);
                ps.setString(2, TYPE_INJECT);
                ps.setString(3, STATE_PENDING);
                if (targetTurnId != null && !targetTurnId.isBlank()) {
                    ps.setString(4, targetTurnId);
                    if (incarnation != null) ps.setString(5, incarnation);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        seqNos.add(rs.getLong(1));
                        claimed.add(mapInjectRow(sessionId, rs));
                    }
                }
            }
            if (!seqNos.isEmpty()) {
                markInFlight(conn, seqNos, generation, now);
            }
            return claimed.isEmpty() ? List.of() : List.copyOf(claimed);
        }, "Failed to claim in-flight inject commands for session " + sessionId);
    }

    @Override
    public int commitInFlightCommands(String sessionId, Collection<String> commandIds, long generation) {
        if (sessionId == null || sessionId.isBlank() || commandIds == null || commandIds.isEmpty()) {
            return 0;
        }
        List<String> validIds = new ArrayList<>();
        for (String id : commandIds) {
            if (id != null && !id.isBlank()) {
                validIds.add(id);
            }
        }
        if (validIds.isEmpty()) {
            return 0;
        }
        return JdbcSupport.inTransaction(dataSource, conn -> {
            Instant now = JdbcDurableSupport.resolveNow(conn, dialect, clock, null);
            StringBuilder sql = new StringBuilder("UPDATE ").append(commandsTable)
                    .append(" SET claim_state = ?, claimed_at = ?")
                    .append(" WHERE session_id = ? AND claim_state = ? AND claimed_generation = ? AND command_id IN (");
            for (int i = 0; i < validIds.size(); i++) {
                if (i > 0) {
                    sql.append(',');
                }
                sql.append('?');
            }
            sql.append(')');
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                int idx = 1;
                ps.setString(idx++, STATE_COMMITTED);
                JdbcSupport.setTimestampUtc(ps, idx++, Timestamp.from(now));
                ps.setString(idx++, sessionId);
                ps.setString(idx++, STATE_IN_FLIGHT);
                ps.setLong(idx++, generation);
                for (String id : validIds) {
                    ps.setString(idx++, id);
                }
                return ps.executeUpdate();
            }
        }, "Failed to commit in-flight commands for session " + sessionId);
    }

    @Override
    public int releaseInFlightForStaleGeneration(String sessionId, String targetTurnId, long generation,
                                                 Collection<String> committed) {
        return releaseInFlightForStaleGeneration(sessionId, targetTurnId, null, generation, committed);
    }

    @Override
    public int releaseInFlightForStaleGeneration(
            String sessionId,
            String targetTurnId,
            String incarnation,
            long currentGeneration,
            Collection<String> alreadyCommittedCommandIds
    ) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        Set<String> committedIds = (alreadyCommittedCommandIds == null || alreadyCommittedCommandIds.isEmpty())
                ? Set.of()
                : new HashSet<>(alreadyCommittedCommandIds);

        return JdbcSupport.inTransaction(dataSource, conn -> {
            Instant now = JdbcDurableSupport.resolveNow(conn, dialect, clock, null);
            StringBuilder selectSql = new StringBuilder("SELECT seq_no, command_id FROM ")
                    .append(SqlDialect.formatTableWithLockHint(commandsTable, dialect))
                    .append(" WHERE session_id = ? AND claim_state = ? AND claimed_generation < ?");
            if (targetTurnId != null && !targetTurnId.isBlank()) {
                selectSql.append(" AND (target_turn_id IS NULL OR (target_turn_id = ? AND ")
                        .append(incarnationPredicate(incarnation)).append("))");
            } else {
                selectSql.append(" AND target_turn_id IS NULL");
            }
            selectSql.append(" ORDER BY seq_no ASC");
            dialect.appendForUpdate(selectSql);

            List<Long> toCommit = new ArrayList<>();
            List<Long> toRelease = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(selectSql.toString())) {
                ps.setString(1, sessionId);
                ps.setString(2, STATE_IN_FLIGHT);
                ps.setLong(3, currentGeneration);
                if (targetTurnId != null && !targetTurnId.isBlank()) {
                    ps.setString(4, targetTurnId);
                    if (incarnation != null) ps.setString(5, incarnation);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long seqNo = rs.getLong(1);
                        String cmdId = rs.getString(2);
                        if (committedIds.contains(cmdId)) {
                            toCommit.add(seqNo);
                        } else {
                            toRelease.add(seqNo);
                        }
                    }
                }
            }
            if (!toCommit.isEmpty()) {
                markCommitted(conn, toCommit, now);
            }
            if (!toRelease.isEmpty()) {
                resetToPending(conn, toRelease);
            }
            return toRelease.size();
        }, "Failed to release stale in-flight commands for session " + sessionId);
    }

    @Override
    public int cancelTargetedForTurn(String sessionId, String targetTurnId) {
        return cancelTargetedForTurn(sessionId, targetTurnId, null);
    }

    @Override
    public int cancelTargetedForTurn(String sessionId, String targetTurnId, String incarnation) {
        if (sessionId == null || sessionId.isBlank() || targetTurnId == null || targetTurnId.isBlank()) {
            return 0;
        }
        return JdbcSupport.inTransaction(dataSource, conn -> {
            Instant now = JdbcDurableSupport.resolveNow(conn, dialect, clock, null);
            StringBuilder selectSql = new StringBuilder(
                    "SELECT seq_no, target_turn_id, command_type, claim_state, payload_json FROM ")
                    .append(SqlDialect.formatTableWithLockHint(commandsTable, dialect))
                    .append(" WHERE session_id = ? AND claim_state IN (?, ?)")
                    .append(" AND ((target_turn_id = ? AND ").append(incarnationPredicate(incarnation))
                    .append(") OR (target_turn_id IS NULL AND command_type = ? AND claim_state = ?))")
                    .append(" ORDER BY seq_no ASC");
            dialect.appendForUpdate(selectSql);

            List<Long> toClose = new ArrayList<>();
            List<Long> toPreserveRelease = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(selectSql.toString())) {
                ps.setString(1, sessionId);
                ps.setString(2, STATE_PENDING);
                ps.setString(3, STATE_IN_FLIGHT);
                ps.setString(4, targetTurnId);
                int index = 5;
                if (incarnation != null) ps.setString(index++, incarnation);
                ps.setString(index++, TYPE_INJECT);
                ps.setString(index, STATE_IN_FLIGHT);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long seqNo = rs.getLong(1);
                        String cmdTarget = rs.getString(2);
                        String cmdType = rs.getString(3);
                        String state = rs.getString(4);
                        if (targetTurnId.equals(cmdTarget)) {
                            toClose.add(seqNo);
                        } else if (cmdTarget == null && TYPE_INJECT.equals(cmdType) && STATE_IN_FLIGHT.equals(state)) {
                            JsonNode payload = parseJsonPayload(rs.getString(5));
                            boolean discardOnAbort = payload != null && payload.path("discardOnAbort").asBoolean(false);
                            if (discardOnAbort) {
                                toClose.add(seqNo);
                            } else {
                                toPreserveRelease.add(seqNo);
                            }
                        }
                    }
                }
            }
            if (!toClose.isEmpty()) {
                markCommitted(conn, toClose, now);
            }
            if (!toPreserveRelease.isEmpty()) {
                resetToPending(conn, toPreserveRelease);
            }
            return toClose.size();
        }, "Failed to cancel turn-targeted commands for session " + sessionId + " turn " + targetTurnId);
    }

    @Override
    public void discardAbortableInjects(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        JdbcSupport.inTransaction(dataSource, conn -> {
            Instant now = JdbcDurableSupport.resolveNow(conn, dialect, clock, null);
            StringBuilder selectSql = new StringBuilder("SELECT seq_no, payload_json FROM ")
                    .append(SqlDialect.formatTableWithLockHint(commandsTable, dialect))
                    .append(" WHERE session_id = ? AND command_type = ? AND claim_state = ? AND target_turn_id IS NULL ORDER BY seq_no ASC");
            dialect.appendForUpdate(selectSql);
            List<Long> abortableSeqNos = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(selectSql.toString())) {
                ps.setString(1, sessionId);
                ps.setString(2, TYPE_INJECT);
                ps.setString(3, STATE_PENDING);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        JsonNode payload = parseJsonPayload(rs.getString(2));
                        if (payload != null && payload.path("discardOnAbort").asBoolean(false)) {
                            abortableSeqNos.add(rs.getLong(1));
                        }
                    }
                }
            }
            if (!abortableSeqNos.isEmpty()) {
                markCommitted(conn, abortableSeqNos, now);
            }
            return null;
        }, "Failed to discard abortable inject commands for session " + sessionId);
    }

    @Override
    public void releaseConsumedInject(String sessionId, String commandId) {
        if (sessionId == null || sessionId.isBlank() || commandId == null || commandId.isBlank()) {
            return;
        }
        String sql = "DELETE FROM " + commandsTable
                + " WHERE session_id = ? AND command_id = ? AND command_type = ? AND claim_state <> ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            ps.setString(2, commandId);
            ps.setString(3, TYPE_INJECT);
            ps.setString(4, STATE_PENDING);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC error releasing consumed inject command " + commandId, e);
        }
    }

    @Override
    public void unclaimInjects(String sessionId, List<Command.Inject> injects) {
        if (sessionId == null || sessionId.isBlank() || injects == null || injects.isEmpty()) {
            return;
        }
        JdbcSupport.inTransaction(dataSource, conn -> {
            String sql = "UPDATE " + commandsTable
                    + " SET claim_state = ?, claimed_generation = NULL, claimed_at = NULL"
                    + " WHERE session_id = ? AND command_id = ? AND command_type = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                boolean hasAny = false;
                for (Command.Inject inject : injects) {
                    if (inject == null || inject.commandId() == null || inject.commandId().isBlank()) {
                        continue;
                    }
                    ps.setString(1, STATE_PENDING);
                    ps.setString(2, sessionId);
                    ps.setString(3, inject.commandId());
                    ps.setString(4, TYPE_INJECT);
                    ps.addBatch();
                    hasAny = true;
                }
                if (hasAny) {
                    ps.executeBatch();
                }
            }
            return null;
        }, "Failed to unclaim inject commands for session " + sessionId);
    }

    @Override
    public Optional<Command.FollowUp> pollFollowUp(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        return JdbcSupport.inTransaction(dataSource, conn -> {
            Instant now = JdbcDurableSupport.resolveNow(conn, dialect, clock, null);
            StringBuilder selectSql = new StringBuilder("SELECT seq_no, command_id, actor_id, payload_json, created_at FROM ")
                    .append(SqlDialect.formatTableWithLockHint(commandsTable, dialect))
                    .append(" WHERE session_id = ? AND command_type = ? AND claim_state = ? AND target_turn_id IS NULL ORDER BY seq_no ASC");
            dialect.appendLimitForUpdate(selectSql, 1, false);
            try (PreparedStatement ps = conn.prepareStatement(selectSql.toString())) {
                ps.setString(1, sessionId);
                ps.setString(2, TYPE_FOLLOW_UP);
                ps.setString(3, STATE_PENDING);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    long seqNo = rs.getLong(1);
                    String cmdId = rs.getString(2);
                    String actorId = rs.getString(3);
                    String text = readJsonField(rs.getString(4), "text");
                    Instant createdAt = JdbcSupport.getInstantUtc(rs, 5);
                    markCommitted(conn, List.of(seqNo), now);
                    return Optional.of(new Command.FollowUp(
                            cmdId, sessionId, text == null ? "" : text, actorId, createdAt));
                }
            }
        }, "Failed to poll follow-up command for session " + sessionId);
    }

    @Override
    public Optional<Command.Abort> pollAbort(String sessionId, String runId) {
        return pollAbort(sessionId, runId, null);
    }

    @Override
    public Optional<Command.Abort> pollAbort(String sessionId, String runId, String incarnation) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        return JdbcSupport.inTransaction(dataSource, conn -> {
            Instant now = JdbcDurableSupport.resolveNow(conn, dialect, clock, null);
            StringBuilder selectSql = new StringBuilder("SELECT seq_no, command_id, run_id, actor_id, payload_json, created_at FROM ")
                    .append(SqlDialect.formatTableWithLockHint(commandsTable, dialect))
                    .append(" WHERE session_id = ? AND command_type = ? AND claim_state = ?");
            if (runId != null) {
                selectSql.append(" AND (run_id IS NULL OR (run_id = ? AND ")
                        .append(incarnationPredicate(incarnation)).append("))");
            } else {
                selectSql.append(" AND run_id IS NULL");
            }
            selectSql.append(" ORDER BY seq_no ASC");
            dialect.appendLimitForUpdate(selectSql, 1, false);
            try (PreparedStatement ps = conn.prepareStatement(selectSql.toString())) {
                ps.setString(1, sessionId);
                ps.setString(2, TYPE_ABORT);
                ps.setString(3, STATE_PENDING);
                if (runId != null) {
                    ps.setString(4, runId);
                    if (incarnation != null) ps.setString(5, incarnation);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    long seqNo = rs.getLong(1);
                    String cmdId = rs.getString(2);
                    String cmdRunId = rs.getString(3);
                    String actorId = rs.getString(4);
                    String reason = readJsonField(rs.getString(5), "reason");
                    Instant createdAt = JdbcSupport.getInstantUtc(rs, 6);
                    markCommitted(conn, List.of(seqNo), now);
                    return Optional.of(new Command.Abort(cmdId, sessionId, cmdRunId, reason, actorId, createdAt,
                            cmdRunId == null ? null : incarnation));
                }
            }
        }, "Failed to poll abort command for session " + sessionId);
    }

    @Override
    public boolean tryClaimApproval(String sessionId, String approvalId, String ownerId) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(approvalId, "approvalId");
        Objects.requireNonNull(ownerId, "ownerId");
        Instant now = clock != null ? clock.instant() : Instant.now();
        DurableApprovalRecord claimRecord = new DurableApprovalRecord(
                approvalId,
                sessionId,
                null,
                ApprovalDecisionKind.APPROVED,
                null,
                null,
                DurableApprovalRecord.GRANT_ONCE,
                ownerId,
                null,
                null,
                now
        );
        return approvalStore.tryRecordIfAbsent(claimRecord);
    }

    @Override
    public boolean markApprovalCancelled(String sessionId, String approvalId, String actorId) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(approvalId, "approvalId");
        return approvalStore.markCancelledIfNotDecided(sessionId, approvalId, null, actorId, null);
    }

    @Override
    public boolean isApprovalCancelled(String sessionId, String approvalId) {
        if (sessionId == null || sessionId.isBlank() || approvalId == null || approvalId.isBlank()) {
            return false;
        }
        return approvalStore.getDecision(sessionId, approvalId)
                .map(r -> r.decisionKind() == ApprovalDecisionKind.CANCELLED)
                .orElse(false);
    }

    @Override
    public AutoCloseable subscribeNudge(String sessionId, Runnable onNudge) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(onNudge, "onNudge");
        return nudgeDispatcher.subscribe(sessionId, onNudge);
    }

    @Override
    public void close() {
        if (turnWakeupChannel != null) {
            turnWakeupChannel.close();
        }
        nudgeDispatcher.close();
    }

    private void markCommitted(Connection conn, List<Long> seqNos, Instant claimedAt) throws SQLException {
        StringBuilder sql = new StringBuilder(
                "UPDATE " + commandsTable + " SET claim_state = ?, claimed_at = ? WHERE seq_no IN (");
        appendPlaceholders(sql, seqNos.size());
        sql.append(')');
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setString(1, STATE_COMMITTED);
            JdbcSupport.setTimestampUtc(ps, 2, Timestamp.from(claimedAt));
            for (int i = 0; i < seqNos.size(); i++) {
                ps.setLong(i + 3, seqNos.get(i));
            }
            ps.executeUpdate();
        }
    }

    private void markInFlight(Connection conn, List<Long> seqNos, long generation, Instant claimedAt)
            throws SQLException {
        StringBuilder sql = new StringBuilder(
                "UPDATE " + commandsTable + " SET claim_state = ?, claimed_generation = ?, claimed_at = ? WHERE seq_no IN (");
        appendPlaceholders(sql, seqNos.size());
        sql.append(')');
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setString(1, STATE_IN_FLIGHT);
            ps.setLong(2, generation);
            JdbcSupport.setTimestampUtc(ps, 3, Timestamp.from(claimedAt));
            for (int i = 0; i < seqNos.size(); i++) {
                ps.setLong(i + 4, seqNos.get(i));
            }
            ps.executeUpdate();
        }
    }

    private void resetToPending(Connection conn, List<Long> seqNos) throws SQLException {
        StringBuilder sql = new StringBuilder(
                "UPDATE " + commandsTable
                        + " SET claim_state = ?, claimed_generation = NULL, claimed_at = NULL WHERE seq_no IN (");
        appendPlaceholders(sql, seqNos.size());
        sql.append(')');
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setString(1, STATE_PENDING);
            for (int i = 0; i < seqNos.size(); i++) {
                ps.setLong(i + 2, seqNos.get(i));
            }
            ps.executeUpdate();
        }
    }

    private static void appendPlaceholders(StringBuilder sql, int count) {
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                sql.append(',');
            }
            sql.append('?');
        }
    }

    private static String incarnationPredicate(String incarnation) {
        return incarnation == null ? "target_incarnation IS NULL" : "target_incarnation = ?";
    }

    private static Command.Steer mapSteerRow(String sessionId, ResultSet rs) throws SQLException {
        String cmdId = rs.getString(2);
        String targetTurnId = rs.getString(3);
        String actorId = rs.getString(4);
        String text = readJsonField(rs.getString(5), "text");
        Instant createdAt = JdbcSupport.getInstantUtc(rs, 6);
        return new Command.Steer(cmdId, sessionId, text == null ? "" : text, actorId, createdAt, targetTurnId, rs.getString(7));
    }

    private static Command.Inject mapInjectRow(String sessionId, ResultSet rs) throws SQLException {
        String cmdId = rs.getString(2);
        String targetTurnId = rs.getString(3);
        String actorId = rs.getString(4);
        JsonNode payload = parseJsonPayload(rs.getString(5));
        Instant createdAt = JdbcSupport.getInstantUtc(rs, 6);
        String text = readTextField(payload, "text");
        String source = readTextField(payload, "source");
        boolean discardOnAbort = payload != null && payload.path("discardOnAbort").asBoolean(false);
        Map<String, Object> metadata = readMetadataField(payload);
        return new Command.Inject(
                cmdId, sessionId, text == null ? "" : text, source, metadata,
                discardOnAbort, actorId, createdAt, targetTurnId, rs.getString(7));
    }

    private static String encodeJson(Map<String, Object> payload) {
        try {
            return MAPPER.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize control command payload", e);
        }
    }

    private static String readJsonField(String payloadJson, String fieldName) {
        return readTextField(parseJsonPayload(payloadJson), fieldName);
    }

    private static JsonNode parseJsonPayload(String payloadJson) {
        if (payloadJson == null || payloadJson.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readTree(payloadJson);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Corrupted control command payload JSON", e);
        }
    }

    private static String readTextField(JsonNode node, String fieldName) {
        if (node == null) {
            return null;
        }
        JsonNode field = node.get(fieldName);
        return (field == null || field.isNull()) ? null : field.asText();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readMetadataField(JsonNode node) {
        if (node == null) {
            return Map.of();
        }
        JsonNode metaNode = node.get("metadata");
        if (metaNode == null || metaNode.isNull() || !metaNode.isObject()) {
            return Map.of();
        }
        Map<String, Object> parsed = MAPPER.convertValue(metaNode, LinkedHashMap.class);
        return parsed == null || parsed.isEmpty() ? Map.of() : parsed;
    }

    public static final class Builder {
        private final DataSource dataSource;
        private SqlDialect dialect;
        private String tablePrefix = JdbcDialect.DEFAULT_TABLE_PREFIX;
        private boolean schemaAutoInit = false;
        private Clock clock;
        private Duration pollInterval = DEFAULT_POLL_INTERVAL;
        private Duration pgFallbackPollInterval = DEFAULT_PG_FALLBACK_POLL_INTERVAL;
        private String pgNotifyChannel;
        private Supplier<Connection> pgListenConnectionSupplier;
        private JdbcApprovalStore approvalStore;
        private JdbcNudgeDispatcher nudgeDispatcher;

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

        public Builder pollInterval(Duration pollInterval) {
            this.pollInterval = Objects.requireNonNull(pollInterval, "pollInterval");
            return this;
        }

        public Builder pgFallbackPollInterval(Duration pgFallbackPollInterval) {
            this.pgFallbackPollInterval = Objects.requireNonNull(pgFallbackPollInterval, "pgFallbackPollInterval");
            return this;
        }

        public Builder pgNotifyChannel(String pgNotifyChannel) {
            this.pgNotifyChannel = pgNotifyChannel;
            return this;
        }

        /**
         * Supplies a dedicated PostgreSQL connection for {@code LISTEN}.
         *
         * <p>When omitted on a PostgreSQL dialect with {@code pgNotifyChannel} configured, defaults
         * to {@code dataSource.getConnection()}. Because {@code LISTEN} holds one dedicated
         * connection from the pool, deployments behind transaction-mode poolers (such as
         * PgBouncer transaction pooling) should supply a direct session-mode connection.</p>
         */
        public Builder pgListenConnectionSupplier(Supplier<Connection> pgListenConnectionSupplier) {
            this.pgListenConnectionSupplier = pgListenConnectionSupplier;
            return this;
        }

        public Builder approvalStore(JdbcApprovalStore approvalStore) {
            this.approvalStore = approvalStore;
            return this;
        }

        Builder nudgeDispatcher(JdbcNudgeDispatcher nudgeDispatcher) {
            this.nudgeDispatcher = nudgeDispatcher;
            return this;
        }

        public JdbcRunControlPlane build() {
            return new JdbcRunControlPlane(this);
        }
    }
}
