package dev.openhusky.eval;

/**
 * Lightweight distributed trace correlation snapshot decoupled from OpenTelemetry APIs.
 * Allows {@code openhusky-eval} to link recorded trajectories with OTel spans without
 * introducing a compile-time dependency on {@code io.opentelemetry}.
 */
public record TraceContext(
        String traceId,
        String spanId,
        boolean sampled
) {
    public static final TraceContext NONE = new TraceContext(null, null, false);

    public TraceContext {
        traceId = normalize(traceId);
        spanId = normalize(spanId);
    }

    public boolean isPresent() {
        return traceId != null;
    }

    private static String normalize(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }
}
