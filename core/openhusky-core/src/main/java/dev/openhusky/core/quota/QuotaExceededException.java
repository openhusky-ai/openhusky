package dev.openhusky.core.quota;

import java.time.Duration;

/**
 * Thrown by {@link QuotaPolicy#acquireRun} when a tenant or principal exceeds its
 * configured concurrency, rate (RPM/TPM), or spend quota before a run starts.
 *
 * <p>Mapped by AG-UI HTTP transports to HTTP {@code 429 Too Many Requests} with an optional
 * {@code Retry-After} header.</p>
 */
public final class QuotaExceededException extends RuntimeException {
    private final String quotaType;
    private final String reason;
    private final Duration retryAfter;

    public QuotaExceededException(String quotaType, String reason, Duration retryAfter) {
        super(formatMessage(quotaType, reason));
        this.quotaType = (quotaType == null || quotaType.isBlank()) ? "QUOTA" : quotaType.trim();
        this.reason = reason != null ? reason : "";
        this.retryAfter = (retryAfter != null && retryAfter.isNegative()) ? Duration.ZERO : retryAfter;
    }

    public QuotaExceededException(String quotaType, String reason) {
        this(quotaType, reason, null);
    }

    public String quotaType() {
        return quotaType;
    }

    public String reason() {
        return reason;
    }

    /** Optional suggested wait duration before retrying, or {@code null} if unspecified. */
    public Duration retryAfter() {
        return retryAfter;
    }

    private static String formatMessage(String quotaType, String reason) {
        String type = (quotaType == null || quotaType.isBlank()) ? "QUOTA" : quotaType.trim();
        return (reason == null || reason.isBlank())
                ? "Quota exceeded (" + type + ")"
                : "Quota exceeded (" + type + "): " + reason;
    }
}
