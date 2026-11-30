package dev.openhusky.core.policy;

import dev.openhusky.ai.provider.AbortSignal;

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
         * Optional synchronous hook invoked BEFORE {@code AgentEvent.ApprovalRequested} is emitted.
         * Async brokers (such as AG-UI) should register {@code request.approvalId()} here so a client
         * responding immediately to the emitted event can never race ahead of {@link #requestApproval}.
         */
        default void prepareApproval(Request request) {
        }

        /**
         * Requests human approval for a tool execution. Implementations should honor {@code signal}
         * promptly (e.g. via {@link AbortSignal#onAbort(Runnable)}) so run cancellation never hangs.
         */
        ApprovalDecision requestApproval(Request request, AbortSignal signal);

        /**
         * Optional cleanup hook invoked if a run aborts or fails between {@link #prepareApproval}
         * and {@link #requestApproval}.
         */
        default void cancelApproval(String approvalId, String reason) {
        }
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
