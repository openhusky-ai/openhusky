package dev.openhusky.core.durable;

/**
 * Outcome summary of one interaction expiry/maintenance scan (RFC-033 §5.1, §5.2).
 */
public record InteractionMaintenanceSummary(
        int expiredCount,
        int uncertainCount,
        int dispatchedCount
) {
    public static final InteractionMaintenanceSummary EMPTY = new InteractionMaintenanceSummary(0, 0, 0);
}
