package io.github.huskyruntime.ai.error;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.huskyruntime.ai.provider.ContextOverflowException;
import io.github.huskyruntime.ai.transport.ProviderConfig;

import java.net.http.HttpHeaders;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Optional;

/**
 * Maps HTTP error status codes, bodies, and {@code Retry-After} headers into strongly-typed {@link LlmException}s.
 */
public final class HttpErrorClassifier {

    private HttpErrorClassifier() {}

    public static LlmException classify(String providerId, int statusCode, String responseBody, String retryAfterHeader) {
        return classify(providerId, statusCode, responseBody, retryAfterHeader, Clock.systemUTC());
    }

    public static LlmException classifyHeaders(String providerId, int statusCode, String responseBody, HttpHeaders headers) {
        String retryAfterMs = headers != null ? headers.firstValue("retry-after-ms").orElse(null) : null;
        if (retryAfterMs != null && !retryAfterMs.isBlank()) {
            try {
                long ms = Math.max(0L, Math.round(Double.parseDouble(retryAfterMs.trim())));
                if (statusCode == 429) {
                    String msg = formatMessage(providerId, statusCode, responseBody);
                    return new RateLimitException(msg, providerId, responseBody, Duration.ofMillis(ms), null);
                }
            } catch (NumberFormatException ignored) {
                // Fall back to standard Retry-After header.
            }
        }
        String retryAfter = headers != null ? headers.firstValue("retry-after").orElse(null) : null;
        return classify(providerId, statusCode, responseBody, retryAfter, Clock.systemUTC());
    }

    static LlmException classify(
            String providerId,
            int statusCode,
            String responseBody,
            String retryAfterHeader,
            Clock clock
    ) {
        String safeProvider = providerId == null || providerId.isBlank() ? "unknown" : providerId;
        String message = formatMessage(safeProvider, statusCode, responseBody);

        // 1. Context overflow takes precedence on HTTP 400 / 413 / 422.
        if (ContextOverflowDetector.isOverflow(statusCode, responseBody, safeProvider)) {
            return new ContextOverflowException(message, safeProvider, statusCode, responseBody);
        }

        // 2. Authentication / authorization errors (401 / 403).
        if (statusCode == 401 || statusCode == 403) {
            return new AuthException(message, safeProvider, statusCode, responseBody, null);
        }

        // 3. Rate limit (429).
        if (statusCode == 429) {
            Duration retryAfter = parseRetryAfter(retryAfterHeader, clock).orElse(null);
            return new RateLimitException(message, safeProvider, responseBody, retryAfter, null);
        }

        // 4. Transient server / overload errors (408, 425, 5xx, 529 Anthropic overloaded).
        if (statusCode == 408 || statusCode == 425 || statusCode == 529 || (statusCode >= 500 && statusCode < 600)) {
            return new TransientLlmException(message, safeProvider, statusCode, responseBody, null);
        }

        // 5. Remaining 4xx -> non-retryable invalid request.
        if (statusCode >= 400 && statusCode < 500) {
            return new InvalidRequestException(message, safeProvider, statusCode, responseBody, null);
        }

        return new TransientLlmException(message, safeProvider, statusCode, responseBody, null);
    }

    /**
     * Parses HTTP {@code Retry-After} values expressed as integer/decimal seconds or RFC-1123 HTTP-date.
     */
    public static Optional<Duration> parseRetryAfter(String headerValue) {
        return parseRetryAfter(headerValue, Clock.systemUTC());
    }

    static Optional<Duration> parseRetryAfter(String headerValue, Clock clock) {
        if (headerValue == null || headerValue.isBlank()) {
            return Optional.empty();
        }
        String trimmed = headerValue.trim();
        try {
            double seconds = Double.parseDouble(trimmed);
            if (!Double.isFinite(seconds)) {
                return Optional.empty();
            }
            long millis = Math.max(0L, Math.round(seconds * 1000.0));
            return Optional.of(Duration.ofMillis(millis));
        } catch (NumberFormatException ignored) {
            // Try RFC-1123 date format.
        }
        try {
            ZonedDateTime target = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME);
            Duration delta = Duration.between(clock.instant(), target.toInstant());
            return Optional.of(delta.isNegative() ? Duration.ZERO : delta);
        } catch (DateTimeParseException ignored) {
            // Try ISO instant as defensive fallback.
        }
        try {
            Instant target = Instant.parse(trimmed);
            Duration delta = Duration.between(clock.instant(), target);
            return Optional.of(delta.isNegative() ? Duration.ZERO : delta);
        } catch (DateTimeParseException ignored) {
            return Optional.empty();
        }
    }

    static String extractErrorMessage(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return "";
        }
        String trimmed = responseBody.trim();
        if (trimmed.startsWith("{")) {
            try {
                JsonNode root = ProviderConfig.sharedObjectMapper().readTree(trimmed);
                JsonNode err = root.path("error");
                if (err.isObject() && err.hasNonNull("message")) {
                    String type = err.path("type").asText("");
                    String code = err.path("code").asText("");
                    String msg = err.path("message").asText("");
                    if (!type.isEmpty()) {
                        return type + ": " + msg;
                    }
                    if (!code.isEmpty()) {
                        return code + ": " + msg;
                    }
                    return msg;
                }
                if (root.hasNonNull("message")) {
                    return root.path("message").asText();
                }
            } catch (Exception ignored) {
                // Fall back to raw text.
            }
        }
        return trimmed.length() > 400 ? trimmed.substring(0, 400) + "..." : trimmed;
    }

    private static String formatMessage(String providerId, int statusCode, String responseBody) {
        String detail = extractErrorMessage(responseBody);
        if (detail.isEmpty()) {
            return providerId + " API error (" + statusCode + ")";
        }
        return providerId + " API error (" + statusCode + "): " + detail;
    }
}
