package dev.openhusky.core.tool;

import java.util.Objects;

/**
 * Compile-time type-safe key for per-run attributes passed via {@code RunOptions.Builder.toolAttribute(ToolContextKey, Object)}
 * and read via {@link ToolContext#get(ToolContextKey)}, {@link ToolContext#require(ToolContextKey)},
 * {@link ToolContext#getOrDefault(ToolContextKey, Object)}, {@link ToolResolutionContext}, and {@code McpRequestContext}.
 *
 * <p>Avoids generic wildcard pollution on {@code AgentRuntime}, {@code AgentTool}, and {@code ToolContext}
 * while enforcing type safety and rejecting reserved runtime attribute keys fail-fast.</p>
 *
 * @param <T> expected value type
 */
public final class ToolContextKey<T> {

    private final String name;
    private final Class<T> type;
    private final T defaultValue;

    private ToolContextKey(String name, Class<T> type, T defaultValue, boolean hasDefault) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("ToolContextKey name must not be null or blank");
        }
        String trimmed = name.trim();
        if (ToolContext.isReservedAttributeKey(trimmed)) {
            throw new IllegalArgumentException("Reserved system attribute key: " + trimmed);
        }
        Objects.requireNonNull(type, "type");
        if (hasDefault) {
            Objects.requireNonNull(defaultValue, "defaultValue");
            if (!type.isInstance(defaultValue)) {
                throw new IllegalArgumentException(
                        "Default value for ToolContextKey '" + trimmed + "' must be an instance of "
                                + type.getName() + ", got " + defaultValue.getClass().getName());
            }
        }
        this.name = trimmed;
        this.type = type;
        this.defaultValue = defaultValue;
    }

    public static <T> ToolContextKey<T> of(String name, Class<T> type) {
        return new ToolContextKey<>(name, type, null, false);
    }

    public static <T> ToolContextKey<T> of(String name, Class<T> type, T defaultValue) {
        return new ToolContextKey<>(name, type, defaultValue, true);
    }

    public String name() {
        return name;
    }

    public Class<T> type() {
        return type;
    }

    /** Returns the optional default value configured for this key, or {@code null} if none was set. */
    public T defaultValue() {
        return defaultValue;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof ToolContextKey<?> other)) {
            return false;
        }
        return name.equals(other.name) && type.equals(other.type);
    }

    @Override
    public int hashCode() {
        return Objects.hash(name, type);
    }

    @Override
    public String toString() {
        return "ToolContextKey[name=" + name + ", type=" + type.getName() + "]";
    }
}
