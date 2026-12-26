package dev.openhusky.core.durable;

import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.Principal;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Backend-agnostic SPI for durable turn queueing, atomic lease + turn claiming, checkpointing,
 * crash reclamation, cooperative shutdown yield, and retention cleanup (RFC-028 §3.3, §4, §5).
 *
 * <p>When {@code nowOverride == null}, distributed implementations delegate time resolution to the
 * authoritative backend clock (e.g., DB {@code CURRENT_TIMESTAMP}).</p>
 */
public interface TurnStore {

    /**
     * Serializes durable submission per session:
     * <ol>
     *   <li>On first durable adoption for {@code sessionId}, atomically verifies ownership against any
     *       existing {@code SessionHeader} or establishes the session's authoritative owner under the
     *       session queue lock, checks that no inline run holds an active lease and no inline pending
     *       approval or unclosed inline {@code AssistantMessage(tool_calls)} exists (throwing
     *       {@code SessionAccessDeniedException}, {@code SessionBusyException}, or
     *       {@link DurableSessionConflictException} otherwise).</li>
     *   <li>On subsequent submissions, enforces {@code accessPolicy} against the authoritative session
     *       owner BEFORE idempotency deduplication, quota checks, or queueing.</li>
     *   <li>Rejects quarantined sessions with {@link SessionQuarantinedException}.</li>
     *   <li>Deduplicates {@code (sessionId, idempotencyKey)} BEFORE charging queue quotas, throwing
     *       {@link TurnIdempotencyConflictException} on digest mismatch.</li>
     *   <li>Enforces per-session and per-tenant {@link TurnQuotas}.</li>
     *   <li>Allocates monotonic {@code seqNo} and a fresh immutable {@code executionIncarnation}, and
     *       inserts the {@link TurnStatus#QUEUED} turn atomically.</li>
     * </ol>
     */
    TurnRecord submit(
            Principal principal,
            SessionAccessPolicy accessPolicy,
            TurnSubmission submission,
            TurnQuotas quotas,
            Instant nowOverride
    );

    /**
     * Uses {@link SessionAccessPolicy#PRINCIPAL_ISOLATED} for admission and deduplication.
     * Callers requiring unrestricted access must explicitly pass {@link SessionAccessPolicy#UNRESTRICTED}
     * to the five-argument overload.
     */
    default TurnRecord submit(
            Principal principal,
            TurnSubmission submission,
            TurnQuotas quotas,
            Instant nowOverride
    ) {
        return submit(principal, SessionAccessPolicy.PRINCIPAL_ISOLATED, submission, quotas, nowOverride);
    }

    /** Backend-wide snapshot, using the backend clock if now is null. */
    default TurnStoreMetrics queryMetrics(Instant now) {
        return TurnStoreMetrics.EMPTY;
    }

    /**
     * Returns an optional backend-provided cross-pod wakeup channel when this store shares one
     * with its cluster facade.
     */
    default Optional<TurnWakeupChannel> wakeupChannel() {
        return Optional.empty();
    }

    Optional<TurnRecord> getTurn(String turnId);

    List<TurnRecord> listTurnsBySession(String sessionId, int limit);

    /**
     * Returns the authoritative active (non-terminal) turn for {@code sessionId} (checking reserved
     * queue head first, then any pending {@link TurnStatus#QUEUED} turn), or {@link Optional#empty()}
     * when the session has no active turn.
     */
    Optional<TurnRecord> findActiveTurn(String sessionId);

    /**
     * Returns {@code true} iff {@code sessionId} currently has any non-terminal durable turn
     * ({@code QUEUED}, {@code RUNNING}, {@code SUSPENDED_WAITING_APPROVAL}, or
     * {@code SUSPENDED_UNKNOWN_EFFECT}).
     */
    default boolean hasActiveTurn(String sessionId) {
        return findActiveTurn(sessionId).isPresent();
    }

