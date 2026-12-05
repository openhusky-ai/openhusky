package dev.openhusky.otel;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmInterceptor;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Standalone {@link LlmInterceptor} emitting OpenTelemetry GenAI {@code chat} client spans.
 */
public final class OtelLlmInterceptor implements LlmInterceptor {

    static final String EVENT_FIRST_TOKEN = "gen_ai.client.first_token";

    static final AttributeKey<String> GEN_AI_OPERATION_NAME = AttributeKey.stringKey("gen_ai.operation.name");
    static final AttributeKey<String> GEN_AI_PROVIDER_NAME = AttributeKey.stringKey("gen_ai.provider.name");
    static final AttributeKey<String> GEN_AI_SYSTEM = AttributeKey.stringKey("gen_ai.system");
    static final AttributeKey<String> GEN_AI_REQUEST_MODEL = AttributeKey.stringKey("gen_ai.request.model");
    static final AttributeKey<Double> GEN_AI_REQUEST_TEMPERATURE = AttributeKey.doubleKey("gen_ai.request.temperature");
    static final AttributeKey<Long> GEN_AI_REQUEST_MAX_TOKENS = AttributeKey.longKey("gen_ai.request.max_tokens");
    static final AttributeKey<String> GEN_AI_RESPONSE_MODEL = AttributeKey.stringKey("gen_ai.response.model");
    static final AttributeKey<List<String>> GEN_AI_RESPONSE_FINISH_REASONS = AttributeKey.stringArrayKey("gen_ai.response.finish_reasons");
    static final AttributeKey<Long> GEN_AI_USAGE_INPUT_TOKENS = AttributeKey.longKey("gen_ai.usage.input_tokens");
    static final AttributeKey<Long> GEN_AI_USAGE_OUTPUT_TOKENS = AttributeKey.longKey("gen_ai.usage.output_tokens");
    static final AttributeKey<Long> GEN_AI_USAGE_CACHE_READ_INPUT_TOKENS = AttributeKey.longKey("gen_ai.usage.cache_read.input_tokens");
    static final AttributeKey<Long> GEN_AI_USAGE_CACHE_CREATION_INPUT_TOKENS = AttributeKey.longKey("gen_ai.usage.cache_creation.input_tokens");
    static final AttributeKey<Long> OPENHUSKY_LLM_TTFT_MS = AttributeKey.longKey("openhusky.llm.ttft_ms");
    static final AttributeKey<Long> OPENHUSKY_LLM_GENERATION_MS = AttributeKey.longKey("openhusky.llm.generation_ms");
    static final AttributeKey<Long> OPENHUSKY_LLM_TOTAL_MS = AttributeKey.longKey("openhusky.llm.total_ms");
    static final AttributeKey<String> ERROR_TYPE = AttributeKey.stringKey("error.type");

    private final Tracer tracer;
    private final OpenHuskyOtelConfig config;

    public OtelLlmInterceptor(OpenTelemetry openTelemetry) {
        this(openTelemetry, OpenHuskyOtelConfig.defaults());
    }

    public OtelLlmInterceptor(OpenTelemetry openTelemetry, OpenHuskyOtelConfig config) {
        this(Objects.requireNonNull(openTelemetry, "openTelemetry").getTracer(OpenHuskyOtel.INSTRUMENTATION_NAME),
                config != null ? config : OpenHuskyOtelConfig.defaults());
    }

    OtelLlmInterceptor(Tracer tracer, OpenHuskyOtelConfig config) {
        this.tracer = Objects.requireNonNull(tracer, "tracer");
        this.config = Objects.requireNonNull(config, "config");
    }

    @Override
    public ChatResponse intercept(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent, Chain next) {
        Span span = startChatSpan(tracer, config, Context.current(), request);
        AtomicLong startNanos = new AtomicLong(System.nanoTime());
        AtomicLong firstTokenNanos = new AtomicLong(0L);
        AtomicBoolean firstTokenEmitted = new AtomicBoolean(false);
        Consumer<StreamEvent> wrappedOnEvent = event -> {
            if (event instanceof StreamEvent.RetryScheduled) {
                startNanos.set(System.nanoTime());
                firstTokenNanos.set(0L);
                firstTokenEmitted.set(false);
            } else if (isFirstTokenEvent(event)) {
                if (firstTokenNanos.compareAndSet(0L, System.nanoTime())
                        && config.recordLifecycleSpanEvents()
                        && firstTokenEmitted.compareAndSet(false, true)) {
                    span.addEvent(EVENT_FIRST_TOKEN);
                }
            }
            if (onEvent != null) {
                onEvent.accept(event);
            }
        };
        try (Scope ignored = span.makeCurrent()) {
            ChatResponse response = next.proceed(request, signal, wrappedOnEvent);
            recordChatResponse(span, request, response);
            return response;
        } catch (Throwable t) {
            recordFailure(span, t);
            throw t;
        } finally {
            recordLlmTimingFromNanos(span, startNanos.get(), firstTokenNanos.get(), System.nanoTime());
            span.end();
        }
    }

