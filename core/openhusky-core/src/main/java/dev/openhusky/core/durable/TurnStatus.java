package dev.openhusky.core.durable;

/**
 * Durable lifecycle status of a queued or active turn (RFC-028 §4.3).
 */
public enum TurnStatus {
    QUEUED,
    RUNNING,
    SUSPENDED_WAITING_APPROVAL,
    SUSPENDED_WAITING_INTERACTION,
    SUSPENDED_UNKNOWN_EFFECT,
    COMPLETED,
    FAILED,
    CANCELLED;

    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED || this == CANCELLED;
    }

    public boolean isSuspended() {
        return this == SUSPENDED_WAITING_APPROVAL
                || this == SUSPENDED_WAITING_INTERACTION
                || this == SUSPENDED_UNKNOWN_EFFECT;
    }

    public boolean isActive() {
        return !isTerminal();
    }
}
