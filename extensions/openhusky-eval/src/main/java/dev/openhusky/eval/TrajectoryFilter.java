package dev.openhusky.eval;

import java.time.Duration;
import java.util.Objects;

/**
 * Tail-based filter evaluated on {@code RunFinished} to decide whether a buffered
 * {@link TrajectoryCassette} should be written to the configured {@link TrajectorySink}.
 */
@FunctionalInterface
public interface TrajectoryFilter {

    boolean shouldRecord(TrajectoryCassette cassette);

    static TrajectoryFilter all() {
        return cassette -> true;
    }

    static TrajectoryFilter errorsOnly() {
        return TrajectoryCassette::hasErrors;
    }

    static TrajectoryFilter errorsOrSlow(Duration threshold) {
        Objects.requireNonNull(threshold, "threshold");
        long thresholdMs = Math.max(0L, threshold.toMillis());
        return cassette -> cassette.hasErrors() || cassette.durationMs() >= thresholdMs;
    }

    /**
     * Records a trajectory if the run had errors / non-{@code COMPLETED} termination OR if
     * the correlated distributed trace context was sampled ({@link TraceContext#sampled()}).
     */
    static TrajectoryFilter errorsOrSampled() {
        return cassette -> cassette.hasErrors()
                || (cassette.traceContext() != null && cassette.traceContext().sampled());
    }

    default TrajectoryFilter and(TrajectoryFilter other) {
        Objects.requireNonNull(other, "other");
        return cassette -> this.shouldRecord(cassette) && other.shouldRecord(cassette);
    }

    default TrajectoryFilter or(TrajectoryFilter other) {
        Objects.requireNonNull(other, "other");
        return cassette -> this.shouldRecord(cassette) || other.shouldRecord(cassette);
    }
}
