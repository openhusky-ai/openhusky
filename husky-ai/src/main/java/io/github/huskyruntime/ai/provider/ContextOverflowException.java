package io.github.huskyruntime.ai.provider;

/**
 * Raised when a model provider rejects a request because the prompt exceeded the context window.
 * Allows the AgentLoop to trigger emergency auto-compaction and retry seamlessly.
 */
public final class ContextOverflowException extends RuntimeException {

    public ContextOverflowException(String message) {
        super(message);
    }

    public ContextOverflowException(String message, Throwable cause) {
        super(message, cause);
    }
}
