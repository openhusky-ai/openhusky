package dev.openhusky.core.durable;

import java.util.Objects;

/**
 * Result of persisting an interaction answer or external callback in {@link TurnStore}.
 */
public record InteractionSubmitResult(
        InteractionReceipt receipt,
        boolean idempotentHit,
        TurnRecord turn
) {
    public InteractionSubmitResult {
        receipt = Objects.requireNonNull(receipt, "receipt");
    }
}
