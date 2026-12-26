package dev.openhusky.core.policy;

/**
 * Local synchronous argument-level tool permission policy (RFC-034 §2).
 *
 * <p>Implementations MUST be thread-safe, pure, deterministic for the same inputs and rule version,
 * and free of external I/O. Any change to rule semantics or captured configuration MUST bump the
 * rule's stable {@code ruleId}.</p>
 */
@FunctionalInterface
public interface ToolArgumentPolicy {

    /**
     * Metadata key written to {@code PendingApprovalEntry.metadata} for controlled approvals
     * (RFC-034 §4). Internal metadata MUST NOT be exposed verbatim on external protocol responses.
     */
    String METADATA_VERSION_KEY = "openhusky.argPolicy.version";

    /**
     * Evaluates a single tool invocation using the caller's principal, deep read-only arguments,
     * and isolated projected session state. Returning {@code null} or throwing an ordinary runtime
     * exception fails closed to {@link PermissionPolicy.Decision#DENY}.
     */
    PermissionPolicy.Decision evaluate(ToolArgumentRequest request);
}
