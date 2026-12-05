package dev.openhusky.agui;

/**
 * Thrown when a suspended HITL approval or target thread cannot be found.
 * Mapped to HTTP {@code 404 Not Found}.
 */
public final class ApprovalNotFoundException extends IllegalStateException {

    public ApprovalNotFoundException(String message) {
        super(message);
    }

    public ApprovalNotFoundException(String message, Throwable cause) {
        super(message, cause);
    }
}
