package dev.openhusky.agui;

/**
 * Thrown when a client attempts to start a concurrent AG-UI run on a {@code threadId} that already
 * has an active run in progress. Mapped to HTTP {@code 409 Conflict} by HTTP handlers.
 */
public final class ConcurrentRunException extends IllegalStateException {

    public ConcurrentRunException(String message) {
        super(message);
    }

    public ConcurrentRunException(String message, Throwable cause) {
        super(message, cause);
    }
}
