package dev.openhusky.eval;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.interceptor.StepInterceptor;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * Lossless per-run trajectory recorder wired into OpenHusky's three-track runtime
 * ({@link StepInterceptor}, {@link ToolInterceptor}, and {@link AgentEvent} listener).
 *
 * <p>Buffers in-flight run data in memory, releases it unconditionally on {@code RunFinished},
 * applies {@link TrajectoryRedactor}, evaluates {@link TrajectoryFilter} (tail-based sampling),
 * and writes accepted cassettes to the configured {@link TrajectorySink}.</p>
 */
public final class TrajectoryRecorder {

    private static final int MAX_TRACKED_TRAJECTORY_IDS = 10_000;

    private final TrajectorySink sink;
    private final TrajectoryRecorderConfig config;
    private final ConcurrentHashMap<String, ActiveTrajectory> activeRuns = new ConcurrentHashMap<>();
    private final ReentrantLock recordedIdsLock = new ReentrantLock();
    private final Map<String, String> recordedTrajectoryIdsByRun = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > MAX_TRACKED_TRAJECTORY_IDS;
        }
    };

    public TrajectoryRecorder(TrajectorySink sink) {
        this(sink, TrajectoryRecorderConfig.defaults());
    }

    public TrajectoryRecorder(TrajectorySink sink, TrajectoryRecorderConfig config) {
        this.sink = Objects.requireNonNull(sink, "sink");
        this.config = config != null ? config : TrajectoryRecorderConfig.defaults();
    }

    public BiConsumer<EventContext, AgentEvent> eventListener() {
        return this::onEvent;
    }

    public StepInterceptor stepInterceptor() {
        return this::interceptStep;
    }

    public ToolInterceptor toolInterceptor() {
        return this::interceptTool;
    }

    /**
     * Returns the number of runs currently buffered in memory (should return to 0 once all runs finish).
     */
    public int activeRunCount() {
        return activeRuns.size();
    }

    /**
     * Returns the recorded {@code trajectoryId} for {@code runId} if that run passed the
     * {@link TrajectoryFilter} and was emitted to the sink (bounded LRU of the latest
     * {@value #MAX_TRACKED_TRAJECTORY_IDS} recorded runs).
     */
    public Optional<String> recordedTrajectoryId(String runId) {
        if (runId == null) {
            return Optional.empty();
        }
        recordedIdsLock.lock();
        try {
            return Optional.ofNullable(recordedTrajectoryIdsByRun.get(runId));
        } finally {
            recordedIdsLock.unlock();
        }
    }

    /**
     * Convenience helper producing a {@code trajectoryUriResolver} suitable for
     * {@code OpenHuskyOtelConfig.Builder#trajectoryUriResolver(Function)}: returns a formatted URI
     * only when {@code runId} passed {@link TrajectoryFilter} and was actually recorded.
     *
     * <p>When combining with {@code OpenHuskyOtel.install(...)}, install the recorder before
     * {@code OpenHuskyOtel} so {@code RunFinished} populates the recorded ID prior to span completion.</p>
     */
    public Function<String, String> trajectoryUriResolver(Function<String, String> trajectoryIdToUri) {
        Objects.requireNonNull(trajectoryIdToUri, "trajectoryIdToUri");
        return runId -> {
            if (runId == null) {
                return null;
            }
            String trajectoryId;
            recordedIdsLock.lock();
            try {
                trajectoryId = recordedTrajectoryIdsByRun.get(runId);
            } finally {
                recordedIdsLock.unlock();
            }
            return trajectoryId != null ? trajectoryIdToUri.apply(trajectoryId) : null;
        };
    }

    private ChatResponse interceptStep(StepInterceptor.Context ctx, StepInterceptor.Chain next) {
        ActiveTrajectory active = ctx.runId() != null ? activeRuns.get(ctx.runId()) : null;
        if (active == null) {
            return next.proceed(ctx);
        }
        active.currentStepIndex.set(ctx.stepIndex());
        Instant startedAt = Instant.now();
        long startNanos = System.nanoTime();
        RecordedRequest recordedRequest = RecordedRequest.from(ctx.request());
        if (recordedRequest != null && recordedRequest.model() != null) {
            active.setModelIfAbsent(recordedRequest.model().id());
        }
        try {
            ChatResponse response = next.proceed(ctx);
            long durationMs = elapsedMillis(startNanos);
            if (response != null && response.modelId() != null && !response.modelId().isBlank()) {
                active.setModel(response.modelId());
            }
            active.addStep(new RecordedStep(
                    ctx.stepIndex(),
                    startedAt,
                    durationMs,
                    durationMs,
                    0L,
                    recordedRequest,
                    response,
                    null,
                    null
            ));
            return response;
        } catch (RuntimeException ex) {
            long durationMs = elapsedMillis(startNanos);
            active.addStep(new RecordedStep(
                    ctx.stepIndex(),
                    startedAt,
                    durationMs,
                    durationMs,
                    0L,
                    recordedRequest,
                    null,
                    ex.getClass().getName(),
                    ex.getMessage()
            ));
            throw ex;
        }
    }

    private ToolResult interceptTool(ToolInterceptor.Invocation invocation, ToolInterceptor.Chain next) {
        ToolContext tc = invocation.context();
        ActiveTrajectory active = tc.runId() != null ? activeRuns.get(tc.runId()) : null;
        if (active == null) {
            return next.proceed(invocation);
        }
        String toolName = invocation.tool().spec().name();
        String toolCallId = tc.toolCallId();
        int stepIndex = active.toolStepIndex(toolCallId);
        String rawArgs = active.rawArgumentsOrSerialize(toolCallId, invocation.arguments());
        String canonicalArgs = CanonicalJson.canonicalize(rawArgs, config.canonicalIgnoredArgPaths());
        ApprovalInfo approvalInfo = active.approvalFor(toolCallId);
        ApprovalOutcome outcome = approvalInfo != null
                ? (approvalInfo.modified ? ApprovalOutcome.APPROVED_MODIFIED : ApprovalOutcome.APPROVED)
                : ApprovalOutcome.AUTO_ALLOWED;
        String effectiveArgs = (approvalInfo != null && approvalInfo.modified)
                ? approvalInfo.effectiveArgumentsJson
                : null;
        long approvalWaitMs = tc.attribute(ToolContext.ATTR_APPROVAL_WAIT_MS, Number.class)
                .map(Number::longValue)
                .map(v -> Math.max(0L, v))
                .orElse(0L);
        boolean eager = tc.attribute(ToolContext.ATTR_EAGER, Boolean.class).orElse(false);

        long execStartNanos = System.nanoTime();
        try {
            ToolResult result = next.proceed(invocation);
            long executionMs = elapsedMillis(execStartNanos);
            active.recordToolCall(new RecordedToolCall(
                    stepIndex,
                    toolCallId,
                    toolName,
                    rawArgs,
                    canonicalArgs,
                    effectiveArgs,
                    outcome,
                    approvalWaitMs,
                    executionMs,
                    eager,
                    result,
                    null,
                    null
            ));
            return result;
        } catch (RuntimeException ex) {
            long executionMs = elapsedMillis(execStartNanos);
            active.recordToolCall(new RecordedToolCall(
                    stepIndex,
                    toolCallId,
                    toolName,
                    rawArgs,
                    canonicalArgs,
                    effectiveArgs,
                    outcome,
                    approvalWaitMs,
                    executionMs,
                    eager,
                    null,
                    ex.getClass().getName(),
                    ex.getMessage()
            ));
            throw ex;
        }
    }

    private void onEvent(EventContext eventContext, AgentEvent event) {
        if (event instanceof AgentEvent.RunStarted rs) {
            TraceContext traceContext = safeTraceContext();
            String modelId = eventContext != null && eventContext.model() != null
                    ? eventContext.model().id()
                    : null;
            ActiveTrajectory active = new ActiveTrajectory(
                    rs.sessionId(),
                    rs.runId(),
                    rs.timestamp(),
                    traceContext,
                    modelId,
                    config.canonicalIgnoredArgPaths()
            );
            active.addLifecycleEvent("RunStarted", rs.timestamp(), Map.of(
                    "sessionId", rs.sessionId(),
                    "runId", rs.runId()
            ));
            activeRuns.put(rs.runId(), active);
        } else if (event instanceof AgentEvent.StepStarted ss) {
            ActiveTrajectory active = activeRuns.get(ss.runId());
            if (active != null) {
                active.currentStepIndex.set(ss.stepIndex());
            }
        } else if (event instanceof AgentEvent.StepFinished sf) {
            ActiveTrajectory active = activeRuns.get(sf.runId());
            if (active != null) {
                active.updateStepTimings(sf.stepIndex(), sf.totalMs(), sf.ttftMs(), sf.generationMs());
                Map<String, Object> attrs = new LinkedHashMap<>();
                attrs.put("stepIndex", sf.stepIndex());
                attrs.put("ttftMs", sf.ttftMs());
                attrs.put("generationMs", sf.generationMs());
                attrs.put("totalMs", sf.totalMs());
                if (sf.usage() != null) {
                    attrs.put("inputTokens", sf.usage().inputTokens());
                    attrs.put("outputTokens", sf.usage().outputTokens());
                }
                active.addLifecycleEvent("StepFinished", sf.timestamp(), attrs);
            }
        } else if (event instanceof AgentEvent.ToolCallStarted tcs) {
            ActiveTrajectory active = activeRuns.get(tcs.runId());
            if (active != null) {
                active.onToolCallStarted(tcs.toolCallId(), tcs.argumentsJson());
            }
        } else if (event instanceof AgentEvent.ApprovalRequested ar) {
            ActiveTrajectory active = activeRuns.get(ar.runId());
            if (active != null) {
                active.onApprovalRequested(ar.approvalId(), ar.toolCallId());
            }
        } else if (event instanceof AgentEvent.ApprovalResolved ar) {
            ActiveTrajectory active = activeRuns.get(ar.runId());
            if (active != null) {
                active.onApprovalResolved(ar.approvalId(), ar.approved(), ar.modified(), ar.effectiveArgumentsJson());
                Map<String, Object> attrs = new LinkedHashMap<>();
                attrs.put("approvalId", ar.approvalId());
                attrs.put("toolName", ar.toolName());
                attrs.put("approved", ar.approved());
                attrs.put("modified", ar.modified());
                if (ar.reason() != null) {
                    attrs.put("reason", ar.reason());
                }
                active.addLifecycleEvent("ApprovalResolved", ar.timestamp(), attrs);
            }
        } else if (event instanceof AgentEvent.ToolCallFinished tcf) {
            ActiveTrajectory active = activeRuns.get(tcf.runId());
            if (active != null) {
                active.onToolCallFinished(tcf);
                Map<String, Object> attrs = new LinkedHashMap<>();
                attrs.put("toolCallId", tcf.toolCallId());
                attrs.put("toolName", tcf.toolName());
                attrs.put("isError", tcf.isError());
                attrs.put("durationMs", tcf.durationMs());
                attrs.put("approvalWaitMs", tcf.approvalWaitMs());
                attrs.put("executionMs", tcf.executionMs());
                attrs.put("eagerlyExecuted", tcf.eagerlyExecuted());
                active.addLifecycleEvent("ToolCallFinished", tcf.timestamp(), attrs);
            }
        } else if (event instanceof AgentEvent.StateDelta sd) {
            ActiveTrajectory active = activeRuns.get(sd.runId());
            if (active != null && config.captureFinalState()) {
                active.applyStateDelta(sd.namespace(), sd.patch());
            }
        } else if (event instanceof AgentEvent.SteeringApplied sa) {
            ActiveTrajectory active = activeRuns.get(sa.runId());
            if (active != null) {
                Map<String, Object> attrs = new LinkedHashMap<>();
                attrs.put("steeringText", sa.steeringText());
                attrs.put("skippedToolsCount", sa.skippedToolsCount());
                active.addLifecycleEvent("SteeringApplied", sa.timestamp(), attrs);
            }
        } else if (event instanceof AgentEvent.CompactionApplied ca) {
            ActiveTrajectory active = activeRuns.get(ca.runId());
            if (active != null) {
                active.addLifecycleEvent("CompactionApplied", ca.timestamp(), Map.of(
                        "messagesBefore", ca.messagesBefore(),
                        "messagesAfter", ca.messagesAfter()
                ));
            }
        } else if (event instanceof AgentEvent.DoomLoopDetected dld) {
            ActiveTrajectory active = activeRuns.get(dld.runId());
            if (active != null) {
                active.addLifecycleEvent("DoomLoopDetected", dld.timestamp(), Map.of(
                        "toolName", dld.toolName(),
                        "consecutiveCount", dld.consecutiveCount(),
                        "action", dld.action()
                ));
            }
        } else if (event instanceof AgentEvent.ModelRetryScheduled mrs) {
            ActiveTrajectory active = activeRuns.get(mrs.runId());
            if (active != null) {
                Map<String, Object> attrs = new LinkedHashMap<>();
                attrs.put("attempt", mrs.attempt());
                attrs.put("maxRetries", mrs.maxRetries());
                attrs.put("delayMs", mrs.delayMs());
                if (mrs.reason() != null) {
                    attrs.put("reason", mrs.reason());
                }
                active.addLifecycleEvent("ModelRetryScheduled", mrs.timestamp(), attrs);
            }
        } else if (event instanceof AgentEvent.RunError re) {
            ActiveTrajectory active = activeRuns.get(re.runId());
            if (active != null) {
                Map<String, Object> attrs = new LinkedHashMap<>();
                if (re.message() != null) {
                    attrs.put("message", re.message());
                }
                if (re.cause() != null) {
                    attrs.put("errorType", re.cause().getClass().getName());
                }
                active.addLifecycleEvent("RunError", re.timestamp(), attrs);
            }
        } else if (event instanceof AgentEvent.RunFinished rf) {
            ActiveTrajectory active = activeRuns.remove(rf.runId());
            if (active != null) {
                finalizeAndEmit(active, rf);
            }
        }
    }

    private void finalizeAndEmit(ActiveTrajectory active, AgentEvent.RunFinished rf) {
        Map<String, Object> finishAttrs = new LinkedHashMap<>();
        finishAttrs.put("terminationReason", rf.terminationReason() != null ? rf.terminationReason().name() : "");
        finishAttrs.put("stopReason", rf.stopReason() != null ? rf.stopReason().name() : "");
        finishAttrs.put("durationMs", rf.durationMs());
        active.addLifecycleEvent("RunFinished", rf.timestamp(), finishAttrs);

        String trajectoryId = config.trajectoryIdGenerator().apply(rf.runId());
        if (trajectoryId == null || trajectoryId.isBlank()) {
            trajectoryId = rf.runId();
        }
        long durationMs = rf.durationMs() > 0L
                ? rf.durationMs()
                : Math.max(0L, Duration.between(active.startedAt, rf.timestamp()).toMillis());

        TrajectoryCassette raw = active.toCassette(
                trajectoryId,
                config.agentName(),
                rf,
                durationMs,
                config.staticMetadata(),
                config.captureFinalState()
        );
        TrajectoryCassette redacted = config.redactor().redact(raw);
        if (config.filter().shouldRecord(redacted)) {
            recordedIdsLock.lock();
            try {
                recordedTrajectoryIdsByRun.put(rf.runId(), redacted.trajectoryId());
            } finally {
                recordedIdsLock.unlock();
            }
            sink.accept(redacted);
        }
    }

    private TraceContext safeTraceContext() {
        try {
            TraceContext ctx = config.traceContextSupplier().current();
            return ctx != null ? ctx : TraceContext.NONE;
        } catch (RuntimeException ignored) {
            return TraceContext.NONE;
        }
    }

    private static long elapsedMillis(long startNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }

    private record ApprovalInfo(boolean approved, boolean modified, String effectiveArgumentsJson) {}

    private static final class ActiveTrajectory {
        final String sessionId;
        final String runId;
        final Instant startedAt;
        final TraceContext traceContext;
        final Set<String> canonicalIgnoredArgPaths;
        final AtomicInteger currentStepIndex = new AtomicInteger(0);

        private final ReentrantLock lock = new ReentrantLock();
        private String model;
        private final List<RecordedStep> steps = new ArrayList<>();
        private final List<RecordedToolCall> toolCalls = new ArrayList<>();
        private final Map<String, Integer> toolCallIndexById = new LinkedHashMap<>();
        private final Map<String, String> rawArgsByToolCallId = new LinkedHashMap<>();
        private final Map<String, Integer> stepIndexByToolCallId = new LinkedHashMap<>();
        private final Map<String, String> toolCallIdByApprovalId = new LinkedHashMap<>();
        private final Map<String, ApprovalInfo> approvalByToolCallId = new LinkedHashMap<>();
        private final List<RecordedLifecycleEvent> lifecycleEvents = new ArrayList<>();
        private final Map<String, Map<String, Object>> finalState = new LinkedHashMap<>();

        ActiveTrajectory(
                String sessionId,
                String runId,
                Instant startedAt,
                TraceContext traceContext,
                String model,
                Set<String> canonicalIgnoredArgPaths
        ) {
            this.sessionId = sessionId;
            this.runId = runId;
            this.startedAt = startedAt != null ? startedAt : Instant.now();
            this.traceContext = traceContext != null ? traceContext : TraceContext.NONE;
            this.model = model;
            this.canonicalIgnoredArgPaths = canonicalIgnoredArgPaths != null ? canonicalIgnoredArgPaths : Set.of();
        }

        void setModel(String model) {
            lock.lock();
            try {
                if (model != null && !model.isBlank()) {
                    this.model = model;
                }
            } finally {
                lock.unlock();
            }
        }

        void setModelIfAbsent(String model) {
            lock.lock();
            try {
                if ((this.model == null || this.model.isBlank()) && model != null && !model.isBlank()) {
                    this.model = model;
                }
            } finally {
                lock.unlock();
            }
        }

        void addStep(RecordedStep step) {
            lock.lock();
            try {
                steps.add(step);
            } finally {
                lock.unlock();
            }
        }

        void updateStepTimings(int stepIndex, long totalMs, long ttftMs, long generationMs) {
            lock.lock();
            try {
                for (int i = steps.size() - 1; i >= 0; i--) {
                    RecordedStep existing = steps.get(i);
                    if (existing.stepIndex() == stepIndex) {
                        steps.set(i, existing.withTimings(
                                totalMs > 0L ? totalMs : existing.durationMs(),
                                ttftMs,
                                generationMs
                        ));
                        break;
                    }
                }
            } finally {
                lock.unlock();
            }
        }

        void onToolCallStarted(String toolCallId, String rawArgsJson) {
            lock.lock();
            try {
                if (toolCallId != null) {
                    rawArgsByToolCallId.put(toolCallId, rawArgsJson != null ? rawArgsJson : "{}");
                    stepIndexByToolCallId.putIfAbsent(toolCallId, currentStepIndex.get());
                }
            } finally {
                lock.unlock();
            }
        }

        void onApprovalRequested(String approvalId, String toolCallId) {
            lock.lock();
            try {
                if (approvalId != null && toolCallId != null) {
                    toolCallIdByApprovalId.put(approvalId, toolCallId);
                }
            } finally {
                lock.unlock();
            }
        }

        void onApprovalResolved(String approvalId, boolean approved, boolean modified, String effectiveArgsJson) {
            lock.lock();
            try {
                String toolCallId = approvalId != null ? toolCallIdByApprovalId.get(approvalId) : null;
                if (toolCallId != null) {
                    approvalByToolCallId.put(toolCallId, new ApprovalInfo(approved, modified, effectiveArgsJson));
                }
            } finally {
                lock.unlock();
            }
        }

        int toolStepIndex(String toolCallId) {
            lock.lock();
            try {
                Integer recorded = toolCallId != null ? stepIndexByToolCallId.get(toolCallId) : null;
                return recorded != null ? recorded : currentStepIndex.get();
            } finally {
                lock.unlock();
            }
        }

        String rawArgumentsOrSerialize(String toolCallId, Map<String, Object> arguments) {
            lock.lock();
            try {
                String raw = toolCallId != null ? rawArgsByToolCallId.get(toolCallId) : null;
                if (raw != null) {
                    return raw;
                }
            } finally {
                lock.unlock();
            }
            return CanonicalJson.canonicalize(arguments);
        }

        ApprovalInfo approvalFor(String toolCallId) {
            lock.lock();
            try {
                return toolCallId != null ? approvalByToolCallId.get(toolCallId) : null;
            } finally {
                lock.unlock();
            }
        }

        void recordToolCall(RecordedToolCall call) {
            lock.lock();
            try {
                int idx = toolCalls.size();
                toolCalls.add(call);
                if (!call.toolCallId().isEmpty()) {
                    toolCallIndexById.put(call.toolCallId(), idx);
                }
            } finally {
                lock.unlock();
            }
        }

        void onToolCallFinished(AgentEvent.ToolCallFinished tcf) {
            lock.lock();
            try {
                if (tcf.toolCallId() != null && toolCallIndexById.containsKey(tcf.toolCallId())) {
                    return;
                }
                // Tool never reached ToolInterceptor (e.g., permission denied, approval rejected, unknown tool, bad JSON).
                String rawArgs = tcf.toolCallId() != null
                        ? rawArgsByToolCallId.getOrDefault(tcf.toolCallId(), "{}")
                        : "{}";
                String canonicalArgs = CanonicalJson.canonicalize(rawArgs, canonicalIgnoredArgPaths);
                int stepIdx = tcf.toolCallId() != null
                        ? stepIndexByToolCallId.getOrDefault(tcf.toolCallId(), currentStepIndex.get())
                        : currentStepIndex.get();
                ApprovalInfo info = tcf.toolCallId() != null ? approvalByToolCallId.get(tcf.toolCallId()) : null;
                ApprovalOutcome outcome = (info != null && !info.approved) || tcf.isError()
                        ? ApprovalOutcome.DENIED
                        : ApprovalOutcome.AUTO_ALLOWED;
                ToolResult synthesized = tcf.isError()
                        ? ToolResult.error(tcf.outputPreview() != null ? tcf.outputPreview() : "", tcf.details())
                        : ToolResult.okWithDetails(tcf.outputPreview() != null ? tcf.outputPreview() : "", tcf.details());
                RecordedToolCall recorded = new RecordedToolCall(
                        stepIdx,
                        tcf.toolCallId(),
                        tcf.toolName(),
                        rawArgs,
                        canonicalArgs,
                        null,
                        outcome,
                        tcf.approvalWaitMs(),
                        tcf.executionMs(),
                        tcf.eagerlyExecuted(),
                        synthesized,
                        null,
                        null
                );
                int idx = toolCalls.size();
                toolCalls.add(recorded);
                if (tcf.toolCallId() != null && !tcf.toolCallId().isEmpty()) {
                    toolCallIndexById.put(tcf.toolCallId(), idx);
                }
            } finally {
                lock.unlock();
            }
        }

        void applyStateDelta(String namespace, Map<String, Object> patch) {
            if (patch == null || patch.isEmpty()) {
                return;
            }
            String ns = (namespace == null || namespace.isBlank()) ? "default" : namespace;
            lock.lock();
            try {
                Map<String, Object> nsMap = finalState.computeIfAbsent(ns, ignored -> new LinkedHashMap<>());
                for (Map.Entry<String, Object> kv : patch.entrySet()) {
                    if (kv.getValue() == null) {
                        nsMap.remove(kv.getKey());
                    } else {
                        nsMap.put(kv.getKey(), kv.getValue());
                    }
                }
            } finally {
                lock.unlock();
            }
        }

        void addLifecycleEvent(String type, Instant timestamp, Map<String, Object> attributes) {
            lock.lock();
            try {
                lifecycleEvents.add(new RecordedLifecycleEvent(type, timestamp, attributes));
            } finally {
                lock.unlock();
            }
        }

        TrajectoryCassette toCassette(
                String trajectoryId,
                String agentName,
                AgentEvent.RunFinished rf,
                long durationMs,
                Map<String, Object> staticMetadata,
                boolean captureFinalState
        ) {
            lock.lock();
            try {
                return TrajectoryCassette.builder(trajectoryId, sessionId)
                        .runId(runId)
                        .traceContext(traceContext)
                        .agentName(agentName)
                        .model(model)
                        .startedAt(startedAt)
                        .finishedAt(rf.timestamp() != null ? rf.timestamp() : Instant.now())
                        .durationMs(durationMs)
                        .terminationReason(rf.terminationReason())
                        .stopReason(rf.stopReason())
                        .totalUsage(rf.totalUsage())
                        .cancelTiming(rf.cancelTiming())
                        .steps(steps)
                        .toolCalls(toolCalls)
                        .lifecycleEvents(lifecycleEvents)
                        .finalState(captureFinalState ? finalState : Map.of())
                        .metadata(staticMetadata)
                        .build();
            } finally {
                lock.unlock();
            }
        }
    }
}
