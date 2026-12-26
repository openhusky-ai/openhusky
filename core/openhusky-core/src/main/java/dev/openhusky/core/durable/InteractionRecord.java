package dev.openhusky.core.durable;

import dev.openhusky.core.interaction.InteractionKind;

import java.time.Instant;
import java.util.Objects;

/**
 * Full persisted row model for {@code openhusky_turn_interactions} (RFC-033 §4.2).
 */
public record InteractionRecord(
        String interactionId,
        String turnId,
        String executionIncarnation,
        String assistantMessageEntryId,
        String toolCallId,
        InteractionKind kind,
        int version,
        String planJson,
        String adapterId,
        String policyFingerprint,
        String activeProfileId,
        InteractionState state,
        InteractionDispatchState dispatchState,
        Instant nextDispatchAt,
        int attempts,
        String claimToken,
        Instant claimUntil,
        String actorId,
        String requestId,
        String payloadDigest,
        String resultJson,
        String reasonCode,
        Instant createdAt,
        Instant expiresAt,
        Instant resolvedAt
) {
    public InteractionRecord {
        interactionId = Objects.requireNonNull(interactionId, "interactionId");
        turnId = Objects.requireNonNull(turnId, "turnId");
        executionIncarnation = Objects.requireNonNull(executionIncarnation, "executionIncarnation");
        assistantMessageEntryId = Objects.requireNonNull(assistantMessageEntryId, "assistantMessageEntryId");
        toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
        kind = Objects.requireNonNull(kind, "kind");
        state = Objects.requireNonNull(state, "state");
        dispatchState = Objects.requireNonNull(dispatchState, "dispatchState");
        planJson = Objects.requireNonNull(planJson, "planJson");
        createdAt = Objects.requireNonNull(createdAt, "createdAt");
        expiresAt = Objects.requireNonNull(expiresAt, "expiresAt");
    }

    public ToolInvocationId invocationId() {
        return new ToolInvocationId(turnId, assistantMessageEntryId, toolCallId);
    }

    public boolean isExpired(Instant now) {
        return !now.isBefore(expiresAt);
    }

    public boolean hasAttemptedDispatch() {
        return attempts > 0 || dispatchState == InteractionDispatchState.SENDING
                || dispatchState == InteractionDispatchState.ACCEPTED;
    }

    public InteractionReceipt toReceipt() {
        if (requestId == null || resolvedAt == null) {
            return null;
        }
        return new InteractionReceipt(requestId, interactionId, resolvedAt);
    }
}
