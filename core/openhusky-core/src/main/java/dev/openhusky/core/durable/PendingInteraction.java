package dev.openhusky.core.durable;

import dev.openhusky.core.interaction.InteractionKind;
import dev.openhusky.core.interaction.InteractionPlan;

import java.time.Instant;
import java.util.Objects;

/**
 * Redacted client-facing view of a currently open interaction on a turn (RFC-033 §6.2).
 *
 * <p>For {@link InteractionKind#USER}, exposes the validated {@link InteractionPlan.Question};
 * for {@link InteractionKind#EXTERNAL}, hides payload, adapter IDs, and internal tokens.</p>
 */
public record PendingInteraction(
        String interactionId,
        String turnId,
        InteractionKind kind,
        InteractionPlan.Question question,
        Instant expiresAt,
        String status
) {
    public PendingInteraction {
        interactionId = Objects.requireNonNull(interactionId, "interactionId");
        turnId = Objects.requireNonNull(turnId, "turnId");
        kind = Objects.requireNonNull(kind, "kind");
        expiresAt = Objects.requireNonNull(expiresAt, "expiresAt");
        status = (status == null || status.isBlank()) ? "WAITING" : status;
    }
}
