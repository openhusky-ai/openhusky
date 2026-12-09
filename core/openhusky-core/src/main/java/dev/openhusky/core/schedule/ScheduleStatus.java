package dev.openhusky.core.schedule;

/**
 * Lifecycle state of a durable scheduled wakeup (RFC-018 §3.3).
 */
public enum ScheduleStatus {
    ACTIVE,
    COMPLETED,
    CANCELLED,
    EXPIRED,
    DEAD_LETTER;

    public boolean isTerminal() {
        return this != ACTIVE;
    }
}
