package io.github.huskyruntime.ai.error;

/**
 * Raised on non-retryable client request errors (HTTP 4xx other than auth, rate limit, or context overflow).
 */
public final class InvalidRequestException extends LlmException {

    public InvalidRequestException(String message, String providerId, int statusCode, String responseBody, Throwable cause) {
        super(message, providerId, statusCode, false, responseBody, cause);
    }
}
