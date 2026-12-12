package dev.openhusky.core.durable;

import java.time.Instant;
import java.util.Objects;

/**
 * Single persisted write-ahead tool execution journal row (maps 1:1 to
 * {@code openhusky_turn_tool_executions}, RFC-028 §6.1, §6.2, §7.1).
 */
public record JournalEntry(
        ToolInvocationId invocationId,
        int stepIndex,
        String toolName,
        String approvalId,
        String effectiveArgumentsJson,
        String effectiveArgsDigest,
        String durableIdempotencyKey,
        ToolRecoveryPolicy recoveryPolicySnapshot,
        JournalEntryStatus status,
        long executionGeneration,
        long leaseFencingToken,
        String statePatchEntryId,
        boolean statePatchApplied,
        JournalResultPayload resultPayload,
        Instant createdAt,
        Instant updatedAt
) {
    public JournalEntry {
        invocationId = Objects.requireNonNull(invocationId, "invocationId");
        toolName = Objects.requireNonNull(toolName, "toolName");
        effectiveArgsDigest = Objects.requireNonNull(effectiveArgsDigest, "effectiveArgsDigest");
        durableIdempotencyKey = Objects.requireNonNull(durableIdempotencyKey, "durableIdempotencyKey");
        recoveryPolicySnapshot = Objects.requireNonNull(recoveryPolicySnapshot, "recoveryPolicySnapshot");
        status = Objects.requireNonNull(status, "status");
        createdAt = createdAt == null ? Instant.now() : createdAt;
        updatedAt = updatedAt == null ? createdAt : updatedAt;
    }
}
