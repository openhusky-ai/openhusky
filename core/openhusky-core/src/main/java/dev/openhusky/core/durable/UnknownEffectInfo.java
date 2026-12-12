package dev.openhusky.core.durable;

import java.time.Instant;
import java.util.Objects;

/**
 * Operator-facing summary of a tool invocation with uncertain external side effects awaiting
 * reconciliation (RFC-028 §6.2).
 */
public record UnknownEffectInfo(
        ToolInvocationId invocationId,
        String sessionId,
        int stepIndex,
        String toolName,
        String durableIdempotencyKey,
        String effectiveArgumentsJson,
        String effectiveArgsDigest,
        String approvalId,
        ToolRecoveryPolicy recoveryPolicySnapshot,
        JournalEntryStatus status,
        Instant createdAt,
        Instant updatedAt
) {
    public UnknownEffectInfo {
        invocationId = Objects.requireNonNull(invocationId, "invocationId");
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        toolName = Objects.requireNonNull(toolName, "toolName");
        durableIdempotencyKey = Objects.requireNonNull(durableIdempotencyKey, "durableIdempotencyKey");
        effectiveArgsDigest = Objects.requireNonNull(effectiveArgsDigest, "effectiveArgsDigest");
        recoveryPolicySnapshot = Objects.requireNonNull(recoveryPolicySnapshot, "recoveryPolicySnapshot");
        status = Objects.requireNonNull(status, "status");
    }

    public static UnknownEffectInfo fromJournalEntry(String sessionId, JournalEntry entry) {
        Objects.requireNonNull(entry, "entry");
        return new UnknownEffectInfo(
                entry.invocationId(),
                sessionId,
                entry.stepIndex(),
                entry.toolName(),
                entry.durableIdempotencyKey(),
                entry.effectiveArgumentsJson(),
                entry.effectiveArgsDigest(),
                entry.approvalId(),
                entry.recoveryPolicySnapshot(),
                entry.status(),
                entry.createdAt(),
                entry.updatedAt()
        );
    }
}
