package dev.openhusky.core.durable;

/**
 * Crash/timeout recovery policy for a tool invocation (RFC-028 §6.1).
 *
 * <p>Fail-closed default: {@link #AUTO_RETRY} is used by default ONLY for trusted {@code readOnly}
 * tools; all non-readOnly tools default to {@link #SUSPEND_FOR_RECONCILIATION}.</p>
 */
public enum ToolRecoveryPolicy {
    AUTO_RETRY,
    SUSPEND_FOR_RECONCILIATION,
    FAIL_TO_MODEL
}
