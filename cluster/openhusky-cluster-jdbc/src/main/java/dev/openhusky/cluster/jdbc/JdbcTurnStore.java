package dev.openhusky.cluster.jdbc;

import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.durable.ApprovalDecisionKind;
import dev.openhusky.core.durable.ClaimedTurn;
import dev.openhusky.core.durable.ContinuationCheckpoint;
import dev.openhusky.core.durable.ContinuationPhase;
import dev.openhusky.core.durable.DurableApprovalRecord;
import dev.openhusky.core.durable.DurableException;
import dev.openhusky.core.durable.DurableInfrastructureException;
import dev.openhusky.core.durable.DurableJsonCodec;
import dev.openhusky.core.durable.DurableOwnership;
import dev.openhusky.core.durable.DurableSessionAdoptionGuard;
import dev.openhusky.core.durable.DurableSessionConflictException;
import dev.openhusky.core.durable.GuardrailDecision;
import dev.openhusky.core.durable.SessionQuarantinedException;
import dev.openhusky.core.durable.StaleTurnOwnershipException;
import dev.openhusky.core.durable.TurnIdempotencyConflictException;
import dev.openhusky.core.durable.TurnQuotas;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnStore;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.JdbcSupport;
import dev.openhusky.session.jdbc.SqlDialect;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Pure-JDBC authoritative {@link TurnStore} backed by {@code openhusky_durable_session_queues}
 * and {@code openhusky_turns} (RFC-028 §4, §5, §7.1).
 *
 * <p>Enforces strict per-session FIFO ordering via the reserved logical head anchor, atomic
 * lease + turn claiming under canonical lock order
 * ({@code leases -> queues -> turns -> sessions -> tool_executions -> approvals}), DB-server
 * {@code CURRENT_TIMESTAMP} time authority (when {@code clock == null}), immediate fencing
 * epoch advancement on every release/yield/reclaim, and safe durable adoption checks.</p>
 */
public final class JdbcTurnStore implements TurnStore {

    private static final int CANDIDATE_SCAN_LIMIT = 64;
    private static final int MAX_QUEUE_ADOPTION_RETRIES = 5;

    static final String TURN_SELECT_COLUMNS =
            "turn_id, session_id, seq_no, tenant_id, principal_id, idempotency_key, payload_digest, "
                    + "status, continuation_phase, input_json, source, model_id, provider_id, profile_id, "
                    + "metadata_json, checkpoint_json, execution_generation, recovery_attempts, max_attempts, "
                    + "yield_count, max_yields, turn_index, total_steps, step_in_turn, active_step_in_progress, "
                    + "handoff_count, active_profile_id, last_committed_entry_id, active_assistant_entry_id, "
                    + "active_approval_id, unknown_tool_call_id, input_tokens, output_tokens, total_tokens, "
                    + "total_cost_usd, deadline_at, owner_instance_id, lease_fencing_token, lease_heartbeat_at, "
                    + "next_attempt_at, cancel_requested, cancel_reason, termination_reason, final_output_text, "
                    + "error_code, error_message, created_at, updated_at, started_at, completed_at";

    private final DataSource dataSource;
    private final SqlDialect dialect;
    private final String tablePrefix;
    private final String queuesTable;
    private final String turnsTable;
    private final String toolExecTable;
    private final String auditTable;
    private final String leasesTable;
    private final JdbcSessionLeaseManager leaseManager;
    private final JdbcApprovalStore approvalStore;
    private final SessionStore sessionStore;
    private final Clock clock;

