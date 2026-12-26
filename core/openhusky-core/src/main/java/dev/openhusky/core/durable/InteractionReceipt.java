package dev.openhusky.core.durable;

import java.time.Instant;
import java.util.Objects;

/**
 * Idempotent acceptance receipt returned after a validated user answer or external callback
 * is durably persisted (RFC-033 §6.1).
 */
public record InteractionReceipt(
        String requestId,
        String interactionId,
        Instant acceptedAt
) {
    public InteractionReceipt {
        requestId = Objects.requireNonNull(requestId, "requestId");
        interactionId = Objects.requireNonNull(interactionId, "interactionId");
        acceptedAt = Objects.requireNonNull(acceptedAt, "acceptedAt");
    }
}
