package dev.openhusky.core.durable;

import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.StaleSessionWriteException;

import java.time.Clock;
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
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Pure-JDK, virtual-thread-safe ({@link ReentrantLock}) reference {@link ToolExecutionJournal}
 * preserving atomic parity with {@code JdbcToolExecutionJournal}.
 */
public final class InMemoryToolExecutionJournal implements ToolExecutionJournal {

    private final InMemoryTurnStore turnStore;
    private final SessionStore sessionStore;
    private final Clock clock;
    private final ReentrantLock lock;
    private final Map<ToolInvocationId, JournalEntry> entries = new LinkedHashMap<>();
    private final List<ReconciliationAuditEntry> auditLog = new ArrayList<>();
    private final AtomicLong auditSeq = new AtomicLong(0L);

    public InMemoryToolExecutionJournal(InMemoryTurnStore turnStore, SessionStore sessionStore) {
        this(turnStore, sessionStore, Clock.systemUTC());
    }

    public InMemoryToolExecutionJournal(InMemoryTurnStore turnStore, SessionStore sessionStore, Clock clock) {
        this.turnStore = Objects.requireNonNull(turnStore, "turnStore");
        this.sessionStore = sessionStore;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.lock = turnStore.storeLock();
        this.turnStore.attachJournal(this);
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
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            requireOwnedTurn(sessionId, invocationId.turnId(), ownership);
            JournalEntry existing = entries.get(invocationId);
            if (existing != null && existing.status() != JournalEntryStatus.DISPATCHED) {
                throw new DurableSessionConflictException(sessionId,
                        "Journal entry already exists in status " + existing.status() + ": " + invocationId);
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
                    existing != null ? existing.createdAt() : now,
                    now
            );
            entries.put(invocationId, row);
            return row;
        } finally {
            lock.unlock();
        }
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
        Objects.requireNonNull(terminalStatus, "terminalStatus");
        if (terminalStatus != JournalEntryStatus.COMPLETED && terminalStatus != JournalEntryStatus.FAILED) {
            throw new IllegalArgumentException("Expected COMPLETED or FAILED, got: " + terminalStatus);
        }
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            TurnRecord activeTurn = requireOwnedTurn(sessionId, invocationId.turnId(), ownership);

            JournalEntry existing = entries.get(invocationId);
            if (existing != null && existing.status() != JournalEntryStatus.DISPATCHED) {
                throw new DurableSessionConflictException(sessionId,
                        "Journal entry already finalized in status " + existing.status() + ": " + invocationId);
            }
            if (existing != null) {
                if (existing.executionGeneration() != ownership.executionGeneration()
                        || existing.leaseFencingToken() != ownership.leaseFencingToken()) {
                    throw new StaleTurnOwnershipException(invocationId.turnId(), ownership,
                            "Journal DISPATCHED row owned by another generation/fencing token");
                }
            }

            SessionEntry.StatePatchEntry committedPatch = null;
            String statePatchEntryId = null;
            boolean statePatchApplied = true;
            if (resultPayload != null && resultPayload.hasStateDelta()) {
                if (sessionStore != null) {
                    String incarnation = activeTurn.executionIncarnation();
                    try {
                        SessionEntry appended = sessionStore.appendToLeafFenced(
                                sessionId,
                                ownership.leaseFencingToken(),
                                parentId -> new SessionEntry.StatePatchEntry(
                                        UUID.randomUUID().toString(),
                                        parentId,
                                        now,
                                        resultPayload.stateNamespace(),
                                        resultPayload.stateDelta(),
                                        invocationId.turnId(),
                                        invocationId.canonicalKey(),
                                        incarnation));
                        committedPatch = (SessionEntry.StatePatchEntry) appended;
                        statePatchEntryId = committedPatch.id();
                    } catch (StaleSessionWriteException e) {
                        throw new StaleTurnOwnershipException(invocationId.turnId(), ownership, e.getMessage(), e);
                    }
                }
            }

