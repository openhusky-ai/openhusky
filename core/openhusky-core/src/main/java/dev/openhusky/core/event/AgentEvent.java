package dev.openhusky.core.event;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.runtime.CancelTiming;
import dev.openhusky.core.runtime.RunTerminationReason;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Unified immutable event stream emitted by {@link dev.openhusky.core.runtime.AgentSession}.
 * Semantically aligned with the AG-UI protocol so web/mobile/TUI adapters are thin 1:1 mappers.
 */
public sealed interface AgentEvent permits
        AgentEvent.RunStarted,
        AgentEvent.TurnStarted,
        AgentEvent.StepStarted,
        AgentEvent.StepFinished,
        AgentEvent.TextDelta,
        AgentEvent.ThinkingDelta,
        AgentEvent.ToolCallDelta,
        AgentEvent.ToolCallStarted,
        AgentEvent.ToolCallProgress,
        AgentEvent.ToolCallFinished,
        AgentEvent.ApprovalRequested,
        AgentEvent.ApprovalResolved,
        AgentEvent.StateDelta,
        AgentEvent.SteeringApplied,
        AgentEvent.CompactionApplied,
        AgentEvent.ModelChanged,
        AgentEvent.PermissionPolicyChanged,
        AgentEvent.DoomLoopDetected,
        AgentEvent.ModelRetryScheduled,
        AgentEvent.TurnFinished,
        AgentEvent.RunFinished,
        AgentEvent.RunError {

    String sessionId();

    Instant timestamp();

    record RunStarted(
            String sessionId,
            String runId,
            Instant timestamp,
            Map<String, Map<String, Object>> initialState
    ) implements AgentEvent {
        public RunStarted {
            if (initialState == null || initialState.isEmpty()) {
                initialState = Map.of();
            } else {
                Map<String, Map<String, Object>> copy = new LinkedHashMap<>(initialState.size());
                for (Map.Entry<String, Map<String, Object>> entry : initialState.entrySet()) {
                    if (entry.getKey() != null) {
                        Map<String, Object> ns = entry.getValue();
                        copy.put(entry.getKey(), ns == null || ns.isEmpty()
                                ? Map.of()
                                : Collections.unmodifiableMap(new LinkedHashMap<>(ns)));
                    }
                }
                initialState = copy.isEmpty() ? Map.of() : Collections.unmodifiableMap(copy);
            }
        }

        public RunStarted(String sessionId, String runId, Instant timestamp) {
            this(sessionId, runId, timestamp, Map.of());
        }
    }

    record TurnStarted(String sessionId, String runId, int turnIndex, String userPrompt, Instant timestamp) implements AgentEvent {}

    record StepStarted(String sessionId, String runId, int stepIndex, Instant timestamp) implements AgentEvent {}

    /**
     * Emitted after each LLM step completes with that single step's provider-reported {@link TokenUsage}
     * and fine-grained latency breakdown ({@code ttftMs}, {@code generationMs}, {@code totalMs}).
     * {@code usage.totalTokens()} reflects the actual context occupancy at the end of this step.
     */
    record StepFinished(
            String sessionId,
            String runId,
            int stepIndex,
            TokenUsage usage,
            long ttftMs,
            long generationMs,
            long totalMs,
            Instant timestamp
    ) implements AgentEvent {
        public StepFinished {
            ttftMs = Math.max(0L, ttftMs);
            generationMs = Math.max(0L, generationMs);
            totalMs = Math.max(0L, totalMs);
        }

        public StepFinished(String sessionId, String runId, int stepIndex, TokenUsage usage, Instant timestamp) {
            this(sessionId, runId, stepIndex, usage, 0L, 0L, 0L, timestamp);
        }
    }

    record TextDelta(String sessionId, String runId, String delta, Instant timestamp) implements AgentEvent {}

    record ThinkingDelta(String sessionId, String runId, String delta, Instant timestamp) implements AgentEvent {}

    record ToolCallDelta(String sessionId, String runId, String toolCallId, String toolName, String argumentsDelta, Instant timestamp) implements AgentEvent {}

    record ToolCallStarted(String sessionId, String runId, String toolCallId, String toolName, String argumentsJson, Instant timestamp) implements AgentEvent {}

    record ToolCallProgress(String sessionId, String runId, String toolCallId, String toolName, String message, Instant timestamp) implements AgentEvent {}

    record ToolCallFinished(
            String sessionId,
            String runId,
            String toolCallId,
            String toolName,
            String outputPreview,
            boolean isError,
            long durationMs,
            Map<String, Object> details,
            long approvalWaitMs,
            long executionMs,
            boolean eagerlyExecuted,
            Instant timestamp
    ) implements AgentEvent {
        public ToolCallFinished {
            durationMs = Math.max(0L, durationMs);
            approvalWaitMs = Math.max(0L, approvalWaitMs);
            executionMs = Math.max(0L, executionMs);
            details = details == null || details.isEmpty()
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(details));
        }

        public ToolCallFinished(
                String sessionId,
                String runId,
                String toolCallId,
                String toolName,
                String outputPreview,
                boolean isError,
                long durationMs,
                Map<String, Object> details,
                Instant timestamp
        ) {
            this(sessionId, runId, toolCallId, toolName, outputPreview, isError, durationMs, details,
                    0L, Math.max(0L, durationMs), false, timestamp);
        }

        public ToolCallFinished(
                String sessionId,
                String runId,
                String toolCallId,
                String toolName,
                String outputPreview,
                boolean isError,
                long durationMs,
                Instant timestamp
        ) {
            this(sessionId, runId, toolCallId, toolName, outputPreview, isError, durationMs, Map.of(),
                    0L, Math.max(0L, durationMs), false, timestamp);
        }
    }

    record ApprovalRequested(String sessionId, String runId, String approvalId, String toolCallId, String toolName, String argumentsJson, String reason, Instant timestamp) implements AgentEvent {}

    record ApprovalResolved(
            String sessionId,
            String runId,
            String approvalId,
            String toolName,
            boolean approved,
            String reason,
            boolean modified,
            String effectiveArgumentsJson,
            Instant timestamp
    ) implements AgentEvent {
        public ApprovalResolved(
                String sessionId,
                String runId,
                String approvalId,
                String toolName,
                boolean approved,
                String reason,
                Instant timestamp
        ) {
            this(sessionId, runId, approvalId, toolName, approved, reason, false, null, timestamp);
        }
    }

    record StateDelta(String sessionId, String runId, String namespace, Map<String, Object> patch, Instant timestamp) implements AgentEvent {}

    record SteeringApplied(String sessionId, String runId, String steeringText, int skippedToolsCount, Instant timestamp) implements AgentEvent {}

    record CompactionApplied(String sessionId, String runId, int messagesBefore, int messagesAfter, Instant timestamp) implements AgentEvent {}

    record ModelChanged(String sessionId, String runId, String providerId, String modelId, String reasoningEffort, Instant timestamp) implements AgentEvent {}

    record PermissionPolicyChanged(String sessionId, String runId, String modeName, Instant timestamp) implements AgentEvent {}

    record DoomLoopDetected(String sessionId, String runId, String toolName, int consecutiveCount, String action, Instant timestamp) implements AgentEvent {}

    record ModelRetryScheduled(
            String sessionId,
            String runId,
            int attempt,
            int maxRetries,
            long delayMs,
            String reason,
            Instant timestamp
    ) implements AgentEvent {}

    /**
     * Emitted at the end of a turn. {@code finalMessage} may be {@code null} if the turn stopped
     * before any assistant step completed (e.g. budget exhausted before step 1).
     */
    record TurnFinished(String sessionId, String runId, int turnIndex, Message.AssistantMessage finalMessage, TokenUsage usage, Instant timestamp) implements AgentEvent {
        public Optional<Message.AssistantMessage> finalMessageOptional() {
            return Optional.ofNullable(finalMessage);
        }
    }

    record RunFinished(
            String sessionId,
            String runId,
            StopReason stopReason,
            RunTerminationReason terminationReason,
            TokenUsage totalUsage,
            long durationMs,
            CancelTiming cancelTiming,
            Instant timestamp
    ) implements AgentEvent {
        public RunFinished {
            durationMs = Math.max(0L, durationMs);
        }

        public RunFinished(
                String sessionId,
                String runId,
                StopReason stopReason,
                RunTerminationReason terminationReason,
                TokenUsage totalUsage,
                long durationMs,
                Instant timestamp
        ) {
            this(sessionId, runId, stopReason, terminationReason, totalUsage, durationMs, null, timestamp);
        }

        public RunFinished(
                String sessionId,
                String runId,
                StopReason stopReason,
                RunTerminationReason terminationReason,
                TokenUsage totalUsage,
                Instant timestamp
        ) {
            this(sessionId, runId, stopReason, terminationReason, totalUsage, 0L, null, timestamp);
        }
    }

    record RunError(String sessionId, String runId, String message, Throwable cause, Instant timestamp) implements AgentEvent {}
}
