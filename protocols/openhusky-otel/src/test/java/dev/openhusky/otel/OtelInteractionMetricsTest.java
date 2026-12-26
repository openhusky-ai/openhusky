package dev.openhusky.otel;

import dev.openhusky.core.durable.InMemoryTurnStore;
import dev.openhusky.core.durable.TurnStoreMetrics;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import org.junit.jupiter.api.Test;

import java.util.Collection;

import static org.junit.jupiter.api.Assertions.*;

class OtelInteractionMetricsTest {

    @Test
    void emitsLowCardinalityInteractionMetricsAndSeparateGauge() {
        InMemoryMetricReader reader = InMemoryMetricReader.create();
        SdkMeterProvider meterProvider = SdkMeterProvider.builder().registerMetricReader(reader).build();
        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(SdkTracerProvider.builder().build())
                .setMeterProvider(meterProvider)
                .build();

        InMemoryTurnStore store = new InMemoryTurnStore();
        try (OtelDurableTurnObserver obs = OpenHuskyOtel.durableTurnObserver(
                sdk, OpenHuskyOtelConfig.builder().agentName("test-agent").metricsEnabled(true).build(), store)) {
            obs.onInteractionResolved(null, null, "secret-int-id", "USER", "ANSWERED");
            obs.onInteractionExpired(null, "secret-int-id", "EXTERNAL", true);
            obs.onInteractionDispatchAttempt("secret-int-id", "pickup", "ACCEPTED");
            obs.onInteractionIdempotentHit("secret-int-id", "USER");

            Collection<MetricData> metrics = reader.collectAllMetrics();
            assertTrue(metrics.stream().anyMatch(m -> m.getName().equals("openhusky.durable.turns.interactions.suspended")));
            assertTrue(metrics.stream().anyMatch(m -> m.getName().equals("openhusky.durable.interactions.resolved")));
            assertTrue(metrics.stream().anyMatch(m -> m.getName().equals("openhusky.durable.interactions.expired")));
            assertTrue(metrics.stream().anyMatch(m -> m.getName().equals("openhusky.durable.interactions.dispatch_attempts")));
            assertTrue(metrics.stream().anyMatch(m -> m.getName().equals("openhusky.durable.interactions.idempotent_hits")));

            // Verify zero high-cardinality IDs leak into metric attributes
            for (MetricData md : metrics) {
                for (var pt : md.getData().getPoints()) {
                    assertNull(pt.getAttributes().get(AttributeKey.stringKey("turnId")));
                    assertNull(pt.getAttributes().get(AttributeKey.stringKey("sessionId")));
                    assertNull(pt.getAttributes().get(AttributeKey.stringKey("interactionId")));
                }
            }
            assertEquals(0L, TurnStoreMetrics.EMPTY.suspendedInteractionCount());
        } finally {
            meterProvider.close();
        }
    }
}
