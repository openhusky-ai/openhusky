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
    private static final int MAX_SANITIZED_ERROR_LENGTH = 512;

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
                record.errorCode(),
                sanitizeMessage(record.errorMessage()),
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

    private static String sanitizeMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String singleLine = raw.replace('\r', ' ').replace('\n', ' ').trim();
        if (singleLine.length() > MAX_SANITIZED_ERROR_LENGTH) {
            return singleLine.substring(0, MAX_SANITIZED_ERROR_LENGTH) + "...";
        }
        return singleLine;
    }
}
