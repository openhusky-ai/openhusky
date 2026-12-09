package dev.openhusky.core.subagent;

/**
 * Lifecycle state of an asynchronous background subagent task (RFC-018 §3.2).
 */
public enum BackgroundTaskStatus {
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED,
    SUSPENDED_WAITING_APPROVAL,
    ORPHANED;

    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED || this == CANCELLED || this == ORPHANED;
    }
}
