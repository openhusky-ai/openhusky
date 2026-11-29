package dev.openhusky.core.tool;

import java.util.Map;
import java.util.Objects;

/**
 * Caller identity propagated explicitly into tools and permission policies (multi-tenant safe).
 */
public record Principal(
        String id,
        String tenantId,
        Map<String, String> attributes
) {
    public Principal {
        id = Objects.requireNonNull(id, "id");
        tenantId = tenantId == null ? "default" : tenantId;
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
    }

    public static Principal of(String id) {
        return new Principal(id, "default", Map.of());
    }

    public static Principal of(String id, String tenantId) {
        return new Principal(id, tenantId, Map.of());
    }

    public static Principal anonymous() {
        return new Principal("anonymous", "default", Map.of());
    }
}
