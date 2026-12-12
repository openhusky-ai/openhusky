package dev.openhusky.core.runtime;

/**
 * Explicit reason why an active agent run was aborted (RFC-028 §3.1, §4.3).
 */
public enum AbortCause {
    /** Explicit cancellation requested by a user or operator. */
    USER_CANCEL,
    /** Cooperative graceful-shutdown yield allowing a healthy worker to resume seamlessly. */
    COOPERATIVE_YIELD,
    /** Authoritative session lease or fencing ownership was lost; worker must halt without terminal writes. */
    LEASE_LOST,
    /** Non-cooperative forced runtime shutdown. */
    FORCED_SHUTDOWN
}
