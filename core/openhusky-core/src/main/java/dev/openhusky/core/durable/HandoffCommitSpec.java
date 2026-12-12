package dev.openhusky.core.durable;

import java.util.List;
import java.util.Objects;

/**
 * Atomic handoff specification optionally passed to {@link ToolExecutionJournal#recordFinishedAtomic}
 * so the {@code ProfileChangeEntry} and {@code SKIPPED} journal rows for remaining calls in the same
 * tool batch commit in the exact same transaction as the {@code HandoffTool} result (RFC-028 §6.2).
 */
public record HandoffCommitSpec(
        String targetProfileId,
        String previousProfileId,
        String reason,
        boolean sticky,
        List<SkippedToolSpec> remainingSkippedCalls
) {
    public HandoffCommitSpec {
        targetProfileId = (targetProfileId == null || targetProfileId.isBlank()) ? null : targetProfileId.trim();
        previousProfileId = (previousProfileId == null || previousProfileId.isBlank()) ? null : previousProfileId.trim();
        reason = (reason == null || reason.isBlank()) ? null : reason;
        remainingSkippedCalls = remainingSkippedCalls == null ? List.of() : List.copyOf(remainingSkippedCalls);
    }

    public record SkippedToolSpec(
            ToolInvocationId invocationId,
            int stepIndex,
            String toolName,
            String effectiveArgumentsJson,
            String effectiveArgsDigest,
            String durableIdempotencyKey,
            ToolRecoveryPolicy recoveryPolicySnapshot,
            String skippedReason
    ) {
        public SkippedToolSpec {
            invocationId = Objects.requireNonNull(invocationId, "invocationId");
            toolName = Objects.requireNonNull(toolName, "toolName");
            effectiveArgsDigest = Objects.requireNonNull(effectiveArgsDigest, "effectiveArgsDigest");
            durableIdempotencyKey = Objects.requireNonNull(durableIdempotencyKey, "durableIdempotencyKey");
            recoveryPolicySnapshot = Objects.requireNonNull(recoveryPolicySnapshot, "recoveryPolicySnapshot");
            skippedReason = (skippedReason == null || skippedReason.isBlank())
                    ? "Skipped due to agent handoff" : skippedReason;
        }
    }
}
