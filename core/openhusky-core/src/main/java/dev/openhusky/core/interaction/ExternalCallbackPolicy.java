package dev.openhusky.core.interaction;

import dev.openhusky.core.tool.Principal;

import java.util.Objects;

/**
 * Authorization policy for verified service callbacks completing external interaction jobs
 * (RFC-033 §6.1). Defaults to fail-closed {@link #denyAll()}.
 */
@FunctionalInterface
public interface ExternalCallbackPolicy {

    boolean canComplete(Principal servicePrincipal, ExternalCallbackRequest request);

    static ExternalCallbackPolicy denyAll() {
        return (principal, request) -> false;
    }

    record ExternalCallbackRequest(
            String tenantId,
            String adapterId,
            String turnId,
            String interactionId,
            String executionIncarnation
    ) {
        public ExternalCallbackRequest {
            adapterId = Objects.requireNonNull(adapterId, "adapterId");
            turnId = Objects.requireNonNull(turnId, "turnId");
            interactionId = Objects.requireNonNull(interactionId, "interactionId");
            executionIncarnation = Objects.requireNonNull(executionIncarnation, "executionIncarnation");
        }
    }
}
