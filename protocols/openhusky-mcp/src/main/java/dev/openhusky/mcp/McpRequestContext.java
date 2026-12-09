package dev.openhusky.mcp;

import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolContextKey;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable, explicitly propagated per-request context for MCP calls, carrying the target server name,
 * caller {@link Principal}, and per-run {@link ToolContext#attributes()} without using {@code ThreadLocal}.
 */
public record McpRequestContext(
        String serverName,
        Principal principal,
        Map<String, Object> toolAttributes
) {
    public static final McpRequestContext SYSTEM =
            new McpRequestContext("", Principal.anonymous(), Map.of());

    public McpRequestContext {
        serverName = serverName == null ? "" : serverName;
        principal = principal == null ? Principal.anonymous() : principal;
        toolAttributes = (toolAttributes == null || toolAttributes.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(toolAttributes));
    }

    public static McpRequestContext forServer(String serverName) {
        return new McpRequestContext(serverName, Principal.anonymous(), Map.of());
    }

    public static McpRequestContext fromToolContext(String serverName, ToolContext context) {
        if (context == null) {
            return forServer(serverName);
        }
        return new McpRequestContext(serverName, context.principal(), context.attributes());
    }

    /** Type-safe lookup for a {@link ToolContextKey}, falling back to {@link ToolContextKey#defaultValue()} if present. */
    public <T> Optional<T> get(ToolContextKey<T> key) {
        Objects.requireNonNull(key, "key");
        Object raw = toolAttributes.get(key.name());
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
     * Returns the typed value for {@code key} if present in {@link #toolAttributes()}, otherwise returns
     * the caller-supplied {@code fallback} (which takes precedence over {@link ToolContextKey#defaultValue()}).
     */
    public <T> T getOrDefault(ToolContextKey<T> key, T fallback) {
        Objects.requireNonNull(key, "key");
        Object raw = toolAttributes.get(key.name());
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

    /**
     * Collision-free multi-tenant isolation key separating {@code tenantId} and {@code principalId}
     * with NUL ({@code '\0'}), preventing delimiter collision (e.g., {@code ("a:b", "c")} vs {@code ("a", "b:c")}).
     */
    public String tenantScopeKey() {
        return principal.tenantId() + "\0" + principal.id();
    }
}
