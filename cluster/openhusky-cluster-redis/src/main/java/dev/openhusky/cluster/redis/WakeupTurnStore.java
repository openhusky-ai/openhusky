package dev.openhusky.cluster.redis;

import dev.openhusky.core.durable.ClaimedTurn;
import dev.openhusky.core.durable.ContinuationCheckpoint;
import dev.openhusky.core.durable.DurableOwnership;
import dev.openhusky.core.durable.TurnQuotas;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnStore;
import dev.openhusky.core.durable.TurnStoreMetrics;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.durable.TurnWakeupChannel;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.Principal;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link TurnStore} decorator that forwards every method and overload verbatim while replacing
 * {@link #wakeupChannel()} with the overlay's {@link TurnWakeupChannel} (RFC-031 §4.1).
 */
public final class WakeupTurnStore implements TurnStore {

    private final TurnStore delegate;
    private final TurnWakeupChannel wakeupChannel;

    public WakeupTurnStore(TurnStore delegate, TurnWakeupChannel wakeupChannel) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.wakeupChannel = Objects.requireNonNull(wakeupChannel, "wakeupChannel");
    }

    public TurnStore delegate() {
        return delegate;
    }

    @Override
    public Optional<TurnWakeupChannel> wakeupChannel() {
        return Optional.of(wakeupChannel);
    }

    @Override
    public TurnRecord submit(Principal principal, SessionAccessPolicy accessPolicy,
                             TurnSubmission submission, TurnQuotas quotas, Instant nowOverride) {
        return delegate.submit(principal, accessPolicy, submission, quotas, nowOverride);
    }

    @Override
    public TurnRecord submit(Principal principal, TurnSubmission submission,
                             TurnQuotas quotas, Instant nowOverride) {
        return delegate.submit(principal, submission, quotas, nowOverride);
    }

    @Override
    public TurnStoreMetrics queryMetrics(Instant now) {
        return delegate.queryMetrics(now);
    }

    @Override
    public Optional<TurnRecord> getTurn(String turnId) {
        return delegate.getTurn(turnId);
    }

    @Override
    public List<TurnRecord> listTurnsBySession(String sessionId, int limit) {
        return delegate.listTurnsBySession(sessionId, limit);
    }

    @Override
    public Optional<TurnRecord> findActiveTurn(String sessionId) {
        return delegate.findActiveTurn(sessionId);
    }

    @Override
    public boolean hasActiveTurn(String sessionId) {
        return delegate.hasActiveTurn(sessionId);
    }

    @Override
    public Optional<Principal> getSessionOwner(String sessionId) {
        return delegate.getSessionOwner(sessionId);
    }

    @Override
    public Optional<ClaimedTurn> claimNextRunnable(String ownerInstanceId, Duration leaseTtl, Instant nowOverride) {
        return delegate.claimNextRunnable(ownerInstanceId, leaseTtl, nowOverride);
    }

    @Override
    public boolean renewHeartbeat(String turnId, DurableOwnership ownership, Duration leaseTtl, Instant nowOverride) {
        return delegate.renewHeartbeat(turnId, ownership, leaseTtl, nowOverride);
    }

    @Override
    public TurnRecord updateCheckpoint(String turnId, DurableOwnership ownership,
                                       ContinuationCheckpoint checkpoint, Instant nowOverride) {
        return delegate.updateCheckpoint(turnId, ownership, checkpoint, nowOverride);
    }

    @Override
    public TurnRecord suspend(String turnId, DurableOwnership ownership, TurnStatus suspendedStatus,
                              ContinuationCheckpoint checkpoint, Instant nowOverride) {
        return delegate.suspend(turnId, ownership, suspendedStatus, checkpoint, nowOverride);
    }

    @Override
    public TurnRecord yieldForShutdown(String turnId, DurableOwnership ownership, ContinuationCheckpoint checkpoint,
                                       Duration retryDelayIfYieldExhausted, Instant nowOverride) {
        return delegate.yieldForShutdown(turnId, ownership, checkpoint, retryDelayIfYieldExhausted, nowOverride);
    }

    @Override
    public TurnRecord requeueForRetry(String turnId, DurableOwnership ownership, ContinuationCheckpoint checkpoint,
                                      Duration backoffDelay, String errorCode, String errorMessage, Instant nowOverride) {
        return delegate.requeueForRetry(turnId, ownership, checkpoint, backoffDelay, errorCode, errorMessage, nowOverride);
    }

    @Override
    public TurnRecord markTerminal(String turnId, DurableOwnership ownership, TurnStatus terminalStatus,
                                   ContinuationCheckpoint checkpoint, RunTerminationReason terminationReason,
                                   String finalOutputText, String errorCode, String errorMessage, Instant nowOverride) {
        return delegate.markTerminal(turnId, ownership, terminalStatus, checkpoint, terminationReason,
                finalOutputText, errorCode, errorMessage, nowOverride);
    }

    @Override
    public TurnRecord quarantineSessionAndFailTurn(String turnId, DurableOwnership ownership,
                                                   String quarantineReason, String errorCode,
                                                   String errorMessage, Instant nowOverride) {
        return delegate.quarantineSessionAndFailTurn(
                turnId, ownership, quarantineReason, errorCode, errorMessage, nowOverride);
    }

    @Override
    public TurnRecord quarantineSessionAndFailTurn(String turnId, DurableOwnership ownership,
                                                   ContinuationCheckpoint checkpoint, String quarantineReason,
                                                   String errorCode, String errorMessage, Instant nowOverride) {
        return delegate.quarantineSessionAndFailTurn(
                turnId, ownership, checkpoint, quarantineReason, errorCode, errorMessage, nowOverride);
    }

    @Override
    public List<TurnRecord> reclaimStaleRunning(int maxBatchSize, Duration retryBackoff, Instant nowOverride) {
        return delegate.reclaimStaleRunning(maxBatchSize, retryBackoff, nowOverride);
    }

    @Override
    public List<TurnRecord> reclaimStaleRunning(int maxBatchSize, Duration retryBackoff,
                                                int maxCleanupAttempts, Instant nowOverride) {
        return delegate.reclaimStaleRunning(maxBatchSize, retryBackoff, maxCleanupAttempts, nowOverride);
    }

    @Override
    public TurnRecord requestCancel(String turnId, String actorPrincipalId, String reason, Instant nowOverride) {
        return delegate.requestCancel(turnId, actorPrincipalId, reason, nowOverride);
    }

    @Override
    public TurnRecord requestCancel(String turnId, String expectedIncarnation, String actorPrincipalId,
                                    String reason, Instant nowOverride) {
        return delegate.requestCancel(turnId, expectedIncarnation, actorPrincipalId, reason, nowOverride);
    }

    @Override
    public TurnRecord recordApprovalAndResume(String turnId, String approvalId, ApprovalDecision decision,
                                              String actorPrincipalId, String policyFingerprint, Instant nowOverride) {
        return delegate.recordApprovalAndResume(
                turnId, approvalId, decision, actorPrincipalId, policyFingerprint, nowOverride);
    }

    @Override
    public TurnRecord recordApprovalAndResume(String turnId, String expectedIncarnation, String approvalId,
                                              ApprovalDecision decision, String actorPrincipalId,
                                              String policyFingerprint, Instant nowOverride) {
        return delegate.recordApprovalAndResume(turnId, expectedIncarnation, approvalId, decision,
                actorPrincipalId, policyFingerprint, nowOverride);
    }

    @Override
    public boolean isDurableMode(String sessionId) {
        return delegate.isDurableMode(sessionId);
    }

    @Override
    public boolean isQuarantined(String sessionId) {
        return delegate.isQuarantined(sessionId);
    }

    @Override
    public Optional<String> getQuarantineReason(String sessionId) {
        return delegate.getQuarantineReason(sessionId);
    }

    @Override
    public int purgeTerminalBefore(Instant cutoff, int maxBatchSize) {
        return delegate.purgeTerminalBefore(cutoff, maxBatchSize);
    }

    @Override
    public List<PurgedTurn> purgeTerminalTurns(Instant cutoff, int maxBatchSize) {
        return delegate.purgeTerminalTurns(cutoff, maxBatchSize);
    }

    // =========================================================================
    // RFC-033 Interaction Capabilities — Full Verbatim Forwarding
    // =========================================================================

    @Override
    public Instant interactionNow(Instant override) {
        return delegate.interactionNow(override);
    }

    @Override
    public void deferInteractionDispatch(String id, Instant nowOverride) {
        delegate.deferInteractionDispatch(id, nowOverride);
    }

    @Override
    public boolean supportsInteractions() {
        return delegate.supportsInteractions();
    }

    @Override
    public TurnRecord parkInteraction(
            String turnId,
            DurableOwnership ownership,
            ContinuationCheckpoint checkpoint,
            dev.openhusky.core.durable.InteractionParkSpec spec,
            Instant nowOverride
    ) {
        return delegate.parkInteraction(turnId, ownership, checkpoint, spec, nowOverride);
    }

    @Override
    public Optional<dev.openhusky.core.durable.InteractionRecord> getInteraction(String interactionId) {
        return delegate.getInteraction(interactionId);
    }

    @Override
    public Optional<dev.openhusky.core.durable.InteractionRecord> findOpenInteraction(
            String turnId, String expectedIncarnation) {
        return delegate.findOpenInteraction(turnId, expectedIncarnation);
    }

    @Override
    public Optional<dev.openhusky.core.durable.InteractionRecord> findInteractionByInvocation(
            dev.openhusky.core.durable.ToolInvocationId invocationId) {
        return delegate.findInteractionByInvocation(invocationId);
    }

    @Override
    public dev.openhusky.core.durable.InteractionSubmitResult submitInteractionResultAndResume(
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
        return delegate.submitInteractionResultAndResume(
                turnId, expectedIncarnation, interactionId, expectedKind,
                actorId, requestId, payloadDigest, resultJson, nowOverride);
    }

    @Override
    public List<dev.openhusky.core.durable.InteractionRecord> expireDueInteractions(
            int maxBatchSize, Instant nowOverride) {
        return delegate.expireDueInteractions(maxBatchSize, nowOverride);
    }

    @Override
    public List<String> listDueDispatchCandidateIds(int maxBatchSize, int maxAttempts, Instant nowOverride) {
        return delegate.listDueDispatchCandidateIds(maxBatchSize, maxAttempts, nowOverride);
    }

    @Override
    public Optional<dev.openhusky.core.durable.InteractionDispatchClaim> claimInteractionDispatch(
            String interactionId, int maxAttempts, Duration claimTtl, Instant nowOverride) {
        return delegate.claimInteractionDispatch(interactionId, maxAttempts, claimTtl, nowOverride);
    }

    @Override
    public boolean recordDispatchAccepted(String interactionId, String claimToken, Instant nowOverride) {
        return delegate.recordDispatchAccepted(interactionId, claimToken, nowOverride);
    }

    @Override
    public boolean recordDispatchRejected(
            String interactionId, String claimToken, String reasonCode, String errorResultJson, Instant nowOverride) {
        return delegate.recordDispatchRejected(interactionId, claimToken, reasonCode, errorResultJson, nowOverride);
    }

    @Override
    public boolean recordDispatchUncertain(
            String interactionId, String claimToken, String reasonCode, Duration retryDelay, Instant nowOverride) {
        return delegate.recordDispatchUncertain(interactionId, claimToken, reasonCode, retryDelay, nowOverride);
    }

    @Override
    public boolean revokeInteractionDispatch(
            String interactionId, String reasonCode, String errorResultJson, Instant nowOverride) {
        return delegate.revokeInteractionDispatch(interactionId, reasonCode, errorResultJson, nowOverride);
    }
}
