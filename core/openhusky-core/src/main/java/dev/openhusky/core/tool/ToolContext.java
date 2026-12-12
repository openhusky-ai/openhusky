package dev.openhusky.core.tool;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.durable.ToolInvocationId;
import dev.openhusky.session.StateSnapshotFreezer;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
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
        Map<String, Object> attributes,
        Map<String, Map<String, Object>> state,
        String assistantMessageEntryId
) {
    /** Runtime-populated attribute key storing approval wait duration in milliseconds ({@link Long}). */
    public static final String ATTR_APPROVAL_WAIT_MS = "openhusky.tool.approval_wait_ms";

    /** Runtime-populated attribute key indicating whether the tool was dispatched eagerly ({@link Boolean}). */
    public static final String ATTR_EAGER = "openhusky.tool.eager";

    /**
     * Transitional alias for {@link #state()}. Maintained during 0.7.x for backward compatibility;
     * callers should migrate to {@link #state()}, {@link #state(String)}, and {@link #stateValue(String, String, Class)}.
     */
    @Deprecated(since = "0.7.0")
    public static final String ATTR_PROJECTED_STATE = "projectedState";

    /** Reserved attribute key prefix owned by the OpenHusky runtime for tool metadata. */
    public static final String RESERVED_ATTR_PREFIX = "openhusky.tool.";

    /** Reserved attribute key prefix owned by the OpenHusky runtime for internal execution lineage & quota accounting. */
    public static final String RESERVED_INTERNAL_ATTR_PREFIX = "openhusky.internal.";

    /** Internal runtime-populated attribute key indicating whether a run is a delegated subagent ({@link Boolean}). */
    public static final String ATTR_INTERNAL_IS_SUBAGENT = "openhusky.internal.isSubagent";

    /** Internal runtime-populated attribute key storing the delegating parent session ID ({@link String}). */
    public static final String ATTR_INTERNAL_PARENT_SESSION_ID = "openhusky.internal.parentSessionId";

    /** Internal runtime-populated attribute key storing the delegating parent run ID ({@link String}). */
    public static final String ATTR_INTERNAL_PARENT_RUN_ID = "openhusky.internal.parentRunId";

    /** Internal runtime-populated attribute key storing the trigger source ({@link String}). */
    public static final String ATTR_INTERNAL_TRIGGER_SOURCE = "openhusky.internal.triggerSource";

    /** Internal runtime-populated attribute key storing the active profile ID ({@link String}) during handoff. */
    public static final String ATTR_INTERNAL_ACTIVE_PROFILE_ID = "openhusky.internal.activeProfileId";

    /** Internal runtime-populated attribute key storing the 1-based handoff count ({@link Integer}) during handoff. */
    public static final String ATTR_INTERNAL_HANDOFF_COUNT = "openhusky.internal.handoffCount";

    /** Exact attribute keys reserved by the runtime and forbidden in user-supplied RunOptions / ToolContextKey. */
    public static final Set<String> RESERVED_ATTRIBUTE_KEYS = Set.of(
            ATTR_APPROVAL_WAIT_MS,
            ATTR_EAGER,
            ATTR_PROJECTED_STATE,
            "delegationDepth"
    );

    private static final Consumer<String> NOOP_PROGRESS_EMITTER = ignored -> {};

    public ToolContext {
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        runId = Objects.requireNonNull(runId, "runId");
        toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
        principal = principal == null ? Principal.anonymous() : principal;
        abortSignal = abortSignal == null ? AbortSignal.none() : abortSignal;
        progressEmitter = progressEmitter == null ? NOOP_PROGRESS_EMITTER : progressEmitter;
        attributes = (attributes == null || attributes.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
        state = StateSnapshotFreezer.freezeState(state);
        assistantMessageEntryId = (assistantMessageEntryId == null || assistantMessageEntryId.isBlank())
                ? null : assistantMessageEntryId.trim();
    }

    /** Backward-compatible 8-arg constructor delegating to the 9-arg canonical constructor with {@code null} assistantMessageEntryId. */
    public ToolContext(
            String sessionId,
            String runId,
            String toolCallId,
            Principal principal,
            AbortSignal abortSignal,
            Consumer<String> progressEmitter,
            Map<String, Object> attributes,
            Map<String, Map<String, Object>> state
    ) {
        this(sessionId, runId, toolCallId, principal, abortSignal, progressEmitter, attributes, state, null);
    }

    /** Backward-compatible 7-arg constructor delegating to the canonical constructor with {@code Map.of()} and {@code null} assistantMessageEntryId. */
    public ToolContext(
            String sessionId,
            String runId,
            String toolCallId,
            Principal principal,
            AbortSignal abortSignal,
            Consumer<String> progressEmitter,
            Map<String, Object> attributes
    ) {
        this(sessionId, runId, toolCallId, principal, abortSignal, progressEmitter, attributes, Map.of(), null);
    }

    /**
     * Canonical bounded 69-character UTF-8 idempotency key for downstream side-effecting APIs
     * ({@code "ohv1:" + lowerHex(SHA-256(utf8(sessionId + "\0" + runId + "\0" + assistantMessageEntryId + "\0" + toolCallId)))},
     * RFC-028 §1, §3.1, §6.1). Step-scoped via {@link #assistantMessageEntryId()} so repeated
     * provider call IDs (e.g., {@code call_0} across multiple steps) never collide.
     */
    public String idempotencyKey() {
        return ToolInvocationId.computeIdempotencyKey(
                sessionId,
                runId,
                assistantMessageEntryId != null ? assistantMessageEntryId : "",
                toolCallId
        );
    }

    public boolean hasProgressEmitter() {
        return progressEmitter != NOOP_PROGRESS_EMITTER;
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

    /** Returns an immutable snapshot of the specified state namespace, or {@link Map#of()} if absent. */
    public Map<String, Object> state(String namespace) {
        if (namespace == null || namespace.isBlank()) {
            return Map.of();
        }
        Map<String, Object> ns = state.get(namespace);
        return ns != null ? ns : Map.of();
    }

    /** Type-safe lookup inside a state namespace; returns {@link Optional#empty()} if absent or type-mismatched. */
    public <T> Optional<T> stateValue(String namespace, String key, Class<T> type) {
        Objects.requireNonNull(type, "type");
        if (key == null) {
            return Optional.empty();
        }
        Object value = state(namespace).get(key);
        return type.isInstance(value) ? Optional.of(type.cast(value)) : Optional.empty();
    }

    /** Type-safe lookup for a {@link ToolContextKey}, falling back to {@link ToolContextKey#defaultValue()} if present. */
    public <T> Optional<T> get(ToolContextKey<T> key) {
        Objects.requireNonNull(key, "key");
        Object raw = attributes.get(key.name());
        if (raw == null) {
            return Optional.ofNullable(key.defaultValue());
        }
        if (!key.type().isInstance(raw)) {
            throw new ClassCastException(
                    "ToolContextKey '" + key.name() + "' expected " + key.type().getName()
                            + " but found " + raw.getClass().getName());
        }
        return Optional.of(key.type().cast(raw));
    }

    /** Returns the typed value for {@code key} (or its defaultValue), throwing {@link IllegalStateException} if absent. */
    public <T> T require(ToolContextKey<T> key) {
        return get(key).orElseThrow(() ->
                new IllegalStateException("Missing required ToolContextKey '" + key.name() + "'"));
    }

    /**
     * Returns the typed value for {@code key} if present in {@link #attributes()}, otherwise returns
     * the caller-supplied {@code fallback} (which takes precedence over {@link ToolContextKey#defaultValue()}).
     */
    public <T> T getOrDefault(ToolContextKey<T> key, T fallback) {
        Objects.requireNonNull(key, "key");
        Object raw = attributes.get(key.name());
        if (raw == null) {
            return fallback;
        }
        if (!key.type().isInstance(raw)) {
            throw new ClassCastException(
                    "ToolContextKey '" + key.name() + "' expected " + key.type().getName()
                            + " but found " + raw.getClass().getName());
        }
        return key.type().cast(raw);
    }

    public static boolean isReservedAttributeKey(String key) {
        return key != null && (RESERVED_ATTRIBUTE_KEYS.contains(key)
                || key.startsWith(RESERVED_ATTR_PREFIX)
                || key.startsWith(RESERVED_INTERNAL_ATTR_PREFIX));
    }
}