    static boolean isFirstTokenEvent(StreamEvent event) {
        return event instanceof StreamEvent.TextDelta
                || event instanceof StreamEvent.ThinkingDelta
                || event instanceof StreamEvent.ToolCallStart
                || event instanceof StreamEvent.ToolCallDelta
                || event instanceof StreamEvent.ToolCallEnd;
    }

    static void recordLlmTimingFromNanos(Span span, long startNanos, long firstTokenNanos, long endNanos) {
        long totalMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(endNanos - startNanos));
        long ttftMs = firstTokenNanos > 0L
                ? Math.max(0L, Math.min(totalMs, TimeUnit.NANOSECONDS.toMillis(firstTokenNanos - startNanos)))
                : totalMs;
        long generationMs = Math.max(0L, totalMs - ttftMs);
        recordLlmTiming(span, ttftMs, generationMs, totalMs);
    }

    static void recordLlmTiming(Span span, long ttftMs, long generationMs, long totalMs) {
        span.setAttribute(OPENHUSKY_LLM_TTFT_MS, Math.max(0L, ttftMs));
        span.setAttribute(OPENHUSKY_LLM_GENERATION_MS, Math.max(0L, generationMs));
        span.setAttribute(OPENHUSKY_LLM_TOTAL_MS, Math.max(0L, totalMs));
    }

    static Span startChatSpan(Tracer tracer, OpenHuskyOtelConfig config, Context parentContext, ChatRequest request) {
        ModelSpec model = request != null ? request.model() : null;
        String modelId = model != null && !model.id().isBlank() ? model.id() : null;
        String spanName = modelId != null ? "chat " + modelId : "chat";

        SpanBuilder sb = tracer.spanBuilder(spanName)
                .setSpanKind(SpanKind.CLIENT)
                .setParent(parentContext != null ? parentContext : Context.current())
                .setAttribute(GEN_AI_OPERATION_NAME, "chat");

        if (model != null) {
            if (!model.provider().isBlank()) {
                sb.setAttribute(GEN_AI_PROVIDER_NAME, model.provider());
                if (config.emitLegacyGenAiSystem()) {
                    sb.setAttribute(GEN_AI_SYSTEM, model.provider());
                }
            }
            if (modelId != null) {
                sb.setAttribute(GEN_AI_REQUEST_MODEL, modelId);
            }
        }
        if (request != null) {
            if (request.temperature() != null) {
                sb.setAttribute(GEN_AI_REQUEST_TEMPERATURE, request.temperature());
            }
            if (request.maxOutputTokens() != null) {
                sb.setAttribute(GEN_AI_REQUEST_MAX_TOKENS, request.maxOutputTokens().longValue());
            }
        }
        return sb.startSpan();
    }

    static void recordChatResponse(Span span, ChatRequest request, ChatResponse response) {
        if (response == null) {
            return;
        }
        String responseModel = !response.modelId().isBlank()
                ? response.modelId()
                : (request != null && request.model() != null ? request.model().id() : "");
        if (!responseModel.isBlank()) {
            span.setAttribute(GEN_AI_RESPONSE_MODEL, responseModel);
        }
        if (response.stopReason() != null) {
            span.setAttribute(GEN_AI_RESPONSE_FINISH_REASONS,
                    List.of(response.stopReason().name().toLowerCase(Locale.ROOT)));
            if (response.stopReason() == StopReason.ERROR) {
                span.setAttribute(ERROR_TYPE, "model_error");
                span.setStatus(StatusCode.ERROR, "Model returned stopReason=ERROR");
            }
        }
        recordUsage(span, response.usage());
    }

    static void recordUsage(Span span, TokenUsage usage) {
        if (usage == null) {
            return;
        }
        span.setAttribute(GEN_AI_USAGE_INPUT_TOKENS, (long) usage.inputTokens());
        span.setAttribute(GEN_AI_USAGE_OUTPUT_TOKENS, (long) usage.outputTokens());
        if (usage.cacheReadTokens() > 0) {
            span.setAttribute(GEN_AI_USAGE_CACHE_READ_INPUT_TOKENS, (long) usage.cacheReadTokens());
        }
        if (usage.cacheWriteTokens() > 0) {
            span.setAttribute(GEN_AI_USAGE_CACHE_CREATION_INPUT_TOKENS, (long) usage.cacheWriteTokens());
        }
    }

    static void recordFailure(Span span, Throwable t) {
        span.recordException(t);
        span.setAttribute(ERROR_TYPE, t.getClass().getName());
        String message = t.getMessage();
        span.setStatus(StatusCode.ERROR, (message != null && !message.isBlank()) ? message : t.getClass().getSimpleName());
    }
}
