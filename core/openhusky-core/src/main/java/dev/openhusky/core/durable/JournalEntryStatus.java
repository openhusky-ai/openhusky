package dev.openhusky.core.durable;

/**
 * Lifecycle state of a single tool invocation row in {@link ToolExecutionJournal} (RFC-028 §6.2).
 */
public enum JournalEntryStatus {
    DISPATCHED,
    WAITING,
    COMPLETED,
    FAILED,
    UNKNOWN,
    RECONCILED,
    RETRY_APPROVED,
    SKIPPED;

    public boolean isBlockingUnknown() {
        return this == DISPATCHED || this == UNKNOWN;
    }

    public boolean isMemoizedResult() {
        return this == COMPLETED || this == FAILED || this == RECONCILED || this == SKIPPED;
    }
}
