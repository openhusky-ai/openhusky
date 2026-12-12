package dev.openhusky.core.durable;

/**
 * Admission queue quotas enforced atomically on {@link TurnStore#submit} (RFC-028 §4.2).
 * Zero or negative values disable the corresponding quota.
 */
public record TurnQuotas(
        int maxQueuedPerSession,
        int maxQueuedPerTenant
) {
    public static final TurnQuotas DEFAULT = new TurnQuotas(64, 1024);

    public static TurnQuotas unlimited() {
        return new TurnQuotas(0, 0);
    }

    public boolean hasSessionLimit() {
        return maxQueuedPerSession > 0;
    }

    public boolean hasTenantLimit() {
        return maxQueuedPerTenant > 0;
    }
}
