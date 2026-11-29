package dev.openhusky.core.runtime;

import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionHeader;

import java.util.Objects;

/**
 * Multi-tenant and principal isolation policy enforced when opening, reading, mutating,
 * listing, or controlling sessions across {@link AgentRuntime}, {@link AgentSession}, and AG-UI.
 */
public enum SessionAccessPolicy {

    /**
     * Permits access when the caller belongs to the same {@code tenantId} as the session owner.
     */
    TENANT_ISOLATED,

    /**
     * Permits access only when both {@code tenantId} and {@code principalId} match the session owner.
     */
    PRINCIPAL_ISOLATED,

    /**
     * Disables tenant and principal checks (for single-tenant embedded or migration use cases).
     */
    UNRESTRICTED;

    public boolean permits(SessionHeader header, Principal caller) {
        if (this == UNRESTRICTED || header == null) {
            return true;
        }
        Principal effective = caller == null ? Principal.anonymous() : caller;
        return switch (this) {
            case TENANT_ISOLATED -> Objects.equals(header.tenantId(), effective.tenantId());
            case PRINCIPAL_ISOLATED -> Objects.equals(header.tenantId(), effective.tenantId())
                    && Objects.equals(header.principalId(), effective.id());
            case UNRESTRICTED -> true;
        };
    }

    public boolean permits(Principal owner, Principal caller) {
        if (this == UNRESTRICTED || owner == null) {
            return true;
        }
        Principal effective = caller == null ? Principal.anonymous() : caller;
        return switch (this) {
            case TENANT_ISOLATED -> Objects.equals(owner.tenantId(), effective.tenantId());
            case PRINCIPAL_ISOLATED -> Objects.equals(owner.tenantId(), effective.tenantId())
                    && Objects.equals(owner.id(), effective.id());
            case UNRESTRICTED -> true;
        };
    }
}
