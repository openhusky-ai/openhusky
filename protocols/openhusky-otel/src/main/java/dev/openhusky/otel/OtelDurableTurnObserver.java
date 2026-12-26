package dev.openhusky.otel;

import dev.openhusky.core.durable.DurableOwnership;
import dev.openhusky.core.durable.DurableTurnObserver;
import dev.openhusky.core.durable.ReconciliationResolutionType;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStore;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.metrics.BatchCallback;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.LongHistogram;
import io.opentelemetry.api.metrics.LongUpDownCounter;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * OpenTelemetry {@link DurableTurnObserver} emitting durable turn attempt spans and strictly
 * low-cardinality metrics (RFC-028 §7.2).
 *
 * <p>Metric attributes NEVER contain high-cardinality identifiers such as {@code turnId} or
 * {@code sessionId}; those identifiers are recorded exclusively on trace spans
 * ({@code openhusky.turn.id}, {@code openhusky.turn.attempt}, {@code openhusky.turn.recovered}).</p>
 */
public final class OtelDurableTurnObserver implements DurableTurnObserver, AutoCloseable {

    private static final int MAX_ERROR_CODE_CHARS = 64;
    private static final List<Long> QUEUE_AGE_MS_BUCKETS = List.of(
            5L, 10L, 25L, 50L, 100L, 250L, 500L, 1000L, 2500L, 5000L, 15000L, 30000L, 60000L, 300000L
    );

    public static final AttributeKey<String> OPENHUSKY_TURN_ID = AttributeKey.stringKey("openhusky.turn.id");
    public static final AttributeKey<Long> OPENHUSKY_TURN_ATTEMPT = AttributeKey.longKey("openhusky.turn.attempt");
    public static final AttributeKey<Long> OPENHUSKY_TURN_GENERATION = AttributeKey.longKey("openhusky.turn.generation");
    public static final AttributeKey<Boolean> OPENHUSKY_TURN_RECOVERED = AttributeKey.booleanKey("openhusky.turn.recovered");
    public static final AttributeKey<String> OPENHUSKY_TURN_PHASE = AttributeKey.stringKey("openhusky.turn.phase");
    public static final AttributeKey<String> OPENHUSKY_TURN_STATUS = AttributeKey.stringKey("openhusky.turn.status");
    public static final AttributeKey<String> OPENHUSKY_SESSION_ID = AttributeKey.stringKey("openhusky.session.id");
    public static final AttributeKey<String> OPENHUSKY_ERROR_CODE = AttributeKey.stringKey("openhusky.error.code");

    private final Tracer tracer;
    private final String agentName;
    private final boolean metricsEnabled;

    private final LongCounter submittedCounter;
    private final LongCounter completedCounter;
    private final LongCounter failedCounter;
    private final LongCounter cancelledCounter;
    private final LongCounter recoveredCounter;
    private final LongCounter yieldedCounter;
    private final LongCounter staleWriterRejectedCounter;
    private final LongCounter interactionResolvedCounter;
    private final LongCounter interactionExpiredCounter;
    private final LongCounter interactionDispatchCounter;
    private final LongCounter interactionIdempotentHitCounter;
    private final LongUpDownCounter localUnknownEffects;
    private final BatchCallback storeGauges;
    private final LongHistogram queueAgeMsHistogram;
    private final LongCounter claimContentionCounter;
    private final LongCounter cleanupDeletedCounter;

    private final ConcurrentHashMap<String, Span> activeAttemptSpans = new ConcurrentHashMap<>();
    private final Set<String> activeUnknownEffectTurns = ConcurrentHashMap.newKeySet();

