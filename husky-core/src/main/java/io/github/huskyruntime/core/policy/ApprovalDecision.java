package io.github.huskyruntime.core.policy;

import io.github.huskyruntime.ai.provider.AbortSignal;

import java.util.Map;

/**
 * Human-in-the-loop approval decision.
 */
public record ApprovalDecision(
        Kind kind,
        String reason
) {
    public enum Kind {
        APPROVE_ONCE,
        APPROVE_SESSION,
        REJECT
    }

    public boolean isApproved() {
        return kind == Kind.APPROVE_ONCE || kind == Kind.APPROVE_SESSION;
    }

    public static ApprovalDecision approveOnce() {
        return new ApprovalDecision(Kind.APPROVE_ONCE, null);
    }

    public static ApprovalDecision approveForSession() {
        return new ApprovalDecision(Kind.APPROVE_SESSION, null);
    }

    public static ApprovalDecision reject(String reason) {
        return new ApprovalDecision(Kind.REJECT, reason == null ? "Rejected by user" : reason);
    }

    @FunctionalInterface
    public interface Handler {
        /**
         * Requests human approval for a tool execution. Implementations should honor {@code signal}
         * promptly (e.g. via {@link AbortSignal#onAbort(Runnable)}) so run cancellation never hangs.
         */
        ApprovalDecision requestApproval(Request request, AbortSignal signal);
    }

    public record Request(
            String approvalId,
            String sessionId,
            String runId,
            String toolCallId,
            String toolName,
            Map<String, Object> arguments,
            String reason
    ) {}
}
