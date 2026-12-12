package dev.openhusky.otel;

import dev.openhusky.core.durable.ContinuationCheckpoint;
import dev.openhusky.core.durable.DurableOwnership;
import dev.openhusky.core.durable.ReconciliationResolutionType;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnSubmission;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.data.PointData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@link OtelDurableTurnObserver} low-cardinality metrics (zero {@code turnId}/{@code sessionId}
 * labels on any metric point) and durable attempt span attributes
 * ({@code openhusky.turn.id}, {@code openhusky.turn.attempt}, {@code openhusky.turn.recovered}).
 */
class OtelDurableTurnObserverTest {

    private static TurnRecord sampleTurn(String turnId, String sessionId, long generation, int recoveryAttempts) {
        Instant now = Instant.parse("2026-06-01T10:00:00Z");
        TurnSubmission sub = TurnSubmission.builder(sessionId, "test").turnId(turnId).build();
        return new TurnRecord(
                turnId, sessionId, 1L, "tenant-1", "user-1", null, sub.computePayloadDigest(),
                TurnStatus.RUNNING, ContinuationCheckpoint.initial(null, null, null), sub.encodeInputJson(),
                sub.source(), null, null, null, Map.of(),
                generation, recoveryAttempts, 3, 0, 5, "pod-1", generation, now, now,
                false, null, null, null, null, null, now, now, now, null);
    }

    @Test
    void recordsLowCardinalityMetricsAndDurableTurnSpanAttributes() {
        InMemorySpanExporter spanExporter = InMemorySpanExporter.create();
        InMemoryMetricReader metricReader = InMemoryMetricReader.create();
        SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(spanExporter))
                .build();
        SdkMeterProvider meterProvider = SdkMeterProvider.builder()
                .registerMetricReader(metricReader)
                .build();
        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(tracerProvider)
                .setMeterProvider(meterProvider)
                .build();

