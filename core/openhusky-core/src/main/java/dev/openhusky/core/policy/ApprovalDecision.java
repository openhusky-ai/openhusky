package dev.openhusky.core.policy;

import com.fasterxml.jackson.core.JsonProcessingException;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.ProviderConfig;

import java.util.Map;
import java.util.Objects;

/**
 * Human-in-the-loop approval decision.
 */
public record ApprovalDecision(
        Kind kind,
        String reason,
        String modifiedArgumentsJson
) {
    public enum Kind {
        APPROVE_ONCE,
        APPROVE_SESSION,
        REJECT
    }

    public ApprovalDecision {
        kind = Objects.requireNonNull(kind, "kind");
        if (modifiedArgumentsJson != null && !modifiedArgumentsJson.isBlank() && kind != Kind.APPROVE_ONCE) {
            throw new IllegalArgumentException(
                    "modifiedArgumentsJson is only supported with Kind.APPROVE_ONCE, got: " + kind);
        }
        modifiedArgumentsJson = (modifiedArgumentsJson == null || modifiedArgumentsJson.isBlank())
                ? null
                : modifiedArgumentsJson;
    }

    /**
     * Backward-compatible 2-argument constructor without modified arguments.
     */
    public ApprovalDecision(Kind kind, String reason) {
        this(kind, reason, null);
    }

    public boolean isApproved() {
        return kind == Kind.APPROVE_ONCE || kind == Kind.APPROVE_SESSION;
    }

    public boolean hasModifiedArguments() {
        return kind == Kind.APPROVE_ONCE && modifiedArgumentsJson != null && !modifiedArgumentsJson.isBlank();
    }

    public static ApprovalDecision approveOnce() {
        return new ApprovalDecision(Kind.APPROVE_ONCE, null, null);
    }

    public static ApprovalDecision approveOnceWithModifiedArgs(String modifiedArgumentsJson) {
        if (modifiedArgumentsJson == null || modifiedArgumentsJson.isBlank()) {
            throw new IllegalArgumentException("modifiedArgumentsJson must not be blank");
        }
        return new ApprovalDecision(Kind.APPROVE_ONCE, null, modifiedArgumentsJson);
    }

    public static ApprovalDecision approveOnceWithModifiedArgs(Map<String, Object> modifiedArguments) {
        Objects.requireNonNull(modifiedArguments, "modifiedArguments");
        try {
            String json = ProviderConfig.sharedObjectMapper().writeValueAsString(modifiedArguments);
            return new ApprovalDecision(Kind.APPROVE_ONCE, null, json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Failed to serialize modifiedArguments: " + e.getMessage(), e);
        }
    }

    public static ApprovalDecision approveForSession() {
        return new ApprovalDecision(Kind.APPROVE_SESSION, null, null);
    }

    public static ApprovalDecision reject(String reason) {
        return new ApprovalDecision(Kind.REJECT, reason == null ? "Rejected by user" : reason, null);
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
