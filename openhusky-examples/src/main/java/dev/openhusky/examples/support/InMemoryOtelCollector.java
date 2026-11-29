package dev.openhusky.examples.support;

import dev.openhusky.examples.support.SupportModels.SpanEventView;
import dev.openhusky.examples.support.SupportModels.SpanView;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Real {@link SdkTracerProvider} + bounded {@link SpanProcessor} ring buffer collecting
 * live spans from {@code openhusky-otel} and querying them safely per tenant.
 */
public final class InMemoryOtelCollector implements AutoCloseable {

    private static final int DEFAULT_CAPACITY = 400;
    private static final AttributeKey<String> TENANT_ID = AttributeKey.stringKey("openhusky.tenant.id");
    private static final AttributeKey<String> SESSION_ID = AttributeKey.stringKey("openhusky.session.id");
    private static final AttributeKey<String> RUN_ID = AttributeKey.stringKey("openhusky.run.id");
    private static final AttributeKey<String> OPERATION = AttributeKey.stringKey("gen_ai.operation.name");
    private static final AttributeKey<Long> INPUT_TOKENS = AttributeKey.longKey("gen_ai.usage.input_tokens");
    private static final AttributeKey<Long> OUTPUT_TOKENS = AttributeKey.longKey("gen_ai.usage.output_tokens");

    private final int capacity;
    private final Deque<SpanData> ringBuffer = new ArrayDeque<>();
    private final SdkTracerProvider tracerProvider;
    private final OpenTelemetry openTelemetry;

    public InMemoryOtelCollector() {
        this(DEFAULT_CAPACITY);
    }

    public InMemoryOtelCollector(int capacity) {
        this.capacity = Math.max(32, capacity);
        SpanProcessor processor = new SpanProcessor() {
            @Override
            public void onStart(Context parentContext, ReadWriteSpan span) {
            }

            @Override
            public boolean isStartRequired() {
                return false;
            }

            @Override
            public void onEnd(ReadableSpan span) {
                record(span.toSpanData());
            }

            @Override
            public boolean isEndRequired() {
                return true;
            }
        };
        this.tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(processor)
                .build();
        this.openTelemetry = new OpenTelemetry() {
            @Override
            public SdkTracerProvider getTracerProvider() {
                return tracerProvider;
            }

            @Override
            public ContextPropagators getPropagators() {
                return ContextPropagators.noop();
            }
        };
    }

    public OpenTelemetry openTelemetry() {
        return openTelemetry;
    }

    public List<SpanView> spansForTenant(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return List.of();
        }
        List<SpanData> snapshot;
        synchronized (ringBuffer) {
            snapshot = new ArrayList<>(ringBuffer);
        }
        Set<String> tenantTraces = new HashSet<>();
        for (SpanData sd : snapshot) {
            if (tenantId.equals(sd.getAttributes().get(TENANT_ID))) {
                tenantTraces.add(sd.getTraceId());
            }
        }
        List<SpanView> views = new ArrayList<>();
        for (SpanData sd : snapshot) {
            String spanTenant = sd.getAttributes().get(TENANT_ID);
            boolean belongsToTenant = tenantId.equals(spanTenant)
                    || (spanTenant == null && tenantTraces.contains(sd.getTraceId()));
            if (belongsToTenant) {
                views.add(toView(sd, tenantId));
            }
        }
        return views;
    }

    private void record(SpanData data) {
        synchronized (ringBuffer) {
            while (ringBuffer.size() >= capacity) {
                ringBuffer.removeFirst();
            }
            ringBuffer.addLast(data);
        }
    }

    private static SpanView toView(SpanData sd, String effectiveTenant) {
        Map<String, String> attrs = new LinkedHashMap<>();
        sd.getAttributes().forEach((k, v) -> attrs.put(k.getKey(), String.valueOf(v)));

        List<SpanEventView> events = new ArrayList<>();
        for (EventData ev : sd.getEvents()) {
            Map<String, String> evAttrs = new LinkedHashMap<>();
            ev.getAttributes().forEach((k, v) -> evAttrs.put(k.getKey(), String.valueOf(v)));
            events.add(new SpanEventView(ev.getName(), ev.getEpochNanos(), evAttrs));
        }

        long durationMs = Math.max(0L,
                TimeUnit.NANOSECONDS.toMillis(sd.getEndEpochNanos() - sd.getStartEpochNanos()));
        String parentSpanId = sd.getParentSpanContext().isValid() ? sd.getParentSpanId() : null;
        String spanTenant = sd.getAttributes().get(TENANT_ID);
        return new SpanView(
                sd.getTraceId(),
                sd.getSpanId(),
                parentSpanId,
                sd.getName(),
                sd.getAttributes().get(OPERATION),
                sd.getKind().name(),
                spanTenant != null ? spanTenant : effectiveTenant,
                sd.getAttributes().get(SESSION_ID),
                sd.getAttributes().get(RUN_ID),
                sd.getStartEpochNanos(),
                sd.getEndEpochNanos(),
                durationMs,
                sd.getStatus().getStatusCode().name(),
                sd.getAttributes().get(INPUT_TOKENS),
                sd.getAttributes().get(OUTPUT_TOKENS),
                attrs,
                events
        );
    }

    @Override
    public void close() {
        tracerProvider.close();
    }
}
