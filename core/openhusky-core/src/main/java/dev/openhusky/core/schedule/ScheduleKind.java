package dev.openhusky.core.schedule;

/**
 * Classification of durable scheduled wakeups (RFC-018 §3.3).
 */
public enum ScheduleKind {
    ONCE_DELAY,
    ONCE_AT,
    INTERVAL,
    CRON
}