    OtelDurableTurnObserver(Tracer tracer, Meter meter, OpenHuskyOtelConfig config, TurnStore store) {
        this.tracer = Objects.requireNonNull(tracer, "tracer");
        OpenHuskyOtelConfig effective = config != null ? config : OpenHuskyOtelConfig.defaults();
        this.agentName = effective.agentName();
        this.metricsEnabled = effective.metricsEnabled() && meter != null;

        if (this.metricsEnabled) {
            this.submittedCounter = meter.counterBuilder("openhusky.durable.turns.submitted")
                    .setUnit("{turn}")
                    .setDescription("Count of submitted durable turns")
                    .build();
            this.completedCounter = meter.counterBuilder("openhusky.durable.turns.completed")
                    .setUnit("{turn}")
                    .setDescription("Count of completed durable turns")
                    .build();
            this.failedCounter = meter.counterBuilder("openhusky.durable.turns.failed")
                    .setUnit("{turn}")
                    .setDescription("Count of failed durable turns")
                    .build();
            this.cancelledCounter = meter.counterBuilder("openhusky.durable.turns.cancelled")
                    .setUnit("{turn}")
                    .setDescription("Count of cancelled durable turns")
                    .build();
            this.recoveredCounter = meter.counterBuilder("openhusky.durable.turns.recovered")
                    .setUnit("{turn}")
                    .setDescription("Count of crash-recovered durable turns")
                    .build();
            this.yieldedCounter = meter.counterBuilder("openhusky.durable.turns.yielded")
                    .setUnit("{turn}")
                    .setDescription("Count of cooperatively yielded durable turns")
                    .build();
            this.staleWriterRejectedCounter = meter.counterBuilder("openhusky.durable.turns.stale_writer_rejected")
                    .setUnit("{event}")
                    .setDescription("Count of stale writer rejections across turn/session/stream fencing")
                    .build();
            this.interactionResolvedCounter = meter.counterBuilder("openhusky.durable.interactions.resolved")
                    .setUnit("{interaction}")
                    .setDescription("Count of resolved resumable interactions")
                    .build();
            this.interactionExpiredCounter = meter.counterBuilder("openhusky.durable.interactions.expired")
                    .setUnit("{interaction}")
                    .setDescription("Count of expired resumable interactions")
                    .build();
            this.interactionDispatchCounter = meter.counterBuilder("openhusky.durable.interactions.dispatch_attempts")
                    .setUnit("{attempt}")
                    .setDescription("Count of external interaction dispatch attempts")
                    .build();
            this.interactionIdempotentHitCounter = meter.counterBuilder("openhusky.durable.interactions.idempotent_hits")
                    .setUnit("{hit}")
                    .setDescription("Count of idempotent interaction receipt replays")
                    .build();
            this.localUnknownEffects = store == null
                    ? meter.upDownCounterBuilder("openhusky.durable.turns.unknown_effects.active")
                            .setUnit("{turn}")
                            .setDescription("Locally observed turns suspended with uncertain external tool effects")
                            .build()
                    : null;
            this.storeGauges = store == null ? null : registerStoreGauges(meter, store);
            this.queueAgeMsHistogram = meter.histogramBuilder("openhusky.durable.turns.queue_age_ms")
                    .ofLongs()
                    .setUnit("ms")
                    .setDescription("Queue wait age in milliseconds before a durable turn is claimed")
                    .setExplicitBucketBoundariesAdvice(QUEUE_AGE_MS_BUCKETS)
                    .build();
            this.claimContentionCounter = meter.counterBuilder("openhusky.durable.turns.claim_contention")
                    .setUnit("{event}")
                    .setDescription("Count of worker claim contention retries")
                    .build();
            this.cleanupDeletedCounter = meter.counterBuilder("openhusky.durable.turns.cleanup_deleted")
                    .setUnit("{turn}")
                    .setDescription("Count of expired terminal turns deleted by retention cleanup")
                    .build();
        } else {
            this.submittedCounter = null;
            this.completedCounter = null;
            this.failedCounter = null;
            this.cancelledCounter = null;
            this.recoveredCounter = null;
            this.yieldedCounter = null;
            this.staleWriterRejectedCounter = null;
            this.interactionResolvedCounter = null;
            this.interactionExpiredCounter = null;
            this.interactionDispatchCounter = null;
            this.interactionIdempotentHitCounter = null;
            this.localUnknownEffects = null;
            this.storeGauges = null;
            this.queueAgeMsHistogram = null;
            this.claimContentionCounter = null;
            this.cleanupDeletedCounter = null;
        }
    }

    private BatchCallback registerStoreGauges(Meter meter, TurnStore store) {
        var unknown = meter.gaugeBuilder("openhusky.durable.turns.unknown_effects.active")
                .ofLongs().setUnit("{turn}").buildObserver();
        var approvals = meter.gaugeBuilder("openhusky.durable.turns.approvals.suspended")
                .ofLongs().setUnit("{turn}").buildObserver();
        var interactions = meter.gaugeBuilder("openhusky.durable.turns.interactions.suspended")
                .ofLongs().setUnit("{turn}").buildObserver();
        var cleanup = meter.gaugeBuilder("openhusky.durable.turns.cleanup_backlog")
                .ofLongs().setUnit("{turn}").buildObserver();
        var age = meter.gaugeBuilder("openhusky.durable.turns.oldest_suspension_age_ms")
                .ofLongs().setUnit("ms").buildObserver();
        Attributes attributes = baseMetricAttributes();
        return meter.batchCallback(() -> {
            var metrics = store.queryMetrics(null);
            unknown.record(metrics.activeUnknownEffects(), attributes);
            approvals.record(metrics.suspendedApprovalCount(), attributes);
            interactions.record(metrics.suspendedInteractionCount(), attributes);
            cleanup.record(metrics.cleanupBacklogCount(), attributes);
            age.record(metrics.oldestSuspensionAgeMillis(), attributes);
        }, unknown, approvals, interactions, cleanup, age);
    }

