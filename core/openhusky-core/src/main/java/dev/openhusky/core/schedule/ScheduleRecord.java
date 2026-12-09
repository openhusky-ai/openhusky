package dev.openhusky.core.schedule;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable durable scheduled wakeup record (RFC-019 §4.2).
 */
public record ScheduleRecord(
        String scheduleId,
        String sessionId,
        String tenantId,
        String principalId,
        ScheduleKind kind,
        String cronExpression,
        Long intervalSeconds,
        String timezone,
        String prompt,
        ScheduleDeliveryMode deliveryMode,
        OverlapPolicy overlapPolicy,
        boolean quietOnNoAction,
        boolean discardOnAbort,
        String cancelConditionType,
        String cancelConditionTarget,
        ScheduleStatus status,
        Instant nextRunAt,
        Instant lastRunAt,
        int fireCount,
        int maxFires,
        Instant expiresAt,
        long jitterMaxMs,
        int consecutiveFailures,
        int maxFailures,
        String lastError,
        String claimedBy,
        Instant claimExpiresAt,
        String dedupKey,
        Map<String, Object> metadata,
        Instant createdAt,
        Instant updatedAt
) {
    public ScheduleRecord {
        if (scheduleId == null || scheduleId.isBlank()) {
            throw new IllegalArgumentException("scheduleId must not be blank");
        }
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId must not be blank");
        }
        kind = Objects.requireNonNull(kind, "kind");
        timezone = (timezone == null || timezone.isBlank()) ? "UTC" : timezone.trim();
        prompt = Objects.requireNonNull(prompt, "prompt");
        deliveryMode = deliveryMode != null ? deliveryMode : ScheduleDeliveryMode.WAKEUP;
        overlapPolicy = overlapPolicy != null
                ? overlapPolicy
                : ((kind == ScheduleKind.INTERVAL || kind == ScheduleKind.CRON)
                        ? OverlapPolicy.SKIP_IF_BUSY
                        : OverlapPolicy.INJECT_AT_STEP);
        cancelConditionType = (cancelConditionType == null || cancelConditionType.isBlank())
                ? TimerCondition.TYPE_NONE
                : cancelConditionType.trim();
        status = status != null ? status : ScheduleStatus.ACTIVE;
        fireCount = Math.max(0, fireCount);
        maxFires = Math.max(0, maxFires);
        jitterMaxMs = Math.max(0L, jitterMaxMs);
        consecutiveFailures = Math.max(0, consecutiveFailures);
        maxFailures = Math.max(1, maxFailures);
        lastError = (lastError == null || lastError.isBlank()) ? null : lastError;
        metadata = (metadata == null || metadata.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
        createdAt = createdAt != null ? createdAt : Instant.now();
        updatedAt = updatedAt != null ? updatedAt : createdAt;
    }

    public TimerCondition timerCondition() {
        return TimerCondition.fromParts(cancelConditionType, cancelConditionTarget);
    }
}