    private JdbcTurnStore(Builder builder) {
        this.dataSource = Objects.requireNonNull(builder.dataSource, "dataSource");
        this.dialect = builder.dialect != null ? builder.dialect : SqlDialect.detect(this.dataSource);
        this.tablePrefix = SqlDialect.normalizeTablePrefix(builder.tablePrefix);
        this.queuesTable = this.tablePrefix + "durable_session_queues";
        this.turnsTable = this.tablePrefix + "turns";
        this.toolExecTable = this.tablePrefix + "turn_tool_executions";
        this.auditTable = this.tablePrefix + "turn_reconciliation_audit";
        this.leasesTable = this.tablePrefix + "session_leases";
        this.clock = builder.clock;
        this.sessionStore = builder.sessionStore;

        if (builder.schemaAutoInit) {
            JdbcClusterSchema.initLeaseTable(this.dataSource, this.dialect, this.tablePrefix);
            JdbcClusterSchema.initDurableTurnTables(this.dataSource, this.dialect, this.tablePrefix);
        }

        if (builder.leaseManager != null) {
            this.leaseManager = builder.leaseManager;
        } else {
            JdbcSessionLeaseManager.Builder lb = JdbcSessionLeaseManager.builder(this.dataSource)
                    .dialect(this.dialect)
                    .tablePrefix(this.tablePrefix)
                    .schemaAutoInit(false);
            if (this.clock != null) {
                lb.clock(this.clock);
            }
            this.leaseManager = lb.build();
        }

        if (builder.approvalStore != null) {
            this.approvalStore = builder.approvalStore;
        } else {
            JdbcApprovalStore.Builder ab = JdbcApprovalStore.builder(this.dataSource)
                    .dialect(this.dialect)
                    .tablePrefix(this.tablePrefix)
                    .schemaAutoInit(false);
            if (this.clock != null) {
                ab.clock(this.clock);
            }
            this.approvalStore = ab.build();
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

    public String tablePrefix() {
        return tablePrefix;
    }

    public JdbcSessionLeaseManager leaseManager() {
        return leaseManager;
    }

    public JdbcApprovalStore approvalStore() {
        return approvalStore;
    }

    @Override
    public TurnRecord submit(
            Principal principal,
            TurnSubmission submission,
            TurnQuotas quotas,
            Instant nowOverride
    ) {
        Objects.requireNonNull(principal, "principal");
        Objects.requireNonNull(submission, "submission");
        TurnQuotas effectiveQuotas = quotas != null ? quotas : TurnQuotas.unlimited();
        String sessionId = submission.sessionId();
        String inputJson = submission.encodeInputJson();
        String payloadDigest = submission.computePayloadDigest();

        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            QueueRow queue = lockOrAdoptSessionQueue(conn, sessionId, now);
            if (queue.quarantined()) {
                throw new SessionQuarantinedException(sessionId, queue.quarantineReason());
            }

            // 1. Idempotency deduplication BEFORE charging queue quota (RFC-028 §4.2, §4.4)
            if (submission.idempotencyKey() != null) {
                Optional<TurnRecord> existingOpt = findByIdempotencyKeyInTx(
                        conn, sessionId, submission.idempotencyKey());
                if (existingOpt.isPresent()) {
                    TurnRecord existing = existingOpt.get();
                    if (existing.payloadDigest().equals(payloadDigest)) {
                        return existing;
                    }
                    throw new TurnIdempotencyConflictException(
                            sessionId, submission.idempotencyKey(), existing.turnId());
                }
            }

            // 2. Enforce queue quotas
            if (effectiveQuotas.hasSessionLimit()) {
                int sessionQueued = countQueuedBySession(conn, sessionId);
                if (sessionQueued >= effectiveQuotas.maxQueuedPerSession()) {
                    throw new DurableException("SESSION_QUEUE_QUOTA_EXCEEDED",
                            "Session '" + sessionId + "' reached max queued turns ("
                                    + effectiveQuotas.maxQueuedPerSession() + ")");
                }
            }
            if (effectiveQuotas.hasTenantLimit() && principal.tenantId() != null) {
                int tenantQueued = countQueuedByTenant(conn, principal.tenantId());
                if (tenantQueued >= effectiveQuotas.maxQueuedPerTenant()) {
                    throw new DurableException("TENANT_QUEUE_QUOTA_EXCEEDED",
                            "Tenant '" + principal.tenantId() + "' reached max queued turns ("
                                    + effectiveQuotas.maxQueuedPerTenant() + ")");
                }
            }

            // 3. Allocate strictly monotonic seq_no under queue row lock
            long seqNo = queue.nextSeqNo();
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE " + queuesTable + " SET next_seq_no = ?, updated_at = ? WHERE session_id = ?")) {
                ps.setLong(1, seqNo + 1L);
                JdbcSupport.setTimestampUtc(ps, 2, Timestamp.from(now));
                ps.setString(3, sessionId);
                ps.executeUpdate();
            }

            Instant nextAttemptAt = submission.nextAttemptAt() != null
                    ? JdbcDurableSupport.truncateMicros(submission.nextAttemptAt())
                    : now;
            ContinuationCheckpoint initialCp = ContinuationCheckpoint.initial(
                    submission.profileId(), submission.modelId(), submission.providerId());

            TurnRecord record = new TurnRecord(
                    submission.turnId(),
                    sessionId,
                    seqNo,
                    principal.tenantId(),
                    principal.id(),
                    submission.idempotencyKey(),
                    payloadDigest,
                    TurnStatus.QUEUED,
                    initialCp,
                    inputJson,
                    submission.source(),
                    submission.modelId(),
                    submission.providerId(),
                    submission.profileId(),
                    submission.metadata(),
                    0L,
                    0,
                    submission.maxAttempts(),
                    0,
                    submission.maxYields(),
                    null,
                    0L,
                    null,
                    nextAttemptAt,
                    false,
                    null,
                    null,
                    null,
                    null,
                    null,
                    now,
                    now,
                    null,
                    null
            );

            try {
                insertTurn(conn, record);
            } catch (SQLException e) {
                if (dialect.isDuplicateKeyException(e) && submission.idempotencyKey() != null) {
                    Optional<TurnRecord> raced = findByIdempotencyKeyInTx(
                            conn, sessionId, submission.idempotencyKey());
                    if (raced.isPresent()) {
                        if (raced.get().payloadDigest().equals(payloadDigest)) {
                            return raced.get();
                        }
                        throw new TurnIdempotencyConflictException(
                                sessionId, submission.idempotencyKey(), raced.get().turnId());
                    }
                }
                if (dialect.isDuplicateKeyException(e)) {
                    throw new DurableException("DUPLICATE_TURN_ID",
                            "Duplicate turnId '" + submission.turnId() + "'", e);
                }
                throw e;
            }
            return record;
        }, "Failed to submit durable turn for session " + sessionId);
    }

    @Override
    public Optional<TurnRecord> getTurn(String turnId) {
        if (turnId == null || turnId.isBlank()) {
            return Optional.empty();
        }
        try (Connection conn = dataSource.getConnection()) {
            return readTurnInTransaction(conn, turnId);
        } catch (SQLException e) {
            throw new DurableInfrastructureException("JDBC error reading turn " + turnId, e);
        }
    }

    @Override
    public List<TurnRecord> listTurnsBySession(String sessionId, int limit) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        int effectiveLimit = limit <= 0 ? 100 : limit;
        StringBuilder sql = new StringBuilder("SELECT ").append(TURN_SELECT_COLUMNS)
                .append(" FROM ").append(turnsTable)
                .append(" WHERE session_id = ? ORDER BY seq_no ASC");
        dialect.appendLimitOffset(sql, false);
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setString(1, sessionId);
            ps.setInt(2, effectiveLimit);
            List<TurnRecord> results = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapTurnRow(rs));
                }
            }
            return List.copyOf(results);
        } catch (SQLException e) {
            throw new DurableInfrastructureException("JDBC error listing turns for session " + sessionId, e);
        }
    }

    @Override
    public Optional<ClaimedTurn> claimNextRunnable(
            String ownerInstanceId,
            Duration leaseTtl,
            Instant nowOverride
    ) {
        Objects.requireNonNull(ownerInstanceId, "ownerInstanceId");
        Objects.requireNonNull(leaseTtl, "leaseTtl");
        if (leaseTtl.isZero() || leaseTtl.isNegative()) {
            throw new IllegalArgumentException("leaseTtl must be positive: " + leaseTtl);
        }

        List<CandidateHead> candidates = discoverRunnableCandidates(nowOverride);
        for (CandidateHead candidate : candidates) {
            Optional<ClaimedTurn> claimed = tryClaimCandidateSession(
                    candidate.sessionId(), ownerInstanceId, leaseTtl, nowOverride);
            if (claimed.isPresent()) {
                return claimed;
            }
        }
        return Optional.empty();
    }

    private List<CandidateHead> discoverRunnableCandidates(Instant nowOverride) {
        try (Connection conn = dataSource.getConnection()) {
            Instant now = resolveNow(conn, nowOverride);
            Timestamp nowTs = Timestamp.from(now);
            Map<String, CandidateHead> bySession = new HashMap<>();

            // Case 1: Reserved Head (active_turn_id IS NOT NULL && !quarantined)
            StringBuilder case1Sql = new StringBuilder(
                    "SELECT q.session_id, t.turn_id, t.next_attempt_at, t.seq_no FROM ")
                    .append(queuesTable).append(" q JOIN ").append(turnsTable)
                    .append(" t ON t.turn_id = q.active_turn_id")
                    .append(" WHERE q.quarantined = ").append(dialect.booleanFalseLiteral())
                    .append(" AND q.active_turn_id IS NOT NULL")
                    .append(" AND t.status = ? AND t.next_attempt_at <= ?")
                    .append(" ORDER BY t.next_attempt_at ASC, t.seq_no ASC");
            dialect.appendLimitOffset(case1Sql, false);
            try (PreparedStatement ps = conn.prepareStatement(case1Sql.toString())) {
                ps.setString(1, TurnStatus.QUEUED.name());
                JdbcSupport.setTimestampUtc(ps, 2, nowTs);
                ps.setInt(3, CANDIDATE_SCAN_LIMIT);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        CandidateHead head = new CandidateHead(
                                rs.getString(1), rs.getString(2), JdbcSupport.getInstantUtc(rs, 3), rs.getLong(4));
                        bySession.putIfAbsent(head.sessionId(), head);
                    }
                }
            }

            // Case 2: Idle Session (active_turn_id IS NULL && !quarantined) — ONLY absolute MIN(seq_no) QUEUED turn
            StringBuilder case2Sql = new StringBuilder(
                    "SELECT t.session_id, t.turn_id, t.next_attempt_at, t.seq_no FROM ")
                    .append(queuesTable).append(" q JOIN ").append(turnsTable)
                    .append(" t ON t.session_id = q.session_id")
                    .append(" WHERE q.quarantined = ").append(dialect.booleanFalseLiteral())
                    .append(" AND q.active_turn_id IS NULL")
                    .append(" AND t.status = ? AND t.next_attempt_at <= ?")
                    .append(" AND t.seq_no = (SELECT MIN(t2.seq_no) FROM ").append(turnsTable)
                    .append(" t2 WHERE t2.session_id = q.session_id AND t2.status = ?)")
                    .append(" ORDER BY t.next_attempt_at ASC, t.seq_no ASC");
            dialect.appendLimitOffset(case2Sql, false);
            try (PreparedStatement ps = conn.prepareStatement(case2Sql.toString())) {
                ps.setString(1, TurnStatus.QUEUED.name());
                JdbcSupport.setTimestampUtc(ps, 2, nowTs);
                ps.setString(3, TurnStatus.QUEUED.name());
                ps.setInt(4, CANDIDATE_SCAN_LIMIT);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        CandidateHead head = new CandidateHead(
                                rs.getString(1), rs.getString(2), JdbcSupport.getInstantUtc(rs, 3), rs.getLong(4));
                        bySession.putIfAbsent(head.sessionId(), head);
                    }
                }
            }

            List<CandidateHead> merged = new ArrayList<>(bySession.values());
            merged.sort(Comparator.comparing(CandidateHead::nextAttemptAt).thenComparingLong(CandidateHead::seqNo));
            // Lightly jitter the top ready window across distinct sessions to prevent multi-pod thundering herd
            // on candidate #0 while preserving strict per-session FIFO and oldest-due priority tiering.
            if (merged.size() > 1) {
                int window = Math.min(merged.size(), 8);
                Collections.shuffle(merged.subList(0, window), ThreadLocalRandom.current());
            }
            return merged;
        } catch (SQLException e) {
            throw new DurableInfrastructureException("JDBC error discovering runnable turns", e);
        }
    }

    private Optional<ClaimedTurn> tryClaimCandidateSession(
            String sessionId,
            String ownerInstanceId,
            Duration leaseTtl,
            Instant nowOverride
    ) {
        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);

            // Canonical lock order: leases -> queues -> turns
            Optional<SessionLease> leaseOpt = leaseManager.tryAcquireInTransaction(
                    conn, sessionId, ownerInstanceId, "durable-turn", leaseTtl, now);
            if (leaseOpt.isEmpty()) {
                conn.rollback();
                return Optional.empty();
            }

            QueueRow queue = lockQueueRow(conn, sessionId);
            if (queue == null || queue.quarantined()) {
                conn.rollback();
                return Optional.empty();
            }

            TurnRecord target;
            if (queue.activeTurnId() != null) {
                // Case 1 revalidation under lock
                Optional<TurnRecord> headOpt = lockAndReadTurnInTransaction(conn, queue.activeTurnId());
                if (headOpt.isEmpty()) {
                    conn.rollback();
                    return Optional.empty();
                }
                target = headOpt.get();
                if (target.status() != TurnStatus.QUEUED || target.nextAttemptAt().isAfter(now)) {
                    conn.rollback();
                    return Optional.empty();
                }
            } else {
                // Case 2 revalidation under lock: find absolute MIN(seq_no) among QUEUED turns
                String headTurnId = findMinQueuedTurnIdInTx(conn, sessionId);
                if (headTurnId == null) {
                    conn.rollback();
                    return Optional.empty();
                }
                Optional<TurnRecord> headOpt = lockAndReadTurnInTransaction(conn, headTurnId);
                if (headOpt.isEmpty()) {
                    conn.rollback();
                    return Optional.empty();
                }
                target = headOpt.get();
                if (target.status() != TurnStatus.QUEUED || target.nextAttemptAt().isAfter(now)) {
                    conn.rollback();
                    return Optional.empty();
                }
            }

            SessionLease lease = leaseOpt.get();
            long nextGen = target.executionGeneration() + 1L;
            Instant startedAt = target.startedAt() != null ? target.startedAt() : now;

            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE " + queuesTable + " SET active_turn_id = ?, updated_at = ? WHERE session_id = ?")) {
                ps.setString(1, target.turnId());
                JdbcSupport.setTimestampUtc(ps, 2, Timestamp.from(now));
                ps.setString(3, sessionId);
                ps.executeUpdate();
            }

            String claimSql = "UPDATE " + turnsTable + " SET "
                    + "status = ?, execution_generation = ?, owner_instance_id = ?, lease_fencing_token = ?, "
                    + "lease_heartbeat_at = ?, started_at = ?, updated_at = ? "
                    + "WHERE turn_id = ? AND status = ?";
            try (PreparedStatement ps = conn.prepareStatement(claimSql)) {
                ps.setString(1, TurnStatus.RUNNING.name());
                ps.setLong(2, nextGen);
                ps.setString(3, ownerInstanceId);
                ps.setLong(4, lease.fencingToken());
                JdbcSupport.setTimestampUtc(ps, 5, Timestamp.from(now));
                JdbcSupport.setTimestampUtc(ps, 6, Timestamp.from(startedAt));
                JdbcSupport.setTimestampUtc(ps, 7, Timestamp.from(now));
                ps.setString(8, target.turnId());
                ps.setString(9, TurnStatus.QUEUED.name());
                if (ps.executeUpdate() != 1) {
                    conn.rollback();
                    return Optional.empty();
                }
            }

            TurnRecord claimed = readTurnInTransaction(conn, target.turnId()).orElseThrow();
            return Optional.of(new ClaimedTurn(claimed, lease));
        }, "Failed to claim runnable turn for session " + sessionId);
    }

    @Override
    public boolean renewHeartbeat(
            String turnId,
            DurableOwnership ownership,
            Duration leaseTtl,
            Instant nowOverride
    ) {
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(ownership, "ownership");
        Objects.requireNonNull(leaseTtl, "leaseTtl");
        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            Optional<TurnRecord> turnOpt = readTurnInTransaction(conn, turnId);
            if (turnOpt.isEmpty()) {
                return false;
            }
            String sessionId = turnOpt.get().sessionId();
            if (!leaseManager.renewInTransaction(
                    conn, sessionId, ownership.ownerInstanceId(), ownership.leaseFencingToken(), leaseTtl, now)) {
                return false;
            }
            String sql = "UPDATE " + turnsTable
                    + " SET lease_heartbeat_at = ?, updated_at = ?"
                    + " WHERE turn_id = ? AND owner_instance_id = ? AND execution_generation = ?"
                    + " AND lease_fencing_token = ? AND status = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                JdbcSupport.setTimestampUtc(ps, 1, Timestamp.from(now));
                JdbcSupport.setTimestampUtc(ps, 2, Timestamp.from(now));
                ps.setString(3, turnId);
                ps.setString(4, ownership.ownerInstanceId());
                ps.setLong(5, ownership.executionGeneration());
                ps.setLong(6, ownership.leaseFencingToken());
                ps.setString(7, TurnStatus.RUNNING.name());
                return ps.executeUpdate() == 1;
            }
        }, "Failed to renew heartbeat for turn " + turnId);
    }

    @Override
    public TurnRecord updateCheckpoint(
            String turnId,
            DurableOwnership ownership,
            ContinuationCheckpoint checkpoint,
            Instant nowOverride
    ) {
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(ownership, "ownership");
        Objects.requireNonNull(checkpoint, "checkpoint");
        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            TurnRecord current = lockAndVerifyRunningOwnership(conn, turnId, ownership);
            String sql = "UPDATE " + turnsTable + " SET "
                    + "continuation_phase = ?, checkpoint_json = ?, turn_index = ?, total_steps = ?, "
                    + "step_in_turn = ?, active_step_in_progress = ?, handoff_count = ?, active_profile_id = ?, "
                    + "last_committed_entry_id = ?, active_assistant_entry_id = ?, active_approval_id = ?, "
                    + "unknown_tool_call_id = ?, input_tokens = ?, output_tokens = ?, total_tokens = ?, "
                    + "total_cost_usd = ?, deadline_at = ?, updated_at = ? "
                    + "WHERE turn_id = ? AND owner_instance_id = ? AND execution_generation = ? "
                    + "AND lease_fencing_token = ? AND status = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                int idx = bindCheckpointColumns(ps, 1, checkpoint);
                JdbcSupport.setTimestampUtc(ps, idx++, Timestamp.from(now));
                bindOwnershipWhere(ps, idx, current.turnId(), ownership);
                if (ps.executeUpdate() != 1) {
                    throw new StaleTurnOwnershipException(turnId, ownership,
                            "Ownership predicate failed updating checkpoint for turn " + turnId);
                }
            }
            return readTurnInTransaction(conn, turnId).orElseThrow();
        }, "Failed to update checkpoint for turn " + turnId);
    }

    @Override
    public TurnRecord suspend(
            String turnId,
            DurableOwnership ownership,
            TurnStatus suspendedStatus,
            ContinuationCheckpoint checkpoint,
            Instant nowOverride
    ) {
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(ownership, "ownership");
        Objects.requireNonNull(suspendedStatus, "suspendedStatus");
        Objects.requireNonNull(checkpoint, "checkpoint");
        if (!suspendedStatus.isSuspended()) {
            throw new IllegalArgumentException("Expected suspended status, got: " + suspendedStatus);
        }
        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            TurnRecord current = lockAndVerifyRunningOwnership(conn, turnId, ownership);
            long advanced = leaseManager.advanceFencingEpochInTransaction(
                    conn, current.sessionId(), ownership.ownerInstanceId(), ownership.leaseFencingToken(), false, now);
            if (advanced < 0L) {
                throw new StaleTurnOwnershipException(turnId, ownership,
                        "Lease ownership lost while suspending turn " + turnId);
            }

            String sql = "UPDATE " + turnsTable + " SET "
                    + "status = ?, continuation_phase = ?, checkpoint_json = ?, turn_index = ?, total_steps = ?, "
                    + "step_in_turn = ?, active_step_in_progress = ?, handoff_count = ?, active_profile_id = ?, "
                    + "last_committed_entry_id = ?, active_assistant_entry_id = ?, active_approval_id = ?, "
                    + "unknown_tool_call_id = ?, input_tokens = ?, output_tokens = ?, total_tokens = ?, "
                    + "total_cost_usd = ?, deadline_at = ?, owner_instance_id = NULL, lease_fencing_token = 0, "
                    + "lease_heartbeat_at = NULL, updated_at = ? "
                    + "WHERE turn_id = ? AND owner_instance_id = ? AND execution_generation = ? "
                    + "AND lease_fencing_token = ? AND status = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, suspendedStatus.name());
                int idx = bindCheckpointColumns(ps, 2, checkpoint);
                JdbcSupport.setTimestampUtc(ps, idx++, Timestamp.from(now));
                bindOwnershipWhere(ps, idx, turnId, ownership);
                if (ps.executeUpdate() != 1) {
                    throw new StaleTurnOwnershipException(turnId, ownership,
                            "Ownership predicate failed suspending turn " + turnId);
                }
            }
            return readTurnInTransaction(conn, turnId).orElseThrow();
        }, "Failed to suspend turn " + turnId);
    }

    @Override
    public TurnRecord yieldForShutdown(
            String turnId,
            DurableOwnership ownership,
            ContinuationCheckpoint checkpoint,
            Duration retryDelayIfYieldExhausted,
            Instant nowOverride
    ) {
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(ownership, "ownership");
        Objects.requireNonNull(checkpoint, "checkpoint");
        Duration delay = retryDelayIfYieldExhausted != null ? retryDelayIfYieldExhausted : Duration.ofSeconds(1);

        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            TurnRecord current = lockAndVerifyRunningOwnership(conn, turnId, ownership);
            long advanced = leaseManager.advanceFencingEpochInTransaction(
                    conn, current.sessionId(), ownership.ownerInstanceId(), ownership.leaseFencingToken(), false, now);
            if (advanced < 0L) {
                throw new StaleTurnOwnershipException(turnId, ownership,
                        "Lease ownership lost while yielding turn " + turnId);
            }

            int nextYield = current.yieldCount();
            int nextRecovery = current.recoveryAttempts();
            ContinuationCheckpoint nextCp = checkpoint;
            Instant nextAttemptAt = now;
            if (current.yieldCount() < current.maxYields()) {
                nextYield = current.yieldCount() + 1;
            } else {
                nextRecovery = current.recoveryAttempts() + 1;
                if (nextRecovery >= current.maxAttempts()) {
                    nextCp = checkpoint.toBuilder()
                            .phase(ContinuationPhase.FAILURE_CLEANUP_PENDING)
                            .pendingErrorCode("YIELD_AND_RECOVERY_EXHAUSTED")
                            .pendingErrorMessage("Turn exceeded cooperative yield and recovery limits")
                            .build();
                } else {
                    nextAttemptAt = JdbcDurableSupport.truncateMicros(now.plus(delay));
                }
            }

            String sql = "UPDATE " + turnsTable + " SET "
                    + "status = ?, continuation_phase = ?, checkpoint_json = ?, turn_index = ?, total_steps = ?, "
                    + "step_in_turn = ?, active_step_in_progress = ?, handoff_count = ?, active_profile_id = ?, "
                    + "last_committed_entry_id = ?, active_assistant_entry_id = ?, active_approval_id = ?, "
                    + "unknown_tool_call_id = ?, input_tokens = ?, output_tokens = ?, total_tokens = ?, "
                    + "total_cost_usd = ?, deadline_at = ?, yield_count = ?, recovery_attempts = ?, "
                    + "next_attempt_at = ?, owner_instance_id = NULL, lease_fencing_token = 0, "
                    + "lease_heartbeat_at = NULL, updated_at = ? "
                    + "WHERE turn_id = ? AND owner_instance_id = ? AND execution_generation = ? "
                    + "AND lease_fencing_token = ? AND status = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, TurnStatus.QUEUED.name());
                int idx = bindCheckpointColumns(ps, 2, nextCp);
                ps.setInt(idx++, nextYield);
                ps.setInt(idx++, nextRecovery);
                JdbcSupport.setTimestampUtc(ps, idx++, Timestamp.from(nextAttemptAt));
                JdbcSupport.setTimestampUtc(ps, idx++, Timestamp.from(now));
                bindOwnershipWhere(ps, idx, turnId, ownership);
                if (ps.executeUpdate() != 1) {
                    throw new StaleTurnOwnershipException(turnId, ownership,
                            "Ownership predicate failed yielding turn " + turnId);
                }
            }
            return readTurnInTransaction(conn, turnId).orElseThrow();
        }, "Failed to yield turn " + turnId);
    }

    @Override
    public TurnRecord requeueForRetry(
            String turnId,
            DurableOwnership ownership,
            ContinuationCheckpoint checkpoint,
            Duration backoffDelay,
            String errorCode,
            String errorMessage,
            Instant nowOverride
    ) {
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(ownership, "ownership");
        Objects.requireNonNull(checkpoint, "checkpoint");
        Duration delay = backoffDelay != null ? backoffDelay : Duration.ZERO;

        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            TurnRecord current = lockAndVerifyRunningOwnership(conn, turnId, ownership);
            long advanced = leaseManager.advanceFencingEpochInTransaction(
                    conn, current.sessionId(), ownership.ownerInstanceId(), ownership.leaseFencingToken(), false, now);
            if (advanced < 0L) {
                throw new StaleTurnOwnershipException(turnId, ownership,
                        "Lease ownership lost while requeueing turn " + turnId);
            }

            int nextRecovery = current.recoveryAttempts() + 1;
            ContinuationCheckpoint nextCp = checkpoint;
            Instant nextAttemptAt = JdbcDurableSupport.truncateMicros(now.plus(delay));
            if (nextRecovery >= current.maxAttempts()) {
                nextCp = checkpoint.toBuilder()
                        .phase(ContinuationPhase.FAILURE_CLEANUP_PENDING)
                        .pendingErrorCode(errorCode != null ? errorCode : "RETRY_BUDGET_EXHAUSTED")
                        .pendingErrorMessage(errorMessage)
                        .build();
                nextAttemptAt = now;
            }

            String sql = "UPDATE " + turnsTable + " SET "
                    + "status = ?, continuation_phase = ?, checkpoint_json = ?, turn_index = ?, total_steps = ?, "
                    + "step_in_turn = ?, active_step_in_progress = ?, handoff_count = ?, active_profile_id = ?, "
                    + "last_committed_entry_id = ?, active_assistant_entry_id = ?, active_approval_id = ?, "
                    + "unknown_tool_call_id = ?, input_tokens = ?, output_tokens = ?, total_tokens = ?, "
                    + "total_cost_usd = ?, deadline_at = ?, recovery_attempts = ?, next_attempt_at = ?, "
                    + "error_code = ?, error_message = ?, owner_instance_id = NULL, lease_fencing_token = 0, "
                    + "lease_heartbeat_at = NULL, updated_at = ? "
                    + "WHERE turn_id = ? AND owner_instance_id = ? AND execution_generation = ? "
                    + "AND lease_fencing_token = ? AND status = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, TurnStatus.QUEUED.name());
                int idx = bindCheckpointColumns(ps, 2, nextCp);
                ps.setInt(idx++, nextRecovery);
                JdbcSupport.setTimestampUtc(ps, idx++, Timestamp.from(nextAttemptAt));
                ps.setString(idx++, errorCode);
                ps.setString(idx++, errorMessage);
                JdbcSupport.setTimestampUtc(ps, idx++, Timestamp.from(now));
                bindOwnershipWhere(ps, idx, turnId, ownership);
                if (ps.executeUpdate() != 1) {
                    throw new StaleTurnOwnershipException(turnId, ownership,
                            "Ownership predicate failed requeueing turn " + turnId);
                }
            }
            return readTurnInTransaction(conn, turnId).orElseThrow();
        }, "Failed to requeue turn " + turnId);
    }

    @Override
    public TurnRecord markTerminal(
            String turnId,
            DurableOwnership ownership,
            TurnStatus terminalStatus,
            ContinuationCheckpoint checkpoint,
            RunTerminationReason terminationReason,
            String finalOutputText,
            String errorCode,
            String errorMessage,
            Instant nowOverride
    ) {
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(ownership, "ownership");
        Objects.requireNonNull(terminalStatus, "terminalStatus");
        Objects.requireNonNull(checkpoint, "checkpoint");
        if (!terminalStatus.isTerminal()) {
            throw new IllegalArgumentException("Expected terminal TurnStatus, got: " + terminalStatus);
        }

        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            TurnRecord current = lockAndVerifyRunningOwnership(conn, turnId, ownership);
            long advanced = leaseManager.advanceFencingEpochInTransaction(
                    conn, current.sessionId(), ownership.ownerInstanceId(), ownership.leaseFencingToken(), false, now);
            if (advanced < 0L) {
                throw new StaleTurnOwnershipException(turnId, ownership,
                        "Lease ownership lost while finalizing turn " + turnId);
            }

            ContinuationCheckpoint terminalCp = checkpoint.toBuilder()
                    .phase(ContinuationPhase.TERMINAL)
                    .activeStepInProgress(false)
                    .build();

            String sql = "UPDATE " + turnsTable + " SET "
                    + "status = ?, continuation_phase = ?, checkpoint_json = ?, turn_index = ?, total_steps = ?, "
                    + "step_in_turn = ?, active_step_in_progress = ?, handoff_count = ?, active_profile_id = ?, "
                    + "last_committed_entry_id = ?, active_assistant_entry_id = ?, active_approval_id = ?, "
                    + "unknown_tool_call_id = ?, input_tokens = ?, output_tokens = ?, total_tokens = ?, "
                    + "total_cost_usd = ?, deadline_at = ?, termination_reason = ?, final_output_text = ?, "
                    + "error_code = ?, error_message = ?, owner_instance_id = NULL, lease_fencing_token = 0, "
                    + "lease_heartbeat_at = NULL, updated_at = ?, completed_at = ? "
                    + "WHERE turn_id = ? AND owner_instance_id = ? AND execution_generation = ? "
                    + "AND lease_fencing_token = ? AND status = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, terminalStatus.name());
                int idx = bindCheckpointColumns(ps, 2, terminalCp);
                ps.setString(idx++, terminationReason != null ? terminationReason.name() : null);
                ps.setString(idx++, finalOutputText);
                ps.setString(idx++, errorCode);
                ps.setString(idx++, errorMessage);
                JdbcSupport.setTimestampUtc(ps, idx++, Timestamp.from(now));
                JdbcSupport.setTimestampUtc(ps, idx++, Timestamp.from(now));
                bindOwnershipWhere(ps, idx, turnId, ownership);
                if (ps.executeUpdate() != 1) {
                    throw new StaleTurnOwnershipException(turnId, ownership,
                            "Ownership predicate failed finalizing turn " + turnId);
                }
            }

            // Clear reserved logical head ONLY after terminal commit in same TX
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE " + queuesTable + " SET active_turn_id = NULL, updated_at = ?"
                            + " WHERE session_id = ? AND active_turn_id = ?")) {
                JdbcSupport.setTimestampUtc(ps, 1, Timestamp.from(now));
                ps.setString(2, current.sessionId());
                ps.setString(3, turnId);
                ps.executeUpdate();
            }
            return readTurnInTransaction(conn, turnId).orElseThrow();
        }, "Failed to finalize turn " + turnId);
    }

    @Override
    public TurnRecord quarantineSessionAndFailTurn(
            String turnId,
            DurableOwnership ownership,
            String quarantineReason,
            String errorCode,
            String errorMessage,
            Instant nowOverride
    ) {
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(ownership, "ownership");
        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            TurnRecord current = lockAndVerifyRunningOwnership(conn, turnId, ownership);
            long advanced = leaseManager.advanceFencingEpochInTransaction(
                    conn, current.sessionId(), ownership.ownerInstanceId(), ownership.leaseFencingToken(), false, now);
            if (advanced < 0L) {
                throw new StaleTurnOwnershipException(turnId, ownership,
                        "Lease ownership lost while quarantining session for turn " + turnId);
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE " + queuesTable
                            + " SET quarantined = " + dialect.booleanTrueLiteral()
                            + ", quarantine_reason = ?, active_turn_id = NULL, updated_at = ?"
                            + " WHERE session_id = ?")) {
                ps.setString(1, quarantineReason);
                JdbcSupport.setTimestampUtc(ps, 2, Timestamp.from(now));
                ps.setString(3, current.sessionId());
                ps.executeUpdate();
            }

            ContinuationCheckpoint terminalCp = current.checkpoint().toBuilder()
                    .phase(ContinuationPhase.TERMINAL)
                    .activeStepInProgress(false)
                    .build();
            String sql = "UPDATE " + turnsTable + " SET "
                    + "status = ?, continuation_phase = ?, checkpoint_json = ?, turn_index = ?, total_steps = ?, "
                    + "step_in_turn = ?, active_step_in_progress = ?, handoff_count = ?, active_profile_id = ?, "
                    + "last_committed_entry_id = ?, active_assistant_entry_id = ?, active_approval_id = ?, "
                    + "unknown_tool_call_id = ?, input_tokens = ?, output_tokens = ?, total_tokens = ?, "
                    + "total_cost_usd = ?, deadline_at = ?, termination_reason = ?, error_code = ?, "
                    + "error_message = ?, owner_instance_id = NULL, lease_fencing_token = 0, "
                    + "lease_heartbeat_at = NULL, updated_at = ?, completed_at = ? "
                    + "WHERE turn_id = ? AND owner_instance_id = ? AND execution_generation = ? "
                    + "AND lease_fencing_token = ? AND status = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, TurnStatus.FAILED.name());
                int idx = bindCheckpointColumns(ps, 2, terminalCp);
                ps.setString(idx++, RunTerminationReason.ERROR.name());
                ps.setString(idx++, errorCode != null ? errorCode : "SESSION_BRANCH_DIVERGED");
                ps.setString(idx++, errorMessage != null ? errorMessage : quarantineReason);
                JdbcSupport.setTimestampUtc(ps, idx++, Timestamp.from(now));
                JdbcSupport.setTimestampUtc(ps, idx++, Timestamp.from(now));
                bindOwnershipWhere(ps, idx, turnId, ownership);
                if (ps.executeUpdate() != 1) {
                    throw new StaleTurnOwnershipException(turnId, ownership,
                            "Ownership predicate failed quarantining turn " + turnId);
                }
            }
            return readTurnInTransaction(conn, turnId).orElseThrow();
        }, "Failed to quarantine session for turn " + turnId);
    }

    @Override
    public List<TurnRecord> reclaimStaleRunning(
            int maxBatchSize,
            Duration retryBackoff,
            Instant nowOverride
    ) {
        int limit = maxBatchSize <= 0 ? 50 : maxBatchSize;
        Duration delay = retryBackoff != null ? retryBackoff : Duration.ZERO;
        List<StaleCandidate> candidates = findStaleRunningCandidates(limit, nowOverride);
        List<TurnRecord> reclaimed = new ArrayList<>();
        for (StaleCandidate candidate : candidates) {
            Optional<TurnRecord> rec = reclaimSingleStale(candidate, delay, nowOverride);
            rec.ifPresent(reclaimed::add);
        }
        return List.copyOf(reclaimed);
    }

    private List<StaleCandidate> findStaleRunningCandidates(int limit, Instant nowOverride) {
        try (Connection conn = dataSource.getConnection()) {
            Instant now = resolveNow(conn, nowOverride);
            StringBuilder sql = new StringBuilder(
                    "SELECT t.turn_id, t.session_id, t.lease_fencing_token FROM ")
                    .append(turnsTable).append(" t LEFT JOIN ").append(leasesTable)
                    .append(" l ON l.session_id = t.session_id")
                    .append(" WHERE t.status = ? AND (l.session_id IS NULL OR l.expires_at <= ?)")
                    .append(" ORDER BY t.lease_heartbeat_at ASC");
            dialect.appendLimitOffset(sql, false);
            List<StaleCandidate> list = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                ps.setString(1, TurnStatus.RUNNING.name());
                JdbcSupport.setTimestampUtc(ps, 2, Timestamp.from(now));
                ps.setInt(3, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(new StaleCandidate(rs.getString(1), rs.getString(2), rs.getLong(3)));
                    }
                }
            }
            return list;
        } catch (SQLException e) {
            throw new DurableInfrastructureException("JDBC error finding stale running turns", e);
        }
    }

    private Optional<TurnRecord> reclaimSingleStale(
            StaleCandidate candidate,
            Duration retryBackoff,
            Instant nowOverride
    ) {
        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            // Canonical lock order: leases -> queues -> turns
            long advanced = leaseManager.advanceFencingEpochInTransaction(
                    conn, candidate.sessionId(), null, candidate.fencingToken(), true, now);
            if (advanced < 0L) {
                conn.rollback();
                return Optional.empty();
            }
            lockQueueRow(conn, candidate.sessionId());
            Optional<TurnRecord> turnOpt = lockAndReadTurnInTransaction(conn, candidate.turnId());
            if (turnOpt.isEmpty()) {
                conn.rollback();
                return Optional.empty();
            }
            TurnRecord turn = turnOpt.get();
            if (turn.status() != TurnStatus.RUNNING || turn.leaseFencingToken() != candidate.fencingToken()) {
                conn.rollback();
                return Optional.empty();
            }

            int nextRecovery = turn.recoveryAttempts() + 1;
            ContinuationCheckpoint nextCp = turn.checkpoint();
            Instant nextAttemptAt = JdbcDurableSupport.truncateMicros(now.plus(retryBackoff));
            if (nextRecovery >= turn.maxAttempts()) {
                nextCp = nextCp.toBuilder()
                        .phase(ContinuationPhase.FAILURE_CLEANUP_PENDING)
                        .pendingErrorCode("RECOVERY_ATTEMPTS_EXHAUSTED")
                        .pendingErrorMessage("Turn exceeded maximum crash recovery attempts (" + turn.maxAttempts() + ")")
                        .build();
                nextAttemptAt = now;
            }

            String sql = "UPDATE " + turnsTable + " SET "
                    + "status = ?, continuation_phase = ?, checkpoint_json = ?, recovery_attempts = ?, "
                    + "next_attempt_at = ?, owner_instance_id = NULL, lease_fencing_token = 0, "
                    + "lease_heartbeat_at = NULL, updated_at = ? "
                    + "WHERE turn_id = ? AND status = ? AND lease_fencing_token = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, TurnStatus.QUEUED.name());
                ps.setString(2, nextCp.phase().name());
                ps.setString(3, DurableJsonCodec.encodeCheckpointExtra(nextCp));
                ps.setInt(4, nextRecovery);
                JdbcSupport.setTimestampUtc(ps, 5, Timestamp.from(nextAttemptAt));
                JdbcSupport.setTimestampUtc(ps, 6, Timestamp.from(now));
                ps.setString(7, turn.turnId());
                ps.setString(8, TurnStatus.RUNNING.name());
                ps.setLong(9, candidate.fencingToken());
                if (ps.executeUpdate() != 1) {
                    conn.rollback();
                    return Optional.empty();
                }
            }
            return readTurnInTransaction(conn, turn.turnId());
        }, "Failed to reclaim stale turn " + candidate.turnId());
    }

    @Override
    public TurnRecord requestCancel(
            String turnId,
            String actorPrincipalId,
            String reason,
            Instant nowOverride
    ) {
        Objects.requireNonNull(turnId, "turnId");
        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            Optional<TurnRecord> peek = readTurnInTransaction(conn, turnId);
            if (peek.isEmpty()) {
                throw new DurableException("TURN_NOT_FOUND", "Turn not found: " + turnId);
            }
            // Canonical lock order: queues -> turns -> approvals
            lockQueueRow(conn, peek.get().sessionId());
            TurnRecord turn = lockAndReadTurnInTransaction(conn, turnId)
                    .orElseThrow(() -> new DurableException("TURN_NOT_FOUND", "Turn not found: " + turnId));
            if (turn.status().isTerminal()) {
                return turn;
            }
            String effectiveReason = (reason == null || reason.isBlank()) ? "Cancelled by user" : reason;

            // 1. Direct unstarted cancellation (RFC-028 §4.2, §5.3)
            if (turn.isGenuinelyUnstarted()) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE " + turnsTable + " SET status = ?, continuation_phase = ?, cancel_requested = "
                                + dialect.booleanTrueLiteral() + ", cancel_reason = ?, termination_reason = ?, "
                                + "updated_at = ?, completed_at = ? WHERE turn_id = ?")) {
                    ps.setString(1, TurnStatus.CANCELLED.name());
                    ps.setString(2, ContinuationPhase.TERMINAL.name());
                    ps.setString(3, effectiveReason);
                    ps.setString(4, RunTerminationReason.ABORTED.name());
                    JdbcSupport.setTimestampUtc(ps, 5, Timestamp.from(now));
                    JdbcSupport.setTimestampUtc(ps, 6, Timestamp.from(now));
                    ps.setString(7, turnId);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE " + queuesTable + " SET active_turn_id = NULL, updated_at = ?"
                                + " WHERE session_id = ? AND active_turn_id = ?")) {
                    JdbcSupport.setTimestampUtc(ps, 1, Timestamp.from(now));
                    ps.setString(2, turn.sessionId());
                    ps.setString(3, turnId);
                    ps.executeUpdate();
                }
                return readTurnInTransaction(conn, turnId).orElseThrow();
            }

            // 2. If suspended waiting approval, atomically mark approval CANCELLED if not already decided
            if (turn.status() == TurnStatus.SUSPENDED_WAITING_APPROVAL
                    && turn.checkpoint().activeApprovalId() != null) {
                approvalStore.markCancelledInTransaction(
                        conn, turn.sessionId(), turn.checkpoint().activeApprovalId(), turnId, actorPrincipalId, now);
            }

            // 3. RUNNING -> flag cancel_requested (worker transitions to CANCEL_CLEANUP_PENDING)
            if (turn.status() == TurnStatus.RUNNING) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE " + turnsTable + " SET cancel_requested = " + dialect.booleanTrueLiteral()
                                + ", cancel_reason = ?, updated_at = ? WHERE turn_id = ?")) {
                    ps.setString(1, effectiveReason);
                    JdbcSupport.setTimestampUtc(ps, 2, Timestamp.from(now));
                    ps.setString(3, turnId);
                    ps.executeUpdate();
                }
                return readTurnInTransaction(conn, turnId).orElseThrow();
            }

            // 4. SUSPENDED_* or started QUEUED -> requeue as CANCEL_CLEANUP_PENDING retaining active_turn_id
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE " + turnsTable + " SET status = ?, continuation_phase = ?, cancel_requested = "
                            + dialect.booleanTrueLiteral() + ", cancel_reason = ?, next_attempt_at = ?, "
                            + "owner_instance_id = NULL, lease_fencing_token = 0, lease_heartbeat_at = NULL, "
                            + "updated_at = ? WHERE turn_id = ?")) {
                ps.setString(1, TurnStatus.QUEUED.name());
                ps.setString(2, ContinuationPhase.CANCEL_CLEANUP_PENDING.name());
                ps.setString(3, effectiveReason);
                JdbcSupport.setTimestampUtc(ps, 4, Timestamp.from(now));
                JdbcSupport.setTimestampUtc(ps, 5, Timestamp.from(now));
                ps.setString(6, turnId);
                ps.executeUpdate();
            }
            return readTurnInTransaction(conn, turnId).orElseThrow();
        }, "Failed to request cancel for turn " + turnId);
    }

    @Override
    public TurnRecord recordApprovalAndResume(
            String turnId,
            String approvalId,
            ApprovalDecision decision,
            String actorPrincipalId,
            String policyFingerprint,
            Instant nowOverride
    ) {
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(approvalId, "approvalId");
        Objects.requireNonNull(decision, "decision");

        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            Optional<TurnRecord> peek = readTurnInTransaction(conn, turnId);
            if (peek.isEmpty()) {
                throw new DurableException("TURN_NOT_FOUND", "Turn not found: " + turnId);
            }
            // Canonical lock order: queues -> turns -> approvals
            lockQueueRow(conn, peek.get().sessionId());
            TurnRecord turn = lockAndReadTurnInTransaction(conn, turnId)
                    .orElseThrow(() -> new DurableException("TURN_NOT_FOUND", "Turn not found: " + turnId));

            DurableApprovalRecord incoming = DurableApprovalRecord.fromDecision(
                    approvalId, turn.sessionId(), turnId, decision, actorPrincipalId, policyFingerprint, now);

            Optional<DurableApprovalRecord> existingOpt = approvalStore.getDecisionInTransaction(conn, approvalId);
            if (existingOpt.isPresent()) {
                DurableApprovalRecord existing = existingOpt.get();
                if (existing.matchesDecision(incoming) && Objects.equals(turnId, existing.turnId())) {
                    return turn;
                }
                throw new DurableSessionConflictException(turn.sessionId(),
                        "Approval '" + approvalId + "' already finalized as " + existing.decisionKind());
            }

            if (turn.status() != TurnStatus.SUSPENDED_WAITING_APPROVAL
                    || !approvalId.equals(turn.checkpoint().activeApprovalId())) {
                throw new DurableSessionConflictException(turn.sessionId(),
                        "Turn '" + turnId + "' is not awaiting approval '" + approvalId
                                + "' (status=" + turn.status() + ")");
            }

            approvalStore.recordDecisionInTransaction(conn, incoming);

            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE " + turnsTable + " SET status = ?, continuation_phase = ?, next_attempt_at = ?, "
                            + "owner_instance_id = NULL, lease_fencing_token = 0, lease_heartbeat_at = NULL, "
                            + "updated_at = ? WHERE turn_id = ?")) {
                ps.setString(1, TurnStatus.QUEUED.name());
                ps.setString(2, ContinuationPhase.APPROVAL_DECISION_READY.name());
                JdbcSupport.setTimestampUtc(ps, 3, Timestamp.from(now));
                JdbcSupport.setTimestampUtc(ps, 4, Timestamp.from(now));
                ps.setString(5, turnId);
                ps.executeUpdate();
            }
            return readTurnInTransaction(conn, turnId).orElseThrow();
        }, "Failed to record approval and resume turn " + turnId);
    }

    @Override
    public boolean isDurableMode(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        String sql = "SELECT durable_mode FROM " + queuesTable + " WHERE session_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        } catch (SQLException e) {
            throw new DurableInfrastructureException("JDBC error checking durable mode for " + sessionId, e);
        }
    }

    @Override
    public boolean isQuarantined(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        String sql = "SELECT quarantined FROM " + queuesTable + " WHERE session_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        } catch (SQLException e) {
            throw new DurableInfrastructureException("JDBC error checking quarantine for " + sessionId, e);
        }
    }

    @Override
    public Optional<String> getQuarantineReason(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        String sql = "SELECT quarantined, quarantine_reason FROM " + queuesTable + " WHERE session_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getBoolean(1)) {
                    return Optional.ofNullable(rs.getString(2));
                }
                return Optional.empty();
            }
        } catch (SQLException e) {
            throw new DurableInfrastructureException("JDBC error reading quarantine reason for " + sessionId, e);
        }
    }

    @Override
    public int purgeTerminalBefore(Instant cutoff, int maxBatchSize) {
        Objects.requireNonNull(cutoff, "cutoff");
        int limit = maxBatchSize <= 0 ? 500 : maxBatchSize;
        Timestamp cutoffTs = Timestamp.from(JdbcDurableSupport.truncateMicros(cutoff));

        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            StringBuilder selectSql = new StringBuilder("SELECT t.turn_id FROM ")
                    .append(turnsTable).append(" t JOIN ").append(queuesTable)
                    .append(" q ON q.session_id = t.session_id")
                    .append(" WHERE q.quarantined = ").append(dialect.booleanFalseLiteral())
                    .append(" AND (q.active_turn_id IS NULL OR q.active_turn_id <> t.turn_id)")
                    .append(" AND t.status IN (?, ?, ?)")
                    .append(" AND t.completed_at IS NOT NULL AND t.completed_at < ?")
                    .append(" ORDER BY t.completed_at ASC");
            dialect.appendLimitOffset(selectSql, false);

            List<String> turnIds = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(selectSql.toString())) {
                ps.setString(1, TurnStatus.COMPLETED.name());
                ps.setString(2, TurnStatus.FAILED.name());
                ps.setString(3, TurnStatus.CANCELLED.name());
                JdbcSupport.setTimestampUtc(ps, 4, cutoffTs);
                ps.setInt(5, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        turnIds.add(rs.getString(1));
                    }
                }
            }
            if (turnIds.isEmpty()) {
                return 0;
            }
            deleteByTurnIdsInTable(conn, auditTable, turnIds);
            deleteByTurnIdsInTable(conn, toolExecTable, turnIds);
            approvalStore.deleteByTurnIdsInTransaction(conn, turnIds);
            return deleteByTurnIdsInTable(conn, turnsTable, turnIds);
        }, "Failed to purge terminal turns before " + cutoff);
    }

    // --- Package-private helpers shared with JdbcToolExecutionJournal ---

    Instant resolveNow(Connection conn, Instant nowOverride) throws SQLException {
        return JdbcDurableSupport.resolveNow(conn, dialect, clock, nowOverride);
    }

    QueueRow lockQueueRow(Connection conn, String sessionId) throws SQLException {
        StringBuilder sql = new StringBuilder(
                "SELECT active_turn_id, next_seq_no, durable_mode, quarantined, quarantine_reason FROM ")
                .append(SqlDialect.formatTableWithLockHint(queuesTable, dialect))
                .append(" WHERE session_id = ?");
        dialect.appendForUpdate(sql);
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new QueueRow(
                        sessionId,
                        rs.getString(1),
                        rs.getLong(2),
                        rs.getBoolean(3),
                        rs.getBoolean(4),
                        rs.getString(5)
                );
            }
        }
    }

    Optional<TurnRecord> readTurnInTransaction(Connection conn, String turnId) throws SQLException {
        String sql = "SELECT " + TURN_SELECT_COLUMNS + " FROM " + turnsTable + " WHERE turn_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, turnId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapTurnRow(rs)) : Optional.empty();
            }
        }
    }

    Optional<TurnRecord> lockAndReadTurnInTransaction(Connection conn, String turnId) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT ").append(TURN_SELECT_COLUMNS)
                .append(" FROM ").append(SqlDialect.formatTableWithLockHint(turnsTable, dialect))
                .append(" WHERE turn_id = ?");
        dialect.appendForUpdate(sql);
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setString(1, turnId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapTurnRow(rs)) : Optional.empty();
            }
        }
    }

    TurnRecord lockAndVerifyRunningOwnership(Connection conn, String turnId, DurableOwnership ownership)
            throws SQLException {
        Optional<TurnRecord> peek = readTurnInTransaction(conn, turnId);
        if (peek.isEmpty()) {
            throw new StaleTurnOwnershipException(turnId, ownership, "Turn not found: " + turnId);
        }
        String sessionId = peek.get().sessionId();
        // Canonical lock order: leases -> queues -> turns
        long currentLeaseToken = leaseManager.lockAndReadFencingTokenInTransaction(conn, sessionId);
        if (currentLeaseToken > ownership.leaseFencingToken()) {
            throw new StaleTurnOwnershipException(turnId, ownership,
                    "Lease fencing token advanced for session '" + sessionId
                            + "' (expected=" + ownership.leaseFencingToken() + ", current=" + currentLeaseToken + ")");
        }
        lockQueueRow(conn, sessionId);
        TurnRecord turn = lockAndReadTurnInTransaction(conn, turnId)
                .orElseThrow(() -> new StaleTurnOwnershipException(turnId, ownership, "Turn not found: " + turnId));
        if (turn.status() != TurnStatus.RUNNING
                || !Objects.equals(turn.ownerInstanceId(), ownership.ownerInstanceId())
                || turn.executionGeneration() != ownership.executionGeneration()
                || turn.leaseFencingToken() != ownership.leaseFencingToken()) {
            throw new StaleTurnOwnershipException(turnId, ownership,
                    "Stale ownership for turn '" + turnId + "' (status=" + turn.status()
                            + ", gen=" + turn.executionGeneration()
                            + ", token=" + turn.leaseFencingToken() + ")");
        }
        return turn;
    }

    private QueueRow lockOrAdoptSessionQueue(Connection conn, String sessionId, Instant now) throws SQLException {
        QueueRow existing = lockQueueRow(conn, sessionId);
        if (existing != null) {
            return existing;
        }
        // First durable adoption: acquire exclusive lease lock (leases -> queues) without creating an active lease
        for (int attempt = 0; attempt < MAX_QUEUE_ADOPTION_RETRIES; attempt++) {
            leaseManager.lockForDurableAdoptionInTransaction(conn, sessionId, now);
            QueueRow rechecked = lockQueueRow(conn, sessionId);
            if (rechecked != null) {
                return rechecked;
            }
            DurableSessionAdoptionGuard.verifySafeForDurableAdoption(sessionStore, sessionId);

            String insertSql = "INSERT INTO " + queuesTable
                    + " (session_id, active_turn_id, next_seq_no, durable_mode, quarantined, quarantine_reason, updated_at)"
                    + " VALUES (?, NULL, 1, " + dialect.booleanTrueLiteral() + ", "
                    + dialect.booleanFalseLiteral() + ", NULL, ?)";
            Savepoint sp = conn.setSavepoint();
            try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                ps.setString(1, sessionId);
                JdbcSupport.setTimestampUtc(ps, 2, Timestamp.from(now));
                ps.executeUpdate();
                JdbcDurableSupport.releaseSavepointQuietly(conn, sp);
                return lockQueueRow(conn, sessionId);
            } catch (SQLException e) {
                if (dialect.isDuplicateKeyException(e)) {
                    JdbcDurableSupport.rollbackToSavepointQuietly(conn, sp);
                    JdbcDurableSupport.releaseSavepointQuietly(conn, sp);
                    QueueRow raced = lockQueueRow(conn, sessionId);
                    if (raced != null) {
                        return raced;
                    }
                    continue;
                }
                throw e;
            }
        }
        throw new DurableInfrastructureException("Failed to initialize durable session queue for " + sessionId);
    }

    private Optional<TurnRecord> findByIdempotencyKeyInTx(
            Connection conn, String sessionId, String idempotencyKey) throws SQLException {
        String sql = "SELECT " + TURN_SELECT_COLUMNS + " FROM " + turnsTable
                + " WHERE session_id = ? AND idempotency_key = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            ps.setString(2, idempotencyKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapTurnRow(rs)) : Optional.empty();
            }
        }
    }

    private int countQueuedBySession(Connection conn, String sessionId) throws SQLException {
        String sql = "SELECT COUNT(*) FROM " + turnsTable + " WHERE session_id = ? AND status = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            ps.setString(2, TurnStatus.QUEUED.name());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private int countQueuedByTenant(Connection conn, String tenantId) throws SQLException {
        String sql = "SELECT COUNT(*) FROM " + turnsTable + " WHERE tenant_id = ? AND status = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, TurnStatus.QUEUED.name());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private String findMinQueuedTurnIdInTx(Connection conn, String sessionId) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT turn_id FROM ").append(turnsTable)
                .append(" WHERE session_id = ? AND status = ? ORDER BY seq_no ASC");
        dialect.appendLimit(sql, 1);
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setString(1, sessionId);
            ps.setString(2, TurnStatus.QUEUED.name());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private void insertTurn(Connection conn, TurnRecord r) throws SQLException {
        ContinuationCheckpoint cp = r.checkpoint();
        String sql = "INSERT INTO " + turnsTable + " ("
                + "turn_id, session_id, seq_no, tenant_id, principal_id, idempotency_key, payload_digest, "
                + "status, continuation_phase, input_json, source, model_id, provider_id, profile_id, "
                + "metadata_json, checkpoint_json, execution_generation, recovery_attempts, max_attempts, "
                + "yield_count, max_yields, turn_index, total_steps, step_in_turn, active_step_in_progress, "
                + "handoff_count, active_profile_id, last_committed_entry_id, active_assistant_entry_id, "
                + "active_approval_id, unknown_tool_call_id, input_tokens, output_tokens, total_tokens, "
                + "total_cost_usd, deadline_at, owner_instance_id, lease_fencing_token, lease_heartbeat_at, "
                + "next_attempt_at, cancel_requested, cancel_reason, termination_reason, final_output_text, "
                + "error_code, error_message, created_at, updated_at, started_at, completed_at"
                + ") VALUES ("
                + "?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, "
                + "?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int i = 1;
            ps.setString(i++, r.turnId());
            ps.setString(i++, r.sessionId());
            ps.setLong(i++, r.seqNo());
            ps.setString(i++, r.tenantId());
            ps.setString(i++, r.principalId());
            ps.setString(i++, r.idempotencyKey());
            ps.setString(i++, r.payloadDigest());
            ps.setString(i++, r.status().name());
            ps.setString(i++, cp.phase().name());
            ps.setString(i++, r.inputJson());
            ps.setString(i++, r.source());
            ps.setString(i++, r.modelId());
            ps.setString(i++, r.providerId());
            ps.setString(i++, r.profileId());
            ps.setString(i++, DurableJsonCodec.encodeMetadata(r.metadata()));
            ps.setString(i++, DurableJsonCodec.encodeCheckpointExtra(cp));
            ps.setLong(i++, r.executionGeneration());
            ps.setInt(i++, r.recoveryAttempts());
            ps.setInt(i++, r.maxAttempts());
            ps.setInt(i++, r.yieldCount());
            ps.setInt(i++, r.maxYields());
            ps.setInt(i++, cp.turnIndex());
            ps.setInt(i++, cp.totalSteps());
            ps.setInt(i++, cp.stepInTurn());
            ps.setBoolean(i++, cp.activeStepInProgress());
            ps.setInt(i++, cp.handoffCount());
            ps.setString(i++, cp.activeProfileId());
            ps.setString(i++, cp.lastCommittedEntryId());
            ps.setString(i++, cp.activeAssistantEntryId());
            ps.setString(i++, cp.activeApprovalId());
            ps.setString(i++, cp.unknownToolCallId());
            ps.setLong(i++, cp.inputTokens());
            ps.setLong(i++, cp.outputTokens());
            ps.setLong(i++, cp.totalTokens());
            ps.setDouble(i++, cp.totalCostUsd());
            JdbcSupport.setTimestampUtc(ps, i++, cp.deadlineAt());
            ps.setString(i++, r.ownerInstanceId());
            ps.setLong(i++, r.leaseFencingToken());
            JdbcSupport.setTimestampUtc(ps, i++, r.leaseHeartbeatAt());
            JdbcSupport.setTimestampUtc(ps, i++, r.nextAttemptAt());
            ps.setBoolean(i++, r.cancelRequested());
            ps.setString(i++, r.cancelReason());
            ps.setString(i++, r.terminationReason() != null ? r.terminationReason().name() : null);
            ps.setString(i++, r.finalOutputText());
            ps.setString(i++, r.errorCode());
            ps.setString(i++, r.errorMessage());
            JdbcSupport.setTimestampUtc(ps, i++, r.createdAt());
            JdbcSupport.setTimestampUtc(ps, i++, r.updatedAt());
            JdbcSupport.setTimestampUtc(ps, i++, r.startedAt());
            JdbcSupport.setTimestampUtc(ps, i++, r.completedAt());
            ps.executeUpdate();
        }
    }

    private static int bindCheckpointColumns(PreparedStatement ps, int startIdx, ContinuationCheckpoint cp)
            throws SQLException {
        int i = startIdx;
        ps.setString(i++, cp.phase().name());
        ps.setString(i++, DurableJsonCodec.encodeCheckpointExtra(cp));
        ps.setInt(i++, cp.turnIndex());
        ps.setInt(i++, cp.totalSteps());
        ps.setInt(i++, cp.stepInTurn());
        ps.setBoolean(i++, cp.activeStepInProgress());
        ps.setInt(i++, cp.handoffCount());
        ps.setString(i++, cp.activeProfileId());
        ps.setString(i++, cp.lastCommittedEntryId());
        ps.setString(i++, cp.activeAssistantEntryId());
        ps.setString(i++, cp.activeApprovalId());
        ps.setString(i++, cp.unknownToolCallId());
        ps.setLong(i++, cp.inputTokens());
        ps.setLong(i++, cp.outputTokens());
        ps.setLong(i++, cp.totalTokens());
        ps.setDouble(i++, cp.totalCostUsd());
        JdbcSupport.setTimestampUtc(ps, i++, JdbcDurableSupport.truncateMicros(cp.deadlineAt()));
        return i;
    }

    private static void bindOwnershipWhere(
            PreparedStatement ps, int startIdx, String turnId, DurableOwnership ownership) throws SQLException {
        ps.setString(startIdx, turnId);
        ps.setString(startIdx + 1, ownership.ownerInstanceId());
        ps.setLong(startIdx + 2, ownership.executionGeneration());
        ps.setLong(startIdx + 3, ownership.leaseFencingToken());
        ps.setString(startIdx + 4, TurnStatus.RUNNING.name());
    }

    private static int deleteByTurnIdsInTable(Connection conn, String tableName, List<String> turnIds)
            throws SQLException {
        StringBuilder sql = new StringBuilder("DELETE FROM ").append(tableName).append(" WHERE turn_id IN (");
        for (int i = 0; i < turnIds.size(); i++) {
            if (i > 0) {
                sql.append(',');
            }
            sql.append('?');
        }
        sql.append(')');
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < turnIds.size(); i++) {
                ps.setString(i + 1, turnIds.get(i));
            }
            return ps.executeUpdate();
        }
    }

    static TurnRecord mapTurnRow(ResultSet rs) throws SQLException {
        String turnId = rs.getString(1);
        String sessionId = rs.getString(2);
        long seqNo = rs.getLong(3);
        String tenantId = rs.getString(4);
        String principalId = rs.getString(5);
        String idempotencyKey = rs.getString(6);
        String payloadDigest = rs.getString(7);
        TurnStatus status = TurnStatus.valueOf(rs.getString(8));
        ContinuationPhase phase = ContinuationPhase.valueOf(rs.getString(9));
        String inputJson = rs.getString(10);
        String source = rs.getString(11);
        String modelId = rs.getString(12);
        String providerId = rs.getString(13);
        String profileId = rs.getString(14);
        Map<String, Object> metadata = DurableJsonCodec.decodeMetadata(rs.getString(15));
        Map<String, Object> cpExtra = DurableJsonCodec.decodeCheckpointExtra(rs.getString(16));
        long executionGeneration = rs.getLong(17);
        int recoveryAttempts = rs.getInt(18);
        int maxAttempts = rs.getInt(19);
        int yieldCount = rs.getInt(20);
        int maxYields = rs.getInt(21);
        int turnIndex = rs.getInt(22);
        int totalSteps = rs.getInt(23);
        int stepInTurn = rs.getInt(24);
        boolean activeStepInProgress = rs.getBoolean(25);
        int handoffCount = rs.getInt(26);
        String activeProfileId = rs.getString(27);
        String lastCommittedEntryId = rs.getString(28);
        String activeAssistantEntryId = rs.getString(29);
        String activeApprovalId = rs.getString(30);
        String unknownToolCallId = rs.getString(31);
        long inputTokens = rs.getLong(32);
        long outputTokens = rs.getLong(33);
        long totalTokens = rs.getLong(34);
        double totalCostUsd = rs.getDouble(35);
        Instant deadlineAt = JdbcSupport.getInstantUtc(rs, 36);
        String ownerInstanceId = rs.getString(37);
        long leaseFencingToken = rs.getLong(38);
        Instant leaseHeartbeatAt = JdbcSupport.getInstantUtc(rs, 39);
        Instant nextAttemptAt = JdbcSupport.getInstantUtc(rs, 40);
        boolean cancelRequested = rs.getBoolean(41);
        String cancelReason = rs.getString(42);
        String termReasonRaw = rs.getString(43);
        RunTerminationReason termReason = termReasonRaw != null ? RunTerminationReason.valueOf(termReasonRaw) : null;
        String finalOutputText = rs.getString(44);
        String errorCode = rs.getString(45);
        String errorMessage = rs.getString(46);
        Instant createdAt = JdbcSupport.getInstantUtc(rs, 47);
        Instant updatedAt = JdbcSupport.getInstantUtc(rs, 48);
        Instant startedAt = JdbcSupport.getInstantUtc(rs, 49);
        Instant completedAt = JdbcSupport.getInstantUtc(rs, 50);

        GuardrailDecision guardrailDecision = cpExtra.get("guardrailDecision") instanceof String s
                ? GuardrailDecision.valueOf(s)
                : GuardrailDecision.NONE;
        RunTerminationReason pendingTermReason = cpExtra.get("pendingTerminationReason") instanceof String s
                ? RunTerminationReason.valueOf(s)
                : null;
        String pendingFinalOutput = cpExtra.get("pendingFinalOutputText") instanceof String s ? s : null;
        String pendingErrorCode = cpExtra.get("pendingErrorCode") instanceof String s ? s : null;
        String pendingErrorMessage = cpExtra.get("pendingErrorMessage") instanceof String s ? s : null;
        String activeHandoffTarget = cpExtra.get("activeHandoffTargetProfileId") instanceof String s ? s : null;
        String effectiveModelId = cpExtra.get("effectiveModelId") instanceof String s ? s : modelId;
        String effectiveProviderId = cpExtra.get("effectiveProviderId") instanceof String s ? s : providerId;

        ContinuationCheckpoint checkpoint = new ContinuationCheckpoint(
                phase,
                turnIndex,
                totalSteps,
                stepInTurn,
                activeStepInProgress,
                handoffCount,
                activeProfileId,
                effectiveModelId,
                effectiveProviderId,
                lastCommittedEntryId,
                activeAssistantEntryId,
                activeApprovalId,
                unknownToolCallId,
                inputTokens,
                outputTokens,
                totalTokens,
                totalCostUsd,
                deadlineAt,
                guardrailDecision,
                pendingTermReason,
                pendingFinalOutput,
                pendingErrorCode,
                pendingErrorMessage,
                activeHandoffTarget
        );

        return new TurnRecord(
                turnId,
                sessionId,
                seqNo,
                tenantId,
                principalId,
                idempotencyKey,
                payloadDigest,
                status,
                checkpoint,
                inputJson,
                source,
                modelId,
                providerId,
                profileId,
                metadata,
                executionGeneration,
                recoveryAttempts,
                maxAttempts,
                yieldCount,
                maxYields,
                ownerInstanceId,
                leaseFencingToken,
                leaseHeartbeatAt,
                nextAttemptAt,
                cancelRequested,
                cancelReason,
                termReason,
                finalOutputText,
                errorCode,
                errorMessage,
                createdAt,
                updatedAt,
                startedAt,
                completedAt
        );
    }

    record QueueRow(
            String sessionId,
            String activeTurnId,
            long nextSeqNo,
            boolean durableMode,
            boolean quarantined,
            String quarantineReason
    ) {}

    private record CandidateHead(
            String sessionId,
            String turnId,
            Instant nextAttemptAt,
            long seqNo
    ) {}

    private record StaleCandidate(
            String turnId,
            String sessionId,
            long fencingToken
    ) {}

    public static final class Builder {
        private final DataSource dataSource;
        private SqlDialect dialect;
        private String tablePrefix = JdbcDialect.DEFAULT_TABLE_PREFIX;
        private boolean schemaAutoInit = false;
        private JdbcSessionLeaseManager leaseManager;
        private JdbcApprovalStore approvalStore;
        private SessionStore sessionStore;
        private Clock clock;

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

        public Builder leaseManager(JdbcSessionLeaseManager leaseManager) {
            this.leaseManager = leaseManager;
            return this;
        }

        public Builder approvalStore(JdbcApprovalStore approvalStore) {
            this.approvalStore = approvalStore;
            return this;
        }

        public Builder sessionStore(SessionStore sessionStore) {
            this.sessionStore = sessionStore;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        public JdbcTurnStore build() {
            return new JdbcTurnStore(this);
        }
    }
}
