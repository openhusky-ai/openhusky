package dev.openhusky.agui;

/**
 * Thrown when a suspended HITL approval decision cannot be applied because the {@code approvalId}
 * has already been claimed, resolved, superseded, or cancelled. Mapped to HTTP {@code 409 Conflict}.
 */
public final class ApprovalConflictException extends IllegalStateException {

    public ApprovalConflictException(String message) {
        super(message);
    }

    public ApprovalConflictException(String message, Throwable cause) {
        super(message, cause);
    }
}
