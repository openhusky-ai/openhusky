package io.github.huskyruntime.ai.error;

/**
 * Raised on retryable transient server/network failures (HTTP 408/425/5xx/529, IO timeouts, empty stream).
 */
public final class TransientLlmException extends LlmException {

    public TransientLlmException(String message, String providerId, int statusCode, String responseBody, Throwable cause) {
        super(message, providerId, statusCode, true, responseBody, cause);
    }
}
