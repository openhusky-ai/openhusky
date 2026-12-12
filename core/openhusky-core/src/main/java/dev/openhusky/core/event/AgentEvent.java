package dev.openhusky.core.event;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.guardrail.GuardrailAction;
import dev.openhusky.core.guardrail.GuardrailDirection;
import dev.openhusky.core.runtime.CancelTiming;
import dev.openhusky.core.runtime.RunTerminationReason;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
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
        AgentEvent.ContextInjected,
        AgentEvent.BackgroundTaskUpdated,
        AgentEvent.ScheduleUpdated,
        AgentEvent.CompactionApplied,
        AgentEvent.ModelChanged,
        AgentEvent.AgentHandoff,
        AgentEvent.PermissionPolicyChanged,
        AgentEvent.DoomLoopDetected,
        AgentEvent.ModelRetryScheduled,
        AgentEvent.GuardrailTriggered,
        AgentEvent.QuotaExceeded,
        AgentEvent.TurnRecovered,
        AgentEvent.TurnSuspendedUnknownEffect,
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
    ) implements AgentEvent {}

    record StateDelta(String sessionId, String runId, String namespace, Map<String, Object> patch, Instant timestamp) implements AgentEvent {}

    record SteeringApplied(String sessionId, String runId, String steeringText, int skippedToolsCount, Instant timestamp) implements AgentEvent {}

    record ContextInjected(
            String sessionId,
            String runId,
            String source,
            String textPreview,
            int injectedCount,
            Instant timestamp
    ) implements AgentEvent {}

    record BackgroundTaskUpdated(
            String sessionId,
            String taskId,
            String childSessionId,
            String subagentName,
            String status,
            String summary,
            Instant timestamp
    ) implements AgentEvent {}

    record ScheduleUpdated(
            String sessionId,
            String scheduleId,
            String kind,
            String status,
            Instant nextRunAt,
            Instant timestamp
    ) implements AgentEvent {}

    record CompactionApplied(String sessionId, String runId, int messagesBefore, int messagesAfter, Instant timestamp) implements AgentEvent {}

    record ModelChanged(String sessionId, String runId, String providerId, String modelId, String reasoningEffort, Instant timestamp) implements AgentEvent {}

    /**
     * Emitted when active control transfers between {@link dev.openhusky.core.handoff.AgentProfile}s
     * within the same session (or resets to the default/root profile on a new turn after a non-sticky profile).
     */
    record AgentHandoff(
            String sessionId,
            String runId,
            String fromProfileId,
            String toProfileId,
            String reason,
            boolean sticky,
            int handoffCount,
            Instant timestamp
    ) implements AgentEvent {
        public AgentHandoff {
            handoffCount = Math.max(0, handoffCount);
            timestamp = timestamp != null ? timestamp : Instant.now();
        }
    }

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
     * Emitted whenever an {@link dev.openhusky.core.guardrail.InputGuardrail} or
     * {@link dev.openhusky.core.guardrail.OutputStreamGuardrail} modifies or blocks content.
     */
    record GuardrailTriggered(
            String sessionId,
            String runId,
            GuardrailDirection direction,
            String guardrailName,
            String code,
            String reason,
            GuardrailAction action,
            boolean retractPrevious,
            Instant timestamp
    ) implements AgentEvent {
        public GuardrailTriggered {
            direction = Objects.requireNonNull(direction, "direction");
            guardrailName = guardrailName != null ? guardrailName : "";
            code = code != null ? code : "";
            reason = reason != null ? reason : "";
            action = Objects.requireNonNull(action, "action");
            timestamp = timestamp != null ? timestamp : Instant.now();
        }
    }

    /**
     * Emitted when a running execution is denied mid-run by
     * {@link dev.openhusky.core.quota.QuotaPolicy#checkBeforeStep}.
     */
    record QuotaExceeded(
            String sessionId,
            String runId,
            String quotaType,
            String reason,
            Duration retryAfter,
            Instant timestamp
    ) implements AgentEvent {
        public QuotaExceeded {
            quotaType = quotaType != null ? quotaType : "QUOTA";
            reason = reason != null ? reason : "";
            if (retryAfter != null && retryAfter.isNegative()) {
                retryAfter = Duration.ZERO;
            }
            timestamp = timestamp != null ? timestamp : Instant.now();
        }
    }

    /**
     * Emitted when a durable turn is recovered/resumed by a worker pod under a new execution
     * generation (RFC-028 §5.2, §7.2).
     */
    record TurnRecovered(
            String sessionId,
            String runId,
            long executionGeneration,
            int recoveryAttempt,
            String continuationPhase,
            Instant timestamp
    ) implements AgentEvent {
        public TurnRecovered {
            executionGeneration = Math.max(0L, executionGeneration);
            recoveryAttempt = Math.max(0, recoveryAttempt);
            continuationPhase = continuationPhase != null ? continuationPhase : "";
            timestamp = timestamp != null ? timestamp : Instant.now();
        }
    }

    /**
     * Emitted when a durable turn suspends fail-closed because a dispatched non-readOnly tool
     * invocation experienced an interrupted/unknown external side effect awaiting operator
     * reconciliation (RFC-028 §6.2).
     */
    record TurnSuspendedUnknownEffect(
            String sessionId,
            String runId,
            String assistantMessageEntryId,
            String toolCallId,
            String toolName,
            String durableIdempotencyKey,
            Instant timestamp
    ) implements AgentEvent {
        public TurnSuspendedUnknownEffect {
            timestamp = timestamp != null ? timestamp : Instant.now();
        }
    }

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
    }

    record RunError(String sessionId, String runId, String message, Throwable cause, Instant timestamp) implements AgentEvent {}
}
