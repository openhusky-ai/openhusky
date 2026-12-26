package dev.openhusky.core.durable;

/**
 * Persisted lifecycle state of an {@code openhusky_turn_interactions} row (RFC-033 §4.2).
 */
public enum InteractionState {
    OPEN,
    ANSWERED,
    FAILED,
    EXPIRED,
    CANCELLED,
    UNCERTAIN;

    public boolean isOpen() {
        return this == OPEN;
    }

    public boolean isResolved() {
        return this != OPEN;
    }
}
