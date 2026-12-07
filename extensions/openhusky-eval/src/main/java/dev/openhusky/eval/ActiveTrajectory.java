package dev.openhusky.eval;

import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.tool.ToolResult;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe in-flight trajectory buffer accumulated by {@link TrajectoryRecorder} during a single run.
 */
final class ActiveTrajectory {

    record ApprovalInfo(boolean approved, boolean modified, String effectiveArgumentsJson) {}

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
            ApprovalOutcome outcome = (info != null && !info.approved()) || tcf.isError()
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
