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
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.DurableSessionAdoptionGuard;
import dev.openhusky.core.durable.DurableSessionConflictException;
import dev.openhusky.core.durable.GuardrailDecision;
import dev.openhusky.core.durable.InteractionDispatchClaim;
import dev.openhusky.core.durable.InteractionDispatchState;
import dev.openhusky.core.durable.InteractionParkSpec;
import dev.openhusky.core.durable.InteractionRecord;
import dev.openhusky.core.durable.InteractionState;
import dev.openhusky.core.durable.InteractionSubmitResult;
import dev.openhusky.core.durable.JournalEntryStatus;
import dev.openhusky.core.durable.SessionQuarantinedException;
import dev.openhusky.core.durable.StaleTurnOwnershipException;
import dev.openhusky.core.durable.ToolInvocationId;
import dev.openhusky.core.durable.TurnIdempotencyConflictException;
import dev.openhusky.core.durable.TurnQuotas;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnStore;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.durable.TurnStoreMetrics;
import dev.openhusky.core.durable.TurnWakeupChannel;
import dev.openhusky.core.interaction.InteractionErrorCodes;
import dev.openhusky.core.interaction.InteractionKind;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.ActiveSessionWindow;
import dev.openhusky.session.jdbc.JdbcSessionStore;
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
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Pure-JDBC authoritative {@link TurnStore} backed by {@code openhusky_durable_session_queues}
 * and {@code openhusky_turns} (RFC-028 §4, §5, §7.1).
 *
 * <p>Enforces strict per-session FIFO ordering via the reserved logical head anchor, atomic
 * lease + turn claiming under canonical lock order
 * ({@code tenant_quotas -> leases -> queues -> turns -> sessions -> tool_executions -> approvals}), DB-server
 * {@code CURRENT_TIMESTAMP} time authority (when {@code clock == null}), immediate fencing
 * epoch advancement on every release/yield/reclaim, and safe durable adoption checks.</p>
 */
public final class JdbcTurnStore implements TurnStore {

    static final String LEASE_OPERATION = "durable-turn";
    private static final int CANDIDATE_SCAN_LIMIT = 64;

    static final String TURN_SELECT_COLUMNS =
            "turn_id, session_id, seq_no, tenant_id, principal_id, idempotency_key, payload_digest, "
                    + "status, continuation_phase, input_json, source, model_id, provider_id, profile_id, "
                    + "metadata_json, checkpoint_json, execution_generation, recovery_attempts, max_attempts, "
                    + "yield_count, max_yields, turn_index, total_steps, step_in_turn, active_step_in_progress, "
                    + "handoff_count, active_profile_id, last_committed_entry_id, active_assistant_entry_id, "
                    + "active_approval_id, unknown_tool_call_id, input_tokens, output_tokens, total_tokens, "
                    + "total_cost_usd, deadline_at, owner_instance_id, lease_fencing_token, lease_heartbeat_at, "
                    + "next_attempt_at, cancel_requested, cancel_reason, termination_reason, final_output_text, "
                    + "error_code, error_message, created_at, updated_at, started_at, completed_at, execution_incarnation";

    private static final String RUNNING_OWNERSHIP_WHERE =
            "WHERE turn_id = ? AND owner_instance_id = ? AND execution_generation = ? "
                    + "AND lease_fencing_token = ? AND status = ? AND execution_incarnation = ?";

    private final DataSource dataSource;
    private final SqlDialect dialect;
    private final String tablePrefix;
    private final String queuesTable;
    private final String turnsTable;
    private final String toolExecTable;
    private final String auditTable;
    private final String leasesTable;
    private final String interactionsTable;
    private final boolean interactionsEnabled;
    private final JdbcSessionLeaseManager leaseManager;
    private final JdbcApprovalStore approvalStore;
    private final JdbcSessionStore sessionStore;
    private final TurnWakeupChannel wakeupChannel;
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
        this.interactionsTable = this.tablePrefix + "turn_interactions";
        this.interactionsEnabled = builder.interactionsEnabled;
        this.clock = builder.clock;
        this.wakeupChannel = builder.wakeupChannel;

        if (builder.leaseManager != null && (builder.leaseManager.dataSource() != dataSource
                || !builder.leaseManager.sqlDialect().equals(dialect)
                || !builder.leaseManager.tablePrefix().equals(tablePrefix))) {
            throw new IllegalArgumentException("Lease manager must match the turn store data source, dialect and table prefix");
        }

        if (builder.schemaAutoInit) {
            JdbcClusterSchema.initLeaseTable(this.dataSource, this.dialect, this.tablePrefix);
            JdbcClusterSchema.initDurableTurnTables(this.dataSource, this.dialect, this.tablePrefix);
            JdbcClusterSchema.initEventStreamTables(this.dataSource, this.dialect, this.tablePrefix);
            if (this.interactionsEnabled) {
                JdbcClusterSchema.initInteractionTable(this.dataSource, this.dialect, this.tablePrefix);
            }
        } else if (this.interactionsEnabled) {
            JdbcClusterSchema.verifyInteractionTable(this.dataSource, this.tablePrefix);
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

        this.sessionStore = builder.sessionStore != null ? builder.sessionStore
                : JdbcSessionStore.builder(dataSource).dialect(dialect)
                        .tablePrefix(leaseManager.sessionTablePrefix())
                        .fencingGuard(leaseManager.fencingGuard()).schemaAutoInit(builder.schemaAutoInit).build();
        if (!sessionStore.usesDataSource(dataSource)
                || !sessionStore.tablePrefix().equals(leaseManager.sessionTablePrefix())
                || !sessionStore.sqlDialect().name().equals(dialect.name())) {
            throw new IllegalArgumentException("Session store and lease manager must match the turn store data source and schema");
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
    public Optional<TurnWakeupChannel> wakeupChannel() {
        return Optional.ofNullable(wakeupChannel);
    }

    @Override
    public TurnRecord submit(
            Principal principal,
            SessionAccessPolicy accessPolicy,
            TurnSubmission submission,
            TurnQuotas quotas,
            Instant nowOverride
    ) {
        Objects.requireNonNull(principal, "principal");
        Objects.requireNonNull(submission, "submission");
        SessionAccessPolicy effectivePolicy = accessPolicy != null ? accessPolicy : SessionAccessPolicy.TENANT_ISOLATED;
        TurnQuotas effectiveQuotas = quotas != null ? quotas : TurnQuotas.unlimited();
        String sessionId = submission.sessionId();
        String inputJson = submission.encodeInputJson();
        String payloadDigest = submission.computePayloadDigest();

        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            if (effectiveQuotas.hasTenantLimit() && principal.tenantId() != null) {
                lockTenantQuota(conn, principal.tenantId(), now);
            }
            QueueRow queue = lockOrAdoptSessionQueue(conn, sessionId, principal, effectivePolicy, now);
            if (queue.quarantined()) {
                throw new SessionQuarantinedException(sessionId, queue.quarantineReason());
            }

            // 1. Idempotency deduplication BEFORE charging queue quota (RFC-028 §4.2, §4.4)
            if (submission.idempotencyKey() != null) {
                Optional<TurnRecord> existingOpt = findByIdempotencyKeyInTx(
                        conn, sessionId, submission.idempotencyKey());
                if (existingOpt.isPresent()) {
                    TurnRecord existing = existingOpt.get();
                    Principal existingOwner = Principal.of(existing.principalId(), existing.tenantId());
                    if (!effectivePolicy.permits(existingOwner, principal)) {
                        throw new SessionAccessDeniedException(sessionId, effectivePolicy);
                    }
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
            int effectiveMaxAttempts = submission.effectiveMaxAttempts(TurnSubmission.DEFAULT_MAX_ATTEMPTS);
            int effectiveMaxYields = submission.effectiveMaxYields(TurnSubmission.DEFAULT_MAX_YIELDS);
            String executionIncarnation = UUID.randomUUID().toString();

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
                    effectiveMaxAttempts,
                    0,
                    effectiveMaxYields,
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
                    null,
                    executionIncarnation
            );

            try {
                insertTurn(conn, record);
            } catch (SQLException e) {
                if (dialect.isDuplicateKeyException(e)) {
                    throw new DurableException("DUPLICATE_TURN_ID",
                            "Duplicate turnId '" + submission.turnId() + "'", e);
                }
                throw e;
            }
            return record;
        }, "Failed to submit durable turn for session " + sessionId);
    }

    JdbcSessionStore sessionStore() {
        return sessionStore;
    }

    @Override
    public Optional<Principal> getSessionOwner(String sessionId) {
        String sql = "SELECT owner_principal_id, owner_tenant_id FROM " + queuesTable + " WHERE session_id = ?";
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(Principal.of(rs.getString(1), rs.getString(2))) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new DurableInfrastructureException("Failed to read session owner for " + sessionId, e);
        }
    }