    /**
     * Returns the authoritative owner {@link Principal} recorded for {@code sessionId} on durable
     * admission (even before the first worker creates a {@code SessionHeader}), if known.
     */
    default Optional<Principal> getSessionOwner(String sessionId) {
        return Optional.empty();
    }

    /**
     * Dual-case head discovery and atomic session-lease + turn claim (RFC-028 §4.2):
     * <ul>
     *   <li><b>Case 1 (Reserved Head)</b>: session with {@code active_turn_id != null} and not
     *       quarantined, where that exact turn is {@code QUEUED} and {@code next_attempt_at <= now}.</li>
     *   <li><b>Case 2 (Idle Session)</b>: session with {@code active_turn_id == null} and not
     *       quarantined, where the absolute minimum-{@code seq_no} {@code QUEUED} turn satisfies
     *       {@code next_attempt_at <= now} (a delayed head is NEVER overtaken by a later due turn).</li>
     * </ul>
     */
    Optional<ClaimedTurn> claimNextRunnable(
            String ownerInstanceId,
            Duration leaseTtl,
            Instant nowOverride
    );

    /**
     * Atomically renews both the session lease and {@code lease_heartbeat_at} for an active owner.
     */
    boolean renewHeartbeat(
            String turnId,
            DurableOwnership ownership,
            Duration leaseTtl,
            Instant nowOverride
    );

    /**
     * Persists an updated {@link ContinuationCheckpoint} strictly fenced by {@code ownership} and
     * {@link TurnStatus#RUNNING}. Throws {@link StaleTurnOwnershipException} on mismatch.
     */
    TurnRecord updateCheckpoint(
            String turnId,
            DurableOwnership ownership,
            ContinuationCheckpoint checkpoint,
            Instant nowOverride
    );

    /**
     * If cancellation has already won, releases ownership and queues immediate cancellation
     * cleanup instead. The same precedence applies on yield, retry, reclaim and finalization.
     * Transitions a {@code RUNNING} turn to {@link TurnStatus#SUSPENDED_WAITING_APPROVAL} or
     * {@link TurnStatus#SUSPENDED_UNKNOWN_EFFECT}, retains {@code active_turn_id}, and atomically
     * releases the session lease advancing {@code fencing_token = fencing_token + 1}.
     */
    TurnRecord suspend(
            String turnId,
            DurableOwnership ownership,
            TurnStatus suspendedStatus,
            ContinuationCheckpoint checkpoint,
            Instant nowOverride
    );

    /**
     * Cooperatively yields a {@code RUNNING} turn during graceful shutdown back to {@code QUEUED},
     * retaining {@code active_turn_id}, incrementing {@code yield_count} (or charging
     * {@code recovery_attempts} with backoff when {@code yield_count >= max_yields}), and atomically
     * advancing {@code fencing_token = fencing_token + 1}.
     */
    TurnRecord yieldForShutdown(
            String turnId,
            DurableOwnership ownership,
            ContinuationCheckpoint checkpoint,
            Duration retryDelayIfYieldExhausted,
            Instant nowOverride
    );

    /**
     * Requeues a {@code RUNNING} turn for transient error retry: increments {@code recovery_attempts},
     * schedules {@code next_attempt_at = now + backoffDelay} (or routes to
     * {@link ContinuationPhase#FAILURE_CLEANUP_PENDING} if budget exhausted), retains
     * {@code active_turn_id}, and releases the lease advancing {@code fencing_token = fencing_token + 1}.
     */
    TurnRecord requeueForRetry(
            String turnId,
            DurableOwnership ownership,
            ContinuationCheckpoint checkpoint,
            Duration backoffDelay,
            String errorCode,
            String errorMessage,
            Instant nowOverride
    );

    /**
     * Commits terminal status ({@code COMPLETED}, {@code FAILED}, or {@code CANCELLED}),
     * {@link ContinuationPhase#TERMINAL}, clears {@code active_turn_id = NULL}, and releases the
     * session lease advancing {@code fencing_token = fencing_token + 1} in one transaction.
     */
    TurnRecord markTerminal(
            String turnId,
            DurableOwnership ownership,
            TurnStatus terminalStatus,
            ContinuationCheckpoint checkpoint,
            RunTerminationReason terminationReason,
            String finalOutputText,
            String errorCode,
            String errorMessage,
            Instant nowOverride
    );

