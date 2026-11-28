package io.github.huskyruntime.ai.error;

/**
 * Raised on authentication or authorization failures (HTTP 401/403). Never retried on the same key.
 */
public final class AuthException extends LlmException {

    public AuthException(String message, String providerId, int statusCode, String responseBody, Throwable cause) {
        super(message, providerId, statusCode, false, responseBody, cause);
    }
}
