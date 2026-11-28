package io.github.huskyruntime.ai.error;

import java.time.Duration;
import java.util.Optional;

/**
 * Raised on HTTP 429 / quota rate limiting, optionally carrying parsed {@code Retry-After}.
 */
public final class RateLimitException extends LlmException {

    private final Duration retryAfter;

    public RateLimitException(String message, String providerId, String responseBody, Duration retryAfter, Throwable cause) {
        super(message, providerId, 429, true, responseBody, cause);
        this.retryAfter = retryAfter;
    }

    public Optional<Duration> retryAfter() {
        return Optional.ofNullable(retryAfter);
    }
}
