package io.github.huskyruntime.core.tool;

import io.github.huskyruntime.ai.provider.AbortSignal;

import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Explicit execution context passed to every {@link AgentTool}.
 * Replaces ThreadLocal / TransmittableThreadLocal propagation cleanly.
 */
public record ToolContext(
        String sessionId,
        String runId,
        String toolCallId,
        Principal principal,
        AbortSignal abortSignal,
        Consumer<String> progressEmitter,
        Map<String, Object> attributes
) {
    public ToolContext {
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        runId = Objects.requireNonNull(runId, "runId");
        toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
        principal = principal == null ? Principal.anonymous() : principal;
        abortSignal = abortSignal == null ? AbortSignal.none() : abortSignal;
        progressEmitter = progressEmitter == null ? ignored -> {} : progressEmitter;
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
    }

    public void emitProgress(String statusMessage) {
        if (statusMessage != null && !statusMessage.isBlank()) {
            progressEmitter.accept(statusMessage);
        }
    }
}
