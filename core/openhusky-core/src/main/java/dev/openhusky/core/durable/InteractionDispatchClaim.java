package dev.openhusky.core.durable;

import java.time.Instant;
import java.util.Objects;

/**
 * Claimed external interaction dispatch lease (RFC-033 §5.1).
 */
public record InteractionDispatchClaim(
        InteractionRecord interaction,
        String sessionId,
        String tenantId,
        String principalId,
        String durableIdempotencyKey,
        String claimToken,
        Instant claimUntil,
        int attemptNumber,
        boolean finalAttempt
) {
    public InteractionDispatchClaim {
        interaction = Objects.requireNonNull(interaction, "interaction");
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        durableIdempotencyKey = Objects.requireNonNull(durableIdempotencyKey, "durableIdempotencyKey");
        claimToken = Objects.requireNonNull(claimToken, "claimToken");
        claimUntil = Objects.requireNonNull(claimUntil, "claimUntil");
    }
}
