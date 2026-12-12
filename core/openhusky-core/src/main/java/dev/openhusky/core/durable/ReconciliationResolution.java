package dev.openhusky.core.durable;

import java.util.Objects;

/**
 * Operator decision for resolving a single tool invocation with uncertain external side effects
 * (RFC-028 §6.2).
 */
public record ReconciliationResolution(
        ReconciliationResolutionType type,
        JournalResultPayload suppliedResult,
        String failureMessage,
        String auditReason
) {
    public ReconciliationResolution {
        type = Objects.requireNonNull(type, "type");
        if (auditReason == null || auditReason.isBlank()) {
            throw new IllegalArgumentException("auditReason must not be blank");
        }
        auditReason = auditReason.trim();
        if (type == ReconciliationResolutionType.SUPPLY_RESULT && suppliedResult == null) {
            throw new IllegalArgumentException("suppliedResult is required for SUPPLY_RESULT");
        }
        if (type == ReconciliationResolutionType.FAIL_TO_MODEL
                && (failureMessage == null || failureMessage.isBlank())) {
            failureMessage = auditReason;
        }
    }

    public static ReconciliationResolution supplyResult(JournalResultPayload suppliedResult, String auditReason) {
        return new ReconciliationResolution(
                ReconciliationResolutionType.SUPPLY_RESULT,
                Objects.requireNonNull(suppliedResult, "suppliedResult"),
                null,
                auditReason);
    }

    public static ReconciliationResolution allowRetry(String auditReason) {
        return new ReconciliationResolution(ReconciliationResolutionType.ALLOW_RETRY, null, null, auditReason);
    }

    public static ReconciliationResolution failToModel(String failureMessage, String auditReason) {
        return new ReconciliationResolution(
                ReconciliationResolutionType.FAIL_TO_MODEL,
                null,
                failureMessage,
                auditReason);
    }

    public static ReconciliationResolution cancelTurn(String auditReason) {
        return new ReconciliationResolution(ReconciliationResolutionType.CANCEL_TURN, null, null, auditReason);
    }
}
