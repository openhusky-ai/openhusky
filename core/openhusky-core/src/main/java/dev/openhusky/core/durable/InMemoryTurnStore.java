package dev.openhusky.core.durable;

import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.cluster.SessionBusyException;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionStore;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Pure-JDK, virtual-thread-safe ({@link ReentrantLock}) reference {@link TurnStore} preserving
 * full parity with {@code JdbcTurnStore} (reserved head FIFO, dual-case {@link #claimNextRunnable},
 * durable adoption gate, immediate lease fencing advancement, and atomic approval/cancel serialization).
 */
public final class InMemoryTurnStore implements TurnStore {

    private final SessionLeaseManager leaseManager;
    private final SessionStore sessionStore;
    private final ApprovalStore approvalStore;
    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();

    private final Map<String, SessionQueueState> queues = new HashMap<>();
    private final Map<String, TurnRecord> turnsById = new LinkedHashMap<>();
    private final Map<String, Map<String, String>> idempotencyIndex = new HashMap<>();
    private volatile InMemoryToolExecutionJournal linkedJournal;

    public InMemoryTurnStore() {
        this(new InMemorySessionLeaseManager(), null, new InMemoryApprovalStore(), Clock.systemUTC());
    }

    public InMemoryTurnStore(
            SessionLeaseManager leaseManager,
            SessionStore sessionStore,
            ApprovalStore approvalStore,
            Clock clock
    ) {
        this.leaseManager = Objects.requireNonNull(leaseManager, "leaseManager");
        this.sessionStore = sessionStore;
        this.approvalStore = approvalStore != null ? approvalStore : new InMemoryApprovalStore(clock);
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    void attachJournal(InMemoryToolExecutionJournal journal) {
        this.linkedJournal = journal;
    }

    public ApprovalStore approvalStore() {
        return approvalStore;
    }

    public SessionLeaseManager leaseManager() {
        return leaseManager;
    }

    public SessionStore sessionStore() {
        return sessionStore;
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
        Instant now = resolveNow(nowOverride);
        String sessionId = submission.sessionId();
        String inputJson = submission.encodeInputJson();
        String payloadDigest = submission.computePayloadDigest();

        lock.lock();
        try {
            SessionQueueState queue = queues.get(sessionId);
            if (queue == null) {
                if (leaseManager.isLeased(sessionId)) {
                    throw new SessionBusyException(sessionId, "durable-adopt",
                            "Session '" + sessionId + "' currently holds an active inline lease");
                }
                DurableSessionAdoptionGuard.verifySafeForDurableAdoption(sessionStore, sessionId);
                queue = new SessionQueueState(sessionId, null, 1L, true, false, null, now);
                queues.put(sessionId, queue);
            }
            if (queue.quarantined) {
                throw new SessionQuarantinedException(sessionId, queue.quarantineReason);
            }

            // Idempotency deduplication BEFORE charging queue quotas (RFC-028 §4.2, §4.4)
            if (submission.idempotencyKey() != null) {
                Map<String, String> byKey = idempotencyIndex.get(sessionId);
                if (byKey != null) {
                    String existingTurnId = byKey.get(submission.idempotencyKey());
                    if (existingTurnId != null) {
                        TurnRecord existing = turnsById.get(existingTurnId);
                        if (existing != null) {
                            if (existing.payloadDigest().equals(payloadDigest)) {
                                return existing;
                            }
                            throw new TurnIdempotencyConflictException(
                                    sessionId, submission.idempotencyKey(), existingTurnId);
                        }
                    }
                }
            }

            // Quotas
            if (effectiveQuotas.hasSessionLimit()) {
                long sessionQueued = turnsById.values().stream()
                        .filter(t -> sessionId.equals(t.sessionId()) && t.status() == TurnStatus.QUEUED)
                        .count();
                if (sessionQueued >= effectiveQuotas.maxQueuedPerSession()) {
                    throw new DurableException("SESSION_QUEUE_QUOTA_EXCEEDED",
                            "Session '" + sessionId + "' reached max queued turns ("
                                    + effectiveQuotas.maxQueuedPerSession() + ")");
                }
            }
            if (effectiveQuotas.hasTenantLimit() && principal.tenantId() != null) {
                long tenantQueued = turnsById.values().stream()
                        .filter(t -> Objects.equals(principal.tenantId(), t.tenantId())
                                && t.status() == TurnStatus.QUEUED)
                        .count();
                if (tenantQueued >= effectiveQuotas.maxQueuedPerTenant()) {
                    throw new DurableException("TENANT_QUEUE_QUOTA_EXCEEDED",
                            "Tenant '" + principal.tenantId() + "' reached max queued turns ("
                                    + effectiveQuotas.maxQueuedPerTenant() + ")");
                }
            }

            if (turnsById.containsKey(submission.turnId())) {
                throw new DurableException("DUPLICATE_TURN_ID",
                        "Turn ID already exists: " + submission.turnId());
            }

            long seqNo = queue.nextSeqNo;
            queue.nextSeqNo = seqNo + 1L;
            queue.updatedAt = now;

            Instant nextAttemptAt = submission.nextAttemptAt() != null ? submission.nextAttemptAt() : now;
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
            turnsById.put(record.turnId(), record);
            if (submission.idempotencyKey() != null) {
                idempotencyIndex.computeIfAbsent(sessionId, ignored -> new HashMap<>())
                        .put(submission.idempotencyKey(), record.turnId());
            }
            return record;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<TurnRecord> getTurn(String turnId) {
        if (turnId == null || turnId.isBlank()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            return Optional.ofNullable(turnsById.get(turnId));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<TurnRecord> listTurnsBySession(String sessionId, int limit) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        int effectiveLimit = limit <= 0 ? 100 : limit;
        lock.lock();
        try {
            return turnsById.values().stream()
                    .filter(t -> sessionId.equals(t.sessionId()))
                    .sorted(Comparator.comparingLong(TurnRecord::seqNo))
                    .limit(effectiveLimit)
                    .toList();
        } finally {
            lock.unlock();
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
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            List<TurnRecord> candidates = new ArrayList<>();
            for (SessionQueueState queue : queues.values()) {
                if (queue.quarantined) {
                    continue;
                }
                if (queue.activeTurnId != null) {
                    // Case 1: Reserved Head
                    TurnRecord head = turnsById.get(queue.activeTurnId);
                    if (head != null
                            && head.status() == TurnStatus.QUEUED
                            && !head.nextAttemptAt().isAfter(now)) {
                        candidates.add(head);
                    }
                } else {
                    // Case 2: Idle Session — absolute MIN(seq_no) QUEUED turn, ONLY if due
                    TurnRecord minQueued = null;
                    for (TurnRecord t : turnsById.values()) {
                        if (queue.sessionId.equals(t.sessionId()) && t.status() == TurnStatus.QUEUED) {
                            if (minQueued == null || t.seqNo() < minQueued.seqNo()) {
                                minQueued = t;
                            }
                        }
                    }
                    if (minQueued != null && !minQueued.nextAttemptAt().isAfter(now)) {
                        candidates.add(minQueued);
                    }
                }
            }

            candidates.sort(Comparator.comparing(TurnRecord::nextAttemptAt).thenComparingLong(TurnRecord::seqNo));

            for (TurnRecord candidate : candidates) {
                Optional<SessionLease> leaseOpt = leaseManager.tryAcquire(
                        candidate.sessionId(), ownerInstanceId, "durable-turn", leaseTtl);
                if (leaseOpt.isEmpty()) {
                    continue;
                }
                SessionLease lease = leaseOpt.get();
                SessionQueueState queue = queues.get(candidate.sessionId());
                queue.activeTurnId = candidate.turnId();
                queue.updatedAt = now;

                TurnRecord claimed = new TurnRecord(
                        candidate.turnId(),
                        candidate.sessionId(),
                        candidate.seqNo(),
                        candidate.tenantId(),
                        candidate.principalId(),
                        candidate.idempotencyKey(),
                        candidate.payloadDigest(),
                        TurnStatus.RUNNING,
                        candidate.checkpoint(),
                        candidate.inputJson(),
                        candidate.source(),
                        candidate.modelId(),
                        candidate.providerId(),
                        candidate.profileId(),
                        candidate.metadata(),
                        candidate.executionGeneration() + 1L,
                        candidate.recoveryAttempts(),
                        candidate.maxAttempts(),
                        candidate.yieldCount(),
                        candidate.maxYields(),
                        ownerInstanceId,
                        lease.fencingToken(),
                        now,
                        candidate.nextAttemptAt(),
                        candidate.cancelRequested(),
                        candidate.cancelReason(),
                        candidate.terminationReason(),
                        candidate.finalOutputText(),
                        candidate.errorCode(),
                        candidate.errorMessage(),
                        candidate.createdAt(),
                        now,
                        candidate.startedAt() != null ? candidate.startedAt() : now,
                        candidate.completedAt()
                );
                turnsById.put(claimed.turnId(), claimed);
                return Optional.of(new ClaimedTurn(claimed, lease));
            }
            return Optional.empty();
        } finally {
            lock.unlock();
        }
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
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            TurnRecord turn = turnsById.get(turnId);
            if (!matchesRunningOwnership(turn, ownership)) {
                return false;
            }
            if (leaseManager instanceof InMemorySessionLeaseManager im) {
                if (!im.renewForOwner(turn.sessionId(), ownership.ownerInstanceId(),
                        ownership.leaseFencingToken(), leaseTtl)) {
                    return false;
                }
            }
            TurnRecord updated = withHeartbeat(turn, now);
            turnsById.put(turnId, updated);
            return true;
        } finally {
            lock.unlock();
        }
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
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            TurnRecord turn = requireRunningOwned(turnId, ownership);
            TurnRecord updated = copyTurn(turn, TurnStatus.RUNNING, checkpoint,
                    turn.recoveryAttempts(), turn.yieldCount(),
                    turn.ownerInstanceId(), turn.leaseFencingToken(), turn.leaseHeartbeatAt(),
                    turn.nextAttemptAt(), turn.cancelRequested(), turn.cancelReason(),
                    turn.terminationReason(), turn.finalOutputText(),
                    turn.errorCode(), turn.errorMessage(), now, turn.completedAt());
            turnsById.put(turnId, updated);
            return updated;
        } finally {
            lock.unlock();
        }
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
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            TurnRecord turn = requireRunningOwned(turnId, ownership);
            advanceLeaseOnRelease(turn.sessionId(), ownership, now);
            TurnRecord updated = copyTurn(turn, suspendedStatus, checkpoint,
                    turn.recoveryAttempts(), turn.yieldCount(),
                    null, 0L, null,
                    turn.nextAttemptAt(), turn.cancelRequested(), turn.cancelReason(),
                    turn.terminationReason(), turn.finalOutputText(),
                    turn.errorCode(), turn.errorMessage(), now, null);
            turnsById.put(turnId, updated);
            return updated;
        } finally {
            lock.unlock();
        }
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
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            TurnRecord turn = requireRunningOwned(turnId, ownership);
            advanceLeaseOnRelease(turn.sessionId(), ownership, now);

            int nextYield = turn.yieldCount();
            int nextRecovery = turn.recoveryAttempts();
            ContinuationCheckpoint nextCp = checkpoint;
            Instant nextAttemptAt = now;

            if (turn.yieldCount() < turn.maxYields()) {
                nextYield = turn.yieldCount() + 1;
            } else {
                nextRecovery = turn.recoveryAttempts() + 1;
                if (nextRecovery >= turn.maxAttempts()) {
                    nextCp = checkpoint.toBuilder()
                            .phase(ContinuationPhase.FAILURE_CLEANUP_PENDING)
                            .pendingErrorCode("YIELD_AND_RECOVERY_EXHAUSTED")
                            .pendingErrorMessage("Turn exceeded cooperative yield and recovery limits")
                            .build();
                } else {
                    nextAttemptAt = now.plus(delay);
                }
            }

            TurnRecord updated = copyTurn(turn, TurnStatus.QUEUED, nextCp,
                    nextRecovery, nextYield,
                    null, 0L, null,
                    nextAttemptAt, turn.cancelRequested(), turn.cancelReason(),
                    turn.terminationReason(), turn.finalOutputText(),
                    turn.errorCode(), turn.errorMessage(), now, null);
            turnsById.put(turnId, updated);
            return updated;
        } finally {
            lock.unlock();
        }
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
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            TurnRecord turn = requireRunningOwned(turnId, ownership);
            advanceLeaseOnRelease(turn.sessionId(), ownership, now);

            int nextRecovery = turn.recoveryAttempts() + 1;
            ContinuationCheckpoint nextCp = checkpoint;
            Instant nextAttemptAt = now.plus(delay);
            if (nextRecovery >= turn.maxAttempts()) {
                nextCp = checkpoint.toBuilder()
                        .phase(ContinuationPhase.FAILURE_CLEANUP_PENDING)
                        .pendingErrorCode(errorCode != null ? errorCode : "RETRY_BUDGET_EXHAUSTED")
                        .pendingErrorMessage(errorMessage)
                        .build();
                nextAttemptAt = now;
            }

            TurnRecord updated = copyTurn(turn, TurnStatus.QUEUED, nextCp,
                    nextRecovery, turn.yieldCount(),
                    null, 0L, null,
                    nextAttemptAt, turn.cancelRequested(), turn.cancelReason(),
                    turn.terminationReason(), turn.finalOutputText(),
                    errorCode, errorMessage, now, null);
            turnsById.put(turnId, updated);
            return updated;
        } finally {
            lock.unlock();
        }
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
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            TurnRecord turn = requireRunningOwned(turnId, ownership);
            advanceLeaseOnRelease(turn.sessionId(), ownership, now);

            ContinuationCheckpoint terminalCp = checkpoint.toBuilder()
                    .phase(ContinuationPhase.TERMINAL)
                    .activeStepInProgress(false)
                    .build();

            SessionQueueState queue = queues.get(turn.sessionId());
            if (queue != null && turnId.equals(queue.activeTurnId)) {
                queue.activeTurnId = null;
                queue.updatedAt = now;
            }

            TurnRecord updated = copyTurn(turn, terminalStatus, terminalCp,
                    turn.recoveryAttempts(), turn.yieldCount(),
                    null, 0L, null,
                    turn.nextAttemptAt(), turn.cancelRequested(), turn.cancelReason(),
                    terminationReason, finalOutputText,
                    errorCode, errorMessage, now, now);
            turnsById.put(turnId, updated);
            return updated;
        } finally {
            lock.unlock();
        }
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
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            TurnRecord turn = requireRunningOwned(turnId, ownership);
            advanceLeaseOnRelease(turn.sessionId(), ownership, now);

            SessionQueueState queue = queues.get(turn.sessionId());
            if (queue != null) {
                queue.quarantined = true;
                queue.quarantineReason = quarantineReason;
                if (turnId.equals(queue.activeTurnId)) {
                    queue.activeTurnId = null;
                }
                queue.updatedAt = now;
            }

            ContinuationCheckpoint terminalCp = turn.checkpoint().toBuilder()
                    .phase(ContinuationPhase.TERMINAL)
                    .activeStepInProgress(false)
                    .build();

            TurnRecord updated = copyTurn(turn, TurnStatus.FAILED, terminalCp,
                    turn.recoveryAttempts(), turn.yieldCount(),
                    null, 0L, null,
                    turn.nextAttemptAt(), turn.cancelRequested(), turn.cancelReason(),
                    RunTerminationReason.ERROR, null,
                    errorCode != null ? errorCode : "SESSION_BRANCH_DIVERGED",
                    errorMessage != null ? errorMessage : quarantineReason,
                    now, now);
            turnsById.put(turnId, updated);
            return updated;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<TurnRecord> reclaimStaleRunning(
            int maxBatchSize,
            Duration retryBackoff,
            Instant nowOverride
    ) {
        int limit = maxBatchSize <= 0 ? 50 : maxBatchSize;
        Duration delay = retryBackoff != null ? retryBackoff : Duration.ZERO;
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            List<TurnRecord> reclaimed = new ArrayList<>();
            List<TurnRecord> running = turnsById.values().stream()
                    .filter(t -> t.status() == TurnStatus.RUNNING)
                    .sorted(Comparator.comparing(t -> t.leaseHeartbeatAt() != null ? t.leaseHeartbeatAt() : t.updatedAt()))
                    .toList();

            for (TurnRecord turn : running) {
                if (reclaimed.size() >= limit) {
                    break;
                }
                if (leaseManager instanceof InMemorySessionLeaseManager im) {
                    long advanced = im.advanceFencingEpoch(
                            turn.sessionId(), null, turn.leaseFencingToken(), true, now);
                    if (advanced < 0L) {
                        continue;
                    }
                } else if (leaseManager.isLeased(turn.sessionId())) {
                    continue;
                }

                int nextRecovery = turn.recoveryAttempts() + 1;
                ContinuationCheckpoint nextCp = turn.checkpoint();
                Instant nextAttemptAt = now.plus(delay);
                if (nextRecovery >= turn.maxAttempts()) {
                    nextCp = nextCp.toBuilder()
                            .phase(ContinuationPhase.FAILURE_CLEANUP_PENDING)
                            .pendingErrorCode("RECOVERY_ATTEMPTS_EXHAUSTED")
                            .pendingErrorMessage("Turn exceeded maximum crash recovery attempts (" + turn.maxAttempts() + ")")
                            .build();
                    nextAttemptAt = now;
                }

                TurnRecord updated = copyTurn(turn, TurnStatus.QUEUED, nextCp,
                        nextRecovery, turn.yieldCount(),
                        null, 0L, null,
                        nextAttemptAt, turn.cancelRequested(), turn.cancelReason(),
                        turn.terminationReason(), turn.finalOutputText(),
                        turn.errorCode(), turn.errorMessage(), now, null);
                turnsById.put(turn.turnId(), updated);
                reclaimed.add(updated);
            }
            return List.copyOf(reclaimed);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public TurnRecord requestCancel(
            String turnId,
            String actorPrincipalId,
            String reason,
            Instant nowOverride
    ) {
        Objects.requireNonNull(turnId, "turnId");
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            TurnRecord turn = turnsById.get(turnId);
            if (turn == null) {
                throw new DurableException("TURN_NOT_FOUND", "Turn not found: " + turnId);
            }
            if (turn.status().isTerminal()) {
                return turn;
            }
            String effectiveReason = (reason == null || reason.isBlank()) ? "Cancelled by user" : reason;

            // Direct unstarted cancellation (RFC-028 §4.2, §5.3)
            if (turn.isGenuinelyUnstarted()) {
                SessionQueueState queue = queues.get(turn.sessionId());
                if (queue != null && turnId.equals(queue.activeTurnId)) {
                    queue.activeTurnId = null;
                    queue.updatedAt = now;
                }
                ContinuationCheckpoint terminalCp = turn.checkpoint().toBuilder()
                        .phase(ContinuationPhase.TERMINAL)
                        .build();
                TurnRecord cancelled = copyTurn(turn, TurnStatus.CANCELLED, terminalCp,
                        turn.recoveryAttempts(), turn.yieldCount(),
                        null, 0L, null,
                        turn.nextAttemptAt(), true, effectiveReason,
                        RunTerminationReason.ABORTED, null, null, null, now, now);
                turnsById.put(turnId, cancelled);
                return cancelled;
            }

            // If suspended waiting for approval, atomically mark approval CANCELLED if not yet decided
            if (turn.status() == TurnStatus.SUSPENDED_WAITING_APPROVAL
                    && turn.checkpoint().activeApprovalId() != null) {
                approvalStore.markCancelledIfNotDecided(
                        turn.sessionId(), turn.checkpoint().activeApprovalId(), turnId, actorPrincipalId, now);
            }

            if (turn.status() == TurnStatus.RUNNING) {
                TurnRecord flagged = copyTurn(turn, TurnStatus.RUNNING, turn.checkpoint(),
                        turn.recoveryAttempts(), turn.yieldCount(),
                        turn.ownerInstanceId(), turn.leaseFencingToken(), turn.leaseHeartbeatAt(),
                        turn.nextAttemptAt(), true, effectiveReason,
                        turn.terminationReason(), turn.finalOutputText(),
                        turn.errorCode(), turn.errorMessage(), now, null);
                turnsById.put(turnId, flagged);
                return flagged;
            }

            // SUSPENDED_* or started QUEUED -> route to CANCEL_CLEANUP_PENDING retaining active_turn_id
            ContinuationCheckpoint cleanupCp = turn.checkpoint().toBuilder()
                    .phase(ContinuationPhase.CANCEL_CLEANUP_PENDING)
                    .build();
            TurnRecord queuedCleanup = copyTurn(turn, TurnStatus.QUEUED, cleanupCp,
                    turn.recoveryAttempts(), turn.yieldCount(),
                    null, 0L, null,
                    now, true, effectiveReason,
                    turn.terminationReason(), turn.finalOutputText(),
                    turn.errorCode(), turn.errorMessage(), now, null);
            turnsById.put(turnId, queuedCleanup);
            return queuedCleanup;
        } finally {
            lock.unlock();
        }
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
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            TurnRecord turn = turnsById.get(turnId);
            if (turn == null) {
                throw new DurableException("TURN_NOT_FOUND", "Turn not found: " + turnId);
            }
            DurableApprovalRecord incoming = DurableApprovalRecord.fromDecision(
                    approvalId, turn.sessionId(), turnId, decision, actorPrincipalId, policyFingerprint, now);

            Optional<DurableApprovalRecord> existingApproval = approvalStore.getDecision(approvalId);
            if (existingApproval.isPresent()) {
                DurableApprovalRecord existing = existingApproval.get();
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

            approvalStore.recordDecision(incoming);
            ContinuationCheckpoint nextCp = turn.checkpoint().toBuilder()
                    .phase(ContinuationPhase.APPROVAL_DECISION_READY)
                    .build();
            TurnRecord resumed = copyTurn(turn, TurnStatus.QUEUED, nextCp,
                    turn.recoveryAttempts(), turn.yieldCount(),
                    null, 0L, null,
                    now, turn.cancelRequested(), turn.cancelReason(),
                    turn.terminationReason(), turn.finalOutputText(),
                    turn.errorCode(), turn.errorMessage(), now, null);
            turnsById.put(turnId, resumed);
            return resumed;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean isDurableMode(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        lock.lock();
        try {
            SessionQueueState q = queues.get(sessionId);
            return q != null && q.durableMode;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean isQuarantined(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        lock.lock();
        try {
            SessionQueueState q = queues.get(sessionId);
            return q != null && q.quarantined;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<String> getQuarantineReason(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            SessionQueueState q = queues.get(sessionId);
            return (q != null && q.quarantined) ? Optional.ofNullable(q.quarantineReason) : Optional.empty();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int purgeTerminalBefore(Instant cutoff, int maxBatchSize) {
        Objects.requireNonNull(cutoff, "cutoff");
        int limit = maxBatchSize <= 0 ? 500 : maxBatchSize;
        lock.lock();
        try {
            List<String> toDelete = new ArrayList<>();
            for (TurnRecord turn : turnsById.values()) {
                if (toDelete.size() >= limit) {
                    break;
                }
                if (!turn.status().isTerminal() || turn.completedAt() == null || !turn.completedAt().isBefore(cutoff)) {
                    continue;
                }
                SessionQueueState q = queues.get(turn.sessionId());
                if (q != null && (q.quarantined || turn.turnId().equals(q.activeTurnId))) {
                    continue;
                }
                toDelete.add(turn.turnId());
            }
            if (toDelete.isEmpty()) {
                return 0;
            }
            approvalStore.deleteByTurnIds(toDelete);
            InMemoryToolExecutionJournal journal = linkedJournal;
            if (journal != null) {
                journal.deleteByTurnIds(toDelete);
            }
            for (String turnId : toDelete) {
                TurnRecord removed = turnsById.remove(turnId);
                if (removed != null && removed.idempotencyKey() != null) {
                    Map<String, String> byKey = idempotencyIndex.get(removed.sessionId());
                    if (byKey != null) {
                        byKey.remove(removed.idempotencyKey(), turnId);
                    }
                }
            }
            return toDelete.size();
        } finally {
            lock.unlock();
        }
    }

    // --- Package-private coordination hooks for InMemoryToolExecutionJournal ---

    ReentrantLock storeLock() {
        return lock;
    }

    TurnRecord requireRunningOwnedLocked(String turnId, DurableOwnership ownership) {
        return requireRunningOwned(turnId, ownership);
    }

    TurnRecord getTurnLocked(String turnId) {
        return turnsById.get(turnId);
    }

    void putTurnLocked(TurnRecord record) {
        turnsById.put(record.turnId(), record);
    }

    static TurnRecord copyTurnStatic(
            TurnRecord src,
            TurnStatus status,
            ContinuationCheckpoint checkpoint,
            Instant nextAttemptAt,
            boolean cancelRequested,
            String cancelReason,
            Instant updatedAt
    ) {
        return copyTurn(src, status, checkpoint, src.recoveryAttempts(), src.yieldCount(),
                src.ownerInstanceId(), src.leaseFencingToken(), src.leaseHeartbeatAt(),
                nextAttemptAt, cancelRequested, cancelReason,
                src.terminationReason(), src.finalOutputText(),
                src.errorCode(), src.errorMessage(), updatedAt, src.completedAt());
    }

    private TurnRecord requireRunningOwned(String turnId, DurableOwnership ownership) {
        TurnRecord turn = turnsById.get(turnId);
        if (!matchesRunningOwnership(turn, ownership)) {
            throw new StaleTurnOwnershipException(turnId, ownership,
                    "Stale ownership for turn '" + turnId + "'");
        }
        if (leaseManager instanceof InMemorySessionLeaseManager im) {
            long currentToken = im.currentFencingToken(turn.sessionId());
            if (currentToken > ownership.leaseFencingToken()) {
                throw new StaleTurnOwnershipException(turnId, ownership,
                        "Lease fencing token advanced for session '" + turn.sessionId()
                                + "' (expected=" + ownership.leaseFencingToken() + ", current=" + currentToken + ")");
            }
        }
        return turn;
    }

    private boolean matchesRunningOwnership(TurnRecord turn, DurableOwnership ownership) {
        return turn != null
                && turn.status() == TurnStatus.RUNNING
                && Objects.equals(turn.ownerInstanceId(), ownership.ownerInstanceId())
                && turn.executionGeneration() == ownership.executionGeneration()
                && turn.leaseFencingToken() == ownership.leaseFencingToken();
    }

    private void advanceLeaseOnRelease(String sessionId, DurableOwnership ownership, Instant now) {
        if (leaseManager instanceof InMemorySessionLeaseManager im) {
            long advanced = im.advanceFencingEpoch(
                    sessionId, ownership.ownerInstanceId(), ownership.leaseFencingToken(), false, now);
            if (advanced < 0L) {
                throw new StaleTurnOwnershipException(sessionId, ownership,
                        "Lease ownership lost prior to release for session '" + sessionId + "'");
            }
        }
    }

    private Instant resolveNow(Instant nowOverride) {
        return nowOverride != null ? nowOverride : clock.instant();
    }

    private static TurnRecord withHeartbeat(TurnRecord src, Instant heartbeatAt) {
        return copyTurn(src, src.status(), src.checkpoint(),
                src.recoveryAttempts(), src.yieldCount(),
                src.ownerInstanceId(), src.leaseFencingToken(), heartbeatAt,
                src.nextAttemptAt(), src.cancelRequested(), src.cancelReason(),
                src.terminationReason(), src.finalOutputText(),
                src.errorCode(), src.errorMessage(), heartbeatAt, src.completedAt());
    }

    private static TurnRecord copyTurn(
            TurnRecord src,
            TurnStatus status,
            ContinuationCheckpoint checkpoint,
            int recoveryAttempts,
            int yieldCount,
            String ownerInstanceId,
            long leaseFencingToken,
            Instant leaseHeartbeatAt,
            Instant nextAttemptAt,
            boolean cancelRequested,
            String cancelReason,
            RunTerminationReason terminationReason,
            String finalOutputText,
            String errorCode,
            String errorMessage,
            Instant updatedAt,
            Instant completedAt
    ) {
        return new TurnRecord(
                src.turnId(),
                src.sessionId(),
                src.seqNo(),
                src.tenantId(),
                src.principalId(),
                src.idempotencyKey(),
                src.payloadDigest(),
                status,
                checkpoint,
                src.inputJson(),
                src.source(),
                src.modelId(),
                src.providerId(),
                src.profileId(),
                src.metadata(),
                src.executionGeneration(),
                recoveryAttempts,
                src.maxAttempts(),
                yieldCount,
                src.maxYields(),
                ownerInstanceId,
                leaseFencingToken,
                leaseHeartbeatAt,
                nextAttemptAt,
                cancelRequested,
                cancelReason,
                terminationReason,
                finalOutputText,
                errorCode,
                errorMessage,
                src.createdAt(),
                updatedAt,
                src.startedAt(),
                completedAt
        );
    }

    private static final class SessionQueueState {
        final String sessionId;
        String activeTurnId;
        long nextSeqNo;
        boolean durableMode;
        boolean quarantined;
        String quarantineReason;
        Instant updatedAt;

        SessionQueueState(
                String sessionId,
                String activeTurnId,
                long nextSeqNo,
                boolean durableMode,
                boolean quarantined,
                String quarantineReason,
                Instant updatedAt
        ) {
            this.sessionId = sessionId;
            this.activeTurnId = activeTurnId;
            this.nextSeqNo = nextSeqNo;
            this.durableMode = durableMode;
            this.quarantined = quarantined;
            this.quarantineReason = quarantineReason;
            this.updatedAt = updatedAt;
        }
    }
}