    @Override
    public TurnStoreMetrics queryMetrics(Instant now) {
        try (Connection conn = dataSource.getConnection()) {
            boolean useUtcDecode = JdbcDurableSupport.usesMysqlUtcTimestamp(conn, dialect);
            String sql = "SELECT COUNT(CASE WHEN status = 'SUSPENDED_UNKNOWN_EFFECT' THEN 1 END), "
                    + "COUNT(CASE WHEN status = 'SUSPENDED_WAITING_APPROVAL' THEN 1 END), "
                    + "COUNT(CASE WHEN continuation_phase IN ('CANCEL_CLEANUP_PENDING','FAILURE_CLEANUP_PENDING') THEN 1 END), "
                    + "COUNT(CASE WHEN status = 'SUSPENDED_WAITING_INTERACTION' THEN 1 END), "
                    + "MIN(CASE WHEN status IN ('SUSPENDED_UNKNOWN_EFFECT','SUSPENDED_WAITING_APPROVAL','SUSPENDED_WAITING_INTERACTION') THEN next_attempt_at END), "
                    + (useUtcDecode ? "UTC_TIMESTAMP(6)" : dialect.currentTimestampSql())
                    + " FROM " + turnsTable + " WHERE status NOT IN ('COMPLETED','FAILED','CANCELLED')";
            try (PreparedStatement ps = conn.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                Instant current = now != null
                        ? now
                        : clock != null ? clock.instant() : JdbcDurableSupport.readDbCurrentTimestamp(rs, 6, useUtcDecode);
                return TurnStoreMetrics.of(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                        JdbcSupport.getInstantUtc(rs, 5), current);
            }
        } catch (SQLException e) {
            throw new DurableInfrastructureException("Failed to query turn metrics", e);
        }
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
    public Optional<TurnRecord> findActiveTurn(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        StringBuilder sql = new StringBuilder("SELECT ").append(TURN_SELECT_COLUMNS)
                .append(" FROM ").append(turnsTable)
                .append(" WHERE session_id = ? AND status NOT IN ('COMPLETED', 'FAILED', 'CANCELLED')")
                .append(" ORDER BY seq_no ASC");
        dialect.appendLimitOffset(sql, false);
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setString(1, sessionId);
            ps.setInt(2, 1);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapTurnRow(rs));
                }
            }
            return Optional.empty();
        } catch (SQLException e) {
            throw new DurableInfrastructureException("JDBC error finding active turn for session " + sessionId, e);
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
            leaseManager.lockOrCreateLeaseRow(conn, sessionId, now);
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

            Optional<SessionLease> leaseOpt = leaseManager.tryAcquireInTransaction(
                    conn, sessionId, ownerInstanceId, LEASE_OPERATION, leaseTtl, now);
            if (leaseOpt.isEmpty()) {
                conn.rollback();
                return Optional.empty();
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
            TurnRecord turn = lockAndVerifyRunningOwnership(conn, turnId, ownership);
            String sessionId = turn.sessionId();
            if (!leaseManager.renewInTransaction(
                    conn, sessionId, ownership.ownerInstanceId(), ownership.leaseFencingToken(), leaseTtl, now)) {
                return false;
            }
            String sql = "UPDATE " + turnsTable
                    + " SET lease_heartbeat_at = ?, updated_at = ? " + RUNNING_OWNERSHIP_WHERE;
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                JdbcSupport.setTimestampUtc(ps, 1, Timestamp.from(now));
                JdbcSupport.setTimestampUtc(ps, 2, Timestamp.from(now));
                bindOwnershipWhere(ps, 3, turnId, ownership);
                if (ps.executeUpdate() != 1) {
                    throw new StaleTurnOwnershipException(turnId, ownership, "Heartbeat rejected: " + turnId);
                }
                return true;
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
                    + RUNNING_OWNERSHIP_WHERE;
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

            return parkTurn(conn, current, suspendedStatus, checkpoint, now);
        }, "Failed to suspend turn " + turnId);
    }

    private TurnRecord parkTurn(Connection conn, TurnRecord turn, TurnStatus status,
                                ContinuationCheckpoint checkpoint, Instant now) throws SQLException {
        String turnId = turn.turnId();
        var ownership = turn.ownership().orElseThrow();
        if (turn.cancelRequested()) {
            status = TurnStatus.QUEUED;
            checkpoint = checkpoint.toBuilder().phase(ContinuationPhase.CANCEL_CLEANUP_PENDING).build();
        }
        String sql = "UPDATE " + turnsTable + " SET "
                + "status = ?, continuation_phase = ?, checkpoint_json = ?, turn_index = ?, total_steps = ?, "
                + "step_in_turn = ?, active_step_in_progress = ?, handoff_count = ?, active_profile_id = ?, "
                + "last_committed_entry_id = ?, active_assistant_entry_id = ?, active_approval_id = ?, "
                + "unknown_tool_call_id = ?, input_tokens = ?, output_tokens = ?, total_tokens = ?, "
                + "total_cost_usd = ?, deadline_at = ?, owner_instance_id = NULL, lease_fencing_token = 0, "
                + "lease_heartbeat_at = NULL, next_attempt_at = ?, updated_at = ? "
                + RUNNING_OWNERSHIP_WHERE;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, status.name());
            int idx = bindCheckpointColumns(ps, 2, checkpoint);
            // 挂起期间没有定时重试，使用此时间保留挂起起点，部分核对只更新 updated_at。
            JdbcSupport.setTimestampUtc(ps, idx++, now);
            JdbcSupport.setTimestampUtc(ps, idx++, now);
            bindOwnershipWhere(ps, idx, turnId, ownership);
            if (ps.executeUpdate() != 1) {
                throw new StaleTurnOwnershipException(turnId, ownership,
                        "Ownership predicate failed parking turn " + turnId);
            }
        }
        return readTurnInTransaction(conn, turnId).orElseThrow();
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
            if (current.cancelRequested()) {
                return parkTurn(conn, current, TurnStatus.QUEUED, checkpoint, now);
            }

            int nextYield = current.yieldCount();
            int nextRecovery = current.recoveryAttempts();
            ContinuationCheckpoint nextCp = checkpoint;
            Instant nextAttemptAt = now;
            boolean alreadyInCleanup = checkpoint.phase() == ContinuationPhase.CANCEL_CLEANUP_PENDING
                    || checkpoint.phase() == ContinuationPhase.FAILURE_CLEANUP_PENDING;
            if (current.yieldCount() < current.maxYields()) {
                nextYield = current.yieldCount() + 1;
            } else {
                nextRecovery = current.recoveryAttempts() + 1;
                if (!alreadyInCleanup && nextRecovery >= current.maxAttempts()) {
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
                    + RUNNING_OWNERSHIP_WHERE;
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
            if (current.cancelRequested() && checkpoint.phase() != ContinuationPhase.CANCEL_CLEANUP_PENDING) {
                return parkTurn(conn, current, TurnStatus.QUEUED, checkpoint, now);
            }

            int nextRecovery = current.recoveryAttempts() + 1;
            ContinuationCheckpoint nextCp = checkpoint;
            Instant nextAttemptAt = JdbcDurableSupport.truncateMicros(now.plus(delay));
            boolean alreadyInCleanup = checkpoint.phase() == ContinuationPhase.CANCEL_CLEANUP_PENDING
                    || checkpoint.phase() == ContinuationPhase.FAILURE_CLEANUP_PENDING;
            if (!alreadyInCleanup && nextRecovery >= current.maxAttempts()) {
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
                    + RUNNING_OWNERSHIP_WHERE;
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
            if (current.cancelRequested() && terminalStatus != TurnStatus.CANCELLED) {
                return parkTurn(conn, current, TurnStatus.QUEUED, checkpoint, now);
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
                    + RUNNING_OWNERSHIP_WHERE;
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
        return quarantineSessionAndFailTurn(turnId, ownership, null, quarantineReason, errorCode, errorMessage, nowOverride);
    }

    @Override
    public TurnRecord quarantineSessionAndFailTurn(
            String turnId,
            DurableOwnership ownership,
            ContinuationCheckpoint checkpoint,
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
            ContinuationCheckpoint sourceCp = checkpoint != null ? checkpoint : current.checkpoint();
            return applyQuarantineInTransaction(
                    conn, current, ownership, sourceCp, quarantineReason, errorCode, errorMessage, now);
        }, "Failed to quarantine session for turn " + turnId);
    }

    private TurnRecord applyQuarantineInTransaction(
            Connection conn,
            TurnRecord current,
            DurableOwnership ownership,
            ContinuationCheckpoint sourceCp,
            String quarantineReason,
            String errorCode,
            String errorMessage,
            Instant now
    ) throws SQLException {
        String turnId = current.turnId();
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE " + queuesTable
                        + " SET quarantined = " + dialect.booleanTrueLiteral()
                        + ", quarantine_reason = ?, updated_at = ?"
                        + " WHERE session_id = ?")) {
            ps.setString(1, quarantineReason);
            JdbcSupport.setTimestampUtc(ps, 2, Timestamp.from(now));
            ps.setString(3, current.sessionId());
            ps.executeUpdate();
        }

        ContinuationCheckpoint terminalCp = sourceCp.toBuilder()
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
                + RUNNING_OWNERSHIP_WHERE;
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
    }

    @Override
    public List<TurnRecord> reclaimStaleRunning(
            int maxBatchSize,
            Duration retryBackoff,
            Instant nowOverride
    ) {
        return reclaimStaleRunning(maxBatchSize, retryBackoff, DurableTurnRuntime.DEFAULT_MAX_CLEANUP_ATTEMPTS, nowOverride);
    }

    @Override
    public List<TurnRecord> reclaimStaleRunning(
            int maxBatchSize,
            Duration retryBackoff,
            int maxCleanupAttempts,
            Instant nowOverride
    ) {
        int limit = maxBatchSize <= 0 ? 50 : maxBatchSize;
        int effectiveMaxCleanup = Math.max(1, maxCleanupAttempts);
        Duration delay = retryBackoff != null ? retryBackoff : Duration.ZERO;
        List<StaleCandidate> candidates = findStaleRunningCandidates(limit, nowOverride);
        List<TurnRecord> reclaimed = new ArrayList<>();
        for (StaleCandidate candidate : candidates) {
            Optional<TurnRecord> rec = reclaimSingleStale(candidate, delay, effectiveMaxCleanup, nowOverride);
            rec.ifPresent(reclaimed::add);
        }
        return List.copyOf(reclaimed);
    }

    private List<StaleCandidate> findStaleRunningCandidates(int limit, Instant nowOverride) {
        try (Connection conn = dataSource.getConnection()) {
            Instant now = resolveNow(conn, nowOverride);
            StringBuilder sql = new StringBuilder(
                    "SELECT t.turn_id, t.session_id, t.lease_fencing_token, t.execution_generation FROM ")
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
                        list.add(new StaleCandidate(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4)));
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
            int maxCleanupAttempts,
            Instant nowOverride
    ) {
        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            var lease = leaseManager.lockOrCreateLeaseRow(conn, candidate.sessionId(), now, candidate.fencingToken());
            if (lease.expiresAt().isAfter(now) || lease.token() < candidate.fencingToken()) {
                return Optional.empty();
            }
            QueueRow queue = lockQueueRow(conn, candidate.sessionId());
            if (queue == null || !candidate.turnId().equals(queue.activeTurnId())) {
                return Optional.empty();
            }
            TurnRecord turn = lockAndReadTurnInTransaction(conn, candidate.turnId()).orElse(null);
            if (turn == null || !turn.sessionId().equals(candidate.sessionId()) || turn.status() != TurnStatus.RUNNING
                    || turn.executionGeneration() != candidate.generation()
                    || turn.leaseFencingToken() != candidate.fencingToken()) {
                return Optional.empty();
            }
            if (leaseManager.advanceFencingEpochInTransaction(
                    conn, candidate.sessionId(), null, lease.token(), true, now) < 0L) {
                return Optional.empty();
            }
            leaseManager.revokeRunningWriter(conn, turn.sessionId(), turn.leaseFencingToken(), now);

            ContinuationCheckpoint currentCp = turn.checkpoint();
            boolean alreadyInCleanup = currentCp.phase() == ContinuationPhase.CANCEL_CLEANUP_PENDING
                    || currentCp.phase() == ContinuationPhase.FAILURE_CLEANUP_PENDING;
            if (alreadyInCleanup) {
                int nextCleanupAttempts = currentCp.cleanupAttempts() + 1;
                ContinuationPhase cleanupPhase = turn.cancelRequested()
                        ? ContinuationPhase.CANCEL_CLEANUP_PENDING
                        : currentCp.phase();
                if (nextCleanupAttempts >= maxCleanupAttempts) {
                    String qReason = "Durable turn '" + turn.turnId() + "' failed cleanup ("
                            + cleanupPhase + ") after " + nextCleanupAttempts
                            + " attempt(s): LEASE_EXPIRED_DURING_CLEANUP";
                    ContinuationCheckpoint exhaustedCp = currentCp.toBuilder()
                            .phase(cleanupPhase)
                            .cleanupAttempts(nextCleanupAttempts)
                            .build();
                    String errMsg = currentCp.pendingErrorMessage() != null && !currentCp.pendingErrorMessage().isBlank()
                            ? currentCp.pendingErrorMessage()
                            : qReason;
                    DurableOwnership expiredOwnership = turn.ownership().orElseThrow();
                    return Optional.of(applyQuarantineInTransaction(
                            conn, turn, expiredOwnership, exhaustedCp, qReason,
                            "CLEANUP_FAILED_QUARANTINED", errMsg, now));
                }
                ContinuationCheckpoint nextCp = currentCp.toBuilder()
                        .phase(cleanupPhase)
                        .cleanupAttempts(nextCleanupAttempts)
                        .build();
                boolean switchingToCancelCleanup = currentCp.phase() != ContinuationPhase.CANCEL_CLEANUP_PENDING
                        && cleanupPhase == ContinuationPhase.CANCEL_CLEANUP_PENDING;
                Instant nextAttemptAt = switchingToCancelCleanup
                        ? now
                        : JdbcDurableSupport.truncateMicros(now.plus(retryBackoff));
                String sql = "UPDATE " + turnsTable + " SET "
                        + "status = ?, continuation_phase = ?, checkpoint_json = ?, "
                        + "next_attempt_at = ?, owner_instance_id = NULL, lease_fencing_token = 0, "
                        + "lease_heartbeat_at = NULL, updated_at = ? "
                        + "WHERE turn_id = ? AND status = ? AND lease_fencing_token = ?";
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, TurnStatus.QUEUED.name());
                    ps.setString(2, nextCp.phase().name());
                    ps.setString(3, DurableJsonCodec.encodeCheckpointExtra(nextCp));
                    JdbcSupport.setTimestampUtc(ps, 4, Timestamp.from(nextAttemptAt));
                    JdbcSupport.setTimestampUtc(ps, 5, Timestamp.from(now));
                    ps.setString(6, turn.turnId());
                    ps.setString(7, TurnStatus.RUNNING.name());
                    ps.setLong(8, candidate.fencingToken());
                    if (ps.executeUpdate() != 1) {
                        conn.rollback();
                        return Optional.empty();
                    }
                }
                return readTurnInTransaction(conn, turn.turnId());
            }

            if (turn.cancelRequested()) {
                return Optional.of(parkTurn(conn, turn, TurnStatus.QUEUED, currentCp, now));
            }

            int nextRecovery = turn.recoveryAttempts() + 1;
            ContinuationCheckpoint nextCp = currentCp;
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
            String expectedIncarnation,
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
            if (!turn.executionIncarnation().equals(expectedIncarnation)) {
                throw new DurableException("TURN_NOT_FOUND", "Turn not found: " + turnId);
            }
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

            // RFC-033 §5.2: Atomically close any OPEN interaction row when interactions are enabled
            if (interactionsEnabled) {
                cancelOpenInteractionsInTransaction(conn, turnId, turn.executionIncarnation(), actorPrincipalId, now);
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
            String expectedIncarnation,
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

            if (!turn.executionIncarnation().equals(expectedIncarnation)) {
                throw new DurableException("TURN_NOT_FOUND", "Turn not found: " + turnId);
            }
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
    public List<PurgedTurn> purgeTerminalTurns(Instant cutoff, int maxBatchSize) {
        Objects.requireNonNull(cutoff, "cutoff");
        int limit = maxBatchSize <= 0 ? 500 : maxBatchSize;
        Timestamp cutoffTs = Timestamp.from(JdbcDurableSupport.truncateMicros(cutoff));

        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            StringBuilder selectSql = new StringBuilder("SELECT t.turn_id, t.execution_incarnation FROM ")
                    .append(turnsTable).append(" t JOIN ").append(queuesTable)
                    .append(" q ON q.session_id = t.session_id")
                    .append(" WHERE q.quarantined = ").append(dialect.booleanFalseLiteral())
                    .append(" AND (q.active_turn_id IS NULL OR q.active_turn_id <> t.turn_id)")
                    .append(" AND t.status IN (?, ?, ?)")
                    .append(" AND t.completed_at IS NOT NULL AND t.completed_at < ?")
                    .append(" ORDER BY t.completed_at ASC");
            dialect.appendLimitOffset(selectSql, false);
            dialect.appendForUpdate(selectSql);

            List<PurgedTurn> purged = new ArrayList<>();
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
                        purged.add(new PurgedTurn(rs.getString(1), rs.getString(2)));
                    }
                }
            }
            if (turnIds.isEmpty()) {
                return List.of();
            }
            deleteByTurnIdsInTable(conn, auditTable, turnIds);
            deleteByTurnIdsInTable(conn, toolExecTable, turnIds);
            approvalStore.deleteByTurnIdsInTransaction(conn, turnIds);
            purgeTargetedCommands(conn, turnIds);
            purgeTerminalStreams(conn, turnIds);
            deleteByTurnIdsInTable(conn, turnsTable, turnIds);
            return purged;
        }, "Failed to purge terminal turns before " + cutoff);
    }

    // =========================================================================
    // RFC-033 Resumable Interactions (V6 turn_interactions)
    // =========================================================================

    private static final String INTERACTION_SELECT_COLUMNS =
            "interaction_id, turn_id, execution_incarnation, assistant_message_entry_id, tool_call_id, "
                    + "kind, version, plan_json, adapter_id, policy_fingerprint, active_profile_id, "
                    + "state, dispatch_state, next_dispatch_at, attempts, claim_token, claim_until, "
                    + "actor_id, request_id, payload_digest, result_json, reason_code, "
                    + "created_at, expires_at, resolved_at";

    String interactionsTable() {
        return interactionsTable;
    }

    @Override
    public Instant interactionNow(Instant override) {
        try (Connection conn = dataSource.getConnection()) {
            return resolveNow(conn, override);
        } catch (SQLException e) {
            throw new DurableInfrastructureException("Failed to read interaction clock", e);
        }
    }

    @Override
    public void deferInteractionDispatch(String id, Instant nowOverride) {
        ensureInteractionsEnabled();
        JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            try (PreparedStatement ps = conn.prepareStatement("UPDATE " + interactionsTable
                    + " SET next_dispatch_at = ? WHERE interaction_id = ? AND state = 'OPEN'"
                    + " AND next_dispatch_at <= ? AND (claim_until IS NULL OR claim_until <= ?)")) {
                JdbcSupport.setTimestampUtc(ps, 1, Timestamp.from(now.plusSeconds(5)));
                ps.setString(2, id);
                JdbcSupport.setTimestampUtc(ps, 3, Timestamp.from(now));
                JdbcSupport.setTimestampUtc(ps, 4, Timestamp.from(now));
                return ps.executeUpdate();
            }
        }, "Failed to defer interaction dispatch");
    }

    @Override
    public boolean supportsInteractions() {
        return interactionsEnabled;
    }

    @Override
    public TurnRecord parkInteraction(
            String turnId,
            DurableOwnership ownership,
            ContinuationCheckpoint checkpoint,
            InteractionParkSpec spec,
            Instant nowOverride
    ) {
        ensureInteractionsEnabled();
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(ownership, "ownership");
        Objects.requireNonNull(checkpoint, "checkpoint");
        Objects.requireNonNull(spec, "spec");
        if (!turnId.equals(spec.invocationId().turnId())) {
            throw new IllegalArgumentException("spec.invocationId.turnId must match turnId");
        }
        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            // Canonical lock order: leases -> queues -> turns -> tool_executions -> turn_interactions
            TurnRecord turn = lockAndVerifyRunningOwnership(conn, turnId, ownership);
            if (turn.cancelRequested()) {
                long advanced = leaseManager.advanceFencingEpochInTransaction(
                        conn, turn.sessionId(), ownership.ownerInstanceId(), ownership.leaseFencingToken(), false, now);
                if (advanced < 0L) {
                    throw new StaleTurnOwnershipException(turnId, ownership,
                            "Lease ownership lost while parking cancelled turn " + turnId);
                }
                ContinuationCheckpoint cleanupCp = checkpoint.toBuilder()
                        .phase(ContinuationPhase.CANCEL_CLEANUP_PENDING)
                        .build();
                return parkTurn(conn, turn, TurnStatus.QUEUED, cleanupCp, now);
            }

            // 1. Insert WAITING row into turn_tool_executions
            Timestamp nowTs = Timestamp.from(now);
            String insertJournalSql = "INSERT INTO " + toolExecTable
                    + " (turn_id, assistant_message_entry_id, tool_call_id, step_index, tool_name, approval_id, "
                    + "effective_arguments_json, effective_args_digest, durable_idempotency_key, "
                    + "recovery_policy_snapshot, status, execution_generation, lease_fencing_token, "
                    + "state_patch_entry_id, state_patch_applied, result_payload_json, created_at, updated_at) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, "
                    + dialect.booleanTrueLiteral() + ", NULL, ?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(insertJournalSql)) {
                ps.setString(1, spec.invocationId().turnId());
                ps.setString(2, spec.invocationId().assistantMessageEntryId());
                ps.setString(3, spec.invocationId().toolCallId());
                ps.setInt(4, spec.stepIndex());
                ps.setString(5, spec.toolName());
                ps.setString(6, spec.approvalId());
                ps.setString(7, spec.effectiveArgumentsJson());
                ps.setString(8, spec.effectiveArgsDigest());
                ps.setString(9, spec.invocationId().durableIdempotencyKey(turn.sessionId()));
                ps.setString(10, spec.recoveryPolicySnapshot().name());
                ps.setString(11, JournalEntryStatus.WAITING.name());
                ps.setLong(12, ownership.executionGeneration());
                ps.setLong(13, ownership.leaseFencingToken());
                JdbcSupport.setTimestampUtc(ps, 14, nowTs);
                JdbcSupport.setTimestampUtc(ps, 15, nowTs);
                ps.executeUpdate();
            }

            // 2. Insert OPEN row into turn_interactions
            InteractionDispatchState dispatchState = spec.kind() == InteractionKind.EXTERNAL
                    ? InteractionDispatchState.READY
                    : InteractionDispatchState.NONE;
            Instant nextDispatchAt = spec.kind() == InteractionKind.EXTERNAL ? now : null;
            String insertInterSql = "INSERT INTO " + interactionsTable
                    + " (interaction_id, turn_id, execution_incarnation, assistant_message_entry_id, tool_call_id, "
                    + "kind, version, plan_json, adapter_id, policy_fingerprint, active_profile_id, "
                    + "state, dispatch_state, next_dispatch_at, attempts, created_at, expires_at) "
                    + "VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(insertInterSql)) {
                ps.setString(1, spec.interactionId());
                ps.setString(2, turnId);
                ps.setString(3, turn.executionIncarnation());
                ps.setString(4, spec.invocationId().assistantMessageEntryId());
                ps.setString(5, spec.invocationId().toolCallId());
                ps.setString(6, spec.kind().name());
                ps.setString(7, spec.planJson());
                ps.setString(8, spec.adapterId());
                ps.setString(9, spec.policyFingerprint());
                ps.setString(10, spec.activeProfileId());
                ps.setString(11, InteractionState.OPEN.name());
                ps.setString(12, dispatchState.name());
                if (nextDispatchAt != null) {
                    JdbcSupport.setTimestampUtc(ps, 13, Timestamp.from(JdbcDurableSupport.truncateMicros(nextDispatchAt)));
                } else {
                    ps.setNull(13, java.sql.Types.TIMESTAMP);
                }
                JdbcSupport.setTimestampUtc(ps, 14, nowTs);
                JdbcSupport.setTimestampUtc(ps, 15, Timestamp.from(JdbcDurableSupport.truncateMicros(spec.expiresAt())));
                ps.executeUpdate();
            }

            // 3. Release physical lease advancing fencing token, suspend turn retaining active_turn_id
            long advanced = leaseManager.advanceFencingEpochInTransaction(
                    conn, turn.sessionId(), ownership.ownerInstanceId(), ownership.leaseFencingToken(), false, now);
            if (advanced < 0L) {
                throw new StaleTurnOwnershipException(turnId, ownership,
                        "Lease ownership lost while parking interaction for turn " + turnId);
            }
            ContinuationCheckpoint parkedCp = checkpoint.toBuilder()
                    .phase(ContinuationPhase.EXECUTE_TOOLS_PENDING)
                    .activeAssistantEntryId(spec.invocationId().assistantMessageEntryId())
                    .activeApprovalId(null)
                    .unknownToolCallId(null)
                    .build();
            return parkTurn(conn, turn, TurnStatus.SUSPENDED_WAITING_INTERACTION, parkedCp, now);
        }, "Failed to park interaction for turn " + turnId);
    }

    @Override
    public Optional<InteractionRecord> getInteraction(String interactionId) {
        ensureInteractionsEnabled();
        if (interactionId == null || interactionId.isBlank()) {
            return Optional.empty();
        }
        String sql = "SELECT " + INTERACTION_SELECT_COLUMNS + " FROM " + interactionsTable
                + " WHERE interaction_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, interactionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapInteractionRow(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new DurableInfrastructureException("JDBC error reading interaction " + interactionId, e);
        }
    }

    @Override
    public Optional<InteractionRecord> findOpenInteraction(String turnId, String expectedIncarnation) {
        ensureInteractionsEnabled();
        if (turnId == null || turnId.isBlank()) {
            return Optional.empty();
        }
        String sql = expectedIncarnation != null
                ? "SELECT " + INTERACTION_SELECT_COLUMNS + " FROM " + interactionsTable
                        + " WHERE turn_id = ? AND execution_incarnation = ? AND state = 'OPEN'"
                : "SELECT " + INTERACTION_SELECT_COLUMNS + " FROM " + interactionsTable
                        + " WHERE turn_id = ? AND state = 'OPEN'";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, turnId);
            if (expectedIncarnation != null) {
                ps.setString(2, expectedIncarnation);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapInteractionRow(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new DurableInfrastructureException("JDBC error finding open interaction for turn " + turnId, e);
        }
    }

    @Override
    public Optional<InteractionRecord> findInteractionByInvocation(ToolInvocationId invocationId) {
        ensureInteractionsEnabled();
        if (invocationId == null) {
            return Optional.empty();
        }
        String sql = "SELECT " + INTERACTION_SELECT_COLUMNS + " FROM " + interactionsTable
                + " WHERE turn_id = ? AND assistant_message_entry_id = ? AND tool_call_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, invocationId.turnId());
            ps.setString(2, invocationId.assistantMessageEntryId());
            ps.setString(3, invocationId.toolCallId());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapInteractionRow(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new DurableInfrastructureException("JDBC error reading interaction by invocation " + invocationId, e);
        }
    }

    @Override
    public InteractionSubmitResult submitInteractionResultAndResume(
            String turnId,
            String expectedIncarnation,
            String interactionId,
            InteractionKind expectedKind,
            String actorId,
            String requestId,
            String payloadDigest,
            String resultJson,
            Instant nowOverride
    ) {
        ensureInteractionsEnabled();
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(expectedIncarnation, "expectedIncarnation");
        Objects.requireNonNull(interactionId, "interactionId");
        Objects.requireNonNull(expectedKind, "expectedKind");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(payloadDigest, "payloadDigest");
        Objects.requireNonNull(resultJson, "resultJson");

        boolean[] expiredNow = {false};
        InteractionSubmitResult outcome = JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            Optional<TurnRecord> peek = readTurnInTransaction(conn, turnId);
            if (peek.isEmpty()) {
                throw new DurableException(InteractionErrorCodes.NOT_FOUND, "Interaction not found");
            }
            // Canonical lock order: queues -> turns -> turn_interactions
            QueueRow queue = lockQueueRow(conn, peek.get().sessionId());
            TurnRecord turn = lockAndReadTurnInTransaction(conn, turnId)
                    .orElseThrow(() -> new DurableException(InteractionErrorCodes.NOT_FOUND, "Interaction not found"));
            if (!expectedIncarnation.equals(turn.executionIncarnation())) {
                throw new DurableException(InteractionErrorCodes.NOT_FOUND, "Interaction not found");
            }
            InteractionRecord row = lockAndReadInteraction(conn, interactionId)
                    .orElseThrow(() -> new DurableException(InteractionErrorCodes.NOT_FOUND, "Interaction not found"));
            if (!turnId.equals(row.turnId())
                    || !expectedIncarnation.equals(row.executionIncarnation())
                    || row.kind() != expectedKind) {
                throw new DurableException(InteractionErrorCodes.NOT_FOUND, "Interaction not found");
            }

            if (row.state() == InteractionState.ANSWERED && row.requestId() != null) {
                if (Objects.equals(actorId, row.actorId())
                        && Objects.equals(requestId, row.requestId())
                        && Objects.equals(payloadDigest, row.payloadDigest())) {
                    return new InteractionSubmitResult(row.toReceipt(), true, turn);
                }
                throw new DurableException(InteractionErrorCodes.CONFLICT,
                        "Interaction already answered with a different request");
            }
            if (row.state() == InteractionState.EXPIRED) {
                throw new DurableException(InteractionErrorCodes.EXPIRED, "Interaction has expired");
            }
            if (row.state() != InteractionState.OPEN) {
                throw new DurableException(InteractionErrorCodes.CONFLICT,
                        "Interaction is no longer open (state=" + row.state() + ")");
            }
            if (row.isExpired(now)) {
                expireInteractionInTransaction(conn, row, turn, now);
                expiredNow[0] = true;
                return null;
            }
            if (turn.status() != TurnStatus.SUSPENDED_WAITING_INTERACTION
                    || turn.cancelRequested()
                    || queue == null
                    || !turnId.equals(queue.activeTurnId())) {
                throw new DurableException(InteractionErrorCodes.CONFLICT,
                        "Turn is no longer awaiting this interaction");
            }
            if (row.kind() == InteractionKind.EXTERNAL && !row.dispatchState().allowsCallback()) {
                throw new DurableException(InteractionErrorCodes.CONFLICT,
                        "External interaction has not been dispatched yet");
            }

            Timestamp nowTs = Timestamp.from(now);
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE " + interactionsTable
                            + " SET state = ?, next_dispatch_at = NULL, claim_token = NULL, claim_until = NULL, "
                            + "actor_id = ?, request_id = ?, payload_digest = ?, result_json = ?, "
                            + "reason_code = 'ANSWERED', resolved_at = ? WHERE interaction_id = ?")) {
                ps.setString(1, InteractionState.ANSWERED.name());
                ps.setString(2, actorId);
                ps.setString(3, requestId);
                ps.setString(4, payloadDigest);
                ps.setString(5, resultJson);
                JdbcSupport.setTimestampUtc(ps, 6, nowTs);
                ps.setString(7, interactionId);
                ps.executeUpdate();
            }
            wakeTurnForInteractionInTransaction(conn, turnId, now);
            TurnRecord resumed = readTurnInTransaction(conn, turnId).orElseThrow();
            InteractionRecord answered = readInteractionInTransaction(conn, interactionId).orElseThrow();
            return new InteractionSubmitResult(answered.toReceipt(), false, resumed);
        }, "Failed to submit interaction result for " + interactionId);
        if (expiredNow[0]) {
            throw new DurableException(InteractionErrorCodes.EXPIRED, "Interaction has expired");
        }
        return outcome;
    }

    @Override
    public List<InteractionRecord> expireDueInteractions(int maxBatchSize, Instant nowOverride) {
        ensureInteractionsEnabled();
        int limit = maxBatchSize <= 0 ? 32 : maxBatchSize;
        List<String> candidateIds = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
            Instant now = resolveNow(conn, nowOverride);
            StringBuilder sql = new StringBuilder("SELECT interaction_id FROM ").append(interactionsTable)
                    .append(" WHERE state = 'OPEN' AND expires_at <= ?")
                    .append(" ORDER BY expires_at ASC, interaction_id ASC");
            dialect.appendLimitOffset(sql, false);
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                JdbcSupport.setTimestampUtc(ps, 1, Timestamp.from(now));
                ps.setInt(2, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        candidateIds.add(rs.getString(1));
                    }
                }
            }
        } catch (SQLException e) {
            throw new DurableInfrastructureException("JDBC error scanning overdue interactions", e);
        }
        if (candidateIds.isEmpty()) {
            return List.of();
        }
        List<InteractionRecord> expired = new ArrayList<>(candidateIds.size());
        for (String id : candidateIds) {
            InteractionRecord rec = JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
                Instant now = resolveNow(conn, nowOverride);
                Optional<InteractionRecord> peek = readInteractionInTransaction(conn, id);
                if (peek.isEmpty() || peek.get().state() != InteractionState.OPEN) {
                    return null;
                }
                Optional<TurnRecord> tPeek = readTurnInTransaction(conn, peek.get().turnId());
                if (tPeek.isEmpty()) {
                    return null;
                }
                lockQueueRow(conn, tPeek.get().sessionId());
                TurnRecord turn = lockAndReadTurnInTransaction(conn, tPeek.get().turnId()).orElse(null);
                InteractionRecord row = lockAndReadInteraction(conn, id).orElse(null);
                if (turn == null || row == null
                        || !row.executionIncarnation().equals(turn.executionIncarnation())
                        || row.state() != InteractionState.OPEN
                        || !row.isExpired(now)) {
                    return null;
                }
                return expireInteractionInTransaction(conn, row, turn, now);
            }, "Failed to expire interaction " + id);
            if (rec != null) {
                expired.add(rec);
            }
        }
        return List.copyOf(expired);
    }

    @Override
    public List<String> listDueDispatchCandidateIds(int maxBatchSize, int maxAttempts, Instant nowOverride) {
        ensureInteractionsEnabled();
        int limit = maxBatchSize <= 0 ? 32 : maxBatchSize;
        try (Connection conn = dataSource.getConnection()) {
            Instant now = resolveNow(conn, nowOverride);
            Timestamp nowTs = Timestamp.from(now);
            StringBuilder sql = new StringBuilder("SELECT interaction_id FROM ").append(interactionsTable)
                    .append(" WHERE kind = 'EXTERNAL' AND state = 'OPEN'")
                    .append(" AND expires_at > ?")
                    .append(" AND dispatch_state IN ('READY', 'SENDING')")
                    .append(" AND attempts < ?")
                    .append(" AND next_dispatch_at IS NOT NULL AND next_dispatch_at <= ?")
                    .append(" AND (claim_until IS NULL OR claim_until <= ?)")
                    .append(" ORDER BY next_dispatch_at ASC, interaction_id ASC");
            dialect.appendLimitOffset(sql, false);
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                JdbcSupport.setTimestampUtc(ps, 1, nowTs);
                ps.setInt(2, maxAttempts);
                JdbcSupport.setTimestampUtc(ps, 3, nowTs);
                JdbcSupport.setTimestampUtc(ps, 4, nowTs);
                ps.setInt(5, limit);
                List<String> ids = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        ids.add(rs.getString(1));
                    }
                }
                return List.copyOf(ids);
            }
        } catch (SQLException e) {
            throw new DurableInfrastructureException("JDBC error listing due dispatch candidates", e);
        }
    }

    @Override
    public Optional<InteractionDispatchClaim> claimInteractionDispatch(
            String interactionId,
            int maxAttempts,
            Duration claimTtl,
            Instant nowOverride
    ) {
        ensureInteractionsEnabled();
        Objects.requireNonNull(interactionId, "interactionId");
        Objects.requireNonNull(claimTtl, "claimTtl");
        InteractionDispatchClaim claim = JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            Optional<InteractionRecord> peek = readInteractionInTransaction(conn, interactionId);
            if (peek.isEmpty()) {
                return null;
            }
            Optional<TurnRecord> tPeek = readTurnInTransaction(conn, peek.get().turnId());
            if (tPeek.isEmpty()) {
                return null;
            }
            lockQueueRow(conn, tPeek.get().sessionId());
            TurnRecord turn = lockAndReadTurnInTransaction(conn, tPeek.get().turnId()).orElse(null);
            InteractionRecord row = lockAndReadInteraction(conn, interactionId).orElse(null);
            if (turn == null || row == null
                    || !row.executionIncarnation().equals(turn.executionIncarnation())
                    || turn.cancelRequested()
                    || turn.status() != TurnStatus.SUSPENDED_WAITING_INTERACTION
                    || row.kind() != InteractionKind.EXTERNAL
                    || row.state() != InteractionState.OPEN
                    || row.isExpired(now)
                    || (row.dispatchState() != InteractionDispatchState.READY
                            && row.dispatchState() != InteractionDispatchState.SENDING)
                    || row.attempts() >= maxAttempts
                    || row.nextDispatchAt() == null
                    || row.nextDispatchAt().isAfter(now)
                    || (row.claimUntil() != null && row.claimUntil().isAfter(now))) {
                return null;
            }
            int nextAttempts = row.attempts() + 1;
            boolean finalAttempt = nextAttempts >= maxAttempts;
            String claimToken = UUID.randomUUID().toString();
            Instant claimUntil = JdbcDurableSupport.truncateMicros(now.plus(claimTtl));
            Instant nextDispatchAt = finalAttempt ? null : claimUntil;

            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE " + interactionsTable
                            + " SET dispatch_state = 'SENDING', attempts = ?, claim_token = ?, "
                            + "claim_until = ?, next_dispatch_at = ? WHERE interaction_id = ?")) {
                ps.setInt(1, nextAttempts);
                ps.setString(2, claimToken);
                JdbcSupport.setTimestampUtc(ps, 3, Timestamp.from(claimUntil));
                if (nextDispatchAt != null) {
                    JdbcSupport.setTimestampUtc(ps, 4, Timestamp.from(nextDispatchAt));
                } else {
                    ps.setNull(4, java.sql.Types.TIMESTAMP);
                }
                ps.setString(5, interactionId);
                ps.executeUpdate();
            }
            InteractionRecord updated = readInteractionInTransaction(conn, interactionId).orElseThrow();
            String idemKey = updated.invocationId().durableIdempotencyKey(turn.sessionId());
            return new InteractionDispatchClaim(
                    updated, turn.sessionId(), turn.tenantId(), turn.principalId(),
                    idemKey, claimToken, claimUntil, nextAttempts, finalAttempt);
        }, "Failed to claim interaction dispatch for " + interactionId);
        return Optional.ofNullable(claim);
    }

    @Override
    public boolean recordDispatchAccepted(String interactionId, String claimToken, Instant nowOverride) {
        ensureInteractionsEnabled();
        return Boolean.TRUE.equals(JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE " + interactionsTable
                            + " SET dispatch_state = 'ACCEPTED', next_dispatch_at = NULL, "
                            + "claim_token = NULL, claim_until = NULL "
                            + "WHERE interaction_id = ? AND state = 'OPEN' AND dispatch_state = 'SENDING' "
                            + "AND claim_token = ? AND claim_until > ? AND expires_at > ?")) {
                ps.setString(1, interactionId);
                ps.setString(2, claimToken);
                JdbcSupport.setTimestampUtc(ps, 3, Timestamp.from(now));
                JdbcSupport.setTimestampUtc(ps, 4, Timestamp.from(now));
                return ps.executeUpdate() == 1;
            }
        }, "Failed to record dispatch accepted for " + interactionId));
    }

    @Override
    public boolean recordDispatchRejected(
            String interactionId,
            String claimToken,
            String reasonCode,
            String errorResultJson,
            Instant nowOverride
    ) {
        ensureInteractionsEnabled();
        return Boolean.TRUE.equals(JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            Optional<InteractionRecord> peek = readInteractionInTransaction(conn, interactionId);
            if (peek.isEmpty()) {
                return false;
            }
            Optional<TurnRecord> tPeek = readTurnInTransaction(conn, peek.get().turnId());
            if (tPeek.isEmpty()) {
                return false;
            }
            lockQueueRow(conn, tPeek.get().sessionId());
            TurnRecord turn = lockAndReadTurnInTransaction(conn, tPeek.get().turnId()).orElse(null);
            InteractionRecord row = lockAndReadInteraction(conn, interactionId).orElse(null);
            if (turn == null || row == null
                    || row.state() != InteractionState.OPEN
                    || row.dispatchState() != InteractionDispatchState.SENDING
                    || !claimToken.equals(row.claimToken())
                    || row.isExpired(now) || row.claimUntil() == null
                    || !row.claimUntil().isAfter(now)) {
                return false;
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE " + interactionsTable
                            + " SET state = 'FAILED', next_dispatch_at = NULL, claim_token = NULL, "
                            + "claim_until = NULL, result_json = ?, reason_code = ?, resolved_at = ? "
                            + "WHERE interaction_id = ?")) {
                ps.setString(1, errorResultJson);
                ps.setString(2, reasonCode);
                JdbcSupport.setTimestampUtc(ps, 3, Timestamp.from(now));
                ps.setString(4, interactionId);
                ps.executeUpdate();
            }
            if (turn.status() == TurnStatus.SUSPENDED_WAITING_INTERACTION && !turn.cancelRequested()) {
                wakeTurnForInteractionInTransaction(conn, turn.turnId(), now);
            }
            return true;
        }, "Failed to record dispatch rejected for " + interactionId));
    }

    @Override
    public boolean recordDispatchUncertain(
            String interactionId,
            String claimToken,
            String reasonCode,
            Duration retryDelay,
            Instant nowOverride
    ) {
        ensureInteractionsEnabled();
        return Boolean.TRUE.equals(JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            InteractionRecord row = lockAndReadInteraction(conn, interactionId).orElse(null);
            if (row == null
                    || row.state() != InteractionState.OPEN
                    || row.dispatchState() != InteractionDispatchState.SENDING
                    || !claimToken.equals(row.claimToken())
                    || row.isExpired(now) || row.claimUntil() == null
                    || !row.claimUntil().isAfter(now)) {
                return false;
            }
            Instant nextDispatchAt = (row.nextDispatchAt() != null && retryDelay != null)
                    ? JdbcDurableSupport.truncateMicros(now.plus(retryDelay))
                    : null;
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE " + interactionsTable
                            + " SET next_dispatch_at = ?, claim_token = NULL, claim_until = NULL, reason_code = ? "
                            + "WHERE interaction_id = ?")) {
                if (nextDispatchAt != null) {
                    JdbcSupport.setTimestampUtc(ps, 1, Timestamp.from(nextDispatchAt));
                } else {
                    ps.setNull(1, java.sql.Types.TIMESTAMP);
                }
                ps.setString(2, reasonCode);
                ps.setString(3, interactionId);
                ps.executeUpdate();
            }
            return true;
        }, "Failed to record dispatch uncertain for " + interactionId));
    }

    @Override
    public boolean revokeInteractionDispatch(
            String interactionId,
            String reasonCode,
            String errorResultJson,
            Instant nowOverride
    ) {
        ensureInteractionsEnabled();
        return Boolean.TRUE.equals(JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            Optional<InteractionRecord> peek = readInteractionInTransaction(conn, interactionId);
            if (peek.isEmpty()) {
                return false;
            }
            Optional<TurnRecord> tPeek = readTurnInTransaction(conn, peek.get().turnId());
            if (tPeek.isEmpty()) {
                return false;
            }
            lockQueueRow(conn, tPeek.get().sessionId());
            TurnRecord turn = lockAndReadTurnInTransaction(conn, tPeek.get().turnId()).orElse(null);
            InteractionRecord row = lockAndReadInteraction(conn, interactionId).orElse(null);
            if (turn == null || row == null || row.state() != InteractionState.OPEN) {
                return false;
            }
            if (!row.hasAttemptedDispatch()) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE " + interactionsTable
                                + " SET state = 'FAILED', next_dispatch_at = NULL, claim_token = NULL, "
                                + "claim_until = NULL, result_json = ?, reason_code = ?, resolved_at = ? "
                                + "WHERE interaction_id = ?")) {
                    ps.setString(1, errorResultJson);
                    ps.setString(2, reasonCode);
                    JdbcSupport.setTimestampUtc(ps, 3, Timestamp.from(now));
                    ps.setString(4, interactionId);
                    ps.executeUpdate();
                }
                if (turn.status() == TurnStatus.SUSPENDED_WAITING_INTERACTION && !turn.cancelRequested()) {
                    wakeTurnForInteractionInTransaction(conn, turn.turnId(), now);
                }
                return true;
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE " + interactionsTable
                            + " SET next_dispatch_at = NULL, reason_code = ? WHERE interaction_id = ?")) {
                ps.setString(1, reasonCode);
                ps.setString(2, interactionId);
                ps.executeUpdate();
            }
            return true;
        }, "Failed to revoke interaction dispatch for " + interactionId));
    }

    Optional<InteractionRecord> lockAndReadInteraction(Connection conn, String interactionId) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT ").append(INTERACTION_SELECT_COLUMNS)
                .append(" FROM ").append(SqlDialect.formatTableWithLockHint(interactionsTable, dialect))
                .append(" WHERE interaction_id = ?");
        dialect.appendForUpdate(sql);
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setString(1, interactionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapInteractionRow(rs)) : Optional.empty();
            }
        }
    }

    Optional<InteractionRecord> lockAndReadInteractionByInvocation(Connection conn, ToolInvocationId inv)
            throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT ").append(INTERACTION_SELECT_COLUMNS)
                .append(" FROM ").append(SqlDialect.formatTableWithLockHint(interactionsTable, dialect))
                .append(" WHERE turn_id = ? AND assistant_message_entry_id = ? AND tool_call_id = ?");
        dialect.appendForUpdate(sql);
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setString(1, inv.turnId());
            ps.setString(2, inv.assistantMessageEntryId());
            ps.setString(3, inv.toolCallId());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapInteractionRow(rs)) : Optional.empty();
            }
        }
    }

    private Optional<InteractionRecord> readInteractionInTransaction(Connection conn, String interactionId)
            throws SQLException {
        String sql = "SELECT " + INTERACTION_SELECT_COLUMNS + " FROM " + interactionsTable
                + " WHERE interaction_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, interactionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapInteractionRow(rs)) : Optional.empty();
            }
        }
    }

    private InteractionRecord expireInteractionInTransaction(
            Connection conn,
            InteractionRecord row,
            TurnRecord turn,
            Instant now
    ) throws SQLException {
        boolean uncertain = row.kind() == InteractionKind.EXTERNAL && row.hasAttemptedDispatch();
        InteractionState nextState = uncertain ? InteractionState.UNCERTAIN : InteractionState.EXPIRED;
        String reasonCode = uncertain ? "DISPATCH_EXPIRED_UNCERTAIN" : InteractionErrorCodes.TIMEOUT;
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE " + interactionsTable
                        + " SET state = ?, next_dispatch_at = NULL, claim_token = NULL, claim_until = NULL, "
                        + "reason_code = ?, resolved_at = ? WHERE interaction_id = ?")) {
            ps.setString(1, nextState.name());
            ps.setString(2, reasonCode);
            JdbcSupport.setTimestampUtc(ps, 3, Timestamp.from(now));
            ps.setString(4, row.interactionId());
            ps.executeUpdate();
        }
        if (turn.status() == TurnStatus.SUSPENDED_WAITING_INTERACTION && !turn.cancelRequested()) {
            wakeTurnForInteractionInTransaction(conn, turn.turnId(), now);
        }
        return readInteractionInTransaction(conn, row.interactionId()).orElseThrow();
    }

    private void wakeTurnForInteractionInTransaction(Connection conn, String turnId, Instant now)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE " + turnsTable + " SET status = ?, continuation_phase = ?, next_attempt_at = ?, "
                        + "owner_instance_id = NULL, lease_fencing_token = 0, lease_heartbeat_at = NULL, "
                        + "updated_at = ? WHERE turn_id = ?")) {
            ps.setString(1, TurnStatus.QUEUED.name());
            ps.setString(2, ContinuationPhase.EXECUTE_TOOLS_PENDING.name());
            JdbcSupport.setTimestampUtc(ps, 3, Timestamp.from(now));
            JdbcSupport.setTimestampUtc(ps, 4, Timestamp.from(now));
            ps.setString(5, turnId);
            ps.executeUpdate();
        }
    }

    private void cancelOpenInteractionsInTransaction(
            Connection conn,
            String turnId,
            String incarnation,
            String actorId,
            Instant now
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE " + interactionsTable
                        + " SET state = 'CANCELLED', next_dispatch_at = NULL, claim_token = NULL, "
                        + "claim_until = NULL, actor_id = ?, reason_code = 'CANCELLED', resolved_at = ? "
                        + "WHERE turn_id = ? AND execution_incarnation = ? AND state = 'OPEN'")) {
            ps.setString(1, actorId);
            JdbcSupport.setTimestampUtc(ps, 2, Timestamp.from(now));
            ps.setString(3, turnId);
            ps.setString(4, incarnation);
            ps.executeUpdate();
        }
    }

    private void ensureInteractionsEnabled() {
        if (!interactionsEnabled) {
            throw new UnsupportedOperationException(
                    "JdbcTurnStore interactions are disabled; enable .interactionsEnabled(true) after applying V6");
        }
    }

    private static InteractionRecord mapInteractionRow(ResultSet rs) throws SQLException {
        return new InteractionRecord(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                InteractionKind.valueOf(rs.getString(6)),
                rs.getInt(7),
                rs.getString(8),
                rs.getString(9),
                rs.getString(10),
                rs.getString(11),
                InteractionState.valueOf(rs.getString(12)),
                InteractionDispatchState.valueOf(rs.getString(13)),
                JdbcSupport.getInstantUtc(rs, 14),
                rs.getInt(15),
                rs.getString(16),
                JdbcSupport.getInstantUtc(rs, 17),
                rs.getString(18),
                rs.getString(19),
                rs.getString(20),
                rs.getString(21),
                rs.getString(22),
                JdbcSupport.getInstantUtc(rs, 23),
                JdbcSupport.getInstantUtc(rs, 24),
                JdbcSupport.getInstantUtc(rs, 25)
        );
    }

    // --- Package-private helpers shared with JdbcToolExecutionJournal ---

    Instant resolveNow(Connection conn, Instant nowOverride) throws SQLException {
        return JdbcDurableSupport.resolveNow(conn, dialect, clock, nowOverride);
    }

    QueueRow lockQueueRow(Connection conn, String sessionId) throws SQLException {
        StringBuilder sql = new StringBuilder(
                "SELECT active_turn_id, next_seq_no, durable_mode, quarantined, quarantine_reason, "
                        + "owner_principal_id, owner_tenant_id FROM ")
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
                        rs.getString(5),
                        Principal.of(rs.getString(6), rs.getString(7))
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
        if (currentLeaseToken != ownership.leaseFencingToken()) {
            throw new StaleTurnOwnershipException(turnId, ownership,
                    "Lease fencing token advanced for session '" + sessionId
                            + "' (expected=" + ownership.leaseFencingToken() + ", current=" + currentLeaseToken + ")");
        }
        QueueRow queue = lockQueueRow(conn, sessionId);
        TurnRecord turn = lockAndReadTurnInTransaction(conn, turnId)
                .orElseThrow(() -> new StaleTurnOwnershipException(turnId, ownership, "Turn not found: " + turnId));
        if (queue == null || !turnId.equals(queue.activeTurnId()) || !sessionId.equals(turn.sessionId())
                || turn.status() != TurnStatus.RUNNING
                || !turn.executionIncarnation().equals(ownership.executionIncarnation())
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

    private void lockTenantQuota(Connection conn, String tenantId, Instant now) throws SQLException {
        String table = tablePrefix + "tenant_quotas";
        if (dialect == JdbcDialect.MYSQL) {
            // InnoDB 在空键上先 SELECT FOR UPDATE 会对并发首次插入持有间隙锁。
            try (PreparedStatement ps = conn.prepareStatement("INSERT INTO " + table
                    + " (tenant_id, updated_at) VALUES (?, ?) ON DUPLICATE KEY UPDATE updated_at = ?")) {
                ps.setString(1, tenantId);
                JdbcSupport.setTimestampUtc(ps, 2, now);
                JdbcSupport.setTimestampUtc(ps, 3, now);
                ps.executeUpdate();
            }
            return;
        }
        StringBuilder lock = new StringBuilder("SELECT tenant_id FROM ")
                .append(SqlDialect.formatTableWithLockHint(table, dialect)).append(" WHERE tenant_id = ?");
        dialect.appendForUpdate(lock);
        try (PreparedStatement ps = conn.prepareStatement(lock.toString())) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return;
                }
            }
            Savepoint sp = conn.setSavepoint();
            try (PreparedStatement insert = conn.prepareStatement(
                    "INSERT INTO " + table + " (tenant_id, updated_at) VALUES (?, ?)")) {
                insert.setString(1, tenantId);
                JdbcSupport.setTimestampUtc(insert, 2, now);
                insert.executeUpdate();
            } catch (SQLException e) {
                if (!dialect.isDuplicateKeyException(e)) {
                    throw e;
                }
                conn.rollback(sp);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw e;
                    }
                }
            } finally {
                JdbcDurableSupport.releaseSavepointQuietly(conn, sp);
            }
        }
    }

    private QueueRow lockOrAdoptSessionQueue(Connection conn, String sessionId, Principal principal,
                                              SessionAccessPolicy policy, Instant now) throws SQLException {
        leaseManager.lockOrCreateLeaseRow(conn, sessionId, now);
        QueueRow existing = lockQueueRow(conn, sessionId);
        if (existing != null) {
            if (!policy.permits(existing.owner(), principal)) {
                throw new SessionAccessDeniedException(sessionId, policy);
            }
            return existing;
        }
        leaseManager.lockForDurableAdoptionInTransaction(conn, sessionId, now);
        Optional<ActiveSessionWindow> window = sessionStore.loadActiveWindowInTransaction(conn, sessionId);
        Principal owner = window.map(w -> Principal.of(w.header().principalId(), w.header().tenantId()))
                .orElse(principal);
        if (!policy.permits(owner, principal)) {
            throw new SessionAccessDeniedException(sessionId, policy);
        }
        window.ifPresent(DurableSessionAdoptionGuard::verifySafeForDurableAdoption);
        String insertSql = "INSERT INTO " + queuesTable
                + " (session_id, owner_principal_id, owner_tenant_id, updated_at) VALUES (?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
            ps.setString(1, sessionId);
            ps.setString(2, owner.id());
            ps.setString(3, owner.tenantId());
            JdbcSupport.setTimestampUtc(ps, 4, now);
            ps.executeUpdate();
        }
        return new QueueRow(sessionId, null, 1, true, false, null, owner);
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
        String sql = "INSERT INTO " + turnsTable + " (" + TURN_SELECT_COLUMNS
                + ") VALUES (" + "?, ".repeat(50) + "?)";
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
            ps.setString(i, r.executionIncarnation());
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
        ps.setString(startIdx + 5, ownership.executionIncarnation());
    }

    private void purgeTargetedCommands(Connection conn, List<String> ids) throws SQLException {
        String commands = tablePrefix + "control_commands";
        String sql = "DELETE FROM " + commands + " WHERE target_turn_id IN ("
                + String.join(",", Collections.nCopies(ids.size(), "?")) + ") AND EXISTS (SELECT 1 FROM "
                + turnsTable + " t WHERE t.turn_id = " + commands + ".target_turn_id"
                + " AND t.session_id = " + commands + ".session_id AND t.execution_incarnation = "
                + commands + ".target_incarnation)";
        Savepoint savepoint = conn.setSavepoint();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < ids.size(); i++) ps.setString(i + 1, ids.get(i));
            ps.executeUpdate();
        } catch (SQLException ex) {
            if (!"42P01".equals(ex.getSQLState()) && !"42S02".equals(ex.getSQLState())) throw ex;
            conn.rollback(savepoint);
        } finally {
            JdbcDurableSupport.releaseSavepointQuietly(conn, savepoint);
        }
    }

    private void purgeTerminalStreams(Connection conn, List<String> ids) throws SQLException {
        String streams = tablePrefix + "run_streams";
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        StringBuilder select = new StringBuilder("SELECT run_id FROM ")
                .append(SqlDialect.formatTableWithLockHint(streams, dialect))
                .append(" WHERE run_id IN (").append(placeholders).append(") AND EXISTS (SELECT 1 FROM ")
                .append(turnsTable).append(" t WHERE t.turn_id = ").append(streams).append(".run_id")
                .append(" AND t.session_id = ").append(streams).append(".thread_id AND (")
                .append(streams).append(".incarnation = t.execution_incarnation OR (")
                .append(streams).append(".incarnation IS NULL AND ")
                .append(streams).append(".writer_generation > 0)))");
        dialect.appendForUpdate(select);
        Savepoint savepoint = conn.setSavepoint();
        try (PreparedStatement candidates = conn.prepareStatement(select.toString());
             PreparedStatement events = conn.prepareStatement("DELETE FROM " + tablePrefix + "run_events WHERE run_id = ?");
             PreparedStatement rows = conn.prepareStatement("DELETE FROM " + streams + " WHERE run_id = ?")) {
            for (int i = 0; i < ids.size(); i++) candidates.setString(i + 1, ids.get(i));
            // 只删除已加锁的流，不能在删除事件后重新匹配并删掉刚注册的新流。
            try (ResultSet rs = candidates.executeQuery()) {
                while (rs.next()) {
                    events.setString(1, rs.getString(1));
                    events.addBatch();
                    rows.setString(1, rs.getString(1));
                    rows.addBatch();
                }
            }
            events.executeBatch();
            rows.executeBatch();
        } catch (SQLException ex) {
            if (!"42P01".equals(ex.getSQLState()) && !"42S02".equals(ex.getSQLState())) {
                throw ex;
            }
            // 独立部署的回合存储可以没有 AG-UI 表。
            conn.rollback(savepoint);
        } finally {
            JdbcDurableSupport.releaseSavepointQuietly(conn, savepoint);
        }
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
        int cleanupAttempts = cpExtra.get("cleanupAttempts") instanceof Number n ? Math.max(0, n.intValue()) : 0;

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
                activeHandoffTarget,
                cleanupAttempts,
                cpExtra.get("blockedCommandIds") instanceof List<?> ids
                        ? ids.stream().map(String.class::cast).toList() : List.of()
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
                completedAt,
                rs.getString(51)
        );
    }

    record QueueRow(
            String sessionId,
            String activeTurnId,
            long nextSeqNo,
            boolean durableMode,
            boolean quarantined,
            String quarantineReason,
            Principal owner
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
            long fencingToken,
            long generation
    ) {}

    public static final class Builder {
        private final DataSource dataSource;
        private SqlDialect dialect;
        private String tablePrefix = JdbcDialect.DEFAULT_TABLE_PREFIX;
        private boolean schemaAutoInit = false;
        private JdbcSessionLeaseManager leaseManager;
        private JdbcApprovalStore approvalStore;
        private JdbcSessionStore sessionStore;
        private TurnWakeupChannel wakeupChannel;
        private Clock clock;
        private boolean interactionsEnabled = false;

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

        public Builder sessionStore(JdbcSessionStore sessionStore) {
            this.sessionStore = sessionStore;
            return this;
        }

        public Builder wakeupChannel(TurnWakeupChannel wakeupChannel) {
            this.wakeupChannel = wakeupChannel;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        /**
         * Enables RFC-033 V6 interaction table access on this store. Must stay {@code false} when
         * running against a V5 database during rolling upgrades or rollback.
         */
        public Builder interactionsEnabled(boolean interactionsEnabled) {
            this.interactionsEnabled = interactionsEnabled;
            return this;
        }

        public JdbcTurnStore build() {
            return new JdbcTurnStore(this);
        }
    }
}