    /**
     * Fail-closed session quarantine (e.g., {@code SESSION_BRANCH_DIVERGED}): marks the session
     * queue {@code quarantined = TRUE}, fails the active turn, preserves {@code active_turn_id} for inspection,
     * and advances {@code fencing_token = fencing_token + 1}.
     */
    TurnRecord quarantineSessionAndFailTurn(
            String turnId,
            DurableOwnership ownership,
            String quarantineReason,
            String errorCode,
            String errorMessage,
            Instant nowOverride
    );

    /**
     * Variant of {@link #quarantineSessionAndFailTurn(String, DurableOwnership, String, String, String, Instant)}
     * that persists an updated {@link ContinuationCheckpoint} (such as incremented {@code cleanupAttempts})
     * atomically alongside the terminal quarantine transition.
     */
    default TurnRecord quarantineSessionAndFailTurn(
            String turnId,
            DurableOwnership ownership,
            ContinuationCheckpoint checkpoint,
            String quarantineReason,
            String errorCode,
            String errorMessage,
            Instant nowOverride
    ) {
        return quarantineSessionAndFailTurn(turnId, ownership, quarantineReason, errorCode, errorMessage, nowOverride);
    }

    /**
     * Reclaims {@code RUNNING} turns whose session lease has expired ({@code expires_at <= now}):
     * atomically verifies lease expiry, advances {@code fencing_token = fencing_token + 1}, increments
     * {@code recovery_attempts} (routing to {@link ContinuationPhase#FAILURE_CLEANUP_PENDING} if
     * exhausted), and retains {@code active_turn_id}.
     */
    List<TurnRecord> reclaimStaleRunning(
            int maxBatchSize,
            Duration retryBackoff,
            Instant nowOverride
    );

    /**
     * Reclaims expired {@code RUNNING} turns while enforcing {@code maxCleanupAttempts} for turns
     * already in {@link ContinuationPhase#CANCEL_CLEANUP_PENDING} or
     * {@link ContinuationPhase#FAILURE_CLEANUP_PENDING}. When a cleanup attempt reaches
     * {@code maxCleanupAttempts}, the store atomically quarantines the session (preserving
     * {@code active_turn_id}) and marks the turn {@link TurnStatus#FAILED} with error code
     * {@code CLEANUP_FAILED_QUARANTINED}.
     *
     * <p>External {@code TurnStore} implementations should override this method to gain bounded
     * cleanup-phase crash reclamation; the default delegates to the 3-argument overload.</p>
     */
    default List<TurnRecord> reclaimStaleRunning(
            int maxBatchSize,
            Duration retryBackoff,
            int maxCleanupAttempts,
            Instant nowOverride
    ) {
        return reclaimStaleRunning(maxBatchSize, retryBackoff, nowOverride);
    }

    /**
     * Authoritative turn cancellation (RFC-028 §5.3):
     * <ul>
     *   <li>Genuinely unstarted {@code QUEUED} turn: transitions directly to {@code CANCELLED/TERMINAL}.</li>
     *   <li>{@code RUNNING} turn: marks {@code cancel_requested = true}.</li>
     *   <li>{@code SUSPENDED_*} or started {@code QUEUED} turn: routes to {@code QUEUED} with
     *       {@link ContinuationPhase#CANCEL_CLEANUP_PENDING} (retaining {@code active_turn_id}) and
     *       atomically cancels any undecided active approval.</li>
     * </ul>
     */
    default TurnRecord requestCancel(String turnId, String actorPrincipalId, String reason, Instant nowOverride) {
        var current = getTurn(turnId).orElseThrow(() -> new DurableException("TURN_NOT_FOUND", "Turn not found: " + turnId));
        return requestCancel(turnId, current.executionIncarnation(), actorPrincipalId, reason, nowOverride);
    }

