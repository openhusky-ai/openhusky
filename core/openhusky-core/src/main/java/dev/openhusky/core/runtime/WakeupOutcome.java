package dev.openhusky.core.runtime;

import java.util.Objects;

/**
 * Structured delivery and execution outcome returned by {@link AgentRuntime#deliverInjectAsync}
 * (RFC-019 §5.1).
 */
public record WakeupOutcome(
        Status status,
        boolean permanentlyFailed,
        boolean suppressedNoAction,
        String errorMessage
) {
    public enum Status {
        /** Command was queued for an active run (or quietly without waking an idle session). */
        DELIVERED_TO_ACTIVE,
        /** Idle session was woken and completed its wakeup run. */
        WOKEN_AND_COMPLETED,
        /** Session is suspended on an active HITL approval checkpoint; inject remains durably queued. */
        DEFERRED_SUSPENDED_HITL,
        /** Duplicate {@code commandId} was ignored idempotently without re-delivery. */
        DUPLICATE_IGNORED,
        /** Target session no longer exists in {@code SessionStore}; skipped to prevent zombie resurrection. */
        SKIPPED_SESSION_DELETED,
        /** Non-retryable failure (e.g. BYOK key revoked, HTTP 401/403, access denied). */
        FAILED_PERMANENT,
        /** Transient failure eligible for bounded exponential backoff retry. */
        FAILED_TRANSIENT
    }

    public WakeupOutcome {
        status = Objects.requireNonNull(status, "status");
    }

    public static WakeupOutcome deliveredToActive() {
        return new WakeupOutcome(Status.DELIVERED_TO_ACTIVE, false, false, null);
    }

    public static WakeupOutcome wokenAndCompleted(boolean suppressedNoAction) {
        return new WakeupOutcome(Status.WOKEN_AND_COMPLETED, false, suppressedNoAction, null);
    }

    public static WakeupOutcome deferredSuspendedHitl() {
        return new WakeupOutcome(Status.DEFERRED_SUSPENDED_HITL, false, false, null);
    }

    public static WakeupOutcome duplicateIgnored() {
        return new WakeupOutcome(Status.DUPLICATE_IGNORED, false, false, null);
    }

    public static WakeupOutcome skippedSessionDeleted() {
        return new WakeupOutcome(Status.SKIPPED_SESSION_DELETED, true, false, "Target session deleted or not found");
    }

    public static WakeupOutcome failedPermanent(String errorMessage) {
        return new WakeupOutcome(Status.FAILED_PERMANENT, true, false, errorMessage);
    }

    public static WakeupOutcome failedTransient(String errorMessage) {
        return new WakeupOutcome(Status.FAILED_TRANSIENT, false, false, errorMessage);
    }

    public boolean isFailure() {
        return status == Status.FAILED_PERMANENT || status == Status.FAILED_TRANSIENT;
    }

    public boolean isSuccess() {
        return status == Status.DELIVERED_TO_ACTIVE
                || status == Status.WOKEN_AND_COMPLETED
                || status == Status.DEFERRED_SUSPENDED_HITL
                || status == Status.DUPLICATE_IGNORED;
    }
}
