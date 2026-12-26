package dev.openhusky.cluster.jdbc;

import dev.openhusky.core.durable.ContinuationPhase;
import dev.openhusky.core.durable.DurableException;
import dev.openhusky.core.durable.DurableInfrastructureException;
import dev.openhusky.core.durable.DurableJsonCodec;
import dev.openhusky.core.durable.DurableOwnership;
import dev.openhusky.core.durable.DurableSessionConflictException;
import dev.openhusky.core.durable.HandoffCommitSpec;
import dev.openhusky.core.durable.InteractionRecord;
import dev.openhusky.core.durable.InteractionState;
import dev.openhusky.core.durable.JournalCommitResult;
import dev.openhusky.core.durable.JournalEntry;
import dev.openhusky.core.durable.JournalEntryStatus;
import dev.openhusky.core.durable.JournalResultPayload;
import dev.openhusky.core.durable.ReconciliationAuditEntry;
import dev.openhusky.core.durable.ReconciliationOutcome;
import dev.openhusky.core.durable.ReconciliationResolution;
import dev.openhusky.core.durable.ReconciliationResolutionType;
import dev.openhusky.core.durable.StaleTurnOwnershipException;
import dev.openhusky.core.durable.ToolExecutionJournal;
import dev.openhusky.core.durable.ToolInvocationId;
import dev.openhusky.core.durable.ToolRecoveryPolicy;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.UnknownEffectInfo;
import dev.openhusky.core.interaction.InteractionErrorCodes;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.StaleSessionWriteException;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.JdbcSessionStore;
import dev.openhusky.session.jdbc.JdbcSupport;
import dev.openhusky.session.jdbc.SqlDialect;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Pure-JDBC write-ahead {@link ToolExecutionJournal} backed by {@code openhusky_turn_tool_executions}
 * and {@code openhusky_turn_reconciliation_audit} (RFC-028 §6.1, §6.2, §7.1).
 *
 * <p>Uses {@link JdbcSessionStore#appendToLeafFencedInTransaction} to commit finalized tool results,
 * {@link SessionEntry.StatePatchEntry} (with {@code turnId}/{@code invocationId} provenance),
 * {@link SessionEntry.ProfileChangeEntry}, and handoff {@code SKIPPED} rows inside ONE fenced
 * JDBC transaction.</p>
 */
public final class JdbcToolExecutionJournal implements ToolExecutionJournal {

    private static final String SELECT_COLUMNS =
            "turn_id, assistant_message_entry_id, tool_call_id, step_index, tool_name, approval_id, "
                    + "effective_arguments_json, effective_args_digest, durable_idempotency_key, "
                    + "recovery_policy_snapshot, status, execution_generation, lease_fencing_token, "
                    + "state_patch_entry_id, state_patch_applied, result_payload_json, created_at, updated_at";

    private final DataSource dataSource;
    private final SqlDialect dialect;
    private final String tablePrefix;
    private final String turnsTable;
    private final String toolExecTable;
    private final String auditTable;
    private final JdbcTurnStore turnStore;
    private final JdbcSessionStore sessionStore;
    private final Clock clock;

    private JdbcToolExecutionJournal(Builder builder) {
        this.dataSource = Objects.requireNonNull(builder.dataSource, "dataSource");
        this.dialect = builder.dialect != null ? builder.dialect : SqlDialect.detect(this.dataSource);
        this.tablePrefix = SqlDialect.normalizeTablePrefix(builder.tablePrefix);
        this.turnsTable = this.tablePrefix + "turns";
        this.toolExecTable = this.tablePrefix + "turn_tool_executions";
        this.auditTable = this.tablePrefix + "turn_reconciliation_audit";
        this.turnStore = Objects.requireNonNull(builder.turnStore, "turnStore");
        this.sessionStore = builder.sessionStore != null ? builder.sessionStore : turnStore.sessionStore();
        if (!turnStore.sessionStore().usesDataSource(dataSource) || !sessionStore.usesDataSource(dataSource)
                || !tablePrefix.equals(turnStore.tablePrefix()) || !dialect.name().equals(turnStore.sqlDialect().name())
                || !sessionStore.tablePrefix().equals(turnStore.sessionStore().tablePrefix())
                || !sessionStore.sqlDialect().name().equals(dialect.name())) {
            throw new IllegalArgumentException("Journal and stores must share the same data source and compatible schemas");
        }
        this.clock = builder.clock;
        if (builder.schemaAutoInit) {
            JdbcClusterSchema.initDurableTurnTables(this.dataSource, this.dialect, this.tablePrefix);
        }
    }

    public static Builder builder(DataSource dataSource, JdbcTurnStore turnStore) {
        return new Builder(dataSource, turnStore);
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

    @Override
    public JournalEntry recordDispatched(
            String sessionId,
            DurableOwnership ownership,
            ToolInvocationId invocationId,
            int stepIndex,
            String toolName,
            String approvalId,
            String effectiveArgumentsJson,
            String effectiveArgsDigest,
            ToolRecoveryPolicy recoveryPolicySnapshot,
            Instant nowOverride
    ) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(ownership, "ownership");
        Objects.requireNonNull(invocationId, "invocationId");
        Objects.requireNonNull(toolName, "toolName");
        Objects.requireNonNull(effectiveArgsDigest, "effectiveArgsDigest");
        Objects.requireNonNull(recoveryPolicySnapshot, "recoveryPolicySnapshot");

        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            requireOwnedTurn(conn, sessionId, invocationId.turnId(), ownership);

            Optional<JournalEntry> existingOpt = lockAndReadJournalEntry(conn, invocationId);
            if (existingOpt.isPresent()) {
                JournalEntry existing = existingOpt.get();
                if (existing.status() != JournalEntryStatus.DISPATCHED) {
                    throw new DurableSessionConflictException(sessionId,
                            "Journal entry already exists in status " + existing.status() + ": " + invocationId);
                }
                String updateSql = "UPDATE " + toolExecTable
                        + " SET execution_generation = ?, lease_fencing_token = ?, updated_at = ?"
                        + " WHERE turn_id = ? AND assistant_message_entry_id = ? AND tool_call_id = ?";
                try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                    ps.setLong(1, ownership.executionGeneration());
                    ps.setLong(2, ownership.leaseFencingToken());
                    JdbcSupport.setTimestampUtc(ps, 3, Timestamp.from(now));
                    ps.setString(4, invocationId.turnId());
                    ps.setString(5, invocationId.assistantMessageEntryId());
                    ps.setString(6, invocationId.toolCallId());
                    ps.executeUpdate();
                }
                return readJournalEntry(conn, invocationId).orElseThrow();
            }

            JournalEntry row = new JournalEntry(
                    invocationId,
                    stepIndex,
                    toolName,
                    approvalId,
                    effectiveArgumentsJson,
                    effectiveArgsDigest,
                    invocationId.durableIdempotencyKey(sessionId),
                    recoveryPolicySnapshot,
                    JournalEntryStatus.DISPATCHED,
                    ownership.executionGeneration(),
                    ownership.leaseFencingToken(),
                    null,
                    false,
                    null,
                    now,
                    now
            );
            insertJournalEntry(conn, row);
            return row;
        }, "Failed to record DISPATCHED tool invocation " + invocationId);
    }

    @Override
    public JournalCommitResult recordFinishedAtomic(
            String sessionId,
            DurableOwnership ownership,
            ToolInvocationId invocationId,
            int stepIndex,
            String toolName,
            String approvalId,
            String effectiveArgumentsJson,
            String effectiveArgsDigest,
            ToolRecoveryPolicy recoveryPolicySnapshot,
            JournalEntryStatus terminalStatus,
            JournalResultPayload resultPayload,
            HandoffCommitSpec handoffSpec,
            Instant nowOverride
    ) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(ownership, "ownership");
        Objects.requireNonNull(invocationId, "invocationId");
        Objects.requireNonNull(toolName, "toolName");
        Objects.requireNonNull(effectiveArgsDigest, "effectiveArgsDigest");
        Objects.requireNonNull(recoveryPolicySnapshot, "recoveryPolicySnapshot");
        Objects.requireNonNull(terminalStatus, "terminalStatus");
        if (terminalStatus != JournalEntryStatus.COMPLETED && terminalStatus != JournalEntryStatus.FAILED) {
            throw new IllegalArgumentException("Expected COMPLETED or FAILED, got: " + terminalStatus);
        }

        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            // Canonical lock order: leases -> queues -> turns -> sessions -> tool_executions
            TurnRecord turn = requireOwnedTurn(conn, sessionId, invocationId.turnId(), ownership);

            // Check existing journal state BEFORE appending to SessionStore
            Optional<JournalEntry> existingOpt = readJournalEntry(conn, invocationId);
            if (existingOpt.isPresent()) {
                JournalEntry existing = existingOpt.get();
                if (existing.status() == JournalEntryStatus.DISPATCHED) {
                    if (existing.executionGeneration() != ownership.executionGeneration()
                            || existing.leaseFencingToken() != ownership.leaseFencingToken()) {
                        throw new StaleTurnOwnershipException(invocationId.turnId(), ownership,
                                "Journal DISPATCHED row owned by another generation/fencing token");
                    }
                } else {
                    throw new DurableSessionConflictException(sessionId,
                            "Journal entry already finalized in status " + existing.status() + ": " + invocationId);
                }
            }

            SessionEntry.StatePatchEntry committedPatch = appendPatch(conn, turn, invocationId, resultPayload, now);
            String statePatchEntryId = committedPatch == null ? null : committedPatch.id();

            SessionEntry.ProfileChangeEntry committedProfile = null;
            if (handoffSpec != null) {
                try {
                    SessionEntry appended = sessionStore.appendToLeafFencedInTransaction(
                            conn,
                            sessionId,
                            ownership.leaseFencingToken(),
                            parentId -> new SessionEntry.ProfileChangeEntry(
                                    UUID.randomUUID().toString(),
                                    parentId,
                                    now,
                                    handoffSpec.targetProfileId(),
                                    handoffSpec.previousProfileId(),
                                    handoffSpec.reason(),
                                    handoffSpec.sticky()));
                    committedProfile = (SessionEntry.ProfileChangeEntry) appended;
                } catch (StaleSessionWriteException e) {
                    throw new StaleTurnOwnershipException(invocationId.turnId(), ownership, e.getMessage(), e);
                }
            }

            String payloadJson = DurableJsonCodec.encodeJournalResult(resultPayload);
            if (existingOpt.isPresent()) {
                String updateSql = "UPDATE " + toolExecTable + " SET "
                        + "status = ?, execution_generation = ?, lease_fencing_token = ?, "
                        + "state_patch_entry_id = ?, state_patch_applied = "
                        + (committedPatch != null ? dialect.booleanTrueLiteral() : dialect.booleanFalseLiteral()) + ", "
                        + "result_payload_json = ?, updated_at = ? "
                        + "WHERE turn_id = ? AND assistant_message_entry_id = ? AND tool_call_id = ? "
                        + "AND status = ? AND execution_generation = ? AND lease_fencing_token = ?";
                try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                    ps.setString(1, terminalStatus.name());
                    ps.setLong(2, ownership.executionGeneration());
                    ps.setLong(3, ownership.leaseFencingToken());
                    ps.setString(4, statePatchEntryId);
                    ps.setString(5, payloadJson);
                    JdbcSupport.setTimestampUtc(ps, 6, Timestamp.from(now));
                    ps.setString(7, invocationId.turnId());
                    ps.setString(8, invocationId.assistantMessageEntryId());
                    ps.setString(9, invocationId.toolCallId());
                    ps.setString(10, JournalEntryStatus.DISPATCHED.name());
                    ps.setLong(11, ownership.executionGeneration());
                    ps.setLong(12, ownership.leaseFencingToken());
                    if (ps.executeUpdate() != 1) {
                        throw new StaleTurnOwnershipException(invocationId.turnId(), ownership,
                                "Concurrent ownership loss finalizing journal entry " + invocationId);
                    }
                }
            } else {
                JournalEntry directRow = new JournalEntry(
                        invocationId,
                        stepIndex,
                        toolName,
                        approvalId,
                        effectiveArgumentsJson,
                        effectiveArgsDigest,
                        invocationId.durableIdempotencyKey(sessionId),
                        recoveryPolicySnapshot,
                        terminalStatus,
                        ownership.executionGeneration(),
                        ownership.leaseFencingToken(),
                        statePatchEntryId,
                        committedPatch != null,
                        resultPayload,
                        now,
                        now
                );
                insertJournalEntry(conn, directRow);
            }

            List<JournalEntry> skippedEntries = new ArrayList<>();
            if (handoffSpec != null && !handoffSpec.remainingSkippedCalls().isEmpty()) {
                for (HandoffCommitSpec.SkippedToolSpec skip : handoffSpec.remainingSkippedCalls()) {
                    JournalEntry skipRow = new JournalEntry(
                            skip.invocationId(),
                            skip.stepIndex(),
                            skip.toolName(),
                            null,
                            skip.effectiveArgumentsJson(),
                            skip.effectiveArgsDigest(),
                            skip.durableIdempotencyKey(),
                            skip.recoveryPolicySnapshot(),
                            JournalEntryStatus.SKIPPED,
                            ownership.executionGeneration(),
                            ownership.leaseFencingToken(),
                            null,
                            false,
                            JournalResultPayload.skipped(skip.skippedReason()),
                            now,
                            now
                    );
                    upsertSkippedJournalEntry(conn, skipRow);
                    skippedEntries.add(skipRow);
                }
            }

            JournalEntry persistedEntry = readJournalEntry(conn, invocationId).orElseThrow();
            return new JournalCommitResult(persistedEntry, committedPatch, committedProfile, skippedEntries);
        }, "Failed to atomically commit finished tool invocation " + invocationId);
    }

    @Override
    public boolean casRetryApprovedToDispatched(
            String sessionId,
            DurableOwnership ownership,
            ToolInvocationId invocationId,
            String expectedToolName,
            String expectedEffectiveArgsDigest,
            Instant nowOverride
    ) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(ownership, "ownership");
        Objects.requireNonNull(invocationId, "invocationId");
        Objects.requireNonNull(expectedToolName, "expectedToolName");
        Objects.requireNonNull(expectedEffectiveArgsDigest, "expectedEffectiveArgsDigest");

        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            requireOwnedTurn(conn, sessionId, invocationId.turnId(), ownership);

            String sql = "UPDATE " + toolExecTable
                    + " SET status = ?, execution_generation = ?, lease_fencing_token = ?, updated_at = ?"
                    + " WHERE turn_id = ? AND assistant_message_entry_id = ? AND tool_call_id = ?"
                    + " AND status = ? AND tool_name = ? AND effective_args_digest = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, JournalEntryStatus.DISPATCHED.name());
                ps.setLong(2, ownership.executionGeneration());
                ps.setLong(3, ownership.leaseFencingToken());
                JdbcSupport.setTimestampUtc(ps, 4, Timestamp.from(now));
                ps.setString(5, invocationId.turnId());
                ps.setString(6, invocationId.assistantMessageEntryId());
                ps.setString(7, invocationId.toolCallId());
                ps.setString(8, JournalEntryStatus.RETRY_APPROVED.name());
                ps.setString(9, expectedToolName);
                ps.setString(10, expectedEffectiveArgsDigest);
                return ps.executeUpdate() == 1;
            }
        }, "Failed CAS RETRY_APPROVED -> DISPATCHED for " + invocationId);
    }

    @Override
    public boolean recordOrMarkUnknown(DurableOwnership ownership, UnknownEffectInfo effect, Instant nowOverride) {
        return markUnknown(effect.sessionId(), ownership, effect.invocationId(), nowOverride, effect);
    }

    @Override
    public boolean markUnknown(String sessionId, DurableOwnership ownership, ToolInvocationId invocationId,
                               Instant nowOverride) {
        return markUnknown(sessionId, ownership, invocationId, nowOverride, null);
    }

    private boolean markUnknown(String sessionId, DurableOwnership ownership, ToolInvocationId invocationId,
                                Instant nowOverride, UnknownEffectInfo effect) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(ownership, "ownership");
        Objects.requireNonNull(invocationId, "invocationId");

        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            requireOwnedTurn(conn, sessionId, invocationId.turnId(), ownership);

            if (effect != null) {
                var existing = lockAndReadJournalEntry(conn, invocationId);
                if (existing.isEmpty()) {
                    insertJournalEntry(conn, JournalEntry.unknown(effect, ownership, now));
                    return true;
                }
                if (existing.get().status() == JournalEntryStatus.UNKNOWN) {
                    return true;
                }
            }
            String sql = "UPDATE " + toolExecTable
                    + " SET status = ?, execution_generation = ?, lease_fencing_token = ?, updated_at = ?"
                    + " WHERE turn_id = ? AND assistant_message_entry_id = ? AND tool_call_id = ?"
                    + " AND status IN (?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, JournalEntryStatus.UNKNOWN.name());
                ps.setLong(2, ownership.executionGeneration());
                ps.setLong(3, ownership.leaseFencingToken());
                JdbcSupport.setTimestampUtc(ps, 4, Timestamp.from(now));
                ps.setString(5, invocationId.turnId());
                ps.setString(6, invocationId.assistantMessageEntryId());
                ps.setString(7, invocationId.toolCallId());
                ps.setString(8, JournalEntryStatus.DISPATCHED.name());
                ps.setString(9, JournalEntryStatus.RETRY_APPROVED.name());
                return ps.executeUpdate() == 1;
            }
        }, "Failed to mark UNKNOWN for " + invocationId);
    }

    private SessionEntry.StatePatchEntry appendPatch(Connection conn, TurnRecord turn, ToolInvocationId invocation,
                                                      JournalResultPayload payload, Instant now) {
        if (payload == null || !payload.hasStateDelta()) {
            return null;
        }
        try {
            return (SessionEntry.StatePatchEntry) sessionStore.appendToLeafFencedInTransaction(
                    conn, turn.sessionId(), turn.leaseFencingToken(),
                    parent -> new SessionEntry.StatePatchEntry(UUID.randomUUID().toString(), parent, now,
                            payload.stateNamespace(), payload.stateDelta(), turn.turnId(), invocation.canonicalKey(),
                            turn.executionIncarnation()));
        } catch (StaleSessionWriteException e) {
            throw new StaleTurnOwnershipException(turn.turnId(),
                    turn.ownership().orElseThrow(),
                    e.getMessage(), e);
        }
    }

    @Override
    public List<SessionEntry.StatePatchEntry> flushPendingReconciledStatePatches(
            String sessionId,
            DurableOwnership ownership,
            String turnId,
            String assistantMessageEntryId,
            Instant nowOverride
    ) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(ownership, "ownership");
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(assistantMessageEntryId, "assistantMessageEntryId");

        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            // Canonical lock order: leases -> queues -> turns -> sessions -> tool_executions
            TurnRecord turn = requireOwnedTurn(conn, sessionId, turnId, ownership);

            // Read pending reconciled rows first (without locking tool_executions before sessions)
            String selectSql = "SELECT " + SELECT_COLUMNS + " FROM " + toolExecTable
                    + " WHERE turn_id = ? AND assistant_message_entry_id = ?"
                    + " AND status = ? AND state_patch_applied = " + dialect.booleanFalseLiteral()
                    + " ORDER BY tool_call_id ASC";
            List<JournalEntry> pending = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
                ps.setString(1, turnId);
                ps.setString(2, assistantMessageEntryId);
                ps.setString(3, JournalEntryStatus.RECONCILED.name());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        pending.add(mapJournalRow(rs));
                    }
                }
            }
            if (pending.isEmpty()) {
                return List.of();
            }

            List<SessionEntry.StatePatchEntry> committed = new ArrayList<>();
            String markAppliedSql = "UPDATE " + toolExecTable
                    + " SET state_patch_applied = " + dialect.booleanTrueLiteral()
                    + ", state_patch_entry_id = ?, updated_at = ?"
                    + " WHERE turn_id = ? AND assistant_message_entry_id = ? AND tool_call_id = ?"
                    + " AND status = ? AND state_patch_applied = " + dialect.booleanFalseLiteral();

            for (JournalEntry row : pending) {
                var patch = appendPatch(conn, turn, row.invocationId(), row.resultPayload(), now);
                if (patch == null) {
                    continue;
                }
                committed.add(patch);
                try (PreparedStatement ps = conn.prepareStatement(markAppliedSql)) {
                    ps.setString(1, patch.id());
                    JdbcSupport.setTimestampUtc(ps, 2, Timestamp.from(now));
                    ps.setString(3, row.invocationId().turnId());
                    ps.setString(4, row.invocationId().assistantMessageEntryId());
                    ps.setString(5, row.invocationId().toolCallId());
                    ps.setString(6, JournalEntryStatus.RECONCILED.name());
                    if (ps.executeUpdate() != 1) {
                        throw new DurableInfrastructureException("Could not link reconciled patch " + patch.id());
                    }
                }
            }
            return List.copyOf(committed);
        }, "Failed to flush pending reconciled state patches for turn " + turnId);
    }

    @Override
    public ReconciliationOutcome reconcile(String turnId, ToolInvocationId invocationId,
                                            ReconciliationResolution resolution, String operatorPrincipalId,
                                            Instant nowOverride) {
        var current = turnStore.getTurn(turnId)
                .orElseThrow(() -> new DurableException("TURN_NOT_FOUND", "Turn not found: " + turnId));
        return reconcile(turnId, current.executionIncarnation(), invocationId, resolution, operatorPrincipalId, nowOverride);
    }

    @Override
    public ReconciliationOutcome reconcile(
            String turnId,
            String expectedIncarnation,
            ToolInvocationId invocationId,
            ReconciliationResolution resolution,
            String operatorPrincipalId,
            Instant nowOverride
    ) {
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(invocationId, "invocationId");
        Objects.requireNonNull(resolution, "resolution");
        Objects.requireNonNull(operatorPrincipalId, "operatorPrincipalId");
        if (!turnId.equals(invocationId.turnId())) {
            throw new IllegalArgumentException("invocationId.turnId does not match turnId");
        }

        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            TurnRecord peek = turnStore.readTurnInTransaction(conn, turnId)
                    .orElseThrow(() -> new DurableException("TURN_NOT_FOUND", "Turn not found: " + turnId));

            // Canonical lock order: queues -> turns -> tool_executions (NEVER touches SessionStore while unleased!)
            turnStore.lockQueueRow(conn, peek.sessionId());
            TurnRecord turn = turnStore.lockAndReadTurnInTransaction(conn, turnId)
                    .orElseThrow(() -> new DurableException("TURN_NOT_FOUND", "Turn not found: " + turnId));
            if (!turn.executionIncarnation().equals(expectedIncarnation)) {
                throw new DurableException("TURN_NOT_FOUND", "Turn not found: " + turnId);
            }
            if (turn.status() != TurnStatus.SUSPENDED_UNKNOWN_EFFECT) {
                throw new DurableSessionConflictException(turn.sessionId(),
                        "Turn '" + turnId + "' is not suspended for reconciliation (status=" + turn.status() + ")");
            }

            JournalEntry entry = lockAndReadJournalEntry(conn, invocationId)
                    .orElseThrow(() -> new DurableException("JOURNAL_ENTRY_NOT_FOUND",
                            "Journal entry not found: " + invocationId));
            if (entry.status() != JournalEntryStatus.UNKNOWN
                    && entry.status() != JournalEntryStatus.DISPATCHED
                    && entry.status() != JournalEntryStatus.RETRY_APPROVED) {
                throw new DurableSessionConflictException(turn.sessionId(),
                        "Journal entry " + invocationId + " is in non-reconcilable status " + entry.status());
            }

            // RFC-033 §4.3: Forbid ALLOW_RETRY (409) for persisted interaction invocations when V6 is enabled
            if (resolution.type() == ReconciliationResolutionType.ALLOW_RETRY
                    && turnStore.supportsInteractions()
                    && turnStore.lockAndReadInteractionByInvocation(conn, invocationId).isPresent()) {
                throw new DurableException(InteractionErrorCodes.CONFLICT,
                        "ALLOW_RETRY is forbidden for interaction tool invocation: " + invocationId);
            }

            // 1. Append immutable audit row
            ReconciliationAuditEntry auditEntry = insertAuditRow(
                    conn, invocationId, resolution.type(), operatorPrincipalId, resolution.auditReason(), now);

            // 2. Update target journal row
            JournalEntryStatus nextStatus;
            JournalResultPayload nextPayload = entry.resultPayload();
            boolean nextStatePatchApplied = entry.statePatchApplied();
            if (resolution.type() == ReconciliationResolutionType.SUPPLY_RESULT) {
                nextStatus = JournalEntryStatus.RECONCILED;
                nextPayload = resolution.suppliedResult();
                nextStatePatchApplied = false;
            } else if (resolution.type() == ReconciliationResolutionType.ALLOW_RETRY) {
                nextStatus = JournalEntryStatus.RETRY_APPROVED;
            } else if (resolution.type() == ReconciliationResolutionType.FAIL_TO_MODEL) {
                nextStatus = JournalEntryStatus.FAILED;
                nextPayload = JournalResultPayload.errorText(resolution.failureMessage());
                nextStatePatchApplied = false;
            } else if (resolution.type() == ReconciliationResolutionType.CANCEL_TURN) {
                nextStatus = JournalEntryStatus.UNKNOWN;
            } else {
                throw new IllegalStateException("Unhandled ReconciliationResolutionType: " + resolution.type());
            }

            String updateEntrySql = "UPDATE " + toolExecTable
                    + " SET status = ?, state_patch_applied = ?, result_payload_json = ?, updated_at = ?"
                    + " WHERE turn_id = ? AND assistant_message_entry_id = ? AND tool_call_id = ?";
            try (PreparedStatement ps = conn.prepareStatement(updateEntrySql)) {
                ps.setString(1, nextStatus.name());
                ps.setBoolean(2, nextStatePatchApplied);
                ps.setString(3, DurableJsonCodec.encodeJournalResult(nextPayload));
                JdbcSupport.setTimestampUtc(ps, 4, Timestamp.from(now));
                ps.setString(5, invocationId.turnId());
                ps.setString(6, invocationId.assistantMessageEntryId());
                ps.setString(7, invocationId.toolCallId());
                ps.executeUpdate();
            }

            // 3. Check if turn can resume or enter CANCEL_CLEANUP_PENDING
            boolean turnResumed;
            if (resolution.type() == ReconciliationResolutionType.CANCEL_TURN) {
                String cancelSql = "UPDATE " + turnsTable
                        + " SET status = ?, continuation_phase = ?, cancel_requested = " + dialect.booleanTrueLiteral()
                        + ", cancel_reason = ?, next_attempt_at = ?, updated_at = ? WHERE turn_id = ?";
                try (PreparedStatement ps = conn.prepareStatement(cancelSql)) {
                    ps.setString(1, TurnStatus.QUEUED.name());
                    ps.setString(2, ContinuationPhase.CANCEL_CLEANUP_PENDING.name());
                    ps.setString(3, resolution.auditReason());
                    JdbcSupport.setTimestampUtc(ps, 4, Timestamp.from(now));
                    JdbcSupport.setTimestampUtc(ps, 5, Timestamp.from(now));
                    ps.setString(6, turnId);
                    ps.executeUpdate();
                }
                turnResumed = true;
            } else {
                String activeAsstId = turn.checkpoint().activeAssistantEntryId() != null
                        ? turn.checkpoint().activeAssistantEntryId()
                        : invocationId.assistantMessageEntryId();
                String remainingUnknownCallId = findFirstBlockingUnknownCallId(conn, turnId, activeAsstId);
                if (remainingUnknownCallId == null) {
                    String resumeSql = "UPDATE " + turnsTable
                            + " SET status = ?, continuation_phase = ?, unknown_tool_call_id = NULL, "
                            + "next_attempt_at = ?, updated_at = ? WHERE turn_id = ?";
                    try (PreparedStatement ps = conn.prepareStatement(resumeSql)) {
                        ps.setString(1, TurnStatus.QUEUED.name());
                        ps.setString(2, ContinuationPhase.EXECUTE_TOOLS_PENDING.name());
                        JdbcSupport.setTimestampUtc(ps, 3, Timestamp.from(now));
                        JdbcSupport.setTimestampUtc(ps, 4, Timestamp.from(now));
                        ps.setString(5, turnId);
                        ps.executeUpdate();
                    }
                    turnResumed = true;
                } else {
                    String keepSuspendedSql = "UPDATE " + turnsTable
                            + " SET unknown_tool_call_id = ?, updated_at = ? WHERE turn_id = ?";
                    try (PreparedStatement ps = conn.prepareStatement(keepSuspendedSql)) {
                        ps.setString(1, remainingUnknownCallId);
                        JdbcSupport.setTimestampUtc(ps, 2, Timestamp.from(now));
                        ps.setString(3, turnId);
                        ps.executeUpdate();
                    }
                    turnResumed = false;
                }
            }

            TurnRecord updatedTurn = turnStore.readTurnInTransaction(conn, turnId).orElseThrow();
            JournalEntry updatedEntry = readJournalEntry(conn, invocationId).orElseThrow();
            return new ReconciliationOutcome(updatedTurn, updatedEntry, auditEntry, turnResumed);
        }, "Failed to reconcile tool invocation " + invocationId);
    }

    @Override
    public Optional<JournalEntry> get(ToolInvocationId invocationId) {
        if (invocationId == null) {
            return Optional.empty();
        }
        try (Connection conn = dataSource.getConnection()) {
            return readJournalEntry(conn, invocationId);
        } catch (SQLException e) {
            throw new DurableInfrastructureException("JDBC error reading journal entry " + invocationId, e);
        }
    }

    @Override
    public List<JournalEntry> listByAssistantEntry(String turnId, String assistantMessageEntryId) {
        if (turnId == null || assistantMessageEntryId == null) {
            return List.of();
        }
        String sql = "SELECT " + SELECT_COLUMNS + " FROM " + toolExecTable
                + " WHERE turn_id = ? AND assistant_message_entry_id = ? ORDER BY created_at ASC, tool_call_id ASC";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, turnId);
            ps.setString(2, assistantMessageEntryId);
            List<JournalEntry> results = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapJournalRow(rs));
                }
            }
            return List.copyOf(results);
        } catch (SQLException e) {
            throw new DurableInfrastructureException("JDBC error listing journal entries for turn " + turnId, e);
        }
    }

    @Override
    public List<JournalEntry> listByTurn(String turnId) {
        if (turnId == null) {
            return List.of();
        }
        String sql = "SELECT " + SELECT_COLUMNS + " FROM " + toolExecTable
                + " WHERE turn_id = ? ORDER BY step_index ASC, created_at ASC, tool_call_id ASC";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, turnId);
            List<JournalEntry> results = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(mapJournalRow(rs));
                }
            }
            return List.copyOf(results);
        } catch (SQLException e) {
            throw new DurableInfrastructureException("JDBC error listing journal entries for turn " + turnId, e);
        }
    }

    @Override
    public List<ReconciliationAuditEntry> listAuditByTurn(String turnId) {
        if (turnId == null) {
            return List.of();
        }
        String sql = "SELECT audit_id, turn_id, assistant_message_entry_id, tool_call_id, "
                + "resolution_type, operator_principal_id, audit_reason, created_at FROM " + auditTable
                + " WHERE turn_id = ? ORDER BY audit_id ASC";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, turnId);
            List<ReconciliationAuditEntry> results = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(new ReconciliationAuditEntry(
                            rs.getLong(1),
                            new ToolInvocationId(rs.getString(2), rs.getString(3), rs.getString(4)),
                            ReconciliationResolutionType.valueOf(rs.getString(5)),
                            rs.getString(6),
                            rs.getString(7),
                            JdbcSupport.getInstantUtc(rs, 8)
                    ));
                }
            }
            return List.copyOf(results);
        } catch (SQLException e) {
            throw new DurableInfrastructureException("JDBC error listing reconciliation audit for turn " + turnId, e);
        }
    }

    @Override
    public int deleteByTurnIds(Collection<String> turnIds) {
        if (turnIds == null || turnIds.isEmpty()) {
            return 0;
        }
        List<String> ids = new ArrayList<>(turnIds);
        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            deleteInTable(conn, auditTable, ids);
            return deleteInTable(conn, toolExecTable, ids);
        }, "Failed to delete tool journal rows by turnIds");
    }

    @Override
    public boolean supportsInteractions() {
        return turnStore.supportsInteractions();
    }

    @Override
    public JournalCommitResult completeWaitingAtomic(
            String sessionId,
            DurableOwnership ownership,
            ToolInvocationId invocationId,
            JournalEntryStatus terminalStatus,
            JournalResultPayload resultPayload,
            Instant nowOverride
    ) {
        if (!supportsInteractions()) {
            throw new UnsupportedOperationException("JdbcToolExecutionJournal interactions are disabled");
        }
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(ownership, "ownership");
        Objects.requireNonNull(invocationId, "invocationId");
        Objects.requireNonNull(terminalStatus, "terminalStatus");
        if (terminalStatus != JournalEntryStatus.COMPLETED && terminalStatus != JournalEntryStatus.FAILED) {
            throw new IllegalArgumentException("Expected COMPLETED or FAILED, got: " + terminalStatus);
        }
        return JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            // Canonical lock order: leases -> queues -> turns -> tool_executions -> turn_interactions
            TurnRecord activeTurn = requireOwnedTurn(conn, sessionId, invocationId.turnId(), ownership);
            JournalEntry existing = lockAndReadJournalEntry(conn, invocationId)
                    .orElseThrow(() -> new DurableException(InteractionErrorCodes.STORAGE_INCONSISTENT,
                            "Missing journal entry for interaction invocation " + invocationId));
            if (existing.status() == JournalEntryStatus.COMPLETED || existing.status() == JournalEntryStatus.FAILED) {
                return new JournalCommitResult(existing, null, null, List.of());
            }
            if (existing.status() != JournalEntryStatus.WAITING) {
                throw new DurableException(InteractionErrorCodes.STORAGE_INCONSISTENT,
                        "Expected WAITING journal entry for " + invocationId + ", got " + existing.status());
            }
            InteractionRecord interaction = turnStore.lockAndReadInteractionByInvocation(conn, invocationId)
                    .filter(r -> activeTurn.executionIncarnation().equals(r.executionIncarnation()))
                    .orElseThrow(() -> new DurableException(InteractionErrorCodes.STORAGE_INCONSISTENT,
                            "Missing interaction row for WAITING invocation " + invocationId));
            if (!interaction.state().isResolved() || interaction.state() == InteractionState.UNCERTAIN) {
                throw new DurableException(InteractionErrorCodes.STORAGE_INCONSISTENT,
                        "Interaction row not resolved for WAITING invocation " + invocationId);
            }
            String updateSql = "UPDATE " + toolExecTable
                    + " SET status = ?, execution_generation = ?, lease_fencing_token = ?, "
                    + "result_payload_json = ?, state_patch_applied = " + dialect.booleanTrueLiteral()
                    + ", updated_at = ? "
                    + "WHERE turn_id = ? AND assistant_message_entry_id = ? AND tool_call_id = ? AND status = 'WAITING'";
            try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                ps.setString(1, terminalStatus.name());
                ps.setLong(2, ownership.executionGeneration());
                ps.setLong(3, ownership.leaseFencingToken());
                ps.setString(4, DurableJsonCodec.encodeJournalResult(resultPayload));
                JdbcSupport.setTimestampUtc(ps, 5, Timestamp.from(now));
                ps.setString(6, invocationId.turnId());
                ps.setString(7, invocationId.assistantMessageEntryId());
                ps.setString(8, invocationId.toolCallId());
                if (ps.executeUpdate() != 1) {
                    throw new DurableException(InteractionErrorCodes.STORAGE_INCONSISTENT,
                            "Conditional WAITING completion failed for " + invocationId);
                }
            }
            JournalEntry finished = readJournalEntry(conn, invocationId).orElseThrow();
            return new JournalCommitResult(finished, null, null, List.of());
        }, "Failed to complete WAITING journal entry " + invocationId);
    }

    @Override
    public boolean markWaitingUnknown(
            String sessionId,
            DurableOwnership ownership,
            ToolInvocationId invocationId,
            Instant nowOverride
    ) {
        if (!supportsInteractions()) {
            throw new UnsupportedOperationException("JdbcToolExecutionJournal interactions are disabled");
        }
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(ownership, "ownership");
        Objects.requireNonNull(invocationId, "invocationId");
        return Boolean.TRUE.equals(JdbcDurableSupport.inRetryableTransaction(dataSource, conn -> {
            Instant now = resolveNow(conn, nowOverride);
            TurnRecord activeTurn = requireOwnedTurn(conn, sessionId, invocationId.turnId(), ownership);
            JournalEntry existing = lockAndReadJournalEntry(conn, invocationId).orElse(null);
            if (existing == null || existing.status() != JournalEntryStatus.WAITING) {
                return existing != null && existing.status() == JournalEntryStatus.UNKNOWN;
            }
            InteractionRecord interaction = turnStore.lockAndReadInteractionByInvocation(conn, invocationId)
                    .filter(r -> activeTurn.executionIncarnation().equals(r.executionIncarnation()))
                    .orElse(null);
            if (interaction == null || interaction.state() != InteractionState.UNCERTAIN) {
                return false;
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE " + toolExecTable
                            + " SET status = 'UNKNOWN', execution_generation = ?, lease_fencing_token = ?, updated_at = ? "
                            + "WHERE turn_id = ? AND assistant_message_entry_id = ? AND tool_call_id = ? AND status = 'WAITING'")) {
                ps.setLong(1, ownership.executionGeneration());
                ps.setLong(2, ownership.leaseFencingToken());
                JdbcSupport.setTimestampUtc(ps, 3, Timestamp.from(now));
                ps.setString(4, invocationId.turnId());
                ps.setString(5, invocationId.assistantMessageEntryId());
                ps.setString(6, invocationId.toolCallId());
                return ps.executeUpdate() == 1;
            }
        }, "Failed to mark WAITING journal entry unknown: " + invocationId));
    }

    private TurnRecord requireOwnedTurn(Connection conn, String sessionId, String turnId, DurableOwnership ownership) throws SQLException {
        TurnRecord turn = turnStore.lockAndVerifyRunningOwnership(conn, turnId, ownership);
        if (!turn.sessionId().equals(sessionId)) {
            throw new DurableSessionConflictException(sessionId, "Journal session does not match the turn");
        }
        return turn;
    }

    private Instant resolveNow(Connection conn, Instant nowOverride) throws SQLException {
        return JdbcDurableSupport.resolveNow(conn, dialect, clock, nowOverride);
    }

    private Optional<JournalEntry> readJournalEntry(Connection conn, ToolInvocationId id) throws SQLException {
        String sql = "SELECT " + SELECT_COLUMNS + " FROM " + toolExecTable
                + " WHERE turn_id = ? AND assistant_message_entry_id = ? AND tool_call_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id.turnId());
            ps.setString(2, id.assistantMessageEntryId());
            ps.setString(3, id.toolCallId());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapJournalRow(rs)) : Optional.empty();
            }
        }
    }

    private Optional<JournalEntry> lockAndReadJournalEntry(Connection conn, ToolInvocationId id) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT ").append(SELECT_COLUMNS)
                .append(" FROM ").append(SqlDialect.formatTableWithLockHint(toolExecTable, dialect))
                .append(" WHERE turn_id = ? AND assistant_message_entry_id = ? AND tool_call_id = ?");
        dialect.appendForUpdate(sql);
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setString(1, id.turnId());
            ps.setString(2, id.assistantMessageEntryId());
            ps.setString(3, id.toolCallId());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapJournalRow(rs)) : Optional.empty();
            }
        }
    }

    private void insertJournalEntry(Connection conn, JournalEntry e) throws SQLException {
        String sql = "INSERT INTO " + toolExecTable + " ("
                + "turn_id, assistant_message_entry_id, tool_call_id, step_index, tool_name, approval_id, "
                + "effective_arguments_json, effective_args_digest, durable_idempotency_key, "
                + "recovery_policy_snapshot, status, execution_generation, lease_fencing_token, "
                + "state_patch_entry_id, state_patch_applied, result_payload_json, created_at, updated_at"
                + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, e.invocationId().turnId());
            ps.setString(2, e.invocationId().assistantMessageEntryId());
            ps.setString(3, e.invocationId().toolCallId());
            ps.setInt(4, e.stepIndex());
            ps.setString(5, e.toolName());
            ps.setString(6, e.approvalId());
            ps.setString(7, e.effectiveArgumentsJson());
            ps.setString(8, e.effectiveArgsDigest());
            ps.setString(9, e.durableIdempotencyKey());
            ps.setString(10, e.recoveryPolicySnapshot().name());
            ps.setString(11, e.status().name());
            ps.setLong(12, e.executionGeneration());
            ps.setLong(13, e.leaseFencingToken());
            ps.setString(14, e.statePatchEntryId());
            ps.setBoolean(15, e.statePatchApplied());
            ps.setString(16, DurableJsonCodec.encodeJournalResult(e.resultPayload()));
            JdbcSupport.setTimestampUtc(ps, 17, Timestamp.from(JdbcDurableSupport.truncateMicros(e.createdAt())));
            JdbcSupport.setTimestampUtc(ps, 18, Timestamp.from(JdbcDurableSupport.truncateMicros(e.updatedAt())));
            ps.executeUpdate();
        }
    }

    private void upsertSkippedJournalEntry(Connection conn, JournalEntry skipRow) throws SQLException {
        Optional<JournalEntry> existing = readJournalEntry(conn, skipRow.invocationId());
        if (existing.isPresent()) {
            String sql = "UPDATE " + toolExecTable
                    + " SET status = ?, execution_generation = ?, lease_fencing_token = ?, "
                    + "result_payload_json = ?, updated_at = ?"
                    + " WHERE turn_id = ? AND assistant_message_entry_id = ? AND tool_call_id = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, JournalEntryStatus.SKIPPED.name());
                ps.setLong(2, skipRow.executionGeneration());
                ps.setLong(3, skipRow.leaseFencingToken());
                ps.setString(4, DurableJsonCodec.encodeJournalResult(skipRow.resultPayload()));
                JdbcSupport.setTimestampUtc(ps, 5, Timestamp.from(JdbcDurableSupport.truncateMicros(skipRow.updatedAt())));
                ps.setString(6, skipRow.invocationId().turnId());
                ps.setString(7, skipRow.invocationId().assistantMessageEntryId());
                ps.setString(8, skipRow.invocationId().toolCallId());
                ps.executeUpdate();
            }
        } else {
            insertJournalEntry(conn, skipRow);
        }
    }

    private ReconciliationAuditEntry insertAuditRow(
            Connection conn,
            ToolInvocationId id,
            ReconciliationResolutionType resolutionType,
            String operatorPrincipalId,
            String auditReason,
            Instant now
    ) throws SQLException {
        String sql = "INSERT INTO " + auditTable + " ("
                + "turn_id, assistant_message_entry_id, tool_call_id, resolution_type, "
                + "operator_principal_id, audit_reason, created_at"
                + ") VALUES (?, ?, ?, ?, ?, ?, ?)";
        long generatedId = 0L;
        try (PreparedStatement ps = dialect.usesColumnNameForGeneratedKey()
                ? conn.prepareStatement(sql, new String[]{"audit_id"})
                : conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, id.turnId());
            ps.setString(2, id.assistantMessageEntryId());
            ps.setString(3, id.toolCallId());
            ps.setString(4, resolutionType.name());
            ps.setString(5, operatorPrincipalId);
            ps.setString(6, auditReason);
            JdbcSupport.setTimestampUtc(ps, 7, Timestamp.from(now));
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (keys.next()) {
                    generatedId = keys.getLong(1);
                }
            }
        }
        return new ReconciliationAuditEntry(generatedId, id, resolutionType, operatorPrincipalId, auditReason, now);
    }

    private String findFirstBlockingUnknownCallId(
            Connection conn, String turnId, String assistantMessageEntryId) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT tool_call_id FROM ").append(toolExecTable)
                .append(" WHERE turn_id = ? AND assistant_message_entry_id = ? AND status IN (?, ?)")
                .append(" ORDER BY tool_call_id ASC");
        dialect.appendLimit(sql, 1);
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setString(1, turnId);
            ps.setString(2, assistantMessageEntryId);
            ps.setString(3, JournalEntryStatus.DISPATCHED.name());
            ps.setString(4, JournalEntryStatus.UNKNOWN.name());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static int deleteInTable(Connection conn, String tableName, List<String> turnIds) throws SQLException {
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

    private static JournalEntry mapJournalRow(ResultSet rs) throws SQLException {
        ToolInvocationId id = new ToolInvocationId(rs.getString(1), rs.getString(2), rs.getString(3));
        return new JournalEntry(
                id,
                rs.getInt(4),
                rs.getString(5),
                rs.getString(6),
                rs.getString(7),
                rs.getString(8),
                rs.getString(9),
                ToolRecoveryPolicy.valueOf(rs.getString(10)),
                JournalEntryStatus.valueOf(rs.getString(11)),
                rs.getLong(12),
                rs.getLong(13),
                rs.getString(14),
                rs.getBoolean(15),
                DurableJsonCodec.decodeJournalResult(rs.getString(16)),
                JdbcSupport.getInstantUtc(rs, 17),
                JdbcSupport.getInstantUtc(rs, 18)
        );
    }

    public static final class Builder {
        private final DataSource dataSource;
        private final JdbcTurnStore turnStore;
        private SqlDialect dialect;
        private String tablePrefix = JdbcDialect.DEFAULT_TABLE_PREFIX;
        private boolean schemaAutoInit = false;
        private JdbcSessionStore sessionStore;
        private Clock clock;

        private Builder(DataSource dataSource, JdbcTurnStore turnStore) {
            this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
            this.turnStore = Objects.requireNonNull(turnStore, "turnStore");
            this.dialect = turnStore.sqlDialect();
            this.tablePrefix = turnStore.tablePrefix();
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

        public Builder sessionStore(JdbcSessionStore sessionStore) {
            this.sessionStore = sessionStore;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        public JdbcToolExecutionJournal build() {
            return new JdbcToolExecutionJournal(this);
        }
    }
}
