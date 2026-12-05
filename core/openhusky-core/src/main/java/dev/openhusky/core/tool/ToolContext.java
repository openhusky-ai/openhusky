package dev.openhusky.core.tool;

import dev.openhusky.ai.provider.AbortSignal;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
    /** Runtime-populated attribute key storing approval wait duration in milliseconds ({@link Long}). */
    public static final String ATTR_APPROVAL_WAIT_MS = "openhusky.tool.approval_wait_ms";

    /** Runtime-populated attribute key indicating whether the tool was dispatched eagerly ({@link Boolean}). */
    public static final String ATTR_EAGER = "openhusky.tool.eager";

    public ToolContext {
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        runId = Objects.requireNonNull(runId, "runId");
        toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
        principal = principal == null ? Principal.anonymous() : principal;
        abortSignal = abortSignal == null ? AbortSignal.none() : abortSignal;
        progressEmitter = progressEmitter == null ? ignored -> {} : progressEmitter;
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
    }

    /**
     * Deterministic idempotency key for downstream side-effecting APIs ({@code sessionId:runId:toolCallId}).
     */
    public String idempotencyKey() {
        return sessionId + ":" + runId + ":" + toolCallId;
    }

    public void emitProgress(String statusMessage) {
        if (statusMessage != null && !statusMessage.isBlank()) {
            progressEmitter.accept(statusMessage);
        }
    }

    /**
     * Typed lookup helper for {@link #attributes()}.
     */
    public <T> Optional<T> attribute(String key, Class<T> type) {
        Objects.requireNonNull(type, "type");
        if (key == null) {
            return Optional.empty();
        }
        Object value = attributes.get(key);
        if (type.isInstance(value)) {
            return Optional.of(type.cast(value));
        }
        return Optional.empty();
    }
}
