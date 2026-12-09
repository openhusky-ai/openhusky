package dev.openhusky.core.tool;

import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.session.StateSnapshotFreezer;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable step-entry context passed to {@link ToolProvider#resolve(ToolResolutionContext)}
 * when assembling the frozen {@code ResolvedToolCatalog} for an LLM step, manual compaction,
 * or cross-pod {@code ApprovalMode.SUSPEND} resume.
 */
public record ToolResolutionContext(
        String sessionId,
        Principal principal,
        ModelSpec model,
        Map<String, Map<String, Object>> state,
        Map<String, Object> runAttributes
) {
    public ToolResolutionContext {
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        principal = principal == null ? Principal.anonymous() : principal;
        state = StateSnapshotFreezer.freezeState(state);
        runAttributes = (runAttributes == null || runAttributes.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(runAttributes));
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
        Object raw = runAttributes.get(key.name());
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
     * Returns the typed value for {@code key} if present in {@link #runAttributes()}, otherwise returns
     * the caller-supplied {@code fallback} (which takes precedence over {@link ToolContextKey#defaultValue()}).
     */
    public <T> T getOrDefault(ToolContextKey<T> key, T fallback) {
        Objects.requireNonNull(key, "key");
        Object raw = runAttributes.get(key.name());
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
}