        try {
            OtelDurableTurnObserver observer = OpenHuskyOtel.durableTurnObserver(
                    sdk, OpenHuskyOtelConfig.builder().agentName("coding-agent").metricsEnabled(true).build());

            TurnRecord t1 = sampleTurn("turn-otel-1", "sess-otel-1", 1L, 0);
            DurableOwnership gen1 = new DurableOwnership("pod-1", 1L, 1L);
            observer.onTurnSubmitted(t1);
            observer.onClaimContention();
            observer.onTurnClaimed(t1, 42L, false);
            observer.onTurnAttemptStarted(t1, gen1);
            observer.onTurnSuspendedUnknownEffect(t1, gen1);

            // Recovery / reconciliation attempt
            observer.onTurnRecovered(t1);
            observer.onTurnReconciled(t1, ReconciliationResolutionType.SUPPLY_RESULT, true);

            TurnRecord t1Attempt2 = sampleTurn("turn-otel-1", "sess-otel-1", 2L, 1);
            DurableOwnership gen2 = new DurableOwnership("pod-2", 2L, 2L);
            observer.onTurnClaimed(t1Attempt2, 15L, true);
            observer.onTurnAttemptStarted(t1Attempt2, gen2);
            observer.onTurnYielded(t1Attempt2, gen2);

            TurnRecord t1Attempt3 = sampleTurn("turn-otel-1", "sess-otel-1", 3L, 1);
            DurableOwnership gen3 = new DurableOwnership("pod-3", 3L, 3L);
            observer.onTurnAttemptStarted(t1Attempt3, gen3);
            observer.onTurnCompleted(t1Attempt3, gen3);

            // Failure, cancel, stale writer, and cleanup
            TurnRecord t2 = sampleTurn("turn-otel-2", "sess-otel-2", 1L, 0);
            DurableOwnership t2Gen1 = new DurableOwnership("pod-1", 1L, 1L);
            observer.onTurnAttemptStarted(t2, t2Gen1);
            observer.onTurnFailed(t2, t2Gen1, "QUOTA_EXCEEDED");

            TurnRecord t3 = sampleTurn("turn-otel-3", "sess-otel-3", 1L, 0);
            observer.onTurnCancelled(t3, null);
            observer.onStaleWriterRejected("turn-otel-1");
            observer.onCleanupDeleted(7);

            // Verify spans carry high-cardinality turn metadata accurately
            List<SpanData> spans = spanExporter.getFinishedSpanItems();
            assertEquals(4, spans.size());

            SpanData firstAttemptSpan = spans.get(0);
            assertEquals("durable_turn", firstAttemptSpan.getName());
            assertEquals("turn-otel-1", firstAttemptSpan.getAttributes().get(OtelDurableTurnObserver.OPENHUSKY_TURN_ID));
            assertEquals(1L, firstAttemptSpan.getAttributes().get(OtelDurableTurnObserver.OPENHUSKY_TURN_ATTEMPT));
            assertEquals(false, firstAttemptSpan.getAttributes().get(OtelDurableTurnObserver.OPENHUSKY_TURN_RECOVERED));

            SpanData recoveredSpan = spans.get(1);
            assertEquals("turn-otel-1", recoveredSpan.getAttributes().get(OtelDurableTurnObserver.OPENHUSKY_TURN_ID));
            assertEquals(2L, recoveredSpan.getAttributes().get(OtelDurableTurnObserver.OPENHUSKY_TURN_ATTEMPT));
            assertEquals(true, recoveredSpan.getAttributes().get(OtelDurableTurnObserver.OPENHUSKY_TURN_RECOVERED));

            // Verify all low-cardinality metrics and STRICT absence of turnId / sessionId labels
            Collection<MetricData> metrics = metricReader.collectAllMetrics();
            for (MetricData md : metrics) {
                for (PointData pt : md.getData().getPoints()) {
                    assertNull(pt.getAttributes().get(AttributeKey.stringKey("openhusky.turn.id")),
                            "Metric " + md.getName() + " MUST NEVER carry openhusky.turn.id");
                    assertNull(pt.getAttributes().get(AttributeKey.stringKey("openhusky.session.id")),
                            "Metric " + md.getName() + " MUST NEVER carry openhusky.session.id");
                    assertNull(pt.getAttributes().get(AttributeKey.stringKey("turnId")),
                            "Metric " + md.getName() + " MUST NEVER carry turnId");
                    assertNull(pt.getAttributes().get(AttributeKey.stringKey("sessionId")),
                            "Metric " + md.getName() + " MUST NEVER carry sessionId");
                }
            }

            assertEquals(1L, longSum(metrics, "openhusky.durable.turns.submitted"));
            assertEquals(1L, longSum(metrics, "openhusky.durable.turns.completed"));
            assertEquals(1L, longSum(metrics, "openhusky.durable.turns.failed"));
            assertEquals(1L, longSum(metrics, "openhusky.durable.turns.cancelled"));
            assertEquals(1L, longSum(metrics, "openhusky.durable.turns.recovered"));
            assertEquals(1L, longSum(metrics, "openhusky.durable.turns.yielded"));
            assertEquals(1L, longSum(metrics, "openhusky.durable.turns.stale_writer_rejected"));
            assertEquals(0L, longSum(metrics, "openhusky.durable.turns.unknown_effects.active"),
                    "Active unknown effects gauge must return to 0 after reconciliation");
            assertEquals(1L, longSum(metrics, "openhusky.durable.turns.claim_contention"));
            assertEquals(7L, longSum(metrics, "openhusky.durable.turns.cleanup_deleted"));

            HistogramPointData queueAge = histogramPoint(metrics, "openhusky.durable.turns.queue_age_ms");
            assertEquals(2L, queueAge.getCount());
            assertEquals(57.0, queueAge.getSum(), 0.001);
        } finally {
            sdk.close();
        }
    }

    private static long longSum(Collection<MetricData> metrics, String name) {
        return metrics.stream()
                .filter(m -> name.equals(m.getName()))
                .flatMap(m -> m.getLongSumData().getPoints().stream())
                .mapToLong(LongPointData::getValue)
                .sum();
    }

    private static HistogramPointData histogramPoint(Collection<MetricData> metrics, String name) {
        return metrics.stream()
                .filter(m -> name.equals(m.getName()))
                .flatMap(m -> m.getHistogramData().getPoints().stream())
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing histogram metric: " + name));
    }
}
