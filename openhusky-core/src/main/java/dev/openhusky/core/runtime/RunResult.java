package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;

import java.util.Objects;
import java.util.Optional;

/**
 * Final outcome of a completed or aborted {@link AgentSession#prompt(String)} run.
 *
 * <p>{@code finalMessage} may be {@code null} when the run terminated before any assistant message
 * was produced (for example, aborted immediately or budget exhausted on step 1). Callers should
 * prefer {@link #finalMessageOptional()} or {@link #finalText()}.</p>
 */
public record RunResult(
        String sessionId,
        String runId,
        Message.AssistantMessage finalMessage,
        StopReason stopReason,
        RunTerminationReason terminationReason,
        TokenUsage totalUsage,
        int turnsExecuted,
        int stepsExecuted,
        long durationMs,
        PendingApprovalInfo pendingApprovalInfo,
        CancelTiming cancelTiming
) {
    public RunResult {
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        runId = Objects.requireNonNull(runId, "runId");
        stopReason = stopReason == null ? StopReason.END_TURN : stopReason;
        terminationReason = terminationReason == null ? RunTerminationReason.COMPLETED : terminationReason;
        totalUsage = totalUsage == null ? TokenUsage.ZERO : totalUsage;
        durationMs = Math.max(0L, durationMs);
    }

    public RunResult(
            String sessionId,
            String runId,
            Message.AssistantMessage finalMessage,
            StopReason stopReason,
            RunTerminationReason terminationReason,
            TokenUsage totalUsage,
            int turnsExecuted,
            int stepsExecuted,
            long durationMs,
            PendingApprovalInfo pendingApprovalInfo
    ) {
        this(sessionId, runId, finalMessage, stopReason, terminationReason, totalUsage,
                turnsExecuted, stepsExecuted, durationMs, pendingApprovalInfo, null);
    }

    public RunResult(
            String sessionId,
            String runId,
            Message.AssistantMessage finalMessage,
            StopReason stopReason,
            RunTerminationReason terminationReason,
            TokenUsage totalUsage,
            int turnsExecuted,
            int stepsExecuted,
            long durationMs
    ) {
        this(sessionId, runId, finalMessage, stopReason, terminationReason, totalUsage,
                turnsExecuted, stepsExecuted, durationMs, null, null);
    }

    public RunResult(
            String sessionId,
            String runId,
            Message.AssistantMessage finalMessage,
            StopReason stopReason,
            RunTerminationReason terminationReason,
            TokenUsage totalUsage,
            int turnsExecuted,
            int stepsExecuted
    ) {
        this(sessionId, runId, finalMessage, stopReason, terminationReason, totalUsage,
                turnsExecuted, stepsExecuted, 0L, null, null);
    }

    /**
     * Returns the final assistant message if at least one assistant step completed.
     */
    public Optional<Message.AssistantMessage> finalMessageOptional() {
        return Optional.ofNullable(finalMessage);
    }

    /**
     * Returns pending approval details when {@link #terminationReason()} is
     * {@link RunTerminationReason#SUSPENDED_WAITING_APPROVAL}.
     */
    public Optional<PendingApprovalInfo> pendingApproval() {
        return Optional.ofNullable(pendingApprovalInfo);
    }

    /**
     * Returns 3-stage cancellation timing when {@link #terminationReason()} is
     * {@link RunTerminationReason#ABORTED}.
     */
    public Optional<CancelTiming> cancelTimingOptional() {
        return Optional.ofNullable(cancelTiming);
    }

    public String finalText() {
        return finalMessage != null ? finalMessage.plainText() : "";
    }
}
