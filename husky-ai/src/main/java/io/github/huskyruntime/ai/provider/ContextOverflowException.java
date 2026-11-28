package io.github.huskyruntime.ai.provider;

import io.github.huskyruntime.ai.error.LlmException;

/**
 * Raised when a model provider rejects a request because the prompt exceeded the context window.
 * Allows the AgentLoop to trigger emergency auto-compaction and retry seamlessly.
 */
public final class ContextOverflowException extends LlmException {

    public ContextOverflowException(String message) {
        super(message, "unknown", 400, false, message, null);
    }

    public ContextOverflowException(String message, Throwable cause) {
        super(message, "unknown", 400, false, message, cause);
    }

    public ContextOverflowException(String message, String providerId, int statusCode, String responseBody) {
        super(message, providerId, statusCode, false, responseBody, null);
    }
}
