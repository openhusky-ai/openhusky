package io.github.huskyruntime.ai.error;

/**
 * Root exception for all normalized LLM transport and provider failures.
 */
public class LlmException extends RuntimeException {

    private final String providerId;
    private final int statusCode;
    private final boolean retryable;
    private final String responseBody;

    public LlmException(String message, String providerId, int statusCode, boolean retryable, String responseBody, Throwable cause) {
        super(message, cause);
        this.providerId = providerId == null ? "unknown" : providerId;
        this.statusCode = statusCode;
        this.retryable = retryable;
        this.responseBody = responseBody;
    }

    public String providerId() {
        return providerId;
    }

    public int statusCode() {
        return statusCode;
    }

    public boolean isRetryable() {
        return retryable;
    }

    public String responseBody() {
        return responseBody;
    }
}
