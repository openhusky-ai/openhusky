package dev.openhusky.core.durable;

import dev.openhusky.core.interaction.InteractionKind;

import java.time.Instant;
import java.util.Objects;

/**
 * Atomic specification passed to {@link TurnStore#parkInteraction} when parking a running turn
 * on an {@code InteractionTool} plan (RFC-033 §4.1, §4.2).
 */
public record InteractionParkSpec(
        String interactionId,
        ToolInvocationId invocationId,
        int stepIndex,
        String toolName,
        String approvalId,
        String effectiveArgumentsJson,
        String effectiveArgsDigest,
        ToolRecoveryPolicy recoveryPolicySnapshot,
        InteractionKind kind,
        String planJson,
        String adapterId,
        String policyFingerprint,
        String activeProfileId,
        Instant expiresAt
) {
    public InteractionParkSpec {
        interactionId = Objects.requireNonNull(interactionId, "interactionId");
        invocationId = Objects.requireNonNull(invocationId, "invocationId");
        toolName = Objects.requireNonNull(toolName, "toolName");
        effectiveArgsDigest = Objects.requireNonNull(effectiveArgsDigest, "effectiveArgsDigest");
        recoveryPolicySnapshot = Objects.requireNonNull(recoveryPolicySnapshot, "recoveryPolicySnapshot");
        kind = Objects.requireNonNull(kind, "kind");
        planJson = Objects.requireNonNull(planJson, "planJson");
        expiresAt = Objects.requireNonNull(expiresAt, "expiresAt");
        if (kind == InteractionKind.EXTERNAL && (adapterId == null || adapterId.isBlank())) {
            throw new IllegalArgumentException("EXTERNAL InteractionParkSpec requires non-blank adapterId");
        }
        if (kind == InteractionKind.USER && adapterId != null) {
            throw new IllegalArgumentException("USER InteractionParkSpec must not specify adapterId");
        }
    }
}
