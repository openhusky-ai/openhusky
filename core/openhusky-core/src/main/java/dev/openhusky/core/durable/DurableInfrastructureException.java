package dev.openhusky.core.durable;

/**
 * Thrown on transient backing-store / infrastructure failures during durable turn or tool-journal
 * operations.
 *
 * <p>CRITICAL INVARIANT (RFC-028 §6.2): MUST escape {@code ToolInvocationRunner},
 * {@code ToolBatchExecutor}, and {@code ApprovalCheckpointRecovery} without being converted to
 * {@code ToolResult.error(...)} or triggering aborted-batch persistence.</p>
 */
public class DurableInfrastructureException extends DurableException {

    public DurableInfrastructureException(String message) {
        super("DURABLE_INFRASTRUCTURE_ERROR", message);
    }

    public DurableInfrastructureException(String message, Throwable cause) {
        super("DURABLE_INFRASTRUCTURE_ERROR", message, cause);
    }
}
