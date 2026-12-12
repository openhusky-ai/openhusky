package dev.openhusky.core.durable;

import java.time.Instant;
import java.util.Objects;

/**
 * Immutable operator reconciliation audit log entry (maps 1:1 to {@code openhusky_turn_reconciliation_audit},
 * RFC-028 §6.2, §7.1).
 */
public record ReconciliationAuditEntry(
        long auditId,
        ToolInvocationId invocationId,
        ReconciliationResolutionType resolutionType,
        String operatorPrincipalId,
        String auditReason,
        Instant createdAt
) {
    public ReconciliationAuditEntry {
        invocationId = Objects.requireNonNull(invocationId, "invocationId");
        resolutionType = Objects.requireNonNull(resolutionType, "resolutionType");
        if (operatorPrincipalId == null || operatorPrincipalId.isBlank()) {
            throw new IllegalArgumentException("operatorPrincipalId must not be blank");
        }
        if (auditReason == null || auditReason.isBlank()) {
            throw new IllegalArgumentException("auditReason must not be blank");
        }
        createdAt = createdAt == null ? Instant.now() : createdAt;
    }
}
