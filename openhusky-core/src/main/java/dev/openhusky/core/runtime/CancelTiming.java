package dev.openhusky.core.runtime;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Three-stage cancellation telemetry capturing the elapsed latency from abort acceptance
 * ({@link #cancelAcceptedAt()}) to output stoppage ({@link #outputStoppedAt()}) and final
 * cleanup completion ({@link #cleanupCompletedAt()}).
 */
public record CancelTiming(
        Instant cancelAcceptedAt,
        Instant outputStoppedAt,
        Instant cleanupCompletedAt
) {
    public CancelTiming {
        Objects.requireNonNull(cancelAcceptedAt, "cancelAcceptedAt");
        Objects.requireNonNull(outputStoppedAt, "outputStoppedAt");
        Objects.requireNonNull(cleanupCompletedAt, "cleanupCompletedAt");
    }

    /**
     * Elapsed milliseconds from {@link #cancelAcceptedAt()} to {@link #outputStoppedAt()} (clamped {@code >= 0}).
     */
    public long stopLatencyMs() {
        return Math.max(0L, Duration.between(cancelAcceptedAt, outputStoppedAt).toMillis());
    }

    /**
     * Elapsed milliseconds from {@link #outputStoppedAt()} to {@link #cleanupCompletedAt()} (clamped {@code >= 0}).
     */
    public long cleanupLatencyMs() {
        return Math.max(0L, Duration.between(outputStoppedAt, cleanupCompletedAt).toMillis());
    }
}
