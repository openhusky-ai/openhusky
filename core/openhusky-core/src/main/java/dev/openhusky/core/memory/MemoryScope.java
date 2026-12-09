package dev.openhusky.core.memory;

import dev.openhusky.core.tool.Principal;

import java.util.regex.Pattern;

/**
 * Fail-Closed multi-tenant scope for long-term {@link MemoryStore} records.
 */
public record MemoryScope(
        String tenantId,
        String principalId,
        String agentId,
        String namespace
) {
    public static final String DEFAULT_AGENT_ID = "default";
    public static final String DEFAULT_NAMESPACE = "default";
    /** Dedicated sentinel for server-side tenant/agent shared memories (never wildcard '*'). */
    public static final String SHARED_PRINCIPAL_ID = "_shared";

    private static final Pattern NAMESPACE_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._:-]{0,63}$");

    public MemoryScope {
        tenantId = requireIdentifier(tenantId, "tenantId", 128);
        principalId = requireIdentifier(principalId, "principalId", 128);
        agentId = requireIdentifier(agentId, "agentId", 128);
        namespace = requireNamespace(namespace);
    }

    public static MemoryScope forPrincipal(Principal principal) {
        return forPrincipal(principal, DEFAULT_AGENT_ID, DEFAULT_NAMESPACE);
    }

    public static MemoryScope forPrincipal(Principal principal, String agentId, String namespace) {
        Principal p = principal != null ? principal : Principal.anonymous();
        return new MemoryScope(
                p.tenantId(),
                p.id(),
                (agentId == null || agentId.isBlank()) ? DEFAULT_AGENT_ID : agentId.trim(),
                (namespace == null || namespace.isBlank()) ? DEFAULT_NAMESPACE : namespace.trim()
        );
    }

    public static MemoryScope forTenantAgent(String tenantId, String agentId, String namespace) {
        return new MemoryScope(tenantId, SHARED_PRINCIPAL_ID, agentId, namespace);
    }

    private static String requireIdentifier(String raw, String field, int maxLength) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        String trimmed = raw.trim();
        if ("*".equals(trimmed)) {
            throw new IllegalArgumentException(field + " must not be wildcard '*'");
        }
        if (trimmed.length() > maxLength) {
            throw new IllegalArgumentException(field + " length must be <= " + maxLength + ": " + trimmed.length());
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isISOControl(trimmed.charAt(i))) {
                throw new IllegalArgumentException(field + " must not contain control characters");
            }
        }
        return trimmed;
    }

    private static String requireNamespace(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("namespace must not be blank");
        }
        String trimmed = raw.trim();
        if (!NAMESPACE_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid memory namespace: " + trimmed);
        }
        return trimmed;
    }
}
