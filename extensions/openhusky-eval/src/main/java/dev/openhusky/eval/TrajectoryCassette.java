package dev.openhusky.eval;

import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.runtime.CancelTiming;
import dev.openhusky.core.runtime.RunTerminationReason;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable, lossless trajectory cassette capturing one complete OpenHusky agent run:
 * rendered LLM requests/responses, tool invocations with null-preserving {@code stateDelta}s,
 * lifecycle events, RFC-016 timings, optional final projected state, and OTel trace correlation.
 */
public record TrajectoryCassette(
        String schemaVersion,
        String trajectoryId,
        String sessionId,
        String runId,
        TraceContext traceContext,
        String agentName,
        String model,
        Instant startedAt,
        Instant finishedAt,
        long durationMs,
        RunTerminationReason terminationReason,
        StopReason stopReason,
        TokenUsage totalUsage,
        CancelTiming cancelTiming,
        List<RecordedStep> steps,
        List<RecordedToolCall> toolCalls,
        List<RecordedLifecycleEvent> lifecycleEvents,
        Map<String, Map<String, Object>> finalState,
        Map<String, Object> metadata
) {
    public static final String CURRENT_SCHEMA_VERSION = "openhusky-cassette-v1";

    public TrajectoryCassette {
        schemaVersion = (schemaVersion == null || schemaVersion.isBlank()) ? CURRENT_SCHEMA_VERSION : schemaVersion;
        trajectoryId = Objects.requireNonNull(trajectoryId, "trajectoryId");
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        runId = runId == null ? trajectoryId : runId;
        traceContext = traceContext == null ? TraceContext.NONE : traceContext;
        startedAt = startedAt == null ? Instant.now() : startedAt;
        finishedAt = finishedAt == null ? startedAt : finishedAt;
        durationMs = Math.max(0L, durationMs);
        terminationReason = terminationReason == null ? RunTerminationReason.COMPLETED : terminationReason;
        stopReason = stopReason == null ? StopReason.END_TURN : stopReason;
        totalUsage = totalUsage == null ? TokenUsage.ZERO : totalUsage;
        steps = steps == null ? List.of() : List.copyOf(steps);
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        lifecycleEvents = lifecycleEvents == null ? List.of() : List.copyOf(lifecycleEvents);
        finalState = unmodifiableNestedMap(finalState);
        metadata = unmodifiableMap(metadata);
    }

    public boolean hasErrors() {
        if (terminationReason != RunTerminationReason.COMPLETED) {
            return true;
        }
        for (RecordedStep step : steps) {
            if (step.hasError()) {
                return true;
            }
        }
        for (RecordedToolCall call : toolCalls) {
            if (call.isError()) {
                return true;
            }
        }
        return false;
    }

    public static Builder builder(String trajectoryId, String sessionId) {
        return new Builder(trajectoryId, sessionId);
    }

    public Builder toBuilder() {
        return new Builder(trajectoryId, sessionId)
                .schemaVersion(schemaVersion)
                .runId(runId)
                .traceContext(traceContext)
                .agentName(agentName)
                .model(model)
                .startedAt(startedAt)
                .finishedAt(finishedAt)
                .durationMs(durationMs)
                .terminationReason(terminationReason)
                .stopReason(stopReason)
                .totalUsage(totalUsage)
                .cancelTiming(cancelTiming)
                .steps(steps)
                .toolCalls(toolCalls)
                .lifecycleEvents(lifecycleEvents)
                .finalState(finalState)
                .metadata(metadata);
    }

    static Map<String, Object> unmodifiableMap(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    static Map<String, Map<String, Object>> unmodifiableNestedMap(Map<String, Map<String, Object>> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Map<String, Object>> copy = new LinkedHashMap<>(source.size());
        for (Map.Entry<String, Map<String, Object>> entry : source.entrySet()) {
            if (entry.getKey() != null) {
                copy.put(entry.getKey(), unmodifiableMap(entry.getValue()));
            }
        }
        return Collections.unmodifiableMap(copy);
    }

    public static final class Builder {
        private String schemaVersion = CURRENT_SCHEMA_VERSION;
        private String trajectoryId;
        private String sessionId;
        private String runId;
        private TraceContext traceContext = TraceContext.NONE;
        private String agentName;
        private String model;
        private Instant startedAt = Instant.now();
        private Instant finishedAt;
        private long durationMs;
        private RunTerminationReason terminationReason = RunTerminationReason.COMPLETED;
        private StopReason stopReason = StopReason.END_TURN;
        private TokenUsage totalUsage = TokenUsage.ZERO;
        private CancelTiming cancelTiming;
        private List<RecordedStep> steps = List.of();
        private List<RecordedToolCall> toolCalls = List.of();
        private List<RecordedLifecycleEvent> lifecycleEvents = List.of();
        private Map<String, Map<String, Object>> finalState = Map.of();
        private Map<String, Object> metadata = Map.of();

        private Builder(String trajectoryId, String sessionId) {
            this.trajectoryId = Objects.requireNonNull(trajectoryId, "trajectoryId");
            this.sessionId = Objects.requireNonNull(sessionId, "sessionId");
            this.runId = trajectoryId;
        }

        public Builder schemaVersion(String schemaVersion) { this.schemaVersion = schemaVersion; return this; }
        public Builder trajectoryId(String trajectoryId) { this.trajectoryId = trajectoryId; return this; }
        public Builder sessionId(String sessionId) { this.sessionId = sessionId; return this; }
        public Builder runId(String runId) { this.runId = runId; return this; }
        public Builder traceContext(TraceContext traceContext) { this.traceContext = traceContext; return this; }
        public Builder agentName(String agentName) { this.agentName = agentName; return this; }
        public Builder model(String model) { this.model = model; return this; }
        public Builder startedAt(Instant startedAt) { this.startedAt = startedAt; return this; }
        public Builder finishedAt(Instant finishedAt) { this.finishedAt = finishedAt; return this; }
        public Builder durationMs(long durationMs) { this.durationMs = durationMs; return this; }
        public Builder terminationReason(RunTerminationReason terminationReason) { this.terminationReason = terminationReason; return this; }
        public Builder stopReason(StopReason stopReason) { this.stopReason = stopReason; return this; }
        public Builder totalUsage(TokenUsage totalUsage) { this.totalUsage = totalUsage; return this; }
        public Builder cancelTiming(CancelTiming cancelTiming) { this.cancelTiming = cancelTiming; return this; }
        public Builder steps(List<RecordedStep> steps) { this.steps = steps; return this; }
        public Builder toolCalls(List<RecordedToolCall> toolCalls) { this.toolCalls = toolCalls; return this; }
        public Builder lifecycleEvents(List<RecordedLifecycleEvent> lifecycleEvents) { this.lifecycleEvents = lifecycleEvents; return this; }
        public Builder finalState(Map<String, Map<String, Object>> finalState) { this.finalState = finalState; return this; }
        public Builder metadata(Map<String, Object> metadata) { this.metadata = metadata; return this; }

        public TrajectoryCassette build() {
            return new TrajectoryCassette(
                    schemaVersion,
                    trajectoryId,
                    sessionId,
                    runId,
                    traceContext,
                    agentName,
                    model,
                    startedAt,
                    finishedAt != null ? finishedAt : startedAt,
                    durationMs,
                    terminationReason,
                    stopReason,
                    totalUsage,
                    cancelTiming,
                    steps,
                    toolCalls,
                    lifecycleEvents,
                    finalState,
                    metadata
            );
        }
    }
}
