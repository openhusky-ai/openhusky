package dev.openhusky.core.durable;

import dev.openhusky.core.runtime.RunTerminationReason;

import java.time.Instant;
import java.util.Objects;

/**
 * Sanitized external view of a durable turn safe for HTTP / AG-UI exposure (RFC-028 §7.2, §8).
 * Never exposes internal ownership fencing tokens, raw input JSON, or raw stack traces.
 */
public record TurnView(
        String turnId,
        String sessionId,
        long seqNo,
        TurnStatus status,
        ContinuationPhase continuationPhase,
        String source,
        String activeApprovalId,
        String unknownToolCallId,
        boolean cancelRequested,
        RunTerminationReason terminationReason,
        String finalOutputText,
        String errorCode,
        String errorMessage,
        long inputTokens,
        long outputTokens,
        long totalTokens,
        double totalCostUsd,
        Instant createdAt,
        Instant updatedAt,
        Instant startedAt,
        Instant completedAt
) {
    public static TurnView from(TurnRecord record) {
        Objects.requireNonNull(record, "record");
        ContinuationCheckpoint cp = record.checkpoint();
        return new TurnView(
                record.turnId(),
                record.sessionId(),
                record.seqNo(),
                record.status(),
                cp.phase(),
                record.source(),
                cp.activeApprovalId(),
                cp.unknownToolCallId(),
                record.cancelRequested(),
                record.terminationReason(),
                record.finalOutputText(),
                DurableErrorSanitizer.sanitizeMessage(record.errorCode()),
                DurableErrorSanitizer.sanitizeMessage(record.errorMessage()),
                cp.inputTokens(),
                cp.outputTokens(),
                cp.totalTokens(),
                cp.totalCostUsd(),
                record.createdAt(),
                record.updatedAt(),
                record.startedAt(),
                record.completedAt()
        );
    }
}
