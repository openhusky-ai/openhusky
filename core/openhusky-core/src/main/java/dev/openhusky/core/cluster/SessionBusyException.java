package dev.openhusky.core.cluster;

/**
 * Thrown when an exclusive {@link SessionLease} cannot be acquired because another
 * active operation already holds the lease for the target session.
 *
 * <p>Extends {@link IllegalStateException} for full backward compatibility with
 * single-node callers catching {@code IllegalStateException}.</p>
 */
public class SessionBusyException extends IllegalStateException {

    private final String sessionId;
    private final String operation;

    public SessionBusyException(String sessionId, String operation, String message) {
        super(message);
        this.sessionId = sessionId;
        this.operation = operation;
    }

    public String sessionId() {
        return sessionId;
    }

    public String operation() {
        return operation;
    }
}
