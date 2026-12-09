package dev.openhusky.core.schedule;

/**
 * Active-schedule quotas enforced atomically inside
 * {@link ScheduleStore#create(ScheduleRecord, ScheduleQuotas)} (RFC-019 §4.2).
 */
public record ScheduleQuotas(
        int maxActivePerSession,
        int maxActivePerTenant
) {
    public static final int DEFAULT_MAX_ACTIVE_PER_SESSION = 10;
    public static final int DEFAULT_MAX_ACTIVE_PER_TENANT = 200;

    public ScheduleQuotas {
        if (maxActivePerSession <= 0) {
            throw new IllegalArgumentException("maxActivePerSession must be positive: " + maxActivePerSession);
        }
        if (maxActivePerTenant <= 0) {
            throw new IllegalArgumentException("maxActivePerTenant must be positive: " + maxActivePerTenant);
        }
    }

    public static ScheduleQuotas defaults() {
        return new ScheduleQuotas(DEFAULT_MAX_ACTIVE_PER_SESSION, DEFAULT_MAX_ACTIVE_PER_TENANT);
    }

    public static ScheduleQuotas unlimited() {
        return new ScheduleQuotas(Integer.MAX_VALUE, Integer.MAX_VALUE);
    }
}
