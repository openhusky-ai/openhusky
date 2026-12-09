package dev.openhusky.otel;

import dev.openhusky.ai.provider.LlmInterceptor;
import dev.openhusky.core.runtime.AgentRuntime;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Tracer;

import java.util.Objects;

/**
 * Entry point for installing OpenTelemetry GenAI instrumentation on {@link AgentRuntime}
 * and {@link dev.openhusky.ai.provider.LlmClient}.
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
        OpenHuskyOtelConfig effective = config != null ? config : OpenHuskyOtelConfig.defaults();
        Tracer tracer = openTelemetry.getTracer(INSTRUMENTATION_NAME);
        OtelMetrics metrics = effective.metricsEnabled()
                ? OtelMetrics.create(openTelemetry.getMeter(INSTRUMENTATION_NAME), effective)
                : OtelMetrics.disabled();
        OtelRunState runState = new OtelRunState(tracer, metrics, effective);
        builder.eventListener(runState::onEvent);
        builder.stepInterceptor(runState.stepInterceptor());
        builder.toolInterceptor(runState.toolInterceptor());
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
}