    /** Verify the authorized incarnation under the same lock as the mutation. */
    TurnRecord requestCancel(
            String turnId,
            String expectedIncarnation,
            String actorPrincipalId,
            String reason,
            Instant nowOverride
    );

    /**
     * Atomically records a HITL {@link ApprovalDecision} in {@link ApprovalStore} and transitions
     * the turn from {@link TurnStatus#SUSPENDED_WAITING_APPROVAL} to {@link TurnStatus#QUEUED}
     * ({@link ContinuationPhase#APPROVAL_DECISION_READY}, retaining {@code active_turn_id}),
     * serialized strictly against {@link #requestCancel} (RFC-028 §6.3).
     */
    default TurnRecord recordApprovalAndResume(String turnId, String approvalId, ApprovalDecision decision,
                                               String actorPrincipalId, String policyFingerprint, Instant nowOverride) {
        var current = getTurn(turnId).orElseThrow(() -> new DurableException("TURN_NOT_FOUND", "Turn not found: " + turnId));
        return recordApprovalAndResume(turnId, current.executionIncarnation(), approvalId, decision,
                actorPrincipalId, policyFingerprint, nowOverride);
    }

    /** Verify the authorized incarnation before reading or recording the approval under the turn lock. */
    TurnRecord recordApprovalAndResume(
            String turnId,
            String expectedIncarnation,
            String approvalId,
            ApprovalDecision decision,
            String actorPrincipalId,
            String policyFingerprint,
            Instant nowOverride
    );

    boolean isDurableMode(String sessionId);

    boolean isQuarantined(String sessionId);

    Optional<String> getQuarantineReason(String sessionId);

    /**
     * Safe retention cleanup: deletes ONLY terminal turns ({@code COMPLETED}, {@code FAILED},
     * {@code CANCELLED}) with {@code completed_at < cutoff} on non-quarantined sessions, cascading
     * journal, approval, and reconciliation audit rows.
     */
    default int purgeTerminalBefore(Instant cutoff, int maxBatchSize) {
        return purgeTerminalTurns(cutoff, maxBatchSize).size();
    }

    record PurgedTurn(String turnId, String executionIncarnation) {}

    /** Return only identities actually deleted by this committed batch. */
    List<PurgedTurn> purgeTerminalTurns(Instant cutoff, int maxBatchSize);

    // =========================================================================
    // RFC-033 Optional Interaction Capabilities (Default Unsupported)
    // =========================================================================

    /**
     * Returns {@code true} if this store supports atomic RFC-033 resumable interactions.
     * Existing third-party {@link TurnStore} implementations default to {@code false}.
     */
    default Instant interactionNow(Instant override) {
        return override != null ? override : Instant.now();
    }

    default void deferInteractionDispatch(String id, Instant nowOverride) {
        throw new UnsupportedOperationException("Interaction dispatch not supported");
    }

    default boolean supportsInteractions() {
        return false;
    }

    /**
     * Atomically verifies active ownership and non-cancelled state, writes the interaction row,
     * {@link JournalEntryStatus#WAITING} journal row, updated checkpoint, suspends the turn to
     * {@link TurnStatus#SUSPENDED_WAITING_INTERACTION}, and releases the physical session lease.
     * If cancellation has already won, queues {@link ContinuationPhase#CANCEL_CLEANUP_PENDING} instead.
     */
    default TurnRecord parkInteraction(
            String turnId,
            DurableOwnership ownership,
            ContinuationCheckpoint checkpoint,
            InteractionParkSpec spec,
            Instant nowOverride
    ) {
        throw new UnsupportedOperationException("TurnStore does not support RFC-033 interactions");
    }

    default Optional<InteractionRecord> getInteraction(String interactionId) {
        throw new UnsupportedOperationException("TurnStore does not support RFC-033 interactions");
    }

    default Optional<InteractionRecord> findOpenInteraction(String turnId, String expectedIncarnation) {
        throw new UnsupportedOperationException("TurnStore does not support RFC-033 interactions");
    }

