package dev.openhusky.core.durable;

import dev.openhusky.core.runtime.RunTerminationReason;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Full authoritative persisted state of a durable turn (maps 1:1 to {@code openhusky_turns}).
 *
 * <p>External HTTP / AG-UI endpoints MUST project this through {@link #toView()} rather than
 * exposing raw {@link TurnRecord} fields directly.</p>
 */
public record TurnRecord(
        String turnId,
        String sessionId,
        long seqNo,
        String tenantId,
        String principalId,
        String idempotencyKey,
        String payloadDigest,
        TurnStatus status,
        ContinuationCheckpoint checkpoint,
        String inputJson,
        String source,
        String modelId,
        String providerId,
        String profileId,
        Map<String, Object> metadata,
        long executionGeneration,
        int recoveryAttempts,
        int maxAttempts,
        int yieldCount,
        int maxYields,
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
        Instant createdAt,
        Instant updatedAt,
        Instant startedAt,
        Instant completedAt
) {
    public TurnRecord {
        turnId = Objects.requireNonNull(turnId, "turnId");
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        payloadDigest = Objects.requireNonNull(payloadDigest, "payloadDigest");
        status = Objects.requireNonNull(status, "status");
        checkpoint = Objects.requireNonNull(checkpoint, "checkpoint");
        inputJson = Objects.requireNonNull(inputJson, "inputJson");
        source = (source == null || source.isBlank()) ? TurnSubmission.DEFAULT_SOURCE : source;
        metadata = DurableJsonCodec.nullPreservingUnmodifiableCopy(metadata);
        createdAt = Objects.requireNonNull(createdAt, "createdAt");
        updatedAt = updatedAt == null ? createdAt : updatedAt;
        nextAttemptAt = nextAttemptAt == null ? createdAt : nextAttemptAt;
    }

    public ContinuationPhase continuationPhase() {
        return checkpoint.phase();
    }

    /**
     * Returns {@code true} iff this turn has never been claimed or committed any session entry,
     * qualifying for direct unstarted cancellation (RFC-028 §4.2, §5.3).
     */
    public boolean isGenuinelyUnstarted() {
        return status == TurnStatus.QUEUED
                && executionGeneration == 0L
                && checkpoint.phase() == ContinuationPhase.INITIAL_INPUT_PENDING
                && checkpoint.lastCommittedEntryId() == null;
    }

    public Optional<DurableOwnership> ownership() {
        if (ownerInstanceId == null || ownerInstanceId.isBlank()
                || executionGeneration <= 0L || leaseFencingToken <= 0L) {
            return Optional.empty();
        }
        return Optional.of(new DurableOwnership(ownerInstanceId, executionGeneration, leaseFencingToken));
    }

    public TurnView toView() {
        return TurnView.from(this);
    }
}