    @Override
    public void close() {
        if (storeGauges != null) {
            storeGauges.close();
        }
    }

    @Override
    public void onTurnSubmitted(TurnRecord turn) {
        if (metricsEnabled) {
            submittedCounter.add(1L, baseMetricAttributes());
        }
    }

    @Override
    public void onInteractionResolved(TurnRecord turn, DurableOwnership ownership,
                                      String interactionId, String kind, String outcomeCode) {
        if (metricsEnabled) {
            AttributesBuilder ab = baseMetricAttributes().toBuilder()
                    .put(AttributeKey.stringKey("kind"), kind != null ? kind : "UNKNOWN")
                    .put(AttributeKey.stringKey("outcome"), outcomeCode != null ? outcomeCode : "RESOLVED");
            interactionResolvedCounter.add(1L, ab.build());
        }
    }

    @Override
    public void onInteractionExpired(TurnRecord turn, String interactionId, String kind, boolean uncertain) {
        if (metricsEnabled) {
            AttributesBuilder ab = baseMetricAttributes().toBuilder()
                    .put(AttributeKey.stringKey("kind"), kind != null ? kind : "UNKNOWN")
                    .put(AttributeKey.stringKey("outcome"), uncertain ? "UNCERTAIN" : "EXPIRED");
            interactionExpiredCounter.add(1L, ab.build());
        }
    }

    @Override
    public void onInteractionDispatchAttempt(String interactionId, String adapterId, String outcomeCode) {
        if (metricsEnabled) {
            AttributesBuilder ab = baseMetricAttributes().toBuilder()
                    .put(AttributeKey.stringKey("outcome"), outcomeCode != null ? outcomeCode : "UNKNOWN");
            interactionDispatchCounter.add(1L, ab.build());
        }
    }

    @Override
    public void onInteractionIdempotentHit(String interactionId, String kind) {
        if (metricsEnabled) {
            AttributesBuilder ab = baseMetricAttributes().toBuilder()
                    .put(AttributeKey.stringKey("kind"), kind != null ? kind : "UNKNOWN");
            interactionIdempotentHitCounter.add(1L, ab.build());
        }
    }

    @Override
    public void onTurnClaimed(TurnRecord turn, long queueAgeMs, boolean recovered) {
        if (metricsEnabled) {
            queueAgeMsHistogram.record(Math.max(0L, queueAgeMs), baseMetricAttributes());
        }
    }

    @Override
    public void onClaimContention() {
        if (metricsEnabled) {
            claimContentionCounter.add(1L, baseMetricAttributes());
        }
    }

    @Override
    public void onTurnAttemptStarted(TurnRecord turn, DurableOwnership ownership) {
        if (turn == null || ownership == null) {
            return;
        }
        boolean recovered = turn.executionGeneration() > 1L || turn.recoveryAttempts() > 0;
        long attempt = (long) turn.recoveryAttempts() + 1L;

        SpanBuilder sb = tracer.spanBuilder("durable_turn")
                .setSpanKind(SpanKind.INTERNAL)
                .setAttribute(OPENHUSKY_TURN_ID, turn.turnId())
                .setAttribute(OPENHUSKY_SESSION_ID, turn.sessionId())
                .setAttribute(OPENHUSKY_TURN_ATTEMPT, attempt)
                .setAttribute(OPENHUSKY_TURN_GENERATION, ownership.executionGeneration())
                .setAttribute(OPENHUSKY_TURN_RECOVERED, recovered)
                .setAttribute(OPENHUSKY_TURN_PHASE, turn.checkpoint().phase().name());
        if (agentName != null && !agentName.isBlank()) {
            sb.setAttribute(OtelMetrics.GEN_AI_AGENT_NAME, agentName);
        }
        Span span = sb.startSpan();
        Span previous = activeAttemptSpans.put(attemptKey(turn.turnId(), ownership.executionGeneration()), span);
        if (previous != null) {
            previous.end();
        }
    }

    @Override
    public void onTurnCompleted(TurnRecord turn, DurableOwnership ownership) {
        clearUnknownEffectIfTracked(turn != null ? turn.turnId() : null);
        if (metricsEnabled) {
            completedCounter.add(1L, baseMetricAttributes());
        }
        endAttemptSpan(turn, ownership, "COMPLETED", false, null);
    }

    @Override
    public void onTurnFailed(TurnRecord turn, DurableOwnership ownership, String errorCode) {
        clearUnknownEffectIfTracked(turn != null ? turn.turnId() : null);
        String safeCode = normalizeErrorCode(errorCode);
        if (metricsEnabled) {
            AttributesBuilder attrs = baseMetricAttributesBuilder();
            attrs.put(OPENHUSKY_ERROR_CODE, safeCode);
            failedCounter.add(1L, attrs.build());
        }
        endAttemptSpan(turn, ownership, "FAILED", true, safeCode);
    }

