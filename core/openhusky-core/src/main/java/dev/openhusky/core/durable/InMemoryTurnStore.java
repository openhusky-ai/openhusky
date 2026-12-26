package dev.openhusky.core.durable;

import dev.openhusky.core.cluster.InMemoryRunControlPlane;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.cluster.SessionBusyException;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionHeader;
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
import java.util.UUID;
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
    private final Map<String, InteractionRecord> interactionsById = new LinkedHashMap<>();
    private final Map<ToolInvocationId, String> interactionIdByInvocation = new HashMap<>();
    private volatile InMemoryRunControlPlane controlPlane;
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

    Clock clock() {
        return clock;
    }

    void attachControlPlane(InMemoryRunControlPlane controlPlane) {
        this.controlPlane = controlPlane;
    }

    private boolean interactionJournalBound;

    synchronized void bindInteractionJournal(ToolExecutionJournal journal) {
        if (linkedJournal != journal) throw new IllegalStateException("Share one journal with the in-memory turn store");
        interactionJournalBound = true;
    }

    synchronized void attachJournal(InMemoryToolExecutionJournal journal) {
        if (interactionJournalBound && linkedJournal != journal) {
            throw new IllegalStateException("Cannot replace the interaction journal of a live store");
        }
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
            SessionAccessPolicy accessPolicy,
            TurnSubmission submission,
            TurnQuotas quotas,
            Instant nowOverride
    ) {
        Objects.requireNonNull(principal, "principal");
        Objects.requireNonNull(submission, "submission");
        SessionAccessPolicy effectivePolicy = accessPolicy != null ? accessPolicy : SessionAccessPolicy.TENANT_ISOLATED;
        TurnQuotas effectiveQuotas = quotas != null ? quotas : TurnQuotas.unlimited();
        Instant now = resolveNow(nowOverride);
        String sessionId = submission.sessionId();
        String inputJson = submission.encodeInputJson();
        String payloadDigest = submission.computePayloadDigest();

        lock.lock();
        try {
            SessionQueueState queue = queues.get(sessionId);
            if (queue == null) {
                Optional<SessionHeader> existingHeader = sessionStore != null
                        ? sessionStore.getHeader(sessionId) : Optional.empty();
                if (existingHeader.isPresent() && !effectivePolicy.permits(existingHeader.get(), principal)) {
                    throw new SessionAccessDeniedException(sessionId, effectivePolicy);
                }
                boolean busy = leaseManager instanceof InMemorySessionLeaseManager memory
                        ? memory.advanceFencingEpoch(sessionId, null, 0L, true, now) < 0L
                        : leaseManager.isLeased(sessionId);
                if (busy) {
                    throw new SessionBusyException(sessionId, "durable-adopt",
                            "Session '" + sessionId + "' currently holds an active inline lease");
                }
                DurableSessionAdoptionGuard.verifySafeForDurableAdoption(sessionStore, sessionId);
                String ownerTenantId = existingHeader.isPresent()
                        ? existingHeader.get().tenantId() : principal.tenantId();
                String ownerPrincipalId = existingHeader.isPresent()
                        ? existingHeader.get().principalId() : principal.id();
                queue = new SessionQueueState(
                        sessionId, null, 1L, true, false, null, ownerTenantId, ownerPrincipalId, now);
            } else {
                if (queue.ownerPrincipalId != null || queue.ownerTenantId != null) {
                    Principal owner = Principal.of(queue.ownerPrincipalId, queue.ownerTenantId);
                    if (!effectivePolicy.permits(owner, principal)) {
                        throw new SessionAccessDeniedException(sessionId, effectivePolicy);
                    }
                }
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
                            Principal existingOwner = Principal.of(existing.principalId(), existing.tenantId());
                            if (!effectivePolicy.permits(existingOwner, principal)) {
                                throw new SessionAccessDeniedException(sessionId, effectivePolicy);
                            }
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
            queues.put(sessionId, queue);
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
    public TurnStoreMetrics queryMetrics(Instant now) {
        lock.lock();
        try {
            long unknown = 0, approvals = 0, interactions = 0, cleanup = 0;
            Instant oldest = null;
            for (TurnRecord turn : turnsById.values()) {
                if (turn.status().isTerminal()) {
                    continue;
                }
                if (turn.status().isSuspended()) {
                    if (turn.status() == TurnStatus.SUSPENDED_UNKNOWN_EFFECT) {
                        unknown++;
                    } else if (turn.status() == TurnStatus.SUSPENDED_WAITING_INTERACTION) {
                        interactions++;
                    } else {
                        approvals++;
                    }
                    if (oldest == null || turn.nextAttemptAt().isBefore(oldest)) {
                        oldest = turn.nextAttemptAt();
                    }
                }
                if (turn.continuationPhase() == ContinuationPhase.CANCEL_CLEANUP_PENDING
                        || turn.continuationPhase() == ContinuationPhase.FAILURE_CLEANUP_PENDING) {
                    cleanup++;
                }
            }
            return TurnStoreMetrics.of(unknown, approvals, cleanup, interactions, oldest, resolveNow(now));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<TurnRecord> findActiveTurn(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            SessionQueueState q = queues.get(sessionId);
            if (q != null && q.activeTurnId != null) {
                TurnRecord active = turnsById.get(q.activeTurnId);
                if (active != null && active.status().isActive()) {
                    return Optional.of(active);
                }
            }
            TurnRecord earliest = null;
            for (TurnRecord t : turnsById.values()) {
                if (sessionId.equals(t.sessionId()) && t.status().isActive()) {
                    if (earliest == null || t.seqNo() < earliest.seqNo()) {
                        earliest = t;
                    }
                }
            }
            return Optional.ofNullable(earliest);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<Principal> getSessionOwner(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            SessionQueueState q = queues.get(sessionId);
            if (q == null || (q.ownerPrincipalId == null && q.ownerTenantId == null)) {
                return Optional.empty();
            }
            return Optional.of(Principal.of(q.ownerPrincipalId, q.ownerTenantId));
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
                        candidate.completedAt(),
                        candidate.executionIncarnation()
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
            TurnRecord turn = requireRunningOwned(turnId, ownership);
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
            if (turn.cancelRequested()) {
                return queueCancellation(turn, checkpoint, now);
            }
            TurnRecord updated = copyTurn(turn, suspendedStatus, checkpoint,
                    turn.recoveryAttempts(), turn.yieldCount(),
                    null, 0L, null,
                    now, turn.cancelRequested(), turn.cancelReason(),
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
            if (turn.cancelRequested()) {
                return queueCancellation(turn, checkpoint, now);
            }

            int nextYield = turn.yieldCount();
            int nextRecovery = turn.recoveryAttempts();
            ContinuationCheckpoint nextCp = checkpoint;
            Instant nextAttemptAt = now;

            boolean alreadyInCleanup = checkpoint.phase() == ContinuationPhase.CANCEL_CLEANUP_PENDING
                    || checkpoint.phase() == ContinuationPhase.FAILURE_CLEANUP_PENDING;
            if (turn.yieldCount() < turn.maxYields()) {
                nextYield = turn.yieldCount() + 1;
            } else {
                nextRecovery = turn.recoveryAttempts() + 1;
                if (!alreadyInCleanup && nextRecovery >= turn.maxAttempts()) {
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
            if (turn.cancelRequested() && checkpoint.phase() != ContinuationPhase.CANCEL_CLEANUP_PENDING) {
                return queueCancellation(turn, checkpoint, now);
            }

            int nextRecovery = turn.recoveryAttempts() + 1;
            ContinuationCheckpoint nextCp = checkpoint;
            Instant nextAttemptAt = now.plus(delay);
            boolean alreadyInCleanup = checkpoint.phase() == ContinuationPhase.CANCEL_CLEANUP_PENDING
                    || checkpoint.phase() == ContinuationPhase.FAILURE_CLEANUP_PENDING;
            if (!alreadyInCleanup && nextRecovery >= turn.maxAttempts()) {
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
            if (turn.cancelRequested() && terminalStatus != TurnStatus.CANCELLED) {
                return queueCancellation(turn, checkpoint, now);
            }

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
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            TurnRecord turn = requireRunningOwned(turnId, ownership);
            advanceLeaseOnRelease(turn.sessionId(), ownership, now);
            return applyQuarantineLocked(turn, checkpoint != null ? checkpoint : turn.checkpoint(),
                    quarantineReason, errorCode, errorMessage, now);
        } finally {
            lock.unlock();
        }
    }

    private TurnRecord applyQuarantineLocked(
            TurnRecord turn,
            ContinuationCheckpoint sourceCp,
            String quarantineReason,
            String errorCode,
            String errorMessage,
            Instant now
    ) {
        SessionQueueState queue = queues.get(turn.sessionId());
        if (queue != null) {
            queue.quarantined = true;
            queue.quarantineReason = quarantineReason;
            queue.updatedAt = now;
        }

        ContinuationCheckpoint terminalCp = sourceCp.toBuilder()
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
        turnsById.put(turn.turnId(), updated);
        return updated;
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
                if (!turn.turnId().equals(queues.get(turn.sessionId()).activeTurnId)) {
                    continue;
                }
                if (leaseManager instanceof InMemorySessionLeaseManager im) {
                    long token = im.currentFencingToken(turn.sessionId());
                    if (token < turn.leaseFencingToken()) {
                        continue;
                    }
                    long advanced = im.advanceFencingEpoch(turn.sessionId(), null, token, true, now);
                    if (advanced < 0L) {
                        continue;
                    }
                } else if (leaseManager.isLeased(turn.sessionId())) {
                    continue;
                }

                ContinuationCheckpoint currentCp = turn.checkpoint();
                boolean alreadyInCleanup = currentCp.phase() == ContinuationPhase.CANCEL_CLEANUP_PENDING
                        || currentCp.phase() == ContinuationPhase.FAILURE_CLEANUP_PENDING;
                if (alreadyInCleanup) {
                    int nextCleanupAttempts = currentCp.cleanupAttempts() + 1;
                    ContinuationPhase cleanupPhase = turn.cancelRequested()
                            ? ContinuationPhase.CANCEL_CLEANUP_PENDING
                            : currentCp.phase();
                    if (nextCleanupAttempts >= effectiveMaxCleanup) {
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
                        reclaimed.add(applyQuarantineLocked(turn, exhaustedCp, qReason,
                                "CLEANUP_FAILED_QUARANTINED", errMsg, now));
                        continue;
                    }
                    ContinuationCheckpoint nextCp = currentCp.toBuilder()
                            .phase(cleanupPhase)
                            .cleanupAttempts(nextCleanupAttempts)
                            .build();
                    boolean switchingToCancelCleanup = currentCp.phase() != ContinuationPhase.CANCEL_CLEANUP_PENDING
                            && cleanupPhase == ContinuationPhase.CANCEL_CLEANUP_PENDING;
                    Instant nextAttemptAt = switchingToCancelCleanup ? now : now.plus(delay);
                    TurnRecord updated = copyTurn(turn, TurnStatus.QUEUED, nextCp,
                            turn.recoveryAttempts(), turn.yieldCount(),
                            null, 0L, null,
                            nextAttemptAt, turn.cancelRequested(), turn.cancelReason(),
                            turn.terminationReason(), turn.finalOutputText(),
                            turn.errorCode(), turn.errorMessage(), now, null);
                    turnsById.put(turn.turnId(), updated);
                    reclaimed.add(updated);
                    continue;
                }

                if (turn.cancelRequested()) {
                    reclaimed.add(queueCancellation(turn, currentCp, now));
                    continue;
                }
                int nextRecovery = turn.recoveryAttempts() + 1;
                ContinuationCheckpoint nextCp = currentCp;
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

    private TurnRecord queueCancellation(TurnRecord turn, ContinuationCheckpoint checkpoint, Instant now) {
        var cleanup = checkpoint.toBuilder().phase(ContinuationPhase.CANCEL_CLEANUP_PENDING).build();
        TurnRecord queued = copyTurn(turn, TurnStatus.QUEUED, cleanup, turn.recoveryAttempts(), turn.yieldCount(),
                null, 0L, null, now, true, turn.cancelReason(), turn.terminationReason(), turn.finalOutputText(),
                turn.errorCode(), turn.errorMessage(), now, null);
        turnsById.put(turn.turnId(), queued);
        return queued;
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
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            TurnRecord turn = turnsById.get(turnId);
            if (turn == null) {
                throw new DurableException("TURN_NOT_FOUND", "Turn not found: " + turnId);
            }
            if (!turn.executionIncarnation().equals(expectedIncarnation)) {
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

            // RFC-033 §5.2: Atomically close any OPEN interaction row for this turn/incarnation on cancel
            cancelOpenInteractionsLocked(turnId, turn.executionIncarnation(), actorPrincipalId, now);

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
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            TurnRecord turn = turnsById.get(turnId);
            if (turn == null) {
                throw new DurableException("TURN_NOT_FOUND", "Turn not found: " + turnId);
            }
            if (!turn.executionIncarnation().equals(expectedIncarnation)) {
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
    public List<PurgedTurn> purgeTerminalTurns(Instant cutoff, int maxBatchSize) {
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
                return List.of();
            }
            List<PurgedTurn> purged = new ArrayList<>(toDelete.size());
            approvalStore.deleteByTurnIds(toDelete);
            InMemoryToolExecutionJournal journal = linkedJournal;
            if (journal != null) {
                journal.deleteByTurnIds(toDelete);
            }
            for (String turnId : toDelete) {
                TurnRecord removed = turnsById.remove(turnId);
                purged.add(new PurgedTurn(turnId, removed.executionIncarnation()));
                deleteInteractionsForTurnLocked(turnId, removed.executionIncarnation());
                if (controlPlane != null) {
                    controlPlane.purgeTargeted(removed.sessionId(), turnId, removed.executionIncarnation());
                }
                if (removed.idempotencyKey() != null) {
                    Map<String, String> byKey = idempotencyIndex.get(removed.sessionId());
                    if (byKey != null) {
                        byKey.remove(removed.idempotencyKey(), turnId);
                    }
                }
            }
            return purged;
        } finally {
            lock.unlock();
        }
    }

    // =========================================================================
    // RFC-033 Resumable Interactions (In-Memory Parity with JdbcTurnStore)
    // =========================================================================

    @Override
    public Instant interactionNow(Instant override) {
        return resolveNow(override);
    }

    @Override
    public void deferInteractionDispatch(String id, Instant nowOverride) {
        lock.lock();
        try {
            Instant now = resolveNow(nowOverride);
            InteractionRecord row = interactionsById.get(id);
            if (row == null || !row.state().isOpen() || row.nextDispatchAt() == null
                    || row.nextDispatchAt().isAfter(now) || (row.claimUntil() != null && row.claimUntil().isAfter(now))) return;
            interactionsById.put(id, new InteractionRecord(id, row.turnId(), row.executionIncarnation(),
                    row.assistantMessageEntryId(), row.toolCallId(), row.kind(), row.version(),
                    row.planJson(), row.adapterId(), row.policyFingerprint(), row.activeProfileId(),
                    row.state(), row.dispatchState(), now.plusSeconds(5), row.attempts(), null, null,
                    row.actorId(), row.requestId(), row.payloadDigest(), row.resultJson(), row.reasonCode(),
                    row.createdAt(), row.expiresAt(), row.resolvedAt()));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean supportsInteractions() {
        return true;
    }

    @Override
    public TurnRecord parkInteraction(
            String turnId,
            DurableOwnership ownership,
            ContinuationCheckpoint checkpoint,
            InteractionParkSpec spec,
            Instant nowOverride
    ) {
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(ownership, "ownership");
        Objects.requireNonNull(checkpoint, "checkpoint");
        Objects.requireNonNull(spec, "spec");
        if (!turnId.equals(spec.invocationId().turnId())) {
            throw new IllegalArgumentException("spec.invocationId.turnId must match turnId");
        }
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            TurnRecord turn = requireRunningOwned(turnId, ownership);
            if (turn.cancelRequested()) {
                advanceLeaseOnRelease(turn.sessionId(), ownership, now);
                ContinuationCheckpoint cleanupCp = checkpoint.toBuilder()
                        .phase(ContinuationPhase.CANCEL_CLEANUP_PENDING)
                        .build();
                TurnRecord cancelling = copyTurn(turn, TurnStatus.QUEUED, cleanupCp,
                        turn.recoveryAttempts(), turn.yieldCount(),
                        null, 0L, null,
                        now, true, turn.cancelReason(),
                        turn.terminationReason(), turn.finalOutputText(),
                        turn.errorCode(), turn.errorMessage(), now, null);
                turnsById.put(turnId, cancelling);
                return cancelling;
            }
            if (interactionsById.containsKey(spec.interactionId())) {
                throw new DurableSessionConflictException(turn.sessionId(),
                        "Duplicate interactionId: " + spec.interactionId());
            }
            String existingIdForInv = interactionIdByInvocation.get(spec.invocationId());
            if (existingIdForInv != null) {
                throw new DurableSessionConflictException(turn.sessionId(),
                        "Interaction already exists for invocation " + spec.invocationId());
            }
            InMemoryToolExecutionJournal journal = linkedJournal;
            if (journal == null) throw new IllegalStateException("Interaction requires a linked tool journal");
            journal.insertWaitingLocked(turn.sessionId(), ownership, spec, now);
            InteractionDispatchState dispatchState =
                    spec.kind() == dev.openhusky.core.interaction.InteractionKind.EXTERNAL
                            ? InteractionDispatchState.READY
                            : InteractionDispatchState.NONE;
            Instant nextDispatchAt =
                    spec.kind() == dev.openhusky.core.interaction.InteractionKind.EXTERNAL ? now : null;
            InteractionRecord row = new InteractionRecord(
                    spec.interactionId(),
                    turnId,
                    turn.executionIncarnation(),
                    spec.invocationId().assistantMessageEntryId(),
                    spec.invocationId().toolCallId(),
                    spec.kind(),
                    1,
                    spec.planJson(),
                    spec.adapterId(),
                    spec.policyFingerprint(),
                    spec.activeProfileId(),
                    InteractionState.OPEN,
                    dispatchState,
                    nextDispatchAt,
                    0,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    now,
                    spec.expiresAt(),
                    null
            );
            interactionsById.put(row.interactionId(), row);
            interactionIdByInvocation.put(spec.invocationId(), row.interactionId());

            advanceLeaseOnRelease(turn.sessionId(), ownership, now);
            ContinuationCheckpoint parkedCp = checkpoint.toBuilder()
                    .phase(ContinuationPhase.EXECUTE_TOOLS_PENDING)
                    .activeAssistantEntryId(spec.invocationId().assistantMessageEntryId())
                    .activeApprovalId(null)
                    .unknownToolCallId(null)
                    .build();
            TurnRecord suspended = copyTurn(turn, TurnStatus.SUSPENDED_WAITING_INTERACTION, parkedCp,
                    turn.recoveryAttempts(), turn.yieldCount(),
                    null, 0L, null,
                    now, turn.cancelRequested(), turn.cancelReason(),
                    turn.terminationReason(), turn.finalOutputText(),
                    turn.errorCode(), turn.errorMessage(), now, null);
            turnsById.put(turnId, suspended);
            return suspended;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<InteractionRecord> getInteraction(String interactionId) {
        if (interactionId == null || interactionId.isBlank()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            return Optional.ofNullable(interactionsById.get(interactionId));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<InteractionRecord> findOpenInteraction(String turnId, String expectedIncarnation) {
        if (turnId == null || turnId.isBlank()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            for (InteractionRecord row : interactionsById.values()) {
                if (turnId.equals(row.turnId())
                        && (expectedIncarnation == null || expectedIncarnation.equals(row.executionIncarnation()))
                        && row.state() == InteractionState.OPEN) {
                    return Optional.of(row);
                }
            }
            return Optional.empty();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<InteractionRecord> findInteractionByInvocation(ToolInvocationId invocationId) {
        if (invocationId == null) {
            return Optional.empty();
        }
        lock.lock();
        try {
            String id = interactionIdByInvocation.get(invocationId);
            return id == null ? Optional.empty() : Optional.ofNullable(interactionsById.get(id));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public InteractionSubmitResult submitInteractionResultAndResume(
            String turnId,
            String expectedIncarnation,
            String interactionId,
            dev.openhusky.core.interaction.InteractionKind expectedKind,
            String actorId,
            String requestId,
            String payloadDigest,
            String resultJson,
            Instant nowOverride
    ) {
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(expectedIncarnation, "expectedIncarnation");
        Objects.requireNonNull(interactionId, "interactionId");
        Objects.requireNonNull(expectedKind, "expectedKind");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(payloadDigest, "payloadDigest");
        Objects.requireNonNull(resultJson, "resultJson");
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            TurnRecord turn = turnsById.get(turnId);
            if (turn == null || !expectedIncarnation.equals(turn.executionIncarnation())) {
                throw new DurableException(dev.openhusky.core.interaction.InteractionErrorCodes.NOT_FOUND,
                        "Interaction not found");
            }
            InteractionRecord row = interactionsById.get(interactionId);
            if (row == null
                    || !turnId.equals(row.turnId())
                    || !expectedIncarnation.equals(row.executionIncarnation())
                    || row.kind() != expectedKind) {
                throw new DurableException(dev.openhusky.core.interaction.InteractionErrorCodes.NOT_FOUND,
                        "Interaction not found");
            }

            // Idempotent receipt check applies even if queue head moved on or turn is terminal (RFC-033 §6.1)
            if (row.state() == InteractionState.ANSWERED && row.requestId() != null) {
                if (Objects.equals(actorId, row.actorId())
                        && Objects.equals(requestId, row.requestId())
                        && Objects.equals(payloadDigest, row.payloadDigest())) {
                    return new InteractionSubmitResult(row.toReceipt(), true, turn);
                }
                throw new DurableException(dev.openhusky.core.interaction.InteractionErrorCodes.CONFLICT,
                        "Interaction already answered with a different request");
            }
            if (row.state() == InteractionState.EXPIRED) {
                throw new DurableException(dev.openhusky.core.interaction.InteractionErrorCodes.EXPIRED,
                        "Interaction has expired");
            }
            if (row.state() != InteractionState.OPEN) {
                throw new DurableException(dev.openhusky.core.interaction.InteractionErrorCodes.CONFLICT,
                        "Interaction is no longer open (state=" + row.state() + ")");
            }
            if (row.isExpired(now)) {
                expireRowLocked(row, turn, now);
                throw new DurableException(dev.openhusky.core.interaction.InteractionErrorCodes.EXPIRED,
                        "Interaction has expired");
            }
            SessionQueueState queue = queues.get(turn.sessionId());
            if (turn.status() != TurnStatus.SUSPENDED_WAITING_INTERACTION
                    || turn.cancelRequested()
                    || queue == null
                    || !turnId.equals(queue.activeTurnId)) {
                throw new DurableException(dev.openhusky.core.interaction.InteractionErrorCodes.CONFLICT,
                        "Turn is no longer awaiting this interaction");
            }
            if (row.kind() == dev.openhusky.core.interaction.InteractionKind.EXTERNAL
                    && !row.dispatchState().allowsCallback()) {
                throw new DurableException(dev.openhusky.core.interaction.InteractionErrorCodes.CONFLICT,
                        "External interaction has not been dispatched yet");
            }

            InteractionRecord answered = new InteractionRecord(
                    row.interactionId(), row.turnId(), row.executionIncarnation(),
                    row.assistantMessageEntryId(), row.toolCallId(), row.kind(), row.version(),
                    row.planJson(), row.adapterId(), row.policyFingerprint(), row.activeProfileId(),
                    InteractionState.ANSWERED, row.dispatchState(),
                    null, row.attempts(), null, null,
                    actorId, requestId, payloadDigest, resultJson, "ANSWERED",
                    row.createdAt(), row.expiresAt(), now
            );
            interactionsById.put(interactionId, answered);

            TurnRecord resumed = copyTurn(turn, TurnStatus.QUEUED,
                    turn.checkpoint().toBuilder().phase(ContinuationPhase.EXECUTE_TOOLS_PENDING).build(),
                    turn.recoveryAttempts(), turn.yieldCount(),
                    null, 0L, null,
                    now, turn.cancelRequested(), turn.cancelReason(),
                    turn.terminationReason(), turn.finalOutputText(),
                    turn.errorCode(), turn.errorMessage(), now, null);
            turnsById.put(turnId, resumed);
            return new InteractionSubmitResult(answered.toReceipt(), false, resumed);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<InteractionRecord> expireDueInteractions(int maxBatchSize, Instant nowOverride) {
        int limit = maxBatchSize <= 0 ? 32 : maxBatchSize;
        Instant now = resolveNow(nowOverride);
        lock.lock();
        try {
            List<InteractionRecord> candidates = interactionsById.values().stream()
                    .filter(r -> r.state() == InteractionState.OPEN && r.isExpired(now))
                    .sorted(Comparator.comparing(InteractionRecord::expiresAt)
                            .thenComparing(InteractionRecord::interactionId))
                    .limit(limit)
                    .toList();
            List<InteractionRecord> updated = new ArrayList<>(candidates.size());
            for (InteractionRecord row : candidates) {
                TurnRecord turn = turnsById.get(row.turnId());
                if (turn != null && row.executionIncarnation().equals(turn.executionIncarnation())) {
                    updated.add(expireRowLocked(row, turn, now));
                }
            }
            return List.copyOf(updated);
        } finally {
            lock.unlock();
        }
    }

    private InteractionRecord expireRowLocked(InteractionRecord row, TurnRecord turn, Instant now) {
        boolean uncertain = row.kind() == dev.openhusky.core.interaction.InteractionKind.EXTERNAL
                && row.hasAttemptedDispatch();
        InteractionState nextState = uncertain ? InteractionState.UNCERTAIN : InteractionState.EXPIRED;
        String reasonCode = uncertain ? "DISPATCH_EXPIRED_UNCERTAIN" : dev.openhusky.core.interaction.InteractionErrorCodes.TIMEOUT;
        InteractionRecord resolved = new InteractionRecord(
                row.interactionId(), row.turnId(), row.executionIncarnation(),
                row.assistantMessageEntryId(), row.toolCallId(), row.kind(), row.version(),
                row.planJson(), row.adapterId(), row.policyFingerprint(), row.activeProfileId(),
                nextState, row.dispatchState(),
                null, row.attempts(), null, null,
                row.actorId(), row.requestId(), row.payloadDigest(), row.resultJson(), reasonCode,
                row.createdAt(), row.expiresAt(), now
        );
        interactionsById.put(row.interactionId(), resolved);
        if (turn.status() == TurnStatus.SUSPENDED_WAITING_INTERACTION && !turn.cancelRequested()) {
            TurnRecord woken = copyTurn(turn, TurnStatus.QUEUED,
                    turn.checkpoint().toBuilder().phase(ContinuationPhase.EXECUTE_TOOLS_PENDING).build(),
                    turn.recoveryAttempts(), turn.yieldCount(),
                    null, 0L, null,
                    now, turn.cancelRequested(), turn.cancelReason(),
                    turn.terminationReason(), turn.finalOutputText(),
                    turn.errorCode(), turn.errorMessage(), now, null);
            turnsById.put(turn.turnId(), woken);
        }
        return resolved;
    }

    @Override
    public List<String> listDueDispatchCandidateIds(int maxBatchSize, int maxAttempts, Instant nowOverride) {
        int limit = maxBatchSize <= 0 ? 32 : maxBatchSize;
        Instant now = resolveNow(nowOverride);
        lock.lock();
        try {
            return interactionsById.values().stream()
                    .filter(r -> r.kind() == dev.openhusky.core.interaction.InteractionKind.EXTERNAL)
                    .filter(r -> r.state() == InteractionState.OPEN)
                    .filter(r -> !r.isExpired(now))
                    .filter(r -> r.dispatchState() == InteractionDispatchState.READY
                            || r.dispatchState() == InteractionDispatchState.SENDING)
                    .filter(r -> r.attempts() < maxAttempts)
                    .filter(r -> r.nextDispatchAt() != null && !r.nextDispatchAt().isAfter(now))
                    .filter(r -> r.claimUntil() == null || !r.claimUntil().isAfter(now))
                    .sorted(Comparator.comparing(InteractionRecord::nextDispatchAt)
                            .thenComparing(InteractionRecord::interactionId))
                    .limit(limit)
                    .map(InteractionRecord::interactionId)
                    .toList();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<InteractionDispatchClaim> claimInteractionDispatch(
            String interactionId,
            int maxAttempts,
            Duration claimTtl,
            Instant nowOverride
    ) {
        Objects.requireNonNull(interactionId, "interactionId");
        Objects.requireNonNull(claimTtl, "claimTtl");
        Instant now = resolveNow(nowOverride);
        lock.lock();
        try {
            InteractionRecord row = interactionsById.get(interactionId);
            if (row == null
                    || row.kind() != dev.openhusky.core.interaction.InteractionKind.EXTERNAL
                    || row.state() != InteractionState.OPEN
                    || row.isExpired(now)
                    || (row.dispatchState() != InteractionDispatchState.READY
                            && row.dispatchState() != InteractionDispatchState.SENDING)
                    || row.attempts() >= maxAttempts
                    || row.nextDispatchAt() == null
                    || row.nextDispatchAt().isAfter(now)
                    || (row.claimUntil() != null && row.claimUntil().isAfter(now))) {
                return Optional.empty();
            }
            TurnRecord turn = turnsById.get(row.turnId());
            if (turn == null
                    || !row.executionIncarnation().equals(turn.executionIncarnation())
                    || turn.cancelRequested()
                    || turn.status() != TurnStatus.SUSPENDED_WAITING_INTERACTION) {
                return Optional.empty();
            }
            int nextAttempts = row.attempts() + 1;
            boolean finalAttempt = nextAttempts >= maxAttempts;
            String claimToken = UUID.randomUUID().toString();
            Instant claimUntil = now.plus(claimTtl);
            Instant nextDispatchAt = finalAttempt ? null : claimUntil;

            InteractionRecord claimedRow = new InteractionRecord(
                    row.interactionId(), row.turnId(), row.executionIncarnation(),
                    row.assistantMessageEntryId(), row.toolCallId(), row.kind(), row.version(),
                    row.planJson(), row.adapterId(), row.policyFingerprint(), row.activeProfileId(),
                    row.state(), InteractionDispatchState.SENDING,
                    nextDispatchAt, nextAttempts, claimToken, claimUntil,
                    row.actorId(), row.requestId(), row.payloadDigest(), row.resultJson(), row.reasonCode(),
                    row.createdAt(), row.expiresAt(), row.resolvedAt()
            );
            interactionsById.put(interactionId, claimedRow);
            String idemKey = row.invocationId().durableIdempotencyKey(turn.sessionId());
            return Optional.of(new InteractionDispatchClaim(
                    claimedRow, turn.sessionId(), turn.tenantId(), turn.principalId(),
                    idemKey, claimToken, claimUntil, nextAttempts, finalAttempt));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean recordDispatchAccepted(String interactionId, String claimToken, Instant nowOverride) {
        Objects.requireNonNull(interactionId, "interactionId");
        Objects.requireNonNull(claimToken, "claimToken");
        Instant now = resolveNow(nowOverride);
        lock.lock();
        try {
            InteractionRecord row = interactionsById.get(interactionId);
            if (!matchesActiveClaim(row, claimToken, now)) {
                return false;
            }
            InteractionRecord updated = new InteractionRecord(
                    row.interactionId(), row.turnId(), row.executionIncarnation(),
                    row.assistantMessageEntryId(), row.toolCallId(), row.kind(), row.version(),
                    row.planJson(), row.adapterId(), row.policyFingerprint(), row.activeProfileId(),
                    row.state(), InteractionDispatchState.ACCEPTED,
                    null, row.attempts(), null, null,
                    row.actorId(), row.requestId(), row.payloadDigest(), row.resultJson(), row.reasonCode(),
                    row.createdAt(), row.expiresAt(), row.resolvedAt()
            );
            interactionsById.put(interactionId, updated);
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean recordDispatchRejected(
            String interactionId,
            String claimToken,
            String reasonCode,
            String errorResultJson,
            Instant nowOverride
    ) {
        Objects.requireNonNull(interactionId, "interactionId");
        Objects.requireNonNull(claimToken, "claimToken");
        Instant now = resolveNow(nowOverride);
        lock.lock();
        try {
            InteractionRecord row = interactionsById.get(interactionId);
            if (!matchesActiveClaim(row, claimToken, now)) {
                return false;
            }
            InteractionRecord updated = new InteractionRecord(
                    row.interactionId(), row.turnId(), row.executionIncarnation(),
                    row.assistantMessageEntryId(), row.toolCallId(), row.kind(), row.version(),
                    row.planJson(), row.adapterId(), row.policyFingerprint(), row.activeProfileId(),
                    InteractionState.FAILED, row.dispatchState(),
                    null, row.attempts(), null, null,
                    row.actorId(), row.requestId(), row.payloadDigest(), errorResultJson, reasonCode,
                    row.createdAt(), row.expiresAt(), now
            );
            interactionsById.put(interactionId, updated);
            wakeSuspendedTurnLocked(row, now);
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean recordDispatchUncertain(
            String interactionId,
            String claimToken,
            String reasonCode,
            Duration retryDelay,
            Instant nowOverride
    ) {
        Objects.requireNonNull(interactionId, "interactionId");
        Objects.requireNonNull(claimToken, "claimToken");
        Instant now = resolveNow(nowOverride);
        lock.lock();
        try {
            InteractionRecord row = interactionsById.get(interactionId);
            if (!matchesActiveClaim(row, claimToken, now)) {
                return false;
            }
            Instant nextDispatchAt = (row.nextDispatchAt() != null && retryDelay != null)
                    ? now.plus(retryDelay)
                    : null;
            InteractionRecord updated = new InteractionRecord(
                    row.interactionId(), row.turnId(), row.executionIncarnation(),
                    row.assistantMessageEntryId(), row.toolCallId(), row.kind(), row.version(),
                    row.planJson(), row.adapterId(), row.policyFingerprint(), row.activeProfileId(),
                    row.state(), InteractionDispatchState.SENDING,
                    nextDispatchAt, row.attempts(), null, null,
                    row.actorId(), row.requestId(), row.payloadDigest(), row.resultJson(), reasonCode,
                    row.createdAt(), row.expiresAt(), row.resolvedAt()
            );
            interactionsById.put(interactionId, updated);
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean revokeInteractionDispatch(
            String interactionId,
            String reasonCode,
            String errorResultJson,
            Instant nowOverride
    ) {
        Objects.requireNonNull(interactionId, "interactionId");
        Instant now = resolveNow(nowOverride);
        lock.lock();
        try {
            InteractionRecord row = interactionsById.get(interactionId);
            if (row == null || row.state() != InteractionState.OPEN) {
                return false;
            }
            if (!row.hasAttemptedDispatch()) {
                InteractionRecord failed = new InteractionRecord(
                        row.interactionId(), row.turnId(), row.executionIncarnation(),
                        row.assistantMessageEntryId(), row.toolCallId(), row.kind(), row.version(),
                        row.planJson(), row.adapterId(), row.policyFingerprint(), row.activeProfileId(),
                        InteractionState.FAILED, row.dispatchState(),
                        null, row.attempts(), null, null,
                        row.actorId(), row.requestId(), row.payloadDigest(), errorResultJson, reasonCode,
                        row.createdAt(), row.expiresAt(), now
                );
                interactionsById.put(interactionId, failed);
                wakeSuspendedTurnLocked(row, now);
                return true;
            }
            InteractionRecord halted = new InteractionRecord(
                    row.interactionId(), row.turnId(), row.executionIncarnation(),
                    row.assistantMessageEntryId(), row.toolCallId(), row.kind(), row.version(),
                    row.planJson(), row.adapterId(), row.policyFingerprint(), row.activeProfileId(),
                    row.state(), row.dispatchState(),
                    null, row.attempts(), null, null,
                    row.actorId(), row.requestId(), row.payloadDigest(), row.resultJson(), reasonCode,
                    row.createdAt(), row.expiresAt(), row.resolvedAt()
            );
            interactionsById.put(interactionId, halted);
            return true;
        } finally {
            lock.unlock();
        }
    }

    private boolean matchesActiveClaim(InteractionRecord row, String claimToken, Instant now) {
        return row != null
                && row.state() == InteractionState.OPEN
                && row.dispatchState() == InteractionDispatchState.SENDING
                && claimToken.equals(row.claimToken())
                && !row.isExpired(now) && row.claimUntil() != null
                && row.claimUntil().isAfter(now);
    }

    private void wakeSuspendedTurnLocked(InteractionRecord row, Instant now) {
        TurnRecord turn = turnsById.get(row.turnId());
        if (turn != null
                && row.executionIncarnation().equals(turn.executionIncarnation())
                && turn.status() == TurnStatus.SUSPENDED_WAITING_INTERACTION
                && !turn.cancelRequested()) {
            TurnRecord woken = copyTurn(turn, TurnStatus.QUEUED,
                    turn.checkpoint().toBuilder().phase(ContinuationPhase.EXECUTE_TOOLS_PENDING).build(),
                    turn.recoveryAttempts(), turn.yieldCount(),
                    null, 0L, null,
                    now, turn.cancelRequested(), turn.cancelReason(),
                    turn.terminationReason(), turn.finalOutputText(),
                    turn.errorCode(), turn.errorMessage(), now, null);
            turnsById.put(turn.turnId(), woken);
        }
    }

    private void cancelOpenInteractionsLocked(String turnId, String incarnation, String actorId, Instant now) {
        for (Map.Entry<String, InteractionRecord> e : new ArrayList<>(interactionsById.entrySet())) {
            InteractionRecord row = e.getValue();
            if (turnId.equals(row.turnId())
                    && incarnation.equals(row.executionIncarnation())
                    && row.state() == InteractionState.OPEN) {
                interactionsById.put(e.getKey(), new InteractionRecord(
                        row.interactionId(), row.turnId(), row.executionIncarnation(),
                        row.assistantMessageEntryId(), row.toolCallId(), row.kind(), row.version(),
                        row.planJson(), row.adapterId(), row.policyFingerprint(), row.activeProfileId(),
                        InteractionState.CANCELLED, row.dispatchState(),
                        null, row.attempts(), null, null,
                        actorId, row.requestId(), row.payloadDigest(), row.resultJson(), "CANCELLED",
                        row.createdAt(), row.expiresAt(), now
                ));
            }
        }
    }

    private void deleteInteractionsForTurnLocked(String turnId, String incarnation) {
        interactionsById.entrySet().removeIf(e -> {
            InteractionRecord r = e.getValue();
            if (turnId.equals(r.turnId()) && incarnation.equals(r.executionIncarnation())) {
                interactionIdByInvocation.remove(r.invocationId(), r.interactionId());
                return true;
            }
            return false;
        });
    }

    InteractionRecord getInteractionByInvocationLocked(ToolInvocationId invocationId) {
        String id = interactionIdByInvocation.get(invocationId);
        return id == null ? null : interactionsById.get(id);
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
                && turn.executionIncarnation().equals(ownership.executionIncarnation())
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
                completedAt,
                src.executionIncarnation()
        );
    }

    private static final class SessionQueueState {
        final String sessionId;
        String activeTurnId;
        long nextSeqNo;
        boolean durableMode;
        boolean quarantined;
        String quarantineReason;
        final String ownerTenantId;
        final String ownerPrincipalId;
        Instant updatedAt;

        SessionQueueState(
                String sessionId,
                String activeTurnId,
                long nextSeqNo,
                boolean durableMode,
                boolean quarantined,
                String quarantineReason,
                String ownerTenantId,
                String ownerPrincipalId,
                Instant updatedAt
        ) {
            this.sessionId = sessionId;
            this.activeTurnId = activeTurnId;
            this.nextSeqNo = nextSeqNo;
            this.durableMode = durableMode;
            this.quarantined = quarantined;
            this.quarantineReason = quarantineReason;
            this.ownerTenantId = ownerTenantId;
            this.ownerPrincipalId = ownerPrincipalId;
            this.updatedAt = updatedAt;
        }
    }
}
