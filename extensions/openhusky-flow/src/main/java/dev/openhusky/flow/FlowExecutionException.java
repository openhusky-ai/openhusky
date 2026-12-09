package dev.openhusky.flow;

import dev.openhusky.core.runtime.RunTerminationReason;

/**
 * Runtime exception attached to {@link FlowResult#error()} when a flow node fails.
 */
public final class FlowExecutionException extends RuntimeException {

    private final String nodeName;
    private final RunTerminationReason terminationReason;

    public FlowExecutionException(String nodeName, RunTerminationReason terminationReason, String message) {
        super(message);
        this.nodeName = nodeName;
        this.terminationReason = terminationReason;
    }

    public FlowExecutionException(String nodeName, String message, Throwable cause) {
        super(message, cause);
        this.nodeName = nodeName;
        this.terminationReason = null;
    }

    public String nodeName() {
        return nodeName;
    }

    public RunTerminationReason terminationReason() {
        return terminationReason;
    }
}
