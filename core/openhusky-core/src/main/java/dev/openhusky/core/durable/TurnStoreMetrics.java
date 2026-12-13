package dev.openhusky.core.durable;

import java.time.Duration;
import java.time.Instant;

/** Store-wide counts of active turns and age of the oldest suspension of either kind. */
public record TurnStoreMetrics(
        long activeUnknownEffects,
        long suspendedApprovalCount,
        long cleanupBacklogCount,
        long oldestSuspensionAgeMillis
) {
    public static final TurnStoreMetrics EMPTY = new TurnStoreMetrics(0, 0, 0, 0);

    public static TurnStoreMetrics of(long unknown, long approvals, long cleanup, Instant oldest, Instant now) {
        long age = oldest == null ? 0L : Math.max(0L, Duration.between(oldest, now).toMillis());
        return new TurnStoreMetrics(unknown, approvals, cleanup, age);
    }
}
