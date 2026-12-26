package dev.openhusky.otel;

import dev.openhusky.ai.provider.LlmInterceptor;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.TurnStore;
import dev.openhusky.core.runtime.AgentRuntime;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Tracer;

import java.util.Objects;

/**
 * Entry point for installing OpenTelemetry GenAI instrumentation on {@link AgentRuntime}
 * and {@link dev.openhusky.ai.provider.LlmClient}.
 *
 * <p>Set the logical agent ID before installation. It supplies the default name when no explicit name is set.</p>
 */
public final class OpenHuskyOtel {

    public static final String INSTRUMENTATION_NAME = "dev.openhusky.otel";

    private OpenHuskyOtel() {}

    /**
     * Installs OpenTelemetry run, step, and tool tracing onto {@code builder} with default configuration.
     */
    public static AgentRuntime.Builder install(AgentRuntime.Builder builder, OpenTelemetry openTelemetry) {
        return install(builder, openTelemetry, OpenHuskyOtelConfig.defaults());
    }

    /**
     * Installs OpenTelemetry run, step, and tool tracing onto {@code builder}.
     */
    public static AgentRuntime.Builder install(
            AgentRuntime.Builder builder,
            OpenTelemetry openTelemetry,
            OpenHuskyOtelConfig config
    ) {
        Objects.requireNonNull(builder, "builder");
        Objects.requireNonNull(openTelemetry, "openTelemetry");
        OpenHuskyOtelConfig effective = withAgentDefault(config, builder.agentId());
        Tracer tracer = openTelemetry.getTracer(INSTRUMENTATION_NAME);
        OtelMetrics metrics = effective.metricsEnabled()
                ? OtelMetrics.create(openTelemetry.getMeter(INSTRUMENTATION_NAME), effective)
                : OtelMetrics.disabled();
        OtelRunState runState = new OtelRunState(tracer, metrics, effective);
        builder.eventListener(runState::onEvent);
        builder.stepInterceptor(runState.stepInterceptor());
        builder.toolInterceptor(runState.toolInterceptor());
        builder.argumentPolicyObserver(metrics::recordArgumentPolicyDecision);
        return builder;
    }

    /**
     * Creates a standalone {@link LlmInterceptor} with default configuration.
     */
    public static LlmInterceptor llmInterceptor(OpenTelemetry openTelemetry) {
        return llmInterceptor(openTelemetry, OpenHuskyOtelConfig.defaults());
    }

    /**
     * Creates a standalone {@link LlmInterceptor} with the supplied configuration.
     */
    public static LlmInterceptor llmInterceptor(OpenTelemetry openTelemetry, OpenHuskyOtelConfig config) {
        Objects.requireNonNull(openTelemetry, "openTelemetry");
        OpenHuskyOtelConfig effective = config != null ? config : OpenHuskyOtelConfig.defaults();
        OtelMetrics metrics = effective.metricsEnabled()
                ? OtelMetrics.create(openTelemetry.getMeter(INSTRUMENTATION_NAME), effective)
                : OtelMetrics.disabled();
        return new OtelLlmInterceptor(openTelemetry.getTracer(INSTRUMENTATION_NAME), metrics, effective);
    }

    /**
     * Creates a low-cardinality {@link OtelDurableTurnObserver} with default configuration.
     */
    public static OtelDurableTurnObserver durableTurnObserver(OpenTelemetry openTelemetry) {
        return durableTurnObserver(openTelemetry, OpenHuskyOtelConfig.defaults());
    }

    /**
     * Creates a low-cardinality {@link OtelDurableTurnObserver} exposing durable turn spans
     * and low-cardinality metrics (never placing {@code turnId} or {@code sessionId} on metric labels).
     */
    public static OtelDurableTurnObserver durableTurnObserver(
            OpenTelemetry openTelemetry,
            OpenHuskyOtelConfig config
    ) {
        return durableTurnObserver(openTelemetry, config, null);
    }

    /** Supply the shared turn store for cluster-wide gauges. Close the observer to unregister them. */
    public static OtelDurableTurnObserver durableTurnObserver(
            OpenTelemetry openTelemetry, OpenHuskyOtelConfig config, TurnStore turnStore
    ) {
        Objects.requireNonNull(openTelemetry, "openTelemetry");
        OpenHuskyOtelConfig effective = config != null ? config : OpenHuskyOtelConfig.defaults();
        Tracer tracer = openTelemetry.getTracer(INSTRUMENTATION_NAME);
        Meter meter = effective.metricsEnabled() ? openTelemetry.getMeter(INSTRUMENTATION_NAME) : null;
        return new OtelDurableTurnObserver(tracer, meter, effective, turnStore);
    }

    /**
     * Installs {@link OtelDurableTurnObserver} onto {@link DurableTurnRuntime.Builder} with default configuration.
     */
    public static DurableTurnRuntime.Builder install(
            DurableTurnRuntime.Builder builder,
            OpenTelemetry openTelemetry
    ) {
        return install(builder, openTelemetry, OpenHuskyOtelConfig.defaults());
    }

    /**
     * Installs {@link OtelDurableTurnObserver} onto {@link DurableTurnRuntime.Builder}.
     */
    public static DurableTurnRuntime.Builder install(
            DurableTurnRuntime.Builder builder,
            OpenTelemetry openTelemetry,
            OpenHuskyOtelConfig config
    ) {
        Objects.requireNonNull(builder, "builder");
        return builder.observer(durableTurnObserver(openTelemetry, withAgentDefault(config, builder.agentId())));
    }

    private static OpenHuskyOtelConfig withAgentDefault(OpenHuskyOtelConfig config, String agentId) {
        OpenHuskyOtelConfig effective = config != null ? config : OpenHuskyOtelConfig.defaults();
        if (effective.agentName() != null || agentId == null) {
            return effective;
        }
        return new OpenHuskyOtelConfig(agentId, effective.captureContent(), effective.recordLifecycleSpanEvents(),
                effective.emitLegacyGenAiSystem(), effective.contentCaptureMode(), effective.maxCapturedChars(),
                effective.trajectoryUriResolver(), effective.metricsEnabled());
    }
}
