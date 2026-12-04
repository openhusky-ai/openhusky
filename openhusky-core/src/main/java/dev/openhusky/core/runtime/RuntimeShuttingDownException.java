package dev.openhusky.core.runtime;

/**
 * Thrown when a new run or session mutation is attempted on an {@link AgentRuntime}
 * that has initiated {@link AgentRuntime#shutdownGracefully(java.time.Duration)}.
 */
public class RuntimeShuttingDownException extends IllegalStateException {

    public RuntimeShuttingDownException(String message) {
        super(message);
    }
}
