package dev.openhusky.core.durable;

/**
 * Thrown when an operation violates session-mode isolation (e.g., direct inline mutation on a
 * durable-mode session, durable adoption on a session with an active inline pending approval or
 * unclosed inline tool batch, or conflicting approval/reconciliation state transitions).
 */
public class DurableSessionConflictException extends DurableException {

    private final String sessionId;

    public DurableSessionConflictException(String sessionId, String message) {
        super("DURABLE_SESSION_CONFLICT", message);
        this.sessionId = sessionId;
    }

    public DurableSessionConflictException(String message) {
        this(null, message);
    }

    public String sessionId() {
        return sessionId;
    }
}