    @Override
    public void onTurnCancelled(TurnRecord turn, DurableOwnership ownership) {
        clearUnknownEffectIfTracked(turn != null ? turn.turnId() : null);
        if (metricsEnabled) {
            cancelledCounter.add(1L, baseMetricAttributes());
        }
        endAttemptSpan(turn, ownership, "CANCELLED", false, null);
    }

    @Override
    public void onTurnRecovered(TurnRecord turn) {
        if (metricsEnabled) {
            recoveredCounter.add(1L, baseMetricAttributes());
        }
    }

    @Override
    public void onTurnYielded(TurnRecord turn, DurableOwnership ownership) {
        if (metricsEnabled) {
            yieldedCounter.add(1L, baseMetricAttributes());
        }
        endAttemptSpan(turn, ownership, "YIELDED", false, null);
    }

    @Override
    public void onTurnSuspendedWaitingApproval(TurnRecord turn, DurableOwnership ownership) {
        endAttemptSpan(turn, ownership, "SUSPENDED_WAITING_APPROVAL", false, null);
    }

    @Override
    public void onTurnSuspendedUnknownEffect(TurnRecord turn, DurableOwnership ownership) {
        if (localUnknownEffects != null && turn != null && activeUnknownEffectTurns.add(turn.turnId())) {
            localUnknownEffects.add(1L, baseMetricAttributes());
        }
        endAttemptSpan(turn, ownership, "SUSPENDED_UNKNOWN_EFFECT", false, null);
    }

    @Override
    public void onTurnRequeuedForRetry(TurnRecord turn, DurableOwnership ownership, String errorCode) {
        endAttemptSpan(turn, ownership, "REQUEUED_FOR_RETRY", false, normalizeErrorCode(errorCode));
    }

    @Override
    public void onTurnReconciled(TurnRecord turn,
                                 ReconciliationResolutionType resolutionType,
                                 boolean turnResumed) {
        if (turnResumed && turn != null) {
            clearUnknownEffectIfTracked(turn.turnId());
        }
    }

    @Override
    public void onStaleWriterRejected(String turnId) {
        if (metricsEnabled) {
            staleWriterRejectedCounter.add(1L, baseMetricAttributes());
        }
        if (turnId != null) {
            String prefix = turnId + "#";
            for (String key : activeAttemptSpans.keySet()) {
                if (key.startsWith(prefix)) {
                    Span span = activeAttemptSpans.remove(key);
                    if (span != null) {
                        span.setAttribute(OPENHUSKY_TURN_STATUS, "LEASE_LOST");
                        span.end();
                    }
                }
            }
        }
    }

    @Override
    public void onCleanupDeleted(int deletedCount) {
        if (metricsEnabled && deletedCount > 0) {
            cleanupDeletedCounter.add(deletedCount, baseMetricAttributes());
        }
    }

    private void clearUnknownEffectIfTracked(String turnId) {
        if (localUnknownEffects != null && turnId != null && activeUnknownEffectTurns.remove(turnId)) {
            localUnknownEffects.add(-1L, baseMetricAttributes());
        }
    }

    private void endAttemptSpan(TurnRecord turn,
                                DurableOwnership ownership,
                                String status,
                                boolean error,
                                String errorCode) {
        if (turn == null || ownership == null) {
            return;
        }
        Span span = activeAttemptSpans.remove(attemptKey(turn.turnId(), ownership.executionGeneration()));
        if (span == null) {
            return;
        }
        span.setAttribute(OPENHUSKY_TURN_STATUS, status);
        if (errorCode != null) {
            span.setAttribute(OPENHUSKY_ERROR_CODE, errorCode);
        }
        if (error) {
            span.setStatus(StatusCode.ERROR, errorCode != null ? errorCode : "Durable turn failed");
        }
        span.end();
    }

    private Attributes baseMetricAttributes() {
        return baseMetricAttributesBuilder().build();
    }

    private AttributesBuilder baseMetricAttributesBuilder() {
        AttributesBuilder builder = Attributes.builder();
        if (agentName != null && !agentName.isBlank()) {
            builder.put(OtelMetrics.GEN_AI_AGENT_NAME, agentName);
        }
        return builder;
    }

    private static String attemptKey(String turnId, long generation) {
        return turnId + "#" + generation;
    }

    private static String normalizeErrorCode(String code) {
        if (code == null || code.isBlank()) {
            return "UNKNOWN";
        }
        String trimmed = code.trim();
        return trimmed.length() <= MAX_ERROR_CODE_CHARS
                ? trimmed
                : trimmed.substring(0, MAX_ERROR_CODE_CHARS);
    }
}
