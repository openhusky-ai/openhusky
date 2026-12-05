package dev.openhusky.eval;

/**
 * Pure-Java functional SPI for supplying the current distributed trace context (e.g. from OpenTelemetry)
 * without requiring {@code openhusky-eval} to depend on {@code io.opentelemetry}.
 *
 * <p>Example OTel bridge in application code:</p>
 * <pre>{@code
 * TraceContextSupplier otelSupplier = () -> {
 *     var sc = io.opentelemetry.api.trace.Span.current().getSpanContext();
 *     return sc.isValid()
 *         ? new TraceContext(sc.getTraceId(), sc.getSpanId(), sc.isSampled())
 *         : TraceContext.NONE;
 * };
 * }</pre>
 */
@FunctionalInterface
public interface TraceContextSupplier {

    TraceContext current();

    static TraceContextSupplier none() {
        return () -> TraceContext.NONE;
    }
}
