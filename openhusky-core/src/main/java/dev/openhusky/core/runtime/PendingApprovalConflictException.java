package dev.openhusky.core.runtime;

/**
 * Thrown when {@link PendingApprovalPolicy#REJECT_UNTIL_RESOLVED} blocks a new prompt
 * because the session has an unresolved suspended approval checkpoint.
 */
public class PendingApprovalConflictException extends IllegalStateException {

    private final String sessionId;
    private final String approvalId;

    public PendingApprovalConflictException(String sessionId, String approvalId, String message) {
        super(message);
        this.sessionId = sessionId;
        this.approvalId = approvalId;
    }

    public String sessionId() {
        return sessionId;
    }

    public String approvalId() {
        return approvalId;
    }
}