            SessionEntry.ProfileChangeEntry committedProfile = null;
            if (handoffSpec != null && sessionStore != null) {
                try {
                    SessionEntry appended = sessionStore.appendToLeafFenced(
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

            JournalEntry finished = new JournalEntry(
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
                    statePatchApplied,
                    resultPayload,
                    existing != null ? existing.createdAt() : now,
                    now
            );
            entries.put(invocationId, finished);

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
                            true,
                            JournalResultPayload.skipped(skip.skippedReason()),
                            now,
                            now
                    );
                    entries.put(skip.invocationId(), skipRow);
                    skippedEntries.add(skipRow);
                }
            }

            return new JournalCommitResult(finished, committedPatch, committedProfile, skippedEntries);
        } finally {
            lock.unlock();
        }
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
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            requireOwnedTurn(sessionId, invocationId.turnId(), ownership);
            JournalEntry existing = entries.get(invocationId);
            if (existing == null
                    || existing.status() != JournalEntryStatus.RETRY_APPROVED
                    || !expectedToolName.equals(existing.toolName())
                    || !expectedEffectiveArgsDigest.equals(existing.effectiveArgsDigest())) {
                return false;
            }
            JournalEntry updated = new JournalEntry(
                    existing.invocationId(),
                    existing.stepIndex(),
                    existing.toolName(),
                    existing.approvalId(),
                    existing.effectiveArgumentsJson(),
                    existing.effectiveArgsDigest(),
                    existing.durableIdempotencyKey(),
                    existing.recoveryPolicySnapshot(),
                    JournalEntryStatus.DISPATCHED,
                    ownership.executionGeneration(),
                    ownership.leaseFencingToken(),
                    existing.statePatchEntryId(),
                    existing.statePatchApplied(),
                    existing.resultPayload(),
                    existing.createdAt(),
                    now
            );
            entries.put(invocationId, updated);
            return true;
        } finally {
            lock.unlock();
        }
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
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            requireOwnedTurn(sessionId, invocationId.turnId(), ownership);
            JournalEntry existing = entries.get(invocationId);
            if (existing == null) {
                if (effect == null) {
                    return false;
                }
                entries.put(invocationId, JournalEntry.unknown(effect, ownership, now));
                return true;
            }
            if (existing.status() != JournalEntryStatus.DISPATCHED && existing.status() != JournalEntryStatus.RETRY_APPROVED) {
                return effect != null && existing.status() == JournalEntryStatus.UNKNOWN;
            }
            JournalEntry updated = new JournalEntry(
                    existing.invocationId(),
                    existing.stepIndex(),
                    existing.toolName(),
                    existing.approvalId(),
                    existing.effectiveArgumentsJson(),
                    existing.effectiveArgsDigest(),
                    existing.durableIdempotencyKey(),
                    existing.recoveryPolicySnapshot(),
                    JournalEntryStatus.UNKNOWN,
                    ownership.executionGeneration(),
                    ownership.leaseFencingToken(),
                    existing.statePatchEntryId(),
                    existing.statePatchApplied(),
                    existing.resultPayload(),
                    existing.createdAt(),
                    now
            );
            entries.put(invocationId, updated);
            return true;
        } finally {
            lock.unlock();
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
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            TurnRecord activeTurn = requireOwnedTurn(sessionId, turnId, ownership);
            String incarnation = activeTurn.executionIncarnation();
            List<SessionEntry.StatePatchEntry> flushed = new ArrayList<>();
            for (JournalEntry entry : List.copyOf(entries.values())) {
                if (!turnId.equals(entry.invocationId().turnId())
                        || !assistantMessageEntryId.equals(entry.invocationId().assistantMessageEntryId())) {
                    continue;
                }
                if (entry.status() != JournalEntryStatus.RECONCILED || entry.statePatchApplied()) {
                    continue;
                }
                String patchEntryId = entry.statePatchEntryId();
                if (entry.resultPayload() != null && entry.resultPayload().hasStateDelta() && sessionStore != null) {
                    try {
                        SessionEntry appended = sessionStore.appendToLeafFenced(
                                sessionId,
                                ownership.leaseFencingToken(),
                                parentId -> new SessionEntry.StatePatchEntry(
                                        UUID.randomUUID().toString(),
                                        parentId,
                                        now,
                                        entry.resultPayload().stateNamespace(),
                                        entry.resultPayload().stateDelta(),
                                        entry.invocationId().turnId(),
                                        entry.invocationId().canonicalKey(),
                                        incarnation));
                        SessionEntry.StatePatchEntry patchEntry = (SessionEntry.StatePatchEntry) appended;
                        patchEntryId = patchEntry.id();
                        flushed.add(patchEntry);
                    } catch (StaleSessionWriteException e) {
                        throw new StaleTurnOwnershipException(turnId, ownership, e.getMessage(), e);
                    }
                }
                JournalEntry updated = new JournalEntry(
                        entry.invocationId(),
                        entry.stepIndex(),
                        entry.toolName(),
                        entry.approvalId(),
                        entry.effectiveArgumentsJson(),
                        entry.effectiveArgsDigest(),
                        entry.durableIdempotencyKey(),
                        entry.recoveryPolicySnapshot(),
                        entry.status(),
                        entry.executionGeneration(),
                        entry.leaseFencingToken(),
                        patchEntryId,
                        true,
                        entry.resultPayload(),
                        entry.createdAt(),
                        now
                );
                entries.put(entry.invocationId(), updated);
            }
            return List.copyOf(flushed);
        } finally {
            lock.unlock();
        }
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
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            TurnRecord turn = turnStore.getTurnLocked(turnId);
            if (turn == null) {
                throw new DurableException("TURN_NOT_FOUND", "Turn not found: " + turnId);
            }
            if (!turn.executionIncarnation().equals(expectedIncarnation)) {
                throw new DurableException("TURN_NOT_FOUND", "Turn not found: " + turnId);
            }
            if (turn.status() != TurnStatus.SUSPENDED_UNKNOWN_EFFECT) {
                throw new DurableSessionConflictException(turn.sessionId(),
                        "Turn '" + turnId + "' is not suspended for reconciliation (status=" + turn.status() + ")");
            }
            JournalEntry entry = entries.get(invocationId);
            if (entry == null) {
                throw new DurableException("JOURNAL_ENTRY_NOT_FOUND", "Journal entry not found: " + invocationId);
            }
            if (entry.status() != JournalEntryStatus.UNKNOWN
                    && entry.status() != JournalEntryStatus.DISPATCHED
                    && entry.status() != JournalEntryStatus.RETRY_APPROVED) {
                throw new DurableSessionConflictException(turn.sessionId(),
                        "Journal entry " + invocationId + " is already in non-reconcilable status " + entry.status());
            }

            // RFC-033 §4.3: Interaction invocations MUST forbid ALLOW_RETRY (409) regardless of tool registration!
            if (resolution.type() == ReconciliationResolutionType.ALLOW_RETRY
                    && turnStore.getInteractionByInvocationLocked(invocationId) != null) {
                throw new DurableException(dev.openhusky.core.interaction.InteractionErrorCodes.CONFLICT,
                        "ALLOW_RETRY is forbidden for interaction tool invocation: " + invocationId);
            }

            ReconciliationAuditEntry auditEntry = new ReconciliationAuditEntry(
                    auditSeq.incrementAndGet(),
                    invocationId,
                    resolution.type(),
                    operatorPrincipalId,
                    resolution.auditReason(),
                    now
            );
            auditLog.add(auditEntry);

            JournalEntryStatus nextStatus;
            JournalResultPayload nextPayload = entry.resultPayload();
            boolean nextStatePatchApplied = entry.statePatchApplied();

            if (resolution.type() == ReconciliationResolutionType.SUPPLY_RESULT) {
                nextStatus = JournalEntryStatus.RECONCILED;
                nextPayload = resolution.suppliedResult();
                nextStatePatchApplied = !nextPayload.hasStateDelta();
            } else if (resolution.type() == ReconciliationResolutionType.ALLOW_RETRY) {
                nextStatus = JournalEntryStatus.RETRY_APPROVED;
            } else if (resolution.type() == ReconciliationResolutionType.FAIL_TO_MODEL) {
                nextStatus = JournalEntryStatus.FAILED;
                nextPayload = JournalResultPayload.errorText(resolution.failureMessage());
                nextStatePatchApplied = true;
            } else if (resolution.type() == ReconciliationResolutionType.CANCEL_TURN) {
                nextStatus = JournalEntryStatus.UNKNOWN;
            } else {
                throw new IllegalStateException("Unhandled ReconciliationResolutionType: " + resolution.type());
            }

            JournalEntry updatedEntry = new JournalEntry(
                    entry.invocationId(),
                    entry.stepIndex(),
                    entry.toolName(),
                    entry.approvalId(),
                    entry.effectiveArgumentsJson(),
                    entry.effectiveArgsDigest(),
                    entry.durableIdempotencyKey(),
                    entry.recoveryPolicySnapshot(),
                    nextStatus,
                    entry.executionGeneration(),
                    entry.leaseFencingToken(),
                    entry.statePatchEntryId(),
                    nextStatePatchApplied,
                    nextPayload,
                    entry.createdAt(),
                    now
            );
            entries.put(invocationId, updatedEntry);

            TurnRecord updatedTurn;
            boolean turnResumed;
            if (resolution.type() == ReconciliationResolutionType.CANCEL_TURN) {
                ContinuationCheckpoint nextCp = turn.checkpoint().toBuilder()
                        .phase(ContinuationPhase.CANCEL_CLEANUP_PENDING)
                        .build();
                updatedTurn = InMemoryTurnStore.copyTurnStatic(
                        turn, TurnStatus.QUEUED, nextCp, now, true, resolution.auditReason(), now);
                turnResumed = true;
            } else {
                String activeAsstId = turn.checkpoint().activeAssistantEntryId() != null
                        ? turn.checkpoint().activeAssistantEntryId()
                        : invocationId.assistantMessageEntryId();
                String remainingUnknownCallId = null;
                for (JournalEntry candidate : entries.values()) {
                    if (turnId.equals(candidate.invocationId().turnId())
                            && activeAsstId.equals(candidate.invocationId().assistantMessageEntryId())
                            && candidate.status().isBlockingUnknown()) {
                        remainingUnknownCallId = candidate.invocationId().toolCallId();
                        break;
                    }
                }
                if (remainingUnknownCallId == null) {
                    ContinuationCheckpoint nextCp = turn.checkpoint().toBuilder()
                            .phase(ContinuationPhase.EXECUTE_TOOLS_PENDING)
                            .unknownToolCallId(null)
                            .build();
                    updatedTurn = InMemoryTurnStore.copyTurnStatic(
                            turn, TurnStatus.QUEUED, nextCp, now,
                            turn.cancelRequested(), turn.cancelReason(), now);
                    turnResumed = true;
                } else {
                    ContinuationCheckpoint nextCp = turn.checkpoint().toBuilder()
                            .unknownToolCallId(remainingUnknownCallId)
                            .build();
                    updatedTurn = InMemoryTurnStore.copyTurnStatic(
                            turn, TurnStatus.SUSPENDED_UNKNOWN_EFFECT, nextCp, turn.nextAttemptAt(),
                            turn.cancelRequested(), turn.cancelReason(), now);
                    turnResumed = false;
                }
            }
            turnStore.putTurnLocked(updatedTurn);
            return new ReconciliationOutcome(updatedTurn, updatedEntry, auditEntry, turnResumed);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<JournalEntry> get(ToolInvocationId invocationId) {
        if (invocationId == null) {
            return Optional.empty();
        }
        lock.lock();
        try {
            return Optional.ofNullable(entries.get(invocationId));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<JournalEntry> listByAssistantEntry(String turnId, String assistantMessageEntryId) {
        if (turnId == null || assistantMessageEntryId == null) {
            return List.of();
        }
        lock.lock();
        try {
            List<JournalEntry> result = new ArrayList<>();
            for (JournalEntry entry : entries.values()) {
                if (turnId.equals(entry.invocationId().turnId())
                        && assistantMessageEntryId.equals(entry.invocationId().assistantMessageEntryId())) {
                    result.add(entry);
                }
            }
            return List.copyOf(result);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<JournalEntry> listByTurn(String turnId) {
        if (turnId == null) {
            return List.of();
        }
        lock.lock();
        try {
            List<JournalEntry> result = new ArrayList<>();
            for (JournalEntry entry : entries.values()) {
                if (turnId.equals(entry.invocationId().turnId())) {
                    result.add(entry);
                }
            }
            return List.copyOf(result);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<ReconciliationAuditEntry> listAuditByTurn(String turnId) {
        if (turnId == null) {
            return List.of();
        }
        lock.lock();
        try {
            List<ReconciliationAuditEntry> result = new ArrayList<>();
            for (ReconciliationAuditEntry entry : auditLog) {
                if (turnId.equals(entry.invocationId().turnId())) {
                    result.add(entry);
                }
            }
            return List.copyOf(result);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int deleteByTurnIds(Collection<String> turnIds) {
        if (turnIds == null || turnIds.isEmpty()) {
            return 0;
        }
        Set<String> targets = new HashSet<>(turnIds);
        lock.lock();
        try {
            int removed = 0;
            var it = entries.entrySet().iterator();
            while (it.hasNext()) {
                if (targets.contains(it.next().getKey().turnId())) {
                    it.remove();
                    removed++;
                }
            }
            auditLog.removeIf(a -> targets.contains(a.invocationId().turnId()));
            return removed;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean supportsInteractions() {
        return true;
    }

    void insertWaitingLocked(
            String sessionId,
            DurableOwnership ownership,
            InteractionParkSpec spec,
            Instant now
    ) {
        JournalEntry existing = entries.get(spec.invocationId());
        if (existing != null) {
            throw new DurableSessionConflictException(sessionId,
                    "Journal entry already exists for interaction invocation " + spec.invocationId()
                            + " (status=" + existing.status() + ")");
        }
        JournalEntry row = new JournalEntry(
                spec.invocationId(),
                spec.stepIndex(),
                spec.toolName(),
                spec.approvalId(),
                spec.effectiveArgumentsJson(),
                spec.effectiveArgsDigest(),
                spec.invocationId().durableIdempotencyKey(sessionId),
                spec.recoveryPolicySnapshot(),
                JournalEntryStatus.WAITING,
                ownership.executionGeneration(),
                ownership.leaseFencingToken(),
                null,
                true,
                null,
                now,
                now
        );
        entries.put(spec.invocationId(), row);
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
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(ownership, "ownership");
        Objects.requireNonNull(invocationId, "invocationId");
        Objects.requireNonNull(terminalStatus, "terminalStatus");
        if (terminalStatus != JournalEntryStatus.COMPLETED && terminalStatus != JournalEntryStatus.FAILED) {
            throw new IllegalArgumentException("Expected COMPLETED or FAILED, got: " + terminalStatus);
        }
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            TurnRecord activeTurn = requireOwnedTurn(sessionId, invocationId.turnId(), ownership);
            JournalEntry existing = entries.get(invocationId);
            if (existing == null) {
                throw new DurableException(dev.openhusky.core.interaction.InteractionErrorCodes.STORAGE_INCONSISTENT,
                        "Missing journal entry for interaction invocation " + invocationId);
            }
            if (existing.status() == JournalEntryStatus.COMPLETED || existing.status() == JournalEntryStatus.FAILED) {
                return new JournalCommitResult(existing, null, null, List.of());
            }
            if (existing.status() != JournalEntryStatus.WAITING) {
                throw new DurableException(dev.openhusky.core.interaction.InteractionErrorCodes.STORAGE_INCONSISTENT,
                        "Expected WAITING journal entry for " + invocationId + ", got " + existing.status());
            }
            InteractionRecord interaction = turnStore.getInteractionByInvocationLocked(invocationId);
            if (interaction == null
                    || !activeTurn.executionIncarnation().equals(interaction.executionIncarnation())
                    || !interaction.state().isResolved()
                    || interaction.state() == InteractionState.UNCERTAIN) {
                throw new DurableException(dev.openhusky.core.interaction.InteractionErrorCodes.STORAGE_INCONSISTENT,
                        "Interaction record missing or not resolved for WAITING invocation " + invocationId);
            }
            JournalEntry finished = new JournalEntry(
                    existing.invocationId(),
                    existing.stepIndex(),
                    existing.toolName(),
                    existing.approvalId(),
                    existing.effectiveArgumentsJson(),
                    existing.effectiveArgsDigest(),
                    existing.durableIdempotencyKey(),
                    existing.recoveryPolicySnapshot(),
                    terminalStatus,
                    ownership.executionGeneration(),
                    ownership.leaseFencingToken(),
                    null,
                    true,
                    resultPayload,
                    existing.createdAt(),
                    now
            );
            entries.put(invocationId, finished);
            return new JournalCommitResult(finished, null, null, List.of());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean markWaitingUnknown(
            String sessionId,
            DurableOwnership ownership,
            ToolInvocationId invocationId,
            Instant nowOverride
    ) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(ownership, "ownership");
        Objects.requireNonNull(invocationId, "invocationId");
        Instant now = resolveNow(nowOverride);

        lock.lock();
        try {
            TurnRecord activeTurn = requireOwnedTurn(sessionId, invocationId.turnId(), ownership);
            JournalEntry existing = entries.get(invocationId);
            if (existing == null || existing.status() != JournalEntryStatus.WAITING) {
                return existing != null && existing.status() == JournalEntryStatus.UNKNOWN;
            }
            InteractionRecord interaction = turnStore.getInteractionByInvocationLocked(invocationId);
            if (interaction == null
                    || !activeTurn.executionIncarnation().equals(interaction.executionIncarnation())
                    || interaction.state() != InteractionState.UNCERTAIN) {
                return false;
            }
            JournalEntry unknown = new JournalEntry(
                    existing.invocationId(),
                    existing.stepIndex(),
                    existing.toolName(),
                    existing.approvalId(),
                    existing.effectiveArgumentsJson(),
                    existing.effectiveArgsDigest(),
                    existing.durableIdempotencyKey(),
                    existing.recoveryPolicySnapshot(),
                    JournalEntryStatus.UNKNOWN,
                    ownership.executionGeneration(),
                    ownership.leaseFencingToken(),
                    existing.statePatchEntryId(),
                    existing.statePatchApplied(),
                    existing.resultPayload(),
                    existing.createdAt(),
                    now
            );
            entries.put(invocationId, unknown);
            return true;
        } finally {
            lock.unlock();
        }
    }

    private TurnRecord requireOwnedTurn(String sessionId, String turnId, DurableOwnership ownership) {
        TurnRecord turn = turnStore.requireRunningOwnedLocked(turnId, ownership);
        if (!turn.sessionId().equals(sessionId)) {
            throw new DurableSessionConflictException(sessionId, "Journal session does not match the turn");
        }
        return turn;
    }

    private Instant resolveNow(Instant nowOverride) {
        return nowOverride != null ? nowOverride : clock.instant();
    }
}