    default Optional<InteractionRecord> findInteractionByInvocation(ToolInvocationId invocationId) {
        throw new UnsupportedOperationException("TurnStore does not support RFC-033 interactions");
    }

    /**
     * Atomically records a validated user answer or external callback, checks idempotency against
     * {@code (actorId, requestId, payloadDigest)}, checks open/non-expired/active-head status for
     * new writes, and transitions the suspended turn back to {@link TurnStatus#QUEUED}.
     */
    default InteractionSubmitResult submitInteractionResultAndResume(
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
        throw new UnsupportedOperationException("TurnStore does not support RFC-033 interactions");
    }

    /**
     * Scans up to {@code maxBatchSize} overdue {@code OPEN} interactions (ordered by
     * {@code expires_at ASC, interaction_id ASC}). Unclaimed/user rows become {@code EXPIRED};
     * already-dispatched external rows become {@code UNCERTAIN}. Each transitioned turn is woken
     * to {@link TurnStatus#QUEUED} preserving {@code active_turn_id}.
     */
    default List<InteractionRecord> expireDueInteractions(int maxBatchSize, Instant nowOverride) {
        throw new UnsupportedOperationException("TurnStore does not support RFC-033 interactions");
    }

    /**
     * Lists up to {@code maxBatchSize} eligible dispatch candidate interaction IDs ordered by
     * {@code next_dispatch_at ASC, interaction_id ASC}, filtering {@code OPEN}, not expired,
     * {@code READY}/{@code SENDING}, {@code attempts < maxAttempts}, non-null due
     * {@code next_dispatch_at}, and no active claim lease BEFORE {@code LIMIT}.
     */
    default List<String> listDueDispatchCandidateIds(int maxBatchSize, int maxAttempts, Instant nowOverride) {
        throw new UnsupportedOperationException("TurnStore does not support RFC-033 interactions");
    }

    /**
     * Atomically claims a single external interaction for dispatch, incrementing {@code attempts},
     * setting {@code dispatch_state = SENDING}, assigning a random {@code claim_token} and
     * {@code claim_until = now + claimTtl}, and setting {@code next_dispatch_at = NULL} immediately
     * on the final attempt ({@code attempts == maxAttempts}).
     */
    default Optional<InteractionDispatchClaim> claimInteractionDispatch(
            String interactionId,
            int maxAttempts,
            Duration claimTtl,
            Instant nowOverride
    ) {
        throw new UnsupportedOperationException("TurnStore does not support RFC-033 interactions");
    }

    /**
     * Records dispatch outcome fenced by {@code (OPEN, SENDING, claimToken, claim_until > now)}.
     * Returns {@code true} if the row was updated; {@code false} if stale or superseded by callback/cancel.
     */
    default boolean recordDispatchAccepted(String interactionId, String claimToken, Instant nowOverride) {
        throw new UnsupportedOperationException("TurnStore does not support RFC-033 interactions");
    }

    default boolean recordDispatchRejected(
            String interactionId,
            String claimToken,
            String reasonCode,
            String errorResultJson,
            Instant nowOverride
    ) {
        throw new UnsupportedOperationException("TurnStore does not support RFC-033 interactions");
    }

    default boolean recordDispatchUncertain(
            String interactionId,
            String claimToken,
            String reasonCode,
            Duration retryDelay,
            Instant nowOverride
    ) {
        throw new UnsupportedOperationException("TurnStore does not support RFC-033 interactions");
    }

    /**
     * Revokes further dispatches when pre-dispatch permission re-verification fails (RFC-033 §4.4).
     * Before any attempt, marks {@code FAILED} and wakes the turn; after an attempt, clears
     * {@code next_dispatch_at} so callbacks can still arrive until expiry.
     */
    default boolean revokeInteractionDispatch(
            String interactionId,
            String reasonCode,
            String errorResultJson,
            Instant nowOverride
    ) {
        throw new UnsupportedOperationException("TurnStore does not support RFC-033 interactions");
    }
}
