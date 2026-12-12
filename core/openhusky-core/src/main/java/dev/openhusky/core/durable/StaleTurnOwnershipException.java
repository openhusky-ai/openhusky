package dev.openhusky.core.durable;

/**
 * Thrown when a running-turn or tool-journal write fails authoritative ownership / fencing-token
 * validation, signaling the worker to trip {@code AbortCause.LEASE_LOST} immediately (RFC-028 §4.1).
 */
public class StaleTurnOwnershipException extends DurableException {

    private final String turnId;
    private final DurableOwnership expectedOwnership;

    public StaleTurnOwnershipException(String turnId, DurableOwnership expectedOwnership, String message) {
        super("STALE_TURN_OWNERSHIP", message);
        this.turnId = turnId;
        this.expectedOwnership = expectedOwnership;
    }

    public StaleTurnOwnershipException(String turnId, DurableOwnership expectedOwnership, String message, Throwable cause) {
        super("STALE_TURN_OWNERSHIP", message, cause);
        this.turnId = turnId;
        this.expectedOwnership = expectedOwnership;
    }

    public String turnId() {
        return turnId;
    }

    public DurableOwnership expectedOwnership() {
        return expectedOwnership;
    }
}
