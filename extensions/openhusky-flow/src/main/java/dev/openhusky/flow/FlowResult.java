package dev.openhusky.flow;

import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.runtime.PendingApprovalInfo;
import dev.openhusky.core.runtime.RunResult;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable execution outcome of a {@link FlowNode} or root flow run.
 */
public record FlowResult(
        String nodeName,
        FlowStatus status,
        String output,
        Map<String, Object> outputs,
        TokenUsage totalUsage,
        long durationMs,
        Map<String, FlowResult> branchResults,
        PendingApprovalInfo pendingApproval,
        String suspendedSessionId,
        String suspendedNodeName,
        RunResult agentRunResult,
        Throwable error
) {
    public FlowResult {
        nodeName = nodeName != null ? nodeName : "";
        status = Objects.requireNonNull(status, "status");
        output = output != null ? output : "";
        outputs = (outputs == null || outputs.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(outputs));
        totalUsage = totalUsage != null ? totalUsage : TokenUsage.ZERO;
        durationMs = Math.max(0L, durationMs);
        branchResults = (branchResults == null || branchResults.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(branchResults));
    }

    public boolean isCompleted() {
        return status == FlowStatus.COMPLETED;
    }

    public boolean isSuspended() {
        return status == FlowStatus.SUSPENDED_WAITING_APPROVAL;
    }

    public boolean isAborted() {
        return status == FlowStatus.ABORTED;
    }

    public boolean isFailed() {
        return status == FlowStatus.FAILED;
    }

    public Optional<PendingApprovalInfo> pendingApprovalOptional() {
        return Optional.ofNullable(pendingApproval);
    }

    public Optional<RunResult> agentRunResultOptional() {
        return Optional.ofNullable(agentRunResult);
    }

    public Optional<Throwable> errorOptional() {
        return Optional.ofNullable(error);
    }

    static FlowResult completed(String nodeName,
                                String output,
                                Map<String, Object> outputs,
                                TokenUsage usage,
                                long durationMs,
                                RunResult agentRunResult) {
        return new FlowResult(
                nodeName, FlowStatus.COMPLETED, output, outputs, usage, durationMs,
                Map.of(), null, null, null, agentRunResult, null);
    }

    static FlowResult suspended(String nodeName,
                                Map<String, Object> outputs,
                                TokenUsage usage,
                                long durationMs,
                                PendingApprovalInfo pendingApproval,
                                String suspendedSessionId,
                                String suspendedNodeName,
                                RunResult agentRunResult) {
        return new FlowResult(
                nodeName, FlowStatus.SUSPENDED_WAITING_APPROVAL, "", outputs, usage, durationMs,
                Map.of(), pendingApproval, suspendedSessionId, suspendedNodeName, agentRunResult, null);
    }

    static FlowResult aborted(String nodeName,
                              Map<String, Object> outputs,
                              TokenUsage usage,
                              long durationMs,
                              RunResult agentRunResult,
                              Throwable error) {
        return new FlowResult(
                nodeName, FlowStatus.ABORTED, "", outputs, usage, durationMs,
                Map.of(), null, null, null, agentRunResult, error);
    }

    static FlowResult failed(String nodeName,
                             Map<String, Object> outputs,
                             TokenUsage usage,
                             long durationMs,
                             RunResult agentRunResult,
                             Throwable error) {
        return new FlowResult(
                nodeName, FlowStatus.FAILED, "", outputs, usage, durationMs,
                Map.of(), null, null, null, agentRunResult, error);
    }
}
