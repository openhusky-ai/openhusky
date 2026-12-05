package dev.openhusky.eval;

/**
 * Approval disposition observed for a recorded tool call.
 */
public enum ApprovalOutcome {
    /** Tool was allowed directly by policy (or cached session grant) without prompting a human. */
    AUTO_ALLOWED,
    /** Tool required human approval and was approved with original arguments. */
    APPROVED,
    /** Tool required human approval and was approved with user-modified arguments. */
    APPROVED_MODIFIED,
    /** Tool was rejected by policy or human approver and never executed. */
    DENIED
}
